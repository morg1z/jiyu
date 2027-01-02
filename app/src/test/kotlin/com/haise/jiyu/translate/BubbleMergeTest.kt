package com.haise.jiyu.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Čistý JVM test [mergeNearbyLines]/[hasWallBetween] (žádná Android/Bitmap závislost) -
 * reprodukuje uživatelskou zpětnou vazbu: bublina "HOW DID YOU MANAGE TO ATTACK HER..."
 * úplně zmizela (sloučila se s jinou, sousední bublinou) a stránka s reklamou na anime
 * dostala jednu přebujelou barevnou plochu přes tři původně samostatné captions.
 */
class BubbleMergeTest {

    private fun block(text: String, left: Float, top: Float, right: Float, bottom: Float) =
        RawTextBlock(text = text, leftF = left, topF = top, rightF = right, bottomF = bottom)

    private class FakeCanvas(val width: Int, val height: Int, fill: Int) : PixelSource {
        val pixels = IntArray(width * height) { fill }
        override fun colorAt(x: Int, y: Int): Int = pixels[(y.coerceIn(0, height - 1)) * width + x.coerceIn(0, width - 1)]
        fun fillRect(left: Int, top: Int, right: Int, bottom: Int, color: Int) {
            for (y in top..bottom) for (x in left..right) pixels[y * width + x] = color
        }
    }

    // ── mergeNearbyLines (bez wall-check, výchozí = stará čistě geometrická logika) ──

    @Test
    fun `merges two vertically stacked lines within the same bubble`() {
        val a = block("Ahoj", 0.30f, 0.10f, 0.50f, 0.14f)
        val b = block("light", 0.30f, 0.145f, 0.50f, 0.185f)

        val merged = mergeNearbyLines(listOf(a, b))

        assertEquals(1, merged.size)
        assertEquals("Ahoj light", merged[0].text)
        assertEquals(2, merged[0].lineCount)
    }

    @Test
    fun `orders double-lobe cloud bubble by lobes instead of interleaving lines vertically`() {
        // Reprodukuje Chainsaw Man ch.1 str. 3: dvoj-oblackova bublina, levy lalok
        // "300" / "GRAND.", pravy lalok "MY RIGHT" / "EYE WAS...". Razeni ciste podle
        // (topF, leftF) radky prolne podle Y souradnice - model dostava
        // "MY RIGHT 300 EYE WAS... GRAND." a prelozi nesmysl ("Moje prave 300 oko").
        // Laloky se v X temer neprekryvaji, takze se maji sloucit az po sobe - manga
        // poradi zprava doleva: "MY RIGHT EYE WAS... 300 GRAND."
        val myRight = block("MY RIGHT", 0.51f, 0.330f, 0.62f, 0.355f)
        val threeHundred = block("300", 0.42f, 0.340f, 0.47f, 0.360f)
        val eyeWas = block("EYE WAS...", 0.52f, 0.370f, 0.62f, 0.395f)
        val grand = block("GRAND.", 0.42f, 0.375f, 0.50f, 0.400f)

        val merged = mergeNearbyLines(listOf(myRight, threeHundred, eyeWas, grand))

        assertEquals(1, merged.size)
        assertEquals("MY RIGHT EYE WAS... 300 GRAND.", merged[0].text)
    }

    @Test
    fun `keeps single-column centered lettering ordered purely vertically`() {
        // Centrované radky bezne bubliny - uzsi radek je cely uvnitr x-rozsahu sirsi radky,
        // prekryv je vysoky, zadne sloupce se nedetekuji a poradi zustava topF.
        val a = block("THIS IS A LONGER LINE", 0.30f, 0.10f, 0.70f, 0.14f)
        val b = block("SHORT", 0.42f, 0.15f, 0.58f, 0.19f)
        val c = block("AND ANOTHER LONG ONE", 0.32f, 0.20f, 0.68f, 0.24f)

        val merged = mergeNearbyLines(listOf(a, b, c))

        assertEquals(1, merged.size)
        assertEquals("THIS IS A LONGER LINE SHORT AND ANOTHER LONG ONE", merged[0].text)
    }

