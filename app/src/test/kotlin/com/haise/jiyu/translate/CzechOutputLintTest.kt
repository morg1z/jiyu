package com.haise.jiyu.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Čistý JVM test výstupního lintu češtiny ([suspiciousCzechTokens] /
 * [isSuspiciousCzechOutput]) - audit Vagabondu: "ZATÍŽETE", "NEMYSL.", germanismus
 * "UPS!" se ukázaly čtenáři jako překlad. Testovací slovník je malý a úmyslný -
 * produkční asset `cs_common_words.txt` se do JVM testu nenatáhne.
 */
class CzechOutputLintTest {

    private val dict = setOf(
        "jsem", "aspoň", "ještě", "naživu", "vidím", "malý", "bastarde", "pojďme",
        "svazek", "kapitola", "zabiju", "museli", "nemyslel", "starče", "kluku",
        "dej", "toho", "hlasitost", "lovci", "uprchlíků", "kde", "jsme", "zastavit",
    )

    // ── suspiciousCzechTokens ──

    @Test
    fun `a truncated word is flagged`() {
        // "TO JSEM NEMYSL." - model usekl větu "to jsem nemyslel" uprostřed slova.
        assertEquals(
            listOf("nemysl"),
            suspiciousCzechTokens("TO JSEM NEMYSL.", "THAT'S NOT WHAT I MEANT.", dict),
        )
    }

    @Test
    fun `a gibberish word is flagged`() {
        assertEquals(
            listOf("zatížete"),
            suspiciousCzechTokens("ZATÍŽETE.", "CRUSH THEM.", dict),
        )
    }

    @Test
    fun `a correct czech sentence flags nothing`() {
        assertTrue(
            suspiciousCzechTokens("ASPOŇ JSME JEŠTĚ NAŽIVU.", "AT LEAST WE'RE STILL ALIVE.", dict).isEmpty(),
        )
    }

    @Test
    fun `a name echoed from the original is never flagged`() {
        // "takezō" není v CS slovníku, ale normalizovaně sedí na "TAKEZO" v originálu.
        assertTrue(suspiciousCzechTokens("TAKEZŌ!", "TAKEZO!", dict).isEmpty())
    }

    @Test
    fun `a declined name similar to the original is not flagged`() {
        // Skloňované jméno ("Froda") je 1 editační krok od "Frodo" - není to zkomolenina.
        assertTrue(suspiciousCzechTokens("VIDÍM FRODA.", "I SEE FRODO.", dict).isEmpty())
    }

    @Test
    fun `words shorter than four letters are never checked`() {
        // "ty"/"mě" - krátké tokeny se přeskakují; "malý"/"bastarde" jsou ve slovníku.
        assertTrue(suspiciousCzechTokens("TY MALÝ BASTARDE!", "YOU LITTLE BASTARD!", dict).isEmpty())
    }

    @Test
    fun `an empty dictionary never flags anything`() {
        assertTrue(suspiciousCzechTokens("ZATÍŽETE.", "CRUSH.", emptySet()).isEmpty())
        assertFalse(isSuspiciousCzechOutput("ZATÍŽETE.", "CRUSH.", emptySet()))
    }

    // ── isSuspiciousCzechOutput ──

    @Test
    fun `a fully gibberish bubble is suspicious`() {
        assertTrue(isSuspiciousCzechOutput("ZATÍŽETE.", "CRUSH THEM.", dict))
    }

    @Test
    fun `half wrong short bubble is suspicious`() {
        // "jsem" ok + "nemysl" flagged = 50 % - radši originál než useknutá věta.
        assertTrue(isSuspiciousCzechOutput("TO JSEM NEMYSL.", "THAT'S NOT WHAT I MEANT.", dict))
    }

    @Test
    fun `one unknown token in a long correct sentence is not suspicious`() {
        // 1 flag z 5 kontrolovaných (20 %) - jeden neologismus/skloňovaný tvar
        // nesmí shodit jinak správný překlad.
        assertFalse(
            isSuspiciousCzechOutput(
                "LOVCI UPRCHLÍKŮ MUSELI ZASTAVIT XYZZYRA.",
                "THE RUNAWAY HUNTERS HAD TO STOP XYZZYRA.",
                dict,
            ),
        )
    }

    @Test
    fun `punctuation-only text is never suspicious`() {
        assertFalse(isSuspiciousCzechOutput("...", "...", dict))
        assertFalse(isSuspiciousCzechOutput("?!", "?!", dict))
    }

    // ── Lint v2 (audit Vagabondu ch1+ch2) ──

    @Test
    fun `one suspicious token is enough inside a short block`() {
        // "MYŠLEL" ve slovníku není (správně "myslel") - u krátkého bloku stačí
        // jediné podezřelé slovo; třtinový práh pustil "K ZBRAĎ"/"DVAJKRÁT".
        assertTrue(isSuspiciousCzechOutput("JSEM MYŠLEL STARČE.", "I THOUGHT SO, OLD MAN.", dict))
    }

    @Test
    fun `an english word leaked into czech is always flagged`() {
        // "SURVIVOR" je anglické slovo i zdrojový token - jmenový filtr by ho pustil
        // (shoda se zdrojem), EN slovník ho chytí dřív. Verbatim únik z auditu.
        assertTrue(
            isSuspiciousCzechOutput(
                "JSEM SURVIVOR.", "I'M A SURVIVOR.", dict,
                englishWords = setOf("survivor", "want", "break"),
            ),
        )
    }

