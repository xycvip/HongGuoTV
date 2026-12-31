// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

/**
 * 弱网自动降清晰度策略（纯函数，便于单测）。
 *
 * 用实测下载带宽映射「清晰度上限」：
 *  - < 0.7 Mbps → 360P
 *  - < 1.3 Mbps → 480P
 *  - < 2.3 Mbps → 540P
 *  - < 4.0 Mbps → 720P
 *  - 其余不限制
 *
 * 正在播放却持续重缓冲时再收紧一档；用户手动固定到更低档时不会反向升档。
 */
object WeakNetworkPolicy {
    /** 0 表示带宽充足，不做限制。 */
    const val CAP_NONE = 0
    const val BANDWIDTH_360_BPS = 700_000L
    const val BANDWIDTH_480_BPS = 1_300_000L
    const val BANDWIDTH_540_BPS = 2_300_000L
    const val BANDWIDTH_720_BPS = 4_000_000L
    /** 慢首块兜底估计：首块准备超时但还没有后续测速样本时按此保守判定（540P 档）。 */
    const val SLOW_CHUNK_FALLBACK_BPS = 1_300_000L
    /** 相对码率判定需要的带宽余量：实测带宽需达到当前流码率的 1.3 倍才算支撑得住。 */
    const val BITRATE_HEADROOM_NUM = 13L
    const val BITRATE_HEADROOM_DEN = 10L

    /** 实测带宽（bps）→ 清晰度上限；0 表示不限制。 */
    fun capForBandwidth(bandwidthBps: Long): Int = when {
        bandwidthBps <= 0L -> CAP_NONE
        bandwidthBps < BANDWIDTH_360_BPS -> 360
        bandwidthBps < BANDWIDTH_480_BPS -> 480
        bandwidthBps < BANDWIDTH_540_BPS -> 540
        bandwidthBps < BANDWIDTH_720_BPS -> 720
        else -> CAP_NONE
    }

    /** 实际短边分辨率 → 清晰度上限；1080 及以上视为不限制。 */
    fun capForShortSide(shortSide: Int): Int = when {
        shortSide <= 0 -> CAP_NONE
        shortSide >= 1080 -> CAP_NONE
        shortSide >= 720 -> 720
        shortSide >= 540 -> 540
        shortSide >= 480 -> 480
        else -> 360
    }

    /** 档位对应的名义短边（用于判断换档是否真的会改变画面分辨率）。 */
    fun nominalShortSide(cap: Int): Int = when (cap) {
        CAP_NONE -> 1080
        else -> cap
    }

    /** 在当前档位基础上再收紧一档（360 已是最低档，不再下降）。 */
    fun tightenCap(cap: Int): Int = when (cap) {
        CAP_NONE -> 720
        720 -> 540
        540 -> 480
        480, 360 -> 360
        else -> 360
    }

    /**
     * 相对码率的清晰度上限：只看「实测带宽能不能撑住当前这条流的码率」，不再拿固定带宽档位判定。
     *
     * 旧实现按绝对阈值（<4Mbps 就判 720）降档，对低码率片源（例如 720P 仅 0.29Mbps）会在
     * 1.5~3.4Mbps 的完全够用带宽下被反复判成弱网，每次降档还要重建流、黑屏 1~2s；
     * 这里改为以当前流的实测码率与分辨率推算可支撑的短边（码率近似与像素数成正比，按面积开方缩放），
     * 带宽 ≥ 码率 × 1.3 时保持当前分辨率，只有确实撑不住时才给出更低的档位。
     *
     * @param bandwidthBps 平滑后的实测带宽
     * @param streamBitrateBps 当前正在播放的流的实测码率；<=0 表示未知，退回旧的绝对阈值
     * @param currentShortSide 当前正在播放的流的短边；<=0 表示未知，退回旧的绝对阈值
     * @param fullQualityBitrateBps 降档前在高清档实测过的码率；>0 时解除限制必须能撑住它
     */
    fun capForStream(
        bandwidthBps: Long,
        streamBitrateBps: Long,
        currentShortSide: Int,
        fullQualityBitrateBps: Long = 0L,
    ): Int {
        if (bandwidthBps <= 0L) return CAP_NONE
        if (streamBitrateBps <= 0L || currentShortSide <= 0) return capForBandwidth(bandwidthBps)
        val need = streamBitrateBps * BITRATE_HEADROOM_NUM / BITRATE_HEADROOM_DEN
        if (need <= 0L) return capForBandwidth(bandwidthBps)
        val ratio = bandwidthBps.toDouble() / need.toDouble()
        val supported = (currentShortSide * kotlin.math.sqrt(ratio)).toInt()
        val cap = capForShortSide(supported)
        // 曾经在高清档实测过码率：解除限制必须撑得住高清档，不能只凭缩放估算跳回最高档。
        if (cap == CAP_NONE && fullQualityBitrateBps > 0L) {
            val fullNeed = fullQualityBitrateBps * BITRATE_HEADROOM_NUM / BITRATE_HEADROOM_DEN
            if (bandwidthBps < fullNeed) return 720
        }
        return cap
    }

