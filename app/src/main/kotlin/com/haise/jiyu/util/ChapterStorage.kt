package com.haise.jiyu.util

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import com.haise.jiyu.util.report

/**
 * Abstrahuje úložiště stažených kapitol - buď obyčejný File path (výchozí,
 * app-private úložiště), nebo SAF content:// URI (uživatelem vybraná složka
 * v Nastavení -> "Složka stahování", může mířit i na lokálně synchronizovanou
 * cloudovou složku). Všechna volající místa (reader, download manager, mazání)
 * jedou přes tuhle třídu, aby nemusela řešit rozdíl mezi oběma variantami.
 */
object ChapterStorage {

    internal enum class ManagedStorageKind { DOWNLOAD, LOCAL_IMPORT }

    private fun isSaf(path: String) = path.startsWith("content://")

    internal fun managedStorageKind(context: Context, path: String): ManagedStorageKind? {
        if (path.isBlank() || isSaf(path)) return null
        val candidate = try {
            File(path).absoluteFile.toPath().normalize().toFile()
        } catch (_: Exception) {
            return null
        }
        if (!candidate.isAbsolute) return null
        return managedFileKindInRoot(File(context.filesDir, "downloads"), candidate, ManagedStorageKind.DOWNLOAD)
            ?: managedFileKindInRoot(File(context.filesDir, "local"), candidate, ManagedStorageKind.LOCAL_IMPORT)
    }

    private fun managedFileKindInRoot(root: File, candidate: File, kind: ManagedStorageKind): ManagedStorageKind? {
        return try {
            val rawRoot = root.absoluteFile.toPath().normalize()
            val rawCandidate = candidate.absoluteFile.toPath().normalize()
            if (rawCandidate == rawRoot || !rawCandidate.startsWith(rawRoot)) return null

            val canonicalRoot = root.canonicalFile.toPath()
            val canonicalCandidate = candidate.canonicalFile.toPath()
            if (canonicalCandidate == canonicalRoot || !canonicalCandidate.startsWith(canonicalRoot)) return null
            if (containsSymlinkBelowRoot(rawRoot, rawCandidate)) return null
            if (candidate.exists() && !candidate.isDirectory) return null

            val relative = canonicalRoot.relativize(canonicalCandidate).map { it.toString() }
            val validShape = when (kind) {
                ManagedStorageKind.DOWNLOAD -> isManagedDownloadRelativePath(relative)
                ManagedStorageKind.LOCAL_IMPORT -> relative.size == 1
            }
            if (validShape) kind else null
        } catch (_: Exception) {
            null
        }
    }

    private fun containsSymlinkBelowRoot(root: java.nio.file.Path, candidate: java.nio.file.Path): Boolean {
        var current: java.nio.file.Path? = candidate
        while (current != null && current != root) {
            if (Files.isSymbolicLink(current)) return true
            current = current.parent
        }
        return false
    }

    internal fun isManagedDownloadRelativePath(relativeSegments: List<String>): Boolean =
        relativeSegments.size in 2..3 || relativeSegments.joinToString("/").contains("::")

    internal fun relativeSafPathSegments(treeDocumentId: String, documentId: String): List<String>? {
        val tree = treeDocumentId.trimEnd('/')
        if (tree.isBlank() || documentId.isBlank()) return null
        if (documentId == tree) return emptyList()
        val relative = when {
            tree.endsWith(":") && documentId.startsWith(tree) -> documentId.removePrefix(tree)
            documentId.startsWith("$tree/") -> documentId.removePrefix("$tree/")
            else -> return null
        }
        val segments = relative.split('/').filter { it.isNotEmpty() }
        if (segments.any { it == "." || it == ".." }) return null
        return segments
    }

    private fun isManagedSafChapterPath(context: Context, path: String): Boolean {
        return try {
            val uri = Uri.parse(path)
            if (!DocumentsContract.isTreeUri(uri)) return false
            val treeDocumentId = DocumentsContract.getTreeDocumentId(uri)
            val documentId = DocumentsContract.getDocumentId(uri)
            val relative = relativeSafPathSegments(treeDocumentId, documentId) ?: return false
            if (!isManagedDownloadRelativePath(relative)) return false
            DocumentFile.fromTreeUri(context, uri)?.let {
                DocumentsContract.getDocumentId(it.uri) == documentId && it.exists() && it.isDirectory
            } == true
        } catch (_: Exception) {
            false
        }
    }

