package com.hongguotv.js

import com.hongguotv.core.DetailReservationPolicy
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * 详情调用结果的待上线兜底回归。
 *
 * 除手工构造的桥接返回外，还回放由 Node vm 沙箱实际运行远端脚本 v1.0.63 及其「去 1 集占位」
 * 收紧变体产生的真实返回（夹具 detail_sandbox_cases.json 由 /tmp 沙箱脚本生成），
 * 覆盖线上 1 集占位、EMPTY_CHAPTERS、EMPTY_DETAIL、正常空 chapters 与正常多集五种真实输出。
 */
class DetailFallbackTest {

    @Test
    fun `EMPTY_CHAPTERS 转成空分集待上线详情`() {
        val detail = HongguoJsContent.detailFromCall(
            id = "hongguo:7000000000001",
            result = JsCallResult(false, null, "红果详情没有返回分集", "EMPTY_CHAPTERS"),
        )
        assertEquals("7000000000001", detail.series.id)
        assertTrue(detail.episodes.isEmpty())
        assertTrue(detail.fromEmptyError)
    }

    @Test
    fun `EMPTY_DETAIL 收紧去占位后的常见错误也转空分集详情`() {
        val detail = HongguoJsContent.detailFromCall(
            id = "7412345678901234567",
            result = JsCallResult(false, null, "红果详情为空", "EMPTY_DETAIL"),
        )
        assertEquals("7412345678901234567", detail.series.id)
        assertTrue(detail.episodes.isEmpty())
        assertTrue(detail.fromEmptyError)
        assertTrue(
            HongguoJsContent.isDetailPendingResult(
                JsCallResult(false, null, "详情没有返回分集", "SCRIPT_ERROR"),
            )
        )
        assertFalse(
            HongguoJsContent.isDetailPendingResult(
                JsCallResult(false, null, "网络超时", "SCRIPT_TIMEOUT"),
            )
        )
    }

    @Test
    fun `成功返回但分集为空时保留剧集信息而不是抛错`() {
        val raw = """
            {"drama":{"sourceId":"7000000000002","title":"待上线新剧","cover":"https://x/cover.jpg","remark":"12.3万人预约"},"chapters":[],"actors":[]}
        """.trimIndent()
        val detail = HongguoJsContent.detailFromCall(
            id = "7000000000002",
            result = JsCallResult(true, raw, null, null),
        )
        assertEquals("7000000000002", detail.series.id)
        assertEquals("待上线新剧", detail.series.title)
        assertEquals("https://x/cover.jpg", detail.series.cover)
        assertTrue(detail.episodes.isEmpty())
        assertFalse(detail.fromEmptyError)
    }

    @Test
    fun `旧版脚本 1 集占位在桥接层直接剥成空分集`() {
        val raw = """
            {"drama":{"sourceId":"7000000000006","title":"测试待上线剧","cover":"https://x/cover.jpg"},"chapters":[
              {"videoUrl":"hongguo-cenc://7000000000006"}
            ],"actors":[]}
        """.trimIndent()
        val detail = HongguoJsContent.detailFromCall(
            id = "7000000000006",
            result = JsCallResult(true, raw, null, null),
        )
        assertEquals("测试待上线剧", detail.series.title)
        assertTrue(detail.episodes.isEmpty())
        assertFalse(detail.fromEmptyError)
    }

    @Test
    fun `正常详情照常解析分集`() {
        val raw = """
            {"drama":{"sourceId":"7000000000003","title":"在播剧"},"chapters":[
              {"videoUrl":"hongguo-cenc://1234567890123"},
              {"videoUrl":"hongguo-cenc://1234567890124"}
            ],"actors":[]}
        """.trimIndent()
        val detail = HongguoJsContent.detailFromCall(
            id = "7000000000003",
            result = JsCallResult(true, raw, null, null),
        )
        assertEquals(listOf("1234567890123", "1234567890124"), detail.episodes)
    }

