// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import com.hongguotv.core.SeasonEntry
import com.hongguotv.core.Series
import com.hongguotv.nativeapp.ui.screens.EpisodeButton
import com.hongguotv.nativeapp.ui.screens.PlayerSeasonRow
import com.hongguotv.nativeapp.ui.theme.HongguoTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 选集抽屉焦点导航回归：
 *
 * 根因：季签 / 集格子聚焦时做过 `offset(y = -2dp)` 微抬。Compose 二维焦点搜索用的是
 * 未裁剪的布局矩形（focusRect），聚焦节点上移 2dp 后矩形顶边更靠上、底边更靠上，
 * 同排右侧节点的矩形恰好满足 Down 候选条件（`source.top < cand.top && source.bottom < cand.bottom`），
 * 于是按下键时焦点在同一排右侧节点间横跳，永远下不到区间条 / 下一排集格子。
 *
 * 修复：聚焦反馈只用底色 + 描边，不再改变节点位置；本测试用真实
 * PlayerSeasonRow / EpisodeButton 组装与生产一致的抽屉层级，验证下键能
 * 季签 → 区间条 → 第一排集格子 → 下一排同列，且上键能原路返回。
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@Config(sdk = [34], qualifiers = "w1280dp-h720dp-mdpi")
class EpisodeDrawerFocusTest {

    @get:Rule
    val compose = createAndroidComposeRule<PreviewActivity>()

    private val seasons = (1..3).map { n ->
        SeasonEntry(
            series = Series(id = "season-$n", title = "测试剧集 第${n}季"),
            number = n,
            upcoming = false,
        )
    }

    private fun setDrawer(episodeCount: Int = 30) {
        compose.setContent {
            HongguoTheme {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(Color.Black),
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    val firstSeasonFocus = remember { FocusRequester() }
                    val rangeFocus = remember { FocusRequester() }
                    val gridState = rememberLazyGridState()
                    LaunchedEffect(Unit) {
                        repeat(20) {
                            val ok = runCatching { firstSeasonFocus.requestFocus() }.getOrNull() == true
                            if (ok) return@LaunchedEffect
                            withFrameNanos { }
                        }
                    }
                    Column(
                        Modifier
                            .width(470.dp)
                            .fillMaxHeight()
                            .padding(horizontal = 14.dp, vertical = 18.dp)
                            .background(Color(0xF210141C))
                            .padding(horizontal = 20.dp, vertical = 18.dp),
                    ) {
                        // 信息卡 + 右上角关闭按钮（与生产抽屉同层级，复现对焦点搜索的干扰）。
                        Box(Modifier.fillMaxWidth()) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    Modifier
                                        .size(width = 96.dp, height = 128.dp)
                                        .background(Color.DarkGray),
                                )
                                Spacer(Modifier.width(14.dp))
                                Box(
                                    Modifier
                                        .weight(1f)
                                        .height(20.dp)
                                        .background(Color.Gray),
                                )
                            }
                            Box(
                                Modifier
                                    .align(Alignment.TopEnd)
                                    .size(34.dp)
                                    .background(Color.Blue)
                                    .clickable { },
                            )
                        }
                        Spacer(Modifier.height(14.dp))
                        PlayerSeasonRow(
                            seasons = seasons,
                            displaySeriesId = "season-1",
                            reserved = { false },
                            onSelect = {},
                            onReserve = {},
                            firstFocusRequester = firstSeasonFocus,
                        )
                        Spacer(Modifier.height(14.dp))
                        Text("选集")
                        Spacer(Modifier.height(8.dp))
                        // 区间条：与生产一致的可聚焦横条（全宽）。
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .height(44.dp)
                                .background(Color(0xFF151B26))
                                .focusRequester(rangeFocus)
                                .focusable()
                                .testTag("range"),
                        ) {}
                        Spacer(Modifier.height(8.dp))
                        // 集网格：与生产一致 7 列、46dp 格高、间距 6dp、顶部 10dp 内边距。
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(7),
                            state = gridState,
                            contentPadding = PaddingValues(top = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("episode-grid"),
                        ) {
                            itemsIndexed((0 until episodeCount).toList()) { index, _ ->
                                EpisodeButton(
                                    index = index,
                                    active = false,
                                    onClick = {},
                                )
                            }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(300)
        compose.waitForIdle()
    }

