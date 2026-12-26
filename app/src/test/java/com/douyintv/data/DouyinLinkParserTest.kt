package com.douyintv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DouyinLinkParserTest {

    @Test
    fun extractsShortShareLinkFromMobileCopyPasteText() {
        val raw = "5.12 复制打开抖音，看看【科技君的作品】小米电视体验 https://v.douyin.com/iRNBho6/ 复制此链接"
        assertEquals("https://v.douyin.com/iRNBho6/", DouyinLinkParser.extractDouyinUrl(raw))
        assertTrue(DouyinLinkParser.isDouyinLink(raw))
    }

    @Test
    fun extractsDirectVideoAndLiveUrls() {
        assertEquals(
            "https://www.douyin.com/video/7312345678901234567",
            DouyinLinkParser.extractDouyinUrl("https://www.douyin.com/video/7312345678901234567。")
        )
        assertEquals(
            "https://live.douyin.com/123456789",
            DouyinLinkParser.extractDouyinUrl("看直播 https://live.douyin.com/123456789")
        )
    }

    @Test
    fun ignoresRegularSearchKeywords() {
        assertNull(DouyinLinkParser.extractDouyinUrl("小米电视 评测"))
        assertFalse(DouyinLinkParser.isDouyinLink("美食教程"))
    }
}
