package com.haise.jiyu.ui.navigation

import java.net.URI
import java.util.Locale

data class WebDeepLinkTarget(
    val sourceId: String,
    val canonicalUrl: String,
    val fallbackTitle: String,
)

/**
 * Strict allowlisted parser for `https://` manga/comic deep links opened from browsers
 * or external apps. Rejects non-HTTPS schemes, userinfo (`@`), path traversal (`..`),
 * control characters, and unknown hosts.
 */
object WebDeepLinkResolver {

    private val UUID_REGEX = Regex("""^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$""")
    private val SLUG_REGEX = Regex("""^[a-zA-Z0-9._-]+$""")
    private val DIGITS_REGEX = Regex("""^\d+$""")
    private val HITOMI_PATH_REGEX = Regex("""^/(manga|doujinshi|cg|gamecg|imageset|reader)/[^/]*?-(\d+)\.html$""")

    fun parse(rawUrl: String): WebDeepLinkTarget? {
        if (rawUrl.isBlank() || rawUrl.any { it.code < 32 || it.code == 127 }) return null
        val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return null
        if (!"https".equals(uri.scheme, ignoreCase = true)) return null
        if (!uri.rawUserInfo.isNullOrEmpty()) return null
        val host = uri.host?.lowercase(Locale.ROOT)?.removePrefix("www.") ?: return null
        val rawPath = uri.path ?: return null
        if (rawPath.contains("..") || rawPath.contains('\\')) return null
        val path = rawPath.trimEnd('/')
        val segments = path.split('/').filter { it.isNotEmpty() }

        return when (host) {
            "comick.io", "comick.cc" -> {
                if (segments.size >= 2 && segments[0] == "comic" && SLUG_REGEX.matches(segments[1])) {
                    val slug = segments[1]
                    WebDeepLinkTarget(
                        sourceId = "comick",
                        canonicalUrl = "https://api.comick.fun/comic/$slug",
                        fallbackTitle = humanizeSlug(slug),
                    )
                } else null
            }
            "comick.art" -> {
                if (segments.size >= 2 && segments[0] == "comic" && SLUG_REGEX.matches(segments[1])) {
                    val slug = segments[1]
                    WebDeepLinkTarget(
                        sourceId = "comickart",
                        canonicalUrl = "https://comick.art/comic/$slug",
                        fallbackTitle = humanizeSlug(slug),
                    )
                } else null
            }
            "mangadex.org" -> {
                if (segments.size >= 2 && segments[0] == "title" && UUID_REGEX.matches(segments[1])) {
                    val id = segments[1].lowercase(Locale.ROOT)
                    WebDeepLinkTarget(
                        sourceId = "mangadex",
                        canonicalUrl = "https://mangadex.org/title/$id",
                        fallbackTitle = segments.getOrNull(2)?.let(::humanizeSlug) ?: "MangaDex",
                    )
                } else null
            }
            "weebcentral.com" -> {
                if (segments.size >= 2 && segments[0] == "series" && SLUG_REGEX.matches(segments[1])) {
                    val seriesId = segments[1]
                    val slug = segments.getOrNull(2)?.takeIf { SLUG_REGEX.matches(it) }
                    val url = if (slug != null) "https://weebcentral.com/series/$seriesId/$slug"
                    else "https://weebcentral.com/series/$seriesId"
                    WebDeepLinkTarget(
                        sourceId = "weebcentral",
                        canonicalUrl = url,
                        fallbackTitle = slug?.let(::humanizeSlug) ?: seriesId,
                    )
                } else null
            }
            "mangafire.to" -> {
                if (segments.size >= 2 && segments[0] == "manga" && SLUG_REGEX.matches(segments[1])) {
                    val slug = segments[1]
                    WebDeepLinkTarget(
                        sourceId = "mangafire",
                        canonicalUrl = "https://mangafire.to/manga/$slug",
                        fallbackTitle = humanizeSlug(slug),
                    )
                } else null
            }
            "comix.to" -> {
                if (segments.size >= 2 && segments[0] == "title" && SLUG_REGEX.matches(segments[1])) {
                    val slug = segments[1]
                    WebDeepLinkTarget(
                        sourceId = "comix",
                        canonicalUrl = "https://comix.to/title/$slug",
                        fallbackTitle = humanizeSlug(slug),
                    )
                } else null
            }
            "nhentai.net" -> {
                if (segments.size >= 2 && segments[0] == "g" && DIGITS_REGEX.matches(segments[1])) {
                    val id = segments[1]
                    WebDeepLinkTarget(
                        sourceId = "nhentai",
                        canonicalUrl = "https://nhentai.net/g/$id/",
                        fallbackTitle = "nHentai #$id",
                    )
                } else null
            }
            "hitomi.la" -> {
                val match = HITOMI_PATH_REGEX.matchEntire(rawPath) ?: return null
                val galleryId = match.groupValues[2]
                WebDeepLinkTarget(
                    sourceId = "hitomi",
                    canonicalUrl = "https://hitomi.la$rawPath",
                    fallbackTitle = "Hitomi #$galleryId",
                )
            }
            "asuracomic.net" -> {
                if (segments.size >= 2 && segments[0] == "series" && SLUG_REGEX.matches(segments[1])) {
                    val slug = segments[1]
                    WebDeepLinkTarget(
                        sourceId = "asurascans",
                        canonicalUrl = "https://asuracomic.net/series/$slug",
                        fallbackTitle = humanizeSlug(slug),
                    )
                } else null
            }
            else -> null
        }
    }

    private fun humanizeSlug(slug: String): String =
        slug.replace('-', ' ').replace('_', ' ').trim().ifBlank { slug }
}
