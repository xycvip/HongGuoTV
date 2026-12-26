// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue

/**
 * 播放进度比例：TV 端与手机端共用，直接由心跳的真实 position / duration 计算，
 * 不做墙上时钟外推，缓冲与暂停时不会超前跑。
 */
fun playbackProgressFraction(position: Long, duration: Long): Float =
    if (duration > 0L) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f

/**
 * 播放进度条显示比例（TV 端与手机端同一套平滑策略）：
 *  - 位置心跳（350~400ms）之间用 400ms 线性补间，避免每拍跳一格像掉帧；
 *  - 拖动中直接跟手不补间（[dragFraction] >= 0）；
 *  - seek / 换集这类大跳变（>8%）直接 snap，不让进度条缓慢滑过去；
 *  - 缓冲或暂停时 position 停住，动画自然停在当前位置，不会回退。
 */
@Composable
fun animatedPlaybackProgress(
    position: Long,
    duration: Long,
    dragFraction: Float = -1f,
): Float {
    val target = playbackProgressFraction(position, duration)
    val animated by animateFloatAsState(
        targetValue = target,
        animationSpec = tween(durationMillis = 400, easing = LinearEasing),
        label = "playbackProgress",
    )
    return when {
        dragFraction >= 0f -> dragFraction
        kotlin.math.abs(target - animated) > 0.08f -> target
        else -> animated
    }
}
