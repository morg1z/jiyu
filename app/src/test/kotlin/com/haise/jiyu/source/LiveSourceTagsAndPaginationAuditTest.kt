package com.haise.jiyu.source

import com.haise.jiyu.util.isHttpNotFound
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Cílený živý audit tagů, žánrů a stránkování napříč VŠEMI registrovanými aktivními zdroji.
 *
 * Spouští se pouze s `-Djiyu.live=true` (volitelně `-Djiyu.live.filter=<prefix_nebo_csv>`).
 * Na rozdíl od obecného smoke testu detailně měří:
 *  - `getPopular(1)` a `getPopular(2)` (duplicity / prázdná strana 2)
 *  - `latest` vs `popular` (když `supportsSortOrder = true`)
 *  - `getAvailableTags()` (počet tagů, latence, prvních 5 tagů)
 *  - filtrování podle 1. tagu i populárního/středního tagu (strana 1 I strana 2!),
 *    včetně správného mapování `FilterTag.kind == "tag"` vs `genres`
 *
 * Výstup zapisuje do `build/reports/live-tags-pagination.json` a `build/reports/live-tags-pagination.md`.
 */
class LiveSourceTagsAndPaginationAuditTest {

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(35, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private fun filterFor(tag: FilterTag): MangaFilter =
        if (tag.kind == "tag") MangaFilter(tags = listOf(tag.id))
        else MangaFilter(genres = listOf(tag.id))

    private fun pickSecondTag(tags: List<FilterTag>): FilterTag? {
        if (tags.size < 2) return null
        val preferred = listOf("action", "romance", "fantasy", "comedy", "drama", "full color", "big breasts")
        val byLabel = tags.drop(1).firstOrNull { t ->
            preferred.any { p -> t.label.contains(p, ignoreCase = true) }
        }
        return byLabel ?: tags[tags.size / 2]
    }

    @Test
    fun `live audit of tags and pagination across all active sources`() {
        assumeTrue("spouští se jen s -Djiyu.live=true", System.getProperty("jiyu.live") == "true")

        val filterProp = System.getProperty("jiyu.live.filter").orEmpty().trim()
        val exactIds = if (filterProp.contains(",")) filterProp.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet() else null
        val all = LiveSourceHarness.buildAllRegisteredSources(client)
            .map { it.source }
            .filter { !it.isBroken }
            .filter { src ->
                when {
                    exactIds != null -> src.id in exactIds
                    filterProp.isNotEmpty() -> src.id.startsWith(filterProp)
                    else -> true
                }
            }

        val gate = Semaphore(8)
        val rows = runBlocking {
            all.map { src ->
                async(Dispatchers.IO) { gate.withPermit { auditSource(src) } }
            }.awaitAll()
        }.sortedWith(compareBy({ it.optString("severity") != "BROKEN" }, { it.optString("severity") != "WARN" }, { it.optString("id") }))

        val reportDir = File("build/reports").apply { mkdirs() }
        val jsonOut = File(reportDir, "live-tags-pagination.json")
        jsonOut.writeText(JSONArray(rows).toString(2))

        val md = buildString {
            appendLine("# Live Audit: Tags & Pagination (${rows.size} active sources)")
            appendLine()
            val counts = rows.groupingBy { it.optString("severity") }.eachCount().toSortedMap()
            appendLine("Summary: " + counts.entries.joinToString(", ") { "${it.key}=${it.value}" })
            appendLine()
            appendLine("| Sev | Source | Engine | pop1 | pop2 | lat | tags | t1 (p1/p2) | t2 (p1/p2) | Issues |")
            appendLine("|---|---|---|---:|---:|---|---:|---|---|---|")
            for (r in rows) {
                val issues = r.optJSONArray("issues")?.let { arr ->
                    (0 until arr.length()).joinToString("; ") { arr.optString(it) }
                }.orEmpty().replace("|", "/")
                appendLine(
                    "| ${r.optString("severity")} | `${r.optString("id")}` | ${r.optString("engine")} | " +
                        "${r.opt("pop1")} | ${r.opt("pop2")} | ${r.optString("latest")} | " +
                        "${r.opt("tagsCount")} | ${r.optString("tag1Summary")} | ${r.optString("tag2Summary")} | ${issues.take(180)} |",
                )
            }
        }
        val mdOut = File(reportDir, "live-tags-pagination.md")
        mdOut.writeText(md)
        println(md)
    }

    private suspend fun auditSource(src: MangaSource): JSONObject {
        val obj = JSONObject()
        val issues = mutableListOf<String>()
        obj.put("id", src.id)
        obj.put("name", src.name)
        obj.put("engine", src.javaClass.simpleName)
        obj.put("supportsTagFilter", src.supportsTagFilter)
        obj.put("supportsSortOrder", src.supportsSortOrder)

        try {
            withTimeout(75_000) {
                val pop1 = try {
                    src.getPopular(1)
                } catch (e: Throwable) {
                    val cf = LiveSourceHarness.isCloudflare(e)
                    obj.put("severity", if (cf) "CF" else "BROKEN")
                    obj.put("pop1", -1)
                    issues += "pop1: ${e.javaClass.simpleName}: ${e.message?.take(80)}"
                    obj.put("issues", JSONArray(issues))
                    return@withTimeout
                }
                obj.put("pop1", pop1.size)
                if (pop1.isEmpty()) {
                    obj.put("severity", "BROKEN")
                    issues += "pop1 empty"
                    obj.put("issues", JSONArray(issues))
                    return@withTimeout
                }

                val pop1Urls = pop1.map { it.url }
                val pop1Set = pop1Urls.toSet()

                delay(120)
                val pop2Result = runCatching { src.getPopular(2) }
                val pop2 = pop2Result.getOrElse { err ->
                    if (err.isHttpNotFound()) emptyList()
                    else {
                        issues += "pop2 err: ${err.javaClass.simpleName}: ${err.message?.take(60)}"
                        null
                    }
                }
                if (pop2 != null) {
                    val newOnP2 = pop2.count { it.url !in pop1Set }
                    obj.put("pop2", "$newOnP2/${pop2.size}")
                    if (pop2.isNotEmpty() && newOnP2 == 0) issues += "pop2 == pop1"
                    else if (pop2.isEmpty() && pop1.size >= 12) issues += "pop2 empty (pop1=${pop1.size})"
                } else {
                    obj.put("pop2", "ERR")
                }

                if (src.supportsSortOrder) {
                    delay(120)
                    val lat = runCatching { src.getPopular(1, MangaFilter(sortBy = "latest")) }.getOrNull()
                    if (lat == null) {
                        obj.put("latest", "ERR")
                    } else if (lat.isEmpty()) {
                        obj.put("latest", "0")
                        issues += "latest empty"
                    } else if (lat.map { it.url } == pop1Urls) {
                        obj.put("latest", "=pop")
                        issues += "latest == popular"
                    } else {
                        obj.put("latest", "${lat.size}")
                    }
                } else {
                    obj.put("latest", "-")
                }

                if (src.supportsTagFilter) {
                    delay(120)
                    val t0 = System.currentTimeMillis()
                    val tags = runCatching { src.getAvailableTags() }
                        .onFailure { issues += "tags err: ${it.javaClass.simpleName}: ${it.message?.take(60)}" }
                        .getOrNull()
                    obj.put("tagsMs", System.currentTimeMillis() - t0)
                    if (tags == null) {
                        obj.put("tagsCount", -1)
                    } else {
                        obj.put("tagsCount", tags.size)
                        obj.put("sampleTags", JSONArray(tags.take(5).map { "${it.label} [${it.id}]" }))
                        if (tags.isEmpty()) {
                            issues += "getAvailableTags empty"
                        } else {
                            val pop2Urls = pop2?.map { it.url }.orEmpty()
                            val t1 = tags.first()
                            obj.put("tag1Summary", probeTag(src, t1, pop1Urls, pop2Urls, "tag1", issues))
                            val t2 = pickSecondTag(tags)
                            if (t2 != null) {
                                delay(120)
                                obj.put("tag2Summary", probeTag(src, t2, pop1Urls, pop2Urls, "tag2", issues))
                            }
                        }
                    }
                } else {
                    obj.put("tagsCount", "-")
                }

                val severity = when {
                    issues.any { it.startsWith("pop1") || it.startsWith("tags err") || it.startsWith("getAvailableTags empty") || it.contains("identický") || it.contains("= 0") || it.contains("pop2 == pop1") } -> "BROKEN"
                    issues.isNotEmpty() -> "WARN"
                    else -> "OK"
                }
                obj.put("severity", severity)
                obj.put("issues", JSONArray(issues))
            }
        } catch (e: Throwable) {
            obj.put("severity", if (LiveSourceHarness.isCloudflare(e)) "CF" else "BROKEN")
            issues += "timeout/err: ${e.javaClass.simpleName}: ${e.message?.take(80)}"
            obj.put("issues", JSONArray(issues))
        }
        return obj
    }

    private suspend fun probeTag(
        src: MangaSource,
        tag: FilterTag,
        pop1Urls: List<String>,
        pop2Urls: List<String>,
        slot: String,
        issues: MutableList<String>,
    ): String {
        val filter = filterFor(tag)
        val p1 = runCatching { src.getPopular(1, filter) }
            .onFailure { issues += "$slot '${tag.label}' p1 err: ${it.javaClass.simpleName}: ${it.message?.take(50)}" }
            .getOrNull() ?: return "${tag.label}:ERR"
        if (p1.isEmpty()) {
            issues += "$slot '${tag.label}' = 0"
            return "${tag.label}:0"
        }
        val sameAsPop1 = p1.map { it.url } == pop1Urls
        if (p1.size <= 3 && pop1Urls.size >= 10) issues += "$slot '${tag.label}' jen ${p1.size} děl"

        var p2Label = "-"
        var p2Urls: List<String>? = null
        if (p1.size >= 8) {
            delay(120)
            val p1Set = p1.map { it.url }.toSet()
            val p2Result = runCatching { src.getPopular(2, filter) }
            val p2 = p2Result.getOrElse { err ->
                if (err.isHttpNotFound()) emptyList()
                else {
                    issues += "$slot '${tag.label}' p2 err: ${err.javaClass.simpleName}"
                    null
                }
            }
            if (p2 != null) {
                p2Urls = p2.map { it.url }
                val newP2 = p2.count { it.url !in p1Set }
                p2Label = "$newP2/${p2.size}"
                if (p2.isNotEmpty() && newP2 == 0) issues += "$slot '${tag.label}' p2 == p1"
            } else {
                p2Label = "ERR"
            }
        }
        // Na Action-dominantních webech může top-30 Action shodou okolností odpovídat top-30 popular,
        // ale strana 2 se liší; jako nefunkční filtr hlásíme jen shodu i na straně 2 (nebo bez strany 2).
        if (sameAsPop1 && (p2Urls == null || pop2Urls.isEmpty() || p2Urls == pop2Urls)) {
            issues += "$slot '${tag.label}' identický s popular"
        }
        return "${tag.label.take(18)}:${p1.size}/$p2Label"
    }
}
