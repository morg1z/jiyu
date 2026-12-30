package com.haise.jiyu.backup

import com.haise.jiyu.util.runCatchingCancellable

import com.haise.jiyu.R
import android.content.Context
import android.net.Uri
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Exportuje/importuje uživatelská nastavení (DataStore Preferences) do JSON.
 * Autentizační tokeny (MAL/Kitsu/MangaUpdates/AniList) se záměrně vynechávají -
 * export souboru se dá sdílet/nahrát do cloudu a token uvnitř by byl bezpečnostní riziko.
 */
@Singleton
class SettingsBackupManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val dataStore: DataStore<Preferences>,
) {
    companion object {
        /** Strop velikosti zálohy nastavení (audit SEC-06 — běžný export má jednotky KB). */
        internal const val MAX_SETTINGS_BACKUP_BYTES = 4L * 1024L * 1024L

        /**
         * Klíče, které se nikdy neexportují ani neimportují přes settings zálohu.
         * Dvě kategorie:
         * - TAJEMSTVÍ: tokeny, session/clearance cache - exportní soubor se sdílí.
         * - STAV, ne nastavení: čítače čtení, sync kurzory, id živého DownloadManageru,
         *   mapování klíčované lokálními DB id. Obnovení staré zálohy by jinak
         *   potichu přepsalo novější živý stav (regrese statistik, přeskočené sync
         *   pushnutí, fantomová tracker mapování, "mrtvé" download id).
         * `internal` kvůli testům - regresní test drží seznam kompletní.
         */
        internal val EXCLUDED_KEYS = setOf(
            // Tajemství / session / identita účtů
            "mal_access_token", "mal_refresh_token", "mal_code_verifier",
            "kitsu_access_token", "kitsu_refresh_token", "kitsu_username", "kitsu_user_id",
            "mu_session_token", "mu_username",
            "anilist_access_token",
            "comick_user_name",
            "cloudflare_clearance_cache", "mangacloud_session_cache",
            // Bezpečnostně citlivá síťová a injektovaná nastavení: cizí/upravená záloha nesmí
            // přesměrovat BYOK/proxy/domény (únos BYOK API klíče nebo proxy hesla ze
            // SecureCredentialStore) ani podvrhnout vlastní CSS/font URL.
            "byok_enabled", "byok_base_url",
            "proxy_type", "proxy_host", "proxy_port", "proxy_user",
            "source_domain_overrides",
            "custom_css_inject", "custom_font_url",
            // App Lock (PIN hash je jen v SecureCredentialStore; záloha nesmí zamknout zařízení
            // bez PINu ani odzbrojit aktivní zámek).
            "app_lock_enabled", "app_lock_biometric", "app_lock_timeout_sec",
            // Stav navázaný na lokální DB / živý běh appky
            "pending_removed_manga_ids", "local_data_owner_id",
            "manga_color_filter_overrides",
            "anilist_id_map",
            "tracker_high_watermarks",
            "pending_update_download_id",
            "sync_last_chapter_push_at",
            "sync_last_manga_pull_seq",
            "sync_last_chapter_pull_seq",
            "sync_pending_chapter_manga_ids",
            "comick_last_sync_at",
            "comick_import_cursor",
            "auto_backup_saf_fallback_warning",
            "cloudflare_warmup_hosts",
            // Statistiky čtení - mají vlastní export (CSV/JSON), ne settings zálohu
            "total_reading_time_ms", "daily_reading_time_ms", "daily_reading_day",
            "total_pages_read", "reading_streak_days", "last_read_date",
            "new_chapters_count",
        )

        /**
         * JIYU-15 whitelist: názvy klíčů odvozené přímo z deklarací v [com.haise.jiyu.settings.SettingsKeys]
         * přes Java reflexi (žádný kotlin-reflect v závislostech). Nové nastavení se přidává
         * do SettingsKeys, takže whitelist je bezúdržbový - ručně upravená/cizí záloha už ale
         * nemůže zapsat libovolný neznámý klíč do DataStore (dřív blacklist-only kontrola
         * propustila cokoli nezakázaného; neznámé klíče jsou většinou inertní, ale při
         * kolizi s budoucím klíčem appky by tiše přednastavily jeho hodnotu).
         */
        internal val KNOWN_KEYS: Set<String> by lazy {
            com.haise.jiyu.settings.SettingsKeys::class.java.declaredFields.mapNotNull { field ->
                runCatching {
                    field.isAccessible = true
                    (field.get(com.haise.jiyu.settings.SettingsKeys) as? androidx.datastore.preferences.core.Preferences.Key<*>)?.name
                }.getOrNull()
            }.toSet()
        }

        /**
         * Rozsahové validace pro numerická nastavení, jejichž hodnota mimo rozsah není jen
         * inertní, ale rozbije funkci (záporný interval aktualizací, nulové škálování textu,
         * záporná rychlost scrollu...). Klíče bez záznamu se validují jen typem - libovolná
         * hodnota správného typu je legitimní (boolean flags, string volby).
         */
        internal val KEY_RANGES: Map<String, ClosedFloatingPointRange<Double>> = mapOf(
            "update_interval_hours" to 1.0..720.0,
            "reader_text_scale" to 0.5..3.0,
            "webtoon_scroll_speed" to 0.1..20.0,
            "auto_scroll_speed" to 0.25..3.0,
            "auto_scroll_page_interval_sec" to 2.0..30.0,
            "auto_delete_delay_days" to 0.0..365.0,
        )
    }

    suspend fun exportToUri(uri: Uri): Result<Unit> = runCatchingCancellable {
        val prefs = dataStore.data.first()
        val entries = JSONArray()
        filterAndTagForExport(prefs.asMap().mapKeys { it.key.name }, EXCLUDED_KEYS).forEach { entry ->
            entries.put(JSONObject().apply {
                put("key", entry.key)
                put("type", entry.type)
                put("value", if (entry.value is Set<*>) JSONArray(entry.value.toList()) else entry.value)
            })
        }
        val root = JSONObject().apply {
            put("version", 1)
            put("exportedAt", java.time.Instant.now().toString())
            put("settings", entries)
        }
        context.contentResolver.openOutputStream(uri)?.use { it.write(root.toString(2).toByteArray()) }
            ?: error(context.getString(R.string.backup_error_open_output))
    }

    suspend fun importFromUri(uri: Uri): Result<Int> = runCatchingCancellable {
        val sizeBytes = context.contentResolver.query(
            uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null,
        )?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L } ?: -1L
        if (sizeBytes > MAX_SETTINGS_BACKUP_BYTES) {
            throw BackupFileTooLargeException(MAX_SETTINGS_BACKUP_BYTES)
        }
        val json = context.contentResolver.openInputStream(uri)?.use { readUtf8Bounded(it, MAX_SETTINGS_BACKUP_BYTES) }
            ?: error(context.getString(R.string.backup_error_open_input))
        // JIYU-15: verze schématu - soubor bez "version" je legacy v1 (první exporty ho
        // psaly od začátku), vyšší než podporovaná znamená zálohu z novější appky - import
        // se nepřeruší (klíče se whitelistem filtrují tak jako tak), ale zapíše se jen to,
        // co tahle verze zná - validované naplnění je bezpečné vždy.
        val entries = parseSettingsEntries(json, EXCLUDED_KEYS, KNOWN_KEYS, KEY_RANGES)
        dataStore.edit { prefs ->
            entries.forEach { entry ->
                when (entry.type) {
                    "boolean" -> prefs[booleanPreferencesKey(entry.key)] = entry.value as Boolean
                    "int" -> prefs[intPreferencesKey(entry.key)] = entry.value as Int
                    "long" -> prefs[longPreferencesKey(entry.key)] = entry.value as Long
                    "float" -> prefs[floatPreferencesKey(entry.key)] = entry.value as Float
                    "string" -> prefs[stringPreferencesKey(entry.key)] = entry.value as String
                    "stringSet" -> {
                        @Suppress("UNCHECKED_CAST")
                        prefs[stringSetPreferencesKey(entry.key)] = entry.value as Set<String>
                    }
                    // "unknown" - neznamy typ z (napr. rucne upraveneho) souboru zalohy se
                    // nikam nezapise, ale i puvodni kod ho pocital do vysledneho poctu -
                    // zachovano beze zmeny chovani.
                }
            }
        }
        entries.size
    }
}

