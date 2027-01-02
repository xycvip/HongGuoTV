// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui.player

import com.hongguotv.core.PlaybackQuality
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自动下一集/预载接管时的清晰度档位策略验证。
 *
 * 三种状态相互独立：
 *  - 用户设定（PlaybackQuality，如固定 1080 / 720 / 自动）
 *  - 当前弱网限制（weakNetCap，可跨集保留，网络恢复后释放）
 *  - 上一集解码/绿屏临时降档（decodeOverride，只对当前集生效）
 */
class PlaybackQualityPolicyTest {

    @Test
    fun `上一集解码降到720P下一集恢复当前目标画质`() {
        // 当前集确实按解码降档后的 720 取流
        assertEquals(720, PlaybackQualityPolicy.episodeTarget(PlaybackQuality.AUTO_HIGH, 0, 720))
        // 下一集重新按用户设定 + 当前弱网档位计算，不继承上一集的 720
        val nextTarget = PlaybackQualityPolicy.nextEpisodeTarget(PlaybackQuality.AUTO_HIGH, 0)
        // 自动档恢复为「自动（高清优先）」，等价 1080P 请求，而不是上一集的 720
        assertEquals(PlaybackQuality.AUTO_HIGH, nextTarget)
        assertEquals(1080, PlaybackQualityPolicy.nextEpisodeTarget(1080, 0))
        // 按旧档位准备的队列/邻集预载流不能直接接管，必须按 nextTarget 重新取流
        assertFalse(PlaybackQualityPolicy.matches(720, nextTarget))
        assertFalse(PlaybackQualityPolicy.matches(720, PlaybackQualityPolicy.nextEpisodeTarget(1080, 0)))
        // 同集内重试（如再次解码失败）仍保留本集降档
        assertEquals(720, PlaybackQualityPolicy.episodeTarget(PlaybackQuality.AUTO_HIGH, 0, 720))
    }

    @Test
    fun `上一集因弱网降到720P下一集仍遵守当前弱网限制`() {
        val nextTarget = PlaybackQualityPolicy.nextEpisodeTarget(PlaybackQuality.AUTO_HIGH, 720)
        assertEquals(720, nextTarget)
        // 弱网档位匹配的预载流可以继续接管，不误丢已按当前档位准备好的流
        assertTrue(PlaybackQualityPolicy.matches(720, nextTarget))
        // 本集降档与弱网叠加仍取更低档
        assertEquals(540, PlaybackQualityPolicy.episodeTarget(720, 720, 540))
        assertEquals(720, PlaybackQualityPolicy.episodeTarget(1080, 720, null))
    }

    @Test
    fun `切集过程中网络恢复下一集允许恢复清晰度`() {
        // 预载时网络仍差，请求档位 720
        val preloadedQuality = PlaybackQualityPolicy.nextEpisodeTarget(PlaybackQuality.AUTO_HIGH, 720)
        assertEquals(720, preloadedQuality)
        // 切集前网络恢复，弱网档位释放：目标档位立即恢复到自动高清（等价 1080P）
        val targetAfterRecovery = PlaybackQualityPolicy.nextEpisodeTarget(PlaybackQuality.AUTO_HIGH, 0)
        assertEquals(PlaybackQuality.AUTO_HIGH, targetAfterRecovery)
        assertEquals(1080, PlaybackQualityPolicy.nextEpisodeTarget(1080, 0))
        // 旧 720 预载不能接管，应按恢复后的目标档位重新取流
        assertFalse(PlaybackQualityPolicy.matches(preloadedQuality, targetAfterRecovery))
        // 若网络仍受限，则继续遵守当前弱网限制
        assertFalse(PlaybackQualityPolicy.matches(1080, PlaybackQualityPolicy.nextEpisodeTarget(PlaybackQuality.AUTO_HIGH, 720)))
    }

    @Test
    fun `用户手动选择清晰度后切集不被自动策略覆盖`() {
        // 固定 1080P：当前集可临时降档到 720，但下一集仍按用户选择的 1080 请求
        assertEquals(720, PlaybackQualityPolicy.episodeTarget(1080, 0, 720))
        assertEquals(1080, PlaybackQualityPolicy.nextEpisodeTarget(1080, 0))
        // 固定 720P：下一集保持 720，不会被强行拉回 1080
        assertEquals(720, PlaybackQualityPolicy.nextEpisodeTarget(720, 0))
        assertEquals(720, PlaybackQualityPolicy.episodeTarget(720, 0, null))
        // 用户选了低于弱网上限的档位时，保持用户档位不被提高
        assertEquals(480, PlaybackQualityPolicy.nextEpisodeTarget(480, 720))
    }

    @Test
    fun `队列预载档位不匹配时按当前目标档位重新取流`() {
        // 队列预载 720，但当前目标已恢复 1080：不匹配 → 需要重取 1080
        val target = PlaybackQualityPolicy.nextEpisodeTarget(PlaybackQuality.AUTO_HIGH, 0)
        assertFalse(PlaybackQualityPolicy.matches(720, target))
        assertEquals(1080, PlaybackQualityPolicy.nextEpisodeTarget(1080, 0))
        assertFalse(PlaybackQualityPolicy.matches(720, PlaybackQualityPolicy.nextEpisodeTarget(1080, 0)))
        // 队列预载 1080，但当前弱网限制到 720：不匹配 → 需要重取 720
        val weakTarget = PlaybackQualityPolicy.nextEpisodeTarget(PlaybackQuality.AUTO_HIGH, 720)
        assertFalse(PlaybackQualityPolicy.matches(1080, weakTarget))
        assertEquals(720, weakTarget)
        // 档位一致才允许接管；离线/合并流（记录 0）不限档位
        assertTrue(PlaybackQualityPolicy.matches(1080, 1080))
        assertTrue(PlaybackQualityPolicy.matches(0, 1080))
        assertTrue(PlaybackQualityPolicy.matches(0, 0))
        assertTrue(PlaybackQualityPolicy.matches(0, 720))
    }
}