    /**
     * 换档是否真的会让画面分辨率下降；不会下降就不值得清空当前流重建。
     *
     * @param observedShortSide 该档位在本剧实测返回过的短边（例如请求 540 实际仍返回 720P），0 表示未知
     */
    fun wouldLowerResolution(currentShortSide: Int, targetCap: Int, observedShortSide: Int = 0): Boolean {
        if (currentShortSide <= 0) return true
        val expected = if (observedShortSide > 0) observedShortSide else nominalShortSide(targetCap)
        return expected < currentShortSide
    }

    /**
     * 播放中持续重缓冲时的上限：在带宽档位基础上再紧一档；
     * 带宽未知（<=0）时直接压到 480P，带宽充足时不因重缓冲单独降档（避免强网 seek 误伤）。
     */
    fun capForStall(bandwidthBps: Long): Int = when (val cap = capForBandwidth(bandwidthBps)) {
        720 -> 540
        540 -> 480
        480 -> 360
        360 -> 360
        else -> if (bandwidthBps <= 0L) 480 else CAP_NONE
    }

    /**
     * 用户基准档位叠加弱网上限后的实际取流档位。
     * 自动（高清优先/兼容）按 1080 上限计算；基准本来就更低时保持用户档位。
     */
    fun effectiveQuality(baseQuality: Int, cap: Int): Int {
        if (cap <= 0) return baseQuality
        val base = when (baseQuality) {
            PlaybackQuality.AUTO_HIGH, PlaybackQuality.AUTO_COMPAT -> 1080
            else -> PlaybackQuality.normalize(baseQuality)
        }
        return if (cap < base) cap else baseQuality
    }

    /** 档位由严到宽的顺序权重：360 < 480 < 540 < 720 < 0（不限制）。 */
    private val TIER_WEIGHT = mapOf(360 to 0, 480 to 1, 540 to 2, 720 to 3, 0 to 4)

    /** newCap 是否比 currentCap 更宽松（升清晰度 / 解除限制）。 */
    fun isLooserCap(newCap: Int, currentCap: Int): Boolean =
        (TIER_WEIGHT[newCap] ?: 4) > (TIER_WEIGHT[currentCap] ?: 4)

    /**
     * 集内是否值得为了弱网档位变化「清空当前流并按原进度重建」：
     * - 升档/放宽（如 360→540/720/不限）：一律不在集内重建。短剧集普遍只有 40~90s，
     *   重建要重新解析 + 清缓冲 + 拉新流（实测 4~13s 黑屏），新上限留给下一集起播直接使用即可；
     * - 已缓冲接近完成（>=95%）：剩余部分本地缓存就够播完，降档重下纯属打断；
     * - 其余（向更严档位降档且未缓冲完）才允许集内重建。
     */
    fun shouldRebuildForCapChange(currentCap: Int, targetCap: Int, bufferedPercent: Int): Boolean {
        if (targetCap == currentCap) return false
        if (isLooserCap(targetCap, currentCap)) return false
        return bufferedPercent < 95
    }
}

/**
 * 弱网档位状态机：负责去抖、分级恢复与回滞，不直接碰播放器。
 *
 *  - 降档：连续 [confirmMs] 命中比当前更严格的目标才生效，避免单次抖动误杀。
 *  - 升档：
 *    - [freshSample] 为 true（拿到新鲜实测带宽样本）时直接升到证据支撑的档位，
 *      但带宽需达到目标门槛的 1.3 倍（升档余量），防止在阈值边缘来回横跳；
 *    - 没有新鲜样本、靠稳定播放推断时按档逐级恢复，一档需连续稳定 [recoverMs]。
 *  - [paused] 为 true（用户暂停）时冻结计时：恢复后接着累计，既不清零也不把暂停时长算进去。
 *  - 升档后短时间内又跌回视为抖动，进入惩罚期不再尝试升档。
 */
