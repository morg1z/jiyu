package com.haise.jiyu.translate

/**
 * Normalizace VSTUPU pro strojový překlad (MT) - čistě vstupní strana, display/original
 * se netýká. Důvod: keyless MT systémy (Google Translate web tier) jsou na rozdíl od LLM
 * doslova závislé na slovníkových tvarech - letteringové řeži, které LLM přečte bez potíží,
 * pro GT znamenají nesmysl nebo verbatim passthrough:
 *
 *  1) PROTAHLÁ PÍSMENA ("PAAATHETIC", "NOOO") - komiksový důraz sazby. GT je nerozpozná
 *     jako slovo a vrátí je nepřeložené (nebo foneticky přepíše: "paaatetický"), což pak
 *     český lint zabíjí jako podezřelý token a bublina zůstane anglická. Kolaps 3+ opakování
 *     na 1 písmeno dává slovníkový tvar ("pathetic" -> "ubohý"). Běžná anglická/česká slova
 *     nemají trojnásobná písmena, takže kolaps je bezpečný (dvojité "ll"/"tt" se nesahejí).
 *
 *  2) POMLČKOVÉ DĚLENÍ SLOV ("KID-NAPPED" ze zalomení "KID-"/"NAPPED") - letteringové
 *     zalomení přežije OCR merge jako jeden token s pomlčkou. LLM to přečte, ale GT
 *     "kid-napped" přeloží nesmyslně ("podřimovaný"!), zatímco "kidnapped" správně
 *     ("unesen"). Spojíme jen se slovníkovým důkazem: spojenec JE slovníkové slovo.
 *     Skutečné spojovníky přežijí, protože jejich spojenec slovem není ("well-known" ->
 *     "wellknown" není slovo -> pomlčka zůstane). Jména typu "spider-man" se mohou spojit
 *     (frekvenční slovníky "spiderman" znají) - pro MT vstup neškodné, jméno přeloží stejně.
 *
 * Aplikuje se až na texty odcházející do MT volání - cache klíče, echo/verbatim kontroly
 * ani displayText se nemění, protože pairing je poziční a originalText zůstává původní.
 */

/**
 * 3+ opakování téhož LATINKOVÉHO písmene - letteringový důraz, ne slovo.
 * Záměrně jen [A-Za-z]: `\p{L}` by zasáhl i japonské opakování (あああ/うーん), což
 * je legitimní důraz v jiném písmu - kolaps na jeden znak by měnil význam vstupu,
 * zatímco odůvodnění normalizace (slovníkové tvary pro GT) je čistě latinkové.
 */
private val STRETCHED_LETTER = Regex("([A-Za-z])\\1{2,}", RegexOption.IGNORE_CASE)

/** Token s jedinou pomlčkou uvnitř (ne na okraji) - kandidát na zalomené slovo. */
private val HYPHENATED_TOKEN = Regex("(?<![^\\s\\p{L}])(\\p{L}{2,})-(\\p{L}{2,})(?![\\p{L}])")

/**
 * @param enWords anglický frekvenční slovník pro dehyphenační důkaz; prázdný = pomlčky
 *   se nespojují (konzervativní).
 */
internal fun normalizeMtInput(text: String, enWords: Set<String>): String {
    // CJK texty tyhle transformace netransformují smysluplně - latinkové regexy je
    // sice nezasahem zmenit nemuzou, ale pro jistotu cestu zkracujeme.
    if (text.isEmpty()) return text
    var result = STRETCHED_LETTER.replace(text) { m -> m.groupValues[1] }
    if (enWords.isNotEmpty()) {
        result = HYPHENATED_TOKEN.replace(result) { m ->
            val left = m.groupValues[1]
            val right = m.groupValues[2]
            val joined = left + right
            if (joined.lowercase() in enWords) joined else m.value
        }
    }
    return result
}
