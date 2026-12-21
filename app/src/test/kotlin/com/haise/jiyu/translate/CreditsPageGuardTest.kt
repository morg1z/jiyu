package com.haise.jiyu.translate

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Čistý JVM test detektoru credits/copyright front-matter stránek ([isCreditsLikePage])
 * a obřího display letteringu ([isDisplayLettering]) - audit Chainsaw Man EN ch.1
 * (weebcentral, v68): copyright stránka protekla překladem do guláše ("RATE cOm" ->
 * "sazba com"), titulkové logo dostalo destruktivní masku. Geometrie a texty testovacích
 * bloků replikují změřené produkční OCR záznamy (viz AGENTS.md A1.7 evidence).
 */
class CreditsPageGuardTest {

    private fun bubble(
        text: String,
        isSfx: Boolean = false,
        nlh: Float = 0.015f,
        lineCount: Int = 1,
    ) = ClassifiedBubble(
        raw = RawTextBlock(
            text = text, leftF = 0.1f, topF = 0.1f, rightF = 0.5f, bottomF = 0.2f,
            lineCount = lineCount, nativeLineHeightF = nlh,
        ),
        sizeTag = SizeTag.MEDIUM,
        bubbleType = if (isSfx) BubbleType.SFX else BubbleType.SPEECH,
        isSfx = isSfx,
        lineCount = lineCount,
    )

    // ---------- isCreditsLikePage ----------

    @Test
    fun `colophon keywords in sfx-preserved blob detect copyright page`() {
        // Replika str.2 (copyright): hlavní kolofon je sfx-preserved blob - scan ho
        // musí zahrnout, jinak nejsilnější evidence zmizí. Kolem leží fragmenty
        // ratings boxu, které v produkci protekly překladem.
        val page = listOf(
            bubble("HAINSAMMAN 1", nlh = 0.092f, lineCount = 2),
            bubble(
                "SHONEN JUMP Manga Edition Translation/AMANDA HALEY Touch-Up Art & " +
                    "Lettering/SABRINA HEEP Design/JULIAN (JR] ROBINSON Editor/ALEXIS KIRSCH " +
                    "Story & Art TATSUKI FUJIMOTO CHAINSAW MAN O 2019 Tatsuki Fujimoto " +
                    "All rights reserved. First published in Japan in 2019 by SHUEISHA Inc. " +
                    "Printed in the U.S.A.",
                isSfx = true, nlh = 0.011f, lineCount = 21,
            ),
            bubble("RATE cOm", nlh = 0.011f, lineCount = 2),
            bubble("PARENTAL ADVISORY CHAINSAW MAN is rated T+ for Older Teen", nlh = 0.008f, lineCount = 4),
        )
        assertTrue(isCreditsLikePage(page))
    }

    @Test
    fun `publisher cluster detects author bio page`() {
        // Replika str.1 (biografie): žádná colophon fráze, ale shluk dvou publisher
        // značek (Shueisha + Weekly Shonen Jump) - v produkci se přeložilo a autorovo
        // jméno se zkomolilo.
        val page = listOf(
            bubble("Tatsuki Fujimoto T love chainsaws!", nlh = 0.027f, lineCount = 2),
            bubble(
                "Tatsuki Fujimoto won Honorable Mention in the November 2013 Shueisha Crown " +
                    "Newcomers' Awards for his debut one-shot story Love Is Blind. His first " +
                    "series, Fire Punch, ran for eight volumes. Chainsaw Man began serialization " +
                    "in 2019 in Weekly Shonen Jump.",
                nlh = 0.012f, lineCount = 5,
            ),
        )
        assertTrue(isCreditsLikePage(page))
    }

    @Test
    fun `role label cluster alone detects credits page`() {
        val page = listOf(
            bubble("Translation/JANE DOE Lettering/JOHN ROE", isSfx = true),
            bubble("SOME FRAGMENT"),
        )
        assertTrue(isCreditsLikePage(page))
    }

    @Test
    fun `single role label without publisher support does not fire`() {
        // "editor/" osamoceně nestačí - redakční role se může objevit i v kontextu
        // vydavatele na obálce jediným nápisem; konzervativně radši přeložit.
        val page = listOf(
            bubble("Editor/ALEXIS KIRSCH", isSfx = true),
            bubble("WHAT HAPPENED?"),
        )
        assertFalse(isCreditsLikePage(page))
    }