    @Test
    fun `does not merge caption boxes separated by a black panel border`() {
        // Reprodukuje Chainsaw Man ch.1: tri vodorovne naracni boxy ("STILL, IS IT REALLY
        // OKAY...", "THING IS, A REAL DEVIL HUNTER...", "WON'T JUST LET YAKUZA...") ve
        // vertikalnim sloupci panelu, oddelene cernymi panelovymi carami. mergeArtCaptionBlocks
        // je sloucil do jednoho vysokeho pasu 273x652 a cestina se vysazela jako sloupec
        // jednoslovnych radku - neciteltne. Cerna cara mezi nimi je zed - nesmi se sloucit.
        // YOLO boxy zadne (naracni boxy nejsou speech bubliny) - bloky jsou orphans.
        val canvas = FakeCanvas(1000, 1600, 0xFFFFFFFF.toInt())
        // cerna panelova cara mezi boxy na y = 0.295*1600 az 0.315*1600
        canvas.fillRect(0, 472, 999, 504, 0xFF000000.toInt())
        val a = block("STILL, IS IT REALLY OKAY TO HIRE", 0.45f, 0.20f, 0.69f, 0.27f)
        val b = block("THING IS, A REAL DEVIL HUNTER,", 0.45f, 0.33f, 0.69f, 0.40f)

        val merged = mergeArtCaptionBlocks(
            listOf(a, b),
            emptyList(),
            noWallBetween = { x, y ->
                !hasWallBetween(canvas, 1000, 1600, x, y)
            },
        )

        assertEquals(2, merged.size)
    }

    @Test
    fun `still merges caption rows of one continuous caption strip`() {
        // Radky tehoz captionu - zadna zed mezi nimi - sloucit jako driv.
        val canvas = FakeCanvas(1000, 1600, 0xFFFFFFFF.toInt())
        val a = block("THE WORLD HE", 0.45f, 0.20f, 0.69f, 0.24f)
        val b = block("WAS BORN INTO", 0.46f, 0.25f, 0.68f, 0.29f)

        val merged = mergeArtCaptionBlocks(
            listOf(a, b),
            emptyList(),
            noWallBetween = { x, y ->
                !hasWallBetween(canvas, 1000, 1600, x, y)
            },
        )

        assertEquals(1, merged.size)
    }

    @Test
    fun `merges a bold emphasis word with the normal-size rest of the same bubble`() {
        // Reprodukuje uzivatelskou zpetnou vazbu (Vagabond kap. 2, str. 10): bublina
        // "WHY DON'T YOU ASK ME ANYTHING?" ma prvni slovo VYSAZENE VETSIM/TUCNYM pismem
        // (bezny komiksovy duraz), zbytek vety normalni velikosti o kus niz. Skutecne
        // souradnice z OCR (RawTextBlock) na tehle strance:
        //   "WH" (cast "WHY", tucne)  t=0.5400 b=0.5483 (vyska 0.0083)
        //   "YOU ASK ME ANY..."       t=0.5708 b=0.6000 (2 radky, prumerna vyska 0.01083)
        // Mezera mezi nimi (0.5708-0.5483=0.0225) je pres 2x prumerne vysky obou radku
        // (0.0096), takze puvodni prah (0.9x) merge odmitl - "WH" pak zustalo osamocene,
        // s bgUniform=false (lezi na okraji bubliny, ne v jejim rovnem vyplnenem stredu),
        // coz spustilo SFX heuristiku ([BubbleClassifier.detectSfx]) a bublina se ukazala
        // napůl anglicky, napůl cesky. hasWallBetween zustava skutecnou pojistkou proti
        // spojeni doopravdy ruznych bublin - tady jde jen o uvolneni geometrie.
        val a = block("WH", 0.7809f, 0.5400f, 0.8127f, 0.5483f)
        val b = block("YOU ASK ME ANY", 0.7576f, 0.5708f, 0.8433f, 0.6000f)

        val merged = mergeNearbyLines(listOf(a, b))

        assertEquals(1, merged.size)
        // Pomer vysek (0.01083/0.0083 =~ 1.30x) je pod STRUCTURED_FIELD_HEIGHT_RATIO - jde o
        // bezne zvyrazneni prvniho slova v JEDNE vete, ne oddelena pole - text musi zustat
        // spojeny mezerou, aby preklad slo prirozene preformatovat (viz merge-radku spojene
        // mezerou vs. \n nize).
        assertFalse(merged[0].text.contains('\n'))
    }

    @Test
    fun `merges structurally distinct fields with line breaks preserved instead of flattened into one sentence`() {
        // Reprodukuje uzivatelskou zpetnou vazbu (herni "system" stat-box, napr.
        // "God's Legion Support" / "Lucian" / "L-Rank Stellar-Commander"): tri radky ruzne
        // vysky (popisek/jmeno/podtitul), drive spojene MEZEROU do jedne prosaicke vety,
        // ktera pak pretekla pres box a ztratila vizualni hierarchii. Pomer nejvyssi/nejnizsi
        // vysky (0.05/0.02 = 2.5x) je jasne nad STRUCTURED_FIELD_HEIGHT_RATIO (na rozdil od
        // testu "bold emphasis" vys, kde byl pomer jen ~1.30x) - jde o odlisna pole, ne o
        // vetu s durazem.
        val label = block("God's Legion Support", 0.20f, 0.10f, 0.80f, 0.12f) // vyska 0.02
        val name = block("Lucian", 0.20f, 0.135f, 0.80f, 0.185f) // vyska 0.05
        val subtitle = block("L-Rank Stellar-Commander", 0.20f, 0.20f, 0.80f, 0.22f) // vyska 0.02

        val merged = mergeNearbyLines(listOf(label, name, subtitle))

        assertEquals(1, merged.size)
        assertEquals("God's Legion Support\nLucian\nL-Rank Stellar-Commander", merged[0].text)
    }

