package com.haise.jiyu.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

object SettingsKeys {
    val TARGET_LANGUAGE        = stringPreferencesKey("target_language")
    val SOURCE_LANGUAGE        = stringPreferencesKey("source_language")
    val SFX_TRANSLATION_MODE      = stringPreferencesKey("sfx_translation_mode")
    val ART_TEXT_TRANSLATION_MODE = stringPreferencesKey("art_text_translation_mode")
    val THEME                  = stringPreferencesKey("theme")
    val THEME_ACCENT           = stringPreferencesKey("theme_accent")
    val UI_FONT                = stringPreferencesKey("ui_font")
    val UI_FONT_SCALE            = floatPreferencesKey("ui_font_scale")
    val NOVEL_FONT               = stringPreferencesKey("novel_font")
    val NOVEL_FONT_SIZE          = floatPreferencesKey("novel_font_size")
    val NOVEL_LINE_SPACING       = floatPreferencesKey("novel_line_spacing")
    val NOVEL_BACKGROUND         = intPreferencesKey("novel_background")
    val HEADING_FONT             = stringPreferencesKey("heading_font")
    val IMPORTED_FONTS           = stringPreferencesKey("imported_fonts_json")
    val READING_DIRECTION      = stringPreferencesKey("reading_direction")
    val READING_MODE           = stringPreferencesKey("reading_mode")
    val TOTAL_READING_TIME     = longPreferencesKey("total_reading_time_ms")
    val DAILY_READING_TIME     = longPreferencesKey("daily_reading_time_ms")
    val DAILY_READING_DAY      = stringPreferencesKey("daily_reading_day")
    val UPDATE_INTERVAL_HOURS  = longPreferencesKey("update_interval_hours")
    val PENDING_UPDATE_DOWNLOAD_ID = longPreferencesKey("pending_update_download_id")
    val TAP_ZONES_ENABLED        = booleanPreferencesKey("tap_zones_enabled")
    val WEBTOON_SCROLL_SPEED     = floatPreferencesKey("webtoon_scroll_speed")
    val READER_TEXT_SCALE        = floatPreferencesKey("reader_text_scale")
    val READER_COLOR_FILTER      = stringPreferencesKey("reader_color_filter")
    val MANGA_COLOR_FILTER_OVERRIDES = stringPreferencesKey("manga_color_filter_overrides")
    val AUTO_SCROLL_SPEED        = floatPreferencesKey("auto_scroll_speed")
    val AUTO_SCROLL_PAGE_INTERVAL_SEC = intPreferencesKey("auto_scroll_page_interval_sec")
    val LONG_TAP_ZONE_GRID       = stringPreferencesKey("long_tap_zone_grid")
    val DOUBLE_PAGE_SPREAD     = booleanPreferencesKey("double_page_spread")
    val AUTO_DELETE_READ       = booleanPreferencesKey("auto_delete_read")
    val AUTO_DELETE_DELAY_DAYS = intPreferencesKey("auto_delete_delay_days")
    val ANILIST_ID_MAP         = stringPreferencesKey("anilist_id_map")
    /** Per-tracker high-watermarks posledně úspěšně odeslané kapitoly (JSON mapa `tracker:id -> int`) — audit DATA-09. */
    val TRACKER_HIGH_WATERMARKS = stringPreferencesKey("tracker_high_watermarks")
    val FULLSCREEN_ENABLED     = booleanPreferencesKey("fullscreen_enabled")
    val READER_THEME           = stringPreferencesKey("reader_theme")
    val OLED_MODE              = booleanPreferencesKey("oled_mode")
    val READING_STREAK_DAYS    = intPreferencesKey("reading_streak_days")
    val LAST_READ_DATE         = stringPreferencesKey("last_read_date")
    val CUSTOM_CSS             = stringPreferencesKey("custom_css_inject")
    val CUSTOM_FONT_URL        = stringPreferencesKey("custom_font_url")
    val BYOK_ENABLED           = booleanPreferencesKey("byok_enabled")
    val BYOK_BASE_URL          = stringPreferencesKey("byok_base_url")
    val BYOK_MODEL             = stringPreferencesKey("byok_model")
    val PAGE_SCALE             = stringPreferencesKey("page_scale")
    val AUTO_BACKUP_ENABLED    = booleanPreferencesKey("auto_backup_enabled")
    val AUTO_NEXT_CHAPTER      = booleanPreferencesKey("auto_next_chapter")
    val INFINITE_SCROLL_ENABLED = booleanPreferencesKey("infinite_scroll_enabled")
    val PRELOAD_NEXT_NOVEL_CHAPTER = booleanPreferencesKey("preload_next_novel_chapter")
    val PRELOAD_NEXT_CHAPTER_MANGA = booleanPreferencesKey("preload_next_chapter_manga")
    val HAS_USED_TRANSLATION       = booleanPreferencesKey("has_used_translation")
    val PRELOAD_NEXT_CHAPTER_WIFI_ONLY = booleanPreferencesKey("preload_next_chapter_wifi_only")
    val PAGE_CURL_ENABLED      = booleanPreferencesKey("page_curl_enabled")
    val CURL_STYLE             = stringPreferencesKey("curl_style")
    val FAVORITE_SOURCE_IDS    = stringSetPreferencesKey("favorite_source_ids")
    val HIDDEN_SOURCE_IDS      = stringSetPreferencesKey("hidden_source_ids")
    val SAVED_FILTER_PRESETS   = stringPreferencesKey("saved_filter_presets")
    val PENDING_REMOVED_MANGA_IDS = stringSetPreferencesKey("pending_removed_manga_ids")
    val SYNC_LAST_CHAPTER_PUSH_AT = longPreferencesKey("sync_last_chapter_push_at")
    val SYNC_LAST_MANGA_PULL_SEQ = longPreferencesKey("sync_last_manga_pull_seq")
    val SYNC_LAST_CHAPTER_PULL_SEQ = longPreferencesKey("sync_last_chapter_pull_seq")
    val SYNC_PENDING_CHAPTER_MANGA_IDS = stringSetPreferencesKey("sync_pending_chapter_manga_ids")
    val LOCAL_DATA_OWNER_ID = stringPreferencesKey("local_data_owner_id")
    val SYNC_WRITER_ID = stringPreferencesKey("sync_writer_id")
    val COMICK_UPD_COUNTRIES   = stringSetPreferencesKey("comick_upd_countries")
    val COMICK_UPD_DEMOGRAPHICS = stringSetPreferencesKey("comick_upd_demographics")
    val COMICK_UPD_MATURE      = stringSetPreferencesKey("comick_upd_mature")
    /**
     * Klasický režim (výběr ze všech zdrojů) vs. ComicK agregovaný režim (ComicK jako
     * jediný katalog). Cílový stav dle designu (viz
     * docs/superpowers/specs/2026-08-05-comick-aggregated-mode-design.md) je, že se čtení
     * v ComicK režimu automaticky přeloží na skutečný zdroj - to zatím NENÍ implementované
     * (Sub-projekt 1 řeší jen katalog/Procházet/skupiny), takže se čtení kapitol v tomto
     * režimu zatím vyhýbá slibovat funkčnost, kterou appka ještě nemá.
     */
    val APP_MODE = stringPreferencesKey("app_mode")
    /**
     * Množina povolených agregovaných režimů (podmnožina {comick, novel, comic}).
     * Režimy se už vzájemně NEVYLUČUJÍ - uživatel jich může zapnout víc najednou a
     * mezi povolenými pak přepíná dlouhým stiskem na záložce Procházet. [APP_MODE]
     * drží jen to, který režim je právě aktivní.
     *
     * Chybějící klíč = stará instalace: výchozí hodnota se odvodí z [APP_MODE]
     * (aktivní agregovaný režim = jediný povolený), aby se dosavadní chování
     * nezměnilo, dokud uživatel na toggly nesáhne.
     */
    val AGGREGATED_MODES = stringSetPreferencesKey("aggregated_modes")
    val SHOW_ADULT_SOURCES     = booleanPreferencesKey("show_adult_sources")
    /** Režim adult zdrojů: "hide"/"mix"/"only" - viz [AdultSourceMode]. Explicitní volba
     * má přednost; chybějící klíč se odvozuje ze starého boolean přepínače / potvrzeného věku. */
    val ADULT_SOURCE_MODE      = stringPreferencesKey("adult_source_mode")
    /** Přesměrování domén zdrojů ("zrcadla"), řádky `idZdroje<TAB>host` - viz [decodeDomainOverrides]. */
    val SOURCE_DOMAIN_OVERRIDES = stringPreferencesKey("source_domain_overrides")
    /** Úsporný režim obrázků přes proxy wsrv.nl - opt-in, výchozí vypnuto (viz `ImageProxyInterceptor`). */
    val IMAGE_PROXY_ENABLED = booleanPreferencesKey("image_proxy_enabled")
    /** Volitelná HTTP/SOCKS proxy (heslo je zvlášť v šifrovaném úložišti) - viz `ProxyRepository`. */
    val PROXY_TYPE = stringPreferencesKey("proxy_type")
    val PROXY_HOST = stringPreferencesKey("proxy_host")
    val PROXY_PORT = intPreferencesKey("proxy_port")
    val PROXY_USER = stringPreferencesKey("proxy_user")
    val SAVED_SEARCHES         = stringPreferencesKey("saved_searches")
    val COMICK_SEARCH_HISTORY  = stringPreferencesKey("comick_search_history")
    val CROP_BORDERS           = booleanPreferencesKey("crop_borders")
    val LIBRARY_GRID_MODE      = booleanPreferencesKey("library_grid_mode")
    /** Režim rozložení hlavní obrazovky Knihovny — viz [LibraryLayoutMode] (výchozí nový). */
    val LIBRARY_LAYOUT_MODE    = stringPreferencesKey("library_layout_mode")
    val BROWSE_SOURCES_LAYOUT  = stringPreferencesKey("browse_sources_layout")
    val GLASS_STYLE            = booleanPreferencesKey("glass_style")
    /** Styl spodniho docku: "auto" (sleduje styl stranky - vychozi), "classic" (vzdy
     * material lista), "pill" (vzdy plovouci pilulka) - volba je nezavisla na vizualnim
     * stylu stranek, uzivatel muze kombinovat (napr. pill dock v puvodnim stylu). */
    val DOCK_STYLE             = stringPreferencesKey("dock_style")
    /** Per-page prepis stylu stranky (tužka v hlavičce) - klic "glass_page_<page>", viz StylePages. */
    fun glassPageKey(page: String) = booleanPreferencesKey("glass_page_$page")
    val DOWNLOAD_ONLY_WIFI     = booleanPreferencesKey("download_only_wifi")
    /** Uživatel pozastavil frontu stahování - musí přežít zavření obrazovky i restart appky. */
    val DOWNLOADS_PAUSED       = booleanPreferencesKey("downloads_paused")
    /** Předstahování stránek čtené kapitoly jen na nezpoplatněné síti - viz ReaderViewModel.startChapterPrefetch. */
    val PREFETCH_PAGES_WIFI_ONLY = booleanPreferencesKey("prefetch_pages_wifi_only")
    /** DNS-over-HTTPS přes Cloudflare (výchozí zapnuto) - vypnutím jede resolving přes systémové DNS. */
    val DNS_OVER_HTTPS_ENABLED = booleanPreferencesKey("dns_over_https_enabled")
    /** Zámek aplikace, politika snímků obrazovky a globální / auto-NSFW inkognito. */
    val APP_LOCK_ENABLED       = booleanPreferencesKey("app_lock_enabled")
    val APP_LOCK_BIOMETRIC     = booleanPreferencesKey("app_lock_biometric")
    val APP_LOCK_TIMEOUT_SEC   = intPreferencesKey("app_lock_timeout_sec")
    val SCREENSHOT_POLICY      = stringPreferencesKey("screenshot_policy")
    val GLOBAL_INCOGNITO       = booleanPreferencesKey("global_incognito")
    val AUTO_INCOGNITO_NSFW    = stringPreferencesKey("auto_incognito_nsfw")
    val ONBOARDING_COMPLETED   = booleanPreferencesKey("onboarding_completed")

