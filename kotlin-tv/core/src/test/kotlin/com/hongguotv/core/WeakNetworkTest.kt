package com.hongguotv.core

import org.junit.Assert.assertEquals
import org.junit.Test

class WeakNetworkTest {
    @Test fun `bandwidth tiers map to specific quality caps`() {
        assertEquals(360, WeakNetworkPolicy.capForBandwidth(200_000))
        assertEquals(360, WeakNetworkPolicy.capForBandwidth(699_999))
        assertEquals(480, WeakNetworkPolicy.capForBandwidth(700_000))
        assertEquals(480, WeakNetworkPolicy.capForBandwidth(1_299_999))
        assertEquals(540, WeakNetworkPolicy.capForBandwidth(1_300_000))
        assertEquals(540, WeakNetworkPolicy.capForBandwidth(2_299_999))
        assertEquals(720, WeakNetworkPolicy.capForBandwidth(2_300_000))
        assertEquals(720, WeakNetworkPolicy.capForBandwidth(3_999_999))
        assertEquals(0, WeakNetworkPolicy.capForBandwidth(4_000_000))
        assertEquals(0, WeakNetworkPolicy.capForBandwidth(0))
        assertEquals(0, WeakNetworkPolicy.capForBandwidth(-1))
    }

    @Test fun `stalls tighten one extra tier only when bandwidth is limited`() {
        assertEquals(540, WeakNetworkPolicy.capForStall(3_000_000))
        assertEquals(480, WeakNetworkPolicy.capForStall(1_800_000))
        assertEquals(360, WeakNetworkPolicy.capForStall(1_000_000))
        assertEquals(360, WeakNetworkPolicy.capForStall(400_000))
        assertEquals(0, WeakNetworkPolicy.capForStall(8_000_000))
        assertEquals(480, WeakNetworkPolicy.capForStall(0))
    }

    @Test fun `effective quality combines user baseline with weak cap`() {
        assertEquals(PlaybackQuality.AUTO_HIGH, WeakNetworkPolicy.effectiveQuality(PlaybackQuality.AUTO_HIGH, 0))
        assertEquals(360, WeakNetworkPolicy.effectiveQuality(360, 0))
        assertEquals(720, WeakNetworkPolicy.effectiveQuality(PlaybackQuality.AUTO_HIGH, 720))
        assertEquals(540, WeakNetworkPolicy.effectiveQuality(PlaybackQuality.AUTO_COMPAT, 540))
        assertEquals(480, WeakNetworkPolicy.effectiveQuality(1080, 480))
        // 用户本来就更低时绝不上调
        assertEquals(360, WeakNetworkPolicy.effectiveQuality(360, 720))
        assertEquals(480, WeakNetworkPolicy.effectiveQuality(480, 540))
    }

    @Test fun `detector requires sustained weak samples before downgrading`() {
        val d = WeakNetworkDetector(confirmMs = 1_000L, recoverMs = 10_000L)
        assertEquals(0, d.onTick(1_000L, 2_000_000L, false))
        assertEquals(0, d.onTick(1_500L, 2_000_000L, false))
        assertEquals(0, d.onTick(1_999L, 2_000_000L, false))
        assertEquals(540, d.onTick(2_000L, 2_000_000L, false))
    }

    @Test fun `transient dip then recovery keeps quality`() {
        val d = WeakNetworkDetector(confirmMs = 1_000L, recoverMs = 10_000L)
        assertEquals(0, d.onTick(1_000L, 1_000_000L, false))
        assertEquals(0, d.onTick(1_500L, 8_000_000L, false))
        assertEquals(0, d.onTick(2_000L, 8_000_000L, false))
        assertEquals(0, d.onTick(3_000L, 8_000_000L, false))
    }

    @Test fun `worsening tier confirms quickly`() {
        val d = WeakNetworkDetector(confirmMs = 1_000L, recoverMs = 10_000L)
        assertEquals(0, d.onTick(0L, 3_000_000L, false))
        assertEquals(720, d.onTick(1_000L, 3_000_000L, false))
        // 进一步恶化到 480 档需要重新确认
        assertEquals(720, d.onTick(2_000L, 1_000_000L, false))
        assertEquals(720, d.onTick(2_500L, 1_000_000L, false))
        assertEquals(480, d.onTick(3_000L, 1_000_000L, false))
    }

