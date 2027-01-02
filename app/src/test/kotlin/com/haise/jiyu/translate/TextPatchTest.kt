package com.haise.jiyu.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Testy záplaty textu pod bublinou.
 *
 * Proč to vzniklo: když text leží přímo na kresbě (žádná bublina), appka dosud přes celý box
 * natáhla JEDNU navzorkovanou barvu. Na barevné nebo členité kresbě z toho vznikla placka -
 * odtud uživatelské stížnosti na "hnědou skvrnu přes titulní kresbu" a "černou skvrnu přes
 * obličej". Jedna barva prostě nemůže nahradit kus obrázku.
 *
 * Nově se zakryjí jen samotné tahy písmen a každý takový pixel se dopočítá z okolního pozadí,
 * takže kresba mezi písmeny přežije. Není to skutečný inpainting (ten potřebuje neuronový
 * model a server), ale proti jednolité placce je to úplně jiná úroveň - a je to zadarmo.
 */
class TextPatchTest {

    private fun argb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    private val white = argb(255, 255, 255)
    private val black = argb(0, 0, 0)
    private val red = argb(220, 40, 40)
    private val blue = argb(40, 60, 220)

    /** Zdroj z 2D pole - [0][0] je levý horní roh. */
    private fun sourceOf(rows: List<List<Int>>) = PixelSource { x, y ->
        rows.getOrNull(y)?.getOrNull(x) ?: white
    }

    private fun grid(w: Int, h: Int, fill: Int, marks: Map<Pair<Int, Int>, Int> = emptyMap()) =
        (0 until h).map { y -> (0 until w).map { x -> marks[x to y] ?: fill } }

    @Test
    fun `text strokes are replaced by the surrounding background`() {
        // Bílé pozadí s jedním černým "tahem" uprostřed.
        val rows = grid(9, 9, white, mapOf((4 to 4) to black))
        val patch = buildTextPatch(sourceOf(rows), 9, 9, 0, 0, 9, 9, bgArgb = white)

        assertEquals("černý pixel se má nahradit pozadím", white, patch[4 * 9 + 4])
    }

    @Test
    fun `the background itself is left untouched`() {
        val rows = grid(9, 9, white, mapOf((4 to 4) to black))
        val patch = buildTextPatch(sourceOf(rows), 9, 9, 0, 0, 9, 9, bgArgb = white)

        assertEquals(white, patch[0])
        assertEquals(white, patch[8 * 9 + 8])
    }

    @Test
    fun `a colour gradient in the art survives instead of being flattened`() {
        // JÁDRO NÁLEZU: levá půlka červená, pravá modrá, uprostřed černý text. Stará cesta
        // přebarvila celý box jednou "průměrnou" barvou - fialovou, která na obrázku vůbec
        // není. Záplata musí barvy po stranách nechat být.
        val rows = (0 until 9).map { y ->
            (0 until 9).map { x ->
                when {
                    x == 4 && y in 3..5 -> black
                    x < 4 -> red
                    else -> blue
                }
            }
        }
        val patch = buildTextPatch(sourceOf(rows), 9, 9, 0, 0, 9, 9, bgArgb = red)

        assertEquals("červená strana zůstává červená", red, patch[4 * 9 + 0])
        assertEquals("modrá strana zůstává modrá", blue, patch[4 * 9 + 8])
        assertNotEquals("zakrytý pixel nesmí zůstat černý", black, patch[4 * 9 + 4])
    }

    @Test
    fun `a patched pixel takes a colour that actually occurs nearby`() {
        val rows = (0 until 9).map { y ->
            (0 until 9).map { x -> if (x == 4 && y in 3..5) black else red }
        }
        val patch = buildTextPatch(sourceOf(rows), 9, 9, 0, 0, 9, 9, bgArgb = red)

        assertEquals("uprostřed červené plochy musí vzniknout červená", red, patch[4 * 9 + 4])
    }

    @Test
    fun `a box that is entirely text still produces something instead of failing`() {
        // Degenerovaný případ - nemá se z čeho dopočítat. Nesmí spadnout ani vrátit prázdno.
        val rows = grid(6, 6, black)
        val patch = buildTextPatch(sourceOf(rows), 6, 6, 0, 0, 6, 6, bgArgb = white)

        assertEquals(36, patch.size)
        assertTrue("všechny pixely musí být neprůhledné", patch.all { (it ushr 24) == 0xFF })
    }

