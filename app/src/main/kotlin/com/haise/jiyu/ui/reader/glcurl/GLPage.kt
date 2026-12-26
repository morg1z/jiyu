package com.haise.jiyu.ui.reader.glcurl

import android.graphics.Bitmap
import android.opengl.GLUtils
import com.haise.jiyu.util.report
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import javax.microedition.khronos.opengles.GL10

/**
 * Port `Page.java` z github.com/denis554/PlayLikeCurl (karacken curl, OpenGL ES 1.0) - základní
 * třída pro jednu "stránku" v mřížce [GRID]x[GRID], texturovanou zadanou bitmapou. Matematika
 * ohybu (posun Z podle sloupce/[curlCirclePosition]) je v podtřídách [GLPageFront]/[GLPageLeft]/
 * [GLPageRight] - beze změny oproti originálu, jen převedená 1:1 do Kotlinu.
 *
 * Oproti originálu: [loadTexture] bere rovnou [Bitmap] (naše appka má bitmapu už dekódovanou z
 * Coilu/GraphicsLayer), originál načítal z assets podle `res_id` řetězce - to tady nedává smysl.
 */
open class GLPage {

    var curlCirclePosition: Float = GRID.toFloat()
    var isActive: Boolean = false

    /** Zrcadlení směru ohybu pro RTL čtečku (`reverseLayout`): u `true` se deformace zrcadlí
     * horizontálně - front se loupe z LEVÉHO okraje a trubička jede doprava, left se rozbaluje
     * z pravého okraje. Pozice vertexů se počítá jako přesné zrcadlení přeházeného sloupce,
     * texturovací souřadnice zůstávají per-column (`u = col/GRID`), takže obsah stránky
     * zůstává čitelný - zrcadlí se jen geometrie ohybu, ne obrázek. */
    var mirrored: Boolean = false

    private var bitmap: Bitmap? = null
    private var needsTextureUpdate = false
    private val textures = IntArray(1)
    private var externalTextureId: Int = 0

    val vertices = FloatArray((GRID + 1) * (GRID + 1) * 3)
    private val texture = FloatArray((GRID + 1) * (GRID + 1) * 2)
    private val indices = ShortArray(GRID * GRID * 6)

    var vertexBuffer: FloatBuffer
    private val textureBuffer: FloatBuffer
    private val indexBuffer: ShortBuffer

    /** Poměr výška/šířka bitmapy - viz [h_w_ratio] v `calculateVerticesCoords`. Výchozí 1f, dokud
     * se nenačte první textura. */
    protected var bitmapRatio: Float = 1f

    protected var hWRatio: Float = 1f
    protected var hWCorrection: Float = 0f

    init {
        calculateFacesCoords()
        calculateTextureCoords()

        var byteBuf = ByteBuffer.allocateDirect(texture.size * 4)
        byteBuf.order(ByteOrder.nativeOrder())
        textureBuffer = byteBuf.asFloatBuffer()
        textureBuffer.put(texture)
        textureBuffer.position(0)

        byteBuf = ByteBuffer.allocateDirect(indices.size * 2)
        byteBuf.order(ByteOrder.nativeOrder())
        indexBuffer = byteBuf.asShortBuffer()
        indexBuffer.put(indices)
        indexBuffer.position(0)

        // Prazdny vertex buffer - naplni ho az prvni calculateVerticesCoords() volani z draw().
        byteBuf = ByteBuffer.allocateDirect(vertices.size * 4)
        byteBuf.order(ByteOrder.nativeOrder())
        vertexBuffer = byteBuf.asFloatBuffer()
    }

    /** Nastaví bitmapu, co se má na stránku natáhnout jako textura - skutečné nahrání do GL
     * proběhne až v [draw] (musí běžet na GL vlákně, na rozdíl od volání tohohle setteru). */
    fun setBitmap(newBitmap: Bitmap) {
        externalTextureId = 0
        bitmap = newBitmap
        needsTextureUpdate = true
    }

    /**
     * Připojí už nahranou sdílenou GL texturu z [GLPageCurlRenderer] (READER-02) bez kopírování
     * HARDWARE bitmapy ani nového `GLUtils.texImage2D` při přechodu stránky mezi sloty front/left/right.
     */
    fun bindExternalTexture(textureId: Int, ratio: Float) {
        externalTextureId = textureId
        bitmapRatio = ratio
        bitmap = null
        needsTextureUpdate = false
    }

    fun clearExternalTexture() {
        externalTextureId = 0
    }

    /** Uvolní GL texturu stránky. Smí se volat JEN z GL vlákna (potřebuje platný kontext). */
    fun releaseTexture(gl: GL10) {
        externalTextureId = 0
        if (textures[0] != 0) {
            gl.glDeleteTextures(1, textures, 0)
            textures[0] = 0
        }
    }

    /**
     * Po ztrátě/znovuvytvoření EGL kontextu (viz onSurfaceCreated v rendereru) jsou stará id textur
     * neplatná - mazat je nelze, jen je zapomenout a při dalším draw() nahrát bitmapu znovu.
     */
    fun onContextLost() {
        externalTextureId = 0
        textures[0] = 0
        if (bitmap != null) needsTextureUpdate = true
    }

    open fun calculateVerticesCoords() {
        hWRatio = bitmapRatio
        hWCorrection = (hWRatio - 1f) / 2f
    }

    private fun calculateFacesCoords() {
        for (row in 0 until GRID) {
            for (col in 0 until GRID) {
                val pos = 6 * (row * GRID + col)
                indices[pos] = (row * (GRID + 1) + col).toShort()
                indices[pos + 1] = (row * (GRID + 1) + col + 1).toShort()
                indices[pos + 2] = ((row + 1) * (GRID + 1) + col).toShort()
                indices[pos + 3] = (row * (GRID + 1) + col + 1).toShort()
                indices[pos + 4] = ((row + 1) * (GRID + 1) + col + 1).toShort()
                indices[pos + 5] = ((row + 1) * (GRID + 1) + col).toShort()
            }
        }
    }

