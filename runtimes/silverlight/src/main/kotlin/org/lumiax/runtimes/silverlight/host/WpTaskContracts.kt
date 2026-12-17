package org.lumiax.runtimes.silverlight.host

/** Phase 7 host contract for a `Microsoft.Phone.Tasks` launcher/chooser request. */
data class SilverlightHostRequest(
    val kind: String,
    val values: Map<String, String> = emptyMap(),
)

/** Phase 7 host contract for a `MediaElement` playback action. */
data class SilverlightMediaRequest(
    val action: String,
    val source: String?,
    val state: MediaPlayerBridge.MediaState,
    val volume: Double = 1.0,
    val isMuted: Boolean = false,
    val loop: Boolean = false,
)

/** Live playback status published by the platform media backend to the UI. */
data class SilverlightMediaStatus(
    val source: String? = null,
    val state: MediaPlayerBridge.MediaState = MediaPlayerBridge.MediaState.STOPPED,
    val positionMs: Int = 0,
    val durationMs: Int = 0,
    val volume: Double = 1.0,
    val isMuted: Boolean = false,
    val loop: Boolean = false,
    val error: String? = null,
) {
    val isPlaying: Boolean get() = state == MediaPlayerBridge.MediaState.PLAYING
}
