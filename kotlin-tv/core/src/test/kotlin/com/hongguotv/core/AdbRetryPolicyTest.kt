// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.Assert.*
import org.junit.Test

class AdbRetryPolicyTest {
    private val idem = AdbRetryPolicy.Idempotency.IDEMPOTENT
    private val nonIdem = AdbRetryPolicy.Idempotency.NON_IDEMPOTENT

    @Test fun idempotentOperationRetriesAfterReconnect() {
        assertTrue(AdbRetryPolicy.decideAfterReconnect<String>(idem, null)
            is AdbRetryPolicy.Decision.RetryOnce)
        assertTrue(AdbRetryPolicy.decideAfterReconnect<String>(idem,
            AdbRetryPolicy.Verification.Unknown) is AdbRetryPolicy.Decision.RetryOnce)
    }

    @Test fun nonIdempotentOperationExecutedButAckLostReturnsRealResultWithoutReplay() {
        // 场景：删除/卸载/重命名/启停已成功执行，但断线导致回执丢失。
        val decision = AdbRetryPolicy.decideAfterReconnect(
            nonIdem,
            AdbRetryPolicy.Verification.Applied("renamed-target"),
        )
        assertTrue("必须返回已确认的真实结果，不得重放操作", decision is AdbRetryPolicy.Decision.ReturnVerified)
        assertEquals("renamed-target", (decision as AdbRetryPolicy.Decision.ReturnVerified).value)
    }

    @Test fun nonIdempotentOperationConfirmedNotAppliedMayRetryOnce() {
        val decision = AdbRetryPolicy.decideAfterReconnect<String>(
            nonIdem,
            AdbRetryPolicy.Verification.NotApplied,
        )
        assertTrue("仅在确认未生效时才允许重放一次", decision is AdbRetryPolicy.Decision.RetryOnce)
    }

    @Test fun nonIdempotentUnknownOutcomeNeverReplays() {
        assertTrue(AdbRetryPolicy.decideAfterReconnect<String>(nonIdem, null)
            is AdbRetryPolicy.Decision.ReportUnknown)
        assertTrue(AdbRetryPolicy.decideAfterReconnect<String>(nonIdem, AdbRetryPolicy.Verification.Unknown)
            is AdbRetryPolicy.Decision.ReportUnknown)
    }
}