    @Test
    fun `single publisher mention in story dialogue does not fire`() {
        // Meta-humor ve story: postava mluví o Shonen Jumpu - jediná značka,
        // žádná role -> stránka se překládá normálně.
        val page = listOf(
            bubble("I WANT TO BE IN SHONEN JUMP SOMEDAY!"),
            bubble("KEEP DREAMING, KID."),
            bubble("WE HAVE WORK TO DO."),
        )
        assertFalse(isCreditsLikePage(page))
    }

    @Test
    fun `normal dialogue page never fires`() {
        // Replika story str.5/10 - čistý dialog bez klíčových slov.
        val page = listOf(
            bubble("THE KIDNEY I JUST SOLD..", lineCount = 4),
            bubble("TREE-CUTTIN'..", lineCount = 2),
            bubble("SOLD ONE OF MY NUTS FOR...", lineCount = 4),
            bubble("HOW MUCH DID IT GO FOR AGAIN?", lineCount = 4),
            bubble("THAT BRINGS MY DEBT DOWN TOOOO..", lineCount = 5),
        )
        assertFalse(isCreditsLikePage(page))
    }

    @Test
    fun `bare copyright word in story dialogue does not fire`() {
        // "copyright" je běžné substantivum - samo o sobě nesmí zabít překlad stránky
        // ("raději přeložit než ztratit obsah"). Skutečný kolofon vždycky nese opěrný
        // bod (druhou frázi, roli nebo imprint).
        val page = listOf(
            bubble("HE WORKS IN COPYRIGHT LAW, YOU KNOW."),
            bubble("INTERESTING. AND WHAT DOES THAT ENTAIL?"),
        )
        assertFalse(isCreditsLikePage(page))
    }

    @Test
    fun `copyright word with role support fires`() {
        // Slabá fráze + redakční role = reálný kolofon, ne dialog.
        val page = listOf(
            bubble("CHAINSAW MAN copyright TATSUKI FUJIMOTO", isSfx = true),
            bubble("Translation/AMANDA HALEY", isSfx = true),
        )
        assertTrue(isCreditsLikePage(page))
    }

    @Test
    fun `two weak colophon hits fire`() {
        // „copyright" + „first published" bez silné fráze - kombinace je dostatečný důkaz.
        val page = listOf(
            bubble("copyright 2019 Tatsuki Fujimoto First published in Japan", isSfx = true),
        )
        assertTrue(isCreditsLikePage(page))
    }

    @Test
    fun `single strong colophon phrase alone fires`() {
        // „all rights reserved" se ve story dialogu prakticky nevyskytuje.
        val page = listOf(
            bubble("All rights reserved. No portion of this book may be reproduced.", isSfx = true),
            bubble("WHAT HAPPENED?"),
        )
        assertTrue(isCreditsLikePage(page))
    }

    // ---------- isDisplayLettering ----------

    @Test
    fun `giant cover logo is display lettering`() {
        // Replika str.0 obálky: "CHAINSAWMAN" nlh 0,161.
        assertTrue(isDisplayLettering(bubble("CHAINSAWMAN", nlh = 0.161f)))
    }

    @Test
    fun `giant title page logo is display lettering`() {
        // Replika str.2: "HAINSAMMAN 1" nlh 0,092 (OCR šum stylizovaného loga).
        assertTrue(isDisplayLettering(bubble("HAINSAMMAN 1", nlh = 0.092f, lineCount = 2)))
    }

    @Test
    fun `dramatic story shout below threshold is never display lettering`() {
        // Replika story str.39: "POCHITA! (" nlh 0,049 - největší dramatický křik
        // v auditované kapitole, MUSÍ zůstat přeložitelný.
        assertFalse(isDisplayLettering(bubble("POCHITA! (", nlh = 0.049f)))
    }

    @Test
    fun `ordinary dialogue line is never display lettering`() {
        assertFalse(isDisplayLettering(bubble("WHAT HAPPENED?", nlh = 0.015f, lineCount = 3)))
    }

    @Test
    fun `sfx blocks are never display lettering`() {
        // Sfx se řeší sfx politikou - per-block pravidlo se jich netýká ani u obřího písma.
        assertFalse(isDisplayLettering(bubble("CHAINSAWMAN", isSfx = true, nlh = 0.16f)))
    }

    @Test
    fun `zero native line height never fires`() {
        // Staré cache záznamy / ručně sestavené bloky bez nativní výšky - žádná evidence,
        // žádná akce.
        assertFalse(isDisplayLettering(bubble("BIG TEXT?", nlh = 0f)))
    }
}
