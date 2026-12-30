package com.haise.jiyu.translate

import android.content.Context
import org.junit.Assume.assumeTrue

/**
 * CI (`.github/workflows/android-tests.yml`) checkoutuje BEZ `lfs: true` - schválně: repo má
 * přes 650 MB `.onnx` modelů přes Git LFS a stahovat je při KAŽDÉM z mnoha denních pushů by
 * během pár běhů vyčerpalo GitHubem daný free limit LFS přenosu (1 GB/měsíc), appka ale musí
 * zůstat 0 Kč i v CI (viz CLAUDE.md pravidlo 1). Assety proto v CI zůstávají jen Git LFS
 * pointer stub soubory (pár desítek bajtů textu), ne skutečný model - testy, co na reálném
 * obsahu záleží, by na tom bez týhle pojistky pořád padaly (viz nahlášené opakované selhání
 * MangaOcrPipelineOnDeviceTest/MangaOcrFallbackOnDeviceTest po přidání manga-ocr featury).
 *
 * Na vývojářově stroji (reálný LFS checkout) i na CI job `test` (JVM, tenhle soubor vůbec
 * nepoužívá) se nic nemění - jen `instrumented-tests` s pointer stuby testy přeskočí místo
 * falešného pádu.
 */
internal fun assumeRealOnnxAssets(context: Context, vararg assetPaths: String) {
    for (path in assetPaths) {
        val fileName = path.substringAfterLast('/')
        val spec = OnnxModelManager.specFor(fileName)
        if (spec != null && OnnxModelManager.isModelReady(context, spec)) {
            continue
        }
        val assetSize = runCatching { context.assets.openFd(path).use { it.length } }.getOrDefault(0L)
        if (assetSize > MIN_REAL_ONNX_BYTES) {
            continue
        }
        val downloaded = if (spec != null) {
            runCatching {
                kotlinx.coroutines.runBlocking {
                    OnnxModelManager.ensureModelDownloaded(context, okhttp3.OkHttpClient(), fileName)
                }
            }.getOrDefault(false)
        } else false
        assumeTrue(
            "$path is not available locally and on-demand download did not succeed - skipping test",
            downloaded,
        )
    }
}

/** Skutečné modely mají desítky až stovky MB, pointer stub pár desítek bajtů - velká rezerva mezi nimi. */
private const val MIN_REAL_ONNX_BYTES = 1_000_000L
