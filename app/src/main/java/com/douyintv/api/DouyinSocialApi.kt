package com.douyintv.api

import com.douyintv.model.CommentResponse
import com.douyintv.model.DouyinJsonParser
import org.json.JSONObject

/**
 * Domain API for comments, replies, likes (digg), collections, and follows.
 */
object DouyinSocialApi {

    suspend fun fetchComments(awemeId: String, cursor: Long = 0L, count: Int = 20): CommentResponse {
        val json = DouyinApiCore.get(
            "/aweme/v1/web/comment/list/",
            mapOf(
                "aweme_id" to awemeId,
                "cursor" to cursor.toString(),
                "count" to count.toString(),
                "item_type" to "0",
                "whale_cut_token" to "",
                "cut_version" to "1"
            )
        ) ?: return CommentResponse(emptyList(), false, 0L, 0L)
        return DouyinJsonParser.parseCommentsResponse(json)
    }

    suspend fun fetchCommentReplies(
        awemeId: String,
        commentId: String,
        cursor: Long = 0L,
        count: Int = 20
    ): CommentResponse {
        val json = DouyinApiCore.get(
            "/aweme/v1/web/comment/list/reply/",
            mapOf(
                "item_id" to awemeId,
                "comment_id" to commentId,
                "cursor" to cursor.toString(),
                "count" to count.toString(),
                "item_type" to "0",
                "from_page" to "video",
                "cut_version" to "1"
            )
        ) ?: return CommentResponse(emptyList(), false, 0L, 0L)
        return DouyinJsonParser.parseCommentsResponse(json)
    }

    suspend fun setDigg(awemeId: String, like: Boolean): Boolean {
        val json = DouyinApiCore.post(
            path = "/aweme/v1/web/commit/item/digg/",
            formParams = mapOf(
                "aweme_id" to awemeId,
                "type" to if (like) "1" else "0",
                "item_type" to "0"
            )
        ) ?: return false
        return runCatching { JSONObject(json).optInt("status_code", -1) == 0 }.getOrDefault(false)
    }

    suspend fun setCollect(awemeId: String, collect: Boolean): Boolean {
        val json = DouyinApiCore.post(
            path = "/aweme/v1/web/aweme/collect/",
            formParams = mapOf(
                "aweme_id" to awemeId,
                "action" to if (collect) "1" else "0"
            )
        ) ?: return false
        return runCatching { JSONObject(json).optInt("status_code", -1) == 0 }.getOrDefault(false)
    }

    suspend fun setFollow(userId: String, secUserId: String, follow: Boolean): Boolean {
        val json = DouyinApiCore.post(
            path = "/aweme/v1/web/commit/follow/user/",
            formParams = mapOf(
                "user_id" to userId,
                "sec_user_id" to secUserId,
                "type" to if (follow) "1" else "0",
                "from" to "19"
            )
        ) ?: return false
        return runCatching { JSONObject(json).optInt("status_code", -1) == 0 }.getOrDefault(false)
    }
}