    private fun calculateTextureCoords() {
        for (row in 0..GRID) {
            for (col in 0..GRID) {
                val pos = 2 * (row * (GRID + 1) + col)
                texture[pos] = col / GRID.toFloat()
                texture[pos + 1] = 1f - row / GRID.toFloat()
            }
        }
    }

    /**
     * Jen nahraje čekající bitmapu do GL textury, bez vykreslení meshe - renderer to volá
     * v idle stavu (progress == 0), aby byly textury připravené ještě před prvním framem
     * tahu (GL surface je mountnutý permanentně, viz GLPageCurlView).
     */
    fun syncTexture(gl: GL10) {
        if (needsTextureUpdate) {
            needsTextureUpdate = false
            loadTexture(gl)
        }
    }

    private var drawVertexBuffer: FloatBuffer? = null

    fun draw(gl: GL10) {
        val activeTexture = if (externalTextureId != 0) {
            externalTextureId
        } else {
            syncTexture(gl)
            textures[0]
        }
        if (activeTexture == 0) return
        calculateVerticesCoords()

        // Buffer se alokuje jednou a jen se přeplňuje - dřív se každý snímek (60 fps × 3 stránky)
        // alokoval nový direct buffer.
        val buf = drawVertexBuffer?.takeIf { it.capacity() == vertices.size }
            ?: ByteBuffer.allocateDirect(vertices.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                .also { drawVertexBuffer = it }
        buf.clear()
        buf.put(vertices)
        buf.position(0)
        vertexBuffer = buf

        gl.glBindTexture(GL10.GL_TEXTURE_2D, activeTexture)

        gl.glEnableClientState(GL10.GL_VERTEX_ARRAY)
        gl.glEnableClientState(GL10.GL_TEXTURE_COORD_ARRAY)

        gl.glFrontFace(GL10.GL_CCW)

        gl.glVertexPointer(3, GL10.GL_FLOAT, 0, vertexBuffer)
        gl.glTexCoordPointer(2, GL10.GL_FLOAT, 0, textureBuffer)

        gl.glDrawElements(GL10.GL_TRIANGLES, indices.size, GL10.GL_UNSIGNED_SHORT, indexBuffer)

        gl.glDisableClientState(GL10.GL_VERTEX_ARRAY)
        gl.glDisableClientState(GL10.GL_TEXTURE_COORD_ARRAY)
    }

    private fun loadTexture(gl: GL10) {
        val bmp = bitmap ?: return
        try {
            // Stejny problem jako drive u PageCurlEffect/drawBitmapMesh (viz tam) - bitmapa z
            // Compose GraphicsLayer.toImageBitmap() je na tomhle zarizeni Bitmap.Config.HARDWARE,
            // coz GLUtils.texImage2D bud tise vynecha, nebo shodi GL vlakno - v obou pripadech
            // stranka na obrazovce zustane plocha/staticka, i kdyz matematika ohybu bezi spravne.
            val safeBmp = if (bmp.config == Bitmap.Config.HARDWARE) {
                bmp.copy(Bitmap.Config.ARGB_8888, false)
            } else {
                bmp
            }
            bitmapRatio = safeBmp.height.toFloat() / safeBmp.width.toFloat()

            // Predchozi texturu je treba uvolnit - kazde otoceni stranky sem prijde znovu a
            // glGenTextures bez glDeleteTextures nechavalo na GPU osiralou texturu (~11 MB u plne
            // stranky) na kazdy prekresleny obrazek az do zniceni EGL kontextu (audit nalez JIYU-NET-4).
            releaseTexture(gl)
            gl.glGenTextures(1, textures, 0)
            gl.glBindTexture(GL10.GL_TEXTURE_2D, textures[0])

            gl.glTexParameterf(GL10.GL_TEXTURE_2D, GL10.GL_TEXTURE_MIN_FILTER, GL10.GL_NEAREST.toFloat())
            gl.glTexParameterf(GL10.GL_TEXTURE_2D, GL10.GL_TEXTURE_MAG_FILTER, GL10.GL_LINEAR.toFloat())
            gl.glTexParameterf(GL10.GL_TEXTURE_2D, GL10.GL_TEXTURE_WRAP_S, GL10.GL_REPEAT.toFloat())
            gl.glTexParameterf(GL10.GL_TEXTURE_2D, GL10.GL_TEXTURE_WRAP_T, GL10.GL_REPEAT.toFloat())

            GLUtils.texImage2D(GL10.GL_TEXTURE_2D, 0, safeBmp, 0)
            // Kopie z HARDWARE bitmapy uz po nahrani na GPU nikdo nepotrebuje.
            if (safeBmp !== bmp) safeBmp.recycle()
        } catch (e: Exception) {
            // GL vlakno (GLThread) nema zadny globalni handler jako hlavni vlakno - nezachycena
            // vyjimka tady (napr. IllegalStateException z bmp.copy() na uz recyklovane bitmape,
            // pokud UI mezitim stihlo stranku vymenit driv, nez GL vlakno dohonilo predchozi
            // pozadavek na texturu) by spadla appku CELOU, ne jen tenhle jeden snimek ohybu.
            e.report("reader:glcurl:loadTexture")
        } catch (e: OutOfMemoryError) {
            e.report("reader:glcurl:loadTexture:oom")
        }
    }

    companion object {
        const val GRID = 25
        const val RADIUS = 0.18f

    }
}
