// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.Assert.*
import org.junit.Test
import java.io.File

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

    @Test fun md5FallbackDistinguishesVerifiedMismatchAndUnverifiable() {
        val md5A = "b".repeat(32)
        val local = AdbUploadPolicy.LocalContent(1024L, shaA, md5A)
        val md5Hash = AdbUploadPolicy.HashValue(AdbUploadPolicy.HashAlgorithm.MD5, md5A.uppercase())
        assertEquals(AdbUploadPolicy.ContentCheck.Verified,
            AdbUploadPolicy.verifyContent(local, 1024L, md5Hash))
        assertEquals(AdbUploadPolicy.ContentCheck.Mismatch,
            AdbUploadPolicy.verifyContent(local, 1024L,
                AdbUploadPolicy.HashValue(AdbUploadPolicy.HashAlgorithm.MD5, "c".repeat(32))))
        assertEquals(AdbUploadPolicy.ContentCheck.Unverifiable,
            AdbUploadPolicy.verifyContent(local, 1024L, null))
        assertEquals(AdbUploadPolicy.ContentCheck.Mismatch,
            AdbUploadPolicy.verifyContent(local, 2048L, md5Hash))
        assertEquals(AdbUploadPolicy.ContentCheck.NotApplied,
            AdbUploadPolicy.verifyContent(local, -1L, null))
        assertEquals(AdbRetryPolicy.Decision.ReportUnknown,
            AdbRetryPolicy.decideAfterReconnect(AdbRetryPolicy.Idempotency.NON_IDEMPOTENT,
                AdbRetryPolicy.Verification.Unknown))
        assertEquals(md5A, AdbUploadPolicy.parseHash("$md5A  /sdcard/a.bin", AdbUploadPolicy.HashAlgorithm.MD5)?.hex)
        assertTrue(AdbUploadPolicy.remoteHashCommands("'/sdcard/a.bin'").any { it.first == AdbUploadPolicy.HashAlgorithm.SHA256 })
        assertTrue(AdbUploadPolicy.remoteHashCommands("'/sdcard/a.bin'").any { it.first == AdbUploadPolicy.HashAlgorithm.MD5 })
    }

    @Test fun localContentHashesRealFileAndRejectsEmpty() {
        val tmp = File.createTempFile("adb-upload-hash-", ".bin")
        try {
            assertNull(AdbUploadPolicy.localContent(tmp))
            tmp.writeBytes("hongguotv-content-check".toByteArray(Charsets.UTF_8))
            val content = AdbUploadPolicy.localContent(tmp)
            assertNotNull(content)
            assertEquals(tmp.length(), content!!.size)
            assertEquals(LanProtocol.sha256Hex(tmp).lowercase(), content.sha256)
            assertEquals(32, content.md5.length)
            assertTrue(content.md5.all { it in '0'..'9' || it in 'a'..'f' })
        } finally {
            tmp.delete()
        }
    }
}
