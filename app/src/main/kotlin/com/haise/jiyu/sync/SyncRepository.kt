package com.haise.jiyu.sync

import com.haise.jiyu.auth.AuthRepository
import com.haise.jiyu.data.db.ChapterSyncPushProjection
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.data.db.entity.effectiveLibraryStateChangedAt
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.settings.SettingsRepository
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.exceptions.NotFoundRestException
import io.github.jan.supabase.postgrest.from
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.postgrest.query.Columns
import io.github.jan.supabase.postgrest.query.Order
import io.github.jan.supabase.postgrest.rpc
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Maximální povolený předstih hodin oproti aktuálnímu/serverovému času (5 minut, audit DATA-17).
 * Zápisy z budoucnosti nad touto hranicí se na serveru ořezávají na serverový čas a klient
 * nevalidní budoucí razítka z cizích/starších řádků karanténuje, aby rozbité hodiny jednoho
 * zařízení nemohly natrvalo zablokovat LWW na ostatních zařízeních.
 */
internal const val MAX_SYNC_FUTURE_SKEW_MS = 5L * 60L * 1000L

/**
 * Ochrana proti záporným a budoucím časovým razítkům (audit DATA-17): záporné časy nuluje a
 * časy dál než [MAX_SYNC_FUTURE_SKEW_MS] v budoucnosti ořízne na [referenceNowMs].
 * Při `referenceNowMs <= 0` se budoucí strop neuplatňuje (zachování deterministických testů s
 * abstraktními malými časy 1000/2000).
 */
internal fun sanitizeSyncTimestamp(timestampMs: Long, referenceNowMs: Long): Long = when {
    timestampMs < 0L -> 0L
    referenceNowMs > 0L && timestampMs > referenceNowMs + MAX_SYNC_FUTURE_SKEW_MS -> referenceNowMs
    else -> timestampMs
}

internal fun isAbsurdFutureTimestamp(timestampMs: Long, referenceNowMs: Long): Boolean =
    referenceNowMs > 0L && timestampMs > referenceNowMs + MAX_SYNC_FUTURE_SKEW_MS

/**
 * Last-write-wins porovnání klíčů (čas změny, writer id) - lexikograficky. Writer id je
 * deterministická "losovací mince" pro případ, že dvě zařízení zapíšou ve stejné milisekundě:
 * bez ní by obě strany viděly shodný čas a každá by si nechala svůj stav (trvalá divergence).
 * Prázdný writer = nepřiřazený (staré řádky) - prohrává proti jakémukoli skutečnému id.
 */
internal fun lwwRemoteWins(remoteTime: Long, remoteWriter: String, localTime: Long, localWriter: String): Boolean =
    remoteTime > localTime || (remoteTime == localTime && remoteWriter > localWriter)

/**
 * Last-write-wins sloučení: kdo měnil progres naposled, ten vyhrává. Porovnává se
 * `progressUpdatedAt` (čas SÉMANTICKÉ změny stavu čtení - JIYU-02), NE `lastReadAt`:
 * "označit nepřečteno" `lastReadAt` nuluje/nenechává, ale pořád je to plnohodnotná změna,
 * která nesmí v LWW prohrát jen kvůli nulovému času čtení. `null` = lokální stav je novější
 * nebo stejný (případně vzdálené razítko je v karanténě pro absurdní budoucí čas), nic se nemění.
 * Čistá funkce kvůli testům bez Postgrest/síťové vrstvy.
 *
 * `localWriterId` = stabilní id TOHOTO zařízení - lokální řádky mají `progressWriterId=''`
 * ("vlastní změna") a teprve tady se resolvují na skutečné id pro tie-break.
 *
 * `referenceNowMs` (DATA-17): pokud > 0:
 * - vzdálený řádek s časem > `referenceNowMs + MAX_SYNC_FUTURE_SKEW_MS` se zahodí (karanténa);
 * - lokální otrávený budoucí čas > `referenceNowMs + MAX_SYNC_FUTURE_SKEW_MS` se při srovnání
 *   bere jako `0L`, takže platná reálná změna z jiného zařízení lokální řádek vyhojí.
 */
internal fun ChapterEntity.mergeWithRemote(
    remote: ChapterSyncRow,
    localWriterId: String,
    referenceNowMs: Long = 0L,
): ChapterEntity? {
    if (isAbsurdFutureTimestamp(remote.updatedAt, referenceNowMs)) return null
    val safeRemoteTime = remote.updatedAt.coerceAtLeast(0L)
    val effectiveLocalTime = if (isAbsurdFutureTimestamp(progressUpdatedAt, referenceNowMs)) 0L else progressUpdatedAt
    val localWriter = progressWriterId.ifEmpty { localWriterId }
    return if (lwwRemoteWins(safeRemoteTime, remote.writerId, effectiveLocalTime, localWriter)) {
        copy(
            read = remote.read,
            lastPageRead = remote.lastPageRead,
            // lastReadAt = čas posledního ČTENÍ - při aplikaci "nepřečteno" ho nepřepisujeme
            // časem té změny (nešlo o čtení), jen u skutečného postupu.
            lastReadAt = if (remote.read) safeRemoteTime else lastReadAt,
            progressUpdatedAt = safeRemoteTime,
            progressWriterId = remote.writerId,
        )
    } else null
}

/**
 * Velikost stránky při stahování z cloudu. Supabase (PostgREST) vrací na jeden dotaz nejvýš 1000 řádků, takže dotaz
 * bez stránkování by u větší knihovny tiše vrátil jen prvních 1000 (např. kapitoly).
 */
internal const val SYNC_PAGE_SIZE = 1000

/** Kolik řádků se posílá v jednom `upsert` - velké dávky by byly pomalé a mohly by narazit na limit požadavku. */
internal const val SYNC_PUSH_CHUNK = 500

