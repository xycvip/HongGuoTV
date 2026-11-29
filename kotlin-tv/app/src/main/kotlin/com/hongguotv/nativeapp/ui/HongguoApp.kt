// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hongguotv.nativeapp.AppUpdateInstaller
import com.hongguotv.core.Series
import com.hongguotv.nativeapp.BuildConfig
import com.hongguotv.nativeapp.ui.components.AmbientBackground
import com.hongguotv.nativeapp.ui.components.ApiStatusDialog
import com.hongguotv.nativeapp.ui.components.LoadingState
import com.hongguotv.nativeapp.ui.components.ToastHost
import com.hongguotv.nativeapp.ui.components.UpdateDialog
import com.hongguotv.nativeapp.ui.components.TopBar
import com.hongguotv.nativeapp.ui.components.tryRequestFocus
import com.hongguotv.nativeapp.ui.data.AppViewModel
import com.hongguotv.nativeapp.ui.data.LoginMode
import com.hongguotv.nativeapp.ui.nav.CollectionKind
import com.hongguotv.nativeapp.ui.nav.Route
import com.hongguotv.nativeapp.ui.nav.Tab
import com.hongguotv.nativeapp.ui.player.PlayerSession
import com.hongguotv.nativeapp.ui.screens.AccountScreen
import com.hongguotv.nativeapp.ui.screens.ActorRankScreen
import com.hongguotv.nativeapp.ui.screens.CastScreen
import com.hongguotv.nativeapp.ui.screens.CollectionScreen
import com.hongguotv.nativeapp.ui.screens.DetailScreen
import com.hongguotv.nativeapp.ui.screens.HomeScreen
import com.hongguotv.nativeapp.ui.screens.LibraryScreen
import com.hongguotv.nativeapp.ui.screens.LibraryTab
import com.hongguotv.nativeapp.ui.screens.PlayerScreen
import com.hongguotv.nativeapp.ui.screens.RankingScreen
import com.hongguotv.nativeapp.ui.screens.ScriptBootstrapScreen
import com.hongguotv.nativeapp.ui.screens.SearchScreen
import com.hongguotv.nativeapp.ui.screens.SettingsScreen
import com.hongguotv.nativeapp.ui.screens.TheaterScreen
import java.io.File
import com.hongguotv.nativeapp.ui.theme.Ink
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun HongguoApp(vm: AppViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableStateOf(Tab.HOME) }
    var route by remember { mutableStateOf<Route>(Route.Main) }
    // 启动门控：开关开启时，feed 就绪前显示启动态而不是首页——满足「打开就播 feed、不闪首页」。
    // feed 拿到后直接进播放器；失败/关闭则放行到首页。一次开机只判定一次，返回首页不会重播。
    var startupGate by remember { mutableStateOf(vm.extras.startupAutoplay) }
    // 启动返回保护：开启启动播放的这次开机，第一次按返回只回首页、不退出 app。
    // 覆盖三个阶段：门控期间（feed 加载中）、启动播放器、feed 为空已放行。
    // 用掉后置 false，之后在首页按返回才正常退出，符合标准返回栈。
    var startupBackGuard by remember { mutableStateOf(vm.extras.startupAutoplay) }
    // 首页焦点是否在顶栏：内容区按返回先把光标钉回导航栏（不退出），
    // 已在导航栏再按返回才退出 app。由 TopBar 的 onFocusChanged 实时上报。
    var navFocused by remember { mutableStateOf(true) }
    var clock by remember { mutableStateOf("") }
    var showApiStatus by remember { mutableStateOf(false) }
    // 启动选剧第一层的上下键切剧请求（索引）；由下方 LaunchedEffect 拉取新剧分集并重建播放器。
    var pendingStartupSwitch by remember { mutableStateOf<Int?>(null) }
    // 「接着看」直连播放：取剧集列表期间拦住重复点击，避免叠出多次跳转。
    var resumingSeriesId by remember { mutableStateOf<String?>(null) }
    val appScope = rememberCoroutineScope()
    val context = LocalContext.current
    val apiStatus by vm.apiStatus.collectAsStateWithLifecycle()
    val update by vm.update.collectAsStateWithLifecycle()
    // 启动选剧池：第一页快照先起播，剩余页由 VM 后台补齐后这里变长。
    val filledStartupCandidates by vm.startupCandidates.collectAsStateWithLifecycle()
    val snapshot = remember(state.library.version, state.settingsRevision) { runCatching { vm.settingsSnapshot() }.getOrNull() }

    // 全新安装没有内置脚本：先下载再进主界面，避免空门面渲染出一堆错误态。
    if (state.scriptSetup.active) {
        ScriptBootstrapScreen(
            state = state.scriptSetup,
            versionName = BuildConfig.VERSION_NAME,
            onRetry = vm::retryScriptBootstrap,
        )
        return
    }

    // 每个主页面第一个可聚焦元素的锚点：导航栏选中项按下、返回首页、冷启动都靠它定位光标。
    val homeEntry = remember { FocusRequester() }
    val theaterEntry = remember { FocusRequester() }
    val rankEntry = remember { FocusRequester() }
    val libraryEntry = remember { FocusRequester() }
    val settingsEntry = remember { FocusRequester() }
    val accountEntry = remember { FocusRequester() }
    fun entryOf(target: Tab): FocusRequester? = when (target) {
        Tab.HOME -> homeEntry
        Tab.THEATER -> theaterEntry
        Tab.RANK -> rankEntry
        Tab.LIBRARY -> libraryEntry
        Tab.SETTINGS -> settingsEntry
        Tab.ACCOUNT -> accountEntry
    }
    // 导航项各自的锚点。切页、返回首页时把光标钉在「下划线所在的那一项」上，
    // 而不是散落在上一页残留的位置——这是「红线到首页、光标还在设置」的修法。
    val tabAnchors = remember { Tab.entries.associateWith { FocusRequester() } }
    // 内容区是否已经有可聚焦元素。没有时不要把导航项的「下」指过去，
    // 否则会指向一个尚未 attach 的 requester，焦点移动直接抛异常。
    val contentReady = when (tab) {
        // HomeScreen 在 Hero 有数据时把入口挂在 Hero 浏览锚点；没有 Hero 才挂到第一排片单。
        // 空错误态则把同一个入口挂到「重新加载」按钮；纯加载态没有可聚焦目标。
        Tab.HOME -> {
            val emptyLoading = state.home.loading && state.home.shelves.isEmpty()
            val emptyError = state.home.error != null && state.home.shelves.isEmpty()
            !emptyLoading && (
                emptyError || state.home.hero.isNotEmpty() || state.home.visibleShelves.isNotEmpty()
            )
        }
        // 剧场/榜单的加载态没有焦点控件；数据空错误态则可进入重新加载按钮。
        Tab.THEATER -> state.theater.items.isNotEmpty() ||
            (state.theater.error != null && !state.theater.loading)
        Tab.RANK -> state.ranking.items.isNotEmpty() ||
            (state.ranking.error != null && !state.ranking.loading)
        // 追剧页即使历史/收藏为空，也始终显示「观看历史 / 我的收藏」标签，
        // entryFocus 就挂在「观看历史」标签上，不应依赖列表数据量。
        Tab.LIBRARY -> true
        // 设置页是静态布局，只要有快照就一定有可聚焦项（分类导轨）。
        Tab.SETTINGS -> snapshot != null
        // 账号页始终有入口：未登录时是登录方式标签，已登录时是退出登录按钮。
        Tab.ACCOUNT -> true
    }

    LaunchedEffect(Unit) {
        while (true) {
            clock = runCatching { SimpleDateFormat("HH:mm", Locale.CHINA).format(Date()) }.getOrDefault("")
            delay(15_000)
        }
    }

    // 定时关闭·退出应用：到点在顶层落到 Activity，彻底退出回桌面。
    // 暂停动作由 PlayerRoute 单独收集，避免顶层拿不到播放器会话。
    LaunchedEffect(Unit) {
        vm.sleepFire.collect { action ->
            if (action == com.hongguotv.nativeapp.ui.data.SleepAction.EXIT) {
                (context as? android.app.Activity)?.finishAffinity()
                kotlin.system.exitProcess(0)
            }
        }
    }

    LaunchedEffect(state.toast) {
        val message = state.toast ?: return@LaunchedEffect
        // Clearing all data may spend up to 30 seconds draining pending disk writes.
        // Keep this progress message visible for the whole wait instead of letting the
        // normal short toast disappear and making the app look unresponsive.
        delay(if (message.startsWith("正在保存尚未保存完成的数据")) 45_000 else 2400)
        vm.clearToast()
    }

    // 启动后静默检查一次更新：只有发现新版才弹窗，且不在播放页打扰。
    LaunchedEffect(state.booted, route) {
        if (!state.booted || route != Route.Main) return@LaunchedEffect
        delay(6_000)
        vm.autoCheckUpdates()
    }

    // 启动时播放推荐：进入播放器的「选剧第一层」，上下键切剧、确定键进完整控制层、返回键回首页。
    // feed 直出分集：拉一次信息流就拿到「剧 + 分集」，起播不再逐部 detail、不落磁盘缓存。
    // 门控期间显示启动态而非首页；拿到候选直接进播放器，失败/关闭才放行到首页。
    // 一次开机只消费一次（VM 内 startupConsumed 保证），返回首页不会重播。
    // 用户在 feed 加载期间按了返回（startupBackGuard 已消费）：不再跳播放器，放行首页。
    LaunchedEffect(state.booted, route) {
        if (!state.booted) return@LaunchedEffect
        if (!vm.extras.startupAutoplay) {
            startupGate = false
            startupBackGuard = false
            return@LaunchedEffect
        }
        val current = route
        // 已在启动播放器里（首次进入后 route 变化重跑）：只确保门控已放行，不覆盖播放。
        if (current is Route.Player && current.startupCandidates.isNotEmpty()) {
            startupGate = false
            return@LaunchedEffect
        }
        if (current != Route.Main) return@LaunchedEffect
        // 用户已按返回表达「回首页」：即使此刻 feed 到达也不再起播。
        if (!startupBackGuard) {
            startupGate = false
            return@LaunchedEffect
        }

        val candidates = vm.consumeStartupRecommendations()
        if (candidates.isEmpty()) {
            // feed 不可用：放行到首页，不让用户卡在启动态。
            startupGate = false
            return@LaunchedEffect
        }
        // consume 期间用户可能按了返回，拿到候选后再核对一次。
        if (!startupBackGuard) {
            startupGate = false
            return@LaunchedEffect
        }
        val first = candidates.first()
        if (first.episodes.isNotEmpty()) {
            route = Route.Player(
                series = first,
                episodes = first.episodes,
                episodeIndex = 0,
                startupCandidates = candidates,
                startupIndex = 0,
            )
        }
        startupGate = false
    }

    // 启动选剧第一层：上下键切剧 → 拉新剧分集 → 重建播放器（换剧但留在第一层）。
    LaunchedEffect(pendingStartupSwitch) {
        val index = pendingStartupSwitch ?: return@LaunchedEffect
        pendingStartupSwitch = null
        val player = route as? Route.Player ?: return@LaunchedEffect
        // 切剧池用后台补齐后的列表：启动只等了第一页，后续页稍后到达，
        // 这里若仍读 Route 里的首屏快照（只有第一页的 2 部），按到第 3 部就会落空。
        val pool = if (player.startupCandidates.isNotEmpty()) {
            filledStartupCandidates.ifEmpty { player.startupCandidates }
        } else player.startupCandidates
        val next = pool.getOrNull(index) ?: return@LaunchedEffect
        if (next.id == player.series.id) return@LaunchedEffect
        // 候选剧自带 feed 直出的分集，零网络秒切；不做 detail 兜底。
        val episodes = next.episodes
        if (episodes.isNotEmpty()) {
            route = Route.Player(
                series = next,
                episodes = episodes,
                episodeIndex = 0,
                startupCandidates = pool,
                startupIndex = index,
            )
        }
    }

    // 首页可见性：冷启动用缓存顶首屏，切走后静默补网络，回来就是新内容。
    LaunchedEffect(tab, route, state.booted) {
        vm.setHomeVisible(state.booted && tab == Tab.HOME && route == Route.Main)
    }

    // 脚本热更新与详情任务生命周期由同一路由驱动。
    // Route.Player 与 Route.Detail 的同剧 ID 保持同一详情上下文，确保播放返回时不丢详情。
    LaunchedEffect(route) {
        vm.setPlayerVisible(route is Route.Player)
        when (val current = route) {
            is Route.Detail -> vm.setDetailContext(current.seriesId, current.seed)
            is Route.Player -> vm.setDetailContext(current.series.id)
            else -> vm.setDetailContext(null)
        }
    }

    // 从播放器退回详情时，把播放器刚写进本地库的进度同步到详情页。
    LaunchedEffect(route) {
        if (route is Route.Detail) vm.refreshDetailResume()
    }

    // 进入详情且请求了「自动播放」时，等详情就绪后直接进播放器。
    LaunchedEffect(route, state.detail.loading) {
        val current = route
        if (current is Route.Detail && current.autoplay && !state.detail.loading) {
            val detail = state.detail.detail
            if (detail != null && detail.episodes.isNotEmpty()) {
                route = Route.Player(
                    series = detail.series,
                    episodes = detail.episodes,
                    episodeIndex = state.detail.resumeIndex.coerceIn(0, detail.episodes.lastIndex),
                    positionMs = state.detail.resumePosition,
                )
            }
        }
    }

    // 投播匹配成功后只留一个跳转请求：消费后立刻清空，避免重组时重复进详情。
    LaunchedEffect(state.cast.open) {
        val open = state.cast.open ?: return@LaunchedEffect
        vm.consumeCastOpen()
        route = Route.Detail(open.series.id, open.series, autoplay = true)
    }

    // 冷启动、切换 Tab、从详情/搜索返回时，把光标带回「下划线所在的导航项」。
    // 之前这里请求的是内容区第一个元素，一旦数据没就绪/未 attach 就整段失败，
    // 表现为下划线已经跳到首页、光标还赖在设置上，再按一次确定又回设置页。
    var pendingFocus by remember { mutableStateOf<Tab?>(null) }
    // 非当前导航项按「下」：先切页，等这一页的内容落点 attach 后再把焦点交过去。
    var pendingContent by remember { mutableStateOf<Tab?>(null) }
    // 切季后希望光标落在新季的季签上，连按左右就能换季；详情页请求一次后回清。
    var pendingSeasonFocus by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(tab, route, state.booted) {
        // 从导航项按下进内容时由 pendingContent 接管光标，不在成功进入后拉回导航栏。
        if (route == Route.Main && state.booted && pendingContent == null) pendingFocus = tab
    }
    LaunchedEffect(pendingFocus, route, state.booted) {
        val target = pendingFocus ?: return@LaunchedEffect
        if (route != Route.Main || !state.booted) return@LaunchedEffect
        val requester = tabAnchors[target] ?: return@LaunchedEffect
        repeat(20) {
            if (requester.tryRequestFocus()) {
                pendingFocus = null
                return@LaunchedEffect
            }
            withFrameNanos { }
        }
    }

    // 导航栏按「下」只进入当前选中页，不根据焦点所在的导航项切页。
    // 即时请求失败或页面尚未就绪时，保留意图并在入口 attach 后重试，
    // 避免几何搜索把焦点送到其他页面。
    LaunchedEffect(pendingContent, tab, route, state.booted, contentReady) {
        val target = pendingContent ?: return@LaunchedEffect
        if (route != Route.Main) {
            // 用户已离开主页面（搜索、详情、投播等）：取消旧的「进入内容」意图，
            // 避免返回主页面时无缘无故自动跳进之前的列表。
            pendingContent = null
            return@LaunchedEffect
        }
        if (!state.booted) return@LaunchedEffect
        if (tab != target) {
            // 用户已切到别的页：旧的进入意图作废，并把焦点同步到新选中页导航项。
            pendingContent = null
            pendingFocus = tab
            return@LaunchedEffect
        }
        val requester = entryOf(target)
        if (requester == null) {
            // 这一页本来就没有内容落点（设置/账号）：停在导航项，清掉意图。
            tabAnchors[target]?.tryRequestFocus()
            pendingContent = null
            return@LaunchedEffect
        }
        if (!contentReady) {
            // 有落点但内容还在加载：保持 pendingContent，等 contentReady 变 true 后
            // 本 effect 会因依赖变化重启，再把焦点精确送进去。此时绝不动焦点、也不清除意图。
            return@LaunchedEffect
        }
        // 内容就绪：落点可能刚 attach，多试几帧确保成功。
        var moved = false
        var attempts = 0
        while (!moved && attempts < 30) {
            moved = requester.tryRequestFocus()
            if (!moved) withFrameNanos { }
            attempts++
        }
        // 极端情况仍未 attach：停在导航项，绝不让焦点掉进别的页面。
        if (!moved) tabAnchors[target]?.tryRequestFocus()
        pendingContent = null
    }

    BackHandler(enabled = route != Route.Main) {
        route = when (val current = route) {
            // 启动选剧模式：系统返回键与界面返回按钮一致，直接回首页、不绕详情页。
            is Route.Player -> if (current.startupCandidates.isNotEmpty()) {
                startupBackGuard = false
                Route.Main
            } else Route.Detail(current.series.id, current.series)
            // 详情页记着来源：从演员榜点进作品，返回要回演员榜（列表还在，秒开）。
            is Route.Detail -> current.from ?: Route.Main
            is Route.ActorRank -> {
                vm.closeActorRank()
                Route.Main
            }
            else -> Route.Main
        }
    }

    // 第一次进演员榜：列表为空才拉，返回再进来直接用上次的名单。
    LaunchedEffect(route) {
        if (route == Route.ActorRank && state.actorRank.items.isEmpty() && !state.actorRank.loading) {
            vm.loadActorRank()
        }
    }

    BackHandler(enabled = route == Route.Main && tab != Tab.HOME) {
        tab = Tab.HOME
    }
    BackHandler(enabled = route == Route.Main && tab == Tab.HOME) {
        // 启动播放模式下第一次按返回：放行到首页、不退出 app。
        // 门控期间（startupGate=true）走这里，feed 空已放行（gate=false）也走这里，
        // 统一做到「不管能不能读到 feed，开机按返回都回首页而不是回桌面」。
        if (startupBackGuard) {
            startupBackGuard = false
            startupGate = false
        } else if (!navFocused) {
            // 焦点还在内容区（hero/海报等）：先把光标钉回当前导航项，不退出。
            // navFocused 只由 TopBar 的 onFocusChanged 按真实焦点回置：
            // 焦点成功回到导航栏后变 true，再按一次才退出；请求失败则保持 false，
            // 下次返回继续尝试钉回，绝不会「光标没回去却直接退出」。
            tabAnchors[Tab.HOME]?.tryRequestFocus()
        } else {
            (context as? Activity)?.finish()
        }
    }

    AmbientBackground {
        AnimatedContent(
            targetState = route,
            transitionSpec = {
                (fadeIn(androidx.compose.animation.core.tween(260)) + slideInHorizontally { it / 24 })
                    .togetherWith(fadeOut(androidx.compose.animation.core.tween(180)))
            },
            label = "route",
        ) { target ->
            when (target) {
                Route.Main -> if (startupGate) {
                    // 启动播放门控：feed 就绪前显示启动态，不闪首页、不加载首页数据。
                    LoadingState(label = "正在准备推荐…")
                } else Box(Modifier.fillMaxSize()) {
                    MainTabContent(
                        tab = tab,
                        vm = vm,
                        state = state,
                        snapshot = snapshot,
                        onTab = { tab = it },
                        onDetail = { series -> vm.openDetail(series); route = Route.Detail(series.id, series) },
                        onPlay = { series -> vm.openDetail(series); route = Route.Detail(series.id, series, autoplay = true) },
                        onResume = { series ->
                            if (resumingSeriesId == null) {
                                resumingSeriesId = series.id
                                vm.toast("正在打开上次进度…")
                                appScope.launch {
                                    val detail = vm.playbackDetail(series)
                                    resumingSeriesId = null
                                    if (detail != null && detail.episodes.isNotEmpty()) {
                                        val (index, position) = vm.resumePoint(series.id, detail.episodes.size)
                                        route = Route.Player(detail.series, detail.episodes, index, position)
                                    } else {
                                        // 取不到剧集列表时退回详情页，这条路用户至少能重试。
                                        vm.toast("暂时无法获取剧集，已打开详情页")
                                        vm.openDetail(series)
                                        route = Route.Detail(series.id, series)
                                    }
                                }
                            }
                        },
                        onSearch = { vm.openSearch(); route = Route.Search },
                        onCollection = { kind -> route = Route.Collection(kind) },
                        onActorRank = { route = Route.ActorRank },
                        onApiStatus = { showApiStatus = true },
                        homeEntry = homeEntry,
                        theaterEntry = theaterEntry,
                        rankEntry = rankEntry,
                        libraryEntry = libraryEntry,
                        settingsEntry = settingsEntry,
                        accountEntry = accountEntry,
                        upFocus = tabAnchors[tab],
                    )
                    TopBar(
                        current = tab,
                        onSelect = { selected -> tab = selected },
                        onSearch = { vm.openSearch(); route = Route.Search },
                        onCast = { route = Route.Cast },
                        elevated = false,
                        clock = if (snapshot?.showClock == true) clock else "",
                        accountName = state.account.nickname.takeIf { state.account.signedIn },
                        accountAvatar = state.account.avatar.takeIf { state.account.signedIn }.orEmpty(),
                        onAccount = {
                            tab = Tab.ACCOUNT
                            if (!state.account.signedIn && state.account.mode == LoginMode.QR &&
                                state.account.qrBitmap == null
                            ) {
                                vm.startQrLogin()
                            }
                        },
                        apiStatus = apiStatus,
                        onApiStatus = { showApiStatus = true },
                        contentEntry = entryOf(tab)?.takeIf { contentReady },
                        tabFocus = tabAnchors,
                        onNavFocusChanged = { navFocused = it },
                        onEnterContent = { selected ->
                            // 仅记录当前选中页的进入意图；不因焦点所在的导航项切换页面。
                            // 即使即时 requestFocus 失败，也由 pendingContent 等待 attach 后重试。
                            if (selected == tab) pendingContent = selected
                        },
                        modifier = Modifier.align(Alignment.TopCenter),
                    )
                }

                is Route.Cast -> CastScreen(
                    state = state.cast,
                    onBack = { route = Route.Main },
                    showBack = snapshot?.showScreenBack == true,
                    onStart = vm::startCastServer,
                    onRestart = vm::restartCastServer,
                    onStop = vm::stopCastServer,
                    onDismissCandidates = vm::dismissCastCandidates,
                    onPick = vm::pickCastCandidate,
                )

                is Route.Search -> SearchScreen(
                    state = state.search,
                    onQuery = vm::updateQuery,
                    onSubmit = { vm.submitSearch(it) },
                    onType = vm::setSearchType,
                    onKeyboard = vm::toggleKeyboard,
                    onLoadMore = vm::loadMoreSearch,
                    onClearHistory = vm::clearSearchHistory,
                    onClear = vm::clearSearch,
                    // 最近搜索只保留纯关键词，点击统一走综合搜索：当初综合搜人名被强制记成短剧，
                    // 若带上 type 回去就会退化成只搜短剧而搜不到演员名。
                    onHistory = { q -> vm.submitSearch(q, null) },
                    onDetail = { series -> vm.openDetail(series); route = Route.Detail(series.id, series) },
                    onBack = { route = Route.Main },
                )

                is Route.Detail -> DetailScreen(
                    state = state.detail,
                    // 页内返回箭头与遥控器返回键走同一条路：从演员榜点进来的作品，回演员榜。
                    onBack = { route = target.from ?: Route.Main },
                    focusSeasonId = pendingSeasonFocus,
                    onSeasonFocusConsumed = { pendingSeasonFocus = null },
                    onPlay = { index, position ->
                        val detail = state.detail.detail
                        if (detail != null && detail.episodes.isNotEmpty()) {
                            route = Route.Player(detail.series, detail.episodes, index, position)
                        }
                    },
                    onNextEpisode = {},
                    onFavorite = { state.detail.series?.let { vm.toggleFavorite(it) } },
                    onSeries = { series ->
                        // 从季签切换时把光标留在新季上；从相关推荐进来则按常规落在播放键。
                        pendingSeasonFocus = series.id
                        vm.openDetail(series)
                        route = Route.Detail(series.id, series)
                    },
                    onActor = vm::openActor,
                    onActorClose = vm::closeActor,
                    onActorDetail = { series ->
                        // 先关弹窗再切路由：否则新详情页会继承上一位演员的弹窗状态。
                        vm.closeActor()
                        vm.openDetail(series)
                        route = Route.Detail(series.id, series)
                    },
                    onActorLoadMore = vm::loadMoreActor,
                    onActorRetry = { state.actor.actor?.let(vm::openActor) },
                    actor = state.actor,
                    onExpandSynopsis = vm::toggleSynopsis,
                    showBack = snapshot?.showScreenBack == true,
                    creator = state.creator,
                    reviews = state.reviews,
                    onCreatorFollow = vm::toggleCreatorFollow,
                    onCreatorLoadMoreWorks = vm::loadMoreCreatorWorks,
                    onReviewLoadMore = vm::loadMoreReviews,
                )

                is Route.Player -> PlayerRoute(
                    route = target,
                    vm = vm,
                    clock = clock,
                    // 启动选剧模式下返回直接回首页；普通播放返回详情。
                    onBack = {
                        if (target.startupCandidates.isNotEmpty()) {
                            // 启动选剧层返回首页：用掉保护，下次在首页按返回才退出。
                            startupBackGuard = false
                            route = Route.Main
                        } else route = Route.Detail(target.series.id, target.series)
                    },
                    onSwitchSeries = { index ->
                        pendingStartupSwitch = index
                    },
                )

                is Route.Collection -> CollectionScreen(
                    title = target.kind.title,
                    entries = vm.collectionItems(target.kind),
                    onDetail = { series -> vm.openDetail(series); route = Route.Detail(series.id, series) },
                    onBack = { route = Route.Main },
                )

                is Route.ActorRank -> ActorRankScreen(
                    state = state.actorRank,
                    actorState = state.actor,
                    onBoard = { board -> vm.loadActorRank(board) },
                    onActor = vm::openActor,
                    onActorClose = vm::closeActor,
                    onActorDetail = { series ->
                        // 先关弹窗再切路由：否则详情页一进来就带着上一位演员的档案。
                        vm.closeActor()
                        vm.openDetail(series)
                        route = Route.Detail(series.id, series, from = Route.ActorRank)
                    },
                    onActorLoadMore = vm::loadMoreActor,
                    onActorRetry = { state.actor.actor?.let(vm::openActor) },
                    onLoadMore = vm::loadMoreActorRank,
                    onRetry = { vm.loadActorRank(state.actorRank.board) },
                )
            }
        }

        ToastHost(
            message = state.toast,
            modifier = Modifier.align(Alignment.BottomCenter).background(androidx.compose.ui.graphics.Color.Transparent),
        )
    }

    if (showApiStatus) {
        ApiStatusDialog(
            state = apiStatus,
            onRefresh = { key -> vm.refreshApiStatus(key) },
            onDismiss = { showApiStatus = false },
        )
    }
    UpdateDialog(
        state = update,
        onDownload = vm::downloadUpdate,
        onCancelDownload = vm::cancelUpdateDownload,
        onInstall = {
            val info = update.update
            val path = update.apkPath
            val activity = context as? Activity
            if (info != null && path != null && activity != null) {
                runCatching { AppUpdateInstaller.install(activity, File(path), info) }
                    .onSuccess { launched ->
                        if (!launched) vm.notifyUpdate("已在系统中打开安装权限页，允许后返回再点「立即安装」")
                    }
                    .onFailure { vm.notifyUpdate("安装器无法启动：${it.message ?: "未知错误"}") }
            }
        },
        onRetry = {
            if (update.update != null && update.phase == com.hongguotv.nativeapp.ui.data.UpdatePhase.ERROR) vm.downloadUpdate()
            else vm.checkUpdates()
        },
        onDismiss = vm::dismissUpdateDialog,
        onPickMirror = vm::setUpdateMirror,
        onOpenWeb = { url ->
            val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            val opened = runCatching { context.startActivity(intent) }.isSuccess
            if (!opened) {
                val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("下载地址", url))
                vm.toast("无法打开浏览器，下载地址已复制")
            }
        },
    )
}

