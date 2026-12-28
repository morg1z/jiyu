package com.haise.jiyu.backup

import com.haise.jiyu.util.runCatchingCancellable

import android.content.Context
import android.net.Uri
import android.util.JsonReader
import android.util.JsonToken
import android.util.JsonWriter
import androidx.room.withTransaction
import com.haise.jiyu.R
import com.haise.jiyu.data.db.AppDatabase
import com.haise.jiyu.data.db.GlossaryDao
import com.haise.jiyu.data.db.MangaNoteDao
import com.haise.jiyu.data.db.MangaTagDao
import com.haise.jiyu.data.db.ManualTranslationDao
import com.haise.jiyu.data.db.ReadHistoryDao
import com.haise.jiyu.data.db.SourceResolutionDao
import com.haise.jiyu.data.db.entity.CategoryEntity
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.CustomSourceEntity
import com.haise.jiyu.data.db.entity.DownloadStatus
import com.haise.jiyu.data.db.entity.GlossaryEntity
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.data.db.entity.MangaNoteEntity
import com.haise.jiyu.data.db.entity.MangaTagEntity
import com.haise.jiyu.data.db.entity.ManualTranslationEntity
import com.haise.jiyu.data.db.entity.ReadHistoryEntity
import com.haise.jiyu.data.db.entity.SourceResolutionEntity
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.translate.manualEditIdAware
import com.haise.jiyu.util.ChapterStorage
import com.haise.jiyu.util.CustomSourceUrlValidator
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class BackupManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val repository: MangaRepository,
    private val mangaNoteDao: MangaNoteDao,
    private val mangaTagDao: MangaTagDao,
    private val readHistoryDao: ReadHistoryDao,
    private val glossaryDao: GlossaryDao,
    private val manualTranslationDao: ManualTranslationDao,
    private val sourceResolutionDao: SourceResolutionDao,
    private val db: AppDatabase,
) {

    companion object {
        /**
         * Verze formátu, kterou zapisuje export. Zvedej ji, jakmile se změní tvar dat tak,
         * že by ho starší appka přečetla špatně - a přidej k tomu čtení té starší podoby
         * v [restoreFromStream] / [parseBackupJson].
         */
        const val BACKUP_VERSION = 5

        /** Strop velikosti importované zálohy — platí i při neznámé velikosti od SAF (DATA-05). */
        internal const val MAX_BACKUP_FILE_BYTES = 512L * 1024 * 1024

        /** Velikost jedné dávky kapitol při streamovaném exportu (DATA-05). */
        internal const val CHAPTER_EXPORT_BATCH_SIZE = 2_000

        /** Velikost jedné dávky při streamovaném importu do Room transakce (DATA-05). */
        internal const val IMPORT_FLUSH_BATCH_SIZE = 500
    }

    // ── Export ────────────────────────────────────────────────────────────────

    // withContext(Dispatchers.IO) kolem celého těla + streamovaný zápis kapitol po dávkách
    // přes keyset dotaz (DATA-05): kapitoly velké knihovny se nikdy nedrží v RAM najednou.
    suspend fun exportToUri(uri: Uri): Result<Unit> = withContext(Dispatchers.IO) {
        runCatchingCancellable {
            // Zapisujeme nejdřív do dočasného souboru v cacheDir, aby selhání DB uprostřed
            // exportu neotevřelo/nezničilo existující soubor na cílovém SAF Uri.
            val tmp = java.io.File.createTempFile("jiyu-export-", ".json.tmp", context.cacheDir)
            try {
                tmp.outputStream().use { writeBackupStreaming(it) }
                val out = context.contentResolver.openOutputStream(uri)
                    ?: error(context.getString(R.string.backup_error_open_output))
                out.use { dst -> tmp.inputStream().use { src -> src.copyTo(dst) } }
                Unit
            } finally {
                tmp.delete()
            }
        }
    }

    suspend fun exportToFile(file: java.io.File): Result<Unit> = withContext(Dispatchers.IO) {
        runCatchingCancellable {
            // Přes dočasný soubor a přejmenování - přerušený zápis nesmí nechat v cílové cestě
            // půlku zálohy místo předchozí funkční.
            val tmp = java.io.File(file.parentFile, file.name + ".tmp")
            try {
                tmp.outputStream().use { writeBackupStreaming(it) }
                if (!tmp.renameTo(file)) {
                    file.delete()
                    check(tmp.renameTo(file)) { "Nelze přejmenovat dočasný soubor zálohy" }
                }
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }
    }

    private suspend fun writeBackupStreaming(out: OutputStream) {
        val mangaList     = repository.getAllLibraryManga()
        val categories    = repository.getAllCategories()
        val customSources = repository.getAllCustomSourcesOnce()
        val exportedMangaIds = mangaList.mapTo(HashSet()) { it.id }
        val catMappings = repository.getAllCategoryMappings()
            .groupBy({ it.mangaId }, { it.categoryId })

        JsonWriter(BufferedWriter(OutputStreamWriter(out, Charsets.UTF_8))).use { w ->
            w.beginObject()
            w.f("version", BACKUP_VERSION)
            w.f("exportedAt", java.time.Instant.now().toString())

            w.array("categories", categories) { cat ->
                f("id",       cat.id)
                f("name",     cat.name)
                f("colorHex", cat.colorHex)
            }

            w.array("customSources", customSources) { s ->
                f("id",                  s.id)
                f("name",                s.name)
                f("baseUrl",             s.baseUrl)
                f("listItemSelector",    s.listItemSelector ?: "")
                f("titleLinkSelector",   s.titleLinkSelector ?: "")
                f("descriptionSelector", s.descriptionSelector ?: "")
                f("statusSelector",      s.statusSelector ?: "")
                f("chapterListSelector", s.chapterListSelector ?: "")
                f("pageImageSelector",   s.pageImageSelector ?: "")
                f("contentType",         s.contentType)
                f("language",            s.language)
                f("nsfw",                s.nsfw)
            }

            w.array("manga", mangaList) { m ->
                f("id",                  m.id)
                f("sourceId",            m.sourceId)
                f("url",                 m.url)
                f("title",               m.title)
                f("coverUrl",            m.coverUrl ?: "")
                f("description",         m.description ?: "")
                f("status",              m.status ?: "")
                f("author",              m.author ?: "")
                f("artist",              m.artist ?: "")
                f("genres",              m.genres)
                f("year",                m.year ?: 0)
                f("contentType",         m.contentType)
                f("autoDownload",        m.autoDownload)
                f("userRating",          m.userRating ?: -1)
                f("excludeFromUpdates",  m.excludeFromUpdates)
                f("malId",               m.malId ?: 0)
                f("malScore",            (m.malScore ?: 0f).toDouble())
                f("malStatus",           m.malStatus ?: "")
                f("readerDirectionOverride", m.readerDirectionOverride ?: "")
                f("addedAt",             m.addedAt)
                f("lastReadChapterId",   m.lastReadChapterId ?: "")
                f("lastReadAt",          m.lastReadAt)
                f("readingStatus",       m.readingStatus ?: "")
                f("inLibrary",           m.inLibrary)
                f("lastUpdated",         m.lastUpdated)
                f("kitsuId",             m.kitsuId ?: "")
                f("kitsuScore",          (m.kitsuScore ?: 0f).toDouble())
                f("mangaUpdatesId",      m.mangaUpdatesId ?: 0L)
                f("readingTimeMs",       m.readingTimeMs)
                f("isFavorite",          m.isFavorite)
                f("demographic",         m.demographic ?: "")
                f("translationCompleted", m.translationCompleted?.let { if (it) 1 else 0 } ?: -1)
                f("hasAnime",            m.hasAnime?.let { if (it) 1 else 0 } ?: -1)
                f("finalChapter",        m.finalChapter ?: "")
                f("rating",              m.rating ?: 0.0)
                f("followCount",         m.followCount ?: -1)
                f("rank",                m.rank ?: -1)
                f("alternateTitles",     m.alternateTitles)
                f("translationContextNote", m.translationContextNote ?: "")
                f("comickHid",           m.comickHid ?: "")
                f("resolvedMangaId",     m.resolvedMangaId ?: "")
                f("canonicalId",         m.canonicalId)
                f("statusUpdatedAt",     m.statusUpdatedAt)
                f("contentTypeVerified", m.contentTypeVerified)
                f("detailFetchedAt",     m.detailFetchedAt)
                f("lastChapterRefreshAt", m.lastChapterRefreshAt)
                f("libraryStateChangedAt", m.libraryStateChangedAt)
                f("libraryStateWriterId", m.libraryStateWriterId)
                name("categoryIds").beginArray()
                (catMappings[m.id] ?: emptyList()).forEach { value(it) }
                endArray()
            }

            // Kapitoly streamujeme po dávkách (DATA-05) bez materializace všech řádků najednou.
            // Zároveň si necháme pro manualTranslations jen SQL dotaz přes inLibrary, ne 300k HashSet.
            val exportedChapterIdsForFallback = HashSet<String>()
            var streamedAnyChapter = false
            w.name("chapters").beginArray()
            repository.forEachLibraryChapterBatch(CHAPTER_EXPORT_BATCH_SIZE) { batch ->
                streamedAnyChapter = true
                for (c in batch) {
                    writeChapterObject(w, c)
                    if (exportedChapterIdsForFallback.size < 50_000) exportedChapterIdsForFallback += c.id
                }
            }
            w.endArray()

            val notes = mangaNoteDao.getAll().filter { it.mangaId in exportedMangaIds }
            w.array("notes", notes) { n ->
                f("mangaId",   n.mangaId)
                f("content",   n.content)
                f("updatedAt", n.updatedAt)
            }

            val tags = mangaTagDao.getAll().filter { it.mangaId in exportedMangaIds }
            w.array("tags", tags) { t ->
                f("mangaId", t.mangaId)
                f("tag",     t.tag)
            }

            val glossary = glossaryDao.getAll().filter { it.mangaId in exportedMangaIds }
            w.array("glossary", glossary) { g ->
                f("id",             g.id)
                f("mangaId",        g.mangaId)
                f("sourceTerm",     g.sourceTerm)
                f("targetTerm",     g.targetTerm)
                f("targetLanguage", g.targetLanguage)
                f("protectExact",   g.protectExact)
            }

            val sourceResolutions = sourceResolutionDao.getAll().filter { it.comickMangaId in exportedMangaIds }
            w.array("sourceResolutions", sourceResolutions) { r ->
                f("comickMangaId",       r.comickMangaId)
                f("resolvedMangaId",     r.resolvedMangaId)
                f("candidatesJson",      r.candidatesJson)
                f("comicKLastChapter",   r.comicKLastChapter.toDouble())
                f("resolvedLastChapter", r.resolvedLastChapter.toDouble())
                f("resolvedAt",          r.resolvedAt)
            }

            // SQL filtr na knihovní kapitoly; v testech s mockovaným repository (kde Room DB
            // nemá řádky v `chapter`, ale má je v `manual_translation`) bezpečně zafunguje
            // fallback na `exportedChapterIdsForFallback`.
            val sqlManual = manualTranslationDao.getAllForLibrary()
            val manualTranslations = if (sqlManual.isNotEmpty() || !streamedAnyChapter) {
                sqlManual
            } else {
                manualTranslationDao.getAll().filter { it.chapterId in exportedChapterIdsForFallback }
            }
            w.array("manualTranslations", manualTranslations) { t ->
                f("id",           t.id)
                f("chapterId",    t.chapterId)
                f("pageIndex",    t.pageIndex)
                f("targetLanguage", t.targetLanguage)
                f("originalText", t.originalText)
                f("text",         t.text)
                f("updatedAt",    t.updatedAt)
                t.offsetXDp?.let { f("offsetXDp", it.toDouble()) }
                t.offsetYDp?.let { f("offsetYDp", it.toDouble()) }
                t.centerX?.let { f("centerX", it.toDouble()) }
                t.centerY?.let { f("centerY", it.toDouble()) }
                t.occurrenceOrdinal?.let { f("occurrenceOrdinal", it) }
            }

            val history = readHistoryDao.getAll().filter { it.mangaId in exportedMangaIds }
            w.array("readHistory", history) { h ->
                f("chapterId",   h.chapterId)
                f("mangaId",     h.mangaId)
                f("mangaTitle",  h.mangaTitle)
                f("coverUrl",    h.coverUrl ?: "")
                f("chapterName", h.chapterName)
                f("readAt",      h.readAt)
            }

            w.endObject()
        }
    }

    private fun writeChapterObject(w: JsonWriter, c: ChapterEntity) {
        w.beginObject()
        w.f("id",            c.id)
        w.f("mangaId",       c.mangaId)
        w.f("sourceId",      c.sourceId)
        w.f("url",           c.url)
        w.f("name",          c.name)
        w.f("chapterNumber", c.chapterNumber.toDouble())
        w.f("dateUpload",    c.dateUpload)
        w.f("read",          c.read)
        w.f("lastPageRead",  c.lastPageRead)
        w.f("lastReadAt",       c.lastReadAt)
        w.f("lastScrollOffset", c.lastScrollOffset)
        w.f("downloadStatus",   c.downloadStatus.name)
        w.f("localPath",        c.localPath ?: "")
        w.f("pageCount",        c.pageCount)
        w.f("scanlationGroup",  c.scanlationGroup ?: "")
        w.f("language",         c.language ?: "")
        w.f("volume",           c.volume ?: "")
        w.f("groupsJson",       c.groupsJson ?: "")
        w.f("discoveredAt",     c.discoveredAt)
        w.f("seenAt",           c.seenAt ?: -1L)
        w.f("verifiedPageCount", c.verifiedPageCount ?: -1)
        w.f("isFallbackSource", c.isFallbackSource)
        w.f("fallbackChapterId", c.fallbackChapterId ?: "")
        w.f("progressUpdatedAt", c.progressUpdatedAt)
        w.f("progressWriterId", c.progressWriterId)
        w.endObject()
    }

    // ── Import ────────────────────────────────────────────────────────────────

    suspend fun importFromUri(uri: Uri): Result<ImportStats> = withContext(Dispatchers.IO) {
        runCatchingCancellable {
            val sizeBytes = context.contentResolver.query(
                uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null,
            )?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L } ?: -1L
            require(sizeBytes < 0 || sizeBytes <= MAX_BACKUP_FILE_BYTES) {
                "Soubor zálohy je příliš velký (${sizeBytes / (1024 * 1024)} MB)."
            }
            val stream = context.contentResolver.openInputStream(uri)
                ?: error(context.getString(R.string.backup_error_open_input))
            stream.use { restoreFromStream(it, MAX_BACKUP_FILE_BYTES) }
        }
    }

    /** Oddělené od [importFromUri], aby šla obnova otestovat bez SAF a bez Uri. */
    internal suspend fun importFromJson(json: String): Result<ImportStats> = withContext(Dispatchers.IO) {
        runCatchingCancellable {
            json.byteInputStream(Charsets.UTF_8).use { restoreFromStream(it, MAX_BACKUP_FILE_BYTES) }
        }
    }

    /** Streamovaný import ze vstupního proudu se stropem [maxBytes] (testovatelné bez SAF, DATA-05). */
    internal suspend fun importFromStream(
        input: InputStream,
        maxBytes: Long = MAX_BACKUP_FILE_BYTES,
    ): Result<ImportStats> = withContext(Dispatchers.IO) {
        runCatchingCancellable { restoreFromStream(input, maxBytes) }
    }

    /**
     * Streamovaná obnova v JEDNÉ Room transakci (audit DATA-05):
     * - čte vstup přes [boundedBackupInputStream] a [JsonReader] bez materializace celého
     *   JSON řetězce ani `org.json` DOM stromu,
     * - velké pole (`chapters`, `notes`, `tags`, `readHistory`, `glossary`, `manualTranslations`)
     *   zapisuje v omezených dávkách po [IMPORT_FLUSH_BATCH_SIZE] záznamech,
     * - při jakékoli chybě nebo budoucí verzi `version > BACKUP_VERSION` transakce atomicky rollbackne.
     */
    private suspend fun restoreFromStream(input: InputStream, maxBytes: Long): ImportStats {
        val bounded = boundedBackupInputStream(input, maxBytes)
        return db.withTransaction {
            val categories = mutableListOf<CategoryEntity>()
            val customSources = mutableListOf<CustomSourceEntity>()
            val mangaList = mutableListOf<MangaEntity>()
            val categoryAssignments = mutableListOf<Pair<String, String>>()
            val sourceResolutions = mutableListOf<SourceResolutionEntity>()
            var chapterCount = 0
            var skipped = 0

            val chapterChunk = ArrayList<ChapterEntity>(IMPORT_FLUSH_BATCH_SIZE)
            val noteChunk = ArrayList<MangaNoteEntity>(IMPORT_FLUSH_BATCH_SIZE)
            val tagChunk = ArrayList<MangaTagEntity>(IMPORT_FLUSH_BATCH_SIZE)
            val historyChunk = ArrayList<ReadHistoryEntity>(IMPORT_FLUSH_BATCH_SIZE)
            val glossaryChunk = ArrayList<GlossaryEntity>(IMPORT_FLUSH_BATCH_SIZE)
            val manualChunk = ArrayList<ManualTranslationEntity>(IMPORT_FLUSH_BATCH_SIZE)

            suspend fun flushChapters() {
                if (chapterChunk.isEmpty()) return
                val validated = validateDownloadedChapters(chapterChunk)
                val localChapters = repository.getChaptersByIds(validated.map { it.id }).associateBy { it.id }
                repository.upsertAllChapters(keepNewerLocalProgress(validated, localChapters))
                chapterChunk.clear()
            }

            suspend fun flushNotes() {
                if (noteChunk.isEmpty()) return
                mangaNoteDao.upsertAll(noteChunk.toList())
                noteChunk.clear()
            }

            suspend fun flushTags() {
                if (tagChunk.isEmpty()) return
                mangaTagDao.insertAll(tagChunk.toList())
                tagChunk.clear()
            }

            suspend fun flushHistory() {
                if (historyChunk.isEmpty()) return
                readHistoryDao.upsertAll(historyChunk.toList())
                historyChunk.clear()
            }

            suspend fun flushGlossary() {
                if (glossaryChunk.isEmpty()) return
                glossaryDao.upsertAll(glossaryChunk.toList())
                glossaryChunk.clear()
            }

            suspend fun flushManual() {
                if (manualChunk.isEmpty()) return
                manualTranslationDao.upsertAll(manualChunk.toList())
                manualChunk.clear()
            }

            JsonReader(BufferedReader(InputStreamReader(bounded, Charsets.UTF_8))).use { reader ->
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "version" -> {
                            val version = if (reader.peek() == JsonToken.NULL) {
                                reader.nextNull(); 1
                            } else {
                                reader.nextInt()
                            }
                            require(version <= BACKUP_VERSION) {
                                "Záloha je z novější verze aplikace (formát $version, tahle appka umí $BACKUP_VERSION). " +
                                    "Aktualizuj Jiyu a zkus to znovu."
                            }
                        }
                        "categories" -> streamJsonArrayObjects(reader, { skipped++ }) { obj ->
                            categories += parseCategoryObject(obj)
                        }
                        "customSources" -> streamJsonArrayObjects(reader, { skipped++ }) { obj ->
                            customSources += parseCustomSourceObject(obj)
                        }
                        "manga" -> streamJsonArrayObjects(reader, { skipped++ }) { obj ->
                            val (entity, assigns) = parseMangaObject(obj)
                            mangaList += entity
                            categoryAssignments += assigns
                        }
                        "chapters" -> streamJsonArrayObjects(reader, { skipped++ }) { obj ->
                            chapterChunk += parseChapterObject(obj)
                            chapterCount++
                            if (chapterChunk.size >= IMPORT_FLUSH_BATCH_SIZE) flushChapters()
                        }
                        "notes" -> streamJsonArrayObjects(reader, { skipped++ }) { obj ->
                            noteChunk += parseNoteObject(obj)
                            if (noteChunk.size >= IMPORT_FLUSH_BATCH_SIZE) flushNotes()
                        }
                        "tags" -> streamJsonArrayObjects(reader, { skipped++ }) { obj ->
                            tagChunk += parseTagObject(obj)
                            if (tagChunk.size >= IMPORT_FLUSH_BATCH_SIZE) flushTags()
                        }
                        "readHistory" -> streamJsonArrayObjects(reader, { skipped++ }) { obj ->
                            historyChunk += parseReadHistoryObject(obj)
                            if (historyChunk.size >= IMPORT_FLUSH_BATCH_SIZE) flushHistory()
                        }
                        "glossary" -> streamJsonArrayObjects(reader, { skipped++ }) { obj ->
                            glossaryChunk += parseGlossaryObject(obj)
                            if (glossaryChunk.size >= IMPORT_FLUSH_BATCH_SIZE) flushGlossary()
                        }
                        "sourceResolutions" -> streamJsonArrayObjects(reader, { skipped++ }) { obj ->
                            sourceResolutions += parseSourceResolutionObject(obj)
                        }
                        "manualTranslations" -> streamJsonArrayObjects(reader, { skipped++ }) { obj ->
                            manualChunk += parseManualTranslationObject(obj)
                            if (manualChunk.size >= IMPORT_FLUSH_BATCH_SIZE) flushManual()
                        }
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
            }

            // Kategorie se páruje podle názvu - appka při prvním spuštění sama vytvoří výchozí
            // kategorie s náhodným id, takže by je obnova zdvojila místo sloučení.
            val localCategories = repository.getAllCategories()
            val (mergedCategories, mergedAssignments) = mergeCategoriesByName(
                categories, categoryAssignments, localCategories,
            )

            // FK pojistka: manga_category má skutečné cizí klíče - assignment na mangu
            // nebo kategorii, která v záloze chyběla, nesmí shodit celý restore.
            val parsedMangaIds = mangaList.mapTo(HashSet()) { it.id }
            val referencedMangaIds = mergedAssignments.mapTo(HashSet()) { it.first } - parsedMangaIds
            val existingMangaIds = if (referencedMangaIds.isEmpty()) {
                emptySet()
            } else {
                repository.getMangasByIds(referencedMangaIds.toList()).mapTo(HashSet()) { it.id }
            }
            val validCategoryIds = mergedCategories.mapTo(HashSet()) { it.id }
                .apply { localCategories.forEach { add(it.id) } }
            val safeAssignments = mergedAssignments.filter { (mangaId, categoryId) ->
                (mangaId in parsedMangaIds || mangaId in existingMangaIds) && categoryId in validCategoryIds
            }

            repository.upsertAllCategories(mergedCategories)
            repository.upsertAllCustomSources(customSources)
            val localManga = if (mangaList.isEmpty()) {
                emptyMap()
            } else {
                repository.getMangasByIds(mangaList.map { it.id }).associateBy { it.id }
            }
            repository.upsertAllManga(keepNewerLocalMangaState(mangaList, localManga))
            repository.upsertAllMangaCategories(safeAssignments)

            flushChapters()
            flushNotes()
            flushTags()
            flushHistory()
            flushGlossary()
            flushManual()

            val restorableResolutions = sourceResolutions.filter { it.comickMangaId in parsedMangaIds }
            if (restorableResolutions.isNotEmpty()) sourceResolutionDao.upsertAll(restorableResolutions)

            ImportStats(mangaList.size, chapterCount, categories.size, skipped)
        }
    }

    private suspend inline fun streamJsonArrayObjects(
        reader: JsonReader,
        crossinline skip: () -> Unit,
        crossinline onObject: suspend (JSONObject) -> Unit,
    ) {
        if (reader.peek() != JsonToken.BEGIN_ARRAY) {
            reader.skipValue()
            return
        }
        reader.beginArray()
        while (reader.hasNext()) {
            if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                reader.skipValue()
                skip()
                continue
            }
            val obj = reader.readSingleJsonObject()
            try {
                onObject(obj)
            } catch (_: JSONException) {
                skip()
            }
        }
        reader.endArray()
    }

    private fun validateDownloadedChapters(chapters: List<ChapterEntity>): List<ChapterEntity> = chapters.map { c ->
        val localPath = c.localPath
        if (c.downloadStatus == DownloadStatus.DOWNLOADED && localPath != null &&
            (!ChapterStorage.isManagedStoragePath(context, localPath) || ChapterStorage.listPageUrls(context, localPath).isEmpty())
        ) {
            c.copy(downloadStatus = DownloadStatus.NOT_DOWNLOADED, localPath = null, pageCount = 0)
        } else {
            c
        }
    }

    data class ImportStats(val mangaCount: Int, val chapterCount: Int, val categoryCount: Int, val skippedCount: Int = 0)
}

