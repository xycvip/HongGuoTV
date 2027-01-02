// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui.player

import com.hongguotv.core.WeakNetworkDetector

/**
 * 切集弱网状态复位：上一集的恢复计时、慢首块证据与重缓冲统计绝不跨集，
 * 但当前已生效的弱网画质上限（weakNetQualityCap）与用户清晰度设置由会话保留，不在此清除。
 *
 * 同一集身份（剧 + 集 + 集号）重复调用时幂等跳过：一次切集可能先后经过外层切剧与内层
 * 预载晋升/已播池回切，不能在同一轮里重复复位。
 */
internal class EpisodeWeakNetResetState(
    private val detector: WeakNetworkDetector,
    private val resetRuntime: () -> Unit,
) {
    /** 最近一次首块准备实测超过阈值的时间点（uptimeMillis）；切集后清零。 */
    @Volatile
    var slowFirstChunkAt: Long = 0L

    private var lastEpisodeKey: String? = null

    fun resetForEpisodeSwitch(seriesId: String, episodeId: String, episodeIndex: Int): Boolean {
        val key = "$seriesId|$episodeId|$episodeIndex"
        if (key == lastEpisodeKey) return false
        lastEpisodeKey = key
        detector.resetRecovery()
        slowFirstChunkAt = 0L
        resetRuntime()
        return true
    }
}
