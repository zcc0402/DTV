package com.douyintv.api

import com.douyintv.model.AuthorInfo
import com.douyintv.model.DouyinJsonParser
import com.douyintv.model.FeedResponse

/**
 * Domain API for self profile, author profiles, author works, likes, and collections.
 */
object DouyinUserApi {

    suspend fun fetchSelfProfile(): AuthorInfo? {
        val json = DouyinApiCore.get("/aweme/v1/web/user/profile/self/") ?: return null
        return DouyinJsonParser.parseUserProfile(json)
    }

    suspend fun fetchAuthorProfile(secUserId: String): AuthorInfo? {
        val json = DouyinApiCore.get(
            "/aweme/v1/web/user/profile/other/",
            mapOf("sec_user_id" to secUserId)
        ) ?: return null
        return DouyinJsonParser.parseUserProfile(json)
    }

    suspend fun fetchAuthorPosts(
        secUserId: String,
        maxCursor: Long = 0L,
        count: Int = 18
    ): FeedResponse {
        val json = DouyinApiCore.get(
            "/aweme/v1/web/aweme/post/",
            mapOf(
                "sec_user_id" to secUserId,
                "max_cursor" to maxCursor.toString(),
                "count" to count.toString()
            )
        ) ?: return FeedResponse(emptyList(), false)
        return DouyinJsonParser.parseFeedResponse(json)
    }

    suspend fun fetchMyLikes(
        secUserId: String,
        maxCursor: Long = 0L,
        count: Int = 18
    ): FeedResponse {
        val json = DouyinApiCore.get(
            "/aweme/v1/web/aweme/favorite/",
            mapOf(
                "sec_user_id" to secUserId,
                "max_cursor" to maxCursor.toString(),
                "count" to count.toString()
            )
        ) ?: return FeedResponse(emptyList(), false)
        return DouyinJsonParser.parseFeedResponse(json)
    }

    suspend fun fetchMyCollections(cursor: Long = 0L, count: Int = 18): FeedResponse {
        val json = DouyinApiCore.post(
            path = "/aweme/v1/web/aweme/listcollection/",
            formParams = mapOf(
                "cursor" to cursor.toString(),
                "count" to count.toString()
            )
        ) ?: return FeedResponse(emptyList(), false)
        return DouyinJsonParser.parseFeedResponse(json)
    }
}
