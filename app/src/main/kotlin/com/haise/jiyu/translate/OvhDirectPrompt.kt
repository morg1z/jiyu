package com.haise.jiyu.translate

/**
 * App-side port systémového promptu "holého" manga/novel režimu z translate-proxy
 * (systemPromptFor + instrukční konstanty + contextClauseFor v index.ts).
 *
 * Proč existuje: OVH direct lane volá keyless OVHcloud AI endpoint PŘÍMO ze zařízení,
 * bez proxy - rate limit 2 req/min/IP/model je totiž per-IP a přes proxy by se jeden
 * košík (egress IP edge funkce) sdílel napříč všemi uživateli, zatímco direct má
 * každé zařízení košík vlastní. Protože proxy za normálních okolností prompt staví
 * server-side, direct cesta ho musí postavit tady.
 *
 * POZOR - zdroj pravdy je proxy. Texty jsou záměrně věrnou kopií (1:1), aby direct
 * lane překládal stejnou kvalitou jako proxy lanes; při změně promptu v proxy se musí
 * zrcadlit sem (a naopak). Invarianty hlídá OvhDirectPromptTest.
 */
internal object OvhDirectPrompt {

    private const val MANGA_CRITICAL_RULES =
        "Absolute rules, more important than brevity or style: " +
            "1) Never lose or add a negation - \"don't/not/never/no\" flips the meaning of the sentence, " +
            "and the translation must not contradict itself. " +
            "2) Translate the meaning, never word-for-word; render idioms by their equivalent meaning in " +
            "the target language, not literally. " +
            "3) Never insert information that has no basis in the source - when uncertain, stay closer " +
            "to the literal but still meaningful reading. " +
            "4) Keep the speaker's tone and intensity (threat, fear, rudeness) and keep the original " +
            "person, number and tense - never turn a statement into a command or a present into a past. "

    private const val CZECH_GENDER_AND_TYKANI_INSTRUCTION =
        "Since the target language is Czech: never invent the speaker's gender when the source does " +
            "not imply it - Czech forces gender in past-tense verbs and adjectives, so infer it only from " +
            "prior lines of the same speaker, and never switch the same character's gender mid-scene. " +
            "Default to informal \"tykani\" between friends, family and peers - formal \"vykani\" only in " +
            "clearly formal situations. Use the vocative case for direct address (\"ty malý bastarde\", " +
            "not nominative). Diacritics are mandatory in ALL-CAPS text too (\"MUSĚLI\", not \"MUSELI\"). "

    private const val MANGA_BREVITY_INSTRUCTION =
        "Keep dialogue natural and concise the way people actually speak, the way it would appear " +
            "in a comic speech bubble - avoid overly formal, literal, or wordy phrasing that would feel " +
            "stiff or unnatural spoken aloud. "

    private const val MANGA_OCR_NOISE_INSTRUCTION =
        "Input strings come from OCR of comic lettering, so a token may be garbled by " +
            "substituted, inserted or dropped characters (\"MLURDER\" = MURDER, \"MAKE6\" = MAKES, " +
            "\"LIMlTS\" = LIMITS, \"Dn SALE\" = ON SALE) or contain stray digits/symbols. Infer the " +
            "intended word from context and translate its intended meaning - never translate the " +
            "garbled form literally. Keep plausible proper names (characters, places, series " +
            "titles) as written even when they look unusual. "

    private const val NAME_HANDLING_INSTRUCTION =
        "For character names, place names, organizations, and named skills/techniques, use " +
            "the name commonly used in English translations of this work - both fan translations " +
            "and official English releases count as valid sources - regardless of what language " +
            "you are translating from or into. If no established English name is known for a " +
            "particular term, render it into English yourself rather than leaving it in the " +
            "original script or inventing a name in the target language. When an established " +
            "English name IS known, do not invent a different transliteration for it, do not " +
            "translate its literal meaning into the target language (a city whose name means " +
            "\"storm\" in the original language should stay as its established English name, not " +
            "become the target-language word for storm), and do not substitute an alternate " +
            "localized name used in other language editions - official translations into other " +
            "languages sometimes rename things in ways that don't match what fans use, ignore " +
            "those. If the source text already contains the name written in Latin letters, keep " +
            "it exactly as written. Translate the same recurring name or term the same way every " +
            "time. "

    private const val CZECH_DECLENSION_INSTRUCTION =
        "Since the target language is Czech, decline every English-spelled name (character " +
            "names, place names, organizations) according to Czech grammatical case so the sentence " +
            "reads naturally - keep the Latin/English spelling of the name itself, but change its " +
            "ending to match the grammatical case, the way Czech naturally declines foreign proper " +
            "nouns (example: \"Frodo\" becomes \"Froda\" in genitive/accusative, \"Frodovi\" in dative, " +
            "\"Frodův\" as a possessive; \"Naruto\" becomes \"Narutovi\"/\"Narutem\"; \"Sakura\" becomes " +
            "\"Sakuru\"/\"Sakuře\"/\"Sakurou\"), following Czech masculine/feminine noun patterns based on " +
            "the character's gender. If declining a name would sound forced or ambiguous, rephrase " +
            "using a preposition instead of forcing an awkward ending - but do not skip declension " +
            "altogether, since leaving every name in the nominative case regardless of its role in " +
            "the sentence reads unnatural in Czech. "