    /**
     * Jednorázové tipy k gestům - samostatné flagy od [ONBOARDING_COMPLETED] na to
     * zaměřené: mají se zobrazit i lidem, kteří onboarding už dávno dokončili
     * (přišli na starší verzi), proto na něm nezávisí.
     */
    val BROWSE_MODE_TIP_SHOWN  = booleanPreferencesKey("browse_mode_tip_shown")
    val COMICK_FILTER_TIP_SHOWN = booleanPreferencesKey("comick_filter_tip_shown")
    val DOWNLOAD_FOLDER_URI    = stringPreferencesKey("download_folder_uri")
    val TAP_ZONE_GRID          = stringPreferencesKey("tap_zone_grid")
    val NEW_CHAPTERS_COUNT     = intPreferencesKey("new_chapters_count")
    val VOLUME_KEYS_NAV        = booleanPreferencesKey("volume_keys_nav")
    val KEEP_SCREEN_ON         = booleanPreferencesKey("keep_screen_on")
    val READER_ORIENTATION     = stringPreferencesKey("reader_orientation")
    val SKIP_READ_CHAPTERS     = booleanPreferencesKey("skip_read_chapters")
    val SAVE_AS_CBZ            = booleanPreferencesKey("save_as_cbz")
    val LIBRARY_GRID_COLUMNS   = intPreferencesKey("library_grid_columns")
    val DEFAULT_CATEGORY_ID    = stringPreferencesKey("default_category_id")
    val PARALLEL_DOWNLOADS     = intPreferencesKey("parallel_downloads")
    val NOTIFY_NEW_CHAPTERS    = booleanPreferencesKey("notify_new_chapters")
    val NOTIFY_DOWNLOADS       = booleanPreferencesKey("notify_downloads")
    val BACKUP_FOLDER_URI      = stringPreferencesKey("backup_folder_uri")
    /** True pokud poslední automatická záloha nemohla zapsat do vybrané SAF složky a spadla do interního úložiště (DATA-12). */
    val AUTO_BACKUP_SAF_FALLBACK_WARNING = booleanPreferencesKey("auto_backup_saf_fallback_warning")
    val CLOUDFLARE_CLEARANCE_CACHE = stringPreferencesKey("cloudflare_clearance_cache")
    val CLOUDFLARE_WARMUP_HOSTS = stringPreferencesKey("cloudflare_warmup_hosts")
    val CLOUDFLARE_HOST_CLASSES = stringPreferencesKey("cloudflare_host_classes")
    val MANGACLOUD_SESSION_CACHE = stringPreferencesKey("mangacloud_session_cache")

    /**
     * Jazyk, ve kterém MangaDex feed vypisuje přeložené kapitoly (viz
     * [SettingsRepository.mangadexChapterLanguage]). Zvláštní klíč od [SOURCE_LANGUAGE] -
     * tenhle je katalogový filtr zdroje, `source_language` je OCR nastavení překladače
     * a nemělo by tiše měnit, co který zdroj nabídne (audit SET-5).
     */
    val MANGADEX_CHAPTER_LANGUAGE = stringPreferencesKey("mangadex_chapter_language")

    /**
     * Potvrdil uživatel, že je mu aspoň [com.haise.jiyu.util.ADULT_AGE_YEARS] let? Odemyká
     * zdroje s obsahem pro dospělé (viz [SHOW_ADULT_SOURCES]).
     *
     * Ukládá se JEN tenhle boolean, nikdy samotné datum narození. Datum se zeptáme, spočítáme
     * z něj tuhle hodnotu a zahodíme ho - appka ho k ničemu jinému nepotřebuje a uchovávat
     * cizí datum narození v kroku, který je o ochraně osobních údajů, by bylo obrácené naruby.
     */
    val IS_ADULT = booleanPreferencesKey("is_adult")

    /**
     * Souhlas s odesíláním hlášení pádů do Firebase Crashlytics.
     *
     * Výchozí hodnota je false - do teď se sbíralo v každém release buildu natvrdo, bez ptaní
     * (viz JiyuApp.initFirebase). Ze všeho, co z appky odchází, je tohle jediná věc, kterou si
     * uživatel nevyžádal a nic mu nepřináší, takže se na ni ptáme předem a nezaškrtnutě.
     */
    val CRASH_REPORTING = booleanPreferencesKey("crash_reporting")

    /**
     * Comick Library API integrace (viz [com.haise.jiyu.data.tracking.ComickRepository]).
     * Tokeny/scope jsou v sifrovanem ulozisti (ComickAuthManager), tady jen necitlivy stav:
     * rezim synchronizace, cas posledni sync, display name prihlaseneho uctu a cursor
     * checkpoint rozdelineho importu (obnovi se po padu appky).
     */
    val COMICK_SYNC_MODE      = stringPreferencesKey("comick_sync_mode")
    val COMICK_LAST_SYNC_AT   = longPreferencesKey("comick_last_sync_at")
    val COMICK_USER_NAME      = stringPreferencesKey("comick_user_name")
    val COMICK_IMPORT_CURSOR  = stringPreferencesKey("comick_import_cursor")
}

/** Hodnoty pro [SettingsKeys.COMICK_SYNC_MODE]. */
object ComickSyncMode {
    const val OFF    = "off"     // jen pripojeno, nic se nesynchronizuje
    const val PULL   = "pull"    // Comick -> Jiyu (status/progress/rating pri sync now / otevreni detailu)
    const val TWOWAY = "twoway"  // + Jiyu -> Comick (vyzaduje scope library:write)
}

object ReaderTheme {
    const val DARK  = "dark"
    const val SEPIA = "sepia"
    const val PAPER = "paper"
}

object ThemeOption {
    const val SYSTEM     = "system"
    const val DARK       = "dark"
    const val LIGHT      = "light"
    const val TRUE_BLACK = "true_black"
}

/**
 * Režim zobrazení hlavní obrazovky Knihovny — nový redesign (hero karta, police,
 * typové filtry) vs. klasický pre-redesign layout (karusely bez typových filtrů).
 */
object LibraryLayoutMode {
    const val MODERN  = "modern"   // výchozí
    const val CLASSIC = "classic"
}

/**
 * Rozložení mřížky zdrojů v Procházet - dřív pevně svázané se stylem aplikace
 * (skleněný = široké řádky/list, původní = 3sloupcová mřížka boxů). AUTO zachovává
 * tohle výchozí chování; LIST/GRID vynutí rozložení v obou stylech (přání uživatele
 * 2026-12-23).
 */
object BrowseSourcesLayout {
    const val AUTO = "auto"   // výchozí - podle stylu aplikace
    const val LIST = "list"
    const val GRID = "grid"
}

/**
 * Akcentová barva appky (přepisuje Accent/AccentLight/AccentDark - viz
 * `ui/theme/Color.kt` a `ACCENT_OPTIONS`). Klíče se nesmí přejmenovat - jsou
 * uložené v preferencích uživatele.
 */
object AccentOption {
    const val VIOLET = "violet"   // výchozí
    const val BLUE   = "blue"
    const val TEAL   = "teal"
    const val GREEN  = "green"
    const val ORANGE = "orange"
    const val PINK   = "pink"
    const val RED    = "red"
    const val AMBER  = "amber"
}

object ReadingDirection {
    const val LTR = "ltr"
    const val RTL = "rtl"
}

/** Hodnoty pro [SettingsRepository.curlStyle] - viz `com.haise.jiyu.ui.reader.CurlStyle`, kam se
 * tenhle string na hraně čtečky převádí. */
object CurlStyleSetting {
    const val CLASSIC = "classic"
    const val ROLL = "roll"
}

object ReadingMode {
    const val MANGA    = "manga"    // horizontální stránky (klasická manga)
    const val WEBTOON  = "webtoon"  // vertikální scroll (manhwa/webtoon)
    const val AUTO     = "auto"     // automatická detekce podle poměru stran
}

object AppMode {
    const val SOURCES = "sources"
    const val COMICK  = "comick"
    /** "Novela" - agregovaný režim pro novelové zdroje (sjednocený katalog napříč
     * všemi NOVEL zdroji, výběr nejlepší kopie titulu - viz NovelResolver). */
    const val NOVEL   = "novel"
    /** "Komiks" - agregovaný režim pro komiksové zdroje (sjednocený katalog napříč
     * všemi COMIC zdroji, výběr nejlepší kopie titulu - viz ComicResolver). */
    const val COMIC   = "comic"
    /** "18+" - agregovaný režim výhradně pro 18+ zdroje (sjednocený katalog napříč
     * aktivními isAdult zdroji bez míchání se SFW katalogem - viz AdultResolver). */
    const val ADULT   = "adult"
}

/** Platné hodnoty pro [SettingsKeys.AGGREGATED_MODES] - všechny režimy kromě SOURCES. */
internal val AGGREGATED_MODE_VALUES = setOf(AppMode.COMICK, AppMode.NOVEL, AppMode.COMIC, AppMode.ADULT)

/** Uložená proxy bez hesla - viz [SettingsRepository.proxy]. [type] je název `ProxyType`. */
data class StoredProxy(val type: String, val host: String, val port: Int, val user: String?)

internal fun encodeDomainOverrides(map: Map<String, String>): String =
    map.entries.joinToString("\n") { "${it.key}\t${it.value}" }

internal fun decodeDomainOverrides(raw: String?): Map<String, String> =
    raw.orEmpty().lineSequence().mapNotNull { line ->
        val i = line.indexOf('\t')
        if (i <= 0 || i == line.length - 1) null else line.substring(0, i) to line.substring(i + 1)
    }.toMap()

/** Prefixy klíčů v [SettingsKeys.TRACKER_HIGH_WATERMARKS] — sdílené mezi koordinátorem a odhlášením jednotlivých trackerů. */
object TrackerWatermarkPrefix {
    const val ANILIST = "anilist:"
    const val MAL = "mal:"
    const val KITSU = "kitsu:"
    const val MANGA_UPDATES = "mu:"
    const val COMICK = "comick:"
}

internal fun decodeTrackerHighWatermarks(raw: String?): Map<String, Int> {
    if (raw.isNullOrBlank()) return emptyMap()
    return try {
        val obj = org.json.JSONObject(raw)
        val out = LinkedHashMap<String, Int>(obj.length())
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.optInt(k, -1)
            if (k.isNotEmpty() && v >= 0) out[k] = v
        }
        out
    } catch (_: Exception) {
        emptyMap()
    }
}

internal fun encodeTrackerHighWatermarks(map: Map<String, Int>): String {
    val obj = org.json.JSONObject()
    for ((k, v) in map) {
        if (k.isNotEmpty() && v >= 0) obj.put(k, v)
    }
    return obj.toString()
}

