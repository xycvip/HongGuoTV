// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.File
import java.io.RandomAccessFile
import java.util.zip.CRC32
import java.util.zip.Inflater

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

    /** 单 APK 字节上限，防止异常巨型文件拖垮校验。 */
    const val MAX_APK_BYTES = 512L * 1024 * 1024
    private const val MAX_CENTRAL_DIRECTORY_BYTES = 64L * 1024 * 1024
    private const val MAX_UNCOMPRESSED_BYTES = 512L * 1024 * 1024
    private val APK_SIGNING_BLOCK_MAGIC = "APK Sig Block 42".toByteArray(Charsets.US_ASCII)

    private fun u16(buf: ByteArray, off: Int): Int =
        (buf[off].toInt() and 0xFF) or ((buf[off + 1].toInt() and 0xFF) shl 8)

    private fun u32(buf: ByteArray, off: Int): Long =
        (buf[off].toLong() and 0xFFL) or
            ((buf[off + 1].toLong() and 0xFFL) shl 8) or
            ((buf[off + 2].toLong() and 0xFFL) shl 16) or
            ((buf[off + 3].toLong() and 0xFFL) shl 24)

    /**
     * 可靠的 APK 结构完整性校验（纯 JVM，可通过随机读取适配文件与 MediaStore fd）：
     * - 校验 EOCD / 中央目录边界、条目数、文件名与本地文件头一致；
     * - 逐条目流式解压并校验 CRC32 与解压长度，发现截断、坏块、伪造头一律拒绝；
     * - 要求包含 AndroidManifest.xml 与 classes*.dex；
     * - 要求存在 v1 签名文件对（META-INF 目录下 .SF 与 .RSA/DSA/EC）或 v2/v3 APK Signing Block；
     *   签名证书是否属于本应用仍须由 Android PackageManager 进一步核验。
     */
    fun isValidApkArchive(
        size: Long,
        readAt: (position: Long, buf: ByteArray, offset: Int, length: Int) -> Int,
    ): Boolean = try {
        isValidApkArchiveInternal(size, readAt)
    } catch (_: Exception) {
        // 包括 Inflater 的 DataFormatException：任何损坏都必须表现为无效，绝不向外抛异常。
        false
    }

    private fun isValidApkArchiveInternal(
        size: Long,
        readAt: (position: Long, buf: ByteArray, offset: Int, length: Int) -> Int,
    ): Boolean {
        if (size < 22L || size > MAX_APK_BYTES) return false

        fun readFully(position: Long, buf: ByteArray, offset: Int, length: Int): Boolean {
            var done = 0
            while (done < length) {
                val pos = position + done
                if (pos < 0 || pos >= size) return false
                val n = try {
                    readAt(pos, buf, offset + done, length - done)
                } catch (_: Exception) {
                    return false
                }
                if (n <= 0) return false
                done += n
            }
            return true
        }

        // 1) 定位并校验 EOCD（ZIP 注释最长 65535 字节）。
        val tailLen = minOf(size, 65_557L).toInt()
        val tailStart = size - tailLen
        val tail = ByteArray(tailLen)
        if (!readFully(tailStart, tail, 0, tailLen)) return false
        var eocd = -1
        for (i in tailLen - 22 downTo 0) {
            if (tail[i] == 0x50.toByte() && tail[i + 1] == 0x4B.toByte() &&
                tail[i + 2] == 0x05.toByte() && tail[i + 3] == 0x06.toByte() &&
                tailStart + i + 22 + u16(tail, i + 20) == size
            ) {
                eocd = i
                break
            }
        }
        if (eocd < 0) return false
        val eocdPos = tailStart + eocd
        val entriesOnDisk = u16(tail, eocd + 8)
        val totalEntries = u16(tail, eocd + 10)
        val cdSize = u32(tail, eocd + 12)
        val cdOffset = u32(tail, eocd + 16)
        if (entriesOnDisk == 0 || entriesOnDisk != totalEntries) return false
        if (cdSize <= 0L || cdSize > MAX_CENTRAL_DIRECTORY_BYTES) return false
        if (cdOffset < 0L || cdOffset + cdSize != eocdPos) return false

        // 2) 解析中央目录并逐条目验证本地头与压缩数据 CRC32。
        val cd = ByteArray(cdSize.toInt())
        if (!readFully(cdOffset, cd, 0, cd.size)) return false
        val names = HashSet<String>(totalEntries)
        var offset = 0
        var hasManifest = false
        var hasDex = false
        var hasV1Signature = false
        var uncompressedTotal = 0L
        val inBuf = ByteArray(32 * 1024)
        val outBuf = ByteArray(32 * 1024)
        var count = 0
        while (count < totalEntries) {
            if (offset + 46 > cd.size) return false
            if (u32(cd, offset) != 0x02014b50L) return false
            val method = u16(cd, offset + 10)
            val entryCrc = u32(cd, offset + 16)
            val compSize = u32(cd, offset + 20)
            val uncompSize = u32(cd, offset + 24)
            val nameLen = u16(cd, offset + 28)
            val extraLen = u16(cd, offset + 30)
            val commentLen = u16(cd, offset + 32)
            val localOffset = u32(cd, offset + 42)
            val recordEnd = offset + 46L + nameLen + extraLen + commentLen
            if (recordEnd > cd.size) return false
            val name = String(cd, offset + 46, nameLen, Charsets.UTF_8)
            if (name.isEmpty() || name.startsWith("/") || name.split('/').contains("..")) return false
            if (!names.add(name)) return false
            if (name == "AndroidManifest.xml") hasManifest = true
            if (Regex("^classes(?:[0-9]+)?\\.dex$").matches(name)) hasDex = true
            if (name.startsWith("META-INF/")) {
                val base = name.substringAfterLast('/')
                val certExt = listOf(".RSA", ".DSA", ".EC").firstOrNull { base.endsWith(it) }
                if (certExt != null) {
                    val sigName = "META-INF/" + base.removeSuffix(certExt) + ".SF"
                    if (sigName in names || cd.containsSignatureFile(sigName, offset, totalEntries)) hasV1Signature = true
                }
            }
            if (method != 0 && method != 8) return false
            if (method == 0 && compSize != uncompSize) return false
            if (localOffset < 0L || localOffset + 30L > cdOffset) return false
            val localHead = ByteArray(30)
            if (!readFully(localOffset, localHead, 0, 30)) return false
            if (u32(localHead, 0) != 0x04034b50L || u16(localHead, 26) != nameLen) return false
            val localName = ByteArray(nameLen)
            if (!readFully(localOffset + 30L, localName, 0, nameLen)) return false
            if (!localName.contentEquals(name.toByteArray(Charsets.UTF_8))) return false
            val dataStart = localOffset + 30L + nameLen + u16(localHead, 28)
            if (dataStart + compSize > cdOffset) return false
            uncompressedTotal += uncompSize
            if (uncompressedTotal > MAX_UNCOMPRESSED_BYTES) return false
            val crc = CRC32()
            if (method == 0) {
                var remaining = compSize
                var pos = dataStart
                while (remaining > 0) {
                    val want = minOf(inBuf.size.toLong(), remaining).toInt()
                    if (!readFully(pos, inBuf, 0, want)) return false
                    crc.update(inBuf, 0, want)
                    pos += want
                    remaining -= want
                }
                if (crc.value != entryCrc) return false
            } else {
                // ZIP DEFLATE 是裸 deflate 流，必须 nowrap=true，否则 zlib 头校验必失败。
                val inflater = Inflater(true)
                try {
                    var remaining = compSize
                    var pos = dataStart
                    var produced = 0L
                    while (remaining > 0) {
                        val want = minOf(inBuf.size.toLong(), remaining).toInt()
                        if (!readFully(pos, inBuf, 0, want)) return false
                        pos += want
                        remaining -= want
                        inflater.setInput(inBuf, 0, want)
                        while (!inflater.finished()) {
                            val n = inflater.inflate(outBuf)
                            if (n <= 0) {
                                if (inflater.needsInput()) break
                                return false
                            }
                            produced += n
                            if (produced > MAX_UNCOMPRESSED_BYTES) return false
                            crc.update(outBuf, 0, n)
                        }
                    }
                    if (!inflater.finished() || produced != uncompSize || crc.value != entryCrc) return false
                } finally {
                    inflater.end()
                }
            }
            offset = recordEnd.toInt()
            count++
        }
        if (offset != cd.size || !hasManifest || !hasDex) return false

        // 3) v2/v3 APK Signing Block 校验（签名证书真伪由 PackageManager 最终判定）。
        var hasV2OrV3Block = false
        if (cdOffset >= 32L) {
            val tailBlock = ByteArray(24)
            if (readFully(cdOffset - 24L, tailBlock, 0, 24) &&
                APK_SIGNING_BLOCK_MAGIC.contentEquals(tailBlock.copyOfRange(8, 24))
            ) {
                val blockSize = u32(tailBlock, 0)
                if (blockSize in 32L..cdOffset) {
                    val head = ByteArray(8)
                    hasV2OrV3Block = readFully(cdOffset - blockSize, head, 0, 8) && u32(head, 0) == blockSize
                }
            }
        }
        return hasV1Signature || hasV2OrV3Block
    }

    /** v1 签名 .SF 可能排在 .RSA 之后：在中央目录中按名称查找，避免条目顺序依赖。 */
    private fun ByteArray.containsSignatureFile(target: String, currentOffset: Int, totalEntries: Int): Boolean {
        var off = 0
        var seen = 0
        while (seen < totalEntries && off + 46 <= size) {
            if (u32(this, off) != 0x02014b50L) return false
            val nameLen = u16(this, off + 28)
            val next = off + 46L + nameLen + u16(this, off + 30) + u16(this, off + 32)
            if (next > size) return false
            if (off != currentOffset &&
                nameLen == target.length &&
                String(this, off + 46, nameLen, Charsets.UTF_8) == target
            ) return true
            off = next.toInt()
            seen++
        }
        return false
    }

    /** 文件路径 APK 结构校验；fd 与异常全部在方法内关闭/吞掉，调用方只取布尔结果。 */
    fun isValidApkFile(file: File): Boolean {
        if (!file.isFile) return false
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                isValidApkArchive(raf.length()) { position, buf, offset, length ->
                    raf.seek(position)
                    raf.read(buf, offset, length)
                }
            }
        }.getOrDefault(false)
    }

    /** 解析跨进程待恢复清单；过滤空白与非法文件名，避免被篡改的清单污染保护集合。 */
    fun parsePendingRestoreNames(text: String): Set<String> =
        text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && FILE_NAME_SAFE.matches(it) }
            .toSet()

    private val FILE_NAME_SAFE = Regex("^[A-Za-z0-9._\\-\\u4e00-\\u9fff]+$")

    /**
     * 跨进程清单原子写入：先写同目录临时文件再 rename；rename 失败时尝试覆盖原文件，
     * 绝不先删原清单。任何异常都返回 false，不吞掉持久化失败。
     */
    fun writePendingRestoreManifest(file: File, names: Set<String>): Boolean {
        val parent = file.parentFile ?: return false
        val content = names.sorted().joinToString("\n") + if (names.isEmpty()) "" else "\n"
        val tmp = File(parent, file.name + ".tmp")
        return try {
            tmp.writeText(content)
            if (tmp.renameTo(file)) return true
            if (file.isFile) {
                file.writeText(content)
                runCatching { tmp.delete() }
                true
            } else {
                runCatching { tmp.delete() }
                false
            }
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
}
