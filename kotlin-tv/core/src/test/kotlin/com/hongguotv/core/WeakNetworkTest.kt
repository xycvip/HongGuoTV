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

    @Test fun `仅有低带宽样本不会降档-降档必须由真实重缓冲触发`() {
        val d = WeakNetworkDetector(confirmMs = 1_000L, recoverMs = 10_000L)
        // 没有重缓冲：带宽再低持续再久也不收紧档位
        assertEquals(0, d.onTick(1_000L, 2_000_000L, false))
        assertEquals(0, d.onTick(1_500L, 2_000_000L, false))
        assertEquals(0, d.onTick(10_000L, 2_000_000L, false))
        assertEquals(0, d.onTick(30_000L, 500_000L, false))
        // 真实重缓冲出现后，才按带宽证据走 3s 确认降档
        assertEquals(0, d.onTick(40_000L, 2_000_000L, true))
        assertEquals(0, d.onTick(40_500L, 2_000_000L, true))
        assertEquals(480, d.onTick(41_000L, 2_000_000L, true))
    }

    @Test fun `transient dip then recovery keeps quality`() {
        val d = WeakNetworkDetector(confirmMs = 1_000L, recoverMs = 10_000L)
        assertEquals(0, d.onTick(1_000L, 1_000_000L, false))
        assertEquals(0, d.onTick(1_500L, 8_000_000L, false))
        assertEquals(0, d.onTick(2_000L, 8_000_000L, false))
        assertEquals(0, d.onTick(3_000L, 8_000_000L, false))
    }

    @Test fun `重缓冲确认后按带宽证据分档收紧`() {
        val d = WeakNetworkDetector(confirmMs = 1_000L, recoverMs = 10_000L)
        assertEquals(0, d.onTick(0L, 3_000_000L, true))
        assertEquals(540, d.onTick(1_000L, 3_000_000L, true))
        // 进一步恶化到 360 档需要重新确认
        assertEquals(540, d.onTick(2_000L, 1_000_000L, true))
        assertEquals(540, d.onTick(2_500L, 1_000_000L, true))
        assertEquals(360, d.onTick(3_000L, 1_000_000L, true))
    }

    @Test fun `recovery without fresh samples climbs one tier at a time`() {
        val d = WeakNetworkDetector(confirmMs = 1_000L, recoverMs = 10_000L)
        assertEquals(0, d.onTick(0L, 1_000_000L, true))
        assertEquals(360, d.onTick(1_000L, 1_000_000L, true))
        // 无新鲜样本：一档 10s 稳定，先 480，再 540，再 720，再解除
        assertEquals(360, d.onTick(2_000L, 9_000_000L, false))
        assertEquals(360, d.onTick(11_999L, 9_000_000L, false))
        assertEquals(480, d.onTick(12_000L, 9_000_000L, false))
        assertEquals(480, d.onTick(12_001L, 9_000_000L, false))
        assertEquals(480, d.onTick(22_000L, 9_000_000L, false))
        assertEquals(540, d.onTick(22_001L, 9_000_000L, false))
        assertEquals(540, d.onTick(22_002L, 9_000_000L, false))
        assertEquals(540, d.onTick(32_001L, 9_000_000L, false))
        assertEquals(720, d.onTick(32_002L, 9_000_000L, false))
        assertEquals(720, d.onTick(32_003L, 9_000_000L, false))
        assertEquals(720, d.onTick(42_002L, 9_000_000L, false))
        assertEquals(0, d.onTick(42_003L, 9_000_000L, false))
    }

    @Test fun `fresh sample upgrades immediately but keeps headroom`() {
        val d = WeakNetworkDetector(confirmMs = 1_000L, recoverMs = 10_000L)
        assertEquals(0, d.onTick(0L, 1_200_000L, true))
        assertEquals(360, d.onTick(1_000L, 1_200_000L, true))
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

    @Test fun `不清楚带宽时不凭陈旧样本动作-重缓冲无样本只保守收紧一档`() {
        val d = WeakNetworkDetector(confirmMs = 1_000L, recoverMs = 10_000L)
        // 没有测速样本、未重缓冲：保持不限档
        assertEquals(0, d.onTick(0L, 0L, false))
        // 持续重缓冲但无测速样本可验证：保守在当前画面上收紧一档 → 720
        assertEquals(0, d.onTick(1_000L, 0L, true))
        assertEquals(0, d.onTick(1_500L, 0L, true))
        assertEquals(720, d.onTick(2_000L, 0L, true))
        // 继续重缓冲无样本：逐档收紧 720 → 540 → 480，不会产生非法档位
        assertEquals(720, d.onTick(3_000L, 0L, true))
        assertEquals(720, d.onTick(3_500L, 0L, true))
        assertEquals(540, d.onTick(4_000L, 0L, true))
        assertEquals(540, d.onTick(5_000L, 0L, true))
        assertEquals(540, d.onTick(5_500L, 0L, true))
        assertEquals(480, d.onTick(6_000L, 0L, true))
        // 恢复稳定且无重缓冲：档位保持，不凭陈旧值升档
        assertEquals(480, d.onTick(7_000L, 0L, false))
    }

    @Test fun `paused playback freezes recovery countdown`() {
        val d = WeakNetworkDetector(confirmMs = 1_000L, recoverMs = 6_000L)
        assertEquals(0, d.onTick(0L, 2_500_000L, true, streamBitrateBps = 3_000_000, currentShortSide = 720))
        assertEquals(540, d.onTick(1_000L, 2_500_000L, true, streamBitrateBps = 3_000_000, currentShortSide = 720))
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
        assertEquals(0, d.onTick(0L, 2_500_000L, true, streamBitrateBps = 3_000_000, currentShortSide = 720))
        assertEquals(540, d.onTick(1_000L, 2_500_000L, true, streamBitrateBps = 3_000_000, currentShortSide = 720))
        // 新鲜样本升到 720
        assertEquals(720, d.onTick(2_000L, 5_000_000L, false, freshSample = true))
        // 很快又因重缓冲跌回 540：进入惩罚期
        assertEquals(720, d.onTick(3_000L, 2_500_000L, true, streamBitrateBps = 3_000_000, currentShortSide = 720))
        assertEquals(540, d.onTick(4_000L, 2_500_000L, true, streamBitrateBps = 3_000_000, currentShortSide = 720))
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
        assertEquals(0, d.onTick(0L, 2_500_000L, true, streamBitrateBps = 3_000_000, currentShortSide = 720))
        assertEquals(540, d.onTick(1_000L, 2_500_000L, true, streamBitrateBps = 3_000_000, currentShortSide = 720))
        // 上一集已累计 5s 恢复计时，换集后作废但档位保留
        assertEquals(540, d.onTick(2_000L, 9_000_000L, false))
        d.resetRecovery()
        assertEquals(540, d.onTick(7_000L, 9_000_000L, false))
        assertEquals(540, d.onTick(16_999L, 9_000_000L, false))
        assertEquals(720, d.onTick(17_000L, 9_000_000L, false))
    }

    @Test fun `默认降档需同时满足真实重缓冲与三秒确认`() {
        val d = WeakNetworkDetector()
        // 仅带宽低谷、没有真实重缓冲：持续 10 秒也不降档
        assertEquals(0, d.onTick(0L, 3_000_000L, false))
        assertEquals(0, d.onTick(1_000L, 3_000_000L, false))
        assertEquals(0, d.onTick(10_000L, 3_000_000L, false))
        // 重缓冲出现：2s 低谷不足以降档
        assertEquals(0, d.onTick(11_000L, 3_000_000L, true))
        assertEquals(0, d.onTick(12_000L, 3_000_000L, true))
        assertEquals(0, d.onTick(13_999L, 3_000_000L, true))
        // 持续 3s 才确认
        assertEquals(540, d.onTick(14_000L, 3_000_000L, true))
    }

    @Test fun `集内自动升档与接近缓冲完成时不触发重建`() {
        assertEquals(false, WeakNetworkPolicy.shouldRebuildForCapChange(360, 480, 40))
        assertEquals(false, WeakNetworkPolicy.shouldRebuildForCapChange(360, 540, 40))
        assertEquals(false, WeakNetworkPolicy.shouldRebuildForCapChange(360, WeakNetworkPolicy.CAP_NONE, 40))
        assertEquals(true, WeakNetworkPolicy.shouldRebuildForCapChange(540, 360, 40))
        assertEquals(true, WeakNetworkPolicy.shouldRebuildForCapChange(WeakNetworkPolicy.CAP_NONE, 360, 0))
        assertEquals(false, WeakNetworkPolicy.shouldRebuildForCapChange(540, 360, 95))
        assertEquals(false, WeakNetworkPolicy.shouldRebuildForCapChange(540, 360, 100))
        assertEquals(false, WeakNetworkPolicy.shouldRebuildForCapChange(360, 360, 20))
    }

    @Test fun `isLooserCap 区分升档与降档方向`() {
        assertEquals(true, WeakNetworkPolicy.isLooserCap(540, 480))
        assertEquals(true, WeakNetworkPolicy.isLooserCap(0, 720))
        assertEquals(false, WeakNetworkPolicy.isLooserCap(480, 540))
        assertEquals(false, WeakNetworkPolicy.isLooserCap(360, 480))
        assertEquals(false, WeakNetworkPolicy.isLooserCap(480, 480))
    }

    @Test fun `日志复现-2950kbps 真实样本在低档下只升一档到 540 而非直跳 1080P`() {
        val d = WeakNetworkDetector(confirmMs = 1_000L)
        // 1.2Mbps 且真实重缓冲 → 验证为带宽不足，降到 360P
        assertEquals(0, d.onTick(0L, 1_200_000L, true))
        assertEquals(360, d.onTick(1_000L, 1_200_000L, true))
        // 真实 2.95Mbps 样本（日志 14:11:23 原值）：不伪造 5.6Mbps 时应只放宽到 540，而非直接解除到 1080P
        assertEquals(540, d.onTick(21_000L, 2_950_192L, false, freshSample = true))
        // 处于缓冲（stalled=true）时，即使测到高带宽也不得升档
        assertEquals(540, d.onTick(30_000L, 9_000_000L, true, freshSample = true))
    }

    @Test fun `误判降档后充足带宽证据可一次解除限制`() {
        val d = WeakNetworkDetector(confirmMs = 1_000L)
        assertEquals(0, d.onTick(0L, 2_500_000L, true, streamBitrateBps = 3_000_000, currentShortSide = 720))
        assertEquals(540, d.onTick(1_000L, 2_500_000L, true, streamBitrateBps = 3_000_000, currentShortSide = 720))
        // 带宽回到 5.6Mbps（等价于高于 4M 阈值的门控证据），新鲜样本直接解除到不限档
        assertEquals(0, d.onTick(4_000L, 5_600_000L, false, freshSample = true))
    }

    @Test fun `异常超大带宽样本按无效处理不触发误升档`() {
        val d = WeakNetworkDetector(confirmMs = 1_000L)
        assertEquals(0, d.onTick(0L, 2_500_000L, true, streamBitrateBps = 3_000_000, currentShortSide = 720))
        assertEquals(540, d.onTick(1_000L, 2_500_000L, true, streamBitrateBps = 3_000_000, currentShortSide = 720))
        // 时钟回拨/本地回环会产生 Tbps 级异常样本：不能当成「带宽充足」立即解除降档
        assertEquals(540, d.onTick(4_000L, 20_000_000_000L, false, freshSample = true))
        // 恢复正常样本后仍可正常升级（带 1.3 倍余量后仍高于 4Mbps 阈值，直接解除限制）
        assertEquals(0, d.onTick(10_000L, 9_000_000L, false, freshSample = true))
    }

    @Test fun `相对码率判定-低码率片源在充足带宽下不降档`() {
        // 日志实测：720x1280 / 294kbps，带宽 1.5~3.4Mbps 却被旧绝对阈值反复判成弱网
        assertEquals(0, WeakNetworkPolicy.capForStream(1_490_000, 294_000, 720))
        assertEquals(0, WeakNetworkPolicy.capForStream(3_420_000, 294_000, 720))
        // 720P 但码率真的很高（6Mbps），3Mbps 带宽撑不住 → 按面积估算落到 360 档
        assertEquals(360, WeakNetworkPolicy.capForStream(3_000_000, 6_000_000, 720))
        // 1080P 6Mbps，2Mbps 带宽 → 540 档
        assertEquals(540, WeakNetworkPolicy.capForStream(2_000_000, 6_000_000, 1080))
        // 码率或分辨率未知时退回旧的绝对阈值
        assertEquals(540, WeakNetworkPolicy.capForStream(2_000_000, 0, 720))
        assertEquals(540, WeakNetworkPolicy.capForStream(2_000_000, 294_000, 0))
    }

    @Test fun `相对码率判定-解除限制必须撑得住降档前的高清码率`() {
        // 当前 540 流 0.8Mbps，带宽 6Mbps 按缩放估算足以到最高档，但降档前 1080 实测 6Mbps 撑不住
        assertEquals(720, WeakNetworkPolicy.capForStream(6_000_000, 800_000, 540, fullQualityBitrateBps = 6_000_000))
        // 带宽 9Mbps 撑得住 6Mbps × 1.3 → 解除限制
        assertEquals(0, WeakNetworkPolicy.capForStream(9_000_000, 800_000, 540, fullQualityBitrateBps = 6_000_000))
    }

    @Test fun `档位收紧急陡峭时按面积估算直落到可支撑档位`() {
        // 1080P 6Mbps，带宽 0.8Mbps：一次落到底，不逐档试探重建
        assertEquals(360, WeakNetworkPolicy.capForStream(800_000, 6_000_000, 1080))
        // tightenCap 只降一档，360 不再下降
        assertEquals(720, WeakNetworkPolicy.tightenCap(0))
        assertEquals(540, WeakNetworkPolicy.tightenCap(720))
        assertEquals(360, WeakNetworkPolicy.tightenCap(360))
    }

    @Test fun `换档不会降低真实分辨率时不值得重建`() {
        // 自动→720 而当前本来就是 720
        assertEquals(false, WeakNetworkPolicy.wouldLowerResolution(720, 720))
        // 720 → CAP_NONE（放宽）不会降低分辨率
        assertEquals(false, WeakNetworkPolicy.wouldLowerResolution(720, 0))
        // 请求 540 实测返回 720P：同分辨率，不重建
        assertEquals(false, WeakNetworkPolicy.wouldLowerResolution(720, 540, observedShortSide = 720))
        // 没有实测记录时，720 → 540 视为会降低分辨率，允许重建一次去确认
        assertEquals(true, WeakNetworkPolicy.wouldLowerResolution(720, 540))
        // 当前分辨率未知：保守按会降低处理
        assertEquals(true, WeakNetworkPolicy.wouldLowerResolution(0, 540))
    }

    @Test fun `检测器使用相对码率后低码率流不再被误降档`() {
        val d = WeakNetworkDetector(confirmMs = 1_000L)
        // 720P / 294kbps，带宽 1.5Mbps 持续 10 秒：始终不降档
        assertEquals(0, d.onTick(0L, 1_500_000L, false, streamBitrateBps = 294_000, currentShortSide = 720))
        assertEquals(0, d.onTick(1_000L, 1_500_000L, false, streamBitrateBps = 294_000, currentShortSide = 720))
        assertEquals(0, d.onTick(10_000L, 1_490_000L, false, streamBitrateBps = 294_000, currentShortSide = 720))
        // 即使处于缓冲，带宽相对码率仍充足也不继续降档
        assertEquals(0, d.onTick(11_000L, 1_500_000L, true, streamBitrateBps = 294_000, currentShortSide = 720))
    }

    @Test fun `检测器使用相对码率后真正撑不住才降档`() {
        val d = WeakNetworkDetector(confirmMs = 1_000L)
        // 1080P / 6Mbps，带宽 2Mbps：先没有重缓冲不降档；真实重缓冲后才按带宽证据降档
        assertEquals(0, d.onTick(0L, 2_000_000L, false, streamBitrateBps = 6_000_000, currentShortSide = 1080))
        assertEquals(0, d.onTick(500L, 2_000_000L, false, streamBitrateBps = 6_000_000, currentShortSide = 1080))
        assertEquals(0, d.onTick(1_000L, 2_000_000L, true, streamBitrateBps = 6_000_000, currentShortSide = 1080))
        assertEquals(540, d.onTick(2_000L, 2_000_000L, true, streamBitrateBps = 6_000_000, currentShortSide = 1080))
        // 真实重缓冲但带宽撑得住当前码率：测速只做验证，不降档
        val g = WeakNetworkDetector(confirmMs = 1_000L)
        assertEquals(0, g.onTick(0L, 1_500_000L, true, streamBitrateBps = 294_000, currentShortSide = 720))
        assertEquals(0, g.onTick(5_000L, 1_500_000L, true, streamBitrateBps = 294_000, currentShortSide = 720))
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

    @Test fun `弱网档位收敛邻集预载并发但预载档位只跟随已生效弱网档位`() {
        // 并发：未降档 0（不按弱网收敛），720 档 2 路，≤540 档 1 路
        assertEquals(0, WeakNetworkPolicy.auxPreloadSlotLimit(0))
        assertEquals(2, WeakNetworkPolicy.auxPreloadSlotLimit(720))
        assertEquals(1, WeakNetworkPolicy.auxPreloadSlotLimit(540))
        assertEquals(1, WeakNetworkPolicy.auxPreloadSlotLimit(480))
        assertEquals(1, WeakNetworkPolicy.auxPreloadSlotLimit(360))

        // 预载档位上限：只跟随已生效弱网档位；瞬时受限/刚重缓冲不再把预载压到 720，
        // 避免预载流晋升为下一集时把固定 1080P 或自动静默降档。
        assertEquals(0, WeakNetworkPolicy.auxPreloadQualityCap(0, constrained = false))
        assertEquals(0, WeakNetworkPolicy.auxPreloadQualityCap(0, constrained = true))
        assertEquals(720, WeakNetworkPolicy.auxPreloadQualityCap(720, constrained = true))
        assertEquals(540, WeakNetworkPolicy.auxPreloadQualityCap(540, constrained = false))
        assertEquals(360, WeakNetworkPolicy.auxPreloadQualityCap(360, constrained = true))

        // 受限但未降档时：固定 1080P 仍是 1080P，自动仍保持自动，不因受限判断被压到 720
        assertEquals(1080, WeakNetworkPolicy.effectiveQuality(1080, WeakNetworkPolicy.auxPreloadQualityCap(0, constrained = true)))
        assertEquals(
            PlaybackQuality.AUTO_HIGH,
            WeakNetworkPolicy.effectiveQuality(PlaybackQuality.AUTO_HIGH, WeakNetworkPolicy.auxPreloadQualityCap(0, constrained = true)),
        )
        // 已生效弱网档位仍会限制预载档位
        assertEquals(720, WeakNetworkPolicy.effectiveQuality(PlaybackQuality.AUTO_HIGH, WeakNetworkPolicy.auxPreloadQualityCap(720, constrained = true)))
        assertEquals(540, WeakNetworkPolicy.effectiveQuality(PlaybackQuality.AUTO_HIGH, WeakNetworkPolicy.auxPreloadQualityCap(540, constrained = true)))
        // 用户手动固定 360 时仍保持 360，绝不上调
        assertEquals(360, WeakNetworkPolicy.effectiveQuality(360, WeakNetworkPolicy.auxPreloadQualityCap(0, constrained = true)))
    }
}
