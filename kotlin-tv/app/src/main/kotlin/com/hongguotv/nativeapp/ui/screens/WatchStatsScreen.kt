// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import com.hongguotv.core.ContentType
import com.hongguotv.core.Series
import com.hongguotv.nativeapp.WatchTimeStore
import com.hongguotv.nativeapp.ui.components.ButtonTone
import com.hongguotv.nativeapp.ui.components.EmptyState
import com.hongguotv.nativeapp.ui.components.PosterCard
import com.hongguotv.nativeapp.ui.components.SelectChip
import com.hongguotv.nativeapp.ui.components.TvButton
import com.hongguotv.nativeapp.ui.components.requestFocusWithRetry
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
import kotlin.math.roundToInt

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

/** 每日模式可切换的日期窗口：今天及之前 6 天，共 7 天。 */
internal const val WATCH_STATS_DAILY_WINDOW_DAYS = 7

internal data class WatchStatsOverview(
    val todaySeconds: Long,
    val weekSeconds: Long,
    val windowSeriesCount: Int,
    /** 近90天观看时长最高的剧种（short/comic/ai）；窗口内无记录为空串。 */
    val windowTopType: String,
    /** 近90天观看时长最高的题材 Top2（按窗口内全部剧的观看秒数累计）；旧数据/无题材时为空。 */
    val windowTopGenres: List<String>,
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
    /** 五档纵轴刻度（从大到小，分别对应顶 / 3/4 / 1/2 / 1/4 / 底五条参考线）。 */
    val yTicks: List<Long>,
    val legend: List<WatchStatsLegend>,
    /** 旧数据缺少小时分布、周期未结束等提示；不伪造缺失字段与误导性对比。 */
    val note: String? = null,
)

internal data class WatchStatsData(
    val today: LocalDate,
    val windowStart: LocalDate,
    val overview: WatchStatsOverview,
    val charts: Map<WatchStatsMode, WatchStatsChart>,
    /** 今天及之前 6 天（共 7 天）各自的每日小时分布，供每日模式切换日期。 */
    val dayCharts: Map<LocalDate, WatchStatsChart>,
    /** 近 90 天窗口排行：仅用于「近90天观看剧数」等窗口口径，排行区显示的是下方按周期切片的数据。 */
    val ranking: List<WatchTimeStore.SeriesTime>,
    /** 排行按周期切片（对齐手机端：排行随所选周期变化）：每日=所选日期当天，每周=本周一至今天，每月=本月 1 日至今天。 */
    val rankingByDay: Map<LocalDate, List<WatchTimeStore.SeriesTime>>,
    val rankingWeek: List<WatchTimeStore.SeriesTime>,
    val rankingMonth: List<WatchTimeStore.SeriesTime>,
)

/**
 * 观看统计统一使用的设备时区。
 *
 * 必须与 [WatchTimeStore] 内部 `ZoneId.systemDefault()` 一致；手机端和电视端都从这里取，
 * 不能写死 Asia/Shanghai，否则跨时区设备的今日/周/90 天边界会与账本落盘的自然日错位。
 */
internal fun watchStatsZone(): ZoneId = ZoneId.systemDefault()

/**
 * 设备时区的「今天」。
 */
internal fun watchStatsToday(
    instant: Instant = Instant.now(),
    zone: ZoneId = watchStatsZone(),
): LocalDate = instant.atZone(zone).toLocalDate()

private val TYPE_ORDER = listOf("short", "comic", "ai")
/**
 * 每日横轴刻度：0时 / 6时 / 12时 / 18时 / 24时（对应 iOS 健康按小时图的 12 AM / 6 AM / 12 PM /
 * 6 PM / midnight）。24 时是第 23 根柱的右边界，不是额外的一根柱，所以柱子仍是 24 根。
 */
private val DAY_X_HOURS = listOf(0, 6, 12, 18, 24)
private val DAY_X_LABELS = DAY_X_HOURS.map { "${it}时" }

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

/**
 * 图表纵轴档位：候选步长覆盖秒 / 分 / 小时 / 天，动态选择第一个能让 4 段等分容下峰值 + 15% 余量的步长。
 * 满格 = 4 × step，因此五档刻度天然落在整数步长上，且最高柱最多只到绘图区的约 87%，不贴顶。
 */
private val AXIS_BASE_STEPS = longArrayOf(
    1L, 2L, 5L, 10L, 15L, 30L, 60L, 120L, 300L, 600L, 900L, 1200L, 1800L,
    3600L, 7200L, 10800L, 14400L, 21600L, 28800L, 43200L, 86400L,
)

