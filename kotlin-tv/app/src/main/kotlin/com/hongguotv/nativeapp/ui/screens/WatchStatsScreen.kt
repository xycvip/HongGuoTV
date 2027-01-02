// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import com.hongguotv.core.ContentType
import com.hongguotv.core.Series
import com.hongguotv.nativeapp.WatchTimeStore
import com.hongguotv.nativeapp.ui.components.ButtonTone
import com.hongguotv.nativeapp.ui.components.EmptyState
import com.hongguotv.nativeapp.ui.components.PosterCard
import com.hongguotv.nativeapp.ui.components.SelectChip
import com.hongguotv.nativeapp.ui.components.TvButton
import com.hongguotv.nativeapp.ui.components.tryRequestFocus
import com.hongguotv.nativeapp.ui.theme.Gold
import com.hongguotv.nativeapp.ui.theme.Ink
import com.hongguotv.nativeapp.ui.theme.Paper
import com.hongguotv.nativeapp.ui.theme.Rouge
import com.hongguotv.nativeapp.ui.theme.Signal
import com.hongguotv.nativeapp.ui.theme.d
import com.hongguotv.nativeapp.ui.theme.ui
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

/** 电视端观看统计：趋势维度。 */
enum class WatchStatsMode(val label: String) {
    DAY("每天"),
    WEEK("每周"),
    MONTH("每月"),
}

/** 电视端观看统计：排行剧种筛选。 */
enum class WatchStatsRankFilter(val label: String) {
    ALL("全部"),
    REAL("真人剧"),
    COMIC("漫剧"),
    AI("AI剧"),
}

/** 近 90 天 = 今天 + 之前 89 天，与手机端导出/账本窗口口径保持一致（不得写成终身累计）。 */
internal const val WATCH_STATS_WINDOW_DAYS = 90

internal data class WatchStatsOverview(
    val todaySeconds: Long,
    val weekSeconds: Long,
    val windowSeriesCount: Int,
    val windowActiveDays: Int,
)

internal data class WatchStatsBar(
    val label: String,
    val byType: Map<String, Long>,
) {
    val totalSeconds: Long get() = byType.values.sum()
}

internal data class WatchStatsLegend(
    val type: String,
    val label: String,
    val seconds: Long,
)

internal data class WatchStatsChart(
    val mode: WatchStatsMode,
    val periodLabel: String,
    val totalSeconds: Long,
    val bars: List<WatchStatsBar>,
    val xLabels: List<String>,
    val maxSeconds: Long,
    val legend: List<WatchStatsLegend>,
    /** 旧数据缺少小时分布等提示；不伪造缺失字段。 */
    val note: String? = null,
)

internal data class WatchStatsData(
    val today: LocalDate,
    val windowStart: LocalDate,
    val overview: WatchStatsOverview,
    val charts: Map<WatchStatsMode, WatchStatsChart>,
    val ranking: List<WatchTimeStore.SeriesTime>,
)

/**
 * 设备时区的「今天」。
 *
 * 必须与 [WatchTimeStore] 内部 `ZoneId.systemDefault()` 一致；不能像手机端统计页那样写死
 * Asia/Shanghai，否则跨时区设备的今日/周/90 天边界会与账本落盘的自然日错位。
 */
internal fun watchStatsToday(
    instant: Instant = Instant.now(),
    zone: ZoneId = ZoneId.systemDefault(),
): LocalDate = instant.atZone(zone).toLocalDate()

private val TYPE_ORDER = listOf("short", "comic", "ai")

private fun normalizeType(type: String): String = when (type) {
    "comic" -> "comic"
    "ai" -> "ai"
    else -> "short"
}

private fun typeLabel(type: String): String = when (normalizeType(type)) {
    "comic" -> "漫剧"
    "ai" -> "AI剧"
    else -> "真人剧"
}

private fun typeColor(type: String): Color = when (normalizeType(type)) {
    "comic" -> Color(0xFFB37AF2)
    "ai" -> Gold.Core
    else -> Signal.Sky
}

private fun normalizeTypeMap(raw: Map<String, Long>): Map<String, Long> {
    if (raw.isEmpty()) return emptyMap()
    val out = LinkedHashMap<String, Long>()
    raw.forEach { (type, seconds) ->
        if (seconds > 0L) {
            val key = normalizeType(type)
            out[key] = (out[key] ?: 0L) + seconds
        }
    }
    return out
}

