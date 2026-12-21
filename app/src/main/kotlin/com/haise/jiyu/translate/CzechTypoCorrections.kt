package com.haise.jiyu.translate

/**
 * Korekční slovník recurring typo-patternů strojového překladu - poslední vrstva
 * postprocessingu českého výstupu.
 *
 * ## Proč existuje
 * GT (a občas i LLM lanes) produkčně halucinuje stabilní nečeské tvary, které se
 * opakují napříč stranami i zdroji (validace v68, comics):
 *
 *   „MUSÍŠ TO DŘÍŽET" / „DŘÍŘEN" (str.50, 55-56)  → držet/držen
 *   „LOWEC/LOWCŮ" (str.26-27)                     → lovec/lovců
 *
 * Slovníkový lint [suspiciousCzechTokens] je proti nim strukturálně slepý: tvary
 * ve slovníku nejsou, takže je flaguje - ale v běžné větě se zkomolenina zředí mezi
 * správnými slovy pod třtinový práh („MUSÍŠ TO DŘÍŽET PEVNĚ" = 1/4 podezřelý) a
 * překlad projde. U krátkých vět, kde práh překročí, zase repair retry nic neřeší,
 * protože GT je deterministický a halucinaci vyrobí znovu - jen se spálí kvóta.
 * Jedinná spolehlivá oprava je přímá korekce známých tvarů.
 *
 * ## Bezpečnostní invarianty
 * - Koreguje se jen tvar, který NENÍ platné české slovo, na tvar který je. Žádná
 *   legitimní česká věta se korekcí nemůže změnit - zásah existuje jen v rozbitém
 *   výstupu. Proto je korekce bezpečná i bez kontextu (na rozdíl od homonym).
 * - „lowec→lovec" je záměrně NEkontextuální: repair plán navrhoval podmínit HUNTER
 *   v originále, ale hunter-manhwa je právě CJK obsah (猎人/ハンター), kde by
 *   podmínka nikdy nevstřelila a fix by ztratil smysl. „lowec" není české slovo
 *   ani běžná transliterace jména - riziko kolize s vlastním jménem je dokumentovaně
 *   přijaté (v okrajovém případě postavky jménem „Lowec" se jméno přepíše na „Lovec",
 *   což je čtenářsky pořád srozumitelnější než nečeský tvar).
 * - Casing se zrcadlí: DŘÍŽET→DRŽET, Dřížet→Držet, dřížet→držet.
 *
 * ## Kam se NEsahejí
 * ASCII-folded tvary bez diakritiky („PRACE" za „práce") patří do detekce
 * celovětní ztráty diakritiky (separátní mechanismus) - nejde o slovníkovou
 * halucinaci konkrétního tvaru, ale o systematický strip celého výstupu.
 */
internal object CzechTypoCorrections {

    /**
     * Přesné lowercase tvary → lowercase náhrada. Rodiny jsou vypsané explicitně
     * (GT halucinuje nestabilní kmeny - produkčně dříž-/dříř-), což je bezpečné,
     * protože žádný z tvarů není platné české slovo: kdykoli se objeví, jde
     * s jistotou o tutéž halucinaci.
     */
    private val EXACT: Map<String, String> = mapOf(
        // držet family - dříž kmen (validace: „DŘÍŽET" str.50)
        "dřížet" to "držet",
        "dřížím" to "držím",
        "dřížíš" to "držíš",
        "dříží" to "drží",
        "dřížíme" to "držíme",
        "dřížíte" to "držíte",
        "dřížte" to "držte",
        "dřížení" to "držení",
        "dříže" to "drže",
        // participia - produkčně nestabilní kmen dříž/dříř (validace: „DŘÍŘEN" str.55-56)
        "dřížen" to "držen",
        "dřížena" to "držena",
        "dříženo" to "drženo",
        "dřířen" to "držen",
        "dřířena" to "držena",
        "dřířeno" to "drženo",
        // lovec family (validace: „LOWEC/LOWCŮ" str.26-27)
        "lowec" to "lovec",
        "lowce" to "lovce",
        "lowců" to "lovců",
        "lowci" to "lovci",
        "lowcem" to "lovcem",
        "lowcích" to "lovcích",
        "lowcům" to "lovcům",
    )

    // Delší klíče první - ačkoli se tokeny nepřekrývají (word-boundary matching),
    // deterministické pořadí je levná hygiena.
    private val TOKEN_REGEX = Regex(
        EXACT.keys.sortedByDescending { it.length }.joinToString("|") {
            "(?<!\\p{L})${Regex.escape(it)}(?!\\p{L})"
        },
        setOf(RegexOption.IGNORE_CASE),
    )

    /**
     * Aplikuje korekční slovník na český výstup. Čistá funkce - pro text bez
     * halucinovaných tvarů identity.
     */
    fun correct(text: String): String {
        if (text.isEmpty()) return text
        return TOKEN_REGEX.replace(text) { m ->
            val replacement = EXACT.getValue(m.value.lowercase())
            mirrorCase(m.value, replacement)
        }
    }

    /** Zrcadlení casingu zdrojového tokenu do náhrady: ALL-CAPS, Title-case, lowercase. */
    private fun mirrorCase(original: String, replacement: String): String {
        val letters = original.filter { it.isLetter() }
        return when {
            letters.isNotEmpty() && letters.all { it.isUpperCase() } -> replacement.uppercase()
            original.firstOrNull()?.isUpperCase() == true &&
                original.drop(1).all { !it.isLetter() || it.isLowerCase() } ->
                replacement.replaceFirstChar { it.uppercase() }
            else -> replacement
        }
    }
}
