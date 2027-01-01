// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import com.hongguotv.core.SeasonEntry
import com.hongguotv.core.Series
import com.hongguotv.core.seasonLabel
import com.hongguotv.nativeapp.ui.components.PosterCard
import com.hongguotv.nativeapp.ui.screens.PlayerSeasonRow
import com.hongguotv.nativeapp.ui.theme.HongguoTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Issue #55（播放选集弹窗季列表）与 Issue #54（海报焦点震动）的布局/焦点回归。
 *
 * 用真实 Compose 组合与 Robolectric 布局验证：
 *  - 10 季全部存在、季签按自然宽度单行排布、超过抽屉宽度时可横向滚动；
 *  - 左右键可连续切换季签，离屏的「第十季」聚焦后能滚入视口；
 *  - 当前季不响应切季、待上线季走预约回调、预约态文案正确；
 *  - 海报卡聚焦前后尺寸完全一致（焦点反馈只走描边/阴影/高亮，不缩放触发滚动校正）；
 *  - 海报网格内横向切换焦点时，纵向滚动位置保持不变（对应剧场等页面背景上下抖动）。
 *
 * 注：用 392dp 限宽 Box 模拟选集抽屉视口，不套 Dialog 窗口——Robolectric
 * Native 图形模式下 Dialog 独立窗口拿不到窗口焦点，会让 requestFocus 一直返回 false。
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w1280dp-h720dp-mdpi")
class SeasonAndPosterFocusTest {

    @get:Rule
    val compose = createAndroidComposeRule<PreviewActivity>()

    private fun season(n: Int, upcoming: Boolean = false) = SeasonEntry(
        series = Series(id = "season-$n", title = "测试剧集 第${n}季"),
        number = n,
        upcoming = upcoming,
    )

    private fun tenSeasons() = (1..10).map { season(it, upcoming = it >= 9) }

