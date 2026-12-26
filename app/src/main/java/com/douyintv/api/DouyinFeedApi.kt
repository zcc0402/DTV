package com.douyintv.api

import com.douyintv.model.ChannelTab
import com.douyintv.model.DouyinJsonParser
import com.douyintv.model.FeedResponse

/**
 * Domain API for short-video, collection (mix), image-text post, and live feeds.
 */
object DouyinFeedApi {

    suspend fun fetchFeed(tab: ChannelTab, cursor: Long = 0L, count: Int = 12): FeedResponse {
        return when (tab) {
            ChannelTab.RECOMMEND -> fetchRecommend(count)
            ChannelTab.FOLLOWING -> fetchFollowing(cursor, count)
            ChannelTab.LIVE -> fetchLiveFeed(count)
            else -> fetchChannel(tab.tagId, count)
        }
    }

    suspend fun fetchRecommend(count: Int = 12): FeedResponse {
        val json = DouyinApiCore.get(
            "/aweme/v1/web/tab/feed/",
            mapOf(
                "count" to count.toString(),
                "refresh_index" to "1",
                "video_type_select" to "1"
            )
        ) ?: return FeedResponse(emptyList(), false)
        return DouyinJsonParser.parseFeedResponse(json)
    }

    suspend fun fetchFollowing(cursor: Long = 0L, count: Int = 12): FeedResponse {
        val json = DouyinApiCore.get(
            "/aweme/v1/web/follow/feed/",
            mapOf(
                "cursor" to cursor.toString(),
                "count" to count.toString(),
                "level" to "1",
                "pull_type" to "1"
            )
        ) ?: return FeedResponse(emptyList(), false)
        return DouyinJsonParser.parseFeedResponse(json)
    }

    suspend fun fetchChannel(tagId: String, count: Int = 12): FeedResponse {
        val json = DouyinApiCore.get(
            "/aweme/v1/web/channel/feed/",
            mapOf(
                "tag_id" to tagId,
                "count" to count.toString(),
                "refresh_index" to "1"
            )
        ) ?: return FeedResponse(emptyList(), false)
        return DouyinJsonParser.parseFeedResponse(json)
    }

    suspend fun fetchMixVideos(mixId: String, cursor: Long = 0L, count: Int = 20): FeedResponse {
        val json = DouyinApiCore.get(
            "/aweme/v1/web/mix/aweme/",
            mapOf(
                "mix_id" to mixId,
                "cursor" to cursor.toString(),
                "count" to count.toString()
            )
        ) ?: return FeedResponse(emptyList(), false)
        return DouyinJsonParser.parseFeedResponse(json)
    }

    suspend fun fetchLiveFeed(count: Int = 12): FeedResponse {
        val json = DouyinApiCore.get(
            "/webcast/web/feed/",
            mapOf(
                "count" to count.toString(),
                "channel_id" to "94",
                "max_time" to "0",
                "req_from" to "pc_web_tab"
            )
        )
        if (!json.isNullOrBlank()) {
            val parsed = DouyinJsonParser.parseLiveFeedResponse(json)
            if (parsed.items.isNotEmpty()) return parsed
        }
        val fallback = DouyinApiCore.getLive(
            "/webcast/web/feed/",
            mapOf("count" to count.toString(), "channel_id" to "94")
        ) ?: return FeedResponse(emptyList(), false)
        return DouyinJsonParser.parseLiveFeedResponse(fallback)
    }
}