    @Test
    fun `only the requested region is returned`() {
        val rows = grid(20, 20, white)
        val patch = buildTextPatch(sourceOf(rows), 20, 20, 5, 5, 12, 10, bgArgb = white)

        assertEquals("šířka 7 × výška 5", 7 * 5, patch.size)
    }

    @Test
    fun `a region reaching outside the image is clamped, not crashing`() {
        val rows = grid(10, 10, white)
        val patch = buildTextPatch(sourceOf(rows), 10, 10, -4, -4, 14, 14, bgArgb = white)

        assertEquals(10 * 10, patch.size)
    }

    @Test
    fun `an empty region yields an empty result`() {
        val rows = grid(10, 10, white)
        assertEquals(0, buildTextPatch(sourceOf(rows), 10, 10, 5, 5, 5, 5, bgArgb = white).size)
    }

    @Test
    fun `thick strokes are covered too, not just their edges`() {
        // Tah široký 3 px - kdyby se doplňovalo jen z přímých sousedů jednou, zůstal by
        // uprostřed neopravený proužek.
        val rows = (0 until 11).map {
            (0 until 11).map { x -> if (x in 4..6) black else white }
        }
        val patch = buildTextPatch(sourceOf(rows), 11, 11, 0, 0, 11, 11, bgArgb = white)

        (4..6).forEach { x ->
            assertEquals("sloupec $x se má celý zaplnit pozadím", white, patch[5 * 11 + x])
        }
    }

    // -- Textová oblast: záplata je větší než OCR box, prahovat se smí jen uvnitř ----------

    @Test
    fun `art outside the text region is copied through untouched`() {
        // Záplata pokrývá celý box, přes který se bublina kreslí, a ten je větší než OCR box
        // (viz patchPlan). Kresba mimo text nesmí projít prahováním ani dopočítáváním - jinak
        // by se rozmazala tam, kde žádné písmo nikdy nebylo.
        val rows = (0 until 15).map { y ->
            (0 until 15).map { x ->
                when {
                    x in 6..8 && y in 6..8 -> black // "písmeno" uvnitř textové oblasti
                    x == 1 && y in 2..12 -> black // detail kresby daleko od textu
                    else -> white
                }
            }
        }
        val patch = buildTextPatch(
            sourceOf(rows), 15, 15, 0, 0, 15, 15, bgArgb = white,
            textLeft = 5, textTop = 5, textRight = 10, textBottom = 10,
        )

        assertEquals("tah uvnitř textové oblasti se zakryje", white, patch[7 * 15 + 7])
        assertEquals("kresba mimo textovou oblast zůstává", black, patch[7 * 15 + 1])
    }

    @Test
    fun `without a text region the whole patch is thresholded as before`() {
        // Zpětná kompatibilita - volání bez textové oblasti se chová přesně jako dřív.
        val rows = (0 until 15).map { y ->
            (0 until 15).map { x -> if (x == 1 && y in 2..12) black else white }
        }
        val patch = buildTextPatch(sourceOf(rows), 15, 15, 0, 0, 15, 15, bgArgb = white)

        assertNotEquals("bez omezení se tah zakryje kdekoliv", black, patch[7 * 15 + 1])
    }

    @Test
    fun `the text region is read in image coordinates, not patch coordinates`() {
        // Záplata začíná na (4,4) obrázku, textová oblast je zadaná v souřadnicích OBRÁZKU -
        // kdyby se braly jako souřadnice záplaty, posunula by se o celý offset a maska by
        // dopadla na jiné písmeno.
        val rows = (0 until 20).map { y ->
            (0 until 20).map { x -> if (x in 12..13 && y in 12..13) black else white }
        }
        val patch = buildTextPatch(
            sourceOf(rows), 20, 20, 4, 4, 20, 20, bgArgb = white,
            textLeft = 11, textTop = 11, textRight = 15, textBottom = 15,
        )

        val w = 16
        assertEquals("tah na (12,12) obrázku leží v záplatě na (8,8)", white, patch[8 * w + 8])
    }

