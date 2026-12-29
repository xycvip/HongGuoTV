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

    private fun u64(buf: ByteArray, off: Int): Long =
        u32(buf, off) or (u32(buf, off + 4) shl 32)

    /**
     * 兼容性优先的 APK 结构完整性校验（纯 JVM，可通过随机读取适配文件与 MediaStore fd）：
     * - 校验 EOCD / 中央目录边界、条目数、文件名与本地文件头一致；
     * - 逐条目流式解压并校验 CRC32 与解压长度，发现截断、坏块、伪造头一律拒绝；
     * - 要求包含 AndroidManifest.xml 与 classes*.dex；
     * - 只拒绝 32 位字段无法解析的 ZIP64 哨兵（Android 6 无法安装的真正 ZIP64 包）；
     *   对 32 位字段未溢出、仅附带 ZIP64 extra / locator 的常规 APK 保持兼容；
     * - 要求存在 v1 签名文件对（META-INF 目录下 .SF 与 .RSA/DSA/EC，大小写不敏感）或
     *   结构合法的 v2/v3 APK Signing Block（允许自定义 ID-value pair 出现在签名 pair 之前）；
     *   签名密码学真伪、证书链与包名一致性由 Android PackageManager 最终裁决（Android 6–9
     *   通过 GET_SIGNATURES / signingInfo.apkContentsSigners 读取证书）。
     *
     * 兼容原则：宁可把无法确定的包交给系统安装器/包名签名校验裁决，也不因自研结构推断
     * 误拦截正常 APK（尤其是 Android 6 的公共目录 file:// 安装与备份恢复路径）。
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
        // 仅拒绝 32 位字段无法解析的 ZIP64 哨兵：这类包必须依赖 64 位字段，Android 6 无法安装。
        // 仅带 ZIP64 extra/locator 但 32 位字段未溢出的常规 APK 仍按标准 32 位偏移解析，不得误杀。
        if (entriesOnDisk == 0xFFFF || totalEntries == 0xFFFF ||
            cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL
        ) return false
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
            if (name.startsWith("META-INF/", ignoreCase = true)) {
                val base = name.substringAfterLast('/')
                val upper = base.uppercase(java.util.Locale.ROOT)
                val certExt = listOf(".RSA", ".DSA", ".EC").firstOrNull { upper.endsWith(it) }
                if (certExt != null) {
                    val sigName = "META-INF/" + base.dropLast(certExt.length) + ".SF"
                    if (names.any { it.equals(sigName, ignoreCase = true) } ||
                        cd.containsSignatureFile(sigName, offset, totalEntries, ignoreCase = true)
                    ) hasV1Signature = true
                }
            }
            if (method != 0 && method != 8) return false
            if (method == 0 && compSize != uncompSize) return false
            // 仅拒绝必须依赖 64 位字段的哨兵；非溢出条目即使带 ZIP64 extra 也按 32 位值正常解析。
            if (compSize == 0xFFFFFFFFL || uncompSize == 0xFFFFFFFFL || localOffset == 0xFFFFFFFFL) return false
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

        // 3) v2/v3 APK Signing Block 结构校验（仅确认块与签名 ID 存在；
        //    证书链/签名密码学真伪与是否与本应用一致，由 Android PackageManager 最终裁决）。
        //    官方格式：8 字节 size（不含本字段）| ID-value pairs | 8 字节同值 size | 16 字节 magic，
        //    因此块起点 = cdOffset - footerSize - 8。
        var hasV2OrV3Block = false
        if (cdOffset >= 40L) {
            val tailBlock = ByteArray(24)
            if (readFully(cdOffset - 24L, tailBlock, 0, 24) &&
                APK_SIGNING_BLOCK_MAGIC.contentEquals(tailBlock.copyOfRange(8, 24))
            ) {
                val footerSize = u64(tailBlock, 0)
                if (footerSize in 32L..(cdOffset - 8L)) {
                    val blockStart = cdOffset - footerSize - 8L
                    val head = ByteArray(8)
                    if (readFully(blockStart, head, 0, 8) && u64(head, 0) == footerSize) {
                        // 遍历全部 ID-value pair：规范允许自定义/渠道 pair 出现在 v2/v3 签名 pair 之前，
                        // 强制「首个 pair 必须是签名 ID」会误拦截正常商业渠道包。
                        // pair 结构：8 字节 pairLen（含 4 字节 ID）+ 4 字节 ID + value。
                        var pairPos = blockStart + 8L
                        // footerSize 不含开头 8 字节 size，但含尾部 8 字节 size + 16 字节 magic；
                        // pairs 区从 blockStart + 8 起，结束位置 = blockStart + footerSize - 16。
                        val pairsEnd = blockStart + footerSize - 16L
                        val pairHead = ByteArray(12)
                        while (pairPos + 12L <= pairsEnd) {
                            if (!readFully(pairPos, pairHead, 0, 12)) break
                            val pairLen = u64(pairHead, 0)
                            // pairLen 不含开头的 8 字节长度字段，整体步进为 8 + pairLen。
                            if (pairLen < 4L || pairPos + 8L + pairLen > pairsEnd) break
                            if (u32(pairHead, 8) in SIGNING_BLOCK_IDS) {
                                hasV2OrV3Block = true
                                break
                            }
                            pairPos += 8L + pairLen
                        }
                    }
                }
            }
        }
        return hasV1Signature || hasV2OrV3Block
    }

    private val SIGNING_BLOCK_IDS = setOf(
        0x7109871aL, // APK Signature Scheme v2
        0xf05368c0L, // APK Signature Scheme v3
        0x1b93ad61L, // APK Signature Scheme v3.1
    )

    /** v1 签名 .SF 可能排在 .RSA 之后：在中央目录中按名称查找，避免条目顺序依赖与大小写差异。 */
    private fun ByteArray.containsSignatureFile(
        target: String,
        currentOffset: Int,
        totalEntries: Int,
        ignoreCase: Boolean,
    ): Boolean {
        var off = 0
        var seen = 0
        while (seen < totalEntries && off + 46 <= size) {
            if (u32(this, off) != 0x02014b50L) return false
            val nameLen = u16(this, off + 28)
            val next = off + 46L + nameLen + u16(this, off + 30) + u16(this, off + 32)
            if (next > size) return false
            if (off != currentOffset &&
                String(this, off + 46, nameLen, Charsets.UTF_8).equals(target, ignoreCase = true)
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
