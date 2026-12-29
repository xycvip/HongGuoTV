// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui.mobile

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SettingsRemote
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hongguotv.core.DanmakuCandidatePolicy
import com.hongguotv.core.LanModels
import com.hongguotv.core.LanProtocol
import com.hongguotv.nativeapp.BuildConfig
import com.hongguotv.nativeapp.LanPrefs
import com.hongguotv.nativeapp.ui.data.AppViewModel
import com.hongguotv.nativeapp.ui.data.TrustedTv
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.cos
import kotlin.math.sin

/** 连接电视页的弹窗类型：一次只显示一个，由根 Box 统一调度。 */
private sealed interface LanSheet {
    /** 首次连接：输入电视端 6 位配对码。 */
    data class Pair(val target: LanTarget) : LanSheet
    /** 切换其他电视 / 手动输入 IP。 */
    data object SwitchTv : LanSheet
    /** 应用内遥控（圆盘 + 音量）。 */
    data object Remote : LanSheet
    /** 选集弹窗（当前播放或继续观看）。 */
    data object Episodes : LanSheet
    /** 视频流转至手机。 */
    data object HandoffToPhone : LanSheet
    /** 视频流转到电视（手机最近观看）。 */
    data object HandoffToTv : LanSheet
    /** 传送文件到电视。 */
    data object FilePush : LanSheet
    /** 更新电视红果TV。 */
    data object UpdateTv : LanSheet
}

/**
 * 电视端上报的真实官方弹幕 → 手机端候选（按距此刻的远近排序，已过去的优先于未来的）。
 * 只有落在播放点附近窄窗口内的条目才会被选用，避免把 30 秒后才该出现的弹幕提前发出。
 * 焦点弹幕携带其原始 ×N 于 [LanDanmakuCandidate.focusHeat]，选中时只联动下方热度值。
 */
private fun officialCandidates(
    items: List<LanModels.DroppedDanmaku>,
    exclude: Set<String>,
    nowPos: Long,
    pastMs: Long,
    futureMs: Long,
    sourceOf: (LanModels.DroppedDanmaku) -> LanDanmakuSource,
    tagOf: (LanModels.DroppedDanmaku) -> String,
): List<LanDanmakuCandidate> {
    if (items.isEmpty()) return emptyList()
    val out = LinkedHashMap<String, LanDanmakuCandidate>()
    DanmakuCandidatePolicy.sortByRecency(
        items.filter { DanmakuCandidatePolicy.inWindow(it.offsetMs, nowPos, pastMs, futureMs) },
        nowPos,
    ) { it.offsetMs }.forEach { d ->
        val text = d.text.replace(Regex("\\s+"), " ").trim()
        if (text.length < 2 || text.length > 40) return@forEach
        if (text in exclude || out.containsKey(text)) return@forEach
        if (text.none { it.isLetterOrDigit() || it.code >= 0x2E80 }) return@forEach
        val heat = LanModels.danmakuRepeat(d.repeat)
        out[text] = LanDanmakuCandidate(
            tag = tagOf(d),
            text = text,
            repeat = heat,
            offsetMs = d.offsetMs,
            source = sourceOf(d),
            focusHeat = if (d.fromFocus) heat else null,
        )
    }
    return out.values.toList()
}

/** 此刻轨道/焦点槽位排不下被丢弃的真实官方弹幕。 */
private fun droppedDanmakuCandidates(
    playback: LanModels.Playback?,
    exclude: Set<String>,
    nowPos: Long,
): List<LanDanmakuCandidate> = officialCandidates(
    items = playback?.droppedDanmaku.orEmpty(),
    exclude = exclude,
    nowPos = nowPos,
    pastMs = DanmakuCandidatePolicy.MOBILE_PAST_MS,
    futureMs = DanmakuCandidatePolicy.MOBILE_FUTURE_MS,
    sourceOf = { if (it.fromFocus) LanDanmakuSource.DROPPED_FOCUS else LanDanmakuSource.DROPPED_SCROLL },
    tagOf = { if (it.fromFocus) "焦点·未显示" else "官方·未显示" },
)

/**
 * 此刻正常显示的真实官方弹幕（只读快照）：作为通用池的本集真实候选，
 * 排除仍可能处于顺延入场期（3 秒内）的条目以免与原本要显示的撞车；
 * 发送走独立互动通道，不影响官方排轨。
 */
private fun visibleOfficialCandidates(
    playback: LanModels.Playback?,
    exclude: Set<String>,
    nowPos: Long,
): List<LanDanmakuCandidate> = officialCandidates(
    items = playback?.visibleDanmaku.orEmpty().filter { nowPos - it.offsetMs >= 3_000L },
    exclude = exclude,
    nowPos = nowPos,
    pastMs = DanmakuCandidatePolicy.PAST_MS,
    futureMs = DanmakuCandidatePolicy.FUTURE_MS,
    sourceOf = { LanDanmakuSource.VISIBLE_OFFICIAL },
    tagOf = { if (it.fromFocus) "此刻焦点" else "此刻官方" },
)

/** 按来源分层抽样 3 条，保证「焦点丢弃 / 滚动丢弃 / 此刻真实 / 评论 / 本地兜底」各有机会露面。 */
private fun layeredCandidates(groups: List<List<LanDanmakuCandidate>>): List<LanDanmakuCandidate> =
    DanmakuCandidatePolicy.pickLayered(groups, 3).distinctBy { it.text }

/**
 * 手机端「连接电视」：
 *  - 未连接：发现附近电视 → 已信任直连 / 新电视输 6 位配对码；也可手动输入 IP。
 *  - 已连接：电视卡、播控（或「未播放 + 继续观看」）、节奏（倍速/睡眠）、互动弹幕、更多服务。
 * 全程仅走局域网，不经过云端账号；ADB 调试台是独立通道，入口常驻。
 */
