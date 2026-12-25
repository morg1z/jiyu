package com.haise.jiyu.ui.updates

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.haise.jiyu.R
import com.haise.jiyu.data.db.UpdateItem
import com.haise.jiyu.data.db.entity.DownloadStatus
import com.haise.jiyu.settings.ThemeOption
import com.haise.jiyu.ui.theme.applyPaletteMode
import com.haise.jiyu.ui.theme.useGlassStyle
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Regresní test pro auditní nález UI-05: řádek Novinek musí v klasickém i skleněném
 * stylu vystavovat stejnou akci stažení/opakování a stavy fronty/staženo.
 */
@RunWith(RobolectricTestRunner::class)
class UpdateRowDownloadParityTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        applyPaletteMode(ThemeOption.DARK, glassStyle = false)
    }

    private fun sampleItem(
        sourceId: String = "mangadex",
        status: DownloadStatus = DownloadStatus.NOT_DOWNLOADED,
    ) = UpdateItem(
        chapterId = "ch-1",
        chapterName = "Chapter 12",
        chapterNumber = 12f,
        dateUpload = 1_700_000_000_000L,
        mangaId = "manga-1",
        mangaTitle = "Sample Manga",
        coverUrl = null,
        sourceId = sourceId,
        read = false,
        downloadStatus = status,
    )

    @Test
    fun `classic style exposes clickable download button and invokes callback`() {
        applyPaletteMode(ThemeOption.DARK, glassStyle = false)
        var downloads = 0
        composeRule.setContent {
            UpdateRow(
                item = sampleItem(status = DownloadStatus.NOT_DOWNLOADED),
                sourceName = "",
                onDownload = { downloads++ },
                onOpenChapter = {},
                onOpenManga = {},
            )
        }

        composeRule.onNodeWithContentDescription(context.getString(R.string.common_download))
            .assertIsDisplayed()
            .performClick()
        assertEquals(1, downloads)
    }

    @Test
    fun `classic style exposes retry, queued, downloading, and downloaded states identically to glass`() {
        val cases = listOf(
            DownloadStatus.ERROR to R.string.common_retry,
            DownloadStatus.QUEUED to R.string.downloads_manager_queued_status,
            DownloadStatus.DOWNLOADING to R.string.downloads_manager_downloading_status,
            DownloadStatus.DOWNLOADED to R.string.detail_chapter_downloaded,
        )
        var currentStatus by mutableStateOf(DownloadStatus.ERROR)
        applyPaletteMode(ThemeOption.DARK, glassStyle = false)
        composeRule.setContent {
            UpdateRow(
                item = sampleItem(status = currentStatus),
                sourceName = if (useGlassStyle) "MangaDex" else "",
                onDownload = {},
                onOpenChapter = {},
                onOpenManga = {},
            )
        }
        for (glass in listOf(false, true)) {
            composeRule.runOnIdle { applyPaletteMode(ThemeOption.DARK, glassStyle = glass) }
            for ((status, expectedRes) in cases) {
                currentStatus = status
                composeRule.waitForIdle()
                composeRule.onNodeWithContentDescription(context.getString(expectedRes))
                    .assertIsDisplayed()
            }
        }
    }

    @Test
    fun `comick catalog rows still omit direct download button in both styles`() {
        applyPaletteMode(ThemeOption.DARK, glassStyle = false)
        composeRule.setContent {
            UpdateRow(
                item = sampleItem(sourceId = "comick", status = DownloadStatus.NOT_DOWNLOADED),
                sourceName = if (useGlassStyle) "ComicK" else "",
                onDownload = {},
                onOpenChapter = {},
                onOpenManga = {},
            )
        }
        for (glass in listOf(false, true)) {
            composeRule.runOnIdle { applyPaletteMode(ThemeOption.DARK, glassStyle = glass) }
            composeRule.waitForIdle()
            composeRule.onNodeWithContentDescription(context.getString(R.string.common_download))
                .assertDoesNotExist()
        }
    }
}
