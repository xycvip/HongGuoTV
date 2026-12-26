// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui.components

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import com.hongguotv.core.CalendarItem
import com.hongguotv.nativeapp.ui.theme.Gold
import com.hongguotv.nativeapp.ui.theme.Rouge
import com.hongguotv.nativeapp.ui.theme.d
import com.hongguotv.nativeapp.ui.theme.ui

/**
 * 预约类海报的通用内嵌标签层（新剧预约、上新日历共用同一套版式）。
 *
 *  - 左上：分类 chip + 题材 chip（金边墨底，各一枚，空则不画）
 *  - 右上：状态 chip —— 已上线/已预约/立即预约/待上线，只有「立即预约」呼吸
 *  - 底部：剧名 → 预约人数（红金渐变 + 流光，空则不画）→ 上线时间（金色小字，空则不画）
 *
 * 抽成公共组件的理由：两页原本各写一套，改一次版式要改两处，必然漂移。
 *
 * **这一层只负责画，绝不接收输入**：不放 clickable、不放 focusable，也不吞事件——
 * 点击与焦点都留在 PosterCard 整张卡上。海报下方的胶囊按钮那种「第二个焦点停靠点」
 * 正是要消灭的东西，别再往这里加可点元素。
 *
 * @param show 剧集与预约状态（两页同源模型）
 * @param category 左上分类（真人剧 / 漫剧），空则不画
 * @param genre 题材（都市 / 玄幻仙侠），排在分类右边成为第二枚 chip；窄卡时自动省略
 * @param anticipation 预约人数文案，空则不画
 * @param release 底部上线时间文案，空则不画
 */