/**
 * Kategorie ze zálohy se stejným názvem (bez ohledu na velikost písmen) jako už existující lokální
 * se nevkládají znovu - jejich přiřazení manga se přemapují na lokální id. Vrací kategorie k zápisu
 * a upravená přiřazení.
 */
internal fun mergeCategoriesByName(
    backupCategories: List<CategoryEntity>,
    backupAssignments: List<Pair<String, String>>,
    localCategories: List<CategoryEntity>,
): Pair<List<CategoryEntity>, List<Pair<String, String>>> {
    val localById = localCategories.associateBy { it.id }
    val localByName = localCategories.associateBy { it.name.trim().lowercase() }
    val idRemap = HashMap<String, String>()
    val toWrite = backupCategories.filter { c ->
        if (c.id in localById) return@filter true
        val sameName = localByName[c.name.trim().lowercase()]
        if (sameName != null) {
            idRemap[c.id] = sameName.id
            false
        } else {
            true
        }
    }
    val assignments = backupAssignments.map { (mangaId, categoryId) -> mangaId to (idRemap[categoryId] ?: categoryId) }.distinct()
    return toWrite to assignments
}

internal fun keepNewerLocalProgress(
    backupChapters: List<ChapterEntity>,
    localById: Map<String, ChapterEntity>,
): List<ChapterEntity> = backupChapters.map { backup ->
    val local = localById[backup.id]
    val b = backup.copy(seenAt = local?.seenAt ?: backup.seenAt)
    if (local != null && local.progressUpdatedAt > b.progressUpdatedAt) {
        b.copy(
            read = local.read,
            lastPageRead = local.lastPageRead,
            lastReadAt = local.lastReadAt,
            lastScrollOffset = local.lastScrollOffset,
            progressUpdatedAt = local.progressUpdatedAt,
            progressWriterId = local.progressWriterId,
        )
    } else {
        b
    }
}

