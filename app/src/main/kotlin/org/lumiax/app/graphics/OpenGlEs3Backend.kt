package org.lumiax.app.graphics

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.opengl.GLES30
import org.lumiax.emulator.graphics.GpuBackendCapabilities
import org.lumiax.emulator.graphics.GpuBufferHandle
import org.lumiax.emulator.graphics.GpuBufferUsage
import org.lumiax.emulator.graphics.GpuResourceManager
import org.lumiax.emulator.graphics.GpuTextureFormat
import org.lumiax.emulator.graphics.GpuTextureHandle
import org.lumiax.emulator.graphics.GraphicsBackend
import org.lumiax.emulator.graphics.GraphicsBackendType
import org.lumiax.emulator.graphics.VirtualDisplaySurface
import org.lumiax.emulator.graphics.VulkanBackendStub
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Probes Android GPU capabilities and selects the active [GraphicsBackend]
 * (OpenGL ES 3.0 primary, optional future Vulkan probe).
 */
object GraphicsBackendSelector {
    fun detectCapabilities(context: Context): GpuBackendCapabilities {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val esVersion = am?.deviceConfigurationInfo?.reqGlEsVersion ?: 0
        val supportsEs3 = esVersion >= 0x30000
        val supportsVulkan = context.packageManager.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_LEVEL)
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        // Cap GPU texture/buffer budget to 10% of system RAM, bounded to [64MB..256MB]
        val vramBudget = (memInfo.totalMem / 10L).coerceIn(64L * 1024L * 1024L, 256L * 1024L * 1024L)
        return GpuBackendCapabilities(
            backendType = GraphicsBackendType.OPENGL_ES_3_0,
            maxTextureSize = 4096,
            supportsEs3 = supportsEs3,
            supportsVulkan = supportsVulkan,
            maxVramBudgetBytes = vramBudget,
        )
    }

    fun createBackend(context: Context, preferVulkan: Boolean = false): GraphicsBackend {
        val caps = detectCapabilities(context)
        if (preferVulkan) {
            return VulkanBackendStub(vulkanHardwarePresent = caps.supportsVulkan)
        }
        return OpenGlEs3Backend(caps)
    }
}

/**
 * Genuine Android OpenGL ES 3.0 (`GLES30`) implementation of [GraphicsBackend].
 *
 * Compiles `#version 300 es` vertex/fragment shaders, manages GPU-backed textures,
 * VAOs, and VBOs, and presents [VirtualDisplaySurface] framebuffers via a
 * persistent streaming texture without per-frame allocations.
 */