/** Kolik chapter řádků nese jedno RPC volání `sync_push` - větší než legacy upsert chunk
 * (RPC overhead je na volání, ne na řádek), ale pořád rozumně velký request (~600 KB json).
 * První plný push velké knihovny jinak složí desítky MB do jednoho dotazu, který by
 * neprošel. Atomicita mezi dávkami není potřeba: každý řádek je CAS nezávisle a při
 * chybě se `syncLastChapterPushAt` neposune, takže příští push chybějící zbytek dožene. */
internal const val SYNC_RPC_CHAPTER_CHUNK = 2000

/**
 * Stáhne všechny řádky po stránkách (legacy offset cesta pro server bez delta RPC).
 * [fetch] dostane rozsah `from..to` (včetně) a vrátí řádky té stránky; končí se, až stránka není plná.
 */
internal suspend fun <T> fetchAllPages(pageSize: Int = SYNC_PAGE_SIZE, fetch: suspend (from: Long, to: Long) -> List<T>): List<T> {
    val all = ArrayList<T>()
    var from = 0L
    while (true) {
        val page = fetch(from, from + pageSize - 1)
        all += page
        if (page.size < pageSize) return all
        from += pageSize
    }
}

/** Výsledek keyset delta pullu (audit DATA-04). */
internal data class DeltaPullPageResult<T>(
    val rows: List<T>,
    val maxServerSeq: Long,
)

/**
 * Keyset-stránkované stahování delty podle serverového monotónního `server_seq` (DATA-04).
 * Při selhání libovolné stránky propaguje výjimku a volající neposune uložený watermark, takže
 * příští sync chybějící stránky bezpečně stáhne znovu.
 */
internal suspend fun <T> fetchDeltaPages(
    afterSeq: Long,
    pageSize: Int = SYNC_PAGE_SIZE,
    seqOf: (T) -> Long,
    fetch: suspend (afterSeq: Long, limit: Int) -> List<T>,
): DeltaPullPageResult<T> {
    val all = ArrayList<T>()
    var cursor = afterSeq.coerceAtLeast(0L)
    while (true) {
        val page = fetch(cursor, pageSize)
        if (page.isEmpty()) return DeltaPullPageResult(all, cursor)
        all += page
        val pageMax = page.maxOf(seqOf)
        if (pageMax <= cursor) return DeltaPullPageResult(all, cursor)
        cursor = pageMax
        if (page.size < pageSize) return DeltaPullPageResult(all, cursor)
    }
}

/** Keyset-stránkované stažení kapitol podle `id` (pro cílený backfill mang čerstvého zařízení). */
internal suspend fun <T> fetchKeysetByIdPages(
    pageSize: Int = SYNC_PAGE_SIZE,
    idOf: (T) -> String,
    fetch: suspend (afterId: String, limit: Int) -> List<T>,
): List<T> {
    val all = ArrayList<T>()
    var afterId = ""
    while (true) {
        val page = fetch(afterId, pageSize)
        if (page.isEmpty()) return all
        all += page
        val nextAfter = idOf(page.last())
        if (nextAfter <= afterId) return all
        afterId = nextAfter
        if (page.size < pageSize) return all
    }
}

internal fun minProgressUpdatedAtForPush(lastPushAt: Long): Long =
    if (lastPushAt <= 0L) 0L else (lastPushAt - PUSH_CLOCK_SLACK_MS).coerceAtLeast(1L)

/**
 * Které kapitoly poslat do cloudu: ty, jejichž SÉMANTICKÁ změna progresu ([ChapterEntity.progressUpdatedAt])
 * je od posledního úspěšného odeslání ([lastPushAt]). Malá rezerva kryje nepřesnost hodin; nadbytečné
 * odeslání je neškodné (upsert stejné hodnoty). `lastPushAt == 0` = první odeslání, posílá se všechno.
 * Dřív se filtrovalo podle `lastReadAt` - jenže "označit nepřečteno" ho nuluje, takže se unread
 * změny do cloudu vůbec nedostaly a pull je mohl přepsat zpět (JIYU-02).
 */
internal fun chaptersToPush(chapters: List<ChapterEntity>, lastPushAt: Long): List<ChapterEntity> =
    if (lastPushAt <= 0L) chapters else chapters.filter { it.progressUpdatedAt >= lastPushAt - PUSH_CLOCK_SLACK_MS }

private const val PUSH_CLOCK_SLACK_MS = 60_000L

/** Odebrání z knihovny na JINÉM zařízení - viz komentář u volajícího místa v [SyncRepository.pullFromCloud]. */
internal fun MangaSyncRow?.removedFromLibraryRemotely(): Boolean = this?.inLibrary == false

/** Výsledek [decideOwnership]. */
internal enum class OwnershipDecision { PROCEED, ADOPT, CONFLICT }

/** Výsledek [SyncRepository.sync] - `OWNER_CONFLICT` = nic se neodeslalo ani nestáhlo, čeká se na rozhodnutí uživatele. */
enum class SyncOutcome { SYNCED, OWNER_CONFLICT }

/**
 * Komu patří lokální knihovna? Odhlášení knihovnu nemaže, takže po přihlášení JINÉHO účtu by ji push
 * nahrál pod ten účet (cizí data v cizím cloudu). Vlastník se proto pamatuje:
 * - vlastník sedí s přihlášeným účtem -> `PROCEED`;
 * - vlastník neznámý (starší verze appky) nebo lokální knihovna je prázdná -> `ADOPT` (zapíše se
 *   aktuální účet; u neznámého vlastníka je nejpravděpodobnější, že data patří účtu, který je přihlášený);
 * - jiný vlastník a neprázdná knihovna -> `CONFLICT`, uživatel musí rozhodnout.
 */
