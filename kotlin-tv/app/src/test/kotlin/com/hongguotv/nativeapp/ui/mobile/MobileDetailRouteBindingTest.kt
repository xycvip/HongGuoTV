// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui.mobile

import com.hongguotv.core.Detail
import com.hongguotv.core.Series
import com.hongguotv.nativeapp.ui.data.DetailState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 回归：手机详情页曾要求 detail.series.id == seed.id，导致「预约已上线」旧入口解析切换到
 * 正片 ID 后分集被整体过滤，页面只剩「其他季」、无选集、立即播放不可点。
 * 修复只对 ViewModel 标记的预约解析结果放行，正常详情流程的严格匹配保持不变。
 */
class MobileDetailRouteBindingTest {
    private val oldId = "7553247642222857241"
    private val newId = "7724603052891589656"

    @Test
    fun `预约入口解析到正片 ID 后仍展示分集`() {
        val seed = Series(id = oldId, title = "金枝欲孽之宫墙折柳")
        val resolved = Series(id = newId, title = "金枝欲孽之宫墙折柳")
        val detail = Detail(series = resolved, episodes = listOf("1001", "1002", "1003"))
        val state = DetailState(
            loading = false,
            series = resolved,
            detail = detail,
            reservationEntryId = oldId,
        )

        val (series, shown) = detailForRoute(state, seed)

        assertEquals(newId, series.id)
        assertEquals(3, shown?.episodes?.size)
        assertTrue(shown?.episodes?.isNotEmpty() == true)
    }

    @Test
    fun `非预约流程状态不匹配时仍按原逻辑过滤`() {
        val seed = Series(id = oldId, title = "正常入口剧")
        val other = Series(id = newId, title = "另一部剧")
        val state = DetailState(
            loading = false,
            series = other,
            detail = Detail(series = other, episodes = listOf("1")),
            reservationEntryId = "",
        )

        val (series, shown) = detailForRoute(state, seed)

        assertEquals(oldId, series.id)
        assertNull(shown)
    }

    @Test
    fun `预约标记不属于当前 seed 时不放行`() {
        val seed = Series(id = oldId, title = "正常入口剧")
        val other = Series(id = newId, title = "另一部预约剧")
        val state = DetailState(
            loading = false,
            series = other,
            detail = Detail(series = other, episodes = listOf("1")),
            reservationEntryId = "9999999999999999999",
        )

        val (series, shown) = detailForRoute(state, seed)

        assertEquals(oldId, series.id)
        assertNull(shown)
    }

    @Test
    fun `同 ID 刷新时正常展示旧详情`() {
        val seed = Series(id = oldId, title = "旧预约")
        val detail = Detail(series = seed, episodes = listOf("1", "2"))
        val state = DetailState(loading = true, series = seed, detail = detail)

        val (series, shown) = detailForRoute(state, seed)

        assertEquals(oldId, series.id)
        assertEquals(2, shown?.episodes?.size)
    }
}