@Singleton
class SettingsRepository @Inject constructor(
    private val dataStore: DataStore<Preferences>,
) {
    /**
     * Každý zápis do libovolného klíče DataStore (např. časovač čtení nebo CF cache)
     * znovu emituje celý `dataStore.data` snapshot. `distinctUntilChanged()` zajistí,
     * že se odběratelé ostatních nastavení (včetně kořene UI v MainActivity) probudí
     * jen při skutečné změně své hodnoty.
     */
    private fun <T> pref(transform: (Preferences) -> T): Flow<T> =
        dataStore.data.map(transform).distinctUntilChanged()

    val targetLanguage: Flow<String> =
        pref { it[SettingsKeys.TARGET_LANGUAGE] ?: "Czech" }

    /**
     * "Auto" místo napevno zvoleného písma: kdo si appku nainstaloval a otevřel japonskou
     * (korejskou, čínskou) mangu, pouštěl na ni latinkový rozpoznávač. Ten na CJK stránce
     * nenajde nic - naměřeno 0 znaků, viz AutoLanguageOnDeviceTest - takže žádný překlad
     * nevznikl a uživatel dostal prázdný výsledek bez vysvětlení. Pod "Auto" si rozpoznávač
     * appka vybere podle toho, co na stránce doopravdy je (viz resolveAutoLanguage), a běžnou
     * latinkovou stránku vyřeší hned prvním průchodem, takže to nic nestojí navíc.
     */
    val sourceLanguage: Flow<String> =
        pref { it[SettingsKeys.SOURCE_LANGUAGE] ?: "Auto" }

    /**
     * Uživatelský režim překladu zvukových efektů (SFX) — viz
     * [com.haise.jiyu.translate.SfxTranslationMode] (JIYU-94).
     * Výchozí `KEEP_ORIGINAL` zachovává dosavadní chování (SFX zůstává v originále a
     * nezapočítává se jako neúspěch).
     */
    val sfxTranslationMode: Flow<com.haise.jiyu.translate.SfxTranslationMode> =
        pref { com.haise.jiyu.translate.SfxTranslationMode.fromKey(it[SettingsKeys.SFX_TRANSLATION_MODE]) }

    suspend fun setSfxTranslationMode(mode: com.haise.jiyu.translate.SfxTranslationMode) =
        dataStore.edit { it[SettingsKeys.SFX_TRANSLATION_MODE] = mode.key }

    /**
     * Uživatelský režim překladu významového textu přímo v kresbě / ručně kreslených
     * nápisů — viz [com.haise.jiyu.translate.ArtTextTranslationMode] (JIYU-94).
     * Výchozí `TRANSLATE` zachovává dosavadní bezpečné překreslení přes inpaint záplatu
     * (dekorativní logo echo `isArtText` zůstává vždy nedotčené).
     */
    val artTextTranslationMode: Flow<com.haise.jiyu.translate.ArtTextTranslationMode> =
        pref { com.haise.jiyu.translate.ArtTextTranslationMode.fromKey(it[SettingsKeys.ART_TEXT_TRANSLATION_MODE]) }

    suspend fun setArtTextTranslationMode(mode: com.haise.jiyu.translate.ArtTextTranslationMode) =
        dataStore.edit { it[SettingsKeys.ART_TEXT_TRANSLATION_MODE] = mode.key }

    /**
     * Jazyk přeložených kapitol na MangaDexu - jazyk z LanguageMap.displayNames.
     * Výchozí "English" odpovídá dosavadnímu chování (sourceLanguage "Auto" se mapovalo
     * na "en"), ale už ho nemění změna OCR zdrojového jazyka (audit SET-5).
     */
    val mangadexChapterLanguage: Flow<String> =
        pref { it[SettingsKeys.MANGADEX_CHAPTER_LANGUAGE] ?: "English" }

    suspend fun setMangadexChapterLanguage(lang: String) =
        dataStore.edit { it[SettingsKeys.MANGADEX_CHAPTER_LANGUAGE] = lang }

    val theme: Flow<String> =
        pref { it[SettingsKeys.THEME] ?: ThemeOption.SYSTEM }

    /** Akcentová barva - klíč z [AccentOption], neznámá/stará hodnota padne na výchozí fialovou. */
    val themeAccent: Flow<String> =
        pref { it[SettingsKeys.THEME_ACCENT] ?: AccentOption.VIOLET }

    /** Dočasná náhledová barva během tahu hue sliderem ve Vzhledu - přebíjí [themeAccent],
     * dokud se tah nedokončí a hodnota se nezapíše. Jen v paměti: DataStore zápis za
     * každý frame pohybu prstu by byl zbytečně drahý. */
    private val _themeAccentPreview = MutableStateFlow<String?>(null)
    fun setThemeAccentPreview(key: String?) { _themeAccentPreview.value = key }

    /** Akcent pro vykreslení UI - během tahu hue sliderem náhled, jinak persistovaná hodnota. */
    val effectiveThemeAccent: Flow<String> =
        combine(themeAccent, _themeAccentPreview) { saved, preview -> preview ?: saved }.distinctUntilChanged()

    val readingDirection: Flow<String> =
        pref { it[SettingsKeys.READING_DIRECTION] ?: ReadingDirection.LTR }

    val readingMode: Flow<String> =
        pref { it[SettingsKeys.READING_MODE] ?: ReadingMode.MANGA }

    val updateIntervalHours: Flow<Long> =
        pref { it[SettingsKeys.UPDATE_INTERVAL_HOURS] ?: 12L }

    /** ID rozpracovaného self-update stahování v systémovém DownloadManageru, nebo `null`,
     * když žádné neběží - viz [com.haise.jiyu.update.ApkUpdateInstaller]. Persistováno, aby
     * restart appky uprostřed stahování nezpůsobil kolizi (starý běžící DownloadManager
     * záznam by jinak zůstal appce neviditelný a další pokus by pod ním smazal cílový soubor). */
    val pendingUpdateDownloadId: Flow<Long?> =
        pref { it[SettingsKeys.PENDING_UPDATE_DOWNLOAD_ID] }

    suspend fun setPendingUpdateDownloadId(id: Long?) = dataStore.edit {
        if (id == null) it.remove(SettingsKeys.PENDING_UPDATE_DOWNLOAD_ID) else it[SettingsKeys.PENDING_UPDATE_DOWNLOAD_ID] = id
    }

    val tapZonesEnabled: Flow<Boolean> =
        pref { it[SettingsKeys.TAP_ZONES_ENABLED] ?: true }

    val webtoonScrollSpeed: Flow<Float> =
        pref { it[SettingsKeys.WEBTOON_SCROLL_SPEED] ?: 1.0f }

    val readerTextScale: Flow<Float> =
        pref { it[SettingsKeys.READER_TEXT_SCALE] ?: 1f }

    val readerColorFilter: Flow<String> =
        pref { it[SettingsKeys.READER_COLOR_FILTER] ?: "" }

    suspend fun setReaderColorFilter(serialized: String) =
        dataStore.edit { it[SettingsKeys.READER_COLOR_FILTER] = serialized }

    val mangaColorFilterOverrides: Flow<Map<String, String>> =
        pref { decodeKeyValueOverrides(it[SettingsKeys.MANGA_COLOR_FILTER_OVERRIDES].orEmpty()) }

    suspend fun setMangaColorFilterOverride(mangaId: String, serialized: String?) = dataStore.edit { prefs ->
        val updated = decodeKeyValueOverrides(prefs[SettingsKeys.MANGA_COLOR_FILTER_OVERRIDES].orEmpty()).toMutableMap()
        if (serialized.isNullOrBlank()) updated.remove(mangaId) else updated[mangaId] = serialized
        if (updated.isEmpty()) prefs.remove(SettingsKeys.MANGA_COLOR_FILTER_OVERRIDES)
        else prefs[SettingsKeys.MANGA_COLOR_FILTER_OVERRIDES] = encodeKeyValueOverrides(updated)
    }

    val autoScrollSpeed: Flow<Float> =
        pref { (it[SettingsKeys.AUTO_SCROLL_SPEED] ?: 1.0f).coerceIn(0.25f, 3.0f) }

    suspend fun setAutoScrollSpeed(speed: Float) =
        dataStore.edit { it[SettingsKeys.AUTO_SCROLL_SPEED] = speed.coerceIn(0.25f, 3.0f) }

    val autoScrollPageIntervalSec: Flow<Int> =
        pref { (it[SettingsKeys.AUTO_SCROLL_PAGE_INTERVAL_SEC] ?: 6).coerceIn(2, 30) }

    suspend fun setAutoScrollPageIntervalSec(seconds: Int) =
        dataStore.edit { it[SettingsKeys.AUTO_SCROLL_PAGE_INTERVAL_SEC] = seconds.coerceIn(2, 30) }

    val longTapZoneGrid: Flow<String> =
        pref { it[SettingsKeys.LONG_TAP_ZONE_GRID] ?: "" }

    suspend fun setLongTapZoneGrid(serialized: String) =
        dataStore.edit { it[SettingsKeys.LONG_TAP_ZONE_GRID] = serialized }

    val doublePageSpread: Flow<Boolean> =
        pref { it[SettingsKeys.DOUBLE_PAGE_SPREAD] ?: false }

    val autoDeleteRead: Flow<Boolean> =
        pref { it[SettingsKeys.AUTO_DELETE_READ] ?: false }

    val autoDeleteDelayDays: Flow<Int> =
        pref { it[SettingsKeys.AUTO_DELETE_DELAY_DAYS] ?: 0 }

    suspend fun setAutoDeleteRead(enabled: Boolean) =
        dataStore.edit { it[SettingsKeys.AUTO_DELETE_READ] = enabled }

    suspend fun setAutoDeleteDelayDays(days: Int) =
        dataStore.edit { it[SettingsKeys.AUTO_DELETE_DELAY_DAYS] = days }

    /**
     * Explicitní opt-out automatické obnovy překladu kapitoly (A1.4). Zapisuje se JEN
     * když uživatel překlad v čtečce vědomě vypnul - samotná existence cache překladu je
     * pozitivní důkaz záměru (uživatel ho někdy zapnul), takže pozitivní stav se neukládá.
     * Při `false` se klíč rovnou smaže, ať úložiště neroste.
     */
    suspend fun setChapterTranslateDisabled(chapterId: String, disabled: Boolean) =
        dataStore.edit {
            val key = booleanPreferencesKey("chapter_translate_disabled_" + chapterId)
            if (disabled) it[key] = true else it.remove(key)
        }

    suspend fun isChapterTranslateDisabled(chapterId: String): Boolean =
        pref {
            it[booleanPreferencesKey("chapter_translate_disabled_" + chapterId)] ?: false
        }.first()

    suspend fun setTargetLanguage(lang: String) =
        dataStore.edit { it[SettingsKeys.TARGET_LANGUAGE] = lang }

    suspend fun setSourceLanguage(lang: String) =
        dataStore.edit { it[SettingsKeys.SOURCE_LANGUAGE] = lang }

    suspend fun setTheme(theme: String) =
        dataStore.edit { it[SettingsKeys.THEME] = theme }

    suspend fun setThemeAccent(accent: String) =
        dataStore.edit { it[SettingsKeys.THEME_ACCENT] = accent }

    /** UI font cele appky (JIYU-117) - klic z [com.haise.jiyu.ui.theme.UiFont],
     * neznama/stara hodnota pada na vychozi pri cteni v UI vrstve. */
    val uiFont: Flow<String> =
        pref { it[SettingsKeys.UI_FONT] ?: com.haise.jiyu.ui.theme.UiFont.DEFAULT.key }

    suspend fun setUiFont(fontKey: String) =
        dataStore.edit { it[SettingsKeys.UI_FONT] = fontKey }

    /** Skalovani velikosti pisma celeho UI (JIYU-121) - nasobi systemovy fontScale,
     * 1.0 = vychozí. Rozsah presetu 0.85-1.3 - pristupnostni volba, ne libovolny slider. */
    val uiFontScale: Flow<Float> =
        pref { it[SettingsKeys.UI_FONT_SCALE] ?: 1.0f }

    suspend fun setUiFontScale(scale: Float) =
        dataStore.edit { it[SettingsKeys.UI_FONT_SCALE] = scale }

    /** Font noveloveho cteni (JIYU-123) - NEZAVISLY na UI fontu. Vyber Dota pro UI
     * nesmi prepsat citelnost dlouheho textu; "system" = dedicnost theme (vychozi). */
    val novelFont: Flow<String> =
        pref { it[SettingsKeys.NOVEL_FONT] ?: com.haise.jiyu.ui.theme.UiFont.SYSTEM.key }

    suspend fun setNovelFont(fontKey: String) =
        dataStore.edit { it[SettingsKeys.NOVEL_FONT] = fontKey }

    /** Velikost písma, řádkování a pozadí nastavené přímo v novelové čtečce. */
    val novelAppearance: Flow<NovelAppearance> = pref { prefs ->
        val default = NovelAppearance()
        NovelAppearance(
            fontSize = prefs[SettingsKeys.NOVEL_FONT_SIZE] ?: default.fontSize,
            lineSpacing = prefs[SettingsKeys.NOVEL_LINE_SPACING] ?: default.lineSpacing,
            background = prefs[SettingsKeys.NOVEL_BACKGROUND] ?: default.background,
        )
    }

    suspend fun setNovelAppearance(appearance: NovelAppearance) = dataStore.edit {
        it[SettingsKeys.NOVEL_FONT_SIZE] = appearance.fontSize
        it[SettingsKeys.NOVEL_LINE_SPACING] = appearance.lineSpacing
        it[SettingsKeys.NOVEL_BACKGROUND] = appearance.background
    }

    val glassStyle: Flow<Boolean> = pref { it[SettingsKeys.GLASS_STYLE] ?: true }

    /** Styl docku - viz SettingsKeys.DOCK_STYLE. Vychozi "auto" = sleduje styl stranky. */
    val dockStyle: Flow<String> = pref { it[SettingsKeys.DOCK_STYLE] ?: DockStyle.AUTO }

    suspend fun setDockStyle(style: String) =
        dataStore.edit { it[SettingsKeys.DOCK_STYLE] = style }

    /**
     * Globální výchozí styl aplikace. Zápis je zároveň "sjednotit vše" - ruší per-page
     * přepisy z tužky v hlavičkách, jinak by globální přepínač na přepsaných stránkách
     * zdánlivě nefungoval a uživatel by nechápal proč.
     */
    suspend fun setGlassStyle(enabled: Boolean) =
        dataStore.edit { prefs ->
            prefs[SettingsKeys.GLASS_STYLE] = enabled
            StylePages.ALL.forEach { prefs.remove(SettingsKeys.glassPageKey(it)) }
        }

    /** Přepisy všech stránek najednou jako mapa page -> glass (jen stránky s přepisem). */
    val glassPageOverrides: Flow<Map<String, Boolean>> = pref { prefs ->
        StylePages.ALL.mapNotNull { page ->
            prefs[SettingsKeys.glassPageKey(page)]?.let { page to it }
        }.toMap()
    }

    suspend fun setGlassPageOverride(page: String, glass: Boolean) =
        dataStore.edit { it[SettingsKeys.glassPageKey(page)] = glass }

    /** Zruší per-page přepis - stránka se vrátí k následování globálního výchozího. */
    suspend fun clearGlassPageOverride(page: String) =
        dataStore.edit { it.remove(SettingsKeys.glassPageKey(page)) }

    /** Font nadpisu (JIYU-123) - SYSTEM sdili UI font. */
    val headingFont: Flow<String> =
        pref { prefs ->
            // Vychozi je vzdy SYSTEM = sdilen UI font. Drivejsi default podmineny glass
            // stylem (glass -> Doto) znamenal, ze prepnuti globalniho fontu nadpisy
            // nepreplo - uzivatel hlasil jako bug ("prepnu z Dota na System a titulky/
            // headings zustanou v Dotu"). Nezavisly font nadpisu zustava jako explicitni
            // opt-in volba v nastaveni; implicitne musi globalni font platit pro cele UI.
            prefs[SettingsKeys.HEADING_FONT] ?: com.haise.jiyu.ui.theme.UiFont.SYSTEM.key
        }

    suspend fun setHeadingFont(fontKey: String) =
        dataStore.edit { it[SettingsKeys.HEADING_FONT] = fontKey }

    /** Metadata importovanych UI fontu jako JSON pole (JIYU-122) - vlastni je
     *  ImportedFontStore, zde jen perzistence. */
    val importedFontsJson: Flow<String> =
        pref { it[SettingsKeys.IMPORTED_FONTS] ?: "" }

    suspend fun setImportedFontsJson(json: String) =
        dataStore.edit { it[SettingsKeys.IMPORTED_FONTS] = json }

    suspend fun setReadingDirection(dir: String) =
        dataStore.edit { it[SettingsKeys.READING_DIRECTION] = dir }

    suspend fun setReadingMode(mode: String) =
        dataStore.edit { it[SettingsKeys.READING_MODE] = mode }

    suspend fun setUpdateIntervalHours(hours: Long) =
        dataStore.edit { it[SettingsKeys.UPDATE_INTERVAL_HOURS] = hours }

    suspend fun setTapZonesEnabled(enabled: Boolean) =
        dataStore.edit { it[SettingsKeys.TAP_ZONES_ENABLED] = enabled }

    suspend fun setWebtoonScrollSpeed(speed: Float) =
        dataStore.edit { it[SettingsKeys.WEBTOON_SCROLL_SPEED] = speed }

    suspend fun setReaderTextScale(scale: Float) =
        dataStore.edit { it[SettingsKeys.READER_TEXT_SCALE] = scale }

    suspend fun setDoublePageSpread(enabled: Boolean) =
        dataStore.edit { it[SettingsKeys.DOUBLE_PAGE_SPREAD] = enabled }

    val totalReadingTimeMs: Flow<Long> =
        pref { it[SettingsKeys.TOTAL_READING_TIME] ?: 0L }

    suspend fun addReadingTime(deltaMs: Long) =
        dataStore.edit { prefs ->
            prefs[SettingsKeys.TOTAL_READING_TIME] = (prefs[SettingsKeys.TOTAL_READING_TIME] ?: 0L) + deltaMs
            val today = java.time.LocalDate.now().toString()
            val storedDay = prefs[SettingsKeys.DAILY_READING_DAY]
            val previousToday = if (storedDay == today) prefs[SettingsKeys.DAILY_READING_TIME] ?: 0L else 0L
            prefs[SettingsKeys.DAILY_READING_DAY] = today
            prefs[SettingsKeys.DAILY_READING_TIME] = previousToday + deltaMs
        }

    /** Minuty přečtené dnes (resetuje se automaticky při první aktivitě dalšího dne). */
    val todayReadingTimeMs: Flow<Long> = pref { prefs ->
        val today = java.time.LocalDate.now().toString()
        if (prefs[SettingsKeys.DAILY_READING_DAY] == today) prefs[SettingsKeys.DAILY_READING_TIME] ?: 0L else 0L
    }

    val aniListIdMap: Flow<String>  = pref { it[SettingsKeys.ANILIST_ID_MAP] ?: "{}" }

    suspend fun saveAniListIdMap(json: String) = dataStore.edit { it[SettingsKeys.ANILIST_ID_MAP] = json }

    private val _trackerWatermarksResetVersion = java.util.concurrent.atomic.AtomicLong(0L)

    /** Monotónně roste při každém vymazání tracker watermarků (odhlášení / přepnutí účtu / odpojení titulu). */
    fun trackerWatermarksResetVersion(): Long = _trackerWatermarksResetVersion.get()

    val trackerHighWatermarks: Flow<Map<String, Int>> =
        pref { decodeTrackerHighWatermarks(it[SettingsKeys.TRACKER_HIGH_WATERMARKS]) }

    suspend fun getTrackerHighWatermarks(): Map<String, Int> = trackerHighWatermarks.first()

    /**
     * Atomicky uloží potvrzený postup do DataStore (jen když je vyšší než dosud uložený).
     * Pokud mezitím došlo k resetu účtu ([expectedResetVersion] se už neshoduje), zápis se
     * zahodí, aby dobíhající push starého účtu nezanesl watermark do nového účtu.
     */
    suspend fun recordTrackerHighWatermark(
        key: String,
        value: Int,
        expectedResetVersion: Long? = null,
    ) {
        if (key.isEmpty() || value < 0) return
        dataStore.edit { prefs ->
            if (expectedResetVersion != null && _trackerWatermarksResetVersion.get() != expectedResetVersion) {
                return@edit
            }
            val current = decodeTrackerHighWatermarks(prefs[SettingsKeys.TRACKER_HIGH_WATERMARKS])
            val existing = current[key]
            if (existing != null && value <= existing) return@edit
            prefs[SettingsKeys.TRACKER_HIGH_WATERMARKS] = encodeTrackerHighWatermarks(current + (key to value))
        }
    }

    /** Vymaže uložené high-watermarky pro jeden tracker (např. při odhlášení nebo změně účtu). */
    suspend fun clearTrackerHighWatermarksForPrefix(prefix: String) {
        dataStore.edit { prefs ->
            _trackerWatermarksResetVersion.incrementAndGet()
            val updated = decodeTrackerHighWatermarks(prefs[SettingsKeys.TRACKER_HIGH_WATERMARKS])
                .filterKeys { !it.startsWith(prefix) }
            if (updated.isEmpty()) prefs.remove(SettingsKeys.TRACKER_HIGH_WATERMARKS)
            else prefs[SettingsKeys.TRACKER_HIGH_WATERMARKS] = encodeTrackerHighWatermarks(updated)
        }
    }

    /** Vymaže high-watermark pro jeden konkrétní klíč (např. při ručním přepojení titulu na tracker). */
    suspend fun clearTrackerHighWatermark(key: String) {
        dataStore.edit { prefs ->
            _trackerWatermarksResetVersion.incrementAndGet()
            val updated = decodeTrackerHighWatermarks(prefs[SettingsKeys.TRACKER_HIGH_WATERMARKS]) - key
            if (updated.isEmpty()) prefs.remove(SettingsKeys.TRACKER_HIGH_WATERMARKS)
            else prefs[SettingsKeys.TRACKER_HIGH_WATERMARKS] = encodeTrackerHighWatermarks(updated)
        }
    }

    val fullscreenEnabled: Flow<Boolean> =
        pref { it[SettingsKeys.FULLSCREEN_ENABLED] ?: true }

    val readerTheme: Flow<String> =
        pref { it[SettingsKeys.READER_THEME] ?: ReaderTheme.DARK }

    suspend fun setFullscreenEnabled(enabled: Boolean) =
        dataStore.edit { it[SettingsKeys.FULLSCREEN_ENABLED] = enabled }

    suspend fun setReaderTheme(theme: String) =
        dataStore.edit { it[SettingsKeys.READER_THEME] = theme }

    suspend fun setReaderThemeWithOled(theme: String, oled: Boolean) =
        dataStore.edit {
            it[SettingsKeys.READER_THEME] = theme
            it[SettingsKeys.OLED_MODE] = oled
        }

    val oledMode: Flow<Boolean> =
        pref { it[SettingsKeys.OLED_MODE] ?: false }

    suspend fun setOledMode(enabled: Boolean) =
        dataStore.edit { it[SettingsKeys.OLED_MODE] = enabled }

    val readingStreak: Flow<Int> =
        pref { it[SettingsKeys.READING_STREAK_DAYS] ?: 0 }

    val lastReadDate: Flow<String> =
        pref { it[SettingsKeys.LAST_READ_DATE] ?: "" }

    val customCss: Flow<String> =
        pref { it[SettingsKeys.CUSTOM_CSS] ?: "" }

    /**
     * URL fontu, který si uživatel nahrál pro bubliny v čtečce (viz
     * [com.haise.jiyu.translate.CustomFontRepository]) - prázdné/chybějící = žádný, render
     * zůstává na vestavěné sadě Comic Neue/Exo2. Uloží se AŽ PO úspěšném stažení a ověření
     * (viz [com.haise.jiyu.translate.CustomFontRepository.downloadAndApply]), takže tenhle
     * flow nikdy neukazuje na URL, pro kterou appka nemá stažený, použitelný soubor.
     */
    val customFontUrl: Flow<String> =
        pref { it[SettingsKeys.CUSTOM_FONT_URL] ?: "" }

    suspend fun setCustomFontUrl(url: String) =
        dataStore.edit { it[SettingsKeys.CUSTOM_FONT_URL] = url }

    /**
     * Volitelný vlastní ("bring your own key") LLM endpoint jako poslední záloha PŘED
     * on-device ML Kit (viz [com.haise.jiyu.translate.ByokTranslateClient], item 14). Samotný
     * API klíč tady NENÍ - ten žije v [com.haise.jiyu.security.SecureCredentialStore]
     * (šifrovaně přes Android Keystore), tohle jsou jen netajné konfigurační hodnoty.
     */
    val byokEnabled: Flow<Boolean> =
        pref { it[SettingsKeys.BYOK_ENABLED] ?: false }
    val byokBaseUrl: Flow<String> =
        pref { it[SettingsKeys.BYOK_BASE_URL] ?: "" }
    val byokModel: Flow<String> =
        pref { it[SettingsKeys.BYOK_MODEL] ?: "" }

    suspend fun setByokEnabled(enabled: Boolean) =
        dataStore.edit { it[SettingsKeys.BYOK_ENABLED] = enabled }
    suspend fun setByokBaseUrl(url: String) =
        dataStore.edit { it[SettingsKeys.BYOK_BASE_URL] = url }
    suspend fun setByokModel(model: String) =
        dataStore.edit { it[SettingsKeys.BYOK_MODEL] = model }

    suspend fun setCustomCss(css: String) =
        dataStore.edit { it[SettingsKeys.CUSTOM_CSS] = css }

    val pageScale: Flow<String> =
        pref { it[SettingsKeys.PAGE_SCALE] ?: "fit_width" }

    suspend fun setPageScale(scale: String) =
        dataStore.edit { it[SettingsKeys.PAGE_SCALE] = scale }

    val autoBackupEnabled: Flow<Boolean> =
        pref { it[SettingsKeys.AUTO_BACKUP_ENABLED] ?: false }

    suspend fun setAutoBackupEnabled(enabled: Boolean) =
        dataStore.edit { it[SettingsKeys.AUTO_BACKUP_ENABLED] = enabled }

    val autoNextChapter: Flow<Boolean> =
        pref { it[SettingsKeys.AUTO_NEXT_CHAPTER] ?: false }

    suspend fun setAutoNextChapter(enabled: Boolean) =
        dataStore.edit { it[SettingsKeys.AUTO_NEXT_CHAPTER] = enabled }

    /**
     * Výchozí false - ve webtoon (svislém) čtecím režimu appka místo přepnutí na další kapitolu
     * po dočtení jen nenápadně přilepí její stránky pod tu aktuální, takže scroll pokračuje
     * plynule dál (viz WebtoonReader/ReaderViewModel.appendNextChapterSegment).
     */
    val infiniteScrollEnabled: Flow<Boolean> =
        pref { it[SettingsKeys.INFINITE_SCROLL_ENABLED] ?: false }

    suspend fun setInfiniteScrollEnabled(enabled: Boolean) =
        dataStore.edit { it[SettingsKeys.INFINITE_SCROLL_ENABLED] = enabled }

    /** Výchozí true - warmuje Room cache pro další kapitolu light novel na pozadí, viz ReaderViewModel.preloadNextNovelChapter. */
    val preloadNextNovelChapter: Flow<Boolean> =
        pref { it[SettingsKeys.PRELOAD_NEXT_NOVEL_CHAPTER] ?: true }

    suspend fun setPreloadNextNovelChapter(enabled: Boolean) =
        dataStore.edit { it[SettingsKeys.PRELOAD_NEXT_NOVEL_CHAPTER] = enabled }

    /**
     * Výchozí true - warmuje Room cache pro další kapitolu manga/manhwa/manhua na pozadí
     * (viz ReaderViewModel.preloadNextChapterMangaTranslation). Na rozdíl od novely (jen text)
     * tohle stáhne CELOU další kapitolu obrázků + OCR na zařízení, proto je to samostatný
     * přepínač od [preloadNextNovelChapter], ne stejný.
     */
    val preloadNextChapterManga: Flow<Boolean> =
        pref { it[SettingsKeys.PRELOAD_NEXT_CHAPTER_MANGA] ?: true }

    suspend fun setPreloadNextChapterManga(enabled: Boolean) =
        dataStore.edit { it[SettingsKeys.PRELOAD_NEXT_CHAPTER_MANGA] = enabled }

    /** Výchozí true (jen WiFi) - vypnutím jde přednačítání povolit i na mobilních datech. */
    val preloadNextChapterWifiOnly: Flow<Boolean> =
        pref { it[SettingsKeys.PRELOAD_NEXT_CHAPTER_WIFI_ONLY] ?: true }

    suspend fun setPreloadNextChapterWifiOnly(enabled: Boolean) =
        dataStore.edit { it[SettingsKeys.PRELOAD_NEXT_CHAPTER_WIFI_ONLY] = enabled }

    /**
     * true od okamžiku, kdy uživatel poprvé spustil AI překlad - gate pro reader-open
     * prefetch RapidOCR rescue modelu (21MB): bez příznaku by se model stahoval i
     * čtenářům, kteří překlad nikdy nezapnou a data přišla nazmar. Nastavuje se v
     * ReaderViewModel při startu překladu, nikdy se neresetuje (jednorázový signál).
     */
    val hasUsedTranslation: Flow<Boolean> =
        pref { it[SettingsKeys.HAS_USED_TRANSLATION] ?: false }

    suspend fun setHasUsedTranslation() =
        dataStore.edit { it[SettingsKeys.HAS_USED_TRANSLATION] = true }

    // ── Oblíbené zdroje (Procházet) ───────────────────────────────────────────
    // MangaSource je rozhraní za natvrdo zapsanými singletony (ne Room entita), takže
    // "oblíbenost" žije jen jako množina ID v DataStore, ne jako pole na samotném zdroji.
    val favoriteSourceIds: Flow<Set<String>> =
        pref { it[SettingsKeys.FAVORITE_SOURCE_IDS] ?: emptySet() }

    val hiddenSourceIds: Flow<Set<String>> =
        pref { it[SettingsKeys.HIDDEN_SOURCE_IDS] ?: emptySet() }

    suspend fun setSourceHidden(sourceId: String, hidden: Boolean) = dataStore.edit { prefs ->
        val current = prefs[SettingsKeys.HIDDEN_SOURCE_IDS] ?: emptySet()
        prefs[SettingsKeys.HIDDEN_SOURCE_IDS] = if (hidden) current + sourceId else current - sourceId
    }

    suspend fun setHiddenSourceIds(ids: Set<String>) = dataStore.edit { prefs ->
        prefs[SettingsKeys.HIDDEN_SOURCE_IDS] = ids
    }

    suspend fun clearHiddenSources() = dataStore.edit { prefs ->
        prefs[SettingsKeys.HIDDEN_SOURCE_IDS] = emptySet()
    }

    val savedFilterPresetsRaw: Flow<String> =
        pref { it[SettingsKeys.SAVED_FILTER_PRESETS] ?: "" }

    suspend fun setSavedFilterPresetsRaw(json: String) = dataStore.edit { prefs ->
        prefs[SettingsKeys.SAVED_FILTER_PRESETS] = json
    }

    /**
     * ID titulů odebraných z knihovny na tomhle zařízení, o kterých cloud zatím neví - sync z nich
     * při dalším pushi udělá "náhrobky" (in_library=false), aby se odebrání šířilo mezi zařízeními
     * a pull odebraný titul zase nevrátil (viz SyncRepository).
     */
    // Polozky se interne ukladaji jako "id|removedAtMs" - cas odebrani je potreba pro
    // LWW na cloudu (drive se jako updatedAt posilal cas PUSH, takze nahrobek odeslany
    // pozde prepsal i legitimni novejsi re-add z jineho zarizeni - audit). Stare polozky
    // bez "|" se ctou jako id s timestamp 0.
    val pendingRemovedMangaIds: Flow<Set<String>> =
        pref { prefs ->
            (prefs[SettingsKeys.PENDING_REMOVED_MANGA_IDS] ?: emptySet())
                .mapTo(HashSet()) { it.substringBefore('|') }
        }

    /** mangaId -> cas odebrani (ms). Polozky stareho formatu (bez "|") maji ts 0. */
    val pendingRemovedMangaTimestamps: Flow<Map<String, Long>> =
        pref { prefs ->
            (prefs[SettingsKeys.PENDING_REMOVED_MANGA_IDS] ?: emptySet())
                .associate { raw ->
                    val id = raw.substringBefore('|')
                    id to (raw.substringAfter('|', "").toLongOrNull() ?: 0L)
                }
        }

    /** Id účtu, kterému patří lokální knihovna - viz [com.haise.jiyu.sync.decideOwnership]. */
    val localDataOwnerId: Flow<String?> = pref { it[SettingsKeys.LOCAL_DATA_OWNER_ID] }

    suspend fun setLocalDataOwnerId(userId: String) = dataStore.edit { it[SettingsKeys.LOCAL_DATA_OWNER_ID] = userId }

    /**
     * Čas (ms) posledního úspěšného odeslání kapitol do cloudu - další push posílá jen kapitoly změněné od té doby
     * (viz SyncRepository.pushToCloud). 0 = ještě nic neodesláno, pošle se všechno.
     */
    val syncLastChapterPushAt: Flow<Long> = pref { it[SettingsKeys.SYNC_LAST_CHAPTER_PUSH_AT] ?: 0L }

    suspend fun setSyncLastChapterPushAt(millis: Long) = dataStore.edit { it[SettingsKeys.SYNC_LAST_CHAPTER_PUSH_AT] = millis }

    /** Server-side monotonic sequence high-watermark pro delta pull `manga_sync` (audit DATA-04). */
    val syncLastMangaPullSeq: Flow<Long> = pref { it[SettingsKeys.SYNC_LAST_MANGA_PULL_SEQ] ?: 0L }

    /** Server-side monotonic sequence high-watermark pro delta pull `chapter_sync` (audit DATA-04). */
    val syncLastChapterPullSeq: Flow<Long> = pref { it[SettingsKeys.SYNC_LAST_CHAPTER_PULL_SEQ] ?: 0L }

    /**
     * ID mang v knihovně, pro které cloud doručil řádky `chapter_sync` dřív, než lokální DB
     * měla jejich kapitoly (čerstvé zařízení) — při dalším syncu po stažení kapitol se dotáhnou
     * cíleně přes `sync_pull_chapters_for_manga` místo plného pullu celé knihovny (DATA-04).
     */
    val syncPendingChapterMangaIds: Flow<Set<String>> =
        pref { it[SettingsKeys.SYNC_PENDING_CHAPTER_MANGA_IDS] ?: emptySet() }

    /** Atomicky uloží oba delta-pull watermarky i odložené backfill mangy po kompletním pullu. */
    suspend fun updateSyncPullState(mangaSeq: Long, chapterSeq: Long, pendingChapterMangaIds: Set<String>) =
        dataStore.edit { prefs ->
            prefs[SettingsKeys.SYNC_LAST_MANGA_PULL_SEQ] = mangaSeq
            prefs[SettingsKeys.SYNC_LAST_CHAPTER_PULL_SEQ] = chapterSeq
            prefs[SettingsKeys.SYNC_PENDING_CHAPTER_MANGA_IDS] = pendingChapterMangaIds
        }

    /** Vynuluje delta-pull stav (odhlášení, převzetí / výměna účtu). */
    suspend fun resetSyncPullState() = updateSyncPullState(0L, 0L, emptySet())

    /**
     * Stabilní identita TOHOTO zařízení pro deterministický tie-break synchronizace
     * (JIYU-05) - generuje se jednou a drží napříč syncy; dvě zařízení se rozhodují
     * podle (updatedAt, writerId) lexikograficky, takže i milisekundově shodné zápisy
     * konvergují ke stejnému stavu. Není to tajné ani uživatelské id - jen losovací mince.
     */
    val syncWriterId: Flow<String?> = pref { it[SettingsKeys.SYNC_WRITER_ID] }

    suspend fun getOrCreateSyncWriterId(): String {
        var existing: String? = null
        dataStore.edit { prefs ->
            existing = prefs[SettingsKeys.SYNC_WRITER_ID]
            if (existing == null) {
                val created = java.util.UUID.randomUUID().toString()
                prefs[SettingsKeys.SYNC_WRITER_ID] = created
                existing = created
            }
        }
        return existing ?: error("sync writer id se nepodařilo zapsat")
    }

    suspend fun addPendingRemovedMangaId(mangaId: String) = dataStore.edit { prefs ->
        val cleaned = (prefs[SettingsKeys.PENDING_REMOVED_MANGA_IDS] ?: emptySet())
            .filterNot { it.substringBefore('|') == mangaId }.toSet()
        prefs[SettingsKeys.PENDING_REMOVED_MANGA_IDS] = cleaned + "$mangaId|${System.currentTimeMillis()}"
    }

    suspend fun clearPendingRemovedMangaIds(mangaIds: Set<String>) = dataStore.edit { prefs ->
        prefs[SettingsKeys.PENDING_REMOVED_MANGA_IDS] = (prefs[SettingsKeys.PENDING_REMOVED_MANGA_IDS] ?: emptySet())
            .filterNot { it.substringBefore('|') in mangaIds }.toSet()
    }

    suspend fun toggleFavoriteSource(sourceId: String) = dataStore.edit { prefs ->
        val current = prefs[SettingsKeys.FAVORITE_SOURCE_IDS] ?: emptySet()
        prefs[SettingsKeys.FAVORITE_SOURCE_IDS] = if (sourceId in current) current - sourceId else current + sourceId
    }

    // ── ComicK Aktualizace - Preferences (uzivatelsky pozadavek, podle ComicK
    // vlastniho "Preferences" panelu) ─────────────────────────────────────────
    // Jen 3 sekce, ktere jsou skutecne filtrovatelne datu, ktere API vraci (Type,
    // Demographic, Mature Content) - "Display comics in my list" a "countdown
    // timers" jsou vazane na ComicK ucet/premium funkce, ktere appka nema.
    // ComicKovo /chapter API tyhle parametry v query stringu tise ignoruje (overeno
    // zive - jen content_rating tam skutecne filtruje), takze se filtruje az po
    // strane appky nad jiz stazenou strankou, viz ComicKSource.getUpdates.

    /** "jp"/"kr"/"cn"/"others" - vychozi vsechny (nic se needilo). */
    val comickUpdatesCountries: Flow<Set<String>> =
        pref { it[SettingsKeys.COMICK_UPD_COUNTRIES] ?: setOf("jp", "kr", "cn", "others") }

    suspend fun setComickUpdatesCountries(values: Set<String>) =
        dataStore.edit { it[SettingsKeys.COMICK_UPD_COUNTRIES] = values }

    /** "0".."4" (0 = bez demografie) - vychozi vsechny. */
    val comickUpdatesDemographics: Flow<Set<String>> =
        pref { it[SettingsKeys.COMICK_UPD_DEMOGRAPHICS] ?: setOf("0", "1", "2", "3", "4") }

    suspend fun setComickUpdatesDemographics(values: Set<String>) =
        dataStore.edit { it[SettingsKeys.COMICK_UPD_DEMOGRAPHICS] = values }

    /**
     * Podmnozina {"suggestive","violence","adult"} - narozdil od Type/Demographic tohle
     * NENI filtr, co skryva "safe" obsah (ten se ukazuje vzdy) - jsou to opt-in prepinace
     * PRIDAVAJICI dospelejsi obsah navic, presne jak to ma ComicK. Vychozi prazdne (nic
     * navic), aby appka nezacala nekomu bez varovani ukazovat 18+ obsah v Aktualizacich.
     */
    val comickUpdatesMatureFlags: Flow<Set<String>> =
        pref { it[SettingsKeys.COMICK_UPD_MATURE] ?: emptySet() }

    suspend fun setComickUpdatesMatureFlags(values: Set<String>) =
        dataStore.edit { it[SettingsKeys.COMICK_UPD_MATURE] = values }

    val appMode: Flow<String> =
        pref { it[SettingsKeys.APP_MODE] ?: AppMode.SOURCES }

    /**
     * Povolené agregované režimy - viz [SettingsKeys.AGGREGATED_MODES]. Hodnoty mimo
     * {comick, novel, comic} se zahazují (klíč uživatel nemůže upravit jinak než
     * přes toggly, ale ochrana proti ručně posraným datům / starším verzím).
     */
    val aggregatedModes: Flow<Set<String>> =
        pref { prefs ->
            val stored = prefs[SettingsKeys.AGGREGATED_MODES]
            if (stored != null) {
                stored.filter { it != AppMode.SOURCES && it in AGGREGATED_MODE_VALUES }.toSet()
            } else {
                prefs[SettingsKeys.APP_MODE]
                    ?.takeIf { it != AppMode.SOURCES }
                    ?.let(::setOf)
                    ?: emptySet()
            }
        }

    suspend fun setAppMode(mode: String) =
        dataStore.edit { prefs ->
            prefs[SettingsKeys.APP_MODE] = mode
            // Aktivní agregovaný režim musí být zároveň povolený - přímé přepnutí
            // z BrowseModeSheetu ho proto doplní i do ještě nevytvořené sady. Samotná
            // viditelnost 18+ řádku dál řídí potvrzení věku v MainScreen.
            if (mode != AppMode.SOURCES) {
                val existing = prefs[SettingsKeys.AGGREGATED_MODES] ?: emptySet()
                if (mode !in existing) prefs[SettingsKeys.AGGREGATED_MODES] = existing + mode
            }
        }

    /**
     * Toggle v nastavení zdrojů. Zapnutí režim rovnou aktivuje ("zapnout ComicK"
     * intuitivně znamená "chci ho používat"); vypnutí aktivního režimu padne zpět
     * na klasické zdroje. Přepínání mezi povolenými pak řeší long-press sheet na
     * záložce Procházet.
     */
    suspend fun setAggregatedModeEnabled(mode: String, enabled: Boolean) {
        if (mode == AppMode.SOURCES || mode !in AGGREGATED_MODE_VALUES) return
        dataStore.edit { prefs ->
            val current = prefs[SettingsKeys.AGGREGATED_MODES]
                ?: prefs[SettingsKeys.APP_MODE]
                    ?.takeIf { it != AppMode.SOURCES }
                    ?.let(::setOf)
                ?: emptySet()
            prefs[SettingsKeys.AGGREGATED_MODES] = if (enabled) current + mode else current - mode
            val active = prefs[SettingsKeys.APP_MODE] ?: AppMode.SOURCES
            if (enabled) {
                prefs[SettingsKeys.APP_MODE] = mode
            } else if (active == mode) {
                prefs[SettingsKeys.APP_MODE] = AppMode.SOURCES
            }
        }
    }

    /**
     * Výchozí true - zdroje s [com.haise.jiyu.source.MangaSource.isAdult] byly přidané na
     * výslovné přání uživatele, takže výchozí stav je "vidět". Vypnutím zmizí ze SEZNAMU
     * zdrojů (Procházet, GlobalSearch) - viz SourceManager.observeAll/getAll - ale getById()
     * zůstává nefiltrované, takže už přidaná manga/kapitoly z adult zdroje se dál dají číst,
     * i když se zdroj skryje z objevování.
     */
    // Výchozí hodnota je od 2026-08-02 false, dřív true. Zdroje pro dospělé (nhentai, hitomi)
    // se tak nabízely rovnou po instalaci, bez jediné otázky. Odemyká je teď potvrzený věk
    // v onboardingu (viz [isAdult]) a přepínač jde kdykoli vypnout v Nastavení.
    // Když si uživatel viditelnost nikdy VÝSLOVNĚ nenastavil, řídí se potvrzeným věkem.
    //
    // Není to kosmetika, opravuje to už rozbité instalace: kdo měl potvrzenou plnoletost
    // z dřívějška a klíč SHOW_ADULT_SOURCES nikdy nezapsaný, dostal po překlopení výchozí
    // hodnoty na false schované zdroje bez jakéhokoli vysvětlení - a samotná oprava
    // přepínače (viz [setAdultConfirmed]) by mu nepomohla, dokud by na něj nesáhl.
    //
    // Čte se chybějící klíč, ne hodnota false: kdo si zdroje vypnul sám, má tam false
    // zapsané a jeho volba zůstává. Vlastní volba má přednost před odvozením.
    /**
     * Režim zobrazení adult zdrojů - viz [AdultSourceMode]. Odvození pri chybejicim
     * explicitnim klici: stary boolean prepinac (true=mix/false=hide), jinak potvrzeny vek.
     */
    val adultSourceMode: Flow<String> =
        pref { prefs ->
            prefs[SettingsKeys.ADULT_SOURCE_MODE]
                ?: if (prefs[SettingsKeys.SHOW_ADULT_SOURCES] ?: prefs[SettingsKeys.IS_ADULT] ?: false)
                    AdultSourceMode.MIX else AdultSourceMode.HIDE
        }

    suspend fun setAdultSourceMode(mode: String) =
        dataStore.edit { it[SettingsKeys.ADULT_SOURCE_MODE] = mode }

    /** True ve rezimu MIX i ONLY - zpetne kompatibilni pohled pro konzumenty, ktere
     * zajima jen "je adult obsah videt" (ComicK mature content filtering apod.). */
    val showAdultSources: Flow<Boolean> =
        pref { prefs ->
            prefs[SettingsKeys.ADULT_SOURCE_MODE]?.let { it != AdultSourceMode.HIDE }
                ?: prefs[SettingsKeys.SHOW_ADULT_SOURCES] ?: prefs[SettingsKeys.IS_ADULT] ?: false
        }

    /** Zpetne kompatibilni zapis - mapuje se na rezim (true=mix/false=hide), zachovava
     * i stary boolean klic pro instalace, co jeste nemaji mode klic. */
    suspend fun setShowAdultSources(enabled: Boolean) =
        dataStore.edit {
            it[SettingsKeys.SHOW_ADULT_SOURCES] = enabled
            it[SettingsKeys.ADULT_SOURCE_MODE] = if (enabled) AdultSourceMode.MIX else AdultSourceMode.HIDE
        }

    /** Uložená proxy bez hesla, nebo `null` = vypnuto. */
    val proxy: Flow<StoredProxy?> = pref { prefs ->
        val host = prefs[SettingsKeys.PROXY_HOST]?.takeIf { it.isNotBlank() } ?: return@pref null
        val port = prefs[SettingsKeys.PROXY_PORT] ?: return@pref null
        StoredProxy(prefs[SettingsKeys.PROXY_TYPE] ?: "HTTP", host, port, prefs[SettingsKeys.PROXY_USER])
    }

    suspend fun setProxy(proxy: StoredProxy?) {
        dataStore.edit { prefs ->
            if (proxy == null) {
                prefs.remove(SettingsKeys.PROXY_TYPE); prefs.remove(SettingsKeys.PROXY_HOST)
                prefs.remove(SettingsKeys.PROXY_PORT); prefs.remove(SettingsKeys.PROXY_USER)
            } else {
                prefs[SettingsKeys.PROXY_TYPE] = proxy.type
                prefs[SettingsKeys.PROXY_HOST] = proxy.host
                prefs[SettingsKeys.PROXY_PORT] = proxy.port
                if (proxy.user == null) prefs.remove(SettingsKeys.PROXY_USER) else prefs[SettingsKeys.PROXY_USER] = proxy.user
            }
        }
    }

    val imageProxyEnabled: Flow<Boolean> =
        pref { it[SettingsKeys.IMAGE_PROXY_ENABLED] ?: false }

    suspend fun setImageProxyEnabled(enabled: Boolean) =
        dataStore.edit { it[SettingsKeys.IMAGE_PROXY_ENABLED] = enabled }

    /**
     * Výchozí true - předstahování stránek čtené kapitoly jen na nezpoplatněné síti (viz
     * ReaderViewModel.startChapterPrefetch). Na mobilních datech se místo celé kapitoly
     * předstahuje jen jedna stránka dopředu (rolling prefetch jako v úsporném režimu).
     */
    val prefetchPagesWifiOnly: Flow<Boolean> =
        pref { it[SettingsKeys.PREFETCH_PAGES_WIFI_ONLY] ?: true }

    suspend fun setPrefetchPagesWifiOnly(enabled: Boolean) =
        dataStore.edit { it[SettingsKeys.PREFETCH_PAGES_WIFI_ONLY] = enabled }

    /**
     * Výchozí true - DNS dotazy přes Cloudflare DNS-over-HTTPS (pomáhá, když ISP/router DNS
     * manga zdroje blokuje nebo zpomaluje). Vypnutím se resolving přepne na systémové DNS -
     * hodí se na sítích, kde je 1.1.1.1 sama zablokovaná, nebo při diagnóze DNS problémů.
     */
    val dnsOverHttpsEnabled: Flow<Boolean> =
        pref { it[SettingsKeys.DNS_OVER_HTTPS_ENABLED] ?: true }

    suspend fun setDnsOverHttpsEnabled(enabled: Boolean) =
        dataStore.edit { it[SettingsKeys.DNS_OVER_HTTPS_ENABLED] = enabled }

    /** Uživatelem zadané domény zdrojů: id zdroje -> host (viz [com.haise.jiyu.source.interceptor.DomainOverrides]). */
    val sourceDomainOverrides: Flow<Map<String, String>> =
        pref { decodeDomainOverrides(it[SettingsKeys.SOURCE_DOMAIN_OVERRIDES]) }

    /** [host] `null` = zrušit přesměrování zdroje. Host se čeká už normalizovaný (viz `DomainOverrides.normalizeInput`). */
    suspend fun setSourceDomainOverride(sourceId: String, host: String?) {
        dataStore.edit { prefs ->
            val map = decodeDomainOverrides(prefs[SettingsKeys.SOURCE_DOMAIN_OVERRIDES]).toMutableMap()
            if (host == null) map.remove(sourceId) else map[sourceId] = host
            if (map.isEmpty()) prefs.remove(SettingsKeys.SOURCE_DOMAIN_OVERRIDES)
            else prefs[SettingsKeys.SOURCE_DOMAIN_OVERRIDES] = encodeDomainOverrides(map)
        }
    }

    /** Potvrzená plnoletost - viz [SettingsKeys.IS_ADULT]. Datum narození se neukládá. */
    val isAdult: Flow<Boolean> =
        pref { it[SettingsKeys.IS_ADULT] ?: false }

    suspend fun setIsAdult(adult: Boolean) =
        dataStore.edit { it[SettingsKeys.IS_ADULT] = adult }

    /**
     * Potvrdí (nebo odvolá) plnoletost a rovnou podle toho nastaví viditelnost zdrojů
     * pro dospělé. Tohle je to, co má volat přepínač "Je mi 18 a více".
     *
     * Existuje proto, že ty dva příznaky se rozešly. Přepínač v Nastavení psal jen
     * [IS_ADULT] a při VYPNUTÍ navíc schoval zdroje - ale při ZAPNUTÍ je neodemkl,
     * přestože pod ním stojí "Odemyká zdroje s obsahem pro dospělé". Uživatel si ho
     * zapnul, nic navíc neuviděl a neměl jak zjistit, že skutečný filtr je jinde
     * (Nastavení > Zdroje).
     *
     * Naplno se to projevilo, až když výchozí hodnota [showAdultSources] přešla z true
     * na false. Do té doby bylo zapnuto samo, takže rozpojený směr nebyl vidět.
     *
     * Jemnější ovládání zůstává: [setShowAdultSources] jde pořád vypnout samostatně,
     * když si někdo věk potvrdit chce, ale zdroje vidět ne.
     */
    suspend fun setAdultConfirmed(adult: Boolean) {
        dataStore.edit {
            it[SettingsKeys.IS_ADULT] = adult
            it[SettingsKeys.SHOW_ADULT_SOURCES] = adult
            // Mode klic zapisovat taky - jinak by odvolani veku pri explicitnim rezimu ONLY
            // nechal adult zdroje viditelne (mode ma v odvozeni prednost pred booleanem).
            it[SettingsKeys.ADULT_SOURCE_MODE] = if (adult) AdultSourceMode.MIX else AdultSourceMode.HIDE
            if (!adult) {
                it[SettingsKeys.AGGREGATED_MODES]?.let { enabled ->
                    if (AppMode.ADULT in enabled) it[SettingsKeys.AGGREGATED_MODES] = enabled - AppMode.ADULT
                }
                if (it[SettingsKeys.APP_MODE] == AppMode.ADULT) {
                    it[SettingsKeys.APP_MODE] = AppMode.SOURCES
                }
            }
        }
    }

    /** Souhlas s hlášením pádů - viz [SettingsKeys.CRASH_REPORTING]. */
    val crashReporting: Flow<Boolean> =
        pref { it[SettingsKeys.CRASH_REPORTING] ?: false }

    suspend fun setCrashReporting(enabled: Boolean) =
        dataStore.edit { it[SettingsKeys.CRASH_REPORTING] = enabled }

    // ── Soukromí a zabezpečení (Wave 2) ──────────────────────────────────────
    val appLockEnabled: Flow<Boolean> =
        pref { it[SettingsKeys.APP_LOCK_ENABLED] ?: false }

    suspend fun setAppLockEnabled(enabled: Boolean) =
        dataStore.edit { it[SettingsKeys.APP_LOCK_ENABLED] = enabled }

    val appLockBiometric: Flow<Boolean> =
        pref { it[SettingsKeys.APP_LOCK_BIOMETRIC] ?: true }

    suspend fun setAppLockBiometric(enabled: Boolean) =
        dataStore.edit { it[SettingsKeys.APP_LOCK_BIOMETRIC] = enabled }

    val appLockTimeoutSec: Flow<Int> =
        pref { (it[SettingsKeys.APP_LOCK_TIMEOUT_SEC] ?: 0).coerceAtLeast(0) }

    suspend fun setAppLockTimeoutSec(seconds: Int) =
        dataStore.edit { it[SettingsKeys.APP_LOCK_TIMEOUT_SEC] = seconds.coerceAtLeast(0) }

    val screenshotPolicy: Flow<String> =
        pref { it[SettingsKeys.SCREENSHOT_POLICY] ?: ScreenshotPolicy.ALLOW }

    suspend fun setScreenshotPolicy(policy: String) =
        dataStore.edit { it[SettingsKeys.SCREENSHOT_POLICY] = policy }

    val globalIncognito: Flow<Boolean> =
        pref { it[SettingsKeys.GLOBAL_INCOGNITO] ?: false }

    suspend fun setGlobalIncognito(enabled: Boolean) =
        dataStore.edit { it[SettingsKeys.GLOBAL_INCOGNITO] = enabled }

    val autoIncognitoNsfw: Flow<String> =
        pref { it[SettingsKeys.AUTO_INCOGNITO_NSFW] ?: AutoIncognitoNsfw.OFF }

    suspend fun setAutoIncognitoNsfw(mode: String) =
        dataStore.edit { it[SettingsKeys.AUTO_INCOGNITO_NSFW] = mode }

    val savedSearches: Flow<List<String>> =
        pref { prefs ->
            val raw = prefs[SettingsKeys.SAVED_SEARCHES] ?: return@pref emptyList()
            raw.split("|||").filter { it.isNotBlank() }
        }

    suspend fun addSavedSearch(query: String) = dataStore.edit { prefs ->
        val existing = prefs[SettingsKeys.SAVED_SEARCHES]?.split("|||")?.filter { it.isNotBlank() } ?: emptyList()
        if (!existing.contains(query)) {
            prefs[SettingsKeys.SAVED_SEARCHES] = (listOf(query) + existing).take(10).joinToString("|||")
        }
    }

    suspend fun removeSavedSearch(query: String) = dataStore.edit { prefs ->
        val existing = prefs[SettingsKeys.SAVED_SEARCHES]?.split("|||")?.filter { it.isNotBlank() } ?: emptyList()
        prefs[SettingsKeys.SAVED_SEARCHES] = existing.filter { it != query }.joinToString("|||")
    }

    /**
     * Automaticky zaznamenaná historie hledání v ComicK agregovaném režimu (na rozdíl
     * od [savedSearches] výše, což jsou ruční záložky přes tlačítko) - viz ComicK vlastní
     * "Recent" seznam po kliknutí na vyhledávací pole.
     */
    val comickSearchHistory: Flow<List<String>> =
        pref { prefs ->
            val raw = prefs[SettingsKeys.COMICK_SEARCH_HISTORY] ?: return@pref emptyList()
            raw.split("|||").filter { it.isNotBlank() }
        }

    /** Nejnovější dotaz jde navrch; starší duplicitní výskyt stejného dotazu se smaže, aby se posunul dopředu místo zdvojení. */
    suspend fun addComickSearchHistory(query: String) = dataStore.edit { prefs ->
        val existing = prefs[SettingsKeys.COMICK_SEARCH_HISTORY]?.split("|||")?.filter { it.isNotBlank() } ?: emptyList()
        prefs[SettingsKeys.COMICK_SEARCH_HISTORY] = (listOf(query) + existing.filter { it != query }).take(10).joinToString("|||")
    }

    suspend fun removeComickSearchHistory(query: String) = dataStore.edit { prefs ->
        val existing = prefs[SettingsKeys.COMICK_SEARCH_HISTORY]?.split("|||")?.filter { it.isNotBlank() } ?: emptyList()
        prefs[SettingsKeys.COMICK_SEARCH_HISTORY] = existing.filter { it != query }.joinToString("|||")
    }

    val cropBorders: Flow<Boolean> =
        pref { it[SettingsKeys.CROP_BORDERS] ?: false }

    suspend fun setCropBorders(enabled: Boolean) =
        dataStore.edit { it[SettingsKeys.CROP_BORDERS] = enabled }

    /** Výchozí false - stránkovaný 3D page-curl přechod (novel reader) / curl přechod
     * mezi stránkami (manga/manhwa reader v ReadingMode.MANGA) místo dnešního scrollu/swipu.
     * Netýká se ReadingMode.WEBTOON (vertikální scroll nemá diskrétní stránky). */
    val pageCurlEnabled: Flow<Boolean> =
        pref { it[SettingsKeys.PAGE_CURL_ENABLED] ?: false }

    suspend fun setPageCurlEnabled(enabled: Boolean) =
        dataStore.edit { it[SettingsKeys.PAGE_CURL_ENABLED] = enabled }

    /** Vizuální styl [pageCurlEnabled] přechodu - [CurlStyleSetting.CLASSIC] (plochý ohyb jako
     * klasické otáčení listu) nebo [CurlStyleSetting.ROLL] (svinutí do trubičky). */
    val curlStyle: Flow<String> =
        pref { it[SettingsKeys.CURL_STYLE] ?: CurlStyleSetting.CLASSIC }

    suspend fun setCurlStyle(style: String) =
        dataStore.edit { it[SettingsKeys.CURL_STYLE] = style }

    val libraryGridMode: Flow<Boolean> =
        pref { it[SettingsKeys.LIBRARY_GRID_MODE] ?: true }

    suspend fun setLibraryGridMode(gridMode: Boolean) =
        dataStore.edit { it[SettingsKeys.LIBRARY_GRID_MODE] = gridMode }

    /** Režim hlavní obrazovky Knihovny ([LibraryLayoutMode.MODERN] výchozí, neznámá hodnota padá na výchozí). */
    val libraryLayoutMode: Flow<String> =
        pref { prefs ->
            when (prefs[SettingsKeys.LIBRARY_LAYOUT_MODE]) {
                LibraryLayoutMode.CLASSIC -> LibraryLayoutMode.CLASSIC
                else -> LibraryLayoutMode.MODERN
            }
        }

    suspend fun setLibraryLayoutMode(mode: String) =
        dataStore.edit {
            it[SettingsKeys.LIBRARY_LAYOUT_MODE] =
                if (mode == LibraryLayoutMode.CLASSIC) LibraryLayoutMode.CLASSIC else LibraryLayoutMode.MODERN
        }

    /** Rozložení zdrojů v Procházet ([BrowseSourcesLayout.AUTO] výchozí, neznámá hodnota padá na výchozí). */
    val browseSourcesLayout: Flow<String> =
        pref { prefs ->
            when (prefs[SettingsKeys.BROWSE_SOURCES_LAYOUT]) {
                BrowseSourcesLayout.LIST -> BrowseSourcesLayout.LIST
                BrowseSourcesLayout.GRID -> BrowseSourcesLayout.GRID
                else -> BrowseSourcesLayout.AUTO
            }
        }

    suspend fun setBrowseSourcesLayout(mode: String) =
        dataStore.edit {
            it[SettingsKeys.BROWSE_SOURCES_LAYOUT] = when (mode) {
                BrowseSourcesLayout.LIST -> BrowseSourcesLayout.LIST
                BrowseSourcesLayout.GRID -> BrowseSourcesLayout.GRID
                else -> BrowseSourcesLayout.AUTO
            }
        }

    val downloadOnlyWifi: Flow<Boolean> =
        pref { it[SettingsKeys.DOWNLOAD_ONLY_WIFI] ?: false }

    suspend fun setDownloadOnlyWifi(enabled: Boolean) =
        dataStore.edit { it[SettingsKeys.DOWNLOAD_ONLY_WIFI] = enabled }

    val downloadsPaused: Flow<Boolean> =
        pref { it[SettingsKeys.DOWNLOADS_PAUSED] ?: false }

    suspend fun setDownloadsPaused(paused: Boolean) =
        dataStore.edit { it[SettingsKeys.DOWNLOADS_PAUSED] = paused }

    val onboardingCompleted: Flow<Boolean> =
        pref { it[SettingsKeys.ONBOARDING_COMPLETED] ?: false }

    suspend fun setOnboardingCompleted() =
        dataStore.edit { it[SettingsKeys.ONBOARDING_COMPLETED] = true }

    val browseModeTipShown: Flow<Boolean> =
        pref { it[SettingsKeys.BROWSE_MODE_TIP_SHOWN] ?: false }

    suspend fun setBrowseModeTipShown() =
        dataStore.edit { it[SettingsKeys.BROWSE_MODE_TIP_SHOWN] = true }

    val comickFilterTipShown: Flow<Boolean> =
        pref { it[SettingsKeys.COMICK_FILTER_TIP_SHOWN] ?: false }

    suspend fun setComickFilterTipShown() =
        dataStore.edit { it[SettingsKeys.COMICK_FILTER_TIP_SHOWN] = true }

    val downloadFolderUri: Flow<String?> =
        pref { it[SettingsKeys.DOWNLOAD_FOLDER_URI] }

    suspend fun setDownloadFolderUri(uri: String?) = dataStore.edit {
        if (uri == null) it.remove(SettingsKeys.DOWNLOAD_FOLDER_URI)
        else it[SettingsKeys.DOWNLOAD_FOLDER_URI] = uri
    }

    val tapZoneGrid: Flow<String> =
        pref { it[SettingsKeys.TAP_ZONE_GRID] ?: "" }

    suspend fun setTapZoneGrid(serialized: String) =
        dataStore.edit { it[SettingsKeys.TAP_ZONE_GRID] = serialized }

    val newChaptersCount: Flow<Int> =
        pref { it[SettingsKeys.NEW_CHAPTERS_COUNT] ?: 0 }

    suspend fun addNewChapters(count: Int) = dataStore.edit { prefs ->
        prefs[SettingsKeys.NEW_CHAPTERS_COUNT] = (prefs[SettingsKeys.NEW_CHAPTERS_COUNT] ?: 0) + count
    }

    suspend fun clearNewChapters() =
        dataStore.edit { it[SettingsKeys.NEW_CHAPTERS_COUNT] = 0 }

    val volumeKeysNav: Flow<Boolean> =
        pref { it[SettingsKeys.VOLUME_KEYS_NAV] ?: true }

    val keepScreenOn: Flow<Boolean> =
        pref { it[SettingsKeys.KEEP_SCREEN_ON] ?: true }

    val readerOrientation: Flow<String> =
        pref { it[SettingsKeys.READER_ORIENTATION] ?: "free" }

    suspend fun setVolumeKeysNav(enabled: Boolean) =
        dataStore.edit { it[SettingsKeys.VOLUME_KEYS_NAV] = enabled }

    suspend fun setKeepScreenOn(enabled: Boolean) =
        dataStore.edit { it[SettingsKeys.KEEP_SCREEN_ON] = enabled }

    suspend fun setReaderOrientation(orientation: String) =
        dataStore.edit { it[SettingsKeys.READER_ORIENTATION] = orientation }

    val skipReadChapters: Flow<Boolean> =
        pref { it[SettingsKeys.SKIP_READ_CHAPTERS] ?: false }

    suspend fun setSkipReadChapters(enabled: Boolean) =
        dataStore.edit { it[SettingsKeys.SKIP_READ_CHAPTERS] = enabled }

    val saveAsCbz: Flow<Boolean> =
        pref { it[SettingsKeys.SAVE_AS_CBZ] ?: false }

    suspend fun setSaveAsCbz(enabled: Boolean) =
        dataStore.edit { it[SettingsKeys.SAVE_AS_CBZ] = enabled }

    val libraryGridColumns: Flow<Int> =
        pref { it[SettingsKeys.LIBRARY_GRID_COLUMNS] ?: 3 }

    suspend fun setLibraryGridColumns(n: Int) =
        dataStore.edit { it[SettingsKeys.LIBRARY_GRID_COLUMNS] = n }

    val defaultCategoryId: Flow<String?> =
        pref { it[SettingsKeys.DEFAULT_CATEGORY_ID] }

    suspend fun setDefaultCategoryId(id: String?) = dataStore.edit {
        if (id == null) it.remove(SettingsKeys.DEFAULT_CATEGORY_ID)
        else it[SettingsKeys.DEFAULT_CATEGORY_ID] = id
    }

    val parallelDownloads: Flow<Int> =
        pref { it[SettingsKeys.PARALLEL_DOWNLOADS] ?: 3 }

    suspend fun setParallelDownloads(n: Int) =
        dataStore.edit { it[SettingsKeys.PARALLEL_DOWNLOADS] = n }

    val notifyNewChapters: Flow<Boolean> =
        pref { it[SettingsKeys.NOTIFY_NEW_CHAPTERS] ?: true }

    suspend fun setNotifyNewChapters(enabled: Boolean) =
        dataStore.edit { it[SettingsKeys.NOTIFY_NEW_CHAPTERS] = enabled }

    val notifyDownloads: Flow<Boolean> =
        pref { it[SettingsKeys.NOTIFY_DOWNLOADS] ?: true }

    suspend fun setNotifyDownloads(enabled: Boolean) =
        dataStore.edit { it[SettingsKeys.NOTIFY_DOWNLOADS] = enabled }

    /**
     * Volitelná složka pro automatickou zálohu (přes SAF). Může mířit na složku
     * synchronizovanou appkou jako Google Drive / Dropbox - appka samotná žádné
     * cloud API nevolá, jen zapisuje do vybrané složky jako do lokálního úložiště.
     */
    val backupFolderUri: Flow<String?> =
        pref { it[SettingsKeys.BACKUP_FOLDER_URI] }

    suspend fun setBackupFolderUri(uri: String?) = dataStore.edit {
        if (uri == null) it.remove(SettingsKeys.BACKUP_FOLDER_URI)
        else it[SettingsKeys.BACKUP_FOLDER_URI] = uri
        it[SettingsKeys.AUTO_BACKUP_SAF_FALLBACK_WARNING] = false
    }

    val autoBackupSafFallbackWarning: Flow<Boolean> =
        pref { it[SettingsKeys.AUTO_BACKUP_SAF_FALLBACK_WARNING] ?: false }

    suspend fun setAutoBackupSafFallbackWarning(active: Boolean) =
        dataStore.edit { it[SettingsKeys.AUTO_BACKUP_SAF_FALLBACK_WARNING] = active }

    suspend fun updateReadingStreak() = dataStore.edit { prefs ->
        val today = java.time.LocalDate.now().toString()
        val last = prefs[SettingsKeys.LAST_READ_DATE] ?: ""
        val yesterday = java.time.LocalDate.now().minusDays(1).toString()
        val streak = prefs[SettingsKeys.READING_STREAK_DAYS] ?: 0
        prefs[SettingsKeys.LAST_READ_DATE] = today
        prefs[SettingsKeys.READING_STREAK_DAYS] = when {
            last == today -> streak
            last == yesterday -> streak + 1
            else -> 1
        }
    }

    // region Comick Library API - necitlivy stav; tokeny jsou v ComickAuthManager/SecureCredentialStore

    val comickSyncMode: Flow<String> =
        pref { it[SettingsKeys.COMICK_SYNC_MODE] ?: ComickSyncMode.OFF }

    suspend fun setComickSyncMode(mode: String) =
        dataStore.edit { it[SettingsKeys.COMICK_SYNC_MODE] = mode }

    val comickLastSyncAt: Flow<Long> =
        pref { it[SettingsKeys.COMICK_LAST_SYNC_AT] ?: 0L }

    suspend fun setComickLastSyncAt(ts: Long) =
        dataStore.edit { it[SettingsKeys.COMICK_LAST_SYNC_AT] = ts }

    /** Display name pripojeneho uctu pro settings radek (cache - pravda je GET /me). */
    val comickUserName: Flow<String?> =
        pref { it[SettingsKeys.COMICK_USER_NAME] }

    suspend fun setComickUserName(name: String?) = dataStore.edit {
        if (name == null) it.remove(SettingsKeys.COMICK_USER_NAME)
        else it[SettingsKeys.COMICK_USER_NAME] = name
    }

    /** Checkpoint rozdeleneho importu - cursor predat API BEZE ZMENY, null = zadny beh. */
    val comickImportCursor: Flow<String?> =
        pref { it[SettingsKeys.COMICK_IMPORT_CURSOR] }

    suspend fun setComickImportCursor(cursor: String?) = dataStore.edit {
        if (cursor == null) it.remove(SettingsKeys.COMICK_IMPORT_CURSOR)
        else it[SettingsKeys.COMICK_IMPORT_CURSOR] = cursor
    }

    // endregion
}

