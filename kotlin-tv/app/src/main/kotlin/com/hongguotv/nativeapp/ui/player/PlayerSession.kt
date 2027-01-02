// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui.player

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.runtime.getValue
import com.hongguotv.nativeapp.ui.mobile.findActivity
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ClippingMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.hongguotv.core.ContentRepository
import com.hongguotv.core.DanmakuLoader
import com.hongguotv.core.DanmakuPrefs
import com.hongguotv.core.RemoteVideo
import com.hongguotv.core.StreamInfo
import com.hongguotv.core.PlaybackQuality
import com.hongguotv.core.PlaybackResourceLedger
import com.hongguotv.core.Series
import com.hongguotv.core.WeakNetworkDetector
import com.hongguotv.core.WeakNetworkPolicy
import com.hongguotv.core.VideoFrameMode
import com.hongguotv.core.VideoRotation
import com.hongguotv.core.VideoRotation.Companion.next
import com.hongguotv.js.HongguoJsStreamSource
import com.hongguotv.js.JsFirstFrameGate
import com.hongguotv.js.JsRuntimePressure
import com.hongguotv.nativeapp.CrashReporter
import com.hongguotv.nativeapp.DanmakuCache
import com.hongguotv.nativeapp.DanmakuRenderer
import com.hongguotv.nativeapp.Library
import com.hongguotv.nativeapp.PlaybackExtras
import com.hongguotv.nativeapp.playbackStreamSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import java.util.IdentityHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

// Android 14 及以下仍会回调 RUNNING_CRITICAL；Android 14 起系统不再发送该级别。
// 保留其历史数值，避免引用 Android 15 已废弃的 SDK 常量。
private const val TRIM_MEMORY_RUNNING_CRITICAL_LEVEL = 15

/** 观看时长心跳周期：每 5 秒把真实观看秒数落一次账本。 */
private const val WATCH_TICK_MS = 5_000L

/**
 * 跨季连播到头时，下一季还没上线但可预约的提示载荷。
 * [seasonLabel] 是季名（如「第 2 季」），[reservationId] 是官方 subscribe_item.item_id。
 */
data class SeasonReserveHint(
    val series: Series,
    val seasonLabel: String,
    val reservationId: String,
)

/**
 * 一次播放会话：负责解析地址、准备加密数据源、驱动 ExoPlayer、记录进度。
 * 界面层只读这里的状态，所有网络与解密工作都在 IO 线程完成。
 *
 * 连播采用单播放器 playlist 预载（addMediaSource + PreloadConfiguration）：
 * 当前集播放期间后台解析并预载下一集，播完自动过渡，手动切集直接前进，全程只占一路解码器。
 */
/**
 * 速度格式化公共函数：入参 bit/s，转成字节/秒（÷8）后按 KB/s、MB/s 自动选单位，比 Mbps 直观。
 * 用 1024 进制；<1 KB/s 退到 B/s，避免小区流显示成 0 KB/s；≤0 显示「—」。
 * 播放页右上角常驻网速与调试面板共用，保证口径一致、单点维护。
 */
internal fun formatRate(bitsPerSec: Float): String {
    if (bitsPerSec <= 0f) return "—"
    val bytes = bitsPerSec / 8f
    return when {
        bytes >= 1_048_576f -> "%.2f MB/s".format(bytes / 1_048_576f)
        bytes >= 1024f -> "%.0f KB/s".format(bytes / 1024f)
        else -> "%.0f B/s".format(bytes)
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
/**
 * 首页视频流（第一层推荐放映 / 沉浸刷剧）「记入观看历史」的触发策略。
 * 手机与电视端第一层均实时读取该设置；第一层以外的播放（第二层点播）不受影响。
 *
 * - [ALL]：任意播放（开始起播即记）。
 * - [FIRST_EPISODE]：当前剧播完整整第一集才记。
 * - [FULLSCREEN]：仅当进入第二层全屏观看才记（视频流里不记）。
 * - [PLAY_5S]/[PLAY_10S]/[PLAY_20S]/[PLAY_30S]：当前剧累计播放达到该秒数才记。
 * - [LEGACY]：保持历史默认行为（放映刷剧只记播完的集），未注入策略时的兜底。
 */
enum class FeedHistoryPolicy(val key: String, val label: String, val summary: String) {
    ALL("all", "全部", "视频流里播放的短剧全部记入观看历史，划走也记"),
    FIRST_EPISODE("first_episode", "播完第一集", "视频流里完整看完第一集才记入历史"),
    FULLSCREEN("fullscreen", "进入全屏观看", "只在进入全屏播放页观看后才记入历史"),
    PLAY_5S("play_5s", "播放5秒", "视频流里单集播放满 5 秒即记入历史"),
    PLAY_10S("play_10s", "播放10秒", "视频流里单集播放满 10 秒即记入历史"),
    PLAY_20S("play_20s", "播放20秒", "视频流里单集播放满 20 秒即记入历史"),
    PLAY_30S("play_30s", "播放30秒", "视频流里单集播放满 30 秒即记入历史"),
    LEGACY("legacy", "", "");

    /** 对用户可见的选项（LEGACY 是内部兜底，不展示）。 */
    companion object {
        val userOptions: List<FeedHistoryPolicy> = listOf(
            ALL, FIRST_EPISODE, FULLSCREEN, PLAY_5S, PLAY_10S, PLAY_20S, PLAY_30S
        )

        fun fromKey(key: String?): FeedHistoryPolicy =
            userOptions.find { it.key == key } ?: LEGACY
    }
}

class PlayerSession(
    private val context: Context,
    private val repository: ContentRepository,
    private val library: Library,
    private val extras: PlaybackExtras,
    /**
     * 退出播放节点（暂停/切后台/播完/切集/离开）的进度上报回调；心跳不触发。
     * 本地进度已由 [save] 落盘，这里只做云端上行，避免每 5 秒心跳都起一个 JS Runtime。
     */
    private val onProgressReport: ((com.hongguotv.core.BackupProgress) -> Unit)? = null,
    /**
     * 焦点弹幕的评论来源：按当前集拉取普通评论文本（已按点赞降序由 VM 排好）。
     * 由 HongguoApp 注入 VM 实现；返回空列表表示本集不弹评论焦点（如 JS 脚本未实现该 action）。
     */
    private val loadCommentFocus: suspend (seriesId: String, vid: String) -> List<com.hongguotv.core.CommentFocusItem> = { _, _ -> emptyList() },
    initialSeries: Series,
    initialEpisodes: List<String>,
    initialIndex: Int,
    /** 进入播放器时的续播位置（详情页「继续第 N 集」带过来的毫秒数）。 */
    initialPositionMs: Long = 0L,
    /**
     * 是否处于「推荐放映」刷剧模式。放映时只把**播完整集**记入接着看/历史，
     * 划走的半集不写，避免每划过一部剧就污染列表；切剧时按本地历史进度续播。
     * 详情页/点播为 false，原有的看一半也写续播行为完全不变。
     */
    private val startupMode: Boolean = false,
    /**
     * 单画面视图模式：暗场 feed 只有一个 PlayerView，走轻量画面绑定，
     * 切剧由上层 settledPage 驱动，不绑定全屏画面层。播放页保持 false。
     */
    private val singleViewMode: Boolean = false,
    /**
     * 首页视频流历史策略的运行时读取器。手机与电视端第一层 session 均注入 VM/UI 状态读取，
     * 用户改设置后立即生效；第二层自建 session 不注入 → 默认 LEGACY，行为不变。
     */
    private val feedHistoryPolicyProvider: () -> FeedHistoryPolicy = { FeedHistoryPolicy.LEGACY },
    /**
     * 当前 session 是否正处在「第一层视频流」形态。进入第二层全屏播放页时，
     * 由 UI 置 false，使 FULLSCREEN 策略判定为「已进全屏」；返回第一层再置回 true。
     * 仅在 feedHistoryPolicy=FULLSCREEN 时参与判定，其余策略不影响。
     */
    var inVideoFlow: Boolean = true,
    /**
     * 当前集进入可播状态后触发的剧内批预热回调（对齐 MyDouyin 5 集 pending 池）：
     * 由 VM 注入，把当前集之后的 4 集一次交给官方 preloadVideos，并在手机端把前 3 集
     * 完整地址落进 90s StreamInfo 缓存，切集时直接命中、零脚本解析。
     */
    private val onEpisodeReady: ((seriesId: String, episodeIds: List<String>, index: Int) -> Unit)? = null,
    /**
     * 会话真正释放时的回调：让上层及时取消本会话触发的剧内批预热 IO，
     * 避免退出播放页后仍跑完剩余延迟与后台预取、和白名单/新会话抢 JS 闸门。
     */
    private val onRelease: (() -> Unit)? = null,
) : PlaybackCoordinator.Owner {
    // 跨季连播会在同一会话内把剧集整体换成下一季，因此 series/episodes 必须可观察，
    // 让 PlayerScreen 的季标题、集数、选集列表随之重组。
    var series by mutableStateOf(initialSeries)
        private set
    var episodes by mutableStateOf(initialEpisodes)
        private set
    var index by mutableIntStateOf(initialIndex.coerceIn(0, (episodes.size - 1).coerceAtLeast(0)))
        private set

    /**
     * JS 取流需要「剧集 ID:分集 ID」组合（与 adapter chapter.id 一致）；
     * series.id 形如 "hongguo:7690..."，拼上分集 ID 后由 HongguoJsStreamSource 解析。
     */
    private fun episodeKey(videoId: String): String = "${series.id}:$videoId"

    var player by mutableStateOf<ExoPlayer?>(null)
        private set
    /** 只保存当前主实例对应的监听器；每个 listener 捕获自己的 ExoPlayer。 */
    private var activeMainListener: Player.Listener? = null
    var playing by mutableStateOf(false)
        private set
    var buffering by mutableStateOf(true)
        private set
    var ready by mutableStateOf(false)
        private set
    /**
     * 当前剧/集的首帧是否已真正渲染（由 onRenderedFirstFrame 置位，切集/换剧时归零）。
     * 与 [ready] 的区别：ready 表示媒体已 READY，这里严格对应「屏幕上真的出画了」。
     * 每次 prepare 递增 generation 并归零，供首帧渲染的事件时序判断使用。
     */
    var firstFrameReady by mutableStateOf(false)
        private set
    /** 本会话是否曾出过首帧：首帧闸门只在冷起播第一集生效，连切不再重新挡后台预热。 */
    private var firstFrameEverRendered = false
    var firstFrameGeneration by mutableIntStateOf(0)
        private set
    /**
     * feed 画面层（[attachFeedSurface] / [detachFeedSurface]）是否已绑定 surface。
     * 仅用于首帧兜底：Media3 的 onRenderedFirstFrame 是单点易失事件，surface 重绑（进二级页返回）
     * 或弱网视频轨迟到时可能不补发；当播放器已 READY 且视频轨格式就绪、画面层也已绑定时，
     * 据此主动撤掉封面，避免「声音在播但永久停在首帧前的全屏海报」。
     */
    private var feedSurfaceAttached = false
    /** 当前真正持有 feed 画面的 PlayerView；旧页 onRelease 晚到时不误清新一轮绑定。 */
    private var feedSurfaceView: PlayerView? = null
    /**
     * 第一层切剧命中暖槽后晋升为主路的输出：暖槽已解出第 0 帧的 TextureView 继续承载
     * [player] 的视频输出（与第二层主备互换同构）。此时 [attachFeedSurface] 不把播放器
     * 改绑到 SurfaceView，避免抢走输出导致黑一帧；切走或进二级页时清空并迁回。
     */
    internal var feedPromotedOutput by mutableStateOf<FeedWarmupPool.PromotedWarmSlot?>(null)
        private set
    /**
     * READY/在播 开始计时的时刻（elapsedRealtime）：首帧兜底必须先观察到播放器确实进入
     * 可出画状态，再等一个渲染周期（[FEED_FIRST_FRAME_FALLBACK_MS]）才允许绕过
     * onRenderedFirstFrame。否则 READY 往往早于首帧真正提交到 surface，提前撤掉封面
     * 会露出 TextureView 上残留的上一轮画面（第一层切剧的「海报后闪上一集尾帧」）。
     * 每次 prepare 归零。
     */
    private var firstFrameSettleAt = 0L
    var position by mutableLongStateOf(0L)
        private set

    var duration by mutableLongStateOf(0L)
        private set

    /**
     * 每集观看进度（集号 → 0..1），供选集抽屉的进度环显示。
     * 由 [save]/切集时写入并落到本地持久化（[Library.saveEpisodeProgress]）；进入本剧时
     * 通过 [reloadEpisodeProgress] 从本地读回，因此从详情页/播放页任何入口进来，
     * 之前看过的集数都能显示进度，而不只是「本次进入后看过的集」。
     */
    val episodeProgress = mutableStateMapOf<Int, Float>()

    /**
     * 从本地持久化加载当前剧的每集进度到会话表。先清空，避免换剧/换季时把上一部剧的进度串进来。
     * 纯本地读取（[Library.episodeProgress] 走同步 prefs），不阻塞首帧；失败时保留空表即可。
     */
    private fun reloadEpisodeProgress() {
        episodeProgress.clear()
        runCatching { episodeProgress.putAll(library.episodeProgress(series.id)) }
    }

    var error by mutableStateOf<String?>(null)
        private set
    /** 跨季连播的短暂提示（如「《第二季》已上线，继续播放」），由 UI 层显示后自动消隐。 */
    var seasonNotice by mutableStateOf<String?>(null)
        private set

    /**
     * 跨季连播到头、但存在可预约的待上线下一季时发出的提示。
     * 与 [seasonNotice] 互斥：一个是「有下一季可播，已切过去」，一个是「下一季还没上线，可预约」。
     * UI 弹出可一键预约的提示卡，确定键提交预约、返回键关闭后调 [clearSeasonReservePrompt]。
     */
    var seasonReservePrompt by mutableStateOf<SeasonReserveHint?>(null)
        private set
    fun clearSeasonReservePrompt() { seasonReservePrompt = null }
    /** 自动降低分辨率尝试后仍是 1080p 的提示，由 UI 层显示后自动消隐。 */
    var downgradeNotice by mutableStateOf<String?>(null)
        private set
    /** 提示所属的集号：切集后若提示还没被消费就作废，避免串到下一集。 */
    var downgradeNoticeIndex: Int = -1
        private set
    fun clearDowngradeNotice() { downgradeNotice = null; downgradeNoticeIndex = -1 }

    /**
     * 自动连播推进集号的通知（单调递增计数，UI 层监听变化即可）。
     * 只在本集自然播完、由 session 自动进下一集时自增；手动切集/切剧不动。
     * 第一层选剧态据此自动进入第二层完整控制层。
     */
    var autoAdvancedNotice: Long by mutableLongStateOf(0L)
        private set
    private fun noticeAutoAdvanced() { autoAdvancedNotice++ }

    /**
     * 手动切集/切季通知（单调递增计数，第二层监听变化触发 VerticalPager 翻页动画）。
     * 与 [autoAdvancedNotice] 互斥：只由用户点选集、手势切集、切季触发，自动连播不增。
     */
    var manualSwitchNotice: Long by mutableLongStateOf(0L)
        private set

    private fun noticeManualSwitch() { manualSwitchNotice++ }

    /** 主播放器首帧优先缓冲档：切集先用小缓冲抢首帧，出画后切回主档。主备互换时跟随当前主实例切换。 */
    private var loadControl = FastStartLoadControl()

    /**
     * 第二层短剧页相邻集预渲染状态（由 MobileEpisodePager 开关驱动，TV/首页不启用）：
     * - [pagePlayers]：Pager 每页绑定的播放器（当前集=主播放器，相邻/预取集=预渲染槽），
     *   是 Compose 可观察的 SnapshotStateMap，槽位变化自动驱动对应页面重绑；
     * - [auxSlots]：单路按方向的预渲染备路 g，切集命中后主备互换，再按新方向备下一集；
     * - [sharePool]：离开的旧主暂停留存，回切直接 pull + resume（对齐官方 ShortPlayerSharePool）。
     */
    val pagePlayers = mutableStateMapOf<Int, ExoPlayer?>()
    /** 第二层各页实际的 PlayerView（由 [bindPageView] 登记），用于槽位轮转/换集时先解绑旧 surface。 */
    private val pageViews = HashMap<Int, PlayerView>()
    /**
     * 每个播放器实例是否已真正渲染过首帧（主路与预渲染槽共用）。
     * 第二层页面据此在首帧前显示暗色应用图标占位，首帧渲染后立即撤掉；保留上一帧的页面保持 true。
     */
    private val renderedFirstFrame = mutableStateMapOf<ExoPlayer, Boolean>()
    fun hasRenderedFirstFrame(player: ExoPlayer?): Boolean =
        player != null && renderedFirstFrame[player] == true

    /**
     * 每个 Pager 页面是否已经显示过画面（一旦显示过，PlayerView 的 keep_content_on_player_reset
     * 会在解绑/换播放器时保留最后一帧，页面不再是空的）。占位图标只在这里和当前绑定播放器
     * 都没出过帧时才显示，避免图标叠在保留帧/首帧上同时可见。
     */
    private val pageShownFrame = mutableStateMapOf<Int, Boolean>()
    fun pageHasFrame(page: Int): Boolean =
        pageShownFrame[page] == true || hasRenderedFirstFrame(pagePlayers[page])

    private fun markPageFrame(player: ExoPlayer?) {
        if (player == null || renderedFirstFrame[player] != true) return
        pageViews.forEach { (page, view) ->
            if (view.player === player) pageShownFrame[page] = true
        }
    }

    private fun isSwitchLoadingLabel(label: String): Boolean =
        label.startsWith("正在切换第") || label.startsWith("正在解析第") ||
            label.startsWith("正在切换清晰度") || label.startsWith("正在切换到 ") ||
            label.startsWith("当前网络较慢，正在切换") || label.startsWith("网络恢复中，正在切换")

    /**
     * 是否正处于「带切换文案、尚未出首帧」的切集/换清晰度重建中。
     * prepare 会把 firstFrameReady 置 false，手机端若只按 firstFrameReady 放行缓冲提示，
     * 会把整段换档黑屏期挡在提示之外；用这个标志给居中提示放行，同时让页内占位图标让位防叠字。
     */
    val switchOverlayActive: Boolean
        get() = !firstFrameReady && error == null && isSwitchLoadingLabel(loadingLabel)

    /**
     * 「正在切换第 N 集」只属于切集过程本身：首帧出画 / READY / 用户拉进度之后必须清掉，
     * 否则之后普通缓冲（例如 seek）会继续显示这条过期的切集文案。
     */
    private fun clearSwitchLoadingLabel() {
        if (isSwitchLoadingLabel(loadingLabel)) loadingLabel = ""
    }

    private fun firstFrameObserverFor(owner: ExoPlayer): Player.Listener = object : Player.Listener {
        override fun onPlayerError(playerError: PlaybackException) {
            if (released || owner === player) return
            val slot = auxSlots.firstOrNull { it.exo === owner } ?: return
            // 邻槽解码器初始化/解码失败：TV 端硬解并发吃紧时可能是槽位抢走主路解码器，
            // 立刻关闭本次会话的预渲染池并回收槽位，退回单播放器预载，绝不再反复重建去抢。
            val decoderFailure = playerError.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                playerError.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED ||
                playerError.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ||
                playerError.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES
            if (!isTvDevice() || !decoderFailure) return
            PlaybackDiagnostics.event("AUX_DISABLED", "aux decoder error on tv, disable aux pool", mapOf(
                "episodeIndex" to index,
                "targetIndex" to slot.episodeIndex,
                "errorCode" to playerError.errorCode,
            ))
            tvAuxSlotLimitCache = 0
            // 关掉第二层开关，后续 queueNextEpisode 才会走单播放器 playlist 预载，
            // 而不是把预载流转交回已禁用的邻集缓存；含会话级错误时不触发，避免随意跳集。
            auxPreloadEnabled = false
            clearAllAuxSlots()
            clearAuxPreparedCache()
            clearSharePool()
            refreshPagePlayers()
            if (ready && error == null) queueNextEpisode(index)
        }

        override fun onRenderedFirstFrame() {
            if (released) return
            renderedFirstFrame[owner] = true
            markPageFrame(owner)
            if (owner === player) {
                if (owner.currentMediaItem?.mediaId == episodes.getOrNull(index)) {
                    firstFrameSettleAt = 0L
                    firstFrameReady = true
                }
                clearSwitchLoadingLabel()
            } else {
                // 预渲染槽只保首帧：首帧一渲染立刻暂停，不继续拉流/解码/占带宽。
                PlaybackDiagnostics.event("AUX_FIRST_FRAME", "aux preloaded first frame rendered", mapOf(
                    "episodeIndex" to index,
                    "mediaId" to owner.currentMediaItem?.mediaId.orEmpty(),
                    "boundPage" to pageViews.entries.firstOrNull { it.value.player === owner }?.key,
                    "offscreen" to (auxSlots.firstOrNull { it.exo === owner }?.offscreenActive == true),
                ))
                runCatching { owner.playWhenReady = false }
                // 完全首帧、0 缓冲：出第 0 帧后立刻冻结该槽专属 LoadControl 并中止在途预读，
                // 不再发任何后续 Range 请求；晋升主路时 thaw()/resumeAhead() 再恢复边播边缓冲。
                auxSlots.firstOrNull { it.exo === owner }?.let { slot ->
                    runCatching { slot.loadControl.freeze() }
                    slot.remote?.let { runCatching { it.pauseAhead() } }
                }
                // 强弱网统一链式首帧池：一路出帧并冻结后立刻启动下一路，避免多路首块均分带宽导致谁都出不来。
                mainHandler.post { if (!released) ensureAuxAround(index) }
            }
        }

        // onRenderedFirstFrame 偶发丢失（日志里出现过 FEED_FIRST_FRAME_FALLBACK），
        // 主路真正进入 isPlaying 且视频轨已就绪时立刻按「已出画」处理，撤掉页面占位图标，
        // 避免首帧已经在播、暗色图标还压在上面形成重叠。
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (released || !isPlaying || owner !== player) return
            if (renderedFirstFrame[owner] == true) return
            if (owner.videoFormat == null) return
            renderedFirstFrame[owner] = true
            markPageFrame(owner)
            if (owner.currentMediaItem?.mediaId == episodes.getOrNull(index)) {
                firstFrameSettleAt = 0L
                firstFrameReady = true
            }
            clearSwitchLoadingLabel()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (released || playbackState != Player.STATE_READY) return
            // 回调丢失兜底：READY 且视频轨已就绪后仍没收到首帧回调，短暂宽限后撤掉占位图标。
            mainHandler.postDelayed({
                if (released || renderedFirstFrame[owner] == true) return@postDelayed
                if (owner.playbackState != Player.STATE_READY || owner.videoFormat == null) return@postDelayed
                renderedFirstFrame[owner] = true
                markPageFrame(owner)
                if (owner === player) {
                    if (owner.currentMediaItem?.mediaId == episodes.getOrNull(index)) {
                        firstFrameSettleAt = 0L
                        firstFrameReady = true
                    }
                } else {
                    // 兜底同样不能让槽位在首帧后继续静音空跑或继续拉流。
                    runCatching { owner.playWhenReady = false }
                    auxSlots.firstOrNull { it.exo === owner }?.let { slot ->
                        runCatching { slot.loadControl.freeze() }
                        slot.remote?.let { runCatching { it.pauseAhead() } }
                    }
                    mainHandler.post { if (!released) ensureAuxAround(index) }
                }
            }, PAGE_FIRST_FRAME_FALLBACK_MS)
        }
    }

    private var auxPreloadEnabled = false
    /** 5 路首帧预渲染池，按切集方向链式准备 +1/+2/+3/+4/-1 的第 0 帧。 */
    private val auxSlots = ArrayList<PreloadSlot>(AUX_SLOT_COUNT)
    /** 已播暂停实例池（key=episodeKey）：容量 [SHARE_POOL_MAX]，回切命中直接 resume。 */
    private val sharePool = LinkedHashMap<String, SharedMain>(SHARE_POOL_MAX)
    /** 最近一次切集方向：+1 向下集，-1 向上集；备路按方向取 E±1。 */
    private var auxDirection = 1
    /** 主路首帧前 300ms 的门控任务是否已排期，避免重复 postDelayed。 */
    private var firstFrameGatePosted = false
    /** 本会话在首帧闸门持有的令牌：只有它能解除自己的挂起，避免影响重叠的其它播放会话。 */
    private var firstFrameTicket: JsFirstFrameGate.Ticket? = null
    /** 本集 prepare 起始时刻（elapsedRealtime），用于官方同款首帧前 300ms 预渲染门控。 */
    private var mainPrepareAt = 0L
    /** 300ms 首帧门控只在会话首次冷起播生效一次；之后切集不再拖 300ms，否则连切备路永远追不上。 */
    private var auxColdGateUsed = false
    /** 离屏 SurfaceView 宿主：备路未被 Pager 页面承载时挂在窗口上，保证能真实渲染首帧。 */
    private var auxSurfaceHost: FrameLayout? = null

    /**
     * 错误归属，界面据此给不同的补救动作：
     * `decode` 解码/分辨率 → 兼容模式重试；`source` 取流与分段 → 重新获取地址；`other` 只重试。
     * 之前不区分，"片段不可用"也会显示「兼容模式重试」，而那条路复用同一条失效地址，点了必然再错。
     */
    var errorKind by mutableStateOf("")
        private set

    /** 当前错误是「地址/取流」类：界面显示「重新获取地址」。 */
    val sourceError: Boolean get() = errorKind == ERROR_KIND_SOURCE

    /** 当前错误是解码类：界面才提供「兼容模式重试」。 */
    val decodeError: Boolean get() = errorKind == ERROR_KIND_DECODE
    var qualityLabel by mutableStateOf("")
    /** 当前主路流取流时请求的档位；0 表示未知/离线合并流。用于预载/已播池回切时的档位校验。 */
    private var currentStreamRequestedQuality: Int = 0
        private set
    var speed by mutableFloatStateOf(library.playbackSpeed)
        private set
    var frameMode by mutableStateOf(library.frameMode)
        private set
    /** 画面旋转（会话级）：进入播放页读全局默认值，单击图标循环 +90°；切集保持，退出重进回到全局默认。 */
    var screenRotation by mutableStateOf(library.screenRotation)
        private set

    /**
     * 跨 0° 边界旋转时的播放器重建待办：
     * 0° 用 SurfaceView、非 0° 用 TextureView，两者不能热切，必须 release 旧 player、
     * 重建 view 后再建新 player 并 seek 回原进度。这里暂存恢复所需的进度/播放状态，
     * 由 [attachPlayerView] 在新 view 挂载后消费。非 0° 之间切换只改角度，不触发。
     */
    private var pendingRotationRebuild: Triple<Int, Long, Boolean>? = null
    /** 旋转重建后若原来处于暂停：attach 会无条件 playWhenReady=true，这里在首次起播时再按回去。 */
    private var rotationPauseAfterReady = false
    /**
     * 离页（切 tab / 切频道 / 关详情 / 主动暂停）后若异步取流还在跑，
     * attach / 起播里那句 playWhenReady=true 会把刚按下的暂停顶掉，
     * 造成「切到剧场等其它页面后后台偷偷起播」。pauseAndSave 置位，所有起播点
     * 经 [allowAutoPlay] 压制，直到用户主动 play() 清位。与 rotationPauseAfterReady 并列。
     */
    private var pauseAfterAsyncReady = false
    /** 异步准备完成后是否允许自动起播：离页挂起期间一律不自动起播。 */
    private fun allowAutoPlay(): Boolean = !pauseAfterAsyncReady
    var loadingLabel by mutableStateOf("正在解析播放地址")
        private set
    var danmakuEnabled by mutableStateOf(library.danmaku)
        private set
    var quality by mutableIntStateOf(library.maxQuality)
        private set

    /** 播放信息叠层：仅在设置开启时由界面读取。 */
    var videoWidth by mutableIntStateOf(0)
        private set
    var videoHeight by mutableIntStateOf(0)
        private set
    var videoBitrate by mutableIntStateOf(0)
        private set
    var videoFrameRate by mutableFloatStateOf(0f)
        private set
    /** 左上角入场胶囊用：当前集真实视频编码（如 H.264 / HEVC），首帧时取 videoFormat。 */
    var videoCodec by mutableStateOf("")
        private set
    /** 左上角入场胶囊用：当前集真实音频编码（如 AAC）。 */
    var audioCodec by mutableStateOf("")
        private set
    /** 左上角入场胶囊用：当前集色彩（SDR / HDR10 / HLG）。 */
    var hdrLabel by mutableStateOf("SDR")
        private set
    /** 左上角入场胶囊第二排：视频位深（8 / 10 / 12），取不到为 0。 */
    var videoBitDepth by mutableIntStateOf(0)
        private set
    /** 左上角入场胶囊第二排：音频声道数（2 → 2.0），取不到为 0。 */
    var audioChannels by mutableIntStateOf(0)
        private set
    var networkMbps by mutableFloatStateOf(0f)
        private set

    /** 把 Media3 的 mime/codecs 归一成胶囊上的友好名（H.264 / AAC），不暴露 avc1 这类原始串。 */
    private fun prettyCodec(mime: String?, codecs: String?): String {
        val raw = ((mime ?: "") + " " + (codecs ?: "")).lowercase()
        return when {
            "av01" in raw -> "AV1"
            "hevc" in raw || "hvc1" in raw || "h265" in raw -> "H.265"
            "avc" in raw || "h264" in raw -> "H.264"
            "vp09" in raw || "vp9" in raw -> "VP9"
            "mp4a" in raw || "aac" in raw -> "AAC"
            "opus" in raw -> "Opus"
            "ac3" in raw -> "AC-3"
            else -> (codecs?.takeIf { it.isNotBlank() }?.take(12))
                ?: mime?.substringAfter('/')?.take(12) ?: ""
        }
    }

    var danmakuLoaded by mutableIntStateOf(0)
        private set

    /** 调试模式快照：仅在播放信息切到「调试模式」时由心跳生成，界面只读。 */
    var debugInfo by mutableStateOf(PlaybackDebugInfo())
        private set

    // 缓存弹幕数据源：命中本地整集缓存时零网络零 JS 返回，未命中走 JS 并回填。
    private val danmakuSource = DanmakuCache.source(context)
    private var danmakuView: DanmakuRenderer? = null
    private var danmakuLoader: DanmakuLoader? = null
    /** 合并弹幕（10 秒内相同文本合并并显示 ×N）；镜像成 Compose state，切换后立刻下发给渲染器重排。 */
    var danmakuMergeRepeat by mutableStateOf(library.danmakuMergeRepeat)
        private set
    /** 当前绑定的「集 + 时长」，避免同一集被 READY/刷新重复重建 loader。 */
    private var danmakuKey = ""

    /** 单实例 playlist 预载：已解析好、等待接管或已追加进队列的下一集。 */
    private var queuedIndex = -1
    private var queuedStream: PreparedStream? = null
    /** 下一集是否已追加到 ExoPlayer playlist；autoNext 关闭时只缓存流，不允许播放器自动跳集。 */
    private var queuedAppended = false
    /** 取流仍在进行的目标集；STATE_READY/重新缓冲回调重复到达时不得取消并重开同一预载。 */
    private var queuePreparingIndex = -1
    private var queueJob: Job? = null
    /** 下一集在途预载的结果：用户抢先点下一集时，prepare 直接等待并接管它，不取消重解析。 */
    private var queueInFlight: CompletableDeferred<PreparedStream>? = null
    /** 单实例预载的 IO 取消令牌，避免旧清晰度/旧目标的结果迟到写入队列。 */
    private var queueGeneration = 0
    /** 剧内 5 集批预热去重键（剧 + 集 + 季），避免同一集反复缓冲恢复时重复起批。 */
    private var upcomingWarmKey = ""

    /** 上一集预载：单播放器 playlist 只能向后追加，上一集以独立 PreparedStream 缓存供快速上切。 */
    private var previousPrepared: PreparedStream? = null
    private var previousPreparingIndex = -1
    private var previousJob: Job? = null
    private var previousGeneration = 0

    /**
     * [greenDowngraded] 记录这一路流在取流阶段是否触发过绿屏降档。
     * 预载流切上来成为当前集时，靠它把「本集降过档」恢复到全局标志，供调试面板显示。
     */
    private data class PreparedStream(
        val video: RemoteVideo,
        val quality: String,
        val greenDowngraded: Boolean = false,
        /** 解析并签发地址的时刻；超过 [PREPARED_STREAM_TTL_MS] 后命中即丢弃重解析，避免签名过期。 */
        val issuedAtElapsedMs: Long = SystemClock.elapsedRealtime(),
        /** 取流时请求的档位；0=不限（离线/合并流）。用于晋升前校验是否仍符合当前期望档位。 */
        val requestedQuality: Int = 0,
    )

    /** 预载流是否仍在签发有效期内。 */
    private fun isStreamFresh(prepared: PreparedStream): Boolean =
        SystemClock.elapsedRealtime() - prepared.issuedAtElapsedMs <= PREPARED_STREAM_TTL_MS

    /**
     * 第二层相邻集预渲染槽（对齐官方红果 PlayerHandlerExt 的 f/g 主备与 ShortPlayerSharePool
     * 语义）：每槽常驻一个独立 ExoPlayer（静音、暂停、只预渲染到首帧并绑定在 Pager 邻页上）。
     * 切到相邻集时与主播放器互换角色：晋升的槽变主并直接起播，旧主路（含缓冲/进度）降为回退槽，
     * 另一侧槽复用去准备再下一个邻集——上下集往返都瞬时出画、不再重新解析与缓冲。
     */
    private class PreloadSlot(
        val exo: ExoPlayer,
        val loadControl: FastStartLoadControl,
        /** 未绑定到 Pager 页面时使用的离屏 SurfaceView；挂在 decorView 上，保证能真实渲染首帧。 */
        val offscreenView: SurfaceView? = null,
    ) {
        var episodeIndex: Int = -1
        var episodeId: String = ""
        var remote: RemoteVideo? = null
        var qualityLabel: String = ""
        var greenDowngraded: Boolean = false
        /** 槽位内这条流取流时请求的档位；切换清晰度/弱网档位后与当前期望不一致的槽必须作废重备。 */
        var requestedQuality: Int = 0
        var failed: Boolean = false
        /** 槽位所挂流的签发时刻，超 [PREPARED_STREAM_TTL_MS] 的冻结槽只清流重备、不重建播放器。 */
        var issuedAtElapsedMs: Long = 0L
        var generation: Int = 0
        var job: Job? = null
        /** 当前视频输出是否正绑在离屏 SurfaceView 上（页面绑定时为 false）。 */
        var offscreenActive: Boolean = false
        /** 槽位所挂流是否仍在签发有效期内。 */
        fun isFresh(): Boolean = issuedAtElapsedMs == 0L ||
            SystemClock.elapsedRealtime() - issuedAtElapsedMs <= PREPARED_STREAM_TTL_MS
    }

    /** 已播暂停实例（对齐官方 ShortPlayerSharePool 的 s35/c）：保留解码器与缓冲，回切 pull + resume。 */
    private class SharedMain(
        val exo: ExoPlayer,
        val loadControl: FastStartLoadControl,
        val remote: RemoteVideo,
        val episodeIndex: Int,
        val qualityLabel: String,
        val greenDowngraded: Boolean,
        /** 该实例挂载的流取流时请求的档位；弱网档位/清晰度变化后不能再按旧档位回切。 */
        val requestedQuality: Int = 0,
    )

    /**
     * 邻集预解析缓存（借鉴 MyDouyin 的 prefetched session 缓存）：
     * 提前把 index±1 之外更远的集也解析并预热首块字节，连续快速切集时槽位直接接管、不现解析。
     * 所有权一次性移交（取出即从缓存移除），避免同一 RemoteVideo 被主路与槽位同时使用。
     */
    private class CachedPrepared(
        val index: Int,
        val prepared: PreparedStream,
        val atElapsedMs: Long,
    )

    /** 单飞中的深度预取解析任务：同一集只解析一次，槽位/主路切过去时可直接等它完成。 */
    private class PrefetchFlight(val index: Int, val job: Job)

    private val auxPreparedCacheLock = Any()
    private val auxPreparedCache = LinkedHashMap<String, CachedPrepared>(8, 0.75f, true)
    private val auxPrefetchJobs = HashMap<String, PrefetchFlight>()
    private var auxLookaheadJob: Job? = null
    private var auxCacheGeneration = 0
    /** 延迟启动主路后台预读的待执行任务：连续快切时不先把 8~16MB 预读拉起来抢邻集首块带宽。 */
    private var pendingWidenAhead: Runnable? = null
    /** 首帧后延迟切回稳态大缓冲（15s/30s）的待执行任务：快切期间只留在轻缓冲档。 */
    private var pendingSteadyBuffer: Runnable? = null

    /**
     * 协程被取消时立刻关闭正在准备/下载的流。
     * 协程 cancel 打断不了 `withContext(Dispatchers.IO)` 里的阻塞 Range 下载：
     * 不主动 close 的话，已经切走/作废的那一集首块会继续下到 512KB，
     * 弱网下和新集的请求对半分带宽（日志里被取消的 34 集仍下了 19.5s）。
     */
    @OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)
    private fun Job?.abortRemoteOnCancel(slot: AtomicReference<RemoteVideo?>) {
        if (this == null) return
        invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
            if (cause != null) slot.get()?.let { closeRemote(it) }
        }
    }

    /**
     * 预载流的后台预读窗口：按当前正在播的码率估算「目标秒数」需要的字节，
     * 低码率保底 8MB、高码率封顶 16MB。同剧同档，当前集码率可代表下一集。
     */
    private fun preloadAheadBytes(): Long {
        val bps = videoBitrate.toLong()
        val byTime = if (bps > 0) bps / 8L * PRELOAD_AHEAD_SECONDS else 0L
        return byTime.coerceIn(PRELOAD_AHEAD_MIN_BYTES, PRELOAD_AHEAD_MAX_BYTES)
    }

    /** Closes a partially prepared stream if parsing or preparation fails. */
    private fun createPreparedStream(
        client: OkHttpClient,
        episodeId: String,
        notifyOnFallback: Boolean = true,
        /**
         * 本路流的取流档位。换集/预载/重新取流必须显式传本轮目标档位（[desiredQuality] 或
         * 本轮捕获的目标档位），避免回退到 [effectiveQuality] 时继承上一集的 qualityOverride。
         * 仅在未显式传值时回退到当前集策略（用户设定 + 本集临时降档 + 弱网上限）。
         * 绿屏是片源问题，降档只在这一路流内部生效，绝不写全局，以免传染下一集。
         */
        qualityHint: Int? = null,
        /** 是否允许绿屏前移检测；一路流内只降一次，递归重取低档时传 false。默认所有流程都检测。 */
        allowGreenDowngrade: Boolean = true,
        /** 是否为主播放流程：仅主流程登记本集降档状态（供兜底提示 / debug 用）；预载流局部降档，不写全局。 */
        primaryPlayback: Boolean = false,
        /** 播放中途失效的地址；非空时脚本强制刷新签名缓存、换线重取。仅重取流程传入。 */
        avoidUrl: String? = null,
        /** 后台预读窗口字节数；仅预载流关心，主播放流用默认值即可（其预读由 exo 播放驱动）。 */
        aheadBytes: Long = PRELOAD_AHEAD_DEFAULT_BYTES,
        /** 首块短读上限；邻槽/深集预取只需要首帧，传更小的值可显著缩短弱网首块耗时。 */
        firstChunkBytes: Int? = null,
        /** 协程取消检查：阻塞下载无法被协程取消打断，解析/准备前后各查一次，取消即关流放弃。 */
        cancelCheck: () -> Boolean = { false },
        /** RemoteVideo 创建即回调，供调用方在协程被取消时立即 close，打断在途的阻塞 IO。 */
        onVideoCreated: (RemoteVideo) -> Unit = {},
        /**
         * 仅当前主播放取流传入的慢首块证据归属（剧/集/集号 + 尝试代际）。
         * 后台预载、邻集预载、上一集预载一律保持 null，不得修改当前播放集的慢首块证据。
         */
        slowEvidence: SlowFirstChunkEvidence? = null,
    ): PreparedStream {
        val startedAt = SystemClock.elapsedRealtime()
        val requestedQuality = qualityHint ?: effectiveQuality
        if (episodeId.startsWith(com.hongguotv.nativeapp.ui.data.OFFLINE_MISSING_PREFIX)) {
            throw java.io.IOException("该集尚未缓存，当前无法离线播放")
        }
        val downloadManager = com.hongguotv.nativeapp.ui.data.MobileDownloadManager.get(context)

        // 离线优先：该集已缓存到本地明文 MP4 时，直接从文件起播，完全不联网、不取流、不解密。
        // 缓存时写入的就是 readInto 产出的明文，因此这里 key=null、无需 OOIUa 校验。
        val localCached = downloadManager.localPath(series.id, episodeId)
        if (localCached != null) {
            val localInfo = StreamInfo(
                url = if (localCached.startsWith("content://")) localCached else "file://$localCached",
                key = null, quality = "离线缓存", mimeType = MimeTypes.VIDEO_MP4,
            )
            // content://（MediaStore）已由 localPath 验证可读，直接由 ContentDataSource 读取；
            // 不再用 File(content://...) 去解析，避免公共下载目录缓存被误判失效。
            if (localCached.startsWith("content://")) {
                PlaybackDiagnostics.event("STREAM_OFFLINE_HIT", "play from local content uri", mapOf(
                    "episodeId" to episodeId, "path" to localCached,
                ))
                val contentVideo = RemoteVideo(client, localInfo).also(::trackRemoteResource)
                return PreparedStream(contentVideo, localInfo.quality)
            }
            val localVideo = RemoteVideo(client, localInfo, localFile = java.io.File(localCached))
                .also(::trackRemoteResource)
            return try {
                localVideo.prepare()
                PlaybackDiagnostics.event("STREAM_OFFLINE_HIT", "play from local cache", mapOf(
                    "episodeId" to episodeId, "path" to localCached,
                ))
                PreparedStream(localVideo, localInfo.quality)
            } catch (failure: Throwable) {
                // 本地文件损坏/被删：关掉后回落到正常联网取流。
                closeRemote(localVideo)
                PlaybackDiagnostics.event("STREAM_OFFLINE_FALLBACK", failure.toString(), mapOf("episodeId" to episodeId))
                downloadManager.removeByPath(localCached, deleteFile = true)
                createPreparedStream(
                    client = client, episodeId = episodeId, notifyOnFallback = notifyOnFallback,
                    qualityHint = qualityHint, allowGreenDowngrade = allowGreenDowngrade,
                    primaryPlayback = primaryPlayback, avoidUrl = avoidUrl, aheadBytes = aheadBytes,
                    firstChunkBytes = firstChunkBytes, cancelCheck = cancelCheck,
                    onVideoCreated = onVideoCreated, slowEvidence = slowEvidence,
                )
            }
        }

        // 原分集已删除（或本集来自合并产物）：命中合并文件内该集的切片，交给 episodeSource 裁剪。
        val merged = downloadManager.mergedSegmentFor(series.id, episodeId)
        if (merged != null) {
            val url = if (merged.path.startsWith("content://")) merged.path else "file://${merged.path}"
            val localInfo = StreamInfo(
                url = url, key = null, quality = merged.qualityLabel, mimeType = MimeTypes.VIDEO_MP4,
            )
            // 本地切片由 MediaSource + ContentDataSource/FileDataSource 直接读取，这里只做轻量占位。
            val mergedVideo = RemoteVideo(client, localInfo).also(::trackRemoteResource)
            PlaybackDiagnostics.event("STREAM_MERGED_HIT", "play from merged segment", mapOf(
                "episodeId" to episodeId, "path" to merged.path,
                "startUs" to merged.startUs, "endUs" to merged.endUs,
            ))
            return PreparedStream(mergedVideo, merged.qualityLabel)
        }

        PlaybackDiagnostics.event("STREAM_RESOLVE_BEGIN", "resolve stream", mapOf(
            "episodeId" to episodeId, "quality" to requestedQuality,
            "notifyFallback" to notifyOnFallback,
        ))
        val info = try {
            context.playbackStreamSource(client, notifyOnFallback = notifyOnFallback)
                .stream(episodeKey(episodeId), requestedQuality, avoidUrl)
        } catch (failure: Throwable) {
            PlaybackDiagnostics.event("STREAM_RESOLVE_FAILED", failure.toString(), mapOf(
                "episodeId" to episodeId, "elapsedMs" to (SystemClock.elapsedRealtime() - startedAt),
                "failureType" to failure.javaClass.name,
            ))
            throw failure
        }
        val video = if (isTvDevice()) {
            // TV 端恢复正式版取流：512KB 整块首块与后续块，无 64KB 小块续取（远端同款行为）。
            RemoteVideo(
                client, info,
                firstChunkBytes = firstChunkBytes ?: 512 * 1024,
                earlyChunkBytes = 512 * 1024,
                aheadBytes = aheadBytes,
            )
        } else {
            RemoteVideo(
                client, info,
                firstChunkBytes = firstChunkBytes ?: mainFirstChunkBytes(),
                aheadBytes = aheadBytes,
            )
        }.also(::trackRemoteResource)
        onVideoCreated(video)
        if (cancelCheck()) {
            closeRemote(video)
            throw java.util.concurrent.CancellationException("预取已取消")
        }
        return try {
            PlaybackDiagnostics.event("STREAM_RESOLVED", "stream address resolved", mapOf(
                "episodeId" to episodeId, "quality" to info.quality,
                "resolveElapsedMs" to (SystemClock.elapsedRealtime() - startedAt),
            ))
            val prepareStartedAt = SystemClock.elapsedRealtime()
            video.prepare()
            if (cancelCheck()) {
                closeRemote(video)
                throw java.util.concurrent.CancellationException("预取已取消")
            }
            val prepareElapsed = SystemClock.elapsedRealtime() - prepareStartedAt
            // 只有当前有效的主播放流可以更新当前集慢首块证据：后台预载无凭据，
            // 旧集/旧一轮主播放流迟到完成时凭据已失效，均由归属校验拒绝。
            if (prepareElapsed > AUX_SLOW_FIRST_CHUNK_MS && primaryPlayback) {
                weakNetEpisodeReset.recordPrimarySlowChunk(slowEvidence, SystemClock.elapsedRealtime())
            }
            PlaybackDiagnostics.event("STREAM_PREPARED", "RemoteVideo prepared", mapOf(
                "episodeId" to episodeId, "quality" to info.quality,
                "totalElapsedMs" to (SystemClock.elapsedRealtime() - startedAt),
            ))
            // 绿屏风险前移检测：每一路流都做（主播放 + 预载），每集独立判断，
            // 命中才降档；绿块从未渲染，比 STATE_READY 兜底更早，且不走播放器重建。
            if (allowGreenDowngrade && library.autoDowngradeNonAligned) {
                val (w, h) = video.videoSize
                val next = greenDowngradeTarget(w, h, requestedQuality)
                if (next != null) {
                    // 仅主播放流程登记全局标志，供本集 STATE_READY 兜底与 debug 显示用；
                    // 预载流程只局部降档，绝不写全局，避免污染正在播放的集。
                    // 降档只改这一路流的 qualityHint，不写 qualityOverride：
                    // 下一集用回自己的基准清晰度，做到每集独立判断。
                    if (primaryPlayback) {
                        // 绿屏降档只登记绿屏自己的标志；绝不碰解码器降档的 autoDowngraded。
                        // autoDowngraded 是解码器降档的专用锁（downgradeFor 拦截、软解判断），
                        // 一旦被绿屏降档占用，后续真正的解码错误会跳过降档阶梯直接进软解。
                        nonAlignedDowngraded = true
                    }
                    PlaybackDiagnostics.event("NONALIGNED_DOWNGRADE_EARLY", "pre-play tkhd green-screen risk, auto downgrade", mapOf(
                        "size" to "${w}x${h}", "fromQuality" to requestedQuality.toString(),
                        "toQuality" to next.toString(), "episodeId" to episodeId,
                    ))
                    closeRemote(video)
                    // 局部递归重取：只靠 qualityHint 传低档，绝不污染全局档位。
                    return createPreparedStream(
                        client, episodeId, notifyOnFallback,
                        qualityHint = next, allowGreenDowngrade = false,
                        primaryPlayback = primaryPlayback, avoidUrl = avoidUrl,
                        aheadBytes = aheadBytes, firstChunkBytes = firstChunkBytes,
                        cancelCheck = cancelCheck, onVideoCreated = onVideoCreated,
                        slowEvidence = slowEvidence,
                    ).copy(
                        greenDowngraded = true,
                        // 绿屏降档只对这条流生效，记录原始期望档位，避免晋升校验把它误判成旧档位预载。
                        requestedQuality = requestedQuality,
                    )
                }
            }
            PreparedStream(video, info.quality, requestedQuality = requestedQuality)
        } catch (failure: Throwable) {
            PlaybackDiagnostics.event("STREAM_PREPARE_FAILED", failure.toString(), mapOf(
                "episodeId" to episodeId, "elapsedMs" to (SystemClock.elapsedRealtime() - startedAt),
                "failureType" to failure.javaClass.name,
            ))
            closeRemote(video)
            throw failure
        }
    }

    /** 1080p 档长边非 8 倍数对齐 → 部分电视硬解驱动顶部绿块并卡死。判据来自真值验证。 */
    private fun isGreenRisk(width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        val longSide = maxOf(width, height)
        return longSide in 1900..2000 && longSide % 8 != 0
    }

    /** 命中绿屏风险且当前档位还能下降时，返回目标低档；否则 null。 */
    private fun greenDowngradeTarget(width: Int, height: Int, quality: Int): Int? {
        if (!isGreenRisk(width, height)) return null
        return when (quality) {
            PlaybackQuality.AUTO_HIGH, PlaybackQuality.AUTO_COMPAT, 1080 -> 720
            else -> null
        }
    }

    /**
     * 解码器报「不支持该分辨率」时的一次性降档：不改用户的清晰度设置，
     * 只对当前这一集生效，切集/用户手动改清晰度都会清掉。
     */
    @Volatile private var qualityOverride: Int? = null
    @Volatile private var autoDowngraded = false

    /**
     * 本集是否已因「长边非 8 倍数对齐」自动降过档。
     * 判据真值 100% 命中：1080p 档长边被 8 整除（1920）不绿，非 8 对齐（1922/1924）在部分设备上顶部绿块并卡死。
     * 降档后若取流层仍返回同一分辨率（低档全是 BYTEVC2 被脚本过滤），靠此标志避免无限重建。
     */
    @Volatile private var nonAlignedDowngraded = false

    /**
     * 硬解在某段码流上崩溃后的最后一档：换软解重建播放器。
     * 有些电视盒子（尤其 Amlogic/老 MTK）的硬解驱动遇到非标 SPS/PPS 或大 B 帧会直接报
     * DECODING_FAILED，降清晰度若拿到的还是同一路编码就完全无效，只有软解能过。
     */
    private var softwareDecoderForced = false

    /**
     * 真正在跑的解码器：由 Media3 的解码器初始化回调写入，不是从设置里推断。
     * 硬解崩了切软解时，面板上要能看到「换成了哪一颗」，否则「解码模式：软解」只是一句口号。
     */
    private var videoDecoderName = ""
    private var audioDecoderName = ""
    private var videoDecoderInitMs = -1L
    // Media3 没有 ExoPlayer.totalDroppedFrames；丢帧由 AnalyticsListener.onDroppedVideoFrames
    // 以增量回调，这里累加成会话总数，换播放器实例时清零。
    private var droppedVideoFrames = 0L
    private var decoderWatch: Pair<ExoPlayer, AnalyticsListener>? = null

    // ---- 画面停滞看门狗（治「播一会儿后画面冻结、声音/进度继续、不切集」）----
    // 每帧回调只写一个 Long 时间戳（零对象分配）；判断与自愈都放到 400ms 心跳里做。
    /** 当前主播放器最后一帧即将渲染的时刻（elapsedRealtime）；0 表示尚未收到任何帧。 */
    @Volatile private var lastVideoFrameAtMs = 0L
    /** 已经挂在播放器上的帧元数据监听器，换实例时随 decoderWatch 一起摘除。 */
    private var frameStallListener: androidx.media3.exoplayer.video.VideoFrameMetadataListener? = null
    /** 连续判定停滞的心跳次数：避免偶发抖动误伤，需连续多次才触发自愈。 */
    private var frameStallHits = 0
    /** 本轮停滞是否已做过一次 seek 自愈；true 时再次停滞将降级重建而非反复 seek。 */
    private var frameStallRecovered = false
    /** 发起 seek 自愈的时刻（elapsedRealtime）；用于给 seek 完成/首帧渲染留观察期，0 表示无。 */
    private var frameStallSeekAtMs = 0L

    /** 这一集里解码类错误已经重试过几次，用于避免「降档→同样的错→再降档」死循环。 */
    private var decodeRetries = 0

    /** 这一集里「地址失效/分段读不到」已经自动重新取流几次。 */
    private var sourceRetries = 0

    /** 降档前那一档的档位名，用来判断降档到底有没有换到别的码流。 */
    private var failedQualityLabel = ""

    /**
     * 全屏交接专用的一次性放行：进入/退出全屏时播放器可能还没推进到有效位置（position=0），
     * 此时仍允许写入一条观看记录（FULLSCREEN 策略要求「点开全屏即算看过」）。
     */
    private var allowZeroPositionWrite = false

    /** 首页视频流策略（全部 / 播放满 N 秒）本集已触发落盘的键，避免每次心跳重复写盘。 */
    private var feedPolicySavedKey = ""

    /**
     * 自愈令牌：每次 prepare 都会自增。
     * 解码恢复要延迟几百毫秒才动手，这期间用户可能已经切集或退出——
     * 令牌对不上就说明这次恢复已经过期，不能把用户刚切的集覆盖掉。
     */
    private var recoveryToken = 0

    /**
     * 弱网自动降档的清晰度上限（0=不限制），与解码降档 [qualityOverride] 独立叠加取更低档；
     * 可跨集保留，网络恢复后自动释放。
     * 仅当默认清晰度是「自动」时启用；固定某个档位由用户说了算，不自动降。
     */
    @Volatile private var weakNetQualityCap = WeakNetworkPolicy.CAP_NONE
    private val weakNetDetector = WeakNetworkDetector()
    /** 切集时统一复位上一集弱网证据（恢复计时/慢首块/重缓冲统计），保留当前 weakNetQualityCap。 */
    private val weakNetEpisodeReset = EpisodeWeakNetResetState(weakNetDetector) { resetWeakNetworkRuntime() }
    /** 本剧实测「弱网档位 → 实际返回短边」：请求 540 实际仍回 720P 时，下次同档不再重建。 */
    private val weakNetObservedShortSide = mutableMapOf<Int, Int>()
    private var weakNetObservedSeriesId = ""
    /** 弱网降档重建后等待下一次 STATE_READY 记录实测分辨率；0 表示不在观察中。 */
    private var weakNetObserveNextReadyCap = 0
    /** 平滑后的实测下载带宽（bps）。 */
    private var weakNetSmoothedBps = 0L
    /** 最近一条原始样本带宽（bps）：升档比平滑值更敏感，二者取大作为恢复证据。 */
    @Volatile private var weakNetRawBps = 0L
    /** 最近一次采用样本的墙钟时刻（与 RemoteVideo.lastDownloadAtMs 同口径）。 */
    private var weakNetSampleWallMs = 0L
    private var weakNetConsumedSampleAtMs = 0L
    private var weakNetLastApplyAtMs = 0L
    /** 最近一次自动降档时的带宽证据，用于「误判解除」诊断。 */
    private var weakNetDowngradeBps = 0L
    /** 未降档时的原始高清码率参考：避免降到 480P 后拿 480P 低码率去证明「1080P 也够带宽」而立刻升回。 */
    private var weakNetFullQualityBitrate = 0L
    /** 60s 内误判解除次数；达到 2 次后收紧降档门限，避免来回重建。 */
    private var weakNetMisjudgeCount = 0
    private var weakNetMisjudgeAtMs = 0L
    /** 换档后暂停邻集新预载的截止时刻（elapsedRealtime），让主路独享带宽完成验证。 */
    private var auxPreloadPausedUntilMs = 0L
    /** 最近一次主路出画后发生重缓冲的时刻（elapsedRealtime），用于短期收缩预热点数。 */
    private var weakNetLastMainBufferAtMs = 0L
    private var weakNetBufferStartAtMs = 0L
    private var weakNetBufferWindowAtMs = 0L
    private var weakNetBufferEvents = 0
    private var weakNetBufferedTotalMs = 0L
    /** 弱网换档时暂存给 [prepareNormal] 的加载文案，避免被「正在解析第 N 集」覆盖。 */
    @Volatile private var pendingPrepareLabel: String? = null

    private val effectiveQuality: Int get() =
        PlaybackQualityPolicy.episodeTarget(library.maxQuality, weakNetQualityCap, qualityOverride)

    /**
     * 下一集/邻集预载应使用的基准档位：只跟随用户设定与已生效的弱网档位，
     * 不继承仅对当前集生效的 [qualityOverride]（解码降档下一集要重新尝试）。
     *
     * 不能再用瞬时带宽估计/慢首块/刚重缓冲把预载压到 720：预载流会被直接晋升为下一集，
     * 那样即使固定 1080P 或自动，下一集也会被预载流静默降成 720P。
     * 受限网络只通过减少预载路数、缩小首块字节数收敛，不篡改用户选择的画质。
     */
    private val desiredQuality: Int get() =
        PlaybackQualityPolicy.nextEpisodeTarget(library.maxQuality, weakNetQualityCap)

    /** 邻集预载实际取流档位（与 [auxCacheKey] 的缓存键口径必须一致）。 */
    private val auxStreamQuality: Int get() = desiredQuality

    /** 预载/缓存流记录的请求档位是否与目标档位一致（0=离线/合并流不限档位）。 */
    private fun qualityMatches(requestedQuality: Int, targetQuality: Int): Boolean =
        PlaybackQualityPolicy.matches(requestedQuality, targetQuality)

    /** 该预载流是否仍是当前期望档位；离线/合并等 0 视为不限档位。 */
    private fun matchesDesiredQuality(requestedQuality: Int): Boolean =
        qualityMatches(requestedQuality, auxStreamQuality)

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val mainHandler = Handler(Looper.getMainLooper())

    // ── 观看时长心跳：只在 isPlaying 为真时按真实经过时间累加到账本 ─────────
    // 用 elapsedRealtime 差值而非 position，倍速/拖动/seek 都不污染；缓冲/暂停时 isPlaying=false，
    // ExoPlayer 会回调，期间不计时。每 WATCH_TICK_MS 落一次盘，切剧/退出结算残余。
    private var watchJob: Job? = null
    private var watchSeriesSnapshot: Series? = null
    @Volatile private var watchLastRealtime = 0L
    @Volatile private var watchTickToken = 0

    /** 结算当前这一段真实观看秒数并停止心跳（切剧/暂停/退出都调用）。 */
    private fun settleWatchTime() {
        watchTickToken++
        watchJob?.cancel()
        watchJob = null
        val snapshot = watchSeriesSnapshot
        watchSeriesSnapshot = null
        if (snapshot != null && watchLastRealtime > 0L) {
            val elapsed = SystemClock.elapsedRealtime() - watchLastRealtime
            val residualSeconds = if (elapsed > 0L) elapsed / 1000L else 0L
            // 账本残余补记 + 会话流水（心跳累计 + 残余）合成一条，一次落盘。
            // 残余为 0 时心跳累计仍会记一条整段流水，避免短会话丢失。
            runCatching {
                library.watchTime.settleSession(snapshot, residualSeconds, System.currentTimeMillis())
            }
        }
        watchLastRealtime = 0L
    }

    /** 开始一段新的观看计时（isPlaying 变 true、且未计时中时调用）。 */
    private fun startWatchTime() {
        if (watchJob != null) return
        val snapshot = series
        watchSeriesSnapshot = snapshot
        watchLastRealtime = SystemClock.elapsedRealtime()
        // 会话开始在 store 侧登记墙钟起点（仅内存、不落盘，不碰起播路径）。
        runCatching { library.watchTime.beginSession(System.currentTimeMillis()) }
        val token = ++watchTickToken
        watchJob = scope.launch(Dispatchers.IO) {
            while (watchTickToken == token && !released) {
                delay(WATCH_TICK_MS)
                if (watchTickToken != token || released) break
                val now = SystemClock.elapsedRealtime()
                val elapsed = now - watchLastRealtime
                if (elapsed >= WATCH_TICK_MS) {
                    val seconds = elapsed / 1000L
                    // 心跳只累加内存，落盘交给 WatchTimeStore 内部 30s 节流；切剧/暂停/退出时结算强制落盘。
                    if (seconds > 0L) runCatching { library.watchTime.addSeconds(snapshot, seconds, flush = false) }
                    watchLastRealtime = now
                }
            }
        }
    }

    private var remote: RemoteVideo? = null
    /**
     * 待避让的失效地址：invalidateStreamAddress() 记录当前这一集的死地址，
     * 下一次 prepare 取流时消费一次并传给脚本，强制刷新签名、换线重取。
     * 用 Pair(集ID, url) 防止切集后把上一集的死地址误传给新集。
     */
    private var pendingAvoidUrl: Pair<String, String>? = null
    private var loadJob: Job? = null
    /** 令阻塞 IO 返回的旧解析结果失效，避免切集/改画质后旧结果覆盖新播放器。 */
    private var loadGeneration = 0
    /** 跨季连播的异步取季任务与令牌：换季 IO 期间用户若手动切集/退出，用令牌作废迟到的结果。 */
    private var crossSeasonJob: Job? = null
    private var crossSeasonToken = 0
    /** 严格一次性释放闸门：release() 多线程/重复调用只有第一次能进入清理流程。 */
    private val releaseGuard = AtomicBoolean(false)
    private val released: Boolean get() = releaseGuard.get()
    /** 本会话创建的 ExoPlayer / RemoteVideo 账本：检测重复释放与遗漏泄漏。 */
    private val resources = PlaybackResourceLedger()

    private fun holdFirstFrameGate() {
        if (firstFrameTicket == null) firstFrameTicket = JsFirstFrameGate.hold()
    }

    /** 只解除本会话令牌对应的挂起；未持有/已解除时是安全 no-op，绝不影响其它会话。 */
    private fun openFirstFrameGate(graceMs: Long = 0L) {
        val ticket = firstFrameTicket
        firstFrameTicket = null
        JsFirstFrameGate.open(ticket, graceMs)
    }

    private fun trackPlayerResource(exo: ExoPlayer) {
        resources.trackPlayer(exo)
    }

    /** 播放器实例统一释放入口：账本保证重复释放被跳过并记录，未登记的实例仍安全释放。 */
    private fun releasePlayerResource(exo: ExoPlayer?) {
        if (exo == null) return
        when (resources.releasePlayer(exo)) {
            PlaybackResourceLedger.ReleaseOutcome.RELEASED -> runCatching { exo.release() }
            PlaybackResourceLedger.ReleaseOutcome.ALREADY_RELEASED ->
                PlaybackDiagnostics.event("PLAYER_RELEASE_DUPLICATE", "skip duplicate ExoPlayer release")
            PlaybackResourceLedger.ReleaseOutcome.UNKNOWN -> {
                PlaybackDiagnostics.event("PLAYER_RELEASE_UNTRACKED", "release untracked ExoPlayer")
                runCatching { exo.release() }
            }
        }
    }

    private fun trackRemoteResource(video: RemoteVideo) {
        resources.trackRemote(video)
    }

    /** 供上层共享会话判断是否可以继续复用（feed → 播放页交接时核对）。 */
    val isReleased: Boolean get() = released
    private var lastSavedAt = 0L
    private var lastDiagnosticPositionAt = 0L
    private val retiredRemotes = mutableListOf<RemoteVideo>()

    // ------------------------------------------------------------ 会话级音频焦点
    /**
     * 焦点由整个播放会话统一持有，不跟随播放器实例切换。
     * 会话开始 request 一次、结束 abandon 一次，中间重建播放器实例都不碰焦点，
     * 避免 release 旧实例时 abandon 焦点导致被系统 fade/mute。
     */
    private val audioManager: AudioManager? =
        runCatching { context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }.getOrNull()
    private var audioFocusRequest: AudioFocusRequest? = null
    private var audioFocusHeld = false
    /** 仅当因焦点丢失而暂停时才置位，避免焦点回来覆盖用户此前的手动暂停。 */
    private var resumeOnAudioFocusGain = false
    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        onAudioFocusChanged(focusChange)
    }

    // ------------------------------------------------------------ 会话状态

    /** 当前显示的画面层。 */
    private var playerView: PlayerView? = null

    /** 刚刚播完（已写入 completed=true）的集号，防止紧接着的切集把它覆盖成未看完。 */
    private var completedIndex = -1

    /** playlist 快进目标：同一次切集被连按两次时不重复重建数据源。 */
    private var switchingTo = -1
    private var switchingAt = 0L

    val currentEpisodeId: String get() = episodes.getOrNull(index).orEmpty()

    /** 遥控器左右键单次快进步长。 */
    val seekStepMillis: Long get() = extras.seekStepSeconds * 1000L

    private val bandwidthMeter = androidx.media3.exoplayer.upstream.DefaultBandwidthMeter.Builder(context).build()

    private fun mainListenerFor(owner: ExoPlayer): Player.Listener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (released || owner !== player) return
            val stateName = when (playbackState) {
                Player.STATE_IDLE -> "IDLE"
                Player.STATE_BUFFERING -> "BUFFERING"
                Player.STATE_READY -> "READY"
                Player.STATE_ENDED -> "ENDED"
                else -> "UNKNOWN"
            }
            PlaybackDiagnostics.event("PLAYER_STATE", "state=$stateName($playbackState)", mapOf(
                "stateName" to stateName, "episodeIndex" to index, "positionMs" to owner.currentPosition,
                "durationMs" to owner.duration, "playWhenReady" to owner.playWhenReady,
                "isPlaying" to owner.isPlaying, "mediaItemCount" to owner.mediaItemCount,
                "video" to "${owner.videoFormat?.width ?: 0}x${owner.videoFormat?.height ?: 0}",
                "videoMime" to owner.videoFormat?.sampleMimeType,
                "videoCodecs" to owner.videoFormat?.codecs,
                "decoderMode" to if (softwareDecoderForced) "software" else "default",
            ))
            when (playbackState) {
                Player.STATE_BUFFERING -> {
                    buffering = true
                    // 已出首帧后的再次缓冲才计入弱网重缓冲统计（切集/冷起播本身不算）。
                    if (firstFrameReady && owner.playWhenReady) {
                        if (weakNetBufferStartAtMs == 0L) {
                            weakNetBufferStartAtMs = SystemClock.elapsedRealtime()
                        }
                        weakNetLastMainBufferAtMs = SystemClock.elapsedRealtime()
                        // 主路一卡缓冲，立刻停掉未出帧邻槽的在途下载并暂停新预载，让全部带宽回补主画面。
                        if (auxPreloadEnabled) yieldAuxBandwidthForMainBuffer()
                    }
                    // 已经出过首帧后的再次缓冲（典型是拉进度 seek）：绝不能沿用「正在切换第 N 集」。
                    if (firstFrameReady) clearSwitchLoadingLabel()
                }
                Player.STATE_READY -> {
                    buffering = false
                    ready = true
                    // 兜底校准：若播放器实际倍速与会话倍速不一致（例如慢放 <1 时被重建/切换路径漏设），
                    // 每次进入可播态都补一次，保证 UI 显示的倍速就是真正生效的倍速。
                    if (owner.playbackParameters.speed != speed) {
                        runCatching { owner.setPlaybackSpeed(speed) }
                        PlaybackDiagnostics.event("SPEED_RESYNC", "resync playback speed on READY", mapOf(
                            "expected" to speed, "actual" to owner.playbackParameters.speed,
                        ))
                    }
                    recordWeakNetworkBufferResume()
                    clearSwitchLoadingLabel()
                    // 首帧回调丢失兜底：READY 且视频轨已就绪、feed 画面层已绑定时撤掉封面。
                    // 放在 downgrading 等提前 return 之前，弱网/降档路径同样能救回画面。
                    promoteFirstFrameIfReady()
                    // 真正播起来了，把「地址失效」的重试额度还回去：同一集后面再出问题还能再救一次。
                    sourceRetries = 0
                    errorKind = ""
                    val exo = player ?: return
                    duration = exo.duration.coerceAtLeast(0L)
                    var downgrading = false
                    exo.videoFormat?.let { format ->
                        videoWidth = format.width
                        videoHeight = format.height
                        videoBitrate = format.bitrate
                        weakNetObserveNextReadyCap.takeIf { it > 0 }?.let { cap ->
                            weakNetObserveNextReadyCap = 0
                            recordWeakNetObservedShortSide(cap, format.width, format.height)
                        }
                        videoFrameRate = format.frameRate
                        // 左上角入场胶囊：当前集真实编码/色彩/音频，随每集刷新。
                        videoCodec = prettyCodec(format.sampleMimeType, format.codecs)
                        hdrLabel = when (format.colorInfo?.colorTransfer) {
                            C.COLOR_TRANSFER_ST2084 -> "HDR10"
                            C.COLOR_TRANSFER_HLG -> "HLG"
                            else -> "SDR"
                        }
                        // 胶囊第二排：位深按色彩推断（HDR 通常 10bit，SDR 8bit），声道从音频格式取。
                        videoBitDepth = if (hdrLabel == "SDR") 8 else 10
                        exo.audioFormat?.let { af ->
                            audioCodec = prettyCodec(af.sampleMimeType, af.codecs)
                            audioChannels = af.channelCount
                        }
                        // 自动降低分辨率：前移检测已在取流阶段处理降档；这里是 tkhd 读不到时的兜底。
                        // 低档若全是 BYTEVC2 被脚本过滤，取回流还是同档，靠 nonAlignedDowngraded 只降一次。
                        downgrading = maybeDowngradeNonAligned(format.width, format.height, exo.currentPosition)
                        if (!downgrading) noticeGreenRiskIfNeeded(format.width, format.height)
                    }
                    if (downgrading) return
                    startDanmaku()
                    // 第二层（aux 开启）用双向预渲染槽准备上下集（官方 g 预渲染 + 回退槽），
                    // 不再走单播放器 playlist 预载；未进入第二层时保持原逻辑。
                    if (auxPreloadEnabled) {
                        refreshPagePlayers()
                        ensureAuxAround(index)
                    } else {
                        // 原版时机：当前集真正可播后才启动预载，避免和主播放抢带宽。
                        queueNextEpisode(index)
                        // 手机端同步预载上一集，让「上一集」也能像下一集一样从已预热的流直接起播；
                        // TV 端克制，不额外开一路预读。
                        if (com.hongguotv.nativeapp.DeviceFormDetector.detect(context) !=
                            com.hongguotv.nativeapp.DeviceForm.TV
                        ) {
                            queuePreviousEpisode(index)
                        }
                    }
                }
                Player.STATE_ENDED -> {
                    val actualIndex = owner.currentMediaItem?.mediaId?.let(episodes::indexOf) ?: -1
                    if (actualIndex >= 0 && actualIndex != index) {
                        applyEpisodeTransition(actualIndex)
                        return
                    }
                    // 极端情况下播放器报告 ENDED 时 playlist 的下一项仍在队列但未自动推进：
                    // 直接消费已预载 MediaItem，避免重新取流打断连播过渡；但签发过期的旧流
                    // 必须静默丢弃重解析，否则会拿过期签名地址撞 403 并遮挡最后一帧。
                    val nextMediaIndex = owner.currentMediaItemIndex + 1
                    if (library.autoNext && queuedAppended && nextMediaIndex < owner.mediaItemCount &&
                        owner.getMediaItemAt(nextMediaIndex).mediaId == episodes.getOrNull(index + 1)
                    ) {
                        val queued = queuedStream
                        val queuedQualityStale = queued != null && !matchesDesiredQuality(queued.requestedQuality)
                        if (queued != null && (!isStreamFresh(queued) || queuedQualityStale)) {
                            PlaybackDiagnostics.event(
                                if (queuedQualityStale) "QUEUE_QUALITY_MISMATCH" else "QUEUE_STALE",
                                "next episode preload unusable at ended",
                                mapOf(
                                    "targetIndex" to index + 1,
                                    "requestedQuality" to queued.requestedQuality,
                                    "desiredQuality" to desiredQuality,
                                ),
                            )
                            discardQueue()
                            prepare(index + 1, 0L, silent = true)
                            return
                        }
                        save(completed = true, report = true)
                        completedIndex = index
                        owner.seekToNextMediaItem()
                        return
                    }
                    ready = false
                    save(completed = true, report = true)
                    completedIndex = index
                    playing = false
                    // playlist 已包含下一集时由 Media3 自己过渡，不能再手动 prepare(index+1)。
                    if (library.autoNext && !queuedAppended && index < episodes.lastIndex) {
                        noticeAutoAdvanced()
                        prepare(index + 1, 0L, silent = true)
                    } else if (library.autoNext && library.autoSeason && index == episodes.lastIndex) {
                        // 本季最后一集播完且开启跨季连播：异步取下一季，在同一会话内接着播。
                        switchToNextSeason(expectedSeriesId = series.id, expectedIndex = index)
                    }
                }
            }
        }

        /** 单实例 playlist 自动/手动过渡到下一集：状态、弹幕、进度都换到新集。 */
        override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) {
            if (released || owner !== player) return
            PlaybackDiagnostics.event("MEDIA_ITEM_TRANSITION", "reason=$reason mediaId=${mediaItem?.mediaId.orEmpty()}", mapOf("oldIndex" to index))
            if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_AUTO &&
                reason != Player.MEDIA_ITEM_TRANSITION_REASON_SEEK &&
                reason != Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED
            ) return
            // 修复：单实例 playlist 恒被收敛成 [当前集, 下一集] 两项，currentMediaItemIndex
            // 只有 0/1，不能当绝对集号用——从第 2 集起 newIndex(1) 恰好等于 index(1)，
            // 过渡会被 "newIndex == index" 误判为没换集而丢弃，index 卡住、不预载再下一集；
            // 播完后 STATE_ENDED 又用错误的 index+1 重新 prepare，于是重新取流又播回当前集。
            // 改用 mediaId 在 episodes 里反查真实集号。
            val newIndex = mediaItem?.mediaId?.let { episodes.indexOf(it) } ?: -1
            if (newIndex < 0 || newIndex == index) return
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && index in episodes.indices) {
                // AUTO transition 表示当前集自然播完；先保存完播，避免下一集开始后旧集仍未完成。
                save(completed = true, report = true)
                completedIndex = index
                noticeAutoAdvanced()
            }
            applyEpisodeTransition(newIndex)
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (released || owner !== player) return
            PlaybackDiagnostics.event("IS_PLAYING_CHANGED", "isPlaying=$isPlaying", mapOf("episodeIndex" to index, "positionMs" to owner.currentPosition))
            // 跨 0° 边界旋转重建：attach 无条件 playWhenReady=true，若旋转前是暂停态，
            // 首次起播这一刻立刻按回去，保持用户原来的暂停状态（一次性）。
            if (isPlaying && rotationPauseAfterReady) {
                rotationPauseAfterReady = false
                runCatching { owner.pause() }
                playing = false
                danmakuView?.setPlaybackActive(false)
                return
            }
            // 离页暂停后的兜底：若某条异步起播路径漏改、在 pauses 挂起期间真的起播了，
            // 这里在首次 isPlaying 时按回去，杜绝缓冲阶段切 tab 后台偷偷播放。
            // 注意不在这里清 pauseAfterAsyncReady——它由用户主动 play() 清除，
            // 否则连播下一集时会被误放开。
            if (isPlaying && pauseAfterAsyncReady) {
                runCatching { owner.pause() }
                playing = false
                danmakuView?.setPlaybackActive(false)
                return
            }
            playing = isPlaying
            // 真正起播即抢占：其它残留会话（如首页共享会话/旧全屏页）立即静音暂停，
            // 杜绝首页与全屏各一套声音同时播放。
            if (isPlaying) PlaybackCoordinator.claim(this@PlayerSession)
            // 起播后补一次首帧兜底：onRenderedFirstFrame 可能因 surface 换绑而丢失。
            if (isPlaying) promoteFirstFrameIfReady()
            // 观看时长账本：真正在播才开始计时，暂停/缓冲停下并结算这一段。
            if (isPlaying) startWatchTime() else settleWatchTime()
            // 弹幕跟着播放状态走：暂停时停帧，继续时从当前媒体时间接着滚。
            // 之前没人通知弹幕层，暂停后再播弹幕会卡在暂停那一帧不动。
            danmakuView?.setPlaybackActive(isPlaying)
        }

        override fun onPlayerError(playerError: PlaybackException) {
            if (released || owner !== player) return
            loadControl.endFastStart()
            // 首帧失败（错误而非正常出画）也要立即放行首帧闸门：否则详情/弹幕/账号等
            // 后台 JS 会被挂到 12s 超时兜底才恢复，错误自愈/重试期间列表与资料全部空转。
            if (!firstFrameEverRendered) openFirstFrameGate()
            PlaybackDiagnostics.event("PLAYER_ERROR", "code=${playerError.errorCode} ${playerError.errorCodeName}", mapOf(
                "episodeIndex" to index, "positionMs" to owner.currentPosition,
                "message" to (playerError.message ?: "").take(500),
                "cause" to (playerError.cause?.toString() ?: "").take(500),
                "video" to "${owner.videoFormat?.width ?: 0}x${owner.videoFormat?.height ?: 0}",
            ))
            buffering = false
            playing = false
            val decodeIssue = isDecodeIssue(playerError)
            val sourceIssue = !decodeIssue && isSourceIssue(playerError)
            val malformedContainer = isMalformedContainer(playerError)
            PlayerLog.error(
                "onPlayerError code=${playerError.errorCode}(${playerError.errorCodeName})" +
                    " decode=$decodeIssue source=$sourceIssue malformed=$malformedContainer soft=$softwareDecoderForced" +
                    " quality=$qualityLabel/${PlaybackQuality.label(effectiveQuality)}" +
                    " at=$position size=${videoWidth}x$videoHeight" +
                    " cause=${playerError.cause?.let { it::class.java.simpleName + ":" + (it.message ?: "") }?.take(200)}",
            )
            if (decodeIssue) {
                // 解码器已证明扛不住并发：本次进程内禁掉首页预热池，避免再申请一路 codec 把主画面挤掉。
                FeedWarmupHolder.noteDecoderFailure()
            }
            if (!decodeIssue) {
                // 取流/分段类：签名地址可能在中途失效（过期、CDN 403/416、Range 对不上）。
                // 原地重开同一条流没用——地址缓存 90 秒内还是同一条死地址，
                // 必须让它失效后重新取一次。这也是「点兼容模式重试还是同一个错」的原因。
                if (sourceIssue && sourceRetries < MAX_SOURCE_RETRIES) {
                    val resumeAt = runCatching { player?.currentPosition ?: position }.getOrDefault(position)
                    sourceRetries += 1
                    val token = ++recoveryToken
                    error = null
                    errorKind = ""
                    buffering = true
                    position = resumeAt
                    loadingLabel = if (malformedContainer) "播放数据异常，正在重新获取" else "播放地址已失效，正在重新获取"
                    PlayerLog.warn(
                        "source retry ${sourceRetries}/$MAX_SOURCE_RETRIES at=$resumeAt episode=$index" +
                            " malformed=$malformedContainer",
                    )
                    invalidateStreamAddress()
                    mainHandler.postDelayed({
                        if (released || recoveryToken != token) return@postDelayed
                        prepare(index, resumeAt)
                    }, SOURCE_RETRY_BASE_MS * sourceRetries)
                    return
                }
                errorKind = if (sourceIssue) ERROR_KIND_SOURCE else ERROR_KIND_OTHER
                error = when {
                    playerError.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                        playerError.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
                        "网络连接中断，请检查网络后重试"
                    sourceIssue && malformedContainer -> "播放数据异常，请重新获取地址后重试"
                    sourceIssue -> "播放地址已失效，请重新获取地址后重试"
                    else -> friendlyError(playerError)
                }
                return
            }
            errorKind = ERROR_KIND_DECODE
            decodeRetries += 1
            // 第二优先：只剩一路还在挂，才考虑降档。
            val next = downgradeFor(playerError)
            if (next != null) {
                failedQualityLabel = qualityLabel
                qualityOverride = next
                autoDowngraded = true
                error = null
                loadingLabel = "设备不支持当前分辨率，正在切换到 ${PlaybackQuality.label(next)}"
                prepare(index, position)
                return
            }
            // 第三优先：硬解这条路过不去了（或降档拿回来的还是同一路编码），换软解重建。
            if (!softwareDecoderForced) {
                loadingLabel = "正在切换到兼容解码"
                error = null
                rebuildForDecoderIssue(softwareOnly = true)
                return
            }
            // 全都试过了，如实报错，别让用户对着转圈干等。
            error = friendlyError(playerError)
        }

        /** 解码类错误返回降一档后的清晰度；已降过或没得降则返回 null。 */
        private fun downgradeFor(playerError: PlaybackException): Int? {
            if (autoDowngraded) return null
            if (decodeRetries > MAX_DECODE_RETRIES) return null
            if (!isDecodeIssue(playerError)) return null
            // 本集已因绿屏降档：前移降档不写全局档位，effectiveQuality 仍是用户设定值（可能 1080），
            // 但播放器实际在播 720。从实际档位 720 继续往下降，避免按 stale 值重复降回 720 做无效重建；
            // 若绿屏降档其实失败（低档被过滤、仍在播 1080 风险流），直接降到 720 也是安全的下一档。
            if (nonAlignedDowngraded) return nextLowerQuality(720) ?: 480
            val current = when (val q = effectiveQuality) {
                PlaybackQuality.AUTO_HIGH, PlaybackQuality.AUTO_COMPAT -> 1080
                else -> q
            }
            return nextLowerQuality(current)
        }

        /** 清晰的降档阶梯：1080 → 720 → 540 → 480 → 360 → 到底。 */
        private fun nextLowerQuality(current: Int): Int? = when (current) {
            1080 -> 720
            720 -> 540
            540 -> 480
            480 -> 360
            else -> null
        }

        private fun isDecodeIssue(playerError: PlaybackException): Boolean {
            val raw = (playerError.cause?.message ?: playerError.message).orEmpty()
            return playerError.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED ||
                playerError.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ||
                playerError.cause is androidx.media3.exoplayer.mediacodec.MediaCodecRenderer.DecoderInitializationException ||
                raw.contains("分辨率", true) ||
                raw.contains("resolution", true) ||
                raw.contains("not supported", true)
        }

        /**
         * 取流/分段类故障：地址失效、CDN 拒绝、Range 不匹配、容器解析失败。
         *
         * 这类错误和分辨率、解码器都无关，重新取一条地址往往就恢复了；
         * 但必须先让地址缓存失效，否则重试拿回的还是同一条。
         *
         * 容器解析失败（3001，如 Invalid NAL length）通常是某条 CDN 分片损坏或低清片源坏样本，
         * 换一条地址/线路或换档重新取流即可恢复；与解码能力无关，不能按解码错误降档/换软解。
         */
        private fun isSourceIssue(playerError: PlaybackException): Boolean {
            val raw = (playerError.cause?.message ?: playerError.message).orEmpty()
            // 切集/退出播放页时我们会主动 close 数据源，会以「播放请求已取消」结束。
            // 那不是故障，绝不能当成地址失效去重试（否则切集会莫名其妙地重播）。
            if (raw.contains("已取消") || raw.contains("取消")) return false
            return when (playerError.errorCode) {
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
                PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                -> true
                else -> raw.contains("分段") || raw.contains("资源已变化")
            }
        }

        /** 容器/码流结构损坏（解析阶段读到的 NAL 长度非法等），用于区分提示文案与重试原因。 */
        private fun isMalformedContainer(playerError: PlaybackException): Boolean =
            playerError.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED

        /** 首帧真正出画：记录渲染事实，与诊断事件同源。 */
        override fun onRenderedFirstFrame() {
            if (released || owner !== player) return
            // 只接受「当前正在播的这一集」渲染出的首帧：切剧/切集时旧 MediaItem 的迟到回调
            // 不能把新一轮的 firstFrameReady 抢跑置位（旧画面会先于新画面被放出来）。
            val renderedMediaId = owner.currentMediaItem?.mediaId
            val expectedMediaId = episodes.getOrNull(index)
            if (renderedMediaId == null || renderedMediaId != expectedMediaId) return
            // 首帧真正出画：记录渲染事实，与诊断事件同源。
            firstFrameSettleAt = 0L
            lastVideoFrameAtMs = SystemClock.elapsedRealtime()
            firstFrameReady = true
            clearSwitchLoadingLabel()
            if (!firstFrameEverRendered) {
                firstFrameEverRendered = true
                // 第一层首帧已出画：放行被闸门挂起的后台 JS（详情/弹幕/账号/剧内预热）。
                // 第二层会立刻启动首帧池，后台 JS（preloadVideos/弹幕/账号/目录）延后 800ms
                // 再放行，先把 JS 运行时与弱网出口让给邻槽的交互取流与首块。
                openFirstFrameGate(if (auxPreloadEnabled) 800L else 0L)
            }
            renderedFirstFrame[owner] = true
            markPageFrame(owner)
            // 首帧后先留在轻缓冲档（4s/8s）：若用户马上又划走，主路不会趁机拉满 30s（~1.7MB）
            // 把邻集 512KB 首块挤到十几秒；稳定停留后再由 scheduleSteadyBuffer 切回稳态大缓冲。
            // TV 端恢复正式版语义：首帧后立即切稳态大缓冲（远端同款）。
            if (isTvDevice()) loadControl.endFastStart() else loadControl.beginLite()
            scheduleSteadyBuffer(owner, index)
            PlaybackDiagnostics.event("FIRST_FRAME_RENDERED", "main player rendered first frame", mapOf(
                "episodeIndex" to index, "positionMs" to owner.currentPosition,
                "video" to "${owner.videoFormat?.width ?: 0}x${owner.videoFormat?.height ?: 0}",
                "mime" to owner.videoFormat?.sampleMimeType, "codecs" to owner.videoFormat?.codecs,
            ))
            // 强弱网统一：首帧前 aux 池完全让路；首帧出画后立刻启动 +1 链式首帧池。
            if (auxPreloadEnabled) {
                ensureAuxAround(index)
            }
        }
    }

    /** 系统内存吃紧时收缩仍存活流的块缓存与预读窗口，避免多路 8~16MB ByteArray 把 192MB 堆吃穿。 */
    private fun trimPlaybackMemory() {
        val streams = ArrayList<RemoteVideo>()
        remote?.let { streams.add(it) }
        queuedStream?.video?.let { streams.add(it) }
        previousPrepared?.video?.let { streams.add(it) }
        streams.addAll(retiredRemotes)
        streams.forEach { runCatching { it.trimMemory() } }
    }

    /** 系统内存吃紧时第一时间释放首页预热槽，把内存和解码器让给主画面。 */
    private val memoryCallback = object : ComponentCallbacks2 {
        override fun onTrimMemory(level: Int) {
            PlaybackDiagnostics.event("MEMORY_TRIM", "onTrimMemory level=$level", mapOf("episodeIndex" to index))
            // 同步给 QuickJS 池：降低有效并发并收紧后续创建上限，避免多路 runtime 同时吃穿堆。
            JsRuntimePressure.onTrimMemory(level)
            if (level >= TRIM_MEMORY_RUNNING_CRITICAL_LEVEL) {
                // 预热槽是纯锦上添花，系统吃紧时第一时间让出解码器与内存给主画面。
                FeedWarmupHolder.releaseAll()
                if (auxPreloadEnabled) {
                    // 邻集预渲染同样让出解码器与内存；下次主路 READY 会自动再建。
                    clearAllAuxSlots()
                    clearAuxPreparedCache()
                    clearSharePool()
                    refreshPagePlayers()
                }
                trimPlaybackMemory()
            }
        }

        @Deprecated("Android 14 and newer use onTrimMemory instead.")
        override fun onLowMemory() {
            PlaybackDiagnostics.event("LOW_MEMORY", "onLowMemory", mapOf("episodeIndex" to index))
            JsRuntimePressure.onLowMemory()
            FeedWarmupHolder.releaseAll()
            if (auxPreloadEnabled) {
                clearAllAuxSlots()
                clearAuxPreparedCache()
                clearSharePool()
                refreshPagePlayers()
            }
            trimPlaybackMemory()
        }

        override fun onConfigurationChanged(newConfig: Configuration) = Unit
    }

    init {
        PlaybackCoordinator.register(this)
        // 选集抽屉的进度环要显示「之前看过的集」，进入时先从本地读回每集进度。
        reloadEpisodeProgress()
        PlaybackDiagnostics.beginSession(series.id, currentEpisodeId, index, false)
        PlaybackDiagnostics.event("PLAYER_SESSION_INIT", "session initialized", mapOf(
            "episodeCount" to episodes.size, "quality" to library.maxQuality,
            "autoNext" to library.autoNext,
        ))
        if (buildPlayer()) {
            runCatching { context.registerComponentCallbacks(memoryCallback) }
            // 会话级申请音频焦点：整个播放期间持有，切换播放器实例不释放。
            requestAudioFocus()
            // 续播位置必须带进第一次 prepare：之前固定从 0 开始，
            // 用户从详情页「继续观看」进来也是从头播，看起来就像进度没保存。
            prepare(index, initialPositionMs.coerceAtLeast(0L))
        }
    }

    /** 所有播放器实例共用的音频属性：媒体用途 + 电影内容类型，焦点交给会话级统一管理。 */
    private fun mediaAudioAttributes(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
        .build()

    /**
     * 会话开始申请一次焦点。焦点归整个会话所有，与具体哪个 ExoPlayer 实例在播无关。
     * Android 12+ 用 AudioFocusRequest，低版本走已废弃的 requestAudioFocus；
     * 请求失败也照常播放（只是失去系统级焦点保护），不阻断用户看剧。
     */
    private fun requestAudioFocus() {
        val manager = audioManager ?: return
        if (audioFocusHeld) return
        val granted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                .setOnAudioFocusChangeListener(audioFocusListener)
                .build()
            audioFocusRequest = request
            runCatching { manager.requestAudioFocus(request) }
                .getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        } else {
            @Suppress("DEPRECATION")
            runCatching {
                manager.requestAudioFocus(
                    audioFocusListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN,
                )
            }.getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        }
        audioFocusHeld = granted == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        PlayerLog.info("requestAudioFocus granted=$audioFocusHeld api=${Build.VERSION.SDK_INT}")
    }

    /** 会话结束放弃焦点；未持有则不重复 abandon。 */
    private fun abandonAudioFocus() {
        val manager = audioManager ?: return
        if (!audioFocusHeld) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest?.let { request ->
                runCatching { manager.abandonAudioFocusRequest(request) }
            }
        } else {
            @Suppress("DEPRECATION")
            runCatching { manager.abandonAudioFocus(audioFocusListener) }
        }
        audioFocusRequest = null
        audioFocusHeld = false
        resumeOnAudioFocusGain = false
    }

    /**
     * 焦点变化处理：永久丢失/短暂丢失暂停并标记，可 duck 保持播放，重新获得时续播。
     * 恢复播放前检查 released 与标记，避免覆盖用户手动暂停或已退出会话。
     */
    private fun onAudioFocusChanged(focusChange: Int) {
        if (released) return
        when (focusChange) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                if (resumeOnAudioFocusGain) {
                    resumeOnAudioFocusGain = false
                    if (player?.isPlaying != true) runCatching { player?.play() }
                }
            }
            AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (player?.isPlaying == true) {
                    resumeOnAudioFocusGain = true
                    runCatching { player?.pause() }
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                // 短暂让路（如通知音）：保持播放，由系统混音，不暂停以避免画面一顿。
            }
        }
    }

    private fun buildPlayer(): Boolean {
        // 已释放会话绝不再新建播放器（迟到的重建任务/回调必须被挡在这里）。
        if (released) return false
        var created: ExoPlayer? = null
        return try {
            // 主播放器每次重建都换一份独立的 LoadControl（主备互换后 loadControl 可能指向辅助路）。
            loadControl = FastStartLoadControl()
            val exo = ExoPlayer.Builder(context)
                // 主播放器原来没开解码器回退：硬解初始化一失败就直接整集报废。
                .waitForSlowCodecRelease(context)
                .setRenderersFactory(renderersFactory())
                .setBandwidthMeter(bandwidthMeter)
                // 显式分档缓冲：ExoPlayer 默认 50s/50s 会在第一层 feed 起播时激进拉流，
                // 与首帧预热槽（1s/2.5s）争带宽和内存；主播放档收敛到 15s/30s。
                .setLoadControl(loadControl)
                .build()
            created = exo
            trackPlayerResource(exo)
            // 统一音频属性：不各自申请焦点（handleAudioFocus=false），
            // 焦点由会话级 AudioFocusRequest 统一持有，切换播放器实例不会丢焦点。
            // 主实例此前没设这个，默认也是 USAGE_MEDIA 但 contentType=UNKNOWN。
            exo.setAudioAttributes(mediaAudioAttributes(), false)
            exo.setHandleAudioBecomingNoisy(true)
            // 新建实例默认 1×，先按会话当前倍速带上，避免后续任何路径漏掉 setPlaybackSpeed 时慢放失效。
            runCatching { exo.setPlaybackSpeed(speed) }
            runCatching {
                exo.setWakeMode(if (keepAliveInBackground) C.WAKE_MODE_NETWORK else C.WAKE_MODE_NONE)
            }
            // 离页暂停后重建播放器不自动起播（缓冲阶段切 tab 后台播放修复）。
            exo.playWhenReady = allowAutoPlay()
            applyPlaylistPolicy(exo)
            val listener = mainListenerFor(exo)
            exo.addListener(listener)
            exo.addListener(firstFrameObserverFor(exo))
            attachDecoderWatch(exo)
            player = exo
            activeMainListener = listener
            // 重建播放器（解码恢复/旋转/降档重建）后必须把当前画面层改绑到新实例：
            // 否则画面层仍挂着已释放的旧 ExoPlayer —— 新实例有声音，画面却永远不动/定格封面。
            feedSurfaceView?.let { view -> if (view.player !== exo) view.player = exo }
            playerView?.let { view -> if (view.player !== exo) view.player = exo }
            if (auxPreloadEnabled) refreshPagePlayers()
            true
        } catch (problem: Exception) {
            created?.let(::releasePlayerResource)
            player = null
            activeMainListener = null
            buffering = false
            ready = false
            error = "播放器初始化失败：${problem.message ?: problem::class.java.simpleName}"
            PlayerLog.error("buildPlayer 失败：${problem::class.java.simpleName}: ${problem.message}")
            false
        }
    }

    /**
     * 把解码器初始化回调挂到当前主播放器，记录实际生效的解码器名字与初始化耗时。
     * 主播放器会在重建时换实例，所以每次换实例都要重新挂。
     */
    private fun attachDecoderWatch(exo: ExoPlayer) {
        detachDecoderWatch()
        val listener = object : AnalyticsListener {
            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long,
            ) {
                videoDecoderName = decoderName
                videoDecoderInitMs = initializationDurationMs
            }

            override fun onAudioDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long,
            ) {
                audioDecoderName = decoderName
            }

            // 丢帧是增量回调，累加成会话总数供调试面板显示。
            override fun onDroppedVideoFrames(
                eventTime: AnalyticsListener.EventTime,
                droppedFrames: Int,
                elapsedMs: Long,
            ) {
                droppedVideoFrames += droppedFrames
            }
        }
        runCatching { exo.addAnalyticsListener(listener) }
        decoderWatch = exo to listener
        // 画面停滞看门狗：每帧只打一个时间戳，不分配任何对象、不打日志。
        // 挂在 attachDecoderWatch 里的好处：主播放器重建
        // 都会重新调用本函数，监听器自动跟随当前生效实例，绝不会留在废弃 player 上。
        val frameListener = androidx.media3.exoplayer.video.VideoFrameMetadataListener {
            _, _, _, _ -> lastVideoFrameAtMs = SystemClock.elapsedRealtime()
        }
        runCatching { exo.setVideoFrameMetadataListener(frameListener) }
        frameStallListener = frameListener
        resetFrameStall()
    }

    private fun detachDecoderWatch() {
        decoderWatch?.let { (exo, listener) -> runCatching { exo.removeAnalyticsListener(listener) } }
        // 帧监听是挂在具体 player 实例上的，必须先按旧实例摘除再清空引用。
        frameStallListener?.let { listener ->
            decoderWatch?.first?.let { exo -> runCatching { exo.clearVideoFrameMetadataListener(listener) } }
        }
        frameStallListener = null
        decoderWatch = null
        droppedVideoFrames = 0L
        resetFrameStall()
    }

    /** 换实例 / 切集 / 恢复播放时复位看门狗，避免用上一集的帧时间戳误判新集。 */
    private fun resetFrameStall() {
        lastVideoFrameAtMs = 0L
        frameStallHits = 0
        frameStallRecovered = false
        frameStallSeekAtMs = 0L
    }

    /** 软解兜底时把系统软解 codec 排到最前；平时保持系统默认优先级。 */
    private fun renderersFactory(): DefaultRenderersFactory {
        val factory = DefaultRenderersFactory(context).setEnableDecoderFallback(true)
        if (softwareDecoderForced) {
            factory.setMediaCodecSelector(
                MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
                    MediaCodecUtil.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
                        .sortedByDescending { it.softwareOnly }
                },
            )
        }
        return factory
    }

    /**
     * 播到一半解码器挂掉：释放当前实例，按当前进度重建。
     * 不重新解析用户的清晰度设置，只在当前这一集内自救。
     */
    /**
     * 自动降低分辨率：1080p 档长边非 8 对齐（1922/1924 等）在部分电视硬解驱动上会顶部绿块并卡死，
     * 这类片源降到低分辨率后长边 8 对齐、可正常播放。只在 1080p 档生效。
     *
     * 判据来自真值验证：1080p 长边 1920（8 倍数）不绿、1922/1924（非 8 倍数）绿；
     * 4K 3840×2160 双向 8 对齐不绿；低清档 854 虽非 8 对齐但不绿（绿屏只在 1080p 档发生）。
     *
     * 只降一次（[nonAlignedDowngraded]）：取流层若因低档全是 BYTEVC2 被过滤而仍返回 1080p，
     * 不会反复重建，而是给出「降档后仍是 1080p」的提示。切集 / 手动改清晰度会重置。
     */
    private fun maybeDowngradeNonAligned(width: Int, height: Int, atMs: Long): Boolean {
        if (!library.autoDowngradeNonAligned) return false
        if (width <= 0 || height <= 0) return false
        val longSide = maxOf(width, height)
        val is1080p = longSide in 1900..2000
        if (nonAlignedDowngraded) {
            // 本集已由前移检测降过档：这里只负责阻止重复降档（低档被过滤、仍是风险流时不再重建）。
            // 提示统一由 noticeGreenRiskIfNeeded 在「当前集确立」时按真实 videoFormat 发出，
            // 这样 playlist 过渡等不回调 STATE_READY 的路径也能覆盖。
            return false
        }
        // 本模式只在 1080p 档生效；4K / 720p / 480p 一律不参与判定。
        if (!is1080p) return false
        // 判据：长边能被 8 整除就是安全的。
        if (longSide % 8 == 0) return false
        if (released) return false
        // 只有还能往下降的档才动；已经在 720/480 就没意义（绿屏只发生在 1080p）。
        val current = effectiveQuality
        val next = when (current) {
            PlaybackQuality.AUTO_HIGH, PlaybackQuality.AUTO_COMPAT, 1080 -> 720
            else -> return false
        }
        nonAlignedDowngraded = true
        val resumeAt = atMs.coerceAtLeast(0L)
        val target = index
        val token = ++recoveryToken
        PlaybackDiagnostics.event("NONALIGNED_DOWNGRADE", "non-8-aligned 1080p, auto downgrade", mapOf(
            "size" to "${width}x${height}", "longSide" to longSide.toString(),
            "fromQuality" to current.toString(), "toQuality" to next.toString(),
            "episodeIndex" to target, "positionMs" to resumeAt.toString(),
        ))
        qualityOverride = next
        // 不设 autoDowngraded：那是解码器降档的专用锁（downgradeFor 拦截 + 软解判断）。
        // 绿屏降档只动 nonAlignedDowngraded，后续若真遇解码错误仍可正常走降档阶梯，不被锁死。
        if (auxPreloadEnabled) resetAuxForNavigate()
        queueJob?.cancel()
        discardQueue()
        activeMainListener?.let { listener -> runCatching { player?.removeListener(listener) } }
        activeMainListener = null
        runCatching { playerView?.player = null }
        releasePlayerResource(player)
        player = null
        // 第二层页面不能再挂着已释放的主播放器；清空映射，等 buildPlayer + prepare 后重绑。
        if (auxPreloadEnabled) {
            detachPageViews()
            pagePlayers.clear()
        }
        error = null
        buffering = true
        ready = false
        playing = false
        position = resumeAt
        loadingLabel = "正在降低分辨率…"
        mainHandler.postDelayed({
            if (released || recoveryToken != token) return@postDelayed
            if (!buildPlayer()) return@postDelayed
            playerView?.player = player
            prepare(target, resumeAt)
        }, DECODER_RELEASE_DELAY_MS)
        return true
    }

    /**
     * 降档失败提示：按当前集真实 videoFormat 判断，覆盖所有「集确立」路径——
     * 主播放器 STATE_READY、单播放器 playlist 过渡。
     *
     * 之所以不放在 STATE_READY 兜底里：playlist 过渡是手动补参数、
     * 不回调 STATE_READY；而前移检测在非主播放流程不登记标志。改看真实宽高就不依赖这些状态，
     * 只要当前在播的是「1080p 非 8 对齐」风险流，就说明降档没成功（低档全是 BYTEVC2 被过滤）。
     * 只有开关开启时才提示；8 对齐的安全 1080p / 4K / 低清一律不提示。
     */
    private fun noticeGreenRiskIfNeeded(width: Int, height: Int) {
        if (!library.autoDowngradeNonAligned) return
        // 本集已提示过就不再重复；若残留的是上一集未消费的提示，允许本集覆盖。
        if (downgradeNotice != null && downgradeNoticeIndex == index) return
        if (!isGreenRisk(width, height)) return
        downgradeNotice = "自动降低分辨率失败，当前视频可能会引起绿屏"
        downgradeNoticeIndex = index
        PlaybackDiagnostics.event("NONALIGNED_DOWNGRADE_STILL_1080P", "still 1080p after downgrade", mapOf(
            "size" to "${width}x${height}", "episodeIndex" to index.toString(),
        ))
    }

    private fun rebuildForDecoderIssue(softwareOnly: Boolean) {
        if (released) return
        if (auxPreloadEnabled) resetAuxForNavigate()
        val resumeAt = runCatching { player?.currentPosition ?: position }.getOrDefault(position)
        val target = index
        val token = ++recoveryToken
        queueJob?.cancel()
        discardQueue()
        softwareDecoderForced = softwareOnly
        // 先彻底释放：同一颗解码器在旧实例刚 release 时立刻被新实例申请，成功率很低，
        // 尤其是设备本来就在资源紧张状态。这里让系统先回收，再建新实例。
        activeMainListener?.let { listener -> runCatching { player?.removeListener(listener) } }
        activeMainListener = null
        // 重建前先让 PlayerView 脱离旧实例；若新实例构建失败，View 也不会继续持有已 release 的播放器。
        runCatching { playerView?.player = null }
        detachDecoderWatch()
        releasePlayerResource(player)
        player = null
        // 第二层页面不能再挂着已释放的主播放器；清空映射，等 buildPlayer + prepare 后重绑。
        if (auxPreloadEnabled) {
            detachPageViews()
            pagePlayers.clear()
        }
        error = null
        buffering = true
        loadingLabel = "正在切换到兼容解码"
        PlayerLog.warn("rebuildForDecoderIssue soft=$softwareOnly at=$resumeAt episode=$target")
        mainHandler.postDelayed({
            if (released || recoveryToken != token) return@postDelayed
            if (!buildPlayer()) return@postDelayed
            playerView?.player = player
            prepare(target, resumeAt)
        }, DECODER_RELEASE_DELAY_MS)
    }

    /**
     * 解码器被系统回收后的原地重开：复用同一条流，不重新取播放地址。
     *
     * 重新取流要重新解析地址、可能换到别的线路，既慢又引入新变量；而解码失败跟链路无关。
     * 复用现有 RemoteVideo 是这里最快、也最可控的一条路。
     */
    private fun retrySameStream(atMs: Long) {
        if (released) return
        val exo = player
        val video = remote
        if (exo == null || video == null) {
            // 流已经不在了（可能用户刚切集），退回完整准备流程。
            prepare(index, atMs)
            return
        }
        val target = index
        error = null
        buffering = true
        ready = false
        position = atMs.coerceAtLeast(0L)
        loadingLabel = "正在恢复播放"
        if (auxPreloadEnabled) resetAuxForNavigate()
        runCatching {
            exo.stop()
            exo.clearMediaItems()
            exo.setMediaSource(episodeSource(episodes[target], video))
            if (atMs > 0L) exo.seekTo(atMs)
            exo.prepare()
            exo.playWhenReady = allowAutoPlay()
            exo.setPlaybackSpeed(speed)
        }.onFailure { problem ->
            buffering = false
            error = "恢复播放失败：${problem.message ?: "未知错误"}"
        }.onSuccess {
            // clearMediaItems 会把刚排好的下一集一起清掉，队列状态必须跟着重置，
            // 否则用户按「下一集」会指向一个已经不存在的媒体项。
            queuedIndex = -1
            queuedStream = null
            queuedAppended = false
            if (index + 1 < episodes.size) queueNextEpisode(index, force = true)
        }
        PlayerLog.warn("retrySameStream at=$atMs episode=$target")
    }

    // ------------------------------------------------------------ 界面挂载

    // ------------------------------------------------------------ 界面挂载

    /** 由播放页在当前 PlayerView 创建后调用，绑定主播放器；旋转重建时同步恢复进度。 */
    fun attachPlayerView(view: PlayerView) {
        PlaybackDiagnostics.event("SURFACE_ATTACH", "view=${view.javaClass.simpleName}", mapOf("episodeIndex" to index))
        playerView = view
        if (pendingRotationRebuild != null && player == null) {
            val (target, resumeAt, wasPlaying) = pendingRotationRebuild!!
            pendingRotationRebuild = null
            rotationPauseAfterReady = !wasPlaying
            if (!released && buildPlayer()) {
                view.player = player
                prepare(target, resumeAt)
            }
        }
        view.alpha = 1f
        view.translationX = 0f
        if (view.player !== player) view.player = player
        // 会话可能先于画面视图创建：视图加入后补一次下一集预载。
        // 第二层启用 aux 首帧池时由邻槽负责预热，不要再起单播放器 playlist 预载抢带宽/解码器。
        view.post {
            if (released || !ready || auxPreloadEnabled) return@post
            if (queuedIndex == -1) queueNextEpisode(index, force = true)
        }
    }

    fun detachPlayerView(view: PlayerView) {
        PlaybackDiagnostics.event("SURFACE_DETACH", "matches=${playerView === view}", mapOf("episodeIndex" to index))
        if (playerView === view) playerView = null
    }

    /**
     * 第二层单集页登记自己的 PlayerView，并按 [pagePlayers] 绑定当前应显示的播放器。
     * 由 MobileEpisodeVideoPage 的 AndroidView.update 调用（Compose 读到 SnapshotStateMap 变化会重跑）。
     * 首次组合时 DisposableEffect 可能还没打开预渲染，为当前页直接回退绑主播放器，避免进第二层闪黑。
     */
    fun bindPageView(page: Int, view: PlayerView) {
        val previous = pageViews.put(page, view)
        if (previous != null && previous !== view) {
            runCatching { if (previous.player === pagePlayers[page]) previous.player = null }
        }
        var exo = pagePlayers[page]
        if (exo == null && page == index) {
            // 仅主播放器确实处于可出画状态时回退；切集取流中的 IDLE 旧主不能绑，否则会闪旧画面。
            val main = player
            if (main != null && main.playbackState != Player.STATE_IDLE) exo = main
        }
        if (exo != null && hasRenderedFirstFrame(exo)) pageShownFrame[page] = true
        if (exo != null && view.player !== exo) {
            runCatching { view.player = exo }
            val slot = auxSlots.firstOrNull { it.exo === exo }
            if (slot != null) {
                slot.offscreenActive = false
                // 预取槽刚从离屏 SurfaceView 切到页面 SurfaceView：暂停态主动重绘当前帧，
                // 否则新 Surface 上没有内容，会停在黑屏/旧帧。
                if (exo !== player && exo.playbackState == Player.STATE_READY) {
                    runCatching { exo.seekTo(exo.currentPosition) }
                }
            }
        }
    }

    fun unbindPageView(page: Int, view: PlayerView) {
        if (pageViews[page] === view) pageViews.remove(page)
        pageShownFrame.remove(page)
        val exo = view.player
        runCatching { if (exo != null) view.player = null }
        // 页面回收后把槽的 Surface 归还到离屏 SurfaceView，保证还能保帧/继续预热。
        if (exo != null) {
            val slot = auxSlots.firstOrNull { it.exo === exo }
            if (slot != null && pageViews.values.none { it.player === slot.exo }) {
                attachSlotOffscreen(slot)
            }
        }
    }

    /** 把槽的视频输出挂回离屏 SurfaceView（仅在它没被任何页面 PlayerView 承载时）。 */
    private fun attachSlotOffscreen(slot: PreloadSlot) {
        val view = slot.offscreenView ?: return
        if (slot.offscreenActive) return
        runCatching { slot.exo.setVideoSurfaceView(view) }
        slot.offscreenActive = true
    }

    /** 解除所有已登记页面与播放器的绑定（不改 pagePlayers，供刷新映射/销毁前先摘 surface）。 */
    private fun detachPageViews() {
        pageViews.values.forEach { view ->
            runCatching { if (view.player != null) view.player = null }
        }
    }

    /**
     * 暗场 feed 的轻量画面绑定（对齐 TV 端「切剧只换内容、不重建 surface」）。
     *
     * feed 是单画面、无方向键切集，绝不能复用 [attachPlayerView]：
     * 那套会 post queueNextEpisode、绑定全屏画面层，快速滑动时
     * 每页 AndroidView 反复 attach 就会堆积一堆预载任务、并和 switchSeries 抢同一个 surface，
     * 正是真人/漫剧/AI 频道「刷两下闪退」的根因（推荐频道池稳定、切剧少所以不复现）。
     *
     * 这里只做两件事：把当前主播放器绑到 view、同步缩放模式。不注册进 playerView，
     * 不 post 任何预载——切剧由上层 settledPage 事件驱动 switchSeries。
     */
    fun attachFeedSurface(view: PlayerView) {
        if (released) return
        val promoted = feedPromotedOutput
        if (promoted != null) {
            if (promoted.slot.player == null) {
                // 池已释放暖槽（进二级页/内存吃紧）：输出已迁走，恢复正常绑定。
                clearFeedPromotedOutput()
            } else {
                // 画面仍由暖槽已渲染首帧的 TextureView 承载：不把播放器改绑到 SurfaceView，
                // 否则会清掉 TextureView 输出，并在新 Surface 上黑一帧。
                feedSurfaceView = view
                view.resizeMode = frameResizeMode
                view.alpha = 1f
                view.translationX = 0f
                feedSurfaceAttached = true
                return
            }
        }
        CrashReporter.log(
            "FEED",
            "attachSurface view=${System.identityHashCode(view)} series=${series.id} player=${System.identityHashCode(player)}",
        )
        feedSurfaceView = view
        if (view.player !== player) view.player = player
        view.resizeMode = frameResizeMode
        view.alpha = 1f
        view.translationX = 0f
        feedSurfaceAttached = true
        // 返回首页时 surface 重绑，若播放器本就 READY/在播，首帧回调可能已错过且不补发，
        // 这里兜底确认首帧可见，避免视频层 alpha=0 永久露出封面。
        promoteFirstFrameIfReady()
    }

    /** feed 画面解绑：只断播放器引用，不碰播放页那套双层状态。 */
    fun detachFeedSurface(view: PlayerView) {
        CrashReporter.log(
            "FEED",
            "detachSurface view=${System.identityHashCode(view)} series=${series.id} bound=${view.player === player}",
        )
        // 旧页面的 onRelease 可能晚于新页面 attach（Pager 回收顺序不定）：
        // 之前无条件把 feedSurfaceAttached 清 false，会误伤刚绑定的新页面，
        // 使首帧兜底与封面撤除永久失效（声音在播、画面卡封面）。
        val isCurrent = feedSurfaceView === view
        if (view.player === player) view.player = null
        if (isCurrent) {
            feedSurfaceView = null
            feedSurfaceAttached = false
        }
    }

    /**
     * 供首页预览镜像心跳调用：只要当前确有 feed 画面层绑定、解码已出视频格式且播放器
     * READY/在播，就把首帧视为可见。Media3 的 onRenderedFirstFrame 是单点易失事件，
     * 弱网、surface 重绑、切剧都可能漏发；每 90ms 兜一次，绝不长期停留在「有声无画」。
     */
    fun ensureFeedFirstFrameVisible() {
        promoteFirstFrameIfReady()
    }

    /**
     * 首帧兜底：Media3 1.11.1 的 [Player.Listener.onRenderedFirstFrame] 是单点易失事件——
     * surface 重绑（onOutputChanged → lowerFirstFrameState(NOT_RENDERED)）或弱网视频轨迟到时
     * 不会补发，而 prepare() 又无条件把 [firstFrameReady] 归零。若只凭该回调决定封面可见性，
     * 就会出现「声音在播（STATE_READY + isPlaying）、画面层 alpha=0、永久卡在全屏海报」。
     *
     * 当播放器已 READY 且视频轨格式就绪（videoFormat != null，说明已解出画面尺寸、正在/即将出画），
     * 且 feed 画面层已绑定 surface 时，主动把首帧置为可见。正常起播时 onRenderedFirstFrame 更早
     * 置位，兜底无副作用；只在回调丢失时救回画面。
     */
    private fun promoteFirstFrameIfReady() {
        if (released || firstFrameReady) return
        val promoted = feedPromotedOutput
        if (promoted != null) {
            if (promoted.slot.player == null) clearFeedPromotedOutput()
            else {
                // 暖槽首帧已在 TextureView 上渲染，封面/暖帧判断直接放行。
                firstFrameReady = true
                firstFrameEverRendered = true
                return
            }
        }
        if (!feedSurfaceAttached) return
        val exo = player ?: return
        // 画面层仍绑在旧实例上时不能置位（否则撤掉封面只露出黑屏/旧画面）。
        if (feedSurfaceView?.player !== exo) return
        // 当前媒体项必须就是本轮准备的那一集：切剧 clearMediaItems 后、新集 attach 前，
        // 旧剧的 videoFormat / READY 都可能还没清干净，不能拿它们给新页放行。
        val expectedMediaId = episodes.getOrNull(index) ?: return
        if (exo.currentMediaItem?.mediaId != expectedMediaId) return
        val hasVideo = exo.videoFormat != null ||
            (exo.videoSize.width > 0 && exo.videoSize.height > 0) ||
            runCatching { exo.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO) }.getOrDefault(false)
        if (!hasVideo || !(exo.playbackState == Player.STATE_READY || exo.isPlaying)) {
            // 尚未进入可出画状态：清掉旧计时，等下一次 READY/心跳重新开始计。
            firstFrameSettleAt = 0L
            return
        }
        // READY 只代表媒体可播，不代表首帧已经提交到 TextureView（通常早一个渲染周期）。
        // 先观察到首次 READY/在播，再等一段渲染宽限；期间 onRenderedFirstFrame 正常到达会
        // 直接置位，兜底不会抢跑，也就不会把上一部剧的残留画面先放出来。
        val now = SystemClock.elapsedRealtime()
        if (firstFrameSettleAt == 0L) {
            firstFrameSettleAt = now
            return
        }
        if (now - firstFrameSettleAt < FEED_FIRST_FRAME_FALLBACK_MS) return
        firstFrameReady = true
        if (!firstFrameEverRendered) {
            firstFrameEverRendered = true
            openFirstFrameGate()
        }
        renderedFirstFrame[exo] = true
        markPageFrame(exo)
        // TV 端恢复正式版语义：首帧后立即切稳态大缓冲（远端同款）。
        if (isTvDevice()) loadControl.endFastStart() else loadControl.beginLite()
        scheduleSteadyBuffer(exo, index)
        PlaybackDiagnostics.event(
            "FEED_FIRST_FRAME_FALLBACK",
            "promote firstFrameReady on READY+videoFormat (onRenderedFirstFrame lost)",
            mapOf("episodeIndex" to index, "positionMs" to exo.currentPosition),
        )
        if (auxPreloadEnabled) ensureAuxAround(index)
    }

    private fun friendlyError(error: PlaybackException): String {
        val raw = (error.cause?.message ?: error.message).orEmpty()
        return when {
            error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED ->
                "视频解码中断，已尝试自动恢复。请重试或换一集"
            error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ->
                "当前设备无法解码该视频，可尝试降低清晰度"
            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED -> "网络连接中断，请检查网络后重试"
            error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> "视频服务器返回异常，请稍后重试"
            raw.contains("分段", true) -> raw
            else -> "播放失败：${raw.take(80)}"
        }
    }

    fun prepare(targetIndex: Int, startMs: Long, forceNormal: Boolean = false, silent: Boolean = false) {
        if (released) return
        if (targetIndex !in episodes.indices) return
        // 帧停滞看门狗按「当前集」计时：新一轮 prepare 必须先清零旧集最后一帧时间戳，
        // 否则旧集帧时间戳留到新集 READY 后，会立刻被判成「静默十几秒」→ seek → 重建，
        // 强网正常切集也会被误杀（18:23 日志 12s 静默后 VIDEO_STALL_ESCALATE 即此）。
        resetFrameStall()
        // 新一轮准备作废上一次弱网降档的等待观察，避免把旧档位的光测分辨率记到新流上。
        weakNetObserveNextReadyCap = 0
        // 即将换集：取消尚未执行的延迟扩预读，旧流立刻停预读，避免继续抢新集带宽。
        pendingWidenAhead?.let { mainHandler.removeCallbacks(it) }
        pendingWidenAhead = null
        pendingSteadyBuffer?.let { mainHandler.removeCallbacks(it) }
        pendingSteadyBuffer = null
        // TV 端恢复正式版：旧流不做主动停预读（延迟退役 close 时自然停止，远端同款）。
        if (!isTvDevice()) remote?.let { runCatching { it.pauseAhead() } }
        // 起播优先：压制后台弹幕预热，把 JS runtime 并发让给取流与首帧。
        DanmakuCache.notePlaybackStarted()
        // 冷起播第一层首帧前挂起所有后台 JS（详情/弹幕/账号/目录/剧内预热），
        // 让首集 resolveMedia 独占弱网带宽；首帧出画后立即放行，连切不再触发。
        // TV 端恢复正式版：不开首帧门禁（远端无此机制），后台 JS 一律正常调度。
        if (!isTvDevice() && !firstFrameEverRendered && startMs == 0L) holdFirstFrameGate()
        // 新一轮准备重置首帧状态：递增 generation、归零 ready，保证首帧事件与当前剧/集对应。
        firstFrameGeneration += 1
        firstFrameReady = false
        firstFrameSettleAt = 0L
        mainPrepareAt = SystemClock.elapsedRealtime()
        firstFrameGatePosted = false
        // 剧内 5 集批地址预热前移到起播之前（不阻塞本次取流，全部走 JsPriority.BACKGROUND）：
        // 之前放在 STATE_READY 之后再 delay 350ms，晚于 queueNextEpisode 的第 2 集现场解析，
        // 导致起播后马上点下一集仍要现跑 resolveMedia。暗场共享会话由 warmImmersiveNeighbors 负责。
        // 第二层（含从暗场首页进来的共享会话）必须补后续集地址预热：
        // 共享会话是 startupMode+singleViewMode，以前这里直接把预热跳过了，连切只能靠
        // 单路邻槽现场解析；auxPreloadEnabled 为 true 时不再跳过。
        if (!startupMode || !singleViewMode || auxPreloadEnabled) {
            // 第二层：先让邻槽/深集预取以交互优先级拿到单飞权，再发后台地址预热（见 scheduleEpisodeWarm）。
            scheduleEpisodeWarm(targetIndex, if (auxPreloadEnabled) AUX_WARM_PRIORITY_DELAY_MS else 0L)
        }
        PlaybackDiagnostics.event("PREPARE_BEGIN", "prepare target=${targetIndex + 1}", mapOf(
            "fromIndex" to index, "targetIndex" to targetIndex, "startMs" to startMs,
            "queuedIndex" to queuedIndex, "queuePreparingIndex" to queuePreparingIndex,
        ))
        // 任何一次新的准备都让之前挂着的解码恢复、跨季取季任务作废，
        // 避免用户在跨季 IO 期间手动切集后，迟到的下一季结果覆盖当前播放。
        recoveryToken += 1
        crossSeasonToken += 1
        // 新 prepare 立即作废上一轮阻塞取流，即使 coroutine cancel 不能中断底层 IO。
        loadGeneration += 1
        loadJob?.cancel()
        loadJob = null
        // 强弱网统一：槽位刚挂上 MediaSource、首帧还没解出来时绝不能直接晋升：
        // 17:19 弱网日志 8 次 AUX_PROMOTE 有 7 次 firstFrameReady=false、state=BUFFERING，
        // 正是因为 AUX_READY 只代表开始拉首块、不代表首帧已出。先冻结旧主把带宽让给目标槽，
        // 等真正解出首帧再主备互换，切过去直接出画（强网同样等，彻底 0 缓冲）。
        if (!forceNormal && startMs == 0L && auxPreloadEnabled &&
            auxSlotAwaitingFirstFrame(targetIndex) &&
            tryTakeOverPendingAux(targetIndex, startMs, awaitFirstFrame = true)
        ) {
            return
        }
        // 第一层切剧命中暖槽：与第二层 auxSlots 主备互换同构，直接把已出第 0 帧的
        // ExoPlayer/RemoteVideo 晋升为主路，零取流、零重建解码器、零首帧空窗。
        if (!forceNormal && startMs == 0L && startupMode && !auxPreloadEnabled &&
            targetIndex == 0 && promoteWarmFeedSeries(episodes[0])
        ) {
            return
        }
        // 第二层相邻集预渲染命中（对齐官方 f/g 主备互换）：直接晋升预渲染槽，零取流零缓冲。
        if (!forceNormal && startMs == 0L && auxPreloadEnabled && tryPromotePreload(targetIndex)) {
            return
        }
        // 回切命中已播池（上一集暂停实例）：pull + resume，零取流零缓冲。
        if (!forceNormal && startMs == 0L && auxPreloadEnabled && tryResumeShared(targetIndex, startMs)) {
            return
        }
        // 极端连切：目标集的邻槽还在解析（尚未 setMediaSource）时接管等待，不取消重解析；
        // 等槽把媒体源挂上后仍走主备互换（期间旧主暂停但保留画面）。
        if (!forceNormal && startMs == 0L && auxPreloadEnabled && tryTakeOverPendingAux(targetIndex, startMs)) {
            return
        }
        // 目标正是同一播放器 playlist 里预载好的下一集，直接前进，不重建。
        if (!forceNormal && startMs == 0L && switchToQueued(targetIndex)) {
            loadControl.endFastStart()
            return
        }
        prepareNormal(targetIndex, startMs, silent)
    }

    /**
     * 新一集开始：只清上一集专属的临时降档/重试状态。
     * 绝不触碰用户设定 [Library.maxQuality] 与当前弱网上限 [weakNetQualityCap]，
     * 否则会把用户选择或正在生效的网络限制误清掉。
     */
    private fun resetEpisodeQualityState() {
        autoDowngraded = false
        qualityOverride = null
        nonAlignedDowngraded = false
        failedQualityLabel = ""
        decodeRetries = 0
        sourceRetries = 0
        errorKind = ""
    }

    /**
     * 真正完成一次切集后，统一复位上一集累积的弱网证据：
     *  - 检测器的恢复/降档确认计时与稳定窗口；
     *  - 上一集慢首块证据（slowFirstChunkAt）；
     *  - 上一集重缓冲统计、误判计数与换档暂停窗口（resetWeakNetworkRuntime）。
     * 只清上一集证据：用户清晰度设置与当前已生效的 [weakNetQualityCap] 跨集保留，网络仍弱时
     * 下一集继续按低档取流。同一集身份的重复调用由 [EpisodeWeakNetResetState] 幂等跳过，
     * 避免外层切剧与内层预载晋升/已播池回切在同一轮里重复复位。
     */
    private fun resetWeakNetworkForEpisodeSwitch(targetIndex: Int = index) {
        weakNetEpisodeReset.resetForEpisodeSwitch(
            seriesId = series.id,
            episodeId = episodes.getOrNull(targetIndex).orEmpty(),
            episodeIndex = targetIndex,
        )
    }

    /**
     * 常规取流路径（非预渲染命中）：接管队列预载或读取邻集预解析缓存（没有则现解析）→ attach。
     * 与顶层 [prepare] 拆开，便于预渲染槽等待路径在失败时回落到这里。
     */
    private fun prepareNormal(targetIndex: Int, startMs: Long, silent: Boolean = false) {
        if (released) return
        // 先记录来源集号：后续状态更新会改写 index，跨集判定必须基于切换前的值。
        val fromIndex = index
        val switchingEpisode = fromIndex != targetIndex
        // 未命中暖槽、走常规取流：解除贴图输出接管，让主画面层重新承载播放器。
        clearFeedPromotedOutput()
        switchingTo = -1
        // 用户抢先点下一集时，+1 的预载往往还在解析/建连中。接管这条在途预载，
        // 而不是 discardQueue 取消它再现场重解析一遍——后者正是「每集都要解析缓冲」的根因。
        val inflight = queueInFlight?.takeIf { queuePreparingIndex == targetIndex && it.isActive }
        if (inflight != null) queueInFlight = null
        // 完全首帧优先：切剧/手动切集首帧前 0 起播阈值、100ms/400ms，只等第 0 帧；
        // onRenderedFirstFrame 出画后立即 beginLite() 边播边缓冲。
        // TV 端恢复正式版语义：首帧前 fast 档、首帧后稳态档（远端同款）。
        if (isTvDevice()) loadControl.beginFastStart() else loadControl.beginFirstFrame()
        val episodeId = episodes[targetIndex]
        // 消费待避让地址：仅当它属于本集时才用，防止切集后把上一集的死地址传给新集。
        // 走到这里说明不会走上面的 playlist 队列接管捷径，确实要重新取流。
        val avoidForThis = pendingAvoidUrl?.takeIf { it.first == episodeKey(episodeId) }?.second
        if (avoidForThis != null) pendingAvoidUrl = null
        if (switchingEpisode) {
            // 换集重新给一次降档机会：上一集被降档不代表这一集也不行。
            resetEpisodeQualityState()
            // 弱网档位本身跨集保留：网络仍弱时下一集直接按低档取流，避免每集都先缓冲再降。
            // 但上一集的恢复计时与慢首块证据不跨集：新集网络恢复时从这一集重新累计稳定窗口，
            // 不会因为上一集已跑了一部分恢复计时而提前升档，也不会被旧慢首块证据拖住恢复。
            resetWeakNetworkForEpisodeSwitch(targetIndex)
        }
        // 本轮主播放取流登记证据归属；同集重试也会换新代际，旧主播放流迟到完成不再能写入。
        val slowEvidence = weakNetEpisodeReset.beginPrimaryPlayback(
            seriesId = series.id,
            episodeId = episodeId,
            episodeIndex = targetIndex,
        )
        if (switchingEpisode || duration > 0 || position > 0) saveLeavingEpisode(targetIndex)
        index = targetIndex
        // 非预渲染命中（跨集跳转/恢复/换清晰度）：超出首帧池覆盖范围的跳转才清空旧窗口。
        // 连续快切（|Δ| <= 3）绝不能清：否则每集都从零重新解析，池里已出首帧的目标
        // 和正在下载首块的槽被一并取消，永远追不上连切节奏。
        if (auxPreloadEnabled) {
            if (kotlin.math.abs(targetIndex - fromIndex) > AUX_SLOT_COUNT - 1) {
                clearAllAuxSlots()
                clearAuxPreparedCache()
                clearSharePool()
            }
            // 旧主立刻要 stop/clear，先摘掉第二层各页面的 surface 绑定，避免新页闪出上一集尾帧
            // （新集 attach 完成后再由 refreshPagePlayers 重新绑回主播放器）。
            detachPageViews()
            pagePlayers.clear()
        }
        error = null
        buffering = true
        ready = false
        position = startMs.coerceAtLeast(0L)
        duration = 0L
        loadingLabel = if (silent) {
            pendingPrepareLabel = null
            "" // 自动连播/过期重取：静默重解析，不弹遮挡最后一帧的提示
        } else {
            pendingPrepareLabel?.also { pendingPrepareLabel = null }
                ?: if (inflight != null) "正在切换第 ${targetIndex + 1} 集" else "正在解析第 ${targetIndex + 1} 集"
        }
        loadJob?.cancel()
        stopDanmaku()
        danmakuLoaded = 0
        // 先停止并清空旧 MediaSource，再关闭其 RemoteVideo，避免旧数据源仍在读取时断流。
        player?.let { exo ->
            PlaybackDiagnostics.event("PLAYER_CLEAR_BEGIN", "stop and clear before prepare", mapOf("mediaItemCount" to exo.mediaItemCount, "currentMediaItemIndex" to exo.currentMediaItemIndex))
            runCatching { exo.playWhenReady = false }
            runCatching { exo.stop() }
            runCatching { exo.clearMediaItems() }
            PlaybackDiagnostics.event("PLAYER_CLEAR_END", "media items cleared")
        }
        // clearMediaItems() 会异步释放 MediaSource/DataSource；旧 RemoteVideo 延迟退役，
        // 给正在退出的读取回调留出收尾窗口，避免切集瞬间把旧流强制 close。
        // TV 端恢复正式版：旧流不做主动停预读（延迟退役 close 时自然停止，远端同款）。
        if (!isTvDevice()) remote?.let { runCatching { it.pauseAhead() } }
        remote?.let(::releaseSoon)
        remote = null
        if (inflight != null) {
            // 保留在途预载协程，只清掉已追加进 playlist 的旧引用，避免误取消正在解析的下一集。
            queuedIndex = -1
            queuedStream = null
            queuedAppended = false
        } else {
            discardQueue()
        }
        player?.let(::applyPlaylistPolicy)
        val requestGeneration = loadGeneration
        loadJob = scope.launch {
            // Retain ownership outside withContext: cancellation may win during dispatch back to Main.
            val pending = AtomicReference<PreparedStream?>(null)
            val selfJob = coroutineContext[Job]
            val creating = AtomicReference<RemoteVideo?>(null)
            selfJob.abortRemoteOnCancel(creating)
            try {
                // 本集目标档位：换集时只跟随用户设定 + 当前弱网档位，不继承上一集的临时降档；
                // 同一集内重取（解码降档/地址失效/弱网换档）则保留本集降档与弱网叠加。
                fun targetQuality(): Int =
                    if (switchingEpisode) desiredQuality else effectiveQuality

                fun usableCached(prepared: PreparedStream?): PreparedStream? {
                    if (prepared == null) return null
                    val expected = targetQuality()
                    if (qualityMatches(prepared.requestedQuality, expected)) return prepared
                    PlaybackDiagnostics.event("STREAM_CACHE_QUALITY_MISMATCH", "cached preload quality stale", mapOf(
                        "targetIndex" to targetIndex, "requestedQuality" to prepared.requestedQuality,
                        "targetQuality" to expected,
                    ))
                    closeRemote(prepared.video)
                    return null
                }

                // 邻集深度预取已解析并预热首块的流：主路切过去直接接管，不再现解析。
                var cached = if (inflight == null) usableCached(takeCachedPrepared(episodeId)) else null
                if (cached == null && inflight == null) {
                    // 深度预取在途（地址已解析、首块正在下）：等它落缓存后直接接管，
                    // 绝不另起一路重复下同一集的首块（日志里同集两次 STREAM_PREPARED 各下 512KB）。
                    val flight = auxPrefetchJobs[auxCacheKey(episodeId)]?.takeIf {
                        it.index == targetIndex && it.job.isActive
                    }
                    if (flight != null) {
                        PlaybackDiagnostics.event("AUX_AWAIT_PREFETCH", "await in-flight deep prefetch for main", mapOf(
                            "targetIndex" to targetIndex, "episodeId" to episodeId,
                        ))
                        flight.job.join()
                        cached = usableCached(takeCachedPrepared(episodeId))
                    }
                }
                val ready = cached
                if (ready != null) pending.set(ready)
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        if (inflight != null) {
                            PlaybackDiagnostics.event("QUEUE_TAKEOVER", "await inflight next-episode preload", mapOf("targetIndex" to targetIndex))
                            val awaited = inflight.await()
                            val expected = targetQuality()
                            if (qualityMatches(awaited.requestedQuality, expected)) {
                                awaited
                            } else {
                                // 在途队列流按旧档位启动（如自动降档升回后），接管前必须作废并重新取流，
                                // 否则下一集会直接播放旧的低档流。重取显式使用当前目标档位，
                                // 绝不用 effectiveQuality 兜底而继承上一集的 qualityOverride。
                                PlaybackDiagnostics.event("QUEUE_QUALITY_MISMATCH", "inflight preload quality stale", mapOf(
                                    "targetIndex" to targetIndex, "requestedQuality" to awaited.requestedQuality,
                                    "desiredQuality" to desiredQuality, "targetQuality" to expected,
                                ))
                                closeRemote(awaited.video)
                                createPreparedStream(
                                    repository.http, episodeId, primaryPlayback = true, avoidUrl = avoidForThis,
                                    qualityHint = expected,
                                    cancelCheck = { selfJob?.isActive == false },
                                    onVideoCreated = { creating.set(it) },
                                    slowEvidence = slowEvidence,
                                )
                            }
                        } else if (ready != null) {
                            PlaybackDiagnostics.event("STREAM_CACHE_HIT", "take prefetched neighbor stream", mapOf(
                                "targetIndex" to targetIndex, "episodeId" to episodeId,
                            ))
                            ready
                        } else {
                            createPreparedStream(
                                repository.http, episodeId, primaryPlayback = true, avoidUrl = avoidForThis,
                                qualityHint = targetQuality(),
                                cancelCheck = { selfJob?.isActive == false },
                                onVideoCreated = { creating.set(it) },
                                slowEvidence = slowEvidence,
                            )
                        }
                    }.also { r ->
                        val used = r.getOrNull()
                        val previous = pending.getAndSet(used)
                        if (previous != null && previous !== used) {
                            closeRemote(previous.video)
                        }
                    }
                }
                // 结果所有权已交给 pending/remote，取消保护不再代管，避免误关正在播放的流。
                creating.set(null)
                if (released || loadGeneration != requestGeneration) return@launch
                result.onSuccess { preparedStream ->
                    // 换集前清一次上一集残留的降档/重试状态；等流期间旧播放器若迟到报错，
                    // 也不能把旧集的 qualityOverride / autoDowngraded 带到新集。
                    if (switchingEpisode) {
                        resetEpisodeQualityState()
                        nonAlignedDowngraded = preparedStream.greenDowngraded
                    }
                    qualityLabel = preparedStream.quality
                    currentStreamRequestedQuality = preparedStream.requestedQuality
                    if (autoDowngraded && !softwareDecoderForced &&
                        failedQualityLabel.isNotEmpty() && preparedStream.quality == failedQualityLabel
                    ) {
                        PlayerLog.warn("降档未换流（${preparedStream.quality}），直接切软解")
                        pending.compareAndSet(preparedStream, null)
                        closeRemote(preparedStream.video)
                        rebuildForDecoderIssue(softwareOnly = true)
                        return@onSuccess
                    }
                    remote = preparedStream.video
                    pending.compareAndSet(preparedStream, null)
                    attach(preparedStream.video, targetIndex, startMs)
                    // 深度预取只预读了首块；成为主路并稳定播放后再扩预读，避免连续切集时抢邻集首块带宽。
                    // TV 端恢复正式版：预读窗口保持创建时的固定值，不动态扩窗（远端无 widen）。
                    if (!isTvDevice() && ready != null && preparedStream.video === ready.video) {
                        scheduleWidenAhead(player, targetIndex, preparedStream.video)
                    }
                }.onFailure { failure ->
                    val message = failure.message.orEmpty()
                    val fatal = message.contains("不支持", true) || message.contains("解码", true) ||
                        message.contains("未缓存", true) || message.contains("尚未缓存", true)
                    // 解析自愈：进第二层 / 切集后的首次解析（createPreparedStream → resolveMedia）
                    // 一旦失败，旧实现直接置 error 卡死，用户只能反复手点「重试」——即「不自愈、
                    // 一直解析」。这里对齐播放中地址失效的 source retry：非致命失败做有限次退避
                    // 重试 + 让地址缓存失效换线；次数封顶，避免真的无限解析。
                    if (!fatal && sourceRetries < MAX_SOURCE_RETRIES &&
                        !released && loadGeneration == requestGeneration
                    ) {
                        sourceRetries += 1
                        val token = ++recoveryToken
                        error = null
                        errorKind = ""
                        buffering = true
                        loadingLabel = "解析未成功，正在重试 ${sourceRetries}/${MAX_SOURCE_RETRIES}"
                        PlaybackDiagnostics.event("RESOLVE_RETRY", "解析失败自愈重试", mapOf(
                            "episodeIndex" to targetIndex,
                            "attempt" to sourceRetries,
                            "reason" to message.take(160),
                        ))
                        invalidateStreamAddress()
                        mainHandler.postDelayed({
                            if (released || loadGeneration != requestGeneration || recoveryToken != token) return@postDelayed
                            prepare(targetIndex, startMs)
                        }, SOURCE_RETRY_BASE_MS * sourceRetries)
                    } else {
                        buffering = false
                        error = when {
                            fatal -> message
                            else -> "无法获取播放地址：${message.takeIf { it.isNotBlank() } ?: "未知错误"}"
                        }
                        // 解析最终失败（自动重试已用尽）：立即放行首帧闸门，
                        // 不让详情/弹幕/账号等后台 JS 空等到 12s 超时兜底。
                        if (!firstFrameEverRendered) openFirstFrameGate()
                    }
                }
            } finally {
                pending.getAndSet(null)?.video?.let(::closeRemote)
            }
        }
    }

    private fun attach(prepared: RemoteVideo, targetIndex: Int, startMs: Long) {
        if (released) {
            closeRemote(prepared)
            return
        }
        val exo = player
        if (exo == null) {
            closeRemote(prepared)
            buffering = false
            error = "播放器尚未初始化，请重试"
            if (!firstFrameEverRendered) openFirstFrameGate()
            return
        }
        try {
            renderedFirstFrame.remove(exo)
            resetFrameStall()
            exo.setMediaSource(episodeSource(episodes[targetIndex], prepared))
            if (startMs > 0L) exo.seekTo(startMs)
            exo.prepare()
            // 离页暂停后异步 attach 不自动起播：否则会顶掉切 tab 时的暂停，后台偷偷播放。
            exo.playWhenReady = allowAutoPlay()
            exo.setPlaybackSpeed(speed)
            // 这里不清 loadingLabel：attach 后往往还要重新缓冲数秒才真正出画，
            // 换档/切集提示保留到首帧渲染或 STATE_READY 由 clearSwitchLoadingLabel() 撤掉，
            // 避免「提示只闪一下、剩下十秒黑屏干等」。
            // 普通取流 attach 完成：第二层当前页重新绑回主播放器（预渲染未命中路径的页面恢复）。
            // 与 MyDouyin 在 session 解析完成后立刻 prefetchNext 一致：主路一挂上 MediaSource
            // 就马上启动邻集预渲染与更远集预解析，不等主路 READY。
            if (auxPreloadEnabled) {
                refreshPagePlayers()
                ensureAuxAround(targetIndex)
            }
        } catch (problem: Exception) {
            // MediaSource/Player 可能在切页或重建边界失效；把异常收敛到播放错误状态，
            // 不让 IllegalStateException 从主线程直接导致应用闪退。
            runCatching { exo.stop() }
            runCatching { exo.clearMediaItems() }
            if (remote === prepared) {
                remote = null
                releaseSoon(prepared)
            } else {
                closeRemote(prepared)
            }
            buffering = false
            ready = false
            playing = false
            error = "播放器准备失败：${problem.message ?: problem::class.java.simpleName}"
            // 起播失败（非正常出画）同样立即放行首帧闸门，避免后台 JS 被挂到 12s 超时。
            if (!firstFrameEverRendered) openFirstFrameGate()
            PlayerLog.error("attach 失败：${problem::class.java.simpleName}: ${problem.message}")
        }
    }

    // ------------------------------------------------------------ 第二层相邻集预渲染

    /** 触发剧内后续集地址预热；同一集只触发一次，避免每次重组/刷新重复下发。 */
    private fun notifyEpisodeWarm(targetIndex: Int) {
        val callback = onEpisodeReady ?: return
        if (targetIndex !in episodes.indices) return
        val key = "${series.id}|$targetIndex|${episodes.getOrNull(targetIndex).orEmpty()}"
        if (key == upcomingWarmKey) return
        upcomingWarmKey = key
        callback(series.id, episodes, targetIndex)
    }

    /**
     * 第二层延迟发后台地址预热：等邻槽/深集预取的交互调用先占住同集单飞，
     * 避免后台 prefetch 抢先成为在途调用、把邻槽解析拖进 BACKGROUND 队列。
     */
    private fun scheduleEpisodeWarm(targetIndex: Int, delayMs: Long) {
        if (delayMs <= 0L) {
            notifyEpisodeWarm(targetIndex)
            return
        }
        mainHandler.postDelayed({
            if (!released && index == targetIndex) notifyEpisodeWarm(targetIndex)
        }, delayMs)
    }

    /**
     * 开关第二层相邻集预渲染（由 MobileEpisodePager 的 DisposableEffect 驱动）。
     * 开启后维持 index-1、index+1 两个常驻预渲染槽；关闭只清内容与页面映射、保留实例复用。
     */
    fun setAuxPreloadEnabled(enabled: Boolean) {
        if (released) return
        if (auxPreloadEnabled == enabled) {
            if (enabled) {
                ensureAuxAround(index)
                scheduleEpisodeWarm(index, AUX_WARM_PRIORITY_DELAY_MS)
            }
            return
        }
        auxPreloadEnabled = enabled
        PlaybackDiagnostics.event("AUX_TOGGLE", "aux preload enabled=$enabled", mapOf("episodeIndex" to index))
        if (enabled) {
            // 第二层切换全部走预渲染槽：第一层遗留的单播放器 playlist 队列（可能已追加下一集）
            // 不能直接丢掉——如果它正在预载下一集，把在途结果转交邻集缓存，避免切过去又要
            // 重新解析/下载一遍（之前正是这里把已经起跑的下一集作废，造成连切第一下必卡）。
            if (!handoffQueueToAux()) discardQueue()
            // 先让邻槽/深集预取以交互优先级起跑（单飞占位），再发后续集地址预热：
            // 顺序反了的话地址预热会先抢到同集的单飞权并以 BACKGROUND 排进 JS 闸门，
            // 邻槽只能等它慢解析（日志里暖机窗口在进第二层瞬间发 5 个后台 resolveMedia）。
            ensureAuxAround(index)
            scheduleEpisodeWarm(index, AUX_WARM_PRIORITY_DELAY_MS)
        } else {
            clearAllAuxSlots()
            clearAuxPreparedCache()
            clearSharePool()
            // 退出第二层先把页面 surface 摘下再清映射，避免离开动画期间残留上一帧。
            refreshPagePlayers()
            // 回到第一层恢复单播放器 playlist 预载（主路此时已就绪，不会再触发 STATE_READY）。
            if (ready && error == null) {
                queueNextEpisode(index)
                if (com.hongguotv.nativeapp.DeviceFormDetector.detect(context) !=
                    com.hongguotv.nativeapp.DeviceForm.TV
                ) {
                    queuePreviousEpisode(index)
                }
            }
        }
    }

    /**
     * 5 路首帧预渲染池窗口：按最近切集方向排布顺向 +1/+2/+3/+4，再补逆向 -1。
     * 顺序即优先级：链式模式下先出 +1 首帧，再依次 +2 → +3 → +4 → -1，
     * 连续快切前 5 下都能命中已出画实例，且任意时刻只有一路在下载首块。
     */
    /**
     * TV 端行为分流判定。必须是无委托的即时计算（结果缓存在私有 companion object）：
     * 冷启动会在 PlayerSession 构造期间直接起播首集（<init> → prepare → 本判定），
     * 实例 `by lazy` 的委托字段在构造期尚未赋值，访问即 NPE（08:31 崩溃根因）。
     */
    private fun isTvDevice(): Boolean {
        cachedTvDevice?.let { return it }
        val tv = runCatching {
            com.hongguotv.nativeapp.DeviceFormDetector.detect(context) ==
                com.hongguotv.nativeapp.DeviceForm.TV
        }.getOrDefault(false)
        cachedTvDevice = tv
        return tv
    }

    /**
     * 低内存设备判定（结果同进程缓存）：低内存设备上多路并行预渲染的解码器/内存压力
     * 远高于常规设备，暖槽与第二层并行路数初始即减半，运行时成败降级仍逐级生效。
     */
    private fun lowRamDevice(): Boolean {
        cachedLowRam?.let { return it }
        val low = runCatching {
            (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)
                ?.isLowRamDevice == true
        }.getOrDefault(false)
        cachedLowRam = low
        return low
    }

    /** TV 端按硬件声明解码实例数推算的槽位上限（首次探测后缓存，避免切集瞬间 format 未到导致抖动）。 */
    private var tvAuxSlotLimitCache = -1

    /**
     * 当前设备允许同时持有的首帧预渲染槽数。
     *
     * 手机沿用 5 路统一并发；电视端很多盒子只声明 1~2 路硬解，主路之外再开太多会抢走
     * 主解码器（严重时 native abort），所以按「系统声明实例数 - 主路 1 路」保守收敛。
     * 主路真实分辨率/编码还没拿到（冷起播瞬间）时先返回 0，等首帧出画后再启动邻槽。
     */
    private fun auxSlotLimit(): Int {
        if (!isTvDevice()) {
            // 弱网档位下按档位收敛邻集预载并发：720（轻度受限）2 路，≤540（更严档）1 路，
            // 绝不在弱网下开满 5 路去和主路抢带宽（日志里切集瞬间 5 路邻槽同时拉流）。
            // 低内存设备仍压到 1 路：2 路是弱网并发上限，不是给低内存机放开解码器的许可。
            val weakLimit = WeakNetworkPolicy.auxPreloadSlotLimit(weakNetQualityCap)
            if (weakLimit > 0) return if (lowRamDevice()) 1 else weakLimit
            // 未降档但刚发生过重缓冲或带宽受限：只预热最近 1 集。
            val recentBuffer = weakNetLastMainBufferAtMs > 0L &&
                SystemClock.elapsedRealtime() - weakNetLastMainBufferAtMs < AUX_SHRINK_WINDOW_AFTER_STALL_MS
            if (recentBuffer || constrainedNetwork()) return 1
            // 低内存设备：第二层并行路数减半（而非一刀切关闭），缓解多实例解码器与内存压力。
            return if (lowRamDevice()) (AUX_SLOT_COUNT + 1) / 2 else AUX_SLOT_COUNT
        }
        // 已探测过「设备不支持并发」或邻槽解码失败降级过的，本次会话不再开启（避免反复抢主路解码器）。
        if (tvAuxSlotLimitCache == 0) return 0
        val format = player?.videoFormat
        if (format != null && format.width >= 16 && format.height >= 16) {
            val max = DecoderCapacity.maxInstances(
                format.sampleMimeType, format.width, format.height,
            )
            tvAuxSlotLimitCache = (max - 1).coerceIn(0, AUX_SLOT_COUNT)
        }
        return tvAuxSlotLimitCache.coerceAtLeast(0)
    }

    private fun auxWindow(center: Int): List<Int> {
        val limit = auxSlotLimit()
        if (limit <= 0) return emptyList()
        val dir = auxDirection
        val ordered = listOf(
            center + dir, center + 2 * dir, center + 3 * dir, center + 4 * dir, center - dir,
        )
        return LinkedHashSet(ordered.filter { it in episodes.indices }).toList().take(limit)
    }

    /**
     * 维护多路首帧预渲染池：每个目标集各自占一路独立 ExoPlayer，
     * 只拉首块解码第 0 帧就立刻暂停（不过度缓冲）；切集时主备互换、命中即出画。
     *
     * 槽位按 episodeIndex 稳定绑定：连切/方向改变只补齐缺失目标，绝不取消已持有或
     * 正在下载首块的槽（单路时代每次方向变化都会把唯一槽顶掉，导致永远追不上连切）。
     * 强弱网完全统一：主路冷起播首帧出画前池不启动，全带宽给第一层；
     * 首帧出画后 5 路**并行**起跑（+1/+2/+3/+4/-1），每路各自解出第 0 帧即冻结零缓冲，
     * 切集后由首帧回调/切集路径自动补齐缺位，始终保持 5 路满载首帧。
     */
    private fun ensureAuxAround(center: Int) {
        if (released || !auxPreloadEnabled) return
        if (center !in episodes.indices) return
        // 主路尚未挂上媒体源（新开会话首次解析中）时先不抢 JS/带宽；attach 完成后会再次调用。
        if (player?.currentMediaItem == null && !ready) return
        if (!auxColdGateUsed && !firstFrameReady && mainPrepareAt > 0L) {
            val coldElapsed = SystemClock.elapsedRealtime() - mainPrepareAt
            if (coldElapsed < AUX_COLD_WAIT_MAIN_FRAME_MS) {
                if (!firstFrameGatePosted) {
                    firstFrameGatePosted = true
                    mainHandler.postDelayed({
                        firstFrameGatePosted = false
                        if (!released && !firstFrameReady) {
                            auxColdGateUsed = true
                            ensureAuxAround(center)
                        }
                    }, AUX_COLD_WAIT_MAIN_FRAME_MS)
                }
                return
            }
        }
        auxColdGateUsed = true
        val limit = auxSlotLimit()
        val targets = auxWindow(center)
        if (limit <= 0 || targets.isEmpty()) {
            clearAllAuxSlots()
            refreshPagePlayers()
            return
        }
        fun slotValidFor(slot: PreloadSlot, target: Int): Boolean {
            val id = episodes[target]
            return slot.episodeIndex == target && slot.episodeId == id && !slot.failed && slot.isFresh() &&
                matchesDesiredQuality(slot.requestedQuality) &&
                slot.exo.playerError == null && (slot.remote != null || slot.job?.isActive == true)
        }
        fun priorityOf(idx: Int): Int = targets.indexOf(idx).let { if (it >= 0) it else Int.MAX_VALUE }
        // 1) 窗口之外且还没出首帧的槽一律清空取消（含在途），不占带宽；
        //    已解出首帧的槽是冻结态零带宽资产，先保留（槽位不够时下面再回收）。
        val now = SystemClock.elapsedRealtime()
        for (slot in auxSlots) {
            // 档位与当前期望不符（用户换清晰度/弱网档位变化）：旧档位流一律作废，避免晋升时降档。
            if (slot.episodeIndex >= 0 && !matchesDesiredQuality(slot.requestedQuality)) {
                clearAuxSlot(slot)
                continue
            }
            // 冻结槽（已出首帧）零带宽保留，但流地址同样有签发有效期：超期只清内容与 remote、
            // 复用同一个 ExoPlayer/SurfaceView 错峰重备，不重建播放器、不抢解码器。
            if (slot.remote != null && slot.issuedAtElapsedMs > 0L &&
                now - slot.issuedAtElapsedMs > PREPARED_STREAM_TTL_MS
            ) {
                PlaybackDiagnostics.event("AUX_SLOT_STALE", "frozen neighbor slot expired", mapOf("targetIndex" to slot.episodeIndex))
                clearAuxSlot(slot)
            }
            if (slot.episodeIndex in targets) continue
            if (renderedFirstFrame[slot.exo] == true) continue
            clearAuxSlot(slot)
        }
        // 2) 窗口内所有还没有有效槽的目标按优先级错峰起跑（+1 立刻，其余依次 +350ms）。
        //    弱网换档后的 4s 验证窗口内暂不发起新预载：主路独享干净带宽，
        //    既能避免降档自激，也能据此确认是否误判；已出首帧的冻结槽不动。
        if (SystemClock.elapsedRealtime() >= auxPreloadPausedUntilMs) {
            for (target in targets) {
                if (auxSlots.any { slotValidFor(it, target) }) continue
                val reusable = auxSlots.firstOrNull { it.episodeIndex == target }
                    ?: auxSlots.firstOrNull {
                        it.episodeIndex !in targets && it.job?.isActive != true &&
                            renderedFirstFrame[it.exo] != true
                    }
                    ?: if (auxSlots.size < limit) {
                        newAuxSlot("g${auxSlots.size}").also { auxSlots += it }
                    } else {
                        // 槽满时先回收窗口外资产，其次回收未出首帧的槽，最后才动已出帧的槽。
                        auxSlots.filter { it.episodeIndex !in targets }.minByOrNull { priorityOf(it.episodeIndex) }
                            ?: auxSlots.filter { renderedFirstFrame[it.exo] != true }
                                .minByOrNull { priorityOf(it.episodeIndex) }
                            ?: auxSlots.minByOrNull { priorityOf(it.episodeIndex) }
                    }
                if (reusable == null) break
                loadAuxSlot(reusable, target, staggerMs = priorityOf(target) * AUX_STAGGER_MS)
            }
        }
        pruneAuxPrepared(center)
        scheduleAuxLookahead(center)
        refreshPagePlayers()
    }

    /**
     * 主路重缓冲时给主画面让带宽：取消所有「还没出首帧」的在途邻槽下载（close 会取消 OkHttp 在途 Range），
     * 并把新预载暂停窗口顺延到主路恢复并稳定之后；已出首帧的冻结槽不占网络，保留用于秒切。
     */
    private fun yieldAuxBandwidthForMainBuffer() {
        val now = SystemClock.elapsedRealtime()
        val resumeAt = now + AUX_PAUSE_ON_MAIN_STALL_MS
        if (resumeAt > auxPreloadPausedUntilMs) auxPreloadPausedUntilMs = resumeAt
        var removed = false
        for (slot in auxSlots.toList()) {
            if (renderedFirstFrame[slot.exo] != true) {
                clearAuxSlot(slot)
                removed = true
            }
        }
        if (removed) refreshPagePlayers()
    }

    /** Pager 手势阶段的提前预热提示：方向改变只调整窗口优先级，不清空在途首帧槽。 */
    fun hintPreloadPage(page: Int) {
        if (released || !auxPreloadEnabled || page !in episodes.indices) return
        if (page == index) return
        val dir = if (page > index) 1 else -1
        if (dir != auxDirection) {
            auxDirection = dir
            ensureAuxAround(index)
        }
    }

    private fun newAuxSlot(tag: String): PreloadSlot {
        val lc = FastStartLoadControl().apply { beginAux() }
        val exo = ExoPlayer.Builder(context)
            .waitForSlowCodecRelease(context)
            .setRenderersFactory(renderersFactory())
            .setBandwidthMeter(bandwidthMeter)
            .setLoadControl(lc)
            .build()
        trackPlayerResource(exo)
        val offscreen = createOffscreenSurfaceView()
        if (offscreen != null) runCatching { exo.setVideoSurfaceView(offscreen) }
        exo.addListener(firstFrameObserverFor(exo))
        // 辅助路全程静音、不申请音频焦点、不参与后台保活；只负责把邻集准备到首帧。
        runCatching { exo.setAudioAttributes(mediaAudioAttributes(), false) }
        runCatching { exo.setHandleAudioBecomingNoisy(false) }
        runCatching { exo.volume = 0f }
        runCatching { exo.playWhenReady = false }
        PlaybackDiagnostics.event("AUX_SLOT_NEW", "create aux player tag=$tag", mapOf("episodeIndex" to index))
        return PreloadSlot(exo, lc, offscreen).apply { offscreenActive = offscreen != null }
    }

    /** 离屏 SurfaceView：挂在 decorView 上的 2x2 透明宿主里，让未被 Pager 组合的槽也能真实渲染首帧。 */
    private fun createOffscreenSurfaceView(): SurfaceView? {
        val activity = context.findActivity() ?: return null
        val decor = activity.window?.decorView as? ViewGroup ?: return null
        val host = auxSurfaceHost ?: FrameLayout(context).also { h ->
            h.isFocusable = false
            h.isClickable = false
            h.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            h.alpha = 0.01f
            runCatching { decor.addView(h, ViewGroup.LayoutParams(2, 2)) }
            auxSurfaceHost = h
        }
        val view = SurfaceView(context)
        runCatching { host.addView(view, FrameLayout.LayoutParams(2, 2)) }
        return view
    }

    private fun releaseOffscreenView(view: SurfaceView?) {
        if (view == null) return
        runCatching { (view.parent as? ViewGroup)?.removeView(view) }
    }

    private fun clearAllAuxSlots() {
        auxSlots.forEach { clearAuxSlot(it) }
    }

    /** 清空一个预渲染槽的内容与页面映射；保留 ExoPlayer 与离屏 SurfaceView 实例供下次复用。 */
    private fun clearAuxSlot(slot: PreloadSlot?) {
        if (slot == null) return
        slot.job?.cancel()
        slot.job = null
        slot.generation += 1
        slot.episodeIndex = -1
        slot.episodeId = ""
        slot.qualityLabel = ""
        slot.greenDowngraded = false
        slot.requestedQuality = 0
        slot.failed = false
        slot.issuedAtElapsedMs = 0L
        val oldRemote = slot.remote
        slot.remote = null
        renderedFirstFrame.remove(slot.exo)
        runCatching { slot.exo.playWhenReady = false }
        runCatching { slot.exo.stop() }
        runCatching { slot.exo.clearMediaItems() }
        oldRemote?.let(::releaseSoon)
    }

    /** 集预取缓存键：集 + 当前邻集预载档位（手动/自动换档后旧地址缓存不再命中）。 */
    private fun auxCacheKey(id: String): String = "${episodeKey(id)}@$auxStreamQuality"

    private fun auxSlotHolds(index: Int, id: String, requireRemote: Boolean): Boolean =
        auxSlots.any {
            it.episodeIndex == index && it.episodeId == id && (!requireRemote || it.remote != null)
        }

    /** 取走一份预解析并预热过首块的流（所有权移交给调用方）。 */
    private fun takeCachedPrepared(id: String, expectedQuality: Int = auxStreamQuality): PreparedStream? {
        val key = auxCacheKey(id)
        val removed = synchronized(auxPreparedCacheLock) { auxPreparedCache.remove(key) } ?: return null
        if (SystemClock.elapsedRealtime() - removed.atElapsedMs > AUX_PREPARED_TTL_MS) {
            closeRemote(removed.prepared.video)
            return null
        }
        // 取流期间弱网档位/用户清晰度可能变化：档位不符的缓存流绝不交给当前集。
        if (!qualityMatches(removed.prepared.requestedQuality, expectedQuality)) {
            PlaybackDiagnostics.event("STREAM_CACHE_QUALITY_MISMATCH", "cached stream quality stale", mapOf(
                "episodeId" to id, "requestedQuality" to removed.prepared.requestedQuality,
                "targetQuality" to expectedQuality,
            ))
            closeRemote(removed.prepared.video)
            return null
        }
        return removed.prepared
    }

    private fun storeCachedPrepared(index: Int, id: String, prepared: PreparedStream) {
        // 取流完成时目标档位已变化（弱网恢复/收紧或用户换档）：旧档位流不进缓存，
        // 避免后续按新档位键取出旧档位流。
        if (!matchesDesiredQuality(prepared.requestedQuality)) {
            PlaybackDiagnostics.event("CACHED_PRELOAD_QUALITY_DROP", "cached stream quality stale at store", mapOf(
                "episodeId" to id, "requestedQuality" to prepared.requestedQuality, "desiredQuality" to auxStreamQuality,
            ))
            if (prepared.video !== remote) closeRemote(prepared.video)
            return
        }
        val key = auxCacheKey(id)
        val evicted = ArrayList<PreparedStream>()
        synchronized(auxPreparedCacheLock) {
            auxPreparedCache.remove(key)?.let { evicted += it.prepared }
            auxPreparedCache[key] = CachedPrepared(index, prepared, SystemClock.elapsedRealtime())
            while (auxPreparedCache.size > AUX_PREPARED_CACHE_MAX) {
                val it = auxPreparedCache.entries.iterator()
                if (!it.hasNext()) break
                evicted += it.next().value.prepared
                it.remove()
            }
        }
        for (old in evicted) {
            if (old.video !== remote) closeRemote(old.video)
        }
    }

    /** 丢弃全部已解析/预热的邻集流并取消深度预取（换清晰度/地址失效/离开第二层/低内存）。 */
    private fun clearAuxPreparedCache() {
        auxCacheGeneration += 1
        auxLookaheadJob?.cancel()
        auxLookaheadJob = null
        val flights = auxPrefetchJobs.values.toList()
        auxPrefetchJobs.clear()
        flights.forEach { runCatching { it.job.cancel() } }
        val cached = synchronized(auxPreparedCacheLock) {
            val all = auxPreparedCache.values.map { it.prepared }
            auxPreparedCache.clear()
            all
        }
        cached.forEach { if (it.video !== remote) closeRemote(it.video) }
    }

    /** 剔除当前集窗口之外的缓存与解析任务，避免来回切集时内存/请求无界增长。 */
    private fun pruneAuxPrepared(center: Int) {
        val lo = center - AUX_PREFETCH_RADIUS
        val hi = center + AUX_PREFETCH_RADIUS
        val staleFlights = ArrayList<PrefetchFlight>()
        for ((key, flight) in auxPrefetchJobs.toList()) {
            if (flight.index !in lo..hi) {
                auxPrefetchJobs.remove(key)
                staleFlights += flight
            }
        }
        staleFlights.forEach { runCatching { it.job.cancel() } }
        val stale = ArrayList<PreparedStream>()
        val now = SystemClock.elapsedRealtime()
        synchronized(auxPreparedCacheLock) {
            val it = auxPreparedCache.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next().value
                if (entry.index !in lo..hi || now - entry.atElapsedMs > AUX_PREPARED_TTL_MS) {
                    stale += entry.prepared
                    it.remove()
                }
            }
        }
        stale.forEach { if (it.video !== remote) closeRemote(it.video) }
    }

    /** 后台预解析一集：地址 + 首块字节预热，单飞去重；结果进缓存供槽位/主路直接接管。 */
    private fun scheduleAuxPrefetch(index: Int): Job? {
        if (released || !auxPreloadEnabled || index !in episodes.indices) return null
        if (index == this.index) return null
        val id = episodes[index]
        // 已有槽位把它当目标（加载中或已持有）时由槽负责。
        if (auxSlotHolds(index, id, requireRemote = false)) return null
        val key = auxCacheKey(id)
        if (synchronized(auxPreparedCacheLock) { auxPreparedCache.containsKey(key) }) return null
        auxPrefetchJobs[key]?.takeIf { it.job.isActive }?.let { return it.job }
        val generation = auxCacheGeneration
        val pending = AtomicReference<PreparedStream?>(null)
        val targetQuality = auxStreamQuality
        val job = scope.launch {
            val selfJob = coroutineContext[Job]
            val creating = AtomicReference<RemoteVideo?>(null)
            selfJob.abortRemoteOnCancel(creating)
            try {
                val prepared = withContext(Dispatchers.IO) {
                    runCatching {
                        // 只解析地址并预热首块（chunk 0），不铺任何 ahead；真正晋升主路时再扩预读窗口。
                        // 预取只为首帧服务：弱网首块 128KB、强网 256KB，不铺任何 ahead。
                        createPreparedStream(
                            repository.http, id, aheadBytes = 0L,
                            qualityHint = targetQuality,
                            firstChunkBytes = auxFirstChunkBytes(),
                            cancelCheck = { selfJob?.isActive == false },
                            onVideoCreated = { creating.set(it) },
                        )
                            .also(pending::set)
                            .also { creating.set(null) }
                    }.getOrNull()
                }
                if (prepared == null) return@launch
                if (released || !auxPreloadEnabled || auxCacheGeneration != generation) return@launch
                // 期间已被槽位接管（槽里已有同一集流）则本次结果作废。
                // 注意：主路切到本集时现在会 join 本 flight 再取缓存，所以「index == 当前集」不能再丢弃，
                // 否则主路等完 flight 拿不到结果，又另起一路重复下首块。
                val takenElsewhere = auxSlotHolds(index, id, requireRemote = true)
                if (takenElsewhere) return@launch
                if (pending.compareAndSet(prepared, null)) {
                    storeCachedPrepared(index, id, prepared)
                    PlaybackDiagnostics.event("AUX_PREFETCH_READY", "deep neighbor stream prefetched", mapOf(
                        "targetIndex" to index, "episodeId" to id, "quality" to prepared.quality,
                    ))
                }
            } finally {
                if (auxPrefetchJobs[key]?.job === coroutineContext[Job]) {
                    auxPrefetchJobs.remove(key)
                }
                pending.getAndSet(null)?.video?.let(::closeRemote)
            }
        }
        if (job.isActive) auxPrefetchJobs[key] = PrefetchFlight(index, job)
        return job
    }

    /** 首帧池的最高优先级目标是否已真正解出首帧（或已失败）；用于给更远集预解析让路。 */
    private fun adjacentSlotsPrimed(center: Int): Boolean {
        val target = auxWindow(center).firstOrNull() ?: return true
        val slot = auxSlots.firstOrNull {
            it.episodeIndex == target && it.episodeId == episodes[target]
        } ?: return false
        if (slot.failed) return true
        return slot.remote != null && (renderedFirstFrame[slot.exo] == true ||
            slot.exo.playbackState == Player.STATE_READY)
    }

    /**
     * 多集预解析：+2 立即、+3 与 -2 错峰，连续多切时下一集总已在缓存里。
     * 但必须先等上下邻槽的首帧准备完成，避免更远集的解析/首块下载抢走邻槽带宽。
     */
    /**
     * 当前是否处于带宽受限状态：带宽估计低于阈值，或最近一次首块准备实测超过阈值。
     * 弱网下 5 路首块（邻槽 + 1 路 + +2/+3/+4/-2 四路深预取）各 512KB 会分光带宽，
     * 实测主路/邻槽首块被拖到 8~50s，探活 1KB 请求 1.2s 超时、取流 POST 超时重试。
     */
    private fun constrainedNetwork(): Boolean {
        val bps = runCatching { bandwidthMeter.bitrateEstimate }.getOrDefault(-1L)
        if (bps in 1..AUX_WEAK_NETWORK_BPS) return true
        // 自采样本补充：DefaultBandwidthMeter 未接自定义 DataSource 时不会更新，
        // 这里用 RemoteVideo 实测吞吐兜底，让弱网下的首块/预取收敛立即生效。
        if (weakNetSmoothedBps in 1..AUX_WEAK_NETWORK_BPS &&
            System.currentTimeMillis() - weakNetSampleWallMs <= AUX_SLOW_WINDOW_MS
        ) return true
        val slowAt = weakNetEpisodeReset.slowFirstChunkAt
        return slowAt > 0L && SystemClock.elapsedRealtime() - slowAt < AUX_SLOW_WINDOW_MS
    }

    /**
     * 丢弃上一路流的测速样本与恢复计时（换线路/换清晰度时调用）：
     * 旧 CDN/旧签名的吞吐不能拿来给新线路立刻升档；当前档位保留，等新线路重新累计证据。
     */
    private fun resetWeakNetworkSample() {
        weakNetSmoothedBps = 0L
        weakNetRawBps = 0L
        weakNetSampleWallMs = 0L
        weakNetConsumedSampleAtMs = 0L
        weakNetDetector.resetRecovery()
    }

    /** 弱网运行态复位：清重缓冲窗口与在途探测，不清已有档位/网络估计。 */
    private fun resetWeakNetworkRuntime() {
        weakNetMisjudgeCount = 0
        weakNetDowngradeBps = 0L
        weakNetFullQualityBitrate = 0L
        auxPreloadPausedUntilMs = 0L
        weakNetBufferStartAtMs = 0L
        weakNetBufferWindowAtMs = 0L
        weakNetBufferEvents = 0
        weakNetBufferedTotalMs = 0L
    }

    private fun resetWeakNetworkBufferWindow() {
        weakNetBufferWindowAtMs = 0L
        weakNetBufferEvents = 0
        weakNetBufferedTotalMs = 0L
    }

    /** 播放中一次缓冲恢复：持续超过阈值才计为重缓冲事件，供弱网判定收紧档位。 */
    private fun recordWeakNetworkBufferResume() {
        val start = weakNetBufferStartAtMs
        weakNetBufferStartAtMs = 0L
        if (start <= 0L) return
        val now = SystemClock.elapsedRealtime()
        val duration = now - start
        if (duration < WEAK_NET_REBUFFER_MIN_MS) return
        if (weakNetBufferWindowAtMs <= 0L || now - weakNetBufferWindowAtMs > WEAK_NET_STALL_WINDOW_MS) {
            weakNetBufferWindowAtMs = now
            weakNetBufferEvents = 0
            weakNetBufferedTotalMs = 0L
        }
        weakNetBufferEvents += 1
        weakNetBufferedTotalMs += duration
    }

    private fun weakNetworkStalled(now: Long): Boolean {
        if (weakNetBufferWindowAtMs <= 0L) return false
        if (now - weakNetBufferWindowAtMs > WEAK_NET_STALL_WINDOW_MS) {
            resetWeakNetworkBufferWindow()
            return false
        }
        return weakNetBufferEvents >= WEAK_NET_REBUFFER_EVENTS ||
            weakNetBufferedTotalMs >= WEAK_NET_BUFFER_TOTAL_MS
    }

    /** 消费主路 RemoteVideo 的最新实测下载样本，按样本大小加权平滑带宽。 */
    private fun sampleWeakNetwork() {
        // 弱网自动换挡只面向手机端：电视端保持原播放策略，不参与带宽采样与档位切换。
        if (isTvDevice()) return
        val video = remote ?: return
        val at = video.lastDownloadAtMs
        if (at <= weakNetConsumedSampleAtMs) return
        val bytes = video.lastDownloadBytes
        val bps = video.lastDownloadBps
        val wallNow = System.currentTimeMillis()
        // 异常样本直接丢弃：字节数过小、带宽越界、时间戳回拨或来自未来。
        if (bytes < 32 * 1024 || bps <= 0L || bps > WEAK_NET_MAX_BANDWIDTH_BPS) return
        if (at <= 0L || at - wallNow > 2_000L) return
        weakNetConsumedSampleAtMs = at
        val alpha = if (bytes >= 256 * 1024) 0.45 else 0.25
        weakNetRawBps = bps
        weakNetSmoothedBps = if (weakNetSmoothedBps <= 0L) bps
        else (weakNetSmoothedBps * (1.0 - alpha) + bps * alpha).toLong()
        weakNetSampleWallMs = at
    }

    /**
     * 弱网判定与自动降档（400ms 心跳驱动），仅在默认清晰度为「自动」时生效：
     * - **降档的唯一触发信号是真实重缓冲**（正在缓冲，或最近窗口内 ≥2 次/累计 ≥3s 重缓冲）；
     *   实测带宽只用于验证这次重缓冲是不是带宽撑不住当前码率造成的，撑得住就不降档；
     * - 无重缓冲时带宽证据只能用于放宽/升档（带 30% 余量），不伪造带宽促升档；
     * - 降档仍需连续确认；暂停时冻结计时（不清零也不推进）。
     */
    private fun maybeAutoAdjustQualityForWeakNetwork() {
        // 弱网自动换挡仅手机端启用；电视端绝不自动降档/重建，避免电视端画面被降档打断卡顿。
        if (isTvDevice()) {
            if (weakNetQualityCap != WeakNetworkPolicy.CAP_NONE) {
                weakNetQualityCap = WeakNetworkPolicy.CAP_NONE
            }
            return
        }
        if (released || !error.isNullOrEmpty()) return
        val exo = player ?: return
        if (loadJob?.isActive == true || switchingTo >= 0) return
        if (remote == null) return
        val now = SystemClock.elapsedRealtime()
        val wallNow = System.currentTimeMillis()
        if (!exo.playWhenReady) {
            // 用户暂停是主动行为，不是网络不稳的证据：冻结计时，继续播放后接着累计。
            weakNetDetector.onTick(now, 0L, false, paused = true)
            return
        }
        val autoQuality = PlaybackQuality.normalize(library.maxQuality) == PlaybackQuality.AUTO_HIGH
        if (!autoQuality) {
            // 固定清晰度由用户说了算：不自动降档；若此前在自动档降过档，这里顺手释放。
            weakNetDetector.reset()
            if (weakNetQualityCap > WeakNetworkPolicy.CAP_NONE) {
                applyWeakNetCap(WeakNetworkPolicy.CAP_NONE, 0L)
            }
            return
        }
        // 未降档期间持续记录原始高清码率，作为后续「带宽是否足够支撑高清档」的参照。
        if (weakNetQualityCap == WeakNetworkPolicy.CAP_NONE && videoBitrate > 0) {
            weakNetFullQualityBitrate = videoBitrate.toLong()
        }
        val sampleFresh = weakNetSmoothedBps > 0L && weakNetSampleWallMs > 0L &&
            wallNow - weakNetSampleWallMs in 0..WEAK_NET_SAMPLE_FRESH_MS
        val slowFresh = weakNetEpisodeReset.slowFirstChunkAt > 0L &&
            now - weakNetEpisodeReset.slowFirstChunkAt < AUX_SLOW_WINDOW_MS
        val steadyPlay = !buffering && exo.playbackState == Player.STATE_READY &&
            runCatching { exo.isPlaying }.getOrDefault(false)
        val currentShortSide = if (videoWidth > 0 && videoHeight > 0) minOf(videoWidth, videoHeight) else 0
        var freshEvidence = false
        val bps = when {
            // 用平滑带宽而非 max(smoothed, raw)：单次小分块爆发测得的尖峰不能当成持续带宽直接升档。
            sampleFresh -> {
                freshEvidence = steadyPlay
                weakNetSmoothedBps
            }
            slowFresh -> WeakNetworkPolicy.SLOW_CHUNK_FALLBACK_BPS
            // 无新鲜带宽样本：绝不伪造带宽。交给检测器按真实重缓冲做保守评估
            // （没有重缓冲时保持当前档位；正在重缓冲且无法测速验证时最多收紧一档，仍需 3s 确认）。
            else -> 0L
        }
        if (now - weakNetLastApplyAtMs < WEAK_NET_APPLY_COOLDOWN_MS) return
        // 真实重缓冲：正在缓冲（buffering）或最近窗口内持续重缓冲（weakNetworkStalled）。
        // 检测器只在 stalled=true 时允许收紧档位；此时带宽证据只用于验证是否真的带宽不足。
        val stalled = buffering || weakNetworkStalled(now)
        val referenceBitrate = if (weakNetFullQualityBitrate > 0L) weakNetFullQualityBitrate else videoBitrate.toLong()
        val marginNum = if (weakNetMisjudgeCount >= 2) WEAK_NET_CAUTIOUS_MARGIN_NUM else WEAK_NET_BITRATE_MARGIN_NUM
        // 码率余量仅作诊断参考（参照未降档前的高清码率，而非已降低档后的低码率）：
        // 不再把有效带宽伪造成固定 5.6Mbps 喂给检测器——那会把 480P 一步直放到 1080P 不限档，引发「降档→误判升回→再卡→再降」死循环。
        val bandwidthEnough = referenceBitrate > 0L && bps > 0L && bps >= referenceBitrate * marginNum / 10L
        val cap = weakNetDetector.onTick(
            now, bps, stalled,
            freshSample = freshEvidence || (!stalled && sampleFresh),
            streamBitrateBps = videoBitrate.toLong(),
            currentShortSide = currentShortSide,
            fullQualityBitrateBps = weakNetFullQualityBitrate,
        )
        if (cap == weakNetQualityCap) return
        if (!ready) {
            // 当前这一路流还没完成过一次 STATE_READY（正在首次加载或换档重建中）：
            // 绝不中途打断重来，等它出画后再按当时的网络证据决定档位。
            return
        }
        if (bandwidthEnough && !stalled && freshEvidence && weakNetQualityCap > WeakNetworkPolicy.CAP_NONE) {
            weakNetMisjudgeCount = if (now - weakNetMisjudgeAtMs < 60_000L) weakNetMisjudgeCount + 1 else 1
            weakNetMisjudgeAtMs = now
            PlaybackDiagnostics.event("WEAK_NET_MISJUDGE", "bandwidth enough for full-quality reference", mapOf(
                "fromCap" to weakNetQualityCap, "downgradeBps" to weakNetDowngradeBps,
                "bandwidthBps" to bps, "referenceBitrate" to referenceBitrate,
                "misjudgeCount" to weakNetMisjudgeCount,
            ))
        }
        val bufferedPct = runCatching { exo.bufferedPercentage }.getOrDefault(0)
        if (!WeakNetworkPolicy.shouldRebuildForCapChange(weakNetQualityCap, cap, bufferedPct)) {
            // 升档/放宽或已接近缓冲完：不在集内清空当前流重建（短剧集一次重建黑屏 4~13s）。
            // 只把新上限同步给下一集起播使用；检测器内部 currentCap 与外部对齐，不会每跳重复触发。
            val fromCap = weakNetQualityCap
            weakNetQualityCap = cap
            PlaybackDiagnostics.event("WEAK_NET_CAP_DEFER", "skip mid-episode rebuild, apply cap next episode", mapOf(
                "fromCap" to fromCap, "cap" to cap, "bufferedPercent" to bufferedPct,
                "bandwidthBps" to bps, "episodeIndex" to index, "positionMs" to position,
            ))
            return
        }
        if (!WeakNetworkPolicy.wouldLowerResolution(currentShortSide, cap, weakNetObservedShortSide[cap] ?: 0)) {
            // 档位虽收紧，但真实画面分辨率不会下降：自动→720 而当前本就是 720，
            // 或请求 540 实测仍返回 720P。重建只会黑屏再出同样的画面，直接同步上限、不打断当前流。
            val fromCap = weakNetQualityCap
            weakNetQualityCap = cap
            PlaybackDiagnostics.event("WEAK_NET_CAP_DEFER", "same resolution, skip mid-episode rebuild", mapOf(
                "fromCap" to fromCap, "cap" to cap, "bufferedPercent" to bufferedPct,
                "bandwidthBps" to bps, "video" to "${videoWidth}x${videoHeight}",
                "videoBitrate" to videoBitrate, "observedShortSide" to (weakNetObservedShortSide[cap] ?: 0),
                "episodeIndex" to index, "positionMs" to position,
            ))
            return
        }
        applyWeakNetCap(cap, bps)
    }

    /** 记录某弱网档位在本剧实际返回的画面短边，用于下次换档前判断是否真会降低分辨率。 */
    private fun recordWeakNetObservedShortSide(cap: Int, width: Int, height: Int) {
        if (cap <= WeakNetworkPolicy.CAP_NONE || width <= 0 || height <= 0) return
        val seriesId = series.id
        if (seriesId != weakNetObservedSeriesId) {
            weakNetObservedSeriesId = seriesId
            weakNetObservedShortSide.clear()
        }
        weakNetObservedShortSide[cap] = minOf(width, height)
        PlaybackDiagnostics.event("WEAK_NET_OBSERVED", "observed real resolution for weak cap", mapOf(
            "cap" to cap, "video" to "${width}x${height}", "episodeIndex" to index,
        ))
    }

    /** 应用弱网档位上限：记录诊断、在档位变化时按原进度重建当前集。 */
    private fun applyWeakNetCap(cap: Int, bps: Long) {
        if (released) return
        // 双保险：电视端永不应用弱网档位上限。
        if (isTvDevice()) {
            weakNetQualityCap = WeakNetworkPolicy.CAP_NONE
            return
        }
        val before = effectiveQuality
        val prevCap = weakNetQualityCap
        weakNetQualityCap = cap
        weakNetLastApplyAtMs = SystemClock.elapsedRealtime()
        resetWeakNetworkBufferWindow()
        if (cap > WeakNetworkPolicy.CAP_NONE && (prevCap == WeakNetworkPolicy.CAP_NONE || cap < prevCap)) {
            weakNetDowngradeBps = bps
        }
        val after = effectiveQuality
        PlaybackDiagnostics.event("WEAK_NET_QUALITY", if (cap > 0) "weak network cap applied" else "weak network cap released", mapOf(
            "cap" to cap, "bandwidthBps" to bps, "smoothedBps" to weakNetSmoothedBps,
            "videoBitrate" to videoBitrate, "fromQuality" to before, "toQuality" to after,
            "episodeIndex" to index, "positionMs" to position,
        ))
        if (before == after) return
        val resumeAt = (runCatching { player?.currentPosition }.getOrNull() ?: position).coerceAtLeast(0L)
        position = resumeAt
        // 文案按真实升/降方向写，且不写死档位数字：取流层对低档请求可能回退到更高一档（如请求 540 返回 720P）。
        pendingPrepareLabel = if (WeakNetworkPolicy.isLooserCap(cap, prevCap)) {
            "网络恢复中，正在切换更高清画质…"
        } else {
            "当前网络较慢，正在切换更流畅画质…"
        }
        // 降档重建前彻底停掉旧高清邻槽（含已出帧但画质高于新上限的冻结槽与仍在下 1080P 的在途槽），
        // 防止旧槽后台继续拉高清首块与主路新流抢带宽，或切下一集时晋升旧高清流绕过新上限。
        // 同时把新预载暂停 15s，主路出画并稳定后由心跳再补 1 路受限档位邻槽。
        auxPreloadPausedUntilMs = SystemClock.elapsedRealtime() + AUX_PAUSE_AFTER_QUALITY_CHANGE_MS
        clearPreparedStreamsForQualityChange()
        prepare(index, resumeAt, forceNormal = true)
        // prepare 会清空观察标记，因此在其后登记：本档位重新起流后，等 STATE_READY 记录实测分辨率。
        weakNetObserveNextReadyCap = cap
    }

    /** 完全首帧优先：弱网邻槽只取 64KB、强网 256KB，够解出第 0 帧即可，绝不为缓冲多下一字节。 */
    private fun auxFirstChunkBytes(): Int =
        if (constrainedNetwork()) AUX_FIRST_CHUNK_WEAK_BYTES else AUX_FIRST_CHUNK_PREFETCH_BYTES

    /** 主路首块：弱网 128KB、强网 256KB；后续首帧区由 RemoteVideo 按 64KB 小块续取。 */
    private fun mainFirstChunkBytes(): Int =
        if (constrainedNetwork()) MAIN_FIRST_CHUNK_WEAK_BYTES else AUX_FIRST_CHUNK_PREFETCH_BYTES

    private fun scheduleAuxLookahead(center: Int) {
        if (released || !auxPreloadEnabled) return
        if (player?.currentMediaItem == null && !ready) return
        auxLookaheadJob?.cancel()
        auxLookaheadJob = null
        // 完全首帧优先：5 路首帧池已覆盖 +1/+2/+3/+4/-1，强弱网都绝不再开池外深预取，
        // 把全部带宽留给链式首块，保证「全部先首帧，切过去再边播边缓冲」。
    }

    /**
     * 首帧出画后延迟切回稳态缓冲（15s/30s）：连续快切时每集停留通常 < 1s，
     * 若首帧一到就切稳态，主路会立刻拉满 30s（1080p 约 1.7MB），
     * 把邻集 512KB 首块挤到 10~20s（16:12 日志里 34 集首块被拖到 19.5s）。
     * 等待 [AUX_STEADY_BUFFER_DELAY_MS] 后仍停在同集才切，期间用 4s/8s 轻缓冲保证不断流。
     */
    private fun scheduleSteadyBuffer(exo: ExoPlayer, targetIndex: Int, attempt: Int = 0) {
        pendingSteadyBuffer?.let { mainHandler.removeCallbacks(it) }
        pendingSteadyBuffer = null
        if (released) return
        val task = Runnable {
            pendingSteadyBuffer = null
            // 只按播放器实例归属判断（不按 index 判断，避免晋升/切剧时 index 尚未刷新导致任务被误丢）。
            if (released || player !== exo) return@Runnable
            val state = runCatching { exo.playbackState }.getOrDefault(Player.STATE_IDLE)
            if (state == Player.STATE_READY || runCatching { exo.isPlaying }.getOrDefault(false)) {
                runCatching { loadControl.endFastStart() }
            } else if (attempt < 15) {
                // 4s 到点时若正卡在 BUFFERING，旧实现直接放弃且不再重试，主路会整集停在 4s/8s lite 档。
                // 改为每 2s 重试（最多 15 次），恢复 READY 后立即切回 15s/30s 稳态缓冲。
                scheduleSteadyBuffer(exo, targetIndex, attempt + 1)
            }
        }
        pendingSteadyBuffer = task
        mainHandler.postDelayed(task, if (attempt == 0) AUX_STEADY_BUFFER_DELAY_MS else 2_000L)
    }

    /**
     * 主路稳定播 [AUX_AHEAD_WIDEN_DELAY_MS] 后再把后台预读扩到常规窗口。
     *
     * 新集一晋升就 widen(8~16MB) 会立刻把这条流变成满速下载线程：连续切集时
     * 「当前集预读 + 已播池里暂停集的预读 + 邻槽 512KB 首块 + 深集 512KB」同时抢带宽，
     * 日志里邻槽首块因此从 0.9s 拖到 3.5s、连续切换在 8 连切时卡 3.2s。
     * 在快切期间只保留邻槽与深集的 512KB 首块；等用户停下（仍停在目标集）再开预读。
     * 这段等待期内 ExoPlayer 按需读取，首块已缓存，不影响起播与正常播放。
     */
    private fun scheduleWidenAhead(exo: ExoPlayer?, targetIndex: Int, remote: RemoteVideo?) {
        pendingWidenAhead?.let { mainHandler.removeCallbacks(it) }
        pendingWidenAhead = null
        if (released || exo == null || remote == null) return
        val task = Runnable {
            pendingWidenAhead = null
            if (released || player !== exo) return@Runnable
            runCatching { remote.widen(preloadAheadBytes()) }
            runCatching { remote.resumeAhead() }
        }
        pendingWidenAhead = task
        mainHandler.postDelayed(task, AUX_AHEAD_WIDEN_DELAY_MS)
    }

    /** 把已解析的流挂到槽的 ExoPlayer 上（缓存命中与常规解析共用）。 */
    private fun attachAuxPrepared(
        slot: PreloadSlot,
        target: Int,
        id: String,
        prepared: PreparedStream,
        generation: Int,
    ) {
        if (released || !auxPreloadEnabled || slot.generation != generation ||
            slot.episodeIndex != target || slot.episodeId != id
        ) {
            closeRemote(prepared.video)
            return
        }
        slot.remote = prepared.video
        slot.qualityLabel = prepared.quality
        slot.greenDowngraded = prepared.greenDowngraded
        slot.requestedQuality = prepared.requestedQuality
        slot.issuedAtElapsedMs = prepared.issuedAtElapsedMs
        try {
            // 槽位只负责首帧：不铺预读窗口；晋升为主路时再扩窗。
            slot.loadControl.beginAux()
            renderedFirstFrame.remove(slot.exo)
            // 先把槽位映射到目标页并同步绑定已组合页面的 PlayerView，让 ExoPlayer 直接用全尺寸
            // 页面 Surface 渲染首帧；邻页尚未组合时才退回 2x2 离屏 SurfaceView 兜底。
            refreshPagePlayers()
            if (pageViews.values.none { it.player === slot.exo }) attachSlotOffscreen(slot)
            slot.exo.setMediaSource(episodeSource(id, prepared.video))
            slot.exo.volume = 0f
            slot.exo.prepare()
            // 关键：预渲染槽必须短暂 playWhenReady=true 才会真正解码并渲染第 0 帧；
            // 首帧回调 firstFrameObserverFor 里立刻暂停（不是靠缓冲秒数门限），只保留首帧。
            slot.exo.playWhenReady = true
            refreshPagePlayers()
            PlaybackDiagnostics.event("AUX_READY", "neighbor preloaded", mapOf(
                "targetIndex" to target, "quality" to prepared.quality,
            ))
        } catch (problem: Exception) {
            slot.failed = true
            slot.episodeIndex = -1
            slot.episodeId = ""
            val failedRemote = slot.remote
            slot.remote = null
            runCatching { slot.exo.playWhenReady = false }
            runCatching { slot.exo.stop() }
            runCatching { slot.exo.clearMediaItems() }
            failedRemote?.let(::closeRemote)
            refreshPagePlayers()
            PlayerLog.warn("AUX_LOAD_FAILED ${problem::class.java.simpleName}: ${problem.message}")
        }
    }

    /** 把槽切到目标集：优先接管已预解析缓存的流，其次等在途深度预取，最后才现场解析。 */
    private fun loadAuxSlot(slot: PreloadSlot, target: Int, staggerMs: Long = 0L) {
        if (!auxPreloadEnabled || target !in episodes.indices) return
        clearAuxSlot(slot)
        if (!auxPreloadEnabled || target !in episodes.indices) return
        val id = episodes[target]
        val generation = slot.generation
        // 单轮槽位加载的目标档位快照：取流/预热按此档位请求，完成接管前再按当前策略校验。
        val targetQuality = auxStreamQuality
        slot.episodeIndex = target
        slot.episodeId = id
        slot.requestedQuality = targetQuality
        refreshPagePlayers()
        PlaybackDiagnostics.event("AUX_LOAD_BEGIN", "preload neighbor episode", mapOf(
            "targetIndex" to target, "episodeId" to id, "staggerMs" to staggerMs,
            "quality" to targetQuality, "slotLimit" to auxSlotLimit(),
        ))
        slot.job = scope.launch {
            // 按池内优先级错峰起跑：+1 立刻，+2/+3/-1 依次启动；
            // 普通切集/方向变化会 cancel 这个 job，不会把旧目标的流挂到新目标上。
            if (staggerMs > 0L) delay(staggerMs)
            if (SystemClock.elapsedRealtime() < auxPreloadPausedUntilMs) return@launch
            if (released || !auxPreloadEnabled || slot.generation != generation ||
                slot.episodeIndex != target || slot.episodeId != id
            ) return@launch
            // 预解析缓存命中：零 IO、零解析，直接挂上媒体源出首帧。
            val cached = takeCachedPrepared(id)
            if (cached != null) {
                PlaybackDiagnostics.event("AUX_CACHE_HIT", "neighbor slot took cached stream", mapOf(
                    "targetIndex" to target, "episodeId" to id,
                ))
                attachAuxPrepared(slot, target, id, cached, generation)
                return@launch
            }
            // 与主 prepare 同口径：取消中途落地的流必须由 finally 兜底关闭，不能泄漏 RemoteVideo。
            val pending = AtomicReference<PreparedStream?>(null)
            val selfJob = coroutineContext[Job]
            val creating = AtomicReference<RemoteVideo?>(null)
            selfJob.abortRemoteOnCancel(creating)
            try {
                var prepared = pending.get()
                if (prepared == null && queuePreparingIndex == target && queueJob?.isActive == true) {
                    // 第一层 playlist 队列正在预载同一集（已由 handoffQueueToAux 转交）：
                    // 等它把结果落进邻集缓存，绝不另开一路重复解析。
                    PlaybackDiagnostics.event("AUX_AWAIT_QUEUE", "await first-layer queued preload handoff", mapOf(
                        "targetIndex" to target, "episodeId" to id,
                    ))
                    val deadline = SystemClock.elapsedRealtime() + AUX_SLOT_FLIGHT_WAIT_MS
                    while (isActive && SystemClock.elapsedRealtime() < deadline &&
                        queuePreparingIndex == target && queueJob?.isActive == true
                    ) {
                        delay(16L)
                        takeCachedPrepared(id)?.let { prepared = it; pending.set(it); break }
                    }
                    if (prepared == null) {
                        prepared = takeCachedPrepared(id)
                        if (prepared != null) pending.set(prepared)
                    }
                }
                if (prepared == null) {
                    // 深度预取在途：直接等它落缓存，不重复 /play 与脚本解析。
                    val flight = auxPrefetchJobs[auxCacheKey(id)]?.takeIf {
                        it.index == target && it.job.isActive
                    }
                    if (flight != null) {
                        PlaybackDiagnostics.event("AUX_AWAIT_PREFETCH", "await in-flight deep prefetch", mapOf(
                            "targetIndex" to target, "episodeId" to id,
                        ))
                        // 不设等待超时：flight 必定结束（成功写缓存 / 失败 / 被取消）。
                        // 以前 3.2s 超时后槽位自己另起 createPreparedStream，弱网首块慢时
                        // 会和仍在下载的 flight 重复下同一集首块（日志里同集出现 2~5 次
                        // STREAM_PREPARED），把本就不够的带宽再对半分。
                        flight.job.join()
                        prepared = takeCachedPrepared(id)
                        if (prepared != null) pending.set(prepared)
                    }
                }
                if (prepared == null) {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            // 只准备首块（moov + 第 0 块），不扩大预读窗口：槽位只需要首帧。
                            createPreparedStream(
                                repository.http, id, aheadBytes = 0L,
                                qualityHint = targetQuality,
                                firstChunkBytes = auxFirstChunkBytes(),
                                cancelCheck = { selfJob?.isActive == false },
                                onVideoCreated = { creating.set(it) },
                            )
                                .also(pending::set)
                                .also { creating.set(null) }
                        }
                    }
                    prepared = pending.get()
                }
                if (released || !auxPreloadEnabled || slot.generation != generation ||
                    slot.episodeIndex != target || slot.episodeId != id
                ) {
                    return@launch
                }
                if (prepared == null) {
                    slot.failed = true
                    slot.episodeIndex = -1
                    slot.episodeId = ""
                    refreshPagePlayers()
                    PlaybackDiagnostics.event("AUX_LOAD_FAILED", "neighbor preload failed", mapOf("targetIndex" to target))
                    return@launch
                }
                // 取流期间弱网档位/用户清晰度发生变化：旧档位流不挂槽，清掉后按最新目标档位重备。
                if (!matchesDesiredQuality(prepared.requestedQuality)) {
                    PlaybackDiagnostics.event("AUX_LOAD_QUALITY_MISMATCH", "neighbor slot stream quality stale", mapOf(
                        "targetIndex" to target, "requestedQuality" to prepared.requestedQuality,
                        "desiredQuality" to desiredQuality,
                    ))
                    clearAuxSlot(slot)
                    refreshPagePlayers()
                    mainHandler.post { if (!released && auxPreloadEnabled) ensureAuxAround(index) }
                    return@launch
                }
                // 所有权从 pending 移交给槽位；attach 失败时由槽位关闭。
                pending.compareAndSet(prepared, null)
                attachAuxPrepared(slot, target, id, prepared, generation)
            } finally {
                pending.getAndSet(null)?.video?.let(::closeRemote)
            }
        }
    }

    /**
     * 供 Pager 每页读取/绑定的映射刷新。
     * 先同步解除所有失效/变更的旧绑定，再更新 SnapshotStateMap，最后给已存在的页面页直接重绑：
     * 这样槽位轮转（旧邻页的 ExoPlayer 复用给新邻页）不会让同一个实例短暂挂在两个 PlayerView 上，
     * 也就不会出现旧页 setPlayer(null) 把新页 surface 摘掉的黑屏。
     */
    private fun refreshPagePlayers() {
        if (released || !auxPreloadEnabled) {
            detachPageViews()
            if (pagePlayers.isNotEmpty()) pagePlayers.clear()
            return
        }
        val desired = HashMap<Int, ExoPlayer?>()
        player?.let { desired[index] = it }
        // 单路按方向备路映射到对应集号：Pager 一组合目标页就直接绑定备路实例，
        // 拖动落定时首帧已在页面上，主备互换不重建解码器。
        for (slot in auxSlots) {
            val idx = slot.episodeIndex
            if (idx in episodes.indices && idx != index && slot.exo.playerError == null) {
                desired[idx] = slot.exo
            }
        }
        // 1) 先摘掉不再对应现值的旧页面绑定，避免双绑窗口。
        for (key in pagePlayers.keys.toList()) {
            val old = pagePlayers[key]
            if (desired[key] !== old) {
                pageViews[key]?.let { view -> if (view.player === old) runCatching { view.player = null } }
            }
        }
        // 2) 更新映射，驱动尚未组合的页面在下次 bindPageView 时取到新值。
        for (key in pagePlayers.keys.toList()) {
            if (!desired.containsKey(key)) pagePlayers.remove(key)
        }
        for ((key, value) in desired) {
            if (pagePlayers[key] !== value) pagePlayers[key] = value
        }
        // 3) 已存在的页面直接重绑到新值（不在组合期也立即生效，拖动过程不空帧）。
        for ((key, value) in desired) {
            pageViews[key]?.let { view ->
                if (view.player !== value) runCatching { view.player = value }
                if (value != null && hasRenderedFirstFrame(value)) pageShownFrame[key] = true
                if (value != null && value !== player) {
                    auxSlots.firstOrNull { it.exo === value }?.offscreenActive = false
                }
            }
        }
        // 4) 没被任何页面承载的槽（+2..+5 或已滑出邻页）挂回离屏 SurfaceView，保证继续真实出首帧。
        for (slot in auxSlots) {
            val onPage = pageViews.values.any { it.player === slot.exo }
            if (onPage) slot.offscreenActive = false else attachSlotOffscreen(slot)
        }
    }

    /** 普通切集/重建/换季前清空邻集窗口（不释放 ExoPlayer 实例），等主路 READY 后重建邻集。 */
    private fun resetAuxForNavigate() {
        if (!auxPreloadEnabled) return
        clearAllAuxSlots()
        clearAuxPreparedCache()
        clearSharePool()
        refreshPagePlayers()
    }

    /** 目标集的预渲染槽是否已挂上流但首帧尚未解出（弱网下不能立刻晋升）。 */
    private fun auxSlotAwaitingFirstFrame(targetIndex: Int): Boolean {
        val id = episodes.getOrNull(targetIndex) ?: return false
        // 档位与当前期望不符的挂起槽必须提前排除，避免无谓进入等待分支。
        return auxSlots.any {
            it.episodeIndex == targetIndex && it.episodeId == id && !it.failed &&
                matchesDesiredQuality(it.requestedQuality) &&
                it.remote != null && it.exo.currentMediaItem?.mediaId == id &&
                renderedFirstFrame[it.exo] != true
        }
    }

    /**
     * 极端连切（A 刚落定 B 立刻又切 C，而 C 的邻槽还在解析地址/预热首块）：
     * 不取消这条加载中的预渲染槽，也不重新解析，而是等待槽把首帧真正解出后直接主备互换。
     * [awaitFirstFrame] 为 true 时连「已挂 MediaSource 但首帧未出」的槽也纳入等待，
     * 保证弱网切过去就是已出画画面，而不是 BUFFERING 黑屏。
     * 期间旧主暂停但保留画面/缓冲；等超时或槽失败才落回常规取流。
     */
    private fun tryTakeOverPendingAux(
        targetIndex: Int,
        startMs: Long,
        awaitFirstFrame: Boolean = false,
    ): Boolean {
        if (targetIndex !in episodes.indices) return false
        val id = episodes[targetIndex]
        val slot = auxSlots.firstOrNull { slot ->
            slot.episodeIndex == targetIndex && slot.episodeId == id && !slot.failed &&
                slot.exo.playerError == null &&
                matchesDesiredQuality(slot.requestedQuality) &&
                (awaitFirstFrame || slot.exo.currentMediaItem?.mediaId != id) &&
                (slot.job?.isActive == true || slot.remote != null)
        } ?: return false
        val token = loadGeneration
        val fromIndex = index
        PlaybackDiagnostics.event("AUX_PENDING_TAKEOVER", "await parsing neighbor slot", mapOf(
            "fromIndex" to fromIndex, "targetIndex" to targetIndex,
            "awaitFirstFrame" to awaitFirstFrame,
        ))
        // 旧主先暂停（保住画面与已缓冲数据，不重建播放器），并冻结加载：
        // 否则暂停后 ExoPlayer 仍会按 15s/30s 往缓冲里灌，把正在下的邻集首块挤到十几秒。
        runCatching { player?.playWhenReady = false }
        runCatching { loadControl.freeze() }
        buffering = true
        loadingLabel = "正在切换第 ${targetIndex + 1} 集"
        loadJob = scope.launch {
            val deadline = SystemClock.elapsedRealtime() + AUX_PENDING_TAKEOVER_MS
            var promotable = false
            while (!released && loadGeneration == token && SystemClock.elapsedRealtime() < deadline) {
                if (slot.episodeIndex != targetIndex || slot.episodeId != id || slot.failed) break
                if (slot.exo.playerError != null) break
                // 等待期间档位策略变化（弱网恢复/收紧或用户换档）：旧档位槽不再等待晋升，
                // 落回常规取流按当前目标档位重新取。
                if (!matchesDesiredQuality(slot.requestedQuality)) break
                if (slot.exo.currentMediaItem?.mediaId == id &&
                    slot.remote != null &&
                    (!awaitFirstFrame || renderedFirstFrame[slot.exo] == true)
                ) {
                    promotable = true
                    break
                }
                delay(16L)
            }
            if (released || loadGeneration != token) return@launch
            if (promotable && tryPromotePreload(targetIndex)) return@launch
            // 槽失败：清掉坏槽后走常规取流（缓存若已落地仍会直接命中）。
            // 超时但槽位仍在下载首块（弱网下 256KB 首块可达 8s+）：绝不能清槽重来——
            // 那会取消在途 createPreparedStream 并把已经下了几秒的首块扔掉重下（日志里
            // 19 集 3.2s 超时清槽后重下了 17s，累计卡死 22 秒）。保留槽位，交给 prepare
            // 的 takeover 接力继续等同一个槽，下载完成即主备互换。
            val slotStillLoading = slot.job?.isActive == true && !slot.failed && slot.exo.playerError == null
            if (!slotStillLoading && slot.episodeIndex == targetIndex && slot.episodeId == id) {
                clearAuxSlot(slot)
                refreshPagePlayers()
            }
            if (awaitFirstFrame) {
                // 等首帧超时：直接晋升已挂源的槽继续解帧，不再回 prepare（避免再次进入等首帧死循环）。
                if (tryPromotePreload(targetIndex)) return@launch
                prepareNormal(targetIndex, startMs)
            } else {
                mainHandler.post {
                    if (!released && loadGeneration == token) prepare(targetIndex, startMs)
                }
            }
        }
        return true
    }

    /**
     * 预渲染命中切集：主播放器与相邻集预渲染槽互换角色，零解析、零 prepare、零缓冲。
     * 必须在 [prepare] 完成通用前置（首帧代际、loadJob 取消）之后、普通取流之前调用。
     */
    /**
     * 第一层切剧命中暖槽：把已解出第 0 帧的预热播放器/流整体晋升为主路。
     *
     * 与第二层 [tryPromotePreload] 同构——旧实现只把暖槽首帧当遮罩贴住，主路仍要重新
     * 解析、建连、解码，海报后画面会定格在静止首帧直到主路出画；晋升后切剧那一瞬间
     * 就是暖槽正在播的同一路 ExoPlayer，TextureView 也不销毁，零取流零黑屏。
     */
    private fun promoteWarmFeedSeries(episodeId: String): Boolean {
        if (released || episodeId.isBlank()) return false
        val promoted = FeedWarmupHolder.current()?.promote(series.id, episodeId) ?: return false
        val newExo = promoted.player
        if (newExo.playerError != null || newExo.playbackState == Player.STATE_IDLE) {
            promoted.abort()
            return false
        }
        val oldExo = player
        val oldRemote = remote
        // 旧主路立刻停声暂停，避免晋升瞬间两路同时出声。
        if (oldExo != null) {
            activeMainListener?.let { listener -> runCatching { oldExo.removeListener(listener) } }
            runCatching { oldExo.playWhenReady = false }
            runCatching { oldExo.volume = 0f }
            runCatching { oldExo.pause() }
        }
        activeMainListener = null
        detachDecoderWatch()
        // 上一轮若也是晋升暖槽，只关它专用的 OkHttp 连接池；流与播放器由上面的旧主路统一收尾。
        feedPromotedOutput?.closeClient()
        feedPromotedOutput = null
        oldRemote?.let { runCatching { it.pauseAhead() }; releaseSoon(it) }
        if (oldExo != null && oldExo !== newExo) releasePlayerResource(oldExo)
        // 旧 feedSurfaceView 仍绑着旧实例时先摘掉，避免新主路出画前定格旧剧尾帧。
        feedSurfaceView?.let { view -> if (view.player === oldExo) view.player = null }

        player = newExo
        remote = promoted.remote
        // 暖槽与当前 ExoPlayer 共用一个 FastStartLoadControl，晋升后接管同一状态机，
        // 避免后续 freeze / beginLite / endFastStart 打在脱钩的旧对象上。
        promoted.loadControl?.let { loadControl = it }
        feedPromotedOutput = promoted
        renderedFirstFrame[newExo] = true
        val listener = mainListenerFor(newExo)
        newExo.addListener(listener)
        activeMainListener = listener
        attachDecoderWatch(newExo)
        runCatching { newExo.setAudioAttributes(mediaAudioAttributes(), false) }
        runCatching { newExo.setHandleAudioBecomingNoisy(true) }
        runCatching { newExo.setWakeMode(if (keepAliveInBackground) C.WAKE_MODE_NETWORK else C.WAKE_MODE_NONE) }
        runCatching { newExo.volume = 1f }
        runCatching { newExo.setPlaybackSpeed(speed) }
        // 解冻并切轻缓冲，稳定停留后再由 scheduleSteadyBuffer 切到主档（TV/手机一致）。
        promoted.loadControl?.let { lc ->
            lc.thaw()
            lc.beginLite()
            scheduleSteadyBuffer(newExo, 0)
        }
        promoted.remote.resumeAhead()
        scheduleWidenAhead(newExo, 0, promoted.remote)
        val state = newExo.playbackState
        ready = state == Player.STATE_READY
        buffering = !ready && state != Player.STATE_ENDED
        firstFrameReady = true
        firstFrameEverRendered = true
        firstFrameSettleAt = 0L
        // 暖槽已出画：放行冷起播期间挂起的后台 JS，避免没有新的 onRenderedFirstFrame 回调而一直挂起。
        openFirstFrameGate()
        duration = runCatching { newExo.duration }.getOrDefault(0L).coerceAtLeast(0L)
        position = runCatching { newExo.currentPosition }.getOrDefault(0L).coerceAtLeast(0L)
        loadingLabel = ""
        error = null
        currentStreamRequestedQuality = 0
        // 切到新剧新集：上一集的解码/绿屏临时降档与重试状态不带入。
        resetEpisodeQualityState()
        resetWeakNetworkForEpisodeSwitch(0)
        switchingTo = -1
        newExo.videoFormat?.let { format ->
            videoWidth = format.width
            videoHeight = format.height
            videoBitrate = format.bitrate
            videoFrameRate = format.frameRate
            videoCodec = prettyCodec(format.sampleMimeType, format.codecs)
            hdrLabel = when (format.colorInfo?.colorTransfer) {
                C.COLOR_TRANSFER_ST2084 -> "HDR10"
                C.COLOR_TRANSFER_HLG -> "HLG"
                else -> "SDR"
            }
            videoBitDepth = if (hdrLabel == "SDR") 8 else 10
            newExo.audioFormat?.let { af ->
                audioCodec = prettyCodec(af.sampleMimeType, af.codecs)
                audioChannels = af.channelCount
            }
        }
        newExo.playWhenReady = allowAutoPlay()
        PlaybackDiagnostics.event("FEED_WARM_PROMOTE", "first layer switch to warm slot", mapOf(
            "seriesId" to series.id, "episodeId" to episodeId, "state" to state,
            "firstFrameReady" to firstFrameReady,
        ))
        return true
    }

    /** 离开第一层晋升输出（常规取流/进二级页/释放）：清会话侧标记并迁回主画面层。 */
    private fun clearFeedPromotedOutput() {
        val promoted = feedPromotedOutput ?: return
        feedPromotedOutput = null
        promoted.closeClient()
        // 从暖槽 TextureView 迁回 feed SurfaceView：否则常规取流的新首帧会被
        // promoteFirstFrameIfReady 的 surface 绑定校验挡住，出现「有声无画/卡封面」。
        feedSurfaceView?.let { view ->
            if (!released && view.player !== player) view.player = player
        }
    }

    private fun tryPromotePreload(targetIndex: Int): Boolean {
        if (released || !auxPreloadEnabled) return false
        if (targetIndex !in episodes.indices) return false
        val id = episodes[targetIndex]
        // 优先晋升已真正解出首帧的槽（多路池里目标集若有多个候选，出画的那个最稳）。
        val promoted = auxSlots.filter {
            it.episodeIndex == targetIndex && it.episodeId == id && !it.failed && it.isFresh() &&
                matchesDesiredQuality(it.requestedQuality)
        }.maxByOrNull { if (renderedFirstFrame[it.exo] == true) 1 else 0 } ?: return false
        val newExo = promoted.exo
        if (newExo.playerError != null) return false
        // 只要媒体源已挂到目标集（即使仍在 BUFFERING / IDLE 瞬间）就可晋升：
        // 切过去就是同一路由继续加载，不再重新解析、重建解码器。
        if (promoted.remote == null) return false
        if (newExo.currentMediaItem?.mediaId != id) return false
        val oldExo = player
        val oldIndex = index
        val oldRemote = remote
        val oldQuality = qualityLabel
        val oldGreen = nonAlignedDowngraded
        val oldRequestedQuality = currentStreamRequestedQuality
        if (oldExo === newExo) return false
        if (oldIndex !in episodes.indices) return false

        // 离开旧集：先按旧播放器位置落盘进度（save 读 player 实时位置），再切换。
        saveLeavingEpisode(targetIndex)
        discardQueue()
        // 旧集的预读立刻停掉（在途预读块一并取消）：切走后再继续灌 8~16MB 会饿死邻集首块。
        oldRemote?.let { runCatching { it.pauseAhead() } }
        val oldMainLc = loadControl
        val oldMainPosition = runCatching { oldExo?.currentPosition }.getOrNull()
        val keepOldAsShared = oldExo != null && oldRemote != null &&
            oldExo.playbackState != Player.STATE_IDLE &&
            oldExo.playerError == null

        // 旧主路立即停声暂停；入已播池时冻结在原进度（回切 pull + resume）。
        if (oldExo != null) {
            activeMainListener?.let { listener -> runCatching { oldExo.removeListener(listener) } }
            runCatching { oldExo.playWhenReady = false }
            runCatching { oldExo.volume = 0f }
            runCatching { oldExo.pause() }
        }
        activeMainListener = null
        detachDecoderWatch()

        // 预渲染槽的流所有权移交给会话主路径；槽位从池中移除，旧主降级回池用于回切。
        val promotedRemote = promoted.remote
        val promotedQuality = promoted.qualityLabel
        val promotedGreen = promoted.greenDowngraded
        val promotedRequestedQuality = promoted.requestedQuality
        val promotedOffscreen = promoted.offscreenView
        auxSlots.remove(promoted)
        promoted.remote = null
        promoted.job?.cancel()
        promoted.job = null
        promoted.generation += 1
        promoted.episodeIndex = -1
        promoted.episodeId = ""
        if (keepOldAsShared) {
            rememberSharedMain(
                SharedMain(oldExo, oldMainLc, oldRemote, oldIndex, oldQuality, oldGreen, oldRequestedQuality),
            )
        } else {
            oldRemote?.let(::releaseSoon)
            // 旧主不再复用：立刻释放解码器，避免活跃实例无限增长。
            releasePlayerResource(oldExo)
        }

        // 主播放器切换：新主接管监听、解码器看门狗、音频属性与画面输出绑定。
        loadControl = promoted.loadControl
        player = newExo
        val listener = mainListenerFor(newExo)
        newExo.addListener(listener)
        activeMainListener = listener
        attachDecoderWatch(newExo)
        runCatching { newExo.setAudioAttributes(mediaAudioAttributes(), false) }
        runCatching { newExo.setHandleAudioBecomingNoisy(true) }
        runCatching {
            newExo.setWakeMode(if (keepAliveInBackground) C.WAKE_MODE_NETWORK else C.WAKE_MODE_NONE)
        }
        runCatching { newExo.volume = 1f }
        runCatching { newExo.setPlaybackSpeed(speed) }
        // 保留为回退槽的旧主可能停在片尾/ENDED（自动连播切走、播完前离开）：
        // 回切晋升时必须从头起播，不能僵在最后一帧。
        val atEnd = runCatching {
            val d = newExo.duration
            newExo.playbackState == Player.STATE_ENDED || (d > 0L && newExo.currentPosition >= d - 500L)
        }.getOrDefault(false)
        if (atEnd) runCatching { newExo.seekTo(0L) }
        // 第二层画面由各页 PlayerView 承载；第一层的 feed/playerView 绑定只在该模式关闭时生效，
        // 否则会把已出画槽位的视频输出抢到旧/不可见 surface 上（表现为声音在播、画面卡住）。
        // 第二层画面由各页 PlayerView 承载时（pageViews 非空）交给 refreshPagePlayers 处理；
        // TV 第二层是单一 playerView、首页 feed 是单 feedSurfaceView，主备互换/回切后必须立刻重绑，
        // 否则声音已在新实例上播，画面仍停在旧实例或旧帧。
        if (!auxPreloadEnabled || pageViews.isEmpty()) {
            feedSurfaceView?.let { view -> if (view.player !== newExo) view.player = newExo }
            playerView?.let { view -> if (view.player !== newExo) view.player = newExo }
        }

        // 会话状态切到新集（与普通 prepare 换集同口径：每集重新给降档/重试机会）。
        index = targetIndex
        remote = promotedRemote
        // 槽位预加载阶段不扩预读；主路稳定后再扩到常规窗口，连续快切期间把带宽留给邻集首块。
        scheduleWidenAhead(newExo, targetIndex, promotedRemote)
        qualityLabel = promotedQuality
        currentStreamRequestedQuality = promotedRequestedQuality
        // 新集重新给降档机会：只恢复这条预载流自己的绿屏降档标记，不继承上一集的临时降档。
        resetEpisodeQualityState()
        resetWeakNetworkForEpisodeSwitch(targetIndex)
        nonAlignedDowngraded = promotedGreen
        error = null
        switchingTo = -1
        stopDanmaku()
        danmakuLoaded = 0
        val state = newExo.playbackState
        val readyNow = state == Player.STATE_READY
        ready = readyNow
        buffering = !readyNow && state != Player.STATE_ENDED
        loadingLabel = if (readyNow) "" else "正在切换第 ${targetIndex + 1} 集"
        duration = runCatching { newExo.duration }.getOrDefault(0L).coerceAtLeast(0L)
        position = runCatching { newExo.currentPosition }.getOrDefault(0L).coerceAtLeast(0L)
        firstFrameSettleAt = 0L
        firstFrameReady = renderedFirstFrame[newExo] == true
        // 槽位本身已出过首帧、画面立即可见：不要先挂一句「正在切换第 N 集」盖住画面等下一次回调再清。
        if (firstFrameReady) clearSwitchLoadingLabel()
        // 槽位在极小缓冲档；晋升主路后先切到首帧快速档，已出画时延迟片刻再切稳态大缓冲，
        // 避免刚起步就被稳态 2.5s 起播阈值判定成缓冲。
        loadControl.beginFirstFrame()
        promotedRemote?.resumeAhead()
        if (firstFrameReady) {
            // 槽位晋升前已渲染过首帧（被主备互换时首帧已在画面上）：直接进轻缓冲并向稳态过渡。
            loadControl.beginLite()
            scheduleSteadyBuffer(newExo, targetIndex)
        } else if (readyNow) {
            mainHandler.postDelayed({
                if (!released && player === newExo && ready) loadControl.beginLite()
            }, PROMOTED_FAST_START_MS)
        }
        // 会话状态已切到新集后再起播：即使回调同步到达，读到的也是新 index/remote。
        newExo.playWhenReady = allowAutoPlay()
        // 晋升的是刚开始准备的槽位（IDLE 尚未收到 prepare 状态回调）时，立即 prepare。
        if (newExo.playbackState == Player.STATE_IDLE) runCatching { newExo.prepare() }
        newExo.videoFormat?.let { format ->
            videoWidth = format.width
            videoHeight = format.height
            videoBitrate = format.bitrate
            videoFrameRate = format.frameRate
            videoCodec = prettyCodec(format.sampleMimeType, format.codecs)
            hdrLabel = when (format.colorInfo?.colorTransfer) {
                C.COLOR_TRANSFER_ST2084 -> "HDR10"
                C.COLOR_TRANSFER_HLG -> "HLG"
                else -> "SDR"
            }
            videoBitDepth = if (hdrLabel == "SDR") 8 else 10
            newExo.audioFormat?.let { af ->
                audioCodec = prettyCodec(af.sampleMimeType, af.codecs)
                audioChannels = af.channelCount
            }
        }
        if (readyNow) {
            newExo.videoFormat?.let { noticeGreenRiskIfNeeded(it.width, it.height) }
            promoteFirstFrameIfReady()
            startDanmaku()
        }
        PlaybackDiagnostics.event("AUX_PROMOTE", "switch to preloaded neighbor", mapOf(
            "fromIndex" to oldIndex, "targetIndex" to targetIndex,
            "direction" to if (targetIndex > oldIndex) 1 else -1,
            "keptOldAsShared" to keepOldAsShared,
            "oldPositionMs" to (oldMainPosition ?: -1L),
            "state" to state,
            "firstFrameReady" to firstFrameReady,
            "poolSize" to auxSlots.size,
        ))
        // 补齐新的邻集预渲染（复用轮转出的实例，只加载窗口最远端）。
        ensureAuxAround(targetIndex)
        refreshPagePlayers()
        // 目标页若已绑着该槽位实例（预渲染首帧就在这块 SurfaceView 上），绝不能先清空再重挂：
        // 那会重建输出 Surface，页面已经拿到的首帧被丢掉，表现就是每次切集都先黑/出图标再出画。
        // 只有尚未绑定时才补挂；离屏兜底/页面刚组合的情况由 bindPageView 自行接管。
        pageViews[targetIndex]?.let { view ->
            runCatching { if (view.player !== newExo) view.player = newExo }
        }
        // 页面已经接管新主的 Surface 后再移除它原来的离屏 SurfaceView，避免移除瞬间黑一帧。
        releaseOffscreenView(promotedOffscreen)
        return true
    }

    /** 复用官方 ShortPlayerSharePool 思路：按 vid 存已播暂停实例，容量上限 [SHARE_POOL_MAX]。 */
    private fun rememberSharedMain(entry: SharedMain) {
        val key = episodeKey(episodes.getOrNull(entry.episodeIndex).orEmpty())
        if (key.isBlank()) {
            releasePlayerResource(entry.exo)
            closeRemote(entry.remote)
            return
        }
        val evicted = if (sharePool.size >= SHARE_POOL_MAX) {
            sharePool.remove(sharePool.keys.first())
        } else {
            sharePool.remove(key)
        }
        // 同 vid 旧实例或超容量淘汰实例一并释放，杜绝隐藏的播放器堆积。
        if (evicted != null && evicted.exo !== entry.exo) {
            releasePlayerResource(evicted.exo)
            closeRemote(evicted.remote)
        }
        // 入池即暂停后台预读并冻结 ExoPlayer 加载：回切前它不应继续抢带宽。
        runCatching { entry.loadControl.freeze() }
        runCatching { entry.remote.pauseAhead() }
        sharePool[key] = entry
        PlaybackDiagnostics.event("SHARE_PUSH", "pause and keep played player", mapOf(
            "episodeIndex" to entry.episodeIndex, "poolSize" to sharePool.size,
        ))
    }

    private fun clearSharePool() {
        sharePool.values.forEach { entry ->
            releasePlayerResource(entry.exo)
            closeRemote(entry.remote)
        }
        sharePool.clear()
    }

    /**
     * 回切命中已播池（对齐官方 V4/resumeSharePlayer）：pull 出原播放器直接 resume，
     * 不重新解析、不重建解码器，旧主顺次入池，保证 A↔B 往返都瞬时。
     */
    private fun tryResumeShared(targetIndex: Int, startMs: Long): Boolean {
        if (released || !auxPreloadEnabled || startMs != 0L) return false
        val id = episodes[targetIndex]
        val key = episodeKey(id)
        val entry = sharePool.remove(key) ?: return false
        // 该实例挂载的是旧档位流（弱网恢复/换档后），回切不能直接沿用它，交给后续按当前目标档位重取。
        if (!matchesDesiredQuality(entry.requestedQuality)) {
            PlaybackDiagnostics.event("SHARE_QUALITY_MISMATCH", "shared player stream quality stale", mapOf(
                "targetIndex" to targetIndex, "requestedQuality" to entry.requestedQuality,
                "desiredQuality" to desiredQuality,
            ))
            releasePlayerResource(entry.exo)
            closeRemote(entry.remote)
            return false
        }
        val oldExo = player
        val oldIndex = index
        val oldRemote = remote
        val oldLc = loadControl
        val oldQuality = qualityLabel
        val oldGreen = nonAlignedDowngraded
        val oldRequestedQuality = currentStreamRequestedQuality
        saveLeavingEpisode(targetIndex)
        discardQueue()
        // 旧集切走即停预读，避免和回切流的按需读取抢带宽。
        oldRemote?.let { runCatching { it.pauseAhead() } }
        if (oldExo != null && oldExo !== entry.exo) {
            activeMainListener?.let { listener -> runCatching { oldExo.removeListener(listener) } }
            runCatching { oldExo.playWhenReady = false }
            runCatching { oldExo.volume = 0f }
            runCatching { oldExo.pause() }
            if (oldRemote != null && oldExo.playerError == null &&
                oldExo.playbackState != Player.STATE_IDLE && oldIndex in episodes.indices
            ) {
                rememberSharedMain(
                    SharedMain(oldExo, oldLc, oldRemote, oldIndex, oldQuality, oldGreen, oldRequestedQuality),
                )
            } else {
                oldRemote?.let(::releaseSoon)
                releasePlayerResource(oldExo)
            }
        }
        activeMainListener = null
        detachDecoderWatch()
        val newExo = entry.exo
        loadControl = entry.loadControl
        player = newExo
        val listener = mainListenerFor(newExo)
        newExo.addListener(listener)
        activeMainListener = listener
        attachDecoderWatch(newExo)
        runCatching { newExo.setAudioAttributes(mediaAudioAttributes(), false) }
        runCatching { newExo.setHandleAudioBecomingNoisy(true) }
        runCatching { newExo.setWakeMode(if (keepAliveInBackground) C.WAKE_MODE_NETWORK else C.WAKE_MODE_NONE) }
        runCatching { newExo.volume = 1f }
        runCatching { newExo.setPlaybackSpeed(speed) }
        // 第二层画面由各页 PlayerView 承载时（pageViews 非空）交给 refreshPagePlayers 处理；
        // TV 第二层是单一 playerView、首页 feed 是单 feedSurfaceView，主备互换/回切后必须立刻重绑，
        // 否则声音已在新实例上播，画面仍停在旧实例或旧帧。
        if (!auxPreloadEnabled || pageViews.isEmpty()) {
            feedSurfaceView?.let { view -> if (view.player !== newExo) view.player = newExo }
            playerView?.let { view -> if (view.player !== newExo) view.player = newExo }
        }
        index = targetIndex
        remote = entry.remote
        // 解除暂停留存时的加载冻结：回切先用轻缓冲档续播（不立刻拉 30s 抢邻集带宽），
        // 稳定停留后再由 scheduleSteadyBuffer 切回稳态大缓冲。
        runCatching { entry.loadControl.beginLite() }
        scheduleSteadyBuffer(newExo, targetIndex)
        // 已播池里的流在暂停期间已停预读；回切稳定后再恢复，避免连切时两路预读抢带宽。
        scheduleWidenAhead(newExo, targetIndex, entry.remote)
        qualityLabel = entry.qualityLabel
        currentStreamRequestedQuality = entry.requestedQuality
        // 新集重新给降档机会：只恢复该已播实例自己的绿屏降档标记。
        resetEpisodeQualityState()
        resetWeakNetworkForEpisodeSwitch(targetIndex)
        nonAlignedDowngraded = entry.greenDowngraded
        error = null
        switchingTo = -1
        stopDanmaku()
        danmakuLoaded = 0
        val state = newExo.playbackState
        val readyNow = state == Player.STATE_READY
        ready = readyNow
        buffering = !readyNow && state != Player.STATE_ENDED
        loadingLabel = if (readyNow) "" else "正在切换第 ${targetIndex + 1} 集"
        duration = runCatching { newExo.duration }.getOrDefault(0L).coerceAtLeast(0L)
        position = runCatching { newExo.currentPosition }.getOrDefault(0L).coerceAtLeast(0L)
        firstFrameSettleAt = 0L
        firstFrameReady = renderedFirstFrame[newExo] == true
        // 槽位本身已出过首帧、画面立即可见：不要先挂一句「正在切换第 N 集」盖住画面等下一次回调再清。
        if (firstFrameReady) clearSwitchLoadingLabel()
        val atEnd = runCatching {
            val d = newExo.duration
            newExo.playbackState == Player.STATE_ENDED || (d > 0L && newExo.currentPosition >= d - 500L)
        }.getOrDefault(false)
        if (atEnd) runCatching { newExo.seekTo(0L) }
        newExo.playWhenReady = allowAutoPlay()
        if (newExo.playbackState == Player.STATE_IDLE) runCatching { newExo.prepare() }
        auxDirection = if (targetIndex > oldIndex) 1 else -1
        ensureAuxAround(targetIndex)
        refreshPagePlayers()
        pageViews[targetIndex]?.let { view ->
            // 回切页若已绑着该实例，不先清空重挂（会重建输出 Surface 丢掉已缓冲的首帧）。
            runCatching { if (view.player !== newExo) view.player = newExo }
        }
        if (readyNow) {
            newExo.videoFormat?.let { noticeGreenRiskIfNeeded(it.width, it.height) }
            promoteFirstFrameIfReady()
            startDanmaku()
        }
        PlaybackDiagnostics.event("SHARE_RESUME", "resume played player from share pool", mapOf(
            "fromIndex" to oldIndex, "targetIndex" to targetIndex, "state" to state,
        ))
        return true
    }

    /** 会话彻底释放时销毁预渲染槽（仅 release() 调用；普通进出第二层只清内容复用实例）。 */
    private fun releaseAuxPlayers() {
        auxPreloadEnabled = false
        clearAuxPreparedCache()
        clearSharePool()
        renderedFirstFrame.clear()
        // 先解除页面 surface 绑定，再释放辅助实例（SurfaceView 不能挂着已 release 的 player）。
        detachPageViews()
        auxSlots.forEach { slot ->
            clearAuxSlot(slot)
            releasePlayerResource(slot.exo)
        }
        auxSlots.clear()
        auxSurfaceHost?.let { host ->
            runCatching { (host.parent as? ViewGroup)?.removeView(host) }
        }
        auxSurfaceHost = null
        pagePlayers.clear()
        pageViews.clear()
        pageShownFrame.clear()
    }

    // ------------------------------------------------------------ 单实例 playlist 预载

    /**
     * 把下一集作为第二个 MediaItem 追加到同一个播放器队列，用 PreloadConfiguration
     * 在当前集播放期间预载；播完自动过渡，手动切集直接前进。
     */
    private fun queueNextEpisode(current: Int, force: Boolean = false) {
        PlaybackDiagnostics.event("QUEUE_REQUEST", "queue next episode", mapOf(
            "currentIndex" to current, "nextIndex" to current + 1, "force" to force,
            "queuedIndex" to queuedIndex,
            "preparingIndex" to queuePreparingIndex, "jobActive" to (queueJob?.isActive == true),
        ))
        if (released) return
        // 单播放器 playlist 预载是唯一的连播预载路径。
        // 该开关只决定是否启用第二路解码器；单播放器始终提前准备下一集。
        val nextIndex = current + 1
        if (nextIndex > episodes.lastIndex) {
            discardQueue()
            return
        }
        if (queuedIndex == nextIndex && queuedStream != null &&
            matchesDesiredQuality(queuedStream!!.requestedQuality)
        ) return
        if (queuePreparingIndex == nextIndex && queueJob?.isActive == true) return
        val exo = player ?: return
        discardQueue()
        val targetId = episodes[nextIndex]
        // 下一集预载档位快照：只跟随用户设定 + 当前弱网档位，不继承当前集的临时降档；
        // 同一轮预载内 peek 与取流使用同一档位，避免取流途中目标档位漂移。
        val targetQuality = desiredQuality
        val requestGeneration = ++queueGeneration
        queuePreparingIndex = nextIndex
        val result = CompletableDeferred<PreparedStream>()
        queueInFlight = result
        PlaybackDiagnostics.event("QUEUE_START", "fetch next episode", mapOf(
            "targetIndex" to nextIndex, "generation" to requestGeneration, "quality" to targetQuality,
        ))
        queueJob = scope.launch {
            val pending = AtomicReference<PreparedStream?>(null)
            val selfJob = coroutineContext[Job]
            val creating = AtomicReference<RemoteVideo?>(null)
            selfJob.abortRemoteOnCancel(creating)
            try {
                val prepared = withContext(Dispatchers.IO) {
                    // 剧内 5 集批预热正在后台把 +1 完整地址落进 90s 缓存；最多短候 600ms，
                    // 命中后 createPreparedStream 直接零解析，避免提前发一路 INTERACTIVE
                    // resolveMedia 抢闸门/现场解析。超时仍走原路径，不影响可用性。
                    val cacheId = episodeKey(targetId)
                    val deadline = SystemClock.elapsedRealtime() + QUEUE_CACHE_WAIT_MS
                    while (isActive && SystemClock.elapsedRealtime() < deadline &&
                        HongguoJsStreamSource.peek(cacheId, targetQuality) == null
                    ) {
                        delay(60L)
                    }
                    runCatching {
                        createPreparedStream(
                            repository.http, targetId, aheadBytes = preloadAheadBytes(),
                            qualityHint = targetQuality,
                            cancelCheck = { selfJob?.isActive == false },
                            onVideoCreated = { creating.set(it) },
                        )
                            .also(pending::set)
                            .also { creating.set(null) }
                            .also { it.video.warm() } // 启动后台预读：切集后首帧到连续播放不断流
                    }.getOrNull()
                }
                if (released || queueGeneration != requestGeneration || prepared == null) {
                    if (queueGeneration == requestGeneration) queuePreparingIndex = -1
                    result.completeExceptionally(java.io.IOException("下一集预载未完成"))
                    return@launch
                }
                queuePreparingIndex = -1
                // 第二层已启用预渲染：第一层遗留的在途预载不再追加 playlist，
                // 直接落进邻集预解析缓存，正在等的邻槽可立刻接管——零重复解析/下载。
                if (auxPreloadEnabled) {
                    if (nextIndex == index + 1) {
                        pending.compareAndSet(prepared, null)
                        storeCachedPrepared(nextIndex, targetId, prepared)
                        result.cancel()
                        PlaybackDiagnostics.event("AUX_HANDOFF_READY", "in-flight queue stream handed to aux cache", mapOf(
                            "targetIndex" to nextIndex, "episodeId" to targetId, "quality" to prepared.quality,
                        ))
                        ensureAuxAround(index)
                    } else {
                        result.cancel()
                    }
                    return@launch
                }
                // 先把流从 finally 的兜底关闭里移出所有权，再交出结果：
                // 用户抢先点下一集时 prepare 会等待并接管它，绝不能在这里被误关。
                pending.compareAndSet(prepared, null)
                result.complete(prepared)
                if (index != current) return@launch
                queuedIndex = nextIndex
                queuedStream = prepared
                PlaybackDiagnostics.event("QUEUE_READY", "next episode stream prepared", mapOf("targetIndex" to nextIndex, "quality" to prepared.quality, "autoNext" to library.autoNext))
                queuedAppended = false
            // 自动连播开启才加入 playlist。关闭自动连播时仅缓存 RemoteVideo，
            // 手动按「下一集」仍可直接复用预载，但播放器不会自己跳集。
            if (library.autoNext) {
                runCatching { exo.removeMediaItems(0, exo.currentMediaItemIndex) }
                if (force) runCatching {
                    exo.setPreloadConfiguration(ExoPlayer.PreloadConfiguration(PLAYLIST_PRELOAD_US))
                }
                runCatching { exo.addMediaSource(episodeSource(targetId, prepared.video)) }
                    .onSuccess { queuedAppended = true }
                    .onFailure {
                        queuedIndex = -1
                        queuedStream = null
                        queuedAppended = false
                        closeRemote(prepared.video)
                    }
            }
            } finally {
                pending.getAndSet(null)?.video?.let(::closeRemote)
            }
        }
    }

    /**
     * 手机端上一集预载：与下一集不同，它不能追加进单播放器 playlist，
     * 只把已解析并预热好的 RemoteVideo 缓存起来，点「上一集」时直接接管，零现场解析。
     */
    private fun queuePreviousEpisode(current: Int) {
        if (released || current <= 0) {
            discardPrevious()
            return
        }
        val prevIndex = current - 1
        if (previousPrepared != null && previousPreparingIndex == prevIndex &&
            matchesDesiredQuality(previousPrepared!!.requestedQuality)
        ) return
        if (previousPreparingIndex == prevIndex && previousJob?.isActive == true) return
        discardPrevious()
        val targetId = episodes[prevIndex]
        val targetQuality = desiredQuality
        val generation = ++previousGeneration
        previousPreparingIndex = prevIndex
        previousJob = scope.launch {
            val selfJob = coroutineContext[Job]
            val creating = AtomicReference<RemoteVideo?>(null)
            selfJob.abortRemoteOnCancel(creating)
            val cacheId = episodeKey(targetId)
            val deadline = SystemClock.elapsedRealtime() + QUEUE_CACHE_WAIT_MS
            // 让 +1 与当前集先拿资源，再短候上一集地址落缓存。
            delay(200L)
            while (isActive && SystemClock.elapsedRealtime() < deadline &&
                HongguoJsStreamSource.peek(cacheId, targetQuality) == null
            ) {
                delay(60L)
            }
            val prepared = withContext(Dispatchers.IO) {
                runCatching {
                    createPreparedStream(
                        repository.http, targetId, aheadBytes = PRELOAD_AHEAD_DEFAULT_BYTES,
                        qualityHint = targetQuality,
                        cancelCheck = { selfJob?.isActive == false },
                        onVideoCreated = { creating.set(it) },
                    )
                        .also { creating.set(null) }
                        .also { it.video.warm() }
                }.getOrNull()
            }
            if (released || previousGeneration != generation || prepared == null) {
                if (previousGeneration == generation) previousPreparingIndex = -1
                prepared?.video?.let(::closeRemote)
                return@launch
            }
            previousPrepared = prepared
            previousPreparingIndex = -1
            PlaybackDiagnostics.event("PREVIOUS_READY", "previous episode stream prepared", mapOf(
                "targetIndex" to prevIndex, "quality" to prepared.quality,
            ))
        }
    }

    private fun discardPrevious() {
        previousGeneration += 1
        previousJob?.cancel()
        previousJob = null
        previousPreparingIndex = -1
        previousPrepared?.video?.let(::releaseSoon)
        previousPrepared = null
    }

    /** 消费一份已预载好的流并直接 attach；供下一集缓存与上一集缓存共用。 */
    private fun attachPreparedStream(prepared: PreparedStream, targetIndex: Int): Boolean {
        val exo = player ?: return false
        switchingTo = -1
        saveLeavingEpisode(targetIndex)
        val previous = remote
        index = targetIndex
        error = null
        errorKind = ""
        position = 0L
        duration = 0L
        buffering = true
        ready = false
        resetFrameStall()
        loadingLabel = "正在切换第 ${targetIndex + 1} 集"
        loadJob?.cancel()
        stopDanmaku()
        danmakuLoaded = 0
        runCatching { exo.playWhenReady = false }
        runCatching { exo.stop() }
        runCatching { exo.clearMediaItems() }
        discardQueue()
        remote = prepared.video
        qualityLabel = prepared.quality
        currentStreamRequestedQuality = prepared.requestedQuality
        // 新集重新给降档机会：上一集的解码/绿屏降档与重试计数绝不跨集残留。
        resetEpisodeQualityState()
        resetWeakNetworkForEpisodeSwitch(targetIndex)
        nonAlignedDowngraded = prepared.greenDowngraded
        previous?.let(::releaseSoon)
        applyPlaylistPolicy(exo)
        attach(prepared.video, targetIndex, 0L)
        return true
    }

    /** 目标集已在队列里且就是下一项：直接前进，由 onMediaItemTransition 统一收尾。 */
    private fun switchToQueued(targetIndex: Int): Boolean {
        val exo = player ?: return false
        if (switchingTo == targetIndex && SystemClock.elapsedRealtime() - switchingAt < SWITCH_GUARD_MS) return true
        // 上一集命中手机端预载缓存：直接接管，不走现场解析；签发过期则丢弃重解析。
        if (targetIndex == index - 1) {
            val prepared = previousPrepared ?: return false
            previousPrepared = null
            previousJob?.cancel()
            previousJob = null
            if (!isStreamFresh(prepared)) {
                PlaybackDiagnostics.event("PREVIOUS_STALE", "previous episode preload expired", mapOf("targetIndex" to targetIndex))
                releaseSoon(prepared.video)
                return false
            }
            if (!matchesDesiredQuality(prepared.requestedQuality)) {
                PlaybackDiagnostics.event("PREVIOUS_QUALITY_MISMATCH", "previous preload quality stale", mapOf("targetIndex" to targetIndex))
                releaseSoon(prepared.video)
                return false
            }
            return attachPreparedStream(prepared, targetIndex)
        }
        val currentQueued = queuedStream ?: return false
        if (!isStreamFresh(currentQueued)) {
            PlaybackDiagnostics.event("QUEUE_STALE", "next episode preload expired", mapOf("targetIndex" to targetIndex))
            discardQueue()
            return false
        }
        if (!matchesDesiredQuality(currentQueued.requestedQuality)) {
            PlaybackDiagnostics.event("QUEUE_QUALITY_MISMATCH", "queued preload quality stale", mapOf("targetIndex" to targetIndex))
            discardQueue()
            return false
        }
        if (queuedIndex != targetIndex) return false

        // autoNext 关闭时只做预解析缓存，不追加 playlist；手动切集直接消费缓存流。
        if (!queuedAppended) {
            queuedStream = null
            queuedIndex = -1
            queuedAppended = false
            return attachPreparedStream(currentQueued, targetIndex)
        }

        val nextItem = exo.currentMediaItemIndex + 1
        if (nextItem >= exo.mediaItemCount) return false
        if (exo.getMediaItemAt(nextItem).mediaId != episodes[targetIndex]) return false
        switchingTo = targetIndex
        switchingAt = SystemClock.elapsedRealtime()
        if (!runCatching { exo.seekToNextMediaItem() }.isSuccess) {
            switchingTo = -1
            return false
        }
        mainHandler.postDelayed({
            if (!released && switchingTo == targetIndex && index != targetIndex) {
                switchingTo = -1
                prepare(targetIndex, 0L)
            }
        }, SWITCH_FALLBACK_MS)
        return true
    }

    /** 队列过渡完成：把界面状态、进度、弹幕、数据源全部换到新集，并继续预载再下一集。 */
    private fun applyEpisodeTransition(newIndex: Int) {
        if (newIndex !in episodes.indices) return
        PlaybackDiagnostics.event("EPISODE_TRANSITION_BEGIN", "playlist transition", mapOf(
            "fromIndex" to index, "toIndex" to newIndex, "queuedIndex" to queuedIndex,
            "queuePreparingIndex" to queuePreparingIndex, "mediaItemCount" to (player?.mediaItemCount ?: -1),
        ))
        switchingTo = -1
        val queuedRaw = queuedStream?.takeIf { queuedIndex == newIndex }
        val queuedQualityOk = queuedRaw == null || matchesDesiredQuality(queuedRaw.requestedQuality)
        val queued = if (queuedQualityOk) queuedRaw else null
        saveLeavingEpisode(newIndex)
        val previous = remote
        index = newIndex
        error = null
        position = 0L
        duration = 0L
        buffering = true
        ready = false
        resetFrameStall() // 切集不换 player 实例，帧时间戳必须清零，避免用旧集最后一帧误判新集。
        loadingLabel = ""
        stopDanmaku()
        danmakuLoaded = 0
        // 每集重新给降档机会：上一集的解码/绿屏降档与重试计数绝不跨集残留。
        resetEpisodeQualityState()
        resetWeakNetworkForEpisodeSwitch(newIndex)
        if (queued != null) {
            remote = queued.video
            qualityLabel = queued.quality
            currentStreamRequestedQuality = queued.requestedQuality
            // 预载流降档发生在取流阶段（未登记全局标志），切上来时恢复，供调试面板正确显示。
            nonAlignedDowngraded = queued.greenDowngraded
            queuedIndex = -1
            queuedStream = null
            queuedAppended = false
        } else if (queuedRaw != null) {
            // 自动连播到下一集，但队列预载流是旧档位（如切集途中网络恢复/弱网档位变化）：
            // 不能把旧档位流直接沿用成新集画质；摘掉旧队列项并按当前目标档位强制重取。
            PlaybackDiagnostics.event(
                "EPISODE_TRANSITION_QUALITY_MISMATCH",
                "queued stream quality stale at auto transition",
                mapOf(
                    "targetIndex" to newIndex,
                    "requestedQuality" to queuedRaw.requestedQuality,
                    "desiredQuality" to desiredQuality,
                ),
            )
            // 当前播放器已挂上这份旧档位媒体源（transition 刚推进到这里）：先停止，避免摘队列后
            // 旧源仍被播放器读取（RemoteVideo 延迟 800ms 释放），等下一拍按当前目标档位重新取流。
            runCatching { player?.stop() }
            discardQueue()
            remote = null
            currentStreamRequestedQuality = 0
        } else {
            remote = null
            currentStreamRequestedQuality = 0
        }
        previous?.let(::releaseSoon)
        if (queuedRaw != null && queued == null) {
            mainHandler.post {
                if (!released && index == newIndex) {
                    prepare(newIndex, 0L, forceNormal = true, silent = true)
                }
            }
            return
        }
        val exo = player
        if (exo != null && exo.playbackState == Player.STATE_READY) {
            runCatching {
                duration = exo.duration.coerceAtLeast(0L)
                exo.videoFormat?.let { format ->
                    videoWidth = format.width
                    videoHeight = format.height
                    videoBitrate = format.bitrate
                    videoFrameRate = format.frameRate
                    videoCodec = prettyCodec(format.sampleMimeType, format.codecs)
                    hdrLabel = when (format.colorInfo?.colorTransfer) {
                        C.COLOR_TRANSFER_ST2084 -> "HDR10"
                        C.COLOR_TRANSFER_HLG -> "HLG"
                        else -> "SDR"
                    }
                    videoBitDepth = if (hdrLabel == "SDR") 8 else 10
                    exo.audioFormat?.let { af ->
                        audioCodec = prettyCodec(af.sampleMimeType, af.codecs)
                        audioChannels = af.channelCount
                    }
                    // playlist 过渡不回调 STATE_READY，按真实宽高补一次降档失败提示。
                    noticeGreenRiskIfNeeded(format.width, format.height)
                }
            }
            ready = true
            buffering = false
            startDanmaku()
        }
        PlaybackDiagnostics.event("EPISODE_TRANSITION_END", "playlist transition applied", mapOf("episodeIndex" to index, "hasQueuedStream" to (queued != null)))
        if (auxPreloadEnabled) {
            refreshPagePlayers()
            ensureAuxAround(newIndex)
        } else {
            queueNextEpisode(newIndex)
            if (com.hongguotv.nativeapp.DeviceFormDetector.detect(context) !=
                com.hongguotv.nativeapp.DeviceForm.TV
            ) {
                queuePreviousEpisode(newIndex)
            }
        }
    }

    /**
     * 进入第二层时接管第一层 playlist 队列里正在预载的下一集：
     * 不取消在途协程，只摘掉已追加的 playlist 项；它完成后会落进邻集预解析缓存，
     * 由邻槽直接挂载。返回 false 表示没有可接管的在途任务，调用方按原逻辑 discardQueue。
     */
    private fun handoffQueueToAux(): Boolean {
        if (queueJob?.isActive != true || queueInFlight?.isActive != true) return false
        val target = queuePreparingIndex
        if (target != index + 1 || target !in episodes.indices) return false
        val targetId = episodes[target]
        val exo = player
        if (queuedAppended && exo != null) {
            for (i in exo.mediaItemCount - 1 downTo 0) {
                if (i != exo.currentMediaItemIndex && exo.getMediaItemAt(i).mediaId == targetId) {
                    runCatching { exo.removeMediaItem(i) }
                }
            }
        }
        queuedIndex = -1
        queuedAppended = false
        queuedStream?.video?.let(::releaseSoon)
        queuedStream = null
        discardPrevious()
        // 结果改由 queueJob 按 auxPreloadEnabled 分支写进邻集缓存；旧 deferred 不再有人消费。
        queueInFlight = null
        PlaybackDiagnostics.event("AUX_HANDOFF_QUEUE", "keep first-layer queue flight for aux", mapOf(
            "targetIndex" to target, "episodeId" to targetId,
        ))
        return true
    }

    /** 关闭预载通道：把已追加的下一集从队列里摘掉，再释放它的数据源。 */
    private fun discardQueue() {
        queueGeneration += 1
        queueJob?.cancel()
        queueJob = null
        queueInFlight?.completeExceptionally(java.io.IOException("预载队列已放弃"))
        queueInFlight = null
        queuePreparingIndex = -1
        val exo = player
        val targetId = episodes.getOrNull(queuedIndex)
        // 只有实际追加进 playlist 的项目才需要摘除；未追加的缓存仅释放数据源。
        if (queuedAppended && exo != null && targetId != null) {
            for (i in exo.mediaItemCount - 1 downTo 0) {
                if (i != exo.currentMediaItemIndex && exo.getMediaItemAt(i).mediaId == targetId) {
                    runCatching { exo.removeMediaItem(i) }
                }
            }
        }
        queuedIndex = -1
        queuedAppended = false
        queuedStream?.video?.let(::releaseSoon)
        queuedStream = null
        discardPrevious()
    }

    /** 切集后旧数据源可能仍被上一个 MediaItem 的 MediaSource 引用，延后关闭。 */
    private fun releaseSoon(video: RemoteVideo) {
        // 会话已释放：不再排延迟任务，直接关闭（release 期间 mainHandler 已清空）。
        if (released) {
            closeRemote(video)
            return
        }
        PlaybackDiagnostics.event("REMOTE_RELEASE_SCHEDULED", "remote close scheduled after 800ms", mapOf("delayMs" to 800L, "episodeIndex" to index))
        retiredRemotes += video
        mainHandler.postDelayed({
            if (!retiredRemotes.remove(video)) return@postDelayed
            PlaybackDiagnostics.event("REMOTE_RELEASE_BEGIN", "closing retired RemoteVideo")
            closeRemote(video)
            PlaybackDiagnostics.event("REMOTE_RELEASE_END", "retired RemoteVideo closed")
        }, 800L)
    }

    /** 给同一播放器实例配置 playlist 预载深度。 */
    private fun applyPlaylistPolicy(exo: ExoPlayer) {
        runCatching {
            exo.setPreloadConfiguration(
                ExoPlayer.PreloadConfiguration(PLAYLIST_PRELOAD_US)
            )
        }
    }

    private fun episodeSource(id: String, video: RemoteVideo): MediaSource {
        // 已离线缓存的集：直接读本地明文 MP4，不走网络/解密。
        // 公共下载目录里的缓存是 content:// URI（MediaStore），私有目录/旧系统是文件路径。
        // 若原分集已删除但存在合并产物，则读取合并文件并用 ClippingMediaSource 裁出本集区间，
        // 使切换、续播、下一集仍按普通单集时间轴工作。
        val manager = com.hongguotv.nativeapp.ui.data.MobileDownloadManager.get(context)
        val localCached = manager.localPath(series.id, id)
        val merged = if (localCached == null) manager.mergedSegmentFor(series.id, id) else null
        val localPath = localCached ?: merged?.path
        val localUri = localPath?.let { p ->
            if (p.startsWith("content://")) android.net.Uri.parse(p)
            else android.net.Uri.fromFile(java.io.File(p))
        }
        val item = MediaItem.Builder()
            .setMediaId(id)
            .setUri(
                localUri
                    ?: android.net.Uri.parse("hongguotv://episode/$id?q=${android.net.Uri.encode(video.info.quality.ifBlank { "auto" })}")
            )
            .setMimeType(MimeTypes.VIDEO_MP4)
            .build()
        val source = ProgressiveMediaSource.Factory(
            VideoPlaybackCache.dataSourceFactory(context, video, localPath = localPath)
        ).createMediaSource(item)
        if (merged == null) return source
        return ClippingMediaSource.Builder(source)
            .setStartPositionUs(merged.startUs)
            .setEndPositionUs(merged.endUs)
            .build()
    }

    /**
     * 关闭流；主链路共享 repository.http，不在此表登记。
     * 账本记录首次关闭，重复路径（主路/邻槽/已播池/取消任务）不会重复拆资源。
     */
    private fun closeRemote(video: RemoteVideo) {
        when (resources.releaseRemote(video)) {
            PlaybackResourceLedger.ReleaseOutcome.ALREADY_RELEASED -> return
            PlaybackResourceLedger.ReleaseOutcome.RELEASED,
            PlaybackResourceLedger.ReleaseOutcome.UNKNOWN -> runCatching { video.close() }
        }
    }

    // ---------------------------------------------------------------- 弹幕

    /** 此刻因轨道/焦点槽位排不下被丢弃的官方弹幕，随播放态心跳上报给手机端「一键生成」。 */
    fun recentDroppedDanmaku(): List<com.hongguotv.core.LanModels.DroppedDanmaku> =
        danmakuView?.recentDroppedDanmaku().orEmpty()

    /** 此刻正常显示的真实官方弹幕只读快照，供手机端作为本集真实候选。 */
    fun recentVisibleDanmaku(): List<com.hongguotv.core.LanModels.DroppedDanmaku> =
        danmakuView?.recentVisibleDanmaku().orEmpty()

    fun attachDanmaku(view: DanmakuRenderer) {
        // 旋转 key 重建会产生全新的 DanmakuView 实例。旧 loader 曾 bind 在已销毁的旧 view 上，
        // 而 startDanmaku 有同集去重（loader!=null && key 相同 → return）：若不处理，新 view
        // 的 startDanmaku 会直接 return、永远 bind 不到 loader（日志 attached 恢复后仍
        // loader=false 的根因）。故检测到新实例时清掉旧 loader 与去重键，强制重新 bind。
        if (danmakuView !== view) {
            danmakuLoader?.cancel()
            danmakuLoader = null
            danmakuKey = ""
        }
        danmakuView = view
        // 页面级激活驱动：只在这里开 tick，旋转/切集都不碰。
        view.activate(true)
        applyDanmakuPrefs()
        view.setBlockedFilter { extras.blocks(it) }
        startDanmaku()
    }

    /** 局域网实时弹幕：直接叠加到当前弹幕宿主的独立通道，不碰官方弹幕调度。 */
    fun showRemoteDanmaku(
        text: String,
        color: Int? = null,
        position: Int = 0,
        repeat: Int = 1,
    ) {
        danmakuView?.showRemote(text, color, position, repeat)
    }

    /** 离开弹幕宿主（退出播放页）时停驱动并彻底释放引用，含 View 持有的 Activity context。
     *  旋转由 PlayerScreen 的 key(needsTexture) 处理：会新建 View 并重新 attachDanmaku，
     *  不依赖旧引用，所以这里置 null 是安全的。 */
    fun detachDanmaku(view: DanmakuRenderer) {
        if (danmakuView === view) {
            danmakuLoader?.cancel()
            danmakuLoader = null
            danmakuKey = ""
            runCatching { view.unbind() }
            view.activate(false)
            danmakuView = null
        }
    }

    private fun applyDanmakuPrefs() {
        val view = danmakuView ?: return
        view.applyPrefs(library.danmakuOpacity, library.danmakuFont, library.danmakuSpeed, library.danmakuRows)
        view.setColorMode(extras.danmakuColorMode)
        view.setMergeRepeat(library.danmakuMergeRepeat)
        view.setMergeRules(
            showN = library.danmakuShowN,
            focus = library.danmakuFocus,
            windowSec = library.danmakuWindowSec,
            threshold = library.danmakuFocusThreshold,
            holdSteps = library.danmakuHoldSteps,
        )
        view.setFocusAppearance(
            scaleIdx = library.danmakuFocusScale,
            slotsIdx = library.danmakuFocusSlots,
            fontColorMode = library.danmakuFocusFontColor,
            bgMode = library.danmakuFocusBg,
            bgAlphaIdx = library.danmakuFocusBgAlpha,
            posIdx = library.danmakuFocusPosition,
        )
        view.setCommentFocus(library.danmakuCommentFocus)
    }

    // --- 播放页内联弹幕面板 ---
    // 面板就在画面里调，不再把用户甩到设置页：数值写回 library/extras（与设置页同一份偏好、
    // 同样落盘），再立刻 applyDanmakuPrefs()，本集画面马上跟着变。
    // 镜像成 Compose state，左右键改完面板上的数字才能即时刷新。

    var danmakuOpacity by mutableIntStateOf(library.danmakuOpacity)
        private set
    var danmakuFont by mutableIntStateOf(library.danmakuFont)
        private set
    var danmakuSpeed by mutableIntStateOf(library.danmakuSpeed)
        private set
    var danmakuRows by mutableIntStateOf(library.danmakuRows)
        private set
    var danmakuColor by mutableIntStateOf(extras.danmakuColorMode)
        private set
    var danmakuFocus by mutableStateOf(library.danmakuFocus)
        private set

    fun changeDanmakuOpacity(value: Int) {
        danmakuOpacity = DanmakuPrefs.opacity(value)
        library.danmakuOpacity = danmakuOpacity
        applyDanmakuPrefs()
    }

    fun changeDanmakuFont(value: Int) {
        danmakuFont = DanmakuPrefs.font(value)
        library.danmakuFont = danmakuFont
        applyDanmakuPrefs()
    }

    fun changeDanmakuSpeed(value: Int) {
        danmakuSpeed = DanmakuPrefs.speed(value)
        library.danmakuSpeed = danmakuSpeed
        applyDanmakuPrefs()
    }

    fun changeDanmakuRows(value: Int) {
        danmakuRows = DanmakuPrefs.rows(value)
        library.danmakuRows = danmakuRows
        applyDanmakuPrefs()
    }

    /** 颜色取值 0=默认、1=多彩、2..9=八种单色，与设置页同一套编号。 */
    fun changeDanmakuColor(value: Int) {
        danmakuColor = value.coerceIn(0, 9)
        extras.danmakuColorMode = danmakuColor
        applyDanmakuPrefs()
    }

    /** 合并弹幕总开关，切换后统一下发渲染器重排当前窗口（含全部合并规则）。 */
    fun changeDanmakuMergeRepeat(value: Boolean) {
        danmakuMergeRepeat = value
        library.danmakuMergeRepeat = value
        applyDanmakuPrefs()
    }

    /** 焦点弹幕开关，切换后统一下发渲染器即时生效（与设置页共用同一份 library 偏好）。 */
    fun changeDanmakuFocus(value: Boolean) {
        danmakuFocus = value
        library.danmakuFocus = value
        applyDanmakuPrefs()
    }

    fun resetDanmakuStyle() {
        changeDanmakuOpacity(DanmakuPrefs.OPACITY_DEFAULT)
        changeDanmakuFont(DanmakuPrefs.FONT_DEFAULT)
        changeDanmakuSpeed(DanmakuPrefs.SPEED_DEFAULT)
        changeDanmakuRows(DanmakuPrefs.ROWS_DEFAULT)
        changeDanmakuColor(0)
        changeDanmakuMergeRepeat(false)
    }

    private fun startDanmaku() {
        val view = danmakuView ?: return
        if (!danmakuEnabled || currentEpisodeId.isBlank()) {
            danmakuLoader?.cancel()
            danmakuLoader = null
            danmakuKey = ""
            runCatching { view.unbind() }
            return
        }
        // 有些片源（HLS / 直播切片）拿不到时长，duration 一直是 0；
        // 给一个足够长的兜底时长，让弹幕先跑起来。
        val span = if (duration > 0L) duration else UNKNOWN_DURATION_MS
        val key = "$currentEpisodeId@$span"
        if (danmakuLoader != null && danmakuKey == key) return
        danmakuLoader?.cancel()
        applyDanmakuPrefs()
        val loader = DanmakuLoader(danmakuSource, series.id, currentEpisodeId, span)
        danmakuLoader = loader
        danmakuKey = key
        // 时钟与播放态都读 player 实时值：旋转重建后 player 字段自动指向新实例，
        // 不依赖 UI 快照或外部事件同步。
        view.bind(
            loader,
            { runCatching { player?.currentPosition }.getOrNull()?.coerceAtLeast(0L) ?: position },
            { p -> scope.launch(Dispatchers.IO) { runCatching { loader.loadUpTo(p) } } },
            playing,
            { (runCatching { player?.isPlaying }.getOrNull() == true) || playing },
        )
        scope.launch(Dispatchers.IO) {
            runCatching { loader.loadUpTo(position) }
        }
        // 当前集普通评论 → 焦点弹幕来源。异步拉取，完成后确认仍是本集、view 仍是当前实例，
        // 避免切集/旋转的迟到结果把旧集评论灌进新集。失败/空列表则本集不弹评论焦点。
        val focusSeriesId = series.id
        val focusVid = currentEpisodeId
        scope.launch(Dispatchers.IO) {
            val items = runCatching { loadCommentFocus(focusSeriesId, focusVid) }.getOrDefault(emptyList())
            withContext(Dispatchers.Main) {
                if (danmakuKey != key || danmakuView !== view || items.isEmpty()) return@withContext
                view.submitCommentFocus(items)
            }
        }
    }

    private fun stopDanmaku() {
        danmakuLoader?.cancel()
        danmakuLoader = null
        danmakuKey = ""
        runCatching { danmakuView?.unbind() }
    }

    /**
     * 画面停滞看门狗：每 400ms 心跳调用一次。
     *
     * 现象：播一会儿后画面冻结，但声音照常、进度条继续走、且不自动切下一集。
     * 根因是 video renderer 停摆——音频时钟独立推进，而 Media3 要等所有 renderer
     * 排空才进 STATE_ENDED，视频卡住就永远等不到，于是既不刷新也不切集。
     *
     * 这里不猜具体根因（硬解 buffer 累积 / surface 变换滞后 / codec 被回收 / 预载竞争
     * 都可能），只认最终事实：播放中却长时间没有新帧渲染。命中后先 seekTo 强制
     * 解码器 flush 重出帧（复用同一 player，内存零增长），连续自愈无效才降级重建。
     *
     * 全部判断都靠已有时钟和状态字段，不分配对象；帧回调本身只写一个 Long 时间戳。
     */
    private fun checkFrameStall(exo: ExoPlayer) {
        val lastFrameAt = lastVideoFrameAtMs
        // 守卫 1：只有「确实在播放」才检测。暂停/缓冲/未就绪/出错时无帧是正常的。
        // 另外新集首帧尚未出画前也不做停滞判定：切集等待本身可能长达 10s+，不能把加载
        // 时间算成「无新帧」，否则 READY 后第一轮心跳就会立刻 seek 打断刚出的首帧。
        val inNormalPlayback = ready && firstFrameReady && !buffering && error.isNullOrEmpty() &&
            exo.playbackState == Player.STATE_READY && exo.isPlaying
        // 守卫 2：片尾区间交给正常的 STATE_ENDED / 预载过渡处理，不在这里 seek，避免抢切集。
        val nearEnd = duration > 0L && position >= duration - 3_000L
        // 守卫 5：还没收到过任何帧（刚建实例/刚复位），没有判断依据。
        // 注意：守卫命中时只清「连续命中计数」，绝不清 frameStallRecovered / frameStallSeekAtMs。
        // 否则 seek 自愈后的缓冲窗口（!inNormalPlayback）会把「已自愈一次」的标记擦掉，
        // 使第二次命中仍走 seek 而非降级，retrySameStream 在该场景永远不可达（F1）。
        if (!inNormalPlayback || nearEnd || lastFrameAt <= 0L) {
            if (frameStallHits > 0) frameStallHits = 0
            return
        }
        val nowMs = SystemClock.elapsedRealtime()
        val silentMs = nowMs - lastFrameAt
        if (silentMs < VIDEO_STALL_THRESHOLD_MS) {
            // 有帧在正常渲染：本轮停滞结束（含此前的 seek 自愈成功），清干净整套标记，
            // 让下一次真卡顿时能重新获得一次 seek 机会。
            if (frameStallHits > 0 || frameStallRecovered || frameStallSeekAtMs > 0L) {
                frameStallHits = 0
                frameStallRecovered = false
                frameStallSeekAtMs = 0L
            }
            return
        }
        // silentMs 已超阈值且仍在正常播放态 → 确实长时间无帧。
        // 已经自愈过一次：先过观察期，再降级走现有的解码器原地重开路径。
        if (frameStallRecovered) {
            // seek 后 decoder flush + 关键帧重出需要时间，观察期内即便仍无帧也不急着重建，
            // 避免把「慢恢复」误判成「seek 无效」；观察期过仍无帧才判定 seek 失败。
            if (frameStallSeekAtMs > 0L && nowMs - frameStallSeekAtMs < VIDEO_STALL_SEEK_GRACE_MS) return
            PlaybackDiagnostics.event("VIDEO_STALL_ESCALATE", "seek recovery failed, rebuild", mapOf(
                "episodeIndex" to index, "silentMs" to silentMs, "positionMs" to position,
            ))
            // 重建前整套复位（含帧时间戳）：让看门狗在重建缓冲期静默，等新帧到达再恢复判定。
            resetFrameStall()
            val resumeAt = runCatching { exo.currentPosition }.getOrDefault(position)
            retrySameStream(resumeAt)
            return
        }
        frameStallHits += 1
        // 连续 3 次心跳（约 1.2s）都无帧才动手，滤掉单次抖动/解码瞬断。
        if (frameStallHits < VIDEO_STALL_CONFIRM_HITS) return
        frameStallHits = 0
        frameStallRecovered = true
        frameStallSeekAtMs = nowMs
        // 关键：这里不再清零 lastVideoFrameAtMs。清零会让守卫 5（lastFrameAt <= 0）在
        // 后续每次心跳都命中并 return，使降级分支永远不可达（F1 的根因之一）。
        // 保留旧帧时间戳，seek 成功后新帧会自然刷新它、走上面的恢复分支。
        val resumeAt = runCatching { exo.currentPosition }.getOrDefault(position)
        PlaybackDiagnostics.event("VIDEO_STALL_SEEK", "no video frames, seek to flush decoder", mapOf(
            "episodeIndex" to index, "silentMs" to silentMs, "positionMs" to resumeAt,
        ))
        // +1ms 保证是一次真实 seek，强制 decoder flush 并从最近关键帧重出画面。
        runCatching { exo.seekTo(resumeAt + 1L) }
    }

    /** 400ms 心跳里巡检预载流签发时间与清晰度策略：过期或档位不符则静默丢弃并补齐。 */
    private fun refreshStalePreloads() {
        if (released) return
        val queued = queuedStream
        if (queued != null && !matchesDesiredQuality(queued.requestedQuality)) {
            // 队列预载是按旧档位准备的（如弱网恢复后）：自动连播不能继承旧档位，立即清掉按新档位重取。
            PlaybackDiagnostics.event("QUEUE_QUALITY_MISMATCH", "queued next episode quality stale, re-preload", mapOf(
                "targetIndex" to queuedIndex, "requestedQuality" to queued.requestedQuality,
                "desiredQuality" to desiredQuality,
            ))
            queueNextEpisode(index, force = true)
        } else if (queuedAppended && queued != null && queuedIndex == index + 1 && !isStreamFresh(queued)) {
            PlaybackDiagnostics.event("QUEUE_STALE", "queued next episode expired, re-preload", mapOf("targetIndex" to queuedIndex))
            queueNextEpisode(index, force = true) // 内部先 discardQueue 摘掉 playlist 旧项，再静默重新解析
        }
        val prev = previousPrepared
        if (prev != null && !matchesDesiredQuality(prev.requestedQuality)) {
            PlaybackDiagnostics.event("PREVIOUS_QUALITY_MISMATCH", "previous preload quality stale, discard", mapOf(
                "requestedQuality" to prev.requestedQuality, "desiredQuality" to desiredQuality,
            ))
            discardPrevious()
        } else if (prev != null && !isStreamFresh(prev)) {
            previousPrepared = null
            previousJob?.cancel()
            previousJob = null
            previousPreparingIndex = -1
            releaseSoon(prev.video)
        }
    }

    fun refreshPosition() {
        val exo = player ?: return
        if (released) return
        // 位置与时长是进度条的唯一数据源：最先刷新并独立保护，
        // 避免 checkFrameStall / save 等后续步骤抛异常时让 position 停更。
        runCatching {
            position = exo.currentPosition.coerceAtLeast(0L)
            duration = exo.duration.coerceAtLeast(0L)
        }
        checkFrameStall(exo)
        runCatching {
            // Heartbeat 校正实际 MediaItem，修复极端回调时序下画面已切集而进度仍属于旧集。
            val actualIndex = exo.currentMediaItem?.mediaId?.let(episodes::indexOf) ?: -1
            if (actualIndex >= 0 && actualIndex != index) applyEpisodeTransition(actualIndex)
        }
        sampleWeakNetwork()
        networkMbps = if (weakNetSmoothedBps > 0L) {
            weakNetSmoothedBps / 1_000_000f
        } else {
            runCatching { bandwidthMeter.bitrateEstimate / 1_000_000f }.getOrDefault(0f)
        }
        maybeAutoAdjustQualityForWeakNetwork()
        refreshStalePreloads()
        // 换档暂停窗口到期后补一次邻集补齐，避免窗口内没有其它事件触发导致预载一直空着。
        if (auxPreloadEnabled && auxPreloadPausedUntilMs > 0L &&
            SystemClock.elapsedRealtime() >= auxPreloadPausedUntilMs
        ) {
            auxPreloadPausedUntilMs = 0L
            ensureAuxAround(index)
        }
        // STATE_READY 只来一次：若那一刻时长/集号还没就绪，弹幕会整集静默。
        // 每 400ms 的刷新顺带补一次启动，失败也能自愈。
        if (danmakuEnabled && danmakuLoader == null && duration > 0L &&
            currentEpisodeId.isNotBlank() && ready
        ) {
            startDanmaku()
        }
        val now = System.currentTimeMillis()
        if (now - lastDiagnosticPositionAt >= 15_000L) {
            lastDiagnosticPositionAt = now
            PlaybackDiagnostics.event("PLAYBACK_HEARTBEAT", "periodic playback snapshot", mapOf(
                "episodeIndex" to index, "episodeId" to currentEpisodeId,
                "positionMs" to position, "durationMs" to duration,
                "playing" to exo.isPlaying, "playWhenReady" to exo.playWhenReady,
                "bufferedPositionMs" to exo.bufferedPosition,
                "bufferedPercent" to exo.bufferedPercentage,
                "networkMbps" to networkMbps, "quality" to qualityLabel,
                "video" to "${videoWidth}x${videoHeight}", "bitrate" to videoBitrate,
                "frameRate" to videoFrameRate, "queueIndex" to queuedIndex,
                "queuePreparingIndex" to queuePreparingIndex,
                "dmEnabled" to danmakuEnabled, "dmLoader" to (danmakuLoader != null),
                "dmKey" to danmakuKey, "dmReady" to ready,
                "dmView" to (danmakuView?.diagnostics() ?: "null"),
            ))
        }
        // 首页视频流「全部 / 播放满 N 秒」策略：达到阈值的那次心跳立即落盘，
        // 不等 5 秒轮询（否则「播放5秒」可能拖到 10 秒才写入）；每集每种策略只触发一次。
        val policyNow = if (startupMode && inVideoFlow) feedHistoryPolicyProvider() else null
        val policyKey = policyNow?.let { "${it.key}:${series.id}:$currentEpisodeId" }.orEmpty()
        val policyReached = policyNow != null && duration > 0 && position > 0 &&
            policyKey != feedPolicySavedKey && when (policyNow) {
            FeedHistoryPolicy.ALL -> true
            FeedHistoryPolicy.PLAY_5S -> position >= 5_000L
            FeedHistoryPolicy.PLAY_10S -> position >= 10_000L
            FeedHistoryPolicy.PLAY_20S -> position >= 20_000L
            FeedHistoryPolicy.PLAY_30S -> position >= 30_000L
            else -> false
        }
        if ((now - lastSavedAt > 5000 && position > 0 && duration > 0) || policyReached) {
            lastSavedAt = now
            if (policyReached) feedPolicySavedKey = policyKey
            save(completed = false)
        }
        // 调试模式才生成快照：正常观看不参与，避免每 400ms 无谓构建。
        if (library.videoInfoMode == 3) refreshDebugInfo()
    }

    /** 汇总播放器内部状态成一屏诊断快照；只在「调试模式」下由心跳调用。 */
    private fun refreshDebugInfo() {
        val exo = player
        fun fmt(ms: Long): String {
            if (ms <= 0) return "0:00"
            val s = ms / 1000
            return "${s / 60}:${(s % 60).toString().padStart(2, '0')}"
        }
        fun yes(value: Boolean) = if (value) "是" else "否"

        val stateName = when (exo?.playbackState) {
            Player.STATE_IDLE -> "空闲"
            Player.STATE_BUFFERING -> "缓冲中"
            Player.STATE_READY -> if (exo.isPlaying) "播放中" else "已暂停"
            Player.STATE_ENDED -> "已结束"
            else -> if (ready) "就绪" else "初始化"
        }
        // 播放器/取流细节：只在调试模式读取，正常观看不参与。
        val vf = exo?.videoFormat
        val af = exo?.audioFormat
        val videoCodec = vf?.codecs?.ifBlank { vf.sampleMimeType } ?: "—"
        val audioCodec = af?.codecs?.ifBlank { af.sampleMimeType } ?: "—"
        val dropped = if (exo != null) droppedVideoFrames else -1L
        // 解码器诊断：名字来自 Media3 初始化回调（真正在跑的那颗），不是从设置推断。
        val videoDecoder = videoDecoderName.ifBlank { "—" }
        val audioDecoder = audioDecoderName.ifBlank { "—" }
        val decoderInit = if (videoDecoderInitMs >= 0) "${videoDecoderInitMs} ms" else "—"
        val decoderSlots = DecoderCapacity.maxInstances(vf?.sampleMimeType, videoWidth, videoHeight)
        // 色彩 / 加密：对齐 Media3 公开常量，供解码兼容性排查。
        val colorInfo = vf?.colorInfo
        val colorSpace = when (colorInfo?.colorSpace) {
            C.COLOR_SPACE_BT709 -> "BT.709"
            C.COLOR_SPACE_BT601 -> "BT.601"
            C.COLOR_SPACE_BT2020 -> "BT.2020"
            else -> "—"
        }
        val hdr = when (colorInfo?.colorTransfer) {
            C.COLOR_TRANSFER_ST2084 -> "HDR10"
            C.COLOR_TRANSFER_HLG -> "HLG"
            else -> "SDR"
        }
        val crypto = if (vf?.cryptoType == C.CRYPTO_TYPE_NONE) "明文" else "加密"
        // 旋转：面板要跟的是「画面旋转」（screenRotation，点旋转图标实时变、会触发 view 重建），
        // 不是片源元数据 rotationDegrees（竖屏源常恒 0°）——否则旋转后这一行纹丝不动，容易被当成没跟上。
        // 片源元数据保留作旁证，标注「源」区分。
        val sourceRotation = vf?.let { "${it.rotationDegrees}°" } ?: "—"
        val rotation = "${screenRotation.degree}°（源 $sourceRotation）"
        val audioSpec = af?.let {
            val rate = if (it.sampleRate > 0) "${it.sampleRate / 1000}kHz" else "—"
            "$rate · ${it.channelCount}ch"
        } ?: "—"
        val rv = remote
        val stats = runCatching { rv?.stats() }.getOrNull()
        val fetchedMb = stats?.fetchedBytes?.let { "%.1f MB".format(it / 1_048_576f) } ?: "—"
        val variantCount = rv?.info?.variants?.size ?: -1
        // 可用档位：脚本透传的全部候选地址档位（去重降序），反映这一集取流实际可选清晰度。
        val availableQualities = rv?.info?.variants.orEmpty()
            .map { it.quality }
            .filter { it > 0 }
            .distinct()
            .sortedDescending()
            .let { list -> if (list.isEmpty()) "—" else list.joinToString(" · ") { "${it}P" } }
        val sampleCount = runCatching { rv?.preparedSampleCount ?: -1 }.getOrDefault(-1)
        val referer = rv?.info?.referer?.takeIf { it.isNotBlank() }?.removePrefix("https://")?.removePrefix("http://")?.take(22) ?: "内置"
        // 渲染模式：与 PlayerScreen 的 needsTexture 同构——0° 走 SurfaceView，
        // 非 0° 旋转走 TextureView。放在原「取流档位」位置，直观反映当前画面合成路径。
        val surfaceMode = if (screenRotation.degree != 0) "TextureView" else "SurfaceView"
        val renderMode = "$surfaceMode · $frameMode"

        // 进度是固定短格式，必须完整可见：抽成面板顶部独立横条，不参与多列值区挤压。
        val progressText = "${fmt(position)} / ${fmt(duration)}"
        val progressRatio = if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else -1f

        // 地址脱敏：丢掉 query，只留协议 + 主机 + 路径尾段，避免签名/令牌出现在画面上。
        fun maskUrl(url: String?): String = runCatching {
            val noQuery = url.orEmpty().substringBefore('?')
            if (noQuery.isBlank()) "—"
            else if (noQuery.length <= 46) noQuery else "…" + noQuery.takeLast(45)
        }.getOrDefault("—")
        val safeUrl = maskUrl(rv?.info?.url)

        // 分组按「两列各 25 行」均衡：右列=播放主流程，左列=画面传输与诊断。
        val playSection = DebugSection("播放", listOf(
            DebugRow("状态", stateName + if (!error.isNullOrBlank()) " · 错误" else "",
                if (!error.isNullOrBlank()) 3 else if (stateName == "缓冲中") 2 else 1),
            DebugRow("剧集", "第 ${index + 1}/${episodes.size} 集 · ${currentEpisodeId.take(14)}"),
            DebugRow("缓冲", if (exo != null) "${exo.bufferedPercentage}%" else "—",
                if (exo != null && exo.bufferedPercentage < 15) 2 else 0),
            DebugRow("错误", error?.take(24)?.replace('\n', ' ') ?: "无",
                if (error.isNullOrBlank()) 1 else 3),
            DebugRow("地址", safeUrl),
        ), column = 1)

        val videoSection = DebugSection("视频", listOf(
            DebugRow("分辨率", if (videoWidth > 0) "${videoWidth}×${videoHeight}" else "—"),
            DebugRow("旋转", rotation),
            DebugRow("画质", qualityLabel.ifBlank { "—" }),
            DebugRow("可用档位", availableQualities),
            DebugRow("渲染模式", renderMode),
            DebugRow("编码", videoCodec),
            DebugRow("加密", crypto),
            DebugRow("音频", audioCodec),
            DebugRow("音频规格", audioSpec),
            DebugRow("色彩", "$colorSpace · $hdr"),
            // 码率是视频流本身的大小，行业惯例用 bit/s（Mbps），不套 formatRate 的字节口径。
            DebugRow("码率", if (videoBitrate > 0) "%.2f Mbps".format(videoBitrate / 1_000_000f) else "—"),
            DebugRow("帧率", if (videoFrameRate > 0f) "%.0f fps".format(videoFrameRate) else "—"),
            DebugRow("帧模式", frameMode.toString()),
        ), column = 0)

        val preloadVideo = queuedStream?.video
        val preloadQualityLabel = queuedStream?.quality.orEmpty().ifBlank { "—" }
        val preloadStats = runCatching { preloadVideo?.stats() }.getOrNull()
        val preloadFetched = preloadStats?.fetchedBytes?.let { "%.1f MB".format(it / 1_048_576f) } ?: "—"
        val preloadStatus = when {
            queueJob?.isActive == true || queuePreparingIndex >= 0 -> "取流中"
            queuedIndex >= 0 && queuedAppended -> "已入队列"
            queuedIndex >= 0 -> "已缓存"
            else -> "—"
        }
        val preloadIndexLabel = if (queuedIndex >= 0) queuedIndex else queuePreparingIndex
        val preloadUrl = if (preloadVideo != null) maskUrl(preloadVideo.info.url) else "—"
        val cacheLine = buildString {
            if (stats != null) {
                val all = stats.cacheHits + stats.cacheMisses
                if (all > 0) append("${stats.cacheHits * 100 / all}% 命中")
                if (stats.aheadShare > 0) append(" · 预读${stats.aheadShare}%")
            }
            if (isEmpty()) append("—")
        }
        val networkSection = DebugSection("网络", listOf(
            DebugRow("实时网速", formatRate(networkMbps * 1_000_000f),
                if (networkMbps < 2f) 2 else 1),
            DebugRow("带宽估计", if (exo != null) formatRate(bandwidthMeter.bitrateEstimate.toFloat()) else "—"),
            DebugRow("候选地址", if (variantCount >= 0) "$variantCount 条" else "—",
                if (variantCount > 1) 1 else 0),
            DebugRow("缓存", cacheLine),
            DebugRow("已取字节", fetchedMb),
            DebugRow("Referer", referer),
        ), column = 0)

        val seamlessSection = DebugSection("连播", listOf(
            DebugRow("预载方式", "playlist 队列"),
            DebugRow("预载集", if (preloadIndexLabel >= 0) "第 ${preloadIndexLabel + 1} 集" else "—"),
            DebugRow("预载状态", preloadStatus,
                if (preloadStatus == "已入队列" || preloadStatus == "已缓存") 1
                else if (preloadStatus == "—") 0 else 2),
            DebugRow("预载画质", preloadQualityLabel),
            DebugRow("预载字节", preloadFetched),
            DebugRow("预载地址", preloadUrl),
            DebugRow("队列", if (queuedIndex >= 0) "第 ${queuedIndex + 1} 集" else "—"),
        ), column = 1)

        val decodeSection = DebugSection("解码", listOf(
            DebugRow("解码模式", if (softwareDecoderForced) "软解" else "默认",
                if (softwareDecoderForced) 2 else 1),
            DebugRow("视频解码器", videoDecoder),
            DebugRow("音频解码器", audioDecoder),
            DebugRow("解码耗时", decoderInit),
            DebugRow("解码上限", "$decoderSlots 路", if (decoderSlots >= 2) 1 else 2),
            DebugRow("丢帧", if (dropped >= 0) "$dropped" else "—",
                if (dropped > 30) 2 else if (dropped >= 0) 1 else 0),
            DebugRow("加密样本", if (sampleCount >= 0) "$sampleCount" else "—"),
            DebugRow(
                "倍速",
                player?.playbackParameters?.speed?.let { actual ->
                    if (kotlin.math.abs(actual - speed) > 0.001f) "%.2f× (实际 %.2f×)".format(speed, actual)
                    else "%.2f×".format(speed)
                } ?: "%.2f×".format(speed),
            ),
            DebugRow("兼容模式", yes(autoDowngraded || qualityOverride != null),
                if (autoDowngraded || qualityOverride != null) 2 else 1),
            // danmakuLoaded 只被清零、从没赋过实际值，恒显示 0；改用 Loader 现成的 buffered 计数。
            DebugRow("弹幕", "${danmakuLoader?.buffered ?: 0} 条 · ${yes(danmakuMergeRepeat)}"),
        ), column = 1)

        // 容灾诊断：把取流失败/重试/换线的内部状态显式化，正是排查「一直转圈」的抓手。
        val errKindLabel = when (errorKind) {
            ERROR_KIND_SOURCE -> "取流"
            ERROR_KIND_DECODE -> "解码"
            ERROR_KIND_OTHER -> "其他"
            else -> "无"
        }
        val avoidLabel = pendingAvoidUrl?.second?.let { url ->
            "待换线 · …" + url.substringBefore('?').takeLast(16)
        } ?: "无"
        val compatLabel = when {
            failedQualityLabel.isNotBlank() -> failedQualityLabel
            autoDowngraded -> "自动降档"
            else -> "无"
        }
        val resilienceSection = DebugSection("容灾", listOf(
            DebugRow("错误类型", errKindLabel, if (errorKind.isBlank()) 1 else 3),
            DebugRow("源重试", "$sourceRetries/$MAX_SOURCE_RETRIES",
                if (sourceRetries >= MAX_SOURCE_RETRIES) 3 else if (sourceRetries > 0) 2 else 1),
            DebugRow("解码重试", "$decodeRetries", if (decodeRetries > 0) 2 else 1),
            DebugRow("绿屏降档", yes(nonAlignedDowngraded), if (nonAlignedDowngraded) 2 else 1),
            DebugRow("软解强制", yes(softwareDecoderForced), if (softwareDecoderForced) 2 else 1),
            DebugRow("待换线", avoidLabel, if (pendingAvoidUrl != null) 4 else 1),
            DebugRow("兼容降档", compatLabel, if (compatLabel == "无") 1 else 2),
        ), column = 0)

        debugInfo = PlaybackDebugInfo(
            sections = listOf(
                playSection, videoSection, networkSection,
                seamlessSection, decodeSection, resilienceSection,
            ),
            updatedAt = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date()),
            progressText = progressText,
            progressRatio = progressRatio,
        )
    }

    fun togglePlay() {
        if (released) return
        val exo = player ?: return
        // 用户主动切换播放态：取消「焦点回来自动续播」的挂起意图。
        resumeOnAudioFocusGain = false
        if (error != null) {
            pauseAfterAsyncReady = false
            prepare(index, position)
            return
        }
        if (exo.isPlaying) {
            exo.pause()
            // 暂停就落一次盘：用户停在这里切走/息屏，记录也不会丢；同时上报云端进度。
            save(completed = false, report = true)
            // 与 pauseAndSave 一致挂起压制：主动暂停后不该被在途异步 attach 顶起来。
            pauseAfterAsyncReady = true
        } else {
            pauseAfterAsyncReady = false
            exo.play()
        }
    }

    fun play() {
        // 已释放会话绝不能再抢占协调器：claim 会暂停其它仍存活的会话。
        if (released) return
        // 用户主动恢复播放：取消「焦点回来自动续播」与「离页压制异步起播」的挂起意图。
        resumeOnAudioFocusGain = false
        pauseAfterAsyncReady = false
        // 先抢占再起播：若另有会话仍在响（如首屏旧剧/未释放的全屏会话），此刻立即停掉。
        PlaybackCoordinator.claim(this)
        player?.play()
    }

    fun pause() {
        if (released) return
        // 用户主动暂停：焦点回来就不该再自动续播。
        resumeOnAudioFocusGain = false
        player?.pause()
    }

    /**
     * 暂停并立即落盘：用户点暂停、离开视频流切 tab、切频道时调用。
     * 之前这些位置只调 pause() 不保存，导致「播放满 N 秒 / 全部」等策略在切走前从未写入历史。
     */
    fun pauseAndSave() {
        if (released) return
        pause()
        // 挂起「异步起播压制」：离页暂停后，在途的 switchSeries→prepare→attach 完成时
        // 不得再自动起播（缓冲阶段切 tab 后台偷偷播放的根因）。用户主动 play() 会清掉。
        pauseAfterAsyncReady = true
        save(completed = false, report = true)
    }

    /**
     * 第二层全屏交接落盘：进入全屏、退出全屏各调用一次。
     * 全屏属于点播语义（调用时 inVideoFlow=false，save 会跳过首页视频流策略直接记录），
     * 即使 position 还是 0（刚点全屏马上退出）也写一条记录；
     * 但已有历史进度时不拿 0 去覆盖旧记录。
     */
    fun saveFullscreenView(report: Boolean = true) {
        if (released) return
        refreshPosition()
        if (position <= 0L && library.progress(series.id) != null) return
        allowZeroPositionWrite = true
        try {
            // 位置还是 0 的补记只写本机，不上报云端（避免把云端已有进度写成 0）。
            save(completed = false, report = report && position > 0L)
        } finally {
            allowZeroPositionWrite = false
        }
    }

    /** 切到后台前是否在播：仅当切后台时正在播，回到前台才自动恢复，避免覆盖用户的手动暂停。 */
    private var resumeOnForeground = false

    /**
     * 后台播放（息屏听剧）：开启后切后台/锁屏不暂停，并给播放器挂上网络唤醒锁，
     * 避免息屏后 CPU 休眠导致解码/下一集衔接停住。
     */
    var keepAliveInBackground: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            applyWakeMode()
        }

    private fun applyWakeMode() {
        val mode = if (keepAliveInBackground) C.WAKE_MODE_NETWORK else C.WAKE_MODE_NONE
        runCatching { player?.setWakeMode(mode) }
    }

    /**
     * Activity 进入后台（ON_STOP）：暂停播放并落盘进度。
     * 之前没有生命周期监听，切后台时页面未 dispose、播放器继续解码播放（声音/流量都在跑）。
     * 开启「后台播放（息屏听剧）」时保持播放，由通知栏/锁屏播控接管暂停与切集。
     */
    fun onAppBackground() {
        if (released) return
        if (keepAliveInBackground) {
            // 保持出声：不暂停、不改用户播放意图；顺手落一次本地进度避免意外被杀丢进度。
            resumeOnForeground = false
            runCatching { save(completed = false, report = false) }
            return
        }
        resumeOnForeground = playing
        if (resumeOnForeground) {
            runCatching { player?.pause() }
            // 暂停即落盘：切后台/息屏时进度不丢；同时上报云端进度。
            save(completed = false, report = true)
        }
    }

    /** Activity 回到前台（ON_START）：只在切后台前正在播时恢复，尊重用户此前的暂停。 */
    fun onAppForeground() {
        if (released) return
        val shouldResume = resumeOnForeground
        resumeOnForeground = false
        if (shouldResume && player?.isPlaying != true) {
            runCatching { player?.play() }
        }
    }

    fun seekTo(ms: Long) {
        if (released) return
        val exo = player ?: return
        val target = ms.coerceIn(0L, if (duration > 0) duration else Long.MAX_VALUE)
        // 拉进度是用户主动 seek，不是切集：清掉可能残留的切集文案，缓冲时显示通用提示。
        clearSwitchLoadingLabel()
        exo.seekTo(target)
        position = target
        // 同步弹幕层：把焦点水位线移到落点、清掉在途槽位，避免跳转后连播一串历史焦点。
        runCatching { danmakuView?.seekTo(target) }
    }

    fun seekBy(deltaMs: Long) {
        if (released) return
        seekTo(position + deltaMs)
    }


    /**
     * 跨季连播：本季最后一集播完后，异步取下一季分集并在同一会话内接着播。
     * 全程不重建播放器（切季和切集走同一条 prepare 通道），避免闪屏/黑帧。
     * 任何一次用户主动切集/改画质/退出都会让 crossSeasonToken 变化，作废这里迟到的结果。
     */
    private fun switchToNextSeason(expectedSeriesId: String, expectedIndex: Int) {
        if (released || crossSeasonJob?.isActive == true) return
        val token = ++crossSeasonToken
        crossSeasonJob = scope.launch {
            // playable=可播的下一季；reservable=下一季还没上线但可预约。
            data class Lookup(
                val playable: com.hongguotv.core.Detail? = null,
                val reservable: SeasonReserveHint? = null,
            )
            val lookup = withContext(Dispatchers.IO) {
                runCatching {
                    val seasons = repository.seasons(expectedSeriesId)
                    if (seasons.isEmpty()) return@runCatching Lookup()
                    // 先用官方 ID 精确定位当前季；投播/合成 ID 匹配不到时用标题季号兜底。
                    var pos = seasons.indexOfFirst { it.series.id == expectedSeriesId }
                    if (pos < 0) {
                        val currentNumber = com.hongguotv.core.seasonNumber(series.title)
                        if (currentNumber != Int.MAX_VALUE) {
                            pos = seasons.indexOfFirst { it.number == currentNumber }
                        }
                    }
                    if (pos < 0 || pos + 1 >= seasons.size) return@runCatching Lookup()
                    val nextSeason = seasons[pos + 1]
                    // 下一季待上线（含无官方凭证的本季）：不给播放器，改为发预约提示（前提是确实没有可播下一季）。
                    if (nextSeason.reservable) {
                        return@runCatching Lookup(
                            reservable = SeasonReserveHint(
                                series = nextSeason.series,
                                seasonLabel = nextSeason.label,
                                reservationId = nextSeason.reservationId,
                            ),
                        )
                    }
                    val detail = repository.detail(nextSeason.series.id)
                    if (detail.episodes.isEmpty()) Lookup() else Lookup(playable = detail)
                }.getOrNull()
            }
            // 取季期间用户可能已切集/退出，令牌或剧集变了就放弃，绝不覆盖当前播放。
            if (released || crossSeasonToken != token || series.id != expectedSeriesId || index != expectedIndex) {
                crossSeasonJob = null
                return@launch
            }
            // 无可播下一季，但下一季可预约：弹预约提示卡，不换季。
            if (lookup?.reservable != null) {
                seasonReservePrompt = lookup.reservable
                crossSeasonJob = null
                return@launch
            }
            val next = lookup?.playable
            if (next == null) {
                crossSeasonJob = null
                return@launch
            }
            // 换季前先清掉本季的队列：discardQueue 依赖旧 episodes 找 mediaId，
            // 换数据后它就找不到目标了。completedIndex 复位避免 saveLeavingEpisode 误判。
            discardQueue()
            completedIndex = -1
            position = 0L
            duration = 0L
            // 换季即换集：清掉上一季的临时降档与重试状态，不碰用户设定与弱网档位。
            resetEpisodeQualityState()
            settleWatchTime() // 旧季的观看时长先结算，新季起播后由 onIsPlaying 重新计时
            series = next.series
            episodes = next.episodes
            resetWeakNetworkForEpisodeSwitch(0)
            // 换季后选集抽屉要显示新一季看过的集：清掉旧季进度并从本地读回。
            reloadEpisodeProgress()
            seasonNotice = "《${next.series.title}》已上线，继续播放"
            prepare(0, 0L)
            crossSeasonJob = null
        }
    }

    /** 清除跨季提示（UI 提示展示完后调用）。 */
    fun clearSeasonNotice() { seasonNotice = null }

    // ── 选集抽屉·选季 ─────────────────────────────────────────────────────────
    // 同系列的全部季，供选集抽屉顶部的季签展示；进入抽屉时按需加载一次。
    // 只列可播季与可预约季（upcoming），与详情页季签口径一致。
    var seasons by mutableStateOf<List<com.hongguotv.core.SeasonEntry>>(emptyList())
        private set

    /**
     * 按需加载当前剧所属系列的全部季。换剧/换季后 series.id 变化，重复调用会用最新 id 重新取。
     * 异步 IO，不阻塞首帧；失败时保留空表，抽屉退化成「只有当前季」。
     */
    fun loadSeasons() {
        if (released) return
        val seriesId = series.id
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching { repository.seasons(seriesId) }.getOrDefault(emptyList())
            }
            // 取季期间用户可能已切剧，id 变了就丢弃迟到结果。
            if (!released && series.id == seriesId) seasons = loaded
        }
    }

    /**
     * 真正切到目标季并起播（面板里点某一集时走这里）。复用跨季连播的 prepare 通道，不闪屏。
     * [targetIndex] 让切季直接落在用户点的那一集，而不是永远从第 1 集开始。
     * 待上线季（upcoming）不可播，直接忽略（预约由详情页/季末弹窗负责）。
     */
    fun selectSeason(entry: com.hongguotv.core.SeasonEntry, targetIndex: Int = 0) {
        if (released || entry.upcoming || entry.series.id == series.id) return
        if (crossSeasonJob?.isActive == true) return
        val token = ++crossSeasonToken
        val expectedId = series.id
        crossSeasonJob = scope.launch {
            val detail = withContext(Dispatchers.IO) {
                runCatching { repository.detail(entry.series.id) }.getOrNull()
            }
            // 取季期间用户可能已切剧/切集，令牌或剧集变了就放弃，绝不覆盖当前播放。
            if (released || crossSeasonToken != token || series.id != expectedId) {
                crossSeasonJob = null
                return@launch
            }
            if (detail == null || detail.episodes.isEmpty()) {
                crossSeasonJob = null
                return@launch
            }
            discardQueue()
            completedIndex = -1
            position = 0L
            duration = 0L
            resetEpisodeQualityState()
            error = null
            settleWatchTime() // 旧季账本结算，新季起播后重新计时
            series = detail.series
            episodes = detail.episodes
            val target = targetIndex.coerceIn(0, detail.episodes.lastIndex)
            resetWeakNetworkForEpisodeSwitch(target)
            reloadEpisodeProgress()
            seasonNotice = "已切换到《${detail.series.title}》"
            // 真正切季播放后清掉面板预览态：面板跟随新的播放季。
            clearPanelPreview()
            noticeManualSwitch()
            prepare(target, 0L)
            crossSeasonJob = null
        }
    }

    // ── 选集抽屉·季预览（只切面板界面，不切播放）───────────────────────────
    // 点季签只把面板剧集列表换成目标季的内容，播放中的剧/集/进度一概不动；
    // 只有用户在预览季里点了具体某一集，才走 selectSeason(entry, index) 真正跳播。
    /** 面板当前预览的季；null 表示跟随正在播放的季（未预览其它季）。 */
    var panelEntry by mutableStateOf<com.hongguotv.core.SeasonEntry?>(null)
        private set
    /** 面板预览季的剧集列表；仅 [panelEntry] != null 时有效。 */
    var panelEpisodes by mutableStateOf<List<String>>(emptyList())
        private set
    /** 预览季详情加载中：面板据此显示占位，避免旧列表闪一下。 */
    var panelLoading by mutableStateOf(false)
        private set
    private var panelPreviewToken = 0

    /**
     * 点季签：只切面板剧集列表，不动播放。
     * 点回当前正在播放的季、或待上线季，直接清空预览态回到「跟随播放」。
     */
    fun previewSeason(entry: com.hongguotv.core.SeasonEntry) {
        if (released || entry.upcoming) return
        if (entry.series.id == series.id) {
            clearPanelPreview()
            return
        }
        val token = ++panelPreviewToken
        val sid = entry.series.id
        panelLoading = true
        scope.launch {
            val detail = withContext(Dispatchers.IO) {
                runCatching { repository.detail(sid) }.getOrNull()
            }
            // 预览期间用户可能又点了别的季/关了面板，令牌作废就丢弃迟到结果。
            if (released || panelPreviewToken != token) return@launch
            panelLoading = false
            if (detail != null && detail.episodes.isNotEmpty()) {
                panelEntry = entry
                panelEpisodes = detail.episodes
            }
        }
    }

    /** 关面板 / 换剧时清掉预览态，面板回到跟随当前播放季。 */
    fun clearPanelPreview() {
        panelPreviewToken++
        panelEntry = null
        panelEpisodes = emptyList()
        panelLoading = false
    }

    /** 面板剧集列表使用的季 id（预览中=预览季，否则=播放季），供 UI 判断高亮/切集。 */
    val displaySeriesId: String get() = panelEntry?.series?.id ?: series.id

    /**
     * 启动选剧第一层的上下切剧：在同一会话内把整部剧换成候选剧，复用当前播放器与画面层，
     * 全程不重建 PlayerSession、不重建 SurfaceView、不经过整页转场——这是与「重建 route」
     * 方案的本质区别，后者会经历 fade/slide + 全新播放器从零取流，正是「切换画面那一闪」。
     *
     * 与 [switchToNextSeason] 走同一条 prepare 通道（跨季换季已验证不闪屏）。
     * 换剧数据由 feed 直出、零 detail 网络，因此同步切换，无需异步取季。
     */
    fun switchSeries(next: com.hongguotv.core.Series, nextEpisodes: List<String>) {
        if (released || nextEpisodes.isEmpty()) return
        if (next.id == series.id) return
        // 切剧前先让旧页画面层脱离播放器：新页视图只在会话切到新剧后才创建，
        // 先断开可保证旧剧最后一帧不会经共享 exo 再输出到任何 TextureView 上。
        feedSurfaceView?.let { view -> if (view.player === player) view.player = null }
        if (auxPreloadEnabled) resetAuxForNavigate()
        // 先用「旧剧」身份落盘当前进度：save() 读 series/episodes/index/position，
        // 若换成新剧数据后再 prepare（内部会 saveLeavingEpisode），旧进度会被记到新剧名下。
        saveLeavingEpisode()
        // 换剧前清掉本季队列：discardQueue 依赖旧 episodes 找 mediaId，换数据后就找不到了。
        discardQueue()
        completedIndex = -1
        position = 0L
        duration = 0L
        resetEpisodeQualityState()
        // 主动切到新剧就是要起播：清掉切频道/离页时 pauseAndSave 挂起的异步压制标志，
        // 否则新剧异步起播完成后会被 onIsPlaying 的兜底（isPlaying && pauseAfterAsyncReady）
        // 又按回暂停态，表现为「切剧类标签后新剧停住、必须手动点一下继续」。
        // 与 next()/previous()/selectEpisode() 的切集语义一致；同剧守卫在上方已 return，
        // 不影响「切回同一部剧保持暂停」的补丁（在首页切剧 effect 里处理）。
        pauseAfterAsyncReady = false
        error = null
        settleWatchTime() // 旧剧账本结算，新剧起播后由 onIsPlaying 重新计时（归到新剧名下）
        series = next
        episodes = nextEpisodes
        // 换剧后选集抽屉显示新剧看过的集：清掉旧剧进度并从本地读回。
        reloadEpisodeProgress()
        // 放映刷剧遇到「已看过/已看完」的剧：按本地历史进度续播，而不是从第 1 集重头播。
        // 口径和首页「接着看」一致：该集已看完就进下一集开头，否则停在原集原位置。
        // 没有进度（没看过）就照旧从第 1 集 0 秒起播。
        var startIndex = 0
        var startMs = 0L
        if (startupMode) {
            val progress = runCatching { library.progress(next.id) }.getOrNull()
            if (progress != null) {
                val point = com.hongguotv.core.ResumePolicy.pointOf(
                    completed = progress.completed,
                    episodeIndex = progress.episodeIndex,
                    position = progress.position,
                    episodeCount = nextEpisodes.size,
                )
                startIndex = point.first
                startMs = point.second
            }
        }
        // 先把 index 归到起播集：这样 prepare 内 saveLeavingEpisode 的守卫
        // (index != targetIndex) 为 false，不会用新剧身份重复保存旧进度。
        index = startIndex
        resetWeakNetworkForEpisodeSwitch(startIndex)
        // 续播起点用 startMs。
        prepare(startIndex, startMs)
    }

    fun next() {
        if (released) return
        if (index < episodes.lastIndex) {
            noticeManualSwitch()
            nonAlignedDowngraded = false; pauseAfterAsyncReady = false; prepare(index + 1, 0L)
        }
    }

    fun previous() {
        if (released) return
        if (index > 0) {
            noticeManualSwitch()
            nonAlignedDowngraded = false; pauseAfterAsyncReady = false; prepare(index - 1, 0L)
        }
    }

    fun selectEpisode(target: Int) {
        if (released) return
        if (target != index) {
            noticeManualSwitch()
            // 切走前先把当前集进度记入会话表并落盘，避免心跳还没到就切集导致进度环缺一格。
            if (duration > 0L && position > 0L) {
                val ratio = (position.toFloat() / duration).coerceIn(0f, 1f)
                episodeProgress[index] = ratio
                runCatching { library.saveEpisodeProgress(series.id, index, ratio) }
            }
            nonAlignedDowngraded = false
            pauseAfterAsyncReady = false
            prepare(target, 0L)
        }
    }

    fun changeSpeed(value: Float) {
        if (released) return
        speed = value
        // 显式构造 PlaybackParameters 下发：即使显示值没变也强制重发一次，
        // 避免「会话已是 0.75、播放器却停在 1×」时再次点 0.75 被去重吃掉。
        val exo = player
        if (exo != null) {
            runCatching { exo.setPlaybackParameters(androidx.media3.common.PlaybackParameters(value, 1f)) }
            PlaybackDiagnostics.event("SPEED_CHANGE", "change playback speed", mapOf(
                "speed" to value, "applied" to exo.playbackParameters.speed,
            ))
        }
    }

    /** 打开倍速面板时强制再下发一次当前倍速，自愈「界面显示 0.75 但实际还是 1×」的残留状态。 */
    fun reapplySpeed() {
        if (released) return
        val exo = player ?: return
        runCatching { exo.setPlaybackParameters(androidx.media3.common.PlaybackParameters(speed, 1f)) }
        PlaybackDiagnostics.event("SPEED_REAPPLY", "reapply playback speed", mapOf(
            "speed" to speed, "applied" to exo.playbackParameters.speed,
        ))
    }

    /** 用户点「兼容模式重试」：清空队列并按当前进度原地重开同一条流。 */
    fun retryWithCompatibleDecoder() {
        if (released) return
        recoveryToken += 1
        errorKind = ""
        discardQueue()
        retrySameStream(position)
    }

    /**
     * 错误卡上的「重新获取地址」：清掉这一集的地址缓存，按当前进度重新取流。
     *
     * 和「兼容模式重试」的区别很关键：那个复用同一个 RemoteVideo（同一条 URL、同一份分段缓存），
     * 只换解码器。地址失效时报的是 IO 错误，换解码器毫无作用，点了还是同一个错——
     * 这正是「播到一半片段不可用，点兼容模式重试也没用」的原因。
     */
    fun retryWithFreshUrl() {
        if (released) return
        recoveryToken += 1
        sourceRetries = 0
        error = null
        errorKind = ""
        buffering = true
        loadingLabel = "正在重新获取播放地址"
        invalidateStreamAddress()
        prepare(index, position)
    }

    /** 让当前这一集的取流地址缓存立即失效，下一次 stream() 会重新签名并避开这条死地址。 */
    private fun invalidateStreamAddress() {
        // 换线路/重新签名后旧线路的测速证据作废，避免拿旧 CDN 吞吐立刻升档。
        resetWeakNetworkSample()
        // 旧签名地址可能被邻集预解析缓存复用，一并不会再命中死地址。
        clearAuxPreparedCache()
        runCatching {
            val videoId = episodes.getOrNull(index) ?: return@runCatching
            val key = episodeKey(videoId)
            // 记住当前正在用的地址，供下一次 prepare 传给脚本触发 refreshModel + 换线。
            remote?.info?.url?.takeIf { it.isNotBlank() }?.let { pendingAvoidUrl = key to it }
            HongguoJsStreamSource.invalidate(key, effectiveQuality)
        }
    }

    fun changeQuality(value: Int) {
        if (released) return
        quality = value
        library.maxQuality = value
        // 用户手动选清晰度后，之前那次自动降档就该失效。
        // 选「自动」则弱网自动降档继续生效；选固定档位则由用户决定，不再自动降。
        resetEpisodeQualityState()
        weakNetQualityCap = WeakNetworkPolicy.CAP_NONE
        weakNetDetector.reset()
        resetWeakNetworkRuntime()
        resetWeakNetworkSample()
        pendingPrepareLabel = "正在切换到 ${PlaybackQuality.label(value)}"
        // 旧档位的邻集预载/队列/已播池全部作废，否则下一集会直接晋升旧档位流，把用户选择顶掉。
        clearPreparedStreamsForQualityChange()
        prepare(index, position)
    }

    /** 清晰度变化后丢弃所有按旧档位准备的流，并解除所有页面与旧槽位的绑定。 */
    private fun clearPreparedStreamsForQualityChange() {
        // discardQueue 内已包含 discardPrevious()，无需重复调用。
        discardQueue()
        clearAllAuxSlots()
        clearAuxPreparedCache()
        clearSharePool()
        refreshPagePlayers()
    }

    fun changeFrameMode(mode: VideoFrameMode) {
        if (released) return
        frameMode = mode
        library.frameMode = mode
    }

    /**
     * 旋转图标单击：按旋转范围跳档（横竖 0⇄270，360 为 0→90→180→270→0），会话内不写全局设置。
     *
     * 只有跨 0° 边界（0°↔非0°，usesTexture 变化）才需要重建 surface——
     * 0° 用 SurfaceView、非 0° 用 TextureView，ExoPlayer 不能在这两种 surface 间热切，
     * 否则 TV 上解码器/surface 回调竞态会卡死。跨边界时先保存进度、干净释放旧 player，
     * 再让 Compose 重建 view（key 随 needsTexture 变化），新 view 挂载后由
     * [attachPlayerView] 重建 player 并 seek 回原进度、恢复播放。
     * 90↔180↔270 之间都用 TextureView，只改角度，不重建。
     */
    fun rotateScreen() {
        if (released) return
        val previous = screenRotation
        // 按用户设置的旋转范围取下一档：横竖 0⇄270，360 四档循环。
        val next = previous.next(library.rotationScope)
        val rebuild = VideoRotation.requiresSurfaceRebuild(previous, next)
        if (rebuild) {
            if (auxPreloadEnabled) resetAuxForNavigate()
            val resumeAt = runCatching { player?.currentPosition ?: position }.getOrDefault(position)
            val wasPlaying = playing
            pendingRotationRebuild = Triple(index, resumeAt.coerceAtLeast(0L), wasPlaying)
            // 旋转重建播放器时不停弹幕：时钟闭包读 player?.currentPosition ?: position，
            // 重建期间 player=null 回退到 position（已设为 resumeAt），新 player READY 后
            // 自动读实时值；startDanmaku 因 loader/key 未变会去重 return，保持原绑定。
            // 先让 view 脱离旧 player，再停/清/释放，避免 release 后 surface 回调打到已废弃实例。
            // 旧实例由 owner 身份守卫（各回调都检查 owner === player），不会串到新实例。
            runCatching { playerView?.player = null }
            activeMainListener?.let { listener -> runCatching { player?.removeListener(listener) } }
            activeMainListener = null
            detachDecoderWatch()
            runCatching { player?.stop() }
            releasePlayerResource(player)
            player = null
            error = null
            buffering = true
            ready = false
            playing = false
            position = resumeAt.coerceAtLeast(0L)
            loadingLabel = "正在旋转画面…"
        }
        screenRotation = next
    }

    /** 旋转变化后由视图层回调；单画面模式下无需重算双层位置。 */
    fun reapplyVideoLayerOrder() = Unit

    fun remoteAction(key: com.hongguotv.nativeapp.ui.data.RemoteKey): String = when (key) {
        com.hongguotv.nativeapp.ui.data.RemoteKey.UP -> extras.remoteUpAction
        com.hongguotv.nativeapp.ui.data.RemoteKey.DOWN -> extras.remoteDownAction
        com.hongguotv.nativeapp.ui.data.RemoteKey.CONFIRM -> extras.remoteConfirmAction
        com.hongguotv.nativeapp.ui.data.RemoteKey.MENU -> extras.remoteMenuAction
    }

    fun toggleDanmaku() {
        if (released) return
        danmakuEnabled = !danmakuEnabled
        library.danmaku = danmakuEnabled
        if (danmakuEnabled) startDanmaku() else stopDanmaku()
    }

    val frameResizeMode: Int
        get() = when (frameMode) {
            VideoFrameMode.FIT -> AspectRatioFrameLayout.RESIZE_MODE_FIT
            VideoFrameMode.ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            VideoFrameMode.FILL -> AspectRatioFrameLayout.RESIZE_MODE_FILL
        }

    /**
     * 离开当前集之前的进度落盘。
     * 刚播完的那一集（completedIndex）已经写成「已看完」，这里不能再写 completed=false，
     * 否则自动连播一切集，「已看完」立刻被抹掉、详情页又显示「继续观看」。
     *
     * @param nextIndex 紧接着要进入的集号；只是退出/离开时传 -1。
     */
    private fun saveLeavingEpisode(nextIndex: Int = -1) {
        if (nextIndex != index && index == completedIndex) return
        // 离开当前集/退出播放：落盘并把这份进度上报云端。
        save(completed = false, report = true)
    }

    /**
     * 落盘当前进度。[report] 为 true 时额外把这份进度上报云端。
     * 心跳（每 5 秒）走默认 false，只落本地；暂停/切后台/播完/切集/离开这些退出节点传 true，
     * 让云端进度在用户停止观看时即时更新，又不必每 5 秒起一个 JS Runtime。
     */
    fun save(completed: Boolean, report: Boolean = false) {
        if (episodes.isEmpty()) return
        // 用播放器的实时位置，而不是 400ms 心跳缓存的 position：片尾最后一两秒的误差
        // 正好压在「算不算看完」的边界上。只在播放器确实停在当前集时取值，
        // 避免播放列表已自动过渡到下一集时，把下一集的几秒钟记到上一集头上。
        // 整个访问包在 runCatching 里：save() 会在 onCleared/退出播放时调用，
        // 那时 ExoPlayer 可能已经 release，读任何成员都会抛 IllegalStateException。
        val live = player
        if (live != null) {
            runCatching {
                if (live.currentMediaItem?.mediaId != currentEpisodeId) return@runCatching
                val at = live.currentPosition
                if (at > 0L) position = at
                val total = live.duration
                if (total > 0L) duration = total
            }
        }
        if (position <= 0 && !completed && !allowZeroPositionWrite) return
        // STATE_ENDED 不是唯一信号：用户在片尾最后几秒按返回、或片源时长比实际画面长，
        // 都收不到 ENDED，只靠事件标记会留下「99% 未看完」的记录（历史页挂着进度条、
        // 详情页写着「继续第 N 集」）。这里统一按「片尾余量」补判，口径见 WatchState。
        val finished = completed || com.hongguotv.core.WatchState.isFinished(position, duration)
        // 每集进度环：会话内 Map 供本次选集抽屉即时显示；同时落盘到本地，退出再进、详情页选集
        // 也能看到。completed 记满。这是「按集」的观看痕迹，不进接着看/历史列表，放映模式照写。
        if (duration > 0L && (position > 0L || finished)) {
            val ratio = if (finished) 1f else (position.toFloat() / duration).coerceIn(0f, 1f)
            episodeProgress[index] = ratio
            runCatching { library.saveEpisodeProgress(series.id, index, ratio) }
        }
        // 放映刷剧模式的历史写入策略：
        //  - 未注入策略（第二层自建 session / 用户未设置）：LEGACY，保持原行为——
        //    只记播完的集，划走的半集跳过，避免刷一屏就在「接着看」堆一堆只看开头的新剧。
        //  - 手机与电视端第一层视频流注入策略后按策略判定（全部 / 播完第一集 / 进全屏 / 满 N 秒）。
        //  - 进入第二层全屏后 inVideoFlow=false，跳过策略、按点播行为写（看一半退出也记），
        //    这正是「进入全屏观看」策略想要的效果。
        if (startupMode && inVideoFlow) {
            val policy = feedHistoryPolicyProvider()
            if (policy == FeedHistoryPolicy.LEGACY) {
                if (!finished) return
            } else {
                val allowed = when (policy) {
                    FeedHistoryPolicy.ALL -> true
                    FeedHistoryPolicy.FIRST_EPISODE -> finished && index == 0
                    FeedHistoryPolicy.FULLSCREEN -> false // 视频流里不记，只在第二层全屏记
                    FeedHistoryPolicy.PLAY_5S -> position >= 5_000L || finished
                    FeedHistoryPolicy.PLAY_10S -> position >= 10_000L || finished
                    FeedHistoryPolicy.PLAY_20S -> position >= 20_000L || finished
                    FeedHistoryPolicy.PLAY_30S -> position >= 30_000L || finished
                    FeedHistoryPolicy.LEGACY -> finished
                }
                if (!allowed) return
            }
        }
        val progress = com.hongguotv.core.BackupProgress(
            series = series,
            episodeId = currentEpisodeId,
            episodeIndex = index,
            position = if (finished) 0L else position,
            duration = duration,
            completed = finished,
            updatedAt = System.currentTimeMillis(),
            // 播放会话里 episodes 一定非空（上面已判空），这是全站唯一能稳定拿到总集数的地方。
            // 落盘后海报卡才能显示「共 N 集」，云端上报也不必再用「当前集 + 1」凑数。
            episodeCount = episodes.size,
        )
        runCatching { library.save(progress) }
        // 云端/跨端上报不可打断播放心跳或用户按暂停（togglePlay → save）这条关键路径。
        if (report) runCatching { onProgressReport?.invoke(progress) }
    }

    /** 被其它播放源抢占（新全屏会话/新共享会话起播）：立即静音暂停，不落盘不覆盖设置。 */
    override fun pauseBecauseOtherStarted() {
        if (released) return
        // 压制在途异步起播：切剧/取流完成后也不得再自动出声。
        pauseAfterAsyncReady = true
        runCatching { player?.pause() }
    }

    /** 局域网「数据同步」合并了每集进度：从本地库重读，立即刷新当前剧选集面板的进度环。 */
    override fun onEpisodeProgressMerged() {
        if (released || series.id.isBlank()) return
        runCatching { reloadEpisodeProgress() }
    }

    fun release() {
        // 严格幂等：并发/重复调用只有第一次能进入清理流程，其余直接返回，绝不重复触碰任何状态。
        if (!releaseGuard.compareAndSet(false, true)) return
        val releaseStartedAt = android.os.SystemClock.elapsedRealtime()
        val caller = Throwable().stackTrace
            .drop(1).take(8)
            .joinToString(" <- ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
        PlaybackDiagnostics.event("PLAYER_RELEASE_BEGIN", "PlayerSession release", mapOf(
            "episodeIndex" to index, "positionMs" to position, "mediaItemCount" to (player?.mediaItemCount ?: -1),
            "caller" to caller,
        ))
        // 1) 结算类工作必须在播放器/数据源仍可读时完成：落盘进度、结算观看时长、解除暖槽输出。
        saveLeavingEpisode()
        settleWatchTime() // 结算最后一段真实观看秒数，退出不丢账
        clearFeedPromotedOutput()
        // 2) 只解除本会话令牌对应的首帧挂起，避免首帧失败的会话把后台 JS 永久挂起，
        //    同时绝不提前放行其它仍在等首帧的会话。
        openFirstFrameGate()
        // 尽早取消本会话触发的剧内批预热，避免退出后继续占着 JS 闸门。
        onRelease?.invoke()
        // 3) 停止所有异步来源与主线程回调：置位 released 后，迟到的协程/回调既不能改状态，
        //    也不能重新创建或启动播放器（buildPlayer / loadJob 等入口均有 released 守卫）。
        mainHandler.removeCallbacksAndMessages(null)
        loadGeneration += 1
        queueGeneration += 1
        crossSeasonToken += 1
        crossSeasonJob?.cancel()
        crossSeasonJob = null
        loadJob?.cancel()
        loadJob = null
        queueJob?.cancel()
        queueJob = null
        previousJob?.cancel()
        previousJob = null
        auxLookaheadJob?.cancel()
        auxLookaheadJob = null
        watchJob?.cancel()
        watchJob = null
        // 取消会话协程：挂起中的解析/预取立即中断，abortRemoteOnCancel 会走账本关闭在途数据源。
        scope.cancel()
        // 清理队列与上一集缓存（已 released，releaseSoon 直接关闭，不再排延迟任务）。
        discardQueue()
        stopDanmaku()
        danmakuView = null
        runCatching { context.unregisterComponentCallbacks(memoryCallback) }
        // 4) 解除画面绑定与主播放器监听（只摘一次）、停解码看门狗。
        activeMainListener?.let { listener -> runCatching { player?.removeListener(listener) } }
        activeMainListener = null
        detachDecoderWatch()
        runCatching { playerView?.player = null }
        runCatching { feedSurfaceView?.player = null }
        // 5) 先释放辅助播放器与预渲染槽：它们只服务于本会话的预取/邻集缓存，先摘画面再释放，
        //    释放顺序为「辅助池 → 主播放器」，避免主播放器仍持解码器时再叠加一批辅助 codec。
        releaseAuxPlayers()
        PlaybackCoordinator.unregister(this)
        // 会话结束放弃音频焦点，避免退出后仍占用焦点影响其它 app。
        abandonAudioFocus()
        // 6) 主播放器：先静音、关闭当前数据源让阻塞中的网络读取立即抛错返回（ExoPlayer 加载线程
        //    可能正阻塞在网络 read 上，先关流可避免 release() 卡到 socket 超时），再停播并释放。
        //    此时已 released，不会再回调上层；所有数据源统一走账本，多路径不会重复关闭。
        val mainPlayer = player
        val mainRemote = remote
        runCatching { mainPlayer?.volume = 0f }
        mainRemote?.let(::closeRemote)
        runCatching { mainPlayer?.stop() }
        remote = null
        releasePlayerResource(mainPlayer)
        player = null
        playerView = null
        feedSurfaceView = null
        retiredRemotes.toList().forEach(::closeRemote)
        retiredRemotes.clear()
        // 7) 账本兜底：任何遗漏登记的资源在此回收并记录泄漏诊断（正常路径应为 0）。
        val leaks = resources.forceReleaseOpen()
        if (!leaks.isEmpty) {
            PlaybackDiagnostics.event("PLAYER_RESOURCE_LEAK", "PlayerSession left resources open", mapOf(
                "players" to leaks.players.size, "remotes" to leaks.remotes.size,
            ))
            leaks.players.forEach { (it as? ExoPlayer)?.let { exo -> runCatching { exo.release() } } }
            leaks.remotes.forEach { (it as? RemoteVideo)?.let { video -> runCatching { video.close() } } }
        }
        val ledger = resources.snapshot()
        PlaybackDiagnostics.event("PLAYER_RESOURCE_LEDGER", "PlayerSession resource ledger", mapOf(
            "createdPlayers" to ledger.createdPlayers,
            "releasedPlayers" to ledger.releasedPlayers,
            "createdRemotes" to ledger.createdRemotes,
            "releasedRemotes" to ledger.releasedRemotes,
            "duplicateReleases" to ledger.duplicateReleases,
            "unknownReleases" to ledger.unknownReleases,
            "peakLivePlayers" to ledger.peakLivePlayers,
            "peakLiveRemotes" to ledger.peakLiveRemotes,
            "livePlayers" to ledger.livePlayers,
            "liveRemotes" to ledger.liveRemotes,
        ))
        PlaybackDiagnostics.event(
            "PLAYER_RELEASE_END",
            "PlayerSession released",
            mapOf("costMs" to (android.os.SystemClock.elapsedRealtime() - releaseStartedAt)),
        )
        PlaybackDiagnostics.endSession("播放器正常释放")
    }

    private companion object {
        /** 设备形态探测结果缓存：只探测一次，构造期 [isTvDevice] 也能安全读取。 */
        @Volatile
        private var cachedTvDevice: Boolean? = null

        /** 低内存设备判定缓存：同 [cachedTvDevice]，构造期安全。 */
        @Volatile
        private var cachedLowRam: Boolean? = null

        /** 片源不报时长时，弹幕窗口按这个跨度铺开（短剧远达不到 45 分钟）。 */
        const val UNKNOWN_DURATION_MS = 45 * 60_000L

        /**
         * 释放解码器后等系统真正归还资源的时间。
         * 立刻重建时同一颗 codec 经常还被旧实例占着，会再失败一次。
         */
        const val DECODER_RELEASE_DELAY_MS = 600L

        /** 画面停滞阈值：超过这么久没有新帧即视为 video renderer 卡住（400ms 心跳判定）。 */
        const val VIDEO_STALL_THRESHOLD_MS = 2_000L

        /** 连续这么多次心跳都判定停滞才自愈，滤掉解码瞬断/单次抖动（约 1.2 秒）。 */
        const val VIDEO_STALL_CONFIRM_HITS = 3

        /**
         * seek 自愈后的观察期：这段时间内即便仍无帧也不判降级，给 decoder flush 与
         * 关键帧重出留时间，避免把「慢恢复」误判成「seek 无效」。观察期过仍无帧才重建。
         */
        const val VIDEO_STALL_SEEK_GRACE_MS = 2_000L

        /** 单集内解码类错误的最大自愈次数，超过就如实报错，避免无限重试。 */
        const val MAX_DECODE_RETRIES = 4

        /** playlist 预载深度：15 秒，足够覆盖一集尾巴加切集握手。 */
        const val PLAYLIST_PRELOAD_US = 15_000_000L

        /** 同一次「下一集」请求在这个窗口内重复到达时视为连按，不重建数据源。 */
        const val SWITCH_GUARD_MS = 3_000L

        /** seek 到队列下一项后迟迟没有过渡回调时的兜底时限。 */
        const val SWITCH_FALLBACK_MS = 1_200L
        /**
         * 首帧兜底的渲染宽限：READY 只说明媒体可播，首帧提交到 TextureView 通常晚一个渲染周期。
         * 必须等满这个窗口仍没收到 onRenderedFirstFrame 才绕过回调放行，避免把上一轮残留画面先放出来。
         */
        const val FEED_FIRST_FRAME_FALLBACK_MS = 300L

        /** 下一集预载等待剧内批预热把 +1 地址落进缓存的上限；超时直接现场解析。 */
        /** 下一集预载对 +1 地址缓存的短候上限：预热未命中时不白等太久，尽快起解析。 */
        const val QUEUE_CACHE_WAIT_MS = 240L

        /** 错误归属：界面据此决定给哪个补救按钮。 */
        const val ERROR_KIND_DECODE = "decode"
        const val ERROR_KIND_SOURCE = "source"
        const val ERROR_KIND_OTHER = "other"

        /** 一集里最多自动重新取流几次，以及第 N 次的退避（800ms / 1600ms）。 */
        const val MAX_SOURCE_RETRIES = 2
        const val SOURCE_RETRY_BASE_MS = 800L

        /** 预载流后台预读的目标时长（秒）：按当前集码率换算成字节，让切集后首帧到连续播放不断流。 */
        const val PRELOAD_AHEAD_SECONDS = 12L
        /** 预读窗口下限/上限：低码率保底 8MB，高码率封顶 16MB；192MB 堆上主路+预载双路同时预读仍需留出解码与 UI 空间。 */
        const val PRELOAD_AHEAD_MIN_BYTES = 8L * 1024 * 1024
        const val PRELOAD_AHEAD_MAX_BYTES = 16L * 1024 * 1024
        /** 预载流默认预读窗口（码率未知时兜底）。 */
        const val PRELOAD_AHEAD_DEFAULT_BYTES = 8L * 1024 * 1024

        /**
         * 多路首帧预渲染池（对齐 MyDouyin PhoneFeedPlayerPool / 官方 VideoPrepareManager）：
         * 常驻 5 路独立 ExoPlayer，每路完成「取流 → 首块 → 解码第 0 帧 → 立刻冻结+停预读」，
         * 覆盖当前集顺向 +1/+2/+3/+4 与逆向 -1；切到任一集直接命中已出首帧的实例，
         * 显示画面后再由主路边播边缓冲。强弱网统一「完全首帧、0 缓冲、优先首帧」：
         * 一次只让一路占用首块带宽，出帧即链式启动下一路，绝不多路抢带宽。
         */
        const val AUX_SLOT_COUNT = 5
        /** 首帧池按距离错峰启动（保留兼容常量，链式模式下同时只有一路在途）。 */
        const val AUX_SLOT_STAGGER_FAST_MS = 60L
        const val AUX_SLOT_STAGGER_MS = 180L
        const val AUX_PREFETCH_AHEAD = 1
        /** 强弱网统一：第一层首帧未出画时 aux 池完全让路，最长等待这么久后兜底启动。 */
        const val AUX_COLD_WAIT_MAIN_FRAME_MS = 10_000L
        /** 已播暂停实例池（对齐官方 ShortPlayerSharePool）：只保留最近播过的集，回切直接 resume。 */
        const val SHARE_POOL_MAX = 1
        /** 邻集预解析缓存：LRU 容量、有效期（与脚本地址缓存 90s 对齐）、窗口半径。 */
        const val AUX_PREPARED_CACHE_MAX = 6
        const val AUX_PREPARED_TTL_MS = 90_000L
        /** 预载流（playlist 队列 / 邻集槽 / 上一集缓存）的签发有效期，防止长挂后命中过期签名地址。 */
        const val PREPARED_STREAM_TTL_MS = 4 * 60 * 1000L
        const val AUX_PREFETCH_RADIUS = 5
        const val AUX_LOOKAHEAD_SLOT_WAIT_MS = 150L
        const val AUX_LOOKAHEAD_POLL_MS = 50L
        const val PROMOTED_FAST_START_MS = 1_500L
        const val PAGE_FIRST_FRAME_FALLBACK_MS = 400L
        /** 邻槽等待在途深度预取落缓存的上限；一次脚本解析 + 首块准备在弱网下可达数秒，
         *  必须覆盖完整一轮，否则超时后邻槽会另起一路重复 prepare 同一集。 */
        const val AUX_SLOT_FLIGHT_WAIT_MS = 5_000L
        /** 深度预解析（+2 立即，+3/-2 错峰）的节拍与单集等待上限。 */
        const val AUX_LOOKAHEAD_STAGGER_MS = 200L
        const val AUX_LOOKAHEAD_FETCH_WAIT_MS = 2_500L
        /** 邻槽解析中时，主路等待其挂上媒体源再主备互换的上限；宁可等槽完成也不取消重解析。 */
        const val AUX_PENDING_TAKEOVER_MS = 8_000L
        /** 主路稳定停留这么久后才切稳态 15s/30s 缓冲、启动 8~16MB 后台预读。 */
        const val AUX_STEADY_BUFFER_DELAY_MS = 4_000L
        /** 主路稳定播放这么久后再启动后台预读（8~16MB）：连续快切期间只留邻槽/深集首块占带宽。 */
        const val AUX_AHEAD_WIDEN_DELAY_MS = AUX_STEADY_BUFFER_DELAY_MS
        /** 邻槽/深集预取只为首帧服务，强网首块 256KB、弱网 64KB；主路弱网首块 128KB、强网 256KB。 */
        const val AUX_FIRST_CHUNK_PREFETCH_BYTES = 256 * 1024
        const val AUX_FIRST_CHUNK_WEAK_BYTES = 64 * 1024
        const val MAIN_FIRST_CHUNK_WEAK_BYTES = 128 * 1024
        /** 第二层后台地址预热让位给邻槽/深集交互取流的延迟（先让交互调用占到同集单飞）。 */
        const val AUX_WARM_PRIORITY_DELAY_MS = 250L
        /** 弱网判定：带宽估计低于该值（bps），或首块准备实测超过该时长（ms）即收敛深预取并发。 */
        const val AUX_WEAK_NETWORK_BPS = 3_000_000L
        const val AUX_SLOW_FIRST_CHUNK_MS = 2_500L
        const val AUX_SLOW_WINDOW_MS = 30_000L
        /** 弱网自动降档：样本有效期、换档冷却、重缓冲统计窗口与阈值。 */
        const val WEAK_NET_SAMPLE_FRESH_MS = 15_000L
        /** 超过此值的测速样本按异常丢弃（同 [com.hongguotv.core.WeakNetworkDetector] 上限）。 */
        const val WEAK_NET_MAX_BANDWIDTH_BPS = 10_000_000_000L
        /** 降档重建冷却 15s：集内只允许「向更严档降档」重建一次（升档已改为下一集生效），避免连续清空重来。 */
        const val WEAK_NET_APPLY_COOLDOWN_MS = 15_000L
        /** 码率余量门控：实测带宽需低于当前视频码率的 1.8 倍才算弱网；误判频发时提高到 2.5 倍（更保守地降档）。 */
        const val WEAK_NET_BITRATE_MARGIN_NUM = 18L
        const val WEAK_NET_CAUTIOUS_MARGIN_NUM = 25L
        /** 换档后暂停新预载 15s：让主路独享带宽完成新流起播与缓冲，不再 4s 一到就重新抢网。 */
        const val AUX_PAUSE_AFTER_QUALITY_CHANGE_MS = 15_000L
        /** 主路重缓冲后暂停新预载的时长：优先把带宽留给主路回补缓冲。 */
        const val AUX_PAUSE_ON_MAIN_STALL_MS = 12_000L
        /** 主路最近一次重缓冲后维持「只预 1 集」的收缩窗口。 */
        const val AUX_SHRINK_WINDOW_AFTER_STALL_MS = 20_000L
        /** 首帧后 5 路邻集错峰起跑，削掉同时下载造成的瞬时带宽尖峰。 */
        const val AUX_STAGGER_MS = 350L
        const val WEAK_NET_REBUFFER_MIN_MS = 700L
        const val WEAK_NET_STALL_WINDOW_MS = 20_000L
        const val WEAK_NET_REBUFFER_EVENTS = 2
        const val WEAK_NET_BUFFER_TOTAL_MS = 3_000L
        /** 弱网下等邻槽首帧就绪再起 +2 深预取的上限。 */
        const val AUX_WEAK_ADJ_WAIT_MS = 6_000L

    }
}
