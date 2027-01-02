package com.haise.jiyu.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Čistý JVM test [fitFontSizeToBox]/[largestInscribedRect]/[shapeWidthAtYF] (žádná Android/
 * Compose závislost) - [fakeMeasure] simuluje zalomení textu deterministicky (bez skutečného
 * TextMeasureru).
 *
 * Klíčový regresní případ: fitter NESMÍ přijmout velikost písma, při které se nejdelší slovo
 * nevejde do šířky - Compose takové slovo rozseká uprostřed po písmenech ("KDYBYCH" ->
 * "KDYB"/"YCH", viz uživatelská zpětná vazba) a všechny vzniklé řádky pak šířkový limit
 * splňují, takže bez explicitní kontroly vypadá zmrzačené rozvržení jako úspěch.
 */
class BubbleTextFitTest {

    /**
     * Zjednodušený, ale deterministický model zalomení - monospace odhad šířky znaku.
     * Napodobuje i chování Compose při příliš úzké šířce: slovo, které se nevejde, rozseká
     * po znacích (přesně to, co produkuje nahlášený bug).
     */
    private fun fakeMeasure(text: String, fontSp: Float, maxWidthPx: Float): TextMeasurement {
        val charWidth = fontSp * 0.6f
        val lineHeight = fontSp * 1.25f
        val maxCharsPerLine = (maxWidthPx / charWidth).toInt().coerceAtLeast(1)

        val lines = mutableListOf<String>()
        var current = StringBuilder()
        for (word in text.split(" ").filter { it.isNotBlank() }) {
            // Slovo delší než celý řádek - Compose ho rozseká po znacích.
            if (word.length > maxCharsPerLine) {
                if (current.isNotEmpty()) { lines += current.toString(); current = StringBuilder() }
                word.chunked(maxCharsPerLine).forEach { lines += it }
                continue
            }
            val candidate = if (current.isEmpty()) word else "$current $word"
            if (candidate.length > maxCharsPerLine && current.isNotEmpty()) {
                lines += current.toString()
                current = StringBuilder(word)
            } else {
                current = StringBuilder(candidate)
            }
        }
        if (current.isNotEmpty()) lines += current.toString()

        val lineMetrics = lines.mapIndexed { i, line ->
            LineMetrics(widthPx = line.length * charWidth, topPx = i * lineHeight, bottomPx = (i + 1) * lineHeight)
        }
        val longestWord = text.split(" ").filter { it.isNotBlank() }.maxOfOrNull { it.length } ?: 0
        return TextMeasurement(
            totalHeightPx = lines.size * lineHeight,
            lines = lineMetrics,
            longestWordWidthPx = longestWord * charWidth,
        )
    }

    // ── shapeWidthAtYF ──

    @Test
    fun `shapeWidthAtYF interpolates width between sample points`() {
        val shape = listOf(
            BubbleShapePoint(yF = 0.0f, leftF = 0.3f, rightF = 0.5f), // width 0.2
            BubbleShapePoint(yF = 1.0f, leftF = 0.2f, rightF = 0.8f), // width 0.6
        )
        assertEquals(0.2f, shapeWidthAtYF(shape, 0.0f), 0.001f)
        assertEquals(0.6f, shapeWidthAtYF(shape, 1.0f), 0.001f)
        assertEquals(0.4f, shapeWidthAtYF(shape, 0.5f), 0.02f)
    }

    @Test
    fun `shapeWidthAtYF clamps outside the sampled range`() {
        val shape = listOf(
            BubbleShapePoint(yF = 0.2f, leftF = 0.3f, rightF = 0.5f),
            BubbleShapePoint(yF = 0.8f, leftF = 0.2f, rightF = 0.8f),
        )
        assertEquals(0.2f, shapeWidthAtYF(shape, 0.0f), 0.001f)
        assertEquals(0.6f, shapeWidthAtYF(shape, 1.0f), 0.001f)
    }

    // ── largestInscribedRect ──

    @Test
    fun `inscribed rect of a plain rectangle shape is the shape itself`() {
        val shape = (0..10).map { i -> BubbleShapePoint(yF = i / 10f, leftF = 0.2f, rightF = 0.8f) }
        val rect = largestInscribedRect(shape)
        assertNotNull(rect)
        assertEquals(0.2f, rect!!.leftF, 0.001f)
        assertEquals(0.8f, rect.rightF, 0.001f)
        assertEquals(0.0f, rect.topF, 0.001f)
        assertEquals(1.0f, rect.bottomF, 0.001f)
    }

