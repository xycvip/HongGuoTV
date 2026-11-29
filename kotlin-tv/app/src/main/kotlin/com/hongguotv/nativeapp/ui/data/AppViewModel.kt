// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui.data

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.hongguotv.core.Actor
import com.hongguotv.core.ActorRankBoard
import com.hongguotv.core.BackupProgress
import com.hongguotv.core.CloudFavorite
import com.hongguotv.core.CloudProfile
import com.hongguotv.core.CloudProgress
import com.hongguotv.core.Creator
import com.hongguotv.core.ContentRepository
import com.hongguotv.core.ContentType
import com.hongguotv.core.Detail
import com.hongguotv.core.JsAccount
import com.hongguotv.core.JsContent
import com.hongguotv.core.PhoneField
import com.hongguotv.core.PhoneForm
import com.hongguotv.core.PhoneInputServer
import com.hongguotv.core.PlaybackQuality
import com.hongguotv.core.PlaybackSpeed
import com.hongguotv.core.RankBoard
import com.hongguotv.core.RankKind
import com.hongguotv.core.RequestScope
import com.hongguotv.core.RecentSearch
import com.hongguotv.core.Series
import com.hongguotv.core.SyncEngine
import com.hongguotv.core.SleepTimer
import com.hongguotv.core.SyncMode
import com.hongguotv.core.SyncTombstone
import com.hongguotv.core.TheaterFilterGroup
import com.hongguotv.nativeapp.SyncStore
import com.hongguotv.core.VideoFrameMode
import com.hongguotv.core.AppUpdate
import com.hongguotv.core.AppUpdateRepository
import com.hongguotv.core.DanmakuPrefs
import com.hongguotv.core.DnsProvider
import com.hongguotv.core.DnsSettings
import com.hongguotv.core.NetworkTuning
import com.hongguotv.js.HongguoJs
import com.hongguotv.js.HongguoJsAccount
import com.hongguotv.js.HongguoJsContent
import com.hongguotv.js.HongguoJsStore
import com.hongguotv.js.HongguoJsStreamSource
import com.hongguotv.js.JsScriptUpdater
import com.hongguotv.js.ScriptUpdateOutcome
import com.hongguotv.nativeapp.ui.components.qrPngBytes
import com.hongguotv.nativeapp.AppUpdateInstaller
import com.hongguotv.nativeapp.BuildConfig
import com.hongguotv.nativeapp.HeroSource
import com.hongguotv.nativeapp.Library
import com.hongguotv.nativeapp.PlaybackExtras
import com.hongguotv.nativeapp.playbackStreamSource
import com.hongguotv.nativeapp.ui.ComposeActivity
import com.hongguotv.nativeapp.ui.player.PlaybackDiagnostics
import com.hongguotv.js.JsRuntimeDiagnostics
import com.hongguotv.nativeapp.ui.nav.CollectionKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.Inet4Address
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * 全应用唯一的数据入口。网络与解析在 IO 线程完成，本地片单在主线程读写，
 * 页面只订阅不可变状态，避免旧实现里到处手动刷新 View 的碎片化逻辑。
 */
class AppViewModel(app: Application) : AndroidViewModel(app) {

    val repository = ContentRepository()
    val library = Library(app)
    val extras = PlaybackExtras(app)
    private val prefs = app.getSharedPreferences("native-library-v1", Context.MODE_PRIVATE)
    private val accountPrefs = app.getSharedPreferences("compose-account-v1", Context.MODE_PRIVATE)
    /** 云同步状态仓库：按账号隔离开关、墓碑与同步游标。 */
    private val syncStore = SyncStore(app)

    /** 脚本热更新器：走共享连接池与统一 DNS，检查结果持久化在独立 prefs。 */
    private val scriptUpdater = JsScriptUpdater(app, repository.http)

    // Gateways are process-global registries; keep our exact instances so this ViewModel
    // can unregister them on clear without erasing a newer ViewModel's registrations.
    private var installedJs: HongguoJs? = null
    private var installedContentGateway: HongguoJsContent? = null
    private var installedAccountGateway: HongguoJsAccount? = null

    private val _state = MutableStateFlow(AppState())
    val state: StateFlow<AppState> = _state.asStateFlow()

    /** 接口指示器状态：顶栏品牌灯与「设置 · 网络」共用。 */
    private val _apiStatus = MutableStateFlow(ApiStatusState())
    val apiStatus: StateFlow<ApiStatusState> = _apiStatus.asStateFlow()

    /** 更新弹窗状态：检查、下载、校验、安装全流程共用。 */
    private val _update = MutableStateFlow(UpdateUiState())
    val update: StateFlow<UpdateUiState> = _update.asStateFlow()
    private var updateJob: Job? = null
    @Volatile private var activeUpdateRepository: AppUpdateRepository? = null
    @Volatile private var updateGeneration = 0L

    /** 数据脚本热更新状态：设置页只读展示，更新过程完全自动。 */
    private val _scriptUpdate = MutableStateFlow(ScriptUpdateState())
    val scriptUpdate: StateFlow<ScriptUpdateState> = _scriptUpdate.asStateFlow()

    // ---------------------------------------------------------------- 定时关闭
    // 应用级持有，切剧/跨季连播都不重置；播放页只读状态并订阅到点动作。
    private val sleepTimer = SleepTimer { SystemClock.elapsedRealtime() }
    private val _sleepState = MutableStateFlow(SleepTimerUiState())
    val sleepState: StateFlow<SleepTimerUiState> = _sleepState.asStateFlow()
    /** 到点动作：暂停播放 / 退出应用，由播放页与顶层分别收集执行。 */
    private val _sleepFire = MutableSharedFlow<SleepAction>(extraBufferCapacity = 1)
    val sleepFire: SharedFlow<SleepAction> = _sleepFire.asSharedFlow()
    private var sleepJob: Job? = null

    /**
     * 启动自动播放的切剧池。冷启动只等第 1 页（1 次运行时 + 网络）即起播，
     * 剩余页在后台静默拉齐后追加进来，切剧列表随之变长。
     * 首屏用 Route 里的快照立即起播，这个 flow 只负责「上下键切剧」的可选范围。
     */
    private val _startupCandidates = MutableStateFlow<List<Series>>(emptyList())
    val startupCandidates: StateFlow<List<Series>> = _startupCandidates.asStateFlow()
    private var startupFillJob: Job? = null

    /**
     * 播放页是否可见。热更新在播放中不切换脚本：
     * 换集会重新取流，切换后可能拿到另一条线路或另一套 ID。
     */
    @Volatile
    private var playerVisible = false

    /** 新脚本已落盘但当时正在播放，等退出播放页再换。 */
    private var scriptSwitchPending = false

    /** 切换正在进行：巡检与「退出播放」可能同时触发，只让第一个进。 */
    private var scriptSwitching = false

    private var homeShort: List<Series> = emptyList()
    private var homeComic: List<Series> = emptyList()
    private var homeAi: List<Series> = emptyList()

    /**
     * 首页大海报的候选池：固定取第 2 页，按设置决定取哪几类、每类取几部。
     * 与 [homeShort]/[homeComic]/[homeAi]（第 1 页、供货架消费）分开存，
     * 保证「大图与货架零重叠」，切换设置时也能独立刷新。
     */
    private var homeHeroSeed: List<Series> = emptyList()

    /** [homeHeroSeed] 对应的来源；设置切走后旧种子立即失效，不再拿错分类的图充数。 */
    private var homeHeroSeedSource: HeroSource = HeroSource.MIXED
    private var homeJob: Job? = null
    /** 只刷新大海报候选的任务；切换「首页大海报」设置时用它，避免连货架一起重拉。 */
    private var heroJob: Job? = null
    /** 冷启动用缓存顶首屏后，网络刷新被推迟到「切走首页」或兜底计时器。 */
    private var homeRefreshPending = false
    private var homeDeferJob: Job? = null
    /** 上次首页网络拉取成功的时间，用于回首页时判断是否已经过期。 */
    private var homeFetchedAt = 0L
    @Volatile
    private var homeVisible = true
    private var theaterJob: Job? = null
    private var rankingJob: Job? = null
    private var theaterMoreJob: Job? = null
    private var rankingMoreJob: Job? = null
    private var theaterGeneration = 0L
    private var rankingGeneration = 0L
    /** 加载更多连续失败次数：单次失败不再判到底，连续失败够了才收手。 */
    private var theaterMoreFailures = 0
    private var rankingMoreFailures = 0
    /** 连续空页计数：服务端返回空页但 has_more=true 时用来跳过并最终收尾。 */
    private var theaterEmptyPages = 0
    private var rankingEmptyPages = 0
    private var searchJob: Job? = null
    private var suggestJob: Job? = null
    /** 演员作品的请求；切演员或关闭弹窗时取消，避免旧结果覆盖新演员。 */
    private var actorJob: Job? = null
    private var actorGeneration = 0
    /** 详情页发布作者 / 剧评的请求；切剧时取消，避免旧剧结果盖住新剧。 */
    private var socialJob: Job? = null
    private var socialGeneration = 0
    /** 当前详情请求及其补充任务共用一个生命周期；播放同一部剧时继续保留。 */
    private var detailJob: Job? = null
    private var detailGeneration = 0L
    private var activeDetailId: String? = null
    /** 分模块记录补充任务，某一模块失败不影响其他模块，也不会被误记为全部完成。 */
    private var detailSeasonsReadyId: String? = null
    private var detailRelatedReadyId: String? = null
    private var detailPrefetchAttemptedId: String? = null
    /** 演员榜的请求；切榜或离开页面时取消，避免旧榜结果盖住新榜。 */
    private var actorRankJob: Job? = null
    private var actorRankGeneration = 0L
    private var accountPoll: Job? = null
    private var scriptBootstrapJob: Job? = null
    /** 云端预约片单缓存：TV 端只读展示，写入/取消在手机端完成。 */
    private var cloudReservations: List<com.hongguotv.core.CloudReservation> = emptyList()
    private var cloudReservationsJob: Job? = null
    /** 云端缓存刷新请求；进账号页时重新拉取，避免旧结果盖住新结果。 */
    private var cloudCacheJob: Job? = null
    private val jsAccount get() = JsAccount.required()

