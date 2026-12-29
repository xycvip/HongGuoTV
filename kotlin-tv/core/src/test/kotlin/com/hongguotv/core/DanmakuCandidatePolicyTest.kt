// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DanmakuCandidatePolicyTest {
    @Test fun narrowWindowRejectsFarFutureAndOldPast() {
        val pos = 120_000L
        assertTrue(DanmakuCandidatePolicy.inWindow(pos - 10_000L, pos))
        assertTrue(DanmakuCandidatePolicy.inWindow(pos + 5_000L, pos))
        // 30 秒后的预排弹幕不能算「此刻没显示」，否则一键生成会提前 30 秒上屏。
        assertFalse(DanmakuCandidatePolicy.inWindow(pos + 30_000L, pos))
        assertFalse(DanmakuCandidatePolicy.inWindow(pos - 30_000L, pos))
        // 手机端放宽窗口仅用于抵消心跳延迟，也不收 30 秒前的旧弹幕。
        assertFalse(
            DanmakuCandidatePolicy.inWindow(
                pos - 30_000L, pos,
                DanmakuCandidatePolicy.MOBILE_PAST_MS,
                DanmakuCandidatePolicy.MOBILE_FUTURE_MS,
            ),
        )
    }

    @Test fun pastBeatFutureRegardlessOfDistance() {
        val items = listOf(3_000L, -1_000L, -8_000L, 1_000L, -3_000L)
        val sorted = DanmakuCandidatePolicy.sortByRecency(items, 100_000L) { 100_000L + it }
        assertEquals(listOf(-1_000L, -3_000L, -8_000L, 1_000L, 3_000L), sorted)
    }

    @Test fun layeredPickTakesOneFromEachGroupFirst() {
        val picked = DanmakuCandidatePolicy.pickLayered(
            listOf(
                listOf("焦点1", "焦点2"),
                listOf("滚动1"),
                listOf("此刻1", "此刻2"),
                listOf("本地1", "本地2"),
            ),
            3,
        )
        assertEquals(listOf("焦点1", "滚动1", "此刻1"), picked)
        // 上限超过层数时按层轮转补位，且同文本不重复。
        val four = DanmakuCandidatePolicy.pickLayered(
            listOf(listOf("A1", "A2"), listOf("B1", "B2"), listOf("A1")),
            4,
        )
        assertEquals(listOf("A1", "B1", "A2", "B2"), four)
    }

    @Test fun commentSanitizingKeepsShortReadableTextAndRejectsLongOrEmpty() {
        assertEquals("这波反转太戳心了", DanmakuCandidatePolicy.sanitizeComment("  这波\t反转\n太戳心了  "))
        assertEquals("哈哈 好好笑", DanmakuCandidatePolicy.sanitizeComment("哈哈\u200B 好好笑\u001F"))
        assertEquals(2, DanmakuCandidatePolicy.displayUnits("好"))
        assertEquals(4, DanmakuCandidatePolicy.displayUnits("好呀"))
        assertEquals(38, DanmakuCandidatePolicy.displayUnits("汉".repeat(19)))
        // 超过单行卡片可完整显示的宽度直接剔除，不返回截断文本。
        assertNull(DanmakuCandidatePolicy.sanitizeComment("汉".repeat(20)))
        assertNull(DanmakuCandidatePolicy.sanitizeComment("啊"))
        assertNull(DanmakuCandidatePolicy.sanitizeComment("！！！？？？"))
        assertNull(DanmakuCandidatePolicy.sanitizeComment("   "))
    }

    @Test fun commentCandidatesAreSortedByLikesDeduplicatedAndRespectExclude() {
        val raw = listOf(
            CommentFocusItem("太好看了", 12),
            CommentFocusItem("汉".repeat(20), 999),
            CommentFocusItem("  这演技真绝  ", 80),
            CommentFocusItem("太好看了", 50),
            CommentFocusItem("打卡第一集", 30),
            CommentFocusItem("哈哈哈", 5),
        )
        assertEquals(
            listOf(
                CommentFocusItem("这演技真绝", 80),
                CommentFocusItem("太好看了", 50),
                CommentFocusItem("打卡第一集", 30),
            ),
            DanmakuCandidatePolicy.filterCommentCandidates(raw, limit = 3),
        )
        assertEquals(
            listOf(CommentFocusItem("打卡第一集", 30)),
            DanmakuCandidatePolicy.filterCommentCandidates(raw, exclude = setOf("这演技真绝", "太好看了"), limit = 1),
        )
    }
}