@Composable
fun MobileLanScreen(
    vm: AppViewModel,
    onBack: () -> Unit,
    onPickFile: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lanState by vm.lan.state.collectAsStateWithLifecycle()
    val appState by vm.state.collectAsStateWithLifecycle()
    // 弹幕焦点阈值属于设置快照（不在 AppState 上），按设置修订号重建，与其它页面读法一致。
    val settingsSnapshot = remember(appState.settingsRevision) { vm.settingsSnapshot() }

    // 进入页面即确保局域网通道已启动并校准连接态，避免前后台切换漏掉 ON_START。
    LaunchedEffect(Unit) {
        vm.lan.start()
        vm.lan.reconcile()
    }

    var settingsOpen by remember { mutableStateOf(false) }
    var adbOpen by remember { mutableStateOf(false) }
    var adbInitialRemote by remember { mutableStateOf(false) }
    var sheet by remember { mutableStateOf<LanSheet?>(null) }

    // 未连接页
    var ipInput by remember { mutableStateOf("") }
    var localHint by remember { mutableStateOf("") }
    var scanning by remember { mutableStateOf(false) }
    var manualExpanded by remember { mutableStateOf(false) }
    // 入场编排：舞台 → 配对卡 → 能力条逐层淡入上浮，避免一次性硬弹出来。
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }
    val stageIn by animateFloatAsState(
        targetValue = if (entered) 1f else 0f,
        animationSpec = tween(640, easing = FastOutSlowInEasing),
        label = "lanStageIn",
    )
    val deckIn by animateFloatAsState(
        targetValue = if (entered) 1f else 0f,
        animationSpec = tween(640, delayMillis = 110, easing = FastOutSlowInEasing),
        label = "lanDeckIn",
    )
    val stripIn by animateFloatAsState(
        targetValue = if (entered) 1f else 0f,
        animationSpec = tween(640, delayMillis = 220, easing = FastOutSlowInEasing),
        label = "lanStripIn",
    )

    // 已连接页
    var rhythmExpanded by remember { mutableIntStateOf(0) }
    var speedDraft by remember { mutableFloatStateOf(1f) }
    var speedSentAt by remember { mutableLongStateOf(0L) }
    var episodesFromRecent by remember { mutableStateOf(false) }
    var danmakuText by remember { mutableStateOf("") }
    var danmakuRepeat by remember { mutableIntStateOf(12) }
    var danmakuBatch by remember { mutableIntStateOf(0) }
    var danmakuCandidates by remember { mutableStateOf(emptyList<LanDanmakuCandidate>()) }
    var danmakuQueue by remember { mutableStateOf(emptyList<LanDanmakuCandidate>()) }
    /** 当前集评论候选池：按点赞降序、过滤过长评论；优先级在本地兜底池之前。 */
    var danmakuComments by remember { mutableStateOf(emptyList<LanDanmakuCandidate>()) }
    var danmakuSentTexts by remember { mutableStateOf(emptyList<String>()) }
    var danmakuSelected by remember { mutableIntStateOf(-1) }

    // 输入校验提示只做短时反馈，避免离开原 Wi-Fi 后旧提示一直挂着。
    LaunchedEffect(localHint) {
        if (localHint.isNotBlank()) {
            delay(5_000)
            localHint = ""
        }
    }

    val discovered = lanState.devices.filter { it.role == LanProtocol.Role.TV }
    // 已连接的电视即使暂时不在发现列表里也要显示，避免「明明连着却写还没有发现电视」。
    val discoveredWithConnected = if (lanState.connected?.role == LanProtocol.Role.TV &&
        discovered.none { it.id == lanState.connected?.id }
    ) {
        listOfNotNull(lanState.connected) + discovered
    } else {
        discovered
    }
    val connected = lanState.connected
    val connectedId = connected?.id
    val playback = lanState.remotePlayback?.takeIf { it.seriesId.isNotBlank() }
    val tvRecent = lanState.tvRecent?.takeIf { it.seriesId.isNotBlank() }
    // 直接跟随「连接电视设置」里的弹幕默认落点（LanPrefs 是 Compose 状态），设置改了立即生效。
    val danmakuPos = LanPrefs.danmakuPosition.takeIf { it in 1..3 } ?: 1

    // 首次连上（或换连另一台电视）时复位临时状态；配对弹窗自己延时关闭，不在这里抢关。
    LaunchedEffect(connectedId) {
        if (connectedId != null) {
            ipInput = ""
            localHint = ""
            rhythmExpanded = 0
            danmakuCandidates = emptyList()
            danmakuQueue = emptyList()
            danmakuComments = emptyList()
            danmakuSentTexts = emptyList()
            danmakuSelected = -1
            danmakuBatch = 0
            if (sheet !is LanSheet.Pair) sheet = null
        } else {
            rhythmExpanded = 0
            speedSentAt = 0L
            danmakuCandidates = emptyList()
            danmakuQueue = emptyList()
            danmakuComments = emptyList()
            danmakuSentTexts = emptyList()
            danmakuSelected = -1
            danmakuText = ""
            // 断开/电视掉线时收起仅属于已连接态的弹窗；配对弹窗保留（它本来就出现在未连接页）。
            if (sheet !is LanSheet.Pair) sheet = null
        }
    }

    // 电视心跳回报的倍速：没有刚发过调节时（2 秒宽限）以电视真实值为准，避免本地乐观值闪回。
    LaunchedEffect(playback?.speed) {
        val tvSpeed = playback?.speed ?: return@LaunchedEffect
        if (System.currentTimeMillis() - speedSentAt > 2_000L || tvSpeed == speedDraft) speedDraft = tvSpeed
    }

    // 换剧/换集后候选池与已发送记录都按新集重新开始，避免「第 N 集」文案串集。
    LaunchedEffect(playback?.seriesId, playback?.episodeIndex) {
        if (playback != null) {
            danmakuCandidates = emptyList()
            danmakuQueue = emptyList()
            danmakuComments = emptyList()
            danmakuSentTexts = emptyList()
            danmakuSelected = -1
            danmakuBatch = 0
        }
    }

    // 当前集评论只在换剧/换集/换电视时取一次，不随每次点击「一键生成」重复启动 JS Runtime。
    LaunchedEffect(connectedId, playback?.seriesId, playback?.episodeId) {
        val key = Triple(connectedId, playback?.seriesId, playback?.episodeId)
        val seriesId = key.second
        val episodeId = key.third
        if (key.first == null || seriesId.isNullOrBlank() || episodeId.isNullOrBlank()) {
            danmakuComments = emptyList()
            return@LaunchedEffect
        }
        val loaded = lanCommentCandidates(vm.loadCommentFocusItems(seriesId, episodeId))
        // 切集/断连后若加载被取消但底层吞掉取消异常，迟到结果不得污染新集。
        if (key != Triple(connectedId, playback?.seriesId, playback?.episodeId)) return@LaunchedEffect
        danmakuComments = loaded
        if (danmakuCandidates.isEmpty()) {
            danmakuCandidates = layeredCandidates(listOf(loaded))
        }
    }

    fun sendDanmakuNow(raw: String) {
        val clean = raw.trim()
        if (clean.isEmpty()) return
        // 统一以卡片下方当前热度值为准：候选、队列、手动输入都按这个值发。
        vm.lan.sendDanmaku(text = clean, position = danmakuPos, repeat = danmakuRepeat.coerceIn(1, 999))
        danmakuSentTexts = (danmakuSentTexts + clean).distinct().takeLast(80)
        danmakuCandidates = danmakuCandidates.filterNot { it.text == clean }
        danmakuQueue = danmakuQueue.filterNot { it.text == clean }
        danmakuSelected = -1
    }

    val generateDanmaku: () -> Unit = {
        val pb = playback
        val ep = (pb?.episodeIndex ?: 0) + 1
        val nowPos = pb?.positionMs ?: 0L
        // 队列里过期的真实官方候选直接淘汰；换集/大幅拖动后不再当「此刻」发。
        // 评论与本地兜底没有时间点，不受窗口影响。
        danmakuQueue = danmakuQueue.filterNot { item ->
            item.source != LanDanmakuSource.LOCAL && item.source != LanDanmakuSource.COMMENT &&
                item.offsetMs >= 0L &&
                !DanmakuCandidatePolicy.inWindow(
                    item.offsetMs,
                    nowPos,
                    DanmakuCandidatePolicy.MOBILE_PAST_MS * 2,
                    DanmakuCandidatePolicy.MOBILE_FUTURE_MS,
                )
        }
        val exclude = (danmakuSentTexts +
            danmakuCandidates.map { it.text } +
            danmakuQueue.map { it.text }).toSet()
        val dropped = droppedDanmakuCandidates(pb, exclude, nowPos)
        val visible = visibleOfficialCandidates(pb, exclude, nowPos)
        // 优先级：此刻刚丢弃（焦点 → 滚动）> 队列里真实官方 > 此刻正常显示的真实官方 >
        // 评论 > 本地兜底池；绝不让旧通用候选把此刻真实弹幕或评论堵在后面。
        val ordered = buildList {
            addAll(dropped.filter { it.source == LanDanmakuSource.DROPPED_FOCUS })
            addAll(dropped.filter { it.source == LanDanmakuSource.DROPPED_SCROLL })
            addAll(danmakuQueue.filter { it.source == LanDanmakuSource.DROPPED_FOCUS ||
                it.source == LanDanmakuSource.DROPPED_SCROLL })
            addAll(visible)
            addAll(danmakuQueue.filter { it.source == LanDanmakuSource.VISIBLE_OFFICIAL })
            addAll(danmakuQueue.filter { it.source == LanDanmakuSource.COMMENT })
            addAll(danmakuComments.filter { it.text !in danmakuSentTexts })
            addAll(danmakuQueue.filter { it.source == LanDanmakuSource.LOCAL })
            addAll(danmakuCandidates.filter { it.text !in danmakuSentTexts })
        }.distinctBy { it.text }.filter { it.text !in danmakuSentTexts }

        var picked = ordered.firstOrNull()
        if (picked == null) {
            // 评论与本地兜底池用尽：重置已发记录再抽新一批。
            danmakuSentTexts = emptyList()
            val showing = (danmakuCandidates.map { it.text } + danmakuQueue.map { it.text }).toSet()
            val freshComments = danmakuComments.filter { it.text !in showing }
            val fresh = lanDanmakuCandidates(danmakuBatch, ep, exclude)
            danmakuBatch++
            picked = (freshComments + fresh).firstOrNull()
            if (picked != null) {
                danmakuQueue = (freshComments.drop(1) + fresh.drop(1)).take(16)
                danmakuCandidates = layeredCandidates(
                    listOf(
                        freshComments.drop(1).filter { it.source == LanDanmakuSource.COMMENT },
                        fresh.drop(1).filter { it.source == LanDanmakuSource.LOCAL },
                    ),
                )
            }
        } else {
            val rest = ordered.drop(1)
            danmakuQueue = rest.filter { it.text != picked.text }.take(16)
            danmakuCandidates = layeredCandidates(
                listOf(
                    rest.filter { it.source == LanDanmakuSource.DROPPED_FOCUS },
                    rest.filter { it.source == LanDanmakuSource.DROPPED_SCROLL },
                    rest.filter { it.source == LanDanmakuSource.VISIBLE_OFFICIAL },
                    rest.filter { it.source == LanDanmakuSource.COMMENT },
                    rest.filter { it.source == LanDanmakuSource.LOCAL },
                ),
            )
        }
        if (picked != null) {
            // 焦点弹幕原先的 ×N 只联动下方热度值，候选自身不单独携带独立热度。
            if (picked.focusHeat != null) danmakuRepeat = picked.focusHeat
            sendDanmakuNow(picked.text)
        }
    }

    val refreshDanmaku: () -> Unit = {
        val pb = playback
        val ep = (pb?.episodeIndex ?: 0) + 1
        val nowPos = pb?.positionMs ?: 0L
        fun stillFresh(item: LanDanmakuCandidate): Boolean =
            item.text !in danmakuSentTexts &&
                (item.source == LanDanmakuSource.LOCAL || item.source == LanDanmakuSource.COMMENT ||
                    (item.offsetMs >= 0L &&
                        DanmakuCandidatePolicy.inWindow(
                            item.offsetMs,
                            nowPos,
                            DanmakuCandidatePolicy.MOBILE_PAST_MS,
                            DanmakuCandidatePolicy.MOBILE_FUTURE_MS,
                        )))
        val retained = (danmakuCandidates + danmakuQueue)
            .filter(::stillFresh).distinctBy { it.text }
        val exclude = (danmakuSentTexts + retained.map { it.text }).toSet()
        val dropped = droppedDanmakuCandidates(pb, exclude, nowPos)
        val visible = visibleOfficialCandidates(pb, exclude, nowPos)
        val availableComments = danmakuComments.filter { it.text !in exclude }
        val commentShift = if (availableComments.isEmpty()) 0 else
            ((danmakuBatch % availableComments.size) + availableComments.size) % availableComments.size
        val comments = availableComments.drop(commentShift) + availableComments.take(commentShift)
        var local = lanDanmakuCandidates(
            batch = danmakuBatch,
            episode = ep,
            exclude = exclude + dropped.map { it.text } + visible.map { it.text } + comments.map { it.text },
        )
        danmakuBatch++
        if (local.isEmpty()) {
            danmakuSentTexts = emptyList()
            local = lanDanmakuCandidates(
                batch = danmakuBatch,
                episode = ep,
                exclude = retained.map { it.text }.toSet(),
            )
            danmakuBatch++
        }
        val layered = layeredCandidates(
            listOf(
                dropped.filter { it.source == LanDanmakuSource.DROPPED_FOCUS } +
                    retained.filter { it.source == LanDanmakuSource.DROPPED_FOCUS },
                dropped.filter { it.source == LanDanmakuSource.DROPPED_SCROLL } +
                    retained.filter { it.source == LanDanmakuSource.DROPPED_SCROLL },
                visible + retained.filter { it.source == LanDanmakuSource.VISIBLE_OFFICIAL },
                comments + retained.filter { it.source == LanDanmakuSource.COMMENT },
                local + retained.filter { it.source == LanDanmakuSource.LOCAL },
            ),
        )
        val shown = layered.map { it.text }.toSet()
        danmakuQueue = retained.filterNot { it.text in shown }.take(16)
        danmakuCandidates = layered
        danmakuSelected = -1
    }

    // 电视端出现新的「此刻丢弃」或「此刻正常显示」真实弹幕时，若候选为空就自动填入候选区。
    val droppedDanmakuKey = playback?.droppedDanmaku
        ?.joinToString("|") { "${it.offsetMs}:${it.text}:${it.fromFocus}" }
        .orEmpty()
    val visibleDanmakuKey = playback?.visibleDanmaku
        ?.joinToString("|") { "${it.offsetMs}:${it.text}" }
        .orEmpty()
    LaunchedEffect(
        connectedId,
        playback?.seriesId,
        playback?.episodeIndex,
        droppedDanmakuKey,
        visibleDanmakuKey,
        danmakuCandidates.isEmpty(),
    ) {
        val pb = playback ?: return@LaunchedEffect
        if (connectedId == null || danmakuCandidates.isNotEmpty()) return@LaunchedEffect
        val exclude = (danmakuSentTexts + danmakuQueue.map { it.text }).toSet()
        val dropped = droppedDanmakuCandidates(pb, exclude, pb.positionMs)
        val visible = visibleOfficialCandidates(
            pb,
            exclude + dropped.map { it.text },
            pb.positionMs,
        )
        val pool = layeredCandidates(
            listOf(
                dropped.filter { it.source == LanDanmakuSource.DROPPED_FOCUS },
                dropped.filter { it.source == LanDanmakuSource.DROPPED_SCROLL },
                visible,
                danmakuComments.filter { it.text !in exclude },
            ),
        )
        if (pool.isNotEmpty()) danmakuCandidates = pool
    }

    fun isTrusted(device: LanProtocol.Device): Boolean =
        lanState.trustedDevices.any { t ->
            t.id == device.id || (t.address == device.address && t.port == device.tcpPort)
        }

    fun requestConnect(device: LanProtocol.Device) {
        localHint = ""
        if (isTrusted(device)) {
            // 已信任电视：带共享凭证直连，不弹配对码。
            sheet = null
            vm.lan.connect(device, pin = null)
        } else {
            sheet = LanSheet.Pair(LanTarget(device, trusted = false))
        }
    }

    fun requestManualConnect(): Boolean {
        val raw = ipInput.trim()
        if (raw.isEmpty()) {
            localHint = "请输入电视的局域网 IP，如 192.168.1.8"
            return false
        }
        val clean = raw.removePrefix("http://").removePrefix("https://")
        val colon = clean.lastIndexOf(':')
        val host = if (colon >= 0 && clean.indexOf(':') == colon) clean.substring(0, colon) else clean
        val port = if (colon >= 0 && clean.indexOf(':') == colon) {
            clean.substring(colon + 1).toIntOrNull() ?: run {
                localHint = "端口格式不对，端口范围 1–65535"
                return false
            }
        } else {
            LanProtocol.DEFAULT_TCP_PORT
        }
        if (port !in 1..65535 || LanProtocol.parseLanIpv4(host) == null) {
            localHint = "IP 格式不对，请输入局域网地址，如 192.168.1.8 或 192.168.1.8:9899"
            return false
        }
        // 信任记录按「地址 + 端口」匹配（与 LanHub.findTrusted 一致）；端口不同说明不是同一台电视，需重新配对。
        val trusted = lanState.trustedDevices.any { it.address == host && it.port == port }
        if (trusted) {
            localHint = ""
            sheet = null
            vm.lan.connectManual(raw, pin = null)
            return true
        }
        // 未信任：合成一个与 connectManual 一致的 Device，打开配对码弹窗，满 6 位自动校验。
        val device = LanProtocol.Device(
            id = "manual-$host:$port",
            name = "电视 $host",
            role = LanProtocol.Role.TV,
            tcpPort = port,
            address = host,
        )
        localHint = ""
        sheet = LanSheet.Pair(LanTarget(device, trusted = false))
        return true
    }

    fun rescan() {
        if (scanning) return
        scanning = true
        vm.lan.restart()
        scope.launch {
            delay(1_200L)
            scanning = false
            vm.toast("已重新扫描局域网")
        }
    }

    // 「更新电视红果TV」：只以本机为准，手机版本高于已连电视（或电视为旧包）才显示，不查升级接口。
    val localVersionCode = BuildConfig.VERSION_CODE.toLong()
    val localVersionName = BuildConfig.VERSION_NAME
    val tvVersionCode = connected?.appVersionCode ?: 0L
    val tvVersionName = connected?.appVersionName.orEmpty().ifBlank { "旧版本" }
    val needUpdateTv = connected != null && localVersionCode > 0L &&
        (tvVersionCode <= 0L || localVersionCode > tvVersionCode)

    // 设置页与 ADB 页都是「连接电视」的子层：系统返回键先退回本页。
    BackHandler(enabled = settingsOpen) { settingsOpen = false }
    BackHandler(enabled = adbOpen) {
        adbOpen = false
        adbInitialRemote = false
    }
    if (settingsOpen) {
        MobileLanSettingsScreen(vm = vm, onBack = { settingsOpen = false })
        return
    }
    if (adbOpen) {
        MobileAdbScreen(
            onBack = {
                adbOpen = false
                adbInitialRemote = false
            },
            initialRemote = adbInitialRemote,
        )
        return
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(MobileColors.Canvas)
            .imePadding(),
    ) {
        Column(Modifier.fillMaxSize()) {
            MobileTopBar(
                title = "连接电视",
                onBack = onBack,
                trailing = {
                    if (connected != null) {
                        LanTopBarIcon(Icons.Rounded.SettingsRemote, "应用内遥控") {
                            sheet = LanSheet.Remote
                        }
                    }
                    LanTopBarIcon(Icons.Rounded.Settings, "连接电视设置") {
                        sheet = null
                        settingsOpen = true
                    }
                },
            )
            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (connected == null) {
                    // ── 未连接：雷达舞台 → 附近电视与配对 → 能力条 → ADB 入口 ────
                    Box(
                        Modifier.graphicsLayer {
                            alpha = stageIn
                            translationY = (1f - stageIn) * 18f
                        },
                    ) {
                        LanStageHero(
                            available = lanState.available,
                            message = lanState.message,
                            tvCount = discovered.size,
                            scanning = scanning,
                            onScan = { rescan() },
                        )
                    }
                    Box(
                        Modifier.graphicsLayer {
                            alpha = deckIn
                            translationY = (1f - deckIn) * 22f
                        },
                    ) {
                        LanPairDeck(
                            devices = discovered,
                            selfAddress = lanState.selfAddress,
                            selfAvailable = lanState.available,
                            trustedDevices = lanState.trustedDevices,
                            ipInput = ipInput,
                            onIpChange = {
                                ipInput = it.take(64)
                                localHint = ""
                            },
                            manualExpanded = manualExpanded,
                            onManualToggle = {
                                manualExpanded = !manualExpanded
                                localHint = ""
                            },
                            feedback = localHint.ifBlank { lanState.pairMessage },
                            onConnect = { requestConnect(it) },
                            onManualConnect = { requestManualConnect() },
                        )
                    }
                    Box(
                        Modifier.graphicsLayer {
                            alpha = stripIn
                            translationY = (1f - stripIn) * 22f
                        },
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            LanCapabilityStrip()
                            LanAdbEntryCard(onClick = { adbOpen = true })
                            PrivacyFoot("局域网加密直连 · 断开后停止一切后台指令")
                        }
                    }
                } else {
                    // ── 已连接：电视卡 + 播控 / 未播放 + 节奏 + 弹幕 + 更多服务 ────
                    LanTvCard(
                        name = connected.name,
                        address = connected.address,
                        onSwitch = {
                            localHint = ""
                            sheet = LanSheet.SwitchTv
                        },
                        onDisconnect = { vm.lan.disconnect() },
                    )
                    if (playback == null) {
                        LanIdleCard()
                        if (tvRecent != null) {
                            LanSectionHead(title = "继续观看", meta = "电视端最近观看")
                            LanResumeCard(
                                recent = tvRecent,
                                onPlay = { vm.lan.playTvRecent() },
                                onEpisodes = {
                                    episodesFromRecent = true
                                    sheet = LanSheet.Episodes
                                },
                            )
                        }
                    } else {
                        LanHeroCard(
                            pb = playback,
                            onPrev = { vm.lan.sendCommand(LanProtocol.Action.PREV) },
                            onNext = { vm.lan.sendCommand(LanProtocol.Action.NEXT) },
                            onSeekBy = { delta -> vm.lan.sendCommand(LanProtocol.Action.SEEK_BY, deltaMs = delta) },
                            onTogglePlay = {
                                vm.lan.sendCommand(
                                    if (playback.playing) LanProtocol.Action.PAUSE else LanProtocol.Action.PLAY,
                                )
                            },
                            onSeek = { target -> vm.lan.sendCommand(LanProtocol.Action.SEEK, positionMs = target) },
                            onEpisodes = {
                                episodesFromRecent = false
                                sheet = LanSheet.Episodes
                            },
                            onHandoff = { sheet = LanSheet.HandoffToPhone },
                        )
                        LanSectionHead(title = "节奏")
                        val sleepUi = LanSleepUi(
                            mode = playback.sleepMode,
                            value = playback.sleepValue,
                            remainingMs = playback.sleepRemainingMs,
                            episodesLeft = playback.sleepEpisodesLeft,
                            action = playback.sleepAction,
                        )
                        LanRhythmSection(
                            speed = speedDraft,
                            onSpeed = { value ->
                                speedDraft = value
                                speedSentAt = System.currentTimeMillis()
                                vm.lan.setRemoteSpeed(value)
                            },
                            sleep = sleepUi,
                            onSleepApply = { mode, value, action ->
                                vm.lan.setRemoteSleep(mode, value, action)
                            },
                            onSleepCancel = {
                                vm.lan.setRemoteSleep(LanModels.Sleep.OFF)
                                vm.toast("睡眠定时已取消")
                            },
                            expanded = rhythmExpanded,
                            onExpand = { rhythmExpanded = it },
                        )
                        LanSectionHead(title = "互动弹幕")
                        LanDanmakuCard(
                            text = danmakuText,
                            onTextChange = { danmakuText = it.take(80) },
                            repeat = danmakuRepeat,
                            onRepeatChange = { danmakuRepeat = it },
                            position = danmakuPos,
                            onPositionChange = { pos -> LanPrefs.setDanmakuPosition(context, pos) },
                            threshold = settingsSnapshot.danmakuFocusThreshold,
                            candidates = danmakuCandidates,
                            selected = danmakuSelected,
                            onGenerate = generateDanmaku,
                            onRefresh = refreshDanmaku,
                            onPick = { index ->
                                val item = danmakuCandidates.getOrNull(index)
                                if (item != null) {
                                    // 焦点弹幕原先的 ×N 只联动下方热度值；发送统一用下方热度。
                                    if (item.focusHeat != null) danmakuRepeat = item.focusHeat
                                    // 点击展示的候选直接上屏，不再先填进下方输入框。
                                    sendDanmakuNow(item.text)
                                }
                            },
                            onSend = {
                                val text = danmakuText.trim()
                                if (text.isNotEmpty()) {
                                    sendDanmakuNow(text)
                                    danmakuText = ""
                                }
                            },
                        )
                    }
                    LanSectionHead(title = "更多服务")
                    LanServicesSection(
                        onHandoffToTv = {
                            vm.lan.refreshPhoneRecent()
                            sheet = LanSheet.HandoffToTv
                        },
                        onPickFile = { sheet = LanSheet.FilePush },
                        onSync = {
                            vm.lan.syncNow(manual = true)
                            vm.toast("已发起双向数据同步 · 收藏、历史与每集进度正在对齐")
                        },
                        needUpdateTv = needUpdateTv,
                        tvVersionName = tvVersionName,
                        localVersionName = localVersionName,
                        onUpdateTv = { sheet = LanSheet.UpdateTv },
                        onOpenAdb = { adbOpen = true },
                    )
                    if (lanState.syncStatus.isNotBlank() || lanState.transferStatus.isNotBlank()) {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .mobileCard(16.dp)
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                        ) {
                            if (lanState.syncStatus.isNotBlank()) {
                                Text(lanState.syncStatus, color = MobileColors.Muted, fontSize = 12.sp)
                            }
                            if (lanState.transferStatus.isNotBlank()) {
                                if (lanState.syncStatus.isNotBlank()) Spacer(Modifier.height(4.dp))
                                Text(lanState.transferStatus, color = MobileColors.AccentText, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                            }
                        }
                    }
                    PrivacyFoot("局域网加密直连 · 断开后停止一切后台指令")
                }
                Spacer(Modifier.height(12.dp))
            }
        }

        // ── 弹窗调度 ───────────────────────────────────────────────────────────
        when (val current = sheet) {
            null -> Unit
            is LanSheet.Pair -> LanPairSheet(
                vm = vm,
                target = current.target,
                onDismiss = { sheet = null },
            )
            LanSheet.SwitchTv -> LanSwitchTvSheet(
                devices = discoveredWithConnected,
                trustedDevices = lanState.trustedDevices,
                connectedId = connectedId,
                ipInput = ipInput,
                onIpChange = {
                    ipInput = it.take(64)
                    localHint = ""
                },
                ipFeedback = localHint,
                onDismiss = {
                    sheet = null
                    localHint = ""
                },
                onConnectDevice = { device -> requestConnect(device) },
                onManualConnect = { requestManualConnect() },
            )
            LanSheet.Remote -> LanRemoteSheet(
                vm = vm,
                state = lanState,
                onDismiss = { sheet = null },
                onOpenAdbRemote = {
                    sheet = null
                    adbInitialRemote = true
                    adbOpen = true
                },
            )
            LanSheet.Episodes -> {
                val source = if (episodesFromRecent) tvRecent else playback
                if (source != null && source.episodes.isNotEmpty()) {
                    LanEpisodeSheet(
                        vm = vm,
                        seriesId = source.seriesId,
                        episodes = source.episodes,
                        currentIndex = source.episodeIndex,
                        onPick = { idx ->
                            if (episodesFromRecent) {
                                // 未播放态「继续观看」：让电视从所选集开头播放。
                                vm.lan.playTvRecent(idx)
                            } else {
                                vm.lan.sendCommand(LanProtocol.Action.EPISODE, episodeIndex = idx)
                            }
                            sheet = null
                        },
                        onSeason = { seriesId, idx ->
                            vm.lan.sendCommand(
                                LanProtocol.Action.SERIES,
                                episodeIndex = idx,
                                seriesId = seriesId,
                            )
                            sheet = null
                        },
                        onDismiss = { sheet = null },
                    )
                } else {
                    LaunchedEffect(Unit) { sheet = null }
                }
            }
            LanSheet.HandoffToPhone -> {
                if (playback != null) {
                    LanHandoffToPhoneSheet(
                        pb = playback,
                        onDismiss = { sheet = null },
                        onConfirm = {
                            vm.lan.handoffFromRemote(playback)
                            // 手机接过后暂停电视，避免两端同时出声。
                            vm.lan.sendCommand(LanProtocol.Action.PAUSE)
                            sheet = null
                        },
                    )
                } else {
                    LaunchedEffect(Unit) { sheet = null }
                }
            }
            LanSheet.HandoffToTv -> LanHandoffToTvSheet(
                recent = lanState.phoneRecent,
                onDismiss = { sheet = null },
                onConfirm = {
                    val recent = lanState.phoneRecent
                    if (recent != null) vm.lan.handoff(recent)
                    sheet = null
                },
            )
            LanSheet.FilePush -> LanFilePushSheet(
                vm = vm,
                state = lanState,
                onPickFile = onPickFile,
                onDismiss = { sheet = null },
            )
            LanSheet.UpdateTv -> if (needUpdateTv) {
                LanUpdateSheet(
                    vm = vm,
                    state = lanState,
                    tvVersionName = tvVersionName,
                    localVersionName = localVersionName,
                    onDismiss = { sheet = null },
                )
            } else {
                LaunchedEffect(Unit) { sheet = null }
            }
        }
    }
}

