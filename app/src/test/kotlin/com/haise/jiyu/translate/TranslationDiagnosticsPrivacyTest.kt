package com.haise.jiyu.translate

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** Release diagnostika nesmí nést obsah čtení (audit SEC-09) - viz [withoutReadingContent]. */
class TranslationDiagnosticsPrivacyTest {

    @Test
    fun `texts and identifiers are dropped, counts and geometry stay`() {
        val entry = JSONObject()
            .put("kind", "render_page")
            .put("chapterId", "src::secret-title")
            .put("pageUrl", "https://cdn.example.com/secret-title/1.jpg?token=abc")
            .put("coverage", JSONObject().put("translated", 3))
            .put(
                "bubbles",
                JSONArray().put(
                    JSONObject()
                        .put("original", "secret line").put("translated", "secret line").put("display", "secret line")
                        .put("lintTokens", JSONArray(listOf("secret")))
                        .put("src", "google_web")
                        .put("box", JSONArray(listOf(0.1, 0.2, 0.3, 0.4))),
                ),
            )

        val clean = entry.withoutReadingContent()

        assertFalse(clean.toString().contains("secret"))
        assertEquals(3, clean.getJSONObject("coverage").getInt("translated"))
        val bubble = clean.getJSONArray("bubbles").getJSONObject(0)
        assertEquals("google_web", bubble.getString("src"))
        assertEquals(4, bubble.getJSONArray("box").length())
    }
}
