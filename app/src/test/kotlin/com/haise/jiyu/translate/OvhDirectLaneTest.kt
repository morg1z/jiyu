package com.haise.jiyu.translate

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * OVH direct lane - keyless OVHcloud AI endpoint volaný přímo ze zařízení.
 *
 * Proč tenhle lane existuje: rate limit keyless OVH endpointu (2 req/min/IP/model) je
 * per-IP. Přes proxy se jeden košík edge funkce sdílel všemi uživateli najednou, takže
 * lane byl v praxi nepoužitelný; direct má každé zařízení košík vlastní a nepotřebuje
 * ani Supabase session - je to poslední LLM kvalita před pádem na Google Translate,
 * která funguje i bez loginu a i když jsou všechny API klíče mrtvé.
 *
 * Prompt je věrný port proxy promptu (systemPromptFor v translate-proxy/index.ts) -
 * invarianty tady hlídají, aby se obě cesty nerozjely: direct lane má překládat
 * stejnou kvalitou jako proxy lanes.
 */
class OvhDirectPromptTest {

    private fun mangaPrompt(
        targetLanguage: String = "Czech",
        sourceLanguage: String = "Auto",
        glossary: Map<String, String> = emptyMap(),
        mangaContext: String = "",
        previousLines: List<String> = emptyList(),
    ): String = OvhDirectPrompt.buildSystemPrompt(
        mode = "manga",
        targetLanguage = targetLanguage,
        sourceLanguage = sourceLanguage,
        glossary = glossary,
        mangaContext = mangaContext,
        previousLines = previousLines,
    )

    @Test
    fun `czech target carries declension and gender instructions`() {
        val prompt = mangaPrompt(targetLanguage = "Czech")
        assertTrue(prompt.contains("decline every English-spelled name"))
        assertTrue(prompt.contains("never invent the speaker's gender"))
        assertTrue(prompt.contains("tykani"))
    }

    @Test
    fun `non-czech target omits czech-specific instructions`() {
        val prompt = mangaPrompt(targetLanguage = "English")
        assertFalse(prompt.contains("decline every English-spelled name"))
        assertFalse(prompt.contains("never invent the speaker's gender"))
        // Name handling jako takové zůstává pro všechny jazyky.
        assertTrue(prompt.contains("character names, place names"))
    }

    @Test
    fun `ocr noise tolerance is part of manga prompt`() {
        // Bez ní model zkomoleniny překládal doslova ("MAKE6" jako "make" s číslicí) -
        // viz NALEZ v proxy. Direct lane nesmí tahle pravidla ztratit.
        assertTrue(mangaPrompt().contains("garbled"))
        assertTrue(mangaPrompt().contains("MAKE6"))
    }

    @Test
    fun `glossary entries are embedded as exact-translation clauses`() {
        val prompt = mangaPrompt(glossary = mapOf("POPOCHITA" to "Počita"))
        assertTrue(prompt.contains("MUST be translated exactly as specified"))
        assertTrue(prompt.contains("- \"POPOCHITA\" → \"Počita\""))
    }

    @Test
    fun `work context and continuity lines ride in the system prompt`() {
        val prompt = mangaPrompt(
            mangaContext = "Název: \"Vagabond\" (manga)",
            previousLines = listOf("První věta.", "Druhá věta."),
        )
        assertTrue(prompt.contains("You are translating this work: Název: \"Vagabond\" (manga)"))
        assertTrue(prompt.contains("do NOT translate or repeat them"))
        assertTrue(prompt.contains("- První věta."))
    }

    @Test
    fun `source language clause present only when known`() {
        assertTrue(mangaPrompt(sourceLanguage = "Japanese").contains("from Japanese Czech translations"))
        assertFalse(mangaPrompt(sourceLanguage = "Auto").contains("from Auto"))
    }

    @Test
    fun `novel mode uses literary translator framing`() {
        val prompt = OvhDirectPrompt.buildSystemPrompt(
            mode = "novel",
            targetLanguage = "Czech",
            sourceLanguage = "Auto",
            glossary = emptyMap(),
            mangaContext = "",
            previousLines = emptyList(),
        )
        assertTrue(prompt.contains("professional literary translator specializing in light novels"))
        assertTrue(prompt.contains("idiomatic Czech prose"))
        assertFalse(prompt.contains("speech bubble"))
    }