// ──────────────────────────────────────────────────────────────────────────────
// 顶栏与公共小件
// ──────────────────────────────────────────────────────────────────────────────

@Composable
private fun LanTopBarIcon(icon: ImageVector, desc: String, onClick: () -> Unit) {
    Box(
        Modifier
            .size(44.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, desc, tint = MobileColors.Ink, modifier = Modifier.size(21.dp))
    }
}

@Composable
private fun LanSectionHead(
    title: String,
    meta: String? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 2.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, color = MobileColors.Ink, fontSize = 14.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.weight(1f))
        if (meta != null) {
            Text(meta, color = MobileColors.Subtle, fontSize = 11.sp, fontWeight = FontWeight.Medium)
        }
        if (trailing != null) trailing()
    }
}

@Composable
private fun PrivacyFoot(text: String) {
    Text(
        text,
        color = MobileColors.Subtle,
        fontSize = 11.sp,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
    )
}

// ── 舞台夜间专用色；日间直接读取当前主题的 MobileColors ──
private val LanStageTop = Color(0xFF151218)
private val LanStageBottom = Color(0xFF0C0B0F)
private val LanStageInk = Color(0xFFF6F1EC)
private val LanStageMuted = Color(0xFFADA6A2)

/**
 * 未连接页顶部「电视舞台」：跟随当前主题的日间 / 夜间模式与三套配色，
 * 把发现电视做成有仪式感的动效，而不是一张静态状态卡：
 * 多层雷达扩散 + 光锥投射 + 扫描光带 + 轨道光点 + 悬浮电视图标，底部悬浮状态条给出发现状态与刷新按钮。
 */
