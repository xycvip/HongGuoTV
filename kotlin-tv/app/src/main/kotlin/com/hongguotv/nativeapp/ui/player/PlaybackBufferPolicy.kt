// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui.player

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import androidx.media3.exoplayer.upstream.DefaultAllocator

/**
 * 播放缓冲两档预算（对齐 MyDouyin 的分层策略）。
 *
 * 为什么必须分档：ExoPlayer 默认 `DefaultLoadControl` 是 50s/50s，主播放器在第一层
 * feed 起播时会激进拉取几十秒数据，和首帧预热槽（只要第 0 帧）抢同一条带宽与内存，
 * 结果是「预热没解出首帧、主画面也在转圈」。把两档显式拉开后：
 *  - [warm]：只保第 0 帧，1s/2.5s、500ms 起播阈值，绝不长时间占带宽；
 *  - [main]：连续播放 15s/30s，弱网够用又不至于堆 50 秒；下一集走同播放器 playlist 预载。
 */
@UnstableApi
internal object PlaybackBufferPolicy {
    const val WARM_MIN_MS = 1_000
    const val WARM_MAX_MS = 2_500
    const val WARM_PLAYBACK_MS = 500
    const val WARM_REBUFFER_MS = 500

    /**
     * 预渲染槽只等首帧，不按秒数等缓冲：
     * 起播/重缓冲阈值直接为 0（见 FastStartLoadControl.shouldStartPlayback 的 auxMode 直通），
     * 只要解码器拿到第一帧就立即渲染并暂停，绝不因为「还没缓冲满 500ms」卡住首帧。
     */
    const val AUX_MIN_MS = 100
    const val AUX_MAX_MS = 400
    const val AUX_PLAYBACK_MS = 0
    const val AUX_REBUFFER_MS = 0

    const val LITE_MIN_MS = 4_000
    const val LITE_MAX_MS = 8_000
    const val LITE_PLAYBACK_MS = 1_500
    const val LITE_REBUFFER_MS = 2_500

    const val MAIN_MIN_MS = 15_000
    const val MAIN_MAX_MS = 30_000
    const val MAIN_PLAYBACK_MS = 2_500
    const val MAIN_REBUFFER_MS = 5_000

    fun warm(): DefaultLoadControl = DefaultLoadControl.Builder()
        .setBufferDurationsMs(WARM_MIN_MS, WARM_MAX_MS, WARM_PLAYBACK_MS, WARM_REBUFFER_MS)
        .setPrioritizeTimeOverSizeThresholds(true)
        .build()

    fun main(): DefaultLoadControl = DefaultLoadControl.Builder()
        .setBufferDurationsMs(MAIN_MIN_MS, MAIN_MAX_MS, MAIN_PLAYBACK_MS, MAIN_REBUFFER_MS)
        .setPrioritizeTimeOverSizeThresholds(true)
        .build()
}

/**
 * 主播放器的「首帧优先」动态缓冲档（A 方案，不增加解码器）。
 *
 * 切剧/手动切集进入 [beginFastStart]：只用 1s/2.5s、500ms 起播阈值，先把第 0 帧抢出来；
 * [onRenderedFirstFrame] 后调 [endFastStart] 切回 15s/30s 主档，保证稳定播放不卡顿。
 * 两档共享同一 [DefaultAllocator]，切换时不会出现分配器身份变化或内存双算。
 */
