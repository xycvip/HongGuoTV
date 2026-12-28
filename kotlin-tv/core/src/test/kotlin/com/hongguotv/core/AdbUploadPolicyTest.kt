// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.Assert.*
import org.junit.Test

class AdbUploadPolicyTest {
    private val shaA = "a".repeat(64)
    private val shaB = "b".repeat(64)

    @Test fun sameNameAndSameSizeButDifferentContentIsNotReportedAsSuccess() {
        val check = AdbUploadPolicy.verifyContent(1024L, shaA, 1024L, shaB)
        assertTrue("同名同大小但内容不同绝不能认定上传成功", check is AdbRetryPolicy.Verification.Unknown)
    }

    @Test fun unsupportedHashNeverReportsSuccess() {
        assertEquals(AdbRetryPolicy.Verification.Unknown,
            AdbUploadPolicy.verifyContent(1024L, shaA, 1024L, null))
        assertEquals(AdbRetryPolicy.Verification.Unknown,
            AdbUploadPolicy.verifyContent(1024L, shaA, 1024L, "not-a-sha256"))
        assertEquals(AdbRetryPolicy.Verification.Unknown,
            AdbUploadPolicy.verifyContent(0L, shaA, 0L, shaA))
    }

    @Test fun absentRemoteAllowsSingleSafeRetry() {
        assertEquals(AdbRetryPolicy.Verification.NotApplied,
            AdbUploadPolicy.verifyContent(1024L, shaA, -1L, null))
        assertEquals(AdbRetryPolicy.Decision.ReportUnknown,
            AdbRetryPolicy.decideAfterReconnect(AdbRetryPolicy.Idempotency.NON_IDEMPOTENT,
                AdbUploadPolicy.verifyContent(1024L, shaA, 1024L, shaB)))
    }

    @Test fun matchingShaConfirmsContentAndDifferentSizeIsUnknown() {
        assertTrue(AdbUploadPolicy.verifyContent(1024L, shaA, 1024L, shaA.uppercase())
            is AdbRetryPolicy.Verification.Applied<*>)
        assertEquals(AdbRetryPolicy.Verification.Unknown,
            AdbUploadPolicy.verifyContent(1024L, shaA, 2048L, shaA))
    }

    @Test fun parseSha256SupportsToyboxAndBusyboxFormats() {
        assertEquals(shaA, AdbUploadPolicy.parseSha256("$shaA  /sdcard/Download/a.bin\n"))
        assertEquals(shaB, AdbUploadPolicy.parseSha256("SHA256 (/sdcard/Download/a.bin) = $shaB"))
        assertNull(AdbUploadPolicy.parseSha256("sha256sum: unavailable"))
        assertNull(AdbUploadPolicy.parseSha256(""))
    }
}
