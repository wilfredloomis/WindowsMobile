package org.lumiax.runtimes.xna.graphics

import org.lumiax.emulator.graphics.VirtualDisplaySurface
import org.lumiax.runtimes.xna.game.XnaColor
import org.lumiax.runtimes.xna.game.XnaGame
import org.lumiax.runtimes.xna.game.XnaRectangle
import org.lumiax.runtimes.xna.game.XnaVector2
import org.lumiax.runtimes.xna.game.XnaVector3
import kotlin.math.roundToInt

enum class SurfaceFormat(val id: Int) {
    COLOR(0),
    BGR565(1),
    BGRA5551(2),
    BGRA4444(3),
    DXT1(4),
    DXT3(5),
    DXT5(6),
    ALPHA8(15),
    ;

    companion object {
        fun fromId(id: Int): SurfaceFormat = entries.firstOrNull { it.id == id } ?: COLOR
    }
}

enum class SpriteSortMode {
    DEFERRED,
    IMMEDIATE,
    TEXTURE,
    BACK_TO_FRONT,
    FRONT_TO_BACK,
}

enum class BlendState {
    ALPHA_BLEND,
    OPAQUE,
    ADDITIVE,
    NON_PREMULTIPLIED,
}

enum class SpriteEffects(val mask: Int) {
    NONE(0),
    FLIP_HORIZONTALLY(1),
    FLIP_VERTICALLY(2),
}

data class Viewport(val x: Int, val y: Int, val width: Int, val height: Int)

data class PresentationParameters(
    var backBufferWidth: Int = VirtualDisplaySurface.WVGA_WIDTH,
    var backBufferHeight: Int = VirtualDisplaySurface.WVGA_HEIGHT,
    var backBufferFormat: SurfaceFormat = SurfaceFormat.COLOR,
)

/**
 * XNA 4.0 `Microsoft.Xna.Framework.Graphics.Texture2D` backed by ARGB8888 pixel storage.
 */
