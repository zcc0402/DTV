package com.douyintv.player

import com.douyintv.data.VideoAspectMode
import com.douyintv.model.AwemeType

enum class EndAction {
    LOOP_CURRENT,
    ADVANCE_NEXT,
    STAY_IDLE
}

/**
 * Pure unit-testable playback and memory policy tuned for Xiaomi TV (MT9653).
 */
object PlaybackPolicy {

    const val LONG_VIDEO_THRESHOLD_MS = 60_000L
    const val RESUME_END_MARGIN_MS = 5_000L
    const val SCRUB_STEP_MS = 10_000L
    const val SCRUB_STEP_MEDIUM_MS = 30_000L
    const val SCRUB_STEP_FAST_MS = 60_000L
    const val SEEK_DEBOUNCE_MS = 350L
    const val IMAGE_AUTO_SLIDE_MS = 3_500L

    fun onMediaEnded(itemType: AwemeType, autoPlayNext: Boolean, hasNextItem: Boolean): EndAction {
        return when (itemType) {
            AwemeType.LIVE -> EndAction.STAY_IDLE
            AwemeType.IMAGE_POST -> EndAction.LOOP_CURRENT // BGM loops while user browses slides
            AwemeType.VIDEO -> {
                if (autoPlayNext && hasNextItem) EndAction.ADVANCE_NEXT else EndAction.LOOP_CURRENT
            }
        }
    }

    /**
     * Only resume playback position for long videos (> 60s) when not near the very beginning or end.
     */
    fun computeResumePosition(durationMs: Long, savedPositionMs: Long): Long {
        if (durationMs < LONG_VIDEO_THRESHOLD_MS) return 0L
        if (savedPositionMs < 3_000L) return 0L
        if (savedPositionMs >= durationMs - RESUME_END_MARGIN_MS) return 0L
        return savedPositionMs
    }

    /**
     * Restricts lookahead preload to at most 1 next item to conserve RAM alongside the WebView engine.
     */
    fun nextPreloadIndex(currentIndex: Int, totalCount: Int): Int? {
        val next = currentIndex + 1
        return if (next in 0 until totalCount) next else null
    }

    /**
     * Stepped seek acceleration for long-press Left/Right on Xiaomi TV remote:
     * short hold -> 10s, medium hold -> 30s, sustained hold -> 60s.
     */
    fun computeSeekStepMs(repeatCount: Int): Long {
        return when {
            repeatCount >= 16 -> SCRUB_STEP_FAST_MS
            repeatCount >= 8 -> SCRUB_STEP_MEDIUM_MS
            else -> SCRUB_STEP_MS
        }
    }

    /**
     * Only preload progressive VOD streams; skip live HLS/FLV streams.
     */
    fun shouldPreloadVideoUrl(url: String): Boolean {
        val trimmed = url.trim().lowercase()
        if (trimmed.isEmpty()) return false
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) return false
        if (trimmed.contains(".m3u8") || trimmed.contains(".flv")) return false
        return true
    }

    /**
     * Returns next fallback CDN URL index when current video URL errors out, or null if exhausted.
     */
    fun nextFallbackUrlIndex(currentUrlIndex: Int, totalUrls: Int): Int? {
        val next = currentUrlIndex + 1
        return if (next in 0 until totalUrls) next else null
    }

    /**
     * Resolves whether ExoPlayer should use RESIZE_MODE_ZOOM (true) or RESIZE_MODE_FIT (false).
     */
    fun shouldZoomFill(mode: VideoAspectMode, isLandscape: Boolean): Boolean {
        return when (mode) {
            VideoAspectMode.AUTO -> isLandscape
            VideoAspectMode.ZOOM_FILL -> true
            VideoAspectMode.FIT_ORIGINAL -> false
        }
    }
}
