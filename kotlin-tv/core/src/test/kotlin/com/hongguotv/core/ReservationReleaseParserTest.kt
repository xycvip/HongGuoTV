package com.hongguotv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 官方搜索预约卡（subscribe_items）按预约编号精确映射正片 ID 的解析规则。 */
class ReservationReleaseParserTest {

    @Test
    fun `只认预约编号完全相同的预约卡并取唯一正片ID`() {
        val json = """
            {"search_tabs":[{"tab_type":29,"data":[{"subscribe_items":[
              {"item_id":"7600680161347898430","video_data":{"series_id":"7722222222222222222"}},
              {"item_id":7000000000000000001,"subscribe_data":{"series_id_str":"7999999999999999999"}}
            ]}]}]}
        """.trimIndent()

        val hit = ReservationReleaseParser.parse(json, setOf("7600680161347898430", "7600680161347898430"))
        assertEquals("7722222222222222222", hit?.seriesId)
        assertFalse(hit?.conflict == true)

        // 另一个 item_id 的不应命中，即使它也在同一响应里。
        assertNull(ReservationReleaseParser.parse(json, setOf("1111111111111111111")))
    }

    @Test
    fun `同一预约编号出现多个不同正片ID时标记冲突`() {
        val json = """
            {"search_tabs":[{"data":[{"subscribe_items":[
              {"item_id_str":"7600680161347898430","series_id_str":"7722222222222222221"},
              {"item_id_str":"7600680161347898430","video_data":{"series_id":"7722222222222222222"}}
            ]}]}]}
        """.trimIndent()

        val hit = ReservationReleaseParser.parse(json, setOf("7600680161347898430"))
        assertTrue(hit?.conflict == true)
        assertEquals("", hit?.seriesId)
    }

    @Test
    fun `空响应或无搜索分类时返回空`() {
        assertNull(ReservationReleaseParser.parse("", setOf("7600680161347898430")))
        assertNull(ReservationReleaseParser.parse("""{"code":1}""", setOf("7600680161347898430")))
        assertNull(ReservationReleaseParser.parse("""{"search_tabs":[]}""", setOf("7600680161347898430")))
    }
}
