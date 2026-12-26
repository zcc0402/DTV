package com.douyintv.player

import com.douyintv.model.AwemeType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackPolicyTest {

    @Test
    fun onMediaEnded_respectsContentTypeAndAutoPlaySetting() {
        assertEquals(EndAction.ADVANCE_NEXT, PlaybackPolicy.onMediaEnded(AwemeType.VIDEO, autoPlayNext = true, hasNextItem = true))
        assertEquals(EndAction.LOOP_CURRENT, PlaybackPolicy.onMediaEnded(AwemeType.VIDEO, autoPlayNext = false, hasNextItem = true))
        assertEquals(EndAction.LOOP_CURRENT, PlaybackPolicy.onMediaEnded(AwemeType.VIDEO, autoPlayNext = true, hasNextItem = false))
        assertEquals(EndAction.LOOP_CURRENT, PlaybackPolicy.onMediaEnded(AwemeType.IMAGE_POST, autoPlayNext = true, hasNextItem = true))
        assertEquals(EndAction.STAY_IDLE, PlaybackPolicy.onMediaEnded(AwemeType.LIVE, autoPlayNext = true, hasNextItem = true))
    }

    @Test
    fun computeResumePosition_onlyResumesLongVideosWithinSafeRange() {
        assertEquals(0L, PlaybackPolicy.computeResumePosition(durationMs = 30_000L, savedPositionMs = 15_000L))
        assertEquals(0L, PlaybackPolicy.computeResumePosition(durationMs = 120_000L, savedPositionMs = 2_000L))
        assertEquals(45_000L, PlaybackPolicy.computeResumePosition(durationMs = 120_000L, savedPositionMs = 45_000L))
        assertEquals(0L, PlaybackPolicy.computeResumePosition(durationMs = 120_000L, savedPositionMs = 117_000L))
    }

    @Test
    fun nextPreloadIndex_limitsLookaheadToOneItem() {
        assertEquals(1, PlaybackPolicy.nextPreloadIndex(0, 5))
        assertEquals(4, PlaybackPolicy.nextPreloadIndex(3, 5))
        assertNull(PlaybackPolicy.nextPreloadIndex(4, 5))
        assertNull(PlaybackPolicy.nextPreloadIndex(0, 0))
    }

    @Test
    fun computeSeekStepMs_acceleratesWithHoldDuration() {
        assertEquals(10_000L, PlaybackPolicy.computeSeekStepMs(0))
        assertEquals(10_000L, PlaybackPolicy.computeSeekStepMs(7))
        assertEquals(30_000L, PlaybackPolicy.computeSeekStepMs(8))
        assertEquals(30_000L, PlaybackPolicy.computeSeekStepMs(15))
        assertEquals(60_000L, PlaybackPolicy.computeSeekStepMs(16))
    }

    @Test
    fun shouldPreloadVideoUrl_allowsVodAndSkipsLive() {
        org.junit.Assert.assertTrue(PlaybackPolicy.shouldPreloadVideoUrl("https://v26.douyinvod.com/abc/video.mp4"))
        org.junit.Assert.assertFalse(PlaybackPolicy.shouldPreloadVideoUrl("https://pull.douyincdn.com/live/stream.m3u8"))
        org.junit.Assert.assertFalse(PlaybackPolicy.shouldPreloadVideoUrl("https://pull.douyincdn.com/live/stream.flv"))
        org.junit.Assert.assertFalse(PlaybackPolicy.shouldPreloadVideoUrl(""))
    }

    @Test
    fun nextFallbackUrlIndex_walksAllUrlsThenStops() {
        assertEquals(1, PlaybackPolicy.nextFallbackUrlIndex(0, 3))
        assertEquals(2, PlaybackPolicy.nextFallbackUrlIndex(1, 3))
        org.junit.Assert.assertNull(PlaybackPolicy.nextFallbackUrlIndex(2, 3))
        org.junit.Assert.assertNull(PlaybackPolicy.nextFallbackUrlIndex(0, 1))
    }

    @Test
    fun shouldZoomFill_respectsAspectModeAndOrientation() {
        org.junit.Assert.assertTrue(PlaybackPolicy.shouldZoomFill(com.douyintv.data.VideoAspectMode.AUTO, true))
        org.junit.Assert.assertFalse(PlaybackPolicy.shouldZoomFill(com.douyintv.data.VideoAspectMode.AUTO, false))
        org.junit.Assert.assertTrue(PlaybackPolicy.shouldZoomFill(com.douyintv.data.VideoAspectMode.ZOOM_FILL, false))
        org.junit.Assert.assertFalse(PlaybackPolicy.shouldZoomFill(com.douyintv.data.VideoAspectMode.FIT_ORIGINAL, true))
    }
}