@Composable
private fun LanStageHero(
    available: Boolean,
    message: String,
    tvCount: Int,
    scanning: Boolean,
    onScan: () -> Unit,
) {
    val isDark = LocalMobilePalette.current.isDark
    val accent = MobileColors.AccentBright
    val gold = MobileColors.Gold
    // 夜间用暗场光效；日间用当前主题底色，网格与光晕改为深色/主题色，保持通透不刺眼。
    val stageTop = if (isDark) LanStageTop else MobileColors.Canvas
    val stageBottom = if (isDark) LanStageBottom else MobileColors.CanvasDeep
    val stageInk = if (isDark) LanStageInk else MobileColors.Ink
    val stageMuted = if (isDark) LanStageMuted else MobileColors.Muted
    val stageSubtle = if (isDark) LanStageMuted.copy(alpha = 0.72f) else MobileColors.Subtle
    val gridColor = if (isDark) Color.White.copy(alpha = 0.045f) else MobileColors.Ink.copy(alpha = 0.045f)
    val haloFirst = if (isDark) 0.26f else 0.15f
    val haloSecond = if (isDark) 0.08f else 0.05f
    val coneAlpha = if (isDark) 0.16f else 0.10f
    val waveAlpha = if (isDark) 0.34f else 0.28f
    val sweepColor = if (isDark) Color.White.copy(alpha = 0.07f) else accent.copy(alpha = 0.06f)
    val orbitAlpha = if (isDark) 0.55f else 0.42f
    // 浅色底上金色对比偏低，强调线条与图标改用主题强调色。
    val lineAccent = if (isDark) gold else accent
    val waveColor = if (tvCount > 0) lineAccent else accent
    val iconBaseBg = if (isDark) Color.White.copy(alpha = 0.09f) else MobileColors.Card
    val iconBaseBorder = if (isDark) Color.White.copy(alpha = 0.20f) else MobileColors.Line
    val iconTopTint = if (isDark) 0.30f else 0.12f
    val iconTint = if (isDark) LanStageInk else accent
    val barBg = if (isDark) Color.White.copy(alpha = 0.08f) else MobileColors.Card.copy(alpha = 0.86f)
    val barBorder = if (isDark) Color.White.copy(alpha = 0.14f) else MobileColors.Line
    val pillBg = if (isDark) Color.White.copy(alpha = 0.10f) else MobileColors.SoftAccent
    val pillBorder = if (isDark) Color.White.copy(alpha = 0.18f) else MobileColors.AccentBorder
    val pillInk = if (isDark) LanStageInk else MobileColors.Accent
    val iconCenterY = 96.dp

    val motion = rememberInfiniteTransition(label = "lanStageMotion")
    val glow by motion.animateFloat(
        initialValue = 0.78f,
        targetValue = 1.12f,
        animationSpec = infiniteRepeatable(tween(3400, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "lanGlow",
    )
    val gridShift by motion.animateFloat(
        initialValue = 0f,
        targetValue = 32f,
        animationSpec = infiniteRepeatable(tween(12000, easing = LinearEasing), RepeatMode.Restart),
        label = "lanGridShift",
    )
    val sweep by motion.animateFloat(
        initialValue = -0.25f,
        targetValue = 1.25f,
        animationSpec = infiniteRepeatable(tween(5200, easing = LinearEasing), RepeatMode.Restart),
        label = "lanSweep",
    )
    val orbit by motion.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(14000, easing = LinearEasing), RepeatMode.Restart),
        label = "lanOrbit",
    )
    val wave by motion.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            tween(if (tvCount > 0) 2600 else 3800, easing = LinearEasing),
            RepeatMode.Restart,
        ),
        label = "lanWave",
    )
    val floatY by motion.animateFloat(
        initialValue = 0f,
        targetValue = -6f,
        animationSpec = infiniteRepeatable(tween(2800, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "lanFloat",
    )

    Box(
        Modifier
            .fillMaxWidth()
            .height(268.dp)
            .clip(RoundedCornerShape(24.dp)),
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val center = Offset(size.width / 2f, iconCenterY.toPx())
            // 1. 跟随主题的舞台底
            drawRect(
                brush = Brush.verticalGradient(listOf(stageTop, stageBottom)),
                size = size,
            )
            // 2. 缓慢漂移的细网格，中心更亮、四周渐隐
            val step = 32.dp.toPx()
            val offset = gridShift.dp.toPx()
            var x = offset % step - step
            while (x < size.width + step) {
                drawLine(gridColor, Offset(x, 0f), Offset(x, size.height), 0.6.dp.toPx())
                x += step
            }
            var y = offset % step - step
            while (y < size.height + step) {
                drawLine(gridColor, Offset(0f, y), Offset(size.width, y), 0.6.dp.toPx())
                y += step
            }
            drawRect(
                brush = Brush.radialGradient(
                    colors = listOf(Color.Transparent, stageBottom.copy(alpha = 0.92f)),
                    center = center,
                    radius = size.width * 0.78f,
                ),
                size = size,
            )
            // 3. 暖光晕：跟随主题强调色，呼吸起伏
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        accent.copy(alpha = haloFirst * glow),
                        gold.copy(alpha = haloSecond * glow),
                        Color.Transparent,
                    ),
                    center = center,
                    radius = 155.dp.toPx() * glow,
                ),
                radius = 155.dp.toPx() * glow,
                center = center,
            )
            // 4. 投射光锥：从电视向下展开，随光晕呼吸
            val coneH = 118.dp.toPx() * glow
            val coneTop = 12.dp.toPx()
            val coneBottom = 76.dp.toPx() * glow
            val cone = Path().apply {
                moveTo(center.x - coneTop, center.y + 18.dp.toPx())
                lineTo(center.x + coneTop, center.y + 18.dp.toPx())
                lineTo(center.x + coneBottom, center.y + coneH)
                lineTo(center.x - coneBottom, center.y + coneH)
                close()
            }
            drawPath(
                path = cone,
                brush = Brush.verticalGradient(
                    colors = listOf(lineAccent.copy(alpha = coneAlpha), Color.Transparent),
                    startY = center.y + 18.dp.toPx(),
                    endY = center.y + coneH,
                ),
            )
            // 5. 多层雷达波纹（三道错相扩散）
            val minR = 30.dp.toPx()
            val maxR = 148.dp.toPx()
            repeat(3) { i ->
                val p = (wave + i / 3f) % 1f
                val r = minR + (maxR - minR) * p
                val fade = 1f - p
                drawCircle(
                    color = waveColor.copy(alpha = waveAlpha * fade * fade),
                    radius = r,
                    center = center,
                    style = Stroke(1.2.dp.toPx()),
                )
            }
            // 6. 扫描光带：一道极淡的柔光自上而下扫过
            val sweepY = sweep * size.height
            drawRect(
                brush = Brush.verticalGradient(
                    colors = listOf(Color.Transparent, sweepColor, Color.Transparent),
                    startY = sweepY - 36.dp.toPx(),
                    endY = sweepY + 36.dp.toPx(),
                ),
                topLeft = Offset(0f, sweepY - 36.dp.toPx()),
                size = Size(size.width, 72.dp.toPx()),
            )
            // 7. 椭圆轨道上的绕行光点 + 渐隐尾迹
            val rad = Math.toRadians(orbit.toDouble())
            val orbitR = 78.dp.toPx()
            repeat(6) { t ->
                val a = rad - t * 0.11
                val pos = Offset(
                    center.x + cos(a).toFloat() * orbitR,
                    center.y + sin(a).toFloat() * orbitR * 0.42f,
                )
                drawCircle(
                    color = waveColor.copy(alpha = orbitAlpha * (1f - t / 6f)),
                    radius = (3.2f - t * 0.38f).dp.toPx(),
                    center = pos,
                )
            }
            // 8. 中心旋转刻度弧
            val ringR = 33.dp.toPx()
            drawArc(
                color = lineAccent.copy(alpha = if (isDark) 0.55f else 0.65f),
                startAngle = orbit - 42f,
                sweepAngle = 84f,
                useCenter = false,
                topLeft = Offset(center.x - ringR, center.y - ringR),
                size = Size(ringR * 2f, ringR * 2f),
                style = Stroke(1.6.dp.toPx(), cap = StrokeCap.Round),
            )
        }

        // 中心电视图标：轻微悬浮 + 玻璃底座
        Box(
            Modifier
                .align(Alignment.TopCenter)
                .padding(top = iconCenterY - 26.dp)
                .graphicsLayer { translationY = floatY }
                .size(52.dp)
                .clip(RoundedCornerShape(17.dp))
                .background(iconBaseBg)
                .border(1.dp, iconBaseBorder, RoundedCornerShape(17.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .padding(1.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(
                        Brush.verticalGradient(
                            listOf(lineAccent.copy(alpha = iconTopTint), Color.Transparent),
                        ),
                    ),
            )
            Icon(
                Icons.Rounded.Tv,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(25.dp),
            )
        }

        // 舞台副标：给舞台一个安静的层次
        Text(
            "LAN · 局域网直连 · 无需账号",
            color = stageSubtle,
            fontSize = 10.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 1.8.sp,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 134.dp),
        )

        // 底部悬浮状态条
        Row(
            Modifier
                .align(Alignment.BottomCenter)
                .padding(horizontal = 14.dp, vertical = 14.dp)
                .fillMaxWidth()
                .height(58.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(barBg)
                .border(1.dp, barBorder, RoundedCornerShape(20.dp))
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LanStageStatusDot(active = true, gold = false)
            Spacer(Modifier.width(11.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    when {
                        !available -> "局域网未开启"
                        tvCount > 0 -> "发现 $tvCount 台电视"
                        scanning -> "正在重新扫描…"
                        else -> "正在发现附近的电视"
                    },
                    color = stageInk,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                )
                Text(
                    when {
                        !available -> "请连接同一 Wi-Fi 并在电视打开「互联」"
                        tvCount > 0 -> "在下方选择电视，点连接开始配对"
                        scanning -> "保持手机与电视在同一 Wi-Fi"
                        else -> message.ifBlank { "保持手机与电视在同一 Wi-Fi" }
                    },
                    color = stageMuted,
                    fontSize = 11.sp,
                    maxLines = 1,
                )
            }
            LanStageScanButton(
                onScan = onScan,
                scanning = scanning,
                background = pillBg,
                border = pillBorder,
                tint = pillInk,
            )
        }
    }
}