private fun legendFrom(raw: Map<String, Long>): List<WatchStatsLegend> =
    normalizeTypeMap(raw)
        .map { (type, sec) -> WatchStatsLegend(type, typeLabel(type), sec) }
        .sortedByDescending { it.seconds }

private fun weekdayLabel(d: DayOfWeek): String = when (d) {
    DayOfWeek.MONDAY -> "周一"
    DayOfWeek.TUESDAY -> "周二"
    DayOfWeek.WEDNESDAY -> "周三"
    DayOfWeek.THURSDAY -> "周四"
    DayOfWeek.FRIDAY -> "周五"
    DayOfWeek.SATURDAY -> "周六"
    DayOfWeek.SUNDAY -> "周日"
}

private fun niceAxisMax(peakSeconds: Long, hourCandidates: List<Long>): Long {
    if (peakSeconds <= 0L) return hourCandidates.first() * 3600L
    val target = peakSeconds * 115L / 100L
    val maxHours = hourCandidates.firstOrNull { it * 3600L >= target } ?: hourCandidates.last()
    return maxOf(maxHours * 3600L, peakSeconds)
}

/**
 * 复用 [WatchTimeStore] 现有接口一次性聚合出整页数据：
 *  - 顶部四项：dayTotal / rangeTotal / rangeEntries / dailyTotals；
 *  - 每天 24 小时：dayHourTypeTotals / dayTypeTotals；
 *  - 每周周一至周日：dayTypeTotals / rangeTypeTotals；
 *  - 每月 90 天窗口覆盖的自然月：rangeTypeTotals；
 *  - 排行：rangeEntries（按天时长账本，不使用被 MAX_SESSIONS 截断的会话流水）。
 */
internal fun buildWatchStatsData(
    store: WatchTimeStore,
    today: LocalDate = watchStatsToday(),
): WatchStatsData {
    val weekStart = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
    val windowStart = today.minusDays((WATCH_STATS_WINDOW_DAYS - 1).toLong())
    val ranking = store.rangeEntries(windowStart, today)
    val overview = WatchStatsOverview(
        todaySeconds = store.dayTotal(today),
        weekSeconds = store.rangeTotal(weekStart, today),
        windowSeriesCount = ranking.count { it.seconds > 0L },
        windowActiveDays = store.dailyTotals(WATCH_STATS_WINDOW_DAYS, today).count { it.seconds > 0L },
    )

    // ── 每天：24 小时堆叠分布 ─────────────────────────────────────────
    val dayTotal = overview.todaySeconds
    val hourMap = store.dayHourTypeTotals(today)
    val dayBars = (0..23).map { hour ->
        WatchStatsBar("${hour.toString().padStart(2, '0')}:00", normalizeTypeMap(hourMap[hour].orEmpty()))
    }
    val dayPeak = dayBars.maxOfOrNull { it.totalSeconds } ?: 0L
    val hourSum = hourMap.values.sumOf { bucket -> bucket.values.sum() }
    val dayNote = when {
        dayTotal <= 0L -> null
        hourSum <= 0L -> "旧版本记录不含小时分布，仅统计总时长"
        hourSum < dayTotal -> "部分旧记录缺少小时分布"
        else -> null
    }
    val dayChart = WatchStatsChart(
        mode = WatchStatsMode.DAY,
        periodLabel = "今日",
        totalSeconds = dayTotal,
        bars = dayBars,
        xLabels = listOf("0:00", "6:00", "12:00", "18:00", "24:00"),
        maxSeconds = maxOf(3600L, dayPeak),
        legend = legendFrom(store.dayTypeTotals(today)),
        note = dayNote,
    )

    // ── 每周：本周周一至周日 ──────────────────────────────────────────
    val weekBars = (0..6).map { i ->
        val date = weekStart.plusDays(i.toLong())
        WatchStatsBar(weekdayLabel(date.dayOfWeek), normalizeTypeMap(store.dayTypeTotals(date)))
    }
    val weekPeak = weekBars.maxOfOrNull { it.totalSeconds } ?: 0L
    val weekChart = WatchStatsChart(
        mode = WatchStatsMode.WEEK,
        periodLabel = "本周",
        totalSeconds = overview.weekSeconds,
        bars = weekBars,
        xLabels = weekBars.map { it.label },
        maxSeconds = niceAxisMax(weekPeak, listOf(4L, 8L, 12L, 16L, 24L)),
        legend = legendFrom(store.rangeTypeTotals(weekStart, today)),
    )

    // ── 每月：90 天窗口实际覆盖的自然月，柱值按窗口裁剪，不把窗口外算进来 ──
    val firstMonth = windowStart.withDayOfMonth(1)
    val currentMonth = today.withDayOfMonth(1)
    val months = buildList {
        var m = firstMonth
        while (!m.isAfter(currentMonth)) {
            add(m)
            m = m.plusMonths(1)
        }
    }
    val monthBars = months.map { month ->
        val from = maxOf(month, windowStart)
        val to = minOf(month.with(TemporalAdjusters.lastDayOfMonth()), today)
        WatchStatsBar(
            label = "${month.monthValue}月",
            byType = if (from.isAfter(to)) emptyMap() else normalizeTypeMap(store.rangeTypeTotals(from, to)),
        )
    }
    val monthRangeStart = maxOf(currentMonth, windowStart)
    val monthPeak = monthBars.maxOfOrNull { it.totalSeconds } ?: 0L
    val monthChart = WatchStatsChart(
        mode = WatchStatsMode.MONTH,
        periodLabel = "本月",
        totalSeconds = store.rangeTotal(monthRangeStart, today),
        bars = monthBars,
        xLabels = monthBars.map { it.label },
        maxSeconds = niceAxisMax(monthPeak, listOf(80L, 160L, 360L, 480L, 720L)),
        legend = legendFrom(store.rangeTypeTotals(monthRangeStart, today)),
    )

    return WatchStatsData(
        today = today,
        windowStart = windowStart,
        overview = overview,
        charts = mapOf(
            WatchStatsMode.DAY to dayChart,
            WatchStatsMode.WEEK to weekChart,
            WatchStatsMode.MONTH to monthChart,
        ),
        ranking = ranking,
    )
}

