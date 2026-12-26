// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui.player

import android.app.ActivityManager
import android.content.Context
import android.os.SystemClock
import android.view.TextureView
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.hongguotv.core.RemoteVideo
import com.hongguotv.core.Series
import com.hongguotv.core.StreamInfo
import com.hongguotv.js.HongguoJsStreamSource
import com.hongguotv.nativeapp.ui.player.PlaybackDiagnostics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import kotlin.math.max

/**
 * 手机端暗场首页的「首帧预热池」。
 *
 * 与 MyDouyin `PhoneFeedPlayerPool` 同构，但按我们的架构做了两处必要收敛：
 *  ① 我们的共享 `PlayerSession` 独立承担当前页（对应他们池里的 `index` slot），
 *     所以池只维护 `index-1 / index+1` 两个 slot（capacity 2），总解码器数与他们一致；
 *  ② 预热只允许消费 `warmImmersiveNeighbors` 已经解析好的 `StreamInfo`（90s 缓存只读命中），
 *     绝不自己开一路 JS runtime 抢当前页交互取流的闸门。
 *
 * 每个 slot 是静音、暂停、小缓冲（1s/2.5s/500ms/500ms）的 ExoPlayer，绑定到 TextureView
 * 上只解出第 0 帧。切页瞬间用 [WarmSlotFrame] 盖住共享会话首帧空窗，共享会话出首帧后撤掉。
 * 景观：`index-1` 的 slot 保留已渲染暖帧供回滑，`index+1` 才重新 warm，始终最多一路新取流。
 *
 * TV 端与手机端同样最多 +2 路暖槽；容量按「硬件声明的并发解码实例数 - 主会话 1 路」
 * 及运行时成败逐级回退（2 → 1 → 0），不再用 `isLowRamDevice` / 剩余内存直接一刀切关掉；
 * 只有主播放器报解码器故障时才在本次进程内禁用。所有降级都在 [feedWarmupCapacity] 集中决定。
 */
internal data class FeedWarmupPlan(
    val keep: Set<Int>,
    val warm: Int?,
    /** 按优先级排好的预热目标（TV 向下切：+1、+2；手机：+1、-1、+2、+3 取容量上限）。 */
    val targets: List<Int> = listOfNotNull(warm),
)

/** TV 端暖槽上限（主会话之外再开 +1、+2 两路）。 */
internal const val MAX_WARM_SLOTS = 2

/**
 * 手机端第一层暖槽上限：与第二层 5 路首帧池同思路，主会话之外最多 4 路
 * （顺向 +1/+2/+3 + 逆向 -1），真实并发数仍由硬件解码实例数决定，逐级回退。
 */
internal const val PHONE_MAX_WARM_SLOTS = 4

/**
 * 按硬件解码并发与运行时降级档位决定的暖槽容量。
 * [decoderSlots] 是「除主会话外还可开的解码器数」（即 maxSupportedInstances - 1）。
 */
internal fun feedWarmupCapacity(
    decoderSlots: Int,
    decoderHealthy: Boolean,
    degradedCapacity: Int = MAX_WARM_SLOTS,
    maxSlots: Int = MAX_WARM_SLOTS,
): Int = if (!decoderHealthy) 0 else minOf(maxSlots, decoderSlots.coerceAtLeast(0), degradedCapacity.coerceAtLeast(0))

/**
 * 围绕当前页规划保留/预热的页：
 * - 手机（[forward]=false）：按 `+1 → -1 → +2 → +3` 优先级铺满 [capacity] 个暖槽，
 *   与第二层「+1..+4/-1 并行首帧」同构；切剧瞬间 [includeCurrent]=true 时先保留当前页
 *   已暖好的第 0 帧贴帧（占一个槽位），主会话出画后立刻释放并补齐后面的目标；
 * - TV 第一层（[forward]=true，遥控器主要往下切）：按 `index+1 → index+2` 顺序预热；
 *   切剧瞬间主会话首帧未出时 [includeCurrent]=true，先把当前剧已暖好的第 0 帧保留住贴帧，
 *   主会话出画后再 [includeCurrent]=false 释放当前槽并铺满 +1/+2。
 *   容量只够 1 路时自然退到只保一步，容量 0 时全关。
 */