/** Jeden záznam nastavení - typ určuje, jak se `value` zapíše do DataStore [Preferences]. */
internal data class SettingsEntry(val key: String, val type: String, val value: Any)

/**
 * Vytaženo z [SettingsBackupManager.exportToUri] jako čistá funkce (bez [DataStore]/
 * [Preferences] typů), aby šlo otestovat bez Android runtime.
 */
internal fun filterAndTagForExport(prefs: Map<String, Any>, excludedKeys: Set<String>): List<SettingsEntry> {
    val result = mutableListOf<SettingsEntry>()
    prefs.forEach { (name, value) ->
        if (name in excludedKeys) return@forEach
        val type = when (value) {
            is Boolean -> "boolean"
            is Int     -> "int"
            is Long    -> "long"
            is Float   -> "float"
            is String  -> "string"
            is Set<*>  -> "stringSet"
            else       -> null
        } ?: return@forEach
        result.add(SettingsEntry(name, type, value))
    }
    return result
}

/**
 * Vytaženo z [SettingsBackupManager.importFromUri] jako čistá funkce, aby šlo otestovat
 * bez [DataStore]. Neznámý "type" (poškozený/ručně upravený soubor zálohy) vrátí záznam
 * typu "unknown" místo pádu - stejné chování jako původní `when` bez `else` větve.
 */
