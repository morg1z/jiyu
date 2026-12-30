package com.haise.jiyu.local

import android.content.Context
import android.net.Uri
import com.haise.jiyu.util.NaturalSortComparator
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.Locale
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/**
 * In-place reader for CBZ/ZIP comic archives backed by SAF `content://` URIs
 * (or local `File` paths in tests) without extracting the entire archive to `filesDir/local/`.
 *
 * Uses `/proc/self/fd/<fd>` + `ZipFile` for fast random access when the provider returns a
 * seekable descriptor, and falls back to streaming `ZipInputStream` for non-seekable streams.
 */
object InPlaceCbzReader {

    const val CBZ_URI_PREFIX = "cbzuri::"
    const val CBZ_PAGE_SCHEME = "cbzpage"

    private const val MAX_ENTRIES = 5000
    internal const val MAX_SINGLE_IMAGE_BYTES = 100L * 1024 * 1024

    val IMAGE_EXTENSIONS: Set<String> = setOf("jpg", "jpeg", "png", "gif", "webp", "avif", "bmp")

    private val CHAPTER_NUMBER_PATTERNS = listOf(
        Regex("""(?i)\b(?:ch(?:apter)?|kap(?:itola)?|ep(?:isode)?)\.?\s*(\d+(?:[.,]\d+)?)"""),
        Regex("""(?i)#\s*(\d+(?:[.,]\d+)?)"""),
        Regex("""(?i)(?:^|[^0-9])(\d+(?:[.,]\d+)?)\s*(?:\.[a-z0-9]+)?$"""),
        Regex("""(\d+(?:[.,]\d+)?)"""),
    )

    fun isSafeEntryName(entryName: String): Boolean {
        if (entryName.isBlank() || entryName.contains('\u0000')) return false
        if (entryName.startsWith("/") || entryName.startsWith("\\")) return false
        val segments = entryName.replace('\\', '/').split('/')
        return segments.none { it == ".." }
    }

    fun isSupportedImageName(name: String): Boolean {
        val base = name.substringAfterLast('/').substringAfterLast('\\')
        if (base.startsWith(".") || base.contains(".tmp")) return false
        val ext = base.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext in IMAGE_EXTENSIONS
    }

    fun buildCbzPageUri(archiveUri: String, entryName: String): String {
        val encArchive = Uri.encode(archiveUri)
        val encName = Uri.encode(entryName)
        return "$CBZ_PAGE_SCHEME://entry?archive=$encArchive&name=$encName"
    }

    /** Returns `(archiveUri, entryName)` if valid and safe, else `null`. */
    fun parseCbzPageUri(rawUri: String): Pair<String, String>? {
        if (!rawUri.startsWith("$CBZ_PAGE_SCHEME://")) return null
        val uri = runCatching { Uri.parse(rawUri) }.getOrNull() ?: return null
        if (uri.scheme != CBZ_PAGE_SCHEME) return null
        val archive = uri.getQueryParameter("archive")?.takeIf { it.isNotBlank() } ?: return null
        val name = uri.getQueryParameter("name")?.takeIf { isSafeEntryName(it) && isSupportedImageName(it) } ?: return null
        return archive to name
    }

    fun extractChapterNumberFromName(name: String, fallbackIndex: Int): Float {
        val withoutExt = name.substringBeforeLast('.', name)
            // Strip resolution/year markers in brackets/parens if other text exists.
            .replace(Regex("""\[[^\]]*]"""), " ")
            .trim()
        for (pattern in CHAPTER_NUMBER_PATTERNS) {
            val match = pattern.find(withoutExt) ?: continue
            val parsed = match.groupValues[1].replace(',', '.').toFloatOrNull()
            if (parsed != null && parsed >= 0f && parsed < 100_000f) return parsed
        }
        return (fallbackIndex + 1).toFloat()
    }

    fun listArchiveImageEntries(file: File): List<String> {
        ZipFile(file).use { zip ->
            val names = mutableListOf<String>()
            val entries = zip.entries()
            while (entries.hasMoreElements() && names.size < MAX_ENTRIES) {
                val entry = entries.nextElement()
                if (entry.isDirectory) continue
                val n = entry.name ?: continue
                if (!isSafeEntryName(n) || !isSupportedImageName(n)) continue
                if (entry.size > MAX_SINGLE_IMAGE_BYTES) continue
                names += n
            }
            return names.sortedWith(NaturalSortComparator)
        }
    }

    fun readArchiveEntryBytes(file: File, entryName: String): ByteArray? {
        if (!isSafeEntryName(entryName)) return null
        ZipFile(file).use { zip ->
            val entry = zip.getEntry(entryName) ?: return null
            if (entry.isDirectory || entry.size > MAX_SINGLE_IMAGE_BYTES) return null
            zip.getInputStream(entry).use { return readCappedBytes(it, MAX_SINGLE_IMAGE_BYTES) }
        }
    }

    fun listArchiveImageEntries(context: Context, archiveUri: Uri): List<String> {
        // Fast seekable path via /proc/self/fd/<fd>
        runCatching {
            context.contentResolver.openFileDescriptor(archiveUri, "r")?.use { pfd ->
                val fdPath = File("/proc/self/fd/${pfd.fd}")
                if (fdPath.exists()) {
                    return listArchiveImageEntries(fdPath)
                }
            }
        }
        // Streaming ZipInputStream fallback for non-seekable SAF providers
        val names = mutableListOf<String>()
        context.contentResolver.openInputStream(archiveUri)?.use { raw ->
            ZipInputStream(raw.buffered()).use { zis ->
                var count = 0
                while (count < MAX_ENTRIES) {
                    val entry = zis.nextEntry ?: break
                    count++
                    if (!entry.isDirectory) {
                        val n = entry.name ?: ""
                        if (isSafeEntryName(n) && isSupportedImageName(n)) {
                            names += n
                        }
                    }
                    zis.closeEntry()
                }
            }
        }
        return names.sortedWith(NaturalSortComparator)
    }

    fun readArchiveEntryBytes(context: Context, archiveUri: Uri, entryName: String): ByteArray? {
        if (!isSafeEntryName(entryName)) return null
        // Fast seekable path via /proc/self/fd/<fd>
        val fdResult = runCatching {
            context.contentResolver.openFileDescriptor(archiveUri, "r")?.use { pfd ->
                val fdPath = File("/proc/self/fd/${pfd.fd}")
                if (fdPath.exists()) readArchiveEntryBytes(fdPath, entryName) else null
            }
        }.getOrNull()
        if (fdResult != null) return fdResult

        // Streaming ZipInputStream fallback for non-seekable SAF providers
        return context.contentResolver.openInputStream(archiveUri)?.use { raw ->
            ZipInputStream(raw.buffered()).use { zis ->
                var count = 0
                while (count < MAX_ENTRIES) {
                    val entry = zis.nextEntry ?: break
                    count++
                    if (!entry.isDirectory && entry.name == entryName) {
                        return@use readCappedBytes(zis, MAX_SINGLE_IMAGE_BYTES)
                    }
                    zis.closeEntry()
                }
                null
            }
        }
    }

    internal fun readCappedBytes(input: InputStream, maxBytes: Long): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buf)
            if (read < 0) break
            total += read
            if (total > maxBytes) return null
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }
}