    private fun pressOn(nodeText: String, key: Key) {
        compose.onNodeWithText(nodeText).performKeyInput { pressKey(key) }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(200)
        compose.waitForIdle()
    }

    private fun pressOnTag(tag: String, key: Key) {
        compose.onNodeWithTag(tag).performKeyInput { pressKey(key) }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(200)
        compose.waitForIdle()
    }

    @Test
    fun `季签按下键落到下方区间条而非同排其它季签`() {
        setDrawer()
        compose.onNodeWithText("第一季").assertIsFocused()

        // 必须触发容器上移，确认一次下键能直达区间条。
        pressOn("第一季", Key.DirectionDown)
        compose.onNodeWithTag("range").assertIsFocused()

        // 返回季签再按一次，仍应稳定落到区间条（不能横跳到第二季）。
        pressOnTag("range", Key.DirectionUp)
        pressOn("第一季", Key.DirectionDown)
        compose.onNodeWithTag("range").assertIsFocused()
    }

    @Test
    fun `区间条按下键进入第一排集格子`() {
        setDrawer()
        pressOn("第一季", Key.DirectionDown)
        compose.onNodeWithTag("range").assertIsFocused()

        pressOnTag("range", Key.DirectionDown)
        // 7 列网格：区间条水平中心正对第 4 列（index 3 → 文本 4）。
        compose.onAllNodesWithText("4").fetchSemanticsNodes().let { nodes ->
            assertTrue("应能找到第 4 集格子，实际 ${nodes.size} 个节点", nodes.isNotEmpty())
        }
        compose.onNodeWithText("4").assertIsFocused()
    }

    @Test
    fun `集格子按下键进入下一排同列不横跳且上键可原路返回`() {
        setDrawer()
        pressOn("第一季", Key.DirectionDown)
        pressOnTag("range", Key.DirectionDown)
        compose.onNodeWithText("4").assertIsFocused()

        // 第 1 排第 4 列（index 3）按下 → 第 2 排第 4 列（index 10 → 文本 11）。
        pressOn("4", Key.DirectionDown)
        compose.onNodeWithText("11").assertIsFocused()

        // 再下 → 第 3 排同列（index 17 → 文本 18）。
        pressOn("11", Key.DirectionDown)
        compose.onNodeWithText("18").assertIsFocused()

        // 上键原路返回：18 → 11 → 4 → 区间条 → 第一季。
        pressOn("18", Key.DirectionUp)
        compose.onNodeWithText("11").assertIsFocused()
        pressOn("11", Key.DirectionUp)
        compose.onNodeWithText("4").assertIsFocused()
        pressOn("4", Key.DirectionUp)
        compose.onNodeWithTag("range").assertIsFocused()
        // 区间条整宽居中在面板内，向上按几何最近落在第三季季签；再向左能回到第一季。
        pressOnTag("range", Key.DirectionUp)
        compose.onNodeWithText("第三季").assertIsFocused()
        pressOn("第三季", Key.DirectionLeft)
        pressOn("第二季", Key.DirectionLeft)
        compose.onNodeWithText("第一季").assertIsFocused()
    }

    @Test
    fun `季签聚焦不改变自身布局矩形`() {
        setDrawer()
        // 焦点在第一季时，季签行的高度/位置应与其它季签保持一致（无微抬位移）。
        val focused = compose.onNodeWithText("第一季").fetchSemanticsNode().boundsInRoot
        val sibling = compose.onNodeWithText("第二季").fetchSemanticsNode().boundsInRoot
        assertTrue(
            "聚焦不应改变季签高度：第一季=$focused 第二季=$sibling",
            kotlin.math.abs(focused.height - sibling.height) <= 0.5f,
        )
        assertTrue(
            "同排季签应上下对齐：第一季=$focused 第二季=$sibling",
            kotlin.math.abs(focused.top - sibling.top) <= 0.5f,
        )
    }
}