    @Test
    fun `inscribed rect never sticks out of a compound double-circle shape`() {
        // Horni kruh je uzsi a posunuty doleva, spodni sirsi - presne ten tvar, u ktereho
        // se drive text orizl zleva (viz uzivatelska zpetna vazba).
        val shape = listOf(
            BubbleShapePoint(0.00f, 0.30f, 0.60f),
            BubbleShapePoint(0.20f, 0.28f, 0.62f),
            BubbleShapePoint(0.40f, 0.35f, 0.65f), // "pas" mezi kruhy
            BubbleShapePoint(0.60f, 0.12f, 0.88f),
            BubbleShapePoint(0.80f, 0.10f, 0.90f),
            BubbleShapePoint(1.00f, 0.15f, 0.85f),
        )
        val rect = largestInscribedRect(shape)
        assertNotNull(rect)

        // Kazdy vzorek obrysu, ktery lezi ve svislem rozsahu obdelniku, musi obdelnik cely obsahovat.
        for (p in shape) {
            if (p.yF < rect!!.topF - 1e-4f || p.yF > rect.bottomF + 1e-4f) continue
            assertTrue(
                "inscribed rect left ${rect.leftF} sticks out past shape left ${p.leftF} at yF=${p.yF}",
                rect.leftF >= p.leftF - 1e-4f,
            )
            assertTrue(
                "inscribed rect right ${rect.rightF} sticks out past shape right ${p.rightF} at yF=${p.yF}",
                rect.rightF <= p.rightF + 1e-4f,
            )
        }
    }

    @Test
    fun `inscribed rect prefers the roomy lower circle over the cramped upper one`() {
        val shape = listOf(
            BubbleShapePoint(0.00f, 0.40f, 0.55f), // uzky horni kruh
            BubbleShapePoint(0.30f, 0.40f, 0.55f),
            BubbleShapePoint(0.50f, 0.10f, 0.90f), // siroky spodni kruh
            BubbleShapePoint(1.00f, 0.10f, 0.90f),
        )
        val rect = largestInscribedRect(shape)
        assertNotNull(rect)
        assertTrue("expected the rect to sit in the roomy lower half, got $rect", rect!!.topF >= 0.5f - 1e-4f)
        assertTrue("expected a wide rect from the lower circle, got width ${rect.widthF}", rect.widthF > 0.5f)
    }

    @Test
    fun `degenerate shape yields no inscribed rect`() {
        assertEquals(null, largestInscribedRect(emptyList()))
        assertEquals(null, largestInscribedRect(listOf(BubbleShapePoint(0.5f, 0.2f, 0.8f))))
    }

    // ── fitFontSizeToBox ──

    @Test
    fun `never picks a font size that would character-break the longest word`() {
        // Reprodukuje hlavni nahlaseny bug: "KDYBYCH" rozsekane na "KDYB"/"YCH".
        val text = "KDYBYCH VĚDĚL JAKÁ TA CESTA BUDE"
        val boxWidthPx = 120f
        val result = fitFontSizeToBox(
            minFontSp = 6f,
            maxFontSp = 36f,
            boxWidthPx = boxWidthPx,
            maxHeightPx = 400f,
            measure = { fontSp, maxW -> fakeMeasure(text, fontSp, maxW) },
        )

        // Pri zvolene velikosti se nejdelsi slovo musi vejit VCELKU do sirky.
        val finalMeasurement = fakeMeasure(text, result.fontSp, result.widthPx)
        assertTrue(
            "longest word (${finalMeasurement.longestWordWidthPx}px) must fit within box width $boxWidthPx at chosen font ${result.fontSp}",
            finalMeasurement.longestWordWidthPx <= boxWidthPx + 0.5f,
        )
    }

    @Test
    fun `the absolute floor is half of the old 4sp`() {
        assertEquals(2f, ABSOLUTE_MIN_FONT_SP, 0.001f)
        assertEquals(2f, minTranslationFontSp(1f), 0.001f)
        assertEquals(1.4f, minTranslationFontSp(0.7f), 0.001f)
        // Větší písmo v nastavení podlahu nezvedá (viz doc minTranslationFontSp).
        assertEquals(2f, minTranslationFontSp(1.6f), 0.001f)
    }

    @Test
    fun `text that does not fit at 4sp is squeezed down towards the 2sp floor instead of being clipped`() {
        val text = "TOHLE JE DLOUHY PREKLAD CO SE MUSI VEJIT DO MALE BUBLINY"
        val result = fitFontSizeToBox(
            minFontSp = ABSOLUTE_MIN_FONT_SP,
            maxFontSp = 36f,
            boxWidthPx = 30f,
            maxHeightPx = 11f,
            measure = { fontSp, maxW -> fakeMeasure(text, fontSp, maxW) },
        )
        assertTrue("expected the font below the old 4sp floor, got ${result.fontSp}", result.fontSp < 4f)
        assertTrue("never below the floor, got ${result.fontSp}", result.fontSp >= ABSOLUTE_MIN_FONT_SP)
        val m = fakeMeasure(text, result.fontSp, result.widthPx)
        assertTrue("chosen size must really fit the height", m.totalHeightPx <= 11f)
    }

