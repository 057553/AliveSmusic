package btm.m.auraplayer.auramix

import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer

/**
 * v86 zero-gap hand-off bridge between [AuraMixManager] and the playback service.
 *
 * While the main player mixes the last seconds of track A with the head of track B, the service
 * builds a muted helper ExoPlayer that already plays track B from the exact resume point. When
 * the crossfade completes, the service swaps the stable player proxy to the helper and re-binds
 * the mix manager — so the listener never hears the main player's flush/seek/rebuffer gap.
 */
@androidx.media3.common.util.UnstableApi
interface HandoffHost {
    /**
     * Creates a prepared helper ExoPlayer playing [items] at [index] from [positionMs], muted
     * (`volume = 0`) and already playing, using the dedicated [gain] controller (never shared
     * with the main player so mix commands for the current track cannot leak into the helper).
     */
    fun createHandoffPlayer(
        items: List<MediaItem>,
        index: Int,
        positionMs: Long,
        gain: AuraMixGainController,
    ): ExoPlayer?

    /**
     * Atomically promotes [newPlayer] to the active player (proxy swap, manager re-bind,
     * MediaSession/UI refresh, old player release). Returns false if the hand-off had to be
     * rejected (caller falls back to the legacy seek path and releases the helper).
     */
    fun completeHandoff(newPlayer: ExoPlayer, oldPlayer: ExoPlayer, gain: AuraMixGainController): Boolean
}