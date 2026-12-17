package org.lumiax.app.graphics

import android.content.Context
import android.opengl.GLSurfaceView
import org.lumiax.emulator.graphics.FramePacer
import org.lumiax.emulator.graphics.GpuResourceManager
import org.lumiax.emulator.graphics.GraphicsBackend
import org.lumiax.emulator.graphics.LifecycleAwareRenderController
import org.lumiax.emulator.graphics.VirtualDisplaySurface
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * Lifecycle-aware Android `GLSurfaceView.Renderer` binding [OpenGlEs3Backend],
 * [GpuResourceManager], and [FramePacer] to the Android Activity/Surface lifecycle.
 */
class LumiaGlSurfaceHost(
    context: Context,
    targetFps: Int = 60,
    private val onDrawFrameCallback: (GraphicsBackend) -> Unit,
) : GLSurfaceView.Renderer {

    val backend: GraphicsBackend = GraphicsBackendSelector.createBackend(context)
    val controller: LifecycleAwareRenderController = LifecycleAwareRenderController(
        backend = backend,
        resources = GpuResourceManager(backend, backend.capabilities.maxVramBudgetBytes),
        pacer = FramePacer(targetFps = targetFps),
    )

    fun attachTo(surfaceView: GLSurfaceView) {
        surfaceView.setEGLContextClientVersion(3)
        surfaceView.preserveEGLContextOnPause = true
        surfaceView.setRenderer(this)
        surfaceView.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        controller.onSurfaceCreated(VirtualDisplaySurface.WVGA_WIDTH, VirtualDisplaySurface.WVGA_HEIGHT)
        controller.onResume()
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        controller.onSurfaceChanged(width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        val now = System.nanoTime()
        val sleepMs = controller.pacer.sleepMillisUntilNextFrame(now)
        if (sleepMs > 1L) {
            try {
                Thread.sleep(sleepMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        controller.renderFrame(System.nanoTime()) { gfx ->
            onDrawFrameCallback(gfx)
        }
    }

    fun onActivityResume() = controller.onResume()
    fun onActivityPause() = controller.onPause()
    fun onTrimMemory(severityFraction: Double = 0.5): Int = controller.onTrimMemory(severityFraction)
    fun onDestroy() = controller.onDestroy()
}