    @Test
    fun `the coarse search never tests a size below the floor`() {
        val tested = mutableListOf<Float>()
        fitFontSizeToBox(
            minFontSp = 4f,
            maxFontSp = 9f,
            boxWidthPx = 1f,
            maxHeightPx = 1f,
            measure = { fontSp, _ -> tested += fontSp; fakeMeasure("XXXXXXXXXX", fontSp, 1f) },
        )
        assertTrue("sizes tested: $tested", tested.all { it >= 4f - 0.0001f })
        assertTrue("the floor itself must be tried, sizes tested: $tested", tested.any { kotlin.math.abs(it - 4f) < 0.0001f })
    }

    @Test
    fun `grows font size well beyond the old fixed 11sp cap when the box has plenty of room`() {
        val result = fitFontSizeToBox(
            minFontSp = 6f,
            maxFontSp = 36f,
            boxWidthPx = 600f,
            maxHeightPx = 600f,
            measure = { fontSp, maxW -> fakeMeasure("UZ JDOU", fontSp, maxW) },
        )
        assertTrue("expected font to grow well beyond the old fixed 11sp cap, got ${result.fontSp}", result.fontSp > 20f)
    }

    @Test
    fun `still shrinks long text down in a small box`() {
        val result = fitFontSizeToBox(
            minFontSp = 6f,
            maxFontSp = 36f,
            boxWidthPx = 120f,
            maxHeightPx = 60f,
            measure = { fontSp, maxW -> fakeMeasure("TOHLE JE DLOUHY PREKLAD CO SE MUSI VEJIT DO MALE BUBLINY", fontSp, maxW) },
        )
        assertTrue("expected small font in a tiny box with long text, got ${result.fontSp}", result.fontSp < 20f)
    }

    @Test
    fun `returns the given box width unchanged - text area is decided by the caller`() {
        val result = fitFontSizeToBox(
            minFontSp = 6f,
            maxFontSp = 36f,
            boxWidthPx = 480f,
            maxHeightPx = 300f,
            measure = { fontSp, maxW -> fakeMeasure("KRATKY TEXT", fontSp, maxW) },
        )
        assertEquals(480f, result.widthPx, 0.001f)
    }

    @Test
    fun `a single very long word forces a small font rather than being chopped up`() {
        // Jedno extremne dlouhe slovo v uzke bublinne - jedina spravna reakce je zmensit
        // pismo tak, aby se veslo vcelku, ne ho rozsekat.
        val text = "NEJNEPRAVDEPODOBNEJSIMI"
        val boxWidthPx = 100f
        val result = fitFontSizeToBox(
            minFontSp = 6f,
            maxFontSp = 36f,
            boxWidthPx = boxWidthPx,
            maxHeightPx = 400f,
            measure = { fontSp, maxW -> fakeMeasure(text, fontSp, maxW) },
        )
        val finalMeasurement = fakeMeasure(text, result.fontSp, result.widthPx)
        assertTrue(
            "single long word must fit whole (${finalMeasurement.longestWordWidthPx}px vs $boxWidthPx px at ${result.fontSp}sp)",
            finalMeasurement.longestWordWidthPx <= boxWidthPx + 0.5f,
        )
    }

    // ── fitFontSizeToBox: preferredFontSp (nativni velikost originalu) ──

    @Test
    fun `uses the preferred size exactly when it fits, instead of maximizing`() {
        // Bublina ma spoustu mista (600x600), takze bez preferredFontSp by fitter vybral
        // velikost hluboko pres 20sp (viz test vys) - s preferredFontSp ma sedet presne na
        // nativni velikosti originalu, ne se nafouknout na maximum jen proto, ze je misto.
        val result = fitFontSizeToBox(
            minFontSp = 6f,
            maxFontSp = 36f,
            boxWidthPx = 600f,
            maxHeightPx = 600f,
            preferredFontSp = 14f,
            measure = { fontSp, maxW -> fakeMeasure("UZ JDOU", fontSp, maxW) },
        )
        assertEquals(14f, result.fontSp, 0.01f)
    }

