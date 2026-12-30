package com.haise.jiyu.local

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import androidx.room.withTransaction
import com.haise.jiyu.util.sortedNatural
import com.haise.jiyu.data.db.AppDatabase
import com.haise.jiyu.data.db.ChapterDao
import com.haise.jiyu.data.db.MangaDao
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.DownloadStatus
import com.haise.jiyu.data.db.entity.MangaEntity
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.zip.ZipInputStream
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class LocalMangaImporter @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val mangaDao: MangaDao,
    private val chapterDao: ChapterDao,
    private val db: AppDatabase,
) {
    private val imageExtensions = setOf("jpg", "jpeg", "png", "gif", "webp", "avif", "bmp")
    private val importMutex = Mutex()

    companion object {
        // 500 MB rozbaleno je pro jeden komiks/svazek velkoryse, ale zastavi zip bombu
        // (extremni kompresni pomer) drive, nez zaplni disk (nahlaseno v auditu).
        private const val MAX_TOTAL_UNCOMPRESSED_BYTES = 500L * 1024 * 1024
        private const val MAX_SINGLE_IMAGE_BYTES = 100L * 1024 * 1024
        private const val MAX_ENTRIES = 5000
        private const val MAX_IMAGE_DIMENSION = 32_000
        private const val MAX_IMAGE_PIXELS = 50_000_000L
    }

    suspend fun import(uri: Uri): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val displayName = resolveFilename(uri) ?: "lokalni_${System.currentTimeMillis()}"
            val input = context.contentResolver.openInputStream(uri) ?: error("Soubor nelze otevřít")
            input.use { importFromStream(it, displayName) }
        }
    }

    /**
     * Links a CBZ/ZIP archive in place via persistable SAF URI without copying its bytes
     * into `filesDir/local/`. Falls back seamlessly to copy-import [import] when the
     * provider does not grant persistable read permission.
     */
    suspend fun linkArchiveInPlace(uri: Uri): Result<String> = withContext(Dispatchers.IO) {
        val persisted = runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
            true
        }.getOrDefault(false)
        if (!persisted) {
            return@withContext import(uri)
        }
        runCatching {
            val entries = InPlaceCbzReader.listArchiveImageEntries(context, uri)
            if (entries.isEmpty()) error("Archiv neobsahuje žádné obrázky")
            val displayName = resolveFilename(uri) ?: "lokalni_${System.currentTimeMillis()}"
            val mangaTitle = displayName.substringBeforeLast(".")
            val sanitized = sanitizeLocalKey(mangaTitle)
            val mangaId = "local::$sanitized"
            val chapterId = "local_ch::$sanitized"
            val coverUri = InPlaceCbzReader.buildCbzPageUri(uri.toString(), entries.first())
            val localPath = "${InPlaceCbzReader.CBZ_URI_PREFIX}$uri"
            db.withTransaction {
                val existingManga = mangaDao.getById(mangaId)
                mangaDao.upsert(
                    existingManga?.copy(
                        title = mangaTitle,
                        coverUrl = coverUri,
                        inLibrary = true,
                    ) ?: MangaEntity(
                        id = mangaId,
                        sourceId = "local",
                        url = localPath,
                        title = mangaTitle,
                        coverUrl = coverUri,
                        description = null,
                        status = null,
                        inLibrary = true,
                        addedAt = System.currentTimeMillis(),
                    )
                )
                val existingChapter = chapterDao.getById(chapterId)
                chapterDao.upsertAll(
                    listOf(
                        existingChapter?.copy(
                            dateUpload = System.currentTimeMillis(),
                            downloadStatus = DownloadStatus.DOWNLOADED,
                            localPath = localPath,
                            pageCount = entries.size,
                        ) ?: ChapterEntity(
                            id = chapterId,
                            mangaId = mangaId,
                            sourceId = "local",
                            url = "",
                            name = mangaTitle,
                            chapterNumber = InPlaceCbzReader.extractChapterNumberFromName(displayName, 0),
                            dateUpload = System.currentTimeMillis(),
                            downloadStatus = DownloadStatus.DOWNLOADED,
                            localPath = localPath,
                            pageCount = entries.size,
                        )
                    )
                )
            }
            chapterId
        }.recoverCatching {
            // If descriptor/zip reading failed for a non-standard provider, try copy import.
            import(uri).getOrThrow()
        }
    }

    /**
     * Links a user-selected SAF directory in place as a single- or multi-chapter local manga:
     * discovers child `.cbz`/`.zip` archives and image subdirectories sorted naturally, or
     * treats flat images inside [treeUri] as a single chapter. Returns the first chapter ID.
     */
    suspend fun linkFolderInPlace(treeUri: Uri): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    treeUri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            val root = androidx.documentfile.provider.DocumentFile.fromTreeUri(context, treeUri)
                ?: error("Složku nelze otevřít")
            val mangaTitle = root.name?.takeIf { it.isNotBlank() } ?: "Lokální složka"
            val sanitized = sanitizeLocalKey(mangaTitle)
            val mangaId = "local::$sanitized"

            val children = root.listFiles().sortedWith(compareBy(com.haise.jiyu.util.NaturalSortComparator) { it.name ?: "" })
            data class FoundChapter(val name: String, val localPath: String, val pageCount: Int, val coverUrl: String?)
            val found = mutableListOf<FoundChapter>()

            for (child in children) {
                val childName = child.name ?: continue
                if (childName.startsWith(".")) continue
                if (child.isDirectory) {
                    val imgs = child.listFiles()
                        .filter { it.isFile && it.name?.let(InPlaceCbzReader::isSupportedImageName) == true }
                        .sortedWith(compareBy(com.haise.jiyu.util.NaturalSortComparator) { it.name ?: "" })
                    if (imgs.isNotEmpty()) {
                        found += FoundChapter(
                            name = childName,
                            localPath = child.uri.toString(),
                            pageCount = imgs.size,
                            coverUrl = imgs.first().uri.toString(),
                        )
                    }
                } else {
                    val ext = childName.substringAfterLast('.', "").lowercase()
                    if (ext == "cbz" || ext == "zip") {
                        val entries = runCatching { InPlaceCbzReader.listArchiveImageEntries(context, child.uri) }.getOrDefault(emptyList())
                        if (entries.isNotEmpty()) {
                            found += FoundChapter(
                                name = childName.substringBeforeLast('.'),
                                localPath = "${InPlaceCbzReader.CBZ_URI_PREFIX}${child.uri}",
                                pageCount = entries.size,
                                coverUrl = InPlaceCbzReader.buildCbzPageUri(child.uri.toString(), entries.first()),
                            )
                        }
                    }
                }
            }

            if (found.isEmpty()) {
                val flatImgs = children
                    .filter { it.isFile && it.name?.let(InPlaceCbzReader::isSupportedImageName) == true }
                if (flatImgs.isEmpty()) error("Složka neobsahuje žádné kapitoly ani obrázky")
                found += FoundChapter(
                    name = mangaTitle,
                    localPath = treeUri.toString(),
                    pageCount = flatImgs.size,
                    coverUrl = flatImgs.first().uri.toString(),
                )
            }

            val now = System.currentTimeMillis()
            val chapters = found.mapIndexed { idx, ch ->
                val chSanitized = sanitizeLocalKey(ch.name)
                ChapterEntity(
                    id = "local_ch::$sanitized::$idx::$chSanitized",
                    mangaId = mangaId,
                    sourceId = "local",
                    url = "",
                    name = ch.name,
                    chapterNumber = InPlaceCbzReader.extractChapterNumberFromName(ch.name, idx),
                    dateUpload = now,
                    downloadStatus = DownloadStatus.DOWNLOADED,
                    localPath = ch.localPath,
                    pageCount = ch.pageCount,
                )
            }

            db.withTransaction {
                val existingManga = mangaDao.getById(mangaId)
                mangaDao.upsert(
                    existingManga?.copy(
                        title = mangaTitle,
                        coverUrl = found.firstNotNullOfOrNull { it.coverUrl } ?: existingManga.coverUrl,
                        inLibrary = true,
                    ) ?: MangaEntity(
                        id = mangaId,
                        sourceId = "local",
                        url = treeUri.toString(),
                        title = mangaTitle,
                        coverUrl = found.firstNotNullOfOrNull { it.coverUrl },
                        description = null,
                        status = null,
                        inLibrary = true,
                        addedAt = now,
                    )
                )
                val mergedChapters = chapters.map { ch ->
                    val existing = chapterDao.getById(ch.id)
                    existing?.copy(
                        name = ch.name,
                        chapterNumber = ch.chapterNumber,
                        localPath = ch.localPath,
                        pageCount = ch.pageCount,
                        downloadStatus = DownloadStatus.DOWNLOADED,
                        dateUpload = now,
                    ) ?: ch
                }
                chapterDao.upsertAll(mergedChapters)
            }
            chapters.first().id
        }
    }

    private fun sanitizeLocalKey(title: String): String = title
        .replace(Regex("[^a-zA-Z0-9._\\- ]"), "_")
        .take(80)
        .trimEnd('_', ' ')
        .ifBlank { "local_${System.currentTimeMillis()}" }

    /**
     * Oddělené od SAF `Uri`, aby šel celý bezpečný import otestovat přímo proti Room/Robolectric.
     * Vlastník vstupního streamu zůstává volající.
     */
    internal suspend fun importFromStream(input: InputStream, displayName: String): String = importMutex.withLock {
        val mangaTitle = displayName.substringBeforeLast(".")
        val sanitized = mangaTitle
            .replace(Regex("[^a-zA-Z0-9._\\- ]"), "_")
            .take(80)
            .trimEnd('_', ' ')
            .ifBlank { "local_${System.currentTimeMillis()}" }

        val mangaId = "local::$sanitized"
        val chapterId = "local_ch::$sanitized"
        val localRoot = File(context.filesDir, "local")
        if (!localRoot.exists() && !localRoot.mkdirs()) {
            throw IOException("Nepodařilo se vytvořit složku pro lokální importy")
        }
        cleanupStaleStagingDirs(localRoot)

        val stagingDir = File(localRoot, ".importing-${UUID.randomUUID()}")
        val finalDir = newImportDir(localRoot, sanitized)
        var installed = false

        try {
            val extracted = extractImagesFromZip(
                input = input,
                outputDir = stagingDir,
                imageExtensions = imageExtensions,
                maxEntries = MAX_ENTRIES,
                maxTotalBytes = MAX_TOTAL_UNCOMPRESSED_BYTES,
                maxSingleImageBytes = MAX_SINGLE_IMAGE_BYTES,
            )
            if (extracted.isEmpty()) error("Archiv neobsahuje žádné obrázky")
            validateExtractedImages(extracted)
            // JIYU-10: natural sort - importy si drzi puvodni nazvy z archivu a lexikalni
            // razeni davalo 1, 10, 2 misto 1, 2, 10. Deterministicky tie-break je soucasti
            // comparatoru, takze poradi stranek je pro stejny archiv vzdy stejne.
            val imageNames = extracted.map { it.name }.sortedNatural()

            // Staging i final lezi v jednom rodici; rename je na beznem Android/linuxovem
            // souborovem systemu atomicke publikovani uz kompletne zvalidovaneho adresare.
            if (!stagingDir.renameTo(finalDir)) {
                throw IOException("Nepodařilo se publikovat validovaný import")
            }
            installed = true
            val images = imageNames.map { File(finalDir, it) }

            try {
                // Transakce + merge s existujici radkou: re-import stejneho archivu driv upsertoval
                // cerstvou MangaEntity s defaulty - tise to smazalo userRating/readingStatus/
                // trackerIds/isFavorite/readerDirectionOverride/readingTimeMs/addedAt, u kapitoly
                // read/lastPageRead (audit DB-8). Merge zachova vsechna uzivatelska pole a
                // aktualizuje jen importovana (titul, obalku, stranky).
                db.withTransaction {
                    val existingManga = mangaDao.getById(mangaId)
                    mangaDao.upsert(
                        existingManga?.copy(
                            title = mangaTitle,
                            coverUrl = "file://${images.first().absolutePath}",
                            inLibrary = true,
                        ) ?: MangaEntity(
                            id = mangaId,
                            sourceId = "local",
                            url = sanitized,
                            title = mangaTitle,
                            coverUrl = "file://${images.first().absolutePath}",
                            description = null,
                            status = null,
                            inLibrary = true,
                            addedAt = System.currentTimeMillis(),
                        )
                    )
                    val existingChapter = chapterDao.getById(chapterId)
                    chapterDao.upsertAll(
                        listOf(
                            existingChapter?.copy(
                                dateUpload = System.currentTimeMillis(),
                                downloadStatus = DownloadStatus.DOWNLOADED,
                                localPath = finalDir.absolutePath,
                                pageCount = images.size,
                            ) ?: ChapterEntity(
                                id = chapterId,
                                mangaId = mangaId,
                                sourceId = "local",
                                url = "",
                                name = "Lokální soubor",
                                chapterNumber = 1f,
                                dateUpload = System.currentTimeMillis(),
                                downloadStatus = DownloadStatus.DOWNLOADED,
                                localPath = finalDir.absolutePath,
                                pageCount = images.size,
                            )
                        )
                    )
                }
            } catch (e: Exception) {
                // DB commit se nekonal - nepublikovany obsah uklidit a ponechat puvodni import
                // v DB i na disku beze zmeny.
                finalDir.deleteRecursively()
                throw e
            }

            cleanupManagedImportArtifacts(localRoot, sanitized, finalDir)
            chapterId
        } catch (e: Exception) {
            if (!installed) stagingDir.deleteRecursively()
            throw e
        }
    }

    private fun newImportDir(localRoot: File, sanitized: String): File {
        val prefix = generationPrefix(sanitized)
        repeat(100) {
            val candidate = File(
                localRoot,
                "$prefix${System.currentTimeMillis().toString(36)}-${UUID.randomUUID().toString().take(8)}",
            )
            if (!candidate.exists()) return candidate
        }
        throw IOException("Nepodařilo se vyhradit unikátní složku pro import")
    }

    /** `.importing-*` je interní nedokončený staging; po crashi ho lze bezpečně zahodit. */
    private fun cleanupStaleStagingDirs(localRoot: File) {
        localRoot.listFiles().orEmpty().forEach { candidate ->
            if (!candidate.isDirectory || !candidate.name.startsWith(".importing-") || java.nio.file.Files.isSymbolicLink(candidate.toPath())) return@forEach
            runCatching { candidate.deleteRecursively() }
        }
    }

    /**
     * `~` sanitizace zakazuje, takže oddělovač je jednoznačný i když samotný název obsahuje
     * pomlčky. Krátký hash brání kolizi úklidu s podobným názvem jiného titulu.
     */
    private fun generationPrefix(sanitized: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(sanitized.toByteArray(Charsets.UTF_8))
        val hash = digest.joinToString("") { "%02x".format(it) }.take(12)
        return "$sanitized~$hash--"
    }

    /**
     * Úklid po commitu smí zasáhnout jen přímé adresáře `files/local` vytvořené tímto
     * importerem pro stejný titul: legacy `files/local/<sanitized>` nebo verzované
     * `<sanitized>~<hash>--<generace>`. Záloha/restore může obsahovat poškozenou nebo cizí cestu;
     * proto se vůbec nečte `localPath` jako autorita pro mazání. Osiřelé generace po crashi
     * mezi rename a DB commitem se uklidí při nejbližším úspěšném reimportu.
     */
    private fun cleanupManagedImportArtifacts(localRoot: File, sanitized: String, keepDir: File) {
        val keepCanonical = runCatching { keepDir.canonicalFile }.getOrNull() ?: return
        localRoot.listFiles().orEmpty().forEach { candidate ->
            val managedName = candidate.name == sanitized || candidate.name.startsWith(generationPrefix(sanitized))
            if (!managedName || !candidate.isDirectory || java.nio.file.Files.isSymbolicLink(candidate.toPath())) return@forEach
            if (runCatching { candidate.canonicalFile }.getOrNull() == keepCanonical) return@forEach
            // Úklid je best-effort: import už je úspěšně commitnutý a selhání smazání
            // nesmí znehodnotit nový import.
            runCatching { candidate.deleteRecursively() }
        }
    }

    private fun validateExtractedImages(images: List<File>) {
        images.forEach { file ->
            if (!file.isFile || file.length() <= 0L) {
                throw IOException("Archiv obsahuje prázdný nebo nečitelný obrázek (${file.name})")
            }
            if (!hasSupportedImageHeader(file)) {
                throw IOException("Archiv obsahuje soubor, který není podporovaný obrázek (${file.name})")
            }
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, options)
            if (options.outWidth <= 0 || options.outHeight <= 0) {
                throw IOException("Archiv obsahuje poškozený nebo nečitelný obrázek (${file.name})")
            }
            if (options.outWidth > MAX_IMAGE_DIMENSION || options.outHeight > MAX_IMAGE_DIMENSION) {
                throw IOException("Obrázek ${file.name} má nepřípustně velké rozměry")
            }
            val pixels = options.outWidth.toLong() * options.outHeight.toLong()
            if (pixels > MAX_IMAGE_PIXELS) {
                throw IOException("Obrázek ${file.name} překračuje bezpečný limit pixelů")
            }
        }
    }

    private fun hasSupportedImageHeader(file: File): Boolean {
        val header = ByteArray(16)
        val length = file.inputStream().use { input ->
            var count = 0
            while (count < header.size) {
                val read = input.read(header, count, header.size - count)
                if (read < 0) break
                count += read
            }
            count
        }

        fun matches(vararg values: Int): Boolean {
            if (length < values.size) return false
            return values.indices.all { header[it] == values[it].toByte() }
        }

        fun asciiAt(offset: Int, text: String): Boolean {
            if (length < offset + text.length) return false
            return text.indices.all { header[offset + it] == text[it].code.toByte() }
        }

        return when (file.extension.lowercase()) {
            "png" -> matches(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            "jpg", "jpeg" -> matches(0xFF, 0xD8, 0xFF)
            "gif" -> asciiAt(0, "GIF8")
            "bmp" -> asciiAt(0, "BM")
            "webp" -> asciiAt(0, "RIFF") && asciiAt(8, "WEBP")
            "avif" -> asciiAt(4, "ftyp") && (asciiAt(8, "avif") || asciiAt(8, "avis"))
            else -> false
        }
    }

    private fun resolveFilename(uri: Uri): String? {
        context.contentResolver.query(
            uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) return cursor.getString(idx)
            }
        }
        return uri.lastPathSegment
    }
}

