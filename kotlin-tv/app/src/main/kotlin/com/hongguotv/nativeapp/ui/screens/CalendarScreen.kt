// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui.screens

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import com.hongguotv.core.CalendarDay
import com.hongguotv.core.CalendarItem
import com.hongguotv.nativeapp.ui.components.PosterCard
import com.hongguotv.nativeapp.ui.components.ReservePosterOverlay
import com.hongguotv.nativeapp.ui.components.genreLabel
import com.hongguotv.nativeapp.ui.components.isReservable
import com.hongguotv.nativeapp.ui.theme.Gold
import com.hongguotv.nativeapp.ui.theme.Paper
import com.hongguotv.nativeapp.ui.theme.Rouge
import com.hongguotv.nativeapp.ui.theme.d

/**
 * 上新日历的可复用部件：日期滚动容器 + 当日海报卡。
 *
 * 页面结构与排行榜一致——「新剧」页用单一滚动容器，子标签 header 固定在第一个 item，
 * 本文件只提供「日期条」与「当日海报卡」两种 item 内容，不再自带独立 LazyVerticalGrid。
 * 这样切子标签时 header 不重建、gridState 不重建，焦点稳定、不闪「整理页面」。
 */

/** 日期滚动容器一次显示的天数（视窗宽度），选中日居中。 */
internal const val WINDOW_DAYS = 5

/** 单个日期格宽度（设计稿 dp，实际经 [d] 缩放）。 */
private const val DATE_CELL_W = 76f

/** 格子间距：滑轨方案必须有缝，滑起来才有一格一格过去的感觉。 */
private const val DATE_CELL_GAP = 6f

/** 单格步长 = 宽 + 间距，整条带子每换一天平移这么多。 */
private const val DATE_STEP = DATE_CELL_W + DATE_CELL_GAP

/** 视窗宽度 = 5 格 + 4 条缝。 */
private const val DATE_WINDOW_W = DATE_CELL_W * WINDOW_DAYS + DATE_CELL_GAP * (WINDOW_DAYS - 1)

/** 中文星期，dayOfWeek.value 为 1(周一)..7(周日)，正好对应下标。 */
private val WEEK_NAMES = arrayOf("星期一", "星期二", "星期三", "星期四", "星期五", "星期六", "星期日")

/**
 * 日期条的稳定状态：官方完整日期序列 + 本地选中索引。
 *
 * 只暴露整条序列（不再切出一个 5 天窗口）——渲染侧用连续滑轨把序列位移，
 * 选中日始终落在视窗正中，换日表现为整条带子横向走一格。
 */
internal data class DateStripState(
    val dates: List<LocalDate>,
    val centerIndex: Int,
    val canGoPrev: Boolean,
    val canGoNext: Boolean,
    val onSelectIndex: (Int) -> Unit,
)

@Composable
internal fun rememberDateStripState(
    days: List<CalendarDay>,
    selectedDate: String,
    onSelectDate: (String) -> Unit,
): DateStripState {
    // 真实内容来自官方 JS 下发的 calendar_schema.date_list（days）。官方固定下发 15 天连续日期，
    // 左右键让 5 天视窗在这条序列上滑动，选中日居中；官方下发多少天就能滚多少天，不自己臆造。
    // 首屏未到达时用一个以今天为中心的 5 天占位，数据到达即替换。
    val allDates = remember(days) {
        val official = days.mapNotNull { day ->
            try { LocalDate.parse(day.date, DateTimeFormatter.BASIC_ISO_DATE) }
            catch (_: Exception) { null }
        }.distinct().sorted()
        if (official.isNotEmpty()) {
            official
        } else {
            val today = LocalDate.now(ZoneId.of("Asia/Shanghai"))
            (-WINDOW_DAYS / 2..WINDOW_DAYS / 2).map { today.plusDays(it.toLong()) }
        }
    }
    val vmIndex = remember(selectedDate, allDates) {
        allDates.indexOfFirst { it.format(DateTimeFormatter.BASIC_ISO_DATE) == selectedDate }
    }
    // 本地即时选中索引：遥控器左右连按时立即滑动带子和高亮，不等 VM 回写 + 重组。
    val localIndex = remember(allDates) {
        mutableIntStateOf(if (vmIndex >= 0) vmIndex else allDates.size / 2)
    }
    // 外部改动选中日（首次加载、其它入口切日期）时同步本地索引。连按时 VM 回写的
    // 日期与本地一致，不会把本地索引往回拽。
    LaunchedEffect(selectedDate) {
        if (vmIndex >= 0 && vmIndex != localIndex.intValue) localIndex.intValue = vmIndex
    }
    val centerIndex = localIndex.intValue
    val selectIndex: (Int) -> Unit = { abs ->
        if (abs in allDates.indices) {
            localIndex.intValue = abs
            val stamp = allDates[abs].format(DateTimeFormatter.BASIC_ISO_DATE)
            if (stamp != selectedDate) onSelectDate(stamp)
        }
    }
    // 能否继续翻以「选中日是否到序列首尾」为准。滑轨方案下首尾各留半屏空白，
    // 到头时由渲染侧做回弹，不靠视窗贴边判断。
    return DateStripState(
        dates = allDates,
        centerIndex = centerIndex,
        canGoPrev = centerIndex > 0,
        canGoNext = centerIndex < allDates.size - 1,
        onSelectIndex = selectIndex,
    )
}

