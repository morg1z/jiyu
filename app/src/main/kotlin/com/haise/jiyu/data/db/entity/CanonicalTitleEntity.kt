package com.haise.jiyu.data.db.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Kanonický titul (JIYU-32) - identita DÍLA oddělená od zdrojových záznamů.
 *
 * Zdrojová manga řada (`MangaEntity`) reprezentuje jeden konkrétní záznam u jednoho
 * zdroje; několik takových záznamů může být totéž dílo (ComicK agregátor + MangaDex +
 * scanlation web). Kanonický titul je skupinová identita, pod kterou se duplicity
 * počítají jako jeden titul (JIYU-35), bez ztráty přístupu k alternativním vydáním -
 * zdrojové řady NIKDY nejsou při grupování mazány, jen sdílejí `canonicalId`.
 *
 * Grupovací model zvolený před destruktivním mergem: recovery je triviální (ungroup =
 * návrat k vlastnímu kanonickému titulu), žádná migrace lokálních souborů, kapitol
 * ani trackerů není potřeba - vazby zůstávají na zdrojových řadách nedotčené.
 *
 * Po migraci v56 má každý zdrojový záznam vlastní kanonický titul 1:1 (id `ct-<mangaId>`);
 * teprve uživatelem potvrzené grupování je sdružuje.
 */
@Entity(tableName = "canonical_title")
data class CanonicalTitleEntity(
    @PrimaryKey val id: String,
    /** Zobrazovaný název díla - při grupování zvolený (typicky nejlepší zdrojový název). */
    val displayTitle: String,
    val createdAt: Long,
)
