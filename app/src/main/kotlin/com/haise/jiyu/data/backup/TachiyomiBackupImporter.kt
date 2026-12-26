package com.haise.jiyu.data.backup

import android.content.Context
import android.net.Uri
import android.util.JsonReader
import android.util.JsonToken
import androidx.room.withTransaction
import com.haise.jiyu.backup.BackupFileTooLargeException
import com.haise.jiyu.backup.BackupManager
import com.haise.jiyu.backup.boundedBackupInputStream
import com.haise.jiyu.backup.readSingleJsonObject
import com.haise.jiyu.data.db.AppDatabase
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.data.repository.MangaRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import javax.inject.Inject
import javax.inject.Singleton

data class TachiyomiImportResult(
    val imported: Int,
    val skipped: Int,
    val errors: List<String>,
)

@Singleton
class TachiyomiBackupImporter @Inject constructor(
    private val repository: MangaRepository,
    private val db: AppDatabase,
) {
    suspend fun importFromUri(context: Context, uri: Uri): TachiyomiImportResult = withContext(Dispatchers.IO) {
        val sizeBytes = context.contentResolver.query(
            uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null,
        )?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L } ?: -1L
        if (sizeBytes > BackupManager.MAX_BACKUP_FILE_BYTES) {
            return@withContext TachiyomiImportResult(
                0, 0, listOf(BackupFileTooLargeException(BackupManager.MAX_BACKUP_FILE_BYTES).message ?: "Soubor zálohy je příliš velký"),
            )
        }
        val stream = context.contentResolver.openInputStream(uri)
            ?: return@withContext TachiyomiImportResult(0, 0, listOf("Nelze otevřít soubor"))
        stream.use { importFromStream(it, BackupManager.MAX_BACKUP_FILE_BYTES) }
    }

    /** Streamovaný import po jednotlivých mangách se stropem [maxBytes] (audit DATA-05). */
    internal suspend fun importFromStream(
        input: InputStream,
        maxBytes: Long = BackupManager.MAX_BACKUP_FILE_BYTES,
    ): TachiyomiImportResult = withContext(Dispatchers.IO) {
        var imported = 0
        var skipped = 0
        val errors = mutableListOf<String>()
        var foundMangasArray = false
        var itemIndex = 0

        try {
            val bounded = boundedBackupInputStream(input, maxBytes)
            JsonReader(BufferedReader(InputStreamReader(bounded, Charsets.UTF_8))).use { reader ->
                reader.beginObject()
                while (reader.hasNext()) {
                    val name = reader.nextName()
                    if ((name == "mangas" || name == "backupManga") && reader.peek() == JsonToken.BEGIN_ARRAY) {
                        foundMangasArray = true
                        reader.beginArray()
                        while (reader.hasNext()) {
                            val idx = itemIndex++
                            try {
                                if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                                    reader.skipValue()
                                    continue
                                }
                                val entry = reader.readSingleJsonObject()
                                when (importSingleEntry(entry, idx, errors)) {
                                    EntryOutcome.IMPORTED -> imported++
                                    EntryOutcome.SKIPPED -> skipped++
                                    EntryOutcome.IGNORED -> Unit
                                }
                            } catch (e: BackupFileTooLargeException) {
                                throw e
                            } catch (e: Exception) {
                                errors += "Položka $idx: ${e.message?.take(60)}"
                            }
                        }
                        reader.endArray()
                    } else {
                        reader.skipValue()
                    }
                }
                reader.endObject()
            }
        } catch (e: BackupFileTooLargeException) {
            return@withContext TachiyomiImportResult(imported, skipped, errors + (e.message ?: "Soubor zálohy je příliš velký"))
        } catch (_: Exception) {
            return@withContext TachiyomiImportResult(
                0, 0,
                listOf("Neplatný JSON formát. Pro .tachibk soubory exportuj z Mihon jako JSON (Settings → Backup → Create backup)."),
            )
        }

        if (!foundMangasArray) {
            return@withContext TachiyomiImportResult(0, 0, listOf("Nepodporovaný formát zálohy"))
        }
        TachiyomiImportResult(imported, skipped, errors)
    }

    private enum class EntryOutcome { IMPORTED, SKIPPED, IGNORED }

    private suspend fun importSingleEntry(
        entry: JSONObject,
        index: Int,
        errors: MutableList<String>,
    ): EntryOutcome {
        val mangaObj = if (entry.has("manga")) entry.getJSONObject("manga") else entry

        val url = mangaObj.optString("url").takeIf { it.isNotBlank() } ?: return EntryOutcome.IGNORED
        val title = mangaObj.optString("title").takeIf { it.isNotBlank() } ?: "Bez názvu"
        val coverUrl = mangaObj.optString("thumbnailUrl").takeIf { it.isNotBlank() }
        val author = mangaObj.optString("author").takeIf { it.isNotBlank() }
        val description = mangaObj.optString("description").takeIf { it.isNotBlank() }
        val inLibrary = mangaObj.optBoolean("favorite", true)
        val tachiyomiSourceId = mangaObj.optLong("source", 0L)
        val sourceId = mapTachiyomiSource(tachiyomiSourceId, url)
        if (sourceId == null) {
            // Radsi preskocit nez omylem prirad mangu z neznameho zdroje pod
            // "mangadex" - spatne prirazeny zdroj by ji pak appka nikdy nedokazala
            // dohledat/aktualizovat (viz oprava tehle chyby v pripojenem auditu).
            errors += "Položka $index (\"$title\"): neznámý zdroj (Tachiyomi source id $tachiyomiSourceId), přeskočeno"
            return EntryOutcome.SKIPPED
        }

        val existing = repository.getMangaBySourceAndUrl(sourceId, url)
        if (existing != null && existing.inLibrary) {
            return EntryOutcome.SKIPPED
        }

        // Manga i jeji kapitoly se zapisuji spolecne v jedne transakci - pad/preruseni
        // uprostred nesmi nechat mangu bez kapitol nebo naopak (viz audit nalez
        // "zadna transakce").
        db.withTransaction {
            val now = System.currentTimeMillis()
            val manga = existing?.copy(
                inLibrary = inLibrary,
                addedAt = if (inLibrary && existing.addedAt == 0L) now else existing.addedAt,
                coverUrl = coverUrl ?: existing.coverUrl,
                author = author ?: existing.author,
                description = description ?: existing.description,
            ) ?: MangaEntity(
                id = "$sourceId::$url",
                sourceId = sourceId,
                url = url,
                title = title,
                coverUrl = coverUrl,
                author = author,
                description = description,
                status = null,
                inLibrary = inLibrary,
                addedAt = if (inLibrary) now else 0L,
                contentType = "MANGA",
            )
            repository.upsertManga(manga)

            val chaptersArr = entry.optJSONArray("chapters") ?: entry.optJSONArray("backupChapters")
            val existingChapters = repository.getAllChapters(manga.id).associateBy { it.url }
            val backupReadUrls = mutableSetOf<String>()
            if (chaptersArr != null) {
                val newChapters = mutableListOf<ChapterEntity>()
                for (j in 0 until chaptersArr.length()) {
                    val ch = chaptersArr.getJSONObject(j)
                    val chapterUrl = ch.optString("url").takeIf { it.isNotBlank() } ?: continue
                    if (ch.optBoolean("read", false)) backupReadUrls += chapterUrl
                    if (chapterUrl in existingChapters) continue
                    val chapterNumber = ch.optDouble("chapterNumber", ch.optDouble("chapter_number", -1.0))
                        .let { if (it < 0.0 || it.isNaN()) 0f else it.toFloat() }
                    newChapters += ChapterEntity(
                        id = "$sourceId::$chapterUrl",
                        mangaId = manga.id,
                        sourceId = sourceId,
                        url = chapterUrl,
                        name = ch.optString("name").ifBlank { "Kapitola $chapterNumber" },
                        chapterNumber = chapterNumber,
                        dateUpload = ch.optLong("dateUpload", ch.optLong("date_upload", 0L)),
                        read = ch.optBoolean("read", false),
                        lastPageRead = ch.optInt("lastPageRead", ch.optInt("last_page_read", 0)),
                        discoveredAt = manga.addedAt,
                    )
                }
                if (newChapters.isNotEmpty()) repository.upsertAllChapters(newChapters)
            }

            val historyArr = entry.optJSONArray("history") ?: entry.optJSONArray("backupHistory")
            val historyReadUrls = buildSet<String> {
                addAll(backupReadUrls)
                historyArr?.let { arr ->
                    for (j in 0 until arr.length()) add(arr.getJSONObject(j).optString("url"))
                }
            }
            if (historyReadUrls.isNotEmpty()) {
                val idsToMark = repository.getAllChapters(manga.id)
                    .filter { it.url in historyReadUrls && !it.read }
                    .map { it.id }
                if (idsToMark.isNotEmpty()) repository.markChaptersRead(idsToMark)
            }
        }
        return EntryOutcome.IMPORTED
    }

    /** `null` = neznámý zdroj - volající mangu radši přeskočí, než aby ji tiše přiřadil pod špatný zdroj. */
    private fun mapTachiyomiSource(tachiyomiId: Long, url: String): String? = when {
        tachiyomiId == 2499283573021220255L -> "mangadex"
        url.contains("mangadex.org")        -> "mangadex"
        url.contains("mangaplus")           -> "mangaplus"
        url.contains("webtoons")            -> "webtoons"
        else                                -> null
    }
}