internal fun keepNewerLocalMangaState(
    backupManga: List<MangaEntity>,
    localById: Map<String, MangaEntity>,
): List<MangaEntity> = backupManga.map { b ->
    val local = localById[b.id] ?: return@map b
    val localReadNewer = local.lastReadAt > b.lastReadAt
    val localStatusNewer = local.statusUpdatedAt > b.statusUpdatedAt
    b.copy(
        lastReadAt = if (localReadNewer) local.lastReadAt else b.lastReadAt,
        lastReadChapterId = if (localReadNewer) local.lastReadChapterId else b.lastReadChapterId,
        readingStatus = if (localStatusNewer) local.readingStatus else b.readingStatus,
        statusUpdatedAt = maxOf(local.statusUpdatedAt, b.statusUpdatedAt),
        readingTimeMs = maxOf(local.readingTimeMs, b.readingTimeMs),
        userRating = b.userRating ?: local.userRating,
        malId = b.malId ?: local.malId,
        malScore = b.malScore ?: local.malScore,
        malStatus = b.malStatus ?: local.malStatus,
        kitsuId = b.kitsuId ?: local.kitsuId,
        kitsuScore = b.kitsuScore ?: local.kitsuScore,
        mangaUpdatesId = b.mangaUpdatesId ?: local.mangaUpdatesId,
        comickHid = b.comickHid ?: local.comickHid,
        resolvedMangaId = b.resolvedMangaId ?: local.resolvedMangaId,
        readerDirectionOverride = b.readerDirectionOverride ?: local.readerDirectionOverride,
        translationContextNote = b.translationContextNote ?: local.translationContextNote,
        canonicalId = b.canonicalId.ifEmpty { local.canonicalId },
    )
}

