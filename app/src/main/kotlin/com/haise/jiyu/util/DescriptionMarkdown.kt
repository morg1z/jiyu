package com.haise.jiyu.util

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight

private val HTML_LINE_BREAK_REGEX = Regex("(?i)<br\\s*/?>|</p>")
private val HTML_TAG_REGEX = Regex("</?(?:b|i|em|strong|p|u|s|ul|ol|li|div|span|a|hr)(?:\\s[^>]*)?/?>", RegexOption.IGNORE_CASE)
private val NUMERIC_ENTITY_REGEX = Regex("&#(\\d+);")
private val HEX_ENTITY_REGEX = Regex("&#[xX]([0-9a-fA-F]+);")
private val HR_LINE_REGEX = Regex("^\\s*(?:---+|\\*\\*\\*+|___+)\\s*$", RegexOption.MULTILINE)
private val HEADING_PREFIX_REGEX = Regex("^#{1,6}\\s+", RegexOption.MULTILINE)
private val LIST_BULLET_REGEX = Regex("^\\s*[-*]\\s+", RegexOption.MULTILINE)
private val ESCAPED_PUNCT_REGEX = Regex("\\\\([*_\\[\\]()\\-])")
private val MULTI_NEWLINE_REGEX = Regex("\\n{3,}")

private val INLINE_MARKDOWN_REGEX = Regex(
    "\\[([^\\]]+)]\\((https?://(?:[^()\\s]|\\([^()\\s]*\\))+)\\)" +
        "|\\*\\*([^*\\n]+?)\\*\\*" +
        "|__([^_\\n]+?)__" +
        "|\\*([^\\s*](?:[^*\\n]*?[^\\s*])?)\\*" +
        "|(?<![A-Za-z0-9_])_([^\\s_](?:[^_\\n]*?[^\\s_])?)_(?![A-Za-z0-9_])",
)

/**
 * Normalizes source descriptions (Markdown rules/headings/bullets, common HTML tags/entities)
 * into clean plain text suitable for inline Markdown styling.
 */
internal fun normalizeDescriptionText(raw: String): String {
    if (raw.isBlank()) return ""
    var s = raw.replace("\r\n", "\n").replace("\r", "\n")
    s = s.replace(HTML_LINE_BREAK_REGEX, "\n")
    s = s.replace(HTML_TAG_REGEX, "")
    s = decodeHtmlEntities(s)
    s = s.replace(HR_LINE_REGEX, "")
    s = s.replace(HEADING_PREFIX_REGEX, "")
    s = s.replace(LIST_BULLET_REGEX, "• ")
    s = s.replace(ESCAPED_PUNCT_REGEX, "$1")
    s = s.replace(MULTI_NEWLINE_REGEX, "\n\n")
    return s.trim()
}

private fun decodeHtmlEntities(input: String): String {
    var s = input
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&nbsp;", " ")
    s = NUMERIC_ENTITY_REGEX.replace(s) { m ->
        m.groupValues[1].toIntOrNull()?.takeIf { it in 1..0x10FFFF }?.let { String(Character.toChars(it)) } ?: m.value
    }
    s = HEX_ENTITY_REGEX.replace(s) { m ->
        m.groupValues[1].toIntOrNull(16)?.takeIf { it in 1..0x10FFFF }?.let { String(Character.toChars(it)) } ?: m.value
    }
    return s
}

/**
 * Renders normalized source description text with clean inline Markdown styling
 * (`[label](url)`, `**bold**`, `__bold__`, `*italic*`, `_italic_`) without raw syntax clutter
 * or clickable spans that would conflict with the collapsible description card.
 */
fun formatDescriptionMarkdown(raw: String, boldColor: Color, linkColor: Color): AnnotatedString {
    val clean = normalizeDescriptionText(raw)
    if (clean.isEmpty()) return AnnotatedString("")
    return buildAnnotatedString {
        var cursor = 0
        for (match in INLINE_MARKDOWN_REGEX.findAll(clean)) {
            if (match.range.first > cursor) {
                append(clean.substring(cursor, match.range.first))
            }
            val linkLabel = match.groups[1]?.value
            val boldStars = match.groups[3]?.value
            val boldUnders = match.groups[4]?.value
            val italicStar = match.groups[5]?.value
            val italicUnder = match.groups[6]?.value
            when {
                linkLabel != null -> {
                    pushStyle(SpanStyle(color = linkColor, fontWeight = FontWeight.Medium))
                    append(linkLabel)
                    pop()
                }
                boldStars != null -> {
                    pushStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = boldColor))
                    append(boldStars)
                    pop()
                }
                boldUnders != null -> {
                    pushStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = boldColor))
                    append(boldUnders)
                    pop()
                }
                italicStar != null -> {
                    pushStyle(SpanStyle(fontStyle = FontStyle.Italic))
                    append(italicStar)
                    pop()
                }
                italicUnder != null -> {
                    pushStyle(SpanStyle(fontStyle = FontStyle.Italic))
                    append(italicUnder)
                    pop()
                }
                else -> append(match.value)
            }
            cursor = match.range.last + 1
        }
        if (cursor < clean.length) {
            append(clean.substring(cursor))
        }
    }
}