    val isTelevision: Boolean
        get() = getApplication<Application>().packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)

    init {
        JsRuntimeDiagnostics.install { name, fields ->
            PlaybackDiagnostics.event(name, "QuickJS runtime", fields)
        }
        applyDnsSettings()
        scriptUpdater.clearPending()
        // APK 不再内置 main.js：本地有脚本才装门面进主界面，否则先走引导下载。
        val ready = HongguoJsStore.getOrNull(app, repository.http)
        if (ready != null) {
            installScriptGateways(ready)
            startBoot()
        } else {
            _state.update { it.copy(scriptSetup = ScriptSetupState(preparing = true)) }
            launchBootstrap()
        }
    }

    /** 把脚本实例接到内容与账号两个门面上；切换脚本时也走这里。 */
    private fun installScriptGateways(js: HongguoJs) {
        val contentGateway = HongguoJsContent(js)
        val accountGateway = HongguoJsAccount(js)
        installedJs = js
        installedContentGateway = contentGateway
        installedAccountGateway = accountGateway
        JsContent.gateway = contentGateway
        JsAccount.gateway = accountGateway
        // 界面第一段显示清单版本号（CI 写入，如 v1.0.0-20261128）。
        // 版本号从脚本同目录的 version sidecar 读取，和摘要走同一条回退路径：
        // 当前版损坏退到 prev 时，显示的版本号也是 prev 那一版的，绝不会与摘要错位。
        // 早期落盘的脚本没有该 sidecar，回退到头部构建时间避免空白。
        _scriptUpdate.value = ScriptUpdateState(
            version = js.version.ifBlank { js.builtAt },
            digest = js.contentDigest.take(8),
            fromUpdate = js.fromUpdate,
            // 能走到这里说明落盘的脚本已经加载生效，不存在「待生效」。
            pendingVersion = "",
            checkedAt = scriptUpdater.lastCheckedAt(),
            installedAt = scriptUpdater.installedAt(),
            lastError = scriptUpdater.lastError().ifBlank { null },
        )
    }

    private var bootStarted = false

    private fun startBoot() {
        if (bootStarted) return
        bootStarted = true
        library.loadAsync(
            onFailure = { failure ->
                _state.update {
                    it.copy(bootError = failure.message ?: "本地数据读取失败", scriptSetup = ScriptSetupState())
                }
            },
            onReady = {
                _state.update { it.copy(booted = true, bootError = null, scriptSetup = ScriptSetupState()) }
                refreshLibraryState()
                // 首屏只上缓存，网络请求推迟到切走首页（或 45 秒兜底）。
                loadHome(deferNetwork = true)
                restoreAccount()
                bootstrapPreferences()
                // 接口探针会并发发起多次脚本调用；延后到首屏渲染完成后再跑，首屏阶段只留首页那一个 runtime。
                viewModelScope.launch {
                    delay(5_000)
                    refreshApiStatus()
                }
                // 只做 DNS 预解析：搜索/联想/详情首次解析不再等系统 getaddrinfo。
                viewModelScope.launch {
                    delay(1_200)
                    withContext(Dispatchers.IO) { NetworkTuning.warmDns() }
                }
                startScriptAutoUpdate()
            },
        )
    }

    /**
     * 首次安装的脚本下载。APK 不带 main.js，这条路走不通就进不了主界面。
     *
     * 自动重试两次（间隔 4s / 8s）：刚开机 Wi-Fi 往往还没就绪，
     * 比让用户立刻看到「下载失败」更有用。仍失败才把重试交给用户。
     */
    private fun launchBootstrap() {
        if (scriptBootstrapJob?.isActive == true) return
        scriptBootstrapJob = viewModelScope.launch { bootstrapScript() }
    }

    private suspend fun bootstrapScript() {
        var attempt = 0
        while (true) {
            val outcome = scriptUpdater.check(force = true)
            if (outcome is ScriptUpdateOutcome.Installed || outcome is ScriptUpdateOutcome.UpToDate) {
                HongguoJsStore.reload()
                val js = HongguoJsStore.getOrNull(getApplication(), repository.http)
                if (js != null) {
                    installScriptGateways(js)
                    // 引导页保留到本地库加载完成（onReady 里收起），中间不会闪一帧空主界面。
                    startBoot()
                    return
                }
            }
            attempt++
            if (attempt > SCRIPT_BOOTSTRAP_RETRIES) {
                val message = bootstrapErrorText(
                    (outcome as? ScriptUpdateOutcome.Failed)?.message ?: "数据脚本下载失败",
                )
                _state.update { it.copy(scriptSetup = ScriptSetupState(preparing = false, error = message)) }
                return
            }
            _state.update { it.copy(scriptSetup = ScriptSetupState(preparing = true)) }
            delay(SCRIPT_BOOTSTRAP_RETRY_MS * attempt)
        }
    }

    /** 把更新器里的技术性错误翻成能照着做的一句话。 */
    private fun bootstrapErrorText(raw: String): String = when {
        raw.contains("HTTP 4") || raw.contains("HTTP 5") -> "发布服务器暂时不可用（$raw），请稍后重试"
        raw.contains("超时") || raw.contains("timeout", ignoreCase = true) -> "连接发布通道超时，请检查电视网络"
        raw.contains("长度") || raw.contains("摘要") || raw.contains("编译") || raw.contains("有效脚本") ->
            "下载内容校验未通过，已自动重试"
        else -> raw
    }

    /** 引导页「重试」。 */
    fun retryScriptBootstrap() {
        if (_state.value.scriptSetup.preparing) return
        _state.update { it.copy(scriptSetup = ScriptSetupState(preparing = true)) }
        launchBootstrap()
    }

    // ---------------------------------------------------------------- 网络

    private fun applyDnsSettings() {
        val provider = prefs.getString("dnsProvider", DnsProvider.TENCENT.key)
        val custom = prefs.getString("dnsCustom", "")
        DnsSettings.update(provider, custom)
    }

    fun setDnsProvider(key: String) {
        val provider = DnsProvider.of(key)
        prefs.edit().putString("dnsProvider", provider.key).apply()
        DnsSettings.update(provider.key, prefs.getString("dnsCustom", ""))
        touchSettings()
        toast(
            if (provider == DnsProvider.CUSTOM && DnsSettings.parseServers(prefs.getString("dnsCustom", "")).isEmpty()) {
                "DNS · 自定义（未填写服务器，暂用系统）"
            } else {
                "DNS · ${DnsSettings.activeLabel()}"
            },
        )
    }

    fun setDnsCustom(text: String) {
        val servers = DnsSettings.parseServers(text)
        prefs.edit().putString("dnsCustom", servers.joinToString(", ")).apply()
        DnsSettings.update(prefs.getString("dnsProvider", DnsProvider.TENCENT.key), servers.joinToString(", "))
        touchSettings()
        toast(if (servers.isEmpty()) "自定义 DNS 已清空" else "DNS · ${servers.joinToString(", ")}")
    }

    private fun bootstrapPreferences() {
        // 首次启动时写入一份默认海报列数与主题偏好，旧版本升级也无需迁移。
        if (!prefs.getBoolean("composeUIInitialized", false)) {
            prefs.edit().putBoolean("composeUIInitialized", true).apply()
        }
    }

    /**
     * 启动时恢复本地登录态。凭据损坏直接清掉；云端资料拉取失败只保留本地登录态，
     * 不清凭据——断网不该让用户掉登录。
     */
    private fun restoreAccount() {
        val saved = accountPrefs.getString("credentials", null) ?: return
        val credentials = runCatching { com.hongguotv.core.AccountCredentials.fromJson(saved) }.getOrNull()
        if (credentials == null) {
            accountPrefs.edit().clear().apply()
            return
        }
        // 先用上次成功拉到的昵称/头像占位，避免冷启动或断网时账号页先闪成"红果用户+首字"。
        // profile 回来后会用最新值覆盖；失败则保留缓存，头像不因一次网络抖动消失。
        val cachedNickname = accountPrefs.getString("nickname", "").orEmpty()
        val cachedAvatar = accountPrefs.getString("avatar", "").orEmpty()
        // 冷启动先读落盘缓存上屏：账号页数字/三排海报秒显，不等网络。
        // 网络拉取回来后会正常覆盖刷新；无缓存或换了账号则退回"等网络"。
        val diskCache = restoreCloudCacheFromDisk(credentials)
        _state.update {
            it.copy(
                account = it.account.copy(
                    signedIn = true,
                    busy = true,
                    nickname = cachedNickname.ifBlank { it.account.nickname },
                    avatar = cachedAvatar.ifBlank { it.account.avatar },
                    cloudCacheFavorites = diskCache?.favorites ?: it.account.cloudCacheFavorites,
                    cloudCacheHistory = diskCache?.history ?: it.account.cloudCacheHistory,
                    cloudCacheReservations = diskCache?.reservations ?: it.account.cloudCacheReservations,
                    cloudFavorites = diskCache?.cloudFavorites ?: it.account.cloudFavorites,
                    cloudHistory = diskCache?.cloudHistory ?: it.account.cloudHistory,
                    cloudReservationCount = diskCache?.cloudReservationCount ?: it.account.cloudReservationCount,
                ),
            )
        }
        viewModelScope.launch {
            // 三项云端数据互不依赖（各自带 credentials 独立建 runtime 请求），
            // 并发拉取把三次串行 runtime+网络压缩成一批，冷启动恢复账号不再等三轮。
            val (profile, favorites, history) = coroutineScope {
                val profileDeferred = async(Dispatchers.IO) { runCatching { jsAccount.profile(credentials) }.getOrNull() }
                val favoritesDeferred = async(Dispatchers.IO) { runCatching { jsAccount.favorites(credentials) }.getOrNull() }
                val historyDeferred = async(Dispatchers.IO) { runCatching { jsAccount.history(credentials) }.getOrNull() }
                Triple(profileDeferred.await(), favoritesDeferred.await(), historyDeferred.await())
            }
            if (profile != null) {
                accountPrefs.edit()
                    .putString("nickname", profile.nickname)
                    .putString("avatar", profile.avatarUrl)
                    .apply()
            }
            // 绑定同步命名空间（用稳定的云端用户 id；失败时退回 cookie 片段），并读出开关。
            bindSyncAccount(profile?.id?.takeIf { it.isNotBlank() }
                ?: credentials.deviceId.ifBlank { credentials.cookie.take(32) })
            _state.update {
                it.copy(
                    account = it.account.copy(
                        signedIn = true,
                        busy = false,
                        nickname = profile?.nickname ?: it.account.nickname.ifBlank { "红果用户" },
                        // 接口偶尔返回空头像；此时保留缓存头像，不要因为一次空字段就退回首字。
                        avatar = profile?.avatarUrl?.takeIf { url -> url.isNotBlank() } ?: it.account.avatar,
                        cloudFavorites = favorites?.size ?: it.account.cloudFavorites,
                        cloudHistory = history?.size ?: it.account.cloudHistory,
                        // 云端缓存：登录即把云端收藏/历史完整列表加载到本地，
                        // 仅供账号页数字与海报展示，与本机追剧库、云同步开关无关。
                        cloudCacheFavorites = favorites?.map { fav -> fav.series } ?: it.account.cloudCacheFavorites,
                        cloudCacheHistory = history?.map { it.toMirrorProgress() } ?: it.account.cloudCacheHistory,
                    ),
                )
            }
            // 拉取到最新收藏/历史即落盘；随后预约拉取成功会带着这三者一起再写一次。
            persistCloudCache()
            // 预约按开关决定去向：登录一律强制归关，此刻写云端缓存供账号页展示；
            // 不做"自动续同步"。用户手动开启同步时由 setSyncEnabled 触发 runSync。
            loadCloudReservations(force = true)
        }
    }

    // ---------------------------------------------------------------- 首页

    /** 本地片单变化（收藏、历史）后只需要重排书架，不必再拉一次网络。 */
    private fun refreshHomeShelves() {
        if (homeShort.isEmpty() && homeComic.isEmpty() && homeAi.isEmpty()) {
            loadHome()
        } else {
            publishHome(loading = false)
        }
    }

    /**
     * 首页加载。
     *
     * [refresh] 下拉刷新：强制走网络，并显示刷新指示。
     * [deferNetwork] 冷启动专用：只要有缓存就只把缓存上屏，网络请求推迟到
     * 用户离开首页（或 45 秒兜底）再静默补——首屏不占网络、不占 JS 运行时，秒开。
     */
    fun loadHome(refresh: Boolean = false, deferNetwork: Boolean = false) {
        if (!library.isLoaded) return
        val cachedShort = library.cachedHome(ContentType.SHORT)?.items.orEmpty()
        val cachedComic = library.cachedHome(ContentType.COMIC)?.items.orEmpty()
        val cachedAi = library.cachedHome(ContentType.AI)?.items.orEmpty()
        if (homeShort.isEmpty()) homeShort = cachedShort
        if (homeComic.isEmpty()) homeComic = cachedComic
        if (homeAi.isEmpty()) homeAi = cachedAi
        val hasCache = homeShort.isNotEmpty() || homeComic.isNotEmpty() || homeAi.isNotEmpty()
        if (!refresh && hasCache) {
            publishHome(loading = false)
        } else {
            _state.update { it.copy(home = it.home.copy(loading = !hasCache, refreshing = refresh, error = null)) }
        }
        homeJob?.cancel()
        homeDeferJob?.cancel()
        // 冷启动命中缓存：不发请求。用户切到别的页面时由 setHomeVisible(false) 触发，
        // 一直停在首页则由兜底计时器补一次，避免内容永远停在缓存版本。
        if (deferNetwork && !refresh && hasCache) {
            homeRefreshPending = true
            homeDeferJob = viewModelScope.launch {
                delay(HOME_DEFER_FALLBACK_MS)
                if (homeRefreshPending) {
                    homeRefreshPending = false
                    loadHome()
                }
            }
            return
        }
        homeRefreshPending = false
        homeJob = viewModelScope.launch {
            // 大图候选独立并发、不参与首屏等待：货架先出，候选到了再刷新主视觉。
            // 把它塞进下面的 await 里会让首屏多等一整批请求（每类一次脚本运行时 + 网络）。
            val source = HeroSource.fromStored(extras.heroSource)
            heroJob?.cancel()
            heroJob = launch {
                val seed = withContext(Dispatchers.IO) {
                    runCatching { fetchHeroSeed(source) }.getOrDefault(emptyList())
                }
                if (seed.isEmpty()) return@launch
                homeHeroSeed = seed
                homeHeroSeedSource = source
                // 保持当前 loading 状态：货架还没回来时不能因为大图先到就提前收起骨架。
                publishHome(loading = _state.value.home.loading)
            }
            // 三类内容并发拉取：每次脚本调用都是一次独立的运行时 + 网络请求，
            // 串行等于把三个 RTT 相加，首屏要等三倍。
            val (short, comic, ai) = withContext(Dispatchers.IO) {
                coroutineScope {
                    val shortJob = async { runCatching { repository.home(1, ContentType.SHORT) }.getOrNull() }
                    val comicJob = async { runCatching { repository.home(1, ContentType.COMIC) }.getOrNull() }
                    // AI 与短剧/漫剧走同一条发现流（ai_series -> app:discover:ai_playlet），
                    // 不再借用榜单接口：榜单是「按名次排的计划流」，和首页「推荐位」语义不同，
                    // 榜单分组为空时 AI 货架/hero 候选会一起消失。
                    val aiJob = async { runCatching { repository.home(1, ContentType.AI) }.getOrNull() }
                    Triple(shortJob.await(), comicJob.await(), aiJob.await())
                }
            }
            if (short != null) {
                homeShort = short.items
                library.cacheHome(ContentType.SHORT, short.items, short.hasMore)
            }
            if (comic != null) {
                homeComic = comic.items
                library.cacheHome(ContentType.COMIC, comic.items, comic.hasMore)
            }
            if (ai != null) {
                homeAi = ai.items
                library.cacheHome(ContentType.AI, ai.items, ai.hasMore)
            }
            val failed = short == null && comic == null && ai == null
            if (!failed) homeFetchedAt = System.currentTimeMillis()
            publishHome(
                loading = false,
                error = if (failed) "内容加载失败，请检查网络后重试" else null,
            )
        }
    }

    // ---------------------------------------------------------------- 首页大海报

    /**
     * 拉取首页大海报候选，固定取第 2 页。
     *
     * 首页货架固定消费第 1 页（每页 6 部），大图从第 2 页取可以与货架做到零重叠：
     * 首屏既不会出现「大图 + 正下方就是同一部」的重复，也不占用货架的推荐位。
     * 综合模式三类各取 2 部共 6 部；单选模式只取该类 6 部。
     */
    private suspend fun fetchHeroSeed(source: HeroSource): List<Series> = coroutineScope {
        val types = when (source) {
            HeroSource.MIXED -> listOf(ContentType.SHORT, ContentType.COMIC, ContentType.AI)
            HeroSource.SHORT -> listOf(ContentType.SHORT)
            HeroSource.COMIC -> listOf(ContentType.COMIC)
            HeroSource.AI -> listOf(ContentType.AI)
        }
        val perType = if (source == HeroSource.MIXED) HERO_MIXED_PER_TYPE else HERO_TAKE
        val groups = types.map { type ->
            async {
                runCatching { repository.home(HERO_PAGE, type) }.getOrNull()
                    ?.items
                    ?.filter { it.cover.isNotBlank() }
                    ?.take(perType)
                    .orEmpty()
            }
        }.awaitAll()
        if (source != HeroSource.MIXED) {
            groups.flatten()
        } else {
            // 综合模式按「真人、漫剧、AI、真人、漫剧、AI」轮转交错，而不是同类排在一起，
            // 横滑时类型分布均匀，不会前半屏全是真人剧、后半屏全是 AI 剧。
            buildList {
                var round = 0
                while (size < HERO_TAKE) {
                    val before = size
                    groups.forEach { group ->
                        if (round < group.size && size < HERO_TAKE) add(group[round])
                    }
                    if (size == before) break
                    round++
                }
            }
        }
    }

    /** 切换首页大海报来源：只重拉大图候选，货架保持不动。 */
    fun setHeroSource(source: HeroSource) {
        if (HeroSource.fromStored(extras.heroSource) == source) return
        extras.heroSource = source.storedValue
        homeHeroSeed = emptyList()
        // 候选未到之前先按货架数据兜底重排一次，画面不会空窗。
        publishHome(loading = _state.value.home.loading)
        toast("首页大海报 · ${source.label}")
        heroJob?.cancel()
        heroJob = viewModelScope.launch {
            val seed = withContext(Dispatchers.IO) {
                runCatching { fetchHeroSeed(source) }.getOrDefault(emptyList())
            }
            if (seed.isEmpty()) return@launch
            homeHeroSeed = seed
            homeHeroSeedSource = source
            publishHome(loading = _state.value.home.loading)
        }
    }

    /**
     * 首页可见性由路由与 tab 共同决定。
     *
     * 启动用缓存顶首屏时，这里负责两件事：
     *  - 切走：稍后静默补一次网络（用户看不到骨架，回来已是新内容）；
     *  - 回来：距上次成功拉取超过 5 分钟才再拉，避免来回切页反复请求。
     */
    fun setHomeVisible(visible: Boolean) {
        homeVisible = visible
        if (visible) {
            if (homeRefreshPending) return
            val stale = homeFetchedAt == 0L || System.currentTimeMillis() - homeFetchedAt > HOME_STALE_MS
            if (stale) loadHome()
            return
        }
        if (!homeRefreshPending) return
        homeRefreshPending = false
        viewModelScope.launch {
            // 起播详情页会并发发出详情、系列剧、相关推荐、预取取流四个请求，
            // 让它们先落地再补首页，避免新页面首屏被首页刷新拖慢。
            delay(HOME_BACKGROUND_REFRESH_DELAY_MS)
            if (!homeVisible) loadHome()
        }
    }

    private fun publishHome(loading: Boolean, error: String? = null) {
        val hidden = library.hidden()
        val short = homeShort.filterNot { it.id in hidden }
        val comic = homeComic.filterNot { it.id in hidden }
        val ai = homeAi.filterNot { it.id in hidden }

        // 首页大海报优先用第 2 页候选：首页货架消费第 1 页的 6 部，第 2 页正好与它零重叠，
        // 首屏不会出现「大图 + 正下方就是同一部」的重复，也不占用货架的推荐位。
        // 候选未就绪（冷启动命中缓存）或该分类内容不足时，退回货架第 4 部之后兜底，
        // 保证主视觉永不空窗。
        val heroSeed = homeHeroSeed
            .takeIf { homeHeroSeedSource == HeroSource.fromStored(extras.heroSource) }
            .orEmpty()
            .filterNot { it.id in hidden }
        val hero = buildList {
            addAll(heroSeed)
            if (size < HERO_TAKE) {
                addAll(short.drop(3))
                addAll(comic.drop(3))
                addAll(ai.drop(3))
            }
        }.filter { it.cover.isNotBlank() }.distinctBy { it.id }.take(HERO_TAKE)
        // 第 2 页候选未到时，优先沿用上一帧的大图，避免先闪一版货架兜底图、再被候选替换。
        val displayedHero = if (heroSeed.isNotEmpty()) {
            hero.ifEmpty { _state.value.home.hero }
        } else {
            _state.value.home.hero.ifEmpty { hero }
        }
        val shelfShort = short.take(12)
        val shelfComic = comic.take(12)
        val shelfAi = ai.take(12)

        val history = library.history().filterNot { library.watched(it.series.id) }
        val updates = library.favorites().filter { library.favoriteUpdate(it.id)?.hasUpdate == true }
        val later = library.later()
        val shelves = buildList {
            if (history.isNotEmpty()) {
                add(
                    Shelf(
                        key = "resume",
                        title = "接着看",
                        subtitle = "上次停在的地方",
                        style = ShelfStyle.RESUME,
                        collection = CollectionKind.RESUME,
                        entries = history.take(10).map {
                            ShelfEntry(
                                series = it.series,
                                label = "第 ${it.episodeIndex + 1} 集 · " + if (it.completed) "看下一集" else formatPosition(it.position),
                                progress = progressOf(it),
                            )
                        },
                    ),
                )
            }
            if (updates.isNotEmpty()) {
                add(
                    Shelf(
                        key = "updates",
                        title = "收藏更新",
                        subtitle = "你收藏的剧有新内容",
                        collection = CollectionKind.UPDATES,
                        entries = updates.take(10).map { ShelfEntry(it, library.favoriteLabel(it.id)) },
                    ),
                )
            }
            if (later.isNotEmpty()) {
                add(
                    Shelf(
                        key = "later",
                        title = "稍后看",
                        subtitle = null,
                        collection = CollectionKind.LATER,
                        entries = later.take(10).map { ShelfEntry(it, it.badge.ifBlank { "待看" }) },
                    ),
                )
            }
            if (shelfShort.isNotEmpty()) {
                add(
                    Shelf(
                        key = "hot-short",
                        title = "热门短剧",
                        subtitle = "今天大家都在追",
                        collection = CollectionKind.HOT_SHORT,
                        entries = shelfShort.take(12).map { ShelfEntry(it, it.badge.ifBlank { it.tags.take(12) }) },
                    ),
                )
            }
            if (shelfComic.isNotEmpty()) {
                add(
                    Shelf(
                        key = "hot-comic",
                        title = "热门漫剧",
                        collection = CollectionKind.HOT_COMIC,
                        entries = shelfComic.take(12).map { ShelfEntry(it, it.badge.ifBlank { it.tags.take(12) }) },
                    ),
                )
            }
            if (shelfAi.isNotEmpty()) {
                add(
                    Shelf(
                        key = "hot-ai",
                        title = "AI 剧场",
                        subtitle = "新形态的短剧体验",
                        collection = CollectionKind.HOT_AI,
                        entries = shelfAi.take(12).map { ShelfEntry(it, it.badge.ifBlank { it.tags.take(12) }) },
                    ),
                )
            }
        }
        _state.update {
            it.copy(
                home = it.home.copy(
                    loading = loading,
                    refreshing = false,
                    error = error,
                    hero = displayedHero,
                    // 切换大海报来源后条数会变（6 部 → 不足 6 部），把游标收进新范围，避免停在不存在的页。
                    heroIndex = it.home.heroIndex.coerceIn(0, maxOf(0, displayedHero.size - 1)),
                    shelves = shelves,
                    updatedAt = System.currentTimeMillis(),
                ),
            )
        }
    }

    fun setHeroIndex(index: Int) {
        _state.update { it.copy(home = it.home.copy(heroIndex = index)) }
    }

    private fun progressOf(progress: BackupProgress): Float =
        if (progress.duration > 0) (progress.position.toFloat() / progress.duration).coerceIn(0f, 1f) else 0f

    fun formatPosition(ms: Long): String {
        val total = (ms / 1000).coerceAtLeast(0)
        val minutes = total / 60
        val seconds = total % 60
        return String.format(Locale.CHINA, "%02d:%02d", minutes, seconds)
    }

    // ---------------------------------------------------------------- 收藏 / 进度

    fun toggleFavorite(series: Series): Boolean {
        if (!library.isLoaded) return false
        val added = library.toggle(series)
        refreshLibraryState()
        _state.update { s ->
            if (s.detail.series?.id == series.id) s.copy(detail = s.detail.copy(favorite = added)) else s
        }
        refreshHomeShelves()
        toast(if (added) "已加入收藏" else "已取消收藏")
        onSyncFavoriteChanged(series, added)
        return added
    }

    fun toggleLater(series: Series) {
        if (!library.isLoaded) return
        val added = library.toggleLater(series)
        refreshLibraryState()
        refreshHomeShelves()
        toast(if (added) "已加入稍后看" else "已从稍后看移除")
    }

    // 云端进度转为账号页缓存所需的本机进度类型；completed 口径与同步引擎一致。
    private fun com.hongguotv.core.CloudProgress.toMirrorProgress() = com.hongguotv.core.BackupProgress(
        series = series,
        episodeId = episodeId,
        episodeIndex = episodeIndex,
        position = position,
        duration = duration,
        completed = duration > 0 && position >= duration * 0.95,
        updatedAt = updatedAt,
    )

    // ---- 云端缓存落盘 ----
    // 与图片缓存同理：登录期间拉到的云端数据写进本地磁盘，冷启动先读盘上屏（账号页秒显），
    // 网络拉取回来后正常覆盖刷新。仅按 cookie 派生 key 做隔离——cookie 变了就读不到旧缓存，
    // 最多退回"等网络"，绝不串账号数据。

    private fun cacheKeyOf(credentials: com.hongguotv.core.AccountCredentials) =
        "c" + credentials.cookie.hashCode().toString()

    /** 把当前账号缓存（收藏/历史/预约 + 计数）落盘；由各拉取成功的调用点触发。 */
    private fun persistCloudCache() {
        val credentials = currentCredentials() ?: return
        val a = _state.value.account
        runCatching {
            val favs = JSONArray(a.cloudCacheFavorites.map { it.toJson() })
            val hist = JSONArray(a.cloudCacheHistory.map { p ->
                JSONObject()
                    .put("series", p.series.toJson())
                    .put("episodeId", p.episodeId)
                    .put("episodeIndex", p.episodeIndex)
                    .put("position", p.position)
                    .put("duration", p.duration)
                    .put("completed", p.completed)
                    .put("updatedAt", p.updatedAt)
            })
            val res = JSONArray(a.cloudCacheReservations.map { r ->
                JSONObject()
                    .put("series", r.series.toJson())
                    .put("online", r.online)
                    .put("publishAt", r.publishAt)
                    .put("publishText", r.publishText)
                    .put("reservationId", r.reservationId)
            })
            val root = JSONObject()
                .put("accountKey", cacheKeyOf(credentials))
                .put("favorites", favs)
                .put("history", hist)
                .put("reservations", res)
                .put("cloudFavorites", a.cloudFavorites)
                .put("cloudHistory", a.cloudHistory)
                .put("cloudReservationCount", a.cloudReservationCount)
            accountPrefs.edit().putString("cloudCacheV1", root.toString()).apply()
        }
    }

    /**
     * 从磁盘恢复账号缓存：仅当缓存归属当前账号时才上屏。返回 null 表示无可用缓存。
     * 计数与列表一起存，避免重启瞬间出现"有海报却显示 0"。
     */
    private fun restoreCloudCacheFromDisk(credentials: com.hongguotv.core.AccountCredentials): com.hongguotv.core.CloudCacheSnapshot? {
        val raw = accountPrefs.getString("cloudCacheV1", null) ?: return null
        return runCatching {
            val root = JSONObject(raw)
            if (root.optString("accountKey") != cacheKeyOf(credentials)) return null
            fun seriesArray(key: String) = runCatching { JSONArray(root.getString(key)) }
                .getOrDefault(JSONArray())
            val favorites = seriesArray("favorites").let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    runCatching { com.hongguotv.core.Series.fromJson(arr.getJSONObject(i)) }.getOrNull()
                }
            }
            val history = seriesArray("history").let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    runCatching {
                        val o = arr.getJSONObject(i)
                        com.hongguotv.core.BackupProgress(
                            com.hongguotv.core.Series.fromJson(o.getJSONObject("series")),
                            o.optString("episodeId"),
                            o.optInt("episodeIndex"),
                            o.optLong("position"),
                            o.optLong("duration"),
                            o.optBoolean("completed"),
                            o.optLong("updatedAt"),
                        )
                    }.getOrNull()
                }
            }
            val reservations = seriesArray("reservations").let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    runCatching {
                        val o = arr.getJSONObject(i)
                        com.hongguotv.core.CloudReservation(
                            com.hongguotv.core.Series.fromJson(o.getJSONObject("series")),
                            o.optBoolean("online"),
                            o.optLong("publishAt"),
                            o.optString("publishText"),
                            o.optString("reservationId"),
                        )
                    }.getOrNull()
                }
            }
            com.hongguotv.core.CloudCacheSnapshot(
                favorites = favorites,
                history = history,
                reservations = reservations,
                cloudFavorites = root.optInt("cloudFavorites", favorites.size),
                cloudHistory = root.optInt("cloudHistory", history.size),
                cloudReservationCount = root.optInt("cloudReservationCount", reservations.size),
            )
        }.getOrNull()
    }

    /** 清空落盘缓存：退出登录、开同步、切账号时调用。 */
    private fun clearCloudCacheDisk() {
        accountPrefs.edit().remove("cloudCacheV1").apply()
    }

    /**
     * 刷新云端缓存：拉取账号云端收藏/历史的完整列表，写入 AccountState 仅供账号页展示。
     * 与本机追剧库、云同步开关完全无关——缓存素描"账号里有什么"，不参与合并、不改写 library。
     * 进入账号页时调用，这样手机上新增的收藏/进度，回到电视账号页即可看到。
     * 预约缓存由 [loadCloudReservations] 在同步关闭时一并写入，两者互补。
     * 任一态拉取失败就保留上次缓存，不用空列表覆盖（避免网络抖动时海报全空）。
     */
    fun refreshCloudCache() {
        val credentials = currentCredentials() ?: return
        if (cloudCacheJob?.isActive == true) return
        cloudCacheJob = viewModelScope.launch {
            val (favResult, histResult) = coroutineScope {
                val fav = async(Dispatchers.IO) { runCatching { jsAccount.favorites(credentials) } }
                val hist = async(Dispatchers.IO) { runCatching { jsAccount.history(credentials) } }
                fav.await() to hist.await()
            }
            val favList = favResult.getOrNull()
            val histList = histResult.getOrNull()
            if (favList == null && histList == null) return@launch
            _state.update { s ->
                s.copy(
                    account = s.account.copy(
                        cloudFavorites = favList?.size ?: s.account.cloudFavorites,
                        cloudHistory = histList?.size ?: s.account.cloudHistory,
                        cloudCacheFavorites = favList?.map { it.series } ?: s.account.cloudCacheFavorites,
                        cloudCacheHistory = histList?.map { it.toMirrorProgress() } ?: s.account.cloudCacheHistory,
                    ),
                )
            }
            // 拉取成功即落盘，冷启动/断网时这份数据就是账号页的秒显来源。
            persistCloudCache()
        }
    }

    /**
     * 拉取云端预约片单：分「已上线 / 未上线」两态并发请求，合并后写入缓存并刷新追剧页。
     * 取消预约走 [removeReservation]（含云端校验与墓碑防复活），不再只读。
     * 未登录时清空缓存，避免切账号后串数据。
     */
    fun loadCloudReservations(force: Boolean = false) {
        val credentials = currentCredentials()
        if (credentials == null) {
            if (cloudReservations.isNotEmpty()) {
                cloudReservations = emptyList()
                refreshLibraryState()
            }
            _state.update { it.copy(account = it.account.copy(cloudReservationCount = 0)) }
            return
        }
        if (!force && cloudReservationsJob?.isActive == true) return
        cloudReservationsJob?.cancel()
        cloudReservationsJob = viewModelScope.launch {
            // 对齐权威：任一态拉取失败就保留上次成功的预约缓存，绝不用空列表覆盖
            // （旧代码 getOrDefault(emptyList) 会把「网络失败」误判成「没有预约」）。
            val (online, upcoming) = coroutineScope {
                val onlineDeferred = async(Dispatchers.IO) { runCatching { jsAccount.reservations(credentials, true) } }
                val upcomingDeferred = async(Dispatchers.IO) { runCatching { jsAccount.reservations(credentials, false) } }
                onlineDeferred.await() to upcomingDeferred.await()
            }
            if (online.isFailure || upcoming.isFailure) return@launch
            // 预约与收藏/历史同构：拉取后按 RESERVATION 墓碑过滤掉本机已删的项，
            // 避免「删了又回来」。墓碑在取消预约推云端成功后才清除，此处过滤只是防复活兜底。
            val tombstones = syncStore.record().tombstones
                .filter { it.kind == com.hongguotv.core.SyncTombstone.Kind.RESERVATION }
                .mapTo(HashSet()) { it.seriesId }
            val all = (online.getOrThrow() + upcoming.getOrThrow())
                .distinctBy { it.series.id }
                .filterNot { it.series.id in tombstones }
            // 云端缓存只在同步关闭（隔离模式）时维护：账号页读缓存的预约计数与海报列表，
            // 避免用户误以为没登录成功。同步开启后账号页改读本机库，缓存已清空，不能再回写。
            if (!_state.value.account.syncEnabled) {
                _state.update {
                    it.copy(account = it.account.copy(
                        cloudReservationCount = all.size,
                        cloudCacheReservations = all,
                    ))
                }
                // 预约拉取成功即落盘（连同当前收藏/历史缓存一起写），冷启动可秒显。
                persistCloudCache()
            }
            // 与收藏/历史同构：仅云同步开启时把云端预约写入本机追剧库；
            // 关闭同步后保留已拉回的预约（不清空），和收藏/历史关闭后仍留在追剧页一致。
            // 只有退出登录/未登录才会清空（见 signOut 与开头的 credentials 判空）。
            if (_state.value.account.syncEnabled) {
                cloudReservations = all
            }
            refreshLibraryState()
        }
    }

    /**
     * 取消云端预约：走官方 reserveUpdate 的 op_type=2（[jsAccount.reserve] 传 upcoming=false）。
     * 与收藏/历史删除完全同构：先记 RESERVATION 墓碑，再本地移除（乐观更新），后台提交；
     * 推云端真删成功才清墓碑，失败则保留墓碑——这样下次拉取仍按墓碑过滤，绝不会"删了又回来"。
     */
    fun removeReservation(series: com.hongguotv.core.Series) {
        val credentials = currentCredentials()
        if (credentials == null) {
            toast("请先登录账号")
            return
        }
        val before = cloudReservations
        val target = before.firstOrNull { it.series.id == series.id } ?: return
        // 先记墓碑：即使云端提交失败或延迟，后续拉取也会按墓碑过滤，不会再复活。
        syncStore.addTombstone(series.id, com.hongguotv.core.SyncTombstone.Kind.RESERVATION)
        // 乐观移除：立即从缓存与页面状态删掉。
        cloudReservations = before.filterNot { it.series.id == series.id }
        refreshLibraryState()
        viewModelScope.launch {
            // 不能只凭 reserveUpdate 返回 code=0 就认成功：官方该接口存在「返回 0 却没真删」
            // 的情况，此前墓碑被提前清掉，重拉预约就「又出现了」。
            // 这里改为删除后重新拉云端校验是否真删；并用「预约记录 id / 剧集 id」两种口径兜底，
            // 覆盖不同版本接口对 item_id 的要求。只有确认云端没了才清墓碑。
            val idCandidates = listOfNotNull(
                target.reservationId.takeIf { it.isNotBlank() },
                series.id.takeIf { it.isNotBlank() },
            ).distinct()
            var removed = false
            for (id in idCandidates) {
                val submitted = runCatching {
                    withContext(Dispatchers.IO) {
                        jsAccount.reserve(
                            credentials,
                            com.hongguotv.core.RelatedWork(
                                series = target.series,
                                season = "",
                                upcoming = false,
                                reservationId = id,
                            ),
                        )
                    }
                }.isSuccess
                if (!submitted) continue
                // 重新拉两态云端预约，确认这条确实不在了才算真正同步删除。
                removed = withContext(Dispatchers.IO) {
                    val online = runCatching { jsAccount.reservations(credentials, true) }.getOrNull()
                    val upcoming = runCatching { jsAccount.reservations(credentials, false) }.getOrNull()
                    online != null && upcoming != null &&
                        (online + upcoming).none { it.series.id == series.id }
                }
                if (removed) break
            }
            if (removed) {
                // 云端确认删除：墓碑使命完成，清掉后不影响日后重新预约。
                syncStore.clearTombstone(series.id, com.hongguotv.core.SyncTombstone.Kind.RESERVATION)
                toast("已取消预约")
            } else {
                // 云端未能确认删除：保留墓碑，下次拉取仍按墓碑过滤，本机绝不复活。
                toast("已在本机取消预约，云端同步稍后重试")
            }
        }
    }

    // ---------------------------------------------------------------- 云账号同步

    /**
     * 绑定当前账号的同步命名空间。用 profile.id（云端用户 id）而非 cookie——
     * 同一账号换设备登录 cookie 变化，但 id 稳定，开关与墓碑应跟着账号走。
     */
    private fun bindSyncAccount(profileId: String) {
        // 同步命名空间 key 必须跨登录/换设备稳定：优先云端用户 id 并固化到本地；
        // profile 偶发失败时复用上次固化的值，避免退回随设备变化的 cookie 片段
        // 导致开关与墓碑丢失（表现为同步莫名关闭、删除又被复活）。
        val cachedKey = accountPrefs.getString("syncAccountKey", "").orEmpty()
        val key = profileId.ifBlank { cachedKey }.ifBlank {
            currentCredentials()?.let { c -> c.deviceId.ifBlank { c.cookie.take(32) } }.orEmpty()
        }
        if (key.isBlank()) return
        if (profileId.isNotBlank() && profileId != cachedKey) {
            accountPrefs.edit().putString("syncAccountKey", profileId).apply()
        }
        syncStore.bindAccount(key)
        // 缓存 ⟺ 同步开关：每次登录（含冷启动恢复、扫码登录）开关都强制归关。
        // 账号数据以云端缓存形式展示；只有用户主动打开同步，才清空缓存并改读本机库。
        // 注意只改 mode，不动墓碑——同步期间未推成功的删除意图仍需保留，下次开同步再推。
        syncStore.setMode(SyncMode.OFF)
        _state.update {
            it.copy(account = it.account.copy(syncEnabled = false))
        }
    }

    /**
     * 切换同步开关。开启时由 UI 三选一确认后传入 [mode]；关闭时传 OFF。
     * 这里只落模式，真正的合并/覆盖由 [runSync] 按模式完成。
     */
    fun setSyncEnabled(enabled: Boolean, mode: SyncMode = SyncMode.MERGE) {
        val resolved = if (enabled) mode else SyncMode.OFF
        syncStore.setMode(resolved)
        _state.update {
            it.copy(account = it.account.copy(
                syncEnabled = enabled,
                syncStatus = when {
                    !enabled -> "已关闭，本机与账号数据恢复隔离"
                    resolved == SyncMode.CLOUD_WINS -> "首次同步：正在用云端数据覆盖本机…"
                    resolved == SyncMode.LOCAL_WINS -> "首次同步：正在用本机数据覆盖云端…"
                    else -> "正在合并云端数据…"
                },
            ))
        }
        if (enabled) {
            // 打开同步 = 缓存使命结束：清空云端缓存与计数，账号页此后改读本机库
            // （runSync 合并后的真实数据）。缓存要等下次登录才重新拉取填充。
            _state.update {
                it.copy(account = it.account.copy(
                    cloudFavorites = 0,
                    cloudHistory = 0,
                    cloudReservationCount = 0,
                    cloudCacheFavorites = emptyList(),
                    cloudCacheHistory = emptyList(),
                    cloudCacheReservations = emptyList(),
                ))
            }
            clearCloudCacheDisk()
            // 打通两端：预约片单先拉回本机，再做收藏/历史的双向同步。
            loadCloudReservations(force = true)
            runSync()
        } else {
            // 关闭同步 = 数据隔离，但预约与收藏/历史同构：同步开时拉回本机的预约继续留在追剧页，
            // 不清空 cloudReservations。只有退出登录/未登录才清空。
            // 切回隔离模式：立刻重拉云端缓存，账号页恢复展示账号真实数据，无需等下次登录。
            // loadCloudReservations 在同步关分支只维护账号页缓存、不再动本机预约列表。
            refreshCloudCache()
            loadCloudReservations(force = true)
        }
    }

    /**
     * 执行一次完整的双向同步：并发拉云端收藏/历史 → 合并引擎计算 → 写回本机 →
     * 上传待上传项 → 推送收藏删除墓碑 → 更新状态。
     *
     * 任何一步失败都不清空本机数据：合并基于并集，最坏情况是没同步成功，不会丢记录。
     */
    fun runSync() {
        if (syncStore.accountKey.isBlank() || !_state.value.account.signedIn) return
        if (_state.value.account.syncBusy) return
        val credentials = runCatching {
            com.hongguotv.core.AccountCredentials.fromJson(
                accountPrefs.getString("credentials", null) ?: return
            )
        }.getOrNull() ?: return

        _state.update { it.copy(account = it.account.copy(syncBusy = true, syncStatus = "正在同步云端数据…")) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    // 云端两项互不依赖，并发拉取。
                    // 关键：必须区分「拉取失败」与「云端确实为空」。旧代码用 getOrDefault(emptyList())
                    // 把两者混为一谈——一旦网络/风控/解析抖动导致拉取抛异常，就会得到空列表；
                    // 在 CLOUD_WINS 模式下 cloudWins() 会用这个空列表替换本机，把收藏/历史清空
                    // （表现为「登录/启动一次，收藏和历史就全没了」，而预约走独立路径不受影响）。
                    // 任何一项拉取失败都放弃本次同步，绝不写回本机数据。
                    val cloudFavDeferred = async { runCatching { jsAccount.favorites(credentials) } }
                    val cloudHistDeferred = async { runCatching { jsAccount.history(credentials) } }
                    val favResult = cloudFavDeferred.await()
                    val histResult = cloudHistDeferred.await()
                    if (favResult.isFailure || histResult.isFailure) {
                        val why = favResult.exceptionOrNull()?.message ?: histResult.exceptionOrNull()?.message ?: "未知错误"
                        throw IllegalStateException("云端收藏/历史读取失败，已保留本机数据（$why）")
                    }
                    val cloudFav = favResult.getOrNull().orEmpty()
                    val cloudHist = histResult.getOrNull().orEmpty()

                    val activeMode = syncStore.record().mode
                    val merged = SyncEngine.merge(
                        SyncEngine.Input(
                            mode = activeMode,
                            cloudFavorites = cloudFav,
                            cloudHistory = cloudHist,
                            localFavorites = library.favorites(),
                            localHistory = library.history(),
                            record = syncStore.record(),
                        )
                    )

                    // 先写回本机（并集，绝不丢数据）。
                    library.replaceFavoritesMerged(merged.mergedFavorites)
                    library.replaceHistoryMerged(merged.mergedHistory)

                    // 上传本机独有的收藏。
                    merged.favoritesToUpload.forEach { series ->
                        runCatching { jsAccount.setFavorite(credentials, series.id, true) }
                    }
                    // 推送收藏删除墓碑到云端，成功后清墓碑。
                    merged.favoriteIdsToRemove.forEach { id ->
                        if (runCatching { jsAccount.setFavorite(credentials, id, false) }.isSuccess) {
                            syncStore.clearTombstone(id, SyncTombstone.Kind.FAVORITE)
                        }
                    }
                    // 上传进度（云端缺失或本机更新）。
                    merged.progressToUpload.forEach { cp ->
                        val episodeCount = library.progress(cp.series.id)?.let { p ->
                            // episodeCount 云端无法反查，用本机历史条数无法得到集数；
                            // 这里用当前进度索引 + 1 作为保守值，避免 0 被接口判为无效。
                            (cp.episodeIndex + 1).coerceAtLeast(1)
                        } ?: (cp.episodeIndex + 1).coerceAtLeast(1)
                        runCatching { jsAccount.uploadProgress(credentials, cp, episodeCount) }
                    }
                    // LOCAL_WINS 覆盖：云端有、本机没有的历史 → 软删除，保证账号端与本机一致。
                    merged.historyToRemove.forEach { cp ->
                        runCatching {
                            jsAccount.deleteHistory(credentials, cp.series.id, cp.episodeId, cp.updatedAt)
                        }
                    }
                    // CLOUD_WINS：以账号为准，本机此前的删除墓碑失效，清空避免下次合并误伤。
                    if (activeMode == SyncMode.CLOUD_WINS) syncStore.clearAllTombstones()
                    // 单向覆盖是一次性动作：成功后降级为 MERGE，之后进入正常双向同步。
                    // 避免每次冷启动重复覆盖（尤其会抹掉隔离期本机新产生的数据）。
                    if (activeMode == SyncMode.CLOUD_WINS || activeMode == SyncMode.LOCAL_WINS) {
                        syncStore.setMode(SyncMode.MERGE)
                    }

                    syncStore.setLastSyncAt(System.currentTimeMillis())
                    merged
                }
            }
            refreshLibraryState()
            refreshHomeShelves()
            result.fold(
                onSuccess = { m ->
                    val text = if (m.totalChanges == 0) {
                        "已是最新，无需同步"
                    } else {
                        "已同步 · 下载 ${m.downloadedFavorites + m.downloadedHistory} 条 · 上传 ${m.uploadedFavorites + m.uploadedHistory} 条"
                    }
                    _state.update {
                        it.copy(account = it.account.copy(syncBusy = false, syncStatus = text,
                            cloudFavorites = it.account.cloudFavorites, cloudHistory = it.account.cloudHistory))
                    }
                    toast(text)
                },
                onFailure = { error ->
                    _state.update {
                        it.copy(account = it.account.copy(syncBusy = false,
                            syncStatus = "同步失败：${error.message ?: "请稍后重试"}"))
                    }
                },
            )
        }
    }

    /** 同步开启时，收藏变化增量上行；取消收藏时记墓碑并推云端。关闭态完全不动作。 */
    private fun onSyncFavoriteChanged(series: Series, added: Boolean) {
        if (!_state.value.account.syncEnabled) return
        val credentials = currentCredentials() ?: return
        viewModelScope.launch(Dispatchers.IO) {
            if (added) {
                runCatching { jsAccount.setFavorite(credentials, series.id, true) }
            } else {
                syncStore.addTombstone(series.id, SyncTombstone.Kind.FAVORITE)
                if (runCatching { jsAccount.setFavorite(credentials, series.id, false) }.isSuccess) {
                    syncStore.clearTombstone(series.id, SyncTombstone.Kind.FAVORITE)
                }
            }
        }
    }

    /**
     * 播放器退出节点（暂停/切后台/播完/切集/离开）的进度上报入口。
     * 由 PlayerSession 通过回调触发；心跳不调这里，避免每 5 秒起一个 JS Runtime。
     */
    fun reportPlaybackProgress(progress: BackupProgress) = onSyncProgress(progress)

    /** 同步开启时，播放进度增量上行。 */
    private fun onSyncProgress(progress: BackupProgress) {
        if (!_state.value.account.syncEnabled) return
        val credentials = currentCredentials() ?: return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                jsAccount.uploadProgress(
                    credentials,
                    CloudProgress(progress.series, progress.episodeId, progress.episodeIndex,
                        progress.position, progress.duration, progress.updatedAt),
                    (progress.episodeIndex + 1).coerceAtLeast(1),
                )
            }
        }
    }

    /** 同步开启时，移除历史先记本机墓碑，再把软删除推送到云端（避免并集合并时复活）。 */
    private fun onSyncHistoryRemoved(seriesId: String, videoId: String, updatedAt: Long) {
        if (!_state.value.account.syncEnabled) return
        syncStore.addTombstone(seriesId, SyncTombstone.Kind.HISTORY)
        val credentials = currentCredentials() ?: return
        viewModelScope.launch(Dispatchers.IO) {
            if (runCatching { jsAccount.deleteHistory(credentials, seriesId, videoId, updatedAt) }.isSuccess) {
                // 云端已确认软删除，墓碑使命完成；本机墓碑可清，后续并集不会复活。
                syncStore.clearTombstone(seriesId, SyncTombstone.Kind.HISTORY)
            }
        }
    }

    private fun currentCredentials(): com.hongguotv.core.AccountCredentials? {
        val saved = accountPrefs.getString("credentials", null) ?: return null
        return runCatching { com.hongguotv.core.AccountCredentials.fromJson(saved) }.getOrNull()
    }

    fun saveProgress(series: Series, episodeId: String, episodeIndex: Int, position: Long, duration: Long, completed: Boolean = false) {
        if (!library.isLoaded) return
        val progress = BackupProgress(
            series = series,
            episodeId = episodeId,
            episodeIndex = episodeIndex,
            position = position,
            duration = duration,
            completed = completed,
            updatedAt = System.currentTimeMillis(),
        )
        library.save(progress)
        refreshLibraryState()
        onSyncProgress(progress)
    }

    fun removeHistory(id: String) {
        val progress = library.progress(id)
        library.removeHistory(id)
        refreshLibraryState()
        refreshHomeShelves()
        if (progress != null) {
            onSyncHistoryRemoved(id, progress.episodeId, progress.updatedAt)
        }
        toast("已从观看记录移除")
    }

    fun clearHistory() {
        // 先快照进度，删除后 library.progress() 就取不到了。
        val snapshot = library.history().map { it.series.id to it }
        library.clearHistory()
        refreshLibraryState()
        refreshHomeShelves()
        snapshot.forEach { (id, p) -> onSyncHistoryRemoved(id, p.episodeId, p.updatedAt) }
        toast("观看记录已清空")
    }

    fun refreshLibraryState() {
        if (!library.isLoaded) return
        _state.update {
            // 「稍后看」在电视上和「收藏」是同一个动作，UI 只保留一个入口；
            // 旧的稍后看数据并到收藏列表尾部展示，不丢内容，也不用再让用户二选一。
            val favoriteRows = library.favorites()
            val seen = favoriteRows.mapTo(HashSet()) { row -> row.id }
            val favorites = favoriteRows + library.later().filter { seen.add(it.id) }
            val history = library.history()
            // 同一部剧可能有多条进度，取最新一条的 completed 作为整剧「已看完」状态。
            val completedIds = history
                .sortedByDescending { it.updatedAt }
                .distinctBy { it.series.id }
                .filter { it.completed }
                .mapTo(HashSet()) { it.series.id }
            it.copy(
                library = LibraryState(
                    favorites = favorites,
                    history = history,
                    later = emptyList(),
                    favoriteLabels = favorites.associate { series -> series.id to library.favoriteLabel(series.id) },
                    completedIds = completedIds,
                    reservations = cloudReservations,
                    version = it.library.version + 1,
                    groupFilter = it.library.groupFilter,
                ),
            )
        }
    }

    /**
     * 播放器退出/暂停后把观看记录同步到界面：本地库 → 页面状态 → 首页「接着看」。
     * 之前只在切页时才 refresh，用户回到首页要等下次启动才看得到刚看的剧。
     */
    fun syncWatchHistory() {
        if (!library.isLoaded) return
        refreshLibraryState()
        republishHome()
    }

    /**
     * 退出播放页时用：先让出一帧再重排首页。
     *
     * 退播放要和「详情页重新上屏」抢同一帧，而重排首页会把全部栏目（接着看、收藏、更新）
     * 连同图片引用一起重建一次。放在同一帧里，观感就是返回之后先顿一下。延后一帧再做，
     * 用户看到的是详情页立刻回来，首页栏目的刷新在下一帧静默完成。
     */
    fun syncWatchHistoryDeferred() {
        viewModelScope.launch {
            delay(32)
            syncWatchHistory()
        }
    }

    /** 只按当前本地数据重排首页栏目，不发起网络请求。 */
    private fun republishHome() {
        if (!library.isLoaded) return
        publishHome(loading = false)
    }

    /** 从播放器回到详情页时，同步最新进度与收藏状态。 */
    fun refreshDetailResume() {
        val id = _state.value.detail.series?.id ?: return
        val progress = library.progress(id) ?: return
        _state.update { s ->
            val episodes = s.detail.detail?.episodes?.size ?: 0
            s.copy(
                detail = s.detail.copy(
                    favorite = library.favorite(id),
                    resumeIndex = progress.episodeIndex.coerceIn(0, (episodes - 1).coerceAtLeast(0)),
                    resumePosition = progress.position,
                    resumeProgress = progressOf(progress),
                ),
            )
        }
    }

    fun collectionItems(kind: CollectionKind): List<ShelfEntry> = when (kind) {
        CollectionKind.RESUME -> library.history().filterNot { library.watched(it.series.id) }.map {
            ShelfEntry(
                it.series,
                "第 ${it.episodeIndex + 1} 集 · " + if (it.completed) "看下一集" else formatPosition(it.position),
                progressOf(it),
            )
        }
        CollectionKind.UPDATES -> library.favorites()
            .filter { library.favoriteUpdate(it.id)?.hasUpdate == true }
            .map { ShelfEntry(it, library.favoriteLabel(it.id)) }
        CollectionKind.LATER -> library.later().map { ShelfEntry(it, it.badge.ifBlank { "待看" }) }
        CollectionKind.FAVORITES -> library.favorites().map { ShelfEntry(it, library.favoriteLabel(it.id)) }
        CollectionKind.HISTORY -> library.history().map {
            ShelfEntry(it.series, "第 ${it.episodeIndex + 1} 集 · ${formatPosition(it.position)}", progressOf(it))
        }
        CollectionKind.HOT_SHORT -> homeShort.map { ShelfEntry(it, it.badge.ifBlank { it.tags.take(12) }) }
        CollectionKind.HOT_COMIC -> homeComic.map { ShelfEntry(it, it.badge.ifBlank { it.tags.take(12) }) }
        CollectionKind.HOT_AI -> homeAi.map { ShelfEntry(it, it.badge.ifBlank { it.tags.take(12) }) }
    }

    // ---------------------------------------------------------------- 详情

    /**
     * 「接着看」直连播放：只取剧集列表，不写 detail 状态。
     *
     * 走 openDetail 会在点击的瞬间把路由切到详情页、等数据回来再自动起播，
     * 用户看到的是「详情页闪一下」；这里刻意绕开它，拿到集号就直接进播放器。
     * 失败返回 null，由调用方退回详情页。
     */
    suspend fun playbackDetail(series: Series): Detail? =
        withContext(Dispatchers.IO) { runCatching { repository.detail(series.id) }.getOrNull() }

    /**
     * 首页「接着看」的起播位置：优先上次进度；该集已经看完则从下一集开头开始，
     * 避免从片尾进入、立刻触发一次「本集结束」。
     */
    fun resumePoint(seriesId: String, episodeCount: Int): Pair<Int, Long> {
        val progress = library.progress(seriesId) ?: return 0 to 0L
        val last = (episodeCount - 1).coerceAtLeast(0)
        if (progress.completed && progress.episodeIndex < last) return progress.episodeIndex + 1 to 0L
        return progress.episodeIndex.coerceIn(0, last) to progress.position
    }

    fun openDetail(series: Series) {
        val current = _state.value.detail
        if (current.series?.id == series.id && current.detail != null && !current.loading) {
            // 从其他页面重新进入同一部剧时，先恢复当前详情上下文，避免路由 effect
            // 把刚续跑的补充任务当成旧上下文再次取消。
            if (activeDetailId != series.id) {
                detailGeneration++
                detailJob?.cancel()
                activeDetailId = series.id
            }
            refreshDetailResume()
            if (socialJob?.isActive != true) loadDetailSocial(series.id)
            if ((detailSeasonsReadyId != series.id || detailRelatedReadyId != series.id || detailPrefetchAttemptedId != series.id) && detailJob?.isActive != true) {
                val generation = ++detailGeneration
                detailJob = viewModelScope.launch {
                    try {
                        enrichDetail(current.detail, current.resumeIndex, generation)
                    } catch (error: CancellationException) {
                        PlaybackDiagnostics.event("DETAIL_ENRICH_CANCEL", "详情补充任务取消", mapOf("seriesId" to series.id))
                        throw error
                    } catch (error: Throwable) {
                        PlaybackDiagnostics.event("DETAIL_ENRICH_FAIL", "详情补充任务失败", mapOf("seriesId" to series.id, "error" to (error.message ?: error.javaClass.simpleName)))
                    }
                }
            }
            return
        }
        detailJob?.cancel()
        val generation = ++detailGeneration
        activeDetailId = series.id
        detailSeasonsReadyId = null
        detailRelatedReadyId = null
        detailPrefetchAttemptedId = null
        clearDetailSocial()
        _state.update {
            it.copy(detail = DetailState(loading = true, series = series, favorite = library.favorite(series.id)))
        }
        PlaybackDiagnostics.event("DETAIL_OPEN", "开始打开详情", mapOf("seriesId" to series.id, "generation" to generation))
        detailJob = viewModelScope.launch {
            val startedAt = SystemClock.elapsedRealtime()
            try {
                PlaybackDiagnostics.event("DETAIL_REQUEST_START", "详情接口开始", mapOf("seriesId" to series.id))
                val data = RequestScope().runSuspending {
                    withContext(Dispatchers.IO) { repository.detail(series.id) }
                }
                if (generation != detailGeneration || _state.value.detail.series?.id != series.id) {
                    PlaybackDiagnostics.event("DETAIL_RESULT_STALE", "忽略过期详情结果", mapOf("seriesId" to series.id))
                    return@launch
                }
                val progress = library.progress(series.id)
                val resumeIndex = (progress?.episodeIndex ?: 0)
                    .coerceIn(0, (data.episodes.size - 1).coerceAtLeast(0))
                _state.update {
                    it.copy(
                        detail = DetailState(
                            loading = false,
                            series = data.series,
                            detail = data,
                            favorite = library.favorite(data.series.id),
                            resumeIndex = resumeIndex,
                            resumePosition = progress?.position ?: 0L,
                            resumeProgress = progress?.let { p -> progressOf(p) },
                        ),
                    )
                }
                PlaybackDiagnostics.event(
                    "DETAIL_REQUEST_READY", "详情首屏数据就绪",
                    mapOf("seriesId" to series.id, "elapsedMs" to (SystemClock.elapsedRealtime() - startedAt), "episodes" to data.episodes.size),
                )
                loadDetailSocial(data.series.id)

                enrichDetail(data, resumeIndex, generation)
            } catch (error: CancellationException) {
                PlaybackDiagnostics.event("DETAIL_CANCEL", "详情任务取消", mapOf("seriesId" to series.id, "generation" to generation))
                throw error
            } catch (error: Throwable) {
                PlaybackDiagnostics.event(
                    "DETAIL_FAIL", "详情请求失败",
                    mapOf("seriesId" to series.id, "elapsedMs" to (SystemClock.elapsedRealtime() - startedAt), "error" to (error.message ?: error.javaClass.simpleName)),
                )
                if (generation == detailGeneration && _state.value.detail.series?.id == series.id) {
                    _state.update { it.copy(detail = it.detail.copy(loading = false, error = error.message ?: "剧集详情加载失败")) }
                }
            } finally {
                if (generation == detailGeneration && _state.value.detail.series?.id == series.id && _state.value.detail.loading) {
                    _state.update { it.copy(detail = it.detail.copy(loading = false, error = "剧集详情加载未完成，请重试")) }
                }
            }
        }
    }

    /**
     * 由路由同步详情生命周期。Route.Player 与 Route.Detail 的同剧 ID 视为同一段生命周期，
     * 这样播放器返回详情不会取消正在补齐的详情数据，也不会清空已显示内容。
     */
    fun setDetailContext(seriesId: String?, fallbackSeries: Series? = null) {
        val detailSnapshot = _state.value.detail
        val stateSnapshot = _state.value
        val needsReload = detailSnapshot.series?.id != seriesId ||
            (detailSnapshot.detail == null && detailJob?.isActive != true) ||
            (activeDetailId != seriesId && (
                detailSeasonsReadyId != seriesId ||
                    detailRelatedReadyId != seriesId ||
                    detailPrefetchAttemptedId != seriesId ||
                    (
                        stateSnapshot.creator.loading ||
                            stateSnapshot.creator.loadingWorks ||
                            stateSnapshot.creator.loadingMore ||
                            stateSnapshot.reviews.loading ||
                            stateSnapshot.reviews.loadingMore
                        ) && socialJob?.isActive != true
                ))
        if (seriesId != null && needsReload && fallbackSeries != null) {
            if (activeDetailId != seriesId) {
                val previous = activeDetailId
                activeDetailId = seriesId
                detailGeneration++
                detailJob?.cancel()
                socialJob?.cancel()
                socialGeneration++
                if (previous != null) PlaybackDiagnostics.event("DETAIL_SCOPE_END", "切换详情生命周期", mapOf("seriesId" to previous))
            }
            openDetail(fallbackSeries)
            return
        }
        if (seriesId == activeDetailId) return
        val previous = activeDetailId
        activeDetailId = seriesId
        if (previous != null && previous != seriesId || seriesId == null) {
            detailGeneration++
            detailJob?.cancel()
            detailJob = null
            socialJob?.cancel()
            socialJob = null
            socialGeneration++
            PlaybackDiagnostics.event("DETAIL_SCOPE_END", "离开当前详情生命周期", mapOf("seriesId" to (previous ?: "")))
        }
    }

    /**
     * 详情补充模块并行、独立提交：分季、相关推荐、播放预取各自完成各自落状态。
     * 单个接口失败只记录自己的失败，不会被当成空数据成功，也不会阻止其他模块上屏。
     * 取消整个详情上下文时，子任务随父协程一起取消；重返详情时只重试未成功模块。
     */
    private suspend fun enrichDetail(data: Detail, resumeIndex: Int, generation: Long) {
        val seriesId = data.series.id
        coroutineScope {
            if (detailSeasonsReadyId != seriesId) launch {
                val seasons = try {
                    RequestScope().runSuspending {
                        withContext(Dispatchers.IO) { repository.seasons(seriesId) }
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    PlaybackDiagnostics.event(
                        "DETAIL_SEASONS_FAIL", "系列剧数据加载失败",
                        mapOf("seriesId" to seriesId, "error" to (error.message ?: error.javaClass.simpleName)),
                    )
                    null
                }
                if (seasons != null && generation == detailGeneration && _state.value.detail.series?.id == seriesId) {
                    val sameName = seasons.map { it.series }.filter { it.id != seriesId }
                    _state.update { currentState ->
                        if (currentState.detail.series?.id != seriesId) currentState
                        else currentState.copy(
                            detail = currentState.detail.copy(detail = currentState.detail.detail?.copy(sameName = sameName)),
                            seasons = seasons,
                        )
                    }
                    detailSeasonsReadyId = seriesId
                    PlaybackDiagnostics.event("DETAIL_SEASONS_READY", "系列剧数据就绪", mapOf("seriesId" to seriesId, "count" to seasons.size))
                }
            }

            if (detailRelatedReadyId != seriesId) launch {
                val related = try {
                    RequestScope().runSuspending {
                        withContext(Dispatchers.IO) { repository.related(seriesId, relatedGenre(data.series), 12) }
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    PlaybackDiagnostics.event(
                        "DETAIL_RELATED_FAIL", "相关推荐加载失败",
                        mapOf("seriesId" to seriesId, "error" to (error.message ?: error.javaClass.simpleName)),
                    )
                    null
                }
                if (related != null && generation == detailGeneration && _state.value.detail.series?.id == seriesId) {
                    _state.update { currentState ->
                        if (currentState.detail.series?.id != seriesId) currentState
                        else currentState.copy(
                            detail = currentState.detail.copy(detail = currentState.detail.detail?.copy(related = related)),
                        )
                    }
                    detailRelatedReadyId = seriesId
                    PlaybackDiagnostics.event("DETAIL_RELATED_READY", "相关推荐数据就绪", mapOf("seriesId" to seriesId, "count" to related.size))
                }
            }

            if (detailPrefetchAttemptedId != seriesId) launch {
                RequestScope().runSuspending {
                    withContext(Dispatchers.IO) {
                        prefetchPlayback(seriesId, data.episodes.getOrNull(resumeIndex))
                    }
                }
                if (generation == detailGeneration && _state.value.detail.series?.id == seriesId) {
                    detailPrefetchAttemptedId = seriesId
                    PlaybackDiagnostics.event("DETAIL_PREFETCH_DONE", "详情播放预取已执行", mapOf("seriesId" to seriesId))
                }
            }
        }
    }

    /** 预取首集播放地址 + 预热播放域名的 TLS；失败静默，真正播放时会再取一次。 */
    private fun prefetchPlayback(seriesId: String, episodeId: String?) {
        val episode = episodeId?.takeIf { it.isNotBlank() } ?: return
        runCatching {
            val source = getApplication<Application>().playbackStreamSource(repository.http)
            (source as? HongguoJsStreamSource)?.prefetch("$seriesId:$episode", library.maxQuality)
        }
        runCatching { NetworkTuning.warmPlayback(repository.http) }
    }

    /** 相关推荐走脚本的推荐位；类型只用于挑分类，猜错最多是推荐位不同。 */
    private fun relatedGenre(series: Series): String {
        val text = (series.tags + " " + series.title).lowercase()
        return when {
            "漫剧" in text || "漫画" in text || "动漫" in text -> "comic_series"
            "ai" in text -> "ai_series"
            else -> "short_play"
        }
    }

    fun toggleSynopsis() {
        _state.update { it.copy(detail = it.detail.copy(synopsisExpanded = !it.detail.synopsisExpanded)) }
    }

    // ------------------------------------------------------------ 演员作品

    /**
     * 打开演员档案弹窗（详情页内弹出，不切页面）。
     *
     * 不清空 [AppState.detail]：弹窗关掉要能原地回到详情页，重新拉一次详情会多等
     * 1~3 秒的脚本运行时。没有合法 celebrity_id 的演员也照样开弹窗——
     * 姓名、本剧角色、头像本身就有信息量，作品区显示「暂无作品」比弹一条 toast 更清楚。
     */
    fun openActor(actor: Actor) {
        actorJob?.cancel()
        if (!actor.worksCapable) {
            actorGeneration++
            _state.update {
                it.copy(actor = ActorState(actor = actor, loading = false, hasMore = false))
            }
            return
        }
        val generation = ++actorGeneration
        _state.update { it.copy(actor = ActorState(actor = actor, loading = true)) }
        actorJob = viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { repository.actorWorks(actor.id, 0, ACTOR_PAGE_SIZE) }
            }
            if (generation != actorGeneration) return@launch
            result.onSuccess { page ->
                _state.update {
                    it.copy(
                        actor = it.actor.copy(
                            items = page.items,
                            total = if (page.totalCount > 0) page.totalCount else page.items.size,
                            nextOffset = page.nextOffset,
                            hasMore = page.hasMore,
                            loading = false,
                            error = null,
                        ),
                    )
                }
            }.onFailure { error ->
                if (error is kotlinx.coroutines.CancellationException) return@onFailure
                _state.update {
                    it.copy(actor = it.actor.copy(loading = false, error = error.message ?: "演员作品加载失败"))
                }
            }
        }
    }

    fun loadMoreActor() {
        val current = _state.value.actor
        val actor = current.actor ?: return
        if (current.loading || current.loadingMore || !current.hasMore) return
        val generation = actorGeneration
        _state.update { it.copy(actor = it.actor.copy(loadingMore = true)) }
        actorJob = viewModelScope.launch {
            // 游标原样回传：官方按「已消耗行数」推进，用页码反推会漏条目。
            val result = withContext(Dispatchers.IO) {
                runCatching { repository.actorWorks(actor.id, current.nextOffset, ACTOR_PAGE_SIZE) }
            }
            if (generation != actorGeneration) return@launch
            result.onSuccess { page ->
                _state.update { state ->
                    val seen = state.actor.items.mapTo(HashSet()) { it.id }
                    val merged = state.actor.items + page.items.filter { seen.add(it.id) }
                    state.copy(
                        actor = state.actor.copy(
                            items = merged,
                            total = if (page.totalCount > 0) page.totalCount else merged.size,
                            nextOffset = page.nextOffset,
                            hasMore = page.hasMore && page.items.isNotEmpty(),
                            loadingMore = false,
                        ),
                    )
                }
            }.onFailure { error ->
                if (error is kotlinx.coroutines.CancellationException) return@onFailure
                _state.update {
                    it.copy(actor = it.actor.copy(loadingMore = false, error = error.message ?: "加载更多失败"))
                }
            }
        }
    }

    /**
     * 关闭演员弹窗：取消在途请求，并清掉 [AppState.actor]。
     *
     * 清空是必须的：弹窗显隐由 actor != null 决定，且从弹窗里点作品会跳到另一部剧的详情页，
     * 若不清空，新详情页一进来就会带着上一位演员的弹窗。
     */
    fun closeActor() {
        actorGeneration++
        actorJob?.cancel()
        actorJob = null
        _state.update {
            if (it.actor.actor == null && it.actor.items.isEmpty()) it
            else it.copy(actor = ActorState(actor = null, loading = false, hasMore = false))
        }
    }

    // -------------------------------------------------------- 详情页作者 / 剧评

    /**
     * 详情页就绪后并发拉「发布作者」与「剧评」。
     *
     * 两者都走匿名设备签名，未登录可读；失败只影响对应区块，不拖累详情首屏。
     * 用 [socialGeneration] 防止切剧后旧结果覆盖新剧。
     */
    /** 同步 JS 数据门面运行在 IO 线程；把导航任务的取消作用域传到底层 OkHttp。 */
    private suspend fun <T> detailIoRequest(block: () -> T): T =
        RequestScope().runSuspending {
            withContext(Dispatchers.IO) { block() }
        }

    fun loadDetailSocial(seriesId: String) {
        socialJob?.cancel()
        val generation = ++socialGeneration
        _state.update {
            it.copy(
                creator = CreatorState(loading = true),
                reviews = ReviewState(loading = true),
            )
        }
        socialJob = viewModelScope.launch {
            coroutineScope {
                // 作者和剧评分别提交；一边接口慢或失败，不压住另一边先显示。
                launch creator@ {
                    val creators = try {
                        detailIoRequest { jsAccount.creatorList(seriesId) }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Throwable) {
                        emptyList()
                    }
                    if (generation != socialGeneration) return@creator
                    // 只认出品方（main_creator_user_list，group_type=出品方，relativeType=3）。
                    // 绝不退回列表第一个——那可能是演职员，会把演员错当成「出品方」。
                    val author = creators.firstOrNull { it.relativeType == 3 }
                    if (author == null) {
                        _state.update { it.copy(creator = CreatorState(loading = false)) }
                        return@creator
                    }
                    // 带登录态时再补一次档案；名字和头像仍以出品方列表为准。
                    val profile = try {
                        detailIoRequest { jsAccount.creatorProfile(author.id, credentialsIfSignedIn()) }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Throwable) {
                        null
                    }
                    if (generation != socialGeneration) return@creator
                    val p = profile?.creator
                    val full = if (p == null) author else author.copy(
                        name = author.name.ifBlank { p.name },
                        avatar = author.avatar.ifBlank { p.avatar },
                        description = author.description.ifBlank { p.description },
                        following = p.following ?: author.following,
                        canFollow = author.canFollow || p.canFollow,
                        worksCount = if (author.worksCount > 0) author.worksCount else p.worksCount,
                    )
                    _state.update { it.copy(creator = CreatorState(creator = full, loading = false)) }
                    if (full.worksCapable) loadCreatorWorks(full.id, generation)
                }

                launch reviews@ {
                    val reviews = try {
                        detailIoRequest { jsAccount.commentList(seriesId, "", SOCIAL_PAGE_SIZE) }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Throwable) {
                        com.hongguotv.core.ReviewPage(emptyList(), 0, false, "")
                    }
                    if (generation != socialGeneration) return@reviews
                    _state.update {
                        it.copy(
                            reviews = ReviewState(
                                items = reviews.items,
                                total = reviews.total,
                                cursor = reviews.cursor,
                                hasMore = reviews.hasMore,
                                loading = false,
                            ),
                        )
                    }
                }
            }
        }
    }

    /** 拉作者作品首屏。 */
    private suspend fun loadCreatorWorks(userId: String, generation: Int = socialGeneration) {
        _state.update { it.copy(creator = it.creator.copy(loadingWorks = true)) }
        val result = try {
            detailIoRequest { jsAccount.creatorWorks(userId, "", SOCIAL_PAGE_SIZE) }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            null
        }
        if (generation != socialGeneration) return
        if (result == null) {
            _state.update { it.copy(creator = it.creator.copy(loadingWorks = false, error = "作者作品加载失败")) }
            return
        }
        _state.update {
            it.copy(
                creator = it.creator.copy(
                    works = result.items,
                    nextCursor = result.nextCursor,
                    hasMore = result.hasMore,
                    loadingWorks = false,
                    error = null,
                ),
            )
        }
    }

    /** 作者作品翻页：游标原样回传。 */
    fun loadMoreCreatorWorks() {
        val current = _state.value.creator
        val userId = current.creator?.id ?: return
        if (current.loadingMore || !current.hasMore || current.nextCursor.isBlank()) return
        val generation = socialGeneration
        _state.update { it.copy(creator = it.creator.copy(loadingMore = true)) }
        socialJob = viewModelScope.launch {
            val result = try {
                detailIoRequest { jsAccount.creatorWorks(userId, current.nextCursor, SOCIAL_PAGE_SIZE) }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                null
            }
            if (generation != socialGeneration) return@launch
            if (result == null) {
                _state.update { it.copy(creator = it.creator.copy(loadingMore = false)) }
                return@launch
            }
            _state.update { state ->
                val seen = state.creator.works.mapTo(HashSet()) { it.id }
                val merged = state.creator.works + result.items.filter { seen.add(it.id) }
                state.copy(
                    creator = state.creator.copy(
                        works = merged,
                        nextCursor = result.nextCursor,
                        hasMore = result.hasMore && result.items.isNotEmpty(),
                        loadingMore = false,
                    ),
                )
            }
        }
    }

    /** 剧评翻页：游标原样回传。 */
    fun loadMoreReviews() {
        val current = _state.value.reviews
        val seriesId = _state.value.detail.series?.id ?: return
        if (current.loadingMore || !current.hasMore || current.cursor.isBlank()) return
        val generation = socialGeneration
        _state.update { it.copy(reviews = it.reviews.copy(loadingMore = true)) }
        socialJob = viewModelScope.launch {
            val result = try {
                detailIoRequest { jsAccount.commentList(seriesId, current.cursor, SOCIAL_PAGE_SIZE) }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                null
            }
            if (generation != socialGeneration) return@launch
            if (result == null) {
                _state.update { it.copy(reviews = it.reviews.copy(loadingMore = false)) }
                return@launch
            }
            _state.update { state ->
                val seen = state.reviews.items.mapTo(HashSet()) { it.id }
                val merged = state.reviews.items + result.items.filter { seen.add(it.id) }
                state.copy(
                    reviews = state.reviews.copy(
                        items = merged,
                        cursor = result.cursor,
                        hasMore = result.hasMore && result.items.isNotEmpty(),
                        loadingMore = false,
                    ),
                )
            }
        }
    }

    /** 关注 / 取关作者。未登录时提示先登录。 */
    fun toggleCreatorFollow() {
        val creator = _state.value.creator.creator ?: return
        val credentials = credentialsIfSignedIn()
        if (credentials == null) {
            toast("登录账号后可关注作者")
            return
        }
        val next = !(creator.following ?: false)
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    jsAccount.creatorFollow(creator.id, creator.relativeType.coerceIn(2, 3), next, credentials)
                }.isSuccess
            }
            if (!ok) {
                toast("关注失败，请稍后重试")
                return@launch
            }
            _state.update {
                it.copy(creator = it.creator.copy(creator = it.creator.creator?.copy(following = next)))
            }
            toast(if (next) "已关注 ${creator.name}" else "已取消关注")
        }
    }

    /** 当前登录凭证；未登录返回 null。 */
    private fun credentialsIfSignedIn(): com.hongguotv.core.AccountCredentials? =
        currentCredentials()?.takeIf { it.cookie.contains("sessionid") || it.cookie.contains("passport_csrf_token") }

    /** 切剧 / 离开详情时清掉作者与剧评，避免新剧继承旧剧的社交数据。 */
    fun clearDetailSocial() {
        socialJob?.cancel()
        socialGeneration++
        _state.update { it.copy(creator = CreatorState(), reviews = ReviewState()) }
    }

    // -------------------------------------------------------------- 演员榜

    /**
     * 拉演员榜。[board] 为空表示「当前这页重刷」。
     *
     * 切榜会清空旧列表：剧星榜和星光榜只重合 11 人，留着上一榜的名单会让人以为没切换成功。
     * 首屏 [sessionId] 必须留空——脚本靠它区分「第一段」与「翻页段」，带错了直接重放第一页。
     */
    fun loadActorRank(board: ActorRankBoard? = null) {
        val next = board ?: _state.value.actorRank.board
        val generation = ++actorRankGeneration
        actorRankJob?.cancel()
        _state.update {
            it.copy(
                actorRank = it.actorRank.copy(
                    board = next,
                    items = emptyList(),
                    nextOffset = 0,
                    sessionId = "",
                    hasMore = true,
                    loading = true,
                    loadingMore = false,
                    error = null,
                ),
            )
        }
        actorRankJob = viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { repository.actorRank(next, 0, "") } }
            if (generation != actorRankGeneration) return@launch
            result.onSuccess { page ->
                _state.update {
                    it.copy(
                        actorRank = it.actorRank.copy(
                            items = page.items,
                            nextOffset = page.nextOffset,
                            sessionId = page.sessionId,
                            hasMore = page.hasMore && page.items.isNotEmpty(),
                            loading = false,
                            error = null,
                        ),
                    )
                }
            }.onFailure { error ->
                if (error is CancellationException) return@onFailure
                _state.update {
                    it.copy(
                        actorRank = it.actorRank.copy(
                            loading = false,
                            error = error.message ?: "演员榜加载失败",
                        ),
                    )
                }
            }
        }
    }

    fun loadMoreActorRank() {
        val current = _state.value.actorRank
        if (current.loading || current.loadingMore || !current.hasMore) return
        val generation = actorRankGeneration
        _state.update { it.copy(actorRank = it.actorRank.copy(loadingMore = true)) }
        actorRankJob = viewModelScope.launch {
            // 游标与会话都原样回传：官方按「已消耗行数 + rank_session」推进。
            val result = withContext(Dispatchers.IO) {
                runCatching { repository.actorRank(current.board, current.nextOffset, current.sessionId) }
            }
            if (generation != actorRankGeneration) return@launch
            result.onSuccess { page ->
                _state.update { state ->
                    if (generation != actorRankGeneration || state.actorRank.board != current.board) {
                        return@update state
                    }
                    // 同一演员在两页交界处可能重复出现，按 actorId 去重后再拼。
                    val seen = state.actorRank.items.mapTo(HashSet()) { it.actor.id }
                    val fresh = page.items.filter { it.actor.id.isNotBlank() && seen.add(it.actor.id) }
                    state.copy(
                        actorRank = state.actorRank.copy(
                            items = state.actorRank.items + fresh,
                            nextOffset = page.nextOffset,
                            sessionId = page.sessionId.ifBlank { current.sessionId },
                            hasMore = page.hasMore && page.items.isNotEmpty(),
                            loadingMore = false,
                        ),
                    )
                }
            }.onFailure { error ->
                if (error is CancellationException) return@onFailure
                _state.update { it.copy(actorRank = it.actorRank.copy(loadingMore = false)) }
                toast(error.message ?: "加载更多失败")
            }
        }
    }

    /** 离开演员榜：取消在途请求。列表保留，再进来秒开（榜单本身几分钟内不会变）。 */
    fun closeActorRank() {
        actorRankGeneration++
        actorRankJob?.cancel()
        actorRankJob = null
    }

    // ---------------------------------------------------------------- 剧场

    fun loadTheater(type: ContentType? = null, reset: Boolean = true) {
        // 本地索引未就绪时不能静默返回：把 loading 收回 false，等页面重新进入时再发起，
        // 否则默认 loading=true 会一直转圈且再也不重试。
        if (!library.isLoaded) {
            _state.update { it.copy(theater = it.theater.copy(loading = false)) }
            return
        }
        val current = _state.value.theater
        val nextType = type ?: current.type
        val selection = if (reset) emptyMap() else current.selection
        val generation = ++theaterGeneration
        theaterJob?.cancel()
        theaterMoreJob?.cancel()
        theaterMoreJob = null
        _state.update {
            it.copy(
                theater = it.theater.copy(
                    type = nextType,
                    selection = selection,
                    // 不清空旧列表：一旦清空，整页会切到 LoadingState，
                    // 类型 chip 随之被销毁，遥控器焦点直接掉回顶部导航栏。
                    // 旧海报先顶着，新数据回来后整表替换。
                    items = it.theater.items,
                    loading = reset,
                    loadingMore = false,
                    page = 1,
                    hasMore = true,
                    error = null,
                ),
            )
        }
        theaterMoreFailures = 0
        theaterEmptyPages = 0
        theaterJob = viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { repository.theater(1, nextType, selection) }
            }
            result.onSuccess { page ->
                if (generation != theaterGeneration) return@onSuccess
                _state.update {
                    it.copy(
                        theater = it.theater.copy(
                            groups = page.filters,
                            items = page.catalog.items,
                            hasMore = page.catalog.hasMore,
                            loading = false,
                            page = 1,
                        ),
                    )
                }
                // 首屏只有一页（服务端单页条数不多），用户稍微滑一下就到底。
                // 这里静默把第二页也取回来，第一屏看完时下一页已经在手里。
                if (page.catalog.hasMore) loadMoreTheater()
            }.onFailure { error ->
                if (error is kotlinx.coroutines.CancellationException || generation != theaterGeneration) return@onFailure
                _state.update {
                    it.copy(theater = it.theater.copy(loading = false, error = error.message ?: "剧场加载失败"))
                }
            }
        }
    }

    fun selectTheaterFilter(group: TheaterFilterGroup, optionId: String) {
        val current = _state.value.theater
        val selection = current.selection.toMutableMap()
        if (optionId.isBlank()) selection.remove(group.type) else selection[group.type] = optionId
        loadTheaterWith(selection)
    }

    /** 一次性清空所有筛选条件，避免逐个条件重置触发多次请求。 */
    fun clearTheaterFilters() {
        if (_state.value.theater.selection.isEmpty()) return
        loadTheaterWith(emptyMap())
    }

    private fun loadTheaterWith(selection: Map<String, String>) {
        val type = _state.value.theater.type
        val generation = ++theaterGeneration
        theaterJob?.cancel()
        theaterMoreJob?.cancel()
        theaterMoreJob = null
        // 新筛选条件必须从零统计，不能继承旧条件的空页/失败次数。
        theaterMoreFailures = 0
        theaterEmptyPages = 0
        // 保留旧结果：筛选面板展开时整页变成 loading 会闪一下，体验上像「页面被重置」。
        _state.update {
            it.copy(theater = it.theater.copy(selection = selection, loading = true, loadingMore = false, page = 1, hasMore = true))
        }
        theaterJob = viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { repository.theater(1, type, selection) } }
            result.onSuccess { page ->
                if (generation != theaterGeneration) return@onSuccess
                _state.update {
                    it.copy(
                        theater = it.theater.copy(
                            groups = page.filters,
                            items = page.catalog.items,
                            hasMore = page.catalog.hasMore,
                            loading = false,
                            error = null,
                        ),
                    )
                }
            }.onFailure { error ->
                if (error is kotlinx.coroutines.CancellationException || generation != theaterGeneration) return@onFailure
                _state.update { it.copy(theater = it.theater.copy(loading = false, error = error.message ?: "筛选失败")) }
            }
        }
    }

    fun loadMoreTheater() {
        val s = _state.value.theater
        if (s.loading || s.loadingMore || !s.hasMore) return
        val generation = theaterGeneration
        val next = s.page + 1
        _state.update { it.copy(theater = it.theater.copy(loadingMore = true)) }
        theaterMoreJob = viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { repository.theater(next, s.type, s.selection) }
            }
            if (generation != theaterGeneration) return@launch
            result.onSuccess { page ->
                if (generation != theaterGeneration) return@onSuccess
                theaterMoreFailures = 0
                val empty = page.catalog.items.isEmpty()
                theaterEmptyPages = if (empty) theaterEmptyPages + 1 else 0
                _state.update { state ->
                    if (generation != theaterGeneration || state.theater.type != s.type ||
                        state.theater.selection != s.selection || state.theater.page != s.page
                    ) state else state.copy(theater = state.theater.copy(
                        items = (state.theater.items + page.catalog.items).distinctBy { item -> item.id },
                        hasMore = page.catalog.hasMore && theaterEmptyPages < 2,
                        loadingMore = false, page = next, error = null,
                    ))
                }
                if (empty && page.catalog.hasMore && theaterEmptyPages < 2 && generation == theaterGeneration) loadMoreTheater()
            }.onFailure { error ->
                if (error is kotlinx.coroutines.CancellationException || generation != theaterGeneration) return@onFailure
                theaterMoreFailures++
                val giveUp = theaterMoreFailures >= MAX_LOAD_MORE_RETRIES
                _state.update { state ->
                    if (generation != theaterGeneration || state.theater.type != s.type ||
                        state.theater.selection != s.selection || state.theater.page != s.page
                    ) state else state.copy(theater = state.theater.copy(
                        loadingMore = false, hasMore = !giveUp,
                        error = if (giveUp) "加载更多失败，稍后重试" else state.theater.error,
                    ))
                }
                if (!giveUp && generation == theaterGeneration) {
                    kotlinx.coroutines.delay(1_500)
                    if (generation == theaterGeneration) loadMoreTheater()
                }
            }
        }
    }

    // ---------------------------------------------------------------- 榜单

    /**
     * 拉榜单。[board] 是内容类型，[kind] 是榜单口径；两者都不传就「当前这页再刷一遍」。
     *
     * 当前类型不在该榜的覆盖范围内时夹到它的默认类型（臻果只挂在综合，且只统计真人剧），
     * 否则会出现「标题写着臻果、列表却是漫剧」的空页。
     */
    fun loadRanking(board: RankBoard? = null, kind: RankKind? = null, reset: Boolean = true) {
        if (!library.isLoaded) {
            _state.update { it.copy(ranking = it.ranking.copy(loading = false)) }
            return
        }
        val current = _state.value.ranking
        val nextKind = kind ?: current.kind
        val requested = board ?: current.board
        val nextBoard = if (requested in nextKind.availableBoards) requested else nextKind.defaultBoard
        val generation = ++rankingGeneration
        rankingJob?.cancel()
        rankingMoreJob?.cancel()
        rankingMoreJob = null
        _state.update {
            it.copy(
                ranking = it.ranking.copy(
                    board = nextBoard,
                    kind = nextKind,
                    // 同剧场：切榜不清空旧列表，否则榜单切换条会随整页 loading 一起被销毁，焦点掉回导航栏。
                    items = it.ranking.items,
                    loading = reset,
                    loadingMore = false,
                    page = 1,
                    hasMore = true,
                    error = null,
                    // 换榜才清副标题（描述属于榜，不随内容类型变）：别等接口回来还挂着上一榜的「基于…排序」。
                    updatedText = if (nextKind != current.kind) "" else it.ranking.updatedText,
                ),
            )
        }
        // 切榜要取消上一榜的请求，否则慢返回的旧榜会覆盖新榜。
        rankingMoreFailures = 0
        rankingEmptyPages = 0
        rankingJob = viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { repository.ranking(nextBoard, 1, nextKind) } }
            result.onSuccess { page ->
                if (generation != rankingGeneration) return@onSuccess
                _state.update {
                    it.copy(
                        ranking = it.ranking.copy(
                            items = page.items,
                            loading = false,
                            hasMore = page.hasMore,
                            page = 1,
                            heat = page.ranking?.positions?.mapValues { entry -> entry.value.heat }.orEmpty(),
                            updatedText = page.ranking?.updatedText.orEmpty(),
                        ),
                    )
                }
                // 不再首屏后立刻补页：补页会走脚本「游标重建」，第 2 页实际要重放第 1 页，
                // 一进榜单页就是 3～4 次串行网络请求。改为真正滑到底时由列表滚动监听触发。
            }.onFailure { error ->
                if (error is kotlinx.coroutines.CancellationException || generation != rankingGeneration) return@onFailure
                _state.update {
                    it.copy(ranking = it.ranking.copy(loading = false, error = error.message ?: "榜单加载失败"))
                }
            }
        }
    }

    fun loadMoreRanking() {
        val s = _state.value.ranking
        if (s.loading || s.loadingMore || !s.hasMore) return
        val generation = rankingGeneration
        val next = s.page + 1
        _state.update { it.copy(ranking = it.ranking.copy(loadingMore = true)) }
        rankingMoreJob = viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { repository.ranking(s.board, next, s.kind) }
            }
            if (generation != rankingGeneration) return@launch
            result.onSuccess { page ->
                if (generation != rankingGeneration) return@onSuccess
                rankingMoreFailures = 0
                val empty = page.items.isEmpty()
                rankingEmptyPages = if (empty) rankingEmptyPages + 1 else 0
                _state.update { state ->
                    if (generation != rankingGeneration || state.ranking.board != s.board ||
                        state.ranking.kind != s.kind || state.ranking.page != s.page
                    ) {
                        state
                    } else state.copy(ranking = state.ranking.copy(
                        items = (state.ranking.items + page.items).distinctBy { item -> item.id },
                        hasMore = page.hasMore && rankingEmptyPages < 2,
                        loadingMore = false, page = next, error = null,
                    ))
                }
                if (empty && page.hasMore && rankingEmptyPages < 2 && generation == rankingGeneration) loadMoreRanking()
            }.onFailure { error ->
                if (error is kotlinx.coroutines.CancellationException || generation != rankingGeneration) return@onFailure
                rankingMoreFailures++
                val giveUp = rankingMoreFailures >= MAX_LOAD_MORE_RETRIES
                _state.update { state ->
                    if (generation != rankingGeneration || state.ranking.board != s.board ||
                        state.ranking.kind != s.kind || state.ranking.page != s.page
                    ) {
                        state
                    } else state.copy(ranking = state.ranking.copy(
                        loadingMore = false, hasMore = !giveUp,
                        error = if (giveUp) "加载更多失败，稍后重试" else state.ranking.error,
                    ))
                }
                if (!giveUp && generation == rankingGeneration) {
                    kotlinx.coroutines.delay(1_500)
                    if (generation == rankingGeneration) loadMoreRanking()
                }
            }
        }
    }

    // ---------------------------------------------------------------- 投播

    private var castServer: PhoneInputServer? = null
    private var castJob: Job? = null
    private var castRevision = 0

    /** 固定端口方便老用户手动输地址；被占用时退回系统分配，功能优先于「好记」。 */
    private val castPort = 3309

    private fun castForm() = PhoneForm(
        heading = "投播到电视",
        description = "把红果短剧或抖音的分享文案整段粘贴进来，电视会自动识别剧名与集数。",
        fields = listOf(
            PhoneField(
                key = "share",
                label = "分享文案 / 链接",
                hint = "长按输入框选择「粘贴」，支持整段分享文案……",
                maxLength = 10000,
                required = true,
                multiline = true,
            ),
        ),
        submitLabel = "发送到电视",
        doneMessage = "已发送到电视",
        doneHint = "电视正在识别，匹配成功会自动开始播放。可以返回继续发送下一条。",
        invalidMessage = "请粘贴 1—10000 字的分享内容",
    )

    /** 局域网 IPv4：只接受 Wi-Fi / 网线，移动数据下的地址手机根本连不到。 */
    private fun castLocalAddress(): String? {
        val manager = getApplication<Application>().getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return null
        val network = manager.activeNetwork ?: return null
        val caps = manager.getNetworkCapabilities(network) ?: return null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
            return null
        }
        return runCatching {
            manager.getLinkProperties(network)?.linkAddresses
                ?.map { it.address }
                ?.firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
                ?.hostAddress
        }.getOrNull()
    }

    /** 打开投播页即开启通道；页面关闭时由 stopCastServer 释放端口。 */
    fun startCastServer() {
        if (castServer != null) return
        _state.update {
            it.copy(cast = it.cast.copy(phase = CastPhase.STARTING, message = "正在开启投播通道…", detail = null))
        }
        val address = castLocalAddress()
        if (address == null) {
            _state.update {
                it.copy(
                    cast = it.cast.copy(
                        phase = CastPhase.FAILED,
                        url = "",
                        port = 0,
                        message = "没有可用的局域网地址",
                        detail = "请让电视连上 Wi-Fi 或网线，再重新打开投播。",
                    ),
                )
            }
            return
        }
        fun open(fixedPort: Int): PhoneInputServer {
            lateinit var session: PhoneInputServer
            session = PhoneInputServer(
                address = address,
                form = castForm(),
                onSubmit = { values ->
                    viewModelScope.launch(Dispatchers.Main) {
                        if (castServer === session) acceptCastShare(values["share"].orEmpty())
                    }
                },
                ttlMillis = 0,
                fixedPort = fixedPort,
                tokenRequired = false,
                singleUse = false,
            )
            return session
        }
        val server = runCatching { open(castPort) }
            .recoverCatching { problem -> if (problem is java.net.BindException) open(0) else throw problem }
            .getOrElse { problem ->
                _state.update {
                    it.copy(
                        cast = it.cast.copy(
                            phase = CastPhase.FAILED,
                            url = "",
                            port = 0,
                            message = "投播通道启动失败",
                            detail = problem.message ?: "请检查网络设置后重试。",
                        ),
                    )
                }
                return
            }
        castServer = server
        val port = server.url.substringAfterLast(':').substringBefore('/').toIntOrNull() ?: 0
        _state.update {
            it.copy(
                cast = it.cast.copy(
                    phase = CastPhase.READY,
                    url = server.url,
                    port = port,
                    message = "投播通道已开启",
                    detail = "手机与电视连同一个 Wi-Fi，扫码后粘贴分享文案",
                    candidates = emptyList(),
                ),
            )
        }
    }

    fun stopCastServer() {
        castRevision++
        castJob?.cancel()
        castJob = null
        castServer?.close()
        castServer = null
        // 保留尚未消费的跳转请求：页面销毁与「打开详情」可能发生在同一帧。
        _state.update { it.copy(cast = CastState(open = it.cast.open)) }
    }

    fun restartCastServer() {
        stopCastServer()
        startCastServer()
    }

    fun dismissCastCandidates() {
        _state.update {
            it.copy(
                cast = it.cast.copy(
                    candidates = emptyList(),
                    message = if (it.cast.running) "投播通道已开启" else it.cast.message,
                    detail = if (it.cast.running) "可以继续扫码投下一条。" else it.cast.detail,
                ),
            )
        }
    }

    fun consumeCastOpen() {
        _state.update { it.copy(cast = it.cast.copy(open = null)) }
    }

    fun pickCastCandidate(series: Series) {
        _state.update {
            it.copy(
                cast = it.cast.copy(
                    candidates = emptyList(),
                    message = "正在打开《${series.title}》…",
                    detail = "已按你的选择进入剧集。",
                    open = CastOpen(series),
                ),
            )
        }
        openDetail(series)
    }

    private class CastResolution(
        val direct: Detail? = null,
        val directEpisodeId: String? = null,
        val exact: Series? = null,
        val candidates: List<Series> = emptyList(),
        val titles: List<String> = emptyList(),
        val failures: List<String> = emptyList(),
    )

    /**
     * 手机发来的内容在这里变成「哪部剧、第几集」。
     * 红果链接能直接拿到剧目/分集 ID，走精确路径；抖音只能先识别短剧名，再走搜索，
     * 命中多部时交回界面让用户选，绝不按近似标题直接开播。
     */
    private fun resolveCast(shares: List<PushShareItem>): CastResolution {
        val candidates = mutableListOf<Series>()
        val failures = mutableListOf<String>()
        val verified = mutableListOf<String>()
        var directDetail: Detail? = null
        var directEpisodeId: String? = null

        shares.take(4).forEach { share ->
            var resolved = false
            var searchTitle = share.title
            when (share.source) {
                "抖音" -> if (share.url.isNotBlank()) {
                    runCatching { DouyinShareResolver.resolve(share.url) }
                        .onSuccess { info ->
                            searchTitle = info.title
                            if (info.title.isNotBlank()) verified += info.title
                        }
                        .onFailure { problem ->
                            failures += "抖音链接识别失败：" + (problem.message ?: "未知错误")
                            // 「某某的作品」是作者标签，不是剧名，拿去搜索会误播。
                            if (searchTitle.contains("的作品") || searchTitle == "作品") searchTitle = ""
                        }
                }
                "抖音短剧" -> if (share.url.isNotBlank()) {
                    runCatching {
                        val playletId = Regex("/share/playlet/detail/(\\d{8,25})")
                            .find(URI(share.url).path.orEmpty())?.groupValues?.getOrNull(1)
                            ?: throw java.io.IOException("抖音短剧地址里没有 playlet_id")
                        DouyinPlayletResolver.resolveTitle(playletId)
                    }.onSuccess { title ->
                        searchTitle = title
                        if (title.isNotBlank()) verified += title
                    }.onFailure { failures += "抖音短剧识别失败：" + (it.message ?: "未知错误") }
                }
                else -> if (share.title.isNotBlank()) verified += share.title
            }
            if (share.source == "红果" && share.url.isNotBlank()) {
                runCatching {
                    val ids = RedShareResolver.resolve(share.url)
                    val seriesId = ids.seriesId
                    if (seriesId.isNullOrBlank()) return@runCatching
                    val detail = repository.detail(seriesId)
                    val index = ids.videoId?.let { detail.episodes.indexOf(it) } ?: -1
                    if (ids.videoId.isNullOrBlank() || index >= 0) {
                        if (directDetail == null) {
                            directDetail = detail
                            directEpisodeId = ids.videoId
                        }
                        resolved = true
                    } else {
                        failures += "红果链接已解析剧目，但分集 ID 不在该剧中"
                    }
                }.onFailure { failures += "红果链接解析失败：" + (it.message ?: "未知错误") }
            }
            if (!resolved) {
                val queries = if (share.source == "抖音" && searchTitle == share.title) {
                    share.titleCandidates.ifEmpty { listOf(searchTitle) }
                } else {
                    listOf(searchTitle)
                }
                queries.filter { it.isNotBlank() }.distinct().forEach { query ->
                    runCatching { repository.searchCombined(query, 1).items.take(12) }
                        .onSuccess { items ->
                            items.forEach { series ->
                                if (candidates.none { it.id == series.id }) candidates += series
                            }
                        }
                        .onFailure { failures += "${share.source}《$query》搜索失败：" + (it.message ?: "") }
                }
            }
        }

        val titles = verified.ifEmpty {
            shares.flatMap { it.titleCandidates.ifEmpty { listOf(it.title) } }
                .filter { it.isNotBlank() }
                .distinct()
        }
        val ranked = candidates.distinctBy { it.id }
            .sortedByDescending { pushTitleScore(it.title, titles) }
            .take(12)
        val exact = ranked.firstOrNull { pushTitleScore(it.title, titles) >= 1000 }
        val unique = exact != null && ranked.size == 1 && shares.size == 1
        return CastResolution(
            direct = directDetail,
            directEpisodeId = directEpisodeId,
            exact = exact.takeIf { unique },
            candidates = if (unique) emptyList() else ranked,
            titles = titles,
            failures = failures,
        )
    }

    private fun acceptCastShare(raw: String) {
        val shares = PushShareParser.parse(raw)
        if (shares.isEmpty()) {
            _state.update {
                it.copy(
                    cast = it.cast.copy(
                        phase = CastPhase.READY,
                        message = "没有识别到分享内容",
                        detail = "请粘贴红果或抖音的完整分享文案（要带链接）。",
                    ),
                )
            }
            return
        }
        val revision = ++castRevision
        castJob?.cancel()
        _state.update {
            it.copy(
                cast = it.cast.copy(
                    phase = CastPhase.RECEIVING,
                    received = it.cast.received + shares.size,
                    message = "收到 ${shares.size} 条分享",
                    detail = "正在识别来源并匹配剧集…",
                    candidates = emptyList(),
                ),
            )
        }
        castJob = viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { resolveCast(shares) } }
            if (revision != castRevision) return@launch
            val resolved = result.getOrNull()
            if (resolved == null) {
                _state.update {
                    it.copy(
                        cast = it.cast.copy(
                            phase = CastPhase.FAILED,
                            message = "识别失败",
                            detail = result.exceptionOrNull()?.message ?: "请重试或换一条分享文案。",
                        ),
                    )
                }
                return@launch
            }
            val direct = resolved.direct
            val exact = resolved.exact
            when {
                direct != null -> {
                    val episodeLabel = resolved.directEpisodeId
                        ?.let { id -> direct.episodes.indexOf(id).takeIf { it >= 0 }?.let { "第 ${it + 1} 集" } }
                        .orEmpty()
                    prepareDetailForCast(direct, resolved.directEpisodeId)
                    _state.update {
                        it.copy(
                            cast = it.cast.copy(
                                phase = CastPhase.READY,
                                message = "已找到《${direct.series.title}》",
                                detail = if (episodeLabel.isBlank()) "正在从第 1 集开始播放…" else "已定位 $episodeLabel，正在播放…",
                                lastTitle = direct.series.title,
                                candidates = emptyList(),
                                open = CastOpen(direct.series, resolved.directEpisodeId, episodeLabel),
                            ),
                        )
                    }
                }
                exact != null -> {
                    openDetail(exact)
                    _state.update {
                        it.copy(
                            cast = it.cast.copy(
                                phase = CastPhase.READY,
                                message = "已匹配《${exact.title}》",
                                detail = "正在打开剧集…",
                                lastTitle = exact.title,
                                candidates = emptyList(),
                                open = CastOpen(exact),
                            ),
                        )
                    }
                }
                resolved.candidates.isNotEmpty() -> {
                    _state.update {
                        it.copy(
                            cast = it.cast.copy(
                                phase = CastPhase.READY,
                                message = "找到 ${resolved.candidates.size} 部可能匹配的剧集",
                                detail = "请在弹窗里选一部，避免误播。",
                                candidates = resolved.candidates,
                                lastTitle = resolved.titles.firstOrNull().orEmpty(),
                            ),
                        )
                    }
                }
                else -> {
                    _state.update {
                        it.copy(
                            cast = it.cast.copy(
                                phase = CastPhase.FAILED,
                                message = "没有找到匹配剧集",
                                detail = resolved.failures.take(2).joinToString("；")
                                    .ifBlank { "为避免误播，未开始播放。可以换一条更完整的分享文案再试。" },
                            ),
                        )
                    }
                }
            }
        }
    }

    /** 投播直连时详情已经在手，先填好状态再跳转，省一次网络往返。 */
    private fun prepareDetailForCast(detail: Detail, episodeId: String?) {
        val index = episodeId?.let { detail.episodes.indexOf(it) }?.takeIf { it >= 0 } ?: 0
        _state.update {
            it.copy(
                detail = DetailState(
                    loading = false,
                    series = detail.series,
                    detail = detail,
                    favorite = library.favorite(detail.series.id),
                    resumeIndex = index,
                    resumePosition = 0L,
                ),
            )
        }
        viewModelScope.launch {
            val seasons = withContext(Dispatchers.IO) {
                runCatching { repository.seasons(detail.series.id) }.getOrDefault(emptyList())
            }
            _state.update {
                if (it.detail.detail === detail) it.copy(detail = it.detail.copy(seasons = seasons)) else it
            }
        }
    }

    // ---------------------------------------------------------------- 搜索

    fun openSearch() {
        // 每次进入搜索都从干净状态开始：上次的关键词、结果、提交态都不该留到下一次。
        // 只保留「大家在搜」缓存和本地搜索历史，避免重复请求。
        val hot = _state.value.search.hot
        _state.update {
            it.copy(
                search = SearchState(
                    history = library.searches(),
                    hot = hot,
                    hotLoading = hot.isEmpty(),
                ),
            )
        }
        if (hot.isEmpty()) loadHot()
    }

    fun updateQuery(value: String) {
        _state.update { it.copy(search = it.search.copy(query = value, error = null)) }
        suggestJob?.cancel()
        if (value.isBlank()) {
            _state.update { it.copy(search = it.search.copy(suggestions = emptyList())) }
            return
        }
        suggestJob = viewModelScope.launch {
            // 150ms 足够滤掉连打，又不会让联想显得迟钝；真正的去重由脚本门面的 TTL 缓存兜住，
            // 同一个前缀在 5 分钟内不会再发第二次请求。
            delay(150)
            val words = withContext(Dispatchers.IO) { runCatching { repository.suggest(value.trim()) }.getOrDefault(emptyList()) }
            if (_state.value.search.query == value) {
                _state.update { it.copy(search = it.search.copy(suggestions = words.take(8))) }
            }
        }
    }

    fun submitSearch(query: String = _state.value.search.query, type: ContentType? = _state.value.search.type) {
        val clean = query.trim()
        if (clean.isEmpty()) return
        library.rememberSearch(clean, type ?: ContentType.SHORT)
        _state.update {
            it.copy(
                search = it.search.copy(
                    query = clean,
                    type = type,
                    submitted = true,
                    searching = true,
                    keyboardVisible = false,
                    results = emptyList(),
                    page = 1,
                    hasMore = true,
                    error = null,
                    suggestions = emptyList(),
                    history = library.searches(),
                ),
            )
        }
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    if (type == null) repository.searchCombined(clean, 1) else repository.search(clean, 1, type)
                }
            }
            result.onSuccess { page ->
                _state.update {
                    it.copy(search = it.search.copy(results = page.items, hasMore = page.hasMore, searching = false))
                }
            }.onFailure { error ->
                _state.update {
                    it.copy(search = it.search.copy(searching = false, error = error.message ?: "搜索失败，请重试"))
                }
            }
        }
    }

    fun loadMoreSearch() {
        val s = _state.value.search
        if (s.searching || !s.hasMore || s.results.isEmpty()) return
        _state.update { it.copy(search = it.search.copy(searching = true)) }
        viewModelScope.launch {
            val next = s.page + 1
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    if (s.type == null) repository.searchCombined(s.query, next) else repository.search(s.query, next, s.type)
                }
            }
            result.onSuccess { page ->
                _state.update {
                    it.copy(
                        search = it.search.copy(
                            results = (it.search.results + page.items).distinctBy { item -> item.id },
                            hasMore = page.hasMore,
                            searching = false,
                            page = next,
                        ),
                    )
                }
            }.onFailure {
                _state.update { it.copy(search = it.search.copy(searching = false, hasMore = false)) }
            }
        }
    }

    fun setSearchType(type: ContentType?) {
        _state.update { it.copy(search = it.search.copy(type = type)) }
        if (_state.value.search.query.isNotBlank()) submitSearch(_state.value.search.query, type)
    }

    fun toggleKeyboard() {
        _state.update { it.copy(search = it.search.copy(keyboardVisible = !it.search.keyboardVisible)) }
    }

    fun clearSearch() {
        _state.update { it.copy(search = SearchState(history = library.searches(), hot = it.search.hot, hotLoading = false)) }
    }

    fun clearSearchHistory() {
        library.clearSearches()
        _state.update { it.copy(search = it.search.copy(history = emptyList())) }
        toast("搜索历史已清空")
    }

    fun loadHot() {
        viewModelScope.launch {
            val hot = withContext(Dispatchers.IO) {
                runCatching {
                    // 短剧榜与漫剧榜并行，进搜索页时「大家在搜」不再等两轮榜单。
                    val (real, comic) = coroutineScope {
                        val realJob = async { runCatching { repository.ranking(RankBoard.REAL, 1) }.getOrNull() }
                        val comicJob = async { runCatching { repository.ranking(RankBoard.COMIC, 1) }.getOrNull() }
                        realJob.await() to comicJob.await()
                    }
                    val mixed = mutableListOf<Series>()
                    repeat(maxOf(real?.items?.size ?: 0, comic?.items?.size ?: 0)) { index ->
                        real?.items?.getOrNull(index)?.let { mixed += it.copy(badge = "短剧") }
                        comic?.items?.getOrNull(index)?.let { mixed += it.copy(badge = "漫剧") }
                    }
                    mixed.distinctBy { it.id }
                }.getOrDefault(emptyList())
            }
            _state.update { it.copy(search = it.search.copy(hot = hot, hotLoading = false)) }
        }
    }

    // ---------------------------------------------------------------- 设置

    fun settingsSnapshot(): SettingsSnapshot = SettingsSnapshot(
        quality = library.maxQuality,
        speed = library.playbackSpeed,
        autoNext = library.autoNext,
        autoSeason = library.autoSeason,
        danmaku = library.danmaku,
        showClock = library.showClock,
        frameMode = library.frameMode.name,
        danmakuOpacity = library.danmakuOpacity,
        danmakuFont = library.danmakuFont,
        danmakuSpeed = library.danmakuSpeed,
        danmakuRows = library.danmakuRows,
        danmakuFrameRateMode = library.danmakuFrameRateMode,
        danmakuMergeRepeat = library.danmakuMergeRepeat,
        danmakuColor = extras.danmakuColorMode,
        blockedWords = extras.blockedWords.sorted(),
        startupAutoplay = extras.startupAutoplay,
        seamlessPlayback = extras.seamlessPlayback,
        autoDowngradeNonAligned = library.autoDowngradeNonAligned,
        seekStepSeconds = extras.seekStepSeconds,
        posterColumns = extras.posterColumns,
        heroSource = extras.heroSource,
        videoInfoMode = library.videoInfoMode,
        showNetworkSpeed = library.showNetworkSpeed,
        persistentProgress = library.persistentProgress,
        showScreenBack = library.showScreenBack,
        remoteUp = extras.remoteUpAction,
        remoteDown = extras.remoteDownAction,
        remoteConfirm = extras.remoteConfirmAction,
        remoteMenu = extras.remoteMenuAction,
        dnsProvider = DnsSettings.provider().key,
        dnsCustom = DnsSettings.customText(),
    )

    fun setQuality(value: Int) {
        library.maxQuality = value
        toast("清晰度 · ${PlaybackQuality.label(value)}")
    }

    fun setSpeed(value: Float) {
        library.playbackSpeed = PlaybackSpeed.normalize(value)
        toast("默认倍速 · ${PlaybackSpeed.label(library.playbackSpeed)}")
    }

    fun setAutoNext(value: Boolean) {
        library.autoNext = value
        toast(if (value) "自动连播已开启" else "自动连播已关闭")
    }

    fun setAutoSeason(value: Boolean) {
        library.autoSeason = value
        toast(if (value) "跨季连播已开启" else "跨季连播已关闭")
    }

    fun setDanmaku(value: Boolean) {
        library.danmaku = value
        toast(if (value) "弹幕已开启" else "弹幕已关闭")
    }

    fun setDanmakuFrameRateMode(value: Int) {
        library.danmakuFrameRateMode = value.coerceIn(0, 2)
        touchSettings()
        toast("弹幕帧率 · " + listOf("标准", "高帧率", "超帧率")[library.danmakuFrameRateMode])
    }

    fun setDanmakuMergeRepeat(value: Boolean) {
        library.danmakuMergeRepeat = value
        touchSettings()
        toast(if (value) "合并重复弹幕已开启" else "合并重复弹幕已关闭")
    }

    fun setShowClock(value: Boolean) {
        library.showClock = value
        touchSettings()
    }

    fun setFrameMode(mode: VideoFrameMode) {
        library.frameMode = mode
        toast("画面模式 · ${mode.label}")
    }

    fun resetPlaybackPreferences() {
        library.resetPlaybackPreferences()
        toast("播放偏好已恢复默认")
    }

    /** 重置设备身份：清掉持久化的 device_register 结果，下次请求会重新注册一台新设备。 */
    fun resetDeviceIdentity() {
        HongguoJsStore.resetDeviceIdentity(getApplication())
        toast("设备身份已重置，下次联网将重新注册")
    }

    /**
     * 清除缓存：只删可自动重建的临时文件——更新下载包与 JS 字节码缓存。
     * 收藏/历史/设置/账号/脚本本体全部保留，重启后 bytecode 会自动重编译。
     */
    fun clearCache() {
        val app = getApplication<Application>()
        var bytes = 0L
        runCatching {
            File(app.cacheDir, "updates").let { if (it.exists()) { bytes += dirSize(it); it.deleteRecursively() } }
            File(app.filesDir, "js-bytecode").let { if (it.exists()) { bytes += dirSize(it); it.deleteRecursively() } }
        }
        toast(if (bytes > 0) "已清除缓存 ${formatBytes(bytes)}" else "暂无缓存可清理")
    }

    /**
     * 等待本地持久化队列完成后，交由 Android 系统清除整个应用数据目录。
     * 覆盖偏好、数据库、缓存、私有文件和诊断日志，不再维护手工清理名单。
     * APK 保留安装；下次启动按首次启动流程重新初始化并下载脚本。
     */
    fun clearAllData() {
        val app = getApplication<Application>()
        toast("正在保存尚未保存完成的数据，请稍候…")
        viewModelScope.coroutineContext[Job]?.cancel()

        Thread({
            fun restartWithoutClearing() {
                // shutdownAndAwait 会关闭当前 Library；失败时重启进程以恢复全新的数据访问层。
                runCatching {
                    val launch = app.packageManager.getLaunchIntentForPackage(app.packageName)?.apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    }
                    if (launch != null) app.startActivity(launch)
                }
                android.os.Process.killProcess(android.os.Process.myPid())
            }

            if (!library.shutdownAndAwait(timeoutSeconds = 30)) {
                // 无法确认写入队列已落盘时绝不清除，保留原数据并重启恢复访问层。
                toast("数据暂未保存完成，未执行清除；正在恢复应用…")
                restartWithoutClearing()
                return@Thread
            }

            toast("数据已保存，正在调用系统清除应用数据…")
            val cleared = runCatching {
                app.getSystemService(android.app.ActivityManager::class.java)
                    ?.clearApplicationUserData() == true
            }.getOrDefault(false)

            if (!cleared) {
                // 系统拒绝执行时不退回手工删除，避免产生半清理状态。
                toast("系统未能清除应用数据，原有数据已保留；正在重启…")
                restartWithoutClearing()
            }
        }, "hongguotv-clear-all-data").apply {
            isDaemon = false
            start()
        }
    }

    private fun dirSize(dir: File): Long =
        runCatching { dir.walkTopDown().filter { it.isFile }.map { it.length() }.sum() }.getOrDefault(0L)

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> "${bytes / 1024 / 1024} MB"
        bytes >= 1024 -> "${bytes / 1024} KB"
        else -> "$bytes B"
    }

    // ---- 弹幕细化 ----

    fun setDanmakuOpacity(value: Int) {
        library.danmakuOpacity = value
        toast("弹幕不透明度 · ${library.danmakuOpacity}%")
    }

    fun setDanmakuFont(value: Int) {
        library.danmakuFont = value
        toast("弹幕字号 · ${DanmakuPrefs.fontLabel(library.danmakuFont)}")
    }

    fun setDanmakuSpeed(value: Int) {
        library.danmakuSpeed = value
        toast("弹幕速度 · ${DanmakuPrefs.speedLabel(library.danmakuSpeed)}")
    }

    fun setDanmakuRows(value: Int) {
        library.danmakuRows = value
        toast("弹幕行数 · ${library.danmakuRows} 行")
    }

    fun setDanmakuColor(value: Int) {
        extras.danmakuColorMode = value
        toast("弹幕颜色已更新")
    }

    fun addBlockedWord(word: String) {
        val next = word.trim()
        if (next.isEmpty()) return
        extras.blockedWords = extras.blockedWords + next
        toast("已屏蔽「$next」")
    }

    fun removeBlockedWord(word: String) {
        extras.blockedWords = extras.blockedWords - word
        toast("已取消屏蔽「$word」")
    }

    fun resetDanmakuPreferences() {
        library.danmakuOpacity = DanmakuPrefs.OPACITY_DEFAULT
        library.danmakuFont = DanmakuPrefs.FONT_DEFAULT
        library.danmakuSpeed = DanmakuPrefs.SPEED_DEFAULT
        library.danmakuRows = DanmakuPrefs.ROWS_DEFAULT
        library.danmakuFrameRateMode = 0
        library.danmakuMergeRepeat = false
        extras.danmakuColorMode = 0
        toast("弹幕效果已恢复默认")
    }

    // ---- 播放增强 ----

    fun setStartupAutoplay(value: Boolean) {
        extras.startupAutoplay = value
        toast(if (value) "下次启动直接播放信息流推荐" else "已关闭启动自动播放")
    }

    fun setSeamlessPlayback(value: Boolean) {
        extras.seamlessPlayback = value
        toast(if (value) "无感连播已开启" else "无感连播已关闭")
    }

    fun setAutoDowngradeNonAligned(value: Boolean) {
        library.autoDowngradeNonAligned = value
        touchSettings()
    }

    fun setSeekStep(seconds: Int) {
        extras.seekStepSeconds = seconds
        toast("快进步长 · $seconds 秒")
    }

    /** 启动自动播放只消费一次：一次开机内返回首页不会重播。 */
    private var startupConsumed = false

    /**
     * 启动选剧层的候选（feed 信息流直出）。
     *
     * feed 的 discovery 响应本身带每部剧的全集 vid（JS 侧顺手解析进 details），
     * 现在 feed() 直接把它映射进 [Series.episodes]。所以这里拉一次 feed 就能拿到
     * 「剧 + 分集」，起播和切剧都不再逐部拉 detail——更快，且不需要任何磁盘缓存。
     *
     * 每次冷启动都重新拉当下最新的信息流（不落盘），所以不会每次播同一批旧剧。
     * 只保留带分集的剧：feed 没带 vid 的（旧脚本/异常）跳过，保证拿到就能播。
     *
     * 冷启动只等第 1 页（约 2 部、都带分集）即返回起播；剩余页交由后台 Job 拉齐并
     * 追加到 [startupCandidates]，切剧池随之变长，但启动门控不再为凑候选干等。
     * 只消费一次：取到内容才落 [startupConsumed]，失败留给重组重试。
     */
    suspend fun consumeStartupRecommendations(): List<Series> = withContext(Dispatchers.IO) {
        if (startupConsumed) return@withContext emptyList()
        if (!extras.startupAutoplay) {
            startupConsumed = true
            return@withContext emptyList()
        }
        // 冷启动只等第 1 页（1 次 JS 运行时 + 1 次网络，约 2 秒）就放行起播。
        // 实测 feed 单页虽只有 2 部剧，但都带完整分集、拿到即可起播；
        // 旧的「串行拉满 5 页凑 12 个候选」把 5 次运行时 + 网络的耗时全压在启动门控上，
        // 表现为「打开 app 要等十几秒」，完全不合理。剩余候选改为起播后后台补齐。
        val firstPage: List<Series> = runCatching { repository.feed(1, "startup").items }
            .getOrDefault(emptyList())
        // 首屏严格只取 2 部（够起播 + 1 部备选）：feed(1) 现在常返回 3 部，
        // 把整页都当首屏快照会让起播前的解析/去重多花时间，也和「约 2 部即起播」不符。
        // 更大的切剧池交给下面的后台 Job 补齐，不占首屏门控。
        val firstCandidates = firstPage.filter { it.id.isNotBlank() && it.episodes.isNotEmpty() }
            .distinctBy { it.id }
            .take(STARTUP_FIRST_PAGE_TAKE)
        if (firstCandidates.isEmpty()) {
            // 第一页没有能播的剧：放行到首页，后台也不必再补。
            return@withContext emptyList()
        }
        startupConsumed = true
        _startupCandidates.value = firstCandidates
        // 后台补齐：从第 2 页继续拉，去重后追加。切剧池随后台结果变长，首屏不等它。
        startupFillJob?.cancel()
        startupFillJob = viewModelScope.launch(Dispatchers.IO) {
            val pool = LinkedHashMap<String, Series>()
            _startupCandidates.value.forEach { pool.putIfAbsent(it.id, it) }
            for (page in 2..STARTUP_FEED_PAGES) {
                if (!isActive) break
                val items: List<Series> = runCatching { repository.feed(page, "startup").items }
                    .getOrDefault(emptyList())
                items.forEach { if (it.id.isNotBlank() && it.episodes.isNotEmpty()) pool.putIfAbsent(it.id, it) }
                _startupCandidates.value = pool.values.take(STARTUP_TARGET_CANDIDATES)
                if (pool.size >= STARTUP_TARGET_CANDIDATES) break
            }
        }
        firstCandidates
    }

    // ---- 画面 ----

    fun setPosterColumns(value: Int) {
        extras.posterColumns = value
        toast(if (value == 0) "海报列数 · 自动" else "海报列数 · 每行 $value 部")
    }

    fun setVideoInfoMode(value: Int) {
        library.videoInfoMode = value
        toast("播放信息 · ${videoInfoLabel(value)}")
    }

    fun setShowNetworkSpeed(value: Boolean) {
        library.showNetworkSpeed = value
        touchSettings()
    }

    fun setPersistentProgress(value: Boolean) {
        library.persistentProgress = value
        touchSettings()
    }

    fun setShowScreenBack(value: Boolean) {
        library.showScreenBack = value
        touchSettings()
    }

    // ---- 按键 ----

    fun setRemoteAction(key: RemoteKey, value: String) {
        when (key) {
            RemoteKey.UP -> extras.remoteUpAction = value
            RemoteKey.DOWN -> extras.remoteDownAction = value
            RemoteKey.CONFIRM -> extras.remoteConfirmAction = value
            RemoteKey.MENU -> extras.remoteMenuAction = value
        }
        toast("按键已更新")
    }

    // ---- 接口指示器 ----

    /** 检测四项接口；onlyKey 非空时只重测其中一项。 */
    fun refreshApiStatus(onlyKey: String? = null) {
        if (_apiStatus.value.running) return
        val targets = if (onlyKey == null) ApiStatusState().probes.map { it.key } else listOf(onlyKey)
        _apiStatus.update { st ->
            st.copy(
                running = true,
                probes = st.probes.map { probe ->
                    if (probe.key in targets) probe.copy(status = ApiProbeStatus.CHECKING, detail = "检测中…", elapsedMs = 0)
                    else probe
                },
            )
        }
        viewModelScope.launch {
            // 四项并发，避免播放探针把首页/搜索的结果一起拖慢。
            val results = withContext(Dispatchers.IO) { targets.map { key -> async { key to runProbe(key) } }.awaitAll() }
            _apiStatus.update { st ->
                st.copy(running = false, probes = st.probes.map { probe -> results.firstOrNull { it.first == probe.key }?.second ?: probe })
            }
        }
    }

    private fun runProbe(key: String): ApiProbe {
        val label = when (key) {
            "home" -> "首页"
            "search" -> "搜索"
            "play" -> "播放"
            else -> "剧场"
        }
        val started = SystemClock.elapsedRealtime()
        return try {
            val detail = when (key) {
                "home" -> "返回 ${repository.home(1, ContentType.SHORT).items.size} 条内容"
                "search" -> "返回 ${repository.search("修仙", 1, ContentType.SHORT).items.size} 条结果"
                "play" -> {
                    val latest = library.history().maxByOrNull { it.updatedAt }
                    if (latest == null) {
                        return ApiProbe(key, label, ApiProbeStatus.UNKNOWN, "暂无观看记录，无法验证播放地址", 0L, System.currentTimeMillis())
                    }
                    val stream = getApplication<Application>().playbackStreamSource(repository.http)
                        .stream("${latest.series.id}:${latest.episodeId}", library.maxQuality)
                    "已获取播放地址 · ${stream.quality}"
                }
                else -> "返回 ${repository.probeTheater()} 个剧场条目"
            }
            ApiProbe(key, label, ApiProbeStatus.OK, detail, SystemClock.elapsedRealtime() - started, System.currentTimeMillis())
        } catch (problem: Exception) {
            val reason = if (!hasValidatedInternet()) "网络已断开"
            else (problem.message ?: problem.javaClass.simpleName).take(80)
            ApiProbe(key, label, ApiProbeStatus.FAILED, reason, SystemClock.elapsedRealtime() - started, System.currentTimeMillis())
        }
    }

    private fun hasValidatedInternet(): Boolean = runCatching {
        val cm = getApplication<Application>().getSystemService(ConnectivityManager::class.java)
            ?: return@runCatching false
        val network = cm.activeNetwork ?: return@runCatching false
        cm.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    }.getOrDefault(false)

    // ---- 检查更新 ----

    /**
     * 根据安装包名选择更新通道，防止测试版读取正式版更新清单。
     * 正式版保持原有 AppDownload 更新配置。
     */
    private fun createAppUpdateRepository(): AppUpdateRepository {
        return if (getApplication<Application>().packageName == AppUpdate.BETA_PACKAGE) {
            AppUpdateRepository(
                expectedPackageName = AppUpdate.BETA_PACKAGE,
                releaseRepository = AppUpdate.BETA_REPOSITORY,
                releaseTagPrefix = AppUpdate.BETA_TAG_PREFIX,
                latestManifestUrl = AppUpdate.BETA_LATEST_MANIFEST,
                apkFilePrefix = "HongguoTV-",
            )
        } else {
            AppUpdateRepository()
        }
    }

    fun openUpdateDialog() {
        _update.update { it.copy(visible = true, error = null, notice = null) }
        val current = _update.value
        if (current.phase == UpdatePhase.IDLE || (current.phase == UpdatePhase.ERROR && current.update == null)) checkUpdates()
    }

    fun dismissUpdateDialog() {
        // 下载中关闭只收起弹窗，不中断后台下载。
        _update.update { it.copy(visible = false) }
    }

    /** 启动后的一次静默检查：只有发现新版才弹窗，已是最新时完全不打扰。 */
    fun autoCheckUpdates() {
        if (_update.value.phase != UpdatePhase.IDLE || _update.value.visible) return
        _update.update { it.copy(phase = UpdatePhase.CHECKING, update = null, error = null, notice = null) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { createAppUpdateRepository().use { it.latest() } }
            }
            result.onSuccess { info ->
                val installed = BuildConfig.VERSION_CODE.toLong()
                if (info.newerThan(installed, Build.VERSION.SDK_INT)) {
                    _update.update { it.copy(update = info, phase = UpdatePhase.AVAILABLE, visible = true) }
                } else {
                    _update.update { it.copy(phase = UpdatePhase.IDLE) }
                }
            }.onFailure {
                _update.update { it.copy(phase = UpdatePhase.IDLE) }
            }
        }
    }

    fun checkUpdates() {
        val phase = _update.value.phase
        if (phase == UpdatePhase.CHECKING || phase == UpdatePhase.DOWNLOADING || phase == UpdatePhase.VERIFYING) return
        _update.update { it.copy(phase = UpdatePhase.CHECKING, update = null, error = null, notice = null, progress = 0, apkPath = null) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { createAppUpdateRepository().use { it.latest() } }
            }
            result.onSuccess { info ->
                val installed = BuildConfig.VERSION_CODE.toLong()
                val newer = info.newerThan(installed, Build.VERSION.SDK_INT)
                val tooNewSdk = !newer && info.versionCode > installed && info.minSdk > Build.VERSION.SDK_INT
                _update.update {
                    it.copy(
                        update = info,
                        phase = if (newer) UpdatePhase.AVAILABLE else UpdatePhase.UP_TO_DATE,
                        notice = if (tooNewSdk) "新版需要 Android API ${info.minSdk}，当前设备暂不支持" else null,
                    )
                }
            }.onFailure { problem ->
                _update.update {
                    it.copy(phase = UpdatePhase.ERROR, error = "检查更新失败：${problem.message ?: "网络不可用"}")
                }
            }
        }
    }

    fun downloadUpdate() {
        val info = _update.value.update ?: return
        if (_update.value.phase == UpdatePhase.DOWNLOADING || _update.value.phase == UpdatePhase.VERIFYING) return

        val generation = ++updateGeneration
        val previousJob = updateJob
        // Cancel the actual blocking OkHttp calls before asking the old coroutine to stop.
        activeUpdateRepository?.cancel()
        previousJob?.cancel()

        val app = getApplication<Application>()
        val dir = File(app.cacheDir, "updates").apply { mkdirs() }
        val target = File(dir, "HongGuoTV-${info.versionName}-${info.versionCode}.apk")
        _update.update { it.copy(phase = UpdatePhase.DOWNLOADING, progress = 0, speedBytesPerSecond = 0, error = null, notice = null, apkPath = null) }

        updateJob = viewModelScope.launch {
            // The previous receive() finally block deletes the shared .part file.
            // Wait for it to finish before the next task touches that file.
            previousJob?.join()
            if (generation != updateGeneration) return@launch

            val repo = createAppUpdateRepository()
            activeUpdateRepository = repo
            try {
                withContext(Dispatchers.IO) {
                    repo.download(
                        update = info,
                        file = target,
                        progress = { percent ->
                            if (generation == updateGeneration) {
                                _update.update { if (it.phase == UpdatePhase.DOWNLOADING) it.copy(progress = percent) else it }
                            }
                        },
                        mirrorIndex = _update.value.mirrorIndex,
                        sourceIndex = null,
                        speed = { bytesPerSecond ->
                            if (generation == updateGeneration) {
                                _update.update { if (it.phase == UpdatePhase.DOWNLOADING) it.copy(speedBytesPerSecond = bytesPerSecond) else it }
                            }
                        },
                    )
                }
                if (generation != updateGeneration) return@launch
                _update.update { it.copy(phase = UpdatePhase.VERIFYING) }
                withContext(Dispatchers.IO) { AppUpdateInstaller.validate(app, target, info) }
                if (generation != updateGeneration) return@launch
                _update.update {
                    it.copy(
                        phase = UpdatePhase.READY,
                        progress = 100,
                        speedBytesPerSecond = 0,
                        apkPath = target.absolutePath,
                        notice = "下载完成，已通过 SHA-256 与签名校验",
                    )
                }
            } catch (cancelled: CancellationException) {
                if (generation == updateGeneration) {
                    _update.update { it.copy(phase = UpdatePhase.AVAILABLE, progress = 0, speedBytesPerSecond = 0, notice = "下载已取消") }
                }
            } catch (problem: Exception) {
                if (generation == updateGeneration) {
                    _update.update {
                        it.copy(phase = UpdatePhase.ERROR, error = problem.message ?: "下载失败，请重试", progress = 0, speedBytesPerSecond = 0)
                    }
                }
            } finally {
                runCatching { repo.close() }
                if (activeUpdateRepository === repo) activeUpdateRepository = null
            }
        }
    }

    fun cancelUpdateDownload() {
        // Invalidate callbacks first; a late response from the cancelled task cannot
        // overwrite the state or progress of a subsequent download.
        updateGeneration++
        activeUpdateRepository?.cancel()
        updateJob?.cancel()
        // Keep the cancelled Job reference so a rapid retry can join it before
        // opening the same .part file. The next download replaces this reference.
        _update.update { it.copy(phase = UpdatePhase.AVAILABLE, progress = 0, speedBytesPerSecond = 0, notice = "下载已取消") }
    }

    fun setUpdateMirror(index: Int?) {
        _update.update { it.copy(mirrorIndex = index) }
    }

    /** 更新弹窗内的即时提示（安装授权、安装器异常），比底部 toast 更不容易被弹窗遮住。 */
    fun notifyUpdate(message: String) {
        _update.update { it.copy(notice = message) }
    }

    // ---------------------------------------------------------------- 手机验证码登录

    private var countdownJob: Job? = null

    fun switchLoginMode(mode: LoginMode) {
        if (_state.value.account.mode == mode) return
        _state.update { it.copy(account = it.account.copy(mode = mode, message = null, phoneError = null)) }
        // 切回扫码且还没有二维码时补一张，避免用户看到空卡片。
        if (mode == LoginMode.QR && _state.value.account.qrBitmap == null && !_state.value.account.qrLoading) {
            startQrLogin()
        }
    }

    fun setLoginPhone(value: String) {
        // 国内 11 位；国际区号放宽到 15 位（与脚本 formatPhone 的 5-15 位一致）。
        val max = if (_state.value.account.countryCode == "+86") 11 else 15
        val digits = value.filter { it.isDigit() }.take(max)
        _state.update { it.copy(account = it.account.copy(phone = digits, phoneError = null)) }
    }

    /** 从区号列表中选中指定区号；区号变化后号码清空，避免国内号被误当国际号。 */
    fun setCountryCode(code: String) {
        if (code !in COUNTRY_CODES) return
        if (_state.value.account.countryCode == code) return
        _state.update {
            it.copy(
                account = it.account.copy(
                    countryCode = code,
                    phone = "",
                    phoneError = null,
                ),
            )
        }
    }

    fun setLoginCode(value: String) {
        val digits = value.filter { it.isDigit() }.take(8)
        _state.update { it.copy(account = it.account.copy(code = digits, phoneError = null)) }
    }

    fun sendLoginCode() {
        val account = _state.value.account
        if (account.sending || account.countdown > 0) return
        if (!account.phoneValid) {
            val hint = if (account.countryCode == "+86") "请输入 11 位手机号" else "请输入 5-15 位手机号"
            _state.update { it.copy(account = it.account.copy(phoneError = hint)) }
            return
        }
        _state.update { it.copy(account = it.account.copy(sending = true, phoneError = null, message = null)) }
        viewModelScope.launch {
            // +86 传纯 11 位（脚本自动补 +86 并剥前缀）；其它区号传「+区号 号码」走国际通道。
            val number = if (account.countryCode == "+86") account.phone else "${account.countryCode} ${account.phone}"
            val result = withContext(Dispatchers.IO) { runCatching { jsAccount.sendPhoneCode(number) } }
            result.onSuccess { sent ->
                _state.update {
                    it.copy(
                        account = it.account.copy(
                            sending = false,
                            codeSent = true,
                            phoneMasked = sent.maskedMobile,
                            countdown = sent.retrySeconds.coerceIn(30, 600),
                            message = "验证码已发送",
                        ),
                    )
                }
                startCodeCountdown()
            }.onFailure { error ->
                _state.update {
                    it.copy(account = it.account.copy(sending = false, phoneError = error.message ?: "验证码发送失败，请重试"))
                }
            }
        }
    }

    private fun startCodeCountdown() {
        countdownJob?.cancel()
        countdownJob = viewModelScope.launch {
            while (_state.value.account.countdown > 0) {
                delay(1_000)
                _state.update { it.copy(account = it.account.copy(countdown = (it.account.countdown - 1).coerceAtLeast(0))) }
            }
        }
    }

    fun verifyLoginCode() {
        val account = _state.value.account
        if (account.verifying) return
        if (!account.codeValid) {
            _state.update { it.copy(account = it.account.copy(phoneError = "请输入收到的验证码")) }
            return
        }
        _state.update { it.copy(account = it.account.copy(verifying = true, phoneError = null, message = null)) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { jsAccount.verifyPhoneCode(account.code) } }
            result.onSuccess { credentials ->
                _state.update { it.copy(account = it.account.copy(verifying = false, code = "")) }
                finishLogin(credentials)
            }.onFailure { error ->
                _state.update {
                    it.copy(account = it.account.copy(verifying = false, phoneError = error.message ?: "登录失败，请重试"))
                }
            }
        }
    }

    /** 返回上一步改号码：清掉验证码与倒计时。 */
    fun resetLoginPhone() {
        countdownJob?.cancel()
        _state.update {
            it.copy(
                account = it.account.copy(
                    codeSent = false,
                    code = "",
                    countdown = 0,
                    phoneError = null,
                    phoneMasked = "",
                ),
            )
        }
    }

    fun startQrLogin() {
        if (_state.value.account.qrLoading) return
        _state.update { it.copy(account = it.account.copy(qrLoading = true, message = null, qrHint = "正在获取二维码…")) }
        accountPoll?.cancel()
        accountPoll = viewModelScope.launch {
            // 登录请求/解析全部走热更新脚本；app 只把扫码链接编码成图片。
            val qr = withContext(Dispatchers.IO) { runCatching { jsAccount.qr() } }
            qr.onSuccess { code ->
                val image = withContext(Dispatchers.Default) { qrPngBytes(code.qrUrl) }
                if (image == null) {
                    failLogin("二维码生成失败")
                    return@launch
                }
                _state.update {
                    it.copy(account = it.account.copy(qrBitmap = image, qrLoading = false, qrHint = "使用红果 App 扫码登录"))
                }
                val deadline = System.currentTimeMillis() + (code.expiresIn.coerceAtLeast(60) * 1000L)
                while (System.currentTimeMillis() < deadline) {
                    delay(2000)
                    val checked = withContext(Dispatchers.IO) { runCatching { jsAccount.poll() } }
                    if (checked.isSuccess && checked.getOrDefault(false)) {
                        val credentials = withContext(Dispatchers.IO) { runCatching { jsAccount.credentials() } }.getOrNull()
                        if (credentials != null) finishLogin(credentials) else failLogin("登录态获取失败")
                        return@launch
                    }
                    if (checked.isFailure) {
                        val message = checked.exceptionOrNull()?.message.orEmpty()
                        if (message.contains("过期")) {
                            _state.update { it.copy(account = it.account.copy(qrBitmap = null, qrHint = "二维码已过期，点按刷新")) }
                            return@launch
                        }
                    }
                }
                _state.update { it.copy(account = it.account.copy(qrBitmap = null, qrHint = "二维码已过期，点按刷新")) }
            }.onFailure { error ->
                failLogin(error.message ?: "二维码获取失败")
            }
        }
    }

    private fun finishLogin(credentials: com.hongguotv.core.AccountCredentials) {
        // 换账号：先清掉上一个账号的落盘缓存，避免冷启动误读到旧数据（accountKey 校验也会兜底）。
        clearCloudCacheDisk()
        accountPrefs.edit().putString("credentials", credentials.toJson()).apply()
        _state.update { it.copy(account = it.account.copy(signedIn = true, qrBitmap = null, busy = true, qrHint = "登录成功")) }
        viewModelScope.launch {
            // 与启动恢复一致：三项云端数据并发拉取，登录后的同步等待更短。
            val (profile, favorites, history) = coroutineScope {
                val profileDeferred = async(Dispatchers.IO) { runCatching { jsAccount.profile(credentials) }.getOrNull() }
                val favoritesDeferred = async(Dispatchers.IO) { runCatching { jsAccount.favorites(credentials) }.getOrNull() }
                val historyDeferred = async(Dispatchers.IO) { runCatching { jsAccount.history(credentials) }.getOrNull() }
                Triple(profileDeferred.await(), favoritesDeferred.await(), historyDeferred.await())
            }
            // 只在拿到真实资料时落盘：失败不写"红果用户"，免得把上次的头像/昵称缓存冲掉。
            if (profile != null) {
                accountPrefs.edit()
                    .putString("nickname", profile.nickname)
                    .putString("avatar", profile.avatarUrl)
                    .apply()
            }
            bindSyncAccount(profile?.id?.takeIf { it.isNotBlank() }
                ?: credentials.deviceId.ifBlank { credentials.cookie.take(32) })
            _state.update { current ->
                // 对齐冷启动恢复的兜底：profile 失败时保留上一份正确资料（state + 缓存），
                // 绝不用「红果用户」+空头像覆盖——那是「登录瞬间对、几秒后错」的直接元凶。
                // profile 成功但头像为空时也保留旧头像，昵称同理。
                val keepNickname = current.account.nickname
                val keepAvatar = current.account.avatar
                current.copy(
                    account = current.account.copy(
                        signedIn = true,
                        busy = false,
                        nickname = profile?.nickname?.takeIf { n -> n.isNotBlank() }
                            ?: keepNickname.ifBlank { "红果用户" },
                        avatar = profile?.avatarUrl?.takeIf { url -> url.isNotBlank() }
                            ?: keepAvatar,
                        cloudFavorites = favorites?.size ?: current.account.cloudFavorites,
                        cloudHistory = history?.size ?: current.account.cloudHistory,
                        // 云端缓存：登录即加载云端收藏/历史完整列表，供账号页展示。
                        cloudCacheFavorites = favorites?.map { fav -> fav.series } ?: current.account.cloudCacheFavorites,
                        cloudCacheHistory = history?.map { it.toMirrorProgress() } ?: current.account.cloudCacheHistory,
                        message = "登录成功，云端数据已同步",
                    ),
                )
            }
            // 拉取到最新收藏/历史即落盘；预约拉取成功会带着这三者一起再写一次。
            persistCloudCache()
            // 预约按开关决定去向：登录一律强制归关，此刻写云端缓存供账号页展示；
            // 不做"自动续同步"。用户手动开启同步时由 setSyncEnabled 触发 runSync。
            loadCloudReservations(force = true)
        }
    }

    private fun failLogin(message: String) {
        _state.update { it.copy(account = it.account.copy(qrLoading = false, busy = false, qrHint = message, message = message)) }
    }

    fun signOut() {
        accountPoll?.cancel()
        countdownJob?.cancel()
        viewModelScope.launch {
            withContext(Dispatchers.IO) { runCatching { jsAccount.signOut() } }
            accountPrefs.edit().clear().apply()
            syncStore.unbind() // 解绑命名空间；开关下次登录强制归关，墓碑按账号保留待下次同步推
            cloudReservationsJob?.cancel()
            cloudReservations = emptyList()
            _state.update { it.copy(account = AccountState(), library = it.library.copy(reservations = emptyList())) }
            toast("已退出账号")
        }
    }

    // ------------------------------------------------------------ 脚本热更新

    /**
     * 启动即检查，之后每 3 小时静默巡检一次。
     *
     * 检查与下载都在后台完成（只占网络，不占 JS 运行时）；新脚本通过四道校验后**立即切换**：
     * 重建脚本实例与两个门面、清掉取流缓存，后续请求立刻用新脚本。
     * 唯一的例外是播放中——取流和连播队列挂在旧脚本上，这时只做标记，
     * 用户一退回主界面就换上，不需要重启 App。
     */
    private fun startScriptAutoUpdate() {
        viewModelScope.launch {
            delay(SCRIPT_FIRST_DELAY_MS)
            // 引导页刚下载完的那次不再重复检查，否则启动路径会连发两轮清单竞速。
            val fresh = System.currentTimeMillis() - scriptUpdater.installedAt() < SCRIPT_FRESH_INSTALL_MS
            if (!fresh) runScriptCheck(force = true)
            while (true) {
                delay(SCRIPT_CHECK_INTERVAL_MS)
                runScriptCheck(force = false)
            }
        }
    }

    private suspend fun runScriptCheck(force: Boolean): ScriptUpdateOutcome {
        if (_scriptUpdate.value.checking) return ScriptUpdateOutcome.Skipped
        _scriptUpdate.update { it.copy(checking = true) }
        val outcome = scriptUpdater.check(force)
        _scriptUpdate.update {
            it.copy(
                checking = false,
                pendingVersion = scriptUpdater.pendingVersion(),
                checkedAt = scriptUpdater.lastCheckedAt(),
                installedAt = scriptUpdater.installedAt(),
                lastError = scriptUpdater.lastError().ifBlank { null },
            )
        }
        if (outcome is ScriptUpdateOutcome.Installed) {
            applyInstalledScript()
        }
        return outcome
    }

    /**
     * 手动检测脚本更新：设置页「接口版本」栏点击触发。
     * 结果临时显示在该栏后方，几秒后自动恢复成版本号；后台正在检查时不重复触发。
     */
    fun checkScriptUpdateManually() {
        viewModelScope.launch {
            val seq = _scriptUpdate.value.manualHintSeq + 1
            _scriptUpdate.update { it.copy(manualHint = "检查中…", manualHintSeq = seq) }
            val outcome = runScriptCheck(force = true)
            val hint = when (outcome) {
                ScriptUpdateOutcome.UpToDate -> "已是最新版本"
                is ScriptUpdateOutcome.Installed -> "已更新到新版本"
                is ScriptUpdateOutcome.Failed -> "检查失败：${outcome.message}"
                ScriptUpdateOutcome.Skipped -> null
            }
            // 后台已在检查时，清掉刚显示的「检查中…」，不抢占它的状态。
            if (hint == null) {
                _scriptUpdate.update { st ->
                    if (st.manualHintSeq == seq) st.copy(manualHint = null) else st
                }
                return@launch
            }
            _scriptUpdate.update { it.copy(manualHint = hint, manualHintSeq = seq) }
            delay(MANUAL_SCRIPT_HINT_MS)
            _scriptUpdate.update { st ->
                if (st.manualHintSeq == seq) st.copy(manualHint = null) else st
            }
        }
    }

    /** 新脚本已落盘：当前能切就立刻切，播放中则等退回主界面再切。 */
    private suspend fun applyInstalledScript() {
        if (playerVisible) {
            scriptSwitchPending = true
            return
        }
        // 首屏还在请求时稍等一下，避免在首页并发取数的中途重建运行时。
        withTimeoutOrNull(SCRIPT_SWITCH_WAIT_MS) {
            while (_state.value.home.loading) delay(150)
        }
        if (playerVisible) {
            scriptSwitchPending = true
            return
        }
        switchToInstalledScript()
    }

    /**
     * 就地切换到刚落盘的新脚本。
     *
     * [HongguoJsStore.reload] 会丢弃旧实例并清空播放地址缓存；重新 get 时走
     * 「在线版（含摘要校验）→ 上一版 → 内置」的既有降级链，所以这里不需要再做校验。
     * 重建失败时保留旧门面继续用，下一次取流会重新走降级链，不会把应用打死。
     */
    private suspend fun switchToInstalledScript() {
        if (scriptSwitching) return
        scriptSwitching = true
        try {
            performScriptSwitch()
        } finally {
            scriptSwitching = false
        }
    }

    private suspend fun performScriptSwitch() {
        val context = getApplication<Application>()
        val js = withContext(Dispatchers.IO) {
            runCatching {
                HongguoJsStore.reload()
                HongguoJsStore.get(context, repository.http)
            }.getOrNull()
        } ?: return
        scriptUpdater.clearPending()
        installScriptGateways(js)
        // 首页列表是旧脚本拉的，静默重拉一遍（已有数据时不会出骨架），
        // 免得新旧脚本的 ID / 分类对不上，点进详情才报错。
        loadHome()
    }

    /** 播放页可见性由路由驱动：播放中不切脚本，退出后补一次。 */
    fun setPlayerVisible(visible: Boolean) {
        playerVisible = visible
        if (!visible && scriptSwitchPending) {
            scriptSwitchPending = false
            viewModelScope.launch { switchToInstalledScript() }
        }
    }

    // ---------------------------------------------------------------- 定时关闭

    /**
     * 设置定时。分钟模式启动 1 秒 ticker 轮询；集数模式只靠播放器推进集数时回调 [onEpisodeEnded]。
     * 重复设置会覆盖旧定时。切剧/跨季连播不调用这里，所以定时器能跨剧存活。
     */
    fun setSleep(mode: SleepMode, value: Int, action: SleepAction) {
        when (mode) {
            SleepMode.MINUTES -> sleepTimer.afterMinutes(value)
            SleepMode.EPISODES -> sleepTimer.afterEpisodes(value)
            SleepMode.OFF -> { cancelSleep(); return }
        }
        val next = SleepTimerUiState(mode = mode, value = value, action = action, active = true)
        _sleepState.value = next.copy(
            summaryText = sleepSummaryText(next),
            countdownText = sleepCountdownText(next),
        )
        sleepJob?.cancel()
        if (mode == SleepMode.MINUTES) {
            sleepJob = viewModelScope.launch {
                while (sleepTimer.active) {
                    delay(1_000)
                    _sleepState.update { it.copy(countdownText = sleepCountdownText()) }
                    if (sleepTimer.poll()) { fireSleep(); break }
                }
            }
        }
        toast("定时已设置：${sleepSummaryText()}")
    }

    /** 切换计时方式时只改到点动作，不重置正在计的时。 */
    fun setSleepAction(action: SleepAction) {
        _sleepState.update {
            val changed = it.copy(action = action)
            changed.copy(summaryText = sleepSummaryText(changed))
        }
    }

    fun cancelSleep() {
        sleepJob?.cancel()
        sleepJob = null
        sleepTimer.cancel()
        _sleepState.value = SleepTimerUiState()
    }

    /** 播放器一集播完推进到下一集时调用：集数模式递减，到点则触发动作。 */
    fun onEpisodeEnded() {
        if (!sleepTimer.active || _sleepState.value.mode != SleepMode.EPISODES) return
        if (sleepTimer.episodeEnded()) fireSleep()
        else _sleepState.update { it.copy(countdownText = sleepCountdownText()) }
    }

    /** 面板底部/无障碍朗读的完整描述。 */
    private fun sleepSummaryText(s: SleepTimerUiState = _sleepState.value): String {
        return when (s.mode) {
            SleepMode.MINUTES -> "${s.value} 分钟后${if (s.action == SleepAction.EXIT) "退出应用" else "暂停播放"}"
            SleepMode.EPISODES -> "再播 ${s.value} 集 · ${if (s.action == SleepAction.EXIT) "退出应用" else "暂停播放"}"
            SleepMode.OFF -> ""
        }
    }

    /**
     * 右上角临界倒计时：只有进入最后阶段才返回文案，平时空串（不常驻）。
     * 分钟态剩余<=60s 逐秒「59 秒」到「0 秒」；集数态剩余<=3 集「3 集」到「1 集」。
     */
    private fun sleepCountdownText(s: SleepTimerUiState = _sleepState.value): String {
        return when (s.mode) {
            SleepMode.MINUTES -> sleepTimer.remainingMillis()?.let { ms ->
                if (ms <= 60_000) "${(ms + 999) / 1_000} 秒" else ""
            } ?: ""
            SleepMode.EPISODES -> {
                val left = sleepTimer.episodesLeft
                if (left in 1..3) "$left 集" else ""
            }
            SleepMode.OFF -> ""
        }
    }

    private fun fireSleep() {
        val action = _sleepState.value.action
        sleepJob?.cancel()
        sleepJob = null
        _sleepState.value = SleepTimerUiState()
        _sleepFire.tryEmit(action)
    }

    // ---------------------------------------------------------------- 提示

    fun toast(message: String) {
        _state.update { it.copy(toast = message, settingsRevision = it.settingsRevision + 1) }
    }

    private fun touchSettings() {
        _state.update { it.copy(settingsRevision = it.settingsRevision + 1) }
    }

    fun clearToast() {
        _state.update { it.copy(toast = null) }
    }

    override fun onCleared() {
        detailJob?.cancel()
        // ViewModel.onCleared() itself does not cancel viewModelScope; ViewModel.clear()
        // closes its registered scope after this callback returns. Cancel it here first so
        // active JS/OkHttp requests receive cancellation before global gateways are detached.
        viewModelScope.coroutineContext[Job]?.cancel()
        super.onCleared()
        castRevision++
        listOfNotNull(
            castJob, homeJob, homeDeferJob, theaterJob, rankingJob,
            theaterMoreJob, rankingMoreJob, searchJob, suggestJob,
            accountPoll, scriptBootstrapJob, updateJob, countdownJob, sleepJob,
        ).forEach { it.cancel() }
        castServer?.close()
        castServer = null

        // Do not leave process-global gateways pointing at a cleared ViewModel.
        // Identity checks protect a replacement ViewModel that has already installed new ones.
        if (JsContent.gateway === installedContentGateway) JsContent.gateway = null
        if (JsAccount.gateway === installedAccountGateway) JsAccount.gateway = null
        installedContentGateway = null
        installedAccountGateway = null

        // QuickJS runtimes are per-call and close in JsScriptRunner.finally. Release only
        // this ViewModel's cached facade; a newer session may already own the process store.
        installedJs?.let(HongguoJsStore::release)
        installedJs = null
        library.flush()
        library.close()
    }
}