class OpenGlEs3Backend(
    override val capabilities: GpuBackendCapabilities = GpuBackendCapabilities(
        backendType = GraphicsBackendType.OPENGL_ES_3_0,
        supportsEs3 = true,
    ),
) : GraphicsBackend {

    @Volatile
    override var isContextActive: Boolean = false
        private set

    private var viewportWidth: Int = 480
    private var viewportHeight: Int = 800
    private var programId: Int = 0
    private var vaoId: Int = 0
    private var quadVboId: Int = 0
    private var surfaceTexture: GpuTextureHandle? = null
    private var surfaceRgbaScratch: ByteBuffer? = null

    private var uProjectionLoc: Int = -1
    private var uRectLoc: Int = -1
    private var uSamplerLoc: Int = -1

    override fun initialize(viewportWidth: Int, viewportHeight: Int) {
        this.viewportWidth = viewportWidth.coerceAtLeast(1)
        this.viewportHeight = viewportHeight.coerceAtLeast(1)

        programId = compileProgram(VERTEX_SHADER_ES3, FRAGMENT_SHADER_ES3)
        uProjectionLoc = GLES30.glGetUniformLocation(programId, "uViewport")
        uRectLoc = GLES30.glGetUniformLocation(programId, "uRect")
        uSamplerLoc = GLES30.glGetUniformLocation(programId, "uTexture")

        val vaos = IntArray(1)
        GLES30.glGenVertexArrays(1, vaos, 0)
        vaoId = vaos[0]

        val vbos = IntArray(1)
        GLES30.glGenBuffers(1, vbos, 0)
        quadVboId = vbos[0]

        // Unit quad: (posX, posY, u, v) as triangle strip
        val quadVerts = floatArrayOf(
            0f, 0f, 0f, 0f,
            1f, 0f, 1f, 0f,
            0f, 1f, 0f, 1f,
            1f, 1f, 1f, 1f,
        )
        val fb: FloatBuffer = ByteBuffer.allocateDirect(quadVerts.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .put(quadVerts)
        fb.position(0)

        GLES30.glBindVertexArray(vaoId)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, quadVboId)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, quadVerts.size * 4, fb, GLES30.GL_STATIC_DRAW)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, 8)
        GLES30.glBindVertexArray(0)

        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glViewport(0, 0, this.viewportWidth, this.viewportHeight)
        isContextActive = true
    }

    override fun resize(viewportWidth: Int, viewportHeight: Int) {
        this.viewportWidth = viewportWidth.coerceAtLeast(1)
        this.viewportHeight = viewportHeight.coerceAtLeast(1)
        if (isContextActive) {
            GLES30.glViewport(0, 0, this.viewportWidth, this.viewportHeight)
        }
    }

    override fun createTexture(
        width: Int,
        height: Int,
        format: GpuTextureFormat,
        pixels: ByteArray?,
    ): GpuTextureHandle {
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        val texId = ids[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        val (internalFmt, glFmt, glType) = glFormatFor(format)
        val buf = pixels?.let { toDirectBuffer(it) }
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, internalFmt, width, height, 0, glFmt, glType, buf)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        return GpuTextureHandle(texId, width, height, format)
    }

    override fun updateTexture(handle: GpuTextureHandle, pixels: ByteArray) {
        if (!isContextActive || handle.id == 0) return
        val (_, glFmt, glType) = glFormatFor(handle.format)
        val buf = toDirectBuffer(pixels)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, handle.id)
        GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, handle.width, handle.height, glFmt, glType, buf)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
    }

    override fun deleteTexture(handle: GpuTextureHandle) {
        if (handle.id != 0 && isContextActive) {
            GLES30.glDeleteTextures(1, intArrayOf(handle.id), 0)
        }
    }

    override fun createBuffer(usage: GpuBufferUsage, data: ByteArray): GpuBufferHandle {
        val ids = IntArray(1)
        GLES30.glGenBuffers(1, ids, 0)
        val target = glBufferTarget(usage)
        val buf = toDirectBuffer(data)
        GLES30.glBindBuffer(target, ids[0])
        GLES30.glBufferData(target, data.size, buf, GLES30.GL_DYNAMIC_DRAW)
        GLES30.glBindBuffer(target, 0)
        return GpuBufferHandle(ids[0], usage, data.size.toLong())
    }

    override fun updateBuffer(handle: GpuBufferHandle, data: ByteArray) {
        if (!isContextActive || handle.id == 0) return
        val target = glBufferTarget(handle.usage)
        val buf = toDirectBuffer(data)
        GLES30.glBindBuffer(target, handle.id)
        GLES30.glBufferSubData(target, 0, data.size, buf)
        GLES30.glBindBuffer(target, 0)
    }

    override fun deleteBuffer(handle: GpuBufferHandle) {
        if (handle.id != 0 && isContextActive) {
            GLES30.glDeleteBuffers(1, intArrayOf(handle.id), 0)
        }
    }

    override fun beginFrame(clearArgb: Int) {
        if (!isContextActive) return
        val a = ((clearArgb ushr 24) and 0xFF) / 255f
        val r = ((clearArgb ushr 16) and 0xFF) / 255f
        val g = ((clearArgb ushr 8) and 0xFF) / 255f
        val b = (clearArgb and 0xFF) / 255f
        GLES30.glClearColor(r, g, b, a)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
    }

    override fun drawTexturedQuad(texture: GpuTextureHandle, x: Float, y: Float, width: Float, height: Float) {
        if (!isContextActive || programId == 0 || texture.id == 0) return
        GLES30.glUseProgram(programId)
        GLES30.glUniform2f(uProjectionLoc, viewportWidth.toFloat(), viewportHeight.toFloat())
        GLES30.glUniform4f(uRectLoc, x, y, width, height)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture.id)
        GLES30.glUniform1i(uSamplerLoc, 0)
        GLES30.glBindVertexArray(vaoId)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindVertexArray(0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
    }

    override fun presentSurface(surface: VirtualDisplaySurface) {
        if (!isContextActive) return
        val existing = surfaceTexture
        val tex = if (existing == null || existing.width != surface.width || existing.height != surface.height) {
            if (existing != null) deleteTexture(existing)
            createTexture(surface.width, surface.height, GpuTextureFormat.RGBA8, null).also { surfaceTexture = it }
        } else {
            existing
        }
        val rgba = GpuResourceManager.argbToRgbaBytes(surface.copyPixels())
        val needed = rgba.size
        val scratch = surfaceRgbaScratch?.takeIf { it.capacity() >= needed }
            ?: ByteBuffer.allocateDirect(needed).order(ByteOrder.nativeOrder()).also { surfaceRgbaScratch = it }
        scratch.clear()
        scratch.put(rgba)
        scratch.flip()
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex.id)
        GLES30.glTexSubImage2D(
            GLES30.GL_TEXTURE_2D, 0, 0, 0, tex.width, tex.height,
            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, scratch,
        )
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        drawTexturedQuad(tex, 0f, 0f, viewportWidth.toFloat(), viewportHeight.toFloat())
    }

    override fun endFrame() {
        if (isContextActive) {
            GLES30.glFlush()
        }
    }

    override fun onPause() {
        isContextActive = false
    }

    override fun onResume() {
        if (programId != 0) isContextActive = true
    }

    override fun release() {
        if (isContextActive) {
            surfaceTexture?.let { deleteTexture(it) }
            if (quadVboId != 0) GLES30.glDeleteBuffers(1, intArrayOf(quadVboId), 0)
            if (vaoId != 0) GLES30.glDeleteVertexArrays(1, intArrayOf(vaoId), 0)
            if (programId != 0) GLES30.glDeleteProgram(programId)
        }
        surfaceTexture = null
        surfaceRgbaScratch = null
        quadVboId = 0
        vaoId = 0
        programId = 0
        isContextActive = false
    }

    private fun glBufferTarget(usage: GpuBufferUsage): Int = when (usage) {
        GpuBufferUsage.VERTEX -> GLES30.GL_ARRAY_BUFFER
        GpuBufferUsage.INDEX -> GLES30.GL_ELEMENT_ARRAY_BUFFER
        GpuBufferUsage.UNIFORM -> GLES30.GL_UNIFORM_BUFFER
        GpuBufferUsage.STAGING -> GLES30.GL_PIXEL_UNPACK_BUFFER
    }

    private fun glFormatFor(format: GpuTextureFormat): Triple<Int, Int, Int> = when (format) {
        GpuTextureFormat.RGBA8, GpuTextureFormat.BGRA8 -> Triple(GLES30.GL_RGBA8, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE)
        GpuTextureFormat.RGB565 -> Triple(GLES30.GL_RGB565, GLES30.GL_RGB, GLES30.GL_UNSIGNED_SHORT_5_6_5)
        GpuTextureFormat.ALPHA8 -> Triple(GLES30.GL_R8, GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE)
    }

    private fun toDirectBuffer(bytes: ByteArray): ByteBuffer =
        ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).apply {
            put(bytes)
            flip()
        }

    private fun compileProgram(vsSrc: String, fsSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vsSrc)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fsSrc)
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        val status = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, status, 0)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        if (status[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(prog)
            GLES30.glDeleteProgram(prog)
            throw IllegalStateException("OpenGL ES 3.0 program link failed: $log")
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            throw IllegalStateException("OpenGL ES 3.0 shader compile failed: $log")
        }
        return shader
    }

    companion object {
        private const val VERTEX_SHADER_ES3 = """#version 300 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aUv;
uniform vec2 uViewport;
uniform vec4 uRect;
out vec2 vUv;
void main() {
    vec2 px = uRect.xy + aPos * uRect.zw;
    vec2 ndc = (px / uViewport) * 2.0 - 1.0;
    gl_Position = vec4(ndc.x, -ndc.y, 0.0, 1.0);
    vUv = aUv;
}
"""
        private const val FRAGMENT_SHADER_ES3 = """#version 300 es
precision mediump float;
in vec2 vUv;
uniform sampler2D uTexture;
out vec4 fragColor;
void main() {
    fragColor = texture(uTexture, vUv);
}
"""
    }
}