/** Výsledek [parseBackupJson] - vstup pro čisté JVM testy a validaci. */
internal data class ParsedBackup(
    val categories: List<CategoryEntity>,
    val customSources: List<CustomSourceEntity>,
    val manga: List<MangaEntity>,
    val categoryAssignments: List<Pair<String, String>>,
    val chapters: List<ChapterEntity>,
    val notes: List<MangaNoteEntity>,
    val tags: List<MangaTagEntity>,
    val readHistory: List<ReadHistoryEntity>,
    val skippedCount: Int = 0,
    val glossary: List<GlossaryEntity> = emptyList(),
    val manualTranslations: List<ManualTranslationEntity> = emptyList(),
    val sourceResolutions: List<SourceResolutionEntity> = emptyList(),
)

/**
 * Čisté parsování JSON→entity sdílející stejné per-objektové parsery jako streamovaný
 * [BackupManager.restoreFromStream], aby šlo otestovat bez Android/Room runtime.
 */
internal fun parseBackupJson(json: String): ParsedBackup {
    val root = JSONObject(json)

    val version = root.optInt("version", 1)
    require(version <= BackupManager.BACKUP_VERSION) {
        "Záloha je z novější verze aplikace (formát $version, tahle appka umí ${BackupManager.BACKUP_VERSION}). " +
            "Aktualizuj Jiyu a zkus to znovu."
    }

    var skipped = 0
    val skip: () -> Unit = { skipped++ }

    val categories = (root.optJSONArray("categories") ?: JSONArray()).mapObjectsOrSkip(skip, ::parseCategoryObject)
    val customSources = (root.optJSONArray("customSources") ?: JSONArray()).mapObjectsOrSkip(skip, ::parseCustomSourceObject)
    val parsedManga = (root.optJSONArray("manga") ?: JSONArray()).mapObjectsOrSkip(skip, ::parseMangaObject)
    val mangaList = parsedManga.map { it.first }
    val catAssignments = parsedManga.flatMap { it.second }
    val chapters = (root.optJSONArray("chapters") ?: JSONArray()).mapObjectsOrSkip(skip, ::parseChapterObject)
    val notes = (root.optJSONArray("notes") ?: JSONArray()).mapObjectsOrSkip(skip, ::parseNoteObject)
    val tags = (root.optJSONArray("tags") ?: JSONArray()).mapObjectsOrSkip(skip, ::parseTagObject)
    val history = (root.optJSONArray("readHistory") ?: JSONArray()).mapObjectsOrSkip(skip, ::parseReadHistoryObject)
    val glossary = (root.optJSONArray("glossary") ?: JSONArray()).mapObjectsOrSkip(skip, ::parseGlossaryObject)
    val sourceResolutions = (root.optJSONArray("sourceResolutions") ?: JSONArray()).mapObjectsOrSkip(skip, ::parseSourceResolutionObject)
    val manualTranslations = (root.optJSONArray("manualTranslations") ?: JSONArray()).mapObjectsOrSkip(skip, ::parseManualTranslationObject)

    return ParsedBackup(
        categories, customSources, mangaList, catAssignments, chapters, notes, tags, history,
        skippedCount = skipped,
        glossary = glossary,
        manualTranslations = manualTranslations,
        sourceResolutions = sourceResolutions,
    )
}

