// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.File
import java.io.RandomAccessFile
import java.util.zip.CRC32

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

    /** APK/ZIP 文件头魔数，仅用于快速预筛；绝不能单独作为 APK 有效性依据。 */
    fun isValidBackupHeader(head: ByteArray?): Boolean {
        if (head == null || head.size < 4) return false
        return head[0] == 0x50.toByte() && head[1] == 0x4B.toByte() &&
            ((head[2] == 0x03.toByte() && head[3] == 0x04.toByte()) ||
                (head[2] == 0x05.toByte() && head[3] == 0x06.toByte()) ||
                (head[2] == 0x07.toByte() && head[3] == 0x08.toByte()))
    }

    /** 单 APK 字节上限，防止异常巨型文件拖垮 PackageManager 解析与暂存复制。 */
    const val MAX_APK_BYTES = 512L * 1024 * 1024

    /**
     * 备份文件基础检查：存在、可读、非空、大小合理且具备 APK/ZIP 魔数。
     * 不再自行解析 ZIP 中央目录、逐项 CRC、ZIP64 细节或签名块布局，避免误伤合法 APK；
     * 真正的 APK 解析、包名、版本与签名身份判定交给 Android PackageManager。
     */
    fun isValidBackupFile(file: File): Boolean {
        if (!file.isFile || !file.canRead()) return false
        val size = file.length()
        if (size <= 0L || size > MAX_APK_BYTES) return false
        return runCatching {
            file.inputStream().use { input ->
                val head = ByteArray(4)
                val read = input.read(head)
                isValidBackupHeader(head.copyOf(read.coerceAtLeast(0)))
            }
        }.getOrDefault(false)
    }

    /** 兼容旧版纯文本清单的宽松解析；过滤空白与非法文件名，避免被篡改的清单污染保护集合。 */
    fun parsePendingRestoreNames(text: String): Set<String> =
        text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && FILE_NAME_SAFE.matches(it) }
            .toSet()

    private val FILE_NAME_SAFE = Regex("^[A-Za-z0-9._\\-\\u4e00-\\u9fff]+$")
    private const val MANIFEST_HEADER = "#HongGuoTV-pending-restore-v2:"
    /** 清单写入时的同目录临时文件名；断电残留只影响本文件，绝不影响已落盘旧清单。 */
    fun isManifestTempName(name: String): Boolean = name == "pending_restore_names.txt.tmp"

    /** 严格读取结果：清单损坏/截断/校验不符时不得视作空清单，必须维持全部备份的保护状态。 */
    sealed class ManifestRead {
        data class Ok(val names: Set<String>) : ManifestRead()
        object Missing : ManifestRead()
        object Corrupt : ManifestRead()
    }

    /** 严格校验并读取跨进程清单：支持带 CRC 的 v2 格式与兼容旧版纯文本格式。 */
    fun readPendingRestoreManifest(file: File): ManifestRead = try {
        if (!file.exists()) ManifestRead.Missing
        else if (!file.isFile) ManifestRead.Corrupt
        else {
            val text = file.readText(Charsets.UTF_8)
            when {
                text.isEmpty() -> ManifestRead.Ok(emptySet())
                text.startsWith(MANIFEST_HEADER) -> {
                    val nl = text.indexOf('\n')
                    if (nl < 0) ManifestRead.Corrupt
                    else {
                        val header = text.substring(0, nl)
                        val body = text.substring(nl + 1)
                        val expected = header.removePrefix(MANIFEST_HEADER).toLongOrNull()
                        val bodyBytes = body.toByteArray(Charsets.UTF_8)
                        val actual = CRC32().apply { update(bodyBytes) }.value
                        val lines = body.lineSequence().toList()
                        if (expected == null || expected != actual ||
                            (body.isNotEmpty() && !body.endsWith("\n")) ||
                            lines.any { it.isNotEmpty() && !FILE_NAME_SAFE.matches(it) }
                        ) ManifestRead.Corrupt
                        else ManifestRead.Ok(lines.filter { it.isNotEmpty() }.toSet())
                    }
                }
                else -> {
                    // 旧版纯文本清单：非空内容必须以换行收尾，且每行都是合法文件名，防止截断被误读成已结算。
                    val lines = text.lineSequence().toList()
                    if (!text.endsWith("\n") || lines.any { it.isNotEmpty() && !FILE_NAME_SAFE.matches(it) }) {
                        ManifestRead.Corrupt
                    } else {
                        ManifestRead.Ok(lines.filter { it.isNotEmpty() }.toSet())
                    }
                }
            }
        }
    } catch (_: Exception) {
        ManifestRead.Corrupt
    }

    /**
     * 跨进程清单原子替换：写同目录临时文件 → fd.sync() 落盘 → 目录 sync → 同目录 rename 原子替换。
     * rename 失败时只清理临时文件并明确返回 false，绝不直接覆盖旧清单；旧清单在写入失败时完好保留。
     * 上次断电残留的 .tmp 会在下一次写入前清理，且临时文件永不被当作有效清单读取。
     */
    fun writePendingRestoreManifest(file: File, names: Set<String>): Boolean {
        val parent = file.parentFile ?: return false
        if (file.isDirectory) return false
        val body = names.sorted().joinToString("\n") + if (names.isEmpty()) "" else "\n"
        val crc = CRC32().apply { update(body.toByteArray(Charsets.UTF_8)) }.value
        val content = "$MANIFEST_HEADER$crc\n$body"
        val tmp = File(parent, file.name + ".tmp")
        return try {
            if (tmp.exists() && !tmp.delete()) return false
            RandomAccessFile(tmp, "rw").use { raf ->
                raf.setLength(0)
                raf.write(content.toByteArray(Charsets.UTF_8))
                raf.fd.sync()
            }
            // 目录项 fsync 在部分平台不支持，失败不影响已落盘数据文件的原子替换。
            runCatching { RandomAccessFile(parent, "r").use { it.fd.sync() } }
            if (!tmp.renameTo(file)) {
                runCatching { tmp.delete() }
                return false
            }
            true
        } catch (_: Exception) {
            runCatching { tmp.delete() }
            false
        }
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

    /** 完整恢复状态闭环的结算结果。 */
    sealed class RestoreOutcome {
        object Idle : RestoreOutcome()
        /** 正式副本已可靠有效，待恢复备份属于冗余，可删除并结算清单。 */
        object DeleteRedundantBackup : RestoreOutcome()
        /** 正式副本无效且备份有效，恢复已生效且清单已成功清结算。 */
        object RestoreFormal : RestoreOutcome()
        /** 恢复已生效但清单清结算失败：保持保护并提示，后续因正式副本已有效不会重复覆盖。 */
        object RestoreFormalManifestPending : RestoreOutcome()
        /** 备份无效、恢复失败或不可确认：保留备份并提示。 */
        object KeepAndNotify : RestoreOutcome()
        /** 清单损坏/截断/无法验证：禁止任何删除或覆盖，保持全部备份保护状态。 */
        object ManifestCorruptProtect : RestoreOutcome()
    }

    /**
     * 供恢复流程实际调用的状态闭环决策：
     * 清单损坏 → 全面保护；正式有效 → 仅清理冗余备份；正式无效且备份有效且恢复成功 → 结算；
     * 恢复成功但清单结算失败 → 保留保护并提示，绝不重复覆盖正式文件。
     */
    fun recoveryOutcome(
        manifestCorrupt: Boolean,
        hasPending: Boolean,
        formalValid: Boolean,
        backupValid: Boolean,
        restoreApplied: Boolean,
        manifestPersisted: Boolean,
    ): RestoreOutcome = when {
        manifestCorrupt -> RestoreOutcome.ManifestCorruptProtect
        !hasPending -> RestoreOutcome.Idle
        !backupValid -> RestoreOutcome.KeepAndNotify
        formalValid -> if (manifestPersisted) RestoreOutcome.DeleteRedundantBackup else RestoreOutcome.KeepAndNotify
        !restoreApplied -> RestoreOutcome.KeepAndNotify
        manifestPersisted -> RestoreOutcome.RestoreFormal
        else -> RestoreOutcome.RestoreFormalManifestPending
    }
}