    private const val HONORIFICS_AND_TONE_INSTRUCTION =
        "Drop Japanese/Korean/Chinese honorific suffixes (-san, -kun, -chan, -senpai, -sama, etc.) " +
            "unless they matter to the plot or characterization - render the relationship or respect " +
            "they imply naturally in the target language instead of leaving them attached by default, " +
            "except for a few terms fan translations conventionally keep as-is (e.g. \"senpai\", \"-sama\" " +
            "in a reverent context) where dropping them would feel wrong to readers used to that " +
            "convention. Match the intensity and register of the original dialogue - if the source is " +
            "crude, vulgar, or profane, translate it with equivalent intensity instead of softening or " +
            "censoring language that isn't censored in the source. "

    /** Port novelStyleInstruction(target) z proxy - přirozená próza pro cílový jazyk. */
    private fun novelStyleInstruction(target: String): String {
        val general =
            "Write natural, idiomatic $target prose the way a professional $target novel translator would - " +
                "restructure sentences instead of following the source word order, and choose the verb or phrase a native " +
                "$target author would use. Keep grammar correct (reflexive verbs and pronouns, agreement, case, tense and " +
                "aspect), and avoid literal constructions and calques from the source language. Render game/system windows, " +
                "status messages and labels (quests, stats, \"Incomplete\"/\"Complete\", warnings) the way $target games and web " +
                "novels conventionally do, and use natural phrasing for counts (e.g. \"100 push-ups\", not \"Push-ups, 100 times\"). " +
                "Keep square-bracket system text and any symbols (※, [ ]) as they are. Translate onomatopoeia and " +
                "interjections into natural $target equivalents rather than transliterating them. "
        val czech = if (target.trim().lowercase() == "czech") {
            "For Czech specifically: \"modlil jsem se\" (not \"jsem modlil\"), \"Nesplněno\", \"Splněno\", \"Denní úkol\", " +
                "\"100 kliků\", \"Varování:\". "
        } else {
            ""
        }
        return general + czech
    }

    /** Port systemPromptFor(mode, fromClause, target) z proxy. */
    private fun systemPromptFor(mode: String, fromClause: String, target: String): String {
        val nameHandling = if (target.trim().lowercase() == "czech") {
            NAME_HANDLING_INSTRUCTION + CZECH_DECLENSION_INSTRUCTION
        } else {
            NAME_HANDLING_INSTRUCTION
        }
        if (mode == "novel") {
            return "You are a professional literary translator specializing in light novels. " +
                "Given a JSON array of paragraphs from a light novel chapter, return a JSON array of " +
                "$fromClause$target translations in exactly the same order, preserving tone, dialogue formatting and paragraph " +
                "structure. Translate idioms, jokes and cultural references naturally so the prose reads " +
                "fluently in $target, not word-for-word. " +
                MANGA_CRITICAL_RULES +
                nameHandling +
                HONORIFICS_AND_TONE_INSTRUCTION +
                novelStyleInstruction(target) +
                "Return ONLY the JSON array, no explanations, no markdown."
        }
        val czechQuality = if (target.trim().lowercase() == "czech") CZECH_GENDER_AND_TYKANI_INSTRUCTION else ""
        return "You are an experienced manga translator. Given a JSON array of manga text strings, " +
            "return a JSON array of $fromClause$target translations in exactly the same order. " +
            "Translate jokes, wordplay, slang, and cultural references naturally and idiomatically " +
            "so the result reads fluently in $target, rather than translating word-for-word. " +
            MANGA_CRITICAL_RULES +
            nameHandling +
            HONORIFICS_AND_TONE_INSTRUCTION +
            MANGA_OCR_NOISE_INSTRUCTION +
            MANGA_BREVITY_INSTRUCTION +
            czechQuality +
            "Return ONLY the JSON array, no explanations, no markdown."
    }

    /** Port contextClauseFor(context, recent) z proxy. */
    private fun contextClauseFor(context: String, recent: List<String>): String {
        var clause = ""
        if (context.isNotBlank()) {
            clause += "\n\nYou are translating this work: " + context +
                ". Let its medium, genre and tone guide word choice and register."
        }
        if (recent.isNotEmpty()) {
            clause += "\n\nFor continuity only, these lines were said just before this batch " +
                "(already translated - do NOT translate or repeat them, they are not part of the " +
                "input):\n" + recent.joinToString("\n") { "- $it" }
        }
        return clause
    }

    /**
     * Kompletní systémový prompt pro direct OVH lane - stejná montáž jako handleGroq
     * v proxy: systemPromptFor + glosář + kontext. [mangaContext]/[previousLines] se
     * předávají nezmenšené z translateBatch vstupů (ocásek už ořezává volající přes
     * [GeminiUltraPrompt.recentContextLines] stejně jako u proxy cesty).
     */
    fun buildSystemPrompt(
        mode: String,
        targetLanguage: String,
        sourceLanguage: String,
        glossary: Map<String, String>,
        mangaContext: String,
        previousLines: List<String>,
    ): String {
        val fromClause = if (sourceLanguage.isNotBlank() && sourceLanguage != "Auto") "from $sourceLanguage " else ""
        val glossaryClause = if (glossary.isNotEmpty()) {
            "\n\nThe following terms MUST be translated exactly as specified below, with no " +
                "deviation, regardless of what the general translation style would otherwise suggest:\n" +
                glossary.entries.joinToString("\n") { (k, v) -> "- \"$k\" → \"$v\"" }
        } else {
            ""
        }
        return systemPromptFor(mode, fromClause, targetLanguage) + glossaryClause +
            contextClauseFor(mangaContext, previousLines)
    }
}