    @Test
    fun `does not merge lines with a large gap`() {
        val a = block("Ahoj", 0.30f, 0.10f, 0.50f, 0.14f)
        val b = block("Nazdar", 0.30f, 0.50f, 0.50f, 0.54f)

        val merged = mergeNearbyLines(listOf(a, b))

        assertEquals(2, merged.size)
    }

    @Test
    fun `merged block carries the average height of the ORIGINAL individual lines, not the whole bubble`() {
        // Kazda vstupni radka je jeste jeden samostatny radek z ML Kit (pred slouceni) - oba
        // maji vysku 0.04 (topF..bottomF). Sloucena bublina je vysoka 0.085 (0.10 az 0.185),
        // ale nativni velikost pisma se ma odvodit od JEDNOHO radku (0.04), ne od cele bubliny.
        val a = block("Ahoj", 0.30f, 0.10f, 0.50f, 0.14f)
        val b = block("light", 0.30f, 0.145f, 0.50f, 0.185f)

        val merged = mergeNearbyLines(listOf(a, b))

        assertEquals(1, merged.size)
        assertEquals(0.04f, merged[0].nativeLineHeightF, 0.001f)
    }

    @Test
    fun `a single unmerged line keeps its own height as the native line height`() {
        val a = block("Ahoj", 0.30f, 0.10f, 0.50f, 0.16f)

        val merged = mergeNearbyLines(listOf(a))

        assertEquals(0.06f, merged[0].nativeLineHeightF, 0.001f)
    }

    @Test
    fun `native line height is averaged across lines of differing height`() {
        val a = block("Ahoj", 0.30f, 0.10f, 0.50f, 0.13f) // vyska 0.03
        val b = block("light", 0.30f, 0.135f, 0.50f, 0.185f) // vyska 0.05

        val merged = mergeNearbyLines(listOf(a, b))

        assertEquals(1, merged.size)
        assertEquals(0.04f, merged[0].nativeLineHeightF, 0.001f) // prumer (0.03+0.05)/2
    }

    @Test
    fun `wall veto blocks a merge that geometry alone would allow`() {
        val a = block("Ahoj", 0.30f, 0.10f, 0.50f, 0.14f)
        val b = block("Nazdar", 0.30f, 0.145f, 0.50f, 0.185f)
        // Bez veta by se sloučily (stejné jako "merges two vertically stacked lines" výše) -
        // noWallBetween teď vrátí false, jako by tam skutečně byla vizuální hranice.
        val merged = mergeNearbyLines(listOf(a, b), noWallBetween = { _, _ -> false })

        assertEquals(2, merged.size)
    }

    // ── hasWallBetween (skutečná pixelová detekce hranice) ──

    @Test
    fun `no wall between two lines inside the same uniform bubble`() {
        val canvas = FakeCanvas(200, 200, 0xFF000000.toInt())
        canvas.fillRect(20, 20, 180, 100, 0xFFFFFFFF.toInt()) // jedna bílá bublina

        val a = block("Ahoj", 0.15f, 0.15f, 0.60f, 0.30f)
        val b = block("light", 0.15f, 0.32f, 0.60f, 0.47f)

        assertFalse(hasWallBetween(canvas, 200, 200, a, b))
    }

    @Test
    fun `wall detected between two separate bubbles with art in between`() {
        // Kreslené bubliny sahají o kousek DÁL než OCR box (reálná bublina je vždycky
        // o něco větší než text uvnitř) - proto mají navíc 6px odsazení oproti bloku a/b,
        // aby ringSeeds (margin 4px) sáhl pořád na bílou výplň, ne mimo ni.
        val canvas = FakeCanvas(400, 400, 0xFF000000.toInt()) // černá kresba/pozadí mezi bublinami
        canvas.fillRect(14, 14, 186, 86, 0xFFFFFFFF.toInt())    // bublina A (bílá)
        canvas.fillRect(14, 194, 186, 266, 0xFFFFFFFF.toInt())  // bublina B (bílá), stejná barva jako A!

        val a = block("HOW DID YOU MANAGE", 20f / 400, 20f / 400, 180f / 400, 80f / 400)
        val b = block("THIS IS MAKIMA", 20f / 400, 200f / 400, 180f / 400, 260f / 400)

        // I když obě bubliny mají STEJNOU barvu výplně, mezi nimi je pruh černé kresby -
        // vzorkované body na úsečce střed-střed ho musí zachytit.
        assertTrue(hasWallBetween(canvas, 400, 400, a, b))
    }