internal fun watchStatsAxisStep(peakSeconds: Long): Long {
    if (peakSeconds <= 0L) return 900L // 无数据时的占位刻度：15 分钟/格，满格 1 小时
    val target = (peakSeconds * 115L + 99L) / 100L // 向上取整的 1.15 倍，留出顶部空间
    val requiredStep = (target + 3L) / 4L
    AXIS_BASE_STEPS.firstOrNull { it >= requiredStep }?.let { return it }
    var step = 86400L
    while (step < requiredStep) step *= 2L
    return step
}

internal fun watchStatsAxisMax(peakSeconds: Long): Long = watchStatsAxisStep(peakSeconds) * 4L

internal fun watchStatsAxisTicks(maxSeconds: Long): List<Long> {
    val step = maxSeconds.coerceAtLeast(4L) / 4L
    return listOf(step * 4L, step * 3L, step * 2L, step, 0L)
}

/** 纵轴刻度文案：按秒数自适应秒 / 分 / 小时，避免整张图出现难以比较的混合单位。 */
internal fun formatChartAxisDuration(seconds: Long): String {
    if (seconds <= 0L) return "0"
    return when {
        seconds % 3600L == 0L -> "${seconds / 3600L}小时"
        seconds >= 3600L -> "${seconds / 3600L}小时${(seconds % 3600L) / 60L}分"
        seconds % 60L == 0L -> "${seconds / 60L}分钟"
        else -> "${seconds}秒"
    }
}

/** 柱状图坐标：按「等宽时间槽」布局，柱子与横轴标签共用同一套坐标，避免错位。 */
internal fun watchStatsBarSlotLeft(index: Int, count: Int, width: Float): Float =
    if (count <= 0) 0f else width * index / count

internal fun watchStatsBarCenterX(index: Int, count: Int, width: Float): Float =
    if (count <= 0) 0f else width * (index + 0.5f) / count

/**
 * 每日横轴刻度锚点：整点时刻在连续时间轴上的位置。
 * 24 根小时柱等宽铺满 [0, width]，第 h 时落在 x = width * h / 24 的槽边界上：
 * 0时 贴左缘、24时 贴右缘，6/12/18时 落在对应两根柱子的接缝处（柱子代表一小时区间，
 * 刻度代表时刻本身，参考 iOS 健康按小时图的时间轴刻度）。
 */
internal fun watchStatsHourLabelX(hour: Int, width: Float): Float =
    width * hour.coerceIn(0, 24) / 24f

internal fun watchStatsAxisY(index: Int, plotTop: Float, plotHeight: Float): Float =
    plotTop + plotHeight * index / 4f

private fun formatWatchStatsDate(date: LocalDate, today: LocalDate): String {
    val base = "${date.monthValue}月${date.dayOfMonth}日 ${weekdayLabel(date.dayOfWeek)}"
    return if (date == today) "今天 · $base" else base
}

private fun buildDayChart(store: WatchTimeStore, date: LocalDate, today: LocalDate): WatchStatsChart {
    val total = store.dayTotal(date)
    val hourMap = store.dayHourTypeTotals(date)
    val bars = (0..23).map { hour ->
        WatchStatsBar("${hour.toString().padStart(2, '0')}:00", normalizeTypeMap(hourMap[hour].orEmpty()))
    }
    val peak = bars.maxOfOrNull { it.totalSeconds } ?: 0L
    val hourSum = hourMap.values.sumOf { bucket -> bucket.values.sum() }
    val note = when {
        total <= 0L -> null
        hourSum <= 0L -> "旧版本记录不含小时分布，仅统计总时长"
        hourSum < total -> "部分旧记录缺少小时分布"
        else -> null
    }
    val axisMax = watchStatsAxisMax(peak)
    return WatchStatsChart(
        mode = WatchStatsMode.DAY,
        periodLabel = if (date == today) "今日" else "${date.monthValue}月${date.dayOfMonth}日",
        totalSeconds = total,
        bars = bars,
        xLabels = DAY_X_LABELS,
        maxSeconds = axisMax,
        yTicks = watchStatsAxisTicks(axisMax),
        legend = legendFrom(store.dayTypeTotals(date)),
        note = note,
    )
}

/**
 * 复用 [WatchTimeStore] 现有接口一次性聚合出整页数据：
 *  - 顶部四项：dayTotal / rangeTotal / rangeEntries / rangeTypeTotals / rangeGenreTotals；
 *  - 每天 24 小时：dayHourTypeTotals / dayTypeTotals / dayTotal（近 7 天各一份）；
 *  - 每周周一至周日：dayTypeTotals / rangeTypeTotals；
 *  - 每月 90 天窗口覆盖的自然月：rangeTypeTotals（累计与柱状图同一 90 天窗口）；
 *  - 排行：按天时长账本 rangeEntries（不使用被 MAX_SESSIONS 截断的会话流水）——
 *    近 90 天窗口一份用于「近90天观看剧数」指标，另按周期切片：每日（近7天每天各一份）、
 *    本周（周一至今天）、本月（1日至今天），排行区随上方周期与所选日期联动；
 */
