// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.Assert.*
import org.junit.Test

class LanSyncRequestPolicyTest {
    @Test fun requestSendFailureReportsPartialOnlyAfterBoundedRetries() {
        assertEquals(LanSyncRequestPolicy.SendDecision.WaitForAck,
            LanSyncRequestPolicy.onRequestSendResult(true, 1))
        repeat(LanSyncRequestPolicy.MAX_REQUEST_RETRIES) { attempt ->
            assertEquals("第 ${attempt + 1} 次未送达应允许有限重试",
                LanSyncRequestPolicy.SendDecision.RetryRequest,
                LanSyncRequestPolicy.onRequestSendResult(false, attempt + 1))
        }
        assertEquals("重试耗尽必须报告部分完成，不得报双向成功",
            LanSyncRequestPolicy.SendDecision.ReportPartial,
            LanSyncRequestPolicy.onRequestSendResult(false, LanSyncRequestPolicy.MAX_REQUEST_RETRIES + 1))
    }

    @Test fun ackDistinguishesAcceptedDoneFailureAndForeignReqId() {
        assertEquals(LanSyncRequestPolicy.AckOutcome.Waiting,
            LanSyncRequestPolicy.onAck("r1", "r1", LanSyncRequestPolicy.STAGE_ACCEPTED, true))
        assertEquals(LanSyncRequestPolicy.AckOutcome.Complete,
            LanSyncRequestPolicy.onAck("r1", "r1", LanSyncRequestPolicy.STAGE_DONE, true))
        assertEquals(LanSyncRequestPolicy.AckOutcome.PeerReplyFailed,
            LanSyncRequestPolicy.onAck("r1", "r1", LanSyncRequestPolicy.STAGE_DONE, false))
        assertEquals(LanSyncRequestPolicy.AckOutcome.Ignore,
            LanSyncRequestPolicy.onAck("r2", "r1", LanSyncRequestPolicy.STAGE_DONE, true))
        assertEquals(LanSyncRequestPolicy.AckOutcome.Ignore,
            LanSyncRequestPolicy.onAck("", null, LanSyncRequestPolicy.STAGE_DONE, true))
    }

    @Test fun timeoutSeparatesUnknownFromRetryableAndPartial() {
        assertEquals(LanSyncRequestPolicy.TimeoutOutcome.Unknown,
            LanSyncRequestPolicy.onTimeout(accepted = true, attemptsUsed = 1))
        assertEquals(LanSyncRequestPolicy.TimeoutOutcome.RetryRequest,
            LanSyncRequestPolicy.onTimeout(accepted = false, attemptsUsed = 1))
        assertEquals(LanSyncRequestPolicy.TimeoutOutcome.ReportPartial,
            LanSyncRequestPolicy.onTimeout(accepted = false, attemptsUsed = LanSyncRequestPolicy.MAX_REQUEST_RETRIES + 1))
    }

    @Test fun handledRequestCacheDeduplicatesAndIsBounded() {
        val cache = LanSyncRequestPolicy.HandledRequestCache(maxEntries = 3)
        assertTrue(cache.checkAndRemember("r1"))
        assertFalse("重复请求不得重复处理", cache.checkAndRemember("r1"))
        assertTrue(cache.checkAndRemember("r2"))
        assertTrue(cache.checkAndRemember("r3"))
        assertTrue(cache.checkAndRemember("r4"))
        assertEquals(3, cache.size())
        assertTrue("最久未使用的 r1 应已淘汰，再次出现视为新请求", cache.checkAndRemember("r1"))
        assertFalse("重新加入后的 r1 立即去重", cache.checkAndRemember("r1"))
        assertFalse("空白 reqId 不进入缓存", cache.checkAndRemember("  "))
    }

    @Test fun simultaneousRequestsFromBothSidesCannotLoopForever() {
        val cache = LanSyncRequestPolicy.HandledRequestCache()
        // A 与 B 同时各发一个请求：各自只响应一次，响应方永不携带 askReply，重复到达只回 ACK。
        assertTrue(cache.checkAndRemember("A-req"))
        assertFalse(cache.checkAndRemember("A-req"))
        assertTrue(cache.checkAndRemember("B-req"))
        assertFalse(cache.checkAndRemember("B-req"))
        assertEquals(2, cache.size())
    }
}
