package com.haise.jiyu.util

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DescriptionMarkdownTest {

    @Test
    fun `dandadan markdown rule bold and link render cleanly`() {
        val raw = "After being rejected...\n___\n**Official English Volumes:** [VIZ](https://www.viz.com/dandadan)"
        val styled = formatDescriptionMarkdown(raw, boldColor = Color.White, linkColor = Color.Cyan)

        assertFalse(styled.text.contains("___"))
        assertFalse(styled.text.contains("**"))
        assertFalse(styled.text.contains("https://"))
        assertTrue(styled.text.contains("Official English Volumes:"))
        assertTrue(styled.text.contains("VIZ"))

        val boldSpan = styled.spanStyles.first { it.item.fontWeight == FontWeight.SemiBold }
        assertEquals("Official English Volumes:", styled.text.substring(boldSpan.start, boldSpan.end))

        val linkSpan = styled.spanStyles.first { it.item.color == Color.Cyan }
        assertEquals("VIZ", styled.text.substring(linkSpan.start, linkSpan.end))
    }

    @Test
    fun `html tags line breaks and entities are decoded cleanly`() {
        val raw = "<p>Tom &amp; Jerry<br/>Line 2 &#39;quoted&#39; &quot;hi&quot; &lt;ok&gt; &nbsp;end &#x21;</p>"
        val clean = normalizeDescriptionText(raw)
        assertEquals("Tom & Jerry\nLine 2 'quoted' \"hi\" <ok>  end !", clean)
    }

    @Test
    fun `italic markdown styles words but ignores snake_case`() {
        val raw = "Use *italic* and _emph_ while keeping foo_bar_baz untouched."
        val styled = formatDescriptionMarkdown(raw, boldColor = Color.White, linkColor = Color.Cyan)

        assertEquals("Use italic and emph while keeping foo_bar_baz untouched.", styled.text)
        val italics = styled.spanStyles
            .filter { it.item.fontStyle == FontStyle.Italic }
            .map { styled.text.substring(it.start, it.end) }
        assertEquals(listOf("italic", "emph"), italics)
    }

    @Test
    fun `headings list bullets and escaped punctuation normalize cleanly`() {
        val raw = "# Synopsis\n- First item\n* Second \\*item\\*\n---\n\n\nTail"
        val clean = normalizeDescriptionText(raw)
        assertEquals("Synopsis\n• First item\n• Second *item*\n\nTail", clean)
    }

    @Test
    fun `plain text passes through unchanged`() {
        val raw = "A simple story about a quiet town."
        val styled = formatDescriptionMarkdown(raw, boldColor = Color.White, linkColor = Color.Cyan)
        assertEquals(raw, styled.text)
        assertTrue(styled.spanStyles.isEmpty())
    }

    @Test
    fun `markdown links with balanced parentheses in url strip cleanly`() {
        val raw = "Official: [Webnovel](https://www.webnovel.com/comic/only-i-level-up-(solo-leveling)_15227640605485101), [Pixiv](https://example.com/a(b))"
        val styled = formatDescriptionMarkdown(raw, boldColor = Color.White, linkColor = Color.Cyan)
        assertEquals("Official: Webnovel, Pixiv", styled.text)
        val links = styled.spanStyles
            .filter { it.item.color == Color.Cyan }
            .map { styled.text.substring(it.start, it.end) }
        assertEquals(listOf("Webnovel", "Pixiv"), links)
    }
}