    @Test fun `recovery without fresh samples climbs one tier at a time`() {
        val d = WeakNetworkDetector(confirmMs = 1_000L, recoverMs = 10_000L)
        assertEquals(0, d.onTick(0L, 1_000_000L, false))
        assertEquals(480, d.onTick(1_000L, 1_000_000L, false))
        // 无新鲜样本：一档 10s 稳定，先 540，再 720，再解除
        assertEquals(480, d.onTick(2_000L, 9_000_000L, false))
        assertEquals(480, d.onTick(11_999L, 9_000_000L, false))
        assertEquals(540, d.onTick(12_000L, 9_000_000L, false))
        assertEquals(540, d.onTick(21_999L, 9_000_000L, false))
        assertEquals(720, d.onTick(31_999L, 9_000_000L, false))
        assertEquals(720, d.onTick(32_000L, 9_000_000L, false))
        assertEquals(0, d.onTick(42_000L, 9_000_000L, false))
    }

    @Test fun `fresh sample upgrades immediately but keeps headroom`() {
        val d = WeakNetworkDetector(confirmMs = 1_000L, recoverMs = 10_000L)
        assertEquals(0, d.onTick(0L, 1_000_000L, false))
        assertEquals(480, d.onTick(1_000L, 1_000_000L, false))
        // 新鲜样本 4.2Mbps：扣掉 30% 余量后约 3.2Mbps → 只升到 720，不会直接跳最高
        assertEquals(720, d.onTick(1_500L, 4_200_000L, false, freshSample = true))
        // 新鲜样本 9Mbps：扣余量后仍 > 4Mbps → 直接解除限制
        assertEquals(0, d.onTick(2_000L, 9_000_000L, false, freshSample = true))
    }

    @Test fun `severe stalls lower tier when bandwidth evidence is weak`() {
        val d = WeakNetworkDetector(confirmMs = 1_000L, recoverMs = 10_000L)
        assertEquals(0, d.onTick(0L, 3_000_000L, true))
        assertEquals(540, d.onTick(1_000L, 3_000_000L, true))
    }

    @Test fun `unknown bandwidth holds current decision`() {
        val d = WeakNetworkDetector(confirmMs = 1_000L, recoverMs = 10_000L)
        assertEquals(0, d.onTick(0L, 1_000_000L, false))
        assertEquals(480, d.onTick(1_000L, 1_000_000L, false))
        // 没有新样本时不允许凭陈旧/未知值释放或继续降档
        assertEquals(480, d.onTick(50_000L, 0L, true))
        assertEquals(480, d.onTick(80_000L, 0L, false))
    }

    @Test fun `paused playback freezes recovery countdown`() {
        val d = WeakNetworkDetector(confirmMs = 1_000L, recoverMs = 6_000L)
        assertEquals(0, d.onTick(0L, 2_000_000L, false))
        assertEquals(540, d.onTick(1_000L, 2_000_000L, false))
        // 稳定播放 3 秒
        assertEquals(540, d.onTick(2_000L, 9_000_000L, false))
        assertEquals(540, d.onTick(5_000L, 9_000_000L, false))
        // 暂停 30 秒：计时冻结，不清零也不推进
        assertEquals(540, d.onTick(6_000L, 0L, false, paused = true))
        assertEquals(540, d.onTick(36_000L, 0L, false, paused = true))
        // 恢复播放：已累计的稳定时长还在，再跑约 3 秒就够 6 秒升一档
        assertEquals(540, d.onTick(36_400L, 9_000_000L, false))
        assertEquals(540, d.onTick(38_300L, 9_000_000L, false))
        assertEquals(720, d.onTick(38_500L, 9_000_000L, false))
    }

    @Test fun `bounce after upgrade pauses further upgrades`() {
        val d = WeakNetworkDetector(confirmMs = 1_000L, recoverMs = 6_000L)
        assertEquals(0, d.onTick(0L, 2_000_000L, false))
        assertEquals(540, d.onTick(1_000L, 2_000_000L, false))
        // 新鲜样本升到 720
        assertEquals(720, d.onTick(2_000L, 5_000_000L, false, freshSample = true))
        // 很快又跌回 540：进入惩罚期
        assertEquals(720, d.onTick(3_000L, 2_000_000L, false))
        assertEquals(540, d.onTick(4_000L, 2_000_000L, false))
        // 惩罚期内即使带宽充足、稳定超过恢复窗口也不升档
        assertEquals(540, d.onTick(5_000L, 9_000_000L, false))
        assertEquals(540, d.onTick(15_000L, 9_000_000L, false))
        assertEquals(540, d.onTick(23_999L, 9_000_000L, false))
        // 惩罚期结束后恢复分级升档
        assertEquals(540, d.onTick(30_000L, 9_000_000L, false))
        assertEquals(720, d.onTick(36_000L, 9_000_000L, false))
    }

