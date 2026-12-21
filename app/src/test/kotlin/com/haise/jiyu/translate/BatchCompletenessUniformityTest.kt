package com.haise.jiyu.translate

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JIYU-95 uniformizace kontroly úplnosti dávky napříč překladovými cestami:
 * - [badPositionalTranslationIndices] sdílí kritéria (blank/marker/verbatim/loop/ztracená věta)
 *   pro poziční cesty (Groq/OpenRouter/Mistral/Byok), které nemají id-keyed echo jako Gemini.
 * - Byok větev dřív neměla žádnou kvalitativní opravu, Groq nehlídal ztracenou větu.
 *
 * Jazyková celodávková pojistka (isWrongTargetLanguage) se v JVM testech nevyhodnotí
 * (ML Kit není dostupný, identifyLanguageCode degraduje na null) - testuje se proto jen
 * přes injektovaný identifyLanguage parametr v TranslationMerge testech.
 */
class BatchCompletenessUniformityTest {

    // ---------- badPositionalTranslationIndices ----------

    @Test
    fun `clean translations produce no bad indices`() {
        val originals = listOf("Hello there.", "Take him away.")
        val translations = listOf("Ahoj.", "Vezmi ho pryč.")
        assertTrue(badPositionalTranslationIndices(originals, translations).isEmpty())
    }

    @Test
    fun `blank, marker, verbatim copy, loop and dropped sentence are all flagged`() {
        val originals = listOf(
            "Take him to the hospital.",
            "Take him to the hospital.",
            "Take him to the hospital.",
            "Take him to the hospital.",
            "WE NEED TO HURRY! THE FOOD WON'T LAST MUCH LONGER...",
        )
        val translations = listOf(
            "",
            GeminiUltraPrompt.UNTRANSLATED_MARKER,
            "Take him to the hospital.", // verbatim copy
            "hospitalized hospitalized hospitalized hospitalized hospitalized", // loop
            "Jídlo už dlouho nevydrží", // první věta zahozena - 0 hranic < 2 v originálu
        )
        assertEquals(listOf(0, 1, 2, 3, 4), badPositionalTranslationIndices(originals, translations))
    }

    @Test
    fun `compressed single sentence translation is not flagged`() {
        // Jedna věta v originálu - komprese do kratší češtiny je legitimní (viz prompt).
        val originals = listOf("WE NEED TO HURRY WITH THE HARVEST!")
        val translations = listOf("Musíme pospíšit!")
        assertTrue(badPositionalTranslationIndices(originals, translations).isEmpty())
    }

    // ---------- mergePositionalRetry ----------

    @Test
    fun `retry merge replaces only the bad positions`() {
        val merged = mergePositionalRetry(
            translations = listOf("dobrý", "LOOP LOOP LOOP", "taky dobrý"),
            badIndices = listOf(1),
            retryTranslations = listOf("opravený"),
        )
        assertEquals(listOf("dobrý", "opravený", "taky dobrý"), merged)
    }

    @Test
    fun `count-mismatched retry response is discarded entirely`() {
        val original = listOf("dobrý", "LOOP LOOP LOOP")
        val merged = mergePositionalRetry(
            translations = original,
            badIndices = listOf(1),
            retryTranslations = emptyList(), // model nevrátil nic - nedůvěryhodné
        )
        assertEquals(original, merged)
    }

    // ---------- translateWithGroq: ztracená věta jako retry trigger ----------

    private fun classified(text: String) = ClassifiedBubble(
        raw = RawTextBlock(text = text, leftF = 0f, topF = 0f, rightF = 0.1f, bottomF = 0.1f),
        sizeTag = SizeTag.MEDIUM,
        bubbleType = BubbleType.SPEECH,
        isSfx = false,
        lineCount = 1,
    )

    private fun groqRepository(groqClient: GroqTranslateClient) = TranslateRepository(
        context = mockk(relaxed = true),
        ocrEngine = mockk(relaxed = true),
        pageBitmapLoader = mockk(relaxed = true),
        groqClient = groqClient,
        geminiClient = mockk(relaxed = true),
        glossaryRepository = mockk(relaxed = true),
        providerHealth = mockk(relaxed = true),
        mangaDao = mockk(relaxed = true),
        dao = mockk(relaxed = true),
        novelDao = mockk(relaxed = true),
        manualDao = mockk(relaxed = true),
        byokClient = mockk(relaxed = true),
        googleWebClient = mockk(relaxed = true),
    )

