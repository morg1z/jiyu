package com.haise.jiyu.perf

import android.graphics.BitmapFactory
import android.util.Log
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.haise.jiyu.data.db.AppDatabase
import com.haise.jiyu.translate.BubbleBoxDetector
import com.haise.jiyu.translate.BubbleMaskSegmenter
import com.haise.jiyu.translate.MangaOcrPipeline
import com.haise.jiyu.translate.OcrEngine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Scenariove mereni user-perceived latenci (B0) - doplneni k per-query benchmarku
 * [LibraryPerfTest]. Zatimco LibraryPerf meri izolovane SQL dotazy, tahle suite meri
 * RETEZCE, ktere sklada jeden uzivatelsky scenar - bez nich se "rychlejsi nez Miyomi"
 * neda overit, protoze dominantni latence je soucet kroku, ne zadny jeden dotaz.
 *
 * Metodika (median-of-3, logcat tag `ScenarioPerf`):
 *  - kazdy scenar 3x, report median; prvni "cold" pruchod se loguje zvlast, protoze
 *    JIT/cache warm-up je soucast realneho prvniho zazitku, ale median je steady-state
 *  - SITEVE segmenty jsou vyloucene z mereni a zdokumentovane v PERF_BASELINE.md -
 *    offline meritelne segmenty (DB, decode, OCR) jsou deterministicky reprodukovatelne
 *    v CI emulatoru, zatimco sit nikoliv. Baseline tak slouzi pro regresni detekci
 *    ("zhorsilo se DB/decode/OCR?"), ne pro absolutni srovnani s Miyomi na siti.
 *  - OCR scenar je on-device cast prekladoveho E2E - dominantni cost prekladu kapitoly
 *    je OCR (0,7-0,9s/str produkce) a MT (sit), takze offline regresni signal je OCR.
 *
 * Bezi az PO PerfDatasetSeeder (stejny predpoklad jako LibraryPerfTest).
 */
@RunWith(AndroidJUnit4::class)
class ScenarioPerfTest {

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    private fun measure(label: String, repeat: Int = 3, block: () -> Unit): Long {
        val times = mutableListOf<Long>()
        repeat(repeat) {
            val start = System.nanoTime()
            block()
            times += (System.nanoTime() - start) / 1_000_000
        }
        val median = times.sorted()[times.size / 2]
        Log.i(TAG, "$label median_ms=$median all=$times")
        record(label, median, times)
        return median
    }

    /**
     * Appendne vysledek do `perf_results.jsonl` v filesDir appky. Proc soubor a ne jen
     * logcat: v CI emulatoru logcat ring buffer nikdo necita a emulator umira s koncem
     * stepu - CI script (run-instrumented-tests.sh) tahne tenhle soubor pres
     * `adb shell run-as` a nahraje jako artifact, takze cisla jsou po kazdem behu
     * skutecne videt (B0 merici infrastruktura). Format JSONL = jeden vysledek/radek,
     * parsujtelemene stabilni napric bashe/pythonem.
     */
    private fun record(label: String, medianMs: Long, allMs: List<Long>) {
        runCatching {
            val json = """{"label":"$label","median_ms":$medianMs,"all_ms":${allMs},"ts":${System.currentTimeMillis()}}"""
            // Externi app-specific dir (/sdcard/Android/data/<pkg>/files) - zapisy nepotebuji
            // zadne permission a adb shell muze cist BEZ run-as, takze CI pull nemuze zahyne
            // na run-as restrikcich (overeno na behu 51028146775: run-as pull mlcky vytahl
            // 0 bajtu i kdyz testy bezely a merily). Fallback interni filesDir, kdyby
            // externi storage zrovna nebyl k dispozici.
            val dir = context.getExternalFilesDir(null) ?: context.filesDir
            java.io.File(dir, PERF_RESULTS_FILE).appendText(json + "\n")
        }
    }