    // -- Tlusté komiksové písmo přes kresbu (nahlášené "...HAS ENDED.") -------------------

    /**
     * Kus caption pásu tak, jak vypadá na barevné stránce: nízký a široký, přes pestrou kresbu,
     * a písmo je BÍLÉ JÁDRO S TMAVÝM OBRYSEM - takhle se sází text ležící rovnou v obrázku,
     * aby byl čitelný přes cokoli pod sebou.
     */
    private fun captionOnArtwork(w: Int, h: Int, strokeWidth: Int): List<List<Int>> {
        val coreStart = w / 2 - strokeWidth / 2
        val coreEnd = coreStart + strokeWidth - 1
        return (0 until h).map { y ->
            (0 until w).map { x ->
                when {
                    x in coreStart..coreEnd -> white // jádro písmene
                    x == coreStart - 1 || x == coreEnd + 1 -> black // obrys kolem něj
                    // Pestrá kresba pod textem - žádná souvislá barva.
                    (x / 5 + y / 5) % 2 == 0 -> red
                    else -> blue
                }
            }
        }
    }

    /** Kolik pixelů jádra tahu zůstalo po záplatě pořád bílých, tedy nezakrytých. */
    private fun leftoverCorePixels(patch: IntArray, w: Int, h: Int, strokeWidth: Int): Int {
        val coreStart = w / 2 - strokeWidth / 2
        var leftover = 0
        for (y in 0 until h) {
            for (x in coreStart until coreStart + strokeWidth) {
                if (patch[y * w + x] == white) leftover++
            }
        }
        return leftover
    }

    @Test
    fun `a thick outlined caption stroke is covered, not left showing`() {
        // Ověřená DOMNĚNKA, která se nepotvrdila, a proto tu zůstává jako regresní test.
        //
        // Nabízelo se, že za nedočištěný caption "...HAS ENDED." může okno adaptivního
        // prahování: odvozuje se z rozměrů záplaty (min(w,h)/6) a caption pás je nízký, takže
        // u tlustého tahu by okno skončilo celé uvnitř písma - průměr okolí by vyšel jako barva
        // tahu a pixel by se za text neoznačil. Změřeno: nestává se to, protože označené okraje
        // tahu se ještě dilatují (MASK_DILATION), a to vnitřek devítipixelového tahu uzavře.
        val w = 240
        val h = 36
        val strokeWidth = 9
        val rows = captionOnArtwork(w, h, strokeWidth)
        val patch = buildTextPatch(sourceOf(rows), w, h, 0, 0, w, h, bgArgb = red)

        val leftover = leftoverCorePixels(patch, w, h, strokeWidth)
        assertEquals("z tahu zůstalo $leftover bílých pixelů - písmo prosvítá dál", 0, leftover)
    }

    @Test
    fun `a thin stroke in the same low strip still works`() {
        // Protipól: tenký tah ve stejně nízkém pásu fungoval i dřív a musí fungovat dál.
        val w = 240
        val h = 36
        val rows = captionOnArtwork(w, h, strokeWidth = 3)
        val patch = buildTextPatch(sourceOf(rows), w, h, 0, 0, w, h, bgArgb = red)

        assertEquals(0, leftoverCorePixels(patch, w, h, 3))
    }

    @Test
    fun `the artwork around a covered caption is not smeared away`() {
        // Pojistka proti přestřelení: větší okno nesmí začít označovat za text i samotnou
        // kresbu, jinak by se z opravy stala ta placka, kvůli které záplata vznikla.
        val w = 240
        val h = 36
        val rows = captionOnArtwork(w, h, strokeWidth = 9)
        val patch = buildTextPatch(sourceOf(rows), w, h, 0, 0, w, h, bgArgb = red)

        val farX = 20
        val farY = 18
        assertEquals("kresba mimo písmo se nesmí dopočítávat", rows[farY][farX], patch[farY * w + farX])
    }

