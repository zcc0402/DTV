package com.douyintv.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure JVM JSON parser for Douyin Web API responses.
 * Supports videos, collections (mix_info), image-text posts, multi-quality live rooms,
 * comments, user profiles, and search.
 */
object DouyinJsonParser {

    fun parseFeedResponse(json: String): FeedResponse {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return FeedResponse(emptyList(), false)
        val list = root.optJSONArray("aweme_list")
            ?: root.optJSONObject("data")?.optJSONArray("aweme_list")
            ?: root.optJSONArray("data")
            ?: JSONArray()

        val items = mutableListOf<AwemeItem>()
        for (i in 0 until list.length()) {
            val obj = list.optJSONObject(i) ?: continue
            val awemeObj = obj.optJSONObject("aweme_info") ?: obj
            parseAweme(awemeObj)?.let { items.add(it) }
        }

        val hasMore = root.optInt("has_more", 1) == 1
        val maxCursor = root.optLong("max_cursor", root.optLong("cursor", 0L))
        return FeedResponse(items = items, hasMore = hasMore, maxCursor = maxCursor)
    }

    fun parseLiveFeedResponse(json: String): FeedResponse {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return FeedResponse(emptyList(), false)
        val dataArray = root.optJSONArray("data")
            ?: root.optJSONObject("data")?.optJSONArray("data")
            ?: root.optJSONObject("data")?.optJSONArray("list")
            ?: JSONArray()

        val items = mutableListOf<AwemeItem>()
        for (i in 0 until dataArray.length()) {
            val entry = dataArray.optJSONObject(i) ?: continue
            val roomObj = entry.optJSONObject("data") ?: entry.optJSONObject("room") ?: entry
            parseLiveRoomAsAweme(roomObj, entry.optString("web_rid"))?.let { items.add(it) }
        }
        val extra = root.optJSONObject("extra")
        val hasMore = extra?.optBoolean("has_more", items.isNotEmpty()) ?: items.isNotEmpty()
        return FeedResponse(items = items, hasMore = hasMore)
    }

    fun parseAweme(obj: JSONObject): AwemeItem? {
        val cellRoom = obj.optJSONObject("cell_room")
        if (cellRoom != null) {
            val rawData = cellRoom.optString("rawdata")
            if (rawData.isNotBlank()) {
                val roomJson = runCatching { JSONObject(rawData) }.getOrNull()
                if (roomJson != null) {
                    return parseLiveRoomAsAweme(roomJson, cellRoom.optString("web_rid"))
                }
            }
        }

        val awemeId = obj.optString("aweme_id").ifBlank { obj.optString("id") }
        if (awemeId.isBlank()) return null

        val awemeTypeCode = obj.optInt("aweme_type", 0)
        val desc = obj.optString("desc").trim()
        val author = parseAuthor(obj.optJSONObject("author"))
        val stats = parseStats(obj.optJSONObject("statistics"))
        val music = parseMusic(obj.optJSONObject("music"))
        val mixInfo = parseMixInfo(obj.optJSONObject("mix_info"))
        val images = parseImages(obj.optJSONArray("images"))
        val video = parseVideo(obj.optJSONObject("video"))

        val type = when {
            awemeTypeCode == 101 -> AwemeType.LIVE
            awemeTypeCode == 68 || images.isNotEmpty() -> AwemeType.IMAGE_POST
            else -> AwemeType.VIDEO
        }

        if (type == AwemeType.VIDEO && video.playUrls.isEmpty()) return null
        if (type == AwemeType.IMAGE_POST && images.isEmpty()) return null

        return AwemeItem(
            awemeId = awemeId,
            type = type,
            desc = desc,
            author = author,
            stats = stats,
            video = video,
            images = images,
            music = music,
            mixInfo = mixInfo,
            createTime = obj.optLong("create_time", 0L),
            userDigged = obj.optInt("user_digged", 0) == 1,
            userCollected = obj.optInt("collect_stat", 0) == 1
        )
    }

