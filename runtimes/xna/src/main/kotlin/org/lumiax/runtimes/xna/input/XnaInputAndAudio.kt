package org.lumiax.runtimes.xna.input

import org.lumiax.runtime.LumiaVirtualOs
import org.lumiax.runtimes.xna.game.XnaVector2
import org.lumiax.runtimes.xna.game.XnaVector3
import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class TouchLocationState {
    INVALID,
    RELEASED,
    PRESSED,
    MOVED,
}

data class TouchLocation(
    val id: Int,
    val state: TouchLocationState,
    val position: XnaVector2,
    val previousState: TouchLocationState = TouchLocationState.INVALID,
    val previousPosition: XnaVector2 = XnaVector2.ZERO,
)

enum class GestureType(val mask: Int) {
    NONE(0),
    TAP(1),
    DOUBLE_TAP(2),
    HOLD(4),
    HORIZONTAL_DRAG(8),
    VERTICAL_DRAG(16),
    FREE_DRAG(32),
    PINCH(64),
    FLICK(128),
    DRAG_COMPLETE(256),
    PINCH_COMPLETE(512),
}

data class GestureSample(
    val gestureType: GestureType,
    val timestampMillis: Long,
    val position: XnaVector2,
    val position2: XnaVector2 = XnaVector2.ZERO,
    val delta: XnaVector2 = XnaVector2.ZERO,
    val delta2: XnaVector2 = XnaVector2.ZERO,
)

/**
 * XNA 4.0 `Microsoft.Xna.Framework.Input.Touch.TouchPanel` supporting live
 * multi-touch state snapshots and enabled gesture queuing.
 */
class TouchPanel {
    private val lock = Any()
    private val activeTouches = LinkedHashMap<Int, TouchLocation>()
    private val gestureQueue = ArrayDeque<GestureSample>()

    var enabledGesturesMask: Int = GestureType.NONE.mask
    var displayWidth: Int = 480
    var displayHeight: Int = 800

    fun enableGesture(type: GestureType) {
        enabledGesturesMask = enabledGesturesMask or type.mask
    }

    fun isGestureEnabled(type: GestureType): Boolean =
        (enabledGesturesMask and type.mask) != 0

    fun injectTouch(id: Int, state: TouchLocationState, position: XnaVector2) {
        synchronized(lock) {
            val prev = activeTouches[id]
            val loc = TouchLocation(
                id = id,
                state = state,
                position = position,
                previousState = prev?.state ?: TouchLocationState.INVALID,
                previousPosition = prev?.position ?: XnaVector2.ZERO,
            )
            activeTouches[id] = loc
        }
    }

    fun injectGesture(sample: GestureSample): Boolean {
        if (!isGestureEnabled(sample.gestureType)) return false
        synchronized(lock) {
            gestureQueue.addLast(sample)
        }
        return true
    }

    fun getState(): List<TouchLocation> = synchronized(lock) {
        val snapshot = activeTouches.values.toList()
        // Released touches are visible for one GetState() poll then cleared
        val released = activeTouches.filterValues { it.state == TouchLocationState.RELEASED }.keys.toList()
        for (k in released) activeTouches.remove(k)
        snapshot
    }

    val isGestureAvailable: Boolean
        get() = synchronized(lock) { gestureQueue.isNotEmpty() }

    fun readGesture(): GestureSample = synchronized(lock) {
        if (gestureQueue.isEmpty()) throw IllegalStateException("No gesture available in TouchPanel queue")
        gestureQueue.removeFirst()
    }
}

/**
 * Windows Phone `Microsoft.Devices.Sensors.Accelerometer` bridge backed by
 * [LumiaVirtualOs.hardware].
 */
class XnaAccelerometer(
    private val virtualOs: LumiaVirtualOs,
) {
    var isActive: Boolean = false
        private set
    private val listeners = ArrayList<(XnaVector3) -> Unit>()

    fun start() {
        isActive = true
    }

    fun stop() {
        isActive = false
    }

    fun addReadingChangedListener(listener: (XnaVector3) -> Unit) {
        listeners += listener
    }

    fun readCurrentValue(): XnaVector3 {
        val raw = virtualOs.hardware.readSensor("accelerometer")
        val vec = XnaVector3(
            x = (raw["x"] ?: 0.0).toFloat(),
            y = (raw["y"] ?: 0.0).toFloat(),
            z = (raw["z"] ?: -1.0).toFloat(),
        )
        if (isActive) {
            for (l in listeners) l(vec)
        }
        return vec
    }
}

/**
 * Audio output sink interface implemented in Phase 5 by Android `AudioTrack` / `MediaPlayer`,
 * and in headless tests by an in-memory capture sink.
 */
interface XnaAudioOutputSink {
    fun playPcm(
        pcmData: ByteArray,
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int,
        volume: Float,
        pitch: Float,
        pan: Float,
    ) {}

    fun playSong(song: Song, volume: Float, isRepeating: Boolean) {}
    fun pauseSong() {}
    fun resumeSong() {}
    fun stopSong() {}
}

enum class SoundState {
    PLAYING,
    PAUSED,
    STOPPED,
}

/**
 * XNA 4.0 `Microsoft.Xna.Framework.Audio.SoundEffect` supporting XNB PCM buffers
 * and RIFF/WAVE stream decoding (`fromStream`).
 */
