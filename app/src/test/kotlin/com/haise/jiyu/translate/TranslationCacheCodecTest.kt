package com.haise.jiyu.translate

import com.haise.jiyu.data.db.entity.TranslatedPageEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Přímé testy serializace cache stránek, tvarů bublin a otisků obsahu/glosáře (audit OCR-14 + OCR-16).
 */
class TranslationCacheCodecTest {

    @Test
    fun `toCacheJson and toBlocks round-trip every TranslatedBlock field including bubble shape`() {
        val shape = listOf(
            BubbleShapePoint(yF = 0.12f, leftF = 0.21f, rightF = 0.44f),
            BubbleShapePoint(yF = 0.16f, leftF = 0.18f, rightF = 0.47f),
            BubbleShapePoint(yF = 0.22f, leftF = 0.22f, rightF = 0.43f),
        )
        val block = TranslatedBlock(
            originalText = "Watch out!",
            translatedText = "Pozor!",
            leftF = 0.20f,
            topF = 0.12f,
            rightF = 0.45f,
            bottomF = 0.23f,
            displayText = "Po\u00ADzor!",
            bgColorArgb = 0xFF112233.toInt(),
            bgColorBottomArgb = 0xFF445566.toInt(),
            isSfx = true,
            sfxTranslated = true,
            isArtText = true,
            lineCount = 3,
            shape = shape,
            bubbleType = BubbleType.THOUGHT,
            isUntranslated = false,
            bgUniform = false,
            nativeLineHeightF = 0.032f,
            seamCover = true,
            degraded = true,
            seamSpanLF = 0.19f,
            seamSpanRF = 0.46f,
        )

        val json = listOf(block).toCacheJson()
        val restored = TranslatedPageEntity(id = "ch::0::en::Czech::v77", blocksJson = json).toBlocks()

        assertEquals(1, restored?.size)
        val out = restored!!.single()
        assertEquals(block.originalText, out.originalText)
        assertEquals(block.translatedText, out.translatedText)
        assertEquals(block.displayText, out.displayText)
        assertEquals(block.leftF, out.leftF, 0.0001f)
        assertEquals(block.topF, out.topF, 0.0001f)
        assertEquals(block.rightF, out.rightF, 0.0001f)
        assertEquals(block.bottomF, out.bottomF, 0.0001f)
        assertEquals(block.bgColorArgb, out.bgColorArgb)
        assertEquals(block.bgColorBottomArgb, out.bgColorBottomArgb)
        assertEquals(block.isSfx, out.isSfx)
        assertEquals(block.sfxTranslated, out.sfxTranslated)
        assertEquals(block.isArtText, out.isArtText)
        assertEquals(block.lineCount, out.lineCount)
        assertEquals(block.bubbleType, out.bubbleType)
        assertEquals(block.isUntranslated, out.isUntranslated)
        assertEquals(block.bgUniform, out.bgUniform)
        assertEquals(block.nativeLineHeightF, out.nativeLineHeightF, 0.0001f)
        assertEquals(block.seamCover, out.seamCover)
        assertEquals(block.degraded, out.degraded)
        assertEquals(block.seamSpanLF!!, out.seamSpanLF!!, 0.0001f)
        assertEquals(block.seamSpanRF!!, out.seamSpanRF!!, 0.0001f)
        assertEquals(shape.size, out.shape?.size)
        shape.indices.forEach { i ->
            assertEquals(shape[i].yF, out.shape!![i].yF, 0.0001f)
            assertEquals(shape[i].leftF, out.shape!![i].leftF, 0.0001f)
            assertEquals(shape[i].rightF, out.shape!![i].rightF, 0.0001f)
        }
    }