/** Rozbalí pouze obrazkove soubory do noveho prazdneho staging adresare. Nic nemaze;
 * nebezpecne cesty se odmitnou a duplicitni basename dostane jednoznacne interni jmeno. */
internal fun extractImagesFromZip(
    input: InputStream,
    outputDir: File,
    imageExtensions: Set<String>,
    maxEntries: Int,
    maxTotalBytes: Long,
    maxSingleImageBytes: Long,
): List<File> {
    if (outputDir.exists() && outputDir.listFiles()?.isNotEmpty() == true) {
        throw IOException("Staging adresář pro import není prázdný")
    }
    if (!outputDir.exists() && !outputDir.mkdirs()) {
        throw IOException("Nepodařilo se vytvořit staging adresář pro import")
    }
    val canonicalRoot = outputDir.canonicalFile
    val images = mutableListOf<File>()
    val usedNames = mutableSetOf<String>()
    var totalBytes = 0L
    var entryCount = 0

    ZipInputStream(input).use { zip ->
        var entry = zip.nextEntry
        while (entry != null) {
            entryCount++
            if (entryCount > maxEntries) error("Archiv obsahuje příliš mnoho souborů")
            val name = entry.name ?: throw IOException("Archiv obsahuje položku bez názvu")
            val segments = validateZipEntryPath(name)
            val flatName = segments.lastOrNull()
            val ext = flatName?.substringAfterLast('.', "")?.lowercase().orEmpty()
            val remainingTotal = maxTotalBytes - totalBytes
            if (remainingTotal <= 0L) throw IOException("Archiv překračuje limit velikosti (možná zip bomba)")
            if (!entry.isDirectory && flatName != null && ext in imageExtensions) {
                if (flatName.isBlank() || flatName == "." || flatName == "..") {
                    throw IOException("Archiv obsahuje nebezpečný název obrázku")
                }
                val uniqueName = uniqueOutputFileName(flatName, usedNames)
                val outFile = File(outputDir, uniqueName)
                if (outFile.canonicalFile.parentFile != canonicalRoot || outFile.exists()) {
                    throw IOException("Archiv se pokouší zapsat mimo spravovaný staging adresář")
                }
                outFile.outputStream().buffered().use { out ->
                    totalBytes += zip.copyToWithLimit(out, minOf(maxSingleImageBytes, remainingTotal))
                }
                images.add(outFile)
            } else {
                // Neobrazove polozky se neukladaji, ale presto se musi rozbalit a zapocitat
                // do celkoveho limitu. Jinak by zip bomba schovana v TXT/metadata polozce
                // (a potencialne i v directory entry s daty) obesla ochranu jen proto, ze se
                // nikdy nedostane na disk.
                totalBytes += zip.copyToWithLimit(DiscardingOutputStream, remainingTotal)
            }
            zip.closeEntry()
            entry = zip.nextEntry
        }
    }
    return images
}