internal fun planFeedWarmup(
    index: Int,
    pageCount: Int,
    capacity: Int,
    forward: Boolean = false,
    includeCurrent: Boolean = false,
): FeedWarmupPlan {
    if (capacity <= 0 || index !in 0 until pageCount) return FeedWarmupPlan(emptySet(), null)
    if (forward) {
        val from = if (includeCurrent) index else index + 1
        val to = from + capacity - 1
        val targets = (from..to).filter { it in 0 until pageCount }.toList()
        return FeedWarmupPlan(targets.toSet(), targets.firstOrNull(), targets)
    }
    val ordered = buildList {
        if (includeCurrent) add(index)
        add(index + 1)
        add(index - 1)
        add(index + 2)
        add(index + 3)
    }.filter { it in 0 until pageCount }.distinct()
    val targets = ordered.take(capacity)
    return FeedWarmupPlan(targets.toSet(), targets.firstOrNull(), targets)
}

/**
 * 连切时地址预热可能比停稳事件晚几百毫秒才落缓存：暖槽短候最多这么久再放弃，
 * 避免「+1 明明马上就能解析，暖帧却已经提前撤了」的断档。总等待控制在 0.6s 内，不拖慢切剧。
 */
internal const val WARM_CACHE_WAIT_TRIES = 6
internal const val WARM_CACHE_WAIT_INTERVAL_MS = 120L

/** 预热槽的唯一键，与 [HongguoJsStreamSource] 的缓存键完全一致。 */
private fun warmKey(seriesId: String, episodeId: String, maxQuality: Int): String =
    "$seriesId:$episodeId|$maxQuality"

/** 解码器类错误（硬件/软件解码并发不足、解码失败）才应降低预热并发档位。 */
private fun isDecoderErrorCode(code: Int): Boolean = when (code) {
    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
    PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
    PlaybackException.ERROR_CODE_DECODING_FAILED,
    PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
    PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
    PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED -> true
    else -> false
}

/** 网络 / 源站 / 容器解析失败：只做短冷却重试，不视为本机解码能力不足。 */
private fun isNetworkOrSourceErrorCode(code: Int): Boolean = when (code) {
    PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
    PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
    PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
    PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
    PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED,
    PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
    PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
    PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED -> true
    else -> false
}