    @Test
    fun `letters reaching a hair outside the OCR box are still covered`() {
        // JÁDRO NÁLEZU. Maska se ořezává přesně na OCR box, jenže ten box je jen aproximace -
        // ML Kit ho běžně vede o pár pixelů uvnitř skutečného otisku písma (naměřeno sondou na
        // zařízení: u repliky kreslené od x=180 vrátil levý okraj až na 190). Co přesáhne,
        // zůstane v obraze nedotčené: lem kolem písmen, spodek dotahů, tečky na hranici.
        //
        // Přesně tak vypadal nahlášený caption "...HAS ENDED." - po překladu pořád čitelný.
        val w = 60
        val h = 40
        // Svislý bílý tah přes celou výšku, na pestré kresbě.
        val rows = (0 until h).map { y ->
            (0 until w).map { x ->
                when {
                    x in 28..33 -> white
                    (x / 5 + y / 5) % 2 == 0 -> red
                    else -> blue
                }
            }
        }
        // OCR box tah TĚSNĚ míjí po obou stranách - hlásí 30..31 místo skutečných 28..33.
        val patch = buildTextPatch(
            sourceOf(rows), w, h, 0, 0, w, h, bgArgb = red,
            textLeft = 30, textTop = 0, textRight = 32, textBottom = h,
        )

        val leftover = (0 until h).sumOf { y ->
            (28..33).count { x -> patch[y * w + x] == white }
        }
        assertEquals("z tahu zůstalo $leftover bílých pixelů mimo hlášený OCR box", 0, leftover)
    }

    // -- Jádrová barva písma (meanTextArgbOut) ------------------------------------------
    // Překlad se nad záplatou kreslí barvou originálu, ne černou/bílou podle pozadí - jinak
    // by bílý caption na světlé kresbě vylezl černě a nevypadal jako součást malby.

    @Test
    fun `the reported text colour is the light core of an outlined caption, not its dark edge`() {
        // Bílé jádro s černým lemem na pestré kresbě: prostý průměr masky by spadl do šedé,
        // jádrová barva musí vyjít světlá.
        val w = 240
        val h = 36
        val rows = captionOnArtwork(w, h, strokeWidth = 9)
        val out = IntArray(1)
        buildTextPatch(sourceOf(rows), w, h, 0, 0, w, h, bgArgb = red, meanTextArgbOut = out)

        val lum = (0.299 * ((out[0] shr 16) and 0xFF) + 0.587 * ((out[0] shr 8) and 0xFF) + 0.114 * (out[0] and 0xFF))
        assertTrue("jádro bílého captionu má vyjít světlé, vyšlo ${lum.toInt()}", lum > 180.0)
    }

    @Test
    fun `the reported text colour of a dark title is dark`() {
        // Opačná polarita: černý nápis na světlé kresbě má vyjít tmavě, ne smíchaně.
        val w = 60
        val h = 40
        val rows = (0 until h).map { y ->
            (0 until w).map { x -> if (x in 28..33) black else argb(235, 230, 220) }
        }
        val out = IntArray(1)
        buildTextPatch(sourceOf(rows), w, h, 0, 0, w, h, bgArgb = white, meanTextArgbOut = out)

        val lum = (0.299 * ((out[0] shr 16) and 0xFF) + 0.587 * ((out[0] shr 8) and 0xFF) + 0.114 * (out[0] and 0xFF))
        assertTrue("jádro černého nápisu má vyjít tmavé, vyšlo ${lum.toInt()}", lum < 75.0)
    }

    @Test
    fun `no text pixels means no reported colour`() {
        // Jednolitá oblast bez písma - volající se podle nuly pozná, že barva není.
        val rows = grid(12, 12, argb(120, 140, 160))
        val out = IntArray(1)
        buildTextPatch(sourceOf(rows), 12, 12, 0, 0, 12, 12, bgArgb = white, meanTextArgbOut = out)

        assertEquals("bez textových pixelů se hlásí 0", 0, out[0])
    }

    @Test
    fun `the tolerance around the OCR box does not reach into unrelated artwork`() {
        // Pojistka: lem kolem textové oblasti se počítá z její VELIKOSTI, takže u malého boxu
        // zůstane malý. Kresba dál od textu se nesmí začít prahovat ani dopočítávat.
        val w = 200
        val h = 40
        val rows = (0 until h).map { y ->
            (0 until w).map { x -> if ((x / 5 + y / 5) % 2 == 0) red else blue }
        }
        val patch = buildTextPatch(
            sourceOf(rows), w, h, 0, 0, w, h, bgArgb = red,
            textLeft = 95, textTop = 15, textRight = 105, textBottom = 25,
        )

        listOf(10 to 5, 190 to 35, 10 to 35).forEach { (x, y) ->
            assertEquals("kresba na ($x,$y) je daleko od textu", rows[y][x], patch[y * w + x])
        }
    }