/** 按剧种筛选排行；旧数据剧种为空按真人剧处理（与账本/统计页口径一致）。 */
internal fun filterWatchRanking(
    entries: List<WatchTimeStore.SeriesTime>,
    filter: WatchStatsRankFilter,
): List<WatchTimeStore.SeriesTime> = when (filter) {
    WatchStatsRankFilter.ALL -> entries
    WatchStatsRankFilter.REAL -> entries.filter { normalizeType(it.type) == "short" }
    WatchStatsRankFilter.COMIC -> entries.filter { normalizeType(it.type) == "comic" }
    WatchStatsRankFilter.AI -> entries.filter { normalizeType(it.type) == "ai" }
}

/** 时长文案：与手机端统计页保持一致的口径。 */
internal fun formatWatchDuration(seconds: Long): String {
    if (seconds <= 0L) return "0分钟"
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    return when {
        h > 0 -> if (m > 0) "${h}小时${m}分钟" else "${h}小时"
        m > 0 -> "${m}分钟"
        else -> "${seconds}秒"
    }
}

/** 电视端「观看统计」页：横向仪表盘（顶部四指标 + 趋势图 + 排行网格）。 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun WatchStatsScreen(
    store: WatchTimeStore,
    onBack: () -> Unit,
    onOpenSeries: (Series) -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onBack)
    // 进入页面只聚合一次（账本已在启动时后台加载/清理），切维度与筛选只做内存过滤。
    val data = remember(store) { runCatching { buildWatchStatsData(store) }.getOrNull() }
    var mode by remember { mutableStateOf(WatchStatsMode.DAY) }
    var filter by remember { mutableStateOf(WatchStatsRankFilter.ALL) }
    var enteredFocus by remember { mutableStateOf(false) }
    val firstFocus = remember { FocusRequester() }
    val gridState = rememberLazyGridState()
    LaunchedEffect(data) {
        if (data == null || enteredFocus) return@LaunchedEffect
        repeat(30) {
            if (firstFocus.tryRequestFocus()) {
                enteredFocus = true
                return@LaunchedEffect
            }
            withFrameNanos { }
        }
    }

    Box(
        modifier
            .fillMaxSize()
            .background(Ink.Deep)
            // 覆盖在主页面之上的独立层：阻止方向键跑到底下的追剧页，同时不销毁其组合状态。
            .focusProperties { exit = { FocusRequester.Cancel } }
            .focusGroup(),
    ) {
        when {
            data == null -> {
                Column(
                    Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("观看统计加载失败", style = MaterialTheme.typography.titleLarge, color = Paper.Primary)
                    Spacer(Modifier.height(d(16)))
                    TvButton("返回", onBack, tone = ButtonTone.Ghost)
                }
            }
            else -> {
                val columns = if (ui.compact) 5 else 6
                val filtered = remember(data.ranking, filter) { filterWatchRanking(data.ranking, filter) }
                val chart = data.charts.getValue(mode)
                LazyVerticalGrid(
                    state = gridState,
                    columns = GridCells.Fixed(columns),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = ui.gutter,
                        end = ui.gutter,
                        top = d(34),
                        bottom = d(56),
                    ),
                    horizontalArrangement = Arrangement.spacedBy(d(16)),
                    verticalArrangement = Arrangement.spacedBy(d(20)),
                ) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        StatsHeader(onBack = onBack)
                    }
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        OverviewRow(data.overview)
                    }
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        TrendCard(
                            chart = chart,
                            mode = mode,
                            onMode = { mode = it },
                            firstFocus = firstFocus,
                        )
                    }
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        RankingHeader(
                            filteredCount = filtered.size,
                            filter = filter,
                            onFilter = { filter = it },
                        )
                    }
                    if (filtered.isEmpty()) {
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            Box(
                                Modifier.fillMaxWidth().height(d(220)),
                                contentAlignment = Alignment.Center,
                            ) {
                                EmptyState(
                                    title = if (data.ranking.isEmpty()) "近90天还没有观看记录" else "这个筛选下没有观看记录",
                                    subtitle = if (data.ranking.isEmpty())
                                        "播放剧集后，本机观看时长账本会自动累计。"
                                    else "切换上方剧种筛选查看其它排行。",
                                )
                            }
                        }
                    } else {
                        itemsIndexed(filtered, key = { _, entry -> entry.seriesId }) { index, entry ->
                            val series = remember(entry.seriesId, entry.title, entry.cover, entry.type) {
                                Series(
                                    id = entry.seriesId,
                                    title = entry.title.ifBlank { "未知短剧" },
                                    cover = entry.cover,
                                    contentType = ContentType.fromStored(entry.type),
                                )
                            }
                            PosterCard(
                                series = series,
                                onClick = { onOpenSeries(series) },
                                fillWidth = true,
                                rank = index + 1,
                                subtitle = formatWatchDuration(entry.seconds),
                            )
                        }
                    }
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Text(
                            "统计范围：今天及之前共 ${WATCH_STATS_WINDOW_DAYS} 天（${data.windowStart} ~ ${data.today}），" +
                                "按时长账本的自然日汇总，不代表更早的历史累计。",
                            style = MaterialTheme.typography.bodySmall,
                            color = Paper.Tertiary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StatsHeader(onBack: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(
                "观看统计",
                style = MaterialTheme.typography.displaySmall,
                color = Paper.Pure,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(d(6)))
            Text(
                "近90天本机观看时长账本 · 按设备时区统计",
                style = MaterialTheme.typography.bodySmall,
                color = Paper.Tertiary,
            )
        }
        TvButton("返回", onBack, tone = ButtonTone.Ghost)
    }
}

@Composable
private fun OverviewRow(overview: WatchStatsOverview) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(d(14)),
    ) {
        MetricCard("今日观看时长", formatWatchDuration(overview.todaySeconds), Rouge.Bright, Modifier.weight(1f))
        MetricCard("本周观看时长", formatWatchDuration(overview.weekSeconds), Gold.Core, Modifier.weight(1f))
        MetricCard("近90天观看剧数", "${overview.windowSeriesCount} 部", Signal.Jade, Modifier.weight(1f))
        MetricCard("近90天观看天数", "${overview.windowActiveDays} 天", Signal.Sky, Modifier.weight(1f))
    }
}

@Composable
private fun MetricCard(
    label: String,
    value: String,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(d(16))
    Column(
        modifier
            .background(Ink.Surface, shape)
            .border(d(1), Ink.LineSoft, shape)
            .padding(horizontal = d(18), vertical = d(16)),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(d(4)).height(d(14)).background(accent, RoundedCornerShape(d(2))))
            Spacer(Modifier.width(d(8)))
            Text(
                label,
                style = MaterialTheme.typography.bodyMedium,
                color = Paper.Secondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(d(12)))
        Text(
            value,
            style = if (value.length <= 7) {
                MaterialTheme.typography.displaySmall
            } else {
                MaterialTheme.typography.headlineMedium
            },
            color = Paper.Pure,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun TrendCard(
    chart: WatchStatsChart,
    mode: WatchStatsMode,
    onMode: (WatchStatsMode) -> Unit,
    firstFocus: FocusRequester,
) {
    val shape = RoundedCornerShape(d(20))
    Column(
        Modifier
            .fillMaxWidth()
            .background(Ink.Surface, shape)
            .border(d(1), Ink.LineSoft, shape)
            .padding(horizontal = d(20), vertical = d(18)),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    "观看趋势",
                    style = MaterialTheme.typography.titleLarge,
                    color = Paper.Primary,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(d(4)))
                Text(
                    "${chart.periodLabel}观看时长 ${formatWatchDuration(chart.totalSeconds)}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Paper.Secondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(d(8))) {
                WatchStatsMode.entries.forEachIndexed { index, item ->
                    SelectChip(
                        text = item.label,
                        selected = mode == item,
                        onClick = { onMode(item) },
                        accent = Gold.Core,
                        focusRequester = if (index == 0) firstFocus else null,
                    )
                }
            }
        }
        Spacer(Modifier.height(d(16)))
        WatchStatsBarChart(chart)
        Spacer(Modifier.height(d(6)))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            chart.xLabels.forEach { label ->
                Text(
                    label,
                    style = MaterialTheme.typography.bodySmall,
                    color = Paper.Tertiary,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
        if (chart.legend.isNotEmpty()) {
            Spacer(Modifier.height(d(14)))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(d(22)),
            ) {
                chart.legend.forEach { item ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier
                                .size(d(9))
                                .background(typeColor(item.type), RoundedCornerShape(d(2))),
                        )
                        Spacer(Modifier.width(d(6)))
                        Text(
                            "${item.label} ${formatWatchDuration(item.seconds)}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = Paper.Secondary,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
        if (!chart.note.isNullOrBlank()) {
            Spacer(Modifier.height(d(8)))
            Text(
                chart.note,
                style = MaterialTheme.typography.bodySmall,
                color = Paper.Tertiary,
            )
        }
    }
}

@Composable
private fun WatchStatsBarChart(chart: WatchStatsChart, modifier: Modifier = Modifier) {
    val max = chart.maxSeconds.coerceAtLeast(1L)
    val gapPx = with(LocalDensity.current) {
        d(if (chart.bars.size > 12) 3f else 8f).toPx()
    }
    val radiusPx = with(LocalDensity.current) { d(3f).toPx() }
    Canvas(modifier.fillMaxWidth().height(d(168))) {
        val w = size.width
        val h = size.height
        // 5 条刻度横线（顶 / 3/4 / 1/2 / 1/4 / 底）。
        for (i in 0..4) {
            val y = h * i / 4f
            drawLine(
                color = Ink.Line.copy(alpha = 0.65f),
                start = Offset(0f, y),
                end = Offset(w, y),
                strokeWidth = 1f,
            )
        }
        val n = chart.bars.size
        if (n == 0) return@Canvas
        val slot = ((w - gapPx * (n - 1)) / n).coerceAtLeast(1f)
        chart.bars.forEachIndexed { index, bar ->
            val x = index * (slot + gapPx)
            var bottom = h
            TYPE_ORDER.forEach { type ->
                val seconds = bar.byType[type] ?: 0L
                if (seconds <= 0L) return@forEach
                val barHeight = (seconds.toFloat() / max.toFloat()).coerceIn(0f, 1f) * h
                if (barHeight > 0.5f) {
                    drawRoundRect(
                        color = typeColor(type),
                        topLeft = Offset(x, bottom - barHeight),
                        size = Size(slot, barHeight),
                        cornerRadius = CornerRadius(radiusPx, radiusPx),
                    )
                    bottom -= barHeight
                }
            }
        }
    }
}

@Composable
private fun RankingHeader(
    filteredCount: Int,
    filter: WatchStatsRankFilter,
    onFilter: (WatchStatsRankFilter) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(
                "观看排行",
                style = MaterialTheme.typography.titleLarge,
                color = Paper.Primary,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(d(4)))
            Text(
                "近90天 · 按观看时长降序 · 共 ${filteredCount} 部",
                style = MaterialTheme.typography.bodySmall,
                color = Paper.Tertiary,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(d(8))) {
            WatchStatsRankFilter.entries.forEach { item ->
                SelectChip(
                    text = item.label,
                    selected = filter == item,
                    onClick = { onFilter(item) },
                    accent = Gold.Core,
                )
            }
        }
    }
}