class Texture2D(
    val graphicsDevice: GraphicsDevice,
    val width: Int,
    val height: Int,
    val format: SurfaceFormat = SurfaceFormat.COLOR,
    val levelCount: Int = 1,
) {
    private val pixels = IntArray(width * height) { 0 }
    var isDisposed: Boolean = false
        private set

    fun setData(argbPixels: IntArray) {
        require(!isDisposed) { "Texture2D is disposed" }
        require(argbPixels.size == pixels.size) { "Expected ${pixels.size} pixels, got ${argbPixels.size}" }
        argbPixels.copyInto(pixels)
    }

    /** Populates from XNA `SurfaceFormat.Color` RGBA8888 byte order. */
    fun setDataRgbaBytes(rgbaBytes: ByteArray) {
        require(!isDisposed) { "Texture2D is disposed" }
        require(rgbaBytes.size >= width * height * 4) { "RGBA buffer too small for ${width}x$height" }
        for (i in pixels.indices) {
            val o = i * 4
            val r = rgbaBytes[o].toInt() and 0xFF
            val g = rgbaBytes[o + 1].toInt() and 0xFF
            val b = rgbaBytes[o + 2].toInt() and 0xFF
            val a = rgbaBytes[o + 3].toInt() and 0xFF
            pixels[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
        }
    }

    fun getData(): IntArray = pixels.copyOf()

    fun getPixel(x: Int, y: Int): Int {
        if (x !in 0 until width || y !in 0 until height) return 0
        return pixels[y * width + x]
    }

    fun dispose() {
        isDisposed = true
    }
}

/**
 * XNA 4.0 `Microsoft.Xna.Framework.Graphics.SpriteFont` containing atlas texture,
 * glyph bounds, cropping, character map, kerning, and string measurement.
 */
class SpriteFont(
    val texture: Texture2D,
    val glyphs: List<XnaRectangle>,
    val cropping: List<XnaRectangle>,
    val characters: List<Char>,
    val lineSpacing: Int,
    val spacing: Float,
    val kerning: List<XnaVector3>,
    val defaultCharacter: Char? = null,
) {
    private val charToIndex: Map<Char, Int> = characters.withIndex().associate { (i, c) -> c to i }

    fun indexOfChar(ch: Char): Int? = charToIndex[ch] ?: defaultCharacter?.let { charToIndex[it] }

    fun measureString(text: String): XnaVector2 {
        if (text.isEmpty()) return XnaVector2.ZERO
        var maxWidth = 0f
        var lineWidth = 0f
        var lines = 1
        for (ch in text) {
            if (ch == '\n') {
                if (lineWidth > maxWidth) maxWidth = lineWidth
                lineWidth = 0f
                lines++
                continue
            }
            val idx = indexOfChar(ch) ?: continue
            val kern = kerning.getOrNull(idx)
            val advance = if (kern != null) kern.x + kern.y + kern.z else glyphs[idx].width.toFloat()
            lineWidth += advance + spacing
        }
        if (lineWidth > maxWidth) maxWidth = lineWidth
        return XnaVector2(maxWidth, (lines * lineSpacing).toFloat())
    }
}

/**
 * XNA 4.0 `Microsoft.Xna.Framework.Graphics.GraphicsDevice` backed by [VirtualDisplaySurface]
 * (ready to be bound to Phase 5 OpenGL ES 3.0 swapchains).
 */
class GraphicsDevice(
    val presentationParameters: PresentationParameters = PresentationParameters(),
) {
    var surface: VirtualDisplaySurface = VirtualDisplaySurface(
        presentationParameters.backBufferWidth,
        presentationParameters.backBufferHeight,
    )
        private set

    var viewport: Viewport = Viewport(0, 0, surface.width, surface.height)
    var presentCount: Long = 0L
        private set
    var drawCallCount: Long = 0L
        private set

    fun reset(params: PresentationParameters) {
        presentationParameters.backBufferWidth = params.backBufferWidth
        presentationParameters.backBufferHeight = params.backBufferHeight
        presentationParameters.backBufferFormat = params.backBufferFormat
        surface = VirtualDisplaySurface(params.backBufferWidth, params.backBufferHeight)
        viewport = Viewport(0, 0, surface.width, surface.height)
    }

    fun clear(color: XnaColor) {
        surface.clear(color.toArgb())
    }

    fun recordDrawCall() {
        drawCallCount++
    }

    fun present() {
        presentCount++
    }
}

/** XNA 4.0 `Microsoft.Xna.Framework.GraphicsDeviceManager`. */
class GraphicsDeviceManager(
    val game: XnaGame,
) {
    var preferredBackBufferWidth: Int = VirtualDisplaySurface.WVGA_WIDTH
    var preferredBackBufferHeight: Int = VirtualDisplaySurface.WVGA_HEIGHT
    var isFullScreen: Boolean = true
    var synchronizeWithVerticalRetrace: Boolean = true

    val graphicsDevice: GraphicsDevice = GraphicsDevice(
        PresentationParameters(preferredBackBufferWidth, preferredBackBufferHeight),
    )

    fun applyChanges() {
        graphicsDevice.reset(
            PresentationParameters(
                backBufferWidth = preferredBackBufferWidth,
                backBufferHeight = preferredBackBufferHeight,
            ),
        )
    }
}

/**
 * XNA 4.0 `Microsoft.Xna.Framework.Graphics.SpriteBatch` supporting `Begin`/`Draw`/
 * `DrawString`/`End`, `SpriteSortMode`, `BlendState`, source/destination scaling,
 * tinting, flipping, and real pixel blitting to [GraphicsDevice.surface].
 */
class SpriteBatch(val graphicsDevice: GraphicsDevice) {
    private data class DrawItem(
        val sequence: Int,
        val texture: Texture2D,
        val dest: XnaRectangle,
        val source: XnaRectangle,
        val tint: XnaColor,
        val effects: SpriteEffects,
        val layerDepth: Float,
    )

    private var inBatch = false
    private var sortMode = SpriteSortMode.DEFERRED
    private var blendState = BlendState.ALPHA_BLEND
    private val pending = ArrayList<DrawItem>()
    private var seq = 0

    fun begin(
        sortMode: SpriteSortMode = SpriteSortMode.DEFERRED,
        blendState: BlendState = BlendState.ALPHA_BLEND,
    ) {
        check(!inBatch) { "SpriteBatch.begin() called while already inside a batch" }
        this.sortMode = sortMode
        this.blendState = blendState
        this.inBatch = true
        this.pending.clear()
        this.seq = 0
    }

    fun draw(
        texture: Texture2D,
        destinationRectangle: XnaRectangle,
        sourceRectangle: XnaRectangle? = null,
        color: XnaColor = XnaColor.WHITE,
        effects: SpriteEffects = SpriteEffects.NONE,
        layerDepth: Float = 0f,
    ) {
        check(inBatch) { "SpriteBatch.draw() must be called between begin() and end()" }
        val src = sourceRectangle ?: XnaRectangle(0, 0, texture.width, texture.height)
        val item = DrawItem(seq++, texture, destinationRectangle, src, color, effects, layerDepth)
        if (sortMode == SpriteSortMode.IMMEDIATE) {
            blit(item)
        } else {
            pending += item
        }
    }

    fun draw(
        texture: Texture2D,
        position: XnaVector2,
        color: XnaColor = XnaColor.WHITE,
        layerDepth: Float = 0f,
    ) {
        draw(
            texture = texture,
            destinationRectangle = XnaRectangle(
                position.x.roundToInt(),
                position.y.roundToInt(),
                texture.width,
                texture.height,
            ),
            sourceRectangle = null,
            color = color,
            layerDepth = layerDepth,
        )
    }

    fun drawString(
        spriteFont: SpriteFont,
        text: String,
        position: XnaVector2,
        color: XnaColor = XnaColor.WHITE,
        layerDepth: Float = 0f,
    ) {
        check(inBatch) { "SpriteBatch.drawString() must be called between begin() and end()" }
        var curX = position.x
        var curY = position.y
        for (ch in text) {
            if (ch == '\n') {
                curX = position.x
                curY += spriteFont.lineSpacing
                continue
            }
            val idx = spriteFont.indexOfChar(ch) ?: continue
            val glyph = spriteFont.glyphs[idx]
            val crop = spriteFont.cropping.getOrNull(idx) ?: XnaRectangle(0, 0, glyph.width, glyph.height)
            val kern = spriteFont.kerning.getOrNull(idx)
            if (kern != null) curX += kern.x
            draw(
                texture = spriteFont.texture,
                destinationRectangle = XnaRectangle(
                    (curX + crop.x).roundToInt(),
                    (curY + crop.y).roundToInt(),
                    glyph.width,
                    glyph.height,
                ),
                sourceRectangle = glyph,
                color = color,
                layerDepth = layerDepth,
            )
            curX += (kern?.y ?: glyph.width.toFloat()) + (kern?.z ?: 0f) + spriteFont.spacing
        }
    }

    fun end() {
        check(inBatch) { "SpriteBatch.end() called without matching begin()" }
        val ordered = when (sortMode) {
            SpriteSortMode.DEFERRED, SpriteSortMode.IMMEDIATE -> pending
            SpriteSortMode.BACK_TO_FRONT -> pending.sortedWith(compareByDescending<DrawItem> { it.layerDepth }.thenBy { it.sequence })
            SpriteSortMode.FRONT_TO_BACK -> pending.sortedWith(compareBy<DrawItem> { it.layerDepth }.thenBy { it.sequence })
            SpriteSortMode.TEXTURE -> pending.sortedWith(compareBy<DrawItem> { System.identityHashCode(it.texture) }.thenBy { it.sequence })
        }
        for (item in ordered) {
            blit(item)
        }
        pending.clear()
        inBatch = false
    }

    private fun blit(item: DrawItem) {
        val surface = graphicsDevice.surface
        val dw = item.dest.width
        val dh = item.dest.height
        val sw = item.source.width
        val sh = item.source.height
        if (dw <= 0 || dh <= 0 || sw <= 0 || sh <= 0) return

        val tintA = item.tint.a
        val tintR = item.tint.r
        val tintG = item.tint.g
        val tintB = item.tint.b

        for (dy in 0 until dh) {
            val py = item.dest.y + dy
            if (py !in 0 until surface.height) continue
            val syOff = (dy * sh) / dh
            val sy = item.source.y + if (item.effects == SpriteEffects.FLIP_VERTICALLY) (sh - 1 - syOff) else syOff
            for (dx in 0 until dw) {
                val px = item.dest.x + dx
                if (px !in 0 until surface.width) continue
                val sxOff = (dx * sw) / dw
                val sx = item.source.x + if (item.effects == SpriteEffects.FLIP_HORIZONTALLY) (sw - 1 - sxOff) else sxOff
                val srcPixel = item.texture.getPixel(sx, sy)
                val sa = (((srcPixel ushr 24) and 0xFF) * tintA) / 255
                if (sa == 0 && blendState != BlendState.OPAQUE) continue
                val sr = (((srcPixel ushr 16) and 0xFF) * tintR) / 255
                val sg = (((srcPixel ushr 8) and 0xFF) * tintG) / 255
                val sb = ((srcPixel and 0xFF) * tintB) / 255

                val outArgb = when (blendState) {
                    BlendState.OPAQUE -> (0xFF shl 24) or (sr shl 16) or (sg shl 8) or sb
                    BlendState.ADDITIVE -> {
                        val dst = surface.getPixel(px, py)
                        val r = (((dst ushr 16) and 0xFF) + sr).coerceAtMost(255)
                        val g = (((dst ushr 8) and 0xFF) + sg).coerceAtMost(255)
                        val b = ((dst and 0xFF) + sb).coerceAtMost(255)
                        (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    }
                    BlendState.ALPHA_BLEND, BlendState.NON_PREMULTIPLIED -> {
                        if (sa >= 255) {
                            (0xFF shl 24) or (sr shl 16) or (sg shl 8) or sb
                        } else {
                            val dst = surface.getPixel(px, py)
                            val inv = 255 - sa
                            val r = (sr * sa + ((dst ushr 16) and 0xFF) * inv) / 255
                            val g = (sg * sa + ((dst ushr 8) and 0xFF) * inv) / 255
                            val b = (sb * sa + (dst and 0xFF) * inv) / 255
                            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                        }
                    }
                }
                surface.setPixel(px, py, outArgb)
            }
        }
        graphicsDevice.recordDrawCall()
    }
}