    @Test
    fun `dense glyph rows on uniform paper are erased, not rolled back`() {
        // Regresní test uniformity-brány rollbacku výbuchu masky. Husté řady tahů
        // (model CJK sazby) na čistém papíru: expanze masky pokryje skoro celý region
        // - což je SPRÁVNĚ, protože text tam doopravdy je. Před branou rollback
        // hodil masku zpět na fragmentární konzervativní a tahy přežily čitelné
        // pod překladem (audit manhuy yaoshenji - husté kanji řady v bublině).
        // Synteticky: mřížka tahů 2px inkoust / 2-3px mezera - hustota jako kanji.
        val w = 90
        val h = 60
        fun ink(x: Int, y: Int): Boolean {
            if (x !in 8 until w - 8 || y !in 6 until h - 6) return false
            return x % 5 < 2 || y % 7 < 2
        }
        val rows = (0 until h).map { y ->
            (0 until w).map { x -> if (ink(x, y)) black else white }
        }
        val patch = buildTextPatch(
            sourceOf(rows), w, h, 0, 0, w, h, bgArgb = white,
            textLeft = 8, textTop = 6, textRight = w - 8, textBottom = h - 6,
        )

        // Reprezentativní inkoustové pozice uvnitř regionu musí skončit světlé.
        var checked = 0
        var erased = 0
        for (y in 10 until h - 10) {
            for (x in 12 until w - 12) {
                if (!ink(x, y)) continue
                checked++
                if (luminanceOf(patch[y * w + x]) > 200) erased++
            }
        }
        assertTrue("musi existovat inkoustove pozice ke kontrole", checked > 50)
        assertTrue(
            "husty text na jednolitem papiru se ma vymazat (vymazano $erased/$checked)",
            erased * 100 >= checked * 90,
        )
    }

    @Test
    fun `disjoint glyph strokes survive texture suppression on uniform background`() {
        // Model huste CJK sazby: tahy glyfu se NEDOTYKAJI (na rozdil od mrizky v
        // regresnim testu rollbacku). Kazdy tah je samostatna komponenta - tenka
        // (2px), kratka (glyf-scale). Realny capture yaoshenji str.3: takove tahy
        // suppressTextureNoise zahodil jako "texture noise" (plocha 2x10=20 < minArea
        // 64, tenko-dlouhe 2x10) a vysledna maska kryla jen 81% inkoustu - duchove
        // pod prekladem. Na UNIFORMNIM podkladu (interier bubliny) je filtrovani
        // komponent zbytecne a skodlive: textura tam z principu neni a pretizeni
        // masky fill nic nestoji - tahy se maji zachovat.
        val w = 80
        val h = 60
        val rl = 6; val rt = 6; val rr = w - 6; val rb = h - 6
        val lum = IntArray(w * h) { 250 }
        val mask = BooleanArray(w * h)
        // glyfy: sloupce x = 10,24,38,52; radky y = 8,26 - kazdy glyf 3 disjunktni tahy
        for (gx in listOf(10, 24, 38, 52)) {
            for (gy in listOf(8, 26)) {
                // vertikalni tah 2x9
                for (dx in 0..1) for (dy in 0..8) {
                    val x = gx + dx; val y = gy + dy
                    mask[y * w + x] = true; lum[y * w + x] = 10
                }
                // horizontalni tah 6x2 (posunuty, nedotika se vertikalniho - mezera 2px)
                for (dx in 4..9) for (dy in 3..4) {
                    val x = gx + dx; val y = gy + dy
                    mask[y * w + x] = true; lum[y * w + x] = 10
                }
                // kratky vertikalni tah 2x6 vpravo
                for (dx in 8..9) for (dy in 7..12) {
                    val x = gx + dx; val y = gy + dy
                    if (x < w && y < h) { mask[y * w + x] = true; lum[y * w + x] = 10 }
                }
            }
        }
        val strokesBefore = mask.count { it }
        assertTrue("synteticky vstup ma obsahovat tahy", strokesBefore > 200)

        suppressTextureNoise(mask, lum, w, h, rl, rt, rr, rb, enabled = true, uniformBackground = true)

        val strokesAfter = mask.count { it }
        assertTrue(
            "na uniformnim podkladu se tahy glyfu nemaji filtrovat jako textura " +
                "(zbylo $strokesAfter/$strokesBefore)",
            strokesAfter * 100 >= strokesBefore * 90,
        )
    }