@UnstableApi
internal class FastStartLoadControl : LoadControl {
    private val allocator = DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE)
    private val fast = DefaultLoadControl.Builder()
        .setAllocator(allocator)
        .setBufferDurationsMs(
            PlaybackBufferPolicy.WARM_MIN_MS, PlaybackBufferPolicy.WARM_MAX_MS,
            PlaybackBufferPolicy.WARM_PLAYBACK_MS, PlaybackBufferPolicy.WARM_REBUFFER_MS,
        )
        .setPrioritizeTimeOverSizeThresholds(true)
        .build()
    /**
     * 首帧后到「确认停下」之间的轻缓冲档（4s/8s）：只拉够即时播放 + 一点抗抖动，
     * 不再像稳态 15s/30s 那样一口气吸 1.7MB，把弱网带宽留给邻集 512KB 首块。
     * 用户在同一集稳定停留 [PlayerSession.AUX_STEADY_BUFFER_DELAY_MS] 后再切回稳态主档。
     */
    private val lite = DefaultLoadControl.Builder()
        .setAllocator(allocator)
        .setBufferDurationsMs(
            PlaybackBufferPolicy.LITE_MIN_MS, PlaybackBufferPolicy.LITE_MAX_MS,
            PlaybackBufferPolicy.LITE_PLAYBACK_MS, PlaybackBufferPolicy.LITE_REBUFFER_MS,
        )
        .setPrioritizeTimeOverSizeThresholds(true)
        .build()
    private val steady = DefaultLoadControl.Builder()
        .setAllocator(allocator)
        .setBufferDurationsMs(
            PlaybackBufferPolicy.MAIN_MIN_MS, PlaybackBufferPolicy.MAIN_MAX_MS,
            PlaybackBufferPolicy.MAIN_PLAYBACK_MS, PlaybackBufferPolicy.MAIN_REBUFFER_MS,
        )
        .setPrioritizeTimeOverSizeThresholds(true)
        .build()
    /** 预渲染槽只保首帧：更小的缓冲上限，避免两路邻集提前拉走主路带宽。 */
    private val aux = DefaultLoadControl.Builder()
        .setAllocator(allocator)
        .setBufferDurationsMs(
            PlaybackBufferPolicy.AUX_MIN_MS, PlaybackBufferPolicy.AUX_MAX_MS,
            PlaybackBufferPolicy.AUX_PLAYBACK_MS, PlaybackBufferPolicy.AUX_REBUFFER_MS,
        )
        .setPrioritizeTimeOverSizeThresholds(true)
        .build()

    /** true=首帧优先小缓冲；false=稳定播放主缓冲。 */
    @Volatile
    var fastStart: Boolean = true
        private set
    /** true=邻集预渲染槽极小缓冲（只到首帧）。 */
    @Volatile
    private var auxMode: Boolean = false
    /** true=首帧后轻缓冲（4s/8s），防止连续快切时每集都拉满 30s 抢邻集带宽。 */
    @Volatile
    private var liteMode: Boolean = false
    /** true=已播池留存冻结：暂停期间不再向网络要新数据，只保留已缓冲内容供回切 resume。 */
    @Volatile
    private var frozen: Boolean = false

    fun beginAux() { auxMode = true; fastStart = true; liteMode = false; frozen = false }
    /** 主路冷起播/切集首帧前同样只等第 0 帧（0 起播阈值、100ms/400ms），出画后立即 beginLite。 */
    fun beginFirstFrame() { auxMode = true; fastStart = false; liteMode = false; frozen = false }
    fun beginFastStart() { auxMode = false; fastStart = true; liteMode = false; frozen = false }
    /** 首帧出画后先进入轻缓冲档，等用户稳定停留再切稳态大缓冲。 */
    fun beginLite() { auxMode = false; fastStart = false; liteMode = true; frozen = false }
    fun endFastStart() { auxMode = false; fastStart = false; liteMode = false; frozen = false }
    /** 冻结加载：切走后旧主仍在后台按 15s/30s 缓冲拉流，会把邻集 512KB 首块挤到秒级。 */
    fun freeze() { frozen = true }
    /** 回切已播池：解除冻结，继续正常缓冲。 */
    fun thaw() { frozen = false }

    private val active: DefaultLoadControl
        get() = if (auxMode) aux else if (fastStart) fast else if (liteMode) lite else steady

    override fun getAllocator(playerId: androidx.media3.exoplayer.analytics.PlayerId): Allocator =
        allocator

    override fun onPrepared(playerId: androidx.media3.exoplayer.analytics.PlayerId) {
        // media3 1.11 的 DefaultLoadControl 按 playerId 维护 loadingStates，
        // 任何一档没收到 onPrepared/onTracksSelected，切到那一档时 shouldContinueLoading
        // 就会 checkNotNull 失败抛 NPE（首帧后必现 ERROR_CODE_UNSPECIFIED 循环）。
        // lite 是后加的一档，之前漏了转发，正是这次 16:34 日志里首帧后 60ms 崩的原因。
        fast.onPrepared(playerId)
        lite.onPrepared(playerId)
        steady.onPrepared(playerId)
        aux.onPrepared(playerId)
    }

    override fun onTracksSelected(
        parameters: LoadControl.Parameters,
        trackGroups: TrackGroupArray,
        trackSelection: Array<out ExoTrackSelection?>,
    ) {
        fast.onTracksSelected(parameters, trackGroups, trackSelection)
        lite.onTracksSelected(parameters, trackGroups, trackSelection)
        steady.onTracksSelected(parameters, trackGroups, trackSelection)
        aux.onTracksSelected(parameters, trackGroups, trackSelection)
    }

    override fun onStopped(playerId: androidx.media3.exoplayer.analytics.PlayerId) {
        fast.onStopped(playerId)
        lite.onStopped(playerId)
        steady.onStopped(playerId)
        aux.onStopped(playerId)
    }

    override fun onReleased(playerId: androidx.media3.exoplayer.analytics.PlayerId) {
        fast.onReleased(playerId)
        lite.onReleased(playerId)
        steady.onReleased(playerId)
        aux.onReleased(playerId)
    }

    override fun getBackBufferDurationUs(playerId: androidx.media3.exoplayer.analytics.PlayerId): Long =
        active.getBackBufferDurationUs(playerId)

    override fun retainBackBufferFromKeyframe(playerId: androidx.media3.exoplayer.analytics.PlayerId): Boolean =
        active.retainBackBufferFromKeyframe(playerId)

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean =
        if (frozen) false else active.shouldContinueLoading(parameters)

    override fun shouldContinuePreloading(
        playerId: androidx.media3.exoplayer.analytics.PlayerId,
        timeline: androidx.media3.common.Timeline,
        mediaPeriodId: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId,
        loadPositionUs: Long,
    ): Boolean = if (frozen) false else active.shouldContinuePreloading(playerId, timeline, mediaPeriodId, loadPositionUs)

    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean =
        if (auxMode) true else active.shouldStartPlayback(parameters)
}

/** Android 6- 或低内存机给解码器更长的释放窗口，避免旧实例还没让出 surface 时下一集起不来。 */
@UnstableApi
internal fun ExoPlayer.Builder.waitForSlowCodecRelease(context: Context): ExoPlayer.Builder {
    val lowRam = runCatching {
        (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.isLowRamDevice == true
    }.getOrDefault(false)
    return if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.M || lowRam) {
        // 单个 wait 阻塞主线程，4s 低于 Android 5s ANR 门槛。
        setReleaseTimeoutMs(4_000L).setDetachSurfaceTimeoutMs(4_000L)
    } else this
}