    @Test
    fun `shrinks below the preferred size when the translation does not fit at it`() {
        val result = fitFontSizeToBox(
            minFontSp = 6f,
            maxFontSp = 36f,
            boxWidthPx = 120f,
            maxHeightPx = 60f,
            preferredFontSp = 24f,
            measure = { fontSp, maxW -> fakeMeasure("TOHLE JE DLOUHY PREKLAD CO SE MUSI VEJIT DO MALE BUBLINY", fontSp, maxW) },
        )
        assertTrue("expected a shrink below the preferred 24sp, got ${result.fontSp}", result.fontSp < 24f)
    }

    @Test
    fun `never grows past the preferred size even with room to spare`() {
        // I kdyby se do bubliny vesla i vetsi velikost (viz "grows font size..." test vys,
        // kde stejny text s timhle boxem dorostl pres 20sp), preferovana velikost je STROP -
        // cilem je vizualne sednout na original, ne vyuzit kazdy volny pixel.
        val result = fitFontSizeToBox(
            minFontSp = 6f,
            maxFontSp = 36f,
            boxWidthPx = 600f,
            maxHeightPx = 600f,
            preferredFontSp = 10f,
            measure = { fontSp, maxW -> fakeMeasure("UZ JDOU", fontSp, maxW) },
        )
        assertTrue("must not exceed the preferred 10sp, got ${result.fontSp}", result.fontSp <= 10f + 0.01f)
    }

    @Test
    fun `a preferred size above the absolute max is clamped down to it`() {
        val result = fitFontSizeToBox(
            minFontSp = 6f,
            maxFontSp = 20f,
            boxWidthPx = 600f,
            maxHeightPx = 600f,
            preferredFontSp = 99f,
            measure = { fontSp, maxW -> fakeMeasure("UZ JDOU", fontSp, maxW) },
        )
        assertTrue("expected the clamp to the absolute max 20sp, got ${result.fontSp}", result.fontSp <= 20f + 0.01f)
    }

    @Test
    fun `the preferred size still respects the no-character-break rule`() {
        // Preferovana velikost nesmi obejit ochranu proti rozseknuti dlouheho slova - viz
        // hlavni regresni test tridy.
        val text = "NEJNEPRAVDEPODOBNEJSIMI"
        val boxWidthPx = 100f
        val result = fitFontSizeToBox(
            minFontSp = 6f,
            maxFontSp = 36f,
            boxWidthPx = boxWidthPx,
            maxHeightPx = 400f,
            preferredFontSp = 30f, // pri 30sp by se slovo rozseklo
            measure = { fontSp, maxW -> fakeMeasure(text, fontSp, maxW) },
        )
        val finalMeasurement = fakeMeasure(text, result.fontSp, result.widthPx)
        assertTrue(
            "longest word must still fit whole even with a large preferred size (${finalMeasurement.longestWordWidthPx}px vs $boxWidthPx at ${result.fontSp}sp)",
            finalMeasurement.longestWordWidthPx <= boxWidthPx + 0.5f,
        )
    }

    // ── fitFontSizeToBox: onCapProbe (viz estimateNativeFontPx audit) ──

    @Test
    fun `onCapProbe reports room to grow when the box has plenty of space left`() {
        var probedPreferred: Float? = null
        var probedRoomToGrow: Boolean? = null
        val result = fitFontSizeToBox(
            minFontSp = 6f,
            maxFontSp = 36f,
            boxWidthPx = 600f,
            maxHeightPx = 600f,
            preferredFontSp = 10f,
            measure = { fontSp, maxW -> fakeMeasure("UZ JDOU", fontSp, maxW) },
            onCapProbe = { preferred, roomToGrow -> probedPreferred = preferred; probedRoomToGrow = roomToGrow },
        )
        assertEquals(10f, result.fontSp, 0.01f)
        assertEquals(10f, probedPreferred)
        assertEquals(true, probedRoomToGrow)
    }

    @Test
    fun `onCapProbe reports no room to grow when the preferred size is the true limit`() {
        // Vyska boxu (12.6px) je schvalne mezi vyskou pri 10sp (12.5px, vejde se) a 10.25sp
        // (12.8125px, nevejde se) - preferovana velikost je tedy skutecny strop, ne jen
        // nahodou dosazeny.
        var probedRoomToGrow: Boolean? = null
        fitFontSizeToBox(
            minFontSp = 6f,
            maxFontSp = 36f,
            boxWidthPx = 600f,
            maxHeightPx = 12.6f,
            preferredFontSp = 10f,
            measure = { fontSp, maxW -> fakeMeasure("UZ JDOU", fontSp, maxW) },
            onCapProbe = { _, roomToGrow -> probedRoomToGrow = roomToGrow },
        )
        assertEquals(false, probedRoomToGrow)
    }