/**
 * 日期滚动容器：整条日期序列横向铺开，只露出 [WINDOW_DAYS] 格宽的视窗，选中日永远居中。
 *
 * 换日不再"替换 5 格文字"，而是整条带子平移一格（[DATE_STEP]）——方向、速度、途经的
 * 格子全都看得见，这是"能感知到切换"的根本。整条容器是一个焦点节点，左右键/箭头让带子走 ±1 格。
 *
 * 落定反馈三件：收敛后选中格弹一下、格子底部金线展开、到头再按时整条带子轻推 10dp 回弹。
 */
@Composable
internal fun DateScroller(
    dates: List<LocalDate>,
    centerIndex: Int,
    canGoPrev: Boolean,
    canGoNext: Boolean,
    onSelectIndex: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()

    // 容器整体：聚焦时背景/描边渐变到金色，避免生硬跳变。
    val bg by animateColorAsState(
        if (focused) Color(0x16FFFFFF) else Color(0x09FFFFFF), tween(200), label = "date-bg",
    )
    val borderColor by animateColorAsState(
        if (focused) Gold.Core.copy(alpha = 0.85f) else Color(0x24FFFFFF), tween(200), label = "date-border",
    )

    val density = LocalDensity.current
    val stepPx = with(density) { d(DATE_STEP).toPx() }
    val cellPx = with(density) { d(DATE_CELL_W).toPx() }
    val windowPx = with(density) { d(DATE_WINDOW_W).toPx() }
    val nudgePx = with(density) { d(10).toPx() }

    // 让第 index 格的中心正好落在视窗正中（视窗左缘记作 0）。
    fun offsetOf(index: Int): Float = windowPx / 2f - (index * stepPx + cellPx / 2f)

    // 带子的横向位移：唯一驱动源，高亮之外的观感全跟着它走。
    // 初值直接算在正确位置（不是 0 再 snapTo）——首帧就渲染在 0 位置会看到带子闪一下再归位。
    // 换源（占位 5 天 → 官方 15 天）时 dates 变、这里的 remember 重建，天然归位到新序列上。
    val offset = remember(dates, stepPx, windowPx) { Animatable(offsetOf(centerIndex)) }
    // 每次"滑动收敛"自增一次，作为落定反馈（脉冲 + 金线）的触发器；连按只在最后一格 ++。
    var settleTick by remember { mutableIntStateOf(0) }

    // 连按会打断上一次动画：Animatable 取消后从当前值续走，不排队、不会卡在半路。
    LaunchedEffect(centerIndex) {
        offset.animateTo(offsetOf(centerIndex), spring(dampingRatio = 0.85f, stiffness = 700f))
        settleTick++
    }

    // 到头回弹：整条带子朝按键方向顶 10dp 再弹回。现在只是箭头变淡到 0.25，用户会以为卡住了。
    val nudge = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val bounce: (Float) -> Unit = { dir ->
        scope.launch {
            nudge.snapTo(0f)
            nudge.animateTo(dir * nudgePx, tween(90, easing = LinearOutSlowInEasing))
            nudge.animateTo(0f, spring(dampingRatio = 0.45f, stiffness = 900f))
        }
    }

    Box(
        modifier
            .clip(RoundedCornerShape(d(22)))
            .background(bg)
            .border(d(if (focused) 1.8f else 1f), borderColor, RoundedCornerShape(d(22)))
            .focusable(interactionSource = interaction)
            .onKeyEvent { event ->
                // 遥控器一次按手会产生 KeyDown + KeyUp 两个事件；只认 KeyDown，
                // 否则按一次滑动两格（用户实测「按一次滚几下」）。左右键始终消费，
                // 避免事件继续传给外层网格。
                if (event.nativeKeyEvent.action != android.view.KeyEvent.ACTION_DOWN) {
                    return@onKeyEvent event.key == Key.DirectionLeft || event.key == Key.DirectionRight
                }
                when (event.key) {
                    // 到头也消费事件并回弹，否则用户要点几次才发现到边了。
                    Key.DirectionLeft -> {
                        if (canGoPrev) onSelectIndex(centerIndex - 1) else bounce(-1f)
                        true
                    }
                    Key.DirectionRight -> {
                        if (canGoNext) onSelectIndex(centerIndex + 1) else bounce(1f)
                        true
                    }
                    else -> false
                }
            }
            .padding(horizontal = d(12), vertical = d(14)),
        contentAlignment = Alignment.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SolidTriangle(pointLeft = true, enabled = canGoPrev) {
                if (canGoPrev) onSelectIndex(centerIndex - 1) else bounce(-1f)
            }
            Spacer(Modifier.width(d(8)))
            // 视窗：宽度固定 5 格，超出部分裁掉——带子"在窗子里走"的观感全靠这层裁剪。
            // 上下各留 8dp 余量，让选中格脉冲放大不被裁边。
            Box(
                Modifier
                    .width(d(DATE_WINDOW_W))
                    .clipToBounds()
                    .padding(vertical = d(8)),
            ) {
                Row(
                    // 整条带子比视窗宽得多，这里要同时解决两件事：
                    //  1) unbounded：视窗只有 404 宽，按常规约束测量第 6 格之后拿到的 maxWidth 是 0，
                    //     15 个日期会被压扁消失，必须按无限宽把整条量出来；
                    //  2) align = Start：wrapContentWidth 默认把超宽内容「居中」塞进 404 的壳里，
                    //     整条会被悄悄左移 (总宽-视窗)/2 = 410dp，而下面的 offset 是按「内容左缘 = 0」
                    //     算的——两者叠加后选中格正好被推出视窗，表现为「选中日期的框消失」。
                    //    （requiredWidth 也不行：超宽时同样居中摆放，实测仍有 410dp 偏移。）
                    Modifier
                        .wrapContentWidth(Alignment.Start, unbounded = true)
                        .graphicsLayer { translationX = offset.value + nudge.value },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    dates.forEachIndexed { index, date ->
                        // 间距放在格与格之间：每格仍是完整矩形，滑起来才一格一格分明。
                        if (index > 0) Spacer(Modifier.width(d(DATE_CELL_GAP)))
                        DateCell(
                            date = date,
                            selected = index == centerIndex,
                            settleTick = settleTick,
                            onClick = { onSelectIndex(index) },
                        )
                    }
                }
            }
            Spacer(Modifier.width(d(8)))
            SolidTriangle(pointLeft = false, enabled = canGoNext) {
                if (canGoNext) onSelectIndex(centerIndex + 1) else bounce(1f)
            }
        }
    }
}

