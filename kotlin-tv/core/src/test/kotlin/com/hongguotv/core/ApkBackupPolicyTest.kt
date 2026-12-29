// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ApkBackupPolicyTest {
    private val formal = "HongGuoTV-update.apk"
    private val now = 10_000_000L

    @Test fun pendingRestoreBackupIsNeverCleanedEvenWhenOld() {
        val pendingName = ApkBackupPolicy.toPendingRestoreName("$formal.abc123.old")
        assertEquals("$formal.abc123.restore", pendingName)
        assertTrue(ApkBackupPolicy.isPendingRestoreName(pendingName))
        assertFalse("待恢复备份即使超过 TTL 也不得被普通清理删除",
            ApkBackupPolicy.shouldCleanup(pendingName, now - ApkBackupPolicy.TEMP_TTL_MS * 10, now, emptySet(), emptySet()))
        assertFalse("打标失败的 .old 若有内存待恢复标记也不得删除",
            ApkBackupPolicy.shouldCleanup("$formal.abc123.old", now - ApkBackupPolicy.TEMP_TTL_MS * 10,
                now, emptySet(), setOf("$formal.abc123.old")))
        val marker = ApkBackupPolicy.toSidecarMarkerName("$formal.abc123.old")
        assertTrue(ApkBackupPolicy.isMarkerName(marker))
        assertFalse("跨进程 sidecar 标记本身也不得被普通清理误删",
            ApkBackupPolicy.shouldCleanup(marker, 0L, now, emptySet(), emptySet()))
    }

    @Test fun normalTempAndFormalFollowTheirOwnTtl() {
        val tmp = "$formal.111.tmp"
        val old = "$formal.222.old"
        assertFalse(ApkBackupPolicy.shouldCleanup(tmp, now - ApkBackupPolicy.TEMP_TTL_MS + 1_000L, now, emptySet(), emptySet()))
        assertTrue(ApkBackupPolicy.shouldCleanup(tmp, now - ApkBackupPolicy.TEMP_TTL_MS - 1L, now, emptySet(), emptySet()))
        assertFalse("跨进程保护：.old 备份即使超过 TTL 也不得由普通清理删除",
            ApkBackupPolicy.shouldCleanup(old, now - ApkBackupPolicy.TEMP_TTL_MS - 1L, now, emptySet(), emptySet()))
        assertFalse("正式副本按更长 TTL 清理",
            ApkBackupPolicy.shouldCleanup(formal, now - ApkBackupPolicy.TEMP_TTL_MS - 1L, now, emptySet(), emptySet()))
        assertTrue(ApkBackupPolicy.shouldCleanup(formal, now - ApkBackupPolicy.FORMAL_TTL_MS - 1L, now, emptySet(), emptySet()))
    }

    @Test fun backupValidityHeaderAndRecoveryDecision() {
        assertTrue(ApkBackupPolicy.isValidBackupHeader(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00)))
        assertFalse(ApkBackupPolicy.isValidBackupHeader(byteArrayOf(0x00, 0x00, 0x00, 0x00)))
        assertFalse(ApkBackupPolicy.isValidBackupHeader(null))
        assertEquals("损坏备份不得恢复成正式包，必须保留并提示",
            ApkBackupPolicy.RecoveryAction.KeepAndNotify,
            ApkBackupPolicy.recoveryAction(hasPending = true, hasFormalCopy = false,
                restoreSucceeded = true, backupValid = false))
        assertEquals(ApkBackupPolicy.RecoveryAction.RestoreFormal,
            ApkBackupPolicy.recoveryAction(hasPending = true, hasFormalCopy = false,
                restoreSucceeded = true, backupValid = true))
    }

    @Test fun activeFilesAndUserDownloadsAreUntouched() {
        assertFalse("活跃任务文件不得删除",
            ApkBackupPolicy.shouldCleanup("$formal.333.tmp", 0L, now, setOf("$formal.333.tmp"), emptySet()))
        assertFalse("用户自行下载的 APK 不得删除",
            ApkBackupPolicy.shouldCleanup("MyMovie.apk", 0L, now, emptySet(), emptySet()))
        assertFalse("非本应用前缀的文件不得删除",
            ApkBackupPolicy.shouldCleanup("HongGuoTV.apk", 0L, now, emptySet(), emptySet()))
    }

    @Test fun recoveryActionCoversAllBoundaryOutcomes() {
        assertEquals(ApkBackupPolicy.RecoveryAction.Idle,
            ApkBackupPolicy.recoveryAction(hasPending = false, hasFormalCopy = false, restoreSucceeded = false))
        assertEquals(ApkBackupPolicy.RecoveryAction.RestoreFormal,
            ApkBackupPolicy.recoveryAction(hasPending = true, hasFormalCopy = false, restoreSucceeded = true))
        assertEquals(ApkBackupPolicy.RecoveryAction.KeepAndNotify,
            ApkBackupPolicy.recoveryAction(hasPending = true, hasFormalCopy = false, restoreSucceeded = false))
        assertEquals(ApkBackupPolicy.RecoveryAction.DeleteRedundantBackup,
            ApkBackupPolicy.recoveryAction(hasPending = true, hasFormalCopy = true, restoreSucceeded = false))
    }

    private fun minimalApk(includeSignature: Boolean = true, includeDex: Boolean = true): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            fun put(name: String, content: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            put("AndroidManifest.xml", "manifest")
            if (includeDex) put("classes.dex", "dex\n035\u0000")
            if (includeSignature) {
                put("META-INF/CERT.SF", "Signature-Version: 1.0")
                put("META-INF/CERT.RSA", "fake-certificate-bytes")
            }
        }
        return out.toByteArray()
    }

    private fun check(bytes: ByteArray): Boolean =
        ApkBackupPolicy.isValidApkArchive(bytes.size.toLong()) { position, buf, offset, length ->
            if (position < 0 || position + length > bytes.size) return@isValidApkArchive -1
            System.arraycopy(bytes, position.toInt(), buf, offset, length)
            length
        }

    @Test fun zeroByteAndHeaderOnlyFilesAreNeverValidApk() {
        assertFalse(check(ByteArray(0)))
        assertFalse(check(byteArrayOf(0x50, 0x4B, 0x03, 0x04)))
        val apk = minimalApk()
        assertTrue("完整 APK 结构 + 签名材料应通过结构校验", check(apk))
        assertFalse("尾部截断的 APK 不得通过结构校验", check(apk.copyOf(apk.size - 12)))
        assertFalse("尾部附加非法数据的 APK 不得通过结构校验", check(apk + byteArrayOf(0x01)))
    }

    @Test fun corruptedCrcAndMissingSignatureOrDexAreRejected() {
        val apk = minimalApk()
        val corrupted = apk.copyOf()
        // 篡改本地文件压缩数据：解压结果或 CRC 必然不匹配。
        corrupted[55] = (corrupted[55].toInt() xor 0xFF).toByte()
        assertFalse("CRC/解压数据损坏的 APK 不得通过", check(corrupted))
        assertFalse("缺少签名材料的 APK 不得通过", check(minimalApk(includeSignature = false)))
        assertFalse("缺少 classes.dex 的 APK 不得通过", check(minimalApk(includeDex = false)))
    }

    @Test fun pendingRestoreManifestReportsWriteFailureAndRoundTripsIdempotently() {
        val dir = File(System.getProperty("java.io.tmpdir"), "apk-manifest-test-${System.nanoTime()}")
        assertTrue(dir.mkdirs())
        try {
            val manifest = File(dir, "pending_restore_names.txt")
            val names = setOf("HongGuoTV-update.a1.old", "HongGuoTV-update.b2.restore")
            assertTrue(ApkBackupPolicy.writePendingRestoreManifest(manifest, names))
            assertEquals(names, ApkBackupPolicy.parsePendingRestoreNames(manifest.readText()))
            assertTrue("重复写入应幂等成功", ApkBackupPolicy.writePendingRestoreManifest(manifest, names))
            assertEquals(names, ApkBackupPolicy.parsePendingRestoreNames(manifest.readText()))
            assertTrue(ApkBackupPolicy.writePendingRestoreManifest(manifest, names))
            val blocked = File(dir, "blocked-as-dir")
            assertTrue(blocked.mkdirs())
            assertFalse("清单目标为目录时必须明确返回失败，不得吞掉异常",
                ApkBackupPolicy.writePendingRestoreManifest(blocked, emptySet()))
            assertEquals("失败不得破坏既有清单", names, ApkBackupPolicy.parsePendingRestoreNames(manifest.readText()))
        } finally {
            dir.listFiles()?.forEach { it.delete() }
            dir.delete()
        }
    }

    @Test fun formalCopyInvalidityAndRepeatedRecoveryDecisions() {
        val backupName = "HongGuoTV-update.apk.abc.old"
        // 正式副本损坏或缺失（hasFormalCopy=false）且备份有效：才允许恢复。
        assertEquals(ApkBackupPolicy.RecoveryAction.RestoreFormal,
            ApkBackupPolicy.recoveryAction(true, hasFormalCopy = false, restoreSucceeded = true, backupValid = true))
        // 正式副本已可靠有效：冗余备份可清理，且不应因清理失败而丢失正式副本。
        assertEquals(ApkBackupPolicy.RecoveryAction.DeleteRedundantBackup,
            ApkBackupPolicy.recoveryAction(true, hasFormalCopy = true, restoreSucceeded = false, backupValid = true))
        // 备份无效或恢复失败：必须保留并提示。
        assertEquals(ApkBackupPolicy.RecoveryAction.KeepAndNotify,
            ApkBackupPolicy.recoveryAction(true, hasFormalCopy = false, restoreSucceeded = false, backupValid = true))
        assertEquals(ApkBackupPolicy.RecoveryAction.KeepAndNotify,
            ApkBackupPolicy.recoveryAction(true, hasFormalCopy = false, restoreSucceeded = true, backupValid = false))
        // 结算清清单后重复恢复应为 Idle。
        assertEquals(ApkBackupPolicy.RecoveryAction.Idle,
            ApkBackupPolicy.recoveryAction(false, hasFormalCopy = false, restoreSucceeded = false, backupValid = false))
        assertTrue(ApkBackupPolicy.isPendingRestoreName(backupName) || ApkBackupPolicy.isBackupName(backupName))
    }
}
