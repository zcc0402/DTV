package com.douyintv.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DouyinJsonParserTest {

    @Test
    fun parseFeed_parsesVideoAndSelectsHighestBitrate() {
        val json = """
            {
              "has_more": 1,
              "max_cursor": 123456,
              "aweme_list": [
                {
                  "aweme_id": "70001",
                  "aweme_type": 0,
                  "desc": "4K风景实拍",
                  "author": {
                    "uid": "u1",
                    "sec_uid": "sec_u1",
                    "nickname": "航拍君",
                    "avatar_thumb": { "url_list": ["https://img.example.com/a1.jpg"] }
                  },
                  "statistics": {
                    "digg_count": 15200,
                    "comment_count": 320,
                    "collect_count": 880
                  },
                  "video": {
                    "width": 1920,
                    "height": 1080,
                    "duration": 95000,
                    "cover": { "url_list": ["https://img.example.com/c1.jpg"] },
                    "bit_rate": [
                      { "bit_rate": 1200000, "play_addr": { "url_list": ["https://v.example.com/low.mp4"] } },
                      { "bit_rate": 4500000, "play_addr": { "url_list": ["https://v.example.com/high.mp4"] } }
                    ]
                  }
                }
              ]
            }
        """.trimIndent()

        val resp = DouyinJsonParser.parseFeedResponse(json)
        assertTrue(resp.hasMore)
        assertEquals(123456L, resp.maxCursor)
        assertEquals(1, resp.items.size)

        val item = resp.items.first()
        assertEquals(AwemeType.VIDEO, item.type)
        assertEquals("70001", item.awemeId)
        assertTrue(item.video.isLandscape)
        assertEquals("https://v.example.com/high.mp4", item.video.primaryPlayUrl)
        assertEquals(4500000L, item.video.bitRate)
        assertEquals(15200L, item.stats.diggCount)
    }

    @Test
    fun parseFeed_parsesImageTextPostWithSlidesAndBgm() {
        val json = """
            {
              "aweme_list": [
                {
                  "aweme_id": "70002",
                  "aweme_type": 68,
                  "desc": "周末露营攻略图文",
                  "author": { "uid": "u2", "nickname": "露营笔记" },
                  "images": [
                    { "width": 1080, "height": 1440, "url_list": ["https://img.example.com/p1.webp"] },
                    { "width": 1080, "height": 1440, "url_list": ["https://img.example.com/p2.webp"] },
                    { "width": 1080, "height": 1440, "url_list": ["https://img.example.com/p3.webp"] }
                  ],
                  "music": {
                    "title": "轻快吉他",
                    "play_url": { "url_list": ["https://audio.example.com/bgm.mp3"] }
                  }
                }
              ]
            }
        """.trimIndent()

        val resp = DouyinJsonParser.parseFeedResponse(json)
        assertEquals(1, resp.items.size)
        val item = resp.items.first()
        assertEquals(AwemeType.IMAGE_POST, item.type)
        assertEquals(3, item.images.size)
        assertEquals("https://img.example.com/p2.webp", item.images[1].url)
        assertEquals("https://audio.example.com/bgm.mp3", item.music.playUrl)
    }

    @Test
    fun parseLiveFeed_parsesHlsFullHdAndViewerCount() {
        val json = """
            {
              "data": [
                {
                  "web_rid": "889900",
                  "data": {
                    "id_str": "990011",
                    "title": "深夜吉他弹唱直播",
                    "user_count": 4820,
                    "owner": {
                      "id_str": "anchor1",
                      "sec_uid": "sec_anchor1",
                      "nickname": "木吉他老张",
                      "avatar_thumb": { "url_list": ["https://img.example.com/anchor.jpg"] }
                    },
                    "stream_url": {
                      "hls_pull_url_map": {
                        "SD1": "https://live.example.com/sd.m3u8",
                        "FULL_HD1": "https://live.example.com/fhd.m3u8"
                      },
                      "flv_pull_url": {
                        "HD1": "https://live.example.com/hd.flv"
                      }
                    }
                  }
                }
              ]
            }
        """.trimIndent()

        val resp = DouyinJsonParser.parseLiveFeedResponse(json)
        assertEquals(1, resp.items.size)
        val live = resp.items.first()
        assertEquals(AwemeType.LIVE, live.type)
        assertNotNull(live.liveRoom)
        assertEquals("https://live.example.com/fhd.m3u8", live.liveRoom?.bestPlayUrl)
        assertEquals("https://live.douyin.com/889900", live.liveRoom?.webRoomUrl)
        assertEquals(4820L, live.liveRoom?.userCount)
    }

    @Test
    fun parseComments_parsesNestedRepliesAndIpLabel() {
        val json = """
            {
              "has_more": 0,
              "cursor": 20,
              "total": 2,
              "comments": [
                {
                  "cid": "c1",
                  "text": "这个画质太绝了",
                  "digg_count": 128,
                  "ip_label": "浙江",
                  "reply_comment_total": 1,
                  "user": { "nickname": "观众A" },
                  "reply_comment": [
                    {
                      "cid": "c1_1",
                      "text": "确实清晰",
                      "digg_count": 12,
                      "user": { "nickname": "观众B" }
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val resp = DouyinJsonParser.parseCommentsResponse(json)
        assertFalse(resp.hasMore)
        assertEquals(1, resp.comments.size)
        assertEquals("浙江", resp.comments.first().ipLabel)
        assertEquals(1, resp.comments.first().replies.size)
        assertEquals("确实清晰", resp.comments.first().replies.first().text)
    }

    @Test
    fun formatUtils_formatsCountsAndDurations() {
        assertEquals("9999", FormatUtils.formatCount(9999L))
        assertEquals("1.5万", FormatUtils.formatCount(15000L))
        assertEquals("2万", FormatUtils.formatCount(20000L))
        assertEquals("01:35", FormatUtils.formatDuration(95_000L))
        assertEquals("1:01:05", FormatUtils.formatDuration(3_665_000L))
    }

    @Test
    fun parseFeed_parsesMixCollectionAndLiveMultiQualities() {
        val json = """
            {
              "aweme_list": [
                {
                  "aweme_id": "70099",
                  "aweme_type": 0,
                  "desc": "三体深度解说第3集",
                  "mix_info": {
                    "mix_id": "mix_99",
                    "mix_name": "三体全解",
                    "statis": { "current_episode": 3, "updated_to_episode": 12 }
                  },
                  "video": { "play_addr": { "url_list": ["https://v.example.com/ep3.mp4"] } }
                }
              ]
            }
        """.trimIndent()
        val resp = DouyinJsonParser.parseFeedResponse(json)
        val mix = resp.items.first().mixInfo
        assertNotNull(mix)
        assertEquals("mix_99", mix?.mixId)
        assertEquals("三体全解", mix?.mixName)
        assertEquals(3, mix?.currentEpisode)
        assertEquals(12, mix?.totalEpisodes)
    }
}
