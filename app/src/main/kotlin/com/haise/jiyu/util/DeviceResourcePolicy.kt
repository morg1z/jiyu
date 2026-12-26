package com.haise.jiyu.util

import android.app.ActivityManager
import android.content.Context
import androidx.core.content.getSystemService

/**
 * Nahrazuje pevné konstanty `TranslateRepository.OCR_PARALLELISM`/`BITMAP_LOAD_PARALLELISM`
 * (donedávna 3 a 5 pro VŠECHNA zařízení) odvozením ze skutečného stavu telefonu - dostupné
 * RAM, počtu jader a systémového "low memory" příznaku. Pevná konstanta byla buď zbytečně
 * opatrná na výkonném zařízení, nebo riskovala OOM/ANR na slabém/paměťově vytíženém - viz
 * `TRANSLATION_BENCHMARK_REPORT.md`, kde nezávislý Android konkurent (Manga Translator
 * Android) přesně tenhle problém řeší stejným principem.
 *
 * Čistá matematika (`ocrConcurrencyFor`/`bitmapConcurrencyFor`/`shouldAttemptOnDeviceModels`)
 * je JVM-testovatelná bez Androidu - stejný vzor jako [com.haise.jiyu.translate.OcrEngine]'s
 * `resolveAutoLanguage`, který taky bere data jako obyčejné parametry místo volání živého API
 * přímo uvnitř testovatelné logiky. `Context`-závislé obalové funkce jsou jen tenká vrstva
 * navrch.
 */
object DeviceResourcePolicy {

    /** Kolik stránek smí OCR běžet souběžně - paměťově nejnáročnější krok (plné rozlišení
     *  bitmapy + ML Kit/ONNX pracovní buffery na každé souběžně běžící vlákno). */
    fun recommendedOcrConcurrency(context: Context): Int =
        ocrConcurrencyFor(availableMemBytes(context), isLowMemory(context), Runtime.getRuntime().availableProcessors())

    /** Kolik stránek smí [com.haise.jiyu.translate.PageBitmapLoader] stahovat souběžně -
     *  čistě síťové I/O čekání, snese vyšší souběžnost než samotné OCR. */
    fun recommendedBitmapConcurrency(context: Context): Int =
        bitmapConcurrencyFor(availableMemBytes(context), isLowMemory(context))

    /** Jestli se má vůbec zkoušet načíst ~150-200MB ONNX model (manga-ocr/YOLO detektor) na
     *  tomhle zařízení, nebo rovnou skočit na ML-Kit-only cestu bez rizika OOM. */
    fun shouldAttemptOnDeviceModels(context: Context): Boolean =
        shouldAttemptOnDeviceModels(availableMemBytes(context), isLowMemory(context))

    /**
     * Diagnostika vstupů rozhodnutí on-device modelů - validace v68/A2.1: manga-ocr
     * v produkci evidovaně neběží (duplikace boundary znaků v cache textech = otisk
     * ML-Kit line-merge cesty) a hlavní podezřelý je právě tenhle gate vyhodnocený
     * pod tlakem dávkového OCR. Bez zalogovaných vstupů (availMem/lowMemory) se na
     * zařízení nepozná, jestli gate zamítl, nebo selhalo něco jiného.
     */
    internal data class OnDeviceModelsDiagnosis(
        val availableBytes: Long,
        val lowMemory: Boolean,
        val decision: Boolean,
    )

    internal fun diagnoseOnDeviceModels(context: Context): OnDeviceModelsDiagnosis {
        val avail = availableMemBytes(context)
        val low = isLowMemory(context)
        return OnDeviceModelsDiagnosis(avail, low, shouldAttemptOnDeviceModels(avail, low))
    }

    /**
     * Má appka šetřit zdroje (úsporný režim baterie nebo málo paměti)? Čtečka pak předstahuje jen minimum stránek -
     * dopředu stažené stránky by jinak zbytečně zatěžovaly síť, baterii i paměť.
     */
    fun isSavingResources(context: Context): Boolean = try {
        val power = context.getSystemService<android.os.PowerManager>()
        (power?.isPowerSaveMode == true) || isLowMemory(context)
    } catch (_: Exception) {
        // Dotaz na stav zařízení nesmí nikdy shodit čtečku - při chybě se prostě nešetří.
        false
    }

    private fun availableMemBytes(context: Context): Long {
        val am = context.getSystemService<ActivityManager>() ?: return DEFAULT_AVAILABLE_MEM_BYTES
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return info.availMem
    }

    private fun isLowMemory(context: Context): Boolean {
        val am = context.getSystemService<ActivityManager>() ?: return false
        if (am.isLowRamDevice) return true
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return info.lowMemory
    }

    // ---- čistá, JVM-testovatelná matematika ----