    @Test
    fun `wall detected between two differently colored caption boxes`() {
        val canvas = FakeCanvas(300, 300, 0xFF808080.toInt()) // šedá ilustrace na pozadí
        canvas.fillRect(20, 20, 280, 90, 0xFF2E7D32.toInt())   // zelený box ("MAPPA")
        canvas.fillRect(20, 150, 280, 220, 0xFFAD1457.toInt()) // růžový box (jiná caption)

        val a = block("FROM THE MAKERS OF JUJUTSU KAISEN", 0.10f, 0.08f, 0.90f, 0.28f)
        val b = block("A MESSAGE FROM THE STUDIO", 0.10f, 0.55f, 0.90f, 0.68f)

        assertTrue(hasWallBetween(canvas, 300, 300, a, b))
    }

    @Test
    fun `no wall reported when blocks are adjacent inside one continuous caption box`() {
        val canvas = FakeCanvas(300, 300, 0xFF2E7D32.toInt()) // celý box jedna barva
        val a = block("MAPPA", 0.10f, 0.10f, 0.90f, 0.30f)
        val b = block("A MESSAGE FROM THE STUDIO", 0.10f, 0.32f, 0.90f, 0.50f)

        assertFalse(hasWallBetween(canvas, 300, 300, a, b))
    }

    @Test
    fun `no wall reported inside a pinched two-hump speech bubble whose lines are horizontally staggered`() {
        // Reprodukuje uzivatelskou zpetnou vazbu: bublina "IF I'D KNOWN THE ROAD WOULD BE
        // LIKE THIS, I WOULDN'T HAVE MADE THE CONTRACT IN THE FIRST PLACE." se v prekladu
        // objevila jen jako "THE FIRST PLACE." - druhy radek/odstavec byl vykreslen posunuty
        // (kaskadova/"dvouhrba" bublina, bezna u rucne sazenych komiksovych bublin), takze
        // stred-stred usecka mezi oběma OCR radky prochazi SIKMO a u uzkeho hrdla mezi
        // vydutěmi minula bilou vypln - narazila na cerne pozadi vedle ni, coz stary kod
        // vyhodnotil jako "zed" a radky rozdelil na dve samostatne bubliny.
        // Kreslena bublina sahá dal nez OCR box (viz komentar u "wall detected between two
        // separate bubbles" vys - stejny duvod: ringSeeds margin 4px musi sahnout na bilou
        // vypln, ne mimo ni), proto maji vyduti 6px odsazeni oproti bloku a/b.
        val canvas = FakeCanvas(240, 240, 0xFF000000.toInt())
        canvas.fillRect(14, 14, 146, 96, 0xFFFFFFFF.toInt())    // horni vyduť (1. radek)
        canvas.fillRect(115, 90, 125, 130, 0xFFFFFFFF.toInt())  // uzke hrdlo (jen 10 px sirokce)
        canvas.fillRect(94, 124, 226, 206, 0xFFFFFFFF.toInt())  // dolni vyduť (2. radek), posunuta doprava

        val a = block("IF I'D KNOWN THE ROAD WOULD BE LIKE THIS,", 20f / 240, 20f / 240, 140f / 240, 90f / 240)
        val b = block("I WOULDN'T HAVE MADE THE CONTRACT IN THE FIRST PLACE.", 100f / 240, 130f / 240, 220f / 240, 200f / 240)

        assertFalse(hasWallBetween(canvas, 240, 240, a, b))
    }

