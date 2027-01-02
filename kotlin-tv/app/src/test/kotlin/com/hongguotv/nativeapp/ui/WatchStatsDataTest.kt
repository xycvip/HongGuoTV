// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui

import android.content.Context
import com.hongguotv.core.ContentType
import com.hongguotv.core.Series
import com.hongguotv.nativeapp.WatchTimeStore
import com.hongguotv.nativeapp.ui.components.genreList
import com.hongguotv.nativeapp.ui.screens.WATCH_STATS_DAILY_WINDOW_DAYS
import com.hongguotv.nativeapp.ui.screens.WATCH_STATS_WINDOW_DAYS
import com.hongguotv.nativeapp.ui.screens.WatchStatsMode
import com.hongguotv.nativeapp.ui.screens.WatchStatsRankFilter
import com.hongguotv.nativeapp.ui.screens.buildWatchStatsData
import com.hongguotv.nativeapp.ui.screens.filterWatchRanking
import com.hongguotv.nativeapp.ui.screens.formatChartAxisDuration
import com.hongguotv.nativeapp.ui.screens.formatMetricDuration
import com.hongguotv.nativeapp.ui.screens.formatWatchDuration
import com.hongguotv.nativeapp.ui.screens.watchStatsAxisMax
import com.hongguotv.nativeapp.ui.screens.watchStatsAxisStep
import com.hongguotv.nativeapp.ui.screens.watchStatsAxisTicks
import com.hongguotv.nativeapp.ui.screens.watchStatsAxisY
import com.hongguotv.nativeapp.ui.screens.watchStatsBarCenterX
import com.hongguotv.nativeapp.ui.screens.watchStatsBarSlotLeft
import com.hongguotv.nativeapp.ui.screens.watchStatsHourLabelX
import com.hongguotv.nativeapp.ui.screens.watchStatsRankingFor
import com.hongguotv.nativeapp.ui.screens.watchStatsRankingScopeLabel
import com.hongguotv.nativeapp.ui.screens.watchStatsToday
import com.hongguotv.nativeapp.ui.screens.watchStatsZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
 *  - 每日 24 小时/近 7 天窗口、每周周一至周日、近 90 天月度分布；
 *  - 月度累计与柱状图同窗口、周未结束不生成误导性对比；
 *  - 五档纵轴动态计算且与参考线对应，横轴与小时柱共用坐标；
 *  - 排行来自按天账本而非受 MAX_SESSIONS 上限约束的会话流水；
 *  - 跨天与设备时区、跨年日期边界、空数据、旧版缺字段数据兼容。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WatchStatsDataTest {

    private val app get() = RuntimeEnvironment.getApplication()

    private fun newStore(): WatchTimeStore {
        app.getSharedPreferences("native-watch-time-v1", Context.MODE_PRIVATE).edit().clear().commit()
        return WatchTimeStore(app)
    }

    private fun series(id: String, title: String, type: ContentType, tags: String = "") =
        Series(id = id, title = title, cover = "", contentType = type, tags = tags)

    private fun add(
        store: WatchTimeStore,
        id: String,
        title: String,
        type: ContentType,
        seconds: Long,
        at: LocalDateTime,
        tags: String = "",
    ) {
        store.addSeconds(series(id, title, type, tags), seconds, now = at, flush = true)
    }

    @Test
    fun overviewTrendAndRankingFollowNinetyDayWindow() {
        val store = newStore()
        // 2026-04-15 是周三；本周从 2026-04-13 周一开始；90 天窗口 = 2026-01-16 ~ 2026-04-15。
        val today = LocalDate.of(2026, 4, 15)
        val windowStart = LocalDate.of(2026, 1, 16)
        assertEquals(90, WATCH_STATS_WINDOW_DAYS)
        assertEquals(7, WATCH_STATS_DAILY_WINDOW_DAYS)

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
        // 近90天最常看类型：无 tags 的旧式数据题材为空，但剧种按窗口内秒数最高取真人剧
        assertEquals("short", overview.windowTopType)
        assertTrue(overview.windowTopGenres.isEmpty())

        // 排行按账本时长降序，不含窗口外 F
        assertEquals(listOf("A", "B", "C", "D", "E"), data.ranking.map { it.seriesId })
        assertEquals(listOf(5400L, 1800L, 900L, 600L, 300L), data.ranking.map { it.seconds })
        assertEquals(data.ranking.size, store.rangeEntries(windowStart, today).size)

        // 排行按周期切片：对齐手机端，排行随上方周期/所选日期变化，不再固定为近 90 天
        assertEquals(listOf("A", "B"), data.rankingByDay.getValue(today).map { it.seriesId })
        assertEquals(listOf(3600L, 1800L), data.rankingByDay.getValue(today).map { it.seconds })
        assertEquals(listOf("A", "C"), data.rankingByDay.getValue(today.minusDays(1)).map { it.seriesId })
        assertEquals(listOf("A", "B", "C"), data.rankingWeek.map { it.seriesId })
        assertEquals(listOf(5400L, 1800L, 900L), data.rankingWeek.map { it.seconds })
        // 本月（4 月 1~15 日）：A/B/C 在本周，D 在 4 月 5 日（本月非本周），E 在 1 月不进入月排行
        assertEquals(listOf("A", "B", "C", "D"), data.rankingMonth.map { it.seriesId })
        assertEquals(listOf(5400L, 1800L, 900L, 600L), data.rankingMonth.map { it.seconds })
        // 周期取值入口：每日跟随所选日期，每周/每月为固定切片
        assertEquals(listOf("A", "B"), watchStatsRankingFor(data, WatchStatsMode.DAY, today).map { it.seriesId })
        assertEquals(
            listOf("A", "C"),
            watchStatsRankingFor(data, WatchStatsMode.DAY, today.minusDays(1)).map { it.seriesId },
        )
        assertEquals(data.rankingWeek, watchStatsRankingFor(data, WatchStatsMode.WEEK, today))
        assertEquals(data.rankingMonth, watchStatsRankingFor(data, WatchStatsMode.MONTH, today))
        // 排行副标题周期口径
        assertEquals("今日", watchStatsRankingScopeLabel(WatchStatsMode.DAY, today, today))
        assertEquals("4月14日", watchStatsRankingScopeLabel(WatchStatsMode.DAY, today.minusDays(1), today))
        assertEquals("本周（4月13日 ~ 4月15日）", watchStatsRankingScopeLabel(WatchStatsMode.WEEK, today, today))
        assertEquals("本月（4月1日 ~ 4月15日）", watchStatsRankingScopeLabel(WatchStatsMode.MONTH, today, today))
        // 周一 / 每月 1 日：范围就是单点，标题不加区间
        val monday = LocalDate.of(2026, 4, 13)
        assertEquals("本周", watchStatsRankingScopeLabel(WatchStatsMode.WEEK, monday, monday))
        val firstDay = LocalDate.of(2026, 4, 1)
        assertEquals("本月", watchStatsRankingScopeLabel(WatchStatsMode.MONTH, firstDay, firstDay))

        // 剧种筛选
        assertEquals(listOf("A", "D", "E"), filterWatchRanking(data.ranking, WatchStatsRankFilter.REAL).map { it.seriesId })
        assertEquals(listOf("B"), filterWatchRanking(data.ranking, WatchStatsRankFilter.COMIC).map { it.seriesId })
        assertEquals(listOf("C"), filterWatchRanking(data.ranking, WatchStatsRankFilter.AI).map { it.seriesId })
        assertEquals(5, filterWatchRanking(data.ranking, WatchStatsRankFilter.ALL).size)

        // 每天：24 小时分布，按剧种堆叠；五档纵轴按峰值动态计算（3600 → 4800，约 15% 余量）
        val day = data.charts.getValue(WatchStatsMode.DAY)
        assertEquals(24, day.bars.size)
        assertEquals(5400L, day.totalSeconds)
        assertEquals(3600L, day.bars[10].byType["short"])
        assertEquals(1800L, day.bars[15].byType["comic"])
        assertEquals(listOf("真人剧", "漫剧"), day.legend.map { it.label })
        assertEquals(listOf(3600L, 1800L), day.legend.map { it.seconds })
        assertEquals(listOf("0时", "6时", "12时", "18时", "24时"), day.xLabels)
        assertEquals(null, day.note)
        assertEquals(4800L, day.maxSeconds)
        assertEquals(listOf(4800L, 3600L, 2400L, 1200L, 0L), day.yTicks)
        assertEquals(
            listOf("1小时20分", "1小时", "40分钟", "20分钟", "0"),
            day.yTicks.map { formatChartAxisDuration(it) },
        )
        assertTrue(day.maxSeconds * 100L >= 3600L * 115L)
        // 今天与前一天的每日图表都进入近 7 天窗口，前一天的统计独立于今天
        assertEquals(7, data.dayCharts.size)
        assertEquals(listOf(
            today.minusDays(6), today.minusDays(5), today.minusDays(4), today.minusDays(3),
            today.minusDays(2), today.minusDays(1), today,
        ), data.dayCharts.keys.toList())
        val yesterday = data.dayCharts.getValue(today.minusDays(1))
        assertEquals(2700L, yesterday.totalSeconds)
        assertEquals("${today.minusDays(1).monthValue}月${today.minusDays(1).dayOfMonth}日", yesterday.periodLabel)
        assertEquals(1800L, yesterday.bars[20].byType["short"])
        assertEquals(900L, yesterday.bars[21].byType["ai"])
        assertEquals(listOf("真人剧", "AI剧"), yesterday.legend.map { it.label })
        assertEquals(listOf(1800L, 900L), yesterday.legend.map { it.seconds })
        assertEquals(2400L, yesterday.maxSeconds)
        assertEquals(listOf(2400L, 1800L, 1200L, 600L, 0L), yesterday.yTicks)
        assertEquals(null, yesterday.note)

        // 每周：周一至周日 7 根柱，周一至周三与数据对应；周三时未结束并明确说明
        val week = data.charts.getValue(WatchStatsMode.WEEK)
        assertEquals("本周", week.periodLabel)
        assertEquals(listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日"), week.xLabels)
        assertEquals(7, week.bars.size)
        assertEquals(0L, week.bars[0].totalSeconds) // 周一（4/13）无观看
        assertEquals(2700L, week.bars[1].totalSeconds) // 周二（4/14）
        assertEquals(5400L, week.bars[2].totalSeconds) // 周三（4/15，今天）
        assertEquals(8100L, week.totalSeconds)
        assertEquals(5, week.yTicks.size)
        assertTrue(week.maxSeconds >= 5400L)
        assertTrue(week.maxSeconds * 100L >= 5400L * 115L)
        assertNotNull(week.note)
        assertTrue(week.note!!.contains("本周尚未结束"))
        assertTrue(week.note!!.contains("3 天"))
        assertTrue(week.note!!.contains("暂不生成周对比"))

        // 月度：近90天窗口覆盖 1/2/3/4 四个自然月；累计、柱状图、图例同一 90 天窗口
        val month = data.charts.getValue(WatchStatsMode.MONTH)
        assertEquals("近90天月度分布", month.periodLabel)
        assertEquals(listOf("1月", "2月", "3月", "4月"), month.xLabels)
        assertEquals(4, month.bars.size)
        assertEquals(300L, month.bars[0].totalSeconds) // 1 月裁剪到从 1/16 起，不含 1/15 的 F
        assertEquals(0L, month.bars[1].totalSeconds)
        assertEquals(0L, month.bars[2].totalSeconds)
        assertEquals(8700L, month.bars[3].totalSeconds)
        assertEquals(9000L, month.totalSeconds)
        assertEquals(
            "累计时长必须与月份柱状图同一时间范围",
            month.totalSeconds,
            month.bars.sumOf { it.totalSeconds },
        )
        assertEquals(listOf("真人剧", "漫剧", "AI剧"), month.legend.map { it.label })
        assertEquals(listOf(6300L, 1800L, 900L), month.legend.map { it.seconds })
        assertEquals(9000L, month.legend.sumOf { it.seconds })
        assertEquals(5, month.yTicks.size)
        assertEquals(0L, month.yTicks.last())
        assertTrue(month.note!!.contains("2026-01-16 ~ 2026-04-15"))

        assertEquals("1小时30分钟", formatWatchDuration(5400))
        assertEquals("0分钟", formatWatchDuration(0))
        assertEquals("45秒", formatWatchDuration(45))
        assertEquals("5分钟", formatWatchDuration(300))
        assertEquals("1小时", formatWatchDuration(3600))

        assertEquals("1小时30分钟", formatMetricDuration(5400))
        assertEquals("0分钟", formatMetricDuration(0))
        assertEquals("45秒", formatMetricDuration(45))
        assertEquals("99小时59分钟", formatMetricDuration(99 * 3600L + 59 * 60L))
        assertEquals("100小时30分钟", formatMetricDuration(100 * 3600L + 30 * 60L))
        // 极端值（超过 1000 小时）只保留小时，避免卡片溢出
        assertEquals("1000小时", formatMetricDuration(1000 * 3600L + 30 * 60L))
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
            assertEquals("short", data.overview.windowTopType)
            assertTrue(data.overview.windowTopGenres.isEmpty())
            assertEquals(75L, data.ranking.single().seconds)
            // 23:59 归属于 3/1 的小时桶 23，00:00 归属于 3/2 的小时桶 0
            val day = data.charts.getValue(WatchStatsMode.DAY)
            assertEquals(45L, day.bars[0].totalSeconds)
            assertEquals(0L, day.bars[23].totalSeconds)
            val previous = data.dayCharts.getValue(LocalDate.of(2025, 3, 1))
            assertEquals(30L, previous.totalSeconds)
            assertEquals(30L, previous.bars[23].totalSeconds)
            assertEquals(0L, previous.bars[0].totalSeconds)

            // 同一瞬间在不同设备时区对应不同自然日（不能写死 Asia/Shanghai）
            val instant = Instant.parse("2025-03-01T16:30:00Z")
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
            assertEquals(LocalDate.of(2025, 3, 2), watchStatsToday(instant))
            assertEquals(ZoneId.of("Asia/Shanghai"), watchStatsZone())
            TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
            assertEquals(LocalDate.of(2025, 3, 1), watchStatsToday(instant))
            // 两端统计页与导出共用设备时区（不能写死 Asia/Shanghai）
            assertEquals(ZoneId.of("America/New_York"), watchStatsZone())
            // 默认参数读取设备当前时区（而非固定时区）
            assertEquals(LocalDate.now(ZoneId.systemDefault()), watchStatsToday())
        } finally {
            TimeZone.setDefault(originalTz)
        }
    }

    @Test
    fun dailySevenDayWindowCrossesMonthAndYearBoundaries() {
        val store = newStore()
        val today = LocalDate.of(2026, 1, 3) // 周六，窗口跨年：2025-12-28 ~ 2026-01-03
        val oldest = LocalDate.of(2025, 12, 28)
        add(store, "oldest", "窗口最早一天", ContentType.AI, 500, oldest.atTime(23, 0))
        add(store, "today", "今天", ContentType.SHORT, 120, today.atTime(0, 0))
        // 今天-7 不在近 7 天每日窗口里，但仍属于 90 天排行窗口
        add(store, "outside-daily", "每天窗口外", ContentType.COMIC, 60, today.minusDays(7).atTime(8, 0))

        val data = buildWatchStatsData(store, today)
        assertEquals(7, data.dayCharts.size)
        assertEquals(listOf(
            LocalDate.of(2025, 12, 28), LocalDate.of(2025, 12, 29), LocalDate.of(2025, 12, 30),
            LocalDate.of(2025, 12, 31), LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 2), today,
        ), data.dayCharts.keys.toList())
        assertFalse(data.dayCharts.containsKey(today.minusDays(7)))
        val first = data.dayCharts.getValue(oldest)
        assertEquals(500L, first.totalSeconds)
        assertEquals("12月28日", first.periodLabel)
        assertEquals(500L, first.bars[23].byType["ai"])
        assertEquals(listOf("AI剧"), first.legend.map { it.label })
        val last = data.dayCharts.getValue(today)
        assertEquals("今日", last.periodLabel)
        assertEquals(120L, last.totalSeconds)
        assertEquals(120L, last.bars[0].byType["short"])
        // 每天窗口外但仍在 90 天内的剧仍进入排行
        assertEquals(
            listOf("oldest", "today", "outside-daily"),
            data.ranking.map { it.seriesId },
        )
    }

    @Test
    fun weekNoteOnlyWhenWeekIsComplete() {
        val store = newStore()
        // 2026-04-15 周三：未结束
        val wednesday = buildWatchStatsData(store, LocalDate.of(2026, 4, 15))
        val weekNote = wednesday.charts.getValue(WatchStatsMode.WEEK).note
        assertNotNull(weekNote)
        assertTrue(weekNote!!.contains("本周尚未结束"))
        assertTrue(weekNote.contains("3 天"))
        // 2026-04-19 周日：完整自然周，无需未结束提示
        val sunday = buildWatchStatsData(store, LocalDate.of(2026, 4, 19))
        assertNull(sunday.charts.getValue(WatchStatsMode.WEEK).note)
        // 周一：仅统计今天 1 天
        val monday = buildWatchStatsData(store, LocalDate.of(2026, 4, 13))
        assertTrue(monday.charts.getValue(WatchStatsMode.WEEK).note!!.contains("1 天"))
    }

    @Test
    fun axisScaleIsDynamicAndChartCoordinatesLineUp() {
        // 峰值 5400s：目标 6210s，步长 1800s，满格 7200s（留 >15% 余量，不贴顶）
        assertEquals(1800L, watchStatsAxisStep(5400L))
        val max = watchStatsAxisMax(5400L)
        assertEquals(7200L, max)
        assertTrue(max * 100L >= 5400L * 115L)
        val ticks = watchStatsAxisTicks(max)
        assertEquals(listOf(7200L, 5400L, 3600L, 1800L, 0L), ticks)
        assertEquals(5, ticks.size)
        assertEquals(
            listOf("2小时", "1小时30分", "1小时", "30分钟", "0"),
            ticks.map { formatChartAxisDuration(it) },
        )
        // 小峰值：45s → 步长 15s，满格 60s
        assertEquals(15L, watchStatsAxisStep(45L))
        assertEquals(60L, watchStatsAxisMax(45L))
        assertEquals(
            listOf("1分钟", "45秒", "30秒", "15秒", "0"),
            watchStatsAxisTicks(60L).map { formatChartAxisDuration(it) },
        )
        // 空数据也有合法占位刻度，所有档位随峰值单调递增
        assertTrue(watchStatsAxisMax(0L) > 0L)
        assertTrue(watchStatsAxisMax(10L) <= watchStatsAxisMax(3600L))
        assertTrue(watchStatsAxisMax(3600L) <= watchStatsAxisMax(36000L))
        assertTrue(watchStatsAxisMax(36000L) <= watchStatsAxisMax(3_600_000L))

        // 横轴刻度是整点时刻（0时/6时/12时/18时/24时）：落在 0..24 的槽边界上，
        // 0 贴左缘、24 贴右缘，相邻刻度间距严格等于 1/4 图宽。
        val w = 240f
        val hours = listOf(0, 6, 12, 18, 24)
        assertEquals(listOf(0f, 60f, 120f, 180f, 240f), hours.map { watchStatsHourLabelX(it, w) })
        hours.zipWithNext().forEach { (a, b) ->
            assertEquals(
                "相邻刻度间距应严格相等",
                w / 4f,
                watchStatsHourLabelX(b, w) - watchStatsHourLabelX(a, w),
                0.001f,
            )
        }
        // 6/12/18 时落在对应两根小时柱的接缝上（槽边界 = 柱中心 ± 半格）
        listOf(6, 12, 18).forEach { hour ->
            assertEquals(
                "第 $hour 时刻度应落在相邻小时柱的接缝",
                watchStatsBarSlotLeft(hour, 24, w),
                watchStatsHourLabelX(hour, w),
                0.001f,
            )
        }
        assertEquals(0f, watchStatsBarSlotLeft(0, 24, w))
        assertEquals(10f, watchStatsBarSlotLeft(1, 24, w))
        assertEquals(240f, watchStatsBarSlotLeft(24, 24, w))
        assertEquals(5f, watchStatsBarCenterX(0, 24, w))
        assertEquals(235f, watchStatsBarCenterX(23, 24, w))
        // 每周/每月：7 个或 N 个月份标签同样以柱中心为锚点
        assertEquals(w * 0.5f / 7f, watchStatsBarCenterX(0, 7, w), 0.001f)
        assertEquals(w * 6.5f / 7f, watchStatsBarCenterX(6, 7, w), 0.001f)

        // 纵轴五档刻度位置等分绘图区，顶=plotTop，底=plotTop+plotHeight
        val top = 10f
        val plotH = 140f
        assertEquals(top, watchStatsAxisY(0, top, plotH))
        assertEquals(top + plotH / 4f, watchStatsAxisY(1, top, plotH))
        assertEquals(top + plotH / 2f, watchStatsAxisY(2, top, plotH))
        assertEquals(top + plotH * 3f / 4f, watchStatsAxisY(3, top, plotH))
        assertEquals(top + plotH, watchStatsAxisY(4, top, plotH))
    }

    @Test
    fun emptyDataIsSafeAndShowsZeros() {
        val store = newStore()
        val today = LocalDate.of(2026, 4, 15)
        val data = buildWatchStatsData(store, today)
        assertEquals(0L, data.overview.todaySeconds)
        assertEquals(0L, data.overview.weekSeconds)
        assertEquals(0, data.overview.windowSeriesCount)
        assertEquals("", data.overview.windowTopType)
        assertTrue(data.overview.windowTopGenres.isEmpty())
        assertTrue(data.ranking.isEmpty())
        assertEquals(7, data.dayCharts.size)
        data.charts.values.forEach { chart ->
            assertTrue(chart.bars.isNotEmpty())
            assertTrue(chart.legend.isEmpty())
            assertEquals(0L, chart.totalSeconds)
            assertTrue(chart.maxSeconds > 0L)
            assertEquals(5, chart.yTicks.size)
            assertEquals(chart.maxSeconds, chart.yTicks.first())
            assertEquals(0L, chart.yTicks.last())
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
        assertTrue(data.overview.windowTopGenres.isEmpty())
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
        // 昨天无记录的小时分布也不伪造（全 0、无提示）
        val yesterday = data.dayCharts.getValue(today.minusDays(1))
        assertTrue(yesterday.bars.all { it.totalSeconds == 0L })
        assertEquals(0L, yesterday.totalSeconds)
        assertNull(yesterday.note)
        // 月度累计与柱状图同样不包含缺失字段的伪造小时分布
        val month = data.charts.getValue(WatchStatsMode.MONTH)
        assertEquals(900L, month.totalSeconds)
        assertEquals(month.totalSeconds, month.bars.sumOf { it.totalSeconds })
    }

    @Test
    fun topTypeAndGenresUseFullNinetyDayWindowAndKeepTwo() {
        val store = newStore()
        val today = LocalDate.of(2026, 4, 15)
        val windowStart = today.minusDays(89)
        // A 真人 3600s：题材 都市/逆袭/甜宠（后两个仅供 Top2 竞争）
        add(store, "A", "剧A", ContentType.SHORT, 3600, today.atTime(10, 0), "真人剧 都市 逆袭 甜宠")
        // B 漫剧 1800s：题材 都市/玄幻
        add(store, "B", "剧B", ContentType.COMIC, 1800, today.atTime(11, 0), "漫剧 都市 玄幻")
        // C AI剧 900s：题材 玄幻/科幻
        add(store, "C", "剧C", ContentType.AI, 900, today.minusDays(1).atTime(12, 0), "AI剧 玄幻 科幻")
        // D 真人窗口第一天 300s：题材 逆袭
        add(store, "D", "剧D", ContentType.SHORT, 300, windowStart.atTime(9, 0), "真人剧 逆袭")
        // F 窗口外：题材 悬疑 不应进入 90 天合计
        add(store, "F", "剧F", ContentType.COMIC, 9999, today.minusDays(90).atTime(9, 0), "漫剧 悬疑")

        val data = buildWatchStatsData(store, today)
        // 剧种：真人 3900 > 漫剧 1800 > AI 900；窗口外 F 不计
        assertEquals("short", data.overview.windowTopType)
        // 题材按全部 90 天剧的观看秒数分别累计：都市 5400、逆袭 3900、玄幻 2700、甜宠 3600、科幻 900
        // Top2 = 都市、逆袭（全窗口合计，不限最多剧种内）
        assertEquals(listOf("都市", "逆袭"), data.overview.windowTopGenres)
        assertEquals(
            listOf("都市", "逆袭", "甜宠", "玄幻", "科幻"),
            store.rangeGenreTotals(windowStart, today).keys.toList(),
        )

        // 并列固定顺序：秒数相同按题材名升序；剧种并列按真人 > 漫剧 > AI
        val tieStore = newStore()
        add(tieStore, "t1", "并列1", ContentType.COMIC, 600, today.atTime(10, 0), "漫剧 玄幻 悬疑")
        add(tieStore, "t2", "并列2", ContentType.SHORT, 600, today.atTime(11, 0), "真人剧 悬疑 玄幻")
        val tie = buildWatchStatsData(tieStore, today)
        assertEquals("short", tie.overview.windowTopType)
        assertEquals(listOf("悬疑", "玄幻"), tie.overview.windowTopGenres)
    }

    @Test
    fun genreListFiltersCategoryHeatAndKeepsAtMostFive() {
        val s = Series(
            id = "g",
            title = "题材",
            tags = "真人剧 都市 逆袭 甜宠 古装 重生 穿越 红果热度值8965万 2024 AI剧 都市",
        )
        assertEquals(listOf("都市", "逆袭", "甜宠", "古装", "重生"), s.genreList())
        // 空 tags 不产生题材，也不影响既有账本
        assertTrue(series("none", "无题材", ContentType.SHORT).genreList().isEmpty())
    }

    @Test
    fun clearRemovesAllStatsInMemoryAndOnDisk() {
        val store = newStore()
        val today = LocalDate.of(2026, 4, 15)
        val zone = ZoneId.systemDefault()
        val s = series("A", "剧A", ContentType.SHORT)
        store.beginSession(today.atTime(10, 0).atZone(zone).toInstant().toEpochMilli())
        add(store, "A", "剧A", ContentType.SHORT, 3600, today.atTime(10, 0))
        store.settleSession(
            s,
            residualSeconds = 60,
            endAt = today.atTime(11, 0).atZone(zone).toInstant().toEpochMilli(),
            now = today.atTime(11, 0),
        )
        assertEquals(3660L, store.dayTotal(today))
        assertEquals(1, store.rangeSessions(today, today).size)

        store.clear()

        assertEquals(0L, store.dayTotal(today))
        assertEquals(0L, store.rangeTotal(today, today))
        assertTrue(store.rangeEntries(today, today).isEmpty())
        assertTrue(store.rangeSessions(today, today).isEmpty())
        assertTrue(store.dayHourTypeTotals(today).isEmpty())
        assertTrue(store.snapshot().days.isEmpty())
        assertTrue(store.snapshot().hours.isEmpty())
        assertTrue(store.snapshot().genres.isEmpty())
        assertTrue(store.snapshot().sessions.isEmpty())
        val prefs = app.getSharedPreferences("native-watch-time-v1", Context.MODE_PRIVATE)
        assertNull(prefs.getString("watchTime-v1", null))
        assertNull(prefs.getString("watchTime-sessions-v1", null))

        // 重新构造实例：确认磁盘数据已清空，不是只清内存。
        val reopened = WatchTimeStore(app)
        assertEquals(0L, reopened.dayTotal(today))
        assertTrue(reopened.rangeEntries(today.minusDays(89), today).isEmpty())
        assertTrue(reopened.rangeSessions(today.minusDays(89), today).isEmpty())

        // 清空后新的观看仍正常累计，不影响后续统计。
        reopened.addSeconds(s, 120, now = today.atTime(12, 0), flush = true)
        assertEquals(120L, reopened.dayTotal(today))
    }

    @Test
    fun clearDuringActiveSessionRestartsCurrentSessionFromClearPoint() {
        val store = newStore()
        val now = LocalDateTime.now(ZoneId.systemDefault())
        val s = series("live", "在播剧", ContentType.SHORT)
        store.beginSession(now.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli())
        store.addSeconds(s, 100, now = now, flush = true)
        store.clear()

        // 当前会话的内存累计也归零：清空前已计入的片段不会在结算时回灌成流水。
        store.addSeconds(s, 40, now = now, flush = true)
        store.settleSession(s, 5, endAt = now.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(), now = now)

        assertEquals(45L, store.dayTotal(now.toLocalDate()))
        val rows = store.rangeSessions(now.toLocalDate(), now.toLocalDate())
        assertEquals(1, rows.size)
        assertEquals(45L, rows.single().seconds)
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
        // 降序：最后创建的最大；无重复 seriesId
        assertEquals("s${total - 1}", data.ranking.first().seriesId)
        assertEquals("s0", data.ranking.last().seriesId)
        assertEquals(total, data.ranking.map { it.seriesId }.toSet().size)
        assertTrue(data.ranking.zipWithNext().all { (a, b) -> a.seconds >= b.seconds })
        // 排行来自按天账本 rangeEntries，与每次 add 形成的会话流水无关
        assertEquals(data.ranking.size, store.rangeEntries(today.minusDays(89), today).size)
        assertFalse(data.ranking.isEmpty())
        // 同一小时峰值极高时纵轴仍动态扩展并保留顶部余量
        val day = data.charts.getValue(WatchStatsMode.DAY)
        val peak = day.bars.maxOf { it.totalSeconds }
        assertTrue(peak > 0L)
        assertTrue(day.maxSeconds * 100L >= peak * 115L)
        assertTrue(peak * 100L >= day.maxSeconds * 40L)
    }
}
