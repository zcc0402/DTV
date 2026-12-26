package com.douyintv.player

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory

/**
 * Dual-ExoPlayer pool for zero-lag vertical zapping on Android TV (MT9653):
 * While [activePlayer] plays item N, [standbyPlayer] pre-decodes and buffers item N+1
 * silently in the background. When the user zaps to N+1, [trySwapToPrewarmed] swaps the
 * two players in O(1) without rebuilding the hardware MediaCodec pipeline.
 */
@OptIn(UnstableApi::class)
class PlayerPool(context: Context) {

    private val appContext = context.applicationContext
    private val dataSourceFactory = VideoPreloadCache.createCacheDataSourceFactory(appContext)

    var activePlayer: ExoPlayer = buildPlayer()
        private set

    private var standbyPlayer: ExoPlayer = buildPlayer().apply {
        volume = 0f
        playWhenReady = false
    }

    private var prewarmedAwemeId: String? = null
    private var prewarmedUrl: String? = null
    private var activeListener: Player.Listener? = null

    private fun buildPlayer(): ExoPlayer {
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                6_000,
                20_000,
                400,
                850
            )
            .build()
        return ExoPlayer.Builder(appContext)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .setLoadControl(loadControl)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .setUsage(C.USAGE_MEDIA)
                    .build(),
                true
            )
            .build()
    }

    fun attachListener(listener: Player.Listener) {
        activeListener?.let { activePlayer.removeListener(it) }
        activeListener = listener
        activePlayer.addListener(listener)
    }

    /**
     * Silently prepares the next short video on [standbyPlayer] so its MediaCodec decoder
     * and initial GOP are already hot before the user presses Down.
     */
    fun prewarmNext(awemeId: String, url: String) {
        if (awemeId.isBlank() || !PlaybackPolicy.shouldPreloadVideoUrl(url)) return
        if (prewarmedAwemeId == awemeId && prewarmedUrl == url) return
        prewarmedAwemeId = awemeId
        prewarmedUrl = url
        runCatching {
            standbyPlayer.stop()
            standbyPlayer.clearMediaItems()
            standbyPlayer.volume = 0f
            standbyPlayer.playWhenReady = false
            standbyPlayer.setMediaItem(MediaItem.fromUri(url))
            standbyPlayer.prepare()
        }
    }

    /**
     * If [standbyPlayer] already prepared [awemeId], swaps [activePlayer] and [standbyPlayer]
     * and returns true so MainActivity only needs to rebind PlayerView and start playback.
     */
    fun trySwapToPrewarmed(awemeId: String, speed: Float, seekToMs: Long = 0L): Boolean {
        if (awemeId.isBlank() || prewarmedAwemeId != awemeId) return false
        val state = standbyPlayer.playbackState
        if (state != Player.STATE_READY && state != Player.STATE_BUFFERING) return false

        val listener = activeListener
        val oldActive = activePlayer
        val nextActive = standbyPlayer

        if (listener != null) {
            oldActive.removeListener(listener)
        }
        oldActive.playWhenReady = false
        oldActive.volume = 0f
        oldActive.stop()
        oldActive.clearMediaItems()

        activePlayer = nextActive
        standbyPlayer = oldActive
        prewarmedAwemeId = null
        prewarmedUrl = null

        if (listener != null) {
            activePlayer.addListener(listener)
        }
        activePlayer.playbackParameters = PlaybackParameters(speed)
        if (seekToMs > 0L) {
            activePlayer.seekTo(seekToMs)
        }
        return true
    }

    fun clearPrewarm() {
        prewarmedAwemeId = null
        prewarmedUrl = null
        runCatching {
            standbyPlayer.stop()
            standbyPlayer.clearMediaItems()
        }
    }

    fun pauseAll() {
        activePlayer.playWhenReady = false
        standbyPlayer.playWhenReady = false
    }

    fun release() {
        activeListener?.let { activePlayer.removeListener(it) }
        activeListener = null
        runCatching { standbyPlayer.release() }
        runCatching { activePlayer.release() }
    }
}
