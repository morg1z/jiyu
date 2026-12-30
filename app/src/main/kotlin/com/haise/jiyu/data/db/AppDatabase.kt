package com.haise.jiyu.data.db

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.haise.jiyu.data.db.entity.CategoryEntity
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.PendingDownloadCleanup
import com.haise.jiyu.data.db.entity.ChapterFeedStateEntity
import com.haise.jiyu.data.db.entity.CustomSourceEntity
import com.haise.jiyu.data.db.entity.DownloadStatus
import com.haise.jiyu.data.db.entity.GlossaryEntity
import com.haise.jiyu.data.db.entity.MangaCategoryEntity
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.data.db.entity.MangaNoteEntity
import com.haise.jiyu.data.db.entity.MangaTagEntity
import com.haise.jiyu.data.db.entity.ReadHistoryEntity
import com.haise.jiyu.data.db.entity.SourceResolutionEntity
import com.haise.jiyu.data.db.entity.TranslatedNovelEntity
import com.haise.jiyu.data.db.entity.ManualTranslationEntity
import com.haise.jiyu.data.db.entity.TranslatedPageEntity

class Converters {
    @TypeConverter
    fun fromDownloadStatus(status: DownloadStatus): String = status.name

    @TypeConverter
    fun toDownloadStatus(value: String): DownloadStatus =
        runCatching { DownloadStatus.valueOf(value) }.getOrDefault(DownloadStatus.ERROR)
}

