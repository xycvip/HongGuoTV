// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui.components

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.hongguotv.nativeapp.BuildConfig
import com.hongguotv.nativeapp.R
import com.hongguotv.nativeapp.ui.data.ApiStatusState
import com.hongguotv.nativeapp.ui.data.tint
import com.hongguotv.nativeapp.ui.theme.Gold
import com.hongguotv.nativeapp.ui.theme.d

/**
 * 辉光画布相对图形本体的外扩倍数。
 *
 * 原来 Canvas 与 Box 同为 [side]，辉光半径一旦超过本体半径就被 `clip(CircleShape)` 切掉，
 * 「半径呼吸」等于白做。这里把画布放大到 1.45 倍（Box 尺寸不变、不裁剪），
 * 让光晕能溢出到顶栏背景上——这正是「灯在呼吸」最容易被远处察觉的部分。
 */
private const val GLOW_RATIO = 1.45f

/** 一次完整呼吸的时长：约 0.9s 起、1.7s 落，吸气快于呼气，比对称往返更像呼吸。 */
private const val BREATH_MS = 2600
private const val BREATH_LOW = 0.35f

/**
 * 非对称呼吸曲线。
 *
 * 原来用 `tween(1600) + RepeatMode.Reverse`，亮暗两头对称，观感是「匀速明灭」而不是呼吸；
 * 且亮度只在 0.10~0.36 之间走，叠上径向渐变的线性衰减，有效变化不到 6 级灰阶。
 * 改成 keyframes：0.9s 冲到最亮，再用 1.7s 缓缓落回，暗部压到近乎熄灭。
 */
private val BreathSpec = infiniteRepeatable<Float>(
    animation = keyframes {
        durationMillis = BREATH_MS
        BREATH_LOW at 0
        1f at 900 using FastOutSlowInEasing
        BREATH_LOW at BREATH_MS using LinearOutSlowInEasing
    },
)

/**
 * 品牌标记：四叶接口状态灯。
 *
 * 四片光叶朝向同一圆心，顺时针分别对应首页、搜索、播放、剧场。
 * 正常时是青玉绿，异常胭脂红，检测中鎏金，未检测暖金——未检测不用灰色，
 * 否则冷启动第一眼会像「坏了」。中心保留一颗鎏金核，让它同时是品牌 logo。
 * 检测中或聚焦（选中）时叶片缓慢旋转，其余时间固定在 45°；辉光与中心核持续明暗呼吸，
 * 聚焦时外环点亮。
 *
 * 所有动画值都在绘制阶段读取（`State<Float>.value` 写进 draw lambda），
 * 只触发重绘、不触发重组——否则这个常驻顶栏的组件会以 60fps 持续重组整个 TopBar。
 */
