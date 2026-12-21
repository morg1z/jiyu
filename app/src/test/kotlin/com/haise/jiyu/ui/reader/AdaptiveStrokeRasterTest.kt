package com.haise.jiyu.ui.reader

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.sp
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream

/**
 * Rasterizační regrese adaptivní šířky obrysu (2E2, audit yaoshenji ch.2 str.7): bílá
 * sazba na rušivém art pozadí je čitelná jen díky obrysu - zesílený obrys (0,20) musí
 * v rasteru produkovat měřitelně víc inkoustu obrysu než základní (0,12). Zároveň se
 * uvolní porovnání do /tmp pro vizuální kontrolu při ladění.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AdaptiveStrokeRasterTest {

    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val density = Density(1f)

    private val width = 460
    private val height = 140

    /**
     * Vykreslí "ŽÁR" bílou výplní s černým obrysem přes rušivý podklad (checkerboard
     * kontrastních ploch simulující jasný kouř/stíny) a vrátí bitmapu.
     */
    private fun renderOnBusyBackground(strokeWidthPx: Float): Bitmap {
        val bitmap = ImageBitmap(width, height)
        val measurer = TextMeasurer(createFontFamilyResolver(context), density, LayoutDirection.Ltr, 8)
        CanvasDrawScope().draw(density, LayoutDirection.Ltr, Canvas(bitmap), Size(width.toFloat(), height.toFloat())) {
            // rušivý podklad: střídavé světlé/tmavé šachovnicové pole ~14px
            val cell = 14f
            var yy = 0f
            var row = 0
            while (yy < height) {
                var xx = 0f
                var col = row
                while (xx < width) {
                    val bright = col % 2 == 0
                    drawRect(
                        if (bright) Color(0xFFDDDDDD) else Color(0xFF303030),
                        topLeft = androidx.compose.ui.geometry.Offset(xx, yy),
                        size = Size(cell, cell),
                    )
                    xx += cell
                    col++
                }
                yy += cell
                row++
            }
            val style = TextStyle(fontSize = 52.sp)
            drawOutlinedText(
                measurer.measure("ŽÁR", style),
                Color.White,
                Color.Black,
                strokeWidthPx,
            )
        }
        return bitmap.asAndroidBitmap()
    }

    private fun countBlackStrokePixels(bitmap: Bitmap): Int {
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        // černý obrys: skoro černá. Pozor - tmavé šachovnicové pole je 0x30 - obrys 0x00-0x10.
        return pixels.count { px ->
            val r = (px shr 16) and 0xFF
            val g = (px shr 8) and 0xFF
            val b = px and 0xFF
            r < 0x18 && g < 0x18 && b < 0x18
        }
    }

    private fun dump(bitmap: Bitmap, name: String) {
        runCatching {
            FileOutputStream(File("/tmp", name)).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    @Test
    fun `thicker adaptive stroke produces measurably more outline ink on busy background`() {
        val fontSp = 52f
        val baseWidth = maxOf(2f, fontSp * 0.12f)  // 6.24px
        val adaptWidth = maxOf(2f, fontSp * 0.20f) // 10.4px

        val base = renderOnBusyBackground(baseWidth)
        val adapt = renderOnBusyBackground(adaptWidth)
        dump(base, "stroke_base012.png")
        dump(adapt, "stroke_adapt020.png")

        val baseInk = countBlackStrokePixels(base)
        val adaptInk = countBlackStrokePixels(adapt)
        assertTrue("sanity: base stroke must produce ink, got $baseInk", baseInk > 200)
        assertTrue(
            "adaptivní obrys má $adaptInk černých px vs $baseInk základní - zesílení se v rasteru neprojevilo",
            adaptInk > baseInk * 1.3,
        )
    }
}