    /** @param cpuCores [Runtime.availableProcessors] - vyčleněný jako parametr, ne volaný
     *   přímo tady, aby šlo testovat na JVM bez závislosti na běžícím Androidu. */
    internal fun ocrConcurrencyFor(availableMemBytes: Long, lowMemory: Boolean, cpuCores: Int): Int {
        if (lowMemory) return MIN_OCR_PARALLELISM
        // Rezervuje ~1/4 jader systému/UI, ať OCR na pozadí nezadusí zbytek appky.
        val cpuBudget = ((cpuCores * 3) / 4).coerceAtLeast(1)
        val memBudget = saturatingDiv(availableMemBytes, OCR_PER_WORKER_BYTES)
        return minOf(cpuBudget, memBudget, MAX_OCR_PARALLELISM).coerceAtLeast(MIN_OCR_PARALLELISM)
    }

    /**
     * Odhad paměťového nároku OCR pro stránku o rozměrech [widthPx]×[heightPx] (OCR-13):
     * `w × h × 4 B × 2,5` (zdrojová bitmapa + pracovní buffery), shora neomezeno a zdola
     * podlaha [OCR_PER_WORKER_BYTES] pro běžné manga stránky.
     */
    internal fun estimatedPageOcrBytes(widthPx: Int, heightPx: Int): Long {
        if (widthPx <= 0 || heightPx <= 0) return OCR_PER_WORKER_BYTES
        val rawBytes = widthPx.toLong() * heightPx.toLong() * 4L
        val estimated = (rawBytes * 5L) / 2L
        return maxOf(OCR_PER_WORKER_BYTES, estimated)
    }

    /** Doporučená souběžnost OCR s ohledem na skutečné rozměry stránky (OCR-13). */
    internal fun ocrConcurrencyForPage(
        availableMemBytes: Long,
        lowMemory: Boolean,
        cpuCores: Int,
        widthPx: Int,
        heightPx: Int,
    ): Int {
        if (lowMemory) return MIN_OCR_PARALLELISM
        val cpuBudget = ((cpuCores * 3) / 4).coerceAtLeast(1)
        val memBudget = saturatingDiv(availableMemBytes, estimatedPageOcrBytes(widthPx, heightPx))
        return minOf(cpuBudget, memBudget, MAX_OCR_PARALLELISM).coerceAtLeast(MIN_OCR_PARALLELISM)
    }

    /** True, když má bitmapa přes [TALL_STRIP_PIXEL_THRESHOLD] px (dlouhý webtoon pruh — serializovat OCR). */
    fun isTallStripBitmap(widthPx: Int, heightPx: Int): Boolean =
        widthPx > 0 && heightPx > 0 && widthPx.toLong() * heightPx.toLong() >= TALL_STRIP_PIXEL_THRESHOLD

    internal fun bitmapConcurrencyFor(availableMemBytes: Long, lowMemory: Boolean): Int {
        if (lowMemory) return MIN_BITMAP_PARALLELISM
        val memBudget = saturatingDiv(availableMemBytes, BITMAP_PER_WORKER_BYTES)
        return minOf(memBudget, MAX_BITMAP_PARALLELISM).coerceAtLeast(MIN_BITMAP_PARALLELISM)
    }

    internal fun shouldAttemptOnDeviceModels(availableMemBytes: Long, lowMemory: Boolean): Boolean =
        !lowMemory && availableMemBytes >= ON_DEVICE_MODEL_MIN_AVAILABLE_MEM_BYTES

    /** Dělení, které nikdy nepřeteče do záporné/nesmyslné hodnoty ani pro extrémní vstupy. */
    private fun saturatingDiv(numerator: Long, denominator: Long): Int {
        if (numerator <= 0L) return 0
        val result = numerator / denominator
        return result.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    }

    private const val DEFAULT_AVAILABLE_MEM_BYTES = 512L * 1024 * 1024

    // Odhad paměťového nároku jednoho souběžného OCR "workeru" - plné rozlišení stránky
    // (typicky ~15-40MB dekódovaná bitmapa) + ML Kit/ONNX pracovní buffery. Konzervativní
    // odhad schválně - radši méně souběžnosti než OOM (viz BubbleShapeDetector.kt komentář
    // o zaznamenaném OOM incidentu na reálném zařízení).
    private const val OCR_PER_WORKER_BYTES = 90L * 1024 * 1024
    private const val BITMAP_PER_WORKER_BYTES = 40L * 1024 * 1024

    /** Práh plochy dlouhého webtoon pruhu (12 MP ≈ 48 MB ARGB_8888) pro serializaci OCR (OCR-13). */
    internal const val TALL_STRIP_PIXEL_THRESHOLD = 12_000_000L

    private const val MIN_OCR_PARALLELISM = 1
    private const val MAX_OCR_PARALLELISM = 6
    private const val MIN_BITMAP_PARALLELISM = 2
    private const val MAX_BITMAP_PARALLELISM = 8

    // Pod touhle hranicí dostupné RAM se ani nezkouší načítat ~150-200MB ONNX modely
    // (manga-ocr/YOLO detektor) - místo rizika OOM na slabém telefonu appka rovnou
    // použije jen ML-Kit-only cestu.
    private const val ON_DEVICE_MODEL_MIN_AVAILABLE_MEM_BYTES = 350L * 1024 * 1024
}
