package com.douyintv.data

import android.content.Context
import com.douyintv.model.AuthorInfo
import com.douyintv.model.AwemeItem
import com.douyintv.model.AwemeType
import com.douyintv.model.ImageSlide
import com.douyintv.model.LiveRoomInfo
import com.douyintv.model.VideoInfo
import org.json.JSONArray
import org.json.JSONObject

data class HistoryEntry(
    val item: AwemeItem,
    val watchedAtMs: Long,
    val resumePositionMs: Long
)

class WatchHistoryStore(context: Context) {

    private val prefs = context.getSharedPreferences("dtv_history", Context.MODE_PRIVATE)

    @Synchronized
    fun record(item: AwemeItem, positionMs: Long = 0L) {
        val current = loadAll().toMutableList()
        current.removeAll { it.item.awemeId == item.awemeId }
        current.add(0, HistoryEntry(item, System.currentTimeMillis(), positionMs))
        val trimmed = current.take(MAX_ENTRIES)
        saveAll(trimmed)
    }

    @Synchronized
    fun updatePosition(awemeId: String, positionMs: Long) {
        val current = loadAll().toMutableList()
        val idx = current.indexOfFirst { it.item.awemeId == awemeId }
        if (idx >= 0) {
            current[idx] = current[idx].copy(resumePositionMs = positionMs)
            saveAll(current)
        }
    }

    @Synchronized
    fun getResumePosition(awemeId: String): Long {
        return loadAll().firstOrNull { it.item.awemeId == awemeId }?.resumePositionMs ?: 0L
    }

    @Synchronized
    fun loadAll(): List<HistoryEntry> {
        val raw = prefs.getString(KEY_ITEMS, null) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val list = mutableListOf<HistoryEntry>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val typeName = obj.optString("type", AwemeType.VIDEO.name)
            val type = AwemeType.entries.firstOrNull { it.name == typeName } ?: AwemeType.VIDEO
            val playUrl = obj.optString("playUrl")
            val coverUrl = obj.optString("coverUrl")
            val images = mutableListOf<ImageSlide>()
            val imgArr = obj.optJSONArray("images")
            if (imgArr != null) {
                for (j in 0 until imgArr.length()) {
                    val u = imgArr.optString(j)
                    if (u.isNotBlank()) images.add(ImageSlide(u))
                }
            }
            val liveRoom = if (type == AwemeType.LIVE) {
                LiveRoomInfo(
                    roomId = obj.optString("roomId"),
                    webRid = obj.optString("webRid"),
                    title = obj.optString("desc"),
                    coverUrl = coverUrl,
                    hlsPullUrl = playUrl
                )
            } else {
                null
            }
            val aweme = AwemeItem(
                awemeId = obj.optString("awemeId"),
                type = type,
                desc = obj.optString("desc"),
                author = AuthorInfo(
                    uid = obj.optString("authorUid"),
                    secUid = obj.optString("authorSecUid"),
                    nickname = obj.optString("authorName"),
                    avatarUrl = obj.optString("authorAvatar")
                ),
                video = VideoInfo(
                    playUrls = if (playUrl.isNotBlank()) listOf(playUrl) else emptyList(),
                    coverUrl = coverUrl,
                    width = obj.optInt("width", 1080),
                    height = obj.optInt("height", 1920),
                    durationMs = obj.optLong("durationMs", 0L)
                ),
                images = images,
                liveRoom = liveRoom
            )
            if (aweme.awemeId.isNotBlank()) {
                list.add(
                    HistoryEntry(
                        item = aweme,
                        watchedAtMs = obj.optLong("watchedAtMs", 0L),
                        resumePositionMs = obj.optLong("resumePositionMs", 0L)
                    )
                )
            }
        }
        return list
    }

    @Synchronized
    fun clear() {
        prefs.edit().remove(KEY_ITEMS).apply()
    }

    private fun saveAll(entries: List<HistoryEntry>) {
        val arr = JSONArray()
        for (e in entries) {
            val obj = JSONObject().apply {
                put("awemeId", e.item.awemeId)
                put("type", e.item.type.name)
                put("desc", e.item.desc)
                put("authorUid", e.item.author.uid)
                put("authorSecUid", e.item.author.secUid)
                put("authorName", e.item.author.nickname)
                put("authorAvatar", e.item.author.avatarUrl)
                put("coverUrl", e.item.displayCoverUrl)
                put(
                    "playUrl",
                    if (e.item.type == AwemeType.LIVE) {
                        e.item.liveRoom?.bestPlayUrl.orEmpty()
                    } else {
                        e.item.video.primaryPlayUrl
                    }
                )
                put("width", e.item.video.width)
                put("height", e.item.video.height)
                put("durationMs", e.item.video.durationMs)
                put("roomId", e.item.liveRoom?.roomId.orEmpty())
                put("webRid", e.item.liveRoom?.webRid.orEmpty())
                put("watchedAtMs", e.watchedAtMs)
                put("resumePositionMs", e.resumePositionMs)
                if (e.item.images.isNotEmpty()) {
                    val imgArr = JSONArray()
                    e.item.images.forEach { imgArr.put(it.url) }
                    put("images", imgArr)
                }
            }
            arr.put(obj)
        }
        prefs.edit().putString(KEY_ITEMS, arr.toString()).apply()
    }

    companion object {
        private const val KEY_ITEMS = "history_json"
        private const val MAX_ENTRIES = 200
    }
}
