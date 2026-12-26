package com.douyintv.data

import com.douyintv.model.AwemeItem
import com.douyintv.model.ChannelTab

/**
 * In-memory return stack so pressing Back from a Search playlist, Author playlist,
 * or Mix series seamlessly restores the user's previous main feed and playback position.
 */
class FeedReturnStack(private val maxDepth: Int = 3) {

    data class FeedSnapshot(
        val tab: ChannelTab,
        val title: String,
        val items: List<AwemeItem>,
        val index: Int,
        val cursor: Long,
        val resumePosMs: Long
    )

    private val stack = ArrayDeque<FeedSnapshot>()

    fun push(snapshot: FeedSnapshot) {
        if (snapshot.items.isEmpty()) return
        if (stack.size >= maxDepth) {
            stack.removeFirst()
        }
        stack.addLast(snapshot.copy(items = snapshot.items.toList()))
    }

    fun pop(): FeedSnapshot? = if (stack.isEmpty()) null else stack.removeLast()

    fun isNotEmpty(): Boolean = stack.isNotEmpty()

    fun size(): Int = stack.size

    fun clear() = stack.clear()
}