    fun isManagedStoragePath(context: Context, path: String): Boolean {
        if (path.isBlank()) return false
        return if (isSaf(path)) {
            isManagedSafChapterPath(context, path)
        } else {
            managedStorageKind(context, path) != null
        }
    }

    fun isLocalImportPath(context: Context, path: String?): Boolean =
        path != null && managedStorageKind(context, path) == ManagedStorageKind.LOCAL_IMPORT

    fun isProtectedLocalImport(context: Context, sourceId: String, path: String?): Boolean =
        sourceId == "local" || isLocalImportPath(context, path)

    /**
     * Očistí název mangy/kapitoly na bezpečný název souboru/složky - dřív se stažená
     * kapitola pojmenovávala podle "sourceId::URL adresy kapitoly", což je nečitelné a
     * navíc na Windows (kam si uživatel stažené kapitoly chce zkopírovat, viz uživatelský
     * dotaz) rovnou nefunkční jméno souboru (URL obsahuje ':' a '/'). Zakázané znaky
     * (Windows je přísnější než Android/Linux, sjednocujeme na jeho pravidla, ať název
     * funguje všude) se nahradí mezerou, ne smažou - jinak by se slova bez mezery kolem
     * zakázaného znaku slepila dohromady.
     */
    private fun sanitizeFileName(name: String): String {
        val cleaned = name.replace(Regex("[\\\\/:*?\"<>|]"), " ").trim().take(120)
        return cleaned.ifBlank { "bez_nazvu" }
    }

    /**
     * Číslo kapitoly zarovnané nulami zleva, aby se soubory/složky v obyčejném průzkumníku
     * řadily ve správném pořadí čtení, ne abecedně ("Kapitola 10" před "Kapitola 2").
     * [Locale.ROOT] je tu záměrně - `String.format`/Kotlin `.format()` bez explicitního
     * locale používá SYSTÉMOVÝ locale telefonu, který u desetinné čárky/tečky není vždy
     * anglický (např. čeština má desetinnou ČÁRKU) - bez tohohle by "10.5" na některých
     * telefonech vyšlo jako "10,5", nekonzistentní jméno souboru napříč zařízeními.
     */
    private fun formattedChapterNumber(chapterNumber: Float): String =
        if (chapterNumber == chapterNumber.toLong().toFloat()) String.format(java.util.Locale.ROOT, "%04d", chapterNumber.toLong())
        else String.format(java.util.Locale.ROOT, "%06.1f", chapterNumber)

    /** "0001 - Název kapitoly" (nebo jen číslo, pokud kapitola nemá vlastní název odlišný od čísla) - viz [sanitizeFileName]/[formattedChapterNumber]. */
    fun chapterFolderName(chapterNumber: Float, chapterName: String): String {
        val num = formattedChapterNumber(chapterNumber)
        val cleanName = sanitizeFileName(chapterName)
        return if (cleanName.isBlank() || cleanName == "bez_nazvu") num else "$num - $cleanName"
    }

    /** Krátký deterministický suffix pro disambiguaci složky kapitoly - viz [createChapterDir]. */
    private fun shortHash(s: String): String {
        val md = java.security.MessageDigest.getInstance("MD5")
        return md.digest(s.toByteArray(Charsets.UTF_8)).take(3).joinToString("") { "%02x".format(it) }
    }

    /**
     * Jméno segmentu složky kapitoly v [createChapterDir]: čitelné [chapterFolderName]
     * + suffix `~hash` z [uniqueKey], pokud je k dispozici. Bez hashe dvě různé kapitoly
     * se stejným číslem+JMÉNEM (stejnojmenné tituly z různých zdrojů, skupinové varianty
     * stejného čísla na mirroru jako comick.art, re-uploady) sdílely jednu složku:
     * pageExists pak přeskočil stránky cizí kapitoly jako "už stažené" (stažená kapitola
     * ukazovala cizí obrázky) a smazání jedné smazalo soubory pod druhou (ghost download).
     * Hash je deterministický - přerušené stahování resumuje do STEJNÉ složky.
     */
    internal fun chapterDirSegment(chapterFolderName: String, uniqueKey: String?): String =
        if (uniqueKey != null) "$chapterFolderName ~${shortHash(uniqueKey)}" else chapterFolderName