    @Test
    fun `crosshatch texture is still filtered when background is not uniform`() {
        // Regresni kontrola: srafovaci/crosshatch pole (tenke dlouhe cary + drobne
        // komponenty) se na NEuniformnim podkladu filtrovat ma - jinak fill premaluje
        // kresbu (audit barcode pruhu). Vstup: huste tenke cary pres cely region.
        val w = 80
        val h = 60
        val rl = 6; val rt = 6; val rr = w - 6; val rb = h - 6
        val lum = IntArray(w * h) { 250 }
        val mask = BooleanArray(w * h)
        // crosshatch: diagonalni carry 1px s periodou 4 v obou smerech - na bilem poli,
        // ale pozadi deklarovane jako neuniformni (uniformBackground=false)
        for (y in rt until rb) {
            for (x in rl until rr) {
                if ((x + y) % 4 == 0 || (x - y + 400) % 4 == 0) {
                    mask[y * w + x] = true; lum[y * w + x] = 30
                }
            }
        }
        val before = mask.count { it }
        assertTrue("crosshatch vstup je husty", before > 300)

        suppressTextureNoise(mask, lum, w, h, rl, rt, rr, rb, enabled = true, uniformBackground = false)

        val after = mask.count { it }
        assertTrue(
            "crosshatch textura se ma odfiltrovat (zbylo $after/$before)",
            after * 100 <= before * 30,
        )
    }
    @Test
    fun `conservative rollback keeps a two pixel halo for a sparse glyph`() {
        val w = 20
        val h = 20
        val conservative = BooleanArray(w * h)
        val center = 10 * w + 10
        conservative[center] = true

        val out = conservativeHaloRollback(
            conservativeMask = conservative,
            w = w, h = h,
            rl = 0, rt = 0, rr = w, rb = h,
            regionPx = w * h,
        )

        assertTrue(out[center])
        assertTrue(out[10 * w + 12]) // radius 2 v horizontalni ose
        assertFalse(out[10 * w + 13]) // radius 3 uz do halo nepatri
        assertTrue("ridka maska nema explodovat", out.count { it } < 20)
    }

    @Test
    fun `conservative rollback falls back from strong to gentle halo when strong dilation explodes`() {
        // 6x6 jadro v regionu 10x10: 2px dilatace pokryje 88 % (> 72 %) a musi
        // byt zamitnuta; 1px dilatace pokryje 60 % (< 80 %), takze halo prece jen zustane.
        // Dilate je 4-neighborhood, takze rohy se nevyplni ctvercove.
        val w = 10
        val h = 10
        val conservative = BooleanArray(w * h)
        for (y in 2..7) for (x in 2..7) conservative[y * w + x] = true

        val out = conservativeHaloRollback(
            conservativeMask = conservative,
            w = w, h = h,
            rl = 0, rt = 0, rr = w, rb = h,
            regionPx = w * h,
        )

        assertEquals(60, out.count { it })
        assertTrue(out[2 * w + 1])
        assertFalse(out[0])
        assertFalse(out[9 * w + 9])
    }

    @Test
    fun `conservative rollback returns the bare mask when even one pixel halo explodes`() {
        // 8x8 jadro v 10x10 regionu: i 1px dilatace pokryje 96 % (> 80 %),
        // takze bezpecny vysledek je puvodnich 64 jistych pixelu bez halo.
        val w = 10
        val h = 10
        val conservative = BooleanArray(w * h)
        for (y in 1..8) for (x in 1..8) conservative[y * w + x] = true

        val out = conservativeHaloRollback(
            conservativeMask = conservative,
            w = w, h = h,
            rl = 0, rt = 0, rr = w, rb = h,
            regionPx = w * h,
        )

        assertEquals(64, out.count { it })
        assertEquals(conservative.toList(), out.toList())
    }