    @Test
    fun `onCapProbe is not called when the result shrinks below the preferred size`() {
        var called = false
        fitFontSizeToBox(
            minFontSp = 6f,
            maxFontSp = 36f,
            boxWidthPx = 120f,
            maxHeightPx = 60f,
            preferredFontSp = 24f,
            measure = { fontSp, maxW -> fakeMeasure("TOHLE JE DLOUHY PREKLAD CO SE MUSI VEJIT DO MALE BUBLINY", fontSp, maxW) },
            onCapProbe = { _, _ -> called = true },
        )
        assertEquals(false, called)
    }

    @Test
    fun `omitting preferredFontSp keeps the old maximize behavior`() {
        val result = fitFontSizeToBox(
            minFontSp = 6f,
            maxFontSp = 36f,
            boxWidthPx = 600f,
            maxHeightPx = 600f,
            measure = { fontSp, maxW -> fakeMeasure("UZ JDOU", fontSp, maxW) },
        )
        assertTrue("expected the old maximize behavior when preferredFontSp is null, got ${result.fontSp}", result.fontSp > 20f)
    }

    // ── longestIndivisibleRunWidthPx (viz nahlášené "PANTEŘÍ" -> "PANTER"/"Í") ──

    private val SH = 173.toChar().toString()

    @Test
    fun `a word with a soft hyphen measures by its longest SEGMENT, not the whole word`() {
        // "Pante­rí" (5+2 pismen) neni jeden nedelitelny kus - smi se rozlomit presne tam,
        // kam ukazuje rozdelovnik. Nejdelsi USEK je "Pante" (5 znaku), ne cele slovo (7 znaku) -
        // ale pri zlomu Compose vykresli viditelnou pomlcku, takze se meri "Pante-" (6 znaku).
        val width = longestIndivisibleRunWidthPx("Pante${SH}rí houba") { it.length * 10f }
        assertEquals(60f, width, 0.01f) // "Pante-" = 6 znaku * 10px, delsi nez "rí" (2) i "houba" (5)
    }

    @Test
    fun `a word with no soft hyphen still measures as a whole`() {
        val width = longestIndivisibleRunWidthPx("Panterí houba") { it.length * 10f }
        assertEquals(70f, width, 0.01f) // "Panterí" cele, zadny zlom k dispozici
    }

    @Test
    fun `treating a hyphenatable word as atomic lets fitFontSizeToBox reject a size that actually fits`() {
        // JADRO NALEZU: pri stare (atomicke) mere "Panterí" (7 znaku) je "moc siroke" pro box,
        // ktery by ve skutecnosti pojal oba useky "Pante"/"rí" zvlast - fitFontSizeToBox se pak
        // vzdal a vratil velikost, pri ktere Compose vlastni nouzovy zlom slovo rozsekl JINDE,
        // nez kam rozdelovnik ukazoval (nahlaseno: "Pante­rí" -> vykresleno "PANTER"/"Í").
        val text = "Pante${SH}rí houba"
        val boxWidthPx = 65f // pojme "Pante-" (60px, s viditelnou pomlckou pri zlomu) i "houba" (50px), ale ne cele "Panterí" (70px)

        fun measure(fontSp: Float, maxW: Float, useSegments: Boolean): TextMeasurement {
            val charWidth = fontSp
            val longest = if (useSegments) {
                longestIndivisibleRunWidthPx(text) { it.length * charWidth }
            } else {
                text.split(' ', '\n').filter { it.isNotBlank() }.maxOf { it.length * charWidth }
            }
            return TextMeasurement(totalHeightPx = fontSp * 1.25f, lines = emptyList(), longestWordWidthPx = longest)
        }

        val withSegments = fitFontSizeToBox(
            minFontSp = 6f, maxFontSp = 10f, boxWidthPx = boxWidthPx, maxHeightPx = 100f,
            measure = { fontSp, maxW -> measure(fontSp, maxW, useSegments = true) },
        )
        val withoutSegments = fitFontSizeToBox(
            minFontSp = 6f, maxFontSp = 10f, boxWidthPx = boxWidthPx, maxHeightPx = 100f,
            measure = { fontSp, maxW -> measure(fontSp, maxW, useSegments = false) },
        )

        // Pri fontSp=10 (charWidth=10): "Pante"=50px se vejde do boxu 55px, cele "Panterí"=70px ne.
        assertEquals("segmentove mereni musi dovolit plnou velikost 10sp", 10f, withSegments.fontSp, 0.01f)
        assertTrue(
            "atomicke mereni se zbytecne vzdava a smrsti pod plnou velikost (dostalo ${withoutSegments.fontSp})",
            withoutSegments.fontSp < withSegments.fontSp,
        )
    }