/** 状态点：呼吸扩散。 */
@Composable
internal fun LanStageStatusDot(active: Boolean, gold: Boolean) {
    val pulse = rememberInfiniteTransition(label = "lanStatusDot")
    val scale by pulse.animateFloat(
        initialValue = 0.85f,
        targetValue = 2.1f,
        animationSpec = infiniteRepeatable(tween(1800, easing = FastOutSlowInEasing), RepeatMode.Restart),
        label = "lanDotScale",
    )
    val alpha by pulse.animateFloat(
        initialValue = 0.55f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(tween(1800, easing = FastOutSlowInEasing), RepeatMode.Restart),
        label = "lanDotAlpha",
    )
    val isDark = LocalMobilePalette.current.isDark
    val color = when {
        gold -> if (isDark) MobileColors.Gold else MobileColors.Accent
        else -> MobileColors.AccentBright
    }
    Box(contentAlignment = Alignment.Center) {
        if (active) {
            Box(
                Modifier
                    .size(10.dp)
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                    }
                    .clip(CircleShape)
                    .background(color.copy(alpha = alpha * if (isDark) 1f else 0.8f)),
            )
        }
        Box(
            Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(if (active) color else MobileColors.Subtle),
        )
    }
}

/** 扫描按钮：扫描中持续旋转，点击时先平滑转一圈再触发，给「重新扫描」一个明确的手感反馈。 */
@Composable
private fun LanStageScanButton(
    onScan: () -> Unit,
    scanning: Boolean,
    background: Color,
    border: Color,
    tint: Color,
) {
    val rotation = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val spin = rememberInfiniteTransition(label = "lanScanSpin")
    val spinAngle by spin.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Restart),
        label = "lanScanSpinAngle",
    )
    Box(
        Modifier
            .size(36.dp)
            .clip(CircleShape)
            .background(background)
            .border(0.8.dp, border, CircleShape)
            .clickable(enabled = !scanning) {
                scope.launch {
                    rotation.animateTo(rotation.value + 360f, tween(720, easing = FastOutSlowInEasing))
                }
                onScan()
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            Icons.Rounded.Refresh,
            contentDescription = "重新扫描",
            tint = tint,
            modifier = Modifier
                .size(17.dp)
                .rotate(if (scanning) spinAngle else rotation.value),
        )
    }
}

