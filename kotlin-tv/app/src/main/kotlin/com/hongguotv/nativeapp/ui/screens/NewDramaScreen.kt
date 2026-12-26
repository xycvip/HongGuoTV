// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui.screens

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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.flow.collect
import androidx.compose.ui.Alignment
import com.hongguotv.nativeapp.ui.components.tryRequestFocus
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.hongguotv.core.CalendarItem
import com.hongguotv.core.Series
import com.hongguotv.core.UpcomingItem
import com.hongguotv.nativeapp.ui.components.AppDialog
import com.hongguotv.nativeapp.ui.components.EmptyState
import com.hongguotv.nativeapp.ui.components.ErrorState
import com.hongguotv.nativeapp.ui.components.LoadingState
import com.hongguotv.nativeapp.ui.components.LoadingSweep
import com.hongguotv.nativeapp.ui.components.PosterCard
import com.hongguotv.nativeapp.ui.components.ReservePosterOverlay
import com.hongguotv.nativeapp.ui.components.genreLabel
import com.hongguotv.nativeapp.ui.components.isReservable
import com.hongguotv.nativeapp.ui.components.categoryFromTags
import com.hongguotv.nativeapp.ui.components.posterCategoryLabel
import com.hongguotv.nativeapp.ui.components.SectionHeader
import com.hongguotv.nativeapp.ui.components.SelectChip
import com.hongguotv.nativeapp.ui.data.AppState
import com.hongguotv.nativeapp.ui.theme.Gold
import com.hongguotv.nativeapp.ui.theme.Paper
import com.hongguotv.nativeapp.ui.theme.Rouge
import com.hongguotv.nativeapp.ui.theme.d
import com.hongguotv.nativeapp.ui.theme.ui

/** 触底续页的提前量：距列表尾部还有这么多项时就发起下一批，滑到底时数据已就位。 */
internal const val PRELOAD_AHEAD = 8

private val NEW_DRAMA_TABS = listOf("新剧推荐", "上新日历", "新剧预约")

/**
 * 「新剧」页：新剧推荐、上新日历、新剧预约三个子标签。
 *
 * 结构与排行榜完全一致——三个子标签共用**一个** LazyVerticalGrid：
 *   - 页头（标题/副标题/子标签）是滚动容器的第一个跨行 item，永远不随切标签销毁重建；
 *   - 切标签只替换后面的「海报区 items」，只是数据刷新，不再整页重建、不再闪「整理页面」；
 *   - gridState / 子标签 FocusRequester 都是本页稳定的 remember，切标签不重建、焦点不丢。
 *
 * 这正是排行榜「首次打开整理一次、之后切榜只换数据」的做法，从根上消除了
 * 「切到新剧预约 → 整页 LoadingState 顶掉 header → 焦点跑首页」的老问题。
 *
 * 遥控器：左右切子标签，向下进剧网格，剧卡确定键进详情。
 */