@Composable
fun ApiStatusBrandMark(
    state: ApiStatusState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp? = null,
) {
    val side = size ?: d(46)
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val animation = rememberInfiniteTransition(label = "api-brand")
    val spin = animation.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(5200, easing = LinearEasing)),
        label = "api-brand-spin",
    )
    val breath = animation.animateFloat(
        // 首尾同为暗值：keyframes 里最后关键帧也是 BREATH_LOW，
        // 否则 InfiniteRepeatable 在末尾会回落到 targetValue，循环相接处会闪一下。
        initialValue = BREATH_LOW,
        targetValue = BREATH_LOW,
        animationSpec = BreathSpec,
        label = "api-brand-breath",
    )
    val accent = state.overall.tint()

    Box(
        modifier
            .size(side)
            .semantics { contentDescription = "接口状态 · ${state.summary}" }
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.requiredSize(side * GLOW_RATIO)) {
            // 绘制阶段读取：值变化只让这一层重绘，不惊动上层组合。
            val breathValue = breath.value
            val spinning = state.running || focused
            val rotation = if (spinning) spin.value else 45f
            // 把 0.35~1 归一化到 0~1：暗部要真的暗下去，呼吸才有落差。
            val g = ((breathValue - BREATH_LOW) / (1f - BREATH_LOW)).coerceIn(0f, 1f)

            val center = Offset(this.size.width / 2f, this.size.height / 2f)
            // 画布向外扩了 GLOW_RATIO 倍，本体的半径要相应缩回来，图形大小保持不变。
            val radius = this.size.minDimension / (2f * GLOW_RATIO)

            // 状态色辉光：不裁剪，允许溢出本体轮廓形成光晕；最暗时几乎熄灭，最亮时明显铺开。
            val glowAlpha = if (focused) 0.24f + 0.30f * g else 0.02f + 0.48f * g
            val glowRadius = radius * (0.70f + 0.64f * g)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        accent.copy(alpha = glowAlpha),
                        Color.Transparent,
                    ),
                    center = center,
                    radius = glowRadius,
                ),
                radius = glowRadius,
                center = center,
            )

            // 外环随呼吸微亮，给光晕一个「边界」，否则溢出部分会显得散。
            val ringAlpha = if (focused) 0.82f else 0.18f + 0.12f * g
            drawCircle(
                color = if (focused) Gold.Bright.copy(alpha = ringAlpha) else accent.copy(alpha = ringAlpha),
                radius = radius - 1.dp.toPx(),
                center = center,
                style = Stroke(width = if (focused) 1.5.dp.toPx() else 0.9.dp.toPx()),
            )
            drawCircle(
                color = Color(0x12FFFFFF),
                radius = radius * 0.70f,
                center = center,
                style = Stroke(width = 0.7.dp.toPx()),
            )

            val leafBase = radius * 0.18f
            val leafTip = radius * 0.74f
            val halfWidth = radius * 0.235f
            // 叶片也跟着呼吸一起提亮，但幅度只有辉光的三分之一，避免四叶「闪烁」。
            val leafTopAlpha = 0.86f + 0.14f * g
            repeat(4) { leaf ->
                val probe = state.probes.getOrNull(leaf)
                val color = probe?.status?.tint() ?: Gold.Deep
                rotate(degrees = rotation + leaf * 90f, pivot = center) {
                    val path = Path().apply {
                        moveTo(center.x, center.y - leafBase)
                        cubicTo(
                            center.x + halfWidth, center.y - leafBase - radius * 0.10f,
                            center.x + halfWidth * 0.66f, center.y - leafTip + radius * 0.08f,
                            center.x, center.y - leafTip,
                        )
                        cubicTo(
                            center.x - halfWidth * 0.66f, center.y - leafTip + radius * 0.08f,
                            center.x - halfWidth, center.y - leafBase - radius * 0.10f,
                            center.x, center.y - leafBase,
                        )
                        close()
                    }
                    drawPath(
                        path,
                        brush = Brush.linearGradient(
                            colors = listOf(
                                color.copy(alpha = leafTopAlpha),
                                color.copy(alpha = 0.26f),
                            ),
                            start = Offset(center.x, center.y - leafBase),
                            end = Offset(center.x, center.y - leafTip),
                        ),
                    )
                    drawPath(path, color = color.copy(alpha = 0.42f), style = Stroke(width = 0.7.dp.toPx()))
                }
            }

            // 中心鎏金核：品牌识别点，也是「四叶朝向同一圆心」的视觉锚，随呼吸一起明灭。
            // 外面先铺一层金色光斑——只有 4px 的核本身，远看是看不出一亮一暗的。
            val coreGlowRadius = radius * (0.17f + 0.13f * g)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        Gold.Core.copy(alpha = 0.10f + 0.26f * g),
                        Color.Transparent,
                    ),
                    center = center,
                    radius = coreGlowRadius,
                ),
                radius = coreGlowRadius,
                center = center,
            )
            drawCircle(Gold.Deep.copy(alpha = 0.22f + 0.20f * g), radius = radius * 0.20f, center = center)
            drawCircle(Color(0x2EFFFFFF), radius = radius * 0.13f, center = center)
            drawCircle(Gold.Core.copy(alpha = 0.55f + 0.42f * g), radius = radius * 0.105f, center = center)
            drawCircle(Color.White.copy(alpha = 0.50f + 0.45f * g), radius = radius * 0.035f, center = center)
        }
    }
}

/**
 * 应用内使用的启动器图标合成图（深色圆底 + 前景），与桌面图标变体保持一致：
 * 正式版 i、测试版 k，由构建参数 [BuildConfig.USE_K_APP_ICON] 决定。
 * 用已合成的 WEBP 而非 adaptive-icon XML：Compose 的 painterResource 不支持 <adaptive-icon>/<inset> 包装。
 */
@Composable
fun appCapsulePainter(): Painter = painterResource(
    if (BuildConfig.USE_K_APP_ICON) R.drawable.ic_launcher_capsule_k else R.drawable.ic_launcher_capsule,
)