    /** Vytvoří (případně dohledá již existující) vnořenou složku zdroj/manga/kapitola a vrátí její "localPath" (File path nebo content URI). */
    fun createChapterDir(context: Context, downloadFolderUri: String?, sourceId: String, mangaFolderName: String, chapterFolderName: String, uniqueKey: String? = null): String {
        val safeSource = sanitizeFileName(sourceId)
        val safeMangaFolder = sanitizeFileName(mangaFolderName)
        val chapterSegment = chapterDirSegment(chapterFolderName, uniqueKey)
        if (downloadFolderUri != null) {
            var current: DocumentFile? = DocumentFile.fromTreeUri(context, Uri.parse(downloadFolderUri))
            for (segment in listOf(safeSource, safeMangaFolder, chapterSegment)) {
                // Složka pro mangu se mezi jednotlivými kapitolami opakuje (stahování víc
                // kapitol téže mangy) - findFile/reuse, ne vytvořit duplicitní "One Piece (1)".
                val existing = current?.findFile(segment)?.takeIf { it.isDirectory }
                current = existing ?: current?.createDirectory(segment)
            }
            if (current != null) return current.uri.toString()
            // Uzivatelem zvolená SAF složka je nedostupná (odvolané oprávnění, odpojená
            // SD karta, provider mrtvý) - NESMÍ se tiše přejít na interní storage
            // (stránky by skončily jinde, než uživatel nastavil, a "staženo" by bylo
            // falešné - audit #36). IOException = přechodná chyba s retry v download workeru.
            throw java.io.IOException("Vybraná složka pro stahování není dostupná (odvolané oprávnění nebo odpojené úložiště)")
        }
        val dir = File(context.filesDir, "downloads/$safeSource/$safeMangaFolder/$chapterSegment")
        dir.mkdirs()
        return dir.absolutePath
    }

    /**
     * Zapíše jednu stránku na disk. Vrací `false`, pokud zápis v SAF režimu tiše selže
     * (DocumentFile/openOutputStream může vrátit null bez vyhození výjimky - typicky
     * plná/odpojená cílová složka, zrušené oprávnění k URI) - volající (viz
     * [com.haise.jiyu.download.ChapterDownloadWorker]) na `false` reaguje jako na chybu
     * stahování, místo aby kapitolu omylem označil za kompletně staženou s chybějící
     * stránkou. Plain-`File` větev `false` nikdy nevrací - `writeBytes` při selhání sama
     * vyhodí výjimku, která propadne stejnou cestou výš.
     *
     * Zapisuje se nejdřív pod dočasným jménem (`"$fileName.tmp"`) a až po ÚPLNÉM zápisu se
     * přejmenuje na finální jméno - kdyby proces zemřel (zabit systémem/OOM) uprostřed
     * zápisu, zůstal by jen osiřelý `.tmp`, ne torzo pod finálním jménem, které by
     * [pageExists] (jen `length() > 0`) tiše bral jako kompletně stažené a napořád
     * přeskočil (nahlášený bug).
     */
    fun writePage(context: Context, dirPath: String, fileName: String, bytes: ByteArray): Boolean =
        writePage(context, dirPath, fileName) { it.write(bytes) }

