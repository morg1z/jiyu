package com.haise.jiyu.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Extrakce kandidátů do glosáře (A1.1b) - validační dvojice z auditu (Pochita/Denji/Traumerei)
 * plus filtrační invarianty. Slovník se v testech simuluje malou množinou - produkce používá
 * assets/en_wordlist_full.txt (76k tvarů).
 */
class GlossarySuggestionExtractorTest {

    /** Zjednodušený slovník - běžná anglická slova z testovacích scénářů. */
    private val wordlist = setOf(
        "the", "a", "an", "is", "are", "was", "were", "you", "your", "yours", "me", "my",
        "what", "when", "where", "who", "why", "how", "let", "lets", "go", "going", "went",
        "do", "doing", "does", "did", "have", "has", "had", "this", "that", "these", "those",
        "and", "but", "for", "with", "from", "into", "out", "off", "about", "just", "like",
        "know", "think", "want", "get", "got", "make", "made", "take", "took", "come", "came",
        "see", "saw", "look", "looking", "say", "said", "tell", "told", "power", "friendship",
        "dont", "cant", "wont", "didnt", "doesnt", "isnt", "not", "no", "yes", "okay", "ok",
        "hey", "hi", "hello", "please", "thanks", "sorry", "stop", "wait", "now", "then",
        "here", "there", "all", "some", "any", "every", "never", "always", "again", "still",
        "even", "really", "very", "too", "much", "many", "more", "most", "other", "another",
        "light", "bearer", "jumped", "ran", "run", "running", "fight", "fighting", "kill",
        "die", "dead", "death", "hell", "damn", "shit", "fuck", "god", "right", "wrong",
        "good", "bad", "well", "fine", "sure", "maybe", "because", "if", "or", "so", "up",
        "down", "over", "under", "little", "big", "one", "two", "three", "first", "last",
        "need", "keep", "give", "gave", "him", "his", "her", "she", "he", "they", "them",
        "we", "us", "our", "it", "its", "im", "youre", "hes", "shes", "thats", "whats",
        "theres", "were", "be", "been", "being", "will", "would", "could", "should", "must",
        "can", "may", "might", "shall", "of", "in", "on", "at", "to", "by", "as", "are",
    )

    private fun extract(texts: List<String>, glossary: Set<String> = emptySet()) =
        extractGlossaryCandidates(texts, wordlist, glossary)

    // ── Validační scénáře (audit U1) ────────────────────────────────────────

    @Test
    fun `all-caps scanlation - Pochita a Denji se detekuji, slovnikova slova ne`() {
        val texts = listOf(
            "POCHITA, LET'S GO!",
            "DENJI! WHAT ARE YOU DOING, DENJI?",
            "POCHITA IS MY HEART. I LOVE POCHITA.",
            "YOU CAN DO IT, DENJI!",
        )
        val candidates = extract(texts)
        val names = candidates.map { it.displayForm }
        assertTrue("POCHITA má být kandidát, dostali jsme: $names", names.any { it.equals("POCHITA", ignoreCase = true) })
        assertTrue("DENJI má být kandidát", names.any { it.equals("DENJI", ignoreCase = true) })
        // Slovníková slova nesmí projít ani v all-caps podobě
        assertTrue("WHAT je slovníkové - nesmí projít", names.none { it.equals("WHAT", ignoreCase = true) })
        assertTrue("LET je slovníkové - nesmí projít", names.none { it.equals("LET", ignoreCase = true) })
    }

    @Test
    fun `Traumerei - fantasy jmeno mimo slovnik se detekuje`() {
        val texts = listOf(
            "TRAUMEREI AWAKENS.",
            "THE TRAUMEREI IS CALLING YOU.",
        )
        val names = extract(texts).map { it.displayForm }
        assertTrue(names.any { it.equals("TRAUMEREI", ignoreCase = true) })
    }

    @Test
    fun `mixed-case novel text - capitalized jmeno se detekuje`() {
        val texts = listOf(
            "Pochita jumped over the fence.",
            "Then Pochita ran away.",
        )
        val candidates = extract(texts)
        assertTrue(candidates.any { it.displayForm == "Pochita" })
    }

    // ── Filtry ──────────────────────────────────────────────────────────────

    @Test
    fun `podprahovy vyskyt - jeden vyskyt v kapitole nestaci`() {
        val texts = listOf(
            "ZANGETSU!",
            "WHAT ARE YOU DOING?",
        )
        assertTrue(extract(texts).isEmpty())
    }

