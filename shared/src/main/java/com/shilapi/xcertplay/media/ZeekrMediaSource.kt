/*
 * ZeePlay — CarPlay source provider for the Zeekr media centre. GPLv3 (see LICENSE).
 *
 * The media centre bridge speaks a wire protocol; this class decides *what* is
 * published over it. Keeping the two apart means the transport can be tested and
 * field-debugged on its own, and the source can be swapped without touching the
 * binder code.
 *
 * What the head unit needs, and where it comes from in ZeePlay:
 *
 *   title / artist / album   CarPlayController.nowPlayingSnapshot()   (iAP2 0x5001)
 *   duration / position      same snapshot
 *   playing                  same snapshot, plus the iAP2 playback state
 *   artwork                  Iap2ArtworkTransfer -> Bitmap
 *   play / pause / next      CarPlayController.sendMediaButton()
 *
 * Anything the session does not provide is published as absent rather than as a
 * guess, so the dock shows "CarPlay" with no track instead of a wrong track.
 */
package com.shilapi.xcertplay.media

import android.content.ComponentName
import android.content.Context
import com.shilapi.xcertplay.airplay.CarPlayMediaButton
import com.shilapi.xcertplay.orchestration.CarPlayController

/**
 * One published snapshot. Null fields are genuinely unknown; the media centre
 * renders an empty cell for them.
 */
data class ZeekrNowPlaying(
    val title: String?,
    val artist: String?,
    val album: String?,
    val durationMillis: Long?,
    val positionMillis: Long?,
    val playing: Boolean,
    val sourceLabel: String = DEFAULT_SOURCE_LABEL,
) {
    /** True when nothing distinguishes this from an idle source. */
    val isEmpty: Boolean
        get() = title.isNullOrBlank() && artist.isNullOrBlank() && album.isNullOrBlank()

    companion object {
        const val DEFAULT_SOURCE_LABEL = "CarPlay"
    }
}

class ZeekrMediaSource(
    private val controllerProvider: () -> CarPlayController?,
    private val onDiagnostic: (String) -> Unit = {},
) {

    /** Publishes the current CarPlay track, or an idle snapshot when nothing plays. */
    fun snapshot(): ZeekrNowPlaying {
        val controller = controllerProvider() ?: return ZeekrNowPlaying(
            title = null,
            artist = null,
            album = null,
            durationMillis = null,
            positionMillis = null,
            playing = false,
        )
        val nowPlaying = runCatching { controller.nowPlayingSnapshot() }
            .onFailure { onDiagnostic("nowPlaying unavailable: ${it.javaClass.simpleName}") }
            .getOrNull()
            ?: return ZeekrNowPlaying(null, null, null, null, null, false)
        return ZeekrNowPlaying(
            title = nowPlaying.title?.takeIf { it.isNotBlank() },
            artist = nowPlaying.artist?.takeIf { it.isNotBlank() },
            album = nowPlaying.album?.takeIf { it.isNotBlank() },
            durationMillis = nowPlaying.durationMillis,
            positionMillis = nowPlaying.elapsedMillis,
            playing = nowPlaying.playing,
        )
    }

    /** Forwards a media-centre transport command to the iPhone. */
    fun press(index: Int): Boolean {
        val controller = controllerProvider() ?: return false
        val sent = runCatching { controller.sendMediaButton(index) }
            .onFailure { onDiagnostic("sendMediaButton($index) threw: ${it.javaClass.simpleName}") }
            .getOrDefault(false)
        onDiagnostic("media key $index forwarded sent=$sent")
        return sent
    }

    fun play(): Boolean = playPause()
    fun pause(): Boolean = playPause()
    fun next(): Boolean = press(CarPlayMediaButton.NEXT)
    fun previous(): Boolean = press(CarPlayMediaButton.PREVIOUS)

    /**
     * Play and pause both map to the CarPlay toggle. The iPhone derives the new
     * state from its own playback state, so an explicit pause while already
     * paused is a no-op there rather than a wrong-direction press.
     */
    fun playPause(): Boolean = press(CarPlayMediaButton.PLAY_PAUSE)

    companion object {
        fun componentName(context: Context): ComponentName =
            ComponentName(context, ZeekrMediaCentreService::class.java)

        /**
         * The live source, registered by the application.
         *
         * shared cannot depend on common (common api-depends on shared), so the
         * controller is handed in from the app layer rather than looked up here.
         */
        @Volatile
        var instance: ZeekrMediaSource? = null
            private set

        /** Called from the app once the controller exists; null detaches it. */
        fun install(source: ZeekrMediaSource?) {
            instance = source
        }

        fun install(controllerProvider: () -> CarPlayController?): ZeekrMediaSource =
            ZeekrMediaSource(controllerProvider).also { install(it) }
    }
}