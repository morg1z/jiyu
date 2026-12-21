package com.haise.jiyu.translate

/**
 * Detektor credits/copyright front-matter stránek comicsu (titulní list vydání,
 * kolofon, autorova biografie) - stránek, které nesou redakční obsah vydavatele,
 * ne příběh.
 *
 * ## Proč existuje
 * Audit Chainsaw Man EN ch.1 (weebcentral, v68): copyright stránka částečně
 * protekla překladem - fragmenty ratings boxu se přeložily do guláše
 * ("RATE cOm" -> "sazba com", "rages 16 and up. and is" -> "zuří 16 a více. a je")
 * a autorovo jméno se zkomolilo ("Tatsuki" -> "Totsuki"). Hlavní kolofon už
 * chrání [isOversizedTextDump] jako sfx-preserved blob, ale právě proto, že je
 * preserved, jeho text nikdy neprojde žádnou stránkovou kontrolou - a fragmenty
 * kolem něj (ratings box, imprint loga) zůstaly bez ochrany.
 *
 * ## Rozhodovací signály (klíčová slova, scan celé stránky VČETNĚ sfx bloků)
 * Kolofonní text je nejzřetelnější právě v preserved blobu, proto se skenuje
 * veškerý OCR text stránky bez rozdílu klasifikace:
 *  - hard colophon: "all rights reserved", "printed in", "copyright", "isbn",
 *    "first published", "©", ... - ve story dialogu se prakticky nevyskytují,
 *  - redakční role: "translation/", "lettering/", "editor/", "story & art" -
 *    lomítková struktura "role/JMÉNO" je specifická pro credits; jediná role
 *    sama nestačí ("editor" se v dialogu objevit může),
 *  - publisher imprint: "viz media", "shueisha", "parental advisory", ... -
 *    meta-humor riziko existuje, proto se vyžaduje shluk 2+ nebo kombinace
 *    s rolí.
 *
 * Pravidlo je záměrně konzervativní (validace napříč 50+ stranami kapitoly:
 * detekce str.1 bio a str.2 copyright, NULA false positive na story stránkách).
 * Co záměrně nechytá: titulní stránky bez klíčových slov (giant art lettering
 * řeší [isDisplayLettering] per-block) a contents stránky - překlad obsahu je
 * fakticky správný a čtenáři spíš užitečný, riziko FP u klíčového slova
 * "contents" (objeví se v běžné próze) je nepřijatelné.
 */
internal fun isCreditsLikePage(classified: List<ClassifiedBubble>): Boolean {
    if (classified.isEmpty()) return false
    val pageText = classified.joinToString(" ") { it.raw.text }.lowercase()
    if (STRONG_COLOPHON_KEYWORDS.any { it in pageText }) return true
    val weakHits = WEAK_COLOPHON_KEYWORDS.count { it in pageText }
    if (weakHits >= 2) return true
    val roleHits = CREDITS_ROLE_KEYWORDS.count { it in pageText }
    val publisherHits = PUBLISHER_KEYWORDS.count { it in pageText }
    return roleHits >= 2 || (roleHits >= 1 && publisherHits >= 1) || publisherHits >= 2 ||
        (weakHits >= 1 && (roleHits >= 1 || publisherHits >= 1))
}

/**
 * Silné fráze kolofonu - ve story dialogu se prakticky nevyskytují, jediný zásah
 * stačí. OCR šum je započítaný redundancí: skutečný kolofon jich nese vždy několik
 * ("O 2019" místo "©" auditované stránce nechybělo, protože "all rights reserved"
 * a "printed in" přežily čistě).
 */
private val STRONG_COLOPHON_KEYWORDS = listOf(
    "all rights reserved",
    "printed in",
    "reproduced or transmitted",
    "translation rights",
    "isbn",
    "©",
)

/**
 * Slabé kolofonní fráze - "copyright"/"first published" jsou běžná substantiva,
 * která se v in-story dialogu objevit můžou ("he works in copyright law") a false
 * positive by zabil překlad celé stránky - přesně to, čemu se specifikace vyhýbá
 * ("raději přeložit než ztratit obsah"). Proto potřebují opěrný bod: druhý zásah,
 * redakční roli nebo publisher imprint (skutečný kolofon ho má vždy - auditovaná
 * stránka nesla šest zásahů najednou).
 */
private val WEAK_COLOPHON_KEYWORDS = listOf(
    "copyright",
    "first published",
)

/**
 * Redakční role v lomítkové struktuře "role/JMÉNO" typické pro credits sloupec
 * ("Translation/AMANDA HALEY Touch-Up Art & Lettering/SABRINA HEEP"). Lomítko je
 * záměrné - holé slovo "editor" se ve story dialogu (redakce, noviny) objevit může,
 * "editor/" nikdy. "story & art" je jediná nelomítková forma - spojka & je sama
 * dostatečně specifická.
 */
private val CREDITS_ROLE_KEYWORDS = listOf(
    "story & art",
    "story and art",
    "translation/",
    "lettering/",
    "touch-up art",
    "design/",
    "editor/",
)

/**
 * Publisher imprint / ratings značky. Samotné nejsou důkazem credits stránky
 * (meta-humor ve story je může zmínit) - proto shluk 2+ nebo kombinace s rolí.
 */
private val PUBLISHER_KEYWORDS = listOf(
    "viz media",
    "shonen jump",
    "weekly shonen jump",
    "shueisha",
    "shogakukan",
    "kodansha",
    "yen press",
    "parental advisory",
)

/**
 * Obří display lettering - titulkové logo série na obálce/titulce ("CHAINSAWMAN"
 * vysoké 16 % stránky, "HAINSAMMAN 1" 9,2 %) je dekorativní art, ne čtený text.
 *
 * ## Evidence a práh
 * Měření na Chainsaw Man EN ch.1: story obsah max nlh 0,049 ("POCHITA!" dramatic
 * shout), titulkové artefakty 0,092-0,161. Práh 0,06 leží v čisté mezeře.
 * Asymetrie nákladů rozhoduje pro něj: false positive (obří legitimitní výkřik
 * zůstane v originále) je lehká vada - text zůstane čitelný, jen nepřeložený;
 * false negative (titulkové logo přeložené) znamená destruktivní masku přes art
 * a guláš z OCR šumu stylizovaného písma ("CHAINGANAD"). Stylizované display
 * písmo je navíc pro OCR principiálně nečitelné - vstup je šum i v nejlepším
 * případě.
 *
 * Narozdíl od stránkových pojistek jde o per-block pravidlo - zbytek stránky
 * (credits drobným písmem, chapter titulek) se zpracuje normálně.
 */
internal fun isDisplayLettering(bubble: ClassifiedBubble): Boolean {
    if (bubble.isSfx) return false
    return bubble.raw.nativeLineHeightF >= DISPLAY_LETTERING_MIN_NLH
}

/** Minimální výška jednoho řádku (zlomek výšky stránky) pro display lettering. */
private const val DISPLAY_LETTERING_MIN_NLH = 0.06f
