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

    @Test fun zip64IsRejectedAndV2SigningBlockStructureIsValidated() {
        val base = minimalApk(includeSignature = false)
        var eocd = -1
        for (i in base.size - 22 downTo 0) {
            if (base[i] == 0x50.toByte() && base[i + 1] == 0x4B.toByte() &&
                base[i + 2] == 0x05.toByte() && base[i + 3] == 0x06.toByte()) { eocd = i; break }
        }
        assertTrue(eocd > 0)
        fun u32(buf: ByteArray, off: Int): Int =
            (buf[off].toInt() and 0xFF) or ((buf[off + 1].toInt() and 0xFF) shl 8) or
                ((buf[off + 2].toInt() and 0xFF) shl 16) or ((buf[off + 3].toInt() and 0xFF) shl 24)
        fun putU32(buf: ByteArray, off: Int, value: Int) {
            buf[off] = (value and 0xFF).toByte()
            buf[off + 1] = ((value ushr 8) and 0xFF).toByte()
            buf[off + 2] = ((value ushr 16) and 0xFF).toByte()
            buf[off + 3] = ((value ushr 24) and 0xFF).toByte()
        }
        fun putU64(buf: ByteArray, off: Int, value: Long) {
            putU32(buf, off, value.toInt())
            putU32(buf, off + 4, (value ushr 32).toInt())
        }
        val cdOffset = u32(base, eocd + 16)

        fun withSigningBlock(pairId: Int): ByteArray {
            val value = ByteArray(8) { 0x11 }
            val pairs = ByteArray(12 + value.size)
            putU64(pairs, 0, (4L + value.size))
            putU32(pairs, 8, pairId)
            System.arraycopy(value, 0, pairs, 12, value.size)
            val footerSize = 8L + pairs.size + 16L
            val block = ByteArray(8 + pairs.size + 8 + 16)
            putU64(block, 0, footerSize)
            System.arraycopy(pairs, 0, block, 8, pairs.size)
            putU64(block, 8 + pairs.size, footerSize)
            "APK Sig Block 42".toByteArray(Charsets.US_ASCII).copyInto(block, 16 + pairs.size)
            val out = base.copyOf(base.size + block.size)
            System.arraycopy(base, cdOffset, out, cdOffset + block.size, base.size - cdOffset)
            System.arraycopy(block, 0, out, cdOffset, block.size)
            val newEocd = eocd + block.size
            putU32(out, newEocd + 16, cdOffset + block.size)
            return out
        }

        assertTrue("v2 签名块结构合法的 APK 应通过", check(withSigningBlock(0x7109871a)))
        assertFalse("只有非签名 ID 的伪造签名块不得通过", check(withSigningBlock(0x42726577)))
        val zip64 = base.copyOf()
        putU32(zip64, eocd + 8, 0xFFFF)
        assertFalse("ZIP64 哨兵必须明确拒绝", check(zip64))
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

    private fun minimalApkWithSignatures(vararg names: String, zip64Extra: Boolean = false): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            fun put(name: String, content: String, extra: ByteArray? = null) {
                val entry = ZipEntry(name)
                if (extra != null) entry.extra = extra
                zip.putNextEntry(entry)
                zip.write(content.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            put("AndroidManifest.xml", "manifest", if (zip64Extra) byteArrayOf(0x01, 0x00, 0x00, 0x00) else null)
            put("classes.dex", "dex\n035\u0000")
            names.forEach { put(it, "fake-signature-material") }
        }
        return out.toByteArray()
    }

    @Test fun lowercaseV1SignatureAndNonOverflowZip64ExtraDoNotRejectValidApk() {
        assertTrue("v1 签名扩展名大小写不敏感（Android JarVerifier 亦如此）",
            check(minimalApkWithSignatures("META-INF/cert.sf", "META-INF/cert.rsa")))
        assertTrue("签名文件顺序不影响 v1 识别",
            check(minimalApkWithSignatures("META-INF/CERT.RSA", "META-INF/CERT.SF")))
        assertTrue("32 位字段未溢出的 ZIP64 extra 不应误杀正常 APK",
            check(minimalApkWithSignatures("META-INF/CERT.SF", "META-INF/CERT.RSA", zip64Extra = true)))
        val corrupted = minimalApkWithSignatures("META-INF/CERT.SF", "META-INF/CERT.RSA", zip64Extra = true)
        corrupted[55] = (corrupted[55].toInt() xor 0xFF).toByte()
        assertFalse("放宽 ZIP64 extra 兼容不得放松 CRC/解压损坏检查", check(corrupted))
    }

    @Test fun v2SigningBlockAllowsCustomPairsBeforeSignaturePair() {
        val base = minimalApk(includeSignature = false)
        var eocd = -1
        for (i in base.size - 22 downTo 0) {
            if (base[i] == 0x50.toByte() && base[i + 1] == 0x4B.toByte() &&
                base[i + 2] == 0x05.toByte() && base[i + 3] == 0x06.toByte()) { eocd = i; break }
        }
        assertTrue(eocd > 0)
        fun u32(buf: ByteArray, off: Int): Int =
            (buf[off].toInt() and 0xFF) or ((buf[off + 1].toInt() and 0xFF) shl 8) or
                ((buf[off + 2].toInt() and 0xFF) shl 16) or ((buf[off + 3].toInt() and 0xFF) shl 24)
        fun putU32(buf: ByteArray, off: Int, value: Int) {
            buf[off] = (value and 0xFF).toByte()
            buf[off + 1] = ((value ushr 8) and 0xFF).toByte()
            buf[off + 2] = ((value ushr 16) and 0xFF).toByte()
            buf[off + 3] = ((value ushr 24) and 0xFF).toByte()
        }
        fun putU64(buf: ByteArray, off: Int, value: Long) {
            putU32(buf, off, value.toInt())
            putU32(buf, off + 4, (value ushr 32).toInt())
        }
        val cdOffset = u32(base, eocd + 16)

        fun withPairs(vararg pairIds: Long): ByteArray {
            val pairBytes = pairIds.flatMap { id ->
                val value = ByteArray(8) { 0x22 }
                val pair = ByteArray(12 + value.size)
                putU64(pair, 0, (4L + value.size))
                putU32(pair, 8, id.toInt())
                value.copyInto(pair, 12)
                pair.toList()
            }.toByteArray()
            val footerSize = 8L + pairBytes.size + 16L
            val block = ByteArray(8 + pairBytes.size + 8 + 16)
            putU64(block, 0, footerSize)
            pairBytes.copyInto(block, 8)
            putU64(block, 8 + pairBytes.size, footerSize)
            "APK Sig Block 42".toByteArray(Charsets.US_ASCII).copyInto(block, 16 + pairBytes.size)
            val out = base.copyOf(base.size + block.size)
            System.arraycopy(base, cdOffset, out, cdOffset + block.size, base.size - cdOffset)
            System.arraycopy(block, 0, out, cdOffset, block.size)
            val newEocd = eocd + block.size
            putU32(out, newEocd + 16, cdOffset + block.size)
            return out
        }

        assertTrue("渠道自定义 pair 在签名 pair 之前的合法 v2 APK 不得被误拦",
            check(withPairs(0x42726577L, 0x7109871aL)))
        assertTrue("v3 签名 ID 应被识别", check(withPairs(0x42726577L, 0xf05368c0L)))
        assertFalse("只有非签名 ID 的伪造块仍须拒绝", check(withPairs(0x42726577L, 0x6d617970L)))
    }
}
