package com.haise.jiyu.ui.settings

import com.haise.jiyu.R
import java.text.Normalizer
import java.util.Locale

enum class SettingsDestination {
    ACCOUNT,
    APPEARANCE,
    SOURCES,
    READER,
    TAP_ZONES,
    STORAGE,
    DOWNLOADS,
    UPDATE_CHECK,
    SERVICES,
    BACKUP,
    DUPLICATES,
    PRIVACY,
    ABOUT,
}

data class SettingsSearchSpec(
    val titleRes: Int,
    val subtitleRes: Int? = null,
    val keywords: String = "",
    val destination: SettingsDestination,
    val categoryTitleRes: Int,
)

data class ResolvedSettingsSearchItem(
    val title: String,
    val subtitle: String,
    val categoryTitle: String,
    val keywords: String,
    val destination: SettingsDestination,
)

val ALL_SETTINGS_SEARCH_SPECS: List<SettingsSearchSpec> = listOf(
    // Account
    SettingsSearchSpec(R.string.settings_main_account_title, R.string.settings_main_account_subtitle, "login sync cloud ucet prihlaseni", SettingsDestination.ACCOUNT, R.string.settings_main_account_title),

    // Appearance
    SettingsSearchSpec(R.string.settings_appearance_theme_title, null, "dark light black theme motiv tmavy svetly oled", SettingsDestination.APPEARANCE, R.string.settings_main_appearance_title),
    SettingsSearchSpec(R.string.settings_appearance_accent_title, null, "color barva akcent", SettingsDestination.APPEARANCE, R.string.settings_main_appearance_title),
    SettingsSearchSpec(R.string.settings_appearance_library_mode_title, null, "layout classic modern rozlozeni knihovna", SettingsDestination.APPEARANCE, R.string.settings_main_appearance_title),
    SettingsSearchSpec(R.string.settings_appearance_grid_columns_title, null, "grid columns sloupce mrizka", SettingsDestination.APPEARANCE, R.string.settings_main_appearance_title),
    SettingsSearchSpec(R.string.settings_appearance_default_category_title, null, "category kategorie vychozi", SettingsDestination.APPEARANCE, R.string.settings_main_appearance_title),
    SettingsSearchSpec(R.string.settings_appearance_font_title, R.string.settings_appearance_font_desc, "font typography pismo", SettingsDestination.APPEARANCE, R.string.settings_main_appearance_title),
    SettingsSearchSpec(R.string.settings_appearance_font_scale_title, null, "size scale velikost pisma", SettingsDestination.APPEARANCE, R.string.settings_main_appearance_title),
    SettingsSearchSpec(R.string.settings_heading_font_title, R.string.settings_heading_font_desc, "heading nadpis font", SettingsDestination.APPEARANCE, R.string.settings_main_appearance_title),
    SettingsSearchSpec(R.string.settings_novel_font_title, R.string.settings_novel_font_desc, "novel font pismo knihy", SettingsDestination.APPEARANCE, R.string.settings_main_appearance_title),
    SettingsSearchSpec(R.string.settings_font_import_button, null, "ttf otf custom font vlastni pismo", SettingsDestination.APPEARANCE, R.string.settings_main_appearance_title),
    SettingsSearchSpec(R.string.settings_language, null, "locale jazyk cestina english espanol francais", SettingsDestination.APPEARANCE, R.string.settings_main_appearance_title),
    SettingsSearchSpec(R.string.app_style_title, R.string.app_style_per_page_hint, "style styl original glass puvodni skleneny", SettingsDestination.APPEARANCE, R.string.settings_main_appearance_title),
    SettingsSearchSpec(R.string.app_style_pages_title, R.string.app_style_pages_hint, "per-page stranky styl auto original glass", SettingsDestination.APPEARANCE, R.string.settings_main_appearance_title),
    SettingsSearchSpec(R.string.dock_style_title, R.string.dock_style_hint, "dock navbar bottom bar classic pill", SettingsDestination.APPEARANCE, R.string.settings_main_appearance_title),
    SettingsSearchSpec(R.string.browse_layout_title, R.string.browse_layout_hint, "browse layout grid list mrizka seznam zdroje", SettingsDestination.APPEARANCE, R.string.settings_main_appearance_title),

    // Sources
    SettingsSearchSpec(R.string.settings_sources_mode_section_title, null, "aggregated mode rezim comick novel comic adult 18+", SettingsDestination.SOURCES, R.string.settings_main_sources_title),
    SettingsSearchSpec(R.string.settings_sources_mode_comick_title, R.string.settings_sources_mode_comick_desc, "comick aggregated agregovany", SettingsDestination.SOURCES, R.string.settings_main_sources_title),
    SettingsSearchSpec(R.string.settings_sources_mode_novel_title, R.string.settings_sources_mode_novel_desc, "novel novely aggregated", SettingsDestination.SOURCES, R.string.settings_main_sources_title),
    SettingsSearchSpec(R.string.settings_sources_mode_comic_title, R.string.settings_sources_mode_comic_desc, "comic komiksy aggregated", SettingsDestination.SOURCES, R.string.settings_main_sources_title),
    SettingsSearchSpec(R.string.settings_sources_mode_adult_title, R.string.settings_sources_mode_adult_desc, "adult nsfw 18+ hentai", SettingsDestination.SOURCES, R.string.settings_main_sources_title),
    SettingsSearchSpec(R.string.settings_sources_adult_section_title, null, "nsfw 18+ hide mix only skryt", SettingsDestination.SOURCES, R.string.settings_main_sources_title),
    SettingsSearchSpec(R.string.settings_sources_builtin_title, R.string.settings_sources_builtin_desc, "hide disable toggle built-in skryt vypnout zdroje", SettingsDestination.SOURCES, R.string.settings_main_sources_title),
    SettingsSearchSpec(R.string.settings_sources_mangadex_lang_title, R.string.settings_sources_mangadex_lang_desc, "mangadex language jazyk kapitol", SettingsDestination.SOURCES, R.string.settings_main_sources_title),
    SettingsSearchSpec(R.string.settings_sources_madara_section_title, R.string.settings_sources_madara_description, "custom source madara vlastni zdroj", SettingsDestination.SOURCES, R.string.settings_main_sources_title),
    SettingsSearchSpec(R.string.settings_sources_mirror_section_title, R.string.settings_sources_mirror_description, "mirror domain domena zrcadlo", SettingsDestination.SOURCES, R.string.settings_main_sources_title),
    SettingsSearchSpec(R.string.settings_sources_custom_css_button, null, "css style web", SettingsDestination.SOURCES, R.string.settings_main_sources_title),

    // Reader
    SettingsSearchSpec(R.string.settings_reader_mode_title, null, "webtoon paged auto reading mode rezim cteni", SettingsDestination.READER, R.string.settings_main_reader_title),
    SettingsSearchSpec(R.string.settings_reader_direction_title, null, "rtl ltr right left smer cteni manga", SettingsDestination.READER, R.string.settings_main_reader_title),
    SettingsSearchSpec(R.string.settings_reader_theme_title, null, "dark sepia paper motiv ctecky", SettingsDestination.READER, R.string.settings_main_reader_title),
    SettingsSearchSpec(R.string.settings_reader_oled_title, R.string.settings_reader_oled_desc, "oled black amoled cerna", SettingsDestination.READER, R.string.settings_main_reader_title),
    SettingsSearchSpec(R.string.settings_reader_page_scale_title, null, "fit width height screen stretch meritko", SettingsDestination.READER, R.string.settings_main_reader_title),
    SettingsSearchSpec(R.string.settings_reader_crop_borders_title, R.string.settings_reader_crop_borders_desc, "crop trim margins orez okraju", SettingsDestination.READER, R.string.settings_main_reader_title),
    SettingsSearchSpec(R.string.settings_reader_double_page_title, R.string.settings_reader_double_page_desc, "spread double page dvoustranka landscape", SettingsDestination.READER, R.string.settings_main_reader_title),
    SettingsSearchSpec(R.string.settings_reader_fullscreen_title, R.string.settings_reader_fullscreen_desc, "fullscreen cela obrazovka", SettingsDestination.READER, R.string.settings_main_reader_title),
    SettingsSearchSpec(R.string.settings_reader_keep_screen_on_title, R.string.settings_reader_keep_screen_on_desc, "awake screen displej nezhasinat ochrana obrazovky screen timeout", SettingsDestination.READER, R.string.settings_main_reader_title),
    SettingsSearchSpec(R.string.settings_reader_volume_keys_title, R.string.settings_reader_volume_keys_desc, "volume buttons hlasitost tlacitka", SettingsDestination.READER, R.string.settings_main_reader_title),
    SettingsSearchSpec(R.string.settings_reader_skip_read_title, R.string.settings_reader_skip_read_desc, "skip read preskocit prectene", SettingsDestination.READER, R.string.settings_main_reader_title),
    SettingsSearchSpec(R.string.settings_reader_auto_next_title, R.string.settings_reader_auto_next_desc, "auto next dalsi kapitola", SettingsDestination.READER, R.string.settings_main_reader_title),
    SettingsSearchSpec(R.string.settings_reader_infinite_scroll_title, R.string.settings_reader_infinite_scroll_desc, "infinite scroll nekonecne cteni", SettingsDestination.READER, R.string.settings_main_reader_title),
    SettingsSearchSpec(R.string.settings_reader_page_curl_title, R.string.settings_reader_page_curl_desc, "curl roll ohybani stranky", SettingsDestination.READER, R.string.settings_main_reader_title),
    SettingsSearchSpec(R.string.settings_reader_preload_novel_title, R.string.settings_reader_preload_novel_desc, "novel preload prefetch prednacitani preklad", SettingsDestination.READER, R.string.settings_main_reader_title),
    SettingsSearchSpec(R.string.settings_reader_preload_manga_title, R.string.settings_reader_preload_manga_desc, "prefetch preload prednacitani manga", SettingsDestination.READER, R.string.settings_main_reader_title),
    SettingsSearchSpec(R.string.settings_reader_prefetch_pages_wifi_title, R.string.settings_reader_prefetch_pages_wifi_desc, "wifi prefetch data", SettingsDestination.READER, R.string.settings_main_reader_title),
    SettingsSearchSpec(R.string.settings_reader_text_scale_desc, null, "bubble text scale velikost bublin", SettingsDestination.READER, R.string.settings_main_reader_title),
    SettingsSearchSpec(R.string.settings_reader_target_language_title, null, "translation language cilovy jazyk preklad", SettingsDestination.READER, R.string.settings_main_reader_title),
    SettingsSearchSpec(R.string.settings_reader_scroll_speed_desc, null, "scroll speed rychlost scrollovani webtoon", SettingsDestination.READER, R.string.settings_main_reader_title),
    SettingsSearchSpec(R.string.settings_reader_sfx_mode_title, R.string.settings_reader_sfx_mode_desc, "sfx sound effects preklad", SettingsDestination.READER, R.string.settings_main_reader_title),
    SettingsSearchSpec(R.string.settings_reader_art_text_mode_title, R.string.settings_reader_art_text_mode_desc, "art text signs napisy preklad", SettingsDestination.READER, R.string.settings_main_reader_title),
    SettingsSearchSpec(R.string.settings_reader_custom_font_title, R.string.settings_reader_custom_font_desc, "bubble font bubliny pismo", SettingsDestination.READER, R.string.settings_main_reader_title),
    SettingsSearchSpec(R.string.settings_reader_byok_title, R.string.settings_reader_byok_desc, "byok api key llm gemini groq openrouter", SettingsDestination.READER, R.string.settings_main_reader_title),

    // Tap zones
    SettingsSearchSpec(R.string.settings_tapzone_title, R.string.settings_reader_tap_zones_desc, "tap zone long press gesta dotyky", SettingsDestination.TAP_ZONES, R.string.settings_tapzone_title),
    SettingsSearchSpec(R.string.settings_tapzone_mode_long_tap, null, "long press dlouhy stisk", SettingsDestination.TAP_ZONES, R.string.settings_tapzone_title),

    // Storage
    SettingsSearchSpec(R.string.settings_storage_image_cache_title, R.string.settings_storage_clear_image_cache_button, "cache obrazky smazat uvolnit", SettingsDestination.STORAGE, R.string.settings_main_storage_title),
    SettingsSearchSpec(R.string.settings_storage_translation_cache_title, null, "translation cache preklady smazat", SettingsDestination.STORAGE, R.string.settings_main_storage_title),
    SettingsSearchSpec(R.string.settings_storage_onnx_models_title, R.string.settings_storage_onnx_models_desc, "onnx ai model modely stahnout ocr inpaint", SettingsDestination.STORAGE, R.string.settings_main_storage_title),
    SettingsSearchSpec(R.string.settings_storage_network_advanced_title, R.string.settings_storage_network_advanced_desc, "network sit proxy dns doh", SettingsDestination.STORAGE, R.string.settings_main_storage_title),
    SettingsSearchSpec(R.string.settings_image_proxy_title, R.string.settings_image_proxy_desc, "wsrv data saver proxy obrazky", SettingsDestination.STORAGE, R.string.settings_main_storage_title),
    SettingsSearchSpec(R.string.settings_doh_title, null, "dns https cloudflare doh", SettingsDestination.STORAGE, R.string.settings_main_storage_title),
    SettingsSearchSpec(R.string.settings_proxy_section_title, null, "socks http proxy", SettingsDestination.STORAGE, R.string.settings_main_storage_title),

    // Downloads
    SettingsSearchSpec(R.string.settings_download_folder, R.string.settings_download_folder_change, "saf folder slozka sd", SettingsDestination.DOWNLOADS, R.string.settings_main_downloads_title),
    SettingsSearchSpec(R.string.settings_wifi_only, R.string.settings_wifi_only_desc, "wifi data download", SettingsDestination.DOWNLOADS, R.string.settings_main_downloads_title),
    SettingsSearchSpec(R.string.settings_downloads_parallel_title, null, "parallel concurrent soubezne stahovani", SettingsDestination.DOWNLOADS, R.string.settings_main_downloads_title),
    SettingsSearchSpec(R.string.settings_downloads_export_cbz_title, R.string.settings_downloads_export_cbz_desc, "cbz zip export archiv", SettingsDestination.DOWNLOADS, R.string.settings_main_downloads_title),
    SettingsSearchSpec(R.string.settings_downloads_auto_delete_title, R.string.settings_downloads_auto_delete_desc, "auto delete read smazat prectene", SettingsDestination.DOWNLOADS, R.string.settings_main_downloads_title),

    // Update checks & notifications
    SettingsSearchSpec(R.string.settings_update_interval_section, null, "interval check kontrola aktualizaci 6h 12h", SettingsDestination.UPDATE_CHECK, R.string.settings_main_update_check_title),
    SettingsSearchSpec(R.string.settings_update_notify_new_chapters, R.string.settings_update_notify_new_chapters_desc, "notifications upozorneni nove kapitoly", SettingsDestination.UPDATE_CHECK, R.string.settings_main_update_check_title),
    SettingsSearchSpec(R.string.settings_update_notify_downloads, R.string.settings_update_notify_downloads_desc, "notifications download stahovani", SettingsDestination.UPDATE_CHECK, R.string.settings_main_update_check_title),

    // Tracking services
    SettingsSearchSpec(R.string.account_anilist_connect, R.string.account_anilist_disconnected_desc, "anilist tracker oauth", SettingsDestination.SERVICES, R.string.settings_main_services_title),
    SettingsSearchSpec(R.string.settings_services_mal_login_button, R.string.settings_services_mal_login_desc, "mal myanimelist tracker", SettingsDestination.SERVICES, R.string.settings_main_services_title),
    SettingsSearchSpec(R.string.settings_services_kitsu_login_button, R.string.settings_services_kitsu_login_desc, "kitsu tracker", SettingsDestination.SERVICES, R.string.settings_main_services_title),
    SettingsSearchSpec(R.string.settings_services_mu_login_button, R.string.settings_services_mu_login_desc, "mangaupdates mu tracker", SettingsDestination.SERVICES, R.string.settings_main_services_title),
    SettingsSearchSpec(R.string.settings_services_comick_connect, R.string.settings_services_comick_desc, "comick oauth import sync tracker", SettingsDestination.SERVICES, R.string.settings_main_services_title),

    // Backup
    SettingsSearchSpec(R.string.settings_backup_library_section, R.string.settings_backup_library_export_desc, "export import restore zaloha json", SettingsDestination.BACKUP, R.string.settings_main_backup_title),
    SettingsSearchSpec(R.string.settings_backup_auto_title, R.string.settings_backup_auto_desc, "auto backup automaticka zaloha", SettingsDestination.BACKUP, R.string.settings_main_backup_title),
    SettingsSearchSpec(R.string.settings_backup_mihon_section, R.string.settings_backup_mihon_desc, "tachiyomi mihon import migrace", SettingsDestination.BACKUP, R.string.settings_main_backup_title),
    SettingsSearchSpec(R.string.settings_backup_settings_section, R.string.settings_backup_settings_export_desc, "settings backup zaloha nastaveni", SettingsDestination.BACKUP, R.string.settings_main_backup_title),

    // Duplicates
    SettingsSearchSpec(R.string.settings_main_duplicates_title, R.string.settings_main_duplicates_subtitle, "duplicate duplicity merge sloucit", SettingsDestination.DUPLICATES, R.string.settings_main_duplicates_title),

    // Privacy & Security
    SettingsSearchSpec(R.string.settings_privacy_applock_enable, R.string.settings_privacy_applock_enable_desc, "pin lock zamek aplikace heslo", SettingsDestination.PRIVACY, R.string.settings_main_privacy_title),
    SettingsSearchSpec(R.string.settings_privacy_applock_biometric, R.string.settings_privacy_applock_biometric_desc, "fingerprint face biometric otisk", SettingsDestination.PRIVACY, R.string.settings_main_privacy_title),
    SettingsSearchSpec(R.string.settings_privacy_applock_timeout_title, null, "timeout casovac zamek", SettingsDestination.PRIVACY, R.string.settings_main_privacy_title),
    SettingsSearchSpec(R.string.settings_privacy_global_incognito, R.string.settings_privacy_global_incognito_desc, "incognito anonymni historie", SettingsDestination.PRIVACY, R.string.settings_main_privacy_title),
    SettingsSearchSpec(R.string.settings_privacy_auto_incognito_nsfw, null, "nsfw 18+ incognito auto", SettingsDestination.PRIVACY, R.string.settings_main_privacy_title),
    SettingsSearchSpec(R.string.settings_privacy_adult, R.string.settings_privacy_adult_desc, "age adult 18+ vek", SettingsDestination.PRIVACY, R.string.settings_main_privacy_title),
    SettingsSearchSpec(R.string.settings_privacy_crash, R.string.settings_privacy_crash_desc, "crashlytics telemetry analytics pady", SettingsDestination.PRIVACY, R.string.settings_main_privacy_title),

    // About
    SettingsSearchSpec(R.string.settings_about_check_updates, null, "update apk version verze aktualizace", SettingsDestination.ABOUT, R.string.settings_main_about_title),
    SettingsSearchSpec(R.string.settings_report_title, null, "bug report feedback nahlasit chybu", SettingsDestination.ABOUT, R.string.settings_main_about_title),
)

