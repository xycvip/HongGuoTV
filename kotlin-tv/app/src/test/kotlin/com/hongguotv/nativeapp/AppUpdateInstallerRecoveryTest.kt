package com.hongguotv.nativeapp

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.os.Environment
import androidx.test.core.app.ApplicationProvider
import com.hongguotv.core.ApkBackupPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random

/**
 * 覆盖 AppUpdateInstaller 恢复闭环（File 路径，API 24–28）：
 * 正式文件有效性判定、备份恢复、连续启动/重复恢复、清单损坏、清单删除失败与无效备份保护。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AppUpdateInstallerRecoveryTest {

    private lateinit var base: Context
    private lateinit var manifest: File
    private lateinit var mediaDir: File
    private lateinit var installedSignatures: Array<Signature>

    @Before
    fun setUp() {
        base = ApplicationProvider.getApplicationContext()
        mediaDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "红果TV")
            .apply { mkdirs() }
        mediaDir.listFiles()?.forEach { runCatching { it.deleteRecursively() } }
        manifest = File(base.filesDir, "pending_restore_names.txt")
        runCatching { manifest.delete() }
        runCatching { File(base.filesDir, "pending_restore_names.txt.tmp").deleteRecursively() }
        AppUpdateInstaller.candidateIdentityCheck = null
        resetInstaller()
        @Suppress("DEPRECATION")
        installedSignatures = arrayOf(Signature(byteArrayOf(0x11, 0x22, 0x33)))
        shadowOf(base.packageManager).installPackage(PackageInfo().apply {
            packageName = base.packageName
            @Suppress("DEPRECATION")
            versionCode = 100
            @Suppress("DEPRECATION")
            signatures = installedSignatures
        })
    }

    private fun resetInstaller() {
        fun field(name: String): java.lang.reflect.Field =
            AppUpdateInstaller.javaClass.getDeclaredField(name).apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (field("pendingRestoreNames").get(AppUpdateInstaller) as MutableSet<String>).clear()
        (field("pendingRestoreLoaded").get(AppUpdateInstaller) as java.util.concurrent.atomic.AtomicBoolean).set(false)
        field("manifestCorrupt").setBoolean(AppUpdateInstaller, false)
        field("lastRestoreNotice").set(AppUpdateInstaller, null)
    }

    private fun setManifest(vararg names: String) {
        assertTrue(ApkBackupPolicy.writePendingRestoreManifest(manifest, names.toSet()))
    }

    /** 构造最小合法 APK，并让 PackageManager 视其为本应用有效安装包。 */
    private fun validApk(name: String, versionCode: Int = 101): File {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            val entries = linkedMapOf(
                "AndroidManifest.xml" to "manifest".toByteArray(),
                "classes.dex" to "dex\n035\u0000".toByteArray(),
                "META-INF/CERT.SF" to "Signature-Version: 1.0\n".toByteArray(),
                "META-INF/CERT.RSA" to "certificate".toByteArray(),
            )
            for ((entryName, data) in entries) {
                zip.putNextEntry(ZipEntry(entryName).apply {
                    method = ZipEntry.STORED
                    size = data.size.toLong()
                    compressedSize = data.size.toLong()
                    crc = CRC32().apply { update(data) }.value
                })
                zip.write(data)
                zip.closeEntry()
            }
        }
        val file = File(mediaDir, name)
        file.writeBytes(out.toByteArray())
        registerArchiveIdentity(file, versionCode)
        return file
    }

    /** 真实 Android 按内容解析 APK；Robolectric 按路径匹配，故恢复目标路径也需预注册身份。 */
    private fun registerArchiveIdentity(
        file: File,
        versionCode: Int = 101,
        packageName: String = base.packageName,
        signatures: Array<Signature> = installedSignatures,
    ) {
        shadowOf(base.packageManager).setPackageArchiveInfo(file.path, PackageInfo().apply {
            this.packageName = packageName
            @Suppress("DEPRECATION")
            this.versionCode = versionCode
            @Suppress("DEPRECATION")
            this.signatures = signatures
        })
    }

    private fun brokenApk(name: String): File = File(mediaDir, name).apply {
        writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04) + Random.nextBytes(64))
    }

    @Test
    fun formalValidDeletesRedundantBackupAndRepeatedStartupIsIdempotent() {
        val formal = validApk("HongGuoTV-update.apk")
        val backup = validApk("HongGuoTV-update.apk.100.old")
        setManifest(backup.name)

        AppUpdateInstaller.recoverPendingBackups(base)
        assertFalse("正式有效时冗余备份应被删除", backup.exists())
        assertTrue("正式副本必须保留", formal.exists())
        assertEquals(ApkBackupPolicy.ManifestRead.Ok(emptySet()), ApkBackupPolicy.readPendingRestoreManifest(manifest))
        assertEquals(null, AppUpdateInstaller.consumeRestoreNotice())

        // 连续启动 / 重复恢复不得破坏正式文件
        AppUpdateInstaller.recoverPendingBackups(base)
        AppUpdateInstaller.recoverPendingBackups(base)
        assertTrue(formal.exists())
        assertEquals(null, AppUpdateInstaller.consumeRestoreNotice())
    }

    @Test
    fun formalInvalidWithValidBackupRestoresAndSurvivesRepeatedRecovery() {
        val broken = brokenApk("HongGuoTV-update.apk")
        val brokenBytes = broken.readBytes()
        val backup = validApk("HongGuoTV-update.apk.100.restore")
        val backupBytes = backup.readBytes()
        setManifest(backup.name)
        // Robolectric 按路径缓存 PackageArchiveInfo，无法像真实系统那样随内容变化更新解析结果；
        // 此处仅针对本用例用 JDK ZipFile 代替系统解析，验证恢复闭环。
        AppUpdateInstaller.candidateIdentityCheck = { _, path ->
            runCatching {
                java.util.zip.ZipFile(path).use { it.getEntry("AndroidManifest.xml") != null }
            }.getOrDefault(false)
        }
        try {
            AppUpdateInstaller.recoverPendingBackups(base)
            val restored = File(mediaDir, "HongGuoTV-update.apk")
            assertTrue("有效备份应恢复为正式副本", restored.exists())
            assertFalse("损坏正式内容应被替换", restored.readBytes().contentEquals(brokenBytes))
            assertTrue(restored.readBytes().contentEquals(backupBytes))
            assertEquals(ApkBackupPolicy.ManifestRead.Ok(emptySet()), ApkBackupPolicy.readPendingRestoreManifest(manifest))
            assertEquals(null, AppUpdateInstaller.consumeRestoreNotice())

            // 重复恢复：正式副本已有效，不得反复覆盖
            val contentAfterFirst = restored.readBytes()
            AppUpdateInstaller.recoverPendingBackups(base)
            assertTrue(restored.readBytes().contentEquals(contentAfterFirst))
            assertEquals(null, AppUpdateInstaller.consumeRestoreNotice())
        } finally {
            AppUpdateInstaller.candidateIdentityCheck = null
        }
    }

    @Test
    fun manifestWriteFailureAfterRestorePreventsFormalOverwriteOnNextStartup() {
        val broken = brokenApk("HongGuoTV-update.apk")
        val backup = validApk("HongGuoTV-update.apk.100.old")
        val backupBytes = backup.readBytes()
        setManifest(backup.name)
        // 临时文件占位为目录：读取清单正常，但原子写入必然失败，模拟清单删除/落盘失败。
        File(base.filesDir, "pending_restore_names.txt.tmp").apply {
            assertTrue(mkdirs())
            File(this, "blocker").writeText("occupied")
        }
        // 同上一用例：Robolectric 按路径缓存解析结果，用 JDK ZipFile 模拟内容解析成败。
        AppUpdateInstaller.candidateIdentityCheck = { _, path ->
            runCatching {
                java.util.zip.ZipFile(path).use { it.getEntry("AndroidManifest.xml") != null }
            }.getOrDefault(false)
        }
        try {
            AppUpdateInstaller.recoverPendingBackups(base)
            val restored = File(mediaDir, "HongGuoTV-update.apk")
            assertTrue("恢复已生效", restored.exists())
            val restoredBytes = restored.readBytes()
            assertTrue("正式副本应已被有效备份替换", restoredBytes.contentEquals(backupBytes))
            assertNotNull("清单落盘失败必须给出提示", AppUpdateInstaller.consumeRestoreNotice())
            assertEquals(
                "清单必须保持旧保护记录",
                ApkBackupPolicy.ManifestRead.Ok(setOf(backup.name)),
                ApkBackupPolicy.readPendingRestoreManifest(manifest),
            )

            // 连续启动后正式文件有效，不得因清单未结算而重复覆盖正式文件
            AppUpdateInstaller.recoverPendingBackups(base)
            assertTrue(restored.readBytes().contentEquals(restoredBytes))
            assertNotNull(AppUpdateInstaller.consumeRestoreNotice())
        } finally {
            AppUpdateInstaller.candidateIdentityCheck = null
        }
    }

    @Test
    fun corruptManifestProtectsAllBackupsAcrossRestarts() {
        val broken = brokenApk("HongGuoTV-update.apk")
        val backup = validApk("HongGuoTV-update.apk.100.restore")
        manifest.writeText("HongGuoTV-update.apk.100.restore\nCORRUPT")

        repeat(2) {
            AppUpdateInstaller.recoverPendingBackups(base)
            assertTrue("清单损坏时必须保留全部备份", backup.exists())
            assertTrue("清单损坏时不得覆盖正式文件", broken.exists())
            assertNotNull("清单损坏必须提示用户", AppUpdateInstaller.consumeRestoreNotice())
        }
    }

    @Test
    fun unverifiableBackupIsKeptAndNotRestored() {
        val backup = brokenApk("HongGuoTV-update.apk.100.old")
        setManifest(backup.name)

        AppUpdateInstaller.recoverPendingBackups(base)
        assertTrue("无效备份必须保留", backup.exists())
        assertFalse("不得生成正式文件", File(mediaDir, "HongGuoTV-update.apk").exists())
        assertNotNull("必须提示待恢复备份", AppUpdateInstaller.consumeRestoreNotice())
        assertEquals(
            ApkBackupPolicy.ManifestRead.Ok(setOf(backup.name)),
            ApkBackupPolicy.readPendingRestoreManifest(manifest),
        )
    }

    @Test
    fun truncatedBackupCannotBeRestoredAndKeepsOriginalBackup() {
        val source = validApk("source.apk.ignored")
        val truncated = File(mediaDir, "HongGuoTV-update.apk.100.restore").apply {
            writeBytes(source.readBytes().copyOf(source.length().toInt() / 2))
        }
        val bytes = truncated.readBytes()
        setManifest(truncated.name)

        AppUpdateInstaller.recoverPendingBackups(base)
        assertTrue("截断备份必须保留", truncated.exists())
        assertTrue("截断备份内容不得改动", truncated.readBytes().contentEquals(bytes))
        assertFalse("PackageManager 无法解析的 APK 不得恢复", File(mediaDir, "HongGuoTV-update.apk").exists())
        assertNotNull("必须提示待恢复备份", AppUpdateInstaller.consumeRestoreNotice())
        assertEquals(
            ApkBackupPolicy.ManifestRead.Ok(setOf(truncated.name)),
            ApkBackupPolicy.readPendingRestoreManifest(manifest),
        )
    }

    @Test
    fun mismatchedPackageNameBackupCannotBeRestoredAndKeepsOriginalBackup() {
        val backup = validApk("HongGuoTV-update.apk.100.restore")
        registerArchiveIdentity(backup, packageName = "com.other.app")
        val bytes = backup.readBytes()
        setManifest(backup.name)

        AppUpdateInstaller.recoverPendingBackups(base)
        assertTrue("包名不一致的备份必须保留", backup.exists())
        assertTrue("备份内容不得改动", backup.readBytes().contentEquals(bytes))
        assertFalse("包名不一致的 APK 不得恢复", File(mediaDir, "HongGuoTV-update.apk").exists())
        assertNotNull("必须提示待恢复备份", AppUpdateInstaller.consumeRestoreNotice())
        assertEquals(
            ApkBackupPolicy.ManifestRead.Ok(setOf(backup.name)),
            ApkBackupPolicy.readPendingRestoreManifest(manifest),
        )
    }

    @Test
    fun mismatchedSignatureBackupCannotBeRestoredAndKeepsOriginalBackup() {
        val backup = validApk("HongGuoTV-update.apk.100.restore")
        @Suppress("DEPRECATION")
        registerArchiveIdentity(
            backup,
            signatures = arrayOf(Signature(byteArrayOf(0x99.toByte(), 0x88.toByte(), 0x77.toByte()))),
        )
        val bytes = backup.readBytes()
        setManifest(backup.name)

        AppUpdateInstaller.recoverPendingBackups(base)
        assertTrue("签名不一致的备份必须保留", backup.exists())
        assertTrue("备份内容不得改动", backup.readBytes().contentEquals(bytes))
        assertFalse("签名不一致的 APK 不得恢复", File(mediaDir, "HongGuoTV-update.apk").exists())
        assertNotNull("必须提示待恢复备份", AppUpdateInstaller.consumeRestoreNotice())
        assertEquals(
            ApkBackupPolicy.ManifestRead.Ok(setOf(backup.name)),
            ApkBackupPolicy.readPendingRestoreManifest(manifest),
        )
    }
}
