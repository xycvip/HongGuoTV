// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.js

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * seasons 导出的解析回归（不连网）。
 *
 * 脚本返回的是数组 `[{ number, drama }]`，曾经被 JSONObject 解析后当成空列表，
 * 详情页因此一直没有「系列剧」。这里锁定解析、排序与季标签。
 */
class SeasonParseTest {
    private val sample = """
        [
          {"number":2,"drama":{"sourceId":"7000000000002","title":"星河故事 第二季","cover":"https://x/2.jpg","tags":["都市","逆袭"]}},
          {"number":1,"drama":{"sourceId":"7000000000001","title":"星河故事 第一季","cover":"https://x/1.jpg","tags":["都市"]}},
          {"number":3,"drama":{"sourceId":"bad-id","title":"无效条目"}},
          {"number":0,"drama":{"sourceId":"7000000000003","title":"星河故事 第三季"}}
        ]
    """.trimIndent()

    @Test
    fun `数组结果按季序号升序并保留标题与封面`() {
        val seasons = HongguoJsContent.parseSeasons(sample)
        assertEquals(3, seasons.size)
        assertEquals(listOf("7000000000001", "7000000000002", "7000000000003"), seasons.map { it.series.id })
        assertEquals("第一季", seasons[0].label)
        assertEquals("第二季", seasons[1].label)
        assertEquals("https://x/2.jpg", seasons[1].series.cover)
        assertEquals("都市 · 逆袭", seasons[1].series.tags)
    }

    @Test
    fun `缺 number 时回退到标题里的季序号`() {
        val raw = """[{"number":0,"drama":{"sourceId":"7000000000009","title":"某剧 第五季"}}]"""
        val seasons = HongguoJsContent.parseSeasons(raw)
        assertEquals(1, seasons.size)
        assertEquals(5, seasons[0].number)
        assertEquals("第五季", seasons[0].label)
    }

    @Test
    fun `对象或空结果不会当成系列剧`() {
        assertTrue(HongguoJsContent.parseSeasons("""{"items":[]}""").isEmpty())
        assertTrue(HongguoJsContent.parseSeasons("null").isEmpty())
        assertTrue(HongguoJsContent.parseSeasons("").isEmpty())
    }

    @Test
    fun `待上线季解析出预约凭证且标记为可预约`() {
        // 脚本把 upcoming/reservationId/status 挂在 drama 上（见 adapter seasons）。
        val raw = """
            [
              {"number":1,"drama":{"sourceId":"7000000000001","title":"星河故事 第一季"}},
              {"number":2,"upcoming":true,"reservationId":"7691518344146455576","drama":{
                "sourceId":"7000000000002","title":"星河故事 第二季","upcoming":true,
                "reservationId":"7691518344146455576","status":"待上线"}}
            ]
        """.trimIndent()
        val seasons = HongguoJsContent.parseSeasons(raw)
        assertEquals(2, seasons.size)
        assertTrue(!seasons[0].upcoming && !seasons[0].reservable)
        assertTrue(seasons[1].upcoming)
        assertEquals("7691518344146455576", seasons[1].reservationId)
        assertTrue(seasons[1].reservable)
        assertEquals("待上线", seasons[1].status)
        assertEquals("第二季 · 预约", "${seasons[1].label} · 预约")
    }

    @Test
    fun `待上线季缺预约凭证时仍可本机预约`() {
        // 待上线季没有官方 item_id 也能记为本机预约；reservationId 留空，云端预约不提交。
        val raw = """[{"number":2,"drama":{"sourceId":"7000000000002","title":"星河故事 第二季","upcoming":true}}]"""
        val seasons = HongguoJsContent.parseSeasons(raw)
        assertEquals(1, seasons.size)
        assertTrue(seasons[0].upcoming)
        assertEquals("", seasons[0].reservationId)
        assertTrue(seasons[0].reservable)
    }

    @Test
    fun `预约季之后的同名传被剔除_只留到预约季为止`() {
        // 复现「万妖图录传」：16 季 + 第 16 季预约（终点），官方源混进一条
        // 标题无季号、已上线、季号 17 的「同名传」。预约季之后不应再有已上线季，
        // 这条是时间倒挂的脏数据，必须剔除，最终只显示 16 季。
        val rows = ArrayList<String>()
        for (i in 1..15) {
            rows.add("""{"number":$i,"drama":{"sourceId":"70000000000${i.toString().padStart(2, '0')}","title":"万妖图录传 第${i}季"}}""")
        }
        rows.add("""{"number":16,"upcoming":true,"reservationId":"7691518344146455576","drama":{"sourceId":"7000000000016","title":"万妖图录传 第16季","upcoming":true,"reservationId":"7691518344146455576"}}""")
        rows.add("""{"number":17,"drama":{"sourceId":"7000000000017","title":"万妖图录传"}}""")
        val seasons = HongguoJsContent.parseSeasons(rows.joinToString(",", "[", "]"))
        assertEquals(16, seasons.size)
        assertEquals("7000000000016", seasons.last().series.id)
        assertTrue(seasons.last().upcoming)
        assertTrue(seasons.last().reservable)
        assertTrue(seasons.none { it.number == 17 })
    }

    @Test
    fun `连续多季都待上线时不误伤`() {
        // 16、17 两季同时待上线是合理的（官方预告了两季），不能因为「遇到预约季」就截掉 17。
        val raw = """
            [
              {"number":16,"upcoming":true,"reservationId":"7691518344146455576","drama":{"sourceId":"7000000000016","title":"星河故事 第16季","upcoming":true,"reservationId":"7691518344146455576"}},
              {"number":17,"upcoming":true,"reservationId":"7691518344146455577","drama":{"sourceId":"7000000000017","title":"星河故事 第17季","upcoming":true,"reservationId":"7691518344146455577"}}
            ]
        """.trimIndent()
        val seasons = HongguoJsContent.parseSeasons(raw)
        assertEquals(2, seasons.size)
        assertTrue(seasons.all { it.upcoming })
    }

    @Test
    fun `无预约季时保留全部季`() {
        val raw = """
            [
              {"number":1,"drama":{"sourceId":"7000000000001","title":"星河故事 第一季"}},
              {"number":2,"drama":{"sourceId":"7000000000002","title":"星河故事 第二季"}}
            ]
        """.trimIndent()
        assertEquals(2, HongguoJsContent.parseSeasons(raw).size)
    }
}