    // ── minTranslationFontSp: podlaha velikosti písma ──

    @Test
    fun `a bigger reader text setting never raises the font floor`() {
        // JÁDRO NÁLEZU. Podlaha se dřív počítala jako 6 * textScale, takže na maximu posuvníku
        // (1,6) vycházela na 9,6 sp. Do drobné bubliny se takové písmo nevejde ani teoreticky,
        // fitter nemá kam ustoupit, vrátí podlahu - a přebytek OŘÍZNE obrys bubliny při
        // vykreslení. Zvětšení textu v nastavení tedy text z malých bublin mazalo.
        val atDefault = minTranslationFontSp(1.0f)
        assertEquals("největší nastavení nesmí podlahu zvednout", atDefault, minTranslationFontSp(1.6f), 0.001f)
        assertEquals("ani mírné zvětšení", atDefault, minTranslationFontSp(1.2f), 0.001f)
    }

    @Test
    fun `a smaller reader text setting is allowed to lower the floor`() {
        // Opačný směr je legitimní: kdo si písmo zmenšuje, chce menší text, ne nouzové řešení.
        assertTrue(minTranslationFontSp(0.7f) < minTranslationFontSp(1.0f))
    }

    @Test
    fun `the floor stays low enough for a tiny bubble to fit`() {
        // Drobná myšlenková bublinka z nahlášené stránky: text se vejde jen pod 6 sp, což byla
        // stará podlaha. S ní fitter vracel velikost, která se NEVEJDE (a ořízla se) - test
        // proto neověřuje konkrétní číslo, ale to, co na tom uživateli doopravdy záleží:
        // vrácená velikost se musí vejít.
        val text = "V POSLEDNICH DNECH."
        val boxWidthPx = 46f
        val maxHeightPx = 60f
        val result = fitFontSizeToBox(
            minFontSp = minTranslationFontSp(1.6f),
            maxFontSp = 36f * 1.6f,
            boxWidthPx = boxWidthPx,
            maxHeightPx = maxHeightPx,
            measure = { fontSp, maxW -> fakeMeasure(text, fontSp, maxW) },
        )
        val measured = fakeMeasure(text, result.fontSp, boxWidthPx)
        assertTrue(
            "text musí zůstat uvnitř bubliny, jinak ho obrys ořízne (${measured.totalHeightPx}px vs $maxHeightPx při ${result.fontSp}sp)",
            measured.totalHeightPx <= maxHeightPx,
        )
        assertTrue(
            "nejdelší slovo se musí vejít vcelku (${measured.longestWordWidthPx}px vs $boxWidthPx)",
            measured.longestWordWidthPx <= boxWidthPx + 0.5f,
        )
    }

    @Test
    fun `the floor never goes below the absolute minimum`() {
        // Pojistka proti přestřelení druhým směrem: pod tuhle mez už je text nečitelný a menší
        // písmo by problém neřešilo, jen přesunulo.
        assertTrue(minTranslationFontSp(0.1f) >= ABSOLUTE_MIN_FONT_SP * 0.1f)
        assertTrue(minTranslationFontSp(1.6f) <= ABSOLUTE_MIN_FONT_SP)
    }

    // ── readabilityMinFontSp: čitelnostní floor kotvený k originálnímu písmu ──

    @Test
    fun `readability floor anchors to half the native font size`() {
        // Audit yaoshenji ch.2: čeština je prostorově 2-3x delší než hustá CJK sazba, takže
        // fitter při přetečení zmenšoval beze dně - dlouhé expozice končily mikroskopicky
        // nečitelné i ve velkých bublinách. Floor ve zlomku nativní velikosti (čtenář
        // originál při té velikosti čte) patologické přetečení místo toho přehodí na
        // čitelné zkrácení s výpustkou.
        assertEquals(7f, readabilityMinFontSp(1f, 14f), 0.001f)
        assertEquals(5f, readabilityMinFontSp(1f, 10f), 0.001f)
    }

    @Test
    fun `readability floor is capped at the softened maximum for very large native text`() {
        // Velký výkřik/popisek (28sp) by při pevné polovině vyžadoval 14sp - pro delší český
        // překlad zbytečně vysoká podlaha, která končí silnou zkratkou. Cap je 10,5sp při
        // výchozí velikosti čtení.
        assertEquals(10.5f, readabilityMinFontSp(1f, 28f), 0.001f)
    }

    @Test
    fun `readability floor cap scales down but never up with reader text setting`() {
        // preferredFontSp už je v produkci násobený textScale; cap se škáluje jen dolů.
        val scaledPreferred = 28f * 0.7f
        assertEquals(10.5f * 0.7f, readabilityMinFontSp(0.7f, scaledPreferred), 0.001f)
        assertEquals(10.5f, readabilityMinFontSp(1.6f, 28f), 0.001f)
    }