/** 分页失败重试上限：网络连续失败三次才判定「到底」，避免一次抖动锁死列表。 */
private const val MAX_LOAD_MORE_RETRIES = 3

/** 引导页刚装完脚本的宽限期：这期间启动检查直接跳过。 */
private const val SCRIPT_FRESH_INSTALL_MS = 60_000L

/** 首次安装的脚本下载：自动重试次数与退避基数。 */
private const val SCRIPT_BOOTSTRAP_RETRIES = 2
private const val SCRIPT_BOOTSTRAP_RETRY_MS = 4_000L

/** 冷启动用缓存顶首屏时的兜底：用户一直停在首页，也要在 45 秒后静默补一次。 */
private const val HOME_DEFER_FALLBACK_MS = 45_000L
/** 回首页时距上次成功拉取超过 5 分钟才再拉，避免来回切页反复请求。 */
private const val HOME_STALE_MS = 5 * 60 * 1000L
/** 切走首页后稍等再补网络：让目标页的首屏请求先占用脚本运行时。 */
private const val HOME_BACKGROUND_REFRESH_DELAY_MS = 1_200L

/**
 * 演员作品每页条数：8 列 × 3 行。
 * 不能调小——官方上游默认只回 40 条，页大小太小时脚本会用不到 offset，
 * 每页都从第 0 条开始（实测 pageSize=8 时四页全是同一批 8 部）。
 */