    @Test
    fun `groq batch missing a sentence is retried once and retry wins`() = runTest {
        val original = "WE NEED TO HURRY THE HARVEST! THE FOOD WON'T LAST MUCH LONGER..."
        val groqClient = mockk<GroqTranslateClient>()
        // Jeden stub s returnsMany - dávka má jedinou bublinu, takže retry postiženého
        // indexu volá se STEJNÝMI argumenty jako původní dávka a dva stejné stuby by se
        // v mockk přebily (poslední by vyhrál pro obě volání).
        coEvery {
            groqClient.translateBatch(
                texts = listOf(original),
                targetLanguage = "Czech", sourceLanguage = "Auto", glossary = emptyMap(),
                provider = "groq", mangaContext = "", previousLines = emptyList(), onModel = any(),
            )
        } returnsMany listOf(
            listOf("Jídlo už dlouho nevydrží"),
            listOf("Musíme pospíšit se sklizní! Jídlo už dlouho nevydrží..."),
        )
        val result = groqRepository(groqClient).translateWithGroq(
            classified = listOf(classified(original)),
            glossary = emptyMap(),
            targetLanguage = "Czech",
            sourceLanguage = "Auto",
            mangaId = "m1",
        )
        assertEquals(
            "Musíme pospíšit se sklizní! Jídlo už dlouho nevydrží...",
            result?.get(0)?.translatedText,
        )
    }

    // ---------- translateWithByok: kvalitativní oprava existuje ----------

    private fun byokRepository(byokClient: ByokTranslateClient) = TranslateRepository(
        context = mockk(relaxed = true),
        ocrEngine = mockk(relaxed = true),
        pageBitmapLoader = mockk(relaxed = true),
        groqClient = mockk(relaxed = true),
        geminiClient = mockk(relaxed = true),
        glossaryRepository = mockk(relaxed = true),
        providerHealth = mockk(relaxed = true),
        mangaDao = mockk(relaxed = true),
        dao = mockk(relaxed = true),
        novelDao = mockk(relaxed = true),
        manualDao = mockk(relaxed = true),
        byokClient = byokClient,
        googleWebClient = mockk(relaxed = true),
    )

    @Test
    fun `byok repetition loop is retried once and retry wins`() = runTest {
        val byokClient = mockk<ByokTranslateClient>()
        coEvery {
            byokClient.translateBatch(
                texts = listOf("Take him to the hospital."),
                targetLanguage = "Czech", sourceLanguage = "Auto", glossary = emptyMap(),
            )
        } returnsMany listOf(
            listOf("hospitalized hospitalized hospitalized hospitalized hospitalized"),
            listOf("Odvez ho do nemocnice."),
        )
        val result = byokRepository(byokClient).translateWithByok(
            classified = listOf(classified("Take him to the hospital.")),
            glossary = emptyMap(),
            targetLanguage = "Czech",
            sourceLanguage = "Auto",
        )
        assertEquals("Odvez ho do nemocnice.", result?.get(0)?.translatedText)
    }

    @Test
    fun `byok good translation is not retried`() = runTest {
        val byokClient = mockk<ByokTranslateClient>()
        coEvery {
            byokClient.translateBatch(
                texts = listOf("Hello there."),
                targetLanguage = "Czech", sourceLanguage = "Auto", glossary = emptyMap(),
            )
        } returns listOf("Ahoj.")
        val result = byokRepository(byokClient).translateWithByok(
            classified = listOf(classified("Hello there.")),
            glossary = emptyMap(),
            targetLanguage = "Czech",
            sourceLanguage = "Auto",
        )
        assertEquals("Ahoj.", result?.get(0)?.translatedText)
        coVerify(exactly = 1) { byokClient.translateBatch(any(), any(), any(), any()) }
    }

    @Test
    fun `byok count mismatch still distrusts the whole batch`() = runTest {
        val byokClient = mockk<ByokTranslateClient>()
        coEvery {
            byokClient.translateBatch(any(), any(), any(), any())
        } returns emptyList()
        val result = byokRepository(byokClient).translateWithByok(
            classified = listOf(classified("Take him to the hospital.")),
            glossary = emptyMap(),
            targetLanguage = "Czech",
            sourceLanguage = "Auto",
        )
        assertEquals(null, result)
    }
}
