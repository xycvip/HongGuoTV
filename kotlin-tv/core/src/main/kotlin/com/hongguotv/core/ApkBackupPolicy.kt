// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

/**
 * 公共 Download/红果TV 下安装包暂存与备份恢复策略（纯 JVM，便于单测）。
 *
 * 命名边界严格限定在本应用前缀内，绝不触碰用户自行下载的其它 APK：
 * - 正式副本：`HongGuoTV-update.apk`
 * - 临时/普通备份：`HongGuoTV-update.<uuid>.tmp` / `.old`
 * - 待恢复备份：`HongGuoTV-update.<uuid>.restore`（由恢复失败时的 `.old` 打标而来）
 */
object ApkBackupPolicy {
    private const val APK_NAME = "HongGuoTV-update.apk"
    /** 公共目录备用 APK 的过期时长。 */
    const val FORMAL_TTL_MS = 6 * 60 * 60 * 1000L
    /** 普通临时/备份文件的过期时长；待恢复备份不受该 TTL 约束。 */
    const val TEMP_TTL_MS = 30 * 60 * 1000L

    fun isPendingRestoreName(name: String): Boolean =
        name.startsWith("$APK_NAME.") && name.endsWith(".restore")

    fun isTempOrBackupName(name: String): Boolean =
        name.startsWith("$APK_NAME.") && (name.endsWith(".tmp") || name.endsWith(".old"))

    fun toPendingRestoreName(oldName: String): String = oldName.removeSuffix(".old") + ".restore"

    /**
     * 普通清理判定：
     * - 活跃任务持有、待恢复备份（.restore 或内存保护集）一律不删；
     * - 普通 .tmp/.old 仅在超过 [TEMP_TTL_MS] 且不被持有时删除；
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
        if (name in active || name in pending || isPendingRestoreName(name)) return false
        val ttl = if (isTempOrBackupName(name)) TEMP_TTL_MS else FORMAL_TTL_MS
        val expired = modifiedMs <= 0L || nowMs - modifiedMs > ttl
        return expired && (name == APK_NAME || isTempOrBackupName(name))
    }

    sealed class RecoveryAction {
        object Idle : RecoveryAction()
        object RestoreFormal : RecoveryAction()
        object DeleteRedundantBackup : RecoveryAction()
        object KeepAndNotify : RecoveryAction()
    }

    /** 启动/下一次替换前对待恢复备份的处理决策。 */
    fun recoveryAction(
        hasPending: Boolean,
        hasFormalCopy: Boolean,
        restoreSucceeded: Boolean,
    ): RecoveryAction = when {
        !hasPending -> RecoveryAction.Idle
        hasFormalCopy -> RecoveryAction.DeleteRedundantBackup
        restoreSucceeded -> RecoveryAction.RestoreFormal
        else -> RecoveryAction.KeepAndNotify
    }
}
