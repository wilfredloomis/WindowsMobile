package org.lumiax.runtimes.xna

import org.lumiax.packages.FrameworkType
import org.lumiax.runtime.Runtime
import org.lumiax.runtime.RuntimeState

/**
 * XNA Framework 4.0 for Windows Phone and Silverlight/XNA mixed application host.
 *
 * Phase 4 provides `Game`/`GameTime`/`GameComponent` scheduling, `GraphicsDevice`,
 * `GraphicsDeviceManager`, `SpriteBatch`, `Texture2D`, `SpriteFont`, XNB binary
 * parsing & `ContentManager`, `TouchPanel` & accelerometer, `SoundEffect`/`Song`/
 * `MediaPlayer`, `IsolatedStorage` integration, Silverlight/XNA mixed mode, and
 * shared native dependency routing via `NativeDependencyService`.
 */
object XnaRuntime : Runtime {
    override val id = "xna"
    override val displayName = "XNA Framework 4.0 for Windows Phone"
    override val frameworks = setOf(FrameworkType.XNA, FrameworkType.SILVERLIGHT_XNA)
    override val state = RuntimeState.EXPERIMENTAL
    override val statusMessage =
        "Experimental XNA 4.0 runtime (Phase 4): Game loop, GraphicsDevice/SpriteBatch/Texture2D, XNB content " +
            "readers, SpriteFont, TouchPanel/Accelerometer, SoundEffect/Song/MediaPlayer, IsolatedStorage, " +
            "Silverlight/XNA mixed mode, and shared NativeDependencyService routing."
}