private const val ACTOR_PAGE_SIZE = 24
private const val SOCIAL_PAGE_SIZE = 20

/**
 * 首页大海报的取数页：固定第 2 页。
 * 货架消费第 1 页（每页 6 部），第 2 页与之零重叠，大图不会和正下方的货架撞车。
 */
private const val HERO_PAGE = 2
/** 大海报总张数，与原来保持一致。 */
private const val HERO_TAKE = 6
/** 综合模式每个分类取几部：三类 × 2 部 = 6 部。 */
private const val HERO_MIXED_PER_TYPE = 2

/** 脚本热更新：首屏请求发出去之后再开始，清单只有几百字节，不会抢带宽。 */
private const val SCRIPT_FIRST_DELAY_MS = 1_500L
/** 使用中静默巡检：长时间开机的电视盒子也能拿到新脚本，全程不打断。 */
private const val SCRIPT_CHECK_INTERVAL_MS = 3 * 60 * 60 * 1000L
/** 手动检测后，检测结果在该栏停留多久再恢复成版本号。 */
private const val MANUAL_SCRIPT_HINT_MS = 2_500L
/** 新脚本就绪时等首屏收尾的上限；超时就直接切，不等首页。 */
private const val SCRIPT_SWITCH_WAIT_MS = 20_000L

/**
 * 启动播放候选：第 1 页只等 1 次运行时 + 网络即起播（约 2 部、都带分集）；
 * 第 2..N 页由 VM 后台补齐切剧池。单页常只有 2 条带分集的剧，故凑前几页到一屏。
 */
private const val STARTUP_FEED_PAGES = 5
private const val STARTUP_TARGET_CANDIDATES = 12
/** 首屏起播快照只取 2 部：够起播 + 1 部备选，其余由后台补齐，不占门控时间。 */
private const val STARTUP_FIRST_PAGE_TAKE = 2

/** 手机号区号循环列表：首项 +86 为默认，其余为常用国际区号。 */
private val COUNTRY_CODES = listOf("+86", "+852", "+886", "+1", "+44", "+81", "+82")