    @Test
    fun `no wall reported when a thin tiled watermark stamp crosses only part of the gap`() {
        // Reprodukuje uzivatelskou zpetnou vazbu (Half Blood kap. 1, "Baxter/merchants"
        // bublina): "VORTEXSCANS.COM" vodoznak lezi FYZICKY mezi dvema pulkami textu jedne
        // bubliny. Puvodni kod bere jako "zed" UZ jeden jediny bod z 5 na usecce, ktery
        // nesedi na barvu ani jednoho bloku. Dense sampling sam o sobe vodoznak nevyresi -
        // jeden protinajici pruh by dal nekolik zasahu. Oprava proto vyzaduje SOUHLAS vsech
        // paralelnich sond: vodoznak tady protina jen prostredni sondu (x=200), zatimco leva
        // i prava zustavaji v bilé vyplni bubliny.
        val canvas = FakeCanvas(400, 400, 0xFF000000.toInt())
        canvas.fillRect(20, 20, 380, 380, 0xFFFFFFFF.toInt()) // jedna velka bila bublina
        // Tenky vodorovny pruh vodoznaku protina jen prostredni paralelni sondu (x=200);
        // sondu pri x=136/264 nezasahne a zustavaji v ciste bile vyplni bubliny.
        canvas.fillRect(190, 158, 210, 162, 0xFF444444.toInt())

        val a = block("IF THOSE DAMN MERCHANTS AREN'T LYING,", 0.10f, 0.10f, 0.90f, 0.30f)
        val b = block("DOESN'T THAT MEAN SOME EXTERNAL FACTOR COLLECTIVELY ALTERED THE TERRAIN?", 0.10f, 0.50f, 0.90f, 0.70f)

        assertFalse(hasWallBetween(canvas, 400, 400, a, b))
    }

    @Test
    fun `a two pixel continuous panel line is dense-sampled as a wall`() {
        // A-P0.4 regrese: puvodnich pet vzorku na t=0.15..0.85 mohlo tenkou 2px cernou
        // panelovou caru v mezere jednoduse preskocit. Hustota ~1.5px ji naopak musi trefit
        // na KAZDE ze tri paralelnich linek, i kdyz sama zabira jen zlomek vysky mezery.
        val canvas = FakeCanvas(1000, 1000, 0xFFFFFFFF.toInt())
        canvas.fillRect(0, 344, 1000, 346, 0xFF000000.toInt()) // y 344-345, souvisla cara

        val a = block("upper bubble", 0.20f, 0.20f, 0.80f, 0.30f)
        val b = block("lower bubble", 0.20f, 0.40f, 0.80f, 0.50f)

        assertTrue(hasWallBetween(canvas, 1000, 1000, a, b))
    }

    @Test
    fun `onWallCheck reports the observed hit count and verdict`() {
        val canvas = FakeCanvas(400, 400, 0xFF000000.toInt())
        canvas.fillRect(14, 14, 186, 86, 0xFFFFFFFF.toInt())
        canvas.fillRect(14, 194, 186, 266, 0xFFFFFFFF.toInt())
        val a = block("HOW DID YOU MANAGE", 20f / 400, 20f / 400, 180f / 400, 80f / 400)
        val b = block("THIS IS MAKIMA", 20f / 400, 200f / 400, 180f / 400, 260f / 400)
        var reportedHits: Int? = null
        var reportedTotal: Int? = null
        var reportedWall: Boolean? = null

        hasWallBetween(canvas, 400, 400, a, b, onWallCheck = { hits, total, wall ->
            reportedHits = hits; reportedTotal = total; reportedWall = wall
        })

        assertTrue("dense sampling musi nahlasit vyrazne vic nez puvodnich 5 bodu, dostal $reportedTotal", reportedTotal!! >= 48)
        assertTrue("skutecna zed mezi bublinami musi zasahnout vsechny paralelni sondy", reportedHits!! >= 3)
        assertEquals(true, reportedWall)
    }

    // ── yoloBoxIndexContaining / linesInDifferentYoloBoxes (viz item 8: druhá detekce jako korekce) ──

    private fun yoloBox(left: Float, top: Float, right: Float, bottom: Float) =
        DetectedBubbleBox(leftF = left, topF = top, rightF = right, bottomF = bottom, classId = 0, score = 0.9f)

    @Test
    fun `a line whose center falls inside a box resolves to that box's index`() {
        val boxes = listOf(yoloBox(0f, 0f, 0.5f, 0.5f), yoloBox(0.5f, 0.5f, 1f, 1f))
        val line = block("text", 0.1f, 0.1f, 0.3f, 0.3f)
        assertEquals(0, yoloBoxIndexContaining(line, boxes))
    }

    @Test
    fun `a line whose center falls outside every box resolves to null`() {
        val boxes = listOf(yoloBox(0f, 0f, 0.2f, 0.2f))
        val line = block("text", 0.6f, 0.6f, 0.8f, 0.8f)
        assertEquals(null, yoloBoxIndexContaining(line, boxes))
    }

    @Test
    fun `two lines in two different YOLO boxes veto the merge`() {
        val boxes = listOf(yoloBox(0f, 0f, 1f, 0.3f), yoloBox(0f, 0.7f, 1f, 1f))
        val a = block("first bubble", 0.1f, 0.1f, 0.9f, 0.2f)
        val b = block("second bubble", 0.1f, 0.8f, 0.9f, 0.9f)
        assertTrue(linesInDifferentYoloBoxes(a, b, boxes))
    }

