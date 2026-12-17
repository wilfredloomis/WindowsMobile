package org.lumiax.app.media

import org.lumiax.runtimes.silverlight.host.SilverlightMediaRequest
import org.lumiax.runtimes.silverlight.host.SilverlightMediaStatus

/**
 * Platform-independent contract for the Phase 7 media player. The Android
 * implementation owns an `android.media.MediaPlayer`; JVM tests use the
 * no-op implementation.
 */
interface GuestMediaBackend {
    var onStatus: ((SilverlightMediaStatus) -> Unit)?

    fun prepare(request: SilverlightMediaRequest, mediaBytes: ByteArray?)
    fun play()
    fun pause()
    fun stop()
    fun seekTo(positionMs: Int)
    fun setVolume(volume: Double, isMuted: Boolean)
    fun setLoop(loop: Boolean)
    fun release()
}

/** Test/default backend that tracks state without decoding media. */
class NoOpGuestMediaBackend : GuestMediaBackend {
    override var onStatus: ((SilverlightMediaStatus) -> Unit)? = null

    private var status = SilverlightMediaStatus()

    override fun prepare(request: SilverlightMediaRequest, mediaBytes: ByteArray?) {
        status = SilverlightMediaStatus(
            source = request.source,
            state = org.lumiax.runtimes.silverlight.host.MediaPlayerBridge.MediaState.STOPPED,
            volume = request.volume,
            isMuted = request.isMuted,
            loop = request.loop,
        )
        publish()
    }

    override fun play() {
        status = status.copy(state = org.lumiax.runtimes.silverlight.host.MediaPlayerBridge.MediaState.PLAYING)
        publish()
    }

    override fun pause() {
        if (status.state == org.lumiax.runtimes.silverlight.host.MediaPlayerBridge.MediaState.PLAYING) {
            status = status.copy(state = org.lumiax.runtimes.silverlight.host.MediaPlayerBridge.MediaState.PAUSED)
            publish()
        }
    }

    override fun stop() {
        status = status.copy(
            state = org.lumiax.runtimes.silverlight.host.MediaPlayerBridge.MediaState.STOPPED,
            positionMs = 0,
        )
        publish()
    }

    override fun seekTo(positionMs: Int) {
        status = status.copy(positionMs = positionMs.coerceAtLeast(0))
        publish()
    }

    override fun setVolume(volume: Double, isMuted: Boolean) {
        status = status.copy(volume = volume.coerceIn(0.0, 1.0), isMuted = isMuted)
        publish()
    }

    override fun setLoop(loop: Boolean) {
        status = status.copy(loop = loop)
        publish()
    }

    override fun release() {
        status = SilverlightMediaStatus()
        publish()
    }

    private fun publish() {
        onStatus?.invoke(status)
    }
}