/**
 * 单个日期格：上行 MM-dd（如 12-08），下行中文星期（如 星期二）。
 *
 * 静止时不再常驻放大——尺寸变化会和带子的位移互相打架；静息只靠红底 + 金边区分，
 * 尺寸变化只发生在落定那一刻（[settleTick] 触发）。
 */
@Composable
private fun DateCell(
    date: LocalDate,
    selected: Boolean,
    settleTick: Int,
    onClick: () -> Unit,
) {
    val monthDay = "%02d-%02d".format(date.monthValue, date.dayOfMonth)
    val week = WEEK_NAMES.getOrNull(date.dayOfWeek.value - 1).orEmpty()

    // 落定脉冲：1.0 → 1.10 → 1.0。回落用 dampingRatio 0.42 制造轻微过冲，
    // 比单纯缩放更有"咔哒一下"的手感。
    val pulse = remember { Animatable(1f) }
    // 金线盖章：底部细线从中心向两侧展开，给"选中"一个落款。
    val stamp = remember { Animatable(0f) }
    LaunchedEffect(settleTick, selected) {
        if (!selected) {
            pulse.animateTo(1f, tween(140))
            stamp.animateTo(0f, tween(120))
            return@LaunchedEffect
        }
        pulse.snapTo(1f)
        pulse.animateTo(1.10f, tween(110, easing = FastOutLinearInEasing))
        pulse.animateTo(1f, spring(dampingRatio = 0.42f, stiffness = 480f))

        stamp.snapTo(0f)
        stamp.animateTo(1f, tween(190, easing = FastOutSlowInEasing))
    }
    // 选中格的金色呼吸光晕：alpha 在 0.25~0.7 之间往复。
    val infinite = rememberInfiniteTransition(label = "date-glow")
    val glowAlpha by infinite.animateFloat(
        initialValue = 0.25f, targetValue = 0.7f,
        animationSpec = infiniteRepeatable(tween(1400), RepeatMode.Reverse), label = "date-glow-alpha",
    )
    val bg by animateColorAsState(if (selected) Rouge.Deep else Color(0x14FFFFFF), tween(200), label = "date-cell-bg")
    val border by animateColorAsState(if (selected) Gold.Core else Color.Transparent, tween(200), label = "date-cell-border")

    Box(
        Modifier
            .width(d(DATE_CELL_W))
            // 在绘制阶段读 pulse.value：每帧只重绘，不走重组。
            .graphicsLayer { scaleX = pulse.value; scaleY = pulse.value }
            .shadow(
                elevation = if (selected) d(14) else d(0),
                shape = RoundedCornerShape(d(14)),
                clip = false,
                ambientColor = Gold.Core.copy(alpha = if (selected) glowAlpha else 0f),
                spotColor = Gold.Core.copy(alpha = if (selected) glowAlpha else 0f),
            )
            .clip(RoundedCornerShape(d(14)))
            .background(bg)
            .border(d(1.2f), border, RoundedCornerShape(d(14)))
            .focusProperties { canFocus = false }
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.padding(vertical = d(12), horizontal = d(4)),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                monthDay,
                style = MaterialTheme.typography.titleMedium,
                color = if (selected) Paper.Pure else Paper.Secondary,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            )
            Spacer(Modifier.height(d(4)))
            Text(
                week,
                style = MaterialTheme.typography.labelSmall,
                color = if (selected) Paper.Pure else Paper.Tertiary,
            )
        }
        // 底部金线：左右内缩避开圆角，2dp 细线，从中心向两侧展开。
        Box(
            Modifier
                .align(Alignment.BottomCenter)
                .padding(start = d(14), end = d(14), bottom = d(7))
                .fillMaxWidth()
                .height(d(2))
                .graphicsLayer {
                    scaleX = stamp.value
                    alpha = stamp.value
                }
                .background(Gold.Core, RoundedCornerShape(d(1))),
        )
    }
}