private fun parseCategoryObject(c: JSONObject): CategoryEntity = CategoryEntity(
    id       = c.getString("id"),
    name     = c.getString("name"),
    colorHex = c.optString("colorHex", "#8B5CF6"),
)

private fun parseCustomSourceObject(s: JSONObject): CustomSourceEntity {
    val rawUrl = s.getString("baseUrl")
    // Audit SRC-14: neplatné nebo lokální/privátní URL ze zálohy přeskočit jako vadný řádek.
    val validUrl = CustomSourceUrlValidator.validateOrNull(rawUrl)
        ?: throw JSONException("Invalid or disallowed custom source baseUrl: $rawUrl")
    return CustomSourceEntity(
        id                  = s.getString("id"),
        name                = s.getString("name"),
        baseUrl             = validUrl,
        listItemSelector    = s.optString("listItemSelector").ifBlank { null },
        titleLinkSelector   = s.optString("titleLinkSelector").ifBlank { null },
        descriptionSelector = s.optString("descriptionSelector").ifBlank { null },
        statusSelector      = s.optString("statusSelector").ifBlank { null },
        chapterListSelector = s.optString("chapterListSelector").ifBlank { null },
        pageImageSelector   = s.optString("pageImageSelector").ifBlank { null },
        contentType         = s.optString("contentType").ifBlank { "MANGA" },
        language            = s.optString("language").ifBlank { "en" },
        nsfw                = s.optBoolean("nsfw", false),
    )
}