/** 连接前主区：附近的电视（本机地址 / 空态 / 设备卡）+ 手动 IP 折叠 + 反馈条。 */
@Composable
private fun LanPairDeck(
    devices: List<LanProtocol.Device>,
    selfAddress: String,
    selfAvailable: Boolean,
    trustedDevices: List<TrustedTv>,
    ipInput: String,
    onIpChange: (String) -> Unit,
    manualExpanded: Boolean,
    onManualToggle: () -> Unit,
    feedback: String,
    onConnect: (LanProtocol.Device) -> Unit,
    onManualConnect: () -> Unit,
) {
    val ipFocusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    // 展开手动输入后把焦点直接交给 IP 输入框；收起时清除焦点并收键盘，避免焦点停在藏起来的输入框上。
    LaunchedEffect(manualExpanded) {
        if (manualExpanded) {
            delay(100)
            runCatching { ipFocusRequester.requestFocus() }
        } else {
            focusManager.clearFocus()
            keyboardController?.hide()
        }
    }
    Column(
        Modifier
            .fillMaxWidth()
            .mobileCard(20.dp)
            .padding(horizontal = 16.dp, vertical = 16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Tv, null, tint = MobileColors.Accent, modifier = Modifier.size(19.dp))
            Spacer(Modifier.width(8.dp))
            Text("附近的电视", color = MobileColors.Ink, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.weight(1f))
            Text(
                "本机 ${selfAddress.ifBlank { if (selfAvailable) "获取中…" else "未连接局域网" }}",
                color = MobileColors.Subtle,
                fontSize = 11.sp,
                maxLines = 1,
            )
        }
        Spacer(Modifier.height(12.dp))
        LanDeviceRows(devices = devices, trustedDevices = trustedDevices, onConnect = onConnect)

        val manualAngle by animateFloatAsState(
            targetValue = if (manualExpanded) 90f else 0f,
            animationSpec = tween(300, easing = FastOutSlowInEasing),
            label = "lanManualChevron",
        )
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onManualToggle)
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (manualExpanded) "收起手动输入" else "找不到电视？手动输入电视 IP",
                color = MobileColors.Accent,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.weight(1f))
            Icon(
                Icons.Rounded.ChevronRight,
                null,
                tint = MobileColors.Accent,
                modifier = Modifier
                    .size(16.dp)
                    .rotate(manualAngle),
            )
        }
        AnimatedVisibility(
            visible = manualExpanded,
            enter = expandVertically(animationSpec = tween(340, easing = FastOutSlowInEasing)) + fadeIn(tween(220)),
            exit = shrinkVertically(animationSpec = tween(240, easing = FastOutSlowInEasing)) + fadeOut(tween(160)),
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(MobileColors.CanvasDeep)
                    .border(1.dp, MobileColors.Line, RoundedCornerShape(16.dp))
                    .padding(12.dp),
            ) {
                LanManualIpRow(
                    ip = ipInput,
                    onIpChange = onIpChange,
                    feedback = "",
                    onConnect = onManualConnect,
                    fieldModifier = Modifier.focusRequester(ipFocusRequester),
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "只需填电视的 IP（端口默认 ${LanProtocol.DEFAULT_TCP_PORT}）：未配对电视会弹出 6 位配对码，已信任电视直接连接。",
                    color = MobileColors.Muted,
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                )
            }
        }
        AnimatedVisibility(
            visible = feedback.isNotBlank(),
            enter = expandVertically(animationSpec = tween(280, easing = FastOutSlowInEasing)) + fadeIn(tween(200)),
            exit = shrinkVertically(animationSpec = tween(220, easing = FastOutSlowInEasing)) + fadeOut(tween(160)),
        ) {
            Column {
                Spacer(Modifier.height(10.dp))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(MobileColors.SoftAccent)
                        .border(1.dp, MobileColors.AccentBorder, RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(feedback, color = MobileColors.Accent, fontSize = 12.sp, lineHeight = 18.sp)
                }
            }
        }
    }
}