/** Hodnoty rezimu zobrazeni adult zdroju - viz SettingsKeys.ADULT_SOURCE_MODE. */
object AdultSourceMode {
    /** Adult zdroje skryte z Prochazet/hledani. */
    const val HIDE = "hide"
    /** Adult zdroje zamichane mezi ostatni. */
    const val MIX = "mix"
    /** Zobrazuji se POUZE adult zdroje. */
    const val ONLY = "only"
}

/** Hodnoty stylu spodniho docku - viz SettingsKeys.DOCK_STYLE. */
object DockStyle {
    /** Sleduje vizualni styl stranky (glass = pill, puvodni = classic) - dosavadni chovani. */
    const val AUTO = "auto"
    /** Vzdy material lista bez ohledu na styl stranky. */
    const val CLASSIC = "classic"
    /** Vzdy plovouci pilulka bez ohledu na styl stranky. */
    const val PILL = "pill"
}

/** Zásada pro FLAG_SECURE (snímky obrazovky a náhled v přepínači aplikací). */
object ScreenshotPolicy {
    const val ALLOW = "allow"
    const val BLOCK_NSFW = "block_nsfw"
    const val BLOCK_INCOGNITO = "block_incognito"
    const val BLOCK_ALL = "block_all"
}

/** Automatické přepnutí čtečky do inkognito režimu u 18+ děl. */
object AutoIncognitoNsfw {
    const val OFF = "off"
    const val ASK = "ask"
    const val ALWAYS = "always"
}

internal fun decodeKeyValueOverrides(raw: String): Map<String, String> {
    if (raw.isBlank()) return emptyMap()
    return raw.lineSequence()
        .mapNotNull { line ->
            val tab = line.indexOf('\t')
            if (tab <= 0) null else line.substring(0, tab) to line.substring(tab + 1)
        }
        .toMap()
}

internal fun encodeKeyValueOverrides(map: Map<String, String>): String =
    map.entries.joinToString("\n") { (k, v) -> "${k.replace('\t', ' ').replace('\n', ' ')}\t${v.replace('\n', ' ')}" }