@Composable
private fun PlayerRoute(
    route: Route.Player,
    vm: AppViewModel,
    clock: String,
    onBack: () -> Unit,
    onSwitchSeries: (Int) -> Unit,
) {
    val sleepState by vm.sleepState.collectAsStateWithLifecycle()
    // 启动选剧池：首屏是第 1 页快照（已够起播），后续页在 VM 后台补齐后这里会跟着变长。
    // 这样冷启动不必等 5 页 feed 拉齐才放行，切剧列表稍后自动丰富。
    val filledCandidates by vm.startupCandidates.collectAsStateWithLifecycle()
    val effectiveCandidates = if (route.startupCandidates.isNotEmpty()) {
        filledCandidates.ifEmpty { route.startupCandidates }
    } else route.startupCandidates
    val session = remember(route.series.id) {
        PlayerSession(
            context = vm.getApplication(),
            repository = vm.repository,
            library = vm.library,
            extras = vm.extras,
            // 退出播放节点上报进度到云端（心跳不触发），换设备续播更及时。
            onProgressReport = vm::reportPlaybackProgress,
            initialSeries = route.series,
            initialEpisodes = route.episodes,
            initialIndex = route.episodeIndex,
            initialPositionMs = route.positionMs,
        )
    }
    androidx.compose.runtime.DisposableEffect(session) {
        onDispose {
            // 先落盘再刷新首页：否则「接着看」要等下次启动才出现。
            session.release()
            // 首页栏目重排延后一帧：别和「详情页重新上屏」抢同一帧的主线程。
            vm.syncWatchHistoryDeferred()
        }
    }
    // 切后台暂停、回前台恢复：Activity 不随 Compose 页面 dispose，切后台时播放器会继续播。
    // 只在切后台前正在播时才恢复，不覆盖用户此前的手动暂停。
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { session.onAppBackground() }
    LifecycleEventEffect(Lifecycle.Event.ON_START) { session.onAppForeground() }
    // 定时关闭·暂停播放：到点落到当前播放器会话（切剧/跨季后这里会指向新 session）。
    LaunchedEffect(Unit) {
        vm.sleepFire.collect { action ->
            if (action == com.hongguotv.nativeapp.ui.data.SleepAction.PAUSE) {
                session.pause()
                vm.toast("定时到点，已暂停播放")
            }
        }
    }
    PlayerScreen(
        session = session,
        settings = remember { vm.settingsSnapshot() },
        onBack = onBack,
        clock = clock,
        startupCandidates = effectiveCandidates,
        startupIndex = route.startupIndex,
        onSwitchSeries = onSwitchSeries,
        sleepState = sleepState,
        onSetSleep = { mode, value, action -> vm.setSleep(mode, value, action) },
        onSleepAction = { action -> vm.setSleepAction(action) },
        onCancelSleep = { vm.cancelSleep() },
        onEpisodeAdvanced = { vm.onEpisodeEnded() },
    )
}