@Composable
fun BoxScope.ReservePosterOverlay(
    show: CalendarItem,
    category: String,
    anticipation: String,
    release: String,
    genre: String = "",
) {
    val online = show.online
    val subscribed = show.subscribed
    val reservable = show.isReservable()
    // 文案必须对应「点下去会发生什么」：已上线进详情、已预约可取消、未上线可预约（本机预约
    // 不依赖账号与官方凭证，任何未上线剧都能约）。
    val statusText = when {
        online -> "已上线"
        subscribed -> "已预约"
        reservable -> "立即预约"
        else -> "待上线"
    }
    val statusBg = when {
        online -> Color(0xCC3A4250)
        subscribed -> Color(0xCC1B8A4C)
        reservable -> Color(0xE6F2415A)
        else -> Color(0xCC3A4250)
    }

    // 顶部一行：左题材（黑金）、右状态。
    //
    // 题材回到左上角，和全站其它海报卡保持一致——它是作品的长期属性，位置不该跟着页面变。
    // 必须用 Row 而不是两个各自 align 的 Box：窄卡（设置里 6~8 列）时两枚 chip 会顶在一起，
    // 状态被题材压住就看不出这剧现在能不能约。Row 里题材用 weight 拿剩余宽度，
    // 状态 chip 先按自身宽度测量，题材再长也只会被省略号截断，绝不重叠。
    // 这一层只画不拦：Row 不接收点击，事件仍落到整张海报上。
    val statusAlpha = if (reservable && !subscribed) rememberBreathingAlpha() else 1f
    Row(
        Modifier
            .align(Alignment.TopStart)
            .fillMaxWidth()
            .padding(d(8)),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top,
    ) {
        // 左槽：占住剩余宽度，两枚 chip 在其中靠左；没有标签时留空，状态仍贴右。
        BoxWithConstraints(Modifier.weight(1f), contentAlignment = Alignment.TopStart) {
            // 分类 + 题材是两枚独立 chip，不做「真人剧 · 都市」那种合体字符串：
            // 合起来读不出是两个维度，窄卡时还会被截成「真人…」。
            // 并排要多占约 10dp，所以这一层用紧凑 chip，并按可用宽度决定要不要带上题材——
            // 分类是这一页唯一的类型信息，必须留住；题材是锦上添花，放不下就下次再说。
            val showGenre = genre.isNotBlank() && maxWidth >= d(84)
            Row(horizontalArrangement = Arrangement.spacedBy(d(5))) {
                if (category.isNotBlank()) GenreChip(category, compact = true)
                if (showGenre) GenreChip(genre, Modifier.weight(1f, fill = false), compact = true)
            }
        }
        // 右侧状态 chip：只有「立即预约」需要呼吸来勾人点，其余是既定状态，再闪显得还在等你操作。
        Box(
            Modifier
                .graphicsLayer { alpha = statusAlpha }
                .clip(RoundedCornerShape(d(7)))
                .background(statusBg)
                .padding(horizontal = d(9), vertical = d(4)),
        ) {
            Text(
                statusText,
                color = Color.White,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = d(11).value.sp),
                maxLines = 1,
            )
        }
    }

    // 底部：剧名 → 预约人数（流光）→ 上线时间
    Column(
        Modifier
            .align(Alignment.BottomStart)
            .fillMaxWidth()
            .padding(horizontal = d(10), vertical = d(10)),
        verticalArrangement = Arrangement.spacedBy(d(6)),
    ) {
        Text(
            show.series.title,
            color = Color.White,
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (anticipation.isNotBlank()) {
            val uiScale = ui.scale
            // 流光与海报卡上的热度 chip 共用同一份实现，免得两处参数各调各的、闪得不一样快。
            val sweep = rememberShimmerSweep()
            Box(
                Modifier
                    .clip(RoundedCornerShape(d(6)))
                    .background(Brush.horizontalGradient(listOf(Rouge.Core, Color(0xFFE8A860))))
                    // 流光用 drawWithContent 画，不参与测量：早前用 fillMaxSize 子项做流光，
                    // 会把 wrap-content 的标签撑满父宽，红金底铺满整张海报。
                    .drawWithContent {
                        drawContent()
                        val halfPx = 26f * uiScale * density
                        val x = sweep * size.width
                        drawRect(
                            brush = Brush.horizontalGradient(
                                colors = listOf(Color.Transparent, Color.White.copy(0.55f), Color.Transparent),
                                startX = x - halfPx,
                                endX = x + halfPx,
                            ),
                        )
                    }
                    .padding(horizontal = d(9), vertical = d(3)),
            ) {
                Text(
                    anticipation,
                    color = Color.White,
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = d(10).value.sp, fontWeight = FontWeight.Bold),
                    maxLines = 1,
                )
            }
        }
        if (release.isNotBlank()) {
            Text(
                release,
                color = Gold.Bright,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = d(10).value.sp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * 状态 chip 的呼吸透明度（0.55~1 往复）。
 *
 * 单独成一个 composable 而不是在调用处无条件建 InfiniteTransition：海报网格里同时有几十张卡，
 * 已预约/已上线的卡跟着一起空转动画，滚动时纯属浪费帧。只有「立即预约」才进这个分支，
 * 其余卡连动画时钟都不建。
 */
@Composable
private fun rememberBreathingAlpha(): Float {
    val infinite = rememberInfiniteTransition(label = "reserve-breathe")
    val alpha by infinite.animateFloat(
        initialValue = 0.55f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            tween(900, easing = FastOutSlowInEasing),
            RepeatMode.Reverse,
        ),
        label = "reserve-breathe-alpha",
    )
    return alpha
}

/**
 * 未上线 = 现在点下去会弹预约确认框。
 *
 * 预约支持本机预约（无需登录、无需官方预约凭证），所以不再要求 reservationId 非空：
 * 没有凭证的未上线剧同样能约，登录且有凭证时优先提交官方云端，失败自动降级本机。
 * 状态文案（chip）和点击行为必须共用这一处判断：两边各写一份，早晚会出现
 * 「chip 写着立即预约、点进去却是详情」的不一致。
 */
internal fun CalendarItem.isReservable(): Boolean = !online