/** Vrátí normalizované segmenty ZIP cesty; absolutní a traversal cesty zamítne jako celek. */
internal fun validateZipEntryPath(name: String): List<String> {
    if (name.any { it.code == 0 }) throw IOException("Archiv obsahuje neplatný název položky")
    val normalized = name.replace('\\', '/')
    val windowsDrive = normalized.length >= 2 && normalized[1] == ':' && normalized[0].isLetter()
    if (normalized.startsWith("/") || windowsDrive) {
        throw IOException("Archiv obsahuje absolutní cestu")
    }
    val segments = normalized.split('/').filter { it.isNotEmpty() }
    if (segments.any { it == ".." }) {
        throw IOException("Archiv obsahuje traversal cestu")
    }
    return segments.filter { it != "." }
}

private fun uniqueOutputFileName(flatName: String, usedNames: MutableSet<String>): String {
    val cleanName = flatName.map { if (it.code < 32) '_' else it }.joinToString("")
    val dot = cleanName.lastIndexOf('.')
    val base = if (dot > 0) cleanName.substring(0, dot) else cleanName
    val ext = if (dot > 0) cleanName.substring(dot) else ""
    var candidate = cleanName
    var suffix = 2
    while (!usedNames.add(candidate.lowercase())) {
        candidate = "$base~$suffix$ext"
        suffix++
    }
    return candidate
}