internal fun buildWatchStatsData(
    store: WatchTimeStore,
    today: LocalDate = watchStatsToday(),
): WatchStatsData {
    val weekStart = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
    val windowStart = today.minusDays((WATCH_STATS_WINDOW_DAYS - 1).toLong())
    val ranking = store.rangeEntries(windowStart, today).filter { it.seconds > 0L }
    // 近90天最常看类型：剧种取窗口内累计秒数最高者（并列按真人/漫剧/AI剧固定顺序）；
    // 题材按窗口内全部剧的观看秒数分别累计后取 Top2（全 90 天合计，不限于最多剧种内）。
    val windowTypeTotals = normalizeTypeMap(store.rangeTypeTotals(windowStart, today))
    val topType = TYPE_ORDER
        .filter { (windowTypeTotals[it] ?: 0L) > 0L }
        .sortedWith(
            compareByDescending<String> { windowTypeTotals[it] ?: 0L }
                .thenBy { TYPE_ORDER.indexOf(it) },
        )
        .firstOrNull()
        .orEmpty()
    val topGenres = store.rangeGenreTotals(windowStart, today).keys.take(2).toList()
    val overview = WatchStatsOverview(
        todaySeconds = store.dayTotal(today),
        weekSeconds = store.rangeTotal(weekStart, today),
        windowSeriesCount = ranking.size,
        windowTopType = topType,
        windowTopGenres = topGenres,
    )

    // ── 每天：今天及之前 6 天各自 24 小时堆叠分布，不得为缺小时记录的日期伪造分布 ──
    val dayDates = (0 until WATCH_STATS_DAILY_WINDOW_DAYS).map { offset ->
        today.minusDays((WATCH_STATS_DAILY_WINDOW_DAYS - 1 - offset).toLong())
    }
    val dayCharts = LinkedHashMap<LocalDate, WatchStatsChart>(dayDates.size)
    // 排行按周期切片：每日=所选日期当天，每周=本周一至今天，每月=本月 1 日至今天（与手机端一致）。
    val rankingByDay = LinkedHashMap<LocalDate, List<WatchTimeStore.SeriesTime>>(dayDates.size)
    dayDates.forEach { date ->
        dayCharts[date] = buildDayChart(store, date, today)
        rankingByDay[date] = store.rangeEntries(date, date).filter { it.seconds > 0L }
    }
    val rankingWeek = store.rangeEntries(weekStart, today).filter { it.seconds > 0L }
    val rankingMonth = store.rangeEntries(today.withDayOfMonth(1), today).filter { it.seconds > 0L }
    val dayChart = dayCharts.getValue(today)

    // ── 每周：本周周一至周日；未结束的周只统计到今天的时长，并明确说明不做跨周对比 ──
    val weekBars = (0..6).map { i ->
        val date = weekStart.plusDays(i.toLong())
        WatchStatsBar(weekdayLabel(date.dayOfWeek), normalizeTypeMap(store.dayTypeTotals(date)))
    }
    val weekPeak = weekBars.maxOfOrNull { it.totalSeconds } ?: 0L
    val weekAxisMax = watchStatsAxisMax(weekPeak)
    val weekElapsedDays = today.dayOfWeek.value // 周一=1 .. 周日=7
    val weekChart = WatchStatsChart(
        mode = WatchStatsMode.WEEK,
        periodLabel = "本周",
        totalSeconds = overview.weekSeconds,
        bars = weekBars,
        xLabels = weekBars.map { it.label },
        maxSeconds = weekAxisMax,
        yTicks = watchStatsAxisTicks(weekAxisMax),
        legend = legendFrom(store.rangeTypeTotals(weekStart, today)),
        note = if (weekElapsedDays < 7) {
            "本周尚未结束，仅统计周一至今天（${weekElapsedDays} 天），暂不生成周对比。"
        } else {
            null
        },
    )

    // ── 每月 / 近90天月度分布：柱状图与累计时长、图例统一使用同一 90 天窗口 ──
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
    val monthPeak = monthBars.maxOfOrNull { it.totalSeconds } ?: 0L
    val monthAxisMax = watchStatsAxisMax(monthPeak)
    val monthChart = WatchStatsChart(
        mode = WatchStatsMode.MONTH,
        periodLabel = "近90天月度分布",
        totalSeconds = store.rangeTotal(windowStart, today),
        bars = monthBars,
        xLabels = monthBars.map { it.label },
        maxSeconds = monthAxisMax,
        yTicks = watchStatsAxisTicks(monthAxisMax),
        legend = legendFrom(store.rangeTypeTotals(windowStart, today)),
        note = "按近90天窗口（$windowStart ~ $today）内各自然月实际覆盖日期汇总。",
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
        dayCharts = dayCharts,
        ranking = ranking,
        rankingByDay = rankingByDay,
        rankingWeek = rankingWeek,
        rankingMonth = rankingMonth,
    )
}