internal fun parseSettingsEntries(
    json: String,
    excludedKeys: Set<String>,
    knownKeys: Set<String> = emptySet(),
    keyRanges: Map<String, ClosedFloatingPointRange<Double>> = emptyMap(),
): List<SettingsEntry> {
    val root = JSONObject(json)
    val entries = root.optJSONArray("settings") ?: JSONArray()
    val result = mutableListOf<SettingsEntry>()
    for (i in 0 until entries.length()) {
        // Per-polozkovy try/catch - bez nej jedna poskozena/rucne upravena polozka
        // (JSONException z chybejiciho/spatne typovaneho pole) shodila parsovani VSECH
        // ostatnich platnych zaznamu a cela obnova zalohy skoncila s 0 obnovenymi
        // nastavenimi (nahlaseno v auditu).
        try {
            val e = entries.getJSONObject(i)
            val name = e.getString("key")
            if (name in excludedKeys) continue
            // JIYU-15 whitelist - neznámý klíč (cizí/ručně upravená záloha, nebo klíč
            // z novější verze appky) se ignoruje místo zápisu. Prázdný knownKeys = validace
            // vypnutá (testovací/legacy použití), produkce předává vždy SettingsKeys derivát.
            if (knownKeys.isNotEmpty() && name !in knownKeys) continue
            val entry = when (e.getString("type")) {
                "boolean" -> SettingsEntry(name, "boolean", e.getBoolean("value"))
                "int" -> SettingsEntry(name, "int", e.getInt("value"))
                "long" -> SettingsEntry(name, "long", e.getLong("value"))
                "float" -> SettingsEntry(name, "float", e.getDouble("value").toFloat())
                "string" -> SettingsEntry(name, "string", e.getString("value"))
                "stringSet" -> {
                    val arr = e.getJSONArray("value")
                    SettingsEntry(name, "stringSet", (0 until arr.length()).map { arr.getString(it) }.toSet())
                }
                else -> SettingsEntry(name, "unknown", Unit)
            }
            // JIYU-15 rozsahy: číselná hodnota mimo povolený rozsah pro známý klíč se
            // zahodí (ne zapíše) - záloha s "update_interval_hours":-5 by jinak nastavila
            // rozbitou hodnotu, kterou si UI nijak neohlídá (DataStore je type-safe,
            // ne value-safe). Neznámý typ ani nečíselné záznamy rozsah neřeší.
            val range = keyRanges[name]
            if (range != null && entry.value is Number && entry.value.toDouble() !in range) continue
            result.add(entry)
        } catch (_: org.json.JSONException) {
            // Preskocit tenhle jeden zaznam, zbytek zalohy se obnovi normalne.
        }
    }
    return result
}