@Database(
    entities = [
        MangaEntity::class,
        com.haise.jiyu.data.db.entity.CanonicalTitleEntity::class,
        ChapterEntity::class,
        PendingDownloadCleanup::class,
        ChapterFeedStateEntity::class,
        TranslatedPageEntity::class,
        CategoryEntity::class,
        MangaCategoryEntity::class,
        CustomSourceEntity::class,
        ReadHistoryEntity::class,
        com.haise.jiyu.data.db.entity.NotificationEventEntity::class,
        MangaNoteEntity::class,
        MangaTagEntity::class,
        TranslatedNovelEntity::class,
        GlossaryEntity::class,
        com.haise.jiyu.data.db.entity.GlossarySuggestionEntity::class,
        ManualTranslationEntity::class,
        SourceResolutionEntity::class,
        com.haise.jiyu.data.db.entity.PageBookmarkEntity::class,
    ],
    version = 62,
    exportSchema = true,
)
@TypeConverters(Converters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun mangaDao(): MangaDao
    abstract fun canonicalTitleDao(): CanonicalTitleDao
    abstract fun chapterDao(): ChapterDao
    abstract fun translatedPageDao(): TranslatedPageDao
    abstract fun translatedNovelDao(): TranslatedNovelDao
    abstract fun categoryDao(): CategoryDao
    abstract fun customSourceDao(): CustomSourceDao
    abstract fun readHistoryDao(): ReadHistoryDao
    abstract fun mangaNoteDao(): MangaNoteDao
    abstract fun mangaTagDao(): MangaTagDao
    abstract fun glossaryDao(): GlossaryDao
    abstract fun glossarySuggestionDao(): GlossarySuggestionDao
    abstract fun manualTranslationDao(): ManualTranslationDao
    abstract fun sourceResolutionDao(): SourceResolutionDao
    abstract fun pageBookmarkDao(): PageBookmarkDao

    companion object {
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE manga ADD COLUMN lastReadAt INTEGER NOT NULL DEFAULT 0")
            }
        }
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE chapter ADD COLUMN scanlationGroup TEXT")
                // Verze 5 zavedla kategorie (CategoryEntity/MangaCategoryEntity) - chybely
                // tu CREATE TABLE prikazy, takze migrace z realneho v4 DB by spadla na
                // chybejicich tabulkach i pres "uspesnou" migraci scanlationGroup sloupce.
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS `category` (
                        `id` TEXT NOT NULL, `name` TEXT NOT NULL,
                        `colorHex` TEXT NOT NULL DEFAULT '#8B5CF6', PRIMARY KEY(`id`)
                    )"""
                )
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS `manga_category` (
                        `mangaId` TEXT NOT NULL, `categoryId` TEXT NOT NULL,
                        PRIMARY KEY(`mangaId`, `categoryId`),
                        FOREIGN KEY(`mangaId`) REFERENCES `manga`(`id`) ON DELETE CASCADE,
                        FOREIGN KEY(`categoryId`) REFERENCES `category`(`id`) ON DELETE CASCADE
                    )"""
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_manga_category_categoryId` ON `manga_category` (`categoryId`)"
                )
            }
        }
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS `custom_source` (
                        `id` TEXT NOT NULL, `name` TEXT NOT NULL, `baseUrl` TEXT NOT NULL,
                        PRIMARY KEY(`id`)
                    )"""
                )
            }
        }
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE custom_source ADD COLUMN listItemSelector TEXT")
                db.execSQL("ALTER TABLE custom_source ADD COLUMN titleLinkSelector TEXT")
                db.execSQL("ALTER TABLE custom_source ADD COLUMN descriptionSelector TEXT")
                db.execSQL("ALTER TABLE custom_source ADD COLUMN statusSelector TEXT")
                db.execSQL("ALTER TABLE custom_source ADD COLUMN chapterListSelector TEXT")
                db.execSQL("ALTER TABLE custom_source ADD COLUMN pageImageSelector TEXT")
            }
        }
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS `read_history` (
                        `chapterId` TEXT NOT NULL PRIMARY KEY,
                        `mangaId` TEXT NOT NULL,
                        `mangaTitle` TEXT NOT NULL,
                        `coverUrl` TEXT,
                        `chapterName` TEXT NOT NULL,
                        `readAt` INTEGER NOT NULL
                    )"""
                )
            }
        }
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE manga ADD COLUMN readerDirectionOverride TEXT")
            }
        }
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE manga ADD COLUMN author TEXT")
                db.execSQL("ALTER TABLE manga ADD COLUMN artist TEXT")
                db.execSQL("ALTER TABLE manga ADD COLUMN genres TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE manga ADD COLUMN year INTEGER")
            }
        }
        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_manga_inLibrary` ON `manga` (`inLibrary`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_manga_lastReadAt` ON `manga` (`lastReadAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_chapter_mangaId` ON `chapter` (`mangaId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_chapter_read` ON `chapter` (`read`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_chapter_downloadStatus` ON `chapter` (`downloadStatus`)")
            }
        }
        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE manga ADD COLUMN autoDownload INTEGER NOT NULL DEFAULT 0")
            }
        }
        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS `manga_note` (
                        `mangaId` TEXT NOT NULL,
                        `content` TEXT NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`mangaId`)
                    )"""
                )
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS `manga_tag` (
                        `mangaId` TEXT NOT NULL,
                        `tag` TEXT NOT NULL,
                        PRIMARY KEY(`mangaId`, `tag`)
                    )"""
                )
            }
        }
        val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE manga ADD COLUMN userRating INTEGER")
            }
        }
        val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE manga ADD COLUMN contentType TEXT NOT NULL DEFAULT 'MANGA'")
            }
        }
        val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE chapter ADD COLUMN volume TEXT")
            }
        }
        val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE manga ADD COLUMN excludeFromUpdates INTEGER NOT NULL DEFAULT 0")
            }
        }
        val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE manga ADD COLUMN malId INTEGER")
                db.execSQL("ALTER TABLE manga ADD COLUMN malScore REAL")
                db.execSQL("ALTER TABLE manga ADD COLUMN malStatus TEXT")
            }
        }
        val MIGRATION_18_19 = object : Migration(18, 19) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE custom_source ADD COLUMN contentType TEXT NOT NULL DEFAULT 'MANGA'")
            }
        }
        val MIGRATION_19_20 = object : Migration(19, 20) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE manga ADD COLUMN addedAt INTEGER NOT NULL DEFAULT 0")
            }
        }
        val MIGRATION_20_21 = object : Migration(20, 21) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE manga ADD COLUMN readingStatus TEXT")
            }
        }
        val MIGRATION_21_22 = object : Migration(21, 22) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Indices that were declared on ReadHistoryEntity but missing in MIGRATION_7_8 SQL
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_read_history_readAt` ON `read_history` (`readAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_read_history_mangaId` ON `read_history` (`mangaId`)")
                // Index for observeUpdates ORDER BY c.dateUpload DESC
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_chapter_dateUpload` ON `chapter` (`dateUpload`)")
            }
        }
        val MIGRATION_22_23 = object : Migration(22, 23) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE manga ADD COLUMN kitsuId TEXT")
                db.execSQL("ALTER TABLE manga ADD COLUMN kitsuScore REAL")
                db.execSQL("ALTER TABLE manga ADD COLUMN mangaUpdatesId INTEGER")
            }
        }
        val MIGRATION_23_24 = object : Migration(23, 24) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // manga — chybějící indexy z entit (sourceId, composite, nové sort indexy)
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_manga_sourceId` ON `manga` (`sourceId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_manga_inLibrary_sourceId` ON `manga` (`inLibrary`, `sourceId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_manga_title` ON `manga` (`title`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_manga_addedAt` ON `manga` (`addedAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_manga_lastUpdated` ON `manga` (`lastUpdated`)")
                // chapter — chybějící composite a chapterNumber index
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_chapter_mangaId_read` ON `chapter` (`mangaId`, `read`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_chapter_mangaId_chapterNumber` ON `chapter` (`mangaId`, `chapterNumber`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_chapter_chapterNumber` ON `chapter` (`chapterNumber`)")
            }
        }
        val MIGRATION_24_25 = object : Migration(24, 25) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE manga ADD COLUMN readingTimeMs INTEGER NOT NULL DEFAULT 0")
            }
        }
        val MIGRATION_25_26 = object : Migration(25, 26) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS `translated_novel` (
                        `id` TEXT NOT NULL,
                        `translatedText` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )"""
                )
            }
        }
        val MIGRATION_26_27 = object : Migration(26, 27) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS `glossary_entry` (
                        `id` TEXT NOT NULL,
                        `mangaId` TEXT NOT NULL,
                        `sourceTerm` TEXT NOT NULL,
                        `targetTerm` TEXT NOT NULL,
                        `targetLanguage` TEXT NOT NULL,
                        PRIMARY KEY(`id`)
                    )"""
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_glossary_entry_mangaId_targetLanguage` ON `glossary_entry` (`mangaId`, `targetLanguage`)")
            }
        }
        val MIGRATION_27_28 = object : Migration(27, 28) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE manga ADD COLUMN isFavorite INTEGER NOT NULL DEFAULT 0")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_manga_isFavorite` ON `manga` (`isFavorite`)")
            }
        }
        val MIGRATION_28_29 = object : Migration(28, 29) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS `manual_translation` (
                        `id` TEXT NOT NULL,
                        `chapterId` TEXT NOT NULL,
                        `pageIndex` INTEGER NOT NULL,
                        `originalText` TEXT NOT NULL,
                        `text` TEXT NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )"""
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_manual_translation_chapterId_pageIndex` ON `manual_translation` (`chapterId`, `pageIndex`)")
            }
        }
        val MIGRATION_29_30 = object : Migration(29, 30) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE chapter ADD COLUMN groupsJson TEXT")
            }
        }
        val MIGRATION_30_31 = object : Migration(30, 31) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE manga ADD COLUMN demographic TEXT")
                db.execSQL("ALTER TABLE manga ADD COLUMN translationCompleted INTEGER")
                db.execSQL("ALTER TABLE manga ADD COLUMN hasAnime INTEGER")
                db.execSQL("ALTER TABLE manga ADD COLUMN finalChapter TEXT")
            }
        }
        val MIGRATION_31_32 = object : Migration(31, 32) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE chapter ADD COLUMN lastReadAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE chapter ADD COLUMN lastScrollOffset INTEGER NOT NULL DEFAULT 0")
            }
        }
        val MIGRATION_32_33 = object : Migration(32, 33) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE manga ADD COLUMN rating REAL")
                db.execSQL("ALTER TABLE manga ADD COLUMN followCount INTEGER")
                db.execSQL("ALTER TABLE manga ADD COLUMN rank INTEGER")
                db.execSQL("ALTER TABLE manga ADD COLUMN alternateTitles TEXT NOT NULL DEFAULT ''")
            }
        }
        val MIGRATION_33_34 = object : Migration(33, 34) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE chapter ADD COLUMN discoveredAt INTEGER NOT NULL DEFAULT 0")
            }
        }
        val MIGRATION_34_35 = object : Migration(34, 35) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE chapter ADD COLUMN verifiedPageCount INTEGER")
                db.execSQL("ALTER TABLE chapter ADD COLUMN isFallbackSource INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE chapter ADD COLUMN fallbackChapterId TEXT")
            }
        }
        val MIGRATION_35_36 = object : Migration(35, 36) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE glossary_entry ADD COLUMN protectExact INTEGER NOT NULL DEFAULT 0")
            }
        }
        val MIGRATION_36_37 = object : Migration(36, 37) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE manual_translation ADD COLUMN offsetXDp REAL")
                db.execSQL("ALTER TABLE manual_translation ADD COLUMN offsetYDp REAL")
            }
        }
        val MIGRATION_37_38 = object : Migration(37, 38) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE manga ADD COLUMN translationContextNote TEXT")
            }
        }
        val MIGRATION_38_39 = object : Migration(38, 39) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // getMangaByUrl a observeUpdates() na tyhle sloupce filtrovaly/radily bez
                // indexu (viz audit) - dateUpload uz index ma, ale observeUpdates() od te
                // doby prešlo na discoveredAt.
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_manga_url` ON `manga` (`url`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_chapter_discoveredAt` ON `chapter` (`discoveredAt`)")
            }
        }
        val MIGRATION_39_40 = object : Migration(39, 40) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // propagateReadProgressToLinkedChapters běží při KAŽDÉM otočení stránky a filtruje
                // WHERE fallbackChapterId=? bez indexu = full scan tabulky kapitol na stránku (audit).
                // deleteOlderThan v translated_* tabulkách dělal totéž na createdAt.
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_chapter_fallbackChapterId` ON `chapter` (`fallbackChapterId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_translated_page_createdAt` ON `translated_page` (`createdAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_translated_novel_createdAt` ON `translated_novel` (`createdAt`)")
            }
        }
        val MIGRATION_40_41 = object : Migration(40, 41) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // contentType doposud nesla cista zdrojova defaulta ("MANGA" z SManga) -
                // proto se v knihovne objevovaly spatne tagy (Vagabond jako Manhwa).
                // Flag rozlisuje hodnotu overenou katalogovym oracle
                // (MangaRepository.verifyContentType) od neovereneho defaultu.
                db.execSQL("ALTER TABLE manga ADD COLUMN contentTypeVerified INTEGER NOT NULL DEFAULT 0")
            }
        }
        val MIGRATION_41_42 = object : Migration(41, 42) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // contentTypeVerified zapsal puvodni matcher, ktery umel jen presnou
                // normalizovanou shodu a ComicK search nevracel md_titles - tituly jako
                // "+99 Reinforced Wooden Stick" (ComicK: "99 Reinforced Wood Stick")
                // se oznacily "overeno" bez nalezu a zustaly spatne navzdy. Po
                // zlepseni parovani (md_titles + token-subset) se vsechny preveri
                // pri pristim refreshi - jednorazove, flag se hned zapise znovu.
                db.execSQL("UPDATE manga SET contentTypeVerified = 0")
            }
        }
        val MIGRATION_42_43 = object : Migration(42, 43) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Matcher se naucil treti uroven (squash = shoda po odstraneni mezer)
                // pro zdroje se slepenym pravopisem nazvu - comick.art ma napr.
                // "+99 ReinforcedWooden Stick", ComicK "... Wooden Stick". Tituly
                // oznacene "overeno" bez nalezu se po te zmeni na spravny typ.
                db.execSQL("UPDATE manga SET contentTypeVerified = 0")
            }
        }
        val MIGRATION_43_44 = object : Migration(43, 44) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // TR-5: rucni opravy dostaly cilovy jazyk - bez nej se napr. ceska
                // oprava aplikovala i na anglicky prepocet te same bubliny.
                // Existujici radky jazyk nemaji a zpetne ho nedozjistime - osvoji
                // se vychozim cilem appky 'Czech': opravy zustanou videt tam, kde
                // nejspis vznikly, a do ciziho jazyka se nikdy nepropasou.
                db.execSQL("ALTER TABLE manual_translation ADD COLUMN targetLanguage TEXT NOT NULL DEFAULT 'Czech'")
                // id: "chapterId::pageIndex::orig" -> "chapterId::pageIndex::lang::orig".
                // suffix se odpocita od konce PREFIXU (chapterId + pageIndex), ne od
                // sloupce originalText - ten drzi NEZNORMALIZOVANY text, zatimco v id
                // je normalizovany (normalizeOriginal); prepocet ze sloupce by pri
                // rozdilnych mezerach vyrobil jine id, nez melo.
                db.execSQL(
                    """UPDATE manual_translation
                        SET id = chapterId || '::' || pageIndex || '::' || targetLanguage || '::' ||
                            substr(id, length(chapterId) + length(pageIndex) + 5)"""
                )
            }
        }
        val MIGRATION_44_45 = object : Migration(44, 45) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Jazyk kapitoly - agregatory (ComicK, comickart) vraci jednu logickou
                // kapitolu per jazyk; bez sloupce se v UI michaly EN a ne-EN verze
                // jako nerozlisitelne duplicity. Existujici radky zustanou NULL
                // a doplni se az pri dalsim refreshi (preferEnglishChapters se
                // chova jen tam, kde se jazyky skutecne michaji).
                db.execSQL("ALTER TABLE chapter ADD COLUMN language TEXT")
            }
        }
        val MIGRATION_45_46 = object : Migration(45, 46) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Trvale vazani manga -> Comick Library API entry (opaque HID string,
                // nikdy cislo). Slug ukladat nemuzeme - je mutable; chapter hid patri
                // do chapter.url. Index pro findByComickHid pri importu/sync.
                db.execSQL("ALTER TABLE manga ADD COLUMN comickHid TEXT")
                db.execSQL("CREATE INDEX index_manga_comickHid ON manga(comickHid)")
            }
        }
        val MIGRATION_46_47 = object : Migration(46, 47) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Zapamatovany realny zdroj pro ComicK titul (viz MangaEntity.resolvedMangaId).
                // Index: propagateReadProgressToLinkedChapters filtruje resolvedMangaId pri
                // kazdem otoceni stranky.
                db.execSQL("ALTER TABLE manga ADD COLUMN resolvedMangaId TEXT")
                db.execSQL("CREATE INDEX index_manga_resolvedMangaId ON manga(resolvedMangaId)")
            }
        }
        val MIGRATION_47_48 = object : Migration(47, 48) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Audit M4/M6/M9: razitka pro konvergenci backfillu (nepokouset se
                // donekonecna o neexistujici detaily/kapitoly) a conflict resolution
                // Comick pull syncu (remote status prepisuje jen kdyz je novejsi nez
                // posledni lokalni zapis - viz MangaEntity.statusUpdatedAt).
                db.execSQL("ALTER TABLE manga ADD COLUMN detailFetchedAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE manga ADD COLUMN lastChapterRefreshAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE manga ADD COLUMN statusUpdatedAt INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_48_49 = object : Migration(48, 49) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Cache resoluce ComicK titulu na realny zdroj vcetne seznamu vsech
                // nalezenych kandidatu - viz SourceResolutionEntity. Drzi ji ctecka pro
                // prepinac zdroju a resolver pro preskoceni refreshu, dokud nepribyla
                // nova kapitola.
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS `source_resolution` (
                        `comickMangaId` TEXT NOT NULL PRIMARY KEY,
                        `resolvedMangaId` TEXT NOT NULL,
                        `candidatesJson` TEXT NOT NULL,
                        `comicKLastChapter` REAL NOT NULL,
                        `resolvedLastChapter` REAL NOT NULL,
                        `resolvedAt` INTEGER NOT NULL)"""
                )
            }
        }

        val MIGRATION_49_50 = object : Migration(49, 50) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // JIYU-02/05: oddeleni casu semanticke zmeny progressu od lastReadAt + writer
                // tie-break pro deterministickou synchronizaci. Nedestruktivni - ctyri plain
                // ADD COLUMN s defaulty, zadny rebuild tabulek. Backfill progressUpdatedAt z
                // lastReadAt je nejlepsi dostupny odhad (starsi data presny cas zmeny nemaji);
                // u unread/resetovanych radek (lastReadAt=0) zustava 0 = "nevim", coz je pro
                // LWW konzervativni, ne destruktivni. libraryStateChangedAt se backfilluje
                // z addedAt jen u titulu v knihovne - u ostatnich zustava 0 (nevim).
                db.execSQL("ALTER TABLE chapter ADD COLUMN progressUpdatedAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE chapter ADD COLUMN progressWriterId TEXT NOT NULL DEFAULT ''")
                db.execSQL("UPDATE chapter SET progressUpdatedAt = lastReadAt WHERE lastReadAt > 0")
                db.execSQL("ALTER TABLE manga ADD COLUMN libraryStateChangedAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE manga ADD COLUMN libraryStateWriterId TEXT NOT NULL DEFAULT ''")
                db.execSQL("UPDATE manga SET libraryStateChangedAt = addedAt WHERE inLibrary = 1 AND addedAt > 0")
            }
        }

        val MIGRATION_51_52 = object : Migration(51, 52) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // JIYU-22: eventova historie - PK chapterId (upsert prepisoval re-reads)
                // meni se na autoincrement id, chapterId zustava indexovany sloupec.
                // SQLite neda zmenit PK jinak nez recreate+copy; data se zachovavaji.
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS `read_history_new` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `chapterId` TEXT NOT NULL,
                        `mangaId` TEXT NOT NULL,
                        `mangaTitle` TEXT NOT NULL,
                        `coverUrl` TEXT,
                        `chapterName` TEXT NOT NULL,
                        `readAt` INTEGER NOT NULL
                    )"""
                )
                db.execSQL(
                    """INSERT INTO `read_history_new` (chapterId, mangaId, mangaTitle, coverUrl, chapterName, readAt)
                       SELECT chapterId, mangaId, mangaTitle, coverUrl, chapterName, readAt FROM `read_history`"""
                )
                db.execSQL("DROP TABLE `read_history`")
                db.execSQL("ALTER TABLE `read_history_new` RENAME TO `read_history`")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_read_history_mangaId` ON `read_history` (`mangaId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_read_history_readAt` ON `read_history` (`readAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_read_history_chapterId` ON `read_history` (`chapterId`)")
            }
        }

        val MIGRATION_52_53 = object : Migration(52, 53) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // JIYU-12: identita obsahu v cache prekladu novel - bez ni se po editaci
                // kapitoly u zdroje serviroval preklad stare verze (klic je pozicni).
                // Prázdna hodnota = legacy radek, politika duvery viz getCachedNovel.
                db.execSQL("ALTER TABLE `translated_novel` ADD COLUMN `sourceHash` TEXT NOT NULL DEFAULT ''")
            }
        }

        /** JIYU-109/116: watermark tabulka pro bezpečný inkrementální fetch kapitol
         * (ComicK). Nedestruktivní - jen pomocná tabulka mimo uživatelská data.
         * Pre-seed pro existující ComicK tituly, které už prošly úspěšným plným
         * refreshem (lastChapterRefreshAt > 0 a mají hostitelské kapitoly v DB):
         * zabrání nárazové vlně full scanů hned po upgradu, zatímco periodický
         * 7denní safety-net i `total` rekonciliace je dál chrání. */
        val MIGRATION_56_57 = object : Migration(56, 57) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `chapter_feed_state` (" +
                        "`mangaId` TEXT NOT NULL, " +
                        "`lastFullScanAt` INTEGER NOT NULL, " +
                        "`lastRemoteTotal` INTEGER, " +
                        "`lastRemoteTopChapter` REAL, " +
                        "`lastRemotePage1Fingerprint` TEXT, " +
                        "PRIMARY KEY(`mangaId`))"
                )
                db.execSQL(
                    "INSERT OR IGNORE INTO `chapter_feed_state` (mangaId, lastFullScanAt) " +
                        "SELECT m.id, m.lastChapterRefreshAt FROM manga m " +
                        "WHERE m.sourceId = 'comick' AND m.lastChapterRefreshAt > 0 " +
                        "AND EXISTS (SELECT 1 FROM chapter c WHERE c.mangaId = m.id AND c.isFallbackSource = 0)"
                )
            }
        }

        /**
         * Audit OCR-14 + SRC-08:
         * - translated_page: contentHash (otisk obrázku) a glossaryHash (otisk glosáře)
         *   pro zneplatnění zastaralého překladu po re-releasu stránky nebo úpravě glosáře.
         * - custom_source: language a nsfw, aby instalace z katalogu nezahazovala jazyk a 18+ filtr.
         */
        val MIGRATION_59_60 = object : Migration(59, 60) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `translated_page` ADD COLUMN `contentHash` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `translated_page` ADD COLUMN `glossaryHash` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `custom_source` ADD COLUMN `language` TEXT NOT NULL DEFAULT 'en'")
                db.execSQL("ALTER TABLE `custom_source` ADD COLUMN `nsfw` INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_58_59 = object : Migration(58, 59) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS pending_download_cleanup (" +
                        "chapterId TEXT NOT NULL PRIMARY KEY, path TEXT NOT NULL, " +
                        "automatic INTEGER NOT NULL, detached INTEGER NOT NULL)",
                )
            }
        }

        /** A1.1b: navrhy kandidatu do glosare - strojove detekovana opakovana vlastni jmena
         * z OCR textu, cekajici na odsouhlaseni uzivatelem (viz GlossarySuggestionEntity). */
        val MIGRATION_57_58 = object : Migration(57, 58) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `glossary_suggestion` (" +
                        "`id` TEXT NOT NULL, " +
                        "`mangaId` TEXT NOT NULL, " +
                        "`sourceTerm` TEXT NOT NULL, " +
                        "`occurrenceCount` INTEGER NOT NULL, " +
                        "`chapterRunCount` INTEGER NOT NULL, " +
                        "`lastSeenAt` INTEGER NOT NULL, " +
                        "`status` TEXT NOT NULL, " +
                        "PRIMARY KEY(`id`))"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_glossary_suggestion_mangaId` " +
                        "ON `glossary_suggestion` (`mangaId`)"
                )
            }
        }

        /** JIYU-32: kanonicke tituly - identita dila oddelena od zdrojovych zaznamu.
         * Backfill 1:1: kazdy existujici zaznam dostane vlastni kanonicky titul
         * (id ct-<mangaId>), grupovani az uzivatelskym potvrzenim v detektoru duplicit. */
        val MIGRATION_55_56 = object : Migration(55, 56) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `canonical_title` (" +
                        "`id` TEXT NOT NULL PRIMARY KEY, " +
                        "`displayTitle` TEXT NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL)"
                )
                db.execSQL("ALTER TABLE `manga` ADD COLUMN `canonicalId` TEXT NOT NULL DEFAULT ''")
                db.execSQL(
                    "INSERT OR IGNORE INTO `canonical_title` (id, displayTitle, createdAt) " +
                        "SELECT 'ct-' || id, title, COALESCE(addedAt, 0) FROM manga"
                )
                db.execSQL("UPDATE `manga` SET `canonicalId` = 'ct-' || id")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_manga_canonicalId` ON `manga` (`canonicalId`)")
            }
        }

        /** JIYU-41: covering index pro feed novinek - baseline scan (MIN discoveredAt
         * per manga) jede index-only misto full scanu tabulky. Zmereno na SM-S948B
         * pri 290k kapitolach: feed dotaz 570 ms -> 114 ms (V4 rewrite + tento index). */
        val MIGRATION_54_55 = object : Migration(54, 55) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_chapter_mangaId_discoveredAt` ON `chapter` (`mangaId`, `discoveredAt`)")
            }
        }

        val MIGRATION_53_54 = object : Migration(53, 54) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // JIYU-114: idempotentni evidence dorucenych notifikaci. Pre-seed z
                // existujicich kapitol - bez nej by prvni beh po upgradu znovu
                // notifikoval novinky objevene v poslednich 48h pred updatetem.
                // Language se u legacy radku uklada surove (COALESCE) - rodinna
                // normalizace probehne az u nove vkladanych zaznamu; rozpor se
                // projevi jen u pomlckovych variant ('en-us'), coz je akceptovatelna
                // hrana zdokumentovana v trackeru.
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `notification_event` (" +
                        "`mangaId` TEXT NOT NULL, " +
                        "`chapterNumber` REAL NOT NULL, " +
                        "`language` TEXT NOT NULL, " +
                        "`chapterUrl` TEXT NOT NULL, " +
                        "`deliveredAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`mangaId`, `chapterNumber`, `language`, `chapterUrl`))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_notification_event_mangaId` ON `notification_event` (`mangaId`)")
                db.execSQL(
                    "INSERT OR IGNORE INTO `notification_event` (mangaId, chapterNumber, language, chapterUrl, deliveredAt) " +
                        "SELECT mangaId, chapterNumber, COALESCE(language, ''), url, COALESCE(discoveredAt, 0) " +
                        "FROM chapter WHERE discoveredAt > 0"
                )
                // Oddeleni stavu seen od read (JIYU-114): NULL = nevideno v feedu.
                // Legacy radky se povazuji za videne (seenAt=discoveredAt) - jinak by se
                // po upgradu badge zaplavil historickymi novinkami, ktere uzivatel v feedu
                // davno videl (dosavadni pocitadlo se davno vynulovalo). Nove objeveni
                // po upgradu vstupuji jako nevidene spravne.
                db.execSQL("ALTER TABLE `chapter` ADD COLUMN `seenAt` INTEGER")
                db.execSQL("UPDATE `chapter` SET `seenAt` = `discoveredAt` WHERE `discoveredAt` > 0")
            }
        }

        val MIGRATION_50_51 = object : Migration(50, 51) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // JIYU-06: geometricka/ordinalni identita rucnich oprav pro rozliseni
                // duplicitnich replik se stejnym textem. Nedestruktivni - nullable sloupce,
                // existujici radky zustavaji legacy (NULL) a paruji se jen pri unikatnim
                // textu, takze migrace sama nicemu opravu nepreriadi.
                db.execSQL("ALTER TABLE manual_translation ADD COLUMN centerX REAL")
                db.execSQL("ALTER TABLE manual_translation ADD COLUMN centerY REAL")
                db.execSQL("ALTER TABLE manual_translation ADD COLUMN occurrenceOrdinal INTEGER")
            }
        }

        val MIGRATION_60_61 = object : Migration(60, 61) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DROP INDEX IF EXISTS `index_chapter_mangaId`")
                db.execSQL("DROP INDEX IF EXISTS `index_chapter_chapterNumber`")
                db.execSQL("DROP INDEX IF EXISTS `index_chapter_read`")
                db.execSQL("DROP INDEX IF EXISTS `index_chapter_mangaId_chapterNumber`")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_chapter_mangaId_chapterNumber_read_id` ON `chapter` (`mangaId`, `chapterNumber`, `read`, `id`)")
            }
        }

        val MIGRATION_61_62 = object : Migration(61, 62) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS `page_bookmark` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `mangaId` TEXT NOT NULL,
                        `chapterId` TEXT NOT NULL,
                        `chapterName` TEXT NOT NULL,
                        `pageIndex` INTEGER NOT NULL,
                        `pageUrl` TEXT NOT NULL,
                        `note` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL
                    )"""
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_page_bookmark_mangaId` ON `page_bookmark` (`mangaId`)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_page_bookmark_chapterId_pageIndex` ON `page_bookmark` (`chapterId`, `pageIndex`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_page_bookmark_createdAt` ON `page_bookmark` (`createdAt`)")
            }
        }

        /**
         * VŠECHNY migrace v pořadí - jediný zdroj pravdy pro [com.haise.jiyu.di.AppModule] i testy. Dřív je
         * AppModule i migrační test vypisovaly každý zvlášť, takže zapomenutá migrace v jednom místě prošla
         * bez povšimnutí (a v produkci by appka po aktualizaci spadla na "migrace nenalezena").
         */
        val ALL_MIGRATIONS: Array<Migration> = arrayOf(
            MIGRATION_3_4,
            MIGRATION_4_5,
            MIGRATION_5_6,
            MIGRATION_6_7,
            MIGRATION_7_8,
            MIGRATION_8_9,
            MIGRATION_9_10,
            MIGRATION_10_11,
            MIGRATION_11_12,
            MIGRATION_12_13,
            MIGRATION_13_14,
            MIGRATION_14_15,
            MIGRATION_15_16,
            MIGRATION_16_17,
            MIGRATION_17_18,
            MIGRATION_18_19,
            MIGRATION_19_20,
            MIGRATION_20_21,
            MIGRATION_21_22,
            MIGRATION_22_23,
            MIGRATION_23_24,
            MIGRATION_24_25,
            MIGRATION_25_26,
            MIGRATION_26_27,
            MIGRATION_27_28,
            MIGRATION_28_29,
            MIGRATION_29_30,
            MIGRATION_30_31,
            MIGRATION_31_32,
            MIGRATION_32_33,
            MIGRATION_33_34,
            MIGRATION_34_35,
            MIGRATION_35_36,
            MIGRATION_36_37,
            MIGRATION_37_38,
            MIGRATION_38_39,
            MIGRATION_39_40,
            MIGRATION_40_41,
            MIGRATION_41_42,
            MIGRATION_42_43,
            MIGRATION_43_44,
            MIGRATION_44_45,
            MIGRATION_45_46,
            MIGRATION_46_47,
            MIGRATION_47_48,
            MIGRATION_48_49,
            MIGRATION_49_50,
            MIGRATION_51_52,
            MIGRATION_50_51,
            MIGRATION_52_53,
            MIGRATION_53_54,
            MIGRATION_54_55,
            MIGRATION_55_56,
            MIGRATION_56_57,
            MIGRATION_57_58,
            MIGRATION_58_59,
            MIGRATION_59_60,
            MIGRATION_60_61,
            MIGRATION_61_62,
        )
    }
}