    @Test
    fun `mask explosion rollback prefers the last safe expanded mask over bare conservative fallback`() {
        val w = 10
        val h = 10
        val conservative = BooleanArray(w * h)
        conservative[5 * w + 5] = true
        val safeExpanded = conservative.copyOf()
        safeExpanded[5 * w + 6] = true

        val out = selectMaskExplosionRollback(
            conservativeMask = conservative,
            safeExpandedMask = safeExpanded,
            w = w, h = h,
            rl = 0, rt = 0, rr = w, rb = h,
            regionPx = w * h,
        )

        assertEquals(safeExpanded.toList(), out.toList())
    }

    @Test
    fun `mask explosion rollback uses gentle conservative halo when no expanded stage was safe`() {
        val w = 20
        val h = 20
        val conservative = BooleanArray(w * h)
        conservative[10 * w + 10] = true

        val out = selectMaskExplosionRollback(
            conservativeMask = conservative,
            safeExpandedMask = null,
            w = w, h = h,
            rl = 0, rt = 0, rr = w, rb = h,
            regionPx = w * h,
        )

        assertTrue(out[10 * w + 10])
        assertTrue(out[10 * w + 12])
        assertFalse(out[10 * w + 13])
    }

    @Test
    fun `mask coverage clamps the measured region and reports its occupied fraction`() {
        val w = 10
        val h = 10
        val mask = BooleanArray(w * h)
        for (y in 2 until 6) for (x in 2 until 6) mask[y * w + x] = true

        val coverage = measureMaskCoverage(mask, w, h, rl = -4, rt = 2, rr = 6, rb = 6)

        assertEquals(6 * 4, coverage.regionPx)
        assertEquals(4 * 4, coverage.maskedPx)
        assertEquals(16f / 24f, coverage.fraction, 0.0001f)
    }

    @Test
    fun `polygon gate clears rollback pixels far outside the bubble but keeps its small margin`() {
        val w = 24
        val h = 24
        val polygon = BooleanArray(w * h)
        for (y in 10 until 14) for (x in 10 until 14) polygon[y * w + x] = true
        val mask = BooleanArray(w * h) { true }

        restrictMaskToPolygonGate(mask, polygon, w, h)

        assertFalse(mask[0])
        assertTrue(mask[12 * w + 12])
        assertTrue(mask[12 * w + 6]) // dilatovaná rezerva 4 px od okraje polygonu
        assertFalse(mask[12 * w + 5])
    }

    @Test
    fun `adaptive mark window follows text height in wide low captions`() {
        // 400x40 caption by si z plošného dělitele odnesl jen 6/7px okno; 24px písmo potřebuje
        // širší lokální průměr, jinak tlusté tahy zůstanou uvnitř vlastního "uniformního" okna.
        assertEquals(16, adaptiveMarkWindow(patchWidth = 400, patchHeight = 40, textHeightPx = 24))
        assertEquals(7, adaptiveMarkWindow(patchWidth = 400, patchHeight = 40, textHeightPx = 0))
    }

    @Test
    fun `adaptive mark window is capped so it does not become a global average`() {
        assertEquals(25, adaptiveMarkWindow(patchWidth = 500, patchHeight = 100, textHeightPx = 100))
    }

    @Test
    fun `text region padding no longer clips tall CJK glyphs at twelve pixels`() {
        assertEquals(24, textRegionPadding(200))
        assertEquals(12, textRegionPadding(48))
    }

    @Test
    fun `periodic candidate wins only when it covers most of the mask`() {
        assertTrue(shouldPreferPeriodicTexture(periodicFilledCount = 7, maskedCount = 10))
        assertTrue(shouldPreferPeriodicTexture(periodicFilledCount = 70, maskedCount = 100))
        assertFalse(shouldPreferPeriodicTexture(periodicFilledCount = 69, maskedCount = 100))
        assertFalse(shouldPreferPeriodicTexture(periodicFilledCount = 0, maskedCount = 0))
    }

}
