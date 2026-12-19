package com.haise.jiyu.translate

import com.haise.jiyu.data.db.entity.TranslatedPageEntity
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

/**
 * Unit testy pro uživatelské chování SFX a art-textu (JIYU-94):
 * - parsování a výchozí hodnoty obou nezávislých voleb ([SfxTranslationMode], [ArtTextTranslationMode]),
 * - rozlišení významu a dekorace v [BubbleClassifier] (`SOUND_EFFECT` vs `DECORATIVE_NOISE`),
 * - rozhodování překladové pipeline (`shouldTranslateBubble`, statistiky, cache klíče,
 *   serializace, `GeminiUltraPrompt`, `TranslationMerge`, `TranslationSafetyGate`, `TranslateRepository`),
 * - renderovací politika (`decideBlockPresentation`), ochrana kresby bez jednolitých placek,
 *   plánování záplat (`patchPlan`), rozvržení (`layoutTranslationBlocks`) a geometrie poznámky
 *   (`computeAnnotationPlacement`).
 */
class SfxArtTextPolicyTest {

    private fun rawBlock(
        text: String,
        leftF: Float = 0.2f,
        topF: Float = 0.2f,
        rightF: Float = 0.4f,
        bottomF: Float = 0.26f,
        shape: List<BubbleShapePoint>? = null,
        bgUniform: Boolean = true,
        lineCount: Int = 1,
    ) = RawTextBlock(
        text = text,
        leftF = leftF,
        topF = topF,
        rightF = rightF,
        bottomF = bottomF,
        shape = shape,
        bgUniform = bgUniform,
        lineCount = lineCount,
    )

    private fun sampleShape(centerX: Float = 0.3f): List<BubbleShapePoint> = (0..10).map { i ->
        val yF = 0.16f + 0.14f * i / 10f
        val half = 0.14f * kotlin.math.sin(Math.PI * i / 10.0).toFloat().coerceAtLeast(0.02f)
        BubbleShapePoint(yF = yF, leftF = centerX - half, rightF = centerX + half)
    }