    @Test
    fun `readability floor never drops below the absolute minimum`() {
        // Drobný originální text (preferred 3sp -> polovina 1,5sp) nesmí podlahu stáhnout
        // pod absolutní minimum - tam už je písmo nečitelné vždy.
        assertEquals(
            minTranslationFontSp(1f),
            readabilityMinFontSp(1f, 3f),
            0.001f,
        )
    }

    @Test
    fun `readability floor without a native estimate falls back to the absolute floor`() {
        // Bloky bez nativeLineHeightF (odhad nativní velikosti chybí) se chovají jako dřív.
        assertEquals(minTranslationFontSp(1f), readabilityMinFontSp(1f, null), 0.001f)
        assertEquals(minTranslationFontSp(1f), readabilityMinFontSp(1f, 0f), 0.001f)
    }

    @Test
    fun `readability floor scales down with the reader text setting via preferred size`() {
        // preferredFontSp už textScale obsahuje (násobí se jím v TranslationLayer) - kdo si
        // písmo zmenšuje, dostane i úměrně nižší floor. Funkce sama scale neaplikuje,
        // proto test předává už přenásobenou hodnotu.
        val scaledPreferred = 14f * 0.7f // simulace textScale 0,7
        assertEquals(scaledPreferred * 0.5f, readabilityMinFontSp(0.7f, scaledPreferred), 0.001f)
    }

    @Test
    fun `raised floor makes the fitter report no-fit instead of microscopic text`() {
        // Integrační kontrakt, na kterém celá oprava stojí: když se text nevejde ani na
        // zvednuté podlaze, fitter vrátí přesně podlahu (signál pro truncateToFit v
        // callerovi) místo aby našel "úspěch" na nečitelné velikosti. Dřív se totéž stávalo
        // až na 2sp - viz audit str. 5 (10řádká expozice mikroskopická i ve velké bublině).
        val text = "TENTO PŘÍBĚH SE ODEHRÁVÁ VE SVĚTĚ KDE LIDÉ"
        val floorSp = 8f // citelnostni floor, jako by preferred bylo 16sp
        // Box s výškou na jediný řádek podlahového písma (8sp -> řádek 10px, text potřebuje
        // 2+ řádky ve fakeMeasure) - dlouhý text se do něj při žádné velikosti nad floor
        // nevejde.
        val result = fitFontSizeToBox(
            minFontSp = floorSp,
            maxFontSp = 36f,
            boxWidthPx = 120f,
            maxHeightPx = 15f,
            measure = { fontSp, maxW -> fakeMeasure(text, fontSp, maxW) },
        )
        assertEquals(
            "nepojmutelný text musí skončit přesně na podlaze (signál k zkrácení), ne na nečitelné velikosti",
            floorSp,
            result.fontSp,
            0.001f,
        )
    }

    @Test
    fun `normal expansion still fits above the floor untouched`() {
        // Regrese proti přehnanému floor: běžná bublina, kam se překlad vejde na 0,6-0,8x
        // nativní velikosti (typická expanze CJK->čeština), musí zůstat nedotčená - floor
        // zasahuje jen u patologických přetečení.
        val text = "ANO"
        val floorSp = readabilityMinFontSp(1f, 14f)
        val result = fitFontSizeToBox(
            minFontSp = floorSp,
            maxFontSp = 36f,
            boxWidthPx = 200f,
            maxHeightPx = 100f,
            measure = { fontSp, maxW -> fakeMeasure(text, fontSp, maxW) },
        )
        assertTrue(
            "krátký překlad v prostorné bublině musí zůstat vysoko nad floor (dostal ${result.fontSp}, floor $floorSp)",
            result.fontSp > floorSp * 1.5f,
        )
    }

    // ── truncateToFit (WP7 - nouzový post-řez místo uříznutého řádku) ──

    @Test
    fun `text that already fits is returned unchanged`() {
        assertEquals("KDE JSME?", truncateToFit("KDE JSME?") { true })
    }

    @Test
    fun `an overflowing text drops trailing words until it fits`() {
        // "vejde se" jen když má kandidát <= 3 slova - simuluje box na 3 slova.
        val fits: (String) -> Boolean = { it.split(' ').size <= 3 }
        val result = truncateToFit("TO JSEM VŮBEC NEMYSLEL TAK", fits = fits)
        assertEquals("TO JSEM VŮBEC…", result)
    }

