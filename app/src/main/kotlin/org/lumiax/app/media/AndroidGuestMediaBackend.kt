package org.lumiax.app.media

import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import org.lumiax.runtimes.silverlight.host.MediaPlayerBridge
import org.lumiax.runtimes.silverlight.host.SilverlightMediaRequest
import org.lumiax.runtimes.silverlight.host.SilverlightMediaStatus
import java.io.File

/**
 * Android `MediaPlayer` implementation of the Phase 7 guest media player.
 * All decoder operations run on the main looper; [onStatus] publishes a
 * snapshot the Compose host renderer can display.
 */
class AndroidGuestMediaBackend(
    private val cacheDir: File,
) : GuestMediaBackend {
    override var onStatus: ((SilverlightMediaStatus) -> Unit)? = null

    private val handler = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var status = SilverlightMediaStatus()
    private var prepared = false
    private var pendingPlay = false
    private var pollScheduled = false
    private var mediaFile: File? = null

    override fun prepare(request: SilverlightMediaRequest, mediaBytes: ByteArray?) {
        handler.post {
            releasePlayerInternal()
            prepared = false
            pendingPlay = false
            status = SilverlightMediaStatus(
                source = request.source,
                state = MediaPlayerBridge.MediaState.STOPPED,
                volume = request.volume,
                isMuted = request.isMuted,
                loop = request.loop,
            )
            try {
                val mp = MediaPlayer()
                player = mp
                if (request.source?.startsWith("http://", ignoreCase = true) == true ||
                    request.source?.startsWith("https://", ignoreCase = true) == true
                ) {
                    mp.setDataSource(request.source)
                } else {
                    val bytes = mediaBytes
                    if (bytes == null) {
                        publishError("Media resource not found: ${request.source ?: "<no source>"}")
                        return@post
                    }
                    val file = File(cacheDir, "guest-media-${System.nanoTime()}.bin")
                    file.writeBytes(bytes)
                    mediaFile = file
                    mp.setDataSource(file.absolutePath)
                }
                mp.isLooping = request.loop
                applyVolume(request.volume, request.isMuted)
                mp.setOnPreparedListener { ready ->
                    prepared = true
                    status = status.copy(durationMs = safeDuration(ready))
                    publish()
                    if (pendingPlay) {
                        pendingPlay = false
                        ready.start()
                        status = status.copy(state = MediaPlayerBridge.MediaState.PLAYING)
                        publish()
                        startPolling()
                    }
                }
                mp.setOnCompletionListener {
                    status = status.copy(
                        state = MediaPlayerBridge.MediaState.STOPPED,
                        positionMs = 0,
                        error = null,
                    )
                    publish()
                }
                mp.setOnErrorListener { _, what, extra ->
                    publishError("MediaPlayer error $what/$extra")
                    true
                }
                mp.prepareAsync()
                publish()
            } catch (e: Exception) {
                publishError("Media prepare failed: ${e.message}")
            }
        }
    }

    override fun play() {
        handler.post {
            val mp = player
            when {
                mp == null -> publishError("No media source has been prepared")
                !prepared -> {
                    pendingPlay = true
                    publish()
                }
                else -> try {
                    mp.start()
                    status = status.copy(state = MediaPlayerBridge.MediaState.PLAYING, error = null)
                    publish()
                    startPolling()
                } catch (e: Exception) {
                    publishError("Media playback failed: ${e.message}")
                }
            }
        }
    }

    override fun pause() {
        handler.post {
            val mp = player
            if (mp != null && prepared && status.isPlaying) {
                try {
                    mp.pause()
                    status = status.copy(
                        state = MediaPlayerBridge.MediaState.PAUSED,
                        positionMs = safePosition(mp),
                    )
                    publish()
                } catch (e: Exception) {
                    publishError("Media pause failed: ${e.message}")
                }
            }
        }
    }

    override fun stop() {
        handler.post {
            val mp = player
            if (mp != null && prepared) {
                try {
                    mp.stop()
                } catch (_: IllegalStateException) {
                    // Stopping an already-stopped player is harmless.
                }
            }
            pendingPlay = false
            status = status.copy(state = MediaPlayerBridge.MediaState.STOPPED, positionMs = 0)
            publish()
        }
    }

    override fun seekTo(positionMs: Int) {
        handler.post {
            val mp = player
            if (mp != null && prepared) {
                try {
                    val bounded = positionMs.coerceIn(0, status.durationMs)
                    mp.seekTo(bounded)
                    status = status.copy(positionMs = bounded)
                    publish()
                } catch (_: IllegalStateException) {
                    Unit
                }
            }
        }
    }

    override fun setVolume(volume: Double, isMuted: Boolean) {
        handler.post {
            applyVolume(volume, isMuted)
            status = status.copy(volume = volume.coerceIn(0.0, 1.0), isMuted = isMuted)
            publish()
        }
    }

    override fun setLoop(loop: Boolean) {
        handler.post {
            player?.isLooping = loop
            status = status.copy(loop = loop)
            publish()
        }
    }

    override fun release() {
        handler.post { releasePlayerInternal() }
    }

    private fun applyVolume(volume: Double, isMuted: Boolean) {
        val level = if (isMuted) 0f else volume.coerceIn(0.0, 1.0).toFloat()
        try {
            player?.setVolume(level, level)
        } catch (_: IllegalStateException) {
            Unit
        }
    }

    private fun releasePlayerInternal() {
        pollScheduled = false
        handler.removeCallbacks(poll)
        pendingPlay = false
        prepared = false
        try {
            player?.release()
        } catch (_: Exception) {
            Unit
        }
        player = null
        mediaFile?.delete()
        mediaFile = null
    }

    private val poll = object : Runnable {
        override fun run() {
            val mp = player
            if (mp != null && status.state == MediaPlayerBridge.MediaState.PLAYING) {
                status = status.copy(positionMs = safePosition(mp), durationMs = safeDuration(mp))
                publish()
                handler.postDelayed(this, POLL_INTERVAL_MS)
            } else {
                pollScheduled = false
            }
        }
    }

    private fun startPolling() {
        if (!pollScheduled) {
            pollScheduled = true
            handler.postDelayed(poll, POLL_INTERVAL_MS)
        }
    }

    private fun safePosition(mp: MediaPlayer): Int = try {
        mp.currentPosition
    } catch (_: IllegalStateException) {
        0
    }

    private fun safeDuration(mp: MediaPlayer): Int = try {
        mp.duration
    } catch (_: IllegalStateException) {
        0
    }

    private fun publishError(message: String) {
        status = status.copy(
            state = MediaPlayerBridge.MediaState.STOPPED,
            error = message,
        )
        publish()
    }

    private fun publish() {
        onStatus?.invoke(status)
    }

    private companion object {
        const val POLL_INTERVAL_MS = 250L
    }
}