internal fun decideOwnership(ownerId: String?, currentUserId: String, libraryEmpty: Boolean): OwnershipDecision = when {
    ownerId == currentUserId -> OwnershipDecision.PROCEED
    ownerId == null || libraryEmpty -> OwnershipDecision.ADOPT
    else -> OwnershipDecision.CONFLICT
}

/**
 * Má se titul, který je lokálně v knihovně, kvůli vzdálenému "náhrobku" lokálně odebrat? Jen když
 * vzdálené odebrání LWW-vyhrává nad lokálním stavem knihovny - porovnává se čas změny stavu
 * (`effectiveLibraryStateChangedAt` = poslední přidání/odebrání, fallback `addedAt`) s writer
 * tie-breakem, ne holé `addedAt` (re-add po odebrání má stejné addedAt jako původní přidání,
 * takže holé porovnání by legitimní re-add nechránilo). Titul mezi lokálně čekajícími na odeslání
 * se nemaže - tam jde o starý stav, který dnešní push stejně přepíše.
 */
internal fun shouldRemoveLocally(
    local: MangaEntity,
    remote: MangaSyncRow?,
    pendingRemovedIds: Set<String>,
    localWriterId: String,
    referenceNowMs: Long = 0L,
): Boolean {
    if (remote == null || !remote.removedFromLibraryRemotely() || local.id in pendingRemovedIds) return false
    if (isAbsurdFutureTimestamp(remote.updatedAt, referenceNowMs)) return false
    val rawLocalTime = local.effectiveLibraryStateChangedAt()
    val effectiveLocalTime = if (isAbsurdFutureTimestamp(rawLocalTime, referenceNowMs)) 0L else rawLocalTime
    return lwwRemoteWins(
        remote.updatedAt.coerceAtLeast(0L),
        remote.writerId,
        effectiveLocalTime,
        local.libraryStateWriterId.ifEmpty { localWriterId },
    )
}

/**
 * Má se vzdálený titul `in_library=true` lokálně obnovit, když tu zároveň čeká lokální
 * "náhrobek" odebrání? LWW nad časy: vzdálený re-add NOVĚJŠÍ než lokální odebrání vyhrává
 * (jinak by se legitimní re-add z jiného zařízení nikdy nepropsal). Starý formát čekajících
 * položek bez času (`pendingRemovalAt <= 0`) obnovu nepovoluje - nevíme, kdy k odebrání došlo,
 * a push odebrání rozšíří (konzervativní stejně jako dřív).
 */
internal fun shouldRestoreRemote(
    remote: MangaSyncRow,
    pendingRemovalAt: Long?,
    localWriterId: String,
    referenceNowMs: Long = 0L,
): Boolean {
    if (isAbsurdFutureTimestamp(remote.updatedAt, referenceNowMs)) return false
    val safeRemoteTime = remote.updatedAt.coerceAtLeast(0L)
    return when {
        pendingRemovalAt == null -> true
        pendingRemovalAt <= 0L -> false
        else -> {
            val effectivePending = if (isAbsurdFutureTimestamp(pendingRemovalAt, referenceNowMs)) 0L else pendingRemovalAt
            lwwRemoteWins(safeRemoteTime, remote.writerId, effectivePending, localWriterId)
        }
    }
}

/** Interní řádek manga pushe - data pro atomický RPC i legacy upsert cestu. */
internal data class MangaPushRow(
    val id: String,
    val sourceId: String,
    val url: String,
    val title: String,
    val coverUrl: String?,
    val inLibrary: Boolean,
    val updatedAt: Long,
    val writerId: String,
)

/**
 * Řádky pro `manga_sync`: tituly v knihovně s `in_library=true` a lokálně odebrané tituly (jejichž
 * odebrání cloud ještě nezná) s `in_library=false` - "náhrobky". Bez nich cloud neví o odebrání a pull
 * odebraný titul při dalším syncu vrátí (audit nalez JIYU-SEC-1). Vytaženo jako čistá funkce kvůli testům.
 *
 * Tituly v knihovně nesou čas SKUTEČNÉ změny stavu (`effectiveLibraryStateChangedAt`), ne čas
 * pushe - jinak by každý push infloval updatedAt a LWW by vyhrávalo zařízení, které zrovna
 * pushovalo, ne to, kde se stav doopravdy změnil naposled (JIYU-05).
 */
internal fun buildMangaPushRows(
    libraryManga: List<MangaEntity>,
    removedManga: List<MangaEntity>,
    now: Long,
    removedAtById: Map<String, Long> = emptyMap(),
    localWriterId: String = "",
    referenceNowMs: Long = 0L,
): List<MangaPushRow> {
    val libraryIds = libraryManga.map { it.id }.toSet()
    val library = libraryManga.map {
        MangaPushRow(
            id = it.id,
            sourceId = it.sourceId,
            url = it.url,
            title = it.title,
            coverUrl = it.coverUrl,
            inLibrary = true,
            updatedAt = sanitizeSyncTimestamp(it.effectiveLibraryStateChangedAt(), referenceNowMs),
            writerId = it.libraryStateWriterId.ifEmpty { localWriterId },
        )
    }
    // Náhrobky nesou čas ODEBRÁNÍ (removedAtById), ne čas pushe - jinak by náhrobek
    // odeslaný pozdě přepsal i legitimní NOVĚJŠÍ re-add na jiném zařízení (LWW na
    // updatedAt, audit). Položky starého formátu (ts=0/neznámý) padnou na `now` jako dřív.
    val tombstones = removedManga.filter { it.id !in libraryIds }
        .map {
            val rawRemovedAt = removedAtById[it.id]?.takeIf { ts -> ts > 0 } ?: now
            MangaPushRow(
                id = it.id,
                sourceId = it.sourceId,
                url = it.url,
                title = it.title,
                coverUrl = it.coverUrl,
                inLibrary = false,
                updatedAt = sanitizeSyncTimestamp(rawRemovedAt, referenceNowMs),
                writerId = localWriterId,
            )
        }
    return library + tombstones
}