    @Test
    fun `超时等其他错误与缺剧集信息仍抛异常`() {
        assertThrowsIo {
            HongguoJsContent.detailFromCall(
                id = "7000000000004",
                result = JsCallResult(false, null, "脚本执行超时（25000ms）", "SCRIPT_TIMEOUT"),
            )
        }
        assertThrowsIo {
            HongguoJsContent.detailFromCall(
                id = "7000000000005",
                result = JsCallResult(true, """{"chapters":[]}""", null, null),
            )
        }
        assertThrowsIo {
            HongguoJsContent.detailFromCall(
                id = "bad-id",
                result = JsCallResult(false, null, "红果详情没有返回分集", "EMPTY_CHAPTERS"),
            )
        }
    }

    /**
     * 端到端回放真实脚本沙箱输出：桥接层不再抛空分集异常，预约策略按季信息与剧卡备注正确分流。
     */
    @Test
    fun `真实脚本沙箱输出回放验证`() {
        val stream = javaClass.classLoader?.getResourceAsStream("detail_sandbox_cases.json")
        assertTrue("缺少沙箱夹具 detail_sandbox_cases.json", stream != null)
        val array = org.json.JSONArray(stream!!.bufferedReader(Charsets.UTF_8).use { it.readText() })
        assertEquals(12, array.length())

        val entryCard = com.hongguotv.core.Series(
            id = "7412345678901234567",
            title = "入口待上线剧",
            cover = "https://x/entry.jpg",
            badge = "12.3万人预约",
        )
        val inPlayCard = com.hongguotv.core.Series(
            id = "7412345678901234567",
            title = "入口在播剧",
            badge = "全80集",
        )

        var placeholderStripped = 0
        var emptyChaptersFallback = 0
        var emptyDetailFallback = 0
        var normalChapters = 0
        var cleanEmptyChapters = 0

        for (i in 0 until array.length()) {
            val row = array.getJSONObject(i)
            val label = row.getString("label")
            val r = row.getJSONObject("result")
            val result = JsCallResult(
                r.getBoolean("ok"),
                if (r.isNull("data")) null else r.getString("data"),
                if (r.isNull("error")) null else r.getString("error"),
                if (r.isNull("code")) null else r.getString("code"),
            )
            val detail = HongguoJsContent.detailFromCall(row.getString("seriesId"), result)
            when {
                label.contains("normal_two_episodes") -> {
                    assertEquals(2, detail.episodes.size)
                    assertTrue(!DetailReservationPolicy.reservable(detail.episodes.size, null, entryCard))
                    normalChapters++
                }
                label.contains("official_rejected_web_title_80ep") -> {
                    // 在播剧风控导致无分集：即便桥接兜底成空集，有「全80集」备注或 seasons 在播时不给预约入口。
                    assertTrue(detail.episodes.isEmpty())
                    assertFalse(DetailReservationPolicy.reservable(0, null, inPlayCard))
                    assertFalse(DetailReservationPolicy.reservable(0, seasonUpcoming = false, series = entryCard))
                    // 没有剧卡反证且 seasons 未否定（如未上线的 80 集剧，网页 episode_cnt 也常写规划集数）时允许预约。
                    assertTrue(DetailReservationPolicy.reservable(0, null, entryCard))
                }
                detail.episodes.isEmpty() -> {
                    assertTrue(DetailReservationPolicy.reservable(0, null, entryCard))
                    assertFalse(DetailReservationPolicy.reservable(0, seasonUpcoming = false, series = entryCard))
                    when {
                        detail.fromEmptyError && result.code == "EMPTY_DETAIL" -> emptyDetailFallback++
                        detail.fromEmptyError -> emptyChaptersFallback++
                        else -> cleanEmptyChapters++
                    }
                }
                else -> throw AssertionError("非预期输出：$label -> ${detail.episodes}")
            }
            if (label.contains("current_v1.0.63") && detail.episodes.isEmpty() && !detail.fromEmptyError) {
                placeholderStripped++
            }
        }
        assertEquals("线上 1 集占位应被剥除", 2, placeholderStripped)
        assertEquals("收紧版网页无标题时应抛 EMPTY_DETAIL 并兜底", 2, emptyDetailFallback)
        assertTrue(emptyChaptersFallback >= 1)
        assertTrue(cleanEmptyChapters >= 1)
        assertEquals(3, normalChapters)
    }

    private fun assertThrowsIo(block: () -> Unit) {
        var caught: IOException? = null
        try {
            block()
        } catch (e: IOException) {
            caught = e
        }
        assertTrue(caught != null)
    }
}