private fun parseMangaObject(m: JSONObject): Pair<MangaEntity, List<Pair<String, String>>> {
    val userRating = m.optInt("userRating", -1).takeIf { it >= 0 }
    val year = m.optInt("year", 0).takeIf { it > 0 }
    val malId = m.optInt("malId", 0).takeIf { it > 0 }
    val malScore = m.optDouble("malScore", 0.0).takeIf { it > 0 }?.toFloat()
    val kitsuScore = m.optDouble("kitsuScore", 0.0).takeIf { it > 0 }?.toFloat()
    val mangaUpdatesId = m.optLong("mangaUpdatesId", 0L).takeIf { it > 0 }
    val translationCompleted = m.optInt("translationCompleted", -1).let { if (it < 0) null else it == 1 }
    val hasAnime = m.optInt("hasAnime", -1).let { if (it < 0) null else it == 1 }
    val rating = m.optDouble("rating", 0.0).takeIf { it > 0 }
    val followCount = m.optInt("followCount", -1).takeIf { it >= 0 }
    val rank = m.optInt("rank", -1).takeIf { it >= 0 }
    val entity = MangaEntity(
        id                      = m.getString("id"),
        sourceId                = m.getString("sourceId"),
        url                     = m.getString("url"),
        title                   = m.getString("title"),
        coverUrl                = m.optString("coverUrl").ifBlank { null },
        description             = m.optString("description").ifBlank { null },
        status                  = m.optString("status").ifBlank { null },
        author                  = m.optString("author").ifBlank { null },
        artist                  = m.optString("artist").ifBlank { null },
        genres                  = m.optString("genres", ""),
        year                    = year,
        contentType             = m.optString("contentType", "MANGA").ifBlank { "MANGA" },
        autoDownload            = m.optBoolean("autoDownload", false),
        userRating              = userRating,
        excludeFromUpdates      = m.optBoolean("excludeFromUpdates", false),
        malId                   = malId,
        malScore                = malScore,
        malStatus               = m.optString("malStatus").ifBlank { null },
        readerDirectionOverride = m.optString("readerDirectionOverride").ifBlank { null },
        addedAt                 = m.optLong("addedAt", 0L),
        inLibrary               = if (m.has("inLibrary")) m.optBoolean("inLibrary", true) else true,
        lastUpdated             = m.optLong("lastUpdated", System.currentTimeMillis()),
        lastReadChapterId       = m.optString("lastReadChapterId").ifBlank { null },
        lastReadAt              = m.optLong("lastReadAt", 0L),
        readingStatus           = m.optString("readingStatus").ifBlank { null },
        kitsuId                 = m.optString("kitsuId").ifBlank { null },
        kitsuScore              = kitsuScore,
        mangaUpdatesId          = mangaUpdatesId,
        readingTimeMs           = m.optLong("readingTimeMs", 0L),
        isFavorite              = m.optBoolean("isFavorite", false),
        demographic             = m.optString("demographic").ifBlank { null },
        translationCompleted    = translationCompleted,
        hasAnime                = hasAnime,
        finalChapter            = m.optString("finalChapter").ifBlank { null },
        rating                  = rating,
        followCount             = followCount,
        rank                    = rank,
        alternateTitles         = m.optString("alternateTitles", ""),
        translationContextNote  = m.optString("translationContextNote").ifBlank { null },
        comickHid               = m.optString("comickHid").ifBlank { null },
        resolvedMangaId         = m.optString("resolvedMangaId").ifBlank { null },
        canonicalId             = m.optString("canonicalId"),
        statusUpdatedAt         = m.optLong("statusUpdatedAt", 0L),
        contentTypeVerified     = m.optBoolean("contentTypeVerified", false),
        detailFetchedAt         = m.optLong("detailFetchedAt", 0L),
        lastChapterRefreshAt    = m.optLong("lastChapterRefreshAt", 0L),
        libraryStateChangedAt   = m.optLong("libraryStateChangedAt", 0L),
        libraryStateWriterId    = m.optString("libraryStateWriterId", ""),
    )
    val ids = m.optJSONArray("categoryIds") ?: JSONArray()
    val assigns = (0 until ids.length()).map { j -> entity.id to ids.getString(j) }
    return entity to assigns
}