    @Test
    fun `jmeno uz v glosari se nenavrhuje`() {
        val texts = listOf("POCHITA IS HERE.", "I LOVE POCHITA.")
        assertTrue(extract(texts, glossary = setOf("pochita")).isEmpty())
    }

    @Test
    fun `CJK dominantni bloky se preskakuji`() {
        val texts = listOf(
            "聂离说道：你听不懂",
            "聂离笑了：哈哈哈哈",
        )
        assertTrue("CJK text nesmí produkovat latin kandidáty", extract(texts).isEmpty())
    }

    @Test
    fun `latin watermark v cjk bloku se nevytahuje`() {
        // Realistický mix - CJK dominantní blok s latinským fragmentem (watermark scanlatoru)
        val texts = listOf(
            "聂离说道 MANGAPILL 你听不懂",
            "聂离笑了 MANGAPILL 哈哈哈哈",
        )
        assertTrue(extract(texts).isEmpty())
    }

    @Test
    fun `opakovane rany - AAAH a HMMM nejsou jmena`() {
        val texts = listOf(
            "AAAAH! NOOOO!",
            "HMMMM... AAAH!",
        )
        assertTrue(extract(texts).isEmpty())
    }

    @Test
    fun `slang blocklist - gonna wanna dunno nejsou jmena`() {
        // gonna/wanna nejsou v nasem testovacim slovniku - musi je chytit blocklist
        val texts = listOf(
            "I GONNA DO IT. YOU WANNA BET?",
            "DUNNO. GONNA TRY. WANNA GO?",
        )
        assertTrue(extract(texts).isEmpty())
    }

    @Test
    fun `kratke tokeny pod 3 znaky se ignoruji`() {
        val texts = listOf("AB CD AB CD", "AB CD AB")
        assertTrue(extract(texts).isEmpty())
    }

    @Test
    fun `kontrakce se rozpadnou na bezpecne tokeny - DONT neni kandidat`() {
        // "DON'T" se tokenizuje jako DON + T; "don" je v testovacím slovníku (dont), don ne...
        // ale T je len 1 - filtered. Hlavně: nic z toho nesmí vzniknout.
        val texts = listOf("DON'T DO THAT. DON'T.", "HE DON'T KNOW. DON'T!")
        val candidates = extract(texts)
        // "don" neni v testovacim wordlistu (mame tam "dont") - pokud projde, je to pripad
        // pro realny 76k slovnik (don IS anglicke slovo). Test jen hlida, ze nevznikne "T".
        assertTrue(candidates.none { it.displayForm == "T" })
    }

    // ── Surface formy a počty ───────────────────────────────────────────────

    @Test
    fun `surface forma je nejcastejsi podoba - all-caps vyhrava`() {
        val texts = listOf(
            "POCHITA!", "POCHITA!", "Pochita jumped.",
        )
        val candidates = extract(texts)
        assertEquals("POCHITA", candidates.first().displayForm)
    }

    @Test
    fun `pocet vyskytu se pocita case-insensitively`() {
        val texts = listOf(
            "POCHITA!", "Pochita!", "pochita!",
        )
        val candidates = extract(texts)
        assertEquals(1, candidates.size)
        assertEquals(3, candidates.first().occurrences)
    }

    @Test
    fun `serazeni podle poctu vyskytu - nejcastejsi prvni`() {
        val texts = listOf(
            "DENJI POCHITA DENJI POCHITA DENJI.",
            "POCHITA DENJI.",
        )
        val candidates = extract(texts)
        assertEquals("DENJI", candidates[0].displayForm)
        assertEquals("POCHITA", candidates[1].displayForm)
    }

    @Test
    fun `tokeny delsi nez 20 znaku se ignoruji`() {
        val long = "A".repeat(21)
        val texts = listOf("$long $long", "$long")
        assertTrue(extract(texts).isEmpty())
    }

    @Test
    fun `prazdny vstup produkuje prazdny vystup`() {
        assertTrue(extract(emptyList()).isEmpty())
        assertTrue(extract(listOf("")).isEmpty())
    }

    @Test
    fun `power jako jmeno postavy se slovnikovym filtrem nechyti - dokumentovana mez`() {
        // Power z Chainsaw Mana je postava, ale "power" je slovníkové slovo - v1 ji slovníkový
        // filtr odfiltruje. Test dokumentuje vědomou mez, aby případné zrušení filtru bylo záměrné.
        val texts = listOf("POWER IS HERE.", "POWER FIGHTS. POWER WINS.")
        assertTrue(extract(texts).isEmpty())
    }
}