class WeakNetworkDetector(
    private val confirmMs: Long = 3_000L,
    /** 无新带宽样本时，每升一档需要的稳定播放时长。 */
    private val recoverMs: Long = 6_000L,
) {
    private companion object {
        const val NONE = Int.MIN_VALUE
        /** 由严到宽的档位表；0 表示不限制（最高）。 */
        val TIERS = intArrayOf(360, 480, 540, 720, 0)
        /** 升档余量 1.3 倍：实测带宽需达到目标档门槛的 130% 才升，避免临界抖动。 */
        const val UPGRADE_NUM = 13L
        const val UPGRADE_DEN = 10L
        /** 升档后这段时间内跌回，记为「刚升就掉」，进入惩罚期。 */
        const val BOUNCE_WINDOW_MS = 15_000L
        const val PUNISH_MS = 20_000L
        /** 两次 tick 间隔超过它视为心跳断档（页面切后台等），不把断档时长当作稳定播放。 */
        const val TICK_GAP_MS = 10_000L
        /** 超过 10Gbps 的样本视为时钟/回环异常，同未知样本处理，避免误判带宽充足。 */
        const val MAX_BANDWIDTH_BPS = 10_000_000_000L
    }

    var currentCap: Int = WeakNetworkPolicy.CAP_NONE
        private set

    private var pendingTarget = NONE
    private var pendingSinceMs = 0L
    private var goodTarget = NONE
    private var goodSinceMs = 0L
    private var lastTickMs = 0L
    private var inPaused = false
    private var pausedAtMs = 0L
    private var lastUpgradeMs = 0L
    private var punishUntilMs = 0L

    fun reset() {
        currentCap = WeakNetworkPolicy.CAP_NONE
        resetRecovery()
        lastTickMs = 0L
        inPaused = false
        lastUpgradeMs = 0L
        punishUntilMs = 0L
    }

    /** 换集时只清上一集累积的恢复/降档确认计时，保留当前档位，让新集重新累计稳定窗口。 */
    fun resetRecovery() {
        clearPending()
        clearGood()
        lastTickMs = 0L
        inPaused = false
    }

    private fun clearPending() {
        pendingTarget = NONE
        pendingSinceMs = 0L
    }

    private fun clearGood() {
        goodTarget = NONE
        goodSinceMs = 0L
    }

    private fun tierRank(cap: Int): Int {
        val i = TIERS.indexOf(cap)
        return if (i >= 0) i else TIERS.lastIndex
    }

    private fun isTighter(a: Int, b: Int): Boolean = tierRank(a) < tierRank(b)

    /** 从 [current] 往上走一档，最多到 [target]；保证结果比 current 更宽松。 */
    private fun nextLooserStep(current: Int, target: Int): Int {
        val cur = tierRank(current)
        val tgt = tierRank(target)
        if (tgt <= cur) return current
        return TIERS[(cur + 1).coerceAtMost(tgt)]
    }

    private fun targetFor(
        bandwidthBps: Long,
        stalled: Boolean,
        streamBitrateBps: Long = 0L,
        currentShortSide: Int = 0,
        fullQualityBitrateBps: Long = 0L,
    ): Int {
        // 有码率与分辨率证据时走相对判定；否则退回旧的绝对带宽阈值。
        if (streamBitrateBps > 0L && currentShortSide > 0) {
            val byStream = WeakNetworkPolicy.capForStream(
                bandwidthBps, streamBitrateBps, currentShortSide, fullQualityBitrateBps,
            )
            if (!stalled) return byStream
            // 带宽相对当前码率仍有余量、判定无需收紧时，重缓冲不是带宽不足造成的，不因重缓冲继续降档。
            val currentTier = WeakNetworkPolicy.capForShortSide(currentShortSide)
            return if (isTighter(byStream, currentTier)) WeakNetworkPolicy.tightenCap(byStream) else byStream
        }
        val byBandwidth = WeakNetworkPolicy.capForBandwidth(bandwidthBps)
        val stallCap = if (stalled) WeakNetworkPolicy.capForStall(bandwidthBps) else WeakNetworkPolicy.CAP_NONE
        return when {
            byBandwidth == WeakNetworkPolicy.CAP_NONE -> stallCap
            stallCap == WeakNetworkPolicy.CAP_NONE -> byBandwidth
            else -> minOf(byBandwidth, stallCap)
        }
    }

    /**
     * @param bandwidthBps 平滑后的实测带宽；<=0 表示暂无新样本（保持当前档位）
     * @param stalled 最近窗口内是否持续重缓冲
     * @param paused 用户已暂停：冻结恢复/降档计时，不推进也不清零
     * @param freshSample bandwidthBps 是否来自新鲜实测样本（可立即支撑升档）
     * @param streamBitrateBps 当前播放流的实测码率；<=0 时退回绝对带宽阈值
     * @param currentShortSide 当前播放流实际短边；<=0 时退回绝对带宽阈值
     * @param fullQualityBitrateBps 降档前高清档实测码率；>0 时解除限制须能撑住它
     * @return 当前生效的清晰度上限（0=不限制）
     */
    fun onTick(
        nowMs: Long,
        bandwidthBps: Long,
        stalled: Boolean,
        paused: Boolean = false,
        freshSample: Boolean = false,
        streamBitrateBps: Long = 0L,
        currentShortSide: Int = 0,
        fullQualityBitrateBps: Long = 0L,
    ): Int {
        if (paused) {
            // 暂停冻结：只记下暂停起点，锚点不动；恢复时统一把锚点后移暂停时长。
            if (!inPaused) {
                inPaused = true
                pausedAtMs = nowMs
            }
            lastTickMs = nowMs
            return currentCap
        }
        if (inPaused) {
            val pausedFor = (nowMs - pausedAtMs).coerceAtLeast(0L)
            if (goodSinceMs > 0L) goodSinceMs += pausedFor
            if (pendingSinceMs > 0L) pendingSinceMs += pausedFor
            inPaused = false
        } else if (lastTickMs > 0L && nowMs - lastTickMs > TICK_GAP_MS) {
            // 心跳断档：缺口里的时间不能当稳定播放，已累计的确认/恢复进度作废。
            clearPending()
            clearGood()
        }
        lastTickMs = nowMs
        if (bandwidthBps <= 0L || bandwidthBps > MAX_BANDWIDTH_BPS) {
            clearPending()
            clearGood()
            return currentCap
        }
        val target = targetFor(
            bandwidthBps, stalled, streamBitrateBps, currentShortSide, fullQualityBitrateBps,
        )
        if (target == currentCap) {
            clearPending()
            clearGood()
            return currentCap
        }
        if (isTighter(target, currentCap)) {
            // 降档：即使有新鲜样本也要连续 confirmMs 确认，避免瞬时抖动误杀。
            clearGood()
            if (pendingTarget != target) {
                pendingTarget = target
                pendingSinceMs = nowMs
                return currentCap
            }
            if (nowMs - pendingSinceMs >= confirmMs) {
                // 刚升上去就跌回：判为抖动，惩罚期内不再尝试升档。
                if (lastUpgradeMs > 0L && nowMs - lastUpgradeMs < BOUNCE_WINDOW_MS) {
                    punishUntilMs = nowMs + PUNISH_MS
                }
                currentCap = target
                clearPending()
            }
            return currentCap
        }
        // ---- 升档 / 恢复 ----
        clearPending()
        if (stalled || nowMs < punishUntilMs) {
            clearGood()
            return currentCap
        }
        if (freshSample) {
            // 硬证据：单次实测样本即可升档，但带 1.3 倍余量，防止阈值边缘反复横跳。
            val finalTarget = targetFor(
                bandwidthBps * UPGRADE_DEN / UPGRADE_NUM,
                false,
                streamBitrateBps,
                currentShortSide,
                fullQualityBitrateBps,
            )
            if (isTighter(finalTarget, currentCap)) {
                clearGood()
                return currentCap
            }
            currentCap = finalTarget
            lastUpgradeMs = nowMs
            clearGood()
            return currentCap
        }
        // 无新鲜样本（稳定播放推断）：逐级恢复，一档需连续稳定 recoverMs。
        val step = nextLooserStep(currentCap, target)
        if (step == currentCap) {
            clearGood()
            return currentCap
        }
        if (goodTarget != step) {
            goodTarget = step
            goodSinceMs = nowMs
            return currentCap
        }
        if (nowMs - goodSinceMs >= recoverMs) {
            currentCap = step
            lastUpgradeMs = nowMs
            clearGood()
        }
        return currentCap
    }
}