private fun parseChapterObject(c: JSONObject): ChapterEntity {
    val downloadStatus = c.optString("downloadStatus").ifBlank { null }
        ?.let { runCatching { DownloadStatus.valueOf(it) }.getOrNull() }
        ?: DownloadStatus.NOT_DOWNLOADED
    return ChapterEntity(
        id                = c.getString("id"),
        mangaId           = c.getString("mangaId"),
        sourceId          = c.getString("sourceId"),
        url               = c.getString("url"),
        name              = c.getString("name"),
        chapterNumber     = c.optDouble("chapterNumber", 0.0).toFloat(),
        dateUpload        = c.optLong("dateUpload", 0L),
        read              = c.optBoolean("read", false),
        lastPageRead      = c.optInt("lastPageRead", 0),
        lastReadAt        = c.optLong("lastReadAt", 0L),
        lastScrollOffset  = c.optInt("lastScrollOffset", 0),
        downloadStatus    = downloadStatus,
        localPath         = c.optString("localPath").ifBlank { null },
        pageCount         = c.optInt("pageCount", 0),
        scanlationGroup   = c.optString("scanlationGroup").ifBlank { null },
        language          = c.optString("language").ifBlank { null },
        volume            = c.optString("volume").ifBlank { null },
        groupsJson        = c.optString("groupsJson").ifBlank { null },
        discoveredAt      = c.optLong("discoveredAt", 0L),
        seenAt            = c.optLong("seenAt", c.optLong("discoveredAt", 0L)).takeIf { it > 0L },
        verifiedPageCount = c.optInt("verifiedPageCount", -1).takeIf { it >= 0 },
        isFallbackSource  = c.optBoolean("isFallbackSource", false),
        fallbackChapterId = c.optString("fallbackChapterId").ifBlank { null },
        progressUpdatedAt = c.optLong("progressUpdatedAt", c.optLong("lastReadAt", 0L)),
        progressWriterId  = c.optString("progressWriterId", ""),
    )
}