/** 排行区副标题里的周期口径：今日 / M月d日 / 本周（周一 ~ 今天）/ 本月（1日 ~ 今天）。 */
internal fun watchStatsRankingScopeLabel(
    mode: WatchStatsMode,
    selectedDate: LocalDate,
    today: LocalDate,
): String {
    fun md(date: LocalDate) = "${date.monthValue}月${date.dayOfMonth}日"
    return when (mode) {
        WatchStatsMode.DAY -> if (selectedDate == today) "今日" else md(selectedDate)
        WatchStatsMode.WEEK -> {
            val weekStart = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            if (weekStart == today) "本周" else "本周（${md(weekStart)} ~ ${md(today)}）"
        }
        WatchStatsMode.MONTH -> {
            val monthStart = today.withDayOfMonth(1)
            if (monthStart == today) "本月" else "本月（${md(monthStart)} ~ ${md(today)}）"
        }
    }
}

/** 按当前周期/日期取排行：每天跟随所选日期，每周本周一至今天，每月本月 1 日至今天。 */
internal fun watchStatsRankingFor(
    data: WatchStatsData,
    mode: WatchStatsMode,
    selectedDate: LocalDate,
): List<WatchTimeStore.SeriesTime> = when (mode) {
    WatchStatsMode.DAY -> data.rankingByDay[selectedDate].orEmpty()
    WatchStatsMode.WEEK -> data.rankingWeek
    WatchStatsMode.MONTH -> data.rankingMonth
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

/** 时长文案：与手机端统计页保持一致的口径（用于图表标题、图例与排行副标题）。 */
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

/** 指标卡时长：统一用「小时/分钟」全称；超过 1000 小时极端值只保留小时，避免卡片溢出。 */
internal fun formatMetricDuration(seconds: Long): String {
    if (seconds <= 0L) return "0分钟"
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    return when {
        h >= 1000 -> "${h}小时"
        h > 0 -> if (m > 0) "${h}小时${m}分钟" else "${h}小时"
        m > 0 -> "${m}分钟"
        else -> "${seconds}秒"
    }
}

/**
 * 电视端统计页的组合状态。
 *
 * 由外层（HongguoApp）持有，进入作品详情等临时切换路由时也不会丢失：
 * 周期、剧种筛选、每日选中日期、网格滚动位置、返回统计页时要恢复的海报焦点。
 */
@Stable
class WatchStatsUiState(val gridState: LazyGridState) {
    var mode by mutableStateOf(WatchStatsMode.DAY)
    var filter by mutableStateOf(WatchStatsRankFilter.ALL)

    /** null 表示跟随「今天」；显式值用于每日模式切换近 7 天中的某一天。 */
    var selectedDay by mutableStateOf<LocalDate?>(null)
    internal var pendingInitialFocus by mutableStateOf(true)
    internal var pendingScrollToTop by mutableStateOf(false)
    internal var pendingFocusSeriesId by mutableStateOf<String?>(null)

    /** 从追剧页新打开统计页：恢复默认视图、回到顶部、焦点落在顶部返回按钮。 */
    fun resetForOpen() {
        mode = WatchStatsMode.DAY
        filter = WatchStatsRankFilter.ALL
        selectedDay = null
        pendingInitialFocus = true
        pendingScrollToTop = true
        pendingFocusSeriesId = null
    }

    internal fun prepareDetailOpen(seriesId: String) {
        pendingFocusSeriesId = seriesId
        pendingInitialFocus = false
    }
}

@Composable
fun rememberWatchStatsUiState(): WatchStatsUiState {
    val gridState = rememberLazyGridState()
    return remember(gridState) { WatchStatsUiState(gridState) }
}

/** 电视端「观看统计」页：横向仪表盘（顶部四指标 + 趋势图 + 排行网格）。 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun WatchStatsScreen(
    store: WatchTimeStore,
    onBack: () -> Unit,
    onOpenSeries: (Series) -> Unit,
    modifier: Modifier = Modifier,
    refreshKey: Int = 0,
    state: WatchStatsUiState = rememberWatchStatsUiState(),
    /** 仅为测试故障重试路径保留；正常路径直接调用 [buildWatchStatsData]。 */
    dataLoader: ((WatchTimeStore) -> WatchStatsData)? = null,
) {
    BackHandler(onBack = onBack)
    // 每次进入/刷新都重新聚合（账本在内存中是同步最新值）；切周期/筛选/日期只做内存过滤。
    var retryTick by remember { mutableIntStateOf(0) }
    val result = remember(store, refreshKey, retryTick) {
        runCatching { dataLoader?.invoke(store) ?: buildWatchStatsData(store) }
    }
    val data = result.getOrNull()
    val backFocus = remember { FocusRequester() }
    val restoreFocus = remember { FocusRequester() }

    LaunchedEffect(data != null, state.pendingInitialFocus, state.pendingFocusSeriesId, data?.today) {
        if (data == null) {
            if (state.pendingInitialFocus) {
                repeat(30) {
                    if (backFocus.tryRequestFocus()) {
                        state.pendingInitialFocus = false
                        return@LaunchedEffect
                    }
                    withFrameNanos { }
                }
            }
            return@LaunchedEffect
        }
        val restoreId = state.pendingFocusSeriesId
        if (restoreId != null) {
            // 从作品详情返回：优先恢复到刚才点击的海报；失败再兜底到顶部返回按钮。
            val restored = restoreFocus.requestFocusWithRetry(maxFrames = 30)
            if (!restored) {
                // 目标海报可能已在刷新后掉出 90 天窗口或当前筛选列表：兜底聚焦返回按钮，
                // 避免统计页停在无焦点状态。先完成兜底再清 pending，避免中途触发本效应重启。
                if (backFocus.requestFocusWithRetry(maxFrames = 30)) {
                    state.pendingInitialFocus = false
                }
            }
            state.pendingFocusSeriesId = null
        } else if (state.pendingInitialFocus) {
            // 进入统计页只聚焦顶部返回按钮，绝不主动请求趋势卡片内部焦点，避免页面下移。
            repeat(30) {
                if (backFocus.tryRequestFocus()) {
                    state.pendingInitialFocus = false
                    return@LaunchedEffect
                }
                withFrameNanos { }
            }
        }
    }
    LaunchedEffect(data != null, state.pendingScrollToTop, refreshKey) {
        if (data != null && state.pendingScrollToTop) {
            state.gridState.scrollToItem(0)
            state.pendingScrollToTop = false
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
        if (data == null) {
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = ui.gutter, vertical = d(34)),
            ) {
                StatsHeader(onBack = onBack, backFocus = backFocus)
                Box(
                    Modifier.fillMaxWidth().weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            "观看统计加载失败",
                            style = MaterialTheme.typography.titleLarge,
                            color = Paper.Primary,
                        )
                        Spacer(Modifier.height(d(10)))
                        Text(
                            "读取本机观看时长账本时出错，数据没有丢失，可以重试。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = Paper.Secondary,
                        )
                        Spacer(Modifier.height(d(18)))
                        TvButton(
                            "重试",
                            { retryTick++ },
                            tone = ButtonTone.Ghost,
                        )
                    }
                }
            }
            return@Box
        }

        val today = data.today
        val earliestDay = today.minusDays((WATCH_STATS_DAILY_WINDOW_DAYS - 1).toLong())
        val selectedDate = state.selectedDay?.takeIf { data.dayCharts.containsKey(it) } ?: today
        val chart = if (state.mode == WatchStatsMode.DAY) {
            data.dayCharts[selectedDate] ?: data.charts.getValue(WatchStatsMode.DAY)
        } else {
            data.charts.getValue(state.mode)
        }
        val periodRanking = remember(data, state.mode, selectedDate) {
            watchStatsRankingFor(data, state.mode, selectedDate)
        }
        val filtered = remember(periodRanking, state.filter) { filterWatchRanking(periodRanking, state.filter) }
        val rankingScopeLabel = remember(state.mode, selectedDate, today) {
            watchStatsRankingScopeLabel(state.mode, selectedDate, today)
        }
        val hasRecords = data.ranking.isNotEmpty()
        val columns = if (ui.compact) 5 else 6

        LazyVerticalGrid(
            state = state.gridState,
            columns = GridCells.Fixed(columns),
            modifier = Modifier.fillMaxSize().testTag("watch-stats-grid"),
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
                StatsHeader(onBack = onBack, backFocus = backFocus)
            }
            item(span = { GridItemSpan(maxLineSpan) }) {
                OverviewRow(data.overview)
            }
            if (!hasRecords) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    StatsEmptyState()
                }
            } else {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    TrendCard(
                        chart = chart,
                        mode = state.mode,
                        onMode = { state.mode = it },
                        selectedDate = selectedDate,
                        today = today,
                        canPrevDay = selectedDate.isAfter(earliestDay),
                        canNextDay = selectedDate.isBefore(today),
                        onPrevDay = {
                            state.selectedDay = maxOf(selectedDate.minusDays(1), earliestDay)
                        },
                        onNextDay = {
                            state.selectedDay = minOf(selectedDate.plusDays(1), today)
                        },
                        onToday = { state.selectedDay = null },
                    )
                }
                item(span = { GridItemSpan(maxLineSpan) }) {
                    RankingHeader(
                        filteredCount = filtered.size,
                        scopeLabel = rankingScopeLabel,
                        filter = state.filter,
                        onFilter = { state.filter = it },
                    )
                }
                if (filtered.isEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        val noPeriodData = periodRanking.isEmpty()
                        Box(
                            Modifier.fillMaxWidth().height(d(220)),
                            contentAlignment = Alignment.Center,
                        ) {
                            EmptyState(
                                title = if (noPeriodData) "这个周期还没有观看记录" else "这个筛选下没有观看记录",
                                subtitle = if (noPeriodData) {
                                    "切换上方周期或日期查看其它时段的排行。"
                                } else {
                                    "切换上方剧种筛选查看其它排行。"
                                },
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
                            onClick = {
                                state.prepareDetailOpen(entry.seriesId)
                                onOpenSeries(series)
                            },
                            fillWidth = true,
                            rank = index + 1,
                            subtitle = "${typeLabel(entry.type)} · ${formatWatchDuration(entry.seconds)}",
                            focusRequester = if (state.pendingFocusSeriesId == entry.seriesId) {
                                restoreFocus
                            } else {
                                null
                            },
                        )
                    }
                }
            }
            item(span = { GridItemSpan(maxLineSpan) }) {
                Text(
                    "统计范围：顶部指标与趋势图按今天及之前共 ${WATCH_STATS_WINDOW_DAYS} 天" +
                        "（${data.windowStart} ~ ${data.today}）汇总；观看排行随上方所选周期变化" +
                        "（每日=所选日期当天、每周=周一至今天、每月=本月 1 日至今天）。" +
                        "全部按自然日时长账本汇总，不代表更早的历史累计。",
                    style = MaterialTheme.typography.bodySmall,
                    color = Paper.Tertiary,
                )
            }
        }
    }
}

