// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui.player

import com.hongguotv.core.WeakNetworkDetector

/**
 * 主播放流慢首块证据的归属：剧 ID、集 ID、集序号与尝试代际缺一不可。
 * 后台预载不持有该凭据，旧集/旧一轮主播放流迟到完成时也会因代际或身份不匹配被拒绝。
 */
internal data class SlowFirstChunkEvidence(
    val seriesId: String,
    val episodeId: String,
    val episodeIndex: Int,
    val token: Long,
)

/**
 * 切集弱网状态复位与慢首块证据归属：上一集的恢复计时、慢首块证据与重缓冲统计绝不跨集，
 * 但当前已生效的弱网画质上限（weakNetQualityCap）与用户清晰度设置由会话保留，不在此清除。
 *
 * 同一集身份（剧 + 集 + 集号）重复调用时幂等跳过：一次切集可能先后经过外层切剧与内层
 * 预载晋升/已播池回切，不能在同一轮里重复复位。
 */
internal class EpisodeWeakNetResetState(
    private val detector: WeakNetworkDetector,
    private val resetRuntime: () -> Unit,
) {
    /** 最近一次当前集主播放流实测到的慢首块时间点（uptimeMillis）；切集后清零。 */
    @Volatile
    var slowFirstChunkAt: Long = 0L

    private val lock = Any()
    private var lastEpisodeKey: String? = null
    private var currentEpisodeKey: String? = null

    /** 主播放证据代际：真正切集或新一轮主播放取流都会递增，旧任务的迟到写入随即失效。 */
    private var primaryToken: Long = 0L

    fun resetForEpisodeSwitch(seriesId: String, episodeId: String, episodeIndex: Int): Boolean {
        val key = episodeIdentityKey(seriesId, episodeId, episodeIndex)
        synchronized(lock) {
            if (key == lastEpisodeKey) return false
            lastEpisodeKey = key
            currentEpisodeKey = key
            primaryToken += 1
            detector.resetRecovery()
            slowFirstChunkAt = 0L
            resetRuntime()
            return true
        }
    }

    /**
     * 主播放取流开始前登记本轮证据归属，返回必须随该路主播放流携带的凭据。
     * 每轮主播放准备都会让上一轮仍在途的主播放流迟到写入失效；不触碰弱网档位与已有证据。
     */
    fun beginPrimaryPlayback(seriesId: String, episodeId: String, episodeIndex: Int): SlowFirstChunkEvidence {
        synchronized(lock) {
            currentEpisodeKey = episodeIdentityKey(seriesId, episodeId, episodeIndex)
            primaryToken += 1
            return SlowFirstChunkEvidence(seriesId, episodeId, episodeIndex, primaryToken)
        }
    }

    /**
     * 只有当前有效的主播放流（代际与当前集身份都匹配）才能写入当前集慢首块证据。
     * 后台预载不携带 [evidence]；旧集/旧一轮主播放流的异步任务迟到调用时 token 已失效，直接忽略。
     */
    fun recordPrimarySlowChunk(evidence: SlowFirstChunkEvidence?, atMs: Long) {
        if (evidence == null) return
        val key = episodeIdentityKey(evidence.seriesId, evidence.episodeId, evidence.episodeIndex)
        synchronized(lock) {
            if (evidence.token != primaryToken) return
            if (currentEpisodeKey != key) return
            slowFirstChunkAt = atMs
        }
    }

    private fun episodeIdentityKey(seriesId: String, episodeId: String, episodeIndex: Int): String =
        "$seriesId|$episodeId|$episodeIndex"
}
