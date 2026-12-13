package com.haise.jiyu.data.db.entity

import androidx.room.Entity
import androidx.room.Index

/**
 * Evidence doručení notifikace za logickou kapitolu (JIYU-114). Jeden záznam =
 * "uživateli jsme tuto novinku už jednou ohlásili" - trvalý stav přežívající
 * i přerušení workera, takže další běh pozná, co ještě notifikovat (recovery
 * sweep) a hlavně co NEnotifikovat znovu (idempotence napříč běhy).
 *
 * Klíčování dvojího druhu podle typu kapitoly:
 *  - číslované kapitoly: shoda na (mangaId, chapterNumber, languageFamily) -
 *    reupload stejné logické kapitoly s jinou URL se nepřehlásí
 *  - bezčíselné kapitoly (one-shoty, speciály): shoda na (mangaId, chapterUrl),
 *    protože číslo nemají a identitu nese URL
 *
 * Záznamy se nemažou ani neduplikují úmyslně - lookup je EXISTS, řádově jde
 * o jednotky KB ročně.
 */
@Entity(
    tableName = "notification_event",
    primaryKeys = ["mangaId", "chapterNumber", "language", "chapterUrl"],
    indices = [Index("mangaId")],
)
data class NotificationEventEntity(
    val mangaId: String,
    /** Číslo kapitoly jak je (0 pro bezčíselné). */
    val chapterNumber: Float,
    /** languageFamily() normalizovaný jazyk ('' pro null/unknown) - shodný prostor
     * jako dedup novinek, aby EN varianta a non-EN varianta byly oddělené evidence. */
    val language: String,
    /** URL kapitoly - klíč pro bezčíselné; u číslovaných jen doplněk. */
    val chapterUrl: String,
    val deliveredAt: Long,
)