    @Test
    fun `answer format is bare json array`() {
        assertTrue(mangaPrompt().contains("Return ONLY the JSON array, no explanations, no markdown."))
    }
}

/**
 * Tělo požadavku na keyless OVH endpoint - OpenAI-compatible chat completions.
 */
class OvhDirectRequestBodyTest {

    @Test
    fun `request body carries model system and user messages`() {
        val json = JSONObject(buildOvhDirectRequestBody("gpt-oss-120b", "SYS", "[\"a\"]"))
        assertEquals("gpt-oss-120b", json.getString("model"))
        assertEquals(0.1, json.getDouble("temperature"), 0.001)
        assertEquals(0.3, json.getDouble("frequency_penalty"), 0.001)
        assertEquals(4096, json.getInt("max_tokens"))
        val messages = json.getJSONArray("messages")
        assertEquals("system", messages.getJSONObject(0).getString("role"))
        assertEquals("SYS", messages.getJSONObject(0).getString("content"))
        assertEquals("user", messages.getJSONObject(1).getString("role"))
        assertEquals("[\"a\"]", messages.getJSONObject(1).getString("content"))
        // Keyless endpoint - žádné auth pole se do těla nepřidává (jde přes hlavičky,
        // které zde záměrně nejsou vůbec - endpoint je anonymní).
        assertFalse(json.has("Authorization"))
    }
}

/**
 * Parsování odpovědi direct OVH endpointu - rotace spoléhá na to, že zmetková odpověď
 * jednoho modelu vrátí null a zkusí se další, ne že se zmetek přijme jako překlad.
 */
class OvhDirectResponseParseTest {

    private fun responseWithContent(content: String): String =
        JSONObject().apply {
            put("choices", org.json.JSONArray().put(JSONObject().apply {
                put("message", JSONObject().apply { put("content", content) })
            }))
        }.toString()

    @Test
    fun `plain json array response parses to translations`() {
        val result = parseOvhDirectResponse(responseWithContent("[\"Ahoj\",\"Světe\"]"))
        assertEquals(listOf("Ahoj", "Světe"), result)
    }

    @Test
    fun `think tags are stripped before parsing`() {
        // Reasoning modely (DeepSeek/Qwen) občas i v instruct režimu vyplodí <think>
        // předmluvu - bez stripnutí by se JSON array nikdy nenašel.
        val content = "<think>Let me translate these strings carefully.</think>[\"Ahoj\"]"
        assertEquals(listOf("Ahoj"), parseOvhDirectResponse(responseWithContent(content)))
    }

    @Test
    fun `markdown fences are stripped`() {
        assertEquals(
            listOf("Ahoj"),
            parseOvhDirectResponse(responseWithContent("```json\n[\"Ahoj\"]\n```")),
        )
    }

    @Test
    fun `prose instead of json array yields null so rotation continues`() {
        assertNull(parseOvhDirectResponse(responseWithContent("Sure! Here are your translations: ...")))
    }

    @Test
    fun `empty content yields null`() {
        assertNull(parseOvhDirectResponse(responseWithContent("")))
        assertNull(parseOvhDirectResponse(responseWithContent("<think>only thinking, no answer</think>")))
    }

    @Test
    fun `non-string items yield null - batch is untrustworthy`() {
        // Poziční párování v translateWithGroq stojí na string položkách; číslo/objekt
        // v poli znamená modelovo nedorozumění a dávka se má zkusit na jiném modelu.
        assertNull(parseOvhDirectResponse(responseWithContent("[\"Ahoj\", 42]")))
    }

    @Test
    fun `malformed response json yields null`() {
        assertNull(parseOvhDirectResponse("not json at all"))
        assertNull(parseOvhDirectResponse("{}"))
    }

    @Test
    fun `unicode content survives round trip`() {
        assertEquals(
            listOf("坐井观天 → „Sedět v jámě a dívat se na oblohu“"),
            parseOvhDirectResponse(responseWithContent("[\"坐井观天 → „Sedět v jámě a dívat se na oblohu“\"]")),
        )
    }
}
