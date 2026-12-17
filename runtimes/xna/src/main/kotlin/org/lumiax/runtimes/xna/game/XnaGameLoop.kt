package org.lumiax.runtimes.xna.game

import org.lumiax.runtimes.xna.graphics.GraphicsDevice
import org.lumiax.runtimes.xna.graphics.GraphicsDeviceManager

/** XNA `Microsoft.Xna.Framework.Color` (RGBA8888, convertible to Android/VirtualDisplay ARGB). */
data class XnaColor(
    val r: Int,
    val g: Int,
    val b: Int,
    val a: Int = 255,
) {
    fun toArgb(): Int =
        ((a and 0xFF) shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    companion object {
        val WHITE = XnaColor(255, 255, 255, 255)
        val BLACK = XnaColor(0, 0, 0, 255)
        val CORNFLOWER_BLUE = XnaColor(100, 149, 237, 255)
        val RED = XnaColor(255, 0, 0, 255)
        val GREEN = XnaColor(0, 255, 0, 255)
        val BLUE = XnaColor(0, 0, 255, 255)
        val TRANSPARENT = XnaColor(0, 0, 0, 0)

        fun fromArgb(argb: Int): XnaColor = XnaColor(
            r = (argb ushr 16) and 0xFF,
            g = (argb ushr 8) and 0xFF,
            b = argb and 0xFF,
            a = (argb ushr 24) and 0xFF,
        )
    }
}

data class XnaVector2(val x: Float = 0f, val y: Float = 0f) {
    operator fun plus(o: XnaVector2) = XnaVector2(x + o.x, y + o.y)
    operator fun minus(o: XnaVector2) = XnaVector2(x - o.x, y - o.y)
    operator fun times(s: Float) = XnaVector2(x * s, y * s)

    companion object {
        val ZERO = XnaVector2(0f, 0f)
        val ONE = XnaVector2(1f, 1f)
    }
}

data class XnaVector3(val x: Float = 0f, val y: Float = 0f, val z: Float = 0f) {
    companion object {
        val ZERO = XnaVector3(0f, 0f, 0f)
    }
}

data class XnaRectangle(val x: Int, val y: Int, val width: Int, val height: Int) {
    val left: Int get() = x
    val top: Int get() = y
    val right: Int get() = x + width
    val bottom: Int get() = y + height
    fun contains(px: Int, py: Int): Boolean = px in x until right && py in y until bottom
}

/** XNA 4.0 `Microsoft.Xna.Framework.GameTime`. */
data class GameTime(
    val totalGameTimeMillis: Long = 0L,
    val elapsedGameTimeMillis: Long = 0L,
    val isRunningSlowly: Boolean = false,
) {
    val elapsedSeconds: Float get() = elapsedGameTimeMillis / 1000f
    val totalSeconds: Float get() = totalGameTimeMillis / 1000f
}

/** XNA 4.0 `IGameComponent`. */
interface IGameComponent {
    fun initialize()
}

/** XNA 4.0 `IUpdateable`. */
interface IUpdateable {
    var enabled: Boolean
    var updateOrder: Int
    fun update(gameTime: GameTime)
}

/** XNA 4.0 `IDrawable`. */
interface IDrawable {
    var visible: Boolean
    var drawOrder: Int
    fun draw(gameTime: GameTime)
}

/** XNA 4.0 `GameComponent`. */
open class GameComponent(val game: XnaGame) : IGameComponent, IUpdateable {
    override var enabled: Boolean = true
    override var updateOrder: Int = 0
    var initialized: Boolean = false
        private set

    override fun initialize() {
        initialized = true
    }

    override fun update(gameTime: GameTime) {}
}

/** XNA 4.0 `DrawableGameComponent`. */
open class DrawableGameComponent(game: XnaGame) : GameComponent(game), IDrawable {
    override var visible: Boolean = true
    override var drawOrder: Int = 0
    val graphicsDevice: GraphicsDevice get() = game.graphicsDevice

    override fun initialize() {
        super.initialize()
        loadContent()
    }

    protected open fun loadContent() {}
    open fun unloadContent() {}
    override fun draw(gameTime: GameTime) {}
}

/** XNA 4.0 `GameServiceContainer`. */
class GameServiceContainer {
    private val services = LinkedHashMap<Class<*>, Any>()

    fun <T : Any> addService(type: Class<T>, provider: T) {
        services[type] = provider
    }

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> getService(type: Class<T>): T? = services[type] as? T

    fun removeService(type: Class<*>) {
        services.remove(type)
    }
}

/**
 * XNA 4.0 `FrameworkDispatcher` — pumps queued audio/input/framework updates
 * for both pure XNA games and Silverlight/XNA mixed applications.
 */
object FrameworkDispatcher {
    private val callbacks = ArrayList<() -> Unit>()
    var updateCount: Long = 0L
        private set

    @Synchronized
    fun registerHook(hook: () -> Unit) {
        callbacks += hook
    }

    @Synchronized
    fun clearHooks() {
        callbacks.clear()
    }

    fun update() {
        val snapshot = synchronized(this) {
            updateCount++
            callbacks.toList()
        }
        for (cb in snapshot) cb()
    }
}

/**
 * XNA Framework 4.0 `Microsoft.Xna.Framework.Game` lifecycle and fixed/variable
 * timestep scheduler.
 */
open class XnaGame {
    val services = GameServiceContainer()
    val components = ArrayList<IGameComponent>()
    val graphicsDeviceManager: GraphicsDeviceManager = GraphicsDeviceManager(this)
    val graphicsDevice: GraphicsDevice get() = graphicsDeviceManager.graphicsDevice

    var isFixedTimeStep: Boolean = true
    var targetElapsedTimeMillis: Long = 33L // Windows Phone 8.1 XNA default 30 FPS (33.3ms)
    var isActive: Boolean = false
        private set
    var isInitialized: Boolean = false
        private set
    var isRunning: Boolean = false
        private set
    var isExiting: Boolean = false
        private set

    private var accumulatedMillis: Long = 0L
    private var totalGameTimeMillis: Long = 0L
    private var suppressedDraw: Boolean = false

    fun start() {
        if (isInitialized) return
        graphicsDeviceManager.applyChanges()
        initialize()
        loadContent()
        isInitialized = true
        isActive = true
        isRunning = true
    }

    /**
     * Advances the game loop by [elapsedMillis], honoring `isFixedTimeStep` and
     * `targetElapsedTimeMillis`, updating components in `updateOrder` and drawing
     * `IDrawable` components in `drawOrder`.
     */
    fun tick(elapsedMillis: Long) {
        if (!isInitialized) start()
        if (isExiting || !isRunning) return

        val clamped = elapsedMillis.coerceIn(0L, 500L)
        if (isFixedTimeStep) {
            accumulatedMillis += clamped
            var steps = 0
            val maxSteps = 5
            val runningSlowly = accumulatedMillis >= targetElapsedTimeMillis * 2
            while (accumulatedMillis >= targetElapsedTimeMillis && steps < maxSteps && !isExiting) {
                accumulatedMillis -= targetElapsedTimeMillis
                totalGameTimeMillis += targetElapsedTimeMillis
                val gt = GameTime(totalGameTimeMillis, targetElapsedTimeMillis, runningSlowly)
                FrameworkDispatcher.update()
                update(gt)
                steps++
            }
            if (steps > 0 && !isExiting) {
                performDraw(GameTime(totalGameTimeMillis, targetElapsedTimeMillis * steps, runningSlowly))
            }
        } else {
            totalGameTimeMillis += clamped
            val gt = GameTime(totalGameTimeMillis, clamped, false)
            FrameworkDispatcher.update()
            update(gt)
            if (!isExiting) performDraw(gt)
        }
    }

    fun suppressDraw() {
        suppressedDraw = true
    }

    fun onActivated() {
        isActive = true
    }

    fun onDeactivated() {
        isActive = false
    }

    fun exit() {
        if (isExiting) return
        isExiting = true
        isRunning = false
        isActive = false
        for (c in components) {
            if (c is DrawableGameComponent) c.unloadContent()
        }
        unloadContent()
    }

    protected open fun initialize() {
        for (c in components.toList()) {
            c.initialize()
        }
    }

    protected open fun loadContent() {}
    protected open fun unloadContent() {}

    protected open fun update(gameTime: GameTime) {
        val updateables = components.filterIsInstance<IUpdateable>()
            .filter { it.enabled }
            .sortedBy { it.updateOrder }
        for (u in updateables) {
            u.update(gameTime)
        }
    }

    protected open fun beginDraw(): Boolean = true

    protected open fun draw(gameTime: GameTime) {
        val drawables = components.filterIsInstance<IDrawable>()
            .filter { it.visible }
            .sortedBy { it.drawOrder }
        for (d in drawables) {
            d.draw(gameTime)
        }
    }

    protected open fun endDraw() {
        graphicsDevice.present()
    }

    private fun performDraw(gameTime: GameTime) {
        if (suppressedDraw) {
            suppressedDraw = false
            return
        }
        if (beginDraw()) {
            draw(gameTime)
            endDraw()
        }
    }
}
