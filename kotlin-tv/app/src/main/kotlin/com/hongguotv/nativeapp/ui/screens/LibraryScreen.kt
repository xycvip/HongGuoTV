// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import com.hongguotv.core.BackupProgress
import com.hongguotv.core.ContentType
import com.hongguotv.core.ProgressText
import com.hongguotv.core.Series
import com.hongguotv.nativeapp.ui.components.EmptyState
import com.hongguotv.nativeapp.ui.components.LoadingSweep
import com.hongguotv.nativeapp.ui.components.PosterCard
import com.hongguotv.nativeapp.ui.components.SelectChip
import com.hongguotv.nativeapp.ui.components.TvButton
import com.hongguotv.nativeapp.ui.components.ButtonTone
import com.hongguotv.nativeapp.ui.components.genreLabel
import com.hongguotv.nativeapp.ui.components.tryRequestFocus
import com.hongguotv.nativeapp.ui.data.LibraryState
import com.hongguotv.nativeapp.ui.theme.Gold
import com.hongguotv.nativeapp.ui.theme.Paper
import com.hongguotv.nativeapp.ui.theme.Rouge
import com.hongguotv.nativeapp.ui.theme.d
import com.hongguotv.nativeapp.ui.theme.ui

/** 追剧页的分区。公开是为了让账号中心能直接跳到指定分区。 */
enum class LibraryTab(val label: String) {
    HISTORY("观看历史"),
    FAVORITES("我的收藏"),
    RESERVATIONS("我的预约"),
}

/** 各分区的二级筛选，独立于主 Tab，切分区时各自保留。 */
enum class HistoryFilter(val label: String) { ALL("全部"), UNFINISHED("未看完"), FINISHED("已看完") }
enum class FavoriteFilter(val label: String) { ALL("全部"), REAL("真人剧"), COMIC("漫剧"), AI("AI剧") }
// 已上线排在前：用户最关心能立即观看的预约；数量在 chip 上动态显示。
enum class ReservationFilter(val label: String) { ALL("全部"), ONLINE("已上线"), UPCOMING("未上线") }

/**
 * 追剧页组合状态：分区、二级筛选、多选、网格滚动位置。
 *
 * 由外层持有，打开统计覆盖层或临时跳转作品详情再返回时不会丢失，
 * 从而完整恢复原来的浏览上下文。
 */
@Stable
class LibraryScreenState(val gridState: LazyGridState) {
    var tab by mutableIntStateOf(LibraryTab.entries.indexOf(LibraryTab.HISTORY))
    var historyFilter by mutableIntStateOf(HistoryFilter.entries.indexOf(HistoryFilter.ALL))
    var favoriteFilter by mutableIntStateOf(FavoriteFilter.entries.indexOf(FavoriteFilter.ALL))
    var reservationFilter by mutableIntStateOf(ReservationFilter.entries.indexOf(ReservationFilter.ALL))
    var selectMode by mutableStateOf(false)
    var selectedIds by mutableStateOf<Set<String>>(emptySet())
    internal var lastScrolledTab: Int? = null
    internal var lastHandledReturnToTopTick: Int = 0
}

@Composable
fun rememberLibraryScreenState(): LibraryScreenState {
    val gridState = rememberLazyGridState()
    return remember(gridState) { LibraryScreenState(gridState) }
}

