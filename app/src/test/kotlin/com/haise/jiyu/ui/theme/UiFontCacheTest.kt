package com.haise.jiyu.ui.theme

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class UiFontCacheTest {

    @Test
    fun `catalog fontFamilyFor and typographyFor return cached instances without reallocation`() {
        assertNull(fontFamilyFor(UiFont.SYSTEM))
        assertNull(typographyFor(UiFont.SYSTEM))

        for (font in UiFont.entries.filter { it != UiFont.SYSTEM }) {
            val fam1 = fontFamilyFor(font)
            val fam2 = fontFamilyFor(font)
            assertNotNull("Expected non-null FontFamily for $font", fam1)
            assertSame("FontFamily should be cached for $font", fam1, fam2)

            val typo1 = typographyFor(font)
            val typo2 = typographyFor(font)
            assertNotNull("Expected non-null Typography for $font", typo1)
            assertSame("Typography should be cached for $font", typo1, typo2)
        }
        assertSame(JiyuTypography, typographyFor(UiFont.INTER))
    }
}