class SoundEffect(
    val pcmData: ByteArray,
    val sampleRate: Int,
    val channels: Int,
    val bitsPerSample: Int = 16,
    val name: String = "",
    private val sink: XnaAudioOutputSink? = null,
) {
    val durationMillis: Long
        get() {
            val bytesPerSec = (sampleRate * channels * (bitsPerSample / 8)).coerceAtLeast(1)
            return (pcmData.size.toLong() * 1000L) / bytesPerSec
        }

    var isDisposed: Boolean = false
        private set

    fun play(volume: Float = 1f, pitch: Float = 0f, pan: Float = 0f): Boolean {
        if (isDisposed) return false
        sink?.playPcm(
            pcmData = pcmData,
            sampleRate = sampleRate,
            channels = channels,
            bitsPerSample = bitsPerSample,
            volume = volume.coerceIn(0f, 1f),
            pitch = pitch.coerceIn(-1f, 1f),
            pan = pan.coerceIn(-1f, 1f),
        )
        return true
    }

    fun createInstance(): SoundEffectInstance = SoundEffectInstance(this, sink)

    fun dispose() {
        isDisposed = true
    }

    companion object {
        /** Decodes a standard PCM RIFF/WAVE stream into a [SoundEffect]. */
        fun fromStream(wavBytes: ByteArray, name: String = "", sink: XnaAudioOutputSink? = null): SoundEffect {
            require(wavBytes.size >= 44) { "WAV stream too short (${wavBytes.size} bytes)" }
            val bb = ByteBuffer.wrap(wavBytes).order(ByteOrder.LITTLE_ENDIAN)
            val riff = String(wavBytes, 0, 4, Charsets.US_ASCII)
            val wave = String(wavBytes, 8, 4, Charsets.US_ASCII)
            require(riff == "RIFF" && wave == "WAVE") { "Invalid WAV header: $riff/$wave" }

            var channels = 1
            var sampleRate = 44100
            var bitsPerSample = 16
            var pcm = ByteArray(0)
            var pos = 12
            while (pos + 8 <= wavBytes.size) {
                val chunkId = String(wavBytes, pos, 4, Charsets.US_ASCII)
                val chunkSize = bb.getInt(pos + 4).coerceAtLeast(0)
                val dataStart = pos + 8
                val dataEnd = (dataStart + chunkSize).coerceAtMost(wavBytes.size)
                when (chunkId) {
                    "fmt " -> if (dataStart + 16 <= wavBytes.size) {
                        channels = bb.getShort(dataStart + 2).toInt() and 0xFFFF
                        sampleRate = bb.getInt(dataStart + 4)
                        bitsPerSample = bb.getShort(dataStart + 14).toInt() and 0xFFFF
                    }
                    "data" -> {
                        pcm = wavBytes.copyOfRange(dataStart, dataEnd)
                    }
                }
                pos = dataEnd + (chunkSize and 1)
            }
            return SoundEffect(
                pcmData = pcm,
                sampleRate = sampleRate,
                channels = channels,
                bitsPerSample = bitsPerSample,
                name = name,
                sink = sink,
            )
        }
    }
}

/** XNA 4.0 `Microsoft.Xna.Framework.Audio.SoundEffectInstance`. */
class SoundEffectInstance(
    val soundEffect: SoundEffect,
    private val sink: XnaAudioOutputSink? = null,
) {
    var state: SoundState = SoundState.STOPPED
        private set
    var isLooped: Boolean = false
    var volume: Float = 1f
    var pitch: Float = 0f
    var pan: Float = 0f

    fun play() {
        if (soundEffect.isDisposed) return
        state = SoundState.PLAYING
        sink?.playPcm(
            soundEffect.pcmData,
            soundEffect.sampleRate,
            soundEffect.channels,
            soundEffect.bitsPerSample,
            volume.coerceIn(0f, 1f),
            pitch.coerceIn(-1f, 1f),
            pan.coerceIn(-1f, 1f),
        )
    }

    fun pause() {
        if (state == SoundState.PLAYING) state = SoundState.PAUSED
    }

    fun resume() {
        if (state == SoundState.PAUSED) state = SoundState.PLAYING
    }

    fun stop() {
        state = SoundState.STOPPED
    }
}

/** XNA 4.0 `Microsoft.Xna.Framework.Media.Song`. */
data class Song(
    val name: String,
    val assetPath: String,
    val durationMillis: Long,
)

enum class MediaState {
    STOPPED,
    PLAYING,
    PAUSED,
}

/** XNA 4.0 `Microsoft.Xna.Framework.Media.MediaPlayer`. */
class XnaMediaPlayer(
    private val sink: XnaAudioOutputSink? = null,
) {
    var state: MediaState = MediaState.STOPPED
        private set
    var activeSong: Song? = null
        private set
    var volume: Float = 1f
        set(value) {
            field = value.coerceIn(0f, 1f)
        }
    var isRepeating: Boolean = false
    var isMuted: Boolean = false
    var playPositionMillis: Long = 0L

    fun play(song: Song) {
        activeSong = song
        playPositionMillis = 0L
        state = MediaState.PLAYING
        sink?.playSong(song, if (isMuted) 0f else volume, isRepeating)
    }

    fun pause() {
        if (state == MediaState.PLAYING) {
            state = MediaState.PAUSED
            sink?.pauseSong()
        }
    }

    fun resume() {
        if (state == MediaState.PAUSED) {
            state = MediaState.PLAYING
            sink?.resumeSong()
        }
    }

    fun stop() {
        state = MediaState.STOPPED
        playPositionMillis = 0L
        sink?.stopSong()
    }
}