    @Test
    fun `two lines in the same YOLO box do not veto the merge`() {
        val boxes = listOf(yoloBox(0f, 0f, 1f, 1f))
        val a = block("line one", 0.1f, 0.1f, 0.9f, 0.2f)
        val b = block("line two", 0.1f, 0.3f, 0.9f, 0.4f)
        assertFalse(linesInDifferentYoloBoxes(a, b, boxes))
    }

    @Test
    fun `a missing YOLO signal for either line never vetoes the merge`() {
        // Nejisty/chybejici YOLO box neveta - jinak by nedostatek signalu rozbil jinak
        // spravne slouceni (viz doc komentar linesInDifferentYoloBoxes).
        val boxes = listOf(yoloBox(0f, 0f, 0.2f, 0.2f))
        val a = block("inside the box", 0.05f, 0.05f, 0.15f, 0.15f)
        val b = block("far outside any box", 0.6f, 0.6f, 0.8f, 0.8f)
        assertFalse(linesInDifferentYoloBoxes(a, b, boxes))
    }

    @Test
    fun `no YOLO boxes at all never vetoes the merge`() {
        val a = block("A", 0.1f, 0.1f, 0.2f, 0.2f)
        val b = block("B", 0.7f, 0.7f, 0.8f, 0.8f)
        assertFalse(linesInDifferentYoloBoxes(a, b, emptyList()))
    }

    // ── mergeBlocksInSameYoloBox (audit Vagabondu: dva bloky pod jedním obrysem se
    //    překládaly separátně - půl-EN/půl-CS bublina "MATA-HACHI'S BEEN") ──

    @Test
    fun `two blocks whose centers share one YOLO box merge into a single block`() {
        // Geometricky příliš daleko na shouldMerge (velká svislá mezera) - bez YOLO
        // signálu by zůstaly dvěma bloky a každý by se překládal zvlášť.
        val boxes = listOf(yoloBox(0.1f, 0.1f, 0.9f, 0.5f))
        val a = block("MATA-HACHI'S BEEN", 0.2f, 0.15f, 0.8f, 0.20f)
        val b = block("ASKING YOU.", 0.3f, 0.38f, 0.7f, 0.43f)

        val merged = mergeBlocksInSameYoloBox(listOf(a, b), boxes)

        assertEquals(1, merged.size)
        assertEquals("MATA-HACHI'S BEEN ASKING YOU.", merged[0].text)
        assertEquals(2, merged[0].lineCount)
        assertEquals(0.2f, merged[0].leftF)
        assertEquals(0.8f, merged[0].rightF)
    }

    @Test
    fun `blocks in different YOLO boxes stay separate`() {
        // Kaskádová ("sněhuláková") replika = dva obrysy = dva YOLO boxy - sloučit je
        // nesmíme, to by na kresbě zmizela jedna bublina.
        val boxes = listOf(yoloBox(0.1f, 0.1f, 0.6f, 0.3f), yoloBox(0.3f, 0.4f, 0.9f, 0.6f))
        val a = block("IF I'D KNOWN…", 0.15f, 0.15f, 0.55f, 0.25f)
        val b = block("…IN THE FIRST PLACE.", 0.35f, 0.45f, 0.85f, 0.55f)

        val merged = mergeBlocksInSameYoloBox(listOf(a, b), boxes)

        assertEquals(2, merged.size)
    }

    @Test
    fun `a block outside every YOLO box keeps its own identity`() {
        // Bez signálu se nic nerozbíjí - stejná politika jako u linesInDifferentYoloBoxes.
        val boxes = listOf(yoloBox(0.1f, 0.1f, 0.5f, 0.3f))
        val inside = block("INSIDE ONE", 0.15f, 0.15f, 0.45f, 0.25f)
        val outside = block("NO BOX HERE", 0.6f, 0.6f, 0.9f, 0.65f)

        val merged = mergeBlocksInSameYoloBox(listOf(inside, outside), boxes)

        assertEquals(2, merged.size)
        assertEquals("NO BOX HERE", merged[1].text)
    }

    @Test
    fun `three blocks in one box merge in reading order`() {
        val boxes = listOf(yoloBox(0.1f, 0.05f, 0.9f, 0.6f))
        // Záměrně v nepořádku - výsledek musí číst shora dolů.
        val top = block("FIRST LINE", 0.3f, 0.10f, 0.7f, 0.14f)
        val bottom = block("THIRD LINE", 0.3f, 0.45f, 0.7f, 0.49f)
        val middle = block("SECOND LINE", 0.3f, 0.25f, 0.7f, 0.29f)

        val merged = mergeBlocksInSameYoloBox(listOf(bottom, top, middle), boxes)

        assertEquals(1, merged.size)
        assertEquals("FIRST LINE SECOND LINE THIRD LINE", merged[0].text)
        assertEquals(3, merged[0].lineCount)
    }