    fun parseLiveRoomAsAweme(roomObj: JSONObject, fallbackWebRid: String = ""): AwemeItem? {
        val roomId = roomObj.optString("id_str").ifBlank { roomObj.optLong("id", 0L).toString() }
        if (roomId.isBlank() || roomId == "0") return null

        val ownerObj = roomObj.optJSONObject("owner")
        val webRid = fallbackWebRid.ifBlank {
            ownerObj?.optString("web_rid").orEmpty()
        }.ifBlank {
            roomObj.optString("web_rid")
        }.ifBlank {
            roomObj.optJSONObject("room_info")?.optString("web_rid").orEmpty()
        }.ifBlank {
            ownerObj?.optString("display_id").orEmpty()
        }

        val streamUrl = roomObj.optJSONObject("stream_url")
        val qualities = collectLiveQualities(streamUrl)
        val hlsUrl = pickBestStreamUrl(
            streamUrl?.optJSONObject("hls_pull_url_map"),
            streamUrl?.optString("hls_pull_url").orEmpty()
        )
        val flvUrl = pickBestStreamUrl(
            streamUrl?.optJSONObject("flv_pull_url"),
            streamUrl?.optString("rtmp_pull_url").orEmpty()
        )

        val coverUrl = firstUrl(roomObj.optJSONObject("cover"))
            .ifBlank { firstUrl(ownerObj?.optJSONObject("avatar_thumb")) }
        val title = roomObj.optString("title").ifBlank { "抖音直播" }
        val userCount = roomObj.optLong("user_count", 0L)
            .takeIf { it > 0L }
            ?: roomObj.optJSONObject("room_view_stats")?.optLong("display_value", 0L)
            ?: 0L

        val author = AuthorInfo(
            uid = ownerObj?.optString("id_str").orEmpty(),
            secUid = ownerObj?.optString("sec_uid").orEmpty(),
            nickname = ownerObj?.optString("nickname").orEmpty().ifBlank { "主播" },
            avatarUrl = firstUrl(ownerObj?.optJSONObject("avatar_thumb"))
                .ifBlank { firstUrl(ownerObj?.optJSONObject("avatar_medium")) },
            isFollowed = ownerObj?.optJSONObject("follow_info")?.optInt("follow_status", 0) == 1
        )

        val liveInfo = LiveRoomInfo(
            roomId = roomId,
            webRid = webRid,
            title = title,
            coverUrl = coverUrl,
            hlsPullUrl = hlsUrl,
            flvPullUrl = flvUrl,
            qualities = qualities,
            userCount = userCount,
            status = roomObj.optInt("status", 2)
        )

        return AwemeItem(
            awemeId = "live_$roomId",
            type = AwemeType.LIVE,
            desc = title,
            author = author,
            liveRoom = liveInfo
        )
    }

    fun parseCommentsResponse(json: String): CommentResponse {
        val root = runCatching { JSONObject(json) }.getOrNull()
            ?: return CommentResponse(emptyList(), false, 0L, 0L)
        val arr = root.optJSONArray("comments") ?: root.optJSONArray("reply_comments") ?: root.optJSONObject("data")?.optJSONArray("comments") ?: JSONArray()
        val list = mutableListOf<CommentItem>()
        for (i in 0 until arr.length()) {
            val c = arr.optJSONObject(i) ?: continue
            parseSingleComment(c)?.let { list.add(it) }
        }
        return CommentResponse(
            comments = list,
            hasMore = root.optInt("has_more", 0) == 1,
            cursor = root.optLong("cursor", list.size.toLong()),
            total = root.optLong("total", list.size.toLong())
        )
    }

    fun parseSearchResponse(json: String): SearchResponse {
        val root = runCatching { JSONObject(json) }.getOrNull()
            ?: return SearchResponse(emptyList(), emptyList(), false, 0)
        val dataArr = root.optJSONArray("data") ?: JSONArray()
        val videos = mutableListOf<AwemeItem>()
        val users = mutableListOf<AuthorInfo>()

        for (i in 0 until dataArr.length()) {
            val entry = dataArr.optJSONObject(i) ?: continue
            val awemeInfo = entry.optJSONObject("aweme_info")
            if (awemeInfo != null) {
                parseAweme(awemeInfo)?.let { videos.add(it) }
            }
            val userList = entry.optJSONArray("user_list")
            if (userList != null) {
                for (j in 0 until userList.length()) {
                    val uObj = userList.optJSONObject(j)?.optJSONObject("user_info")
                        ?: userList.optJSONObject(j)
                        ?: continue
                    val author = parseAuthor(uObj)
                    if (author.secUid.isNotBlank() || author.uid.isNotBlank()) {
                        users.add(author)
                    }
                }
            }
        }

        val topUsers = root.optJSONArray("user_list")
        if (topUsers != null) {
            for (i in 0 until topUsers.length()) {
                val uObj = topUsers.optJSONObject(i)?.optJSONObject("user_info")
                    ?: topUsers.optJSONObject(i)
                    ?: continue
                val author = parseAuthor(uObj)
                if (author.secUid.isNotBlank() || author.uid.isNotBlank()) {
                    users.add(author)
                }
            }
        }

        return SearchResponse(
            videos = videos,
            users = users,
            hasMore = root.optInt("has_more", 0) == 1,
            cursor = root.optInt("cursor", videos.size)
        )
    }

    fun parseUserProfile(json: String): AuthorInfo? {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return null
        val userObj = root.optJSONObject("user")
            ?: root.optJSONObject("data")?.optJSONObject("user")
            ?: return null
        val author = parseAuthor(userObj)
        return author.takeIf { it.nickname.isNotBlank() || it.uid.isNotBlank() }
    }

