package org.lumiax.app.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaPlayer
import org.lumiax.runtimes.xna.input.Song
import org.lumiax.runtimes.xna.input.XnaAudioOutputSink
import kotlin.math.pow

/**
 * Genuine Android audio backend for XNA (`SoundEffect`, `Song`, `MediaPlayer`)
 * and WinRT audio playback using `AudioTrack` (PCM low-latency game audio) and
 * `MediaPlayer` (streaming music), with bounded voice pooling and lifecycle
 * pause/resume cleanup.
 */
class AndroidAudioSink(
    private val maxConcurrentVoices: Int = 12,
    private val songPathResolver: (Song) -> String? = { it.assetPath },
) : XnaAudioOutputSink {

    private val lock = Any()
    private val activeTracks = ArrayDeque<AudioTrack>()
    private var musicPlayer: MediaPlayer? = null
    private var paused = false

    override fun playPcm(
        pcmData: ByteArray,
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int,
        volume: Float,
        pitch: Float,
        pan: Float,
    ) {
        if (paused || pcmData.isEmpty()) return
        val channelMask = if (channels >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val encoding = if (bitsPerSample == 8) AudioFormat.ENCODING_PCM_8BIT else AudioFormat.ENCODING_PCM_16BIT
        val safeRate = sampleRate.coerceIn(8000, 96000)

        val minBuf = AudioTrack.getMinBufferSize(safeRate, channelMask, encoding).coerceAtLeast(pcmData.size)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(encoding)
                    .setSampleRate(safeRate)
                    .setChannelMask(channelMask)
                    .build(),
            )
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()

        // Apply XNA pitch (-1..+1 octave) and volume (0..1)
        if (pitch != 0f) {
            val rate = (safeRate * 2.0.pow(pitch.coerceIn(-1f, 1f).toDouble())).toInt().coerceIn(8000, 96000)
            track.playbackRate = rate
        }
        track.setVolume(volume.coerceIn(0f, 1f))
        track.write(pcmData, 0, pcmData.size)

        synchronized(lock) {
            while (activeTracks.size >= maxConcurrentVoices) {
                val oldest = activeTracks.removeFirst()
                runCatching { oldest.stop(); oldest.release() }
            }
            activeTracks.addLast(track)
        }
        track.play()
    }

    override fun playSong(song: Song, volume: Float, isRepeating: Boolean) {
        stopSong()
        val path = songPathResolver(song) ?: return
        val player = MediaPlayer().apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            setDataSource(path)
            isLooping = isRepeating
            val v = volume.coerceIn(0f, 1f)
            setVolume(v, v)
            prepare()
            if (!paused) start()
        }
        synchronized(lock) { musicPlayer = player }
    }

    override fun pauseSong() {
        synchronized(lock) {
            musicPlayer?.let { if (it.isPlaying) it.pause() }
        }
    }

    override fun resumeSong() {
        synchronized(lock) {
            if (!paused) musicPlayer?.start()
        }
    }

    override fun stopSong() {
        synchronized(lock) {
            musicPlayer?.let { p ->
                runCatching { p.stop() }
                runCatching { p.release() }
            }
            musicPlayer = null
        }
    }

    fun onPause() {
        paused = true
        synchronized(lock) {
            musicPlayer?.let { if (it.isPlaying) it.pause() }
            for (t in activeTracks) {
                runCatching { if (t.playState == AudioTrack.PLAYSTATE_PLAYING) t.pause() }
            }
        }
    }

    fun onResume() {
        paused = false
        synchronized(lock) {
            musicPlayer?.let { runCatching { it.start() } }
            for (t in activeTracks) {
                runCatching { if (t.playState == AudioTrack.PLAYSTATE_PAUSED) t.play() }
            }
        }
    }

    fun release() {
        stopSong()
        synchronized(lock) {
            for (t in activeTracks) {
                runCatching { t.stop(); t.release() }
            }
            activeTracks.clear()
        }
    }
}
