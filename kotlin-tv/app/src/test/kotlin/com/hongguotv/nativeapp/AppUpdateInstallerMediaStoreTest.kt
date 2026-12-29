package com.hongguotv.nativeapp

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import com.hongguotv.core.ApkBackupPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random

/**
 * 覆盖 API 29+ MediaStore 异常分支：查询失败、条目改名/更新失败、文件打开失败时，
 * 恢复流程必须保留备份与持久化清单并提示用户，不得误删或损坏正式条目。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppUpdateInstallerMediaStoreTest {

    private lateinit var base: Context
    private lateinit var manifest: File
    private lateinit var mediaDir: File

    @Before
    fun setUp() {
        base = ApplicationProvider.getApplicationContext()
        mediaDir = File(base.filesDir, "fake-public-download").apply { mkdirs() }
        mediaDir.listFiles()?.forEach { runCatching { it.deleteRecursively() } }
        manifest = File(base.filesDir, "pending_restore_names.txt")
        runCatching { manifest.delete() }
        runCatching { File(base.filesDir, "pending_restore_names.txt.tmp").deleteRecursively() }
        // Robolectric 的 PackageManager 不解析复制后的临时 APK 路径；此处用 JDK ZipFile 作为测试替身模拟系统解析成败。
        AppUpdateInstaller.candidateIdentityCheck = { _, path ->
            runCatching {
                java.util.zip.ZipFile(path).use { it.getEntry("AndroidManifest.xml") != null }
            }.getOrDefault(false)
        }
        fun field(name: String): java.lang.reflect.Field =
            AppUpdateInstaller.javaClass.getDeclaredField(name).apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (field("pendingRestoreNames").get(AppUpdateInstaller) as MutableSet<String>).clear()
        (field("pendingRestoreLoaded").get(AppUpdateInstaller) as java.util.concurrent.atomic.AtomicBoolean).set(false)
        field("manifestCorrupt").setBoolean(AppUpdateInstaller, false)
        field("lastRestoreNotice").set(AppUpdateInstaller, null)
        org.robolectric.Shadows.shadowOf(base.packageManager).installPackage(PackageInfo().apply {
            packageName = base.packageName
            longVersionCode = 100L
        })
    }

    @After
    fun tearDown() {
        AppUpdateInstaller.candidateIdentityCheck = null
    }

    private fun setManifest(vararg names: String) {
        assertTrue(ApkBackupPolicy.writePendingRestoreManifest(manifest, names.toSet()))
    }

    private fun validApkStructure(name: String): File {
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
        return File(mediaDir, name).apply { writeBytes(out.toByteArray()) }
    }

    private fun brokenApk(name: String): File = File(mediaDir, name).apply {
        writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04) + Random.nextBytes(64))
    }

    private data class MediaEntry(val id: Long, var name: String, var file: File)

    private inner class FakeMediaProvider(
        private val entries: MutableMap<Long, MediaEntry>,
    ) : ContentProvider() {
        var failUpdateNames = emptySet<String>()
        var failQuery = false
        var failOpenForNames = emptySet<String>()
        val attemptedUpdates = ArrayList<String>()

        override fun onCreate(): Boolean = true
        override fun getType(uri: Uri): String = "application/vnd.android.package-archive"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()

        override fun query(
            uri: Uri,
            projection: Array<String>?,
            selection: String?,
            selectionArgs: Array<String>?,
            sortOrder: String?,
        ): Cursor? {
            if (failQuery) throw IllegalStateException("MediaStore query failed")
            val cursor = MatrixCursor(arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME))
            val result = when {
                selection?.contains("LIKE") == true -> entries.values.filter { e ->
                    selectionArgs.orEmpty().any { pattern ->
                        val regex = buildString {
                            append('^')
                            pattern.forEach { ch ->
                                if (ch == '%') append(".*") else append(Regex.escape(ch.toString()))
                            }
                            append('$')
                        }.toRegex()
                        regex.matches(e.name)
                    }
                }
                else -> entries.values.filter { it.name == selectionArgs?.firstOrNull() }
            }
            result.forEach { cursor.addRow(arrayOf<Any?>(it.id, it.name)) }
            return cursor
        }

        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?): Int {
            val id = uri.lastPathSegment?.toLongOrNull() ?: return 0
            val entry = entries[id] ?: return 0
            attemptedUpdates += entry.name
            if (entry.name in failUpdateNames) return 0
            val newName = values?.getAsString(MediaStore.Downloads.DISPLAY_NAME) ?: return 0
            val target = File(entry.file.parentFile, newName)
            if (newName != entry.name && entry.file.exists() && !entry.file.renameTo(target)) return 0
            entry.file = target
            entry.name = newName
            return 1
        }

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int {
            val id = uri.lastPathSegment?.toLongOrNull() ?: return 0
            val entry = entries.remove(id) ?: return 0
            runCatching { entry.file.delete() }
            return 1
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            val id = uri.lastPathSegment?.toLongOrNull() ?: throw FileNotFoundException("unknown uri")
            val entry = entries[id] ?: throw FileNotFoundException("unknown id")
            if (entry.name in failOpenForNames) throw FileNotFoundException("open blocked")
            return ParcelFileDescriptor.open(entry.file, ParcelFileDescriptor.MODE_READ_ONLY)
        }
    }

    private fun contextWithMedia(provider: FakeMediaProvider): Context {
        provider.attachInfo(base, android.content.pm.ProviderInfo().apply { authority = MediaStore.AUTHORITY })
        ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, provider)
        return object : ContextWrapper(base) {
            override fun getFilesDir(): File = base.filesDir
        }
    }

    private fun mediaCase(formalFile: File?, backupFile: File?, backupName: String): FakeMediaProvider {
        val entries = linkedMapOf<Long, MediaEntry>()
        var id = 1L
        if (formalFile != null) entries[id++] = MediaEntry(id - 1, "HongGuoTV-update.apk", formalFile)
        if (backupFile != null) entries[id] = MediaEntry(id, backupName, backupFile)
        return FakeMediaProvider(entries)
    }

    @Test
    fun formalValidDeletesRedundantBackupAndRepeatedStartupIsIdempotent() {
        val formal = validApkStructure("HongGuoTV-update.apk")
        val backup = validApkStructure("HongGuoTV-update.apk.100.old")
        val provider = mediaCase(formal, backup, backup.name)
        setManifest(backup.name)
        val ctx = contextWithMedia(provider)

        AppUpdateInstaller.recoverPendingBackups(ctx)
        org.junit.Assert.assertFalse("正式有效时冗余备份应被删除", backup.exists())
        assertTrue("正式副本必须保留", formal.exists())
        assertEquals(ApkBackupPolicy.ManifestRead.Ok(emptySet()), ApkBackupPolicy.readPendingRestoreManifest(manifest))
        assertEquals(null, AppUpdateInstaller.consumeRestoreNotice())

        AppUpdateInstaller.recoverPendingBackups(ctx)
        assertTrue(formal.exists())
        assertEquals(null, AppUpdateInstaller.consumeRestoreNotice())
    }

    @Test
    fun formalInvalidWithValidBackupRestoresAndSurvivesRepeatedRecovery() {
        val broken = brokenApk("HongGuoTV-update.apk")
        val brokenBytes = broken.readBytes()
        val backup = validApkStructure("HongGuoTV-update.apk.100.restore")
        val backupBytes = backup.readBytes()
        val provider = mediaCase(broken, backup, backup.name)
        setManifest(backup.name)
        val ctx = contextWithMedia(provider)

        AppUpdateInstaller.recoverPendingBackups(ctx)
        val restored = File(mediaDir, "HongGuoTV-update.apk")
        assertTrue("有效备份应恢复为正式副本", restored.exists())
        org.junit.Assert.assertFalse("损坏正式内容应被替换", restored.readBytes().contentEquals(brokenBytes))
        assertTrue(restored.readBytes().contentEquals(backupBytes))
        assertEquals(ApkBackupPolicy.ManifestRead.Ok(emptySet()), ApkBackupPolicy.readPendingRestoreManifest(manifest))
        assertEquals(null, AppUpdateInstaller.consumeRestoreNotice())

        val contentAfterFirst = restored.readBytes()
        AppUpdateInstaller.recoverPendingBackups(ctx)
        assertTrue(restored.readBytes().contentEquals(contentAfterFirst))
        assertEquals(null, AppUpdateInstaller.consumeRestoreNotice())
    }

    @Test
    fun mediaStoreUpdateFailureRollsBackBrokenFormalAndKeepsBackup() {
        val broken = brokenApk("HongGuoTV-update.apk")
        val backup = validApkStructure("HongGuoTV-update.apk.100.restore")
        val provider = mediaCase(broken, backup, backup.name)
        provider.failUpdateNames = setOf("HongGuoTV-update.apk")
        setManifest(backup.name)
        val ctx = contextWithMedia(provider)

        AppUpdateInstaller.recoverPendingBackups(ctx)
        assertTrue("确实尝试了损坏正式条目的 MediaStore 更新",
            provider.attemptedUpdates.contains("HongGuoTV-update.apk"))
        assertTrue("MediaStore 更新失败必须保留备份", backup.exists())
        assertTrue("损坏正式条目不得被误删", broken.exists())
        assertNotNull("恢复失败必须提示", AppUpdateInstaller.consumeRestoreNotice())
        assertEquals(
            ApkBackupPolicy.ManifestRead.Ok(setOf(backup.name)),
            ApkBackupPolicy.readPendingRestoreManifest(manifest),
        )
    }

    @Test
    fun mediaStoreQueryFailureKeepsBackupsProtected() {
        val backup = validApkStructure("HongGuoTV-update.apk.100.restore")
        val provider = mediaCase(null, backup, backup.name)
        provider.failQuery = true
        setManifest(backup.name)
        val ctx = contextWithMedia(provider)

        AppUpdateInstaller.recoverPendingBackups(ctx)
        assertTrue(backup.exists())
        assertNotNull(AppUpdateInstaller.consumeRestoreNotice())
        assertEquals(
            ApkBackupPolicy.ManifestRead.Ok(setOf(backup.name)),
            ApkBackupPolicy.readPendingRestoreManifest(manifest),
        )
    }

    @Test
    fun mediaStoreOpenFailureKeepsBackupsProtected() {
        val backup = validApkStructure("HongGuoTV-update.apk.100.restore")
        val provider = mediaCase(null, backup, backup.name)
        provider.failOpenForNames = setOf(backup.name)
        setManifest(backup.name)
        val ctx = contextWithMedia(provider)

        AppUpdateInstaller.recoverPendingBackups(ctx)
        assertTrue("打开失败必须保留备份", backup.exists())
        assertNotNull("必须提示待恢复备份", AppUpdateInstaller.consumeRestoreNotice())
        assertEquals(
            ApkBackupPolicy.ManifestRead.Ok(setOf(backup.name)),
            ApkBackupPolicy.readPendingRestoreManifest(manifest),
        )
    }
}