    /**
     * Streamovací varianta [writePage] - HTTP/download cesta ji používá, aby celá stránka
     * neležela v jednom `ByteArray` (velké webtoon stripy × paralelní stahování = OOM
     * riziko na ~6 GB zařízeních, audit #40).
     */
    fun writePage(context: Context, dirPath: String, fileName: String, write: (java.io.OutputStream) -> Unit): Boolean {
        val tempName = "$fileName.tmp"
        if (isSaf(dirPath)) {
            val dir = DocumentFile.fromTreeUri(context, Uri.parse(dirPath)) ?: return false
            val mime = when (fileName.substringAfterLast('.', "").lowercase()) {
                "png" -> "image/png"
                "webp" -> "image/webp"
                "gif" -> "image/gif"
                else -> "image/jpeg"
            }
            // Osirele .tmp z minulych prerusenych pokusu smazat predem - vcetne duplikatu
            // "fileName.tmp (1)" z drivejsich crashu, ktere by se jinak kupily donekonecna
            // a listPageUrls je driv mohlo vydat za stranky (audit).
            dir.listFiles().forEach { f ->
                val n = f.name ?: return@forEach
                if (n == tempName || n.startsWith(tempName)) f.delete()
            }
            val tempFile = dir.createFile(mime, tempName) ?: return false
            val written = context.contentResolver.openOutputStream(tempFile.uri)?.use(write) != null
            if (!written) {
                tempFile.delete()
                return false
            }
            // renameTo muze na nekterych SAF providerich vratit true, ale jmeno zmanipulovat
            // (napr. pridat "(1)" pri kolizi) - [pageExists] hleda presne `fileName`, takze
            // overit vysledne jmeno, jinak by se stranka "ztratila" (audit #36).
            if (!tempFile.renameTo(fileName)) return false
            return dir.findFile(fileName) != null
        } else {
            // Osirely .tmp z predchoziho crashnuteho zapisu uklidit - v plain-File vetvi
            // se ho driv nic nemazalo a lezel ve slozce navzdy (audit #36).
            val tempFile = File(dirPath, tempName)
            if (tempFile.exists()) tempFile.delete()
            tempFile.outputStream().use(write)
            return tempFile.renameTo(File(dirPath, fileName))
        }
    }