/**
 * Legacy upsert DTO pro `manga_sync` - záměrně BEZ writer_id: legacy cesta existuje pro server,
 * kde ještě není nasazená synchronizační migrace (sloupec neexistuje a upsert by spadl na 400).
 * Atomická cesta posílá writer_id v JSON payloadu RPC volání.
 */
@Serializable
data class MangaSyncDto(
    val id: String,
    @SerialName("user_id") val userId: String,
    @SerialName("source_id") val sourceId: String,
    val url: String,
    val title: String,
    @SerialName("cover_url") val coverUrl: String? = null,
    @SerialName("in_library") val inLibrary: Boolean,
    @SerialName("updated_at") val updatedAt: Long,
)

/** Legacy upsert DTO pro `chapter_sync` - viz [MangaSyncDto] proč bez writer_id. */
@Serializable
data class ChapterSyncDto(
    val id: String,
    @SerialName("user_id") val userId: String,
    @SerialName("manga_id") val mangaId: String,
    val read: Boolean,
    @SerialName("last_page_read") val lastPageRead: Int,
    @SerialName("updated_at") val updatedAt: Long,
)

/** Řádek čtený z cloudu při pullu - writer/revision/server_seq sloupce mají default, protože na serveru
 * před nasazením sync migrací neexistují. */
@Serializable
internal data class MangaSyncRow(
    val id: String,
    @SerialName("user_id") val userId: String = "",
    @SerialName("source_id") val sourceId: String,
    val url: String,
    val title: String,
    @SerialName("cover_url") val coverUrl: String? = null,
    @SerialName("in_library") val inLibrary: Boolean,
    @SerialName("updated_at") val updatedAt: Long,
    @SerialName("writer_id") val writerId: String = "",
    val revision: Long = 0L,
    @SerialName("server_seq") val serverSeq: Long = 0L,
)

/** Řádek čtený z cloudu při pullu - viz [MangaSyncRow]. */
@Serializable
internal data class ChapterSyncRow(
    val id: String,
    @SerialName("user_id") val userId: String = "",
    @SerialName("manga_id") val mangaId: String = "",
    val read: Boolean,
    @SerialName("last_page_read") val lastPageRead: Int,
    @SerialName("updated_at") val updatedAt: Long,
    @SerialName("writer_id") val writerId: String = "",
    val revision: Long = 0L,
    @SerialName("server_seq") val serverSeq: Long = 0L,
)

/** Lehký řádek pro LWW fetch před legacy pushem - jen id + čas, ne celý ChapterSyncDto. */
@Serializable
internal data class ChapterSyncTimestamp(
    val id: String,
    @SerialName("updated_at") val updatedAt: Long,
)

/** Výsledek RPC `sync_push` (DATA-17 doplňuje `clamped_*` a `server_time_ms`). */
@Serializable
internal data class SyncPushResponse(
    @SerialName("applied_manga") val appliedManga: Int = 0,
    @SerialName("applied_chapters") val appliedChapters: Int = 0,
    @SerialName("clamped_manga") val clampedManga: Int = 0,
    @SerialName("clamped_chapters") val clampedChapters: Int = 0,
    @SerialName("server_time_ms") val serverTimeMs: Long = 0L,
)

/** Řádek chapter pushe - společný zdroj pro RPC payload i legacy upsert. */
internal data class ChapterPushRow(
    val id: String,
    val mangaId: String,
    val read: Boolean,
    val lastPageRead: Int,
    val updatedAt: Long,
    val writerId: String,
)

/**
 * Tenká síťová brána pro [SyncRepository], oddělující Supabase PostgREST volání od sync
 * algoritmu, aby šel celý pull/push/delta/clock-skew cyklus deterministicky testovat v JVM.
 */
internal interface SyncCloudGateway {
    suspend fun rpcSyncPush(
        userId: String,
        mangaRows: List<MangaPushRow>,
        chapterRows: List<ChapterPushRow>,
    ): SyncPushResponse

    suspend fun legacyUpsertManga(dtos: List<MangaSyncDto>)
    suspend fun legacyFetchChapterTimestamps(userId: String, ids: List<String>): Map<String, Long>
    suspend fun legacyUpsertChapters(dtos: List<ChapterSyncDto>)

    suspend fun pullMangaDelta(afterSeq: Long, limit: Int): List<MangaSyncRow>
    suspend fun pullChapterDelta(afterSeq: Long, limit: Int): List<ChapterSyncRow>
    suspend fun pullChaptersForManga(mangaIds: List<String>, afterId: String, limit: Int): List<ChapterSyncRow>

    suspend fun legacyPullMangaPage(userId: String, from: Long, to: Long): List<MangaSyncRow>
    suspend fun legacyPullChapterPage(userId: String, from: Long, to: Long): List<ChapterSyncRow>
}

private val syncResponseJson = Json { ignoreUnknownKeys = true }