/** 实心三角箭头，用 Canvas 画填充三角形；到头时渐隐。 */
@Composable
private fun SolidTriangle(
    pointLeft: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val alpha by animateFloatAsState(if (enabled) 1f else 0.25f, tween(200), label = "date-arrow")
    Box(
        Modifier
            .size(d(30), d(56))
            .graphicsLayer { this.alpha = alpha }
            .clip(RoundedCornerShape(d(10)))
            .background(Color(0x18FFFFFF))
            .focusProperties { canFocus = false }
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(d(14), d(22))) {
            val path = Path().apply {
                if (pointLeft) {
                    moveTo(size.width, 0f)
                    lineTo(size.width, size.height)
                    lineTo(0f, size.height / 2f)
                } else {
                    moveTo(0f, 0f)
                    lineTo(0f, size.height)
                    lineTo(size.width, size.height / 2f)
                }
                close()
            }
            drawPath(path, Gold.Core)
        }
    }
}

/**
 * 上新日历的当日海报卡。
 *
 * 版式与新剧预约完全一致：题材 / 状态 / 剧名 / 上线时间全部内嵌进海报（[ReservePosterOverlay]），
 * 海报下方不再有副标题和「＋ 预约」胶囊——那张小胶囊会多占一个焦点停靠点，整卡就是按钮。
 *
 * 点击语义与右上角状态 chip 对齐：
 *  - 未上线（可预约）→ 弹确认框，主按钮按订阅态切换「立即预约 / 取消预约」；
 *    本机预约不要求登录或官方凭证，未登录用户也能直接预约；
 *  - 已上线 → 直接进详情。
 */