    @Test
    fun `十季季签完整单行不挤压且状态点击正确`() {
        val seasons = tenSeasons()
        var picked: Int? = null
        var reserved: Int? = null
        compose.setContent {
            HongguoTheme {
                Box(Modifier.width(392.dp).testTag("viewport")) {
                    PlayerSeasonRow(
                        seasons = seasons,
                        displaySeriesId = "season-2",
                        reserved = { it == "season-10" },
                        onSelect = { picked = it.number },
                        onReserve = { reserved = it.number },
                    )
                }
            }
        }
        compose.waitForIdle()

        // 10 季都必须在组合树中，不能只到第六季。
        (1..10).forEach { n ->
            compose.onNodeWithText(seasonLabel(n), substring = true).assertExists()
        }
        // 待上线季文案保留原语义：未预约=立即预约，已预约=取消预约。
        compose.onNodeWithText("第九季 · 立即预约").assertExists()
        compose.onNodeWithText("第十季 · 取消预约").assertExists()

        // 季签单行：文本节点宽明显大于高（被挤成竖排时会反过来）。
        val first = compose.onNodeWithText("第一季").fetchSemanticsNode().boundsInRoot
        assertTrue("第一季应单行显示，实际 bounds=$first", first.width > first.height * 1.5f)

        // 当前季不触发切季；普通季触发 onSelect；待上线季触发 onReserve。
        compose.onNodeWithText("第二季").performClick()
        assertNull("点击当前季不应切季", picked)
        compose.onNodeWithText("第一季").performClick()
        assertEquals(1, picked)
        compose.onNodeWithText("第九季 · 立即预约").performScrollTo().performClick()
        assertEquals(9, reserved)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.LEGACY)
    fun `左右键连续切换季签并滚动到第十季`() {
        val seasons = tenSeasons()
        var previewed: String? = null
        compose.setContent {
            HongguoTheme {
                val firstFocus = remember { FocusRequester() }
                LaunchedEffect(Unit) {
                    repeat(20) {
                        val r = runCatching { firstFocus.requestFocus() }
                        println("FOCUS_ATTEMPT season #$it -> $r")
                        if (r.getOrNull() == true) return@LaunchedEffect
                        withFrameNanos { }
                    }
                }
                Box(
                    Modifier.width(392.dp).testTag("viewport"),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    PlayerSeasonRow(
                        seasons = seasons,
                        displaySeriesId = "season-1",
                        reserved = { false },
                        onSelect = { previewed = it.series.id },
                        onReserve = {},
                        firstFocusRequester = firstFocus,
                    )
                }
            }
        }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(300)
        compose.waitForIdle()
        compose.onNodeWithText("第一季").assertIsFocused()

        val labels = tenSeasons().map { entry -> entry.label + if (entry.upcoming) " · 立即预约" else "" }
        for (i in 0 until 9) {
            compose.onNodeWithText(labels[i]).performKeyInput { pressKey(Key.DirectionRight) }
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(300)
            compose.waitForIdle()
        }
        compose.onNodeWithText(labels[9]).assertIsFocused()

        // 离屏的第十季聚焦后应已滚入 392dp 视口内（可见 bounds 宽高大于 0，且右缘不越界）。
        val tenth = compose.onNodeWithText(labels[9]).fetchSemanticsNode().boundsInRoot
        val viewport = compose.onNodeWithTag("viewport").fetchSemanticsNode().boundsInRoot
        assertTrue("第十季聚焦后应可见，bounds=$tenth", tenth.width > 0f && tenth.height > 0f)
        assertTrue(
            "第十季应滚入视口内，chip=$tenth viewport=$viewport",
            tenth.left >= viewport.left - 0.5f && tenth.right <= viewport.right + 0.5f,
        )
        println("SEASON_FOCUS tenth=$tenth viewport=$viewport")

        // 反向返回第一季，验证左右键导航都正常。
        for (i in 9 downTo 1) {
            compose.onNodeWithText(labels[i]).performKeyInput { pressKey(Key.DirectionLeft) }
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(300)
            compose.waitForIdle()
        }
        compose.onNodeWithText("第一季").assertIsFocused()
        assertNull("仅方向键导航不应触发切季回调", previewed)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.LEGACY)
    fun `海报卡聚焦前后尺寸不变且焦点正常`() {
        var focusRequested by mutableStateOf(false)
        compose.setContent {
            HongguoTheme {
                val requester = remember { FocusRequester() }
                LaunchedEffect(focusRequested) {
                    if (focusRequested) {
                        repeat(20) {
                            val r = runCatching { requester.requestFocus() }
                            println("FOCUS_ATTEMPT poster #$it -> $r")
                            if (r.getOrNull() == true) return@LaunchedEffect
                            withFrameNanos { }
                        }
                    }
                }
                Box(
                    Modifier.width(392.dp).testTag("viewport"),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    PosterCard(
                        series = Series(id = "p1", title = "海报焦点稳定测试", tags = "都市"),
                        onClick = {},
                        width = 168.dp,
                        focusRequester = requester,
                    )
                }
            }
        }
        compose.waitForIdle()
        val before = compose.onNodeWithText("海报焦点稳定测试").fetchSemanticsNode().boundsInRoot

        compose.runOnUiThread { focusRequested = true }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(300)
        compose.waitForIdle()
        compose.onNodeWithText("海报焦点稳定测试").assertIsFocused()

        val after = compose.onNodeWithText("海报焦点稳定测试").fetchSemanticsNode().boundsInRoot
        assertEquals("聚焦不应改变海报宽度", before.width, after.width, 0.5f)
        assertEquals("聚焦不应改变海报高度", before.height, after.height, 0.5f)
        println("POSTER_FOCUS before=$before after=$after")
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.LEGACY)
    fun `海报网格横向切换焦点不改变纵向滚动位置`() {
        val posters = (0 until 36).map { i ->
            Series(id = "grid-$i", title = "网格海报$i", tags = "都市")
        }
        lateinit var gridState: LazyGridState
        var focusRequested by mutableStateOf(false)
        val firstRowFocus = FocusRequester()
        compose.setContent {
            HongguoTheme {
                val state = rememberLazyGridState()
                SideEffect { gridState = state }
                LaunchedEffect(Unit) { state.scrollToItem(7) }
                LaunchedEffect(focusRequested) {
                    if (focusRequested) {
                        repeat(20) {
                            val r = runCatching { firstRowFocus.requestFocus() }
                            if (r.getOrNull() == true) return@LaunchedEffect
                            withFrameNanos { }
                        }
                    }
                }
                LazyVerticalGrid(
                    state = state,
                    columns = GridCells.Fixed(6),
                    modifier = Modifier.fillMaxSize().testTag("grid"),
                    contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 96.dp, bottom = 60.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalArrangement = Arrangement.spacedBy(26.dp),
                ) {
                    itemsIndexed(posters) { index, series ->
                        PosterCard(
                            series = series,
                            onClick = {},
                            width = 168.dp,
                            focusRequester = if (index == 7) firstRowFocus else null,
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(300)
        compose.waitForIdle()

        compose.runOnUiThread { focusRequested = true }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(400)
        compose.waitForIdle()
        compose.onNodeWithText("网格海报7").assertIsFocused()

        val indexBefore = gridState.firstVisibleItemIndex
        val offsetBefore = gridState.firstVisibleItemScrollOffset
        for (i in 8..11) {
            compose.onNodeWithText("网格海报${i - 1}").performKeyInput { pressKey(Key.DirectionRight) }
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(300)
            compose.waitForIdle()
            assertEquals(
                "横向切到第 $i 张时纵向滚动不应变化",
                indexBefore to offsetBefore,
                gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset,
            )
        }
        compose.onNodeWithText("网格海报11").assertIsFocused()
        println("GRID_SCROLL index=$indexBefore offset=$offsetBefore")
    }
}
