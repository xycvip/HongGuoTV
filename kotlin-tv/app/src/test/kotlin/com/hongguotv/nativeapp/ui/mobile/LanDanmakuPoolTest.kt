// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui.mobile

import com.hongguotv.core.CommentFocusItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 本地兜底弹幕池：50 条 / 5 层各 10 条，候选按层抽样而非顺序连取 3 条。 */
class LanDanmakuPoolTest {

    @Test
    fun poolHasFiftyItemsInFiveNamedLayers() {
        val groups = lanDanmakuLayerGroups(3)
        assertEquals(
            listOf("情绪共鸣", "吐槽", "打卡", "剧情预测", "互动提问"),
            groups.map { it.first().tag },
        )
        groups.forEach { assertEquals(10, it.size) }
        val all = lanDanmakuPool(3)
        assertEquals(50, all.size)
        assertEquals(50, all.map { it.text }.toSet().size)
        assertTrue(all.all { it.text.length in 2..40 })
        assertTrue(all.any { "第 3 集" in it.text })
    }

    @Test
    fun candidatesComeFromThreeDifferentLayersAndRotateByBatch() {
        val first = lanDanmakuCandidates(0, 1)
        assertEquals(3, first.size)
        assertEquals(3, first.map { it.tag }.toSet().size)
        assertEquals(3, first.map { it.text }.toSet().size)

        val batches = (0 until 8).map { lanDanmakuCandidates(it, 1).map { it.text } }
        assertEquals(8, batches.toSet().size)
        // 同一层内随 batch 轮转，不会每批都从固定开头取。
        assertEquals(8, batches.map { it.first() }.toSet().size)
    }

    @Test
    fun excludedTextsAreSkippedAndLayeredSamplingStillWorks() {
        // 每层各排除前 6 条，保证 5 层都还有余量可抽样。
        val exclude = lanDanmakuLayerGroups(1).flatMap { it.take(6) }.map { it.text }.toSet()
        val picked = lanDanmakuCandidates(2, 1, exclude)
        assertEquals(3, picked.size)
        assertTrue(picked.none { it.text in exclude })
        assertEquals(3, picked.map { it.tag }.toSet().size)
    }

    @Test
    fun commentCandidatesFilterLongTextsAndMarkHotComments() {
        val comments = listOf(
            CommentFocusItem("笑死，这段太绝了", 320),
            CommentFocusItem("汉".repeat(20), 999),
            CommentFocusItem(" 这眼神谁顶得住 ", 40),
            CommentFocusItem("打卡", 10),
            CommentFocusItem("追到第 3 集了", 5),
        )
        val picked = lanCommentCandidates(comments)
        assertEquals(listOf("笑死，这段太绝了", "这眼神谁顶得住", "打卡", "追到第 3 集了"), picked.map { it.text })
        assertEquals(listOf("热评", "热评", "热评", "评论"), picked.map { it.tag })
        assertTrue(picked.all { it.source == LanDanmakuSource.COMMENT && it.offsetMs == -1L })
        assertTrue(picked.none { "汉".repeat(20) in it.text })
        assertEquals(
            listOf("这眼神谁顶得住", "打卡", "追到第 3 集了"),
            lanCommentCandidates(comments, exclude = setOf("笑死，这段太绝了")).map { it.text },
        )
    }
}
