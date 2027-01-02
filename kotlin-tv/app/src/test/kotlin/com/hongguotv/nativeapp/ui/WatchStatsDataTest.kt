// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui

import android.content.Context
import com.hongguotv.core.ContentType
import com.hongguotv.core.Series
import com.hongguotv.nativeapp.WatchTimeStore
import com.hongguotv.nativeapp.ui.screens.WATCH_STATS_WINDOW_DAYS
import com.hongguotv.nativeapp.ui.screens.WatchStatsMode
import com.hongguotv.nativeapp.ui.screens.WatchStatsRankFilter
import com.hongguotv.nativeapp.ui.screens.buildWatchStatsData
import com.hongguotv.nativeapp.ui.screens.filterWatchRanking
import com.hongguotv.nativeapp.ui.screens.formatWatchDuration
import com.hongguotv.nativeapp.ui.screens.watchStatsToday
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.TimeZone

/**
 * 电视端观看统计数据口径验证：
 *  - 近 90 天 = 今天 + 之前 89 天，按不同 seriesId 去重计剧数、按有秒数的自然日计天数；
 *  - 每天 24 小时 / 每周周一至周日 / 每月 90 天窗口实际覆盖自然月；
 *  - 排行来自按天账本而非受 MAX_SESSIONS 上限约束的会话流水；
 *  - 跨天与设备时区、空数据、旧版缺字段数据兼容。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WatchStatsDataTest {

    private val app get() = RuntimeEnvironment.getApplication()

    private fun newStore(): WatchTimeStore {
        app.getSharedPreferences("native-watch-time-v1", Context.MODE_PRIVATE).edit().clear().commit()
        return WatchTimeStore(app)
    }

    private fun series(id: String, title: String, type: ContentType) =
        Series(id = id, title = title, cover = "", contentType = type)

    private fun add(
        store: WatchTimeStore,
        id: String,
        title: String,
        type: ContentType,
        seconds: Long,
        at: LocalDateTime,
    ) {
        store.addSeconds(series(id, title, type), seconds, now = at, flush = true)
    }

    @Test
    fun overviewTrendAndRankingFollowNinetyDayWindow() {
        val store = newStore()
        // 2026-04-15 是周三；本周从 2026-04-13 周一开始；90 天窗口 = 2026-01-16 ~ 2026-04-15。
        val today = LocalDate.of(2026, 4, 15)
        val windowStart = LocalDate.of(2026, 1, 16)
        assertEquals(90, WATCH_STATS_WINDOW_DAYS)

        // 今天：A 真人 3600s + B 漫剧 1800s
        add(store, "A", "剧A", ContentType.SHORT, 3600, today.atTime(10, 0))
        add(store, "B", "剧B", ContentType.COMIC, 1800, today.atTime(15, 0))
        // 昨天（同属本周）：A 1800s + C AI 900s
        add(store, "A", "剧A", ContentType.SHORT, 1800, today.minusDays(1).atTime(20, 0))
        add(store, "C", "剧C", ContentType.AI, 900, today.minusDays(1).atTime(21, 0))
        // 10 天前：D 真人 600s
        add(store, "D", "剧D", ContentType.SHORT, 600, today.minusDays(10).atTime(9, 0))
        // 窗口第一天（今天-89）：E 真人 300s
        add(store, "E", "剧E", ContentType.SHORT, 300, windowStart.atTime(8, 0))
        // 窗口外（今天-90）：F 不应进入任何 90 天统计
        add(store, "F", "剧F", ContentType.SHORT, 999, today.minusDays(90).atTime(8, 0))

        val data = buildWatchStatsData(store, today)
        assertEquals(today, data.today)
        assertEquals(windowStart, data.windowStart)

        val overview = data.overview
        assertEquals(5400L, overview.todaySeconds)
        // 本周：今天 5400 + 昨天 2700 = 8100
        assertEquals(8100L, overview.weekSeconds)
        // 剧数按 seriesId 去重：A/B/C/D/E = 5（F 在窗口外）
        assertEquals(5, overview.windowSeriesCount)
        // 观看天数按有秒数的自然日：今天、昨天、10 天前、窗口第一天 = 4
        assertEquals(4, overview.windowActiveDays)

        // 排行按账本时长降序，不含窗口外 F
        assertEquals(listOf("A", "B", "C", "D", "E"), data.ranking.map { it.seriesId })
        assertEquals(listOf(5400L, 1800L, 900L, 600L, 300L), data.ranking.map { it.seconds })
        assertEquals(data.ranking.size, store.rangeEntries(windowStart, today).size)

        // 剧种筛选
        assertEquals(listOf("A", "D", "E"), filterWatchRanking(data.ranking, WatchStatsRankFilter.REAL).map { it.seriesId })
        assertEquals(listOf("B"), filterWatchRanking(data.ranking, WatchStatsRankFilter.COMIC).map { it.seriesId })
        assertEquals(listOf("C"), filterWatchRanking(data.ranking, WatchStatsRankFilter.AI).map { it.seriesId })
        assertEquals(5, filterWatchRanking(data.ranking, WatchStatsRankFilter.ALL).size)

        // 每天：24 小时分布，按剧种堆叠
        val day = data.charts.getValue(WatchStatsMode.DAY)
        assertEquals(24, day.bars.size)
        assertEquals(5400L, day.totalSeconds)
        assertEquals(3600L, day.bars[10].byType["short"])
        assertEquals(1800L, day.bars[15].byType["comic"])
        assertEquals(listOf("真人剧", "漫剧"), day.legend.map { it.label })
        assertEquals(listOf(3600L, 1800L), day.legend.map { it.seconds })
        assertEquals(listOf("0:00", "6:00", "12:00", "18:00", "24:00"), day.xLabels)
        assertEquals(null, day.note)

        // 每周：周一至周日 7 根柱，周一/周二/周三与数据对应
        val week = data.charts.getValue(WatchStatsMode.WEEK)
        assertEquals(listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日"), week.xLabels)
        assertEquals(7, week.bars.size)
        assertEquals(0L, week.bars[0].totalSeconds) // 周一（4/13）无观看
        assertEquals(2700L, week.bars[1].totalSeconds) // 周二（4/14）
        assertEquals(5400L, week.bars[2].totalSeconds) // 周三（4/15，今天）
        assertEquals(8100L, week.totalSeconds)
        assertTrue(week.maxSeconds >= 5400L)

        // 每月：90 天窗口覆盖 1/2/3/4 四个自然月，1 月柱裁剪到从 1/16 起，不含 1/15 的 F
        val month = data.charts.getValue(WatchStatsMode.MONTH)
        assertEquals(listOf("1月", "2月", "3月", "4月"), month.xLabels)
        assertEquals(4, month.bars.size)
        assertEquals(300L, month.bars[0].totalSeconds)
        assertEquals(0L, month.bars[1].totalSeconds)
        assertEquals(0L, month.bars[2].totalSeconds)
        // 本月（4 月）：D 600 + A 5400 + B 1800 + C 900 = 8700
        assertEquals(8700L, month.bars[3].totalSeconds)
        assertEquals(8700L, month.totalSeconds)
        assertEquals(listOf("真人剧", "漫剧", "AI剧"), month.legend.map { it.label })

        assertEquals("1小时30分钟", formatWatchDuration(5400))
        assertEquals("0分钟", formatWatchDuration(0))
        assertEquals("45秒", formatWatchDuration(45))
        assertEquals("5分钟", formatWatchDuration(300))
        assertEquals("1小时", formatWatchDuration(3600))
    }

    @Test
    fun crossDayAndDeviceTimezoneBoundary() {
        val originalTz = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
            val store = newStore()
            add(store, "X", "跨天剧", ContentType.SHORT, 30, LocalDateTime.of(2025, 3, 1, 23, 59, 50))
            add(store, "X", "跨天剧", ContentType.SHORT, 45, LocalDateTime.of(2025, 3, 2, 0, 0, 10))
            val data = buildWatchStatsData(store, LocalDate.of(2025, 3, 2))
            assertEquals(45L, data.overview.todaySeconds)
            assertEquals(2, data.overview.windowActiveDays)
            assertEquals(75L, data.ranking.single().seconds)
            // 23:59 归属于 3/1 的小时桶 23，00:00 归属于 3/2 的小时桶 0
            val day = data.charts.getValue(WatchStatsMode.DAY)
            assertEquals(45L, day.bars[0].totalSeconds)
            assertEquals(0L, day.bars[23].totalSeconds)

            // 同一瞬间在不同设备时区对应不同自然日（不能写死 Asia/Shanghai）
            val instant = Instant.parse("2025-03-01T16:30:00Z")
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
            assertEquals(LocalDate.of(2025, 3, 2), watchStatsToday(instant))
            TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
            assertEquals(LocalDate.of(2025, 3, 1), watchStatsToday(instant))
            // 默认参数读取设备当前时区（而非固定时区）
            assertEquals(LocalDate.now(ZoneId.systemDefault()), watchStatsToday())
        } finally {
            TimeZone.setDefault(originalTz)
        }
    }

    @Test
    fun emptyDataIsSafeAndShowsZeros() {
        val store = newStore()
        val today = LocalDate.of(2026, 4, 15)
        val data = buildWatchStatsData(store, today)
        assertEquals(0L, data.overview.todaySeconds)
        assertEquals(0L, data.overview.weekSeconds)
        assertEquals(0, data.overview.windowSeriesCount)
        assertEquals(0, data.overview.windowActiveDays)
        assertTrue(data.ranking.isEmpty())
        data.charts.values.forEach { chart ->
            assertTrue(chart.bars.isNotEmpty())
            assertTrue(chart.legend.isEmpty())
            assertEquals(0L, chart.totalSeconds)
            assertTrue(chart.maxSeconds > 0L)
        }
        assertEquals(24, data.charts.getValue(WatchStatsMode.DAY).bars.size)
        assertEquals(7, data.charts.getValue(WatchStatsMode.WEEK).bars.size)
        assertEquals(4, data.charts.getValue(WatchStatsMode.MONTH).bars.size)
    }

    @Test
    fun legacyEntriesMissingFieldsAreNotFabricated() {
        val raw = """{"2026-04-15":{"old1":{"s":900,"t":"旧版剧","c":""}}}"""
        app.getSharedPreferences("native-watch-time-v1", Context.MODE_PRIVATE)
            .edit().clear().putString("watchTime-v1", raw).commit()
        val store = WatchTimeStore(app)
        val today = LocalDate.of(2026, 4, 15)
        val data = buildWatchStatsData(store, today)

        assertEquals(900L, data.overview.todaySeconds)
        assertEquals(1, data.overview.windowSeriesCount)
        assertEquals(1, data.overview.windowActiveDays)
        assertEquals("旧版剧", data.ranking.single().title)
        // 旧数据没有 type：按真人剧处理（与账本 dayTypeTotals 口径一致）
        assertEquals(listOf("old1"), filterWatchRanking(data.ranking, WatchStatsRankFilter.REAL).map { it.seriesId })
        assertTrue(filterWatchRanking(data.ranking, WatchStatsRankFilter.COMIC).isEmpty())
        // 旧数据没有小时桶：不能伪造 24 小时分布，各小时为 0 并给出提示
        val day = data.charts.getValue(WatchStatsMode.DAY)
        assertTrue(day.bars.all { it.totalSeconds == 0L })
        assertEquals(900L, day.totalSeconds)
        assertNotNull(day.note)
        assertTrue(day.note!!.contains("旧版本"))
        assertEquals(listOf("真人剧"), day.legend.map { it.label })
        assertEquals(900L, day.legend.single().seconds)
    }

    @Test
    fun rankingIsNotTruncatedByFixedLimitOrSessionCap() {
        val store = newStore()
        val today = LocalDate.of(2026, 4, 15)
        val total = 260
        for (i in 0 until total) {
            add(
                store,
                "s$i",
                "剧$i",
                when (i % 3) {
                    0 -> ContentType.SHORT
                    1 -> ContentType.COMIC
                    else -> ContentType.AI
                },
                seconds = (i + 1) * 10L,
                at = today.atTime(12, 0),
            )
        }
        val data = buildWatchStatsData(store, today)
        assertEquals(total, data.overview.windowSeriesCount)
        assertEquals(total, data.ranking.size)
        assertEquals(total, filterWatchRanking(data.ranking, WatchStatsRankFilter.ALL).size)
        // 降序：最后创建的最大
        assertEquals("s${total - 1}", data.ranking.first().seriesId)
        assertEquals("s0", data.ranking.last().seriesId)
        // 排行来自按天账本 rangeEntries，与每次 add 形成的会话流水无关
        assertEquals(data.ranking.size, store.rangeEntries(today.minusDays(89), today).size)
        assertFalse(data.ranking.isEmpty())
    }
}
