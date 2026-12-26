package com.haise.jiyu.source.demonicscans

import com.haise.jiyu.util.resolveSourceUrl
import com.haise.jiyu.source.SourceHttp
import com.haise.jiyu.util.rethrowIfControl
import com.haise.jiyu.source.bodyOrThrow

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import coil.Coil
import coil.annotation.ExperimentalCoilApi
import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.Page
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.FilterTag
import com.haise.jiyu.source.TagListCache
import com.haise.jiyu.util.ImageDecodeGuards
import com.haise.jiyu.util.TallImageSlicer
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Náhrada za mrtvou doménu "Demon Scans" (demonscans.net - DNS už nerozresolvuje
 * vůbec, doména zanikla). Tohle je JINÝ tým/branding ("Manga Demon" / demonicscans.org),
 * ne přímý nástupce - jen podobně znějící jméno. Vlastní (ne Madara) šablona webu:
 * seznamy i detail jsou plně server-side renderované HTML (žádné nutné AJAX volání),
 * kapitoly taky - `<img class="imgholder">` s přímou URL na CDN, bez potřeby Refereru.
 *
 * `/chaptered.php?manga={id}&chapter={n}` dělá jen 302 redirect na skutečnou čtecí
 * stránku `/title/{slug}/chapter/{n}/1` - necháváme na tom, že OkHttpClient
 * (viz AppModule.kt) sleduje redirecty defaultně, takže stačí posílat tenhle
 * jednodušší odkaz a nemusíme si sami skládat slug.
 */