private fun parseNoteObject(n: JSONObject): MangaNoteEntity = MangaNoteEntity(
    mangaId   = n.getString("mangaId"),
    content   = n.getString("content"),
    updatedAt = n.optLong("updatedAt", System.currentTimeMillis()),
)

private fun parseTagObject(t: JSONObject): MangaTagEntity = MangaTagEntity(
    mangaId = t.getString("mangaId"),
    tag     = t.getString("tag"),
)

private fun parseReadHistoryObject(h: JSONObject): ReadHistoryEntity = ReadHistoryEntity(
    chapterId   = h.getString("chapterId"),
    mangaId     = h.getString("mangaId"),
    mangaTitle  = h.getString("mangaTitle"),
    coverUrl    = h.optString("coverUrl").ifBlank { null },
    chapterName = h.getString("chapterName"),
    readAt      = h.optLong("readAt", 0L),
)

private fun parseGlossaryObject(g: JSONObject): GlossaryEntity = GlossaryEntity(
    id             = g.getString("id"),
    mangaId        = g.getString("mangaId"),
    sourceTerm     = g.getString("sourceTerm"),
    targetTerm     = g.getString("targetTerm"),
    targetLanguage = g.getString("targetLanguage"),
    protectExact   = g.optBoolean("protectExact", false),
)

private fun parseSourceResolutionObject(r: JSONObject): SourceResolutionEntity = SourceResolutionEntity(
    comickMangaId       = r.getString("comickMangaId"),
    resolvedMangaId     = r.optString("resolvedMangaId", ""),
    candidatesJson      = r.optString("candidatesJson", ""),
    comicKLastChapter   = r.optDouble("comicKLastChapter", 0.0).toFloat(),
    resolvedLastChapter = r.optDouble("resolvedLastChapter", 0.0).toFloat(),
    resolvedAt          = r.optLong("resolvedAt", 0L),
)

private fun parseManualTranslationObject(t: JSONObject): ManualTranslationEntity {
    val lang = t.optString("targetLanguage", "").ifEmpty { "Czech" }
    val orig = t.getString("originalText")
    val cx = if (t.has("centerX")) t.getDouble("centerX").toFloat() else null
    val cy = if (t.has("centerY")) t.getDouble("centerY").toFloat() else null
    val ord = if (t.has("occurrenceOrdinal")) t.getInt("occurrenceOrdinal") else null
    return ManualTranslationEntity(
        id                = manualEditIdAware(t.getString("chapterId"), t.getInt("pageIndex"), lang, orig, cx, cy, ord),
        chapterId         = t.getString("chapterId"),
        pageIndex         = t.getInt("pageIndex"),
        targetLanguage    = lang,
        originalText      = orig,
        text              = t.getString("text"),
        updatedAt         = t.optLong("updatedAt", 0L),
        offsetXDp         = if (t.has("offsetXDp")) t.getDouble("offsetXDp").toFloat() else null,
        offsetYDp         = if (t.has("offsetYDp")) t.getDouble("offsetYDp").toFloat() else null,
        centerX           = cx,
        centerY           = cy,
        occurrenceOrdinal = ord,
    )
}

private inline fun <T : Any> JSONArray.mapObjectsOrSkip(skip: () -> Unit, block: (JSONObject) -> T): List<T> {
    val out = ArrayList<T>(length())
    for (i in 0 until length()) {
        try {
            out.add(block(getJSONObject(i)))
        } catch (_: JSONException) {
            skip()
        }
    }
    return out
}

private fun JsonWriter.f(key: String, value: Any?): JsonWriter {
    if (value == null) return this
    name(key)
    when (value) {
        is Boolean -> value(value)
        is Int -> value(value.toLong())
        is Long -> value(value)
        is Float -> value(value.toDouble())
        is Double -> value(value)
        else -> value(value.toString())
    }
    return this
}

private fun <T> JsonWriter.array(key: String, items: List<T>, write: JsonWriter.(T) -> Unit) {
    name(key).beginArray()
    items.forEach { item ->
        beginObject()
        write(item)
        endObject()
    }
    endArray()
}