@Composable
private fun StatsHeader(onBack: () -> Unit, backFocus: FocusRequester) {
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
        TvButton(
            "返回",
            onBack,
            tone = ButtonTone.Ghost,
            focusRequester = backFocus,
        )
    }
}

@Composable
private fun StatsEmptyState() {
    val shape = RoundedCornerShape(d(20))
    Box(
        Modifier
            .fillMaxWidth()
            .height(d(280))
            .background(Ink.Surface, shape)
            .border(d(1), Ink.LineSoft, shape),
        contentAlignment = Alignment.Center,
    ) {
        EmptyState(
            title = "还没有观看记录",
            subtitle = "播放任意剧集后，本机观看时长会自动累计；回来这里就能看到今日、本周和近90天统计。",
        )
    }
}

@Composable
private fun OverviewRow(overview: WatchStatsOverview) {
    val gap = d(14)
    // 四张卡片按行宽均分并显式给定同一像素宽度，避免 weight 取整或末尾约束裁切造成宽度不一。
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val cardWidth = with(LocalDensity.current) {
            val gapPx = gap.roundToPx()
            ((constraints.maxWidth - gapPx * 3).coerceAtLeast(0) / 4).toDp()
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(gap),
        ) {
            MetricCard("今日观看时长", formatMetricDuration(overview.todaySeconds), Rouge.Bright, Modifier.width(cardWidth))
            MetricCard("本周观看时长", formatMetricDuration(overview.weekSeconds), Gold.Core, Modifier.width(cardWidth))
            MetricCard("近90天观看剧数", "${overview.windowSeriesCount} 部", Signal.Jade, Modifier.width(cardWidth))
            // 类型与题材合并成一行：真人剧 · 爱情/悬疑；避免拆两行占高度。
            val typeGenres = if (overview.windowTopType.isBlank()) {
                "暂无"
            } else {
                val typeName = typeLabel(overview.windowTopType)
                val genres = overview.windowTopGenres.take(2)
                if (genres.isEmpty()) typeName else "$typeName · ${genres.joinToString("/")}"
            }
            MetricCard(
                label = "近90天最常看类型",
                value = typeGenres,
                accent = Signal.Sky,
                modifier = Modifier.width(cardWidth),
                // 合并后字更多，按长度选一档较小字号，保持单行不换行。
                valueStyle = when {
                    overview.windowTopType.isBlank() || overview.windowTopGenres.isEmpty() ->
                        MaterialTheme.typography.displaySmall
                    typeGenres.length <= 11 -> MaterialTheme.typography.headlineMedium
                    typeGenres.length <= 14 -> MaterialTheme.typography.titleLarge
                    else -> MaterialTheme.typography.titleMedium
                },
            )
        }
    }
}

