package com.douyintv.model

enum class AwemeType {
    VIDEO,
    IMAGE_POST,
    LIVE
}

enum class ChannelTab(val title: String, val tagId: String) {
    RECOMMEND("推荐", "recommend"),
    FOLLOWING("关注", "following"),
    HOT("热门", "300201"),
    LIVE("直播", "live"),
    KNOWLEDGE("知识", "300203"),
    GAME("游戏", "300205"),
    ACG("二次元", "300206"),
    FOOD("美食", "300204"),
    SPORTS("体育", "300207"),
    MUSIC("音乐", "300209")
}

data class AuthorInfo(
    val uid: String = "",
    val secUid: String = "",
    val nickname: String = "",
    val uniqueId: String = "",
    val avatarUrl: String = "",
    val signature: String = "",
    val followerCount: Long = 0L,
    val followingCount: Long = 0L,
    val totalFavorited: Long = 0L,
    val awemeCount: Int = 0,
    val isFollowed: Boolean = false
)

data class AwemeStats(
    val diggCount: Long = 0L,
    val commentCount: Long = 0L,
    val collectCount: Long = 0L,
    val shareCount: Long = 0L
)

data class VideoInfo(
    val playUrls: List<String> = emptyList(),
    val coverUrl: String = "",
    val width: Int = 1080,
    val height: Int = 1920,
    val durationMs: Long = 0L,
    val bitRate: Long = 0L
) {
    val isLandscape: Boolean
        get() = width > height && width > 0 && height > 0

    val primaryPlayUrl: String
        get() = playUrls.firstOrNull().orEmpty()
}

data class ImageSlide(
    val url: String,
    val width: Int = 0,
    val height: Int = 0
)

data class MusicInfo(
    val id: String = "",
    val title: String = "",
    val author: String = "",
    val playUrl: String = "",
    val coverUrl: String = ""
)

data class MixInfo(
    val mixId: String = "",
    val mixName: String = "",
    val currentEpisode: Int = 0,
    val totalEpisodes: Int = 0
)

data class LiveStreamQuality(
    val label: String,
    val url: String
)

data class LiveRoomInfo(
    val roomId: String = "",
    val webRid: String = "",
    val title: String = "",
    val coverUrl: String = "",
    val hlsPullUrl: String = "",
    val flvPullUrl: String = "",
    val qualities: List<LiveStreamQuality> = emptyList(),
    val userCount: Long = 0L,
    val status: Int = 2
) {
    val bestPlayUrl: String
        get() = qualities.firstOrNull()?.url?.ifBlank { null }
            ?: hlsPullUrl.ifBlank { flvPullUrl }

    val webRoomUrl: String
        get() = if (webRid.isNotBlank()) "https://live.douyin.com/$webRid" else "https://live.douyin.com/"
}

data class AwemeItem(
    val awemeId: String,
    val type: AwemeType,
    val desc: String = "",
    val author: AuthorInfo = AuthorInfo(),
    val stats: AwemeStats = AwemeStats(),
    val video: VideoInfo = VideoInfo(),
    val images: List<ImageSlide> = emptyList(),
    val music: MusicInfo = MusicInfo(),
    val mixInfo: MixInfo? = null,
    val liveRoom: LiveRoomInfo? = null,
    val createTime: Long = 0L,
    val userDigged: Boolean = false,
    val userCollected: Boolean = false
) {
    val displayCoverUrl: String
        get() = when (type) {
            AwemeType.LIVE -> liveRoom?.coverUrl?.ifBlank { author.avatarUrl }.orEmpty()
            AwemeType.IMAGE_POST -> images.firstOrNull()?.url?.ifBlank { video.coverUrl }.orEmpty()
            AwemeType.VIDEO -> video.coverUrl
        }
}

data class FeedResponse(
    val items: List<AwemeItem>,
    val hasMore: Boolean = true,
    val maxCursor: Long = 0L,
    val offset: Int = 0
)

data class CommentItem(
    val cid: String,
    val text: String,
    val userName: String,
    val avatarUrl: String,
    val diggCount: Long,
    val createTime: Long,
    val replyTotal: Int = 0,
    val ipLabel: String = "",
    val replies: List<CommentItem> = emptyList()
)

data class CommentResponse(
    val comments: List<CommentItem>,
    val hasMore: Boolean,
    val cursor: Long,
    val total: Long
)

data class SearchResponse(
    val videos: List<AwemeItem>,
    val users: List<AuthorInfo>,
    val hasMore: Boolean,
    val cursor: Int
)

object FormatUtils {
    fun formatCount(count: Long): String {
        return when {
            count < 0 -> "0"
            count < 10_000 -> count.toString()
            count < 100_000_000 -> String.format("%.1f万", count / 10_000.0).removeSuffix(".0万").let {
                if (it.endsWith("万")) it else "${it}万"
            }
            else -> String.format("%.1f亿", count / 100_000_000.0)
        }
    }

    fun formatDuration(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val hours = totalSec / 3600
        val minutes = (totalSec % 3600) / 60
        val seconds = totalSec % 60
        return if (hours > 0) {
            String.format("%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format("%02d:%02d", minutes, seconds)
        }
    }
}
