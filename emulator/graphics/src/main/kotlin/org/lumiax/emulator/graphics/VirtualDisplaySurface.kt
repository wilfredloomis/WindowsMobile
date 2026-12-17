package org.lumiax.emulator.graphics

/**
 * Logical framebuffer and 2D drawing surface for Windows Phone 8.1 display
 * resolutions (Phase 10 graphics abstraction).
 */
class VirtualDisplaySurface(
    val width: Int = WVGA_WIDTH,
    val height: Int = WVGA_HEIGHT,
) {
    private val pixels = IntArray(width * height) { BLACK_ARGB }

    var frameCount: Long = 0L
        private set

    init {
        require(width in 64..2160 && height in 64..3840) { "Unsupported virtual display size ${width}x$height" }
    }

    fun clear(argb: Int = BLACK_ARGB) {
        pixels.fill(argb)
        frameCount++
    }

    fun fillRect(x: Int, y: Int, rectWidth: Int, rectHeight: Int, argb: Int) {
        val x0 = x.coerceIn(0, width)
        val y0 = y.coerceIn(0, height)
        val x1 = (x + rectWidth).coerceIn(0, width)
        val y1 = (y + rectHeight).coerceIn(0, height)
        for (row in y0 until y1) {
            val base = row * width
            for (col in x0 until x1) {
                pixels[base + col] = argb
            }
        }
        frameCount++
    }

    fun setPixel(x: Int, y: Int, argb: Int) {
        if (x in 0 until width && y in 0 until height) {
            pixels[y * width + x] = argb
        }
    }

    fun getPixel(x: Int, y: Int): Int {
        require(x in 0 until width && y in 0 until height) { "Coordinates ($x, $y) outside ${width}x$height" }
        return pixels[y * width + x]
    }

    fun copyPixels(): IntArray = pixels.copyOf()

    companion object {
        const val WVGA_WIDTH = 480
        const val WVGA_HEIGHT = 800
        const val HD720_WIDTH = 720
        const val HD720_HEIGHT = 1280
        const val BLACK_ARGB = 0xFF000000.toInt()
    }
}
