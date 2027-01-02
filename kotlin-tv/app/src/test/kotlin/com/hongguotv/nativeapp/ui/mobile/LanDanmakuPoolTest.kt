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

    @Test
    fun commentCandidatesExpandPlatformEmojiCodesLikeTvDanmaku() {
        // 评论原文带平台表情码时，候选区与发送文本都与电视端弹幕一样展开成 Unicode emoji。
        val comments = listOf(
            CommentFocusItem("[爱慕]这眼神谁顶得住[捂脸]", 320),
            CommentFocusItem("[不存在的表情]保持原样", 80),
            CommentFocusItem("[doge]作者懂我", 60),
        )
        val picked = lanCommentCandidates(comments)
        assertEquals(
            listOf("😍这眼神谁顶得住🤦", "[不存在的表情]保持原样", "🐶作者懂我"),
            picked.map { it.text },
        )
        // 排除同时接受原始码与已展开文本，避免同一评论换了个写法又冒出来。
        assertEquals(
            listOf("[不存在的表情]保持原样", "🐶作者懂我"),
            lanCommentCandidates(comments, exclude = setOf("[爱慕]这眼神谁顶得住[捂脸]")).map { it.text },
        )
        assertEquals(
            listOf("[不存在的表情]保持原样", "🐶作者懂我"),
            lanCommentCandidates(comments, exclude = setOf("😍这眼神谁顶得住🤦")).map { it.text },
        )
        // 原始码与已展开 emoji 写法不同但展示一致：按展示文本去重，只保留点赞更高的一条。
        assertEquals(
            listOf("😍哈哈哈", "正常评论"),
            lanCommentCandidates(
                listOf(
                    CommentFocusItem("[爱慕]哈哈哈", 120),
                    CommentFocusItem("😍哈哈哈", 90),
                    CommentFocusItem("正常评论", 10),
                ),
            ).map { it.text },
        )
    }
}
