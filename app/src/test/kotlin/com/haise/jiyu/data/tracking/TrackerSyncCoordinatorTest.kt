package com.haise.jiyu.data.tracking

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.haise.jiyu.anilist.AniListRepository
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.security.SecureCredentialStore
import com.haise.jiyu.settings.ComickSyncMode
import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.settings.TrackerWatermarkPrefix
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class TrackerSyncCoordinatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val aniList = mockk<AniListRepository>(relaxed = true)
    private val mal = mockk<MalRepository>(relaxed = true)
    private val kitsu = mockk<KitsuRepository>(relaxed = true)
    private val mu = mockk<MangaUpdatesRepository>(relaxed = true)
    private val comick = mockk<ComickRepository>(relaxed = true)
    private val comickAuth = mockk<ComickAuthManager>(relaxed = true)
    private val settings = mockk<SettingsRepository>(relaxed = true)
    private val coordinator = TrackerSyncCoordinator(aniList, mal, kitsu, mu, comick, comickAuth, settings)

    private fun manga(
        malId: Int? = null,
        kitsuId: String? = null,
        muId: Long? = null,
        comickHid: String? = null,
    ) = MangaEntity(
        id = "m1", sourceId = "s", url = "/m", title = "Title", coverUrl = null, description = null, status = null,
        malId = malId, kitsuId = kitsuId, mangaUpdatesId = muId, comickHid = comickHid,
    )

    private val chapter = ChapterEntity(
        id = "c1", mangaId = "m1", sourceId = "s", url = "/c", name = "Ch 12", chapterNumber = 12f, dateUpload = 0L,
    )

    private fun chapter(num: Float) = ChapterEntity(
        id = "c_$num", mangaId = "m1", sourceId = "s", url = "/c/$num", name = "Ch $num", chapterNumber = num, dateUpload = 0L,
    )

    private fun createRealSettings(file: File): Pair<SettingsRepository, CoroutineScope> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dataStore = PreferenceDataStoreFactory.create(scope = scope) { file }
        return SettingsRepository(dataStore) to scope
    }

    @Test
    fun `only the trackers the title is linked to are called`() = runTest {
        coordinator.syncReadProgress(manga(malId = 42), chapter)

        coVerify(exactly = 1) { aniList.updateProgress("m1", "Title", 12f) }
        coVerify(exactly = 1) { mal.updateMangaStatus(42, "reading", null, 12) }
        coVerify(exactly = 0) { kitsu.updateProgress(any(), any()) }
        coVerify(exactly = 0) { mu.updateProgress(any(), any()) }
    }

    @Test
    fun `a failing tracker does not stop the others`() = runTest {
        coEvery { mal.updateMangaStatus(any(), any(), any(), any()) } throws IllegalStateException("token expired")

        coordinator.syncReadProgress(manga(malId = 42, kitsuId = "k1", muId = 7L), chapter)

        coVerify(exactly = 1) { kitsu.updateProgress("k1", 12) }
        coVerify(exactly = 1) { mu.updateProgress(7L, 12) }
    }

    @Test
    fun `comick progress pushes only in twoway mode with granted write scope`() = runTest {
        every { settings.comickSyncMode } returns flowOf(ComickSyncMode.TWOWAY)
        every { comickAuth.hasWriteScope } returns flowOf(true)

        coordinator.syncReadProgress(manga(comickHid = "h1"), chapter)

        coVerify(exactly = 1) { comick.updateProgress("h1", 12f, null) }
    }

    @Test
    fun `comick progress push is skipped when sync mode is off`() = runTest {
        every { settings.comickSyncMode } returns flowOf(ComickSyncMode.OFF)
        every { comickAuth.hasWriteScope } returns flowOf(true)

        coordinator.syncReadProgress(manga(comickHid = "h1"), chapter)

        coVerify(exactly = 0) { comick.updateProgress(any(), any(), any()) }
    }

    @Test
    fun `comick progress push is skipped when the user withheld write scope`() = runTest {
        every { settings.comickSyncMode } returns flowOf(ComickSyncMode.TWOWAY)
        every { comickAuth.hasWriteScope } returns flowOf(false)

        coordinator.syncReadProgress(manga(comickHid = "h1"), chapter)

        coVerify(exactly = 0) { comick.updateProgress(any(), any(), any()) }
    }

    @Test
    fun `comick chapters push the exact chapter hid carried in the url`() = runTest {
        every { settings.comickSyncMode } returns flowOf(ComickSyncMode.TWOWAY)
        every { comickAuth.hasWriteScope } returns flowOf(true)
        val comickChapter = chapter.copy(url = "https://api.comick.dev/chapter/abc123")

        coordinator.syncReadProgress(manga(comickHid = "h1"), comickChapter)

        coVerify(exactly = 1) { comick.updateProgress("h1", 12f, "abc123") }
    }

    @Test
    fun `progress that failed to send is sent again`() = runTest {
        coEvery { mal.updateMangaStatus(any(), any(), any(), any()) } throws IllegalStateException("offline") andThen false andThen true
        coEvery { aniList.updateProgress(any(), any(), any()) } returns true

        repeat(5) { coordinator.syncReadProgress(manga(malId = 42), chapter) }

        // Výjimka, odmítnutí a úspěch; další volání už nemají co posílat.
        coVerify(exactly = 3) { mal.updateMangaStatus(42, "reading", null, 12) }
        coVerify(exactly = 1) { aniList.updateProgress("m1", "Title", 12f) }
    }

    @Test
    fun `persisted high watermark survives restart and prevents regression to lower chapter`() = runBlocking {
        val dsFile = File(tempFolder.newFolder("restart"), "settings.preferences_pb")
        val (settings1, scope1) = createRealSettings(dsFile)
        try {
            settings1.setComickSyncMode(ComickSyncMode.TWOWAY)
            every { comickAuth.hasWriteScope } returns flowOf(true)
            coEvery { mal.updateMangaStatus(any(), any(), any(), any()) } returns true
            coEvery { aniList.updateProgress(any(), any(), any()) } returns true
            coEvery { comick.updateProgress(any(), any(), any()) } returns true

            val firstRun = TrackerSyncCoordinator(aniList, mal, kitsu, mu, comick, comickAuth, settings1)
            firstRun.syncReadProgress(manga(malId = 42, comickHid = "h1"), chapter(12.5f))
        } finally {
            scope1.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin()
        }

        // Kopie zapsaného DataStore souboru na novou cestu ověřuje skutečnou perzistenci
        // na disku a současně brání souběhu s procesovým OkioStorage.activeFiles v téže JVM.
        val reopenedFile = File(tempFolder.newFolder("restart_reopened"), "settings.preferences_pb")
        dsFile.copyTo(reopenedFile, overwrite = true)
        val (settings2, scope2) = createRealSettings(reopenedFile)
        try {
            every { comickAuth.hasWriteScope } returns flowOf(true)
            val afterRestart = TrackerSyncCoordinator(aniList, mal, kitsu, mu, comick, comickAuth, settings2)

            // Znovuotevření starší kapitoly nesmí snížit postup na trackeru.
            afterRestart.syncReadProgress(manga(malId = 42, comickHid = "h1"), chapter(5f))
            afterRestart.syncReadProgress(manga(malId = 42, comickHid = "h1"), chapter(12f))
            coVerify(exactly = 1) { mal.updateMangaStatus(42, "reading", null, any()) }
            coVerify(exactly = 1) { aniList.updateProgress("m1", "Title", any()) }
            coVerify(exactly = 1) { comick.updateProgress("h1", any(), any()) }

            // Vyšší kapitola (včetně zlomkové u Comicku) normálně projde.
            afterRestart.syncReadProgress(manga(malId = 42, comickHid = "h1"), chapter(12.6f))
            coVerify(exactly = 1) { comick.updateProgress("h1", 12.6f, null) }

            afterRestart.syncReadProgress(manga(malId = 42, comickHid = "h1"), chapter(15f))
            coVerify(exactly = 1) { mal.updateMangaStatus(42, "reading", null, 15) }
            coVerify(exactly = 1) { aniList.updateProgress("m1", "Title", 15f) }
        } finally {
            scope2.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin()
        }
    }

    @Test
    fun `cancelled push does not persist watermark and retries on next attempt`() = runBlocking {
        val dsFile = File(tempFolder.newFolder("cancel"), "settings.preferences_pb")
        val (realSettings, dsScope) = createRealSettings(dsFile)
        try {
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            var calls = 0
            coEvery { mal.updateMangaStatus(42, "reading", null, 12) } coAnswers {
                calls++
                if (calls == 1) {
                    entered.complete(Unit)
                    gate.await()
                }
                true
            }

            val coord = TrackerSyncCoordinator(aniList, mal, kitsu, mu, comick, comickAuth, realSettings)
            val job = launch { coord.syncReadProgress(manga(malId = 42), chapter(12f)) }
            entered.await()
            job.cancelAndJoin()

            assertFalse(realSettings.getTrackerHighWatermarks().containsKey("${TrackerWatermarkPrefix.MAL}42"))

            coord.syncReadProgress(manga(malId = 42), chapter(12f))
            assertEquals(12, realSettings.getTrackerHighWatermarks()["${TrackerWatermarkPrefix.MAL}42"])
            coVerify(exactly = 2) { mal.updateMangaStatus(42, "reading", null, 12) }
        } finally {
            dsScope.cancel()
        }
    }

    @Test
    fun `concurrent pushes for same tracker serialize without overlap or out-of-order regression`() = runBlocking {
        val dsFile = File(tempFolder.newFolder("concurrent_order"), "settings.preferences_pb")
        val (realSettings, dsScope) = createRealSettings(dsFile)
        try {
            val firstStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val active = AtomicInteger(0)
            val maxConcurrent = AtomicInteger(0)
            val observed = CopyOnWriteArrayList<Int>()

            coEvery { mal.updateMangaStatus(42, "reading", null, any()) } coAnswers {
                val n = arg<Int>(3)
                val now = active.incrementAndGet()
                maxConcurrent.accumulateAndGet(now, ::maxOf)
                try {
                    observed.add(n)
                    if (n == 12) {
                        firstStarted.complete(Unit)
                        releaseFirst.await()
                    }
                    true
                } finally {
                    active.decrementAndGet()
                }
            }

            val coord = TrackerSyncCoordinator(aniList, mal, kitsu, mu, comick, comickAuth, realSettings)
            val job12 = launch(Dispatchers.Default) { coord.syncReadProgress(manga(malId = 42), chapter(12f)) }
            firstStarted.await()
            val job10 = launch(Dispatchers.Default) { coord.syncReadProgress(manga(malId = 42), chapter(10f)) }
            val job15 = launch(Dispatchers.Default) { coord.syncReadProgress(manga(malId = 42), chapter(15f)) }

            releaseFirst.complete(Unit)
            job12.join()
            job10.join()
            job15.join()

            assertEquals("Same tracker+manga must never issue concurrent writes", 1, maxConcurrent.get())
            assertFalse("Lower chapter 10 must not be pushed after chapter 12 succeeded", 10 in observed)
            assertEquals(listOf(12, 15), observed.toList())
        } finally {
            dsScope.cancel()
        }
    }

    @Test
    fun `concurrent failing pushes never leave an unconfirmed watermark stuck`() = runBlocking {
        val dsFile = File(tempFolder.newFolder("concurrent_fail"), "settings.preferences_pb")
        val (realSettings, dsScope) = createRealSettings(dsFile)
        try {
            val firstStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val attempts = AtomicInteger(0)

            coEvery { mal.updateMangaStatus(42, "reading", null, any()) } coAnswers {
                val n = arg<Int>(3)
                val attempt = attempts.incrementAndGet()
                if (attempt == 1 && n == 10) {
                    firstStarted.complete(Unit)
                    releaseFirst.await()
                    false
                } else if (attempt == 2) {
                    false
                } else {
                    true
                }
            }

            val coord = TrackerSyncCoordinator(aniList, mal, kitsu, mu, comick, comickAuth, realSettings)
            val job10 = launch(Dispatchers.Default) { coord.syncReadProgress(manga(malId = 42), chapter(10f)) }
            firstStarted.await()
            val job12 = launch(Dispatchers.Default) { coord.syncReadProgress(manga(malId = 42), chapter(12f)) }
            releaseFirst.complete(Unit)
            job10.join()
            job12.join()

            // Oba selhaly -> žádný neověřený watermark nezůstal viset; ch10 jde znovu odeslat.
            assertTrue(realSettings.getTrackerHighWatermarks().isEmpty())
            coord.syncReadProgress(manga(malId = 42), chapter(10f))
            assertEquals(10, realSettings.getTrackerHighWatermarks()["${TrackerWatermarkPrefix.MAL}42"])
        } finally {
            dsScope.cancel()
        }
    }

    @Test
    fun `tracker logout clears only that tracker watermarks and blocks in-flight write from leaking to next account`() = runBlocking {
        val dsFile = File(tempFolder.newFolder("account_sep"), "settings.preferences_pb")
        val (realSettings, dsScope) = createRealSettings(dsFile)
        try {
            val secureStore = mockk<SecureCredentialStore>(relaxed = true)
            val malAuth = MalAuthManager(secureStore, OkHttpClient(), realSettings)
            coEvery { aniList.updateProgress(any(), any(), any()) } returns true

            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var malCalls = 0
            coEvery { mal.updateMangaStatus(42, "reading", null, any()) } coAnswers {
                malCalls++
                if (malCalls == 1) {
                    entered.complete(Unit)
                    release.await()
                }
                true
            }

            val coord = TrackerSyncCoordinator(aniList, mal, kitsu, mu, comick, comickAuth, realSettings)

            // Účet A nahraje AniList ch20 a rozjede MAL ch20, který zůstane viset v síti.
            coord.syncReadProgress(manga(malId = null), chapter(20f))
            val inFlightMal = launch(Dispatchers.Default) {
                coord.syncReadProgress(manga(malId = 42), chapter(20f))
            }
            entered.await()

            // Během letu požadavku se uživatel odhlásí z MAL (přepíná na účet B).
            malAuth.logout()
            release.complete(Unit)
            inFlightMal.join()

            // Dobíhající push účtu A nesmí zapsat watermark pro MAL, AniList ale zůstane netknutý.
            val stored = realSettings.getTrackerHighWatermarks()
            assertFalse("Stale MAL push must not persist after logout", stored.containsKey("${TrackerWatermarkPrefix.MAL}42"))
            assertEquals(20, stored["${TrackerWatermarkPrefix.ANILIST}m1"])

            // Nový MAL účet B může odeslat kapitolu 5, AniList stále drží 20 a kapitolu 5 nepošle.
            coord.syncReadProgress(manga(malId = 42), chapter(5f))
            coVerify(exactly = 1) { mal.updateMangaStatus(42, "reading", null, 5) }
            coVerify(exactly = 0) { aniList.updateProgress("m1", "Title", 5f) }
        } finally {
            dsScope.cancel()
        }
    }
}