@Composable
fun LibraryScreen(
    state: LibraryState,
    /** 设置里的「每行海报数」（0=自动）；与剧场/新剧同口径。 */
    posterColumns: Int = 0,
    onDetail: (Series) -> Unit,
    onResume: (BackupProgress) -> Unit,
    onRemoveHistory: (String) -> Unit,
    onToggleFavorite: (Series) -> Unit,
    onRemoveReservation: (Series) -> Unit,
    onGoTheater: () -> Unit,
    /** 从「我的预约」分区进入新剧预约独立页。 */
    onGoNewReservations: () -> Unit = {},
    version: Int,
    modifier: Modifier = Modifier,
    /** 从账号中心跳进来时指定的分区；消费后由外部清空，避免下次进入被旧值劫持。 */
    initialTab: LibraryTab? = null,
    onInitialTabConsumed: () -> Unit = {},
    entryFocus: FocusRequester? = null,
    upFocus: FocusRequester? = null,
    /** 焦点回到顶栏时递增：把列表滚回顶部初始位置。 */
    returnToTopTick: Int = 0,
    /** 打开独立覆盖的「观看统计」页（不销毁本页组合状态）。 */
    onOpenWatchStats: () -> Unit = {},
    /** 观看统计是否正覆盖在本页之上；由 true 变 false 时把焦点送回入口按钮。 */
    watchStatsOpen: Boolean = false,
    /** 组合状态持有者：外层持有后，跨路由临时跳转也能恢复分区/筛选/滚动位置。 */
    screenState: LibraryScreenState = rememberLibraryScreenState(),
) {
    // 网格滚动状态：聚焦回顶栏时需要把列表滚回顶部初始位置。
    val gridState = screenState.gridState
    // 「观看统计」入口按钮锚点：统计页关闭后焦点回到这里，不跳回顶部或丢失。
    val statsEntryFocus = remember { FocusRequester() }
    var statsWasOpen by remember { mutableStateOf(false) }
    LaunchedEffect(watchStatsOpen) {
        if (statsWasOpen && !watchStatsOpen) {
            // 覆盖层关闭时目标节点可能刚重新可聚焦，跨帧重试直到成功。
            var attempts = 0
            while (attempts < 30) {
                if (statsEntryFocus.tryRequestFocus()) break
                withFrameNanos { }
                attempts++
            }
        }
        statsWasOpen = watchStatsOpen
    }
    // 「观看历史」排在前且为默认入口：进入追剧页先看历史。
    // 计数/落点全部按枚举类型判断，避免依赖顺序；entryFocus 也绑到历史标签。
    // 分区是页面内导航状态，保存在 screenState 中：不跟数据 version 绑定，
    // 跨路由（如统计页→作品详情→返回）也不会被重置。
    // 账号中心指定分区：覆盖当前选择并立刻回报已消费，防止切换回来时重复生效。
    LaunchedEffect(initialTab) {
        if (initialTab != null) {
            screenState.tab = LibraryTab.entries.indexOf(initialTab)
            onInitialTabConsumed()
        }
    }
    val current = LibraryTab.entries[screenState.tab.coerceIn(0, LibraryTab.entries.lastIndex)]
    // 海报列数与剧场/新剧同口径：设置里 3..8 列优先，否则紧凑屏 5 列、普通屏 6 列。
    val columns = if (posterColumns in 3..8) posterColumns else if (ui.compact) 5 else 6
    // 切分区的加载反馈：与排行榜同款红色流光带。切换瞬间亮一下即消失，本地数据有缓存不等。
    var switching by remember { mutableStateOf(false) }
    LaunchedEffect(screenState.tab) {
        switching = true
        delay(600)
        switching = false
    }
    // 焦点回到顶栏时回顶：只在确实偏离顶部且 tick 真正递增时滚，避免重进页面时误滚。
    LaunchedEffect(returnToTopTick) {
        if (returnToTopTick != screenState.lastHandledReturnToTopTick) {
            screenState.lastHandledReturnToTopTick = returnToTopTick
            if (returnToTopTick > 0 &&
                (gridState.firstVisibleItemIndex != 0 || gridState.firstVisibleItemScrollOffset != 0)
            ) {
                gridState.scrollToItem(0)
            }
        }
    }
    // 切换分区后回到顶部；从其它路由返回、分区未变时保留原滚动位置。
    LaunchedEffect(current) {
        val ordinal = current.ordinal
        val previous = screenState.lastScrolledTab
        if (previous != null && previous != ordinal) gridState.scrollToItem(0)
        screenState.lastScrolledTab = ordinal
    }
    val favorites = state.favorites
    val history = state.history
    val reservations = state.reservations
    // 多选删除（三个分区通用）：菜单键进入/退出，勾选 id 集合。切分区自动退出，避免勾选串区。
    LaunchedEffect(screenState.tab) {
        screenState.selectMode = false
        screenState.selectedIds = emptySet()
    }
    // 多选时返回键分层：先只退出多选模式（清空勾选），下一次返回才交给顶层走正常层级。
    // LibraryScreen 的 BackHandler 位于组合树更深处、注册更晚，会优先于 HongguoApp 顶层
    // 那个主页面分层 BackHandler 消费返回键，所以这里拦得住。
    BackHandler(enabled = screenState.selectMode) {
        screenState.selectMode = false
        screenState.selectedIds = emptySet()
    }
    // 二级筛选状态：每个分区独立记住，切走再回来不用重选。
    // 保存在 screenState 中，不跟数据 version 绑定，跨路由返回后仍保持用户选项。

    // 按分区 + 筛选得到最终列表。历史筛选与卡片右上角的「已看完」同一口径（整剧看完），
    // 否则会出现「筛选说已看完、卡片却没有已看完角标」。
    val shownHistory = when (HistoryFilter.entries[screenState.historyFilter.coerceIn(0, HistoryFilter.entries.lastIndex)]) {
        HistoryFilter.ALL -> history
        HistoryFilter.UNFINISHED -> history.filterNot { com.hongguotv.core.WatchState.isSeriesFinished(it) }
        HistoryFilter.FINISHED -> history.filter { com.hongguotv.core.WatchState.isSeriesFinished(it) }
    }
    val shownFavorites = when (FavoriteFilter.entries[screenState.favoriteFilter.coerceIn(0, FavoriteFilter.entries.lastIndex)]) {
        FavoriteFilter.ALL -> favorites
        FavoriteFilter.REAL -> favorites.filter { it.contentType == ContentType.SHORT }
        FavoriteFilter.COMIC -> favorites.filter { it.contentType == ContentType.COMIC }
        FavoriteFilter.AI -> favorites.filter { it.contentType == ContentType.AI }
    }
    val shownReservations = when (ReservationFilter.entries[screenState.reservationFilter.coerceIn(0, ReservationFilter.entries.lastIndex)]) {
        ReservationFilter.ALL -> reservations
        ReservationFilter.ONLINE -> reservations.filter { it.online }
        ReservationFilter.UPCOMING -> reservations.filterNot { it.online }
    }
    // 预约筛选 chip 的数量：已上线 / 未上线分列，与「已上线优先」的顺序对应。
    val onlineCount = reservations.count { it.online }
    val upcomingCount = reservations.size - onlineCount

    // 多选删除的三个分区通用数据：当前可见项 id、单项删除动作。
    val visibleIds: List<String> = when (current) {
        LibraryTab.HISTORY -> shownHistory.map { it.series.id }
        LibraryTab.FAVORITES -> shownFavorites.map { it.id }
        LibraryTab.RESERVATIONS -> shownReservations.map { it.series.id }
    }
    val removeOne: (String) -> Unit = when (current) {
        LibraryTab.HISTORY -> { id -> onRemoveHistory(id) }
        // 收藏用 toggle：只对当前未勾选集合里的项取消（toggle 会增删，需确保是"删"）。
        LibraryTab.FAVORITES -> { id -> shownFavorites.firstOrNull { it.id == id }?.let { onToggleFavorite(it) } }
        LibraryTab.RESERVATIONS -> { id -> shownReservations.firstOrNull { it.series.id == id }?.let { onRemoveReservation(it.series) } }
    }

    Box(modifier.fillMaxSize()) {
        LazyVerticalGrid(
            state = gridState,
            columns = GridCells.Fixed(columns),
            modifier = Modifier
                .fillMaxSize()
                .focusGroup()
                .focusRestorer()
                // 菜单键（TV 遥控器）在三个分区统一切换多选模式。列表为空时无意义，不拦截。
                .onPreviewKeyEvent { event ->
                    val hasItems = when (current) {
                        LibraryTab.HISTORY -> shownHistory.isNotEmpty()
                        LibraryTab.FAVORITES -> shownFavorites.isNotEmpty()
                        LibraryTab.RESERVATIONS -> shownReservations.isNotEmpty()
                    }
                    if (!hasItems || event.type != KeyEventType.KeyDown) {
                        false
                    } else if (event.nativeKeyEvent.keyCode == android.view.KeyEvent.KEYCODE_MENU) {
                        screenState.selectMode = !screenState.selectMode
                        screenState.selectedIds = emptySet()
                        true
                    } else {
                        false
                    }
                },
            contentPadding = PaddingValues(start = ui.gutter, end = ui.gutter, top = d(96), bottom = d(72)),
            horizontalArrangement = Arrangement.spacedBy(d(16)),
            verticalArrangement = Arrangement.spacedBy(d(24)),
        ) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Column {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Column {
                            Text("追剧", style = MaterialTheme.typography.displaySmall, color = Paper.Pure, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.height(d(6)))
                            Text(
                                "看过 ${history.size} · 收藏 ${favorites.size} · 预约 ${reservations.size} · 按菜单键批量操作",
                                style = MaterialTheme.typography.bodySmall,
                                color = Paper.Tertiary,
                            )
                        }
                        Spacer(Modifier.weight(1f))
                        // 三个分区通用：菜单键唤出「全选 / 删除(N)」。
                        // 收藏/预约的清空分别走详情页取消预约、toggle 收藏，不复用设置页的清空历史。
                        if (screenState.selectMode && visibleIds.isNotEmpty()) {
                            TvButton(
                                if (screenState.selectedIds.size == visibleIds.size) "取消全选" else "全选",
                                {
                                    screenState.selectedIds = if (screenState.selectedIds.size == visibleIds.size) {
                                        emptySet()
                                    } else {
                                        visibleIds.toSet()
                                    }
                                },
                                tone = ButtonTone.Ghost,
                            )
                            Spacer(Modifier.width(d(10)))
                            TvButton(
                                "删除 (${screenState.selectedIds.size})",
                                {
                                    screenState.selectedIds.forEach(removeOne)
                                    screenState.selectedIds = emptySet()
                                    screenState.selectMode = false
                                },
                                tone = ButtonTone.Ghost,
                                enabled = screenState.selectedIds.isNotEmpty(),
                            )
                        }
                    }
                    Spacer(Modifier.height(d(16)))
                    // 一级分区：三个大胶囊。
                    Row(horizontalArrangement = Arrangement.spacedBy(d(12))) {
                        LibraryTab.entries.forEachIndexed { index, item ->
                            SelectChip(
                                text = "${item.label}  ${
                                    when (item) {
                                        LibraryTab.FAVORITES -> favorites.size
                                        LibraryTab.RESERVATIONS -> reservations.size
                                        else -> history.size
                                    }
                                }",
                                selected = screenState.tab == index,
                                onClick = { screenState.tab = index },
                                focusRequester = if (item == LibraryTab.HISTORY) entryFocus else null,
                                upFocus = upFocus,
                            )
                        }
                        // 观看统计入口：紧跟在「我的预约」后面，复用同一 SelectChip 样式与焦点动画。
                        SelectChip(
                            text = "观看统计",
                            selected = false,
                            onClick = onOpenWatchStats,
                            focusRequester = statsEntryFocus,
                        )
                    }
                    Spacer(Modifier.height(d(12)))
                    // 二级筛选：细胶囊 + 左侧引导线，视觉上与主分区分层。
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(d(8)),
                    ) {
                        Box(Modifier.width(d(2)).height(d(16)).background(Gold.Core.copy(alpha = 0.6f)))
                        when (current) {
                            LibraryTab.HISTORY -> HistoryFilter.entries.forEachIndexed { index, f ->
                                SelectChip(
                                    text = f.label, selected = screenState.historyFilter == index,
                                    onClick = { screenState.historyFilter = index }, accent = Gold.Core,
                                )
                            }
                            LibraryTab.FAVORITES -> FavoriteFilter.entries.forEachIndexed { index, f ->
                                SelectChip(
                                    text = f.label, selected = screenState.favoriteFilter == index,
                                    onClick = { screenState.favoriteFilter = index }, accent = Gold.Core,
                                )
                            }
                            LibraryTab.RESERVATIONS -> {
                                ReservationFilter.entries.forEachIndexed { index, f ->
                                    // 已上线 / 未上线 chip 带数量，如「已上线 · 18」「未上线 · 3」。
                                    val chipText = when (f) {
                                        ReservationFilter.ALL -> f.label
                                        ReservationFilter.ONLINE -> "${f.label} · $onlineCount"
                                        ReservationFilter.UPCOMING -> "${f.label} · $upcomingCount"
                                    }
                                    SelectChip(
                                        text = chipText, selected = screenState.reservationFilter == index,
                                        onClick = { screenState.reservationFilter = index }, accent = Gold.Core,
                                    )
                                }
                                // 新剧预约入口：跳到「新剧」页的预约子标签，按体裁/受众/排序挑选并预约。
                                SelectChip(
                                    text = "新剧预约 ›", selected = false,
                                    onClick = onGoNewReservations, accent = Rouge.Core,
                                )
                            }
                        }
                    }
                    // 切分区瞬间亮一下红色流光带，与排行榜/剧场/新剧同款（本地数据无需等待loading）。
                    if (switching) {
                        Spacer(Modifier.height(d(10)))
                        LoadingSweep(label = "library-sweep")
                    }
                    Spacer(Modifier.height(d(10)))
                }
            }

            when (current) {
                LibraryTab.FAVORITES -> {
                    if (shownFavorites.isEmpty()) {
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            EmptyState(
                                title = if (favorites.isEmpty()) "还没有收藏" else "这个分类还没有收藏",
                                subtitle = if (favorites.isEmpty())
                                    "在剧集详情页按「加入收藏」，更新会第一时间出现在这里。"
                                else "切换上方分类，或在详情页收藏这个类型的剧。",
                                modifier = Modifier.height(d(320)),
                                action = { TvButton("去剧场逛逛", onGoTheater, tone = ButtonTone.Ghost) },
                            )
                        }
                    } else {
                        items(shownFavorites, key = { it.id }) { series ->
                            val id = series.id
                            PosterCard(
                                series = series,
                                onClick = {
                                    if (screenState.selectMode) {
                                        screenState.selectedIds = if (id in screenState.selectedIds) screenState.selectedIds - id else screenState.selectedIds + id
                                    } else {
                                        onDetail(series)
                                    }
                                },
                                fillWidth = true,
                                // 左上角只放题材（tags 的主类型）。favoriteLabels 是「更新至 24 集」
                                // 这类追更信息，塞进黑金 chip 会变成一句半截话，改挂第三行。
                                genre = series.genreLabel(),
                                episodeTotal = series.episodes.size,
                                subtitle = state.favoriteLabels[id].takeIf { !it.isNullOrBlank() },
                                completed = series.id in state.completedIds,
                                selection = if (screenState.selectMode) id in screenState.selectedIds else null,
                            )
                        }
                    }
                }
                LibraryTab.HISTORY -> {
                    if (shownHistory.isEmpty()) {
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            EmptyState(
                                title = if (history.isEmpty()) "还没有观看记录" else "这个筛选下没有记录",
                                subtitle = if (history.isEmpty())
                                    "看过的剧会自动出现在这里，随时接着看。"
                                else "切换上方筛选查看其它观看记录。",
                                modifier = Modifier.height(d(320)),
                                action = { TvButton("去首页看看", onGoTheater, tone = ButtonTone.Ghost) },
                            )
                        }
                    } else {
                        // 与其它分区视觉统一：观看历史用竖版海报卡，进度/看到第几集/已看完角标都保留。
                        // 菜单键进入多选：确定键由「续播」切换为「勾选」，右上角显示勾选框。
                        items(shownHistory, key = { it.series.id }) { progress ->
                            val playPercent = if (progress.duration > 0) {
                                (progress.position.toFloat() / progress.duration).coerceIn(0f, 1f)
                            } else {
                                0f
                            }
                            val id = progress.series.id
                            PosterCard(
                                series = progress.series,
                                onClick = {
                                    if (screenState.selectMode) {
                                        screenState.selectedIds = if (id in screenState.selectedIds) screenState.selectedIds - id else screenState.selectedIds + id
                                    } else {
                                        onResume(progress)
                                    }
                                },
                                fillWidth = true,
                                // 已看完的卡不画进度条：一截满格红线配右上角「已看完」自相矛盾，
                                // 用户会以为「还有一点没看」。
                                progress = if (progress.completed) null else playPercent,
                                genre = progress.series.genreLabel(),
                                episodeTotal = progress.episodeCount,
                                // 剧名下第二行已经是「标签 + 共 N 集」，这里只讲「看到哪」。
                                // 整部剧看完时第三行留空：右上角已有绿色状态牌，再说一遍是重复。
                                subtitle = if (com.hongguotv.core.WatchState.isSeriesFinished(progress)) null
                                else ProgressText.position(
                                    progress.episodeIndex,
                                    progress.position,
                                    progress.completed,
                                ),
                                completed = com.hongguotv.core.WatchState.isSeriesFinished(progress),
                                selection = if (screenState.selectMode) id in screenState.selectedIds else null,
                            )
                        }
                    }
                }
                LibraryTab.RESERVATIONS -> {
                    if (shownReservations.isEmpty()) {
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            EmptyState(
                                title = if (reservations.isEmpty()) "还没有预约" else "这个筛选下没有预约",
                                subtitle = if (reservations.isEmpty())
                                    "遇到待上线的剧集可直接预约（未登录也可记在本机），上线后会在应用内提醒你。"
                                else "切换上方筛选查看其它预约。",
                                modifier = Modifier.height(d(320)),
                                action = { TvButton("去剧场逛逛", onGoTheater, tone = ButtonTone.Ghost) },
                            )
                        }
                    } else {
                        items(shownReservations, key = { it.series.id }) { reservation ->
                            val id = reservation.series.id
                            PosterCard(
                                series = reservation.series,
                                onClick = {
                                    if (screenState.selectMode) {
                                        screenState.selectedIds = if (id in screenState.selectedIds) screenState.selectedIds - id else screenState.selectedIds + id
                                    } else {
                                        onDetail(reservation.series)
                                    }
                                },
                                fillWidth = true,
                                genre = reservation.series.genreLabel(),
                                episodeTotal = reservation.series.episodes.size,
                                subtitle = run {
                                    val base = when {
                                        reservation.online -> "已上线 · 点击观看"
                                        reservation.publishText.isNotBlank() -> reservation.publishText
                                        else -> "未上线 · 已预约"
                                    }
                                    if (reservation.local) "$base · 本机预约" else base
                                },
                                completed = false,
                                selection = if (screenState.selectMode) id in screenState.selectedIds else null,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 时长格式化已统一到 [com.hongguotv.core.ProgressText.clock]，这里保留旧入口给同包调用方。 */
fun formatSeconds(ms: Long): String = com.hongguotv.core.ProgressText.clock(ms)
