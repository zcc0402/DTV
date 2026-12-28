package com.douyintv.api

import com.douyintv.model.AwemeItem
import com.douyintv.model.AwemeType
import com.douyintv.model.ChannelTab
import com.douyintv.model.DouyinJsonParser
import com.douyintv.model.FeedResponse
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Domain API for short-video, collection (mix), image-text post, and live feeds.
 * Monotonically increments refresh_index across both refreshes and pagination so clicking
 * Recommend/Refresh always fetches a genuinely fresh batch from Douyin instead of repeating page 1.
 */
object DouyinFeedApi {

    private val discoveredLivePool = CopyOnWriteArrayList<AwemeItem>()
    private val refreshIndexCounter = AtomicInteger(0)

    fun resetPagination() {
        refreshIndexCounter.set(0)
    }

    fun recordDiscoveredLiveRooms(items: List<AwemeItem>) {
        val existingIds = discoveredLivePool.map { it.awemeId }.toHashSet()
        for (item in items) {
            if (item.type == AwemeType.LIVE && item.awemeId !in existingIds) {
                discoveredLivePool.add(item)
                existingIds.add(item.awemeId)
            }
        }
        while (discoveredLivePool.size > 40) {
            discoveredLivePool.removeAt(0)
        }
    }

    suspend fun fetchFeed(
        tab: ChannelTab,
        cursor: Long = 0L,
        count: Int = 12,
        isRefresh: Boolean = false
    ): FeedResponse {
        val pageIdx = refreshIndexCounter.incrementAndGet()
        val pullType = when {
            isRefresh -> 2
            cursor > 0L -> 1
            else -> 0
        }
        val resp = when (tab) {
            ChannelTab.RECOMMEND -> fetchRecommend(count, pageIdx, pullType)
            ChannelTab.FOLLOWING -> fetchFollowing(cursor, count, pullType)
            ChannelTab.LIVE -> fetchLiveFeed(count)
            else -> fetchChannel(tab.tagId, count, pageIdx, pullType)
        }
        if (tab != ChannelTab.LIVE) {
            recordDiscoveredLiveRooms(resp.items)
        }
        return resp
    }

    suspend fun fetchRecommend(
        count: Int = 12,
        refreshIndex: Int = 1,
        pullType: Int = 0
    ): FeedResponse {
        val json = DouyinApiCore.get(
            "/aweme/v1/web/tab/feed/",
            mapOf(
                "count" to count.toString(),
                "refresh_index" to refreshIndex.toString(),
                "pull_type" to pullType.toString(),
                "video_type_select" to "1"
            )
        ) ?: return FeedResponse(emptyList(), false)
        return DouyinJsonParser.parseFeedResponse(json)
    }

    suspend fun fetchFollowing(
        cursor: Long = 0L,
        count: Int = 12,
        pullType: Int = 1
    ): FeedResponse {
        val json = DouyinApiCore.get(
            "/aweme/v1/web/follow/feed/",
            mapOf(
                "cursor" to cursor.toString(),
                "count" to count.toString(),
                "level" to "1",
                "pull_type" to if (pullType == 0) "1" else pullType.toString()
            )
        ) ?: return FeedResponse(emptyList(), false)
        return DouyinJsonParser.parseFeedResponse(json)
    }

    suspend fun fetchChannel(
        tagId: String,
        count: Int = 12,
        refreshIndex: Int = 1,
        pullType: Int = 0
    ): FeedResponse {
        val json = DouyinApiCore.get(
            "/aweme/v1/web/channel/feed/",
            mapOf(
                "tag_id" to tagId,
                "count" to count.toString(),
                "refresh_index" to refreshIndex.toString(),
                "pull_type" to pullType.toString()
            )
        ) ?: return FeedResponse(emptyList(), false)
        return DouyinJsonParser.parseFeedResponse(json)
    }

    suspend fun fetchAwemeDetail(awemeId: String): AwemeItem? {
        if (awemeId.isBlank() || awemeId.startsWith("live_")) return null
        val json = DouyinApiCore.get(
            "/aweme/v1/web/aweme/detail/",
            mapOf("aweme_id" to awemeId)
        ) ?: return null
        return runCatching {
            val root = org.json.JSONObject(json)
            val detail = root.optJSONObject("aweme_detail") ?: return@runCatching null
            DouyinJsonParser.parseFeedResponse(
                org.json.JSONObject().put("aweme_list", org.json.JSONArray().put(detail)).toString()
            ).items.firstOrNull()
        }.getOrNull()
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

    suspend fun fetchLiveFeed(count: Int = 15): FeedResponse {
        val partitionJson = DouyinApiCore.directGetLive(
            "/webcast/web/partition/detail/room/",
            mapOf(
                "app_name" to "douyin_web",
                "live_id" to "1",
                "count" to count.toString(),
                "offset" to "0",
                "partition" to "720",
                "partition_type" to "2"
            )
        )
        if (!partitionJson.isNullOrBlank()) {
            val parsed = DouyinJsonParser.parseLiveFeedResponse(partitionJson)
            if (parsed.items.isNotEmpty()) {
                recordDiscoveredLiveRooms(parsed.items)
                return parsed
            }
        }

        val feedJson = DouyinApiCore.directGetLive(
            "/webcast/web/feed/",
            mapOf(
                "app_name" to "douyin_web",
                "live_id" to "1",
                "count" to count.toString(),
                "channel_id" to "94",
                "max_time" to "0",
                "req_from" to "pc_web_tab"
            )
        )
        if (!feedJson.isNullOrBlank()) {
            val parsed = DouyinJsonParser.parseLiveFeedResponse(feedJson)
            if (parsed.items.isNotEmpty()) {
                recordDiscoveredLiveRooms(parsed.items)
                return parsed
            }
        }

        if (discoveredLivePool.isNotEmpty()) {
            return FeedResponse(items = discoveredLivePool.toList(), hasMore = false)
        }
        return FeedResponse(emptyList(), false)
    }
}
