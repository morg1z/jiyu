package com.haise.jiyu.translate

import android.content.Context

/**
 * Validační seam pro A/B měření GT vs LLM lanes (backlog F, framework v
 * TRANSLATION_AB_FRAMEWORK.md). Když je [gtOnly] aktivní, celá LLM část překladové
 * chainy se přeskočí a překlad jedou jen keyless vrstvy (google_web → mlkit) - simulace
 * světa bez LLM providerů, aby šlo změřit, jestli LLM lanes za své kvóty vůbec stojí.
 *
 * Gate body (všechny čtou tenhle jediný příznak):
 *  1. [timedLane] - non-GT lane vrátí null okamžitě bez sítě (pokryvá primární chainu
 *     i repair/gap-fill lanes v obou cestách - single-page i batch - protože všechny
 *     jedou přes timedLane).
 *  2. [TranslateRepository.applySelfReview] - review je gemini LLM volání, v GT armu
 *     nemá co dělat.
 *  3. Cache klíče (pageCacheKey/novelCacheKey) - salt "::gt", aby arm výsledky v cache
 *     koexistovaly a nezamíchaly se (jinak by GT arm obsluhoval LLM cache a obráceně
 *     a celé měření bylo k ničemu). Ve výchozím stavu (gtOnly=false) je klíč
 *     bitově stejný jako dřív - žádný dopad na produkci, PIPELINE_VERSION bump netřeba.
 *
 * Aktivace na zařízení pro validaci: `adb shell run-as com.haise.jiyu.debug touch
 * /data/data/com.haise.jiyu.debug/files/gt_only_override` (deaktivace rm). Příznak se
 * čte z existence souboru při startu překladu stránky - validační skripty tak arm
 * přepnou bez rebuildu. Vision OCR eskalace zůstává aktivní v OBOU armech záměrně -
 * měří se MT lanes, ne OCR pipeline (zdokumentovaná mez frameworku).
 */
internal object TranslationLaneOverride {

    const val OVERRIDE_FILENAME = "gt_only_override"

    /** Lane názvy keyless MT vrstev - jediné, co v GT armu smí na síť. */
    private val GT_LANES = setOf("google_web", "mlkit")

    @Volatile
    var gtOnly: Boolean = false

    /** true = lane má v GT armu běžet; false = přeskočit jako miss bez sítě. */
    fun laneAllowed(name: String): Boolean = !gtOnly || name in GT_LANES

    /**
     * Načte příznak z existence override souboru. Volá se na startu překladu stránky
     * (levný stat, jednou na stránku) - validace tak přepíná arm bez restartu appky
     * a test seam [gtOnly] zůstává přímý pro JVM harnessy.
     */
    fun refreshFromDevice(context: Context) {
        // Fail-safe: validacni prepinac NESMI nikdy shodit cteci cestu. V JVM unit
        // testech je context mockovany a filesDir muze byt null (NPE v konstruktoru
        // File) - bez runCatching by seam zabil kazdy preklad v test harnessu. Pri
        // selhani zustava predchozi hodnota priznaku (produkce: false).
        runCatching {
            val dir = context.filesDir ?: return@runCatching
            gtOnly = java.io.File(dir, OVERRIDE_FILENAME).exists()
        }
    }
}
