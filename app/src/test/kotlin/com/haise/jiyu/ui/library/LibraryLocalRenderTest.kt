package com.haise.jiyu.ui.library

import android.graphics.Bitmap
import android.net.Uri
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.drawToBitmap
import coil.Coil
import coil.ImageLoader
import com.haise.jiyu.data.db.ContinueReadingItem
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.settings.AccentOption
import com.haise.jiyu.settings.AppMode
import com.haise.jiyu.settings.ThemeOption
import com.haise.jiyu.ui.navigation.MainDock
import com.haise.jiyu.ui.navigation.Routes
import com.haise.jiyu.ui.navigation.mainTabs
import com.haise.jiyu.ui.theme.JiyuTheme
import com.haise.jiyu.ui.theme.LibraryGlass
import com.haise.jiyu.ui.theme.UiFont
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "cs-w384dp-h832dp-xxhdpi")
class LibraryLocalRenderTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val output = File("REPO_ROOT/app/build/outputs/library-review")

    @Test fun dark() = render("dark", ThemeOption.DARK)
    @Test fun oled() = render("oled", ThemeOption.TRUE_BLACK, heading = UiFont.DOTO)
    @Test fun emptyLibrary() = render("empty", ThemeOption.DARK)
    @Test fun noCover() = render("no-cover", ThemeOption.DARK)
    @Test fun search() = render("search", ThemeOption.DARK)
    @Test @Config(qualifiers = "cs-w800dp-h1160dp-xhdpi")
    fun tablet() = render("tablet", ThemeOption.DARK)
    @Test @Config(qualifiers = "en-w360dp-h780dp-xhdpi")
    fun compact() = render("compact", ThemeOption.DARK)
    @Test @Config(qualifiers = "cs-w320dp-h700dp-xhdpi")
    fun small() = render("small", ThemeOption.LIGHT, scale = 1.4f, accent = AccentOption.TEAL)
    @Test @Config(qualifiers = "fr-w412dp-h900dp-xhdpi")
    fun french() = render("french", ThemeOption.LIGHT)

    private fun render(name: String, mode: String, scale: Float = 1f, heading: UiFont = UiFont.SYSTEM, accent: String = AccentOption.VIOLET) {
        val books = listOf(945, 23, 104, 113).mapIndexed { i, chapter ->
            val cover = if (name == "no-cover") null else Uri.fromFile(File(output, "cover-${i % 3 + 1}.png")).toString()
            val title = listOf("The Servant Is the Demon King?!", "Beyond", "Hero", "Book")[i]
            val manga = MangaEntity(
                "id$i", "source", "url", title, cover, null, null,
                contentType = listOf("MANHUA", "MANGA", "MANHWA", "NOVEL")[i],
                isFavorite = mode == ThemeOption.TRUE_BLACK,
            )
            ContinueReadingItem(manga, "Chapter $chapter", chapter.toFloat(), i < 2, 0, null)
        }
        val shelves = LibraryShelves("ALL", books, books.map { it.manga }, emptyList())
        val dashboard = when (name) {
            "empty" -> LibraryDashboard(null, 0, 0, 0, LibraryShelves("ALL", emptyList(), emptyList(), emptyList()))
            "no-cover" -> LibraryDashboard(books.first().copy(lastChapterRead = false, lastPageRead = 6, lastPageCount = 23), 1, 0, 123, shelves.copy(recent = books.take(1), added = books.take(1).map { it.manga }))
            "compact" -> LibraryDashboard(books.first(), 1115, 54, 1234, shelves)
            else -> LibraryDashboard(books.first(), 1115, if (mode == ThemeOption.TRUE_BLACK) 1 else 0, if (name == "small") 187 else 0, shelves)
        }
        val loader = ImageLoader.Builder(ui.activity.applicationContext).allowHardware(false).build()
        Coil.setImageLoader(loader)
        ui.runOnUiThread {
            ui.activity.enableEdgeToEdge()
            val w = ui.activity.window
            WindowCompat.getInsetsController(w, w.decorView).hide(WindowInsetsCompat.Type.systemBars())
        }
        ui.setContent {
            JiyuTheme(mode = mode, accentKey = accent, fontScale = scale, headingFontKey = heading.key) {
                Scaffold(
                    containerColor = LibraryGlass.canvas,
                    contentWindowInsets = WindowInsets(0,0,0,0),
                    bottomBar = { MainDock(mainTabs(AppMode.SOURCES), Routes.LIBRARY, 60, {}, {}) },
                ) { padding ->
                    Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
                        LibraryContent(
                            dashboard = dashboard, chapterCounts = emptyMap(),
                            query = if (name == "search") "The" else "", results = if (name == "search") books.take(1).map { it.manga } else null,
                            type = if (name == "search") "MANHUA" else "ALL", onQuery = {}, onType = {},
                            onOpenManga = {}, onResume = {}, onOpenBrowse = {}, onOpenSettings = {},
                            onOpenStats = {}, onOpenSection = { _, _ -> }, onFavorite = {}, onRemove = {},
                        )
                    }
                }
            }
        }
        ui.waitForIdle()
        ui.mainClock.advanceTimeBy(800)
        ui.waitForIdle()
        val image = ui.runOnIdle { ui.activity.findViewById<View>(android.R.id.content).drawToBitmap() }
        output.mkdirs()
        File(output, "$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        loader.shutdown()
    }
}