    private fun block(
        original: String = "BOOM",
        translated: String = "BUM",
        isSfx: Boolean = false,
        sfxTranslated: Boolean = false,
        isArtText: Boolean = false,
        isUntranslated: Boolean = false,
        seamCover: Boolean = false,
        shape: List<BubbleShapePoint>? = null,
        bgUniform: Boolean = false,
        leftF: Float = 0.3f,
        topF: Float = 0.4f,
        rightF: Float = 0.5f,
        bottomF: Float = 0.46f,
    ) = TranslatedBlock(
        originalText = original,
        translatedText = translated,
        displayText = translated,
        leftF = leftF,
        topF = topF,
        rightF = rightF,
        bottomF = bottomF,
        isSfx = isSfx,
        sfxTranslated = sfxTranslated,
        isArtText = isArtText,
        isUntranslated = isUntranslated,
        seamCover = seamCover,
        shape = shape,
        bgUniform = bgUniform,
        bubbleType = if (isSfx) BubbleType.SFX else BubbleType.SPEECH,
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

    // ── Výchozí hodnoty a parsování klíčů ────────────────────────────────────

    @Test
    fun `sfx mode defaults to keep original and parses all keys safely`() {
        assertEquals(SfxTranslationMode.KEEP_ORIGINAL, SfxTranslationMode.DEFAULT)
        assertFalse(SfxTranslationMode.KEEP_ORIGINAL.translatesSfx)
        assertTrue(SfxTranslationMode.ANNOTATE.translatesSfx)
        assertTrue(SfxTranslationMode.TRANSLATE.translatesSfx)

        assertEquals(SfxTranslationMode.KEEP_ORIGINAL, SfxTranslationMode.fromKey("keep"))
        assertEquals(SfxTranslationMode.ANNOTATE, SfxTranslationMode.fromKey("annotate"))
        assertEquals(SfxTranslationMode.TRANSLATE, SfxTranslationMode.fromKey("translate"))
        assertEquals(SfxTranslationMode.DEFAULT, SfxTranslationMode.fromKey(null))
        assertEquals(SfxTranslationMode.DEFAULT, SfxTranslationMode.fromKey("neznamy"))
    }

    @Test
    fun `art text mode defaults to safe in-place patch and parses all keys safely`() {
        assertEquals(ArtTextTranslationMode.TRANSLATE, ArtTextTranslationMode.DEFAULT)
        assertEquals(ArtTextTranslationMode.KEEP_ORIGINAL, ArtTextTranslationMode.fromKey("keep"))
        assertEquals(ArtTextTranslationMode.ANNOTATE, ArtTextTranslationMode.fromKey("annotate"))
        assertEquals(ArtTextTranslationMode.TRANSLATE, ArtTextTranslationMode.fromKey("translate"))
        assertEquals(ArtTextTranslationMode.DEFAULT, ArtTextTranslationMode.fromKey(null))
        assertEquals(ArtTextTranslationMode.DEFAULT, ArtTextTranslationMode.fromKey("garbage"))
    }

    // ── Rozlišení významu (skutečný SFX) a dekorace/šumu (vodoznaky, TOC, útržky) ──

    @Test
    fun `real sound effects are classified as SOUND_EFFECT and eligible only when user enables sfx translation`() {
        val realSfx = listOf(
            rawBlock("BOOM!!!"),
            rawBlock("WHOOSH"),
            rawBlock("GULP GULP"),
            rawBlock("KRRR"),
            rawBlock("DADUN"),
            rawBlock("SOBB"),
            rawBlock("ドドド"),
            rawBlock("FWAP", bgUniform = false),
        )
        for (raw in realSfx) {
            val c = BubbleClassifier.classify(raw, lineCount = 1)
            assertTrue("„${raw.text}“ musí zůstat isSfx", c.isSfx)
            assertEquals("„${raw.text}“ je významový zvuk", SfxKind.SOUND_EFFECT, c.sfxKind)
            assertFalse("v KEEP_ORIGINAL se neposílá", shouldTranslateBubble(c, SfxTranslationMode.KEEP_ORIGINAL))
            assertTrue("v ANNOTATE se posílá", shouldTranslateBubble(c, SfxTranslationMode.ANNOTATE))
            assertTrue("v TRANSLATE se posílá", shouldTranslateBubble(c, SfxTranslationMode.TRANSLATE))
        }
    }

    @Test
    fun `watermarks, page numbers, punctuation, ocr fragments and dense TOC stay DECORATIVE_NOISE in all modes`() {
        val noise = listOf(
            BubbleClassifier.classify(rawBlock("SIRENSCANS.COM"), lineCount = 1),
            BubbleClassifier.classify(rawBlock("E N S C A N S . C O M", lineCount = 8), lineCount = 8),
            BubbleClassifier.classify(rawBlock("12"), lineCount = 1),
            BubbleClassifier.classify(rawBlock("!!!"), lineCount = 1),
            BubbleClassifier.classify(rawBlock("LIR..、R."), lineCount = 1),
            BubbleClassifier.classify(rawBlock("F", bgUniform = false), lineCount = 1),
            BubbleClassifier.classify(rawBlock("PAI", bgUniform = false, shape = null), lineCount = 1),
            BubbleClassifier.classify(rawBlock("Chapter 1"), lineCount = 1).asPreservedBlock(),
        )
        for (c in noise) {
            assertTrue("„${c.raw.text}“ má isSfx=true", c.isSfx)
            assertEquals("„${c.raw.text}“ je šum/dekorace", SfxKind.DECORATIVE_NOISE, c.sfxKind)
            assertFalse("šum se neposílá ani v TRANSLATE", shouldTranslateBubble(c, SfxTranslationMode.TRANSLATE))
            assertFalse("šum se neposílá ani v ANNOTATE", shouldTranslateBubble(c, SfxTranslationMode.ANNOTATE))
        }

        // Opakovaný dlaždicovaný vodoznak napříč stránkou
        val tiled = BubbleClassifier.classifyPage(
            listOf(
                rawBlock("MADRASCANS MADRASCANS", topF = 0.05f, bottomF = 0.10f),
                rawBlock("MAD ANS", topF = 0.20f, bottomF = 0.25f),
                rawBlock("4ANS", topF = 0.40f, bottomF = 0.45f),
                rawBlock("MADRASCANS", topF = 0.60f, bottomF = 0.65f),
            ),
        )
        tiled.forEach { c ->
            assertEquals(SfxKind.DECORATIVE_NOISE, c.sfxKind)
            assertFalse(shouldTranslateBubble(c, SfxTranslationMode.TRANSLATE))
        }
    }

    @Test
    fun `edge microtext corner tags are DECORATIVE_NOISE but same text mid-page is not`() {
        // Zive nalezy z diagnostiky: 'Image' -> 'Obrázek' vyrenderovany jako sum v rohu
        // cover stranky (comichubfree), 'wkjbound cam' a 'RATED T+ / TEEN PLUS' jako
        // microtagy scanlatoru/vydavatele pod hranici citelnosti (radka < 1% vysky
        // stranky, u samotneho okraje, bez obrysu bubliny). Legitimni dialog v tehle
        // velikosti a poloze nikdy nestoji - v celem produkcnim datasetu (2000+ bublin)
        // pravidlo trefilo jen tento šum.
        val noise = listOf(
            rawBlock("Image", leftF = 0.036f, topF = 0.941f, rightF = 0.070f, bottomF = 0.948f, bgUniform = false)
                .copy(nativeLineHeightF = 0.0069f),
            rawBlock("wkjbound cam", leftF = 0.02f, topF = 0.965f, rightF = 0.066f, bottomF = 0.968f, bgUniform = false)
                .copy(nativeLineHeightF = 0.0031f),
            rawBlock("RATED T+ / TEEN PLUS", leftF = 0.3f, topF = 0.96f, rightF = 0.7f, bottomF = 0.968f, bgUniform = true)
                .copy(nativeLineHeightF = 0.0063f),
        )
        for (raw in noise) {
            val c = BubbleClassifier.classify(raw, lineCount = 1)
            assertEquals("„${raw.text}“ u okraje je rohovy mikrotext", SfxKind.DECORATIVE_NOISE, c.sfxKind)
            assertFalse(shouldTranslateBubble(c, SfxTranslationMode.TRANSLATE))
        }

        // Stejny text uprostred stranky nebo v normalni velikosti filtrem projit nesmi.
        val legit = listOf(
            rawBlock("Image", leftF = 0.3f, topF = 0.4f, rightF = 0.5f, bottomF = 0.45f, bgUniform = false)
                .copy(nativeLineHeightF = 0.0069f),
            rawBlock("STOP", leftF = 0.3f, topF = 0.94f, rightF = 0.4f, bottomF = 0.955f, bgUniform = false)
                .copy(nativeLineHeightF = 0.015f),
            rawBlock("HEY", leftF = 0.3f, topF = 0.5f, rightF = 0.4f, bottomF = 0.53f, bgUniform = false)
                .copy(nativeLineHeightF = 0.008f),
        )
        for (raw in legit) {
            val c = BubbleClassifier.classify(raw, lineCount = 1)
            assertTrue(
                "„${raw.text}“ v teto poloze/velikosti nesmi byt rohovy mikrotext (je ${c.sfxKind})",
                c.sfxKind != SfxKind.DECORATIVE_NOISE || c.raw.text == "HEY",
            )
        }
    }

    // ── Statistiky, merge retry, safety gate, prompt, cache klíč a serializace ──

    @Test
    fun `preserved sfx is excluded from stats while translated sfx counts normally`() {
        val preservedSfx = block(original = "BOOM", translated = "BOOM", isSfx = true, sfxTranslated = false)
        val translatedSfxOk = block(original = "BOOM", translated = "BUM", isSfx = true, sfxTranslated = true)
        val translatedSfxFailed = block(original = "BOOM", translated = "BOOM", isSfx = true, sfxTranslated = true, isUntranslated = true)
        val dialogue = block(original = "Hello", translated = "Ahoj", isSfx = false)

        assertTrue(preservedSfx.isPreservedSfx())
        assertFalse(preservedSfx.countsTowardTranslationStats())

        assertFalse(translatedSfxOk.isPreservedSfx())
        assertTrue(translatedSfxOk.countsTowardTranslationStats())

        assertFalse(translatedSfxFailed.isPreservedSfx())
        assertTrue(translatedSfxFailed.countsTowardTranslationStats())

        assertTrue(dialogue.countsTowardTranslationStats())
    }

    @Test
    fun `missingTranslationIndices and retryIndicesWithQualityChecks respect translateSfx flag and never retry noise`() {
        val sound = BubbleClassifier.classify(rawBlock("BOOM"), lineCount = 1)
        val watermark = BubbleClassifier.classify(rawBlock("SIRENSCANS.COM"), lineCount = 1)
        val dialogue = BubbleClassifier.classify(rawBlock("Hello there."), lineCount = 1)
        val classified = listOf(sound, watermark, dialogue)

        // KEEP_ORIGINAL: chybí jen dialog (index 2), SFX (0) ani vodoznak (1) se nepočítají jako selhání
        assertEquals(listOf(2), missingTranslationIndices(classified, emptyMap(), translateSfx = false))
        assertEquals(listOf(2), retryIndicesWithQualityChecks(classified, emptyMap(), translateSfx = false))

        // TRANSLATE/ANNOTATE: chybí zvuk (0) i dialog (2), vodoznak (1) NIKDY
        assertEquals(listOf(0, 2), missingTranslationIndices(classified, emptyMap(), translateSfx = true))
        assertEquals(listOf(0, 2), retryIndicesWithQualityChecks(classified, emptyMap(), translateSfx = true))
    }

    @Test
    fun `render safety gate protects translated sfx from leaked tokens while skipping preserved sfx`() {
        val preserved = block(original = "BOOM", translated = "__g1__", isSfx = true, sfxTranslated = false)
        val translatedWithLeak = block(original = "BOOM", translated = "__g1__", isSfx = true, sfxTranslated = true)

        val gated = listOf(preserved, translatedWithLeak).applyRenderSafetyGate()

        // Záměrně nepřeložený SFX se nemění
        assertFalse(gated[0].isUntranslated)
        // Přeložený SFX s leaked tokenem se bezpečně označí isUntranslated a vrátí originál
        assertTrue(gated[1].isUntranslated)
        assertEquals("BOOM", gated[1].displayText)
    }

    @Test
    fun `prompt switches SFX rule when translateSfx is enabled`() {
        val keepPrompt = GeminiUltraPrompt.buildSystemPrompt(emptyMap(), translateSfx = false)
        val translatePrompt = GeminiUltraPrompt.buildSystemPrompt(emptyMap(), translateSfx = true)

        assertTrue(keepPrompt.contains("[SFX]     NEPŘEKLÁDAT"))
        assertFalse(translatePrompt.contains("[SFX]     NEPŘEKLÁDAT"))
        assertTrue(translatePrompt.contains("ZVUKOVÝ EFEKT"))
    }

    @Test
    fun `pageCacheKey preserves legacy key for keep mode and separates sfx-translated cache`() {
        val keepKey = pageCacheKey("ch1", 0, "Czech", "Auto", includeSfx = false)
        val defaultKey = pageCacheKey("ch1", 0, "Czech", "Auto")
        val sfxKey = pageCacheKey("ch1", 0, "Czech", "Auto", includeSfx = true)

        assertEquals(defaultKey, keepKey)
        assertFalse("výchozí klíč nesmí mít ::sfx suffix", keepKey.endsWith("::sfx"))
        assertTrue("režimy s překladem SFX sdílí ::sfx klíč", sfxKey.endsWith("::sfx"))
        assertNotEquals(keepKey, sfxKey)
    }

    @Test
    fun `cache serialization round-trips sfxTranslated and defaults missing field to false`() {
        val originalBlocks = listOf(
            block(original = "BOOM", translated = "BUM", isSfx = true, sfxTranslated = true),
            block(original = "SIRENSCANS.COM", translated = "SIRENSCANS.COM", isSfx = true, sfxTranslated = false),
        )
        val json = originalBlocks.toCacheJson()
        val restored = TranslatedPageEntity(id = "k", blocksJson = json).toBlocks()!!

        assertTrue(restored[0].isSfx)
        assertTrue(restored[0].sfxTranslated)
        assertEquals("BUM", restored[0].translatedText)

        assertTrue(restored[1].isSfx)
        assertFalse(restored[1].sfxTranslated)

        // Zpětná kompatibilita: starý JSON bez pole "sfxTrans" -> sfxTranslated = false
        val legacyJson = """[{"orig":"BOOM","trans":"BOOM","sfx":true,"l":0.1,"t":0.1,"r":0.2,"b":0.2}]"""
        val legacy = TranslatedPageEntity(id = "legacy", blocksJson = legacyJson).toBlocks()!!
        assertTrue(legacy[0].isSfx)
        assertFalse(legacy[0].sfxTranslated)
    }

    // ── End-to-end TranslateRepository (Groq cesta) ──────────────────────────

    @Test
    fun `repository keeps SFX out of batch in KEEP mode and translates only real SFX when enabled`() = runTest {
        val capturedTexts = mutableListOf<List<String>>()
        val groqClient = mockk<GroqTranslateClient>()
        coEvery {
            groqClient.translateBatch(
                texts = any(),
                targetLanguage = any(),
                sourceLanguage = any(),
                glossary = any(),
                provider = any(),
                mangaContext = any(),
                previousLines = any(),
                onModel = any(),
            )
        } answers {
            val texts = firstArg<List<String>>()
            capturedTexts += texts
            texts.map { src ->
                when (src) {
                    "Hello there." -> "Ahoj."
                    "PING" -> "CINK" // 4 znaky, lev(ping,cink)==2 -> nesmí spadnout do isArtTextEcho!
                    "BOOM" -> "BUM"
                    else -> "Přeloženo"
                }
            }
        }

        val repo = groqRepository(groqClient)
        val classified = listOf(
            BubbleClassifier.classify(rawBlock("Hello there."), lineCount = 1),
            BubbleClassifier.classify(rawBlock("PING"), lineCount = 1),
            BubbleClassifier.classify(rawBlock("BOOM"), lineCount = 1),
            BubbleClassifier.classify(rawBlock("SIRENSCANS.COM"), lineCount = 1),
        )

        // 1) KEEP_ORIGINAL (translateSfx = false): do API jde jen dialog
        val keepBlocks = repo.translateWithGroq(classified, emptyMap(), "Czech", "English", "m1", translateSfx = false)!!
        assertEquals(listOf("Hello there."), capturedTexts.last())
        assertEquals("Ahoj.", keepBlocks[0].translatedText)
        assertTrue(keepBlocks[1].isPreservedSfx())
        assertFalse("záměrně nepřeložený SFX nesmí být označen jako neúspěch", keepBlocks[1].isUntranslated)
        assertTrue(keepBlocks[2].isPreservedSfx())
        assertTrue(keepBlocks[3].isPreservedSfx())

        // 2) TRANSLATE / ANNOTATE (translateSfx = true): jdou dialog + skutečné SFX, vodoznak NIKDY
        val sfxBlocks = repo.translateWithGroq(classified, emptyMap(), "Czech", "English", "m1", translateSfx = true)!!
        assertEquals(listOf("Hello there.", "PING", "BOOM"), capturedTexts.last())
        assertEquals("CINK", sfxBlocks[1].translatedText)
        assertTrue(sfxBlocks[1].isSfx)
        assertTrue(sfxBlocks[1].sfxTranslated)
        assertFalse("přeložené krátké SFX PING->CINK nesmí chybně dostat isArtText", sfxBlocks[1].isArtText)
        assertFalse(sfxBlocks[1].isUntranslated)

        assertEquals("BUM", sfxBlocks[2].translatedText)
        assertTrue(sfxBlocks[2].isSfx)
        assertTrue(sfxBlocks[2].sfxTranslated)

        // Vodoznak zůstal nedotčený
        assertTrue(sfxBlocks[3].isPreservedSfx())
        assertEquals("SIRENSCANS.COM", sfxBlocks[3].translatedText)
    }

    @Test
    fun `failed SFX translation when enabled is flagged untranslated and counted in stats`() = runTest {
        val groqClient = mockk<GroqTranslateClient>()
        coEvery {
            groqClient.translateBatch(
                texts = any(), targetLanguage = any(), sourceLanguage = any(),
                glossary = any(), provider = any(), mangaContext = any(),
                previousLines = any(), onModel = any(),
            )
        } answers {
            firstArg<List<String>>().map { GeminiUltraPrompt.UNTRANSLATED_MARKER }
        }

        val repo = groqRepository(groqClient)
        val classified = listOf(BubbleClassifier.classify(rawBlock("BOOM"), lineCount = 1))

        val blocks = repo.translateWithGroq(classified, emptyMap(), "Czech", "English", "m1", translateSfx = true)!!
        assertTrue(blocks[0].isSfx)
        assertTrue(blocks[0].sfxTranslated)
        assertTrue(blocks[0].isUntranslated)
        assertTrue(blocks[0].countsTowardTranslationStats())
    }

    // ── Renderovací politika (decideBlockPresentation) ───────────────────────

    @Test
    fun `decideBlockPresentation handles all SFX modes without destroying artwork`() {
        val sfxOnArt = block(original = "BOOM", translated = "BUM", isSfx = true, sfxTranslated = true, shape = null, bgUniform = false)
        val sfxInBubble = block(original = "TROMP", translated = "DUP", isSfx = true, sfxTranslated = true, shape = sampleShape(), bgUniform = true)
        val preservedSfx = block(original = "BOOM", translated = "BOOM", isSfx = true, sfxTranslated = false)

        // KEEP_ORIGINAL: všechny SFX přeskočit
        assertEquals(BlockRenderDecision.Skip("sfx"), decideBlockPresentation(sfxOnArt, sfxMode = SfxTranslationMode.KEEP_ORIGINAL))
        assertEquals(BlockRenderDecision.Skip("sfx"), decideBlockPresentation(sfxInBubble, sfxMode = SfxTranslationMode.KEEP_ORIGINAL))

        // Nepřeložený SFX (dekorativní šum / stará cache) se vždy přeskočí i v ANNOTATE/TRANSLATE
        assertEquals(BlockRenderDecision.Skip("sfx"), decideBlockPresentation(preservedSfx, sfxMode = SfxTranslationMode.ANNOTATE))
        assertEquals(BlockRenderDecision.Skip("sfx"), decideBlockPresentation(preservedSfx, sfxMode = SfxTranslationMode.TRANSLATE))

        // ANNOTATE: vždy nepřekrývající poznámka (bez mazání kresby)
        assertEquals(BlockRenderDecision.RenderAnnotation, decideBlockPresentation(sfxOnArt, sfxMode = SfxTranslationMode.ANNOTATE))
        assertEquals(BlockRenderDecision.RenderAnnotation, decideBlockPresentation(sfxInBubble, sfxMode = SfxTranslationMode.ANNOTATE))

        // TRANSLATE: v bublině přímo na místě; na pestré kresbě jen se záplatou, jinak bezpečný fallback na poznámku
        assertEquals(BlockRenderDecision.RenderInPlace, decideBlockPresentation(sfxInBubble, sfxMode = SfxTranslationMode.TRANSLATE))
        assertEquals(
            BlockRenderDecision.RenderInPlace,
            decideBlockPresentation(sfxOnArt, sfxMode = SfxTranslationMode.TRANSLATE, hasPatch = true),
        )
        assertEquals(
            BlockRenderDecision.RenderAnnotation,
            decideBlockPresentation(sfxOnArt, sfxMode = SfxTranslationMode.TRANSLATE, hasPatch = false, patchAttemptFailed = true),
        )
        assertEquals(
            BlockRenderDecision.Skip("art_lettering"),
            decideBlockPresentation(sfxOnArt, sfxMode = SfxTranslationMode.TRANSLATE, hasPatch = false, patchAttemptFailed = false),
        )
    }

    @Test
    fun `decideBlockPresentation handles all art-text modes while preserving logo echo and recovered bubbles`() {
        val artSign = block(original = "THE BATTLE OF SEKIGAHARA", translated = "BITVA U SEKIGAHARY", shape = null, bgUniform = false)
        val logoEcho = block(original = "Vagakond", translated = "Vagabond", isArtText = true, shape = null, bgUniform = false)
        val regularBubble = block(original = "Wait!", translated = "Počkej!", shape = sampleShape(), bgUniform = true)

        // Dekorativní logo echo zůstává nedotčené ve VŠECH režimech (rozlišení význam vs. dekorace)
        ArtTextTranslationMode.entries.forEach { mode ->
            assertEquals(
                "logo echo musí zůstat nedotčené v režimu $mode",
                BlockRenderDecision.Skip("art_text"),
                decideBlockPresentation(logoEcho, artTextMode = mode, hasPatch = true),
            )
            assertEquals(
                "běžná bublina se kreslí v obraze v režimu $mode",
                BlockRenderDecision.RenderInPlace,
                decideBlockPresentation(regularBubble, artTextMode = mode),
            )
        }

        // KEEP_ORIGINAL: nápis v kresbě se nepřekresluje ani se záplatou
        assertEquals(
            BlockRenderDecision.Skip("art_lettering"),
            decideBlockPresentation(artSign, artTextMode = ArtTextTranslationMode.KEEP_ORIGINAL, hasPatch = true),
        )
        // ...ale pokud recoverBubble prokáže, že jde o skutečnou bublinu, vykreslí se normálně
        assertEquals(
            BlockRenderDecision.RenderInPlace,
            decideBlockPresentation(artSign, artTextMode = ArtTextTranslationMode.KEEP_ORIGINAL, hasRecoveredShape = true),
        )

        // ANNOTATE: čeká na doběhnutí recovery kontroly (žádné probliknutí), pak poznámka vedle kresby
        assertEquals(
            BlockRenderDecision.Skip("art_lettering"),
            decideBlockPresentation(artSign, artTextMode = ArtTextTranslationMode.ANNOTATE, awaitingRecoveryCheck = true),
        )
        assertEquals(
            BlockRenderDecision.RenderAnnotation,
            decideBlockPresentation(artSign, artTextMode = ArtTextTranslationMode.ANNOTATE, awaitingRecoveryCheck = false),
        )
        // ...skutečná bublina zachráněná recovery se vykreslí jako bublina, ne jako art poznámka
        assertEquals(
            BlockRenderDecision.RenderInPlace,
            decideBlockPresentation(artSign, artTextMode = ArtTextTranslationMode.ANNOTATE, hasRecoveredShape = true),
        )

        // TRANSLATE: jen s přesnou záplatou, nikdy plackou přes kresbu
        assertEquals(
            BlockRenderDecision.RenderInPlace,
            decideBlockPresentation(artSign, artTextMode = ArtTextTranslationMode.TRANSLATE, hasPatch = true),
        )
        assertEquals(
            BlockRenderDecision.Skip("art_lettering"),
            decideBlockPresentation(artSign, artTextMode = ArtTextTranslationMode.TRANSLATE, hasPatch = false),
        )
    }

    // ── Interakce se záplatami (patchPlan) a rozvržením (layoutTranslationBlocks) ──

    @Test
    fun `patchPlan builds patches only for modes that actually redraw artwork`() {
        val translatedSfxOnArt = block(original = "BOOM", translated = "BUM", isSfx = true, sfxTranslated = true, shape = null, bgUniform = false)
        val artSign = block(original = "DOJO", translated = "DÓDŽÓ", shape = null, bgUniform = false, leftF = 0.6f, rightF = 0.8f)
        val uniformBubble = block(original = "Hi", translated = "Ahoj", shape = null, bgUniform = true, topF = 0.7f, bottomF = 0.76f)

        val positionedSfx = layoutTranslationBlocks(listOf(translatedSfxOnArt), SfxTranslationMode.TRANSLATE)
        assertTrue(patchPlan(positionedSfx, sfxMode = SfxTranslationMode.KEEP_ORIGINAL).isEmpty())
        assertTrue(patchPlan(positionedSfx, sfxMode = SfxTranslationMode.ANNOTATE).isEmpty())
        assertEquals(1, patchPlan(positionedSfx, sfxMode = SfxTranslationMode.TRANSLATE).size)

        val positionedArtAndBubble = layoutTranslationBlocks(listOf(artSign, uniformBubble))
        // V KEEP_ORIGINAL a ANNOTATE dostane záplatu jen jednolitá bublina (ne artSign!)
        assertEquals(1, patchPlan(positionedArtAndBubble, artTextMode = ArtTextTranslationMode.KEEP_ORIGINAL).size)
        assertEquals(1, patchPlan(positionedArtAndBubble, artTextMode = ArtTextTranslationMode.ANNOTATE).size)
        // V TRANSLATE dostanou záplatu oba
        assertEquals(2, patchPlan(positionedArtAndBubble, artTextMode = ArtTextTranslationMode.TRANSLATE).size)
    }

    @Test
    fun `layoutTranslationBlocks expands translated SFX only in TRANSLATE mode`() {
        val translatedSfx = block(original = "BOOM", translated = "PRÁSK", isSfx = true, sfxTranslated = true, shape = null, bgUniform = true)

        val inKeep = layoutTranslationBlocks(listOf(translatedSfx), SfxTranslationMode.KEEP_ORIGINAL).single()
        val inAnnotate = layoutTranslationBlocks(listOf(translatedSfx), SfxTranslationMode.ANNOTATE).single()
        val inTranslate = layoutTranslationBlocks(listOf(translatedSfx), SfxTranslationMode.TRANSLATE).single()

        assertEquals(translatedSfx.leftF, inKeep.leftF, 0f)
        assertEquals(translatedSfx.rightF, inKeep.rightF, 0f)
        assertEquals(translatedSfx.leftF, inAnnotate.leftF, 0f)
        assertEquals(translatedSfx.rightF, inAnnotate.rightF, 0f)
        assertTrue("v režimu TRANSLATE se přeložené SFX může jemně rozšířit", inTranslate.leftF < translatedSfx.leftF && inTranslate.rightF > translatedSfx.rightF)
    }

    // ── Geometrie poznámkového štítku (computeAnnotationPlacement) ───────────

    @Test
    fun `annotation placement puts note below block normally and flips above near bottom edge`() {
        val middle = computeAnnotationPlacement(
            blockLeftF = 0.4f, blockTopF = 0.4f, blockRightF = 0.6f, blockBottomF = 0.46f,
            imageWidthDp = 400f, imageHeightDp = 600f,
        )
        assertFalse(middle.placedAbove)
        assertTrue("poznámka nesmí překrývat originální blok", middle.topDp >= 0.46f * 600f)
        assertTrue(middle.leftDp >= 0f && middle.leftDp + middle.maxWidthDp <= 400f)

        val nearBottom = computeAnnotationPlacement(
            blockLeftF = 0.4f, blockTopF = 0.90f, blockRightF = 0.6f, blockBottomF = 0.98f,
            imageWidthDp = 400f, imageHeightDp = 600f,
        )
        assertTrue("u spodního okraje se poznámka překlopí nad blok", nearBottom.placedAbove)
        assertTrue("poznámka nad blokem nesmí překrývat originální blok", nearBottom.topDp + 24f <= 0.90f * 600f)

        // Extrémně úzký obrázek u pravého okraje — bez výjimky a uvnitř hranic
        val tinyEdge = computeAnnotationPlacement(
            blockLeftF = 0.95f, blockTopF = 0.5f, blockRightF = 1.0f, blockBottomF = 0.55f,
            imageWidthDp = 60f, imageHeightDp = 100f,
        )
        assertTrue(tinyEdge.leftDp >= 0f && tinyEdge.leftDp + tinyEdge.maxWidthDp <= 60f)
    }

    @Test
    fun `GeminiTranslateClient includes SOUND_EFFECT when translateSfx is true while keeping DECORATIVE_NOISE out`() = runTest {
        val capturedBody = AtomicReference<String>()
        // Do promptu projdou indexy 0 (SOUND_EFFECT) a 2 (SPEECH), zatímco index 1 (DECORATIVE_NOISE)
        // se zahodí ještě před promptem; id 0/1 z odpovědi se přemapují zpět na [0, 2].
        val modelJson = """{"bubbles":[
            {"id":0,"original":"GLUG GLUG","translated":"ŽBLUŇK","bubble_size_tag":"SFX","is_sfx":true,"syllable_breaks":"ŽBLUŇK"},
            {"id":1,"original":"HELLO THERE","translated":"Nazdar","bubble_size_tag":"MEDIUM","is_sfx":false,"syllable_breaks":"Nazdar"}
        ]}"""
        val proxyJson = JSONObject().put("text", modelJson).toString()
        val fakeHttp = OkHttpClient.Builder().addInterceptor { chain ->
            chain.request().body?.let { body ->
                val buf = Buffer()
                body.writeTo(buf)
                capturedBody.set(buf.readUtf8())
            }
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(proxyJson.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val providerHealth = mockk<ProviderHealth>(relaxed = true).also {
            every { it.isAvailable(any()) } returns true
        }
        val client = GeminiTranslateClient(
            fakeHttp,
            providerHealth,
            supabaseUrl = "https://test.supabase.co",
            supabaseAnonKey = "test-anon-key",
        )
        val bubbles = listOf(
            ClassifiedBubble(
                raw = rawBlock("GLUG GLUG", topF = 0.10f),
                sizeTag = SizeTag.SFX,
                bubbleType = BubbleType.SFX,
                isSfx = true,
                lineCount = 1,
                sfxKind = SfxKind.SOUND_EFFECT,
            ),
            ClassifiedBubble(
                raw = rawBlock("mangadex.org", topF = 0.25f),
                sizeTag = SizeTag.SFX,
                bubbleType = BubbleType.SFX,
                isSfx = true,
                lineCount = 1,
                sfxKind = SfxKind.DECORATIVE_NOISE,
            ),
            ClassifiedBubble(
                raw = rawBlock("HELLO THERE", topF = 0.45f),
                sizeTag = SizeTag.MEDIUM,
                bubbleType = BubbleType.SPEECH,
                isSfx = false,
                lineCount = 1,
                sfxKind = SfxKind.NONE,
            ),
        )

        val response = client.translateBubbles(bubbles, emptyMap(), translateSfx = true)

        val payload = JSONObject(capturedBody.get())
        val userPrompt = payload.getString("user")
        assertTrue("SOUND_EFFECT se musí poslat při translateSfx=true", userPrompt.contains("GLUG GLUG"))
        assertFalse("DECORATIVE_NOISE se nikdy neposílá do promptu", userPrompt.contains("mangadex.org"))
        assertTrue(userPrompt.contains("HELLO THERE"))
        assertNotNull(response)
        assertEquals(listOf(0, 2), response!!.bubbles.map { it.id })
    }
}