    @Test fun `reset recovery keeps current cap and restarts stable window`() {
        val d = WeakNetworkDetector(confirmMs = 1_000L, recoverMs = 10_000L)
        assertEquals(0, d.onTick(0L, 2_000_000L, false))
        assertEquals(540, d.onTick(1_000L, 2_000_000L, false))
        // 上一集已累计 5s 恢复计时，换集后作废但档位保留
        assertEquals(540, d.onTick(2_000L, 9_000_000L, false))
        d.resetRecovery()
        assertEquals(540, d.onTick(7_000L, 9_000_000L, false))
        assertEquals(540, d.onTick(16_999L, 9_000_000L, false))
        assertEquals(720, d.onTick(17_000L, 9_000_000L, false))
    }

    @Test fun `默认降档确认需要三秒以滤除瞬时带宽争抢`() {
        val d = WeakNetworkDetector()
        assertEquals(0, d.onTick(0L, 2_000_000L, false))
        // 邻集预载造成的 2s 低谷不足以降档
        assertEquals(0, d.onTick(1_000L, 2_000_000L, false))
        assertEquals(0, d.onTick(2_999L, 2_000_000L, false))
        // 持续 3s 才确认
        assertEquals(540, d.onTick(3_000L, 2_000_000L, false))
    }

    @Test fun `误判降档后充足带宽证据可一次解除限制`() {
        val d = WeakNetworkDetector(confirmMs = 1_000L)
        assertEquals(0, d.onTick(0L, 2_000_000L, false))
        assertEquals(540, d.onTick(1_000L, 2_000_000L, false))
        // 带宽回到 5.6Mbps（等价于高于 4M 阈值的门控证据），新鲜样本直接解除到不限档
        assertEquals(0, d.onTick(4_000L, 5_600_000L, false, freshSample = true))
    }

    @Test fun `异常超大带宽样本按无效处理不触发误升档`() {
        val d = WeakNetworkDetector(confirmMs = 1_000L)
        assertEquals(0, d.onTick(0L, 2_000_000L, false))
        assertEquals(540, d.onTick(1_000L, 2_000_000L, false))
        // 时钟回拨/本地回环会产生 Tbps 级异常样本：不能当成「带宽充足」立即解除降档
        assertEquals(540, d.onTick(4_000L, 20_000_000_000L, false, freshSample = true))
        // 恢复正常样本后仍可正常升级（带 1.3 倍余量后仍高于 4Mbps 阈值，直接解除限制）
        assertEquals(0, d.onTick(10_000L, 9_000_000L, false, freshSample = true))
    }

    @Test fun `弱网抖动与异常样本压力下档位合法且可恢复`() {
        val d = WeakNetworkDetector()
        val validTiers = setOf(0, 360, 480, 540, 720)
        var now = 0L
        // 100 轮弱网/抖动/异常值交替，每轮 1.5s，验证决策始终落在合法档位且不抛异常。
        repeat(100) { cycle ->
            repeat(3) {
                now += 500
                val bandwidth = when (cycle % 7) {
                    0 -> 0L
                    1 -> -1L
                    2 -> 20_000_000_000L
                    3 -> 500_000L
                    else -> 1_500_000L
                }
                val cap = d.onTick(now, bandwidth, stalled = cycle % 3 == 0, freshSample = cycle % 5 == 0)
                assert(cap in validTiers) { "第 $cycle 轮产生非法档位 $cap" }
            }
            // 每 10 轮给一段 3 秒好样本（带新鲜证据），避免长期弱网状态一直保持。
            if (cycle % 10 == 9) {
                repeat(3) {
                    now += 1_000
                    val cap = d.onTick(now, 9_000_000L, false, freshSample = true)
                    assert(cap in validTiers) { "恢复阶段产生非法档位 $cap" }
                }
            }
        }
        // 最终持续稳定强网 60 秒后必须完全解除降档。
        var finalCap = -1
        repeat(60) {
            now += 1_000
            finalCap = d.onTick(now, 9_000_000L, false, freshSample = true)
        }
        assertEquals("持续强网稳定后应恢复不限档", 0, finalCap)
    }
}