    @Test
    fun `a longer sentence still needs the third-of-tokens rule`() {
        // 8 kontrolovaných slov, 1 skutečně podezřelé ("KVARGH" není ve slovníku ani
        // blízko žádnému zdrojovému tokenu) -> pod třetinou -> neflaguje se.
        assertFalse(
            isSuspiciousCzechOutput(
                "LOVCI UPRCHLÍKŮ MUSELI VIDÍM ZASTAVIT JEŠTĚ KDE KVARGH.",
                "THE RUNAWAY HUNTERS HAD TO SEE WHERE KVARGH STOPPED.",
                dict,
            ),
        )
    }

    // ── CJK vlastní jména (audit yaoshenji ch.2 str.9) ──
    // Jmenový escape edit-distance ≤2 je pro CJK originály strukturálně mrtvý:
    // zdrojové tokeny jsou CJK znaky a česká transliterace (Tianze) se jim nikdy
    // nepřiblíží. Přitom transliterace je pro čínská geografická jména JEDINÝ
    // správný překlad - bez úniku lint zabíjí korektní překlady bublin, které
    // jsou z velké části výčtem vlastních jmen.

    @Test
    fun `production b2 - czech with transliterated cjk place names is NOT suspicious`() {
        // Přesný produkční pár yaoshenji ch.2 str.9 b2: korektní čeština, jen dvě
        // transliterovaná jména. Produkce: untranslated=true (lint, tianze+tianbei
        // = 2/6 = přesně třtinový práh). Slovník tu simuluje ty české tokeny.
        val csDict = dict + setOf("jaké", "hory", "sněhové", "pole")
        assertFalse(
            isSuspiciousCzechOutput(
                "Jaké hory Tianze, sněhové pole Tianbei?",
                "什么天泽山脉， 天北雪原？",
                csDict,
            ),
        )
    }

    @Test
    fun `production b1 - half-english output stays suspicious despite capitalization`() {
        // Přesný produkční pár str.9 b1: model se u jmen přepnul do ANGLIČTINY
        // ("Blood Moon Swamp") - to je zkomolenina, která má umřít dál. Anglická
        // slova chytá EN filtr PŘED jakýmkoliv únikem, i když jsou title-case.
        val csDict = dict + setOf("už", "jste", "byli", "v", "a")
        assertTrue(
            isSuspiciousCzechOutput(
                "Už jste byli v Blood Moon Swamp, Holy Spirit Bay, Tianze Mountains a Tianbei Snow Plains?",
                "去过血月 沼泽、圣灵海湾， 去过天泽山脉、天 北雪原吗？",
                csDict,
                englishWords = setOf("blood", "moon", "swamp", "holy", "spirit", "bay", "mountains", "snow", "plains"),
            ),
        )
    }

    @Test
    fun `all-caps gibberish stays flagged even with cjk original`() {
        // ZATÍŽETE je all-caps - nesplňuje title-case únik (první velké, zbytek malé)
        // ani u CJK originálu. Transliterační únik nesmí odpustit zkomoleniny.
        assertTrue(
            isSuspiciousCzechOutput(
                "ZATÍŽETE.",
                "粉碎他们。",
                dict,
            ),
        )
    }

    @Test
    fun `lowercase non-dictionary token stays flagged even with cjk original`() {
        // Zkomolenina malými písmeny uprostřed věty - není title-case, únik neplatí.
        val csDict = dict + setOf("to", "jsem")
        assertTrue(
            isSuspiciousCzechOutput(
                "To jsem nemysl.",
                "我不是那个意思。",
                csDict,
            ),
        )
    }

    @Test
    fun `title-case escape does not apply to latin originals`() {
        // U latinkového originálu funguje jmenový escape přes edit-distance -
        // capitalized únik je tam zbytečný a nesmí měnit chování: neznámé title-case
        // slovo, které se nepodobá žádnému zdrojovému tokenu, zůstává flagované.
        assertEquals(
            listOf("kvarghen"),
            suspiciousCzechTokens("To je Kvarghen.", "IT IS BROKEN.", dict + setOf("to", "je")),
        )
    }

    @Test
    fun `three-letter title-case cjk name escapes - Nie Li case`() {
        // Protagonista yaoshenji je 聂离 = Nie Li - třípísmenná transliterovaná jména
        // jsou v CJK manhuze běžná, únik platí od lintovací hranice 3 písmen.
        val csDict = dict + setOf("je", "to")
        assertTrue(
            suspiciousCzechTokens("To je Nie.", "这是聂离。", csDict).isEmpty(),
        )
    }

    @Test
    fun `established rpg loanwords are exempted while real english leaks remain caught`() {
        val csDict = dict + setOf("jsem", "lovec")
        val enDict = setOf("rank", "survivor", "enemy")
        assertTrue(
            suspiciousCzechTokens("JSEM LOVEC E-RANK.", "I'M AN E-RANK HUNTER.", csDict, englishWords = enDict).isEmpty(),
        )
        assertEquals(
            listOf("survivor"),
            suspiciousCzechTokens("JSEM SURVIVOR.", "I'M A SURVIVOR.", csDict, englishWords = enDict),
        )
    }
}