private class SupabaseSyncCloudGateway(
    private val supabase: SupabaseClient,
) : SyncCloudGateway {

    override suspend fun rpcSyncPush(
        userId: String,
        mangaRows: List<MangaPushRow>,
        chapterRows: List<ChapterPushRow>,
    ): SyncPushResponse {
        val result = supabase.postgrest.rpc(
            "sync_push",
            buildJsonObject {
                put("manga_rows", buildJsonArray {
                    mangaRows.forEach { r ->
                        add(buildJsonObject {
                            put("id", r.id)
                            put("user_id", userId)
                            put("source_id", r.sourceId)
                            put("url", r.url)
                            put("title", r.title)
                            r.coverUrl?.let { put("cover_url", it) }
                            put("in_library", r.inLibrary)
                            put("updated_at", r.updatedAt)
                            put("writer_id", r.writerId)
                        })
                    }
                })
                put("chapter_rows", buildJsonArray {
                    chapterRows.forEach { r ->
                        add(buildJsonObject {
                            put("id", r.id)
                            put("user_id", userId)
                            put("manga_id", r.mangaId)
                            put("read", r.read)
                            put("last_page_read", r.lastPageRead)
                            put("updated_at", r.updatedAt)
                            put("writer_id", r.writerId)
                        })
                    }
                })
            },
        )
        return runCatching { syncResponseJson.decodeFromString<SyncPushResponse>(result.data) }
            .getOrDefault(SyncPushResponse())
    }

    override suspend fun legacyUpsertManga(dtos: List<MangaSyncDto>) {
        supabase.from("manga_sync").upsert(dtos)
    }

    override suspend fun legacyFetchChapterTimestamps(userId: String, ids: List<String>): Map<String, Long> = buildMap {
        ids.chunked(SYNC_PUSH_CHUNK).forEach { chunk ->
            supabase.from("chapter_sync")
                .select(columns = Columns.list("id", "updated_at")) {
                    filter { eq("user_id", userId); isIn("id", chunk) }
                }
                .decodeList<ChapterSyncTimestamp>()
                .forEach { put(it.id, it.updatedAt) }
        }
    }

    override suspend fun legacyUpsertChapters(dtos: List<ChapterSyncDto>) {
        supabase.from("chapter_sync").upsert(dtos)
    }

    override suspend fun pullMangaDelta(afterSeq: Long, limit: Int): List<MangaSyncRow> =
        supabase.postgrest.rpc(
            "sync_pull_manga_delta",
            buildJsonObject {
                put("p_after_seq", afterSeq)
                put("p_limit", limit)
            },
        ).decodeList()

    override suspend fun pullChapterDelta(afterSeq: Long, limit: Int): List<ChapterSyncRow> =
        supabase.postgrest.rpc(
            "sync_pull_chapter_delta",
            buildJsonObject {
                put("p_after_seq", afterSeq)
                put("p_limit", limit)
            },
        ).decodeList()

    override suspend fun pullChaptersForManga(mangaIds: List<String>, afterId: String, limit: Int): List<ChapterSyncRow> =
        supabase.postgrest.rpc(
            "sync_pull_chapters_for_manga",
            buildJsonObject {
                put("p_manga_ids", buildJsonArray { mangaIds.forEach { add(it) } })
                put("p_after_id", afterId)
                put("p_limit", limit)
            },
        ).decodeList()

    override suspend fun legacyPullMangaPage(userId: String, from: Long, to: Long): List<MangaSyncRow> =
        supabase.from("manga_sync")
            .select { filter { eq("user_id", userId) }; order("id", Order.ASCENDING); range(from, to) }
            .decodeList()

    override suspend fun legacyPullChapterPage(userId: String, from: Long, to: Long): List<ChapterSyncRow> =
        supabase.from("chapter_sync")
            .select { filter { eq("user_id", userId) }; order("id", Order.ASCENDING); range(from, to) }
            .decodeList()
}