    private fun parseMixInfo(mix: JSONObject?): MixInfo? {
        if (mix == null) return null
        val id = mix.optString("mix_id")
        val name = mix.optString("mix_name")
        if (id.isBlank() || name.isBlank()) return null
        val statis = mix.optJSONObject("statis")
        return MixInfo(
            mixId = id,
            mixName = name,
            currentEpisode = statis?.optInt("current_episode", 0) ?: 0,
            totalEpisodes = statis?.optInt("updated_to_episode", 0) ?: 0
        )
    }

    private fun collectLiveQualities(streamUrl: JSONObject?): List<LiveStreamQuality> {
        if (streamUrl == null) return emptyList()
        // Media3 ExoPlayer plays HLS (.m3u8) natively; avoid mixing unplayable FLV URLs into qualities.
        val orderedKeys = listOf(
            "ORIGION" to "原画",
            "ORIGIN" to "原画",
            "FULL_HD1" to "蓝光",
            "HD1" to "超清",
            "SD1" to "高清",
            "SD2" to "标清"
        )
        val result = mutableListOf<LiveStreamQuality>()
        val seenUrls = linkedSetOf<String>()
        val hlsMap = streamUrl.optJSONObject("hls_pull_url_map")
        for ((key, label) in orderedKeys) {
            val url = hlsMap?.optString(key).orEmpty()
            if (url.startsWith("http") && seenUrls.add(url)) {
                result.add(LiveStreamQuality(label = label, url = url))
            }
        }
        if (hlsMap != null) {
            val keys = hlsMap.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val url = hlsMap.optString(k)
                if (url.startsWith("http") && seenUrls.add(url)) {
                    result.add(LiveStreamQuality(label = k, url = url))
                }
            }
        }
        val singleHls = streamUrl.optString("hls_pull_url")
        if (singleHls.startsWith("http") && seenUrls.add(singleHls)) {
            result.add(LiveStreamQuality(label = "默认", url = singleHls))
        }
        return result
    }

    private fun parseSingleComment(c: JSONObject): CommentItem? {
        val cid = c.optString("cid")
        val text = c.optString("text").trim()
        if (cid.isBlank() && text.isBlank()) return null
        val user = c.optJSONObject("user")
        val replyList = mutableListOf<CommentItem>()
        val replyArr = c.optJSONArray("reply_comment")
        if (replyArr != null) {
            for (i in 0 until replyArr.length()) {
                replyArr.optJSONObject(i)?.let { r ->
                    parseSingleComment(r)?.let { replyList.add(it) }
                }
            }
        }
        return CommentItem(
            cid = cid,
            text = text,
            userName = user?.optString("nickname").orEmpty().ifBlank { "抖音用户" },
            avatarUrl = firstUrl(user?.optJSONObject("avatar_thumb")),
            diggCount = c.optLong("digg_count", 0L),
            createTime = c.optLong("create_time", 0L),
            replyTotal = c.optInt("reply_comment_total", replyList.size),
            ipLabel = c.optString("ip_label"),
            replies = replyList
        )
    }

    private fun parseAuthor(user: JSONObject?): AuthorInfo {
        if (user == null) return AuthorInfo()
        return AuthorInfo(
            uid = user.optString("uid"),
            secUid = user.optString("sec_uid"),
            nickname = user.optString("nickname").ifBlank { "抖音用户" },
            uniqueId = user.optString("unique_id").ifBlank { user.optString("short_id") },
            avatarUrl = firstUrl(user.optJSONObject("avatar_larger"))
                .ifBlank { firstUrl(user.optJSONObject("avatar_medium")) }
                .ifBlank { firstUrl(user.optJSONObject("avatar_thumb")) },
            signature = user.optString("signature"),
            followerCount = user.optLong("follower_count", user.optLong("mplatform_followers_count", 0L)),
            followingCount = user.optLong("following_count", 0L),
            totalFavorited = user.optLong("total_favorited", 0L),
            awemeCount = user.optInt("aweme_count", 0),
            isFollowed = user.optInt("follow_status", 0) > 0
        )
    }

    private fun parseStats(stats: JSONObject?): AwemeStats {
        if (stats == null) return AwemeStats()
        return AwemeStats(
            diggCount = stats.optLong("digg_count", 0L),
            commentCount = stats.optLong("comment_count", 0L),
            collectCount = stats.optLong("collect_count", 0L),
            shareCount = stats.optLong("share_count", 0L)
        )
    }

    private fun parseMusic(music: JSONObject?): MusicInfo {
        if (music == null) return MusicInfo()
        return MusicInfo(
            id = music.optString("id_str").ifBlank { music.optLong("id", 0L).toString() },
            title = music.optString("title"),
            author = music.optString("author"),
            playUrl = firstUrl(music.optJSONObject("play_url")),
            coverUrl = firstUrl(music.optJSONObject("cover_thumb"))
        )
    }

    private fun parseImages(arr: JSONArray?): List<ImageSlide> {
        if (arr == null || arr.length() == 0) return emptyList()
        val result = mutableListOf<ImageSlide>()
        for (i in 0 until arr.length()) {
            val img = arr.optJSONObject(i) ?: continue
            val url = pickHttpUrl(img.optJSONArray("url_list"))
            if (url.isNotBlank()) {
                result.add(ImageSlide(url = url, width = img.optInt("width", 0), height = img.optInt("height", 0)))
            }
        }
        return result
    }

    private fun parseVideo(video: JSONObject?): VideoInfo {
        if (video == null) return VideoInfo()
        val urls = linkedSetOf<String>()
        var bestBitRate = 0L

        // Prefer direct CDN URLs (douyinvod/bytegoofy) over 302 redirect endpoints (/aweme/v1/play/)
        fun sortDirectCdnFirst(raw: List<String>): List<String> =
            raw.sortedBy { u -> if (u.contains("/aweme/v1/play/")) 1 else 0 }

        val bitRates = video.optJSONArray("bit_rate")
        if (bitRates != null && bitRates.length() > 0) {
            data class StreamCand(val score: Int, val rate: Long, val urls: List<String>)
            val candidates = mutableListOf<StreamCand>()
            for (i in 0 until bitRates.length()) {
                val br = bitRates.optJSONObject(i) ?: continue
                val codecFlag = br.optInt("is_bytevc1", 0)
                // Skip ByteVC2 / H.266 (codecFlag == 2) which stalls or fails on TV hardware decoders
                if (codecFlag == 2) continue
                val rate = br.optLong("bit_rate", 0L)
                val list = sortDirectCdnFirst(allHttpUrls(br.optJSONObject("play_addr")?.optJSONArray("url_list")))
                if (list.isEmpty()) continue
                // First-principles fast-start ranking for TV Wi-Fi & MT9653:
                // Prefer H.264 (codecFlag == 0) in 700K..2.5Mbps crisp tier for instant first frame,
                // then HEVC/higher bitrates as fallback.
                val h264Bonus = if (codecFlag == 0) 2 else 0
                val rateScore = when {
                    rate in 700_000L..4_500_000L -> 3
                    rate in 350_000L until 700_000L -> 2
                    rate > 4_500_000L -> 1
                    else -> 0
                }
                candidates.add(StreamCand(rateScore + h264Bonus, rate, list))
            }
            candidates.sortWith(compareByDescending<StreamCand> { it.score }.thenByDescending { it.rate })
            candidates.firstOrNull()?.let { bestBitRate = it.rate }
            candidates.forEach { urls.addAll(it.urls) }
        }

        urls.addAll(sortDirectCdnFirst(allHttpUrls(video.optJSONObject("play_addr")?.optJSONArray("url_list"))))

        val cover = firstUrl(video.optJSONObject("origin_cover"))
            .ifBlank { firstUrl(video.optJSONObject("cover")) }
            .ifBlank { firstUrl(video.optJSONObject("dynamic_cover")) }

        return VideoInfo(
            playUrls = urls.toList(),
            coverUrl = cover,
            width = video.optInt("width", 1080),
            height = video.optInt("height", 1920),
            durationMs = video.optLong("duration", 0L),
            bitRate = bestBitRate
        )
    }

    private fun pickBestStreamUrl(map: JSONObject?, fallback: String): String {
        if (map != null) {
            val preferredKeys = listOf("ORIGION", "FULL_HD1", "HD1", "SD1", "SD2")
            for (key in preferredKeys) {
                val url = map.optString(key)
                if (url.startsWith("http")) return url
            }
            val keys = map.keys()
            while (keys.hasNext()) {
                val url = map.optString(keys.next())
                if (url.startsWith("http")) return url
            }
        }
        return fallback.takeIf { it.startsWith("http") }.orEmpty()
    }

    private fun firstUrl(urlObj: JSONObject?): String {
        if (urlObj == null) return ""
        return pickHttpUrl(urlObj.optJSONArray("url_list"))
    }

    private fun pickHttpUrl(arr: JSONArray?): String {
        if (arr == null) return ""
        for (i in 0 until arr.length()) {
            val s = arr.optString(i)
            if (s.startsWith("https://") || s.startsWith("http://")) return s
        }
        return ""
    }

    private fun allHttpUrls(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val list = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val s = arr.optString(i)
            if (s.startsWith("https://") || s.startsWith("http://")) list.add(s)
        }
        return list
    }
}