@Composable
private fun MetricCard(
    label: String,
    value: String,
    accent: Color,
    modifier: Modifier = Modifier,
    valueStyle: TextStyle = MaterialTheme.typography.displaySmall,
) {
    val shape = RoundedCornerShape(d(16))
    Column(
        modifier
            .testTag("watch-stat-metric")
            .height(d(116))
            .background(Ink.Surface, shape)
            .border(d(1), Ink.LineSoft, shape)
            .padding(horizontal = d(18), vertical = d(16)),
        verticalArrangement = Arrangement.SpaceBetween,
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
        // 数值统一单行显示，不随字符串长度换行；超长内容由紧凑格式与单行省略兜底。
        Text(
            value,
            style = valueStyle,
            color = Paper.Pure,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun TrendCard(
    chart: WatchStatsChart,
    mode: WatchStatsMode,
    onMode: (WatchStatsMode) -> Unit,
    selectedDate: LocalDate,
    today: LocalDate,
    canPrevDay: Boolean,
    canNextDay: Boolean,
    onPrevDay: () -> Unit,
    onNextDay: () -> Unit,
    onToday: () -> Unit,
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
                    if (mode == WatchStatsMode.MONTH) {
                        "${chart.periodLabel} · 累计 ${formatWatchDuration(chart.totalSeconds)}"
                    } else {
                        "${chart.periodLabel}观看时长 ${formatWatchDuration(chart.totalSeconds)}"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = Paper.Secondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(d(8))) {
                WatchStatsMode.entries.forEach { item ->
                    SelectChip(
                        text = item.label,
                        selected = mode == item,
                        onClick = { onMode(item) },
                        accent = Gold.Core,
                    )
                }
            }
        }
        if (mode == WatchStatsMode.DAY) {
            Spacer(Modifier.height(d(12)))
            // 日期切换：仅支持遥控器焦点+确认操作，不照搬手机端左右滑动。
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(d(10)),
            ) {
                // 日期到边界后按钮会变禁用，但仍保留焦点能力：点击跨过边界时焦点不会随
                // 节点失去 focus target 而丢失，方向键也能稳定停留/移出这三个按钮。
                TvButton(
                    "‹ 前一天",
                    onPrevDay,
                    tone = ButtonTone.Ghost,
                    enabled = canPrevDay,
                    keepFocusWhenDisabled = true,
                )
                Text(
                    formatWatchStatsDate(selectedDate, today),
                    style = MaterialTheme.typography.titleMedium,
                    color = Paper.Primary,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
                )
                Spacer(Modifier.weight(1f))
                TvButton(
                    "后一天 ›",
                    onNextDay,
                    tone = ButtonTone.Ghost,
                    enabled = canNextDay,
                    keepFocusWhenDisabled = true,
                )
                TvButton(
                    "回到今天",
                    onToday,
                    tone = ButtonTone.Ghost,
                    enabled = selectedDate != today,
                    keepFocusWhenDisabled = true,
                )
            }
        }
        Spacer(Modifier.height(d(16)))
        WatchStatsBarChart(chart)
        if (chart.note != null) {
            Spacer(Modifier.height(d(8)))
            Text(
                chart.note,
                style = MaterialTheme.typography.bodySmall,
                color = Paper.Tertiary,
            )
        }
        Spacer(Modifier.height(d(14)))
        WatchStatsLegendRow(chart)
    }
}

