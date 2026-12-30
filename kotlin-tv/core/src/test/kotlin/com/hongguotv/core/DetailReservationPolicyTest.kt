package com.hongguotv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 详情页「待上线可预约」判定：桥接层空分集 + 季信息 + 入口剧卡在播特征共同决定。
 */
class DetailReservationPolicyTest {
    @Test
    fun `空分集且没有季信息时按待上线可预约`() {
        assertTrue(DetailReservationPolicy.reservable(episodeCount = 0, seasonUpcoming = null))
    }

    @Test
    fun `待上线季空分集可预约`() {
        assertTrue(DetailReservationPolicy.reservable(episodeCount = 0, seasonUpcoming = true))
    }

    @Test
    fun `季信息明确在播时不给预约入口`() {
        assertFalse(DetailReservationPolicy.reservable(episodeCount = 0, seasonUpcoming = false))
    }

    @Test
    fun `有分集的剧不按待上线处理`() {
        assertFalse(DetailReservationPolicy.reservable(episodeCount = 1, seasonUpcoming = null))
        assertFalse(DetailReservationPolicy.reservable(episodeCount = 24, seasonUpcoming = true))
    }

    @Test
    fun `旧版脚本的一集占位按零集处理`() {
        assertEquals(
            0,
            DetailReservationPolicy.playableEpisodeCount(listOf("7000000000001"), "7000000000001"),
        )
        assertEquals(
            2,
            DetailReservationPolicy.playableEpisodeCount(listOf("1", "2"), "7000000000001"),
        )
    }

    @Test
    fun `剧卡带正片分集或全集备注时反证为在播不给预约`() {
        val feedSeries = Series(id = "1", title = "剧", episodes = listOf("11111111111"))
        assertFalse(DetailReservationPolicy.reservable(0, null, feedSeries))

        val fullRemark = Series(id = "1", title = "剧", badge = "全80集")
        assertFalse(DetailReservationPolicy.reservable(0, null, fullRemark))

        val updating = Series(id = "1", title = "剧", badge = "更新至12集")
        assertFalse(DetailReservationPolicy.reservable(0, null, updating))
    }

    @Test
    fun `剧卡带预约文案或季信息为待上线时不受在播备注反证`() {
        val upcomingCard = Series(id = "1", title = "剧", badge = "616.3万人预约 · 预计12月18日上线")
        assertTrue(DetailReservationPolicy.reservable(0, null, upcomingCard))

        // 网页 SSR 对未上线剧也常写规划集数（如 80），但只要 seasons 明确 upcoming=true 就可预约。
        val plannedCountCard = Series(id = "1", title = "剧", badge = "全80集")
        assertTrue(DetailReservationPolicy.reservable(0, seasonUpcoming = true, series = plannedCountCard))
    }

    @Test
    fun `详情加载期不因剧卡备注误判可预约`() {
        val fullRemark = Series(id = "1", title = "剧", badge = "全80集")
        assertFalse(DetailReservationPolicy.reservable(0, null, fullRemark))
    }
}
