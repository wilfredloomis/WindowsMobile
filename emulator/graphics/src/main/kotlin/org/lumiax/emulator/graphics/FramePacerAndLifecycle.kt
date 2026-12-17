package org.lumiax.emulator.graphics

/** Lifecycle states for the Android/host rendering pipeline. */
enum class RenderLifecycleState {
    CREATED,
    SURFACE_READY,
    RUNNING,
    PAUSED,
    SURFACE_LOST,
    DESTROYED,
}

/**
 * Deterministic frame pacer controlling target FPS (e.g. 30 FPS for WP8.1 XNA
 * or 60 FPS for WinRT/Silverlight), measuring EMA frame duration, and tracking
 * dropped frames to prevent thermal throttling and battery drain.
 */
class FramePacer(
    targetFps: Int = 60,
) {
    var targetFps: Int = targetFps.coerceIn(15, 120)
        set(value) {
            field = value.coerceIn(15, 120)
        }

    val frameBudgetNanos: Long get() = 1_000_000_000L / targetFps.toLong()

    private var lastFrameStartNanos: Long = -1L
    var renderedFrames: Long = 0L
        private set
    var droppedFrames: Long = 0L
        private set
    var emaFrameDurationNanos: Double = 0.0
        private set

    fun shouldRenderFrame(nowNanos: Long): Boolean {
        if (lastFrameStartNanos < 0L) return true
        return (nowNanos - lastFrameStartNanos) >= frameBudgetNanos
    }

    fun sleepMillisUntilNextFrame(nowNanos: Long): Long {
        if (lastFrameStartNanos < 0L) return 0L
        val remainingNanos = (lastFrameStartNanos + frameBudgetNanos) - nowNanos
        return if (remainingNanos <= 0L) 0L else (remainingNanos / 1_000_000L)
    }

    fun recordFrame(frameStartNanos: Long, renderDurationNanos: Long) {
        if (lastFrameStartNanos >= 0L) {
            val delta = frameStartNanos - lastFrameStartNanos
            if (delta > frameBudgetNanos * 2) {
                droppedFrames += ((delta / frameBudgetNanos) - 1L).coerceAtLeast(1L)
            }
        }
        lastFrameStartNanos = frameStartNanos
        renderedFrames++
        emaFrameDurationNanos = if (renderedFrames == 1L) {
            renderDurationNanos.toDouble()
        } else {
            emaFrameDurationNanos * 0.85 + renderDurationNanos.toDouble() * 0.15
        }
    }

    fun reset() {
        lastFrameStartNanos = -1L
        renderedFrames = 0L
        droppedFrames = 0L
        emaFrameDurationNanos = 0.0
    }
}

/**
 * Lifecycle-aware rendering controller coordinating [GraphicsBackend],
 * [GpuResourceManager], and [FramePacer] across Android Activity & Surface events.
 */
class LifecycleAwareRenderController(
    val backend: GraphicsBackend,
    val resources: GpuResourceManager = GpuResourceManager(backend, backend.capabilities.maxVramBudgetBytes),
    val pacer: FramePacer = FramePacer(targetFps = 60),
) {
    var state: RenderLifecycleState = RenderLifecycleState.CREATED
        private set
    var viewportWidth: Int = 0
        private set
    var viewportHeight: Int = 0
        private set

    fun onSurfaceCreated(width: Int, height: Int) {
        viewportWidth = width
        viewportHeight = height
        backend.initialize(width, height)
        state = RenderLifecycleState.SURFACE_READY
    }

    fun onSurfaceChanged(width: Int, height: Int) {
        viewportWidth = width
        viewportHeight = height
        if (state == RenderLifecycleState.CREATED || state == RenderLifecycleState.SURFACE_LOST) {
            backend.initialize(width, height)
            state = RenderLifecycleState.SURFACE_READY
        } else {
            backend.resize(width, height)
        }
    }

    fun onResume() {
        if (state == RenderLifecycleState.DESTROYED) return
        backend.onResume()
        if (state == RenderLifecycleState.SURFACE_READY || state == RenderLifecycleState.PAUSED) {
            state = RenderLifecycleState.RUNNING
        }
    }

    fun onPause() {
        if (state == RenderLifecycleState.RUNNING) {
            state = RenderLifecycleState.PAUSED
            backend.onPause()
        }
    }

    fun onSurfaceDestroyed() {
        if (state == RenderLifecycleState.DESTROYED) return
        resources.releaseAll()
        backend.onPause()
        state = RenderLifecycleState.SURFACE_LOST
    }

    /** Responds to Android `ComponentCallbacks2.onTrimMemory` by evicting cached GPU textures. */
    fun onTrimMemory(severityFraction: Double = 0.5): Int {
        val keepFraction = (1.0 - severityFraction.coerceIn(0.0, 1.0))
        val target = (resources.totalUsedBytes * keepFraction).toLong()
        return resources.trimTexturesTo(target)
    }

    fun onDestroy() {
        resources.releaseAll()
        backend.release()
        state = RenderLifecycleState.DESTROYED
    }

    /**
     * Executes one paced frame if lifecycle state is [RenderLifecycleState.RUNNING]
     * and [FramePacer.shouldRenderFrame] permits. Returns true if a frame rendered.
     */
    fun renderFrame(
        nowNanos: Long,
        clearArgb: Int = VirtualDisplaySurface.BLACK_ARGB,
        drawCallback: (GraphicsBackend) -> Unit,
    ): Boolean {
        if (state != RenderLifecycleState.RUNNING || !backend.isContextActive) return false
        if (!pacer.shouldRenderFrame(nowNanos)) return false
        val start = System.nanoTime()
        backend.beginFrame(clearArgb)
        drawCallback(backend)
        backend.endFrame()
        val elapsed = (System.nanoTime() - start).coerceAtLeast(0L)
        pacer.recordFrame(nowNanos, elapsed)
        return true
    }
}
