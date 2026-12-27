package com.haise.jiyu.ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import com.haise.jiyu.util.findSearchHighlightRanges

/** Žlutý zvýrazňovač nad tmavým tématem Jiyu (kontrast textu ~14,9:1). */
val SearchHighlightBackground = Color(0xFFFFE047)
val SearchHighlightTextColor = Color(0xFF0A0F1D)

/**
 * Zvýrazní v [title] všechna slova/fráze z vyhledávacího dotazu [query] žlutým
 * pozadím zvýrazňovače a kontrastním tmavým písmem. Při prázdném dotazu vrací čistý text.
 */
fun buildHighlightedTitle(title: String, query: String): AnnotatedString {
    val ranges = findSearchHighlightRanges(title, query)
    if (ranges.isEmpty()) return AnnotatedString(title)
    val style = SpanStyle(
        background = SearchHighlightBackground,
        color = SearchHighlightTextColor,
        fontWeight = FontWeight.Bold,
    )
    return buildAnnotatedString {
        append(title)
        for (range in ranges) {
            val start = range.first.coerceIn(0, title.length)
            val end = (range.last + 1).coerceIn(start, title.length)
            if (end > start) addStyle(style, start, end)
        }
    }
}