    @Test
    fun `empty yolo boxes leave the list untouched`() {
        val blocks = listOf(
            block("A", 0.1f, 0.1f, 0.3f, 0.15f),
            block("B", 0.1f, 0.5f, 0.3f, 0.55f),
        )
        assertEquals(blocks, mergeBlocksInSameYoloBox(blocks, emptyList()))
    }

    // ── mergeArtCaptionBlocks (audit Vagabond ch.6 - caption rozsekaný na slova) ──

    @Test
    fun `caption fragments outside every box merge into one sentence`() {
        // "FOR THE FIRST TIME IN" / "MY LIFE" / "I KILLED SOMEONE" jako tri radky
        // jednoho typeset captionu - stejna vyska pisma, tesne pod sebou, na ose.
        val blocks = listOf(
            block("FOR THE FIRST TIME IN", 0.20f, 0.10f, 0.80f, 0.14f),
            block("MY LIFE...", 0.30f, 0.145f, 0.70f, 0.18f),
            block("I KILLED SOMEONE", 0.22f, 0.185f, 0.78f, 0.22f),
        )
        val merged = mergeArtCaptionBlocks(blocks, emptyList())
        assertEquals(1, merged.size)
        assertEquals("FOR THE FIRST TIME IN MY LIFE... I KILLED SOMEONE", merged[0].text)
    }

    @Test
    fun `blocks inside a yolo box are not caption-merged`() {
        // Dve repliky pod sebou v ODLISNYCH bublinach (obe v YOLO boxech) nesmi
        // splynout jen proto, ze maji stejnou osu.
        val boxes = listOf(
            yoloBox(0.1f, 0.05f, 0.9f, 0.25f),
            yoloBox(0.1f, 0.30f, 0.9f, 0.50f),
        )
        val blocks = listOf(
            block("WHAT DID YOU DO", 0.25f, 0.10f, 0.75f, 0.15f),
            block("NOTHING.", 0.35f, 0.35f, 0.65f, 0.40f),
        )
        val merged = mergeArtCaptionBlocks(blocks, boxes)
        assertEquals(2, merged.size)
    }

    @Test
    fun `a caption line and a big headline do not merge`() {
        // Nadpis kapitoly ma 3x vetsi pismo nez caption pod nim - jiny typeset prvek.
        val blocks = listOf(
            block("VAGABOND", 0.20f, 0.02f, 0.80f, 0.14f),
            block("CHAPTER SIX", 0.35f, 0.16f, 0.65f, 0.19f),
        )
        val merged = mergeArtCaptionBlocks(blocks, emptyList())
        assertEquals(2, merged.size)
    }

    @Test
    fun `side-by-side art texts on different axes stay separate`() {
        // Dva napisy vuci sobe vlevo/vpravo - stredy dal nez ctvrtina sirky.
        val blocks = listOf(
            block("SOUND FX", 0.05f, 0.10f, 0.30f, 0.14f),
            block("CREDITS", 0.60f, 0.10f, 0.95f, 0.14f),
        )
        val merged = mergeArtCaptionBlocks(blocks, emptyList())
        assertEquals(2, merged.size)
    }

    @Test
    fun `a far apart pair of orphan texts does not merge`() {
        // Stejne pismo a osa, ale vertikalni mezera pres limit - caption radky jdou
        // tesne za sebou, tohle jsou dva nezavisle prvky stranky.
        val blocks = listOf(
            block("NARRATION TOP", 0.25f, 0.05f, 0.75f, 0.09f),
            block("NARRATION BOTTOM", 0.25f, 0.50f, 0.75f, 0.54f),
        )
        val merged = mergeArtCaptionBlocks(blocks, emptyList())
        assertEquals(2, merged.size)
    }