@Singleton
class DemonicScansSource internal constructor(
    private val client: OkHttpClient,
    private val context: Context,
    private val diskCacheReader: (String) -> ByteArray?,
    private val diskCacheWriter: (String, ByteArray) -> Unit,
    private val sliceRenderer: (bytes: ByteArray, width: Int, ranges: List<IntRange>, outDir: File, prefix: String) -> List<File>?,
) : MangaSource {

    @Inject
    constructor(
        client: OkHttpClient,
        @ApplicationContext context: Context,
    ) : this(
        client = client,
        context = context,
        diskCacheReader = { url -> readCoilDiskCacheBytes(context, url) },
        diskCacheWriter = { url, bytes -> writeCoilDiskCacheBytes(context, url, bytes) },
        sliceRenderer = ::renderSlicesWithRegionDecoder,
    )

    override val id = "demonicscans"
    override val name = "DemonicScans"
    override val contentType = "MANHWA"
    override val homepageUrl get() = base
    override val supportsTagFilter = true
    private val base = "https://demonicscans.org"

    private val tagListCache = TagListCache()

    private fun get(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    /**
     * /advanced.php filtruje jen podle POST tela - GET query parametry na stejne
     * ceste web pri zpracovani ignoruje (overeno zive, "?genres[]=1" vraci
     * identicky nefiltrovany katalog jako bez parametru). Strankovani
     * filtrovaneho vysledku ale jde pres GET "?list=N" na stejne URL (kombinace
     * POST tela s genres[]/status/orderby + GET stranky - overeno zive, stranka
     * 2 vraci jine tituly nez stranka 1 filtrovaneho vysledku).
     */
    private fun postAdvancedSearch(page: Int, genres: List<String>, sortBy: String, status: String? = null): String {
        val url = if (page > 1) "$base/advanced.php?list=$page" else "$base/advanced.php"
        val formBuilder = FormBody.Builder()
        genres.forEach { formBuilder.add("genres[]", it) }
        formBuilder.add("status", status?.takeIf { it in ADVANCED_STATUSES } ?: "all")
        formBuilder.add("orderby", if (sortBy == "latest") "ID DESC" else "VIEWS DESC")
        formBuilder.add("submit", "Search")
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .post(formBuilder.build())
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    /** Karty na filtrovanem /advanced.php maji jinou strukturu (div.advanced-element) nez translationlist/lastupdates. */
    private fun parseAdvancedCards(html: String): List<SManga> {
        val doc = Jsoup.parse(html)
        return doc.select("div.advanced-element a[href^=/manga/]").mapNotNull { a ->
            val href = a.attr("href")
            val title = a.attr("title").ifBlank { a.text() }.trim()
            if (title.isBlank()) return@mapNotNull null
            val cover = a.selectFirst("img")?.attr("src")
            SManga(sourceId = id, url = href, title = title, coverUrl = cover, contentType = contentType)
        }.distinctBy { it.url }
    }

    // JIYU-64: backend aplikuje vsechny vybrane polozky rozmeru najednou (overeno v sestaveni URL/query)
    override val supportsMultiSelectFilters: Boolean get() = true

    override suspend fun getAvailableTags(): List<FilterTag> = withContext(Dispatchers.IO) {
        tagListCache.get()?.let { return@withContext it }
        val tags = try {
            val doc = Jsoup.parse(get("$base/advanced.php"))
            doc.select("li:has(input.genrespick)").mapNotNull { li ->
                val input = li.selectFirst("input.genrespick") ?: return@mapNotNull null
                val value = input.attr("value").ifBlank { return@mapNotNull null }
                val label = li.text().replace(' ', ' ').trim().ifBlank { return@mapNotNull null }
                FilterTag(id = value, label = label)
            }
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
        tagListCache.put(tags)
        tags
    }

    /** Karty v seznamech (translationlist.php/lastupdates.php) mají shodnou strukturu. */
    private fun parseCards(html: String): List<SManga> {
        val doc = Jsoup.parse(html)
        return doc.select("#updates-container > div.updates-element").mapNotNull { card ->
            val a = card.selectFirst("h2 a[href^=/manga/]") ?: return@mapNotNull null
            val href = a.attr("href")
            val title = a.attr("title").ifBlank { a.text() }.trim()
            if (title.isBlank()) return@mapNotNull null
            val cover = card.selectFirst(".thumb img")?.attr("src")
            SManga(sourceId = id, url = href, title = title, coverUrl = cover, contentType = contentType)
        }.distinctBy { it.url }
    }

    /**
     * Žádná dedikovaná "populární" stránka - "Populární" tab proto mapujeme na
     * translationlist.php (kompletní katalog jejich vlastních překladů, nejbližší
     * ekvivalent "výchozího procházení"), "Nejnovější" na lastupdates.php (feed
     * aktualizací kapitol, odpovídá skutečnému významu "latest").
     */
    // /advanced.php status select nabizi jen ongoing/completed (a "all") - hiatus web nema.
    override val supportsStatusFilter: Boolean get() = true
    override val availableStatuses: List<String> get() = listOf("ongoing", "completed")

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        if (filter.genres.isNotEmpty() || filter.status != null) {
            return@withContext parseAdvancedCards(postAdvancedSearch(page, filter.genres, filter.sortBy, filter.status))
        }
        val path = if (filter.sortBy == "latest") "lastupdates.php" else "translationlist.php"
        val query = if (page > 1) "?list=$page" else ""
        parseCards(get("$base/$path$query"))
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        // /advanced.php nema textove pole pro nazev - kdyz je vybrany zanr ci stav,
        // chovame se stejne jako vzorovy MadaraSource ("Vzor B") a prepneme na
        // filtrovany archiv misto textoveho hledani (web kombinaci nenabizi).
        if (filter.genres.isNotEmpty() || filter.status != null) {
            return@withContext parseAdvancedCards(postAdvancedSearch(page, filter.genres, filter.sortBy, filter.status))
        }
        // /search.php nemá stránkování (je to živý autocomplete endpoint) - druhá a
        // další stránka by jen zopakovala stejný výsledek, radši ukončit scrollování.
        if (page > 1) return@withContext emptyList()
        val q = URLEncoder.encode(query, "UTF-8")
        val doc = Jsoup.parse(get("$base/search.php?manga=$q"))
        doc.select("a[href^=/manga/]").mapNotNull { a ->
            val href = a.attr("href")
            val title = a.selectFirst(".seach-right > div")?.text()?.trim()
                ?: a.selectFirst("img")?.attr("title")?.trim()
                ?: return@mapNotNull null
            if (title.isBlank()) return@mapNotNull null
            val cover = a.selectFirst("img")?.attr("src")
            SManga(sourceId = id, url = href, title = title, coverUrl = cover, contentType = contentType)
        }.distinctBy { it.url }
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        val doc = Jsoup.parse(get(resolveSourceUrl(base, manga.url)))
        val genres = doc.select(".genres-list li").map { it.text().trim() }.filter { it.isNotBlank() }

        var author: String? = null
        var status: String? = null
        doc.select("#manga-info-stats > div.flex.flex-row").forEach { row ->
            val cells = row.select("li")
            when (cells.getOrNull(0)?.text()?.trim()) {
                "Author" -> author = cells.getOrNull(1)?.text()?.trim()?.takeIf { it.isNotBlank() }
                "Status" -> status = cells.getOrNull(1)?.text()?.trim()
            }
        }
        val normalizedStatus = when {
            status.equals("Ongoing", ignoreCase = true) -> "Ongoing"
            status.equals("Completed", ignoreCase = true) -> "Completed"
            else -> status
        }

        manga.copy(
            title = doc.selectFirst("h1.big-fat-titles")?.text()?.trim() ?: manga.title,
            coverUrl = doc.selectFirst("#manga-page img")?.attr("src") ?: manga.coverUrl,
            genres = genres,
            author = author,
            status = normalizedStatus,
        )
    }

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        val doc = Jsoup.parse(get(resolveSourceUrl(base, manga.url)))
        doc.select("#chapters-list a.chplinks").mapNotNull { a ->
            val href = a.attr("href")
            val num = Regex("""chapter=(\d+(?:\.\d+)?)""").find(href)?.groupValues?.get(1)?.toFloatOrNull()
                ?: return@mapNotNull null
            val name = a.ownText().trim().ifBlank { "Chapter ${num.toChapterLabel()}" }
            val dateText = a.selectFirst("span")?.text()?.trim().orEmpty()
            SChapter(
                sourceId = id,
                mangaUrl = manga.url,
                url = href,
                name = name,
                chapterNumber = num,
                dateUpload = parseDate(dateText),
            )
        }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        val doc = Jsoup.parse(get(resolveSourceUrl(base, chapter.url)))
        val rawUrls = doc.select("img.imgholder").mapNotNull { img ->
            val src = img.attr("src")
            // Bug fix - puvodne se povolovaly jen obrazky z "demoniclibs.com" (allowlist
            // jedne konkretni CDN domeny), ta uz ale neni to, odkud web skutecne servíruje
            // obrazky (overeno zive - aktualne demonicscans.org/readermc.org) - allowlist
            // tak vyfiltroval UPLNE VSECHNY obrazky, ne jen reklamni banner, kvuli cemuz
            // getPageList vzdy vratil prazdno ("kapitolu se nepodarilo nacist"). Misto
            // povolovani jedne domeny se ted vyluci jen znamy reklamni vzor - odolnejsi
            // vuci budoucim zmenam CDN.
            if (src.isBlank() || src.contains("free_ads") || src.contains("/ads/")) return@mapNotNull null
            src
        }
        // Paralelně v dávkách po 4 (vzor ComicHubFreeSource): sliceIfNeeded stahuje
        // obrázek kvůli kontrole výšky; sekvenční průchod zdržoval otevření čtečky o sekundy.
        val sliced = coroutineScope {
            val acc = mutableListOf<Page>()
            for (batch in rawUrls.withIndex().chunked(4)) {
                batch.map { (pageIndex, url) ->
                    async { sliceIfNeeded(chapter, pageIndex, url) }
                }.awaitAll().forEach { acc += it }
            }
            acc
        }
        sliced.mapIndexed { i, p -> p.copy(index = i) }
    }

    /**
     * DemonicScans servíruje jednu "stránku" jako jeden souvislý obrázek, který může být
     * extrémně vysoký (pozorováno 720x11400 px u "Somebody Stop the Pope" kap. 90) - to
     * přesahuje maximální rozměr GPU textury na spoustě zařízení, takže se Compose Image
     * nevykreslí vůbec, potichu, bez chybové hlášky (černá plocha - viz issue report).
     *
     * Audit SRC-07 + SRC-12:
     * - Běžné (≤4000 px) stránky se už nestahují dvakrát: nejdřív se zkontroluje Coil disk
     *   cache, při missu se posílá `Range: bytes=0-65535` hlavičkový probe (stačí na rozměry
     *   PNG/WebP/JPEG/GIF bez plného downloadu). Pokud server `Range` ignoruje a vrátí `200`,
     *   stažené bajty se rovnou zapíšou do Coil disk cache, takže je čtečka přečte bez druhého
     *   síťového požadavku.
     * - Cache řezů používá SHA-256 klíč kapitoly i URL stránky (žádné 32-bit kolize `hashCode`),
     *   atomické `.tmp -> rename` zápisy + manifest s přesným počtem řezů (přerušený zápis se
     *   detekuje a přegeneruje) a LRU strop počtu uložených kapitol.
     */
    private fun sliceIfNeeded(chapter: SChapter, pageIndex: Int, url: String): List<Page> {
        val original = Page(index = pageIndex, url = url, imageUrl = url)
        val rootDir = File(context.cacheDir, SLICE_CACHE_DIR)
        val chapterKey = sha256Hex(chapter.url)
        val urlKey = sha256Hex(url).take(16)
        val cacheDir = File(rootDir, chapterKey)
        val pagePrefix = "${pageIndex}_$urlKey"

        // 1) Manifestem ověřený cache hit pro už rozřezanou vysokou stránku.
        readValidatedSlices(cacheDir, pagePrefix)?.let { files ->
            cacheDir.setLastModified(System.currentTimeMillis())
            return files.map { f -> Page(index = 0, url = f.absolutePath, imageUrl = "file://${f.absolutePath}") }
        }

        // 2) Pokud už obrázek leží v Coil disk cache, zkontrolujeme rozměry bez sítě.
        val cachedBytes = runCatching { diskCacheReader(url) }.getOrNull()
        if (cachedBytes != null) {
            val dims = extractDimensions(cachedBytes) ?: return listOf(original)
            if (dims.second <= MAX_SLICE_HEIGHT) return listOf(original)
            return sliceBytesAndCache(cachedBytes, dims.first, dims.second, rootDir, cacheDir, pagePrefix, original)
        }

        // 3) Hlavičkový Range probe: u normálních stránek šetří ~85-95 % přenosu oproti plnému downloadu.
        var fullBytes: ByteArray? = null
        var knownDims: Pair<Int, Int>? = null
        try {
            val probeReq = Request.Builder().url(url)
                .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
                .header("Range", "bytes=0-${HEADER_PROBE_BYTES - 1}")
                .build()
            client.newCall(probeReq).execute().use { resp ->
                if (!resp.isSuccessful) return listOf(original)
                val body = resp.body ?: return listOf(original)
                if (resp.code == 206) {
                    val prefix = ImageDecodeGuards.readBoundedBytes(body, HEADER_PROBE_BYTES.toLong())
                    val dims = extractDimensions(prefix)
                    if (dims != null) {
                        if (dims.second <= MAX_SLICE_HEIGHT) return listOf(original)
                        knownDims = dims
                    }
                    // Vysoký obrázek (nebo hlavička přesahuje 64 KiB) -> potřebujeme plné bajty.
                } else {
                    // Server Range ignoroval (200 OK) - tělo už drží celý obrázek, nic nezahodíme.
                    val downloaded = ImageDecodeGuards.readBoundedBytes(body)
                    val dims = extractDimensions(downloaded) ?: return listOf(original)
                    if (dims.second <= MAX_SLICE_HEIGHT) {
                        runCatching { diskCacheWriter(url, downloaded) }
                        return listOf(original)
                    }
                    fullBytes = downloaded
                    knownDims = dims
                }
            }
        } catch (e: Exception) {
            e.rethrowIfControl()
            return listOf(original)
        }

        // 4) Plný download pouze když probe potvrdil >MAX_SLICE_HEIGHT nebo hlavička nebyla v prvních 64 KiB.
        val bytes = fullBytes ?: try {
            val req = Request.Builder().url(url)
                .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return listOf(original)
                val body = resp.body ?: return listOf(original)
                ImageDecodeGuards.readBoundedBytes(body)
            }
        } catch (e: Exception) {
            e.rethrowIfControl()
            return listOf(original)
        }

        val dims = knownDims ?: extractDimensions(bytes) ?: return listOf(original)
        if (dims.second <= MAX_SLICE_HEIGHT) {
            runCatching { diskCacheWriter(url, bytes) }
            return listOf(original)
        }
        return sliceBytesAndCache(bytes, dims.first, dims.second, rootDir, cacheDir, pagePrefix, original)
    }

    private fun sliceBytesAndCache(
        bytes: ByteArray,
        width: Int,
        height: Int,
        rootDir: File,
        cacheDir: File,
        pagePrefix: String,
        original: Page,
    ): List<Page> {
        val slices = TallImageSlicer.computeSlices(height = height, maxSliceHeight = MAX_SLICE_HEIGHT)
        if (slices.size <= 1) return listOf(original)

        cacheDir.mkdirs()
        val files = try {
            sliceRenderer(bytes, width, slices, cacheDir, pagePrefix)
        } catch (e: Exception) {
            e.rethrowIfControl()
            null
        } ?: return listOf(original)

        if (files.size != slices.size || files.any { !it.isFile || it.length() <= 0L }) {
            files.forEach { it.delete() }
            return listOf(original)
        }

        if (!writeManifestAtomically(cacheDir, pagePrefix, files)) {
            files.forEach { it.delete() }
            return listOf(original)
        }
        pruneSliceCache(rootDir)
        return files.map { f -> Page(index = 0, url = f.absolutePath, imageUrl = "file://${f.absolutePath}") }
    }

    private fun extractDimensions(bytes: ByteArray): Pair<Int, Int>? {
        ImageDecodeGuards.parseImageDimensions(bytes)?.let { (w, h) ->
            if (w > 0 && h > 0) return w to h
        }
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth > 0 && bounds.outHeight > 0) bounds.outWidth to bounds.outHeight else null
        }.getOrNull()
    }

    private fun readValidatedSlices(cacheDir: File, pagePrefix: String): List<File>? {
        val manifest = File(cacheDir, "$pagePrefix.manifest")
        if (!manifest.isFile) return null
        val lines = runCatching { manifest.readLines() }.getOrNull() ?: return null
        if (lines.size < 2 || lines[0] != MANIFEST_VERSION) {
            cleanupBrokenPageCache(cacheDir, pagePrefix, manifest)
            return null
        }
        val expectedCount = lines[1].toIntOrNull() ?: run {
            cleanupBrokenPageCache(cacheDir, pagePrefix, manifest)
            return null
        }
        val fileNames = lines.drop(2)
        if (expectedCount <= 0 || fileNames.size != expectedCount) {
            cleanupBrokenPageCache(cacheDir, pagePrefix, manifest)
            return null
        }
        val files = fileNames.map { name ->
            // Ochrana proti path traversal v poškozeném manifestu.
            if (name.contains('/') || name.contains('\\') || name.isBlank()) {
                cleanupBrokenPageCache(cacheDir, pagePrefix, manifest)
                return null
            }
            File(cacheDir, name)
        }
        if (files.any { !it.isFile || it.length() <= 0L }) {
            cleanupBrokenPageCache(cacheDir, pagePrefix, manifest)
            return null
        }
        return files
    }

    private fun cleanupBrokenPageCache(cacheDir: File, pagePrefix: String, manifest: File) {
        manifest.delete()
        cacheDir.listFiles { f -> f.name.startsWith("${pagePrefix}_") }?.forEach { it.delete() }
    }

    private fun writeManifestAtomically(cacheDir: File, pagePrefix: String, files: List<File>): Boolean {
        val manifest = File(cacheDir, "$pagePrefix.manifest")
        val tmp = File(cacheDir, "$pagePrefix.manifest.${System.nanoTime()}.tmp")
        return try {
            tmp.writeText(buildString {
                append(MANIFEST_VERSION).append('\n')
                append(files.size).append('\n')
                files.forEach { append(it.name).append('\n') }
            })
            if (!tmp.renameTo(manifest)) {
                manifest.delete()
                tmp.renameTo(manifest)
            } else {
                true
            }
        } catch (_: Exception) {
            tmp.delete()
            false
        }
    }

    private fun pruneSliceCache(rootDir: File) {
        val dirs = rootDir.listFiles()?.filter { it.isDirectory } ?: return
        if (dirs.size <= MAX_CACHED_CHAPTER_DIRS) return
        dirs.sortedBy { it.lastModified() }
            .take(dirs.size - MAX_CACHED_CHAPTER_DIRS)
            .forEach { it.deleteRecursively() }
    }

    private fun Float.toChapterLabel(): String =
        if (this == this.toInt().toFloat()) this.toInt().toString() else this.toString()

    private fun parseDate(text: String): Long = try {
        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).parse(text)?.time ?: 0L
    } catch (e: Exception) { e.rethrowIfControl(); 0L }

    companion object {
        /** Bezpečný strop - běžný minimální GL_MAX_TEXTURE_SIZE napříč zařízeními je 4096. */
        internal const val MAX_SLICE_HEIGHT = 4000
        private const val HEADER_PROBE_BYTES = 64 * 1024
        private const val SLICE_CACHE_DIR = "demonicscans_slices"
        private const val MANIFEST_VERSION = "v1"
        private const val MAX_CACHED_CHAPTER_DIRS = 24

        // Hodnoty status= v POST tele /advanced.php (select na webu nabizi all/ongoing/completed).
        private val ADVANCED_STATUSES = setOf("ongoing", "completed")

        internal fun sha256Hex(input: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(input.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        @OptIn(ExperimentalCoilApi::class)
        private fun readCoilDiskCacheBytes(context: Context, url: String): ByteArray? = runCatching {
            val diskCache = Coil.imageLoader(context).diskCache ?: return null
            diskCache.openSnapshot(url)?.use { snap ->
                val file = snap.data.toFile()
                if (file.isFile && file.length() in 1L..ImageDecodeGuards.MAX_COMPRESSED_IMAGE_BYTES) {
                    file.readBytes()
                } else {
                    null
                }
            }
        }.getOrNull()

        @OptIn(ExperimentalCoilApi::class)
        private fun writeCoilDiskCacheBytes(context: Context, url: String, bytes: ByteArray) {
            runCatching {
                val diskCache = Coil.imageLoader(context).diskCache ?: return
                val editor = diskCache.openEditor(url) ?: return
                try {
                    diskCache.fileSystem.write(editor.data) { write(bytes) }
                    editor.commit()
                } catch (_: Exception) {
                    editor.abort()
                }
            }
        }

        private fun renderSlicesWithRegionDecoder(
            bytes: ByteArray,
            width: Int,
            ranges: List<IntRange>,
            outDir: File,
            prefix: String,
        ): List<File>? {
            @Suppress("DEPRECATION")
            val decoder = try {
                BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false)
            } catch (e: Exception) {
                e.rethrowIfControl()
                null
            } ?: return null

            val created = mutableListOf<File>()
            return try {
                ranges.forEachIndexed { sliceIndex, range ->
                    val rect = Rect(0, range.first, width, range.last + 1)
                    val bitmap = decoder.decodeRegion(rect, null) ?: run {
                        created.forEach { it.delete() }
                        return null
                    }
                    val file = File(outDir, "${prefix}_$sliceIndex.jpg")
                    val tmp = File(outDir, "${prefix}_$sliceIndex.${System.nanoTime()}.tmp")
                    try {
                        FileOutputStream(tmp).use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out) }
                    } finally {
                        bitmap.recycle()
                    }
                    if (!tmp.renameTo(file)) {
                        file.delete()
                        if (!tmp.renameTo(file)) {
                            tmp.delete()
                            created.forEach { it.delete() }
                            return null
                        }
                    }
                    created += file
                }
                created
            } catch (e: Exception) {
                e.rethrowIfControl()
                created.forEach { it.delete() }
                null
            } finally {
                decoder.recycle()
            }
        }
    }
}