/** True jen pro cestu skutecně uvnitř spravovaného rootu (canonical, ne jen textový prefix). */
internal fun isPathInsideRoot(root: File, candidate: File): Boolean = try {
    val rootPath = root.canonicalFile.toPath()
    val candidatePath = candidate.canonicalFile.toPath()
    candidatePath != rootPath && candidatePath.startsWith(rootPath)
} catch (_: Exception) {
    false
}

private object DiscardingOutputStream : java.io.OutputStream() {
    override fun write(b: Int) = Unit
    override fun write(b: ByteArray, off: Int, len: Int) = Unit
}

/** Jako `InputStream.copyTo`, ale hodi [java.io.IOException], kdyz zapsana data prekroci
 * `limit` - obycejny `copyTo` by rozbalil libovolne velky (i podvrzeny) obsah bez omezeni.
 * Top-level `internal`, ne `private` clenska metoda - aby slo otestovat primo bez
 * Android/Context runtime (viz [LocalMangaImporterTest]). */
internal fun java.io.InputStream.copyToWithLimit(out: java.io.OutputStream, limit: Long): Long {
    val buffer = ByteArray(8192)
    var copied = 0L
    while (true) {
        val n = read(buffer)
        if (n < 0) break
        copied += n
        if (copied > limit) throw java.io.IOException("Archiv překračuje limit velikosti (možná zip bomba)")
        out.write(buffer, 0, n)
    }
    return copied
}