internal fun normalizeSearchText(text: String): String {
    if (text.isEmpty()) return ""
    val decomposed = Normalizer.normalize(text, Normalizer.Form.NFD)
    val stripped = buildString(decomposed.length) {
        for (ch in decomposed) {
            if (Character.getType(ch) != Character.NON_SPACING_MARK.toInt()) {
                append(ch)
            }
        }
    }
    return stripped.lowercase(Locale.ROOT).trim()
}

fun searchSettingsIndex(
    query: String,
    items: List<ResolvedSettingsSearchItem>,
): List<ResolvedSettingsSearchItem> {
    val norm = normalizeSearchText(query)
    if (norm.isEmpty()) return emptyList()
    return items.mapNotNull { item ->
        val normTitle = normalizeSearchText(item.title)
        val normSub = normalizeSearchText(item.subtitle)
        val normKw = normalizeSearchText(item.keywords)
        val normCat = normalizeSearchText(item.categoryTitle)
        val score = when {
            normTitle.startsWith(norm) -> 0
            normTitle.contains(norm) -> 1
            normSub.contains(norm) -> 2
            normKw.contains(norm) -> 3
            normCat.contains(norm) -> 4
            else -> return@mapNotNull null
        }
        score to item
    }
        .sortedWith(compareBy({ it.first }, { it.second.title.lowercase(Locale.ROOT) }))
        .map { it.second }
}