    @Test
    fun `scattered shout fragments with large gaps do not caption-merge`() {
        // Reprodukuje Chainsaw Man ch.5 finale: fragmenty roztroušených výkřiků na
        // double-spreadu ("FUCKIN' RESOLUTION", "MURDER THAT IMPURE YET GENUINE!",
        // "DEVIL!") lezí mimo YOLO boxy (spiky bubliny detektor minul) a sedí náhodou
        // ve volném sloupci - caption merge je spojil v jeden nesmysl
        // "...RESOLUTION, MURDER THAT IMPURE YET GENUINE! DEVIL!" a preklad vysel
        // jako gulas napul cesky napul anglicky v jedne obri zaplate.
        // Mezery mezi fragmenty jsou radove vetsi nez sazba captionu (fragmenty v
        // ruznych panelech), navrhovane zostreni CAPTION_MAX_GAP_LINES je musi vetovat.
        // Mezery 1.0-1.1x vyska radku: fragmenty v sousednich panelech - pod starym
        // prahem 1.2 se sloucily, pod zostrenym 0.7 se nesmi.
        val a = block("FUCKIN' RESOLUTION", 0.30f, 0.100f, 0.70f, 0.140f)
        val b = block("MURDER THAT IMPURE YET GENUINE!", 0.28f, 0.183f, 0.72f, 0.225f)
        val c = block("DEVIL!", 0.42f, 0.265f, 0.58f, 0.303f)

        val merged = mergeArtCaptionBlocks(listOf(a, b, c), emptyList())

        assertEquals(3, merged.size)
    }

    @Test
    fun `caption rows with normal typeset leading still merge`() {
        // Kontrolni polozka zostreneho prahu: skutecny caption strip ma fadky tesne
        // za sebou (leading 0.1-0.4 vysky radku) - zostreny prah 0.7 je musi porad
        // spojit. Viz `caption fragments outside every box merge into one sentence`.
        val blocks = listOf(
            block("FOR THE FIRST TIME IN", 0.20f, 0.10f, 0.80f, 0.14f),
            block("MY LIFE...", 0.30f, 0.155f, 0.70f, 0.19f),
            block("I KILLED SOMEONE", 0.22f, 0.205f, 0.78f, 0.24f),
        )
        val merged = mergeArtCaptionBlocks(blocks, emptyList())
        assertEquals(1, merged.size)
    }

    @Test
    fun `shout ending with bang does not absorb the next fragment below`() {
        // Horni fragment konci vykricnikem - v caption stripu konci vykricnikem az
        // posledni radek, takze bang uprostred "sloupce" je dukaz samostatne repliky.
        val a = block("DEVIL!", 0.40f, 0.100f, 0.60f, 0.135f)
        val b = block("CHAINSAW MAN", 0.38f, 0.150f, 0.62f, 0.185f)

        val merged = mergeArtCaptionBlocks(listOf(a, b), emptyList())

        assertEquals(2, merged.size)
    }

    @Test
    fun `interleaved height clusters split into separate blocks`() {
        // Chainsaw Man ch.5 finale: maly caption (vyska ~0.015) se v Y proplata s velkym
        // vykrilkem (~0.035). Tranzitivni merge je spoji do jednoho bloku a radky se
        // prolhnou podle Y - preklad je nemozny gulas. Clustery se maji rozdelit.
        val cap1 = block("OVERWHELMING", 0.05f, 0.700f, 0.45f, 0.715f)
        val shout1 = block("I'LL FUCKIN'", 0.30f, 0.710f, 0.70f, 0.745f)
        val cap2 = block("RESOLUTION,", 0.06f, 0.720f, 0.44f, 0.735f)
        val shout2 = block("MURDER THAT", 0.32f, 0.750f, 0.68f, 0.785f)
        val cap3 = block("IMPURE YET GENUINE!", 0.05f, 0.740f, 0.45f, 0.755f)
        val shout3 = block("DEVIL!", 0.40f, 0.790f, 0.60f, 0.825f)

        val merged = mergeNearbyLines(listOf(cap1, shout1, cap2, shout2, cap3, shout3))

        // caption a shout musi byt oddelene bloky - zadny nesmi obsahovat oboje
        assertTrue("expected split, got: " + merged.map { it.text }, merged.size >= 2)
        for (m in merged) {
            val hasCap = m.text.contains("OVERWHELMING") || m.text.contains("RESOLUTION")
            val hasShout = m.text.contains("FUCKIN") || m.text.contains("MURDER") || m.text.contains("DEVIL!")
            assertFalse("goulash block: " + m.text, hasCap && hasShout)
        }
    }

    @Test
    fun `emphasized first word stays merged with the rest of the sentence`() {
        // Regresni straz: "WHY DON'T" velkym pismem + zbytek vety normalne pod nim -
        // vyskové clustery 2, ale NEPROPLATE (velke slovo je navrchu, pak same male).
        val emph = block("WHY DON'T", 0.30f, 0.100f, 0.55f, 0.135f)
        val rest1 = block("you ask me", 0.31f, 0.160f, 0.50f, 0.172f)
        val rest2 = block("anything?", 0.32f, 0.176f, 0.48f, 0.188f)

        val merged = mergeNearbyLines(listOf(emph, rest1, rest2))

        assertEquals(1, merged.size)
    }
}

