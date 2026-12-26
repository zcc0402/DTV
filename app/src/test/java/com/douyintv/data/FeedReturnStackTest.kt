package com.douyintv.data

import com.douyintv.model.AwemeItem
import com.douyintv.model.AwemeType
import com.douyintv.model.ChannelTab
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedReturnStackTest {

    private fun sampleItem(id: String) = AwemeItem(awemeId = id, type = AwemeType.VIDEO)

    @Test
    fun pushAndPopRestoresSnapshotInLifoOrder() {
        val stack = FeedReturnStack(maxDepth = 3)
        assertFalse(stack.isNotEmpty())

        val s1 = FeedReturnStack.FeedSnapshot(
            tab = ChannelTab.RECOMMEND,
            title = "推荐",
            items = listOf(sampleItem("1"), sampleItem("2")),
            index = 1,
            cursor = 10L,
            resumePosMs = 15_000L
        )
        val s2 = FeedReturnStack.FeedSnapshot(
            tab = ChannelTab.HOT,
            title = "热点",
            items = listOf(sampleItem("3")),
            index = 0,
            cursor = 20L,
            resumePosMs = 5_000L
        )

        stack.push(s1)
        stack.push(s2)
        assertTrue(stack.isNotEmpty())
        assertEquals(2, stack.size())

        val popped2 = stack.pop()
        assertEquals("热点", popped2?.title)
        assertEquals(5_000L, popped2?.resumePosMs)

        val popped1 = stack.pop()
        assertEquals("推荐", popped1?.title)
        assertEquals(1, popped1?.index)
        assertEquals(15_000L, popped1?.resumePosMs)
        assertNull(stack.pop())
    }

    @Test
    fun capsDepthToAvoidMemoryGrowth() {
        val stack = FeedReturnStack(maxDepth = 2)
        repeat(4) { i ->
            stack.push(
                FeedReturnStack.FeedSnapshot(
                    tab = ChannelTab.RECOMMEND,
                    title = "T$i",
                    items = listOf(sampleItem("$i")),
                    index = 0,
                    cursor = i.toLong(),
                    resumePosMs = 0L
                )
            )
        }
        assertEquals(2, stack.size())
        assertEquals("T3", stack.pop()?.title)
        assertEquals("T2", stack.pop()?.title)
        assertNull(stack.pop())
    }
}