@Singleton
class SyncRepository internal constructor(
    private val gateway: SyncCloudGateway,
    private val authRepository: AuthRepository,
    private val mangaRepository: MangaRepository,
    private val settings: SettingsRepository,
    private val clockMs: () -> Long,
) {
    @Inject
    constructor(
        supabase: SupabaseClient,
        authRepository: AuthRepository,
        mangaRepository: MangaRepository,
        settings: SettingsRepository,
    ) : this(
        gateway = SupabaseSyncCloudGateway(supabase),
        authRepository = authRepository,
        mangaRepository = mangaRepository,
        settings = settings,
        clockMs = { System.currentTimeMillis() },
    )

    /**
     * Pořadí pull → push (dřív push → pull): push vždy přepíše cloudový řádek stavem TOHOTO zařízení
     * (`in_library=true` u všeho, co tu je), takže by "náhrobek" z jiného zařízení přepsal dřív, než by
     * ho pull stihl přečíst, a odebrání se nikdy nešířilo. Pull-first ho nejdřív aplikuje lokálně.
     *
     * Dvě souběžné sync() (AccountScreen tlačítko + UI trigger + syncDiscardingLocalData) by
     * si přelily pull/push - pull by mohl zapisovat řádky, které druhý pull právě smazal.
     * Mutex serializuje všechny cesty (sync, claim, discard).
     */
    private val syncMutex = kotlinx.coroutines.sync.Mutex()

    /** Je na serveru nasazená atomická `sync_push` RPC? null = ještě nevím, false = 404 legacy, true = ano. */
    private var atomicPushAvailable: Boolean? = null

    /** Jsou na serveru nasazené delta-pull RPC (`sync_pull_*_delta`, DATA-04)? null/true/false. */
    private var deltaPullAvailable: Boolean? = null

    suspend fun sync(): SyncOutcome = syncMutex.withLock {
        val userId = authRepository.currentUserId() ?: return@withLock SyncOutcome.SYNCED
        val decision = decideOwnership(
            ownerId = settings.localDataOwnerId.first(),
            currentUserId = userId,
            libraryEmpty = mangaRepository.getAllLibraryManga().isEmpty(),
        )
        if (decision == OwnershipDecision.CONFLICT) return@withLock SyncOutcome.OWNER_CONFLICT
        if (decision == OwnershipDecision.ADOPT) {
            settings.setLocalDataOwnerId(userId)
            settings.setSyncLastChapterPushAt(0L)
            settings.resetSyncPullState()
        }
        val writerId = settings.getOrCreateSyncWriterId()
        pullFromCloud(writerId)
        pushToCloud(writerId)
        SyncOutcome.SYNCED
    }

    /**
     * Volá se při odhlášení (AccountViewModel.signOut). Čekající "náhrobky", hranice
     * inkrementálního pushe i delta-pull watermarky jsou vázané na ODHLÁŠENÝ účet - kdyby
     * zůstaly a přihlásil se účet jiný, jeho první push by pod svůj cloud odeslal cizí
     * náhrobky a delta pull by přeskočil řádky s nižším `server_seq`.
     * localDataOwnerId se NEMAŽE - drží vlastnictví lokální knihovny pro rozhodnutí
     * při příštím přihlášení jiného účtu (decideOwnership → CONFLICT).
     */
    suspend fun clearSyncStateForSignOut() {
        settings.clearPendingRemovedMangaIds(settings.pendingRemovedMangaIds.first())
        settings.setSyncLastChapterPushAt(0L)
        settings.resetSyncPullState()
    }

    /** Uživatel potvrdil, že lokální knihovna patří přihlášenému účtu - nahraje se pod něj. */
    suspend fun syncClaimingLocalData(): SyncOutcome {
        val userId = authRepository.currentUserId() ?: return SyncOutcome.SYNCED
        // Ownership se zapíše před sync() - uvnitř mutexu, jinak by paralelní claim/discard
        // mohl přepsat owner id před tím, než sync vlastní rozhodnutí udělal.
        syncMutex.withLock {
            settings.setLocalDataOwnerId(userId)
            settings.setSyncLastChapterPushAt(0L)
            settings.resetSyncPullState()
        }
        return sync()
    }

    /**
     * Uživatel chce cloud přihlášeného účtu místo lokální knihovny: lokální tituly se odeberou
     * (včetně stažených kapitol) a čekající "náhrobky" se zahodí, aby se neodeslaly pod nový účet.
     */
    suspend fun syncDiscardingLocalData(): SyncOutcome {
        val userId = authRepository.currentUserId() ?: return SyncOutcome.SYNCED
        syncMutex.withLock {
            mangaRepository.getAllLibraryManga().forEach { mangaRepository.removeFromLibrary(it.id, announceToCloud = false) }
            settings.clearPendingRemovedMangaIds(settings.pendingRemovedMangaIds.first())
            settings.setLocalDataOwnerId(userId)
            settings.setSyncLastChapterPushAt(0L)
            settings.resetSyncPullState()
            val writerId = settings.getOrCreateSyncWriterId()
            pullFromCloud(writerId)
            pushToCloud(writerId)
        }
        return SyncOutcome.SYNCED
    }

    suspend fun pushToCloud() = pushToCloud(settings.getOrCreateSyncWriterId())

    private suspend fun pushToCloud(writerId: String) {
        val userId = authRepository.currentUserId() ?: return
        val now = clockMs()

        val libraryManga = mangaRepository.getAllLibraryManga()
        val libraryIds = libraryManga.map { it.id }.toSet()
        // Titul, který byl mezitím znovu přidán, se z čekajících odebrání jen vyhodí (odešle se jako
        // in_library=true); titul, který už v DB není vůbec, nemá co posílat.
        val pending = settings.pendingRemovedMangaIds.first()
        val removedAtById = settings.pendingRemovedMangaTimestamps.first()
        val removedManga = (pending - libraryIds).mapNotNull { mangaRepository.getManga(it) }
        val mangaRows = buildMangaPushRows(
            libraryManga = libraryManga,
            removedManga = removedManga,
            now = now,
            removedAtById = removedAtById,
            localWriterId = writerId,
            referenceNowMs = now,
        )

        val lastPushAt = settings.syncLastChapterPushAt.first()
        val minProgressUpdatedAt = minProgressUpdatedAtForPush(lastPushAt)
        // Audit DATA-04: SQL-filtrovaná lehká projekce místo `SELECT *` nad 240k+ kapitolami.
        // Odebrání vynulovalo postup čtení — kapitoly odebraných titulů se přiberou SQL dotazem
        // nad jejich mangaId, aby se reset dostal do cloudu (DATA-01).
        val libraryChapters = mangaRepository.getLibraryChaptersForSyncPush(minProgressUpdatedAt)
        val removedChapters = mangaRepository.getChaptersForSyncPushByMangaIds(
            removedManga.map { it.id },
            minProgressUpdatedAt,
        )
        val chaptersById = LinkedHashMap<String, ChapterSyncPushProjection>(libraryChapters.size + removedChapters.size)
        libraryChapters.forEach { chaptersById[it.id] = it }
        removedChapters.forEach { chaptersById[it.id] = it }

        // Skutečný čas POSLEDNÍ SÉMANTICKÉ ZMĚNY progresu (progressUpdatedAt - JIYU-02), sanitizovaný
        // proti rozhozeným hodinám (DATA-17). Writer je id zařízení, které změnu zapsalo - u řádků
        // přejatých mergem z cloudu zůstává původní writer, takže echo zpátky CAS vyhodnotí jako no-op.
        val chapterRows = chaptersById.values.map { c ->
            ChapterPushRow(
                id = c.id,
                mangaId = c.mangaId,
                read = c.read,
                lastPageRead = c.lastPageRead,
                updatedAt = sanitizeSyncTimestamp(c.progressUpdatedAt, now),
                writerId = c.progressWriterId.ifEmpty { writerId },
            )
        }

        if (!tryAtomicPush(userId, mangaRows, chapterRows)) {
            legacyPush(userId, mangaRows, chapterRows)
        }

        if (pending.isNotEmpty()) settings.clearPendingRemovedMangaIds(pending)
        // Až po úspěšném odeslání všech dávek - při chybě se příště pošle znovu od původního času.
        settings.setSyncLastChapterPushAt(now)
    }

    /**
     * Atomický push přes RPC `sync_push` (JIYU-05 / DATA-17): celá dávka se aplikuje v JEDNÉ
     * serverové transakci jako compare-and-set na klíči (updated_at, writer_id) se serverovým
     * omezením budoucích časových razítek. Vrací true při úspěchu; false jen při 404 (starý server).
     */
    private suspend fun tryAtomicPush(userId: String, mangaRows: List<MangaPushRow>, chapterRows: List<ChapterPushRow>): Boolean {
        if (atomicPushAvailable == false) return false
        if (mangaRows.isEmpty() && chapterRows.isEmpty()) return true
        return try {
            mangaRows.chunked(SYNC_PUSH_CHUNK).forEach { mangaChunk ->
                gateway.rpcSyncPush(userId, mangaChunk, emptyList())
            }
            chapterRows.chunked(SYNC_RPC_CHAPTER_CHUNK).forEach { chapterChunk ->
                gateway.rpcSyncPush(userId, emptyList(), chapterChunk)
            }
            atomicPushAvailable = true
            true
        } catch (_: NotFoundRestException) {
            atomicPushAvailable = false
            false
        }
    }

    /**
     * Legacy neatomický push pro server bez sync migrace - bajtově stejné chování jako před
     * JIYU-05 (plain upsert mang, u kapitol read-compare-upsert LWW ochrana).
     */
    private suspend fun legacyPush(userId: String, mangaRows: List<MangaPushRow>, chapterRows: List<ChapterPushRow>) {
        val mangaDtos = mangaRows.map {
            MangaSyncDto(
                id = it.id,
                userId = userId,
                sourceId = it.sourceId,
                url = it.url,
                title = it.title,
                coverUrl = it.coverUrl,
                inLibrary = it.inLibrary,
                updatedAt = it.updatedAt,
            )
        }
        if (mangaDtos.isNotEmpty()) {
            gateway.legacyUpsertManga(mangaDtos)
        }

        val chapterDtos = chapterRows.map {
            ChapterSyncDto(
                id = it.id,
                userId = userId,
                mangaId = it.mangaId,
                read = it.read,
                lastPageRead = it.lastPageRead,
                updatedAt = it.updatedAt,
            )
        }
        if (chapterDtos.isNotEmpty()) {
            val remoteUpdatedAt = gateway.legacyFetchChapterTimestamps(userId, chapterDtos.map { it.id })
            chapterDtos
                .filter { dto -> (remoteUpdatedAt[dto.id] ?: 0L) <= dto.updatedAt }
                .chunked(SYNC_PUSH_CHUNK)
                .forEach { chunk -> gateway.legacyUpsertChapters(chunk) }
        }
    }

    suspend fun pullFromCloud() = pullFromCloud(settings.getOrCreateSyncWriterId())

    private suspend fun pullFromCloud(writerId: String) {
        val userId = authRepository.currentUserId() ?: return
        val now = clockMs()

        val lastMangaSeq = settings.syncLastMangaPullSeq.first()
        val lastChapterSeq = settings.syncLastChapterPullSeq.first()
        val pendingChapterMangaIds = settings.syncPendingChapterMangaIds.first()

        val usedDelta: Boolean
        val remoteManga: List<MangaSyncRow>
        val nextMangaSeq: Long

        if (deltaPullAvailable != false) {
            val deltaResult = try {
                fetchDeltaPages(
                    afterSeq = lastMangaSeq,
                    pageSize = SYNC_PAGE_SIZE,
                    seqOf = { it.serverSeq },
                ) { afterSeq, limit ->
                    gateway.pullMangaDelta(afterSeq, limit)
                }.also { deltaPullAvailable = true }
            } catch (_: NotFoundRestException) {
                deltaPullAvailable = false
                null
            }
            if (deltaResult != null) {
                usedDelta = true
                remoteManga = deltaResult.rows
                nextMangaSeq = deltaResult.maxServerSeq
            } else {
                usedDelta = false
                remoteManga = fetchAllPages { from, to -> gateway.legacyPullMangaPage(userId, from, to) }
                nextMangaSeq = lastMangaSeq
            }
        } else {
            usedDelta = false
            remoteManga = fetchAllPages { from, to -> gateway.legacyPullMangaPage(userId, from, to) }
            nextMangaSeq = lastMangaSeq
        }

        if (remoteManga.isNotEmpty()) {
            applyRemoteManga(remoteManga, writerId, now)
        }

        val currentLibraryIds = mangaRepository.getAllLibraryManga().mapTo(HashSet()) { it.id }

        val remoteChapters: List<ChapterSyncRow>
        val nextChapterSeq: Long
        val backfilledMangaIds: Set<String>

        if (usedDelta) {
            val chapterDelta = fetchDeltaPages(
                afterSeq = lastChapterSeq,
                pageSize = SYNC_PAGE_SIZE,
                seqOf = { it.serverSeq },
            ) { afterSeq, limit ->
                gateway.pullChapterDelta(afterSeq, limit)
            }
            nextChapterSeq = chapterDelta.maxServerSeq

            // Odložený cílený backfill pro mangy čerstvého zařízení, které dřív neměly lokální
            // kapitoly, ale uživatel už si jejich seznam kapitol stáhl (audit DATA-04).
            val livePending = pendingChapterMangaIds.filter { it in currentLibraryIds }
            val readyMangaIds = if (livePending.isNotEmpty()) {
                val counts = mangaRepository.countChaptersForMangas(livePending)
                livePending.filter { (counts[it] ?: 0) > 0 }
            } else {
                emptyList()
            }
            backfilledMangaIds = readyMangaIds.toSet()

            val backfillRows = if (readyMangaIds.isNotEmpty()) {
                readyMangaIds.chunked(200).flatMap { mangaChunk ->
                    fetchKeysetByIdPages(
                        pageSize = SYNC_PAGE_SIZE,
                        idOf = { it.id },
                    ) { afterId, limit ->
                        gateway.pullChaptersForManga(mangaChunk, afterId, limit)
                    }
                }
            } else {
                emptyList()
            }

            // Sjednocení delty a backfillu podle id (při překryvu vyhraje novější server_seq / LWW).
            val mergedRemote = LinkedHashMap<String, ChapterSyncRow>(chapterDelta.rows.size + backfillRows.size)
            backfillRows.forEach { mergedRemote[it.id] = it }
            chapterDelta.rows.forEach { mergedRemote[it.id] = it }
            remoteChapters = mergedRemote.values.toList()
        } else {
            remoteChapters = fetchAllPages { from, to -> gateway.legacyPullChapterPage(userId, from, to) }
            nextChapterSeq = lastChapterSeq
            backfilledMangaIds = emptySet()
        }

        // Audit DATA-04: načteme z Room JEN lokální řádky odpovídající stažené deltě (`getChaptersByIds`),
        // nikdy celý 240k+ scan `getAllLibraryChapters()`. Při prázdné deltě 0 dotazů na `chapter`!
        val unmatchedLibraryMangaIds = HashSet<String>()
        if (remoteChapters.isNotEmpty()) {
            val localMap = mangaRepository.getChaptersByIds(remoteChapters.map { it.id }).associateBy { it.id }
            val toUpdate = ArrayList<ChapterEntity>()
            for (remote in remoteChapters) {
                val local = localMap[remote.id]
                if (local == null) {
                    if (usedDelta && remote.mangaId.isNotEmpty() && remote.mangaId in currentLibraryIds) {
                        unmatchedLibraryMangaIds += remote.mangaId
                    }
                    continue
                }
                local.mergeWithRemote(remote, writerId, referenceNowMs = now)?.let { toUpdate += it }
            }
            if (toUpdate.isNotEmpty()) {
                mangaRepository.upsertAllChapters(toUpdate)
            }
        }

        if (usedDelta) {
            // Do `pendingChapterMangaIds` přidáme jen ty mangy, které v Room zatím mají 0 lokálních
            // kapitol — jakmile si uživatel kapitoly stáhne a jednou je backfillujeme, manga ze sady
            // zmizí i kdyby v cloudu zbývaly staré smazané kapitoly z dávné edice.
            val trulyEmptyPending = if (unmatchedLibraryMangaIds.isNotEmpty()) {
                val counts = mangaRepository.countChaptersForMangas(unmatchedLibraryMangaIds.toList())
                unmatchedLibraryMangaIds.filterTo(HashSet()) { (counts[it] ?: 0) == 0 }
            } else {
                emptySet()
            }
            val nextPending = ((pendingChapterMangaIds - backfilledMangaIds) + trulyEmptyPending)
                .filterTo(HashSet()) { it in currentLibraryIds }

            // Watermarky se ukládají AŽ PO úspěšném stažení všech stránek a zapsání do Room.
            if (nextMangaSeq != lastMangaSeq || nextChapterSeq != lastChapterSeq || nextPending != pendingChapterMangaIds) {
                settings.updateSyncPullState(nextMangaSeq, nextChapterSeq, nextPending)
            }
        }
    }

    private suspend fun applyRemoteManga(remoteManga: List<MangaSyncRow>, writerId: String, now: Long) {
        val libraryManga = mangaRepository.getAllLibraryManga()
        val localIds = libraryManga.map { it.id }.toSet()

        val pendingRemoved = settings.pendingRemovedMangaIds.first()
        val pendingRemovedAt = settings.pendingRemovedMangaTimestamps.first()
        val remoteMangaById = remoteManga.associateBy { it.id }
        libraryManga.forEach { local ->
            if (shouldRemoveLocally(local, remoteMangaById[local.id], pendingRemoved, writerId, referenceNowMs = now)) {
                val remote = remoteMangaById.getValue(local.id)
                // Cloud o odebrání už ví - posílat ho zpátky by ho jen "omladilo" (viz announceToCloud).
                mangaRepository.removeFromLibrary(
                    local.id,
                    stateChangedAt = remote.updatedAt.coerceAtLeast(0L),
                    writerId = remote.writerId,
                    announceToCloud = false,
                )
            }
        }

        val restoreCandidates = remoteManga.filter {
            it.inLibrary && it.id !in localIds && shouldRestoreRemote(it, pendingRemovedAt[it.id], writerId, referenceNowMs = now)
        }
        val existingById = mangaRepository.getMangasByIds(restoreCandidates.map { it.id }).associateBy { it.id }
        restoreCandidates.forEach { dto ->
            val safeUpdatedAt = dto.updatedAt.coerceAtLeast(0L)
            if (existingById[dto.id] != null) {
                mangaRepository.addExistingToLibrary(dto.id, stateChangedAt = safeUpdatedAt, writerId = dto.writerId)
            } else {
                mangaRepository.upsertAllManga(
                    listOf(
                        MangaEntity(
                            id = dto.id,
                            sourceId = dto.sourceId,
                            url = dto.url,
                            title = dto.title,
                            coverUrl = dto.coverUrl,
                            description = null,
                            status = null,
                            inLibrary = true,
                            // Čas přidání nevíme - nejlepší aproximace je čas vzdálené změny
                            // stavu (rozhodně ne "teď" - to by inflovalo LWW klíč a titul by
                            // pak odolával i legitimně NOVĚJŠÍMU vzdálenému odebrání).
                            addedAt = safeUpdatedAt,
                            libraryStateChangedAt = safeUpdatedAt,
                            libraryStateWriterId = dto.writerId,
                        ),
                    ),
                )
            }
        }
    }
}
