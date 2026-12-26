package com.douyintv.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DouyinSearchApiTest {

    @Test
    fun parseHotSearchWordsExtractsUniqueTrimmedTopics() {
        val sampleJson = """
            {
              "data": {
                "word_list": [
                  { "word": "  小米电视新品  " },
                  { "word": "哈尔滨冰雪大世界" },
                  { "word": "小米电视新品" },
                  { "word": "" },
                  { "word": "2027跨年晚会" }
                ]
              }
            }
        """.trimIndent()
        val result = DouyinSearchApi.parseHotSearchWords(sampleJson, limit = 10)
        assertEquals(listOf("小米电视新品", "哈尔滨冰雪大世界", "2027跨年晚会"), result)
    }

    @Test
    fun parseHotSearchWordsHandlesMalformedJsonSafely() {
        assertTrue(DouyinSearchApi.parseHotSearchWords("<html>waf</html>").isEmpty())
    }
}
