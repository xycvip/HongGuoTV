// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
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
import com.hongguotv.nativeapp.ui.screens.LibraryScreen
import com.hongguotv.nativeapp.ui.screens.WatchStatsMode
import com.hongguotv.nativeapp.ui.screens.WatchStatsScreen
import com.hongguotv.nativeapp.ui.screens.buildWatchStatsData
import com.hongguotv.nativeapp.ui.screens.formatWatchDuration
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

/**
 * 电视端观看统计页面与追剧页集成回归：
 *  - 顶部四指标、每天/每周/每月切换、剧种筛选、点击剧目回调、返回键；
 *  - 初始焦点与方向键/确认键导航；
 *  - 从追剧页打开统计覆盖层后，分区/二级筛选/滚动位置保持，关闭后焦点回到「观看统计」；
 *  - 原有批量选择与删除功能不受影响。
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

    private fun series(id: String, title: String, type: ContentType = ContentType.SHORT) =
        Series(id = id, title = title, cover = "", contentType = type)

    private fun populateTodayData(store: WatchTimeStore): LocalDate {
        val today = LocalDate.now(ZoneId.systemDefault())
        fun add(id: String, title: String, type: ContentType, seconds: Long, day: LocalDate, hour: Int) {
            store.addSeconds(
                series(id, title, type),
                seconds,
                now = day.atTime(hour, 0),
                flush = true,
            )
        }
        add("real-today", "今日真人", ContentType.SHORT, 3600, today, 10)
        add("comic-today", "今日漫剧", ContentType.COMIC, 1800, today, 15)
        add("real-yesterday", "昨日真人", ContentType.SHORT, 1800, today.minusDays(1), 20)
        add("ai-yesterday", "昨日AI", ContentType.AI, 900, today.minusDays(1), 21)
        add("real-10d", "十日剧", ContentType.SHORT, 600, today.minusDays(10), 9)
        add("real-89d", "八十九日剧", ContentType.SHORT, 300, today.minusDays(89), 8)
        // 窗口外（今天-90）：不应进入 90 天口径
        add("real-90d", "九十日剧", ContentType.SHORT, 999, today.minusDays(90), 8)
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

    @Test
    fun screenShowsMetricsSwitchesModesFiltersAndOpensSeries() {
        val store = newStore()
        val today = populateTodayData(store)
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
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText("观看趋势").fetchSemanticsNodes().isNotEmpty()
        }

        // 顶部四项指标
        assertTextExists("今日观看时长")
        assertTextExists("本周观看时长")
        assertTextExists("近90天观看剧数")
        assertTextExists("近90天观看天数")
        assertTextExists("6 部")
        assertTextExists("4 天")
        assertTrue(compose.onAllNodesWithText("1小时30分钟").fetchSemanticsNodes().isNotEmpty())

        // 每天：24 小时分布
        assertTextExists("今日观看时长 1小时30分钟")
        assertTextExists("0:00")
        assertTextExists("24:00")
        assertTextExists("真人剧 1小时")
        assertTextExists("漫剧 30分钟")

        val weekStart = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        val weekExpected = store.rangeTotal(weekStart, today)

        // 每周：周一至周日趋势
        compose.onNodeWithText("每周").performClick()
        compose.waitForIdle()
        assertTextExists("周一")
        assertTextExists("周日")
        assertTextExists("本周观看时长 ${formatWatchDuration(weekExpected)}")

        // 每月：90 天窗口实际覆盖的自然月
        val data = buildWatchStatsData(store, today)
        val monthChart = data.charts.getValue(WatchStatsMode.MONTH)
        compose.onNodeWithText("每月").performClick()
        compose.waitForIdle()
        assertTextExists("本月观看时长 ${formatWatchDuration(monthChart.totalSeconds)}")
        monthChart.xLabels.forEach { assertTextExists(it) }

        // 剧种筛选与排行：排行位于页面下方，按需滚动到对应节点
        val scrollable = { compose.onAllNodes(hasScrollAction())[0] }
        scrollable().performScrollToNode(hasText("观看排行"))
        compose.waitForIdle()
        assertTextExists("近90天 · 按观看时长降序 · 共 6 部")

        compose.onNodeWithText("漫剧").performClick()
        compose.waitForIdle()
        assertTextExists("近90天 · 按观看时长降序 · 共 1 部")
        scrollable().performScrollToNode(hasText("今日漫剧"))
        compose.waitForIdle()
        assertTextExists("今日漫剧")
        assertTextAbsent("今日真人")
        assertTextAbsent("昨日AI")

        scrollable().performScrollToNode(hasText("AI剧"))
        compose.waitForIdle()
        compose.onNodeWithText("AI剧").performClick()
        compose.waitForIdle()
        assertTextExists("近90天 · 按观看时长降序 · 共 1 部")
        scrollable().performScrollToNode(hasText("昨日AI"))
        compose.waitForIdle()
        assertTextExists("昨日AI")
        assertTextAbsent("今日漫剧")

        scrollable().performScrollToNode(hasText("全部"))
        compose.waitForIdle()
        compose.onNodeWithText("全部").performClick()
        compose.waitForIdle()
        assertTextExists("近90天 · 按观看时长降序 · 共 6 部")
        scrollable().performScrollToNode(hasText("今日漫剧"))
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
        scrollable().performScrollToNode(hasText("统计范围", substring = true))
        compose.waitForIdle()
        assertTrue(
            compose.onAllNodesWithText("统计范围", substring = true).fetchSemanticsNodes().isNotEmpty(),
        )

        // 返回键关闭统计页
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertEquals(1, backCalls)
    }

    @Test
    fun initialFocusAndDpadNavigationAndConfirm() {
        val store = newStore()
        populateTodayData(store)
        compose.setContent {
            HongguoTheme {
                WatchStatsScreen(store = store, onBack = {}, onOpenSeries = {})
            }
        }
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText("观看趋势").fetchSemanticsNodes().isNotEmpty()
        }
        // 打开后初始焦点落在「每天」上
        waitUntilFocused("每天")

        // 右 -> 每周
        compose.onNodeWithText("每天").performKeyInput { pressKey(Key.DirectionRight) }
        waitUntilFocused("每周")
        // 左 -> 回到每天
        compose.onNodeWithText("每周").performKeyInput { pressKey(Key.DirectionLeft) }
        waitUntilFocused("每天")
        // 右到每周后按确认键（遥控器方向键中键）切换趋势模式
        compose.onNodeWithText("每天").performKeyInput { pressKey(Key.DirectionRight) }
        waitUntilFocused("每周")
        compose.onNodeWithText("每周").performKeyInput { pressKey(Key.DirectionCenter) }
        compose.waitForIdle()
        assertTextExists("周一")
        assertTextExists("周日")

        // 向下方向键能把焦点移到下方筛选/排行区域，而不是停在原处
        compose.onNodeWithText("每周").performKeyInput { pressKey(Key.DirectionDown) }
        compose.waitForIdle()
        val focused = focusedTexts()
        assertTrue("向下后应有节点获焦，实际=$focused", focused.isNotEmpty())
        assertTrue("向下后焦点不应仍停在「每周」，实际=$focused", focused.none { it == "每周" })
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
    fun libraryStatsOverlayPreservesTabFilterScrollAndRestoresFocus() {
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

        // 切到「我的收藏」并选「漫剧」二级筛选
        compose.onNodeWithText("我的收藏", substring = true).performClick()
        compose.waitForIdle()
        assertTextExists("收藏漫剧一")
        compose.onNodeWithText("漫剧").performClick()
        compose.waitForIdle()
        assertTextExists("收藏漫剧一")
        assertTextAbsent("收藏真人")
        assertTextAbsent("收藏AI")

        // 打开统计页：焦点进入统计层，方向键不会漏到底下的追剧页
        compose.onNodeWithText("观看统计").performClick()
        compose.waitForIdle()
        assertTextExists("观看趋势")
        assertTextExists("近90天观看剧数")
        waitUntilFocused("每天")
        repeat(3) {
            compose.onNodeWithText("每天").performKeyInput { pressKey(Key.DirectionUp) }
            compose.waitForIdle()
        }
        val trapped = focusedTexts()
        assertTrue("统计层内应有焦点，实际=$trapped", trapped.isNotEmpty())
        assertTrue("焦点不应漏回追剧页入口，实际=$trapped", trapped.none { it == "观看统计" })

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
        compose.onAllNodes(hasScrollAction())[0].performSemanticsAction(SemanticsActions.ScrollBy) {
            it(0f, 30f)
        }
        compose.waitForIdle()
        val scrolled = compose.onNodeWithText("观看统计").fetchSemanticsNode().boundsInRoot
        assertTrue("应确实滚动了列表，before=$before after=$scrolled", scrolled.top < before.top)
        compose.onNodeWithText("观看统计").performClick()
        compose.waitForIdle()
        assertTextExists("观看趋势")
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        val restored = compose.onNodeWithText("观看统计").fetchSemanticsNode().boundsInRoot
        assertEquals("返回后网格滚动位置应保持", scrolled.top, restored.top, 0.5f)
        waitUntilFocused("观看统计")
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

    @Test
    fun emptyAndLegacyDataRenderWithoutCrash() {
        // 空数据
        val emptyStore = newStore()
        compose.setContent {
            HongguoTheme {
                WatchStatsScreen(store = emptyStore, onBack = {}, onOpenSeries = {})
            }
        }
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText("观看趋势").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onAllNodes(hasScrollAction())[0].performScrollToNode(hasText("近90天还没有观看记录"))
        compose.waitForIdle()
        assertTextExists("近90天还没有观看记录")
        assertTextExists("0分钟")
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
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText("观看趋势").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onAllNodes(hasScrollAction())[0]
            .performScrollToNode(hasText("旧版本记录不含小时分布，仅统计总时长"))
        compose.waitForIdle()
        assertTextExists("旧版本记录不含小时分布，仅统计总时长")
        assertTextExists("15分钟")
    }

}