    /** Už staženo z předchozího (přerušeného) pokusu - viz skip-already-downloaded logika ve worker page loopu. */
    fun pageExists(context: Context, dirPath: String, fileName: String): Boolean {
        return try {
            if (isSaf(dirPath)) {
                val file = DocumentFile.fromTreeUri(context, Uri.parse(dirPath))?.findFile(fileName)
                file != null && file.exists() && file.length() > 0
            } else {
                val file = File(dirPath, fileName)
                file.exists() && file.length() > 0
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Rychlý předletový kanárek PŘED stahováním - u plain-`File` úložiště ověří volné místo
     * na cílovém filesystému, u SAF (může mířit i na synchronizovanou cloudovou složku,
     * u které volné místo nejde spolehlivě zjistit) se vždy vrátí `true` a spoléhá se na
     * ENOSPC detekci v [com.haise.jiyu.download.ChapterDownloadWorker] až při samotném zápisu.
     */
    fun hasEnoughFreeSpace(dirPath: String, minFreeBytes: Long = MIN_FREE_BYTES_FOR_DOWNLOAD): Boolean {
        if (isSaf(dirPath)) return true
        return try {
            File(dirPath).usableSpace >= minFreeBytes
        } catch (_: Exception) {
            true
        }
    }

    private const val MIN_FREE_BYTES_FOR_DOWNLOAD = 20L * 1024 * 1024

    /** Seřazený seznam URL/URI stránek pro čtečku - Coil umí načíst jak file://, tak content://.
     * `.tmp` (viz [writePage] - dočasný název před dokončením zápisu) se vždy vyřadí, i kdyby
     * nějaký osiřelý zůstal ležet z přerušeného pokusu před touhle opravou. */
    fun listPageUrls(context: Context, dirPath: String): List<String> {
        // In-place CBZ/ZIP archive referenced via SAF URI (no extraction copy to filesDir/local).
        if (dirPath.startsWith(com.haise.jiyu.local.InPlaceCbzReader.CBZ_URI_PREFIX)) {
            val archiveUri = dirPath.removePrefix(com.haise.jiyu.local.InPlaceCbzReader.CBZ_URI_PREFIX)
            return runCatching {
                com.haise.jiyu.local.InPlaceCbzReader.listArchiveImageEntries(context, Uri.parse(archiveUri))
                    .map { entry -> com.haise.jiyu.local.InPlaceCbzReader.buildCbzPageUri(archiveUri, entry) }
            }.getOrDefault(emptyList())
        }
        // JIYU-10: natural sort - lokalni importy si drzi puvodni nepadded nazvy z archivu
        // (1.jpg, 10.jpg, 2.jpg by lexikalni sort rozbil). .cbz se vyraďuje v obou rezimech,
        // protoze archiv je od JIYU-08 konzistentne uvnitr slozky kapitoly.
        return if (isSaf(dirPath)) {
            DocumentFile.fromTreeUri(context, Uri.parse(dirPath))
                ?.listFiles()
                ?.filter { doc ->
                    doc.isFile && doc.name?.let { com.haise.jiyu.local.InPlaceCbzReader.isSupportedImageName(it) } == true
                }
                ?.sortedWith(compareBy(NaturalSortComparator) { it.name ?: "" })
                ?.map { it.uri.toString() }
                ?: emptyList()
        } else {
            File(dirPath).listFiles()
                ?.filter { it.isFile && !it.name.endsWith(".cbz") && !it.name.contains(".tmp") }
                ?.sortedWith(compareBy(NaturalSortComparator) { it.name })
                ?.map { "file://${it.absolutePath}" }
                ?: emptyList()
        }
    }

    /**
     * Vytvoří .cbz archiv se všemi stránkami kapitoly pod čitelným jménem [cbzBaseName] (bez přípony).
     *
     * JIYU-07/08: archiv lezi UVNITR slozky kapitoly v obou rezimech (SAF ani nemuze zapisovat
     * do rodice - tree URI je az na urovni kapitoly). Tim je vyresena kolize jmen strukturalne:
     * kazda kapitola ma vlastni namespace, takze dve ruzne kapitoly nikdy neprepisou cizi archiv,
     * i kdyby se jejich sanitizovane nazvy shodovaly. Existujici archiv se pred zapisem smaze -
     * jde o regeneraci odvozeného artefaktu teze kapitoly, ne o ztratu dat. Stranky se bali
     * v natural sort poradi, aby externi ctecky dodrzely poradi cteni.
     */
    fun createCbz(context: Context, dirPath: String, cbzBaseName: String) {
        val safeName = sanitizeFileName(cbzBaseName)
        if (isSaf(dirPath)) {
            val dir = DocumentFile.fromTreeUri(context, Uri.parse(dirPath)) ?: return
            // Deterministicka regenerace: SAF provideri se u duplicitnich jmen chovaji ruzne
            // (nekteri tise vytvori "name (1).cbz", jini prepisi) - existujici archiv smazeme
            // explicitne, at je vysledek vsude stejny.
            dir.listFiles()
                .filter { it.name == "$safeName.cbz" }
                .forEach { it.delete() }
            val cbzFile = dir.createFile("application/vnd.comicbook+zip", "$safeName.cbz") ?: return
            context.contentResolver.openOutputStream(cbzFile.uri)?.use { out ->
                ZipOutputStream(BufferedOutputStream(out)).use { zip ->
                    dir.listFiles()
                        .filter { it.uri != cbzFile.uri && it.name?.endsWith(".cbz") != true && it.name?.contains(".tmp") != true }
                        .sortedWith(compareBy(NaturalSortComparator) { it.name ?: "" })
                        .forEach { child ->
                            zip.putNextEntry(ZipEntry(child.name ?: "page"))
                            context.contentResolver.openInputStream(child.uri)?.use { it.copyTo(zip) }
                            zip.closeEntry()
                        }
                }
            }
        } else {
            val chapterDir = File(dirPath)
            val cbzFile = File(chapterDir, "$safeName.cbz")
            if (cbzFile.exists()) cbzFile.delete()
            ZipOutputStream(BufferedOutputStream(FileOutputStream(cbzFile))).use { zip ->
                chapterDir.listFiles()
                    ?.filter { it.isFile && !it.name.endsWith(".cbz") && !it.name.contains(".tmp") }
                    ?.sortedWith(compareBy(NaturalSortComparator) { it.name })
                    ?.forEach { file ->
                        zip.putNextEntry(ZipEntry(file.name))
                        file.inputStream().use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
            }
        }
    }

    /** Velikost stažené kapitoly v bajtech - pro File i SAF. */
    fun sizeBytes(context: Context, dirPath: String): Long {
        return try {
            if (isSaf(dirPath)) {
                DocumentFile.fromTreeUri(context, Uri.parse(dirPath))
                    ?.listFiles()
                    ?.sumOf { it.length() }
                    ?: 0L
            } else {
                File(dirPath).walkTopDown().filter { it.isFile }.sumOf { it.length() }
            }
        } catch (_: Exception) { 0L }
    }

    // DocumentFile.listFiles() vrací i při selhání dotazu prázdné pole. To není
    // důkaz, že složka neobsahuje archiv. Neúplný výpis musí ponechat práci v žurnálu.
    internal fun listDeletionTargets(context: Context, dir: Uri): List<Pair<Uri, String>>? {
        val id = DocumentsContract.getDocumentId(dir)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(dir, id)
        val columns = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        return context.contentResolver.query(children, columns, null, null, null)?.use { cursor ->
            if (cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING) ||
                cursor.extras.containsKey(DocumentsContract.EXTRA_ERROR)
            ) return null
            val result = mutableListOf<Pair<Uri, String>>()
            while (cursor.moveToNext()) {
                val child = cursor.getString(0) ?: return null
                val name = cursor.getString(1)?.takeIf { it.isNotBlank() } ?: return null
                val type = cursor.getString(2) ?: return null
                if (type == DocumentsContract.Document.MIME_TYPE_DIR || relativeSafPathSegments(id, child)?.size != 1) return null
                result += DocumentsContract.buildDocumentUriUsingTree(dir, child) to name
            }
            result
        }
    }

    /**
     * Smaze obsah stazene kapitoly. JIYU-08: .cbz archivy se ZACHOVAVAJI - vznikaji jen pri
     * explicitne zapnute volbe saveAsCbz, takze jsou to uzivatelsky zamyslene artefakty,
     * ne interni cache. Mazani downloadu je primarni nastroj pro uvolneni mista, ale prepsani
     * archivu, o ktery uzivatel explicitne pozadal, by byla ticha ztrata dat. Kdo chce misto
     * zpet i za cenu archivu, smaze je ve spravci souboru - jsou videt ve slozce kapitoly.
     */
    fun deleteRecursively(context: Context, dirPath: String): Boolean {
        if (!isManagedStoragePath(context, dirPath)) {
            IllegalStateException("Odmítnuto mazání cesty mimo spravované úložiště kapitol").report("storage:unsafeDeleteBlocked")
            return false
        }
        return try {
            if (isSaf(dirPath)) {
                val dir = Uri.parse(dirPath)
                val entries = listDeletionTargets(context, dir) ?: return false
                for ((child, name) in entries) {
                    if (name.endsWith(".cbz", ignoreCase = true)) continue
                    if (!DocumentsContract.deleteDocument(context.contentResolver, child)) return false
                }
                val remaining = listDeletionTargets(context, dir) ?: return false
                if (remaining.isEmpty()) DocumentsContract.deleteDocument(context.contentResolver, dir)
                else remaining.all { (_, name) -> name.endsWith(".cbz", ignoreCase = true) }
            } else {
                val root = File(dirPath)
                if (!root.exists()) return true
                var ok = true
                root.walkBottomUp().onEnter { dir ->
                    val allowed = !Files.isSymbolicLink(dir.toPath())
                    if (!allowed) ok = false
                    allowed
                }.onFail { _, _ -> ok = false }.forEach { f ->
                    if (f.isFile && f.name.endsWith(".cbz", ignoreCase = true)) return@forEach
                    // Slozky se mazej jen kdyz zbyly prazdne - slozka obsahujici zachovany
                    // .cbz zustane stát (a s ni cela cesta k ni).
                    if (f.isDirectory && (f.listFiles()?.isNotEmpty() == true)) return@forEach
                    if (!f.delete() && f.exists()) ok = false
                }
                ok
            }
        } catch (e: Exception) {
            e.report("storage:deleteChapterFiles")
            false
        }
    }
}