@Composable
private fun WatchStatsLegendRow(chart: WatchStatsChart) {
    val secondsByType = remember(chart.legend) {
        chart.legend.associate { normalizeType(it.type) to it.seconds }
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(d(22)),
    ) {
        // 固定展示三类图例，即使某类当前为 0 也能一眼对应柱状图颜色。
        TYPE_ORDER.forEach { type ->
            val seconds = secondsByType[type] ?: 0L
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(d(10))
                        .background(typeColor(type), RoundedCornerShape(d(2))),
                )
                Spacer(Modifier.width(d(6)))
                Text(
                    "${typeLabel(type)} ${formatWatchDuration(seconds)}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Paper.Secondary,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun WatchStatsBarChart(chart: WatchStatsChart, modifier: Modifier = Modifier) {
    val chartHeight = d(176)
    val plotTop = d(10)
    val plotBottom = d(8)
    val plotHeight = chartHeight - plotTop - plotBottom
    val max = chart.maxSeconds.coerceAtLeast(1L)
    val gapDp = if (chart.bars.size > 12) d(3f) else d(10f)
    val gapPx = with(LocalDensity.current) { gapDp.toPx() }
    val radiusPx = with(LocalDensity.current) { d(3f).toPx() }
    val plotTopPx = with(LocalDensity.current) { plotTop.toPx() }
    val plotHeightPx = with(LocalDensity.current) { plotHeight.toPx() }
    val yTickLabels = remember(chart.yTicks) { chart.yTicks.map { formatChartAxisDuration(it) } }

    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        WatchStatsYAxis(
            labels = yTickLabels,
            height = chartHeight,
            plotTopPx = plotTopPx,
            plotHeightPx = plotHeightPx,
        )
        Spacer(Modifier.width(d(8)))
        Column(Modifier.weight(1f)) {
            Canvas(Modifier.fillMaxWidth().height(chartHeight)) {
                val w = size.width
                // 五条水平参考线与左侧五档刻度共用 watchStatsAxisY 计算，严格一一对应。
                for (i in 0..4) {
                    val y = watchStatsAxisY(i, plotTopPx, plotHeightPx)
                    drawLine(
                        color = Ink.Line.copy(alpha = 0.65f),
                        start = Offset(0f, y),
                        end = Offset(w, y),
                        strokeWidth = 1f,
                    )
                }
                val n = chart.bars.size
                if (n == 0) return@Canvas
                val slot = w / n
                val barWidth = (slot - gapPx).coerceAtLeast(1f)
                chart.bars.forEachIndexed { index, bar ->
                    val left = watchStatsBarSlotLeft(index, n, w) + (slot - barWidth) / 2f
                    var bottom = plotTopPx + plotHeightPx
                    TYPE_ORDER.forEach { type ->
                        val seconds = bar.byType[type] ?: 0L
                        if (seconds <= 0L) return@forEach
                        val barHeight = (seconds.toFloat() / max.toFloat()).coerceIn(0f, 1f) * plotHeightPx
                        if (barHeight > 0.5f) {
                            drawRoundRect(
                                color = typeColor(type),
                                topLeft = Offset(left, bottom - barHeight),
                                size = Size(barWidth, barHeight),
                                cornerRadius = CornerRadius(radiusPx, radiusPx),
                            )
                            bottom -= barHeight
                        }
                    }
                }
            }
            Spacer(Modifier.height(d(4)))
            WatchStatsXAxis(chart)
        }
    }
}

@Composable
private fun WatchStatsYAxis(
    labels: List<String>,
    height: Dp,
    plotTopPx: Float,
    plotHeightPx: Float,
) {
    Layout(
        content = {
            labels.forEach { label ->
                Text(
                    label,
                    style = MaterialTheme.typography.bodySmall,
                    color = Paper.Tertiary,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        },
        modifier = Modifier.width(d(84)).height(height),
    ) { measurables, constraints ->
        val placeables = measurables.map { it.measure(constraints.copy(minWidth = 0, minHeight = 0)) }
        layout(constraints.maxWidth, constraints.maxHeight) {
            placeables.forEachIndexed { index, placeable ->
                val centerY = watchStatsAxisY(index, plotTopPx, plotHeightPx)
                val y = (centerY - placeable.height / 2f).roundToInt()
                    .coerceIn(0, (constraints.maxHeight - placeable.height).coerceAtLeast(0))
                placeable.place(x = constraints.maxWidth - placeable.width, y = y)
            }
        }
    }
}

@Composable
private fun WatchStatsXAxis(chart: WatchStatsChart) {
    val barCount = chart.bars.size
    if (barCount <= 0) return
    Layout(
        content = {
            chart.xLabels.forEach { label ->
                Text(
                    label,
                    style = MaterialTheme.typography.bodySmall,
                    color = Paper.Tertiary,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        },
        modifier = Modifier.fillMaxWidth().height(d(18)).testTag("watch-stats-x-axis"),
    ) { measurables, constraints ->
        val placeables = measurables.map { it.measure(constraints.copy(minWidth = 0, minHeight = 0)) }
        val width = constraints.maxWidth.toFloat()
        layout(constraints.maxWidth, constraints.maxHeight) {
            val isDay = chart.mode == WatchStatsMode.DAY
            placeables.forEachIndexed { index, placeable ->
                // 日图：刻度落在整点时刻（槽边界）上，0时 左对齐贴左缘、24时 右对齐贴右缘，
                // 6/12/18时 居中对齐各自槽边界；周/月：标签是格子名字，仍居中对齐柱中心。
                val x = when {
                    isDay && index == 0 -> 0
                    isDay && index == placeables.lastIndex ->
                        (constraints.maxWidth - placeable.width).coerceAtLeast(0)
                    isDay -> {
                        val hour = DAY_X_HOURS.getOrElse(index) { DAY_X_HOURS.last() }
                        (watchStatsHourLabelX(hour, width) - placeable.width / 2f).roundToInt()
                    }
                    else -> (watchStatsBarCenterX(index, barCount, width) - placeable.width / 2f).roundToInt()
                }
                placeable.place(x, 0)
            }
        }
    }
}

@Composable
private fun RankingHeader(
    filteredCount: Int,
    scopeLabel: String,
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
                "$scopeLabel · 按观看时长降序 · 共 $filteredCount 部",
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
