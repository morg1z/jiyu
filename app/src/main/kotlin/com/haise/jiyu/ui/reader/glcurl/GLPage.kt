package com.haise.jiyu.ui.reader.glcurl

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import javax.microedition.khronos.opengles.GL10

/**
 * Port `Page.java` z github.com/denis554/PlayLikeCurl (karacken curl, OpenGL ES 1.0) - základní
 * třída pro jednu "stránku" v mřížce [GRID]x[GRID], texturovanou sdílenou GL texturou z
 * [GLPageCurlRenderer]. Matematika ohybu (posun Z podle sloupce/[curlCirclePosition]) je v
 * podtřídách [GLPageFront]/[GLPageLeft]/[GLPageRight].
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

    /**
     * Připojí už nahranou sdílenou GL texturu z [GLPageCurlRenderer] (READER-02) bez kopírování
     * HARDWARE bitmapy ani nového `GLUtils.texImage2D` při přechodu stránky mezi sloty front/left/right.
     */
    fun bindExternalTexture(textureId: Int, ratio: Float) {
        externalTextureId = textureId
        bitmapRatio = ratio
    }

    fun clearExternalTexture() {
        externalTextureId = 0
    }

    /**
     * Po ztrátě/znovuvytvoření EGL kontextu (viz onSurfaceCreated v rendereru) jsou stará id textur
     * neplatná - jen je zapomenout; renderer je znovu nabinduje při dalším framu.
     */
    fun onContextLost() {
        externalTextureId = 0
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

    private var drawVertexBuffer: FloatBuffer? = null

    fun draw(gl: GL10) {
        val activeTexture = externalTextureId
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

    companion object {
        const val GRID = 25
        const val RADIUS = 0.18f

    }
}
