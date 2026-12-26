package com.douyintv.api

import com.douyintv.model.DouyinJsonParser
import com.douyintv.model.SearchResponse

/**
 * Domain API for video and user search.
 */
object DouyinSearchApi {

    suspend fun searchVideos(keyword: String, offset: Int = 0, count: Int = 15): SearchResponse {
        val json = DouyinApiCore.get(
            "/aweme/v1/web/general/search/single/",
            mapOf(
                "search_channel" to "aweme_general",
                "keyword" to keyword,
                "offset" to offset.toString(),
                "count" to count.toString(),
                "search_source" to "normal_search",
                "query_correct_type" to "1",
                "is_filter_search" to "0"
            )
        ) ?: return SearchResponse(emptyList(), emptyList(), false, 0)
        return DouyinJsonParser.parseSearchResponse(json)
    }

    suspend fun searchUsers(keyword: String, offset: Int = 0, count: Int = 15): SearchResponse {
        val json = DouyinApiCore.get(
            "/aweme/v1/web/discover/search/",
            mapOf(
                "search_channel" to "aweme_user_web",
                "keyword" to keyword,
                "offset" to offset.toString(),
                "count" to count.toString(),
                "search_source" to "normal_search"
            )
        ) ?: return SearchResponse(emptyList(), emptyList(), false, 0)
        return DouyinJsonParser.parseSearchResponse(json)
    }
}
