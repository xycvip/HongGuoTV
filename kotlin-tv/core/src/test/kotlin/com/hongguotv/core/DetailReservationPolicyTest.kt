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
    fun `季签角标的纯集数也视为明确有正片`() {
        assertTrue(DetailReservationPolicy.hasSeasonEpisodeHint(Series(id = "1", title = "剧", badge = "83集")))
        assertFalse(DetailReservationPolicy.hasSeasonEpisodeHint(Series(id = "1", title = "剧", badge = "待上线")))
        assertFalse(DetailReservationPolicy.hasSeasonEpisodeHint(Series(id = "1", title = "剧", badge = "616.3万人预约 · 预计12月18日上线")))
    }

    @Test
    fun `只有上一季在播时绝不把未上线的续季跳到上一季`() {
        val seasons = listOf(
            SeasonEntry(Series(id = "7598093941161856025", title = "女相师", badge = "60集"), number = 1),
        )
        assertEquals(
            null,
            DetailIdResolver.resolveFromSeasons("7600680161347898430", "7600680161347898430", seasons),
        )
    }

    @Test
    fun `同一预约凭证绑定到换号后的在播季时解析到新 ID 且不依赖剧名`() {
        val seasons = listOf(
            SeasonEntry(Series(id = "7598093941161856025", title = "女相师", badge = "60集"), number = 1),
            // 标题刻意与入口完全不同，验证解析只认官方 reservationId
            SeasonEntry(
                Series(id = "7722222222222222222", title = "另一个名字", badge = "80集"),
                number = 2, reservationId = "7600680161347898430",
            ),
        )
        assertEquals(
            "7722222222222222222",
            DetailIdResolver.resolveFromSeasons("7600680161347898430", "7600680161347898430", seasons)?.series?.id,
        )
    }

    @Test
    fun `标题相同但预约凭证不同时绝不误跳`() {
        val seasons = listOf(
            SeasonEntry(Series(id = "111", title = "某某传", badge = "80集"), number = 1, reservationId = "555"),
            SeasonEntry(Series(id = "888", title = "某某传", badge = "75集"), number = 2, reservationId = "666"),
        )
        assertEquals(null, DetailIdResolver.resolveFromSeasons("999", "777", seasons))
    }

    @Test
    fun `当前 ID 已在季列表中且明确在播时不解析`() {
        val seasons = listOf(
            SeasonEntry(Series(id = "111", title = "武炼巅峰", badge = "70集"), number = 1),
            SeasonEntry(Series(id = "222", title = "武炼巅峰第二季", badge = "75集"), number = 2, reservationId = "333"),
        )
        assertEquals(null, DetailIdResolver.resolveFromSeasons("222", "333", seasons))
    }

    @Test
    fun `预约凭证为空时不盲猜`() {
        val seasons = listOf(
            SeasonEntry(Series(id = "111", title = "甲", badge = "70集"), number = 1),
            SeasonEntry(Series(id = "222", title = "乙", badge = "75集"), number = 2),
        )
        assertEquals(null, DetailIdResolver.resolveFromSeasons("999", "", seasons))
    }
}
