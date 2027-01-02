package com.haise.jiyu.translate

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Jednolitost pozadí rozhoduje, jestli se originál zakryje plnou výplní jednou barvou, nebo
 * jen záplatou, která nechá kresbu prosvítat (viz [isBackgroundUniform]).
 *
 * Špatný verdikt stojí v každém směru něco jiného, a NENÍ to symetrické:
 *  - "kresba" u obyčejné bubliny => záplata, ta nedočistí všechno => drobný zbytek originálu,
 *  - "jednolité pozadí" u kresby => plná výplň => PLACKA přes obrázek.
 *
 * To druhé je nesrovnatelně horší a uživatel to tak i nahlásil. Testy tady proto hlídají
 * hlavně směr "kresba se nesmí splést s pozadím".
 */
class BackgroundUniformityTest {

    private fun gray(v: Int) = intArrayOf(v, v, v)
    private fun rgb(r: Int, g: Int, b: Int) = intArrayOf(r, g, b)

    /** Prstenec kolem textu v bílé bublině - 80 vzorků, jako je jich ve skutečnosti. */
    private fun whiteRing(count: Int = 80) = List(count) { gray(255) }

    @Test
    fun `a clean white bubble is uniform`() {
        assertTrue(isBackgroundUniform(whiteRing()))
    }

    @Test
    fun `a gentle shade inside a bubble stays uniform`() {
        // Bubliny bývají lehce stínované - to je pořád jedna výplň, ne kresba.
        val shaded = (0 until 80).map { i -> gray(230 + i / 4) }
        assertTrue(isBackgroundUniform(shaded))
    }

    @Test
    fun `real artwork is still recognised as non-uniform`() {
        val artwork = List(40) { rgb(90, 120, 190) } + List(40) { rgb(70, 110, 80) }
        assertFalse("modré nebe a zelená pláň není jedno pozadí", isBackgroundUniform(artwork))
    }

    @Test
    fun `mostly even artwork with a dark minority is not uniform`() {
        // REGRESE, kterou uživatel nahlásil na vodovkové bitevní scéně z Vagabonda: popisek
        // "BITVA U SEKIGAHARY" dostal plnou výplň a přes kresbu se rozlila modrá placka.
        //
        // Takhle ta scéna vypadá čísly: většina prstence je jedna dost vyrovnaná modř a mimo
        // toleranci je jen MENŠINA vzorků - kmen stromu a tmavý terén pod popiskem. Dokud
        // podmínka brala 85. percentil, menšina se do rozpočtu vešla a scéna prošla jako
        // "jednolité pozadí".
        val evenBlue = (0 until 68).map { i -> rgb(96 + i / 8, 118 + i / 8, 172 + i / 8) }
        val darkTerrain = List(12) { rgb(28, 34, 62) }
        assertFalse("kresba s tmavým detailem není bublina", isBackgroundUniform(evenBlue + darkTerrain))
    }

    @Test
    fun `a background that is mostly noise is not uniform`() {
        val noisy = whiteRing(30) + List(50) { gray(20) }
        assertFalse(isBackgroundUniform(noisy))
    }

    @Test
    fun `a single sample far outside the tolerance is enough to reject`() {
        // ZÁMĚRNÁ přísnost, ne přehlédnutí. Odlehlý vzorek vzniká dvěma způsoby, které od sebe
        // nejdou ze vzorků odlišit: (a) prstenec sáhl na tah písmene, (b) v kresbě je tmavý
        // detail. Kdo odfiltruje (a), odfiltruje i (b) - a tím se vrací placka přes obrázek.
        //
        // Cena je známá: v bublině může pod překladem zůstat drobný zbytek originálu. Řešit se
        // to musí tím, KDE se prstenec vzorkuje, ne tolerancí. Viz [isBackgroundUniform].
        assertFalse(isBackgroundUniform(whiteRing(79) + listOf(gray(0))))
    }

    @Test
    fun `noise within the tolerance never rejects`() {
        // Protipól přísnosti: papírové zrno a JPEG artefakty se do tolerance vejít MUSÍ,
        // jinak by záplatu dostala každá bublina na skenované stránce.
        val grainy = (0 until 80).map { i -> gray(216 + (i * 7) % 40) }
        assertTrue(isBackgroundUniform(grainy))
    }

    @Test
    fun `too few samples are treated as uniform`() {
        // Z jednoho vzorku se nedá nic rozhodnout - výplň je bezpečnější výchozí stav než
        // záplata počítaná z ničeho.
        assertTrue(isBackgroundUniform(listOf(gray(255))))
    }
    @Test
    fun `a smooth vertical gradient is rejected even when every sample stays within the color tolerance`() {
        // Auditovany Solo Leveling panel: prechod je tak hladky, ze horni i dolni strana lezi
        // v ±30 kolem celkoveho prumeru - puvodni jednovrstva kontrola ho prohlasila za papir
        // a plna vypln udelala pres kresbu ostravy sedy pruh.
        val top = List(8) { gray(150) }
        val bottom = List(8) { gray(210) }
        val uniformSides = List(8) { gray(180) }

        assertFalse(
            isBackgroundUniformDirectional(
                topSamples = top,
                bottomSamples = bottom,
                leftSamples = uniformSides,
                rightSamples = uniformSides,
            ),
        )
    }

    @Test
    fun `a smooth horizontal gradient is rejected independently of the vertical split`() {
        // left/right jsou prekryvne pohledy na tytez vzorky; top/bottom zde zustavaji jednolite,
        // takze verdikt muze zmenit jedine horizontalni cast kontroly.
        val vertical = List(8) { gray(180) }
        assertFalse(
            isBackgroundUniformDirectional(
                topSamples = vertical,
                bottomSamples = vertical,
                leftSamples = List(4) { gray(150) },
                rightSamples = List(4) { gray(210) },
            ),
        )
    }

    @Test
    fun `a gradient at the exact luminance threshold is still accepted`() {
        // Kontrola je zamerně ostře větší-než (> threshold): hranice 22 je kompromis proti
        // JPEG šumu na papíře; dokumentujeme, že přesně 22 ještě neznamená kresbu.
        val vertical = List(8) { gray(171) }
        assertTrue(
            isBackgroundUniformDirectional(
                topSamples = vertical,
                bottomSamples = vertical,
                leftSamples = List(4) { gray(160) },
                rightSamples = List(4) { gray(182) },
            ),
        )
    }

    @Test
    fun `a gradient just above the luminance threshold is rejected`() {
        val vertical = List(8) { gray(171) }
        assertFalse(
            isBackgroundUniformDirectional(
                topSamples = vertical,
                bottomSamples = vertical,
                leftSamples = List(4) { gray(160) },
                rightSamples = List(4) { gray(183) },
            ),
        )
    }

    @Test
    fun `the tightened uniformity tolerance is inclusive at thirty levels`() {
        // Průměr je 230; oba krajní vzorky jsou přesně ±30, takže šum papíru ještě projde.
        val alternating = (0 until 80).map { if (it % 2 == 0) gray(200) else gray(260) }
        assertTrue(isBackgroundUniform(alternating))
    }

    @Test
    fun `thirty-one levels outside the mean rejects shaded or noisy artwork`() {
        // 199/261 mají průměr 230 a oba konce jsou ±31 - to už není papírové zrno, ale
        // reálné stínování/kresba, která má jít do inpaintingu místo jednolité placky.
        val alternating = (0 until 80).map { if (it % 2 == 0) gray(199) else gray(261) }
        assertFalse(isBackgroundUniform(alternating))
    }

}
