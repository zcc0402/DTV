package com.douyintv.player

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.extractor.DefaultExtractorsFactory

/**
 * Single hot ExoPlayer architecture tuned from first principles for Douyin-like instant zapping
 * on Xiaomi TV (MT9653):
 * - Ultra-fast 150ms time-prioritized start buffer backed by SimpleCache with deterministic keys.
 * - Constant-bitrate seeking enabled for zero-delay MP4 header seek/resume.
 * - Routes LIVE HLS (.m3u8) streams through an uncached OkHttp DataSource so playlists stay fresh.
 */
@OptIn(UnstableApi::class)
class PlayerPool(context: Context) {

    private val appContext = context.applicationContext
    private val dataSourceFactory = VideoPreloadCache.createCacheDataSourceFactory(appContext)
    private val liveDataSourceFactory = MediaHeaderFactory.createLiveDataSourceFactory()

    val activePlayer: ExoPlayer = buildPlayer()

    private var activeListener: Player.Listener? = null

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
     * Plays a VOD video with a deterministic SimpleCache key matching [VideoPreloadCache].
     */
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

    /**
     * Plays a live stream bypassing SimpleCache completely so live HLS playlists (.m3u8)
     * refresh cleanly on every segment interval and never loop a cached chunk.
     */
    fun playLive(url: String) {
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
        // Single hot decoder has no standby codec to tear down.
    }

    fun pauseAll() {
        activePlayer.playWhenReady = false
    }

    fun release() {
        activeListener?.let { activePlayer.removeListener(it) }
        activeListener = null
        runCatching { activePlayer.release() }
    }
}
