package com.haise.jiyu.translate

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Čistý JVM test myriad expanze [expandCjkMyriadNumerals] - validace v68 (U3):
 * GT myriad jednotky systematicky přepočítává špatně nebo halucinuje („3804万円" ->
 * „NAJETO 99.800 KM", „120万" -> „11,2 MILIONU"). Expanze je bezeztrátový přepis
 * téhož čísla do arabských číslic, který MT přenese věrně.
 */
class CjkNumeralExpansionTest {

    @Test
    fun `simple myriad amounts expand exactly`() {
        assertEquals("38040000円", expandCjkMyriadNumerals("3804万円"))
        assertEquals("1200000", expandCjkMyriadNumerals("120万"))
        assertEquals("300000", expandCjkMyriadNumerals("30万"))
    }

    @Test
    fun `myriad in sentence context expands`() {
        assertEquals("右目が300000", expandCjkMyriadNumerals("右目が30万"))
        assertEquals("借金は38040000円だ", expandCjkMyriadNumerals("借金は3804万円だ"))
    }

    @Test
    fun `oku unit expands`() {
        assertEquals("500000000円", expandCjkMyriadNumerals("5億円"))
        assertEquals("100000000", expandCjkMyriadNumerals("1亿"))
    }

    @Test
    fun `sen and hyaku units expand`() {
        assertEquals("3000円", expandCjkMyriadNumerals("3千円"))
        assertEquals("500円", expandCjkMyriadNumerals("5百円"))
    }

    @Test
    fun `decimal myriad expands exactly`() {
        assertEquals("15000", expandCjkMyriadNumerals("1.5万"))
        assertEquals("125000", expandCjkMyriadNumerals("12.5万"))
    }

    @Test
    fun `chained myriad terms sum by position`() {
        // 3万5千 = 3*10000 + 5*1000 - slepení („300005000") by byla dvojitá chyba.
        assertEquals("35000", expandCjkMyriadNumerals("3万5千"))
        // 1億2000万 = 100000000 + 20000000
        assertEquals("120000000", expandCjkMyriadNumerals("1億2000万"))
    }

    @Test
    fun `word usages without digit anchor are untouched`() {
        // 万能 = „všemocný", 千葉 = Čiba - slovní kontext bez arabské číslice těsně před.
        assertEquals("万能", expandCjkMyriadNumerals("万能"))
        assertEquals("千葉県", expandCjkMyriadNumerals("千葉県"))
        assertEquals("数千", expandCjkMyriadNumerals("数千"))
    }

    @Test
    fun `plain digits without units are untouched`() {
        assertEquals("3804円", expandCjkMyriadNumerals("3804円"))
        assertEquals("2024年", expandCjkMyriadNumerals("2024年"))
    }

    @Test
    fun `latin text is untouched`() {
        assertEquals("1,200,000 YEN.", expandCjkMyriadNumerals("1,200,000 YEN."))
        assertEquals("", expandCjkMyriadNumerals(""))
    }

    @Test
    fun `bare trailing digit shorthand stays unexpanded`() {
        // „12万5" = hovorové 12万5千 (125 000) - naivní expanze by slepila „1200005",
        // což je horší než nechat baseline. Dokud nedokážeme dovozovat vynechanou
        // jednotku, shorthand prochází nezměněný.
        assertEquals("12万5", expandCjkMyriadNumerals("12万5"))
        // ...ale plná forma s jednotkou se expanduje správně.
        assertEquals("125000", expandCjkMyriadNumerals("12万5千"))
    }

    @Test
    fun `unit separated by space does not chain`() {
        // Mezera myriad řetězec přerušuje - každý člen se expanduje samostatně.
        assertEquals("30000 5000", expandCjkMyriadNumerals("3万 5千"))
    }
}
