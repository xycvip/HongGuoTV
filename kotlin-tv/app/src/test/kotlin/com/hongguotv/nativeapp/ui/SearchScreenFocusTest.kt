// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import com.hongguotv.nativeapp.ui.data.SearchState
import com.hongguotv.nativeapp.ui.screens.SearchScreen
import com.hongguotv.nativeapp.ui.theme.HongguoTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 电视端搜索页进入落焦回归：
 * 打开搜索页时不能处于无焦点状态，初始焦点必须落在左上角键盘开关上，
 * 用户随后可用方向键/确认键继续操作。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1280dp-h720dp-mdpi")
class SearchScreenFocusTest {

    @get:Rule
    val compose = createAndroidComposeRule<PreviewActivity>()

    private fun mountSearch(state: SearchState = SearchState()) {
        compose.setContent {
            HongguoTheme {
                Box(Modifier.fillMaxSize()) {
                    SearchScreen(
                        state = state,
                        onQuery = {},
                        onSubmit = {},
                        onType = {},
                        onKeyboard = {},
                        onLoadMore = {},
                        onClearHistory = {},
                        onClear = {},
                        onHistory = {},
                        onDetail = {},
                        onBack = {},
                    )
                }
            }
        }
    }

    private fun waitUntilKeyboardToggleFocused() {
        compose.waitUntil(timeoutMillis = 5_000) {
            runCatching {
                compose.onNodeWithTag("search-keyboard-toggle").assertIsFocused()
                true
            }.getOrDefault(false)
        }
    }

    @Test
    fun enteringSearchFocusesKeyboardToggle() {
        mountSearch()
        compose.waitForIdle()
        waitUntilKeyboardToggleFocused()
        compose.onNodeWithTag("search-keyboard-toggle").assertIsFocused()
    }

    @Test
    fun idleSearchWithHistoryStillFocusesKeyboardToggle() {
        mountSearch(
            SearchState(
                history = listOf(com.hongguotv.core.RecentSearch("闪婚", com.hongguotv.core.ContentType.SHORT)),
            ),
        )
        compose.waitForIdle()
        waitUntilKeyboardToggleFocused()
        compose.onNodeWithTag("search-keyboard-toggle").assertIsFocused()
    }
}
