package com.haise.jiyu.source.catalog

import com.haise.jiyu.data.db.entity.CustomSourceEntity
import com.haise.jiyu.source.MangaSource
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

data class CatalogSource(
    val id: String,
    val name: String,
    val baseUrl: String,
    val language: String,
    val description: String,
    val nsfw: Boolean,
) {
    companion object {
        fun fromJson(obj: JSONObject) = CatalogSource(
            id          = obj.getString("id"),
            name        = obj.getString("name"),
            baseUrl     = obj.getString("baseUrl"),
            language    = obj.optString("language", "en"),
            description = obj.optString("description", ""),
            nsfw        = obj.optBoolean("nsfw", false),
        )

        fun listFromJson(json: String): List<CatalogSource> {
            val array = JSONArray(json)
            return (0 until array.length()).map { fromJson(array.getJSONObject(it)) }
        }
    }
}

/** Kanonický host z URL pro porovnání duplicit v katalogu (bez `www.`, lowercase, bez koncové tečky). */
internal fun canonicalCatalogHost(url: String?): String? {
    val raw = url?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val host = runCatching { URI(raw).host }.getOrNull()?.lowercase()?.trimEnd('.') ?: return null
    if (host.isEmpty()) return null
    return host.removePrefix("www.")
}

/**
 * Určí, zda už záznam z katalogu odpovídá některému registrovanému (vestavěnému či
 * vlastnímu) zdroji (SRC-08). Porovnává nejen ID (kde se vestavěné ID jako `mangaplus`
 * nebo `ext:manhwa68` liší od katalogového `mangaplus_official`/`manhwa68`), ale i
 * kanonický host z `homepageUrl` / `baseUrl`.
 */
internal fun isCatalogEntryInstalled(
    entry: CatalogSource,
    registeredSources: Collection<MangaSource>,
    customSources: Collection<CustomSourceEntity>,
): Boolean {
    if (registeredSources.any { it.id == entry.id }) return true
    val entryHost = canonicalCatalogHost(entry.baseUrl)
    if (entryHost != null) {
        if (registeredSources.any { canonicalCatalogHost(it.homepageUrl) == entryHost }) return true
        if (customSources.any { canonicalCatalogHost(it.baseUrl) == entryHost }) return true
    }
    val normalizedUrl = entry.baseUrl.trim().trimEnd('/').lowercase()
    return customSources.any { it.baseUrl.trim().trimEnd('/').lowercase() == normalizedUrl }
}