@Composable
internal fun CalendarPoster(
    item: CalendarItem,
    onOpen: () -> Unit,
    onReserveRequest: () -> Unit,
) {
    // 点击去向必须和「这块牌子点下去会发生什么」一致：未上线 → 预约确认框；已上线 → 详情。
    val onClick = if (item.isReservable()) onReserveRequest else onOpen
    PosterCard(
        series = item.series,
        onClick = onClick,
        fillWidth = true,
        // 信息全部内嵌进海报，下方不再画剧名/副标题，否则会和 overlay 里的剧名重复。
        showTitle = false,
        subtitle = null,
        overlay = {
            ReservePosterOverlay(
                show = item,
                // 左上角：「真人剧 · 都市」。日历行本身不带题材，分类是这里唯一的类型信息；
                // 偶尔有题材（tags 非空）就并进去，两者都没有时整枚 chip 不画。
                category = calendarCategory(item.contentType),
                genre = item.series.genreLabel(),
                // 日历接口不下发预约人数，这一行留空，组件自动跳过。
                anticipation = "",
                release = calendarRelease(item),
            )
        },
    )
}

/** 官方日期条与上线时间都按北京时间算，常量复用，别在每张卡上新建 ZoneId。 */
private val CALENDAR_ZONE: ZoneId = ZoneId.of("Asia/Shanghai")

/**
 * 日历行的左上角剧种标签。
 *
 * 两套编码并存，均已真机实跑验证（100+ 部，以详情页演员表为剧种判据，零反例）：
 *  - **未上线**行：剧种编码藏在 detail_schema.video_content_type，**1002 = 真人剧、1007 = 漫剧**
 *    （见 b9e11fa 的真机抓包提交）。
 *  - **已上线**行：官方不下发 detail_schema，用 subscribe_data.content_type，
 *    **1 = 真人剧、1004 = 漫剧**（沙箱按日期拉前两天已上线抽 50 部：1 的 16/17 有演员，
 *    1004 的 33 部演员表全空）。两套编码含义不同。
 */
internal fun calendarCategory(contentType: Int): String = when (contentType) {
    // 已实测验证：content_type 1=真人、1004=漫剧；detail_schema 1002=真人、1007=漫剧。
    1002, 1 -> "真人剧"
    1007, 1004 -> "漫剧"
    else -> ""
}

/**
 * 海报底部第三行：官方排播文案（note）优先，其次按上线时间戳给「今日上线 / 明日上线 / M月d日上线」。
 * 脚本已把秒级时间戳统一乘成毫秒；为 0 表示官方没给时间，返回空串让组件跳过这一行。
 */
private fun calendarRelease(item: CalendarItem): String {
    if (item.note.isNotBlank()) return item.note
    if (item.publishAt <= 0L) return ""
    val zone = CALENDAR_ZONE
    val date = Instant.ofEpochMilli(item.publishAt).atZone(zone).toLocalDate()
    val today = LocalDate.now(zone)
    return when (date) {
        today -> "今日上线"
        today.plusDays(1) -> "明日上线"
        else -> "${date.monthValue}月${date.dayOfMonth}日上线"
    }
}
