package com.douyintv.api

import com.douyintv.model.AuthorInfo
import com.douyintv.model.ChannelTab
import com.douyintv.model.CommentResponse
import com.douyintv.model.FeedResponse
import com.douyintv.model.SearchResponse

/**
 * Thin facade over modular Douyin domain APIs.
 */
object DouyinApi {

    fun isReady(): Boolean = DouyinApiCore.isEngineReady()

    fun isLoggedIn(): Boolean = DouyinApiCore.isLoggedIn()

    suspend fun fetchFeed(
        tab: ChannelTab,
        cursor: Long = 0L,
        count: Int = 12,
        isRefresh: Boolean = false
    ): FeedResponse = DouyinFeedApi.fetchFeed(tab, cursor, count, isRefresh)

    suspend fun fetchAwemeDetail(awemeId: String): com.douyintv.model.AwemeItem? =
        DouyinFeedApi.fetchAwemeDetail(awemeId)

    suspend fun fetchMixVideos(mixId: String, cursor: Long = 0L): FeedResponse =
        DouyinFeedApi.fetchMixVideos(mixId, cursor)

    suspend fun fetchComments(awemeId: String, cursor: Long = 0L, count: Int = 20): CommentResponse =
        DouyinSocialApi.fetchComments(awemeId, cursor, count)

    suspend fun fetchCommentReplies(awemeId: String, commentId: String): CommentResponse =
        DouyinSocialApi.fetchCommentReplies(awemeId, commentId)

    suspend fun setDigg(awemeId: String, like: Boolean): Boolean =
        DouyinSocialApi.setDigg(awemeId, like)

    suspend fun setCollect(awemeId: String, collect: Boolean): Boolean =
        DouyinSocialApi.setCollect(awemeId, collect)

    suspend fun setFollow(userId: String, secUserId: String, follow: Boolean): Boolean =
        DouyinSocialApi.setFollow(userId, secUserId, follow)

    suspend fun searchVideos(keyword: String, offset: Int = 0): SearchResponse =
        DouyinSearchApi.searchVideos(keyword, offset)

    suspend fun fetchHotSearchList(limit: Int = 12): List<String> =
        DouyinSearchApi.fetchHotSearchList(limit)

    suspend fun searchUsers(keyword: String, offset: Int = 0): SearchResponse =
        DouyinSearchApi.searchUsers(keyword, offset)

    suspend fun fetchSelfProfile(): AuthorInfo? =
        DouyinUserApi.fetchSelfProfile()

    suspend fun fetchAuthorProfile(secUserId: String): AuthorInfo? =
        DouyinUserApi.fetchAuthorProfile(secUserId)

    suspend fun fetchAuthorPosts(secUserId: String, maxCursor: Long = 0L): FeedResponse =
        DouyinUserApi.fetchAuthorPosts(secUserId, maxCursor)

    suspend fun fetchMyLikes(secUserId: String, maxCursor: Long = 0L): FeedResponse =
        DouyinUserApi.fetchMyLikes(secUserId, maxCursor)

    suspend fun fetchMyCollections(cursor: Long = 0L): FeedResponse =
        DouyinUserApi.fetchMyCollections(cursor)
}
