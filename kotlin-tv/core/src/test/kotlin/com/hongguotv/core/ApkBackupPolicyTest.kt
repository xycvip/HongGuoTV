// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.Assert.*
import org.junit.Test
import java.io.File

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

    @Test fun manifestAtomicReplaceProtectsOldManifestAndSurvivesInterruption() {
        val dir = File(System.getProperty("java.io.tmpdir"), "apk-manifest-atomic-${System.nanoTime()}")
        assertTrue(dir.mkdirs())
        try {
            val manifest = File(dir, "pending_restore_names.txt")
            val tmp = File(dir, "pending_restore_names.txt.tmp")
            val names = setOf("HongGuoTV-update.a1.old")
            assertTrue(ApkBackupPolicy.writePendingRestoreManifest(manifest, names))
            assertEquals(ApkBackupPolicy.ManifestRead.Ok(names), ApkBackupPolicy.readPendingRestoreManifest(manifest))

            // 断电残留临时文件：下次写入前清理，不影响既有清单。
            tmp.writeText("partial-corrupted-content")
            assertTrue(ApkBackupPolicy.writePendingRestoreManifest(manifest, names + "HongGuoTV-update.b2.restore"))
            assertFalse(tmp.exists())
            assertEquals(ApkBackupPolicy.ManifestRead.Ok(names + "HongGuoTV-update.b2.restore"),
                ApkBackupPolicy.readPendingRestoreManifest(manifest))

            // 目标为目录（rename 必然失败）：绝不能走 writeText 覆盖旧清单路径。
            val blocked = File(dir, "blocked-as-dir")
            assertTrue(blocked.mkdirs())
            val beforeFailure = manifest.readBytes()
            assertFalse(ApkBackupPolicy.writePendingRestoreManifest(blocked, setOf("HongGuoTV-update.evil.old")))
            assertTrue("清单写入失败不得破坏已有恢复记录", beforeFailure.contentEquals(manifest.readBytes()))
            assertFalse(tmp.exists())

            // 重复写入幂等。
            assertTrue(ApkBackupPolicy.writePendingRestoreManifest(manifest, names + "HongGuoTV-update.b2.restore"))
            assertEquals(ApkBackupPolicy.ManifestRead.Ok(names + "HongGuoTV-update.b2.restore"),
                ApkBackupPolicy.readPendingRestoreManifest(manifest))
        } finally {
            dir.listFiles()?.forEach { it.delete() }
            dir.delete()
        }
    }

    @Test fun corruptOrTruncatedManifestKeepsBackupProtection() {
        val dir = File(System.getProperty("java.io.tmpdir"), "apk-manifest-corrupt-${System.nanoTime()}")
        assertTrue(dir.mkdirs())
        try {
            val manifest = File(dir, "pending_restore_names.txt")
            assertEquals(ApkBackupPolicy.ManifestRead.Missing, ApkBackupPolicy.readPendingRestoreManifest(manifest))
            val names = setOf("HongGuoTV-update.a1.old")
            assertTrue(ApkBackupPolicy.writePendingRestoreManifest(manifest, names))
            val valid = manifest.readText()

            // 内容被篡改（CRC 不符）。
            manifest.writeText(valid.replace("a1", "a2"))
            assertEquals("校验不符必须视为损坏，保持备份保护", ApkBackupPolicy.ManifestRead.Corrupt,
                ApkBackupPolicy.readPendingRestoreManifest(manifest))
            // 断电中途截断（缺少末尾换行或只有头部）。
            manifest.writeText(valid.dropLast(1))
            assertEquals(ApkBackupPolicy.ManifestRead.Corrupt, ApkBackupPolicy.readPendingRestoreManifest(manifest))
            manifest.writeText(valid.substringBefore("\n"))
            assertEquals(ApkBackupPolicy.ManifestRead.Corrupt, ApkBackupPolicy.readPendingRestoreManifest(manifest))
            // 旧格式清单：合法与截断。
            manifest.writeText("HongGuoTV-update.a1.old\n")
            assertEquals(ApkBackupPolicy.ManifestRead.Ok(names), ApkBackupPolicy.readPendingRestoreManifest(manifest))
            manifest.writeText("HongGuoTV-update.a1.old")
            assertEquals("旧格式无末尾换行可能是不完整写入，必须保护", ApkBackupPolicy.ManifestRead.Corrupt,
                ApkBackupPolicy.readPendingRestoreManifest(manifest))
            // 非法字符污染。
            manifest.writeText("HongGuoTV-update.a1.old\n../escape\n")
            assertEquals(ApkBackupPolicy.ManifestRead.Corrupt, ApkBackupPolicy.readPendingRestoreManifest(manifest))
            assertTrue(ApkBackupPolicy.isManifestTempName("pending_restore_names.txt.tmp"))
        } finally {
            dir.listFiles()?.forEach { it.delete() }
            dir.delete()
        }
    }

    @Test fun recoveryOutcomeClosesTheLoopAcrossRestartsAndManifestFailures() {
        assertEquals(ApkBackupPolicy.RestoreOutcome.ManifestCorruptProtect,
            ApkBackupPolicy.recoveryOutcome(manifestCorrupt = true, hasPending = true,
                formalValid = false, backupValid = true, restoreApplied = false, manifestPersisted = false))
        assertEquals(ApkBackupPolicy.RestoreOutcome.Idle,
            ApkBackupPolicy.recoveryOutcome(manifestCorrupt = false, hasPending = false,
                formalValid = false, backupValid = false, restoreApplied = false, manifestPersisted = false))
        // 正式副本有效：只清理冗余备份，绝不恢复覆盖。
        assertEquals(ApkBackupPolicy.RestoreOutcome.DeleteRedundantBackup,
            ApkBackupPolicy.recoveryOutcome(false, true, formalValid = true, backupValid = true,
                restoreApplied = false, manifestPersisted = true))
        // MediaStore 更新失败 / 恢复失败：保留备份并提示。
        assertEquals(ApkBackupPolicy.RestoreOutcome.KeepAndNotify,
            ApkBackupPolicy.recoveryOutcome(false, true, formalValid = false, backupValid = true,
                restoreApplied = false, manifestPersisted = false))
        assertEquals(ApkBackupPolicy.RestoreOutcome.KeepAndNotify,
            ApkBackupPolicy.recoveryOutcome(false, true, formalValid = false, backupValid = false,
                restoreApplied = true, manifestPersisted = true))
        // 恢复成功且清单结算成功。
        assertEquals(ApkBackupPolicy.RestoreOutcome.RestoreFormal,
            ApkBackupPolicy.recoveryOutcome(false, true, formalValid = false, backupValid = true,
                restoreApplied = true, manifestPersisted = true))
        // 恢复成功但清单删除失败：保持保护提示；下次启动 formalValid=true，不会重复覆盖正式文件。
        assertEquals(ApkBackupPolicy.RestoreOutcome.RestoreFormalManifestPending,
            ApkBackupPolicy.recoveryOutcome(false, true, formalValid = false, backupValid = true,
                restoreApplied = true, manifestPersisted = false))
        assertEquals(ApkBackupPolicy.RestoreOutcome.DeleteRedundantBackup,
            ApkBackupPolicy.recoveryOutcome(false, true, formalValid = true, backupValid = true,
                restoreApplied = false, manifestPersisted = true))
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

    @Test fun backupFileBasicValidityChecksExistenceReadabilitySizeAndMagicOnly() {
        val dir = File(System.getProperty("java.io.tmpdir"), "apk-basic-check-${System.nanoTime()}")
        assertTrue(dir.mkdirs())
        try {
            val apk = File(dir, "HongGuoTV-update.abc.old").apply {
                writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(64) { 0x11 })
            }
            assertTrue("正常 APK 基础检查应通过", ApkBackupPolicy.isValidBackupFile(apk))
            // 不再由自研 ZIP 解析截断文件，交给 Android PackageManager 最终裁决。
            assertTrue("截断文件不因自研 ZIP 规则被直接判无效",
                ApkBackupPolicy.isValidBackupFile(File(dir, "truncated.old").apply {
                    writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04))
                }))
            assertFalse("空文件不得通过", ApkBackupPolicy.isValidBackupFile(File(dir, "empty.old").apply { writeBytes(ByteArray(0)) }))
            assertFalse("非 APK 头不得通过", ApkBackupPolicy.isValidBackupFile(File(dir, "not-apk.old").apply { writeBytes(ByteArray(64) { 0x11 }) }))
            assertFalse("不存在的文件不得通过", ApkBackupPolicy.isValidBackupFile(File(dir, "missing.old")))
            assertFalse("目录不得通过", ApkBackupPolicy.isValidBackupFile(dir))
        } finally {
            dir.listFiles()?.forEach { it.delete() }
            dir.delete()
        }
    }
}