    @Test
    fun `toBlocks returns null on corrupted JSON and falls back cleanly on minimal legacy rows`() {
        assertNull(TranslatedPageEntity(id = "k", blocksJson = "{not-an-array").toBlocks())
        assertNull(TranslatedPageEntity(id = "k", blocksJson = """[{"orig":"no-trans"}]""").toBlocks())

        val legacy = TranslatedPageEntity(
            id = "k",
            blocksJson = """[{"orig":"Hi","trans":"Ahoj","l":0.1,"t":0.2,"r":0.3,"b":0.4,"type":"UNKNOWN_ENUM"}]""",
        ).toBlocks()!!.single()

        assertEquals("Ahoj", legacy.displayText)
        assertEquals(DEFAULT_BUBBLE_BG_ARGB, legacy.bgColorArgb)
        assertEquals(DEFAULT_BUBBLE_BG_ARGB, legacy.bgColorBottomArgb)
        assertEquals(BubbleType.SPEECH, legacy.bubbleType)
        assertTrue(legacy.bgUniform)
        assertNull(legacy.shape)
        assertNull(legacy.seamSpanLF)
        assertNull(legacy.seamSpanRF)
    }

    @Test
    fun `glossaryCacheFingerprint is order-independent and detects edits`() {
        assertEquals("", glossaryCacheFingerprint(emptyMap()))
        val a = glossaryCacheFingerprint(mapOf("Sung Jinwoo" to "Song Čin-wu", "Hunter" to "Lovec"))
        val b = glossaryCacheFingerprint(mapOf("hunter" to "Lovec", "  Sung Jinwoo " to "Song Čin-wu"))
        val c = glossaryCacheFingerprint(mapOf("Sung Jinwoo" to "Song Jin-woo", "Hunter" to "Lovec"))
        assertEquals(16, a.length)
        assertEquals(a, b)
        assertNotEquals(a, c)
    }

    @Test
    fun `isPageCacheValid accepts matching or legacy hashes and rejects mismatched content or glossary`() {
        val legacy = TranslatedPageEntity(id = "k", blocksJson = "[]", contentHash = "", glossaryHash = "")
        assertTrue(isPageCacheValid(legacy, currentContentHash = "aaaa1111bbbb2222", currentGlossaryHash = "cccc3333dddd4444"))

        val hashed = TranslatedPageEntity(
            id = "k",
            blocksJson = "[]",
            contentHash = "aaaa1111bbbb2222",
            glossaryHash = "cccc3333dddd4444",
        )
        assertTrue(isPageCacheValid(hashed, currentContentHash = "aaaa1111bbbb2222", currentGlossaryHash = "cccc3333dddd4444"))
        assertTrue(isPageCacheValid(hashed, currentContentHash = null, currentGlossaryHash = null))
        assertFalse(isPageCacheValid(hashed, currentContentHash = "deadbeefcafebabe", currentGlossaryHash = "cccc3333dddd4444"))
        assertFalse(isPageCacheValid(hashed, currentContentHash = "aaaa1111bbbb2222", currentGlossaryHash = "0000111122223333"))
    }

    @Test
    fun `bytesContentFingerprint changes when header, tail, or length changes`() {
        val v1 = ByteArray(40_000) { (it % 251).toByte() }
        val v2Head = v1.copyOf().also { it[100] = (it[100].toInt() xor 0xFF).toByte() }
        val v2Tail = v1.copyOf().also { it[it.lastIndex - 10] = (it[it.lastIndex - 10].toInt() xor 0xFF).toByte() }
        val v2Len = v1 + byteArrayOf(0x42)

        val h1 = PageBitmapLoader.bytesContentFingerprint(v1)
        assertEquals(h1, PageBitmapLoader.bytesContentFingerprint(v1.copyOf()))
        assertNotEquals(h1, PageBitmapLoader.bytesContentFingerprint(v2Head))
        assertNotEquals(h1, PageBitmapLoader.bytesContentFingerprint(v2Tail))
        assertNotEquals(h1, PageBitmapLoader.bytesContentFingerprint(v2Len))
    }
}
