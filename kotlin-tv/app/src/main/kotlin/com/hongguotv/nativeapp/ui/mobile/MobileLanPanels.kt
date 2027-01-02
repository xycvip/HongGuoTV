// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui.mobile

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.CastConnected
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.EmojiEvents
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.hongguotv.core.CommentFocusItem
import com.hongguotv.core.DanmakuCandidatePolicy
import com.hongguotv.core.DanmakuEmoji
import com.hongguotv.core.DanmakuPrefs
import com.hongguotv.core.LanModels
import com.hongguotv.core.PlaybackSpeed
import com.hongguotv.nativeapp.AdbLink
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hongguotv.nativeapp.ui.data.AppViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

// ──────────────────────────────────────────────────────────────────────────────
// 通用小工具
// ──────────────────────────────────────────────────────────────────────────────

internal fun formatLanTime(ms: Long): String {
    val total = (ms / 1000L).coerceAtLeast(0L)
    return "%02d:%02d".format(total / 60L, total % 60L)
}

/** 秒数 → mm:ss；用于睡眠定时倒计时。 */
internal fun formatLanCountdown(totalSec: Long): String {
    val s = totalSec.coerceAtLeast(0L)
    return "%02d:%02d".format(s / 60L, s % 60L)
}

/** 集数/分钟数字统一用无多余小数点的 × 后缀：1×、1.5×、2.25×。 */
internal fun formatSpeedShort(value: Float): String {
    val text = "%.2f".format(value).trimEnd('0').trimEnd('.')
    return "$text×"
}

/** 大号倍速读数：始终两位小数，如 1.50。 */
internal fun formatSpeedReading(value: Float): String = "%.2f".format(value)

// ──────────────────────────────────────────────────────────────────────────────
// 一、已连接电视卡
// ──────────────────────────────────────────────────────────────────────────────