    /**
     * tap→library (startup data path): otevreni DB + feed chain, jak ho skutecne sklada
     * library obrazovka - observeLibrary + badge novinek + feed. Sit: zadna (offline scenar).
     */
    @Test
    fun scenarioStartupLibraryDataPath() = runBlocking {
        val dbFile = context.getDatabasePath("jiyu.db")
        if (!dbFile.exists()) { Log.w(TAG, "db neexistuje - preskakuji"); return@runBlocking }

        measure("startup.db_open") {
            Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath).build()
                .openHelper.writableDatabase.close()
        }

        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath).build()
        try {
            val mangaCount = db.openHelper.writableDatabase
                .query("SELECT COUNT(*) FROM manga WHERE inLibrary = 1").use { c -> c.moveToFirst(); c.getLong(0) }
            if (mangaCount < 1000) { Log.w(TAG, "knihovna neni naseedovana ($mangaCount)"); return@runBlocking }

            measure("startup.library_feed_chain") {
                runBlocking {
                    withTimeout(120_000) {
                        db.mangaDao().observeLibrary().first()
                        db.chapterDao().observeUnseenUpdatesCount().first()
                        db.chapterDao().observeUpdates().first()
                    }
                }
            }
        } finally {
            db.close()
        }
    }

    /**
     * tap→first-page v readeru, offline segmenty: seznam kapitol mega-serialu (detail→reader
     * data path) + decode prvni stranky. Sit (page-list fetch, image fetch) vyloucena -
     * viz PERF_BASELINE.md.
     */
    @Test
    fun scenarioReaderOpenAndPageTurn() = runBlocking {
        val dbFile = context.getDatabasePath("jiyu.db")
        if (!dbFile.exists()) { Log.w(TAG, "db neexistuje - preskakuji"); return@runBlocking }
        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath).build()
        try {
            val megaId = db.openHelper.writableDatabase.query(
                "SELECT mangaId FROM chapter GROUP BY mangaId ORDER BY COUNT(*) DESC LIMIT 1",
            ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
            if (megaId == null) { Log.w(TAG, "zadne kapitoly - preskakuji"); return@runBlocking }

            measure("reader.chapter_list_mega") {
                runBlocking { withTimeout(120_000) { db.chapterDao().observeForManga(megaId).first() } }
            }
        } finally {
            db.close()
        }

        // Decode prvni stranky = posledni offline segment pred prvnim pixelem. Fixture je
        // realna manhua stranka (JPEG q~80 strip), decode pres stejny BitmapFactory jako
        // image pipeline; Coil/render overhead nad tim je Compose-vrstva (memerena zvlast
        // neni - dokumentovano jako mezera baseline).
        val testCtx = InstrumentationRegistry.getInstrumentation().context
        measure("reader.first_page_decode") {
            testCtx.assets.open("manhua_p3.jpg").use { stream ->
                BitmapFactory.decodeStream(stream) ?: error("fixture decode selhal")
            }.recycle()
        }

        // page-turn = opakovana akce cteni. Strip format (dlouhy webtoon-strip) je nejhorsi
        // pripad decode - mega strip fixture meri strop, normalni stranky jsou rychlejsi.
        measure("reader.page_turn_strip_decode") {
            testCtx.assets.open("manhua_recall_strip.jpg").use { stream ->
                BitmapFactory.decodeStream(stream) ?: error("fixture decode selhal")
            }.recycle()
        }
    }

    /**
     * Preklad kapitoly E2E, on-device segment: OCR jedne stranky pres produkcni [OcrEngine]
     * (ML Kit + merge chaina, bez vision eskalace - ta je sit). OCR dominuje offline cost
     * prekladu (0,7-0,9s/str produkce na telefonu); emulator je orientacni, ne absolutni.
     * MT cast je sit - vyloucena, viz PERF_BASELINE.md.
     */
    @Test
    fun scenarioOcrPerPage() = runBlocking {
        val testCtx = InstrumentationRegistry.getInstrumentation().context
        val engine = OcrEngine(
            context,
            BubbleMaskSegmenter(context),
            BubbleBoxDetector(context),
            MangaOcrPipeline(context, BubbleBoxDetector(context)),
        )

        for (fixture in listOf("manhua_p3.jpg", "manhua_recall_p6duze.jpg")) {
            val bitmap = testCtx.assets.open(fixture).use { BitmapFactory.decodeStream(it) }
                ?: error("fixture $fixture nelze nacist")
            // Prvni beh je cold (ML Kit model init) - log zvlast, median z dalsich.
            val coldStart = System.nanoTime()
            val coldBlocks = engine.recognize(bitmap, language = "Chinese")
            val coldMs = (System.nanoTime() - coldStart) / 1_000_000
            Log.i(TAG, "ocr.page[$fixture] cold_ms=$coldMs blocks=${coldBlocks.size}")

            measure("ocr.page[$fixture]") {
                runBlocking { engine.recognize(bitmap, language = "Chinese") }
            }
        }
    }

    private companion object {
        const val TAG = "ScenarioPerf"
        const val PERF_RESULTS_FILE = "perf_results.jsonl"
    }
}
