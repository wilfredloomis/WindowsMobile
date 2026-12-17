package org.lumiax.emulator.graphics

import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class GraphicsBackendType {
    OPENGL_ES_3_0,
    VULKAN,
    SOFTWARE_SURFACE,
}

enum class GpuTextureFormat(val bytesPerPixel: Int) {
    RGBA8(4),
    BGRA8(4),
    RGB565(2),
    ALPHA8(1),
}

enum class GpuBufferUsage {
    VERTEX,
    INDEX,
    UNIFORM,
    STAGING,
}

data class GpuTextureHandle(
    val id: Int,
    val width: Int,
    val height: Int,
    val format: GpuTextureFormat,
    val byteSize: Long = width.toLong() * height.toLong() * format.bytesPerPixel.toLong(),
)

data class GpuBufferHandle(
    val id: Int,
    val usage: GpuBufferUsage,
    val byteSize: Long,
)

data class GpuBackendCapabilities(
    val backendType: GraphicsBackendType,
    val maxTextureSize: Int = 4096,
    val supportsEs3: Boolean = false,
    val supportsVulkan: Boolean = false,
    val maxVramBudgetBytes: Long = 128L * 1024L * 1024L,
)

/**
 * Hardware-accelerated graphics backend contract (implemented on Android by
 * `OpenGlEs3Backend`, with `VulkanBackendStub` reserved for optional future Vulkan).
 */
interface GraphicsBackend {
    val capabilities: GpuBackendCapabilities
    val isContextActive: Boolean

    fun initialize(viewportWidth: Int, viewportHeight: Int)
    fun resize(viewportWidth: Int, viewportHeight: Int)

    fun createTexture(width: Int, height: Int, format: GpuTextureFormat, pixels: ByteArray? = null): GpuTextureHandle
    fun updateTexture(handle: GpuTextureHandle, pixels: ByteArray)
    fun deleteTexture(handle: GpuTextureHandle)

    fun createBuffer(usage: GpuBufferUsage, data: ByteArray): GpuBufferHandle
    fun updateBuffer(handle: GpuBufferHandle, data: ByteArray)
    fun deleteBuffer(handle: GpuBufferHandle)

    fun beginFrame(clearArgb: Int)
    fun drawTexturedQuad(texture: GpuTextureHandle, x: Float, y: Float, width: Float, height: Float)
    fun presentSurface(surface: VirtualDisplaySurface)
    fun endFrame()

    fun onPause()
    fun onResume()
    fun release()
}

/**
 * Optional future Vulkan backend placeholder. Reports honest unsupported status
 * rather than pretending Vulkan rendering succeeded.
 */
class VulkanBackendStub(
    vulkanHardwarePresent: Boolean = false,
) : GraphicsBackend {
    override val capabilities = GpuBackendCapabilities(
        backendType = GraphicsBackendType.VULKAN,
        supportsEs3 = false,
        supportsVulkan = vulkanHardwarePresent,
    )
    override val isContextActive: Boolean = false

    private fun unsupported(): Nothing =
        throw UnsupportedOperationException(
            "Vulkan backend is reserved as an optional future backend; use OpenGL ES 3.0",
        )

    override fun initialize(viewportWidth: Int, viewportHeight: Int) = unsupported()
    override fun resize(viewportWidth: Int, viewportHeight: Int) = unsupported()
    override fun createTexture(width: Int, height: Int, format: GpuTextureFormat, pixels: ByteArray?) = unsupported()
    override fun updateTexture(handle: GpuTextureHandle, pixels: ByteArray) = unsupported()
    override fun deleteTexture(handle: GpuTextureHandle) = unsupported()
    override fun createBuffer(usage: GpuBufferUsage, data: ByteArray) = unsupported()
    override fun updateBuffer(handle: GpuBufferHandle, data: ByteArray) = unsupported()
    override fun deleteBuffer(handle: GpuBufferHandle) = unsupported()
    override fun beginFrame(clearArgb: Int) = unsupported()
    override fun drawTexturedQuad(texture: GpuTextureHandle, x: Float, y: Float, width: Float, height: Float) = unsupported()
    override fun presentSurface(surface: VirtualDisplaySurface) = unsupported()
    override fun endFrame() = unsupported()
    override fun onPause() {}
    override fun onResume() {}
    override fun release() {}
}

/**
 * Memory-bounded GPU texture and buffer manager with LRU eviction and
 * context-loss cleanup.
 */