@UnstableApi
internal class FeedWarmupPool(
    private val context: Context,
    private val http: OkHttpClient,
    private val maxQuality: Int,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob()),
) {
    /** 状态全部由 Compose State 暴露，实例身份稳定；显式 @Stable 避免增量编译丢失 $stable 元数据。 */
    @Stable
    inner class Slot {
        var page by mutableIntStateOf(-1)
            internal set
        var key by mutableStateOf<String?>(null)
            internal set
        var player by mutableStateOf<ExoPlayer?>(null)
            internal set
        /** 第 0 帧已真正渲染到本槽的 TextureView 上。 */
        var ready by mutableStateOf(false)
            internal set
        var aspect by mutableFloatStateOf(9f / 16f)
            internal set
        internal var job: Job? = null
        internal var remote: RemoteVideo? = null
        internal var client: OkHttpClient? = null
        /** 本槽专用的首帧优先档：手机端出帧即 freeze；TV 端晋升时解冻并接管状态机。 */
        internal var loadControl: FastStartLoadControl? = null
        /** TV 槽保持暂停挂起、出帧后不冻结，与远端稳定行为一致；手机槽出帧即停。 */
        internal var tvMode: Boolean = false
        /** 已把播放器/流所有权移交给 PlayerSession 主路：池只保留引用供 UI 贴帧，不再释放或复用。 */
        internal var promoted: Boolean = false

        internal val listener = object : Player.Listener {
            override fun onRenderedFirstFrame() {
                ready = true
                recoverCapacity()
                // 手机 0 缓冲档：出画立刻暂停并冻结缓冲，不再发任何后续 Range 请求。
                // TV 槽用同一个 FastStartLoadControl 以便晋升后状态机不脱钩，但出帧后保持原有
                // 克制行为（暂停挂起、不冻结、不停预读），晋升时统一 thaw + beginLite。
                if (loadControl != null && !tvMode) {
                    runCatching { player?.playWhenReady = false }
                    runCatching { loadControl?.freeze() }
                    runCatching { remote?.pauseAhead() }
                }
                PlaybackDiagnostics.event(
                    "FEED_WARM_FIRST_FRAME",
                    "warm slot rendered frame 0",
                    mapOf("page" to page, "key" to (key ?: "")),
                )
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                val w = (videoSize.width * videoSize.pixelWidthHeightRatio).toInt()
                if (w > 0 && videoSize.height > 0) aspect = w.toFloat() / videoSize.height
            }

            override fun onPlayerError(error: PlaybackException) {
                // 只有解码器类错误才说明本机并发解码能力不足；网络/IO/解析失败只回收本槽并进入
                // 网络冷却，不能把一次网络抖动误当成解码能力不足，把预热池永久压小。
                if (isDecoderErrorCode(error.errorCode)) {
                    degradeCapacity()
                } else if (isNetworkOrSourceErrorCode(error.errorCode)) {
                    networkCooldownUntilMs = SystemClock.elapsedRealtime() + NETWORK_RETRY_COOLDOWN_MS
                }
                release(this@Slot)
            }
        }
    }

    // 手机最多 4 路并行暖槽 + 1 轮换位；TV 只用 +1/+2 两路，共用一个 5 槽数组足够。
    private val slots = List(PHONE_MAX_WARM_SLOTS + 1) { Slot() }
    private var closed = false

    /** 低内存设备（isLowRamDevice）：初始档减半而非一刀切关闭，运行时成败降级仍逐级生效。 */
    private val lowRamDevice: Boolean = runCatching {
        (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.isLowRamDevice == true
    }.getOrDefault(false)

    private fun initialCapacity(): Int =
        if (lowRamDevice) (PHONE_MAX_WARM_SLOTS + 1) / 2 else PHONE_MAX_WARM_SLOTS

    /** 运行时逐级回退档位：4 → 3 → 2 → 1 → 0（低内存设备初始即 2）；解码器类失败降一档，稳定成功后逐步回升。 */
    @Volatile
    private var runtimeCapacity: Int = initialCapacity()

    /** 降档后的冷却截止时间：边缘设备连续升降会反复抢解码器，冷却期内不再回升。 */
    @Volatile
    private var capacityCooldownUntilMs: Long = 0L
    /** 上一次回升时间：连续成功也按间隔逐档回升，避免一帧成功就把档位全拉回去。 */
    @Volatile
    private var lastRecoverAtMs: Long = 0L
    /** 网络/资源类失败的短冷却：不降低解码容量，但避免同一网络错误被反复触发预热请求。 */
    @Volatile
    private var networkCooldownUntilMs: Long = 0L

    private fun degradeCapacity() {
        runtimeCapacity = (runtimeCapacity - 1).coerceAtLeast(0)
        capacityCooldownUntilMs = SystemClock.elapsedRealtime() + CAPACITY_COOLDOWN_MS
        lastRecoverAtMs = 0L
    }

    private fun recoverCapacity() {
        val now = SystemClock.elapsedRealtime()
        if (now < capacityCooldownUntilMs) return
        if (lastRecoverAtMs > 0L && now - lastRecoverAtMs < CAPACITY_RECOVER_INTERVAL_MS) return
        if (runtimeCapacity >= PHONE_MAX_WARM_SLOTS) return
        runtimeCapacity = (runtimeCapacity + 1).coerceAtMost(PHONE_MAX_WARM_SLOTS)
        lastRecoverAtMs = now
    }

    companion object {
        /**
         * 主播放器一旦报解码器初始化/解码失败就置位：本次进程内不再开预热槽。
         * 这台设备的解码器已经证明扛不住并发，再预热只会反复触发系统回收主 codec（甚至 native abort）。
         * 只有显式离开沉浸主题 / Activity 结束时才由 [resetDecoderFailure] 恢复。
         */
        @Volatile
        private var decoderDisabled = false

        fun noteDecoderFailure() {
            decoderDisabled = true
        }

        fun resetDecoderFailure() {
            decoderDisabled = false
        }
    }

    /** 当前页停稳时调用：按设备能力重新规划保留/预热槽；返回本设备是否启用了预热池。 */
    fun activate(
        index: Int,
        pages: List<Series>,
        mainMime: String?,
        mainWidth: Int,
        mainHeight: Int,
        forward: Boolean = false,
        includeCurrent: Boolean = false,
    ): Boolean {
        if (closed || pages.isEmpty()) return false
        // 手机第一层多路并行；TV 第一层仍收敛在 +1/+2 两路。
        val maxSlots = if (forward) MAX_WARM_SLOTS else PHONE_MAX_WARM_SLOTS
        val capacity = currentCapacity(mainMime, mainWidth, mainHeight, maxSlots)
        if (capacity <= 0) {
            releaseAll()
            return false
        }
        val plan = planFeedWarmup(index, pages.size, capacity, forward, includeCurrent)
        for (slot in slots) {
            if (slot.promoted) continue
            val i = slot.page
            val stillMatches = i in 0 until pages.size &&
                i in plan.keep &&
                warmKey(pages[i].id, pages[i].episodes.firstOrNull().orEmpty(), maxQuality) == slot.key &&
                pages[i].episodes.firstOrNull().orEmpty().isNotBlank()
            if (!stillMatches) {
                release(slot)
            } else {
                slot.player?.playWhenReady = false
            }
        }
        // 按目标优先级逐个补齐缺失的槽：TV 先 +1 后 +2，手机只 +1。
        for (page in plan.targets) {
            if (SystemClock.elapsedRealtime() < networkCooldownUntilMs) break
            val target = pages[page]
            val episodeId = target.episodes.firstOrNull()?.takeIf { it.isNotBlank() } ?: continue
            val key = warmKey(target.id, episodeId, maxQuality)
            if (slots.any { it.page == page && it.key == key }) continue
            val slot = slots.firstOrNull { it.page < 0 && !it.promoted } ?: break
            release(slot)
            warm(slot, page, target, episodeId, key, tvMode = forward)
        }
        return true
    }

    /**
     * 返回分配给 [page] 的槽（无论首帧是否已渲染），供 UI 订阅 [Slot.player] / [Slot.ready]。
     * 不能只在 ready 时返回：那样 UI 不会订阅该槽的 State，首帧解出后不会触发重组。
     */
    fun slotFor(page: Int): Slot? = slots.firstOrNull { it.page == page && it.key != null }

    /** 晋升给 PlayerSession 主路的暖槽所有权（与第二层 auxSlots 主备互换同构）。 */
    inner class PromotedWarmSlot internal constructor(
        val slot: Slot,
        val player: ExoPlayer,
        val remote: RemoteVideo,
        val client: OkHttpClient,
        val loadControl: FastStartLoadControl?,
        val aspect: Float,
    ) {
        /** 移交后流由会话关闭，这里只回收暖槽专用的 OkHttp 连接池。 */
        fun closeClient() = closeClient(client)

        /** 晋升被会话拒绝时由池收回并释放全部资源。 */
        fun abort() {
            slot.promoted = false
            release(slot)
        }
    }

    /**
     * 命中已解出第 0 帧的暖槽时，把播放器/流/连接整体移交给调用方。
     * 槽位标记为 [Slot.promoted] 并保留 [Slot.player] 引用，让 [WarmSlotFrame] 的 TextureView
     * 继续承载同一路输出（Surface 不销毁、首帧不丢）；池不再对其调用 release 或重新 warm。
     */
    fun promote(seriesId: String, episodeId: String): PromotedWarmSlot? {
        if (closed || episodeId.isBlank()) return null
        val key = warmKey(seriesId, episodeId, maxQuality)
        val slot = slots.firstOrNull {
            !it.promoted && it.ready && it.key == key && it.player != null &&
                it.player?.playerError == null && it.player?.playbackState != Player.STATE_IDLE &&
                it.remote != null && it.client != null &&
                it.player?.currentMediaItem?.mediaId == episodeId
        } ?: return null
        val exo = slot.player ?: return null
        val remote = slot.remote ?: return null
        val client = slot.client ?: return null
        runCatching { exo.removeListener(slot.listener) }
        slot.job?.cancel()
        slot.job = null
        slot.promoted = true
        return PromotedWarmSlot(slot, exo, remote, client, slot.loadControl, slot.aspect)
    }

    /** 释放全部预热资源（离开沉浸主题 / 切后台 / 内存紧张时调用）。 */
    fun releaseAll() {
        slots.forEach(::release)
    }

    fun shutdown() {
        closed = true
        releaseAll()
        runtimeCapacity = initialCapacity()
        capacityCooldownUntilMs = 0L
        lastRecoverAtMs = 0L
        networkCooldownUntilMs = 0L
        scope.cancel()
    }

    private fun currentCapacity(mainMime: String?, mainWidth: Int, mainHeight: Int, maxSlots: Int): Int {
        // 主播放器尚未出视频轨时不能证明设备支持并发解码，保守不预热；
        // 等它出画后下一次 settled 事件会自然接上。不用 isLowRamDevice / 剩余内存一刀切。
        val decoderHealthy = !decoderDisabled &&
            mainMime?.startsWith("video/", ignoreCase = true) == true &&
            mainWidth >= 16 && mainHeight >= 16
        // 主会话已占 1 路，剩余可并发路数即暖槽上限；系统只报 1 路时退到 0。
        val decoderSlots = DecoderCapacity.maxInstances(mainMime, mainWidth, mainHeight) - 1
        return feedWarmupCapacity(decoderSlots, decoderHealthy, runtimeCapacity, maxSlots)
    }

    /**
     * [tvMode]=true（TV 第一层）沿用远端稳定实现：512KB 整块首块与后续块、prepare 后保持暂停挂起、
     * 出帧后不暂停/冻结/停预读；缓冲档与手机端同为 [FastStartLoadControl]，保证晋升后主会话的
     * freeze / beginLite / scheduleSteadyBuffer 等状态机不与实际播放器脱钩。
     */
    private fun warm(slot: Slot, page: Int, series: Series, episodeId: String, key: String, tvMode: Boolean = false) {
        // 只读命中地址缓存：绝不自己触发 JS 解析，最多短候预热任务落缓存。
        slot.page = page
        slot.key = key
        slot.tvMode = tvMode
        slot.ready = false
        slot.job = scope.launch(Dispatchers.Main.immediate) {
            val info = awaitCachedStream("${series.id}:$episodeId", maxQuality)
            if (info == null) {
                if (!closed && slot.key == key) {
                    slot.page = -1
                    slot.key = null
                }
                return@launch
            }
            if (closed || slot.key != key) return@launch
            val prepared = withContext(Dispatchers.IO) {
                runCatching {
                    val client = newWarmClient(http)
                    if (tvMode) {
                        // TV 克制版（远端同款）：512KB 首块 + 512KB 后续块，无 64KB 小块续取。
                        RemoteVideo(
                            client, info,
                            firstChunkBytes = 512 * 1024,
                            earlyChunkBytes = 512 * 1024,
                            aheadBytes = 0L,
                        )
                    } else {
                        // 手机端首块短读：弱网不为 512KB 整块等带宽（后续首帧区按 64KB 小块续取）。
                        RemoteVideo(
                            client, info,
                            firstChunkBytes = WARM_FIRST_CHUNK_BYTES,
                            aheadBytes = 0L,
                        )
                    }.apply { prepare() } to client
                }.getOrNull()
            }
            if (prepared == null || closed || slot.key != key) {
                // 首块/解析失败属于网络或源站问题，不代表本机解码并发不足：只进短冷却，
                // 绝不能当成解码失败把预热档位压低。
                if (prepared == null) {
                    networkCooldownUntilMs = SystemClock.elapsedRealtime() + NETWORK_RETRY_COOLDOWN_MS
                }
                prepared?.let { (video, client) ->
                    runCatching { video.close() }
                    closeClient(client)
                }
                if (!closed && slot.key == key) {
                    slot.page = -1
                    slot.key = null
                }
                return@launch
            }
            val (video, client) = prepared
            slot.remote = video
            slot.client = client
            // TV 与手机同为 0 缓冲首帧档（共享 DefaultAllocator，不双算内存）；
            // 差别只在 TV 出帧后不冻结，晋升后由主会话统一 thaw + beginLite + 稳态扩窗。
            val loadControl = FastStartLoadControl().apply { beginAux() }
            val player = runCatching { warmPlayer(context, loadControl) }.getOrNull()
            if (player == null) {
                degradeCapacity()
                release(slot)
                return@launch
            }
            slot.loadControl = loadControl
            player.addListener(slot.listener)
            player.volume = 0f
            // 手机 0 缓冲档必须真正起播才解第 0 帧（出帧即暂停冻结）；TV 克制版与远端一致保持暂停挂起。
            player.playWhenReady = !tvMode
            player.repeatMode = Player.REPEAT_MODE_OFF
            val item = MediaItem.Builder()
                .setMediaId(episodeId)
                .setUri("hongguotv://warm/$key")
                .setMimeType(MimeTypes.VIDEO_MP4)
                .build()
            val source = ProgressiveMediaSource.Factory(
                VideoPlaybackCache.dataSourceFactory(context, video),
            ).createMediaSource(item)
            runCatching {
                slot.player = player
                player.setMediaSource(source)
                player.prepare()
            }.onFailure {
                degradeCapacity()
                release(slot)
            }
        }
    }

    /** 短候预热任务把 StreamInfo 落进缓存；只读命中，绝不自己开一路 JS 解析。 */
    private suspend fun awaitCachedStream(id: String, maxQuality: Int): StreamInfo? {
        for (attempt in 0 until WARM_CACHE_WAIT_TRIES) {
            HongguoJsStreamSource.peek(id, maxQuality)?.let { return it }
            if (attempt < WARM_CACHE_WAIT_TRIES - 1) delay(WARM_CACHE_WAIT_INTERVAL_MS)
        }
        return null
    }

    private fun release(slot: Slot) {
        if (slot.promoted) {
            // 播放器/流所有权已移交主会话：这里只断开 TextureView 绑定，绝不 close 移交资源。
            slot.player = null
            slot.loadControl = null
            slot.remote = null
            slot.client = null
            slot.page = -1
            slot.key = null
            slot.ready = false
            slot.promoted = false
            return
        }
        slot.job?.cancel()
        slot.job = null
        slot.player?.let { player ->
            runCatching { player.removeListener(slot.listener) }
            runCatching { player.release() }
        }
        slot.player = null
        slot.loadControl = null
        slot.remote?.let { runCatching { it.close() } }
        slot.remote = null
        slot.client?.let(::closeClient)
        slot.client = null
        slot.page = -1
        slot.key = null
        slot.ready = false
    }

    private fun newWarmClient(base: OkHttpClient): OkHttpClient = base.newBuilder()
        .dispatcher(okhttp3.Dispatcher())
        .connectionPool(ConnectionPool())
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()

    private fun closeClient(client: OkHttpClient) {
        runCatching { client.dispatcher.cancelAll() }
        runCatching { client.dispatcher.executorService.shutdown() }
        runCatching { client.connectionPool.evictAll() }
    }
}

/** 暖槽首块短读上限：128KB 即可读到 moov + 首个视频样本，弱网不必为 512KB 整块等满。 */
private const val WARM_FIRST_CHUNK_BYTES = 128 * 1024
/** 解码失败降档后的冷却：冷却期内不回升，避免边缘设备反复升降抢占解码器。 */
private const val CAPACITY_COOLDOWN_MS = 30_000L
/** 同一档位两次回升的最小间隔：连续成功也逐档、按间隔恢复。 */
private const val CAPACITY_RECOVER_INTERVAL_MS = 15_000L
/** 网络/源站失败后的短冷却：避免同一网络错误反复触发预热请求。 */
private const val NETWORK_RETRY_COOLDOWN_MS = 8_000L

/** TV 克制版（远端同款）首帧预热小缓冲：只要第 0 帧，绝不和主播放器抢带宽与内存。 */
/** 第一层预热播放器：0 缓冲首帧档，晋升后与主会话共享同一 LoadControl 状态机。 */
@UnstableApi
private fun warmPlayer(context: Context, loadControl: FastStartLoadControl): ExoPlayer =
    ExoPlayer.Builder(context)
        .waitForSlowCodecRelease(context)
        .setLoadControl(loadControl)
        .build()
        .also { it.videoScalingMode = C.VIDEO_SCALING_MODE_SCALE_TO_FIT }

/**
 * 暖槽第 0 帧的 TextureView 覆盖层。
 *
 * 关键点：View 必须始终留在窗口里（不需要显示时把 alpha 置 0，而不是从组合树移除），
 * 否则 TextureView 的 SurfaceTexture 销毁后已解出的首帧会丢失，回滑就没有暖帧可用。
 */
@UnstableApi
@Composable
internal fun WarmSlotFrame(
    slot: FeedWarmupPool.Slot,
    visible: Boolean,
    zoom: Boolean,
    /** 已晋升为主路输出时跳过海报停留与淡入，切剧瞬间直接露出正在播的画面。 */
    immediate: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val player = slot.player ?: return
    // 海报停留窗口结束后再平滑淡入，保住切剧那一瞬间的全屏海报，不硬切。
    val alpha by animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = if (immediate) tween(0) else tween(120),
        label = "warmSlotAlpha",
    )
    BoxWithConstraints(modifier.fillMaxSize().clipToBounds().graphicsLayer { this.alpha = alpha }) {
        val aspect = slot.aspect.coerceIn(0.25f, 4f)
        val fit = fittedWarmSize(maxWidth, maxHeight, aspect, zoom)
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            AndroidView(
                factory = { TextureView(it) },
                modifier = Modifier.requiredSize(fit),
                update = { view ->
                    if (view.tag !== player) {
                        (view.tag as? ExoPlayer)?.let { runCatching { it.clearVideoTextureView(view) } }
                        view.tag = player
                        player.setVideoTextureView(view)
                    }
                },
                onRelease = { view ->
                    runCatching { player.clearVideoTextureView(view) }
                },
            )
        }
    }
}

