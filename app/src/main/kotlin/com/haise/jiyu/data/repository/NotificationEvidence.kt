package com.haise.jiyu.data.repository

import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.NotificationEventEntity

/**
 * Idempotentni evidence doruceni notifikaci (JIYU-114). Ciste funkce nad daty,
 * sdilene workerem pro filtr "co uz bylo ohlaseno" i recovery sweep.
 *
 * Klicovani dvojiho druhu - cislovane kapitoly po (mangaId, cislo, languageFamily),
 * bezciselne po (mangaId, url); languageFamily proto, ze dedup novinek operuje
 * v rodinnem prostoru a evidence musi byt ve stejnem, jinak by 'en' vs 'en-us'
 * obeslo evidenci a zduplikovalo notifikaci.
 */
object NotificationEvidence {

    fun key(chapter: ChapterEntity): String =
        if (chapter.chapterNumber > 0f) {
            "n:${chapter.mangaId}:${chapter.chapterNumber}:${languageFamily(chapter.language) ?: ""}"
        } else {
            "u:${chapter.mangaId}:${chapter.url}"
        }

    fun key(event: NotificationEventEntity): String =
        if (event.chapterNumber > 0f) {
            "n:${event.mangaId}:${event.chapterNumber}:${event.language}"
        } else {
            "u:${event.mangaId}:${event.chapterUrl}"
        }

    /** true = tahle kapitola uz byla notifikacni pipeline zpracovana - nehlasit znovu. */
    fun isDelivered(chapter: ChapterEntity, events: List<NotificationEventEntity>): Boolean {
        val wanted = key(chapter)
        return events.any { key(it) == wanted }
    }

    /** Vyfilitruje z kandidatu ty, co uz evidenci maji. */
    fun undelivered(
        candidates: List<ChapterEntity>,
        events: List<NotificationEventEntity>,
    ): List<ChapterEntity> {
        if (events.isEmpty()) return candidates
        val keys = events.mapTo(HashSet()) { key(it) }
        return candidates.filter { key(it) !in keys }
    }

    /** Plan doruceni pro jeden titul: co ukazat v notifikaci (deduplikovane per
     * logicke cislo) a co evidovat (vsechny zpracovane varianty - jinak by porazena
     * varianta cyklila re-notifikace, viz worker komentar). Bezciselne kapitoly
     * se dedupuji per id (groupBy ciste per cislo by je sloucilo do jedne). */
    data class DeliveryPlan(
        val uniqueForNotify: List<ChapterEntity>,
        val allForEvidence: List<ChapterEntity>,
    )

    fun planDelivery(
        candidates: List<ChapterEntity>,
        events: List<NotificationEventEntity>,
    ): DeliveryPlan {
        val undeliveredRows = undelivered(candidates, events).distinctBy { it.id }
        val unique = undeliveredRows
            .groupBy { if (it.chapterNumber > 0f) "n${it.chapterNumber}" else "id${it.id}" }
            .map { (_, group) -> group.minWithOrNull(compareChapterVariants())!! }
        return DeliveryPlan(uniqueForNotify = unique, allForEvidence = undeliveredRows)
    }

    fun toEvent(chapter: ChapterEntity, deliveredAt: Long): NotificationEventEntity =
        NotificationEventEntity(
            mangaId = chapter.mangaId,
            chapterNumber = chapter.chapterNumber,
            language = languageFamily(chapter.language) ?: "",
            chapterUrl = chapter.url,
            deliveredAt = deliveredAt,
        )
}
