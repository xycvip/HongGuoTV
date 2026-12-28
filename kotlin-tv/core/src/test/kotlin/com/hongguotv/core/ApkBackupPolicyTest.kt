// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.Assert.*
import org.junit.Test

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
    }

    @Test fun normalTempAndFormalFollowTheirOwnTtl() {
        val tmp = "$formal.111.tmp"
        val old = "$formal.222.old"
        assertFalse(ApkBackupPolicy.shouldCleanup(tmp, now - ApkBackupPolicy.TEMP_TTL_MS + 1_000L, now, emptySet(), emptySet()))
        assertTrue(ApkBackupPolicy.shouldCleanup(tmp, now - ApkBackupPolicy.TEMP_TTL_MS - 1L, now, emptySet(), emptySet()))
        assertTrue(ApkBackupPolicy.shouldCleanup(old, now - ApkBackupPolicy.TEMP_TTL_MS - 1L, now, emptySet(), emptySet()))
        assertFalse("正式副本按更长 TTL 清理",
            ApkBackupPolicy.shouldCleanup(formal, now - ApkBackupPolicy.TEMP_TTL_MS - 1L, now, emptySet(), emptySet()))
        assertTrue(ApkBackupPolicy.shouldCleanup(formal, now - ApkBackupPolicy.FORMAL_TTL_MS - 1L, now, emptySet(), emptySet()))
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
}
