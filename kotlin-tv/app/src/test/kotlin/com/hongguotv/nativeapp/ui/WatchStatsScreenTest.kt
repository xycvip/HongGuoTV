// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import com.hongguotv.core.BackupProgress
import com.hongguotv.core.ContentType
import com.hongguotv.core.Series
import com.hongguotv.nativeapp.WatchTimeStore
import com.hongguotv.nativeapp.ui.data.LibraryState
import com.hongguotv.nativeapp.ui.screens.FavoriteFilter
import com.hongguotv.nativeapp.ui.screens.LibraryScreen
import com.hongguotv.nativeapp.ui.screens.LibraryScreenState
import com.hongguotv.nativeapp.ui.screens.LibraryTab
import com.hongguotv.nativeapp.ui.screens.WatchStatsMode
import com.hongguotv.nativeapp.ui.screens.WatchStatsRankFilter
import com.hongguotv.nativeapp.ui.screens.WatchStatsScreen
import com.hongguotv.nativeapp.ui.screens.WatchStatsUiState
import com.hongguotv.nativeapp.ui.screens.buildWatchStatsData
import com.hongguotv.nativeapp.ui.screens.formatChartAxisDuration
import com.hongguotv.nativeapp.ui.screens.formatMetricDuration
import com.hongguotv.nativeapp.ui.screens.formatWatchDuration
import com.hongguotv.nativeapp.ui.screens.rememberLibraryScreenState
import com.hongguotv.nativeapp.ui.screens.rememberWatchStatsUiState
import com.hongguotv.nativeapp.ui.theme.HongguoTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import kotlin.math.abs