private fun fittedWarmSize(
    containerW: androidx.compose.ui.unit.Dp,
    containerH: androidx.compose.ui.unit.Dp,
    aspect: Float,
    zoom: Boolean,
): DpSize {
    if (containerW <= 0.dp || containerH <= 0.dp) return DpSize(containerW, containerH)
    val fitW = minOf(containerW, containerH * aspect)
    val fitH = fitW / aspect
    if (!zoom) return DpSize(fitW, fitH)
    val scale = max(containerW / fitW, containerH / fitH)
    return DpSize(fitW * scale, fitH * scale)
}

/**
 * 进程级持有者：与 [FeedPlaybackHolder] 同生命周期，路由切换/组合重建不释放预热槽。
 * 只在离开沉浸主题或 Activity 结束时显式 [release]。
 */
internal object FeedWarmupHolder {
    @Volatile
    private var pool: FeedWarmupPool? = null

    @Synchronized
    fun getOrCreate(
        context: Context,
        http: OkHttpClient,
        maxQuality: Int,
    ): FeedWarmupPool? {
        val existing = pool
        if (existing != null) return existing
        val created = runCatching {
            FeedWarmupPool(context.applicationContext, http, maxQuality)
        }.getOrNull() ?: return null
        pool = created
        return created
    }

    /** 只读获取当前池（不创建），供切剧晋升已就绪暖槽。 */
    @Synchronized
    fun current(): FeedWarmupPool? = pool

    /** 只是释放预热槽（进二级页/内存吃紧），保留池对象；返回首页后可重新预热。 */
    @Synchronized
    fun releaseAll() {
        pool?.let { runCatching { it.releaseAll() } }
    }

    /** 主播放器报解码器故障：立刻释放已占的预热槽并在本次进程内禁用预热。 */
    @Synchronized
    fun noteDecoderFailure() {
        FeedWarmupPool.noteDecoderFailure()
        releaseAll()
    }

    @Synchronized
    fun release() {
        pool?.let { runCatching { it.shutdown() } }
        pool = null
        FeedWarmupPool.resetDecoderFailure()
    }
}