    @Test
    fun `trailing punctuation is stripped before the ellipsis`() {
        val fits: (String) -> Boolean = { it.split(' ').size <= 2 }
        assertEquals("TO JSEM…", truncateToFit("TO JSEM NEMYSLEL.", fits = fits))
    }

    @Test
    fun `a single word that does not fit is left for the clip`() {
        // Nezkracovat na prázdný řetězec - klip se postará líp než smazání obsahu.
        assertEquals("KONSTANTINOPLE", truncateToFit("KONSTANTINOPLE") { false })
    }

    @Test
    fun `structured field text is never truncated`() {
        // "\n" nese povinnou strukturu (popisek/jméno/podtitul) - zkrácení by rozbilo pole.
        val text = "POPISEK\nJMÉNO\nPODTITUL"
        assertEquals(text, truncateToFit(text) { false })
    }

    @Test
    fun `truncation stops at the iteration cap`() {
        // fits nikdy neprojde a slov je víc než maxIterations - musí to doběhnout, ne viset.
        val long = (1..60).joinToString(" ") { "SLOVO$it" }
        assertEquals(long, truncateToFit(long, fits = { false }, maxIterations = 24))
    }

    @Test
    fun `isMidWordBreak flags letter-to-letter break without a hyphen marker`() {
        // Audit Vagabondu: "VARO${SH}VÁNÍ" se vykreslilo jako "VAROV"/"ÁNÍ" - nouzový
        // zlom ZA 'V' na indexu 5 (offset konce řádku = 6, před 'Á'), NE na označeném
        // soft hyphenu na pozici 4 - ten zůstal neviditelný uprostřed prvního řádku.
        val text = "VARO${SH}VÁNÍ PRO RODI${SH}ČE"
        assertTrue(isMidWordBreak(text, 6))
    }

    @Test
    fun `isMidWordBreak allows break right after the soft hyphen`() {
        // Legální zlom "VARO-"/"VÁNÍ": řádek končí znaky "VARO­" (U+00AD se kreslí
        // jako pomlčka) - index nového řádku ukazuje na 'V'.
        val text = "VARO${SH}VÁNÍ"
        assertFalse(isMidWordBreak(text, 5))
    }

    @Test
    fun `isMidWordBreak allows break at the soft hyphen itself`() {
        // Varianta měřiče, co koncový index dá PŘED rozdělovník - zlom "VARO"/"­VÁNÍ".
        val text = "VARO${SH}VÁNÍ"
        assertFalse(isMidWordBreak(text, 4))
    }

    @Test
    fun `isMidWordBreak allows breaks on spaces, newlines and hard hyphens`() {
        assertFalse(isMidWordBreak("HELLO WORLD", 6))   // před 'W' je mezera
        assertFalse(isMidWordBreak("HELLO WORLD", 5))   // před ' ' je 'O' - zlom NA mezeře
        assertFalse(isMidWordBreak("A\nB", 2))           // nový řádek
        assertFalse(isMidWordBreak("WELL-KNOWN", 5))    // zlom za tvrdou pomlčkou
    }

    @Test
    fun `isMidWordBreak ignores CJK and spaceless indic scripts`() {
        // Japonština nemá mezery - zlom あ|い je legální, ne nouzový char-break.
        assertFalse(isMidWordBreak("あいうえお", 2))
        // Thai (0x0E00-0x17FF) láme zalamovač po slabikách bez mezer.
        assertFalse(isMidWordBreak("สวัสดีครับ", 3))
    }

    @Test
    fun `fitFontSizeToBox does not crash when minFontSp exceeds maxFontSp`() {
        val result = fitFontSizeToBox(
            minFontSp = 47.57f,
            maxFontSp = 36f,
            boxWidthPx = 800f,
            maxHeightPx = 800f,
            preferredFontSp = 95f,
            measure = { fontSp, maxW -> fakeMeasure("VELKÝ NADPIS", fontSp, maxW) },
        )
        assertEquals(36f, result.fontSp, 0.01f)
    }

    @Test
    fun `effectiveCenteredRenderWidthPx shrinks width symmetrically for horizontal offset`() {
        assertEquals(100f, com.haise.jiyu.ui.reader.effectiveCenteredRenderWidthPx(100f, 0f), 0.01f)
        assertEquals(60f, com.haise.jiyu.ui.reader.effectiveCenteredRenderWidthPx(100f, 20f), 0.01f)
        assertEquals(60f, com.haise.jiyu.ui.reader.effectiveCenteredRenderWidthPx(100f, -20f), 0.01f)
        assertEquals(1f, com.haise.jiyu.ui.reader.effectiveCenteredRenderWidthPx(100f, 80f), 0.01f)
    }
}