@Composable
internal fun LanTvCard(
    name: String,
    address: String,
    onSwitch: () -> Unit,
    onDisconnect: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .mobileCard(20.dp)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(42.dp)
                .clip(RoundedCornerShape(13.dp))
                .background(MobileColors.SoftAccent),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.Tv, null, tint = MobileColors.Accent, modifier = Modifier.size(22.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(
            Modifier
                .weight(1f)
                .clip(RoundedCornerShape(10.dp))
                .clickable(onClick = onSwitch)
                .padding(vertical = 2.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    name,
                    color = MobileColors.Ink,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(Modifier.width(3.dp))
                Icon(
                    Icons.Rounded.ChevronRight,
                    "切换电视",
                    tint = MobileColors.Subtle,
                    modifier = Modifier.size(15.dp),
                )
            }
            Spacer(Modifier.height(3.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(MobileColors.Accent),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    listOf(address.takeIf { it.isNotBlank() }, "局域网直连")
                        .filterNotNull().joinToString(" · "),
                    color = MobileColors.Muted,
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        Box(
            Modifier
                .clip(RoundedCornerShape(10.dp))
                .background(MobileColors.CanvasDeep)
                .border(1.dp, MobileColors.Line, RoundedCornerShape(10.dp))
                .clickable(onClick = onDisconnect)
                .padding(horizontal = 11.dp, vertical = 7.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text("断开", color = MobileColors.AccentText, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
        }
    }
}

// ──────────────────────────────────────────────────────────────────────────────
// 二、播控：未播放 / 继续观看 / 正在播放
// ──────────────────────────────────────────────────────────────────────────────

/** 电视当前没有在播放：只留纯图标 + 标题，不摆无用按钮。 */
@Composable
internal fun LanIdleCard() {
    Column(
        Modifier
            .fillMaxWidth()
            .mobileCard(20.dp)
            .padding(vertical = 26.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .size(58.dp)
                .clip(CircleShape)
                .background(MobileColors.CanvasDeep)
                .border(1.dp, MobileColors.Line, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.Tv, null, tint = MobileColors.Subtle, modifier = Modifier.size(26.dp))
        }
        Spacer(Modifier.height(12.dp))
        Text("电视当前没有在播放", color = MobileColors.Muted, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    }
}

/** 未播放态的「继续观看」：电视端最近观看的一条，可续播或选集起播。 */
@Composable
internal fun LanResumeCard(
    recent: LanModels.Playback,
    onPlay: () -> Unit,
    onEpisodes: () -> Unit,
) {
    val total = recent.episodeCount.coerceAtLeast(recent.episodes.size)
    Column(
        Modifier
            .fillMaxWidth()
            .mobileCard(20.dp),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onPlay)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MobileImage(
                url = recent.cover.takeIf { it.isNotBlank() },
                modifier = Modifier
                    .width(78.dp)
                    .height(54.dp)
                    .clip(RoundedCornerShape(12.dp)),
                fallback = recent.title.take(1),
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    recent.title.ifBlank { "电视最近观看" },
                    color = MobileColors.Ink,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    listOf(
                        "第 ${recent.episodeIndex + 1} 集",
                        "上次看到 ${formatLanTime(recent.positionMs)}",
                    ).joinToString(" · "),
                    color = MobileColors.Muted,
                    fontSize = 11.5.sp,
                    maxLines = 1,
                )
            }
            Spacer(Modifier.width(8.dp))
            Box(
                Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .background(MobileColors.Accent),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.PlayArrow, "继续播放", tint = Color.White, modifier = Modifier.size(22.dp))
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(MobileColors.Line))
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (total > 0) "全 $total 集" else "电视端最近观看",
                color = MobileColors.Muted,
                fontSize = 11.5.sp,
                modifier = Modifier.weight(1f),
            )
            if (recent.episodes.isNotEmpty()) {
                Row(
                    Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = onEpisodes)
                        .padding(horizontal = 4.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("选集播放", color = MobileColors.AccentText, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    Icon(
                        Icons.Rounded.ChevronRight,
                        null,
                        tint = MobileColors.AccentText,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }
    }
}

/** 播控卡：剧名、进度、−10s/播放/+10s、剧集目录、视频流转至手机。 */
@Composable
internal fun LanHeroCard(
    pb: LanModels.Playback,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onSeekBy: (Long) -> Unit,
    onTogglePlay: () -> Unit,
    onSeek: (Long) -> Unit,
    onEpisodes: () -> Unit,
    onHandoff: () -> Unit,
) {
    val episode = pb.episodeIndex + 1
    val total = pb.episodeCount.coerceAtLeast(pb.episodes.size)
    val pulse = rememberInfiniteTransition(label = "lanPlayingPulse")
    val dotAlpha by pulse.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1400, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "lanPlayingAlpha",
    )
    Column(
        Modifier
            .fillMaxWidth()
            .mobileCard(22.dp)
            .padding(horizontal = 16.dp, vertical = 15.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(MobileColors.SoftAccent)
                    .padding(horizontal = 9.dp, vertical = 4.dp),
            ) {
                Text("第 $episode 集", color = MobileColors.AccentText, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.weight(1f))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(
                            if (pb.playing) MobileColors.Accent.copy(alpha = dotAlpha)
                            else MobileColors.Subtle.copy(alpha = 0.8f),
                        ),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    if (pb.playing) "正在播放" else "已暂停",
                    color = if (pb.playing) MobileColors.AccentText else MobileColors.Muted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
        Spacer(Modifier.height(11.dp))
        Text(
            pb.title.ifBlank { "电视正在播放" },
            color = MobileColors.Ink,
            fontSize = 20.sp,
            lineHeight = 27.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (total > 0) {
            Spacer(Modifier.height(5.dp))
            Text("全 $total 集", color = MobileColors.Muted, fontSize = 12.sp)
        }
        if (pb.durationMs > 0L) {
            Spacer(Modifier.height(13.dp))
            // 进度按电视心跳锚点逐帧外推，拖动跟手 seek 到电视对应秒数。
            LanGlassProgressCapsule(
                positionMs = pb.positionMs,
                durationMs = pb.durationMs,
                playing = pb.playing,
                onSeek = onSeek,
            )
        }
        Spacer(Modifier.height(15.dp))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LanHeroIconButton(Icons.Rounded.SkipPrevious, "上一集", onClick = onPrev)
            LanHeroTextButton("−10s", "后退 10 秒") { onSeekBy(-10_000L) }
            LanHeroPlayButton(playing = pb.playing, onClick = onTogglePlay)
            LanHeroTextButton("+10s", "前进 10 秒") { onSeekBy(10_000L) }
            LanHeroIconButton(Icons.Rounded.SkipNext, "下一集", onClick = onNext)
        }
        Spacer(Modifier.height(15.dp))
        // 剧集目录：独立一行，进度条表示「当前集 / 总集数」。
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(13.dp))
                .background(MobileColors.CanvasDeep)
                .border(1.dp, MobileColors.Line, RoundedCornerShape(13.dp))
                .clickable(onClick = onEpisodes)
                .padding(horizontal = 12.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.Layers, null, tint = MobileColors.Muted, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(6.dp))
            Text("剧集目录", color = MobileColors.Ink, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.width(10.dp))
            Box(
                Modifier
                    .weight(1f)
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(MobileColors.Line),
            ) {
                val ratio = if (total > 0) (episode.toFloat() / total).coerceIn(0f, 1f) else 0f
                Box(
                    Modifier
                        .fillMaxWidth(ratio)
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(MobileColors.Accent),
                )
            }
            Spacer(Modifier.width(10.dp))
            Text(
                if (total > 0) "$episode / $total" else "$episode",
                color = MobileColors.Muted,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Icon(Icons.Rounded.ChevronRight, null, tint = MobileColors.Subtle, modifier = Modifier.size(16.dp))
        }
        Spacer(Modifier.height(8.dp))
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(13.dp))
                .background(MobileColors.CanvasDeep)
                .border(1.dp, MobileColors.Line, RoundedCornerShape(13.dp))
                .clickable(onClick = onHandoff)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(32.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(MobileColors.SoftAccent),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.Cast, null, tint = MobileColors.Accent, modifier = Modifier.size(16.dp))
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text("视频流转至手机", color = MobileColors.Ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(1.dp))
                Text(
                    "从 ${formatLanTime(pb.positionMs)} 接着看 · 电视自动暂停",
                    color = MobileColors.Muted,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(Icons.Rounded.ChevronRight, null, tint = MobileColors.Subtle, modifier = Modifier.size(16.dp))
        }
    }
}

@Composable
private fun LanHeroIconButton(
    icon: ImageVector,
    desc: String,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Box(
        Modifier
            .size(42.dp)
            .scale(if (pressed) 0.92f else 1f)
            .clip(CircleShape)
            .background(MobileColors.CanvasDeep)
            .border(1.dp, MobileColors.Line, CircleShape)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, desc, tint = MobileColors.Ink, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun LanHeroTextButton(label: String, desc: String, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Box(
        Modifier
            .height(42.dp)
            .scale(if (pressed) 0.92f else 1f)
            .clip(CircleShape)
            .background(MobileColors.CanvasDeep)
            .border(1.dp, MobileColors.Line, CircleShape)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 11.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = MobileColors.Ink, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun LanHeroPlayButton(playing: Boolean, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Box(
        Modifier
            .size(54.dp)
            .scale(if (pressed) 0.93f else 1f)
            .clip(CircleShape)
            .background(MobileColors.Accent)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
            if (playing) "暂停" else "播放",
            tint = Color.White,
            modifier = Modifier.size(26.dp),
        )
    }
}

// ──────────────────────────────────────────────────────────────────────────────
// 三、节奏：倍速仪表盘 + 睡眠定时（点击向上展开）
// ──────────────────────────────────────────────────────────────────────────────

/** 电视端睡眠状态快照（取自 Playback 心跳）。 */
internal data class LanSleepUi(
    val mode: Int = LanModels.Sleep.OFF,
    val value: Int = 0,
    val remainingMs: Long = 0L,
    val episodesLeft: Int = 0,
    val action: Int = LanModels.Sleep.ACTION_PAUSE,
) {
    val active: Boolean get() = mode != LanModels.Sleep.OFF
    val isMinutes: Boolean get() = mode == LanModels.Sleep.MINUTES
    val actionLabel: String get() = if (action == LanModels.Sleep.ACTION_EXIT) "息屏" else "暂停"

    /** 卡片与面板的状态文案：未开启 / mm:ss 后暂停 / 还剩 N 集后息屏等。 */
    val stateText: String
        get() = when {
            !active -> "未开启"
            isMinutes -> "${formatLanCountdown(remainingMs / 1000L)} 后$actionLabel"
            else -> "还剩 ${episodesLeft.coerceAtLeast(0)} 集后$actionLabel"
        }

    /** 剩余进度 0..1，用于两张节奏卡底部的细进度条。 */
    val progress: Float
        get() = when {
            !active -> 0f
            isMinutes -> {
                val total = value.coerceAtLeast(1) * 60_000L
                (remainingMs.toFloat() / total).coerceIn(0f, 1f)
            }
            else -> {
                val left = episodesLeft.coerceAtLeast(0)
                (left.toFloat() / value.coerceAtLeast(1)).coerceIn(0f, 1f)
            }
        }
}

/** 节奏区：展开面板在上、两张节奏卡在下；点卡片切换展开项（0=收起 1=倍速 2=睡眠）。 */
@Composable
internal fun LanRhythmSection(
    speed: Float,
    onSpeed: (Float) -> Unit,
    sleep: LanSleepUi,
    onSleepApply: (mode: Int, value: Int, action: Int) -> Unit,
    onSleepCancel: () -> Unit,
    expanded: Int,
    onExpand: (Int) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        when (expanded) {
            1 -> LanSpeedPanel(
                speed = speed,
                onSpeed = onSpeed,
                onCollapse = { onExpand(0) },
            )
            2 -> LanSleepPanel(
                sleep = sleep,
                onApply = onSleepApply,
                onCancel = onSleepCancel,
                onCollapse = { onExpand(0) },
            )
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            LanRhythmCard(
                modifier = Modifier.weight(1f),
                icon = Icons.Rounded.Speed,
                title = "播放倍速",
                value = formatSpeedReading(speed),
                unit = "×",
                progress = PlaybackSpeed.indexOf(speed).toFloat() / (PlaybackSpeed.options.size - 1),
                foot = "最高 3× · 实时同步电视",
                footActive = false,
                active = expanded == 1,
                onClick = { onExpand(if (expanded == 1) 0 else 1) },
            )
            val sleepNumber = if (sleep.active) sleep.value else 30
            val sleepUnit = if (sleep.isMinutes) "分钟" else "集"
            LanRhythmCard(
                modifier = Modifier.weight(1f),
                icon = Icons.Rounded.Bedtime,
                title = "睡眠定时",
                value = sleepNumber.toString(),
                unit = sleepUnit,
                progress = sleep.progress,
                foot = when {
                    sleep.active -> "已开启 · ${sleep.stateText}"
                    else -> "未开启 · 到点暂停"
                },
                footActive = sleep.active,
                active = expanded == 2,
                onClick = { onExpand(if (expanded == 2) 0 else 2) },
            )
        }
    }
}

@Composable
private fun LanRhythmCard(
    modifier: Modifier,
    icon: ImageVector,
    title: String,
    value: String,
    unit: String,
    progress: Float,
    foot: String,
    footActive: Boolean,
    active: Boolean,
    onClick: () -> Unit,
) {
    Column(
        modifier
            .mobileCard(18.dp)
            .background(if (active) MobileColors.SoftAccent.copy(alpha = 0.45f) else Color.Transparent)
            .border(
                width = if (active) 1.2.dp else 0.6.dp,
                color = if (active) MobileColors.AccentBorder else MobileColors.Line,
                shape = RoundedCornerShape(18.dp),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 13.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(24.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(MobileColors.SoftAccent),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, null, tint = MobileColors.Accent, modifier = Modifier.size(14.dp))
            }
            Spacer(Modifier.width(7.dp))
            Text(title, color = MobileColors.Ink, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.weight(1f))
            Icon(
                if (active) Icons.Rounded.Close else Icons.Rounded.KeyboardArrowDown,
                if (active) "收起" else "展开",
                tint = MobileColors.Subtle,
                modifier = Modifier.size(16.dp),
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.Bottom) {
            Text(value, color = MobileColors.Ink, fontSize = 24.sp, fontWeight = FontWeight.Bold, lineHeight = 26.sp)
            Spacer(Modifier.width(3.dp))
            Text(unit, color = MobileColors.Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.height(8.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(MobileColors.Cream),
        ) {
            if (progress > 0f) {
                Box(
                    Modifier
                        .fillMaxWidth(progress.coerceIn(0f, 1f))
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(MobileColors.Accent),
                )
            }
        }
        Spacer(Modifier.height(7.dp))
        Text(
            foot,
            color = if (footActive) MobileColors.AccentText else MobileColors.Muted,
            fontSize = 10.5.sp,
            fontWeight = if (footActive) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 倍速面板：240×150 仪表盘 + 十档读数 + 快捷芯片。 */
@Composable
private fun LanSpeedPanel(
    speed: Float,
    onSpeed: (Float) -> Unit,
    onCollapse: () -> Unit,
) {
    val options = PlaybackSpeed.options
    val idx = PlaybackSpeed.indexOf(speed).coerceIn(0, options.lastIndex)
    val latestOnSpeed = rememberUpdatedState(onSpeed)
    val accent = MobileColors.Accent
    val line = MobileColors.Line
    val cream = MobileColors.Cream
    val cardColor = MobileColors.Card
    Column(
        Modifier
            .fillMaxWidth()
            .mobileCard(20.dp)
            .padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("播放倍速", color = MobileColors.Ink, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.width(7.dp))
            Box(
                Modifier
                    .clip(RoundedCornerShape(7.dp))
                    .background(MobileColors.CanvasDeep)
                    .border(1.dp, MobileColors.Line, RoundedCornerShape(7.dp))
                    .padding(horizontal = 7.dp, vertical = 2.dp),
            ) {
                Text("最高 3×", color = MobileColors.Muted, fontSize = 10.sp, fontWeight = FontWeight.Medium)
            }
            Spacer(Modifier.weight(1f))
            Text("拖动指针调节", color = MobileColors.Subtle, fontSize = 11.sp)
            Spacer(Modifier.width(8.dp))
            Box(
                Modifier
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(MobileColors.CanvasDeep)
                    .clickable(onClick = onCollapse),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.Close, "收起倍速调节", tint = MobileColors.Muted, modifier = Modifier.size(13.dp))
            }
        }
        Spacer(Modifier.height(4.dp))
        // 仪表盘画布：内部按 240×150 设计坐标等比缩放居中。
        Box(
            Modifier
                .fillMaxWidth()
                .height(172.dp)
                .pointerInput(options) {
                    // 仅圆弧环带（含刻度与游标，半径 80±16 设计单位）且在 150°→30° 扫过范围内才算命中；
                    // 画布空白处、圆心指针区与底部缺口都不响应，避免上下滑动页面时误触调速。
                    fun onArc(pos: Offset, w: Float, h: Float): Boolean {
                        val s = min(w / 240f, h / 150f)
                        val ox = (w - 240f * s) / 2f
                        val oy = (h - 150f * s) / 2f
                        val dx = (pos.x - ox) / s - 120f
                        val dy = (pos.y - oy) / s - 92f
                        val dist = hypot(dx, dy)
                        if (abs(dist - 80f) > 16f) return false
                        var deg = atan2(dy, dx) * 180f / PI.toFloat()
                        if (deg < 0f) deg += 360f
                        return deg >= 146f || deg <= 34f
                    }
                    fun indexAt(pos: Offset, w: Float, h: Float): Int {
                        val s = min(w / 240f, h / 150f)
                        val ox = (w - 240f * s) / 2f
                        val oy = (h - 150f * s) / 2f
                        val vx = (pos.x - ox) / s
                        val vy = (pos.y - oy) / s
                        val dx = vx - 120f
                        val dy = vy - 92f
                        var deg = atan2(dy, dx) * 180f / PI.toFloat()
                        if (deg < 0f) deg += 360f
                        val t = when {
                            deg >= 150f -> (deg - 150f) / 240f
                            deg <= 30f -> (deg + 360f - 150f) / 240f
                            deg < 90f -> 1f
                            else -> 0f
                        }.coerceIn(0f, 1f)
                        return (t * (options.size - 1)).roundToInt().coerceIn(0, options.lastIndex)
                    }
                    // 按下即选中并允许继续拖动：之前只监听 detectDragGestures，
                    // 轻点刻度（尤其最左侧 0.75）不会触发拖动，表现为点了没反应。
                    // 每次手势按下时无视显示值是否相同都发一次：若电视显示 0.75 但实际卡在 1×，
                    // 再次点 0.75 也能把指令重新发给电视校正。
                    awaitEachGesture {
                        var sent: Float? = null
                        fun emit(pos: Offset) {
                            val w = size.width.toFloat()
                            val h = size.height.toFloat()
                            if (!onArc(pos, w, h)) return
                            val value = options[indexAt(pos, w, h)]
                            if (value != sent) {
                                sent = value
                                latestOnSpeed.value(value)
                            }
                        }
                        val down = awaitFirstDown(requireUnconsumed = false)
                        if (!onArc(down.position, size.width.toFloat(), size.height.toFloat())) {
                            // 圆弧外按下不消费事件，交给外层列表正常滚动。
                            return@awaitEachGesture
                        }
                        emit(down.position)
                        drag(down.id) { change ->
                            emit(change.position)
                            change.consume()
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val s = min(size.width / 240f, size.height / 150f)
                val ox = (size.width - 240f * s) / 2f
                val oy = (size.height - 150f * s) / 2f
                fun p(x: Float, y: Float) = Offset(ox + x * s, oy + y * s)
                val cx = 120f
                val cy = 92f
                val r = 80f
                val arcTopLeft = p(cx - r, cy - r)
                val arcSize = Size(r * 2f * s, r * 2f * s)
                val stroke = Stroke(width = 7.dp.toPx(), cap = StrokeCap.Round)
                // 底弧：150° 起顺时针 240°
                drawArc(
                    color = cream,
                    startAngle = 150f,
                    sweepAngle = 240f,
                    useCenter = false,
                    topLeft = arcTopLeft,
                    size = arcSize,
                    style = stroke,
                )
                val deg = 150f + idx * (240f / (options.size - 1))
                if (idx > 0) {
                    drawArc(
                        color = accent,
                        startAngle = 150f,
                        sweepAngle = (deg - 150f).coerceAtLeast(0.1f),
                        useCenter = false,
                        topLeft = arcTopLeft,
                        size = arcSize,
                        style = stroke,
                    )
                }
                // 十档刻度
                val tickStroke = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
                for (i in options.indices) {
                    val a = (150f + i * (240f / (options.size - 1))) * PI.toFloat() / 180f
                    val x1 = cx + 68f * cos(a)
                    val y1 = cy + 68f * sin(a)
                    val x2 = cx + 74f * cos(a)
                    val y2 = cy + 74f * sin(a)
                    drawLine(line, p(x1, y1), p(x2, y2), strokeWidth = tickStroke.width, cap = StrokeCap.Round)
                }
                val rad = deg * PI.toFloat() / 180f
                // 指针
                drawLine(
                    color = accent,
                    start = p(cx, cy),
                    end = p(cx + 58f * cos(rad), cy + 58f * sin(rad)),
                    strokeWidth = 2.6.dp.toPx(),
                    cap = StrokeCap.Round,
                )
                drawCircle(color = accent, radius = 6f * s, center = p(cx, cy))
                // 游标：白底主题描边
                val knob = p(cx + 80f * cos(rad), cy + 80f * sin(rad))
                drawCircle(color = cardColor, radius = 7f * s, center = knob)
                drawCircle(
                    color = accent,
                    radius = 7f * s,
                    center = knob,
                    style = Stroke(width = 3.5f * s),
                )
            }
        }
        Spacer(Modifier.height(2.dp))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.Bottom,
        ) {
            Text(
                formatSpeedReading(speed),
                color = MobileColors.Ink,
                fontSize = 30.sp,
                fontWeight = FontWeight.Bold,
                lineHeight = 32.sp,
            )
            Spacer(Modifier.width(2.dp))
            Text("×", color = MobileColors.Accent, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.width(8.dp))
            Text("当前电视倍速", color = MobileColors.Muted, fontSize = 11.5.sp, modifier = Modifier.padding(bottom = 4.dp))
        }
        Spacer(Modifier.height(12.dp))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf(1f, 1.5f, 2f, 3f).forEach { preset ->
                val active = speed == preset
                Box(
                    Modifier
                        .weight(1f)
                        .height(36.dp)
                        .clip(RoundedCornerShape(11.dp))
                        .background(if (active) MobileColors.Accent else MobileColors.CanvasDeep)
                        .border(1.dp, if (active) MobileColors.Accent else MobileColors.Line, RoundedCornerShape(11.dp))
                        .clickable { if (!active) onSpeed(preset) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        formatSpeedShort(preset),
                        color = if (active) Color.White else MobileColors.Ink,
                        fontSize = 12.5.sp,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                    )
                }
            }
        }
    }
}

/** 睡眠定时面板：时长/集数步进 + 长按连发 + 直接输入 + 到点动作。 */
@Composable
private fun LanSleepPanel(
    sleep: LanSleepUi,
    onApply: (mode: Int, value: Int, action: Int) -> Unit,
    onCancel: () -> Unit,
    onCollapse: () -> Unit,
) {
    var mode by remember {
        mutableIntStateOf(
            if (sleep.active && sleep.mode != LanModels.Sleep.OFF) sleep.mode else LanModels.Sleep.MINUTES,
        )
    }
    var minutes by remember {
        mutableIntStateOf(if (sleep.active && sleep.isMinutes) sleep.value.coerceIn(10, 999) else 30)
    }
    var episodes by remember {
        mutableIntStateOf(
            if (sleep.active && sleep.mode == LanModels.Sleep.EPISODES) sleep.value.coerceIn(1, 999) else 3,
        )
    }
    var action by remember { mutableIntStateOf(LanModels.Sleep.action(sleep.action)) }
    var inputInvalid by remember { mutableStateOf(false) }
    // 电视端状态变化（如另一端改了定时）时把草稿对齐到真实值。
    LaunchedEffect(sleep.active, sleep.mode, sleep.value, sleep.action) {
        if (!sleep.active) return@LaunchedEffect
        if (sleep.mode != LanModels.Sleep.OFF) mode = sleep.mode
        when (sleep.mode) {
            LanModels.Sleep.MINUTES -> minutes = sleep.value.coerceIn(10, 999)
            LanModels.Sleep.EPISODES -> episodes = sleep.value.coerceIn(1, 999)
        }
        action = LanModels.Sleep.action(sleep.action)
    }
    val isMinutes = mode == LanModels.Sleep.MINUTES
    val value = if (isMinutes) minutes else episodes
    val unit = if (isMinutes) "分钟" else "集"

    fun normalize(raw: Int, minutesMode: Boolean): Int =
        if (minutesMode) ((raw.coerceIn(10, 999) + 5) / 10 * 10).coerceIn(10, 999)
        else raw.coerceIn(1, 999)

    Column(
        Modifier
            .fillMaxWidth()
            .mobileCard(20.dp)
            .padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("睡眠定时", color = MobileColors.Ink, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.width(8.dp))
            Box(
                Modifier
                    .clip(RoundedCornerShape(7.dp))
                    .background(if (sleep.active) MobileColors.SoftAccent else MobileColors.CanvasDeep)
                    .border(
                        1.dp,
                        if (sleep.active) MobileColors.AccentBorder else MobileColors.Line,
                        RoundedCornerShape(7.dp),
                    )
                    .padding(horizontal = 8.dp, vertical = 2.dp),
            ) {
                Text(
                    sleep.stateText,
                    color = if (sleep.active) MobileColors.AccentText else MobileColors.Muted,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Spacer(Modifier.weight(1f))
            Box(
                Modifier
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(MobileColors.CanvasDeep)
                    .clickable(onClick = onCollapse),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.Close, "收起睡眠定时调节", tint = MobileColors.Muted, modifier = Modifier.size(13.dp))
            }
        }
        Spacer(Modifier.height(12.dp))
        // 计时方式
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(MobileColors.CanvasDeep)
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            listOf("按时长" to LanModels.Sleep.MINUTES, "按集数" to LanModels.Sleep.EPISODES).forEach { (label, m) ->
                val active = mode == m
                Box(
                    Modifier
                        .weight(1f)
                        .height(34.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(if (active) MobileColors.Card else Color.Transparent)
                        .clickable { mode = m },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        label,
                        color = if (active) MobileColors.Ink else MobileColors.Muted,
                        fontSize = 12.5.sp,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                    )
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        // 步进器：数字与单位居中排布
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LanSleepStepButton("−", if (isMinutes) "减少十分钟" else "减少一集") {
                if (isMinutes) minutes = normalize(minutes - 10, true)
                else episodes = normalize(episodes - 1, false)
            }
            Spacer(Modifier.width(18.dp))
            LanSleepNumberBox(
                value = value,
                unit = unit,
                minValue = if (isMinutes) 10 else 1,
                onCommit = { raw ->
                    if (isMinutes) minutes = normalize(raw.coerceAtLeast(10), true)
                    else episodes = normalize(raw.coerceAtLeast(1), false)
                },
                onValidityChange = { inputInvalid = it },
            )
            Spacer(Modifier.width(18.dp))
            LanSleepStepButton("+", if (isMinutes) "增加十分钟" else "增加一集") {
                if (isMinutes) minutes = normalize(minutes + 10, true)
                else episodes = normalize(episodes + 1, false)
            }
        }
        Spacer(Modifier.height(9.dp))
        Text(
            when {
                inputInvalid && isMinutes -> "时长不能少于 10 分钟，请重新输入"
                inputInvalid -> "集数不能少于 1 集，请重新输入"
                isMinutes -> "10–999 分钟 · 每步 10 分钟 · 可长按或直接输入"
                else -> "1–999 集 · 每步 1 集 · 当前集算第 1 集"
            },
            color = if (inputInvalid) MobileColors.Danger else MobileColors.Subtle,
            fontSize = 11.sp,
            fontWeight = if (inputInvalid) FontWeight.SemiBold else FontWeight.Normal,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(14.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("到点后", color = MobileColors.Muted, fontSize = 12.sp)
            Spacer(Modifier.width(10.dp))
            Row(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(11.dp))
                    .background(MobileColors.CanvasDeep)
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                listOf("暂停播放" to LanModels.Sleep.ACTION_PAUSE, "息屏待机" to LanModels.Sleep.ACTION_EXIT)
                    .forEach { (label, a) ->
                        val active = action == a
                        Box(
                            Modifier
                                .weight(1f)
                                .height(32.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (active) MobileColors.Card else Color.Transparent)
                                .clickable { action = a },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                label,
                                color = if (active) MobileColors.Ink else MobileColors.Muted,
                                fontSize = 12.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                            )
                        }
                    }
            }
        }
        Spacer(Modifier.height(14.dp))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            Box(
                Modifier
                    .weight(1f)
                    .height(46.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(if (inputInvalid) MobileColors.Line else MobileColors.Accent)
                    .clickable(enabled = !inputInvalid) { onApply(mode, value, action) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    if (sleep.active) "更新定时" else "开启定时",
                    color = Color.White,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            if (sleep.active) {
                Box(
                    Modifier
                        .height(46.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(MobileColors.Card)
                        .border(1.dp, MobileColors.Line, RoundedCornerShape(14.dp))
                        .clickable(onClick = onCancel)
                        .padding(horizontal = 18.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("取消", color = MobileColors.Ink, fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
                }
            }
        }
    }
}

/** 睡眠数值输入：单击输入，输入合法时实时生效；小于下限的输入被拦截，失焦/完成时回退到当前有效值。 */
@Composable
private fun LanSleepNumberBox(
    value: Int,
    unit: String,
    minValue: Int,
    onCommit: (Int) -> Unit,
    onValidityChange: (Boolean) -> Unit = {},
) {
    val focusManager = LocalFocusManager.current
    val focusRequester = remember { FocusRequester() }
    var editing by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf(value.toString()) }
    var invalid by remember { mutableStateOf(false) }
    fun setInvalid(next: Boolean) {
        if (invalid != next) {
            invalid = next
            onValidityChange(next)
        }
    }
    LaunchedEffect(value, unit, minValue) {
        if (!editing) {
            text = value.toString()
            setInvalid(false)
        }
    }
    Row(
        Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(MobileColors.CanvasDeep)
            .border(1.dp, if (invalid) MobileColors.Danger else MobileColors.Line, RoundedCornerShape(12.dp))
            .clickable {
                editing = true
                focusRequester.requestFocus()
            }
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Box(Modifier.widthIn(min = 34.dp, max = 56.dp), contentAlignment = Alignment.Center) {
            BasicTextField(
                value = text,
                onValueChange = { raw ->
                    val digits = raw.filter { it.isDigit() }.take(3)
                    text = digits
                    val parsed = digits.toIntOrNull()
                    val tooSmall = parsed != null && parsed < minValue
                    setInvalid(tooSmall)
                    if (parsed != null && parsed >= minValue) onCommit(parsed)
                },
                modifier = Modifier
                    .focusRequester(focusRequester)
                    .onFocusChanged { state ->
                        if (state.isFocused) {
                            editing = true
                        } else if (editing) {
                            editing = false
                            val parsed = text.toIntOrNull()
                            if (parsed != null && parsed >= minValue) onCommit(parsed)
                            text = value.toString()
                            setInvalid(false)
                        }
                    },
                singleLine = true,
                textStyle = TextStyle(
                    color = if (invalid) MobileColors.Danger else MobileColors.Ink,
                    fontSize = 27.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                ),
                cursorBrush = SolidColor(if (invalid) MobileColors.Danger else MobileColors.Accent),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
            )
        }
        Spacer(Modifier.width(4.dp))
        Text(unit, color = MobileColors.Muted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
}

/**
 * 步进按钮：单击一步，长按 420ms 后每 70ms 连发。
 * 单击必须直接走 clickable 的 onClick：之前把「点一步」放在 LaunchedEffect(pressed) 里，
 * 快速点按时 press/release 落在同一帧内会被合并，pressed 从未被观测到 true，点了完全没反应。
 */
@Composable
private fun LanSleepStepButton(label: String, desc: String, onStep: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val latestStep = rememberUpdatedState(onStep)
    // 长按连发触发后置位，松手时 clickable 的 onClick 不再重复加一步。
    var repeated by remember { mutableStateOf(false) }
    LaunchedEffect(pressed) {
        if (!pressed) return@LaunchedEffect
        delay(420)
        repeated = true
        while (true) {
            latestStep.value()
            delay(70)
        }
    }
    Box(
        Modifier
            .size(44.dp)
            .clip(CircleShape)
            .background(MobileColors.CanvasDeep)
            .border(1.dp, MobileColors.Line, CircleShape)
            .clickable(interactionSource = interaction, indication = null) {
                if (repeated) repeated = false else latestStep.value()
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = MobileColors.Ink, fontSize = 20.sp, fontWeight = FontWeight.Medium)
    }
}

// ──────────────────────────────────────────────────────────────────────────────
// 四、互动弹幕
// ──────────────────────────────────────────────────────────────────────────────

/** 候选来源：区分「此刻没显示」「此刻正常显示」、评论与本地兜底，供分层展示与优先级调度。 */
internal enum class LanDanmakuSource {
    DROPPED_FOCUS,
    DROPPED_SCROLL,
    VISIBLE_OFFICIAL,
    COMMENT,
    LOCAL,
}

internal data class LanDanmakuCandidate(
    val tag: String,
    val text: String,
    val repeat: Int,
    /** 官方弹幕在片中的时间点；评论与本地兜底候选为 -1。 */
    val offsetMs: Long = -1L,
    val source: LanDanmakuSource = LanDanmakuSource.LOCAL,
    /** 仅焦点官方弹幕携带其原始 ×N；选中时联动下方热度值，候选条目自身不单独显示热度。 */
    val focusHeat: Int? = null,
)

/** 本地候选池：用尽前不重复，支持跳过已发送/已丢弃的弹幕。 */
/**
 * 本地兜底候选池：50 条、按 5 层各 10 条分层（情绪共鸣 / 吐槽 / 打卡 / 剧情预测 / 互动提问）。
 * 仅在电视端没有此刻的真实官方弹幕时启用，避免固定池与剧情脱节或反复出现同一组开头。
 */
internal fun lanDanmakuLayerGroups(episode: Int): List<List<LanDanmakuCandidate>> {
    val ep = episode.coerceAtLeast(1)
    return listOf(
        listOf(
            LanDanmakuCandidate("情绪共鸣", "他忍这一下，我眼泪先下来了", 22),
            LanDanmakuCandidate("情绪共鸣", "这眼神谁顶得住啊", 20),
            LanDanmakuCandidate("情绪共鸣", "这波反转我直接看跪了", 18),
            LanDanmakuCandidate("情绪共鸣", "明明什么都没说，却比台词更戳心", 26),
            LanDanmakuCandidate("情绪共鸣", "突然被这一幕狠狠共情了", 16),
            LanDanmakuCandidate("情绪共鸣", "憋住的眼泪在这一秒全崩了", 28),
            LanDanmakuCandidate("情绪共鸣", "这一跪，跪出了半壁江山", 32),
            LanDanmakuCandidate("情绪共鸣", "看得我手心都攥出汗了", 14),
            LanDanmakuCandidate("情绪共鸣", "BGM 一响，DNA 动了", 24),
            LanDanmakuCandidate("情绪共鸣", "这段安静得让人不敢出声", 19),
        ),
        listOf(
            LanDanmakuCandidate("吐槽", "反派的眼神已经不对劲了", 3),
            LanDanmakuCandidate("吐槽", "编剧你出来，我保证不打你", 2),
            LanDanmakuCandidate("吐槽", "这剪辑是不是把关键三分钟剪没了", 5),
            LanDanmakuCandidate("吐槽", "主角这波操作我属实没看懂", 4),
            LanDanmakuCandidate("吐槽", "配角工具人得也太明显了吧", 6),
            LanDanmakuCandidate("吐槽", "台词写得像在赶 KPI", 3),
            LanDanmakuCandidate("吐槽", "刚立的 flag 一秒就倒了", 7),
            LanDanmakuCandidate("吐槽", "这反转我猜到了，但没猜到这么草率", 5),
            LanDanmakuCandidate("吐槽", "镜头切得我脖子都跟不上", 4),
            LanDanmakuCandidate("吐槽", "反派话这么多，难怪输", 8),
        ),
        listOf(
            LanDanmakuCandidate("打卡", "第 $ep 集打卡，追更不迷路", 9),
            LanDanmakuCandidate("打卡", "第 $ep 集封神场面，合影留念", 11),
            LanDanmakuCandidate("打卡", "名场面打卡，前方高能预警", 10),
            LanDanmakuCandidate("打卡", "来报道了，今天也没落下第 $ep 集", 7),
            LanDanmakuCandidate("打卡", "睡前刷完第 $ep 集，满足", 8),
            LanDanmakuCandidate("打卡", "这段我能反复看十遍", 13),
            LanDanmakuCandidate("打卡", "第 $ep 集留个爪，回头二刷", 6),
            LanDanmakuCandidate("打卡", "蹲到第 $ep 集了，进度条稳住", 9),
            LanDanmakuCandidate("打卡", "一周追平，来签个到", 12),
            LanDanmakuCandidate("打卡", "沙发前排，第 $ep 集开刷", 10),
        ),
        listOf(
            LanDanmakuCandidate("剧情预测", "别眨眼！下一句台词有反转", 15),
            LanDanmakuCandidate("剧情预测", "等下！他刚才是不是笑了", 11),
            LanDanmakuCandidate("剧情预测", "我赌这块玉佩后面一定有大用", 13),
            LanDanmakuCandidate("剧情预测", "这人绝对没那么简单，坐等揭底", 17),
            LanDanmakuCandidate("剧情预测", "按这个节奏，下集该摊牌了", 14),
            LanDanmakuCandidate("剧情预测", "背景里的线索有人发现吗", 10),
            LanDanmakuCandidate("剧情预测", "这个细节埋得太深了，后面必收", 12),
            LanDanmakuCandidate("剧情预测", "盲猜他俩早就认识", 16),
            LanDanmakuCandidate("剧情预测", "前方核能，非战斗人员请撤离", 21),
            LanDanmakuCandidate("剧情预测", "感觉马上要有一场大戏", 18),
        ),
        listOf(
            LanDanmakuCandidate("互动提问", "有没有人和我一样看到这儿屏住呼吸的", 9),
            LanDanmakuCandidate("互动提问", "你们说这算不算官方发糖", 12),
            LanDanmakuCandidate("互动提问", "追到这集的举个手", 8),
            LanDanmakuCandidate("互动提问", "这段该配什么 BGM，来个懂行的", 7),
            LanDanmakuCandidate("互动提问", "谁猜到结局了，别剧透我先", 10),
            LanDanmakuCandidate("互动提问", "这演技打几分，评论区见", 11),
            LanDanmakuCandidate("互动提问", "二刷的来说说，前面还有哪些伏笔", 9),
            LanDanmakuCandidate("互动提问", "站男主还是站对面，投个票", 13),
            LanDanmakuCandidate("互动提问", "有没有同款一边吃饭一边看哭的", 8),
            LanDanmakuCandidate("互动提问", "下一集你们最想看哪段，先许个愿", 10),
        ),
    )
}

internal fun lanDanmakuPool(episode: Int): List<LanDanmakuCandidate> =
    lanDanmakuLayerGroups(episode).flatten()

/** 按标签分层、按批次轮转抽 3 条候选；[exclude] 为已上屏或已进入待用池的文本，避免重复推荐。 */
internal fun lanDanmakuCandidates(
    batch: Int,
    episode: Int,
    exclude: Set<String> = emptySet(),
): List<LanDanmakuCandidate> {
    val groups = lanDanmakuLayerGroups(episode).map { group ->
        val available = group.filter { it.text !in exclude }
        val shift = if (available.isEmpty()) 0 else ((batch % available.size) + available.size) % available.size
        available.drop(shift) + available.take(shift)
    }.filter { it.isNotEmpty() }
    return DanmakuCandidatePolicy.pickLayered(groups, 3)
}

/**
 * 当前集评论 → 弹幕候选：按点赞降序剔除过长/无效评论并去重。
 * 「热评」仅作展示标签，发送热度仍统一取卡片下方当前值。
 *
 * 评论原文里的平台表情码（如 "[爱慕]"）在这里统一展开成 Unicode emoji：
 * 候选区既用于展示也直接作为发送文本，同一份文本必须在卡片和电视弹幕上可读，
 * 与电视端 DanmakuView 的评论/弹幕链路保持一致（display 幂等，重复转换无副作用）。
 */
internal fun lanCommentCandidates(
    items: List<CommentFocusItem>,
    exclude: Set<String> = emptySet(),
    limit: Int = 30,
): List<LanDanmakuCandidate> {
    val displayExclude = exclude.mapTo(HashSet()) { DanmakuEmoji.display(it) }
    val seen = HashSet<String>()
    return DanmakuCandidatePolicy.filterCommentCandidates(items, exclude, limit)
        .mapIndexedNotNull { index, item ->
            val text = DanmakuEmoji.display(item.text)
            // 展开后可能撞车（如原始码与已展开 emoji 写法不同但展示一致），按展示文本再去重。
            if (text.isBlank() || text in displayExclude || !seen.add(text)) {
                null
            } else {
                LanDanmakuCandidate(
                    tag = if (item.likes >= 100 || index < 3) "热评" else "评论",
                    text = text,
                    repeat = 12,
                    source = LanDanmakuSource.COMMENT,
                )
            }
        }
}

@Composable
internal fun LanDanmakuCard(
    text: String,
    onTextChange: (String) -> Unit,
    repeat: Int,
    onRepeatChange: (Int) -> Unit,
    position: Int,
    onPositionChange: (Int) -> Unit,
    threshold: Int,
    candidates: List<LanDanmakuCandidate>,
    selected: Int,
    onGenerate: () -> Unit,
    onRefresh: () -> Unit,
    onPick: (Int) -> Unit,
    onSend: () -> Unit,
) {
    val heat = repeat.coerceIn(1, 999)
    val hasText = text.isNotBlank()
    val focus = hasText && (threshold == DanmakuPrefs.FOCUS_THRESHOLD_EGG || heat >= threshold)
    var heatText by remember { mutableStateOf(heat.toString()) }
    LaunchedEffect(heat) {
        if (heatText.toIntOrNull() != heat) heatText = heat.toString()
    }
    Column(
        Modifier
            .fillMaxWidth()
            .mobileCard(20.dp)
            .padding(horizontal = 14.dp, vertical = 13.dp),
    ) {
        // 输入内容后才显示焦点预测提示；空输入时不展示多余说明。
        if (hasText) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(11.dp))
                    .background(if (focus) MobileColors.SoftAccent else MobileColors.CanvasDeep)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    if (focus) Icons.Rounded.EmojiEvents else Icons.Rounded.Info,
                    null,
                    tint = if (focus) MobileColors.AccentText else MobileColors.Muted,
                    modifier = Modifier.size(14.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    if (focus) "这条弹幕很醒目，会在电视上放大展示" else "会像普通弹幕一样飘过",
                    color = if (focus) MobileColors.AccentText else MobileColors.Muted,
                    fontSize = 11.5.sp,
                    fontWeight = if (focus) FontWeight.SemiBold else FontWeight.Normal,
                )
            }
            Spacer(Modifier.height(10.dp))
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier
                    .height(38.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MobileColors.CanvasDeep)
                    .border(1.dp, MobileColors.Line, RoundedCornerShape(12.dp))
                    .clickable(onClick = onGenerate)
                    .padding(horizontal = 13.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.AutoAwesome, null, tint = MobileColors.Accent, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    "一键生成弹幕",
                    color = MobileColors.Ink,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }
            Spacer(Modifier.width(8.dp))
            Box(
                Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MobileColors.CanvasDeep)
                    .border(1.dp, MobileColors.Line, RoundedCornerShape(12.dp))
                    .clickable(onClick = onRefresh),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.Refresh, "换一批", tint = MobileColors.Muted, modifier = Modifier.size(16.dp))
            }
        }
        if (candidates.isNotEmpty()) {
            Spacer(Modifier.height(9.dp))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                // 候选展示与下方热度值联动：统一按当前「热度」判断是否醒目，不采用候选自带值。
                val heatFocus = threshold == DanmakuPrefs.FOCUS_THRESHOLD_EGG || heat >= threshold
                candidates.forEachIndexed { index, item ->
                    val active = selected == index
                    val itemFocus = heatFocus
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(11.dp))
                            .background(if (active) MobileColors.SoftAccent else MobileColors.CanvasDeep)
                            .border(
                                1.dp,
                                if (active) MobileColors.AccentBorder else MobileColors.Line,
                                RoundedCornerShape(11.dp),
                            )
                            .clickable { onPick(index) }
                            .padding(horizontal = 10.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(MobileColors.Cream)
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        ) {
                            Text(item.tag, color = MobileColors.AccentText, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        }
                        Spacer(Modifier.width(8.dp))
                        Text(
                            item.text,
                            color = MobileColors.Ink,
                            fontSize = 12.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (itemFocus) {
                            Spacer(Modifier.width(6.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    Icons.Rounded.EmojiEvents,
                                    null,
                                    tint = MobileColors.Gold,
                                    modifier = Modifier.size(11.dp),
                                )
                                Spacer(Modifier.width(2.dp))
                                Text("醒目", color = MobileColors.Gold, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(11.dp))
        // 输入行
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .weight(1f)
                    .height(42.dp)
                    .clip(RoundedCornerShape(13.dp))
                    .background(MobileColors.CanvasDeep)
                    .border(1.dp, MobileColors.Line, RoundedCornerShape(13.dp))
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (text.isEmpty()) {
                    Text("说点什么，发到电视上…", color = MobileColors.Subtle, fontSize = 13.sp)
                }
                BasicTextField(
                    value = text,
                    onValueChange = onTextChange,
                    singleLine = true,
                    textStyle = TextStyle(color = MobileColors.Ink, fontSize = 13.sp),
                    cursorBrush = SolidColor(MobileColors.Accent),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Spacer(Modifier.width(8.dp))
            Box(
                Modifier
                    .size(42.dp)
                    .clip(CircleShape)
                    .background(if (hasText) MobileColors.Accent else MobileColors.Line)
                    .clickable(enabled = hasText, onClick = onSend),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.AutoMirrored.Rounded.Send,
                    "发送到电视",
                    tint = if (hasText) Color.White else MobileColors.Subtle,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        Spacer(Modifier.height(11.dp))
        // 底部：位置三档 + 热度
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(11.dp))
                    .background(MobileColors.CanvasDeep)
                    .border(1.dp, MobileColors.Line, RoundedCornerShape(11.dp))
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                listOf("顶部" to 1, "中部" to 2, "底部" to 3).forEach { (label, pos) ->
                    val active = position == pos
                    Box(
                        Modifier
                            .weight(1f)
                            .height(30.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (active) MobileColors.Card else Color.Transparent)
                            .clickable { onPositionChange(pos) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            label,
                            color = if (active) MobileColors.Ink else MobileColors.Muted,
                            fontSize = 11.5.sp,
                            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                        )
                    }
                }
            }
            Spacer(Modifier.width(8.dp))
            Row(
                Modifier
                    .clip(RoundedCornerShape(11.dp))
                    .background(MobileColors.CanvasDeep)
                    .border(1.dp, MobileColors.Line, RoundedCornerShape(11.dp))
                    .padding(horizontal = 7.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("热度", color = MobileColors.Muted, fontSize = 10.5.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.width(4.dp))
                Box(
                    Modifier
                        .size(24.dp)
                        .clip(CircleShape)
                        .clickable { onRepeatChange((heat - 1).coerceIn(1, 999)) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text("−", color = MobileColors.Ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                }
                BasicTextField(
                    value = heatText,
                    onValueChange = { raw ->
                        val digits = raw.filter { it.isDigit() }.take(3)
                        heatText = digits
                        digits.toIntOrNull()?.let { onRepeatChange(it.coerceIn(1, 999)) }
                    },
                    singleLine = true,
                    textStyle = TextStyle(
                        color = MobileColors.AccentText,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                    ),
                    cursorBrush = SolidColor(MobileColors.Accent),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { if (heatText.isBlank()) heatText = heat.toString() }),
                    modifier = Modifier
                        .width(34.dp)
                        .onFocusChanged { state ->
                            if (!state.isFocused && heatText.isBlank()) heatText = heat.toString()
                        },
                )
                Box(
                    Modifier
                        .size(24.dp)
                        .clip(CircleShape)
                        .clickable { onRepeatChange((heat + 1).coerceIn(1, 999)) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text("+", color = MobileColors.Ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

// ──────────────────────────────────────────────────────────────────────────────
// 五、更多服务
// ──────────────────────────────────────────────────────────────────────────────

@Composable
internal fun LanServicesSection(
    onHandoffToTv: () -> Unit,
    onPickFile: () -> Unit,
    onSync: () -> Unit,
    needUpdateTv: Boolean,
    tvVersionName: String,
    localVersionName: String,
    onUpdateTv: () -> Unit,
    onOpenAdb: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            LanToolCard(Icons.Rounded.Cast, "视频流转", Modifier.weight(1f), onClick = onHandoffToTv)
            LanToolCard(Icons.Rounded.FolderOpen, "传送文件", Modifier.weight(1f), onClick = onPickFile)
            LanToolCard(Icons.Rounded.CloudSync, "数据同步", Modifier.weight(1f), onClick = onSync)
        }
        if (needUpdateTv) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .mobileCard(18.dp)
                    .clickable(onClick = onUpdateTv)
                    .padding(horizontal = 13.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LanServiceIcon(Icons.Rounded.Download, gold = true)
                Spacer(Modifier.width(11.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        "更新电视红果TV",
                        color = MobileColors.Ink,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "推送本机安装包 · 不清除观看数据",
                        color = MobileColors.Muted,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(2.dp))
                    // 版本号（尤其 debug 构建名）可能很长：单独占一行并省略，绝不挤压/撑破整行卡片。
                    Text(
                        "$tvVersionName → $localVersionName",
                        color = MobileColors.AccentText,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(6.dp))
                Icon(Icons.Rounded.ChevronRight, null, tint = MobileColors.Subtle, modifier = Modifier.size(16.dp))
            }
        }
        LanAdbEntryCard(onClick = onOpenAdb)
    }
}

@Composable
private fun LanToolCard(
    icon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Column(
        modifier
            .mobileCard(18.dp)
            .clickable(onClick = onClick)
            .padding(vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .size(38.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(MobileColors.CanvasDeep)
                .border(1.dp, MobileColors.Line, RoundedCornerShape(12.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, tint = MobileColors.Ink, modifier = Modifier.size(18.dp))
        }
        Spacer(Modifier.height(8.dp))
        Text(label, color = MobileColors.Ink, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
private fun LanServiceIcon(icon: ImageVector, gold: Boolean) {
    val tint = if (gold) MobileColors.Gold else MobileColors.Accent
    val bg = if (gold) MobileColors.Gold.copy(alpha = 0.16f) else MobileColors.SoftAccent
    Box(
        Modifier
            .size(36.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(bg),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, null, tint = tint, modifier = Modifier.size(18.dp))
    }
}

/** ADB 入口卡：状态取自 AdbLink，与红果TV 配对互相独立；进入页面期间每 15s 轻量探活。 */
@Composable
internal fun LanAdbEntryCard(onClick: () -> Unit) {
    val adb by AdbLink.status.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) {
        while (true) {
            if (AdbLink.status.value.connected) AdbLink.probeAlive()
            delay(15_000L)
        }
    }
    val connected = adb.connected
    Row(
        Modifier
            .fillMaxWidth()
            .mobileCard(18.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 13.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LanServiceIcon(Icons.Rounded.Terminal, gold = !connected)
        Spacer(Modifier.width(11.dp))
        Column(Modifier.weight(1f)) {
            Text(
                if (connected) "ADB 调试台" else "连接安卓电视（ADB）",
                color = MobileColors.Ink,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                if (connected) {
                    val hostSuffix = adb.host.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                    "已连接$hostSuffix"
                } else {
                    "未连接 · 全局遥控、截屏录屏与应用管理，不依赖红果TV"
                },
                color = MobileColors.Muted,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        Box(
            Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(if (connected) MobileColors.SoftAccent else MobileColors.Cream)
                .padding(horizontal = 8.dp, vertical = 3.dp),
        ) {
            Text(
                if (connected) "正常" else "未连接",
                color = if (connected) MobileColors.AccentText else MobileColors.Muted,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.Bold,
            )
        }
        Icon(Icons.Rounded.ChevronRight, null, tint = MobileColors.Subtle, modifier = Modifier.size(16.dp))
    }
}

/** 未连接页底部：连上后可以做什么（安静地说明，不放按钮）。 */
@Composable
internal fun LanCapabilityStrip() {
    Column(
        Modifier
            .fillMaxWidth()
            .mobileCard(20.dp)
            .padding(horizontal = 16.dp, vertical = 15.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("连上后可以", color = MobileColors.Ink, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.weight(1f))
            Text("全程局域网 · 不经云端", color = MobileColors.Subtle, fontSize = 10.5.sp)
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            LanCapabilityBadge(Icons.Rounded.CastConnected, "视频流转", Modifier.weight(1f))
            LanCapabilityBadge(Icons.Rounded.PlayArrow, "副屏播控", Modifier.weight(1f))
            LanCapabilityBadge(Icons.Rounded.CloudSync, "数据同步", Modifier.weight(1f))
            LanCapabilityBadge(Icons.Rounded.FolderOpen, "传送文件", Modifier.weight(1f))
        }
    }
}

@Composable
private fun RowScope.LanCapabilityBadge(icon: ImageVector, title: String, modifier: Modifier = Modifier) {
    Column(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .padding(vertical = 7.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, contentDescription = null, tint = MobileColors.Muted, modifier = Modifier.size(17.dp))
        Spacer(Modifier.height(3.dp))
        Text(title, color = MobileColors.Muted, fontSize = 10.5.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

// ──────────────────────────────────────────────────────────────────────────────
// 六、进度胶囊（逐帧外推 + 拖动 seek）
// ──────────────────────────────────────────────────────────────────────────────

@Composable
internal fun LanGlassProgressCapsule(
    positionMs: Long,
    durationMs: Long,
    playing: Boolean,
    onSeek: (Long) -> Unit,
) {
    val latest = rememberUpdatedState(Triple(positionMs, durationMs, playing))
    val shownMs = remember { mutableLongStateOf(positionMs) }
    var dragging by remember { mutableStateOf(false) }
    var dragRatio by remember { mutableFloatStateOf(0f) }
    val draggingNow = rememberUpdatedState(dragging)
    // 松手后先钉在用户拖到的位置，等电视心跳把新 pos 追上来再交还外推，
    // 避免「松手→弹回旧位置→下一拍心跳再猛跳到目标」的回跳。
    var settleTargetMs by remember { mutableLongStateOf(-1L) }
    var settleUntil by remember { mutableLongStateOf(0L) }

    LaunchedEffect(Unit) {
        var displayMs = -1L
        var lastDur = 0L
        var lastPos = -1L
        var posStallMs = 0L
        var lastFrameNanos = System.nanoTime()
        while (true) {
            val now = System.nanoTime()
            val dt = ((now - lastFrameNanos) / 1_000_000L).coerceIn(0L, 100L)
            lastFrameNanos = now
            val (pos, dur, isPlaying) = latest.value
            if (dur <= 0L) {
                displayMs = -1L
                lastDur = 0L
                lastPos = -1L
                posStallMs = 0L
                shownMs.value = 0L
            } else if (settleTargetMs >= 0L) {
                // 心跳已追到目标附近或接管超时，交还正常线性外推
                if (abs(pos - settleTargetMs) < 2_000L || System.currentTimeMillis() > settleUntil) {
                    settleTargetMs = -1L
                    displayMs = pos
                    lastDur = dur
                    lastPos = pos
                    posStallMs = 0L
                } else {
                    displayMs = settleTargetMs
                    shownMs.value = displayMs.coerceIn(0L, dur)
                    withFrameNanos { }
                    continue
                }
            }
            if (dur > 0L) {
                // 首次、切集（时长变化）或大幅跳变（seek / 跨端同步）才重新锚定真实位置
                if (lastDur != dur || displayMs < 0L || abs(pos - displayMs) > 3_000L) {
                    displayMs = pos
                    lastDur = dur
                }
                // 心跳正常时（1.5s 一拍）posStallMs 不超过 1.5s，显示最多领先 1.6s；
                // 心跳偶发漏拍/调度停顿时，允许继续按帧外推最多领先 5s；暂停/缓冲/拖动严格冻结。
                posStallMs = if (pos == lastPos) posStallMs + dt else 0L
                lastPos = pos
                val normalCeiling = (pos + 1_600L).coerceAtMost(dur)
                val ceiling = if (isPlaying && !draggingNow.value && posStallMs > 1_500L) {
                    (pos + 5_000L).coerceAtMost(dur)
                } else normalCeiling
                displayMs = if (isPlaying && !draggingNow.value) {
                    (displayMs + dt).coerceAtMost(ceiling)
                } else displayMs.coerceAtMost(normalCeiling)
                shownMs.value = displayMs.coerceIn(0L, dur)
            }
            withFrameNanos { }
        }
    }

    val ratio = if (dragging) dragRatio.coerceIn(0f, 1f)
    else if (durationMs > 0L) (shownMs.value.toFloat() / durationMs).coerceIn(0f, 1f)
    else 0f
    val displayTime = if (dragging) (ratio * durationMs).toLong() else shownMs.value
    val gold = MobileColors.Gold
    val accentBright = MobileColors.AccentBright
    val ink = MobileColors.Ink
    val muted = MobileColors.Muted
    val line = MobileColors.Line
    val isDark = LocalMobilePalette.current.isDark

    Box(
        Modifier
            .fillMaxWidth()
            .height(46.dp)
            .clip(RoundedCornerShape(23.dp))
            .background(MobileColors.CanvasDeep)
            .border(1.dp, line, RoundedCornerShape(23.dp))
            .padding(horizontal = 13.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        // 内高光：胶囊顶部一条极细柔光，玻璃质感（日间换成白色高光以免暗沉）
        Box(
            Modifier
                .fillMaxWidth(0.86f)
                .height(1.dp)
                .clip(RoundedCornerShape(1.dp))
                .align(Alignment.TopCenter)
                .background(
                    Brush.horizontalGradient(
                        listOf(
                            Color.Transparent,
                            if (isDark) Color.White.copy(alpha = 0.16f) else Color.White.copy(alpha = 0.85f),
                            Color.Transparent,
                        ),
                    ),
                ),
        )
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                formatLanTime(displayTime),
                color = if (dragging) ink else ink.copy(alpha = 0.92f),
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.width(10.dp))
            Box(
                Modifier
                    .weight(1f)
                    .height(28.dp)
                    .pointerInput(durationMs) {
                        // 位置目标与发送时刻分开记录，节流按真实发送时间判断，避免拖拽刷屏 SEEK。
                        var lastSentTarget = -1L
                        var lastSentAt = 0L
                        fun seekAt(x: Float, width: Int) {
                            val r = (x / width.coerceAtLeast(1)).coerceIn(0f, 1f)
                            dragRatio = r
                            val target = (r * durationMs).toLong()
                            val now = System.currentTimeMillis()
                            if (abs(target - lastSentTarget) > 800L && now - lastSentAt > 120L) {
                                lastSentTarget = target
                                lastSentAt = now
                                onSeek(target)
                            }
                        }
                        fun settle() {
                            dragging = false
                            val target = (dragRatio * durationMs).toLong()
                            if (target >= 0L) {
                                shownMs.value = target.coerceIn(0L, durationMs)
                                settleTargetMs = target
                                settleUntil = System.currentTimeMillis() + 4_000L
                                if (abs(target - lastSentTarget) > 200L) onSeek(target)
                            }
                            lastSentTarget = -1L
                            lastSentAt = 0L
                        }
                        detectHorizontalDragGestures(
                            onDragStart = {
                                dragging = true
                                settleTargetMs = -1L
                                lastSentTarget = -1L
                                lastSentAt = 0L
                                seekAt(it.x, size.width)
                            },
                            onDragEnd = { settle() },
                            onDragCancel = { settle() },
                        ) { change, _ -> seekAt(change.position.x, size.width) }
                    },
            ) {
                Canvas(Modifier.fillMaxSize()) {
                    val cy = size.height / 2f
                    val barH = 4.dp.toPx()
                    drawRoundRect(
                        color = line.copy(alpha = 0.9f),
                        topLeft = Offset(0f, cy - barH / 2f),
                        size = Size(size.width, barH),
                        cornerRadius = CornerRadius(barH / 2f),
                    )
                    val filled = (size.width * ratio).coerceIn(0f, size.width)
                    if (filled > 0f) {
                        drawRoundRect(
                            brush = Brush.horizontalGradient(listOf(gold, accentBright)),
                            topLeft = Offset(0f, cy - barH / 2f),
                            size = Size(filled, barH),
                            cornerRadius = CornerRadius(barH / 2f),
                        )
                    }
                    val cx = filled.coerceIn(0f, size.width)
                    val outerR = if (dragging) 8.5.dp.toPx() else 6.5.dp.toPx()
                    val innerR = if (dragging) 4.5.dp.toPx() else 3.dp.toPx()
                    drawCircle(color = Color.White.copy(alpha = 0.28f), radius = outerR, center = Offset(cx, cy))
                    drawCircle(color = Color.White, radius = innerR, center = Offset(cx, cy))
                }
            }
            Spacer(Modifier.width(10.dp))
            Text(
                formatLanTime(durationMs),
                color = muted,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

// ──────────────────────────────────────────────────────────────────────────────
// 七、应用内遥控：方向圆盘 + 音量（沿用实际档位换算）
// ──────────────────────────────────────────────────────────────────────────────

/** 环形触控盘：单击方向键 / 滑动连续发方向键（节流 110ms）；中心「确定」。 */
@Composable
internal fun LanRemoteDial(onKey: (Int) -> Unit) {
    var activeDir by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    fun fire(code: Int, dir: Int) {
        activeDir = dir
        onKey(code)
        scope.launch {
            delay(240)
            if (activeDir == dir) activeDir = 0
        }
    }
    val accentColor = MobileColors.Accent
    val mutedColor = MobileColors.Muted
    @Composable
    fun DialArrow(label: String, dir: Int, code: Int, fontSize: androidx.compose.ui.unit.TextUnit, modifier: Modifier) {
        Box(
            modifier
                .size(54.dp)
                .clip(CircleShape)
                .background(
                    if (activeDir == dir) accentColor.copy(alpha = 0.16f) else Color.Transparent,
                    CircleShape,
                )
                .clickable { fire(code, dir) },
            contentAlignment = Alignment.Center,
        ) {
            Text(
                label,
                color = if (activeDir == dir) accentColor else mutedColor,
                fontSize = fontSize,
                fontWeight = FontWeight.Bold,
            )
        }
    }
    Box(
        Modifier
            .fillMaxWidth()
            .height(188.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(188.dp)
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        colors = listOf(MobileColors.SoftAccent.copy(alpha = 0.55f), MobileColors.CanvasDeep),
                    ),
                )
                .border(1.dp, MobileColors.Line, CircleShape)
                .pointerInput(onKey) {
                    val threshold = 14.dp.toPx()
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        // 按下即消费：外层是 verticalScroll，不拦截的话滑动会被当成翻页滚走。
                        down.consume()
                        var accX = 0f
                        var accY = 0f
                        var lastAt = 0L
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            val dx = change.position.x - change.previousPosition.x
                            val dy = change.position.y - change.previousPosition.y
                            change.consume()
                            if (!change.pressed) break
                            accX += dx
                            accY += dy
                            val now = System.currentTimeMillis()
                            if (now - lastAt >= 110L &&
                                (abs(accX) >= threshold || abs(accY) >= threshold)
                            ) {
                                if (abs(accX) >= abs(accY)) {
                                    if (accX > 0) fire(android.view.KeyEvent.KEYCODE_DPAD_RIGHT, 4)
                                    else fire(android.view.KeyEvent.KEYCODE_DPAD_LEFT, 3)
                                    accX = 0f
                                } else {
                                    if (accY > 0) fire(android.view.KeyEvent.KEYCODE_DPAD_DOWN, 2)
                                    else fire(android.view.KeyEvent.KEYCODE_DPAD_UP, 1)
                                    accY = 0f
                                }
                                lastAt = now
                            }
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            DialArrow("⌃", 1, android.view.KeyEvent.KEYCODE_DPAD_UP, 20.sp, Modifier.align(Alignment.TopCenter).padding(top = 4.dp))
            DialArrow("⌄", 2, android.view.KeyEvent.KEYCODE_DPAD_DOWN, 20.sp, Modifier.align(Alignment.BottomCenter).padding(bottom = 4.dp))
            DialArrow("‹", 3, android.view.KeyEvent.KEYCODE_DPAD_LEFT, 22.sp, Modifier.align(Alignment.CenterStart).padding(start = 4.dp))
            DialArrow("›", 4, android.view.KeyEvent.KEYCODE_DPAD_RIGHT, 22.sp, Modifier.align(Alignment.CenterEnd).padding(end = 4.dp))
            Box(
                Modifier
                    .size(68.dp)
                    .clip(CircleShape)
                    .background(MobileColors.Accent)
                    .clickable { fire(android.view.KeyEvent.KEYCODE_DPAD_CENTER, 5) },
                contentAlignment = Alignment.Center,
            ) {
                Text("确定", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

/**
 * 音量调节：±1 档、滑轨、静音/恢复、实时数值。
 * 优先按电视上报的实际系统音量档位（volumeLevel / volumeMax）换算；旧版电视只报百分比时回退 0..100。
 */
@Composable
internal fun LanRemoteVolumeRow(
    volume: Int,
    volumeLevel: Int,
    volumeMax: Int,
    onVolume: (Int) -> Unit,
) {
    val useActual = volumeMax in 1..1000
    val scaleMax = if (useActual) volumeMax else 100
    val incoming = if (useActual) {
        when {
            volumeLevel in 0..scaleMax -> volumeLevel
            volume in 0..100 -> LanModels.volumeLevel(volume, scaleMax).coerceIn(0, scaleMax)
            else -> -1
        }
    } else {
        volume.takeIf { it in 0..100 } ?: -1
    }
    var local by remember(scaleMax) { mutableIntStateOf(if (incoming >= 0) incoming else scaleMax / 2) }
    var lastNonZero by remember(scaleMax) {
        mutableIntStateOf(
            when {
                incoming > 0 -> incoming
                incoming == 0 -> maxOf(1, scaleMax / 2)
                else -> scaleMax / 2
            },
        )
    }
    var lastInteractAt by remember { mutableStateOf(0L) }
    LaunchedEffect(volume, volumeLevel, volumeMax) {
        if (incoming >= 0 && System.currentTimeMillis() - lastInteractAt > 1_500L) {
            local = incoming
            if (incoming > 0) lastNonZero = incoming
        }
    }
    // 对外仍发送 0..100 百分比（兼容旧版电视）；四舍五入保证实际档位能精确往返。
    fun toPercent(level: Int): Int =
        if (useActual) LanModels.volumePercent(level, scaleMax).coerceIn(0, 100) else level.coerceIn(0, 100)
    fun apply(target: Int) {
        val v = target.coerceIn(0, scaleMax)
        local = v
        if (v > 0) lastNonZero = v
        lastInteractAt = System.currentTimeMillis()
        onVolume(toPercent(v))
    }
    val lineColor = MobileColors.Line
    val accentColor = MobileColors.Accent
    val softAccent = MobileColors.SoftAccent
    val inkColor = MobileColors.Ink
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(MobileColors.CanvasDeep)
            .border(1.dp, MobileColors.Line, RoundedCornerShape(14.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LanVolumeStepButton("−") { apply(local - 1) }
        Spacer(Modifier.width(8.dp))
        Icon(
            if (local == 0) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
            contentDescription = if (local == 0) "取消静音" else "静音",
            tint = MobileColors.Muted,
            modifier = Modifier
                .size(18.dp)
                .clickable { apply(if (local == 0) lastNonZero else 0) },
        )
        Spacer(Modifier.width(8.dp))
        Box(
            Modifier
                .weight(1f)
                .height(26.dp)
                .pointerInput(scaleMax) {
                    var lastSent = -1
                    var lastAt = 0L
                    fun applyAt(x: Float, width: Int) {
                        val target = ((x / width.coerceAtLeast(1)).coerceIn(0f, 1f) * scaleMax).roundToInt()
                        val now = System.currentTimeMillis()
                        local = target
                        if (target > 0) lastNonZero = target
                        lastInteractAt = now
                        if (target != lastSent && now - lastAt > 100L) {
                            lastSent = target
                            lastAt = now
                            onVolume(toPercent(target))
                        }
                    }
                    detectHorizontalDragGestures(
                        onDragStart = { lastSent = -1; lastAt = 0L; applyAt(it.x, size.width) },
                        onDragEnd = { onVolume(toPercent(local)) },
                        onDragCancel = { onVolume(toPercent(local)) },
                    ) { change, _ -> applyAt(change.position.x, size.width) }
                },
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val cy = size.height / 2f
                val barH = 3.dp.toPx()
                drawRoundRect(
                    color = lineColor,
                    topLeft = Offset(0f, cy - barH / 2f),
                    size = Size(size.width, barH),
                    cornerRadius = CornerRadius(barH / 2f),
                )
                val filled = (size.width * (local / scaleMax.toFloat())).coerceIn(0f, size.width)
                if (filled > 0f) {
                    drawRoundRect(
                        color = accentColor,
                        topLeft = Offset(0f, cy - barH / 2f),
                        size = Size(filled, barH),
                        cornerRadius = CornerRadius(barH / 2f),
                    )
                }
                val cx = filled.coerceIn(0f, size.width)
                drawCircle(color = softAccent, radius = 6.dp.toPx(), center = Offset(cx, cy))
                drawCircle(color = inkColor, radius = 2.5.dp.toPx(), center = Offset(cx, cy))
            }
        }
        Spacer(Modifier.width(8.dp))
        Text(
            "$local",
            color = MobileColors.AccentText,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.width(36.dp),
            textAlign = TextAlign.Right,
        )
        Spacer(Modifier.width(8.dp))
        LanVolumeStepButton("+") { apply(local + 1) }
    }
}

@Composable
private fun LanVolumeStepButton(symbol: String, onClick: () -> Unit) {
    Box(
        Modifier
            .size(27.dp)
            .clip(CircleShape)
            .background(MobileColors.Card)
            .border(1.dp, MobileColors.Line, CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(symbol, color = MobileColors.Ink, fontSize = 14.sp, fontWeight = FontWeight.Medium)
    }
}

// ──────────────────────────────────────────────────────────────────────────────
// 八、选集弹窗（选季签 + 段胶囊 + 6 列 × 7 行连续滚动）
// ──────────────────────────────────────────────────────────────────────────────

@Composable
internal fun LanEpisodeSheet(
    vm: AppViewModel,
    seriesId: String,
    episodes: List<String>,
    currentIndex: Int,
    onPick: (Int) -> Unit,
    onSeason: (String, Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var seasons by remember(seriesId) { mutableStateOf(emptyList<com.hongguotv.core.SeasonEntry>()) }
    var previewSeason by remember(seriesId) { mutableStateOf<com.hongguotv.core.SeasonEntry?>(null) }
    var previewEpisodes by remember(seriesId) { mutableStateOf(emptyList<String>()) }
    var previewLoading by remember(seriesId) { mutableStateOf(false) }
    val detailScope = rememberCoroutineScope()
    var previewToken by remember(seriesId) { mutableIntStateOf(0) }
    LaunchedEffect(seriesId) {
        val loaded = withContext(Dispatchers.IO) {
            runCatching { vm.repository.seasons(seriesId) }.getOrDefault(emptyList())
        }
        seasons = loaded
    }
    val shownEpisodes = if (previewSeason != null) previewEpisodes else episodes
    val columns = 6
    val cellHeight = 40.dp
    val cellGap = 8.dp
    val maxGridHeight = 352.dp
    // 取能完整放下的最大行数：352dp 下是 7 行 = 328dp，网格高度精确到整行，杜绝底部露出半行。
    val visibleRows = ((maxGridHeight + cellGap) / (cellHeight + cellGap)).toInt().coerceAtLeast(1)
    val gridHeight = cellHeight * visibleRows + cellGap * (visibleRows - 1)
    // 一段正好对应面板一屏能完整看到的集数：6 列 × 7 行 = 42 集。
    val segmentSize = columns * visibleRows
    val segmentCount = (shownEpisodes.size + segmentSize - 1) / segmentSize
    val gridState = rememberLazyGridState()
    val segmentListState = rememberLazyListState()
    var activeSegment by remember { mutableIntStateOf(0) }
    var suppressSegmentSync by remember { mutableStateOf(false) }
    LaunchedEffect(activeSegment, segmentCount) {
        if (segmentCount > 1) {
            segmentListState.animateScrollToItem(activeSegment.coerceIn(0, segmentCount - 1))
        }
    }
    // 打开即定位当前集；切换预览季时回到顶部
    LaunchedEffect(previewSeason, shownEpisodes.size) {
        if (previewSeason == null && shownEpisodes.isNotEmpty()) {
            val target = currentIndex.coerceIn(0, shownEpisodes.lastIndex)
            gridState.scrollToItem(target / columns * columns)
            activeSegment = target / segmentSize
        } else {
            gridState.scrollToItem(0)
            activeSegment = 0
        }
    }
    // 连续滚动时按「最后可见的一集」推导当前段，滑到底部强制高亮最后一段。
    LaunchedEffect(gridState, segmentSize, segmentCount, shownEpisodes.size) {
        snapshotFlow {
            val lastVisible = gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            if (shownEpisodes.isNotEmpty() && lastVisible >= shownEpisodes.lastIndex) {
                segmentCount - 1
            } else {
                (lastVisible / segmentSize).coerceIn(0, (segmentCount - 1).coerceAtLeast(0))
            }
        }.collect { seg ->
            if (!suppressSegmentSync) activeSegment = seg
        }
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            Modifier
                .fillMaxWidth(0.92f)
                .heightIn(max = 580.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(MobileColors.Card)
                .padding(horizontal = 18.dp, vertical = 16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("选集", color = MobileColors.Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "共 ${shownEpisodes.size} 集 · 当前第 ${currentIndex + 1} 集",
                        color = MobileColors.Muted,
                        fontSize = 12.sp,
                    )
                }
                Box(
                    Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(MobileColors.CanvasDeep)
                        .clickable(onClick = onDismiss),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Rounded.Close, null, tint = MobileColors.Muted, modifier = Modifier.size(18.dp))
                }
            }
            // 选季签：多季才显示。当前季高亮；点其它可播季只换面板列表，点集才切季播放。
            if (seasons.size > 1) {
                Spacer(Modifier.height(10.dp))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    seasons.forEach { entry ->
                        val isPlayingSeason = entry.series.id == seriesId
                        val isPreview = previewSeason?.series?.id == entry.series.id
                        val active = if (previewSeason != null) isPreview else isPlayingSeason
                        val playable = !entry.upcoming
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(
                                    when {
                                        active -> MobileColors.Accent
                                        playable -> MobileColors.CanvasDeep
                                        else -> Color.Transparent
                                    },
                                )
                                .border(
                                    1.dp,
                                    if (active) MobileColors.Accent else MobileColors.Line,
                                    RoundedCornerShape(10.dp),
                                )
                                .clickable(enabled = playable) {
                                    val token = ++previewToken
                                    if (isPlayingSeason) {
                                        previewSeason = null
                                        previewEpisodes = emptyList()
                                        previewLoading = false
                                    } else {
                                        previewSeason = entry
                                        // 先清空上一季的集数，避免加载完成前仍可点到旧季集号（会用新季 id 起播错误集）。
                                        previewEpisodes = emptyList()
                                        previewLoading = true
                                        detailScope.launch {
                                            val detail = withContext(Dispatchers.IO) {
                                                runCatching { vm.repository.detail(entry.series.id) }.getOrNull()
                                            }
                                            if (previewToken == token) {
                                                previewLoading = false
                                                if (!detail?.episodes.isNullOrEmpty()) previewEpisodes = detail.episodes
                                            }
                                        }
                                    }
                                }
                                .padding(horizontal = 12.dp, vertical = 7.dp),
                        ) {
                            Text(
                                if (entry.upcoming) "${entry.label} · 待上线" else entry.label,
                                color = when {
                                    active -> Color.White
                                    playable -> MobileColors.Ink
                                    else -> MobileColors.Subtle
                                },
                                fontSize = 12.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                            )
                        }
                    }
                }
                if (previewSeason != null) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        if (previewLoading) "正在加载 ${previewSeason?.label}…"
                        else "预览 ${previewSeason?.label} · 点下方集数即让电视切季播放",
                        color = MobileColors.AccentText,
                        fontSize = 11.sp,
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            // 段胶囊导航：点哪段下方直接平滑滚到哪段，向下滑集时当前段胶囊自动进入可视区
            if (segmentCount > 1) {
                Spacer(Modifier.height(8.dp))
                LazyRow(
                    state = segmentListState,
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    items(segmentCount) { seg ->
                        val segStart = seg * segmentSize + 1
                        val segEnd = minOf((seg + 1) * segmentSize, shownEpisodes.size)
                        val active = seg == activeSegment
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(99.dp))
                                .background(if (active) MobileColors.Accent else MobileColors.CanvasDeep)
                                .border(
                                    1.dp,
                                    if (active) MobileColors.Accent else MobileColors.Line,
                                    RoundedCornerShape(99.dp),
                                )
                                .clickable {
                                    suppressSegmentSync = true
                                    activeSegment = seg
                                    detailScope.launch {
                                        gridState.animateScrollToItem(seg * segmentSize)
                                        suppressSegmentSync = false
                                    }
                                }
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Text(
                                "$segStart–$segEnd",
                                color = if (active) Color.White else MobileColors.Ink,
                                fontSize = 11.5.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            // 6 列全量懒加载：连续无缝滚动，跨段无断点
            LazyVerticalGrid(
                columns = GridCells.Fixed(columns),
                state = gridState,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(gridHeight),
                verticalArrangement = Arrangement.spacedBy(cellGap),
                horizontalArrangement = Arrangement.spacedBy(cellGap),
            ) {
                items(shownEpisodes.size) { idx ->
                    val current = previewSeason == null && idx == currentIndex
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(cellHeight)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (current) MobileColors.Accent else MobileColors.CanvasDeep)
                            .border(1.dp, if (current) MobileColors.Accent else MobileColors.Line, RoundedCornerShape(10.dp))
                            .clickable {
                                val p = previewSeason
                                if (p != null && p.series.id != seriesId) onSeason(p.series.id, idx)
                                else onPick(idx)
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "${idx + 1}",
                            color = if (current) Color.White else MobileColors.Ink,
                            fontSize = 13.sp,
                            fontWeight = if (current) FontWeight.Bold else FontWeight.Medium,
                        )
                    }
                }
            }
        }
    }
}
