package com.douyintv.data

import com.douyintv.model.AwemeItem

/**
 * In-process handoff for opening a custom playlist or a mobile-pushed Douyin link
 * inside MainActivity without Intent size limits.
 */
object SessionFeedBridge {

    data class PendingPlaylist(
        val title: String,
        val items: List<AwemeItem>,
        val startIndex: Int
    )

    @Volatile
    private var pending: PendingPlaylist? = null

    @Volatile
    private var pendingWebUrl: String? = null

    fun setPending(title: String, items: List<AwemeItem>, startIndex: Int) {
        pending = PendingPlaylist(title, items, startIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0)))
    }

    fun consumePending(): PendingPlaylist? {
        val p = pending
        pending = null
        return p
    }

    fun setPendingUrl(url: String) {
        pendingWebUrl = url.trim().ifBlank { null }
    }

    fun consumePendingUrl(): String? {
        val u = pendingWebUrl
        pendingWebUrl = null
        return u
    }
}
