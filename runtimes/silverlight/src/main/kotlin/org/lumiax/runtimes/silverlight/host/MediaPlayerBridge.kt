package org.lumiax.runtimes.silverlight.host

import org.lumiax.runtimes.silverlight.vm.ManagedDelegate
import org.lumiax.runtimes.silverlight.vm.ManagedObject

/**
 * Phase 7 media playback bridge for `MediaElement` and
 * `Microsoft.Xna.Framework.Audio.SoundEffect`-style calls (the latter remains
 * stubbed). Playback state is exposed to the app layer through a
 * [MediaPlaybackRequest]; the guest sees `MediaState` values and events.
 */
class MediaPlayerBridge(
    private val dispatcher: SilverlightDispatcher,
    private val onDiagnosticNote: (String) -> Unit = {},
) {
    enum class MediaState { STOPPED, PLAYING, PAUSED }

    data class MediaPlaybackRequest(
        val action: String,
        val source: String?,
        val state: MediaState,
        val volume: Double = 1.0,
        val isMuted: Boolean = false,
        val loop: Boolean = false,
    )

    var onPlaybackRequest: ((MediaPlaybackRequest) -> Unit)? = null

    private val players = LinkedHashMap<Int, MediaPlayerState>()
    private val mediaObject = ManagedObject("System.Windows.Controls.MediaElement")
    private val nextId = 1

    private class MediaPlayerState(
        var source: String? = null,
        var state: MediaState = MediaState.STOPPED,
        var volume: Double = 1.0,
        var isMuted: Boolean = false,
        var loop: Boolean = false,
        var mediaFailed: ManagedDelegate? = null,
        var mediaEnded: ManagedDelegate? = null,
    )

    val state: MediaState get() = players[nextId]?.state ?: MediaState.STOPPED

    fun createMediaElement(): ManagedObject = mediaObject

    fun setSource(player: Any?, source: String?) {
        val st = stateFor(player)
        st.source = source
        publish("source", st)
    }

    fun getSource(player: Any?): String? = stateFor(player).source

    fun play(player: Any?) {
        val st = stateFor(player)
        if (st.source.isNullOrBlank()) {
            onDiagnosticNote("MediaElement.Play: no Source set")
            return
        }
        st.state = MediaState.PLAYING
        publish("play", st)
    }

    fun pause(player: Any?) {
        val st = stateFor(player)
        if (st.state == MediaState.PLAYING) {
            st.state = MediaState.PAUSED
            publish("pause", st)
        }
    }

    fun stop(player: Any?) {
        val st = stateFor(player)
        st.state = MediaState.STOPPED
        publish("stop", st)
    }

    fun setVolume(player: Any?, volume: Double) {
        stateFor(player).volume = volume.coerceIn(0.0, 1.0)
    }

    fun setMuted(player: Any?, muted: Boolean) {
        stateFor(player).isMuted = muted
    }

    fun setLoop(player: Any?, loop: Boolean) {
        stateFor(player).loop = loop
    }

    fun getState(player: Any?): Int = when (stateFor(player).state) {
        MediaState.STOPPED -> 0
        MediaState.PLAYING -> 1
        MediaState.PAUSED -> 2
    }

    fun addMediaEnded(player: Any?, callback: ManagedDelegate?) {
        stateFor(player).mediaEnded = callback
    }

    fun addMediaFailed(player: Any?, callback: ManagedDelegate?) {
        stateFor(player).mediaFailed = callback
    }

    /** Signals completion (end of media) back into the guest via the dispatcher. */
    fun notifyEnded(player: Any?) {
        val st = stateFor(player)
        st.state = MediaState.STOPPED
        st.mediaEnded?.let { callback -> dispatcher.beginInvoke { onMediaEvent?.invoke(callback) } }
        publish("ended", st)
    }

    /** Set by the session so media events re-enter the sandboxed CIL VM. */
    var onMediaEvent: ((ManagedDelegate) -> Unit)? = null

    fun clear() = players.clear()

    private fun stateFor(player: Any?): MediaPlayerState =
        players.getOrPut(nextId) { MediaPlayerState() }

    private fun publish(action: String, state: MediaPlayerState) {
        val request = MediaPlaybackRequest(
            action = action,
            source = state.source,
            state = state.state,
            volume = state.volume,
            isMuted = state.isMuted,
            loop = state.loop,
        )
        onPlaybackRequest?.invoke(request)
    }
}
