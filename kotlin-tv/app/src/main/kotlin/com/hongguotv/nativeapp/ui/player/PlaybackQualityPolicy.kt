// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui.player

import com.hongguotv.core.WeakNetworkPolicy

/**
 * 播放清晰度策略（纯逻辑，便于单测）。
 *
 * 三种状态相互独立、按固定优先级叠加，任何一处都不得相互污染：
 *  - 用户设定：[userQuality]（library.maxQuality），跨集保留；
 *  - 网络限制：[weakNetCap]（weakNetQualityCap），跨集保留，网络恢复后自动放宽；
 *  - 本集临时降档：[decodeOverride]（qualityOverride），只对当前这一集生效。
 *
 * 当前集实际取流 = 用户设定或本集降档取更低者，再叠加弱网上限取更低者；
 * 下一集/预载的目标档位只跟随用户设定 + 弱网上限，绝不继承上一集的解码/绿屏降档。
 */
internal object PlaybackQualityPolicy {

    /** 当前集实际取流档位（含本集解码/绿屏临时降档与当前弱网上限）。 */
    fun episodeTarget(userQuality: Int, weakNetCap: Int, decodeOverride: Int?): Int =
        WeakNetworkPolicy.effectiveQuality(decodeOverride ?: userQuality, weakNetCap)

    /** 新一集（下一集、邻集预载、切集重新取流）的目标档位：只跟随用户设定与弱网上限。 */
    fun nextEpisodeTarget(userQuality: Int, weakNetCap: Int): Int =
        WeakNetworkPolicy.effectiveQuality(userQuality, weakNetCap)

    /**
     * 预载/缓存流记录的请求档位是否仍符合接管时的目标档位。
     * 离线/合并流记录为 0 表示不限档位，任何目标都可接管。
     */
    fun matches(requestedQuality: Int, targetQuality: Int): Boolean =
        requestedQuality == 0 || requestedQuality == targetQuality
}
