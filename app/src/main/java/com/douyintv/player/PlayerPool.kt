package com.douyintv.player

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.extractor.DefaultExtractorsFactory

/**
 * Dual-player hot-standby pool tuned for Douyin-grade instant zapping on Xiaomi TV (MT9653):
 * - `activePlayer` plays the current video with 150ms ultra-fast start buffer.
 * - `standbyPlayer` silently pre-parses and pre-buffers the next video (N+1) from SimpleCache
 *   ONLY after N has rendered its first frame (zero startup contention), so pressing DOWN
 *   swaps straight to an already-prepared STATE_READY decoder in < 50ms.
 * - Live HLS streams clear standbyPlayer and bypass SimpleCache completely.
 */
@OptIn(UnstableApi::class)
class PlayerPool(context: Context) {

    private val appContext = context.applicationContext
    private val dataSourceFactory = VideoPreloadCache.createCacheDataSourceFactory(appContext)
    private val liveDataSourceFactory = MediaHeaderFactory.createLiveDataSourceFactory()

    var activePlayer: ExoPlayer = buildPlayer()
        private set

    private var standbyPlayer: ExoPlayer = buildPlayer()
    private var activeListener: Player.Listener? = null
    private var prewarmedAwemeId: String? = null
    private var prewarmedUrl: String? = null

    private fun buildPlayer(): ExoPlayer {
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                2_000,   // minBufferMs
                12_000,  // maxBufferMs
                150,     // bufferForPlaybackMs (Douyin-style instant first frame)
                400      // bufferForPlaybackAfterRebufferMs
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        val extractorsFactory = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
        return ExoPlayer.Builder(appContext)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory))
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
     * Silently prepares N+1 on the standby ExoPlayer (paused, muted) backed by SimpleCache
     * so pressing DOWN swaps directly to a pre-decoded MediaCodec frame.
     */
    fun prewarmNext(awemeId: String, url: String, cacheKey: String) {
        if (awemeId.isBlank() || !PlaybackPolicy.shouldPreloadVideoUrl(url)) return
        if (prewarmedAwemeId == awemeId && prewarmedUrl == url) return
        prewarmedAwemeId = awemeId
        prewarmedUrl = url
        val mediaItem = MediaItem.Builder()
            .setUri(Uri.parse(url))
            .setCustomCacheKey(cacheKey)
            .build()
        standbyPlayer.playWhenReady = false
        standbyPlayer.volume = 0f
        standbyPlayer.setMediaItem(mediaItem, 0L)
        standbyPlayer.prepare()
    }

    /**
     * Attempts instant swap to the pre-warmed standby player when its awemeId matches.
     * Returns true if swapped (caller must re-bind PlayerView.player = activePlayer).
     */
    fun trySwapToPrewarmed(awemeId: String, speed: Float, seekToMs: Long = 0L): Boolean {
        if (prewarmedAwemeId != awemeId) return false
        val state = standbyPlayer.playbackState
        if (state == Player.STATE_IDLE || state == Player.STATE_ENDED) return false

        val oldActive = activePlayer
        val listener = activeListener
        if (listener != null) {
            oldActive.removeListener(listener)
        }
        oldActive.playWhenReady = false
        oldActive.stop()
        oldActive.clearMediaItems()

        activePlayer = standbyPlayer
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

    fun playVod(url: String, cacheKey: String, resumePosMs: Long = 0L) {
        VideoPreloadCache.releaseForPlayback(cacheKey)
        val mediaItem = MediaItem.Builder()
            .setUri(Uri.parse(url))
            .setCustomCacheKey(cacheKey)
            .build()
        activePlayer.setMediaItem(mediaItem, resumePosMs.coerceAtLeast(0L))
        activePlayer.prepare()
        activePlayer.playWhenReady = true
    }

    fun playLive(url: String) {
        clearPrewarm()
        val uri = Uri.parse(url)
        val isHls = url.contains(".m3u8", ignoreCase = true)
        val itemBuilder = MediaItem.Builder().setUri(uri)
        if (isHls) {
            itemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
        }
        val mediaItem = itemBuilder.build()
        val mediaSource: MediaSource = if (isHls) {
            HlsMediaSource.Factory(liveDataSourceFactory)
                .setAllowChunklessPreparation(false)
                .createMediaSource(mediaItem)
        } else {
            DefaultMediaSourceFactory(liveDataSourceFactory).createMediaSource(mediaItem)
        }
        activePlayer.setMediaSource(mediaSource)
        activePlayer.prepare()
        activePlayer.playWhenReady = true
    }

    fun clearPrewarm() {
        prewarmedAwemeId = null
        prewarmedUrl = null
        standbyPlayer.playWhenReady = false
        standbyPlayer.stop()
        standbyPlayer.clearMediaItems()
    }

    fun pauseAll() {
        activePlayer.playWhenReady = false
        standbyPlayer.playWhenReady = false
    }

    fun release() {
        activeListener?.let { activePlayer.removeListener(it) }
        activeListener = null
        runCatching { activePlayer.release() }
        runCatching { standbyPlayer.release() }
    }
}
