package com.haise.jiyu.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * SRC-11: trvalá cache doplněných stránek (`filesDir/gapfill`) nesmí růst bez omezení —
 * musí evikovat nejstarší složky kapitol při překročení bajtového stropu a chránit právě
 * uloženou kapitolu.
 */
class PageGapFillerCacheCapTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createChapterDir(root: File, name: String, bytes: Int, lastModifiedMs: Long): File {
        val dir = File(root, name).apply { mkdirs() }
        val img = File(dir, "gap0_0.webp").apply { writeBytes(ByteArray(bytes) { 1 }) }
        val manifest = File(dir, "pages.txt").apply { writeText("host 2 abc\n") }
        img.setLastModified(lastModifiedMs)
        manifest.setLastModified(lastModifiedMs)
        dir.setLastModified(lastModifiedMs)
        return dir
    }

    @Test
    fun `evicts oldest chapter directories until total size fits under cap`() {
        val root = tempFolder.newFolder("gapfill")
        val oldest = createChapterDir(root, "ch_oldest", bytes = 4_000, lastModifiedMs = 1_000L)
        val middle = createChapterDir(root, "ch_middle", bytes = 4_000, lastModifiedMs = 2_000L)
        val newest = createChapterDir(root, "ch_newest", bytes = 4_000, lastModifiedMs = 3_000L)

        val evicted = PageGapFiller.prunePersistentGapCache(root, maxBytes = 6_000L, protectDirName = "ch_newest")

        assertEquals(2, evicted)
        assertFalse("Oldest chapter must be evicted", oldest.exists())
        assertFalse("Middle chapter must be evicted to fit cap", middle.exists())
        assertTrue("Newest chapter must survive", newest.exists())
        assertTrue(PageGapFiller.directorySizeBytes(root) <= 6_000L)
    }

    @Test
    fun `never evicts protected chapter directory even if it alone exceeds cap`() {
        val root = tempFolder.newFolder("gapfill_protected")
        val older = createChapterDir(root, "ch_old", bytes = 5_000, lastModifiedMs = 1_000L)
        val active = createChapterDir(root, "ch_active", bytes = 8_000, lastModifiedMs = 500L)

        val evicted = PageGapFiller.prunePersistentGapCache(root, maxBytes = 4_000L, protectDirName = "ch_active")

        assertEquals(1, evicted)
        assertFalse(older.exists())
        assertTrue("Protected directory must not be deleted", active.exists())
    }

    @Test
    fun `keeps everything when total size is already within cap`() {
        val root = tempFolder.newFolder("gapfill_under_cap")
        val a = createChapterDir(root, "ch_a", bytes = 1_000, lastModifiedMs = 1_000L)
        val b = createChapterDir(root, "ch_b", bytes = 1_000, lastModifiedMs = 2_000L)

        val evicted = PageGapFiller.prunePersistentGapCache(root, maxBytes = 10_000L)

        assertEquals(0, evicted)
        assertTrue(a.exists())
        assertTrue(b.exists())
    }
}
