package com.douyintv.api

import com.douyintv.model.DouyinJsonParser
import com.douyintv.model.SearchResponse
import org.json.JSONObject

/**
 * Domain API for video search, user search, and Douyin real-time hot search board.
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

    suspend fun fetchHotSearchList(limit: Int = 12): List<String> {
        val json = DouyinApiCore.get(
            "/aweme/v1/web/hot/search/list/",
            mapOf("detail_list" to "1")
        ) ?: return emptyList()
        return parseHotSearchWords(json, limit)
    }

    internal fun parseHotSearchWords(json: String, limit: Int = 12): List<String> {
        return runCatching {
            val root = JSONObject(json)
            val data = root.optJSONObject("data") ?: root
            val list = data.optJSONArray("word_list") ?: return@runCatching emptyList()
            val out = mutableListOf<String>()
            for (i in 0 until list.length()) {
                val word = list.optJSONObject(i)?.optString("word")?.trim().orEmpty()
                if (word.isNotBlank() && word !in out) {
                    out.add(word)
                    if (out.size >= limit) break
                }
            }
            out
        }.getOrDefault(emptyList())
    }
}
