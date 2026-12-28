// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

/**
 * 公共 Download/红果TV 下安装包暂存与备份恢复策略（纯 JVM，便于单测）。
 *
 * 命名边界严格限定在本应用前缀内，绝不触碰用户自行下载的其它 APK：
 * - 正式副本：`HongGuoTV-update.apk`
 * - 普通临时分片：`HongGuoTV-update.<uuid>.tmp`（按 [TEMP_TTL_MS] 清理）
 * - 替换备份：`HongGuoTV-update.<uuid>.old`（受保护，只由恢复流程处理）
 * - 待恢复备份：`HongGuoTV-update.<uuid>.restore` 或伴生跨进程标记 `<名称>.pending`
 *
 * `.old` 与 `.restore` 一律不进入普通临时清理：即使改名打标失败或标记文件写入失败，
 * 备份也不会因 TTL 被误删；进程重启后仍由 [AppUpdateInstaller.recoverPendingBackups] 接管。
 */
object ApkBackupPolicy {
    private const val APK_NAME = "HongGuoTV-update.apk"
    /** 公共目录备用 APK 的过期时长。 */
    const val FORMAL_TTL_MS = 6 * 60 * 60 * 1000L
    /** 普通临时文件的过期时长；备份与待恢复备份不受该 TTL 约束。 */
    const val TEMP_TTL_MS = 30 * 60 * 1000L
    private const val PENDING_MARKER_SUFFIX = ".pending"

    /** sidecar 标记文件本身（0 字节），不是可恢复的备份实体。 */
    fun isMarkerName(name: String): Boolean =
        name.startsWith("$APK_NAME.") && name.endsWith(PENDING_MARKER_SUFFIX)

    fun isPendingRestoreName(name: String): Boolean =
        name.startsWith("$APK_NAME.") && (name.endsWith(".restore") || name.endsWith(PENDING_MARKER_SUFFIX))

    fun isBackupName(name: String): Boolean =
        name.startsWith("$APK_NAME.") && (name.endsWith(".old") || name.endsWith(".restore"))

    fun isTempName(name: String): Boolean =
        name.startsWith("$APK_NAME.") && name.endsWith(".tmp")

    fun isTempOrBackupName(name: String): Boolean =
        isTempName(name) || isBackupName(name) || isPendingRestoreName(name)

    fun toPendingRestoreName(oldName: String): String =
        oldName.removeSuffix(PENDING_MARKER_SUFFIX).removeSuffix(".old") + ".restore"

    /** 标记创建失败时写入的跨进程 sidecar 标记名。 */
    fun toSidecarMarkerName(backupName: String): String = backupName + PENDING_MARKER_SUFFIX

    /** APK/ZIP 文件头魔数，用于恢复前的基本有效性校验，避免把损坏备份恢复成正式包。 */
    fun isValidBackupHeader(head: ByteArray?): Boolean {
        if (head == null || head.size < 4) return false
        return head[0] == 0x50.toByte() && head[1] == 0x4B.toByte() &&
            ((head[2] == 0x03.toByte() && head[3] == 0x04.toByte()) ||
                (head[2] == 0x05.toByte() && head[3] == 0x06.toByte()) ||
                (head[2] == 0x07.toByte() && head[3] == 0x08.toByte()))
    }

    /**
     * 普通清理判定：
     * - 活跃任务持有、备份（.old/.restore）与 sidecar 标记（.pending）一律不删；
     * - 普通 .tmp 仅在超过 [TEMP_TTL_MS] 且不被持有时删除；
     * - 正式副本仅在超过 [FORMAL_TTL_MS] 时删除；
     * - 其它文件名（包括用户下载的 APK）一律不删。
     */
    fun shouldCleanup(
        name: String,
        modifiedMs: Long,
        nowMs: Long,
        active: Set<String>,
        pending: Set<String>,
    ): Boolean {
        if (name in active || name in pending || isBackupName(name) || isPendingRestoreName(name)) return false
        val ttl = if (isTempName(name)) TEMP_TTL_MS else FORMAL_TTL_MS
        val expired = modifiedMs <= 0L || nowMs - modifiedMs > ttl
        return expired && (name == APK_NAME || isTempName(name))
    }

    sealed class RecoveryAction {
        object Idle : RecoveryAction()
        object RestoreFormal : RecoveryAction()
        object DeleteRedundantBackup : RecoveryAction()
        object KeepAndNotify : RecoveryAction()
    }

    /** 启动/下一次替换前对待恢复备份的处理决策；无效备份绝不恢复。 */
    fun recoveryAction(
        hasPending: Boolean,
        hasFormalCopy: Boolean,
        restoreSucceeded: Boolean,
        backupValid: Boolean = true,
    ): RecoveryAction = when {
        !hasPending -> RecoveryAction.Idle
        !backupValid -> RecoveryAction.KeepAndNotify
        hasFormalCopy -> RecoveryAction.DeleteRedundantBackup
        restoreSucceeded -> RecoveryAction.RestoreFormal
        else -> RecoveryAction.KeepAndNotify
    }
}
