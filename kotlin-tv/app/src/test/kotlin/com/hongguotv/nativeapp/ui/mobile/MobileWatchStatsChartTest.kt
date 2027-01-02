// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui.mobile

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 手机端观看统计柱状图几何回归：
 *  - 每日 24 小时图：刻度是整点时刻（0时/6时/12时/18时/24时），落在 0..24 的槽边界上，
 *    X 轴标签与底部短横线共用 [xAxisAnchors]；0时 贴左缘、24时 贴右缘，中间刻度居中；
 *  - 每周/每月：标签是格子名字，锚定在对应柱子的正中心。
 */
class MobileWatchStatsChartTest {

    @Test
    fun dailyLabelsAnchorToHourBoundaries() {
        val width = 240f
        // 24 根小时柱、5 个整点刻度：锚点 = width * 小时 / 24，间距严格等于 1/4 图宽
        val anchors = xAxisAnchors(barCount = 24, labelCount = 5, widthPx = width, gapPx = 0f)
        assertEquals(listOf(0f, 60f, 120f, 180f, 240f), anchors)
        anchors.zipWithNext().forEach { (a, b) ->
            assertEquals(width / 4f, b - a, 0.001f)
        }
    }

    @Test
    fun dailyBoundaryAnchorsIgnoreBarGap() {
        // 刻度落在槽边界上，与柱间间隙无关：有 gap 时锚点仍严格等分整宽
        val width = 300f
        listOf(0f, 1f, 2f, 6f).forEach { gap ->
            val anchors = xAxisAnchors(barCount = 24, labelCount = 5, widthPx = width, gapPx = gap)
            assertEquals(listOf(0f, 75f, 150f, 225f, 300f), anchors)
        }
    }

    @Test
    fun weeklyAndMonthlyLabelsAnchorToEveryBarCenter() {
        val width = 280f
        val gap = 6f
        // 每周 7 柱、每月 N 柱：标签数量与柱子一致，锚点逐柱对应中心
        for (barCount in listOf(7, 3, 4)) {
            val barW = (width - gap * (barCount - 1)) / barCount
            val anchors = xAxisAnchors(barCount = barCount, labelCount = barCount, widthPx = width, gapPx = gap)
            assertEquals(barCount, anchors.size)
            anchors.forEachIndexed { index, anchor ->
                assertEquals(index * (barW + gap) + barW / 2f, anchor, 0.001f)
            }
        }
    }

    @Test
    fun centeredLabelsPlaceOnAnchorCenter() {
        // 周/月标签：居中放置，标签中心 = 锚点（柱中心）
        listOf(0f, 4f, 65f, 125f, 185f, 236f).forEach { anchor ->
            val left = xAxisLabelLeft(anchor, 20, XAxisLabelEdge.CENTER)
            assertEquals(anchor, left + 10f, 0.5f)
        }
    }

    @Test
    fun edgeLabelsAlignToPlotEdges() {
        // 日图 0时 左缘贴左边界（x=0 起，不溢出）；24时 右缘贴右边界（x=width-widthLabel 结束）
        assertEquals(0, xAxisLabelLeft(anchorPx = 0f, labelWidthPx = 20, edge = XAxisLabelEdge.LEFT))
        assertEquals(10, xAxisLabelLeft(anchorPx = 10f, labelWidthPx = 20, edge = XAxisLabelEdge.LEFT))
        assertEquals(220, xAxisLabelLeft(anchorPx = 240f, labelWidthPx = 20, edge = XAxisLabelEdge.RIGHT))
        // 中间刻度居中：6时 锚点 60 → 标签左缘 50
        assertEquals(50, xAxisLabelLeft(anchorPx = 60f, labelWidthPx = 20, edge = XAxisLabelEdge.CENTER))
    }
}