/**
 * 电视端观看统计页面与追剧页集成回归：
 *  - 顶部四指标固定尺寸/统一字号、相同时长格式；
 *  - 每天/每周/每月切换与近 90 天月度分布口径；
 *  - 每日近 7 天日期切换、星期/日期显示、回到今天、边界禁用；
 *  - 图例三类颜色标签、动态五档纵轴与横轴时间标签；
 *  - 进入统计页优先聚焦顶部返回按钮且不触发页面下移；
 *  - 剧种筛选、点击剧目回调、加载失败重试、空数据与旧数据提示；
 *  - 追剧页入口位于「我的预约」后并保持原分区/筛选/滚动/焦点；
 *  - 统计页进入作品详情再返回后，统计页与追剧页状态均保持。
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1280dp-h720dp-mdpi")
class WatchStatsScreenTest {

    @get:Rule
    val compose = createAndroidComposeRule<PreviewActivity>()

    private val app get() = RuntimeEnvironment.getApplication()

    private fun newStore(): WatchTimeStore {
        app.getSharedPreferences("native-watch-time-v1", Context.MODE_PRIVATE).edit().clear().commit()
        return WatchTimeStore(app)
    }

    private fun series(id: String, title: String, type: ContentType = ContentType.SHORT, tags: String = "") =
        Series(id = id, title = title, cover = "", contentType = type, tags = tags)

    private fun populateTodayData(store: WatchTimeStore): LocalDate {
        val today = LocalDate.now(ZoneId.systemDefault())
        fun add(
            id: String,
            title: String,
            type: ContentType,
            seconds: Long,
            day: LocalDate,
            hour: Int,
            tags: String = "",
        ) {
            store.addSeconds(
                series(id, title, type, tags),
                seconds,
                now = day.atTime(hour, 0),
                flush = true,
            )
        }
        add("real-today", "今日真人", ContentType.SHORT, 3600, today, 10, "真人剧 都市 逆袭")
        add("comic-today", "今日漫剧", ContentType.COMIC, 1800, today, 15, "漫剧 都市 玄幻")
        add("real-yesterday", "昨日真人", ContentType.SHORT, 1800, today.minusDays(1), 20, "真人剧 都市")
        add("ai-yesterday", "昨日AI", ContentType.AI, 900, today.minusDays(1), 21, "AI剧 玄幻")
        add("real-10d", "十日剧", ContentType.SHORT, 600, today.minusDays(10), 9)
        add("real-89d", "八十九日剧", ContentType.SHORT, 300, today.minusDays(89), 8)
        // 窗口外（今天-90）：不应进入 90 天口径
        add("real-90d", "九十日剧", ContentType.SHORT, 999, today.minusDays(90), 8, "真人剧 悬疑")
        return today
    }

    private fun collectFocused(node: SemanticsNode, out: MutableList<String>) {
        if (node.config.getOrNull(SemanticsProperties.Focused) == true) {
            val text = node.config.getOrNull(SemanticsProperties.Text)
                ?.joinToString("|") { it.text }.orEmpty()
            out.add(text)
        }
        node.children.forEach { collectFocused(it, out) }
    }

    private fun focusedTexts(): List<String> {
        compose.waitForIdle()
        val out = mutableListOf<String>()
        compose.onAllNodes(isRoot()).fetchSemanticsNodes().forEach { collectFocused(it, out) }
        return out
    }

    private fun waitUntilFocused(label: String) {
        compose.waitUntil(timeoutMillis = 5_000) {
            runCatching {
                compose.onNodeWithText(label).assertIsFocused()
                true
            }.getOrDefault(false)
        }
    }

    private fun assertTextExists(text: String) {
        assertTrue(
            "应存在文本「$text」",
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty(),
        )
    }

    private fun assertTextAbsent(text: String) {
        assertTrue(
            "不应存在文本「$text」",
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isEmpty(),
        )
    }

    private fun assertTextContains(part: String) {
        assertTrue(
            "应存在包含「$part」的文本",
            compose.onAllNodesWithText(part, substring = true).fetchSemanticsNodes().isNotEmpty(),
        )
    }

    private fun waitForTrend() {
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText("观看趋势").fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun weekdayLabel(date: LocalDate): String = when (date.dayOfWeek) {
        DayOfWeek.MONDAY -> "周一"
        DayOfWeek.TUESDAY -> "周二"
        DayOfWeek.WEDNESDAY -> "周三"
        DayOfWeek.THURSDAY -> "周四"
        DayOfWeek.FRIDAY -> "周五"
        DayOfWeek.SATURDAY -> "周六"
        DayOfWeek.SUNDAY -> "周日"
    }

    private fun dateHeading(date: LocalDate, today: LocalDate): String {
        val base = "${date.monthValue}月${date.dayOfMonth}日 ${weekdayLabel(date)}"
        return if (date == today) "今天 · $base" else base
    }

    @Test
    fun screenShowsMetricsModesFiltersAndOpensSeries() {
        val store = newStore()
        val today = populateTodayData(store)
        val data = buildWatchStatsData(store, today)
        var backCalls = 0
        var picked: Series? = null
        compose.setContent {
            HongguoTheme {
                WatchStatsScreen(
                    store = store,
                    onBack = { backCalls++ },
                    onOpenSeries = { picked = it },
                )
            }
        }
        compose.waitForIdle()
        waitForTrend()

        // 顶部四项指标（时长使用紧凑格式）
        assertTextExists("今日观看时长")
        assertTextExists("本周观看时长")
        assertTextExists("近90天观看剧数")
        assertTextExists("近90天最常看类型")
        assertTextExists(formatMetricDuration(data.overview.todaySeconds))
        assertTextExists(formatMetricDuration(data.overview.weekSeconds))
        assertTextExists("${data.overview.windowSeriesCount} 部")
        assertEquals("short", data.overview.windowTopType)
        assertEquals(listOf("都市", "逆袭"), data.overview.windowTopGenres)
        // 第 4 张卡：类型与题材合并为一行「真人剧 · 都市/逆袭」，不再拆两行
        assertTextExists("真人剧 · 都市/逆袭")
        assertTextAbsent("都市 · 逆袭")
        assertTextAbsent("近90天观看天数")
        assertEquals("1小时30分钟", formatMetricDuration(data.overview.todaySeconds))

        // 每天：24 小时分布 + 动态五档纵轴 + 三类图例
        val dayChart = data.charts.getValue(WatchStatsMode.DAY)
        assertTextExists("今日观看时长 1小时30分钟")
        dayChart.xLabels.forEach { assertTextExists(it) }
        dayChart.yTicks.map { formatChartAxisDuration(it) }.forEach { assertTextExists(it) }
        assertTextExists("真人剧 1小时")
        assertTextExists("漫剧 30分钟")
        assertTextExists("AI剧 0分钟")

        // 每周：周一至周日趋势
        val weekChart = data.charts.getValue(WatchStatsMode.WEEK)
        compose.onNodeWithText("每周").performClick()
        compose.waitForIdle()
        assertTextExists("周一")
        assertTextExists("周日")
        assertTextExists("本周观看时长 ${formatWatchDuration(weekChart.totalSeconds)}")
        weekChart.yTicks.map { formatChartAxisDuration(it) }.forEach { assertTextExists(it) }
        if (weekChart.note != null) assertTextExists(weekChart.note!!)

        // 每月：统一为「近90天月度分布」，累计与柱状图同窗口
        val monthChart = data.charts.getValue(WatchStatsMode.MONTH)
        compose.onNodeWithText("每月").performClick()
        compose.waitForIdle()
        assertTextExists("近90天月度分布 · 累计 ${formatWatchDuration(monthChart.totalSeconds)}")
        monthChart.xLabels.forEach { assertTextExists(it) }
        monthChart.yTicks.map { formatChartAxisDuration(it) }.forEach { assertTextExists(it) }
        assertTextExists(monthChart.note!!)

        // 剧种筛选与排行：排行位于页面下方，按需滚动；排行跟随上方周期——
        // 先切回「每天」（今日），排行只含今日观看的两部剧，不再是固定的近 90 天全部 6 部
        val grid = compose.onNodeWithTag("watch-stats-grid")
        grid.performScrollToNode(hasText("观看趋势"))
        compose.waitForIdle()
        compose.onNodeWithText("每天").performClick()
        compose.waitForIdle()
        grid.performScrollToNode(hasText("观看排行"))
        compose.waitForIdle()
        assertTextExists("今日 · 按观看时长降序 · 共 2 部")
        grid.performScrollToNode(hasText("今日漫剧"))
        compose.waitForIdle()
        assertTextExists("今日漫剧")
        assertTextExists("漫剧 · 30分钟")
        // 昨日与更早的剧不属于今日排行
        assertTextAbsent("昨日AI")

        compose.onNodeWithText("漫剧").performClick()
        compose.waitForIdle()
        assertTextExists("今日 · 按观看时长降序 · 共 1 部")
        grid.performScrollToNode(hasText("今日漫剧"))
        compose.waitForIdle()
        assertTextExists("今日漫剧")
        assertTextExists("漫剧 · 30分钟")
        assertTextAbsent("今日真人")
        assertTextAbsent("昨日AI")

        grid.performScrollToNode(hasText("AI剧"))
        compose.waitForIdle()
        compose.onNodeWithText("AI剧").performClick()
        compose.waitForIdle()
        // 今日没有 AI 剧记录：区分「该周期无记录」的空态，而不是伪造其它日期
        assertTextExists("今日 · 按观看时长降序 · 共 0 部")
        assertTextExists("这个筛选下没有观看记录")
        assertTextAbsent("昨日AI")

        grid.performScrollToNode(hasText("全部"))
        compose.waitForIdle()
        compose.onNodeWithText("全部").performClick()
        compose.waitForIdle()
        assertTextExists("今日 · 按观看时长降序 · 共 2 部")
        grid.performScrollToNode(hasText("今日漫剧"))
        compose.waitForIdle()
        assertTextExists("今日真人")
        assertTextExists("今日漫剧")
        // 窗口外的剧不进入排行
        assertTextAbsent("九十日剧")

        // 点击剧目进入详情回调
        compose.onNodeWithText("今日漫剧").performClick()
        compose.waitForIdle()
        assertNotNull(picked)
        assertEquals("comic-today", picked!!.id)
        assertEquals("今日漫剧", picked!!.title)
        assertEquals(ContentType.COMIC, picked!!.contentType)

        // 滚动到底部可看到统计窗口说明（明确为近 90 天，而非终身累计）
        grid.performScrollToNode(hasText("统计范围", substring = true))
        compose.waitForIdle()
        assertTextContains("统计范围")

        // 返回键关闭统计页
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertEquals(1, backCalls)
    }

    @Test
    fun rankingFollowsDailyWeeklyMonthlyPeriod() {
        // 固定「今天」2027-01-12（周二）：本周一 = 1 月 11 日；本月 1 日属本月但不在本周。
        val today = LocalDate.of(2027, 1, 12)
        val store = newStore()
        fun add(id: String, title: String, type: ContentType, seconds: Long, date: LocalDate) {
            store.addSeconds(series(id, title, type), seconds, now = date.atTime(10, 0), flush = true)
        }
        add("rank-today", "排行今日剧", ContentType.SHORT, 3600, today)
        add("rank-yesterday", "排行昨日剧", ContentType.COMIC, 1800, LocalDate.of(2027, 1, 11))
        add("rank-early", "排行月初剧", ContentType.AI, 900, LocalDate.of(2027, 1, 3))
        add("rank-lastmonth", "排行上月剧", ContentType.SHORT, 600, LocalDate.of(2026, 12, 20))

        compose.setContent {
            HongguoTheme {
                WatchStatsScreen(
                    store = store,
                    onBack = {},
                    onOpenSeries = {},
                    dataLoader = { s -> buildWatchStatsData(s, today) },
                )
            }
        }
        waitForTrend()
        val grid = compose.onNodeWithTag("watch-stats-grid")

        // 每天（今日）：近 90 天共 4 部剧，但排行区只列今日 1 部
        assertTextExists("4 部")
        grid.performScrollToNode(hasText("观看排行"))
        compose.waitForIdle()
        assertTextExists("今日 · 按观看时长降序 · 共 1 部")
        grid.performScrollToNode(hasText("排行今日剧"))
        compose.waitForIdle()
        assertTextExists("排行今日剧")
        assertTextAbsent("排行昨日剧")
        assertTextAbsent("排行月初剧")
        assertTextAbsent("排行上月剧")

        // 每天切到前一天：排行跟随所选日期（1 月 11 日仅昨日剧）
        grid.performScrollToNode(hasText("‹ 前一天"))
        compose.waitForIdle()
        compose.onNodeWithText("‹ 前一天").performClick()
        compose.waitForIdle()
        grid.performScrollToNode(hasText("观看排行"))
        compose.waitForIdle()
        assertTextExists("1月11日 · 按观看时长降序 · 共 1 部")
        grid.performScrollToNode(hasText("排行昨日剧"))
        compose.waitForIdle()
        assertTextExists("排行昨日剧")
        assertTextAbsent("排行今日剧")

        // 每周：本周一（1 月 11 日）至今天（1 月 12 日）→ 今日剧 + 昨日剧
        grid.performScrollToNode(hasText("观看趋势"))
        compose.waitForIdle()
        compose.onNodeWithText("每周").performClick()
        compose.waitForIdle()
        grid.performScrollToNode(hasText("观看排行"))
        compose.waitForIdle()
        assertTextExists("本周（1月11日 ~ 1月12日） · 按观看时长降序 · 共 2 部")
        grid.performScrollToNode(hasText("排行昨日剧"))
        compose.waitForIdle()
        assertTextExists("排行今日剧")
        assertTextExists("排行昨日剧")
        assertTextAbsent("排行月初剧")
        assertTextAbsent("排行上月剧")

        // 每月：本月 1 日至今天 → 含月初 1 月 3 日的剧，不含 90 天窗口内的上月剧
        grid.performScrollToNode(hasText("观看趋势"))
        compose.waitForIdle()
        compose.onNodeWithText("每月").performClick()
        compose.waitForIdle()
        grid.performScrollToNode(hasText("观看排行"))
        compose.waitForIdle()
        assertTextExists("本月（1月1日 ~ 1月12日） · 按观看时长降序 · 共 3 部")
        grid.performScrollToNode(hasText("排行月初剧"))
        compose.waitForIdle()
        assertTextExists("排行今日剧")
        assertTextExists("排行昨日剧")
        assertTextExists("排行月初剧")
        assertTextAbsent("排行上月剧")
    }

    @Test
    fun initialFocusIsTopBackButtonAndPageDoesNotMove() {
        val store = newStore()
        populateTodayData(store)
        lateinit var uiState: WatchStatsUiState
        compose.setContent {
            HongguoTheme {
                val state = rememberWatchStatsUiState()
                SideEffect { uiState = state }
                WatchStatsScreen(
                    store = store,
                    onBack = {},
                    onOpenSeries = {},
                    state = state,
                )
            }
        }
        waitForTrend()
        // 进入统计页优先聚焦顶部返回按钮，不主动请求趋势卡片内部焦点
        waitUntilFocused("返回")
        compose.waitForIdle()
        assertEquals(0, uiState.gridState.firstVisibleItemIndex)
        assertEquals(0, uiState.gridState.firstVisibleItemScrollOffset)
        val focused = focusedTexts()
        assertTrue("初始焦点应为返回按钮，实际=$focused", focused.any { it == "返回" })
        assertTrue("不得自动聚焦趋势卡片内部，实际=$focused", focused.none { it == "每天" })
        // 顶部返回按钮和趋势卡片标题都在首屏可视区
        val backBounds = compose.onNodeWithText("返回").fetchSemanticsNode().boundsInRoot
        val trendBounds = compose.onNodeWithText("观看趋势").fetchSemanticsNode().boundsInRoot
        assertTrue("返回按钮应在首屏，bounds=$backBounds", backBounds.top >= 0f)
        assertTrue("观看趋势不应被初始焦点推到屏外，bounds=$trendBounds", trendBounds.top >= backBounds.top)

        // 从返回按钮按「下」能进入统计页内部控件
        compose.onNodeWithText("返回").performKeyInput { pressKey(Key.DirectionDown) }
        compose.waitForIdle()
        val afterDown = focusedTexts()
        assertTrue("按下方向键后应有统计页内控件获焦", afterDown.isNotEmpty())
        assertTrue("焦点不应漏到追剧页，实际=$afterDown", afterDown.none { it == "观看统计" })

        // 趋势周期切换：方向键左右移动焦点，确认键切换
        compose.onNodeWithText("每天").requestFocus()
        waitUntilFocused("每天")
        compose.onNodeWithText("每天").performKeyInput { pressKey(Key.DirectionRight) }
        waitUntilFocused("每周")
        compose.onNodeWithText("每周").performKeyInput { pressKey(Key.DirectionLeft) }
        waitUntilFocused("每天")
        compose.onNodeWithText("每天").performKeyInput { pressKey(Key.DirectionRight) }
        waitUntilFocused("每周")
        compose.onNodeWithText("每周").performKeyInput { pressKey(Key.DirectionCenter) }
        compose.waitForIdle()
        assertTextExists("周一")
        assertTextExists("周日")
    }

    @Test
    fun dailyDateSwitchUpdatesChartAndRespectsSevenDayBoundary() {
        val store = newStore()
        val today = populateTodayData(store)
        val oldest = today.minusDays(6)
        store.addSeconds(
            series("oldest", "最早一天", ContentType.AI),
            600,
            now = oldest.atTime(23, 0),
            flush = true,
        )
        val data = buildWatchStatsData(store, today)
        compose.setContent {
            HongguoTheme {
                WatchStatsScreen(store = store, onBack = {}, onOpenSeries = {})
            }
        }
        waitForTrend()

        // 默认今天：显示日期与星期，统计今天数据
        assertTextExists(dateHeading(today, today))
        assertTextExists("今日观看时长 1小时30分钟")
        assertTextExists("真人剧 1小时")
        assertTextExists("漫剧 30分钟")

        // 前一天：日期、图表、总时长、类型分布同步更新为昨天
        val yesterday = today.minusDays(1)
        compose.onNodeWithText("‹ 前一天").performClick()
        compose.waitForIdle()
        assertTextExists(dateHeading(yesterday, today))
        assertTextExists("${yesterday.monthValue}月${yesterday.dayOfMonth}日观看时长 45分钟")
        assertTextExists("真人剧 30分钟")
        assertTextExists("AI剧 15分钟")
        assertTextExists("漫剧 0分钟")
        data.dayCharts.getValue(yesterday).yTicks
            .map { formatChartAxisDuration(it) }
            .forEach { assertTextExists(it) }

        // 回到今天入口
        compose.onNodeWithText("回到今天").performClick()
        compose.waitForIdle()
        assertTextExists(dateHeading(today, today))
        assertTextExists("今日观看时长 1小时30分钟")

        // 连续切到近 7 天最早一天（今天-6），柱状图/总时长/图例同步为当天
        repeat(6) {
            compose.onNodeWithText("‹ 前一天").performClick()
            compose.waitForIdle()
        }
        assertTextExists(dateHeading(oldest, today))
        assertTextExists("${oldest.monthValue}月${oldest.dayOfMonth}日观看时长 10分钟")
        assertTextExists("AI剧 10分钟")
        assertTextExists("真人剧 0分钟")
        // 边界按钮保持可聚焦（禁用态）：点击不生效，且不会把当前焦点丢掉
        compose.onNodeWithText("‹ 前一天").requestFocus()
        waitUntilFocused("‹ 前一天")
        compose.onNodeWithText("‹ 前一天").performClick()
        compose.waitForIdle()
        assertTextExists(dateHeading(oldest, today))
        compose.onNodeWithText("‹ 前一天").assertIsFocused()

        // 后一天可返回，最后再回到今天
        compose.onNodeWithText("后一天 ›").performClick()
        compose.waitForIdle()
        assertTextExists(dateHeading(oldest.plusDays(1), today))
        compose.onNodeWithText("回到今天").performClick()
        compose.waitForIdle()
        assertTextExists(dateHeading(today, today))
        assertTextExists("今日观看时长 1小时30分钟")
    }

    @Test
    fun dateButtonsKeepFocusAfterTurningDisabled() {
        val store = newStore()
        val today = populateTodayData(store)
        val oldest = today.minusDays(6)
        compose.setContent {
            HongguoTheme {
                WatchStatsScreen(store = store, onBack = {}, onOpenSeries = {})
            }
        }
        waitForTrend()

        // 焦点落在「前一天」，连续确认走到最早一天：最后一次点击使按钮变禁用，焦点必须仍在按钮上
        compose.onNodeWithText("‹ 前一天").requestFocus()
        waitUntilFocused("‹ 前一天")
        repeat(6) {
            compose.onNodeWithText("‹ 前一天").performKeyInput { pressKey(Key.DirectionCenter) }
            compose.waitForIdle()
        }
        assertTextExists(dateHeading(oldest, today))
        compose.onNodeWithText("‹ 前一天").assertIsFocused()

        // 禁用态再按确认仍无动作，焦点不丢失
        compose.onNodeWithText("‹ 前一天").performKeyInput { pressKey(Key.DirectionCenter) }
        compose.waitForIdle()
        assertTextExists(dateHeading(oldest, today))
        compose.onNodeWithText("‹ 前一天").assertIsFocused()

        // 方向键在三个日期按钮间正常移动（含禁用按钮，不会跳出日期行）
        compose.onNodeWithText("‹ 前一天").performKeyInput { pressKey(Key.DirectionRight) }
        waitUntilFocused("后一天 ›")
        compose.onNodeWithText("后一天 ›").performKeyInput { pressKey(Key.DirectionRight) }
        waitUntilFocused("回到今天")

        // 点「回到今天」后按钮变禁用，但焦点仍停在它上面，再按确认不丢焦
        compose.onNodeWithText("回到今天").performKeyInput { pressKey(Key.DirectionCenter) }
        compose.waitForIdle()
        assertTextExists(dateHeading(today, today))
        compose.onNodeWithText("回到今天").assertIsFocused()
        compose.onNodeWithText("回到今天").performKeyInput { pressKey(Key.DirectionCenter) }
        compose.waitForIdle()
        assertTextExists(dateHeading(today, today))
        compose.onNodeWithText("回到今天").assertIsFocused()

        // 从禁用按钮继续按左键能回到其它日期按钮，焦点始终可寻
        compose.onNodeWithText("回到今天").performKeyInput { pressKey(Key.DirectionLeft) }
        waitUntilFocused("后一天 ›")
        compose.onNodeWithText("后一天 ›").performKeyInput { pressKey(Key.DirectionLeft) }
        waitUntilFocused("‹ 前一天")
    }

    @Test
    fun dailyAxisLabelsSitOnHourBoundaries() {
        val store = newStore()
        populateTodayData(store)
        compose.setContent {
            HongguoTheme {
                WatchStatsScreen(store = store, onBack = {}, onOpenSeries = {})
            }
        }
        waitForTrend()
        val axis = compose.onNodeWithTag("watch-stats-x-axis").fetchSemanticsNode().boundsInRoot
        // 刻度是整点时刻：0时 左对齐贴左缘、24时 右对齐贴右缘，6/12/18时 中心落在槽边界。
        val first = compose.onNodeWithText("0时").fetchSemanticsNode().boundsInRoot
        assertEquals("0时 应左对齐贴绘图区左缘", axis.left, first.left, 1.5f)
        val last = compose.onNodeWithText("24时").fetchSemanticsNode().boundsInRoot
        assertEquals("24时 应右对齐贴绘图区右缘", axis.right, last.right, 1.5f)
        val boundaries = listOf(6, 12, 18).map { hour ->
            val label = compose.onNodeWithText("${hour}时").fetchSemanticsNode().boundsInRoot
            val expected = axis.left + axis.width * hour / 24f
            assertEquals("${hour}时 应对齐对应整点时刻", expected, label.center.x, 1.5f)
            label.center.x
        }
        // 中间刻度两两间距相等（相邻 6 小时 = 1/4 图宽）
        assertEquals(boundaries[1] - boundaries[0], boundaries[2] - boundaries[1], 1.5f)
    }

    @Test
    fun metricCardsKeepFixedSizeAndReloadShowsFreshData() {
        val store = newStore()
        val today = LocalDate.now(ZoneId.systemDefault())
        store.addSeconds(series("small", "小剧", ContentType.SHORT), 37, now = today.atTime(10, 0), flush = true)
        val refreshKey = mutableIntStateOf(0)
        compose.setContent {
            HongguoTheme {
                WatchStatsScreen(
                    store = store,
                    onBack = {},
                    onOpenSeries = {},
                    refreshKey = refreshKey.intValue,
                )
            }
        }
        waitForTrend()
        val cardsBefore = compose.onAllNodesWithTag("watch-stat-metric")
            .fetchSemanticsNodes().map { it.boundsInRoot }
        assertEquals(4, cardsBefore.size)
        assertTrue(
            "四张指标卡片应等宽等高",
            cardsBefore.all {
                abs(it.width - cardsBefore[0].width) < 0.5f &&
                    abs(it.height - cardsBefore[0].height) < 0.5f
            },
        )
        // 统一数值字号：短数值与计数数值单行高度一致
        val smallValueHeight = compose.onAllNodesWithText("37秒")[0].fetchSemanticsNode().boundsInRoot.height
        val countValueHeight = compose.onNodeWithText("1 部").fetchSemanticsNode().boundsInRoot.height
        assertEquals("指标数值应统一字号与行高", smallValueHeight, countValueHeight, 0.5f)
        val firstCard = cardsBefore.minBy { it.left }
        val smallValueBounds = compose.onAllNodesWithText("37秒")[0].fetchSemanticsNode().boundsInRoot
        assertTrue(
            "数值不得溢出指标卡片，value=$smallValueBounds card=$firstCard",
            smallValueBounds.left >= firstCard.left &&
                smallValueBounds.right <= firstCard.right + 0.5f &&
                smallValueBounds.top >= firstCard.top &&
                smallValueBounds.bottom <= firstCard.bottom + 0.5f,
        )

        // 账本新增超长时长后刷新：卡片尺寸保持不变，数值使用紧凑格式
        store.addSeconds(
            series("big", "大剧", ContentType.COMIC),
            1_234_567L,
            now = today.atTime(12, 0),
            flush = true,
        )
        compose.runOnUiThread { refreshKey.intValue++ }
        val bigValue = formatMetricDuration(store.dayTotal(today))
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText(bigValue).fetchSemanticsNodes().isNotEmpty()
        }
        val cardsAfter = compose.onAllNodesWithTag("watch-stat-metric")
            .fetchSemanticsNodes().map { it.boundsInRoot }
        assertEquals(4, cardsAfter.size)
        cardsBefore.zip(cardsAfter).forEach { (before, after) ->
            assertEquals("指标卡宽度不得随数值长度变化", before.width, after.width, 0.5f)
            assertEquals("指标卡高度不得随数值长度变化", before.height, after.height, 0.5f)
            assertEquals("指标卡位置不得随数值长度变化", before.left, after.left, 0.5f)
            assertEquals("指标卡位置不得随数值长度变化", before.top, after.top, 0.5f)
        }
        assertTextExists(bigValue)
        assertTextExists("2 部")
        // 新增的大额漫剧时长让近90天最多剧种变为漫剧；4 号卡仍保持四卡等高
        assertEquals("comic", buildWatchStatsData(store, today).overview.windowTopType)
        assertTextExists("近90天最常看类型")
    }

    @Test
    fun loadFailureShowsErrorAndRetryRecovers() {
        val store = newStore()
        populateTodayData(store)
        var fail = true
        compose.setContent {
            HongguoTheme {
                WatchStatsScreen(
                    store = store,
                    onBack = {},
                    onOpenSeries = {},
                    dataLoader = { s ->
                        if (fail) error("模拟读取失败") else buildWatchStatsData(s)
                    },
                )
            }
        }
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText("观看统计加载失败").fetchSemanticsNodes().isNotEmpty()
        }
        assertTextExists("观看统计加载失败")
        assertTextExists("重试")
        waitUntilFocused("返回")

        fail = false
        compose.onNodeWithText("重试").performClick()
        compose.waitForIdle()
        waitForTrend()
        assertTextExists("今日观看时长")
        assertTextAbsent("观看统计加载失败")
    }

    @Test
    fun emptyAndLegacyDataRenderWithoutCrash() {
        // 空数据：友好空状态，明确说明播放后自动累计
        val emptyStore = newStore()
        compose.setContent {
            HongguoTheme {
                WatchStatsScreen(store = emptyStore, onBack = {}, onOpenSeries = {})
            }
        }
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText("还没有观看记录").fetchSemanticsNodes().isNotEmpty()
        }
        assertTextContains("播放任意剧集后，本机观看时长会自动累计")
        assertTextExists("0分钟")
        assertTextAbsent("观看趋势")
    }

    @Test
    fun legacyDataShowsMissingHourNoteInsteadOfFabricating() {
        val today = LocalDate.now(ZoneId.systemDefault())
        val raw = """{"$today":{"old1":{"s":900,"t":"旧版剧","c":""}}}"""
        app.getSharedPreferences("native-watch-time-v1", Context.MODE_PRIVATE)
            .edit().clear().putString("watchTime-v1", raw).commit()
        val store = WatchTimeStore(app)
        compose.setContent {
            HongguoTheme {
                WatchStatsScreen(store = store, onBack = {}, onOpenSeries = {})
            }
        }
        waitForTrend()
        compose.onNodeWithTag("watch-stats-grid")
            .performScrollToNode(hasText("旧版本记录不含小时分布，仅统计总时长"))
        compose.waitForIdle()
        assertTextExists("旧版本记录不含小时分布，仅统计总时长")
        // 旧数据没有小时分布或新类型：图例按真人剧归类且不伪造其它剧种时长
        assertTextExists("真人剧 15分钟")
        assertTextExists("漫剧 0分钟")
        assertTextExists("AI剧 0分钟")
        // 纵轴仍为五档动态刻度
        assertTextExists("1小时")
        assertTextExists("45分钟")
    }

    private fun libraryState(favorites: List<Series>, history: List<BackupProgress>) = LibraryState(
        favorites = favorites,
        history = history,
        later = emptyList(),
        version = 1,
    )

    private fun historyItems(count: Int): List<BackupProgress> = (0 until count).map { i ->
        BackupProgress(
            series = series("hist-$i", "历史剧$i", ContentType.SHORT),
            episodeId = "ep-$i",
            episodeIndex = 0,
            position = 30_000L,
            duration = 120_000L,
            completed = false,
            updatedAt = 0L,
            episodeCount = 24,
        )
    }

    @Test
    fun libraryStatsEntryMatchesReservationChipAndPreservesState() {
        val store = newStore()
        populateTodayData(store)
        val favorites = listOf(
            series("fav-real", "收藏真人", ContentType.SHORT),
            series("fav-comic-1", "收藏漫剧一", ContentType.COMIC),
            series("fav-comic-2", "收藏漫剧二", ContentType.COMIC),
            series("fav-ai", "收藏AI", ContentType.AI),
        )
        val state = libraryState(favorites, historyItems(40))
        var watchStatsOpen by mutableStateOf(false)
        compose.setContent {
            HongguoTheme {
                Box(Modifier.fillMaxSize()) {
                    LibraryScreen(
                        state = state,
                        onDetail = {},
                        onResume = {},
                        onRemoveHistory = {},
                        onToggleFavorite = {},
                        onRemoveReservation = {},
                        onGoTheater = {},
                        version = state.version,
                        onOpenWatchStats = { watchStatsOpen = true },
                        watchStatsOpen = watchStatsOpen,
                    )
                    if (watchStatsOpen) {
                        WatchStatsScreen(
                            store = store,
                            onBack = { watchStatsOpen = false },
                            onOpenSeries = {},
                        )
                    }
                }
            }
        }
        compose.waitForIdle()

        // 入口位于「我的预约」之后，复用同一 SelectChip：同高、同顶边、紧跟其后
        val reservationBounds = compose.onNodeWithText("我的预约", substring = true)
            .fetchSemanticsNode().boundsInRoot
        val statsBounds = compose.onNodeWithText("观看统计").fetchSemanticsNode().boundsInRoot
        assertTrue(
            "观看统计入口应在我的预约右侧，reservation=$reservationBounds stats=$statsBounds",
            statsBounds.left >= reservationBounds.right - 0.5f,
        )
        assertEquals("入口应与我的预约同高", reservationBounds.height, statsBounds.height, 0.5f)
        assertEquals("入口应与我的预约顶部对齐", reservationBounds.top, statsBounds.top, 0.5f)

        // 切到「我的收藏」并选「漫剧」二级筛选
        compose.onNodeWithText("我的收藏", substring = true).performClick()
        compose.waitForIdle()
        assertTextExists("收藏漫剧一")
        compose.onNodeWithText("漫剧").performClick()
        compose.waitForIdle()
        assertTextExists("收藏漫剧一")
        assertTextAbsent("收藏真人")
        assertTextAbsent("收藏AI")

        // 打开统计页：焦点落在顶部返回按钮，方向键不会漏到底下的追剧页
        compose.onNodeWithText("观看统计").performClick()
        compose.waitForIdle()
        assertTextExists("观看趋势")
        assertTextExists("近90天观看剧数")
        waitUntilFocused("返回")
        compose.onNodeWithText("返回").performKeyInput { pressKey(Key.DirectionUp) }
        compose.waitForIdle()
        val trapped = focusedTexts()
        assertTrue("统计层内应有焦点，实际=$trapped", trapped.isNotEmpty())
        assertTrue("焦点不应漏回追剧页入口，实际=$trapped", trapped.none { it == "观看统计" })
        assertTrue("焦点不应漏到追剧页按钮，实际=$trapped", trapped.none { it == "全选" })

        // 返回关闭统计页：分区/筛选保持，焦点回到「观看统计」入口
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertTextAbsent("观看趋势")
        assertTextExists("收藏漫剧一")
        assertTextAbsent("收藏真人")
        assertTextAbsent("收藏AI")
        waitUntilFocused("观看统计")

        // 滚动位置保持：先回「观看历史」并小幅度滚动，使标题区仍可见
        compose.onNodeWithText("观看历史", substring = true).performClick()
        compose.waitForIdle()
        val before = compose.onNodeWithText("观看统计").fetchSemanticsNode().boundsInRoot
        compose.onAllNodes(androidx.compose.ui.test.hasScrollAction())[0].performSemanticsAction(SemanticsActions.ScrollBy) {
            it(0f, 30f)
        }
        compose.waitForIdle()
        val scrolled = compose.onNodeWithText("观看统计").fetchSemanticsNode().boundsInRoot
        assertTrue("应确实滚动了列表，before=$before after=$scrolled", scrolled.top < before.top)
        compose.onNodeWithText("观看统计").performClick()
        compose.waitForIdle()
        waitForTrend()
        waitUntilFocused("返回")
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        val restored = compose.onNodeWithText("观看统计").fetchSemanticsNode().boundsInRoot
        assertEquals("返回后网格滚动位置应保持", scrolled.top, restored.top, 0.5f)
        waitUntilFocused("观看统计")
    }

    @Test
    fun detailRoundTripKeepsStatsAndLibraryState() {
        val store = newStore()
        populateTodayData(store)
        val favorites = listOf(
            series("fav-real", "收藏真人", ContentType.SHORT),
            series("fav-comic-1", "收藏漫剧一", ContentType.COMIC),
            series("fav-comic-2", "收藏漫剧二", ContentType.COMIC),
            series("fav-ai", "收藏AI", ContentType.AI),
        )
        val state = libraryState(favorites, historyItems(8))
        var statsOpen by mutableStateOf(false)
        var detailOpen by mutableStateOf(false)
        lateinit var statsState: WatchStatsUiState
        lateinit var libraryStateHolder: LibraryScreenState
        compose.setContent {
            HongguoTheme {
                val ls = rememberLibraryScreenState()
                val ss = rememberWatchStatsUiState()
                SideEffect {
                    libraryStateHolder = ls
                    statsState = ss
                }
                Box(Modifier.fillMaxSize()) {
                    if (!detailOpen) {
                        LibraryScreen(
                            state = state,
                            onDetail = {},
                            onResume = {},
                            onRemoveHistory = {},
                            onToggleFavorite = {},
                            onRemoveReservation = {},
                            onGoTheater = {},
                            version = state.version,
                            onOpenWatchStats = {
                                ss.resetForOpen()
                                statsOpen = true
                            },
                            watchStatsOpen = statsOpen,
                            screenState = ls,
                        )
                        if (statsOpen) {
                            WatchStatsScreen(
                                store = store,
                                onBack = { statsOpen = false },
                                onOpenSeries = { detailOpen = true },
                                state = ss,
                            )
                        }
                    } else {
                        // 模拟 Enter 详情路由：统计页与追剧页暂时离开组合，但状态持有者仍在
                        androidx.compose.material3.Text("模拟详情页")
                    }
                }
            }
        }
        compose.waitForIdle()

        // 追剧页：我的收藏 + 漫剧筛选
        compose.onNodeWithText("我的收藏", substring = true).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("漫剧").performClick()
        compose.waitForIdle()
        assertTextExists("收藏漫剧一")

        // 打开统计页，切到「每周」并筛选排行「漫剧」
        compose.onNodeWithText("观看统计").performClick()
        compose.waitForIdle()
        waitForTrend()
        waitUntilFocused("返回")
        compose.onNodeWithText("每周").performClick()
        compose.waitForIdle()
        assertTextExists("周一")
        val grid = compose.onNodeWithTag("watch-stats-grid")
        grid.performScrollToNode(hasText("漫剧"))
        compose.waitForIdle()
        // 追剧页仍在统计覆盖层下方组合，筛选 chip 用网格祖先限定，避免命中底层同名筛选项。
        compose.onNode(hasText("漫剧") and hasAnyAncestor(hasTestTag("watch-stats-grid"))).performClick()
        compose.waitForIdle()
        assertEquals(WatchStatsRankFilter.COMIC, statsState.filter)

        // 滚到排行海报并先让它获焦，再记录滚动位置
        grid.performScrollToNode(hasText("今日漫剧"))
        compose.waitForIdle()
        compose.onNodeWithText("今日漫剧").requestFocus()
        compose.waitForIdle()
        waitUntilFocused("今日漫剧")
        val indexBefore = statsState.gridState.firstVisibleItemIndex
        val offsetBefore = statsState.gridState.firstVisibleItemScrollOffset

        // 点击海报进入详情（统计页与追剧页暂时离开组合）
        compose.onNodeWithText("今日漫剧").performClick()
        compose.waitForIdle()
        assertTextExists("模拟详情页")
        assertTextAbsent("观看趋势")

        // 从详情返回：重新回到统计页，周期/筛选/滚动位置/海报焦点全部恢复
        compose.runOnUiThread { detailOpen = false }
        compose.waitForIdle()
        waitForTrend()
        waitUntilFocused("今日漫剧")
        assertEquals(WatchStatsMode.WEEK, statsState.mode)
        assertEquals(WatchStatsRankFilter.COMIC, statsState.filter)
        assertEquals("详情返回后统计页滚动位置应保持", indexBefore, statsState.gridState.firstVisibleItemIndex)
        assertEquals("详情返回后统计页滚动位置应保持", offsetBefore, statsState.gridState.firstVisibleItemScrollOffset)
        assertTextExists("周一")

        // 关闭统计页：遥控器返回键关闭，追剧页原分区/筛选仍在，焦点回到入口
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertTextAbsent("观看趋势")
        waitUntilFocused("观看统计")
        assertTextExists("收藏漫剧一")
        assertTextAbsent("收藏真人")
        assertEquals(LibraryTab.entries.indexOf(LibraryTab.FAVORITES), libraryStateHolder.tab)
        assertEquals(FavoriteFilter.entries.indexOf(FavoriteFilter.COMIC), libraryStateHolder.favoriteFilter)
    }

    @Test
    fun libraryBatchSelectDeleteStillWorksWithStatsEntry() {
        val store = newStore()
        val favorites = listOf(
            series("fav-real", "收藏真人", ContentType.SHORT),
            series("fav-comic", "收藏漫剧", ContentType.COMIC),
            series("fav-ai", "收藏AI", ContentType.AI),
        )
        val state = libraryState(favorites, historyItems(4))
        val removed = mutableListOf<String>()
        compose.setContent {
            HongguoTheme {
                Box(Modifier.fillMaxSize()) {
                    LibraryScreen(
                        state = state,
                        onDetail = {},
                        onResume = {},
                        onRemoveHistory = {},
                        onToggleFavorite = { removed += it.id },
                        onRemoveReservation = {},
                        onGoTheater = {},
                        version = state.version,
                        onOpenWatchStats = {},
                        watchStatsOpen = false,
                    )
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("我的收藏", substring = true).performClick()
        compose.waitForIdle()
        assertTextExists("观看统计")
        assertTextExists("收藏漫剧")

        // 聚焦海报后按菜单键进入多选模式（原有功能）
        compose.onNodeWithText("收藏漫剧").requestFocus()
        compose.waitForIdle()
        compose.onNodeWithText("收藏漫剧").performKeyInput { pressKey(Key.Menu) }
        compose.waitForIdle()
        assertTextExists("全选")
        assertTextExists("删除 (0)")
        // 统计入口仍在，不破坏多选按钮
        assertTextExists("观看统计")

        // 点击海报勾选；此时不应触发详情
        compose.onNodeWithText("收藏漫剧").performClick()
        compose.waitForIdle()
        assertTextExists("删除 (1)")
        assertTrue(removed.isEmpty())

        // 删除选中项
        compose.onNodeWithText("删除 (1)").performClick()
        compose.waitForIdle()
        assertEquals(listOf("fav-comic"), removed)
        assertTextAbsent("全选")
        assertTextAbsent("删除 (0)")
    }
}
