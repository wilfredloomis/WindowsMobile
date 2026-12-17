package org.lumiax.emulator.graphics

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class Phase5GraphicsAndAudioTest {

    private class FakeGraphicsBackend(
        maxVramBudgetBytes: Long = 1024L,
    ) : GraphicsBackend {
        override val capabilities = GpuBackendCapabilities(
            backendType = GraphicsBackendType.OPENGL_ES_3_0,
            maxTextureSize = 4096,
            supportsEs3 = true,
            supportsVulkan = false,
            maxVramBudgetBytes = maxVramBudgetBytes,
        )
        override var isContextActive: Boolean = false
            private set

        private var nextTexId = 1
        private var nextBufId = 1
        val liveTextures = mutableMapOf<Int, GpuTextureHandle>()
        val liveBuffers = mutableMapOf<Int, GpuBufferHandle>()
        val deletedTextureIds = mutableListOf<Int>()
        val deletedBufferIds = mutableListOf<Int>()
        var framesRendered = 0
        var lastClearArgb = 0
        var surfacesPresented = 0
        var resizeCount = 0

        override fun initialize(viewportWidth: Int, viewportHeight: Int) {
            isContextActive = true
        }

        override fun resize(viewportWidth: Int, viewportHeight: Int) {
            resizeCount++
        }

        override fun createTexture(
            width: Int,
            height: Int,
            format: GpuTextureFormat,
            pixels: ByteArray?,
        ): GpuTextureHandle {
            val h = GpuTextureHandle(nextTexId++, width, height, format)
            liveTextures[h.id] = h
            return h
        }

        override fun updateTexture(handle: GpuTextureHandle, pixels: ByteArray) {
            require(liveTextures.containsKey(handle.id)) { "Unknown texture ${handle.id}" }
        }

        override fun deleteTexture(handle: GpuTextureHandle) {
            liveTextures.remove(handle.id)
            deletedTextureIds += handle.id
        }

        override fun createBuffer(usage: GpuBufferUsage, data: ByteArray): GpuBufferHandle {
            val h = GpuBufferHandle(nextBufId++, usage, data.size.toLong())
            liveBuffers[h.id] = h
            return h
        }

        override fun updateBuffer(handle: GpuBufferHandle, data: ByteArray) {
            require(liveBuffers.containsKey(handle.id)) { "Unknown buffer ${handle.id}" }
        }

        override fun deleteBuffer(handle: GpuBufferHandle) {
            liveBuffers.remove(handle.id)
            deletedBufferIds += handle.id
        }

        override fun beginFrame(clearArgb: Int) {
            lastClearArgb = clearArgb
        }

        override fun drawTexturedQuad(
            texture: GpuTextureHandle,
            x: Float,
            y: Float,
            width: Float,
            height: Float,
        ) {
            require(liveTextures.containsKey(texture.id))
        }

        override fun presentSurface(surface: VirtualDisplaySurface) {
            surfacesPresented++
        }

        override fun endFrame() {
            framesRendered++
        }

        override fun onPause() {
            isContextActive = false
        }

        override fun onResume() {
            isContextActive = true
        }

        override fun release() {
            isContextActive = false
            liveTextures.clear()
            liveBuffers.clear()
        }
    }

    @Test
    fun gpuResourceManagerEnforcesBudgetWithLruEviction() {
        val backend = FakeGraphicsBackend(maxVramBudgetBytes = 128L)
        // Each 4x4 RGBA8 texture is 64 bytes -> max 2 textures fit in 128 bytes.
        val mgr = GpuResourceManager(backend, maxMemoryBytes = 128L)

        val t1 = mgr.allocateTexture("t1", 4, 4, GpuTextureFormat.RGBA8)
        val t2 = mgr.allocateTexture("t2", 4, 4, GpuTextureFormat.RGBA8)
        assertEquals(128L, mgr.usedTextureBytes)
        assertEquals(2, mgr.textureCount())

        // Touch t1 so t2 becomes least-recently-used.
        assertNotNull(mgr.getTexture("t1"))

        val t3 = mgr.allocateTexture("t3", 4, 4, GpuTextureFormat.RGBA8)
        assertEquals(128L, mgr.usedTextureBytes)
        assertEquals(2, mgr.textureCount())
        assertEquals(1, mgr.evictedTextureCount)
        assertNotNull(mgr.getTexture("t1"))
        assertNull(mgr.getTexture("t2"))
        assertNotNull(mgr.getTexture("t3"))
        assertTrue(backend.deletedTextureIds.contains(t2.id))
        assertTrue(backend.liveTextures.containsKey(t1.id))
        assertTrue(backend.liveTextures.containsKey(t3.id))
    }

    @Test
    fun gpuResourceManagerTracksBuffersTrimAndReleaseAll() {
        val backend = FakeGraphicsBackend(maxVramBudgetBytes = 512L)
        val mgr = GpuResourceManager(backend, maxMemoryBytes = 512L)

        mgr.allocateTexture("a", 4, 4, GpuTextureFormat.RGBA8) // 64B
        mgr.allocateTexture("b", 4, 4, GpuTextureFormat.RGBA8) // 64B
        val vb = mgr.allocateBuffer("quad", GpuBufferUsage.VERTEX, ByteArray(32))

        assertEquals(128L, mgr.usedTextureBytes)
        assertEquals(32L, mgr.usedBufferBytes)
        assertEquals(160L, mgr.totalUsedBytes)
        assertEquals(vb, mgr.getBuffer("quad"))

        val trimmed = mgr.trimTexturesTo(96L)
        assertEquals(1, trimmed)
        assertEquals(64L, mgr.usedTextureBytes)

        mgr.releaseAll()
        assertEquals(0L, mgr.totalUsedBytes)
        assertEquals(0, mgr.textureCount())
        assertEquals(0, mgr.bufferCount())
        assertTrue(backend.liveTextures.isEmpty())
        assertTrue(backend.liveBuffers.isEmpty())
    }

    @Test
    fun argbToRgbaAndFloatArrayConversionsProduceExpectedBytes() {
        // ARGB = 0xAA112233 -> R=0x11, G=0x22, B=0x33, A=0xAA
        val rgba = GpuResourceManager.argbToRgbaBytes(intArrayOf(0xAA112233.toInt()))
        assertArrayEquals(
            byteArrayOf(0x11, 0x22, 0x33, 0xAA.toByte()),
            rgba,
        )
        val floats = GpuResourceManager.floatArrayToBytes(floatArrayOf(1.0f, -1.0f))
        assertEquals(8, floats.size)
    }

    @Test
    fun framePacerEnforcesBudgetAndCountsDroppedFrames() {
        val pacer = FramePacer(targetFps = 60)
        val budget = pacer.frameBudgetNanos // ~16_666_666 ns
        assertEquals(1_000_000_000L / 60L, budget)

        // First frame is always permitted
        assertTrue(pacer.shouldRenderFrame(0L))
        pacer.recordFrame(frameStartNanos = 0L, renderDurationNanos = 4_000_000L)
        assertEquals(1L, pacer.renderedFrames)
        assertEquals(0L, pacer.droppedFrames)

        // 5 ms later: throttled
        assertFalse(pacer.shouldRenderFrame(5_000_000L))
        assertTrue(pacer.sleepMillisUntilNextFrame(5_000_000L) >= 10L)

        // 17 ms later: allowed
        assertTrue(pacer.shouldRenderFrame(17_000_000L))
        pacer.recordFrame(frameStartNanos = 17_000_000L, renderDurationNanos = 6_000_000L)
        assertEquals(2L, pacer.renderedFrames)
        assertEquals(0L, pacer.droppedFrames)
        assertTrue(pacer.emaFrameDurationNanos > 4_000_000.0)

        // Stall of 100 ms (~6 frames at 60 FPS) records dropped frames
        pacer.recordFrame(frameStartNanos = 117_000_000L, renderDurationNanos = 5_000_000L)
        assertTrue(pacer.droppedFrames >= 4L)

        // Clamping bounds (15..120)
        pacer.targetFps = 5
        assertEquals(15, pacer.targetFps)
        pacer.targetFps = 300
        assertEquals(120, pacer.targetFps)
    }

    @Test
    fun lifecycleAwareRenderControllerManagesTransitionsAndMemoryTrim() {
        val backend = FakeGraphicsBackend(maxVramBudgetBytes = 512L)
        val pacer = FramePacer(targetFps = 60)
        val controller = LifecycleAwareRenderController(
            backend = backend,
            resources = GpuResourceManager(backend, maxMemoryBytes = 512L),
            pacer = pacer,
        )

        assertEquals(RenderLifecycleState.CREATED, controller.state)
        assertFalse(controller.renderFrame(0L) {})

        controller.onSurfaceCreated(480, 800)
        assertEquals(RenderLifecycleState.SURFACE_READY, controller.state)
        assertFalse(controller.renderFrame(0L) {})

        controller.onResume()
        assertEquals(RenderLifecycleState.RUNNING, controller.state)
        assertTrue(controller.renderFrame(0L) { b ->
            b.presentSurface(VirtualDisplaySurface(480, 800))
        })
        assertEquals(1, backend.framesRendered)
        assertEquals(1, backend.surfacesPresented)

        // Allocate 4 textures (64B each = 256B), then trim 50%
        repeat(4) { idx ->
            controller.resources.allocateTexture("tex_$idx", 4, 4, GpuTextureFormat.RGBA8)
        }
        val evicted = controller.onTrimMemory(0.5)
        assertEquals(2, evicted)
        assertEquals(2, controller.resources.textureCount())

        // Pause suppresses rendering
        controller.onPause()
        assertEquals(RenderLifecycleState.PAUSED, controller.state)
        assertFalse(controller.renderFrame(100_000_000L) {})

        // Surface loss releases all GPU resources
        controller.onSurfaceDestroyed()
        assertEquals(RenderLifecycleState.SURFACE_LOST, controller.state)
        assertEquals(0, controller.resources.textureCount())

        // Destroy finalizes controller
        controller.onDestroy()
        assertEquals(RenderLifecycleState.DESTROYED, controller.state)
        assertFalse(controller.renderFrame(200_000_000L) {})
    }

    @Test
    fun vulkanBackendStubReportsHonestUnsupportedStatus() {
        val vk = VulkanBackendStub(vulkanHardwarePresent = true)
        assertEquals(GraphicsBackendType.VULKAN, vk.capabilities.backendType)
        assertTrue(vk.capabilities.supportsVulkan)
        assertFalse(vk.isContextActive)

        val ops = listOf<() -> Unit>(
            { vk.initialize(480, 800) },
            { vk.createTexture(4, 4, GpuTextureFormat.RGBA8) },
            { vk.createBuffer(GpuBufferUsage.VERTEX, ByteArray(16)) },
            { vk.beginFrame(VirtualDisplaySurface.BLACK_ARGB) },
            { vk.presentSurface(VirtualDisplaySurface(480, 800)) },
        )
        for (op in ops) {
            try {
                op()
                fail("Expected UnsupportedOperationException from VulkanBackendStub")
            } catch (_: UnsupportedOperationException) {
                // Expected honest unsupported status
            }
        }
    }
}