@Composable
fun NewDramaScreen(
    state: AppState,
    /** 设置里的「每行海报数」（0=自动）；与剧场/首页同口径。 */
    posterColumns: Int = 0,
    entryFocus: FocusRequester? = null,
    upFocus: FocusRequester? = null,
    /** 焦点回到顶栏时递增：单一列表据此滚回顶部初始位置（与排行榜/剧场同款）。 */
    returnToTopTick: Int = 0,
    onSubTab: (Int) -> Unit,
    onDetail: (Series) -> Unit,
    onLoadMore: () -> Unit,
    onRetry: () -> Unit,
    // 日历子标签所需回调
    onSelectDate: (String) -> Unit,
    onOpenCalendarItem: (CalendarItem) -> Unit,
    onReserve: (CalendarItem) -> Unit,
    onCancelCalendarReserve: (CalendarItem) -> Unit,
    onLoadMoreCalendar: () -> Unit,
    // 新剧预约子标签所需回调
    onSelectUpcoming: (String, String) -> Unit,
    onLoadUpcoming: () -> Unit,
    onLoadMoreUpcoming: () -> Unit,
    onOpenUpcomingItem: (UpcomingItem) -> Unit,
    onReserveUpcoming: (UpcomingItem) -> Unit,
    onCancelUpcomingReserve: (UpcomingItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val subTab = state.newDrama.subTab
    val s = state.newDrama
    val c = state.calendar
    val u = state.upcoming
    // 海报列数与剧场/首页同口径：设置里 3..8 列优先，否则紧凑屏 5 列、普通屏 6 列。
    val columns = if (posterColumns in 3..8) posterColumns else if (ui.compact) 5 else 6

    // 单一、稳定的滚动容器与焦点锚点——切子标签绝不重建（排行榜同款）。
    val gridState = rememberLazyGridState()
    val tabFoci = remember { List(NEW_DRAMA_TABS.size) { FocusRequester() } }
    // 新剧预约筛选行：每个 chip（维度名 + 每个选项）都有稳定焦点锚点。
    // 切换筛选后据此把焦点拉回刚点的那个 chip，否则列表整体替换、focusRestorer 找不到
    // 锚点就会把焦点抛回页面顶部（表现为「跑首页」，同时视线离开新剧页看不到红线）。
    val filterFoci = remember(u.rows.map { row -> row.key to row.options.map { it.id } }) {
        buildMap {
            u.rows.forEach { row ->
                put(row.key, FocusRequester())
                row.options.forEach { opt -> put("${row.key}|${opt.id}", FocusRequester()) }
            }
        }
    }
    // 刚被点选的筛选 chip 的锚点 key：切换后由 LaunchedEffect 把焦点拉回它。
    var lastFilterFocusKey by remember { mutableStateOf<String?>(null) }
    // 日期条的稳定状态：官方日期序列 + 本地选中索引，切子标签不丢选择。
    val strip = rememberDateStripState(
        days = c.days,
        selectedDate = c.selectedDate,
        onSelectDate = onSelectDate,
    )

    // 确认弹窗状态提到页面顶层（单一容器的 dialog 不能再放在某个 content 里）。
    var calendarConfirm by remember { mutableStateOf<CalendarItem?>(null) }
    var upcomingConfirm by remember { mutableStateOf<UpcomingItem?>(null) }

    // 加载一律由 ViewModel 的「切标签只拉当前标签」统一触发（setNewDramaSubTab / ensureNewDramaTabLoaded），
    // Screen 不再预加载其它标签，避免进页面就把日历/预约都拉起来。

    // 当前子标签的加载/翻页状态，供切标签回顶、流光带、无限滚动共用。
    val currentLoading = when (subTab) {
        0 -> s.loading
        1 -> c.loading
        else -> u.loading
    }
    val currentHasMore = when (subTab) {
        0 -> s.hasMore
        1 -> c.hasMore
        else -> u.hasMore
    }
    val currentItemCount = when (subTab) {
        0 -> s.items.size
        1 -> c.items.size
        else -> u.items.size
    }
    val currentError = when (subTab) {
        0 -> s.error
        1 -> c.error
        else -> u.error
    }
    // 页面级「是否已整理过内容」：VM 在任一首屏加载成功时置 everLoaded（含空数据的成功）。
    // 对齐排行榜 state.items.isEmpty() 的首屏判定，且更稳：接口返回空列表时也不会永久卡在
    //「正在获取新剧」；一旦就绪，之后切任何标签都只走 header 常驻 + LoadingSweep 红线。
    val pageReady = s.everLoaded || s.items.isNotEmpty() || c.items.isNotEmpty() || u.items.isNotEmpty()

    // 切子标签回顶：旧标签滚到下面的位置留着会让人以为「标签没切换」（排行榜同款）。
    LaunchedEffect(subTab) {
        if (gridState.firstVisibleItemIndex != 0 || gridState.firstVisibleItemScrollOffset != 0) {
            gridState.scrollToItem(0)
        }
    }
    // 切子标签后焦点拉回当前 chip。pageReady 作为 key：首屏走整页 LoadingState 时 header 不在组合树，
    // chip 尚未 attach、请求会失败；pageReady false→true（内容首次到位）时本效应重跑、
    // 此时 header 已进树，按帧重试必成功——与排行榜 LaunchedEffect(kind, items.isEmpty()) 同款。
    LaunchedEffect(subTab, pageReady) {
        repeat(10) {
            if (tabFoci[subTab].tryRequestFocus()) return@LaunchedEffect
            withFrameNanos { }
        }
    }
    // 切换预约筛选后：列表整体替换会让旧焦点节点消失，focusRestorer 把焦点抛回页面顶部。
    // 这里在筛选变化 + 加载完成后，主动把焦点拉回刚点选的那个筛选 chip（锚点已挂到每个 chip）。
    // u.loading 作为 key：切筛选瞬间 loading=true 拉一次，数据回来 loading=false 再拉一次确保 attach。
    LaunchedEffect(subTab, lastFilterFocusKey, u.loading) {
        if (subTab != 2 || lastFilterFocusKey == null) return@LaunchedEffect
        val requester = filterFoci[lastFilterFocusKey] ?: return@LaunchedEffect
        repeat(8) {
            if (requester.tryRequestFocus()) return@LaunchedEffect
            withFrameNanos { }
        }
    }
    // 焦点回到顶栏时回顶：只在偏离顶部时滚，避免无谓触发（排行榜同款）。
    LaunchedEffect(returnToTopTick) {
        if (returnToTopTick > 0 &&
            (gridState.firstVisibleItemIndex != 0 || gridState.firstVisibleItemScrollOffset != 0)
        ) {
            gridState.scrollToItem(0)
        }
    }
    // 无限滚动：按当前子标签选对应的游标与加载回调，监听可见末项是否接近末尾。
    LaunchedEffect(gridState, subTab, currentHasMore, currentItemCount) {
        if (!currentHasMore) return@LaunchedEffect
        snapshotFlow {
            val info = gridState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: return@snapshotFlow false
            currentItemCount > 0 && last >= info.totalItemsCount - PRELOAD_AHEAD
        }.collect { nearEnd ->
            if (nearEnd) when (subTab) {
                0 -> onLoadMore()
                1 -> onLoadMoreCalendar()
                else -> onLoadMoreUpcoming()
            }
        }
    }

    // 新剧预约的三组动态筛选行：纳入页头，与「新剧预约」主标签成一组，整体上移。
    // row_name 本身是该维度默认档，选中态 = 未选具体项；点具体项按 id 筛选，点 row_name 传空 id 清除。
    val upcomingFilters: @Composable () -> Unit = {
        Column {
            u.rows.forEachIndexed { rowIndex, row ->
                // 行间方向键交给 Compose 的二维几何搜索（自由度）：按「上」落到正上方最近的那个 chip，
                // 而不是统一钉到上一行的维度名。例：排序行「最快上线」正上方是受众行的「男频」，
                // 按上就该落「男频」；排序行行首「最高期待」正上方才是受众行行首「全部受众」。
                // 之前把每个 chip 的 up 硬链到「上一行维度名」，导致行内右侧的档位一按上就横跳到行首，
                // 手感是「被拽着走」而不是跟着位置走——这里必须放开。
                // 唯一保留的显式出口：第一行（载体行）往上 → 「新剧预约」主标签。它上方紧邻的就是
                // 子标签行，钉住可避免几何搜索在 LazyVerticalGrid 的 item 边界上越过子标签行落到顶栏。
                val rowUpFocus = if (rowIndex == 0) tabFoci[2] else null
                val chosen = u.selected[row.key].orEmpty()
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(d(8)),
                ) {
                    Box(Modifier.width(d(2)).height(d(16)).background(Gold.Core.copy(alpha = 0.6f)))
                    SelectChip(
                        text = row.label,
                        selected = chosen.isBlank(),
                        onClick = {
                            lastFilterFocusKey = row.key
                            onSelectUpcoming(row.key, "")
                        },
                        accent = Gold.Core,
                        focusRequester = filterFoci[row.key],
                        upFocus = rowUpFocus,
                    )
                    row.options.forEach { opt ->
                        val chipKey = "${row.key}|${opt.id}"
                        SelectChip(
                            text = opt.label,
                            selected = chosen == opt.id,
                            onClick = {
                                lastFilterFocusKey = chipKey
                                onSelectUpcoming(row.key, opt.id)
                            },
                            accent = Gold.Core,
                            focusRequester = filterFoci[chipKey],
                            upFocus = rowUpFocus,
                        )
                    }
                }
                if (rowIndex < u.rows.lastIndex) Spacer(Modifier.height(d(10)))
            }
        }
    }

    // 与剧场/排行榜逐项对齐的页头：displaySmall 标题 + d(6) + bodySmall 副标题 + d(16) + 标签行 spacedBy(d(12))。
    // 不加 gutter——滚动容器 contentPadding 已带；切标签且旧列表还在时用 LoadingSweep 给反馈。
    val header: @Composable () -> Unit = {
        Column {
            Text(
                "新剧",
                style = MaterialTheme.typography.displaySmall,
                color = Paper.Pure,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(d(6)))
            Text(
                "上新、预约、日历一站直达，好剧不错过。",
                style = MaterialTheme.typography.bodySmall,
                color = Paper.Tertiary,
            )
            Spacer(Modifier.height(d(16)))
            Row(
                horizontalArrangement = Arrangement.spacedBy(d(12)),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                NEW_DRAMA_TABS.forEachIndexed { index, label ->
                    SelectChip(
                        text = label,
                        selected = subTab == index,
                        onClick = { onSubTab(index) },
                        accent = Rouge.Core,
                        // 每个 chip 挂自己的 requester，切标签后由上面的 LaunchedEffect 拉回焦点。
                        focusRequester = tabFoci[index],
                        // 导航栏「下」的入口锚点挂到「当前子标签」chip，而不是固定 chip0：
                        // 从追剧页「新剧预约 ›」进入时 subTab=2，按「下」要落到「新剧预约」chip；
                        // 从顶栏正常进入时 subTab=0，落到「新剧推荐」chip。两处入口都对准当前标签。
                        modifier = if (index == subTab && entryFocus != null) Modifier.focusRequester(entryFocus) else Modifier,
                        upFocus = upFocus,
                    )
                }
            }
            if (subTab == 2) {
                // 新剧预约：筛选行紧贴主标签行（整体上移），红线槽用更小的对称间距夹在正中间，
                // 槽位恒定占位，流光只在加载时出现，加载/完成都不跳位置。
                Spacer(Modifier.height(d(4)))
                Box(Modifier.fillMaxWidth().height(d(3))) {
                    if (currentLoading) LoadingSweep(label = "newdrama-sweep")
                }
                Spacer(Modifier.height(d(4)))
                upcomingFilters()
            } else if (currentLoading) {
                // 推荐/日历：页头常驻，只在标签下方补一条红线流光带作反馈（排行榜同款）。
                Spacer(Modifier.height(d(10)))
                LoadingSweep(label = "newdrama-sweep")
            }
        }
    }

    Box(modifier.fillMaxSize()) {
        // 两段式渲染（对齐排行榜）：整页从未有过内容时只显示「正在获取新剧」，
        // 页头（标题/副标题/子标签）此时根本不进组合树——整理完标签才出来。
        // 一旦任一标签数据到位（pageReady），页头常驻，后续切标签只走下方 grid + 红线，
        // 绝不再整页「正在整理」，也就不会销毁 header 导致焦点跑首页。
        if (!pageReady) {
            when {
                currentError != null && currentItemCount == 0 ->
                    ErrorState(currentError, onRetry, focusRequester = entryFocus)
                else -> LoadingState(label = "正在获取新剧", modifier = Modifier.fillMaxSize())
            }
        } else LazyVerticalGrid(
            state = gridState,
            columns = GridCells.Fixed(columns),
            modifier = Modifier.fillMaxSize().focusGroup().focusRestorer(),
            contentPadding = PaddingValues(start = ui.gutter, end = ui.gutter, top = d(96), bottom = d(60)),
            horizontalArrangement = Arrangement.spacedBy(d(16)),
            verticalArrangement = Arrangement.spacedBy(d(24)),
        ) {
            // 页头：固定第一个 item，切子标签不重建、不销毁。
            item(span = { GridItemSpan(maxLineSpan) }) {
                header()
            }

            when (subTab) {
                                // ---- 新剧推荐：默认「全部」口径的剧网格 ----
                                0 -> {
                                    when {
                                        // 切到本标签而数据还没到位：页头红线已在转，这里只留空占位，不再整页「正在整理」。
                                        s.loading && s.items.isEmpty() -> item(span = { GridItemSpan(maxLineSpan) }) { Spacer(Modifier.height(d(80))) }
                                        s.error != null && s.items.isEmpty() -> item(span = { GridItemSpan(maxLineSpan) }) {
                                            ErrorState(s.error, onRetry)
                                        }
                                        else -> itemsIndexed(s.items, key = { _, item -> item.id }) { _, item ->
                                            PosterCard(
                                                series = item,
                                                onClick = { onDetail(item) },
                                                fillWidth = true,
                                                // 左上角两枚 chip：先「真人剧/漫剧」再题材（用户要的固定版式）。
                                                // 分类优先认 tags 里接口明说的剧种词；这条链路的 tags 往往只有题材，
                                                // 认不出就用 App 已经按 contentType 算好的剧种兜底——
                                                // 这是全站统一口径（剧场/收藏同用），不在展示层二次猜编码，
                                                // 也保住真人/漫剧区分（不能像早期那样整屏兜底成真人剧）。
                                                category = item.categoryFromTags()
                                                    .ifBlank { item.contentType.posterCategoryLabel() },
                                                genre = item.genreLabel(),
                                            )
                                        }
                                    }
                                }

                // ---- 上新日历：日期条 + 当日剧 ----
                1 -> {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        DateScroller(
                            dates = strip.dates,
                            centerIndex = strip.centerIndex,
                            canGoPrev = strip.canGoPrev,
                            canGoNext = strip.canGoNext,
                            onSelectIndex = strip.onSelectIndex,
                            // 504 = 箭头 30×2 + 8×2 + 视窗 404 + 容器内边距 12×2。
                            // 视窗 404 = 5 格 ×76 + 4 条缝 ×6，滑轨方案加了缝，比原来宽 24。
                            modifier = Modifier.width(d(504)),
                        )
                    }
                    when {
                        // 切到本标签/换日期而数据还没到位：页头红线已在转，只留空占位。
                        c.loading && c.items.isEmpty() -> item(span = { GridItemSpan(maxLineSpan) }) { Spacer(Modifier.height(d(80))) }
                        c.error != null && c.items.isEmpty() -> item(span = { GridItemSpan(maxLineSpan) }) {
                            ErrorState(c.error, onRetry)
                        }
                        c.items.isEmpty() -> item(span = { GridItemSpan(maxLineSpan) }) {
                            EmptyState(title = "这天暂无上新", subtitle = "换个日期看看，或稍后再来")
                        }
                        else -> {
                            item(span = { GridItemSpan(maxLineSpan) }) {
                                SectionHeader(title = "当日上新")
                            }
                            itemsIndexed(c.items, key = { _, item -> item.series.id }) { _, item ->
                                CalendarPoster(
                                    item = item,
                                    onOpen = { onOpenCalendarItem(item) },
                                    // 未上线的剧统一弹预约确认框：未登录/无官方凭证时确认即记为本机预约，
                                    // 已登录且有凭证时优先走官方云端，失败自动降级本机。
                                    onReserveRequest = { calendarConfirm = item },
                                )
                            }
                        }
                    }
                }

                // ---- 新剧预约：剧网格（筛选行已纳入页头，与「新剧预约」主标签成组） ----
                else -> {
                    when {
                        // 切到本标签/换筛选而数据还没到位：页头红线已在转，只留空占位，不再整页「正在整理」。
                        u.loading && u.items.isEmpty() -> item(span = { GridItemSpan(maxLineSpan) }) { Spacer(Modifier.height(d(80))) }
                        u.error != null && u.items.isEmpty() -> item(span = { GridItemSpan(maxLineSpan) }) {
                            ErrorState(u.error, onLoadUpcoming)
                        }
                        u.rows.isEmpty() && u.items.isEmpty() -> item(span = { GridItemSpan(maxLineSpan) }) {
                            Spacer(Modifier.height(d(80)))
                        }
                        else -> itemsIndexed(u.items, key = { _, item -> item.show.series.id }) { _, item ->
                            val show = item.show
                            val canReserve = show.isReservable()
                            // 标签全部内嵌进海报（题材/状态/预约人数/上线时间/剧名），海报下方不再有文字行。
                            // 焦点落点仍是 PosterCard 本身，上一轮修好的筛选行/主标签上行链不受影响。
                            PosterCard(
                                series = show.series,
                                // 可预约的剧：点海报先弹确认框（立即预约/取消预约 + 返回）。
                                onClick = { if (canReserve) upcomingConfirm = item else onOpenUpcomingItem(item) },
                                fillWidth = true,
                                // 剧名/题材/状态/预约人数/上线时间全部内嵌进海报，海报下方不留任何文字行。
                                // 必须显式关掉下方标题——否则 PosterCard 默认 showTitle=true 会在海报下方
                                // 再画一遍剧名，与 overlay 内的剧名重复（第一遍审计发现）。
                                showTitle = false,
                                subtitle = null,
                                // 与上新日历共用同一套内嵌标签层，版式只有一处实现。
                                overlay = {
                                    ReservePosterOverlay(
                                        show = show,
                                        // 这一页顶部就是「新剧预约」，进到这里的全是待上线的剧，
                                        // 再给每张卡挂一枚「真人剧/漫剧」只是把 tab 抄一遍，
                                        // 而这条链路普遍不下发 content_type，抄出来的还常常是错的
                                        // （排排「真人剧」）。分类位留空，只在题材那枚上标真东西。
                                        category = "",
                                        // 官方 category 是题材串（玄幻仙侠/都市/现代…）；
                                        // 它为空时才退回 tags 里的题材词。
                                        genre = item.category.ifBlank { show.series.genreLabel() },
                                        anticipation = item.anticipation,
                                        release = item.subInfo.ifBlank { item.expectedRelease },
                                    )
                                },
                            )
                        }
                    }
                }
            }
        }

        // 上新日历的预约确认框：主按钮按订阅态切换「取消预约 / 立即预约」，次按钮「返回」。
        calendarConfirm?.let { item ->
            val subscribed = item.subscribed
            val detail = buildString {
                if (item.note.isNotBlank()) append("${item.note}。")
                if (isEmpty()) {
                    append(
                        if (subscribed) "这部剧已预约，上线后会在应用内提醒你。"
                        else "这部剧还没上线，预约后上线会在应用内提醒你。"
                    )
                }
            }
            AppDialog(
                title = item.series.title,
                message = detail,
                confirmText = if (subscribed) "取消预约" else "立即预约",
                dismissText = "返回",
                onConfirm = {
                    if (subscribed) onCancelCalendarReserve(item) else onReserve(item)
                    calendarConfirm = null
                },
                onDismiss = { calendarConfirm = null },
            )
        }
        // 新剧预约的确认框：只在本子标签内可达。
        upcomingConfirm?.let { item ->
            val subscribed = item.show.subscribed
            val detail = buildString {
                // 与海报内嵌标签同一口径：优先官方 subInfo（「预计12月上线」），再退时间戳文案。
                // 若文案已自带「预计」就不再重复加前缀，避免「预计上线：预计12月上线。」
                val release = item.subInfo.ifBlank { item.expectedRelease }
                if (release.isNotBlank()) {
                    append(if (release.contains("预计")) "${release}。" else "预计上线：${release}。")
                }
                if (item.anticipation.isNotBlank()) append("${item.anticipation}。")
                if (isEmpty()) {
                    append(
                        if (subscribed) "这部剧已预约，上线后会在应用内提醒你。"
                        else "这部剧还没上线，预约后上线会在应用内提醒你。"
                    )
                }
            }
            AppDialog(
                title = item.show.series.title,
                message = detail,
                confirmText = if (subscribed) "取消预约" else "立即预约",
                dismissText = "返回",
                onConfirm = {
                    if (subscribed) onCancelUpcomingReserve(item) else onReserveUpcoming(item)
                    upcomingConfirm = null
                },
                onDismiss = { upcomingConfirm = null },
            )
        }
    }
}
