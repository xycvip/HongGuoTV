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

    /** 实测带宽（bps）→ 清晰度上限；0 表示不限制。 */
    fun capForBandwidth(bandwidthBps: Long): Int = when {
        bandwidthBps <= 0L -> CAP_NONE
        bandwidthBps < BANDWIDTH_360_BPS -> 360
        bandwidthBps < BANDWIDTH_480_BPS -> 480
        bandwidthBps < BANDWIDTH_540_BPS -> 540
        bandwidthBps < BANDWIDTH_720_BPS -> 720
        else -> CAP_NONE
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

    private fun targetFor(bandwidthBps: Long, stalled: Boolean): Int {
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
     * @return 当前生效的清晰度上限（0=不限制）
     */
    fun onTick(
        nowMs: Long,
        bandwidthBps: Long,
        stalled: Boolean,
        paused: Boolean = false,
        freshSample: Boolean = false,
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
        val target = targetFor(bandwidthBps, stalled)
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
            val finalTarget = targetFor(bandwidthBps * UPGRADE_DEN / UPGRADE_NUM, false)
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