@Composable
private fun MainTabContent(
    tab: Tab,
    vm: AppViewModel,
    state: com.hongguotv.nativeapp.ui.data.AppState,
    snapshot: com.hongguotv.nativeapp.ui.data.SettingsSnapshot?,
    onTab: (Tab) -> Unit,
    onDetail: (Series) -> Unit,
    onPlay: (Series) -> Unit,
    onResume: (Series) -> Unit,
    onSearch: () -> Unit,
    onCollection: (CollectionKind) -> Unit,
    /** 排行榜页的「演员榜」入口：换的是对象（人）而不是榜单口径，所以走独立路由。 */
    onActorRank: () -> Unit,
    onApiStatus: () -> Unit = {},
    homeEntry: FocusRequester? = null,
    theaterEntry: FocusRequester? = null,
    rankEntry: FocusRequester? = null,
    libraryEntry: FocusRequester? = null,
    settingsEntry: FocusRequester? = null,
    accountEntry: FocusRequester? = null,
    upFocus: FocusRequester? = null,
) {
    val favoriteIds = remember(state.library.version) { state.library.favorites.map { it.id }.toSet() }
    val progressById = remember(state.library.version) { state.library.history.associateBy { it.series.id } }
    // 账号中心点「我的收藏 / 观看历史」时的一次性分区请求：追剧页消费后立刻清空，
    // 否则下次从顶栏进追剧会被旧值反复劫持。
    var libraryTarget by remember { mutableStateOf<LibraryTab?>(null) }
    // 进入页面即按需加载：不依赖顶栏点击路径，冷启动或从其它页返回都能自愈。
    LaunchedEffect(tab, state.booted, state.account.signedIn) {
        if (!state.booted) return@LaunchedEffect
        when (tab) {
            Tab.THEATER -> if (state.theater.items.isEmpty() && !state.theater.loading) vm.loadTheater(state.theater.type)
            Tab.RANK -> if (state.ranking.items.isEmpty() && !state.ranking.loading)
                vm.loadRanking(state.ranking.board, state.ranking.kind)
            Tab.LIBRARY -> {
                vm.refreshLibraryState()
                // 预约纳入数据隔离：进入追剧页按需拉取（未登录 / 云同步关闭时内部自动跳过）。
                vm.loadCloudReservations()
            }
            // 已登录进账号中心要看到真实的收藏/历史数量，先把本地库映射进页面状态；
            // 未登录则维持原来的「进页即出扫码」行为。
            Tab.ACCOUNT -> if (state.account.signedIn) {
                vm.refreshLibraryState()
                // 同步关闭（隔离模式）才刷新云端缓存：账号页读缓存，手机端新增内容回电视即可见。
                // 同步开启时账号页读本机库（runSync 结果），绝不能再刷缓存——否则会把开同步时
                // 清空的缓存重新填回并落盘，违背"开同步清缓存、等下次登录再填充"。
                if (!state.account.syncEnabled) vm.refreshCloudCache()
                // 预约无条件刷新：函数内部按开关决定写缓存（关）还是本机库（开），保持预约最新。
                vm.loadCloudReservations(force = true)
            } else if (state.account.mode == LoginMode.QR && state.account.qrBitmap == null) {
                vm.startQrLogin()
            }
            else -> Unit
        }
    }
    when (tab) {
        Tab.HOME -> HomeScreen(
            state = state.home,
            posterColumns = snapshot?.posterColumns ?: 0,
            favoriteIds = favoriteIds,
            progressById = progressById,
            onPlay = onPlay,
            onDetail = onDetail,
            onResume = onResume,
            onFavorite = { vm.toggleFavorite(it) },
            onCollection = onCollection,
            onRefresh = { vm.loadHome(refresh = true) },
            onHeroIndex = vm::setHeroIndex,
            entryFocus = homeEntry,
            upFocus = upFocus,
        )

        Tab.THEATER -> TheaterScreen(
            state = state.theater,
            posterColumns = snapshot?.posterColumns ?: 0,
            onType = { type -> vm.loadTheater(type) },
            onFilter = { group, option -> vm.selectTheaterFilter(group, option) },
            onResetFilters = vm::clearTheaterFilters,
            onLoadMore = vm::loadMoreTheater,
            onDetail = onDetail,
            onRetry = { vm.loadTheater(state.theater.type) },
            entryFocus = theaterEntry,
            upFocus = upFocus,
        )

        Tab.RANK -> RankingScreen(
            state = state.ranking,
            onKind = { kind -> vm.loadRanking(kind = kind) },
            onBoard = { board -> vm.loadRanking(board = board) },
            onActorRank = onActorRank,
            onDetail = onDetail,
            onLoadMore = vm::loadMoreRanking,
            onRetry = { vm.loadRanking(board = state.ranking.board, kind = state.ranking.kind) },
            entryFocus = rankEntry,
            upFocus = upFocus,
        )

        Tab.LIBRARY -> LibraryScreen(
            state = state.library,
            onDetail = onDetail,
            // 片单页的「继续观看」与首页「接着看」同一行为：直接续播，不进详情页。
            onResume = { progress -> onResume(progress.series) },
            onRemoveHistory = vm::removeHistory,
            onToggleFavorite = { vm.toggleFavorite(it) },
            onRemoveReservation = vm::removeReservation,
            onGoTheater = { onTab(Tab.THEATER) },
            version = state.library.version,
            initialTab = libraryTarget,
            onInitialTabConsumed = { libraryTarget = null },
            entryFocus = libraryEntry,
            upFocus = upFocus,
        )

        Tab.SETTINGS -> if (snapshot != null) {
            SettingsScreen(
                vm = vm,
                snapshot = snapshot,
                versionName = BuildConfig.VERSION_NAME,
                onApiStatus = onApiStatus,
                entryFocus = settingsEntry,
                upFocus = upFocus,
            )
        }

        Tab.ACCOUNT -> AccountScreen(
            state = state.account,
            library = state.library,
            onLogin = vm::startQrLogin,
            onSignOut = vm::signOut,
            onSwitchMode = vm::switchLoginMode,
            onPhone = vm::setLoginPhone,
            onCode = vm::setLoginCode,
            onSendCode = vm::sendLoginCode,
            onVerify = vm::verifyLoginCode,
            onResetPhone = vm::resetLoginPhone,
            onCountryCode = vm::setCountryCode,
            onOpenLibrary = { target ->
                libraryTarget = target
                onTab(Tab.LIBRARY)
            },
            onDetail = onDetail,
            onResume = { series -> onResume(series) },
            onToggleSync = { enabled, mode -> vm.setSyncEnabled(enabled, mode) },
            onSyncNow = vm::runSync,
            entryFocus = accountEntry,
            upFocus = upFocus,
        )
    }
}