class GpuResourceManager(
    private val backend: GraphicsBackend,
    val maxMemoryBytes: Long = 128L * 1024L * 1024L,
) {
    private val lock = Any()
    private val textures = LinkedHashMap<String, GpuTextureHandle>(16, 0.75f, true) // accessOrder = true (LRU)
    private val buffers = LinkedHashMap<String, GpuBufferHandle>()

    var usedTextureBytes: Long = 0L
        private set
    var usedBufferBytes: Long = 0L
        private set
    val totalUsedBytes: Long get() = usedTextureBytes + usedBufferBytes
    var evictedTextureCount: Int = 0
        private set

    fun allocateTexture(
        key: String,
        width: Int,
        height: Int,
        format: GpuTextureFormat = GpuTextureFormat.RGBA8,
        pixels: ByteArray? = null,
    ): GpuTextureHandle = synchronized(lock) {
        textures.remove(key)?.let { old ->
            backend.deleteTexture(old)
            usedTextureBytes = (usedTextureBytes - old.byteSize).coerceAtLeast(0L)
        }
        val needed = width.toLong() * height.toLong() * format.bytesPerPixel.toLong()
        evictTexturesUntil(maxMemoryBytes - needed)
        val handle = backend.createTexture(width, height, format, pixels)
        textures[key] = handle
        usedTextureBytes += handle.byteSize
        handle
    }

    fun getTexture(key: String): GpuTextureHandle? = synchronized(lock) { textures[key] }

    fun releaseTexture(key: String): Boolean = synchronized(lock) {
        val h = textures.remove(key) ?: return false
        backend.deleteTexture(h)
        usedTextureBytes = (usedTextureBytes - h.byteSize).coerceAtLeast(0L)
        true
    }

    fun allocateBuffer(key: String, usage: GpuBufferUsage, data: ByteArray): GpuBufferHandle = synchronized(lock) {
        buffers.remove(key)?.let { old ->
            backend.deleteBuffer(old)
            usedBufferBytes = (usedBufferBytes - old.byteSize).coerceAtLeast(0L)
        }
        evictTexturesUntil(maxMemoryBytes - data.size.toLong())
        val handle = backend.createBuffer(usage, data)
        buffers[key] = handle
        usedBufferBytes += handle.byteSize
        handle
    }

    fun getBuffer(key: String): GpuBufferHandle? = synchronized(lock) { buffers[key] }

    fun releaseBuffer(key: String): Boolean = synchronized(lock) {
        val h = buffers.remove(key) ?: return false
        backend.deleteBuffer(h)
        usedBufferBytes = (usedBufferBytes - h.byteSize).coerceAtLeast(0L)
        true
    }

    /** Trims LRU cached textures down to [targetBytes] (used on Android `onTrimMemory`). */
    fun trimTexturesTo(targetBytes: Long): Int = synchronized(lock) {
        evictTexturesUntil(targetBytes.coerceAtLeast(0L))
    }

    /** Releases all tracked GPU textures and buffers (called on GL context loss or shutdown). */
    fun releaseAll() = synchronized(lock) {
        for (tex in textures.values) backend.deleteTexture(tex)
        for (buf in buffers.values) backend.deleteBuffer(buf)
        textures.clear()
        buffers.clear()
        usedTextureBytes = 0L
        usedBufferBytes = 0L
    }

    fun textureCount(): Int = synchronized(lock) { textures.size }
    fun bufferCount(): Int = synchronized(lock) { buffers.size }

    private fun evictTexturesUntil(targetTotalBytes: Long): Int {
        var evicted = 0
        val it = textures.entries.iterator()
        while (totalUsedBytes > targetTotalBytes && it.hasNext()) {
            val entry = it.next()
            backend.deleteTexture(entry.value)
            usedTextureBytes = (usedTextureBytes - entry.value.byteSize).coerceAtLeast(0L)
            it.remove()
            evicted++
            evictedTextureCount++
        }
        return evicted
    }

    companion object {
        /** Converts ARGB8888 pixel array (from [VirtualDisplaySurface]) to OpenGL RGBA8888 byte buffer. */
        fun argbToRgbaBytes(argb: IntArray): ByteArray {
            val out = ByteArray(argb.size * 4)
            for (i in argb.indices) {
                val p = argb[i]
                val o = i * 4
                out[o] = ((p ushr 16) and 0xFF).toByte()
                out[o + 1] = ((p ushr 8) and 0xFF).toByte()
                out[o + 2] = (p and 0xFF).toByte()
                out[o + 3] = ((p ushr 24) and 0xFF).toByte()
            }
            return out
        }

        fun floatArrayToBytes(floats: FloatArray): ByteArray {
            val bb = ByteBuffer.allocate(floats.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (f in floats) bb.putFloat(f)
            return bb.array()
        }
    }
}
