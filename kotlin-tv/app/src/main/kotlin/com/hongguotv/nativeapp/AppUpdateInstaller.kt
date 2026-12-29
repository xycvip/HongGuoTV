// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.content.ClipData
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import com.hongguotv.core.ApkBackupPolicy
import com.hongguotv.core.ApkBuildIdentity
import com.hongguotv.core.AppUpdate
import com.hongguotv.core.LanProtocol
import com.hongguotv.core.UpdateConsistency
import com.hongguotv.core.UpdateFiles
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID

/**
 * 更新包的最后一道闸门：下载完先校验，安装前再校验一次。
 * 包名、版本号、最低系统版本、SHA-256 与签名证书任一不符都直接拒绝。
 */
internal object AppUpdateInstaller {
    private const val TAG = "AppUpdateInstaller"
    private const val APK_MIME = "application/vnd.android.package-archive"
    private const val ACTION_INSTALL_PACKAGE = "android.intent.action.INSTALL_PACKAGE"
    private const val PUBLIC_SUBDIR = "红果TV"
    private const val PUBLIC_APK_NAME = "HongGuoTV-update.apk"
    /** 公共目录备用 APK 的过期时长：安装完成或用户取消后不会永久滞留。 */
    private const val PUBLIC_STAGE_TTL_MS = ApkBackupPolicy.FORMAL_TTL_MS
    /** 临时/备份文件的过期时长：未被任务持有且超过该时长才清理，避免误删在写文件或刚失败待恢复的备份。 */
    private const val PUBLIC_STAGE_TEMP_TTL_MS = ApkBackupPolicy.TEMP_TTL_MS
    /** 拉起安装器后的延迟清理：给安装器读取文件的时间，随后清残留 .tmp/.old 与过期副本。 */
    private const val PUBLIC_STAGE_CLEANUP_DELAY_MS = 10 * 60 * 1000L
    private val cleanupHandler = Handler(Looper.getMainLooper())
    /** 暂存与替换全程互斥，防止并发安装任务竞争同一正式文件名或与清理互相踩踏。 */
    private val stageLock = Any()
    /** 当前安装任务持有的临时/备份文件名（在 [stageLock] 下访问），清理时必须跳过。 */
    private val activeStageFiles = HashSet<String>()
    /** 待恢复备份名（在 [stageLock] 下访问）；与 [pendingRestoreFile] 双向同步，跨进程/重启仍可识别。 */
    private val pendingRestoreNames = HashSet<String>()
    private val pendingRestoreLoaded = java.util.concurrent.atomic.AtomicBoolean(false)
    /** 清单损坏/截断时禁止一切删除与覆盖，保持全部备份保护状态（在 [stageLock] 下访问）。 */
    private var manifestCorrupt = false

    /** 应用私有目录中的跨进程持久化待恢复清单：同 UID 多进程与重启后仍可读，不依赖内存集合。 */
    private fun pendingRestoreFile(context: Context): File = File(context.filesDir, "pending_restore_names.txt")

    /** 在 [stageLock] 内调用：严格校验并加载持久化清单；损坏/不完整时不标记已加载，避免误当空清单。 */
    private fun ensurePendingRestoreLoaded(context: Context): Boolean {
        if (pendingRestoreLoaded.get()) return true
        return when (val read = ApkBackupPolicy.readPendingRestoreManifest(pendingRestoreFile(context))) {
            is ApkBackupPolicy.ManifestRead.Ok -> {
                pendingRestoreNames += read.names
                manifestCorrupt = false
                pendingRestoreLoaded.set(true)
                true
            }
            ApkBackupPolicy.ManifestRead.Missing -> {
                manifestCorrupt = false
                pendingRestoreLoaded.set(true)
                true
            }
            ApkBackupPolicy.ManifestRead.Corrupt -> {
                manifestCorrupt = true
                false
            }
        }
    }

    /** 在 [stageLock] 内调用：每次进入恢复/清理流程前复核磁盘清单，覆盖跨进程写入导致的损坏。 */
    private fun isManifestHealthy(context: Context): Boolean {
        val healthy = ApkBackupPolicy.readPendingRestoreManifest(pendingRestoreFile(context)) !=
            ApkBackupPolicy.ManifestRead.Corrupt
        if (!healthy) manifestCorrupt = true
        return healthy
    }

    /**
     * 在 [stageLock] 内调用：把当前待恢复清单原子重写到持久化文件，供其它进程与下次启动读取。
     * @return true 表示已确实落盘；false 表示持久化失败，调用方必须保留备份与 sidecar 标记，不得视为已结算。
     */
    private fun persistPendingRestore(context: Context): Boolean =
        ApkBackupPolicy.writePendingRestoreManifest(pendingRestoreFile(context), pendingRestoreNames)
            .also { ok ->
                if (!ok) Log.w(TAG, "persist pending restore manifest failed")
            }

    /** 待恢复备份无法自动恢复时给用户的明确提示。 */
    @Volatile var lastRestoreNotice: String? = null
        private set

    fun consumeRestoreNotice(): String? {
        val notice = lastRestoreNotice
        lastRestoreNotice = null
        return notice
    }

    @Suppress("DEPRECATION")
    fun validate(context: Context, apk: File, update: AppUpdate) {
        if (!UpdateFiles.verify(apk, update)) throw IOException("安装包校验未通过，请重新下载")
        val pm = context.packageManager
        // API 28/29 只有带 GET_SIGNATURES 才会收集证书，仅传 GET_SIGNING_CERTIFICATES 会让 signingInfo 为空。
        val flags = if (Build.VERSION.SDK_INT >= 28) {
            PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val candidate = pm.getPackageArchiveInfo(apk.path, flags) ?: throw IOException("安装包无法识别")
        val installed = pm.getPackageInfo(context.packageName, flags)
        fun versionCode(info: android.content.pm.PackageInfo): Long =
            if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        fun signers(info: android.content.pm.PackageInfo) =
            ((if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else null) ?: info.signatures)
                ?.map { it.toCharsString() }?.toSet().orEmpty()
        fun identity(info: android.content.pm.PackageInfo, minSdk: Int?) = ApkBuildIdentity(
            packageName = info.packageName.orEmpty(),
            versionCode = versionCode(info),
            versionName = info.versionName,
            minSdk = minSdk,
            signers = signers(info),
        )
        UpdateConsistency.verifyInstall(
            update = update,
            expectedPackageName = context.packageName,
            installed = identity(installed, null),
            candidate = identity(
                candidate,
                // ApplicationInfo.minSdkVersion 是 API 24 才有；低版本系统安装器会自行校验。
                if (Build.VERSION.SDK_INT >= 24) candidate.applicationInfo?.minSdkVersion else null,
            ),
            runningVersionCode = BuildConfig.VERSION_CODE.toLong(),
            deviceSdk = Build.VERSION.SDK_INT,
        )
    }

    /**
     * 候选 APK 包名/签名/版本与当前应用一致性校验。
     * 公共目录的正式副本与 .old/.restore 备份只可能由本应用替换流程产生；
     * 包名或签名证书不符说明被替换/篡改，一律不得视为有效正式副本或恢复源。
     */
    @Suppress("DEPRECATION")
    private fun candidateMatchesApp(context: Context, path: String): Boolean {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) {
            PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val candidate = runCatching { pm.getPackageArchiveInfo(path, flags) }.getOrNull() ?: return false
        val installed = runCatching { pm.getPackageInfo(context.packageName, flags) }.getOrNull() ?: return false
        fun signers(info: android.content.pm.PackageInfo): Set<String> =
            ((if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else null) ?: info.signatures)
                ?.map { it.toCharsString() }?.toSet().orEmpty()
        val candidateSigners = signers(candidate)
        if (candidate.packageName != context.packageName ||
            candidateSigners.isEmpty() || candidateSigners != signers(installed)
        ) return false
        val versionCode = if (Build.VERSION.SDK_INT >= 28) candidate.longVersionCode else candidate.versionCode.toLong()
        if (versionCode <= 0L) return false
        // ApplicationInfo.minSdkVersion 自 API 24 起可用；备份也曾安装在当前设备，故不得高于当前系统版本。
        if (Build.VERSION.SDK_INT >= 24) {
            val minSdk = candidate.applicationInfo?.minSdkVersion
            if (minSdk != null && minSdk > Build.VERSION.SDK_INT) return false
        }
        return true
    }

    /**
     * 仅供单元测试注入候选副本身份校验；生产环境为 null，始终走 [candidateMatchesApp]。
     * 用于覆盖 MediaStore 复制到私有临时文件后由 PackageManager 解析身份的分支。
     */
    @Volatile internal var candidateIdentityCheck: ((Context, String) -> Boolean)? = null

    private fun matchesCandidateIdentity(context: Context, path: String): Boolean =
        candidateIdentityCheck?.invoke(context, path) ?: candidateMatchesApp(context, path)

    /** 文件路径候选副本：ZIP 结构完整 + 包名/签名匹配，二者缺一不可。 */
    private fun verifyCandidateFile(context: Context, file: File): Boolean =
        file.isFile && file.length() in 1L..ApkBackupPolicy.MAX_APK_BYTES &&
            ApkBackupPolicy.isValidApkFile(file) && matchesCandidateIdentity(context, file.path)

    /** MediaStore 候选副本：随机读取校验 ZIP/CRC 与签名材料，再复制私有临时文件校验包名/签名，fd 全部关闭。 */
    private fun verifyCandidateMediaStore(context: Context, uri: Uri): Boolean {
        val pfd = runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull() ?: return false
        return pfd.use { descriptor ->
            val size = descriptor.statSize
            if (size <= 0L || size > ApkBackupPolicy.MAX_APK_BYTES) return@use false
            val tmp = File.createTempFile("apk-ident-", ".apk", context.cacheDir)
            try {
                // 单次 dup + 单次输入流：先按位置随机读校验 ZIP/CRC，再重置通道位置复制私有副本。
                // 避免重复 dup/重复打开底层 fd 造成 fd 提前关闭或泄漏。
                descriptor.dup().use { dup ->
                    java.io.FileInputStream(dup.fileDescriptor).use { input ->
                        val structureOk = ApkBackupPolicy.isValidApkArchive(size) { position, buf, offset, length ->
                            input.channel.read(java.nio.ByteBuffer.wrap(buf, offset, length), position)
                        }
                        if (!structureOk) return@use false
                        input.channel.position(0L)
                        tmp.outputStream().use { input.copyTo(it) }
                        matchesCandidateIdentity(context, tmp.path)
                    }
                }
            } catch (_: Exception) {
                false
            } finally {
                runCatching { tmp.delete() }
            }
        }
    }

    /** 版本更新包：先校验签名/版本，再走通用安装流程。 */
    fun install(activity: Activity, apk: File, update: AppUpdate): Boolean {
        validate(context = activity, apk = apk, update = update)
        return installApk(activity, apk)
    }

    /**
     * 通用 APK 安装（版本更新 / 局域网「传送文件」收到的 APK 共用）：
     * 自动检查并申请「安装未知应用」权限，再拉起系统安装器（由用户点确认，不会静默安装）。
     *
     * @return true 表示已经拉起系统安装器；false 表示先跳到了「允许安装未知应用」页面。
     */
    @Suppress("DEPRECATION")
    fun installApk(activity: Activity, apk: File): Boolean {
        if (!apk.isFile) throw IOException("安装包不存在，请重新传输")
        // canRequestPackageInstalls() 是 API 26 才有的「安装未知应用」权限检查；
        // Android 6/7（API 23-25）无此限制，直接跳过。
        if (Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) {
            val permissionIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${activity.packageName}"),
            )
            // 很多 TV 系统裁剪了「允许安装未知应用」设置页，直接 startActivity 会抛
            // ActivityNotFoundException。先探测：有页面才跳，没有就继续尝试拉起安装器。
            if (permissionIntent.resolveActivity(activity.packageManager) != null &&
                runCatching { activity.startActivity(permissionIntent) }.isSuccess
            ) {
                return false
            }
        }

        val failures = mutableListOf<String>()

        // 第一组：FileProvider content://（适配 Android 7+，覆盖私有 cache 目录）。
        // 注意：不能在 App 进程里给私有 cache 直接发 file://——API 24+ 必抛 FileUriExposedException，
        // 且系统安装器跨 UID 读不到 /data/data/<pkg>/cache。ADB shell 里能发 file:// 是 shell UID 特殊。
        val fpUri = runCatching {
            FileProvider.getUriForFile(activity, "${activity.packageName}.updates", apk)
        }.onFailure { Log.w(TAG, "FileProvider uri failed: ${it.message}") }.getOrNull()
            ?: throw IOException("安装包无法读取（路径未纳入安装映射），请重新传输后再试")

        val candidates = mutableListOf<Pair<String, Intent>>().apply {
            addAll(installerIntentsFor(fpUri))
            // Android 6 及以下没有 FileUriExposed 限制，file:// 作为额外兜底（仅限公共存储可读路径）。
            if (Build.VERSION.SDK_INT < 24 && isUnderPublicStorage(apk)) {
                add("VIEW(file)" to newApkIntent(Intent.ACTION_VIEW, Uri.fromFile(apk), withClip = false))
            }
        }
        if (tryLaunchCandidates(activity, candidates, failures)) {
            schedulePublicCopyCleanup(activity)
            return true
        }

        // 第二组兜底：部分 TV 定制安装器只认公共存储（Download 目录）下的外部存储 URI，
        // 对 App 私有 FileProvider authority 直接过滤。把包复制一份到公共 Download/红果TV/ 再试。
        val publicUri = runCatching { stageApkToPublicDownloads(activity, apk) }
            .onFailure { Log.w(TAG, "stage public apk failed: ${it.message}") }
            .getOrNull()
        if (publicUri != null) {
            // Android 6（API 23）原生安装器 PackageInstallerActivity 只声明 scheme="file"，不支持 content://
            // （content 支持从 Android 7.0 才加入）。部分国产 TV 定制 ROM 也延续这一行为。
            // 因此在 API < 24 上把公共目录 file:// 放在最前，并同时尝试 VIEW 与 INSTALL_PACKAGE。
            val publicCandidates = mutableListOf<Pair<String, Intent>>()
            val pubFile = publicApkFile(activity)
            if (Build.VERSION.SDK_INT < 24 && pubFile != null) {
                val fUri = Uri.fromFile(pubFile)
                publicCandidates += "VIEW(public-file)" to newApkIntent(Intent.ACTION_VIEW, fUri, withClip = false)
                publicCandidates += "INSTALL_PACKAGE(public-file)" to newApkIntent(ACTION_INSTALL_PACKAGE, fUri, withClip = false)
            }
            publicCandidates.addAll(installerIntentsFor(publicUri))
            if (tryLaunchCandidates(activity, publicCandidates, failures)) {
                schedulePublicCopyCleanup(activity)
                return true
            }
        }

        val hasSecurity = failures.any { it.contains("SecurityException") }
        Log.w(TAG, "all installer candidates failed: ${failures.joinToString(" | ")}")
        throw if (hasSecurity) {
            IOException("系统拦截了安装，请在系统设置中允许本应用安装未知应用后重试（${failures.first()}）")
        } else {
            IOException("系统安装器未能启动（${failures.firstOrNull().orEmpty()}），可在文件管理中找到安装包手动打开")
        }
    }

    @Suppress("DEPRECATION")
    private fun tryLaunchCandidates(
        activity: Activity,
        candidates: List<Pair<String, Intent>>,
        failures: MutableList<String>,
    ): Boolean {
        val pm = activity.packageManager
        for ((label, intent) in candidates) {
            // 显式向候选安装器包名授予 content URI 读权限：部分 TV ROM 经过中转 Activity 拉起安装器时
            // 不会把 FLAG_GRANT_READ_URI_PERMISSION / ClipData 继续往下传，导致安装器打不开流。
            val uri = intent.data
            if (uri != null && uri.scheme == "content") {
                val pkgs = linkedSetOf<String>()
                runCatching { pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY) }
                    .getOrNull()?.forEach { info -> info.activityInfo?.packageName?.let(pkgs::add) }
                runCatching { pm.resolveActivity(intent, 0) }
                    .getOrNull()?.activityInfo?.packageName?.let(pkgs::add)
                pkgs.filter { it != activity.packageName }.forEach { pkg ->
                    runCatching { activity.grantUriPermission(pkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                }
            }
            // 不用 resolveActivity 做前置拦截（很多 TV 安装器 filter 特殊会误判 null），直接 try startActivity。
            val result = runCatching { activity.startActivity(intent) }
            if (result.isSuccess) {
                Log.i(TAG, "installer launched via $label")
                return true
            }
            val e = result.exceptionOrNull()
            val reason = "$label:${e?.javaClass?.simpleName ?: "Unknown"}"
            failures += reason
            Log.w(TAG, "launch $label failed: ${e?.javaClass?.simpleName}: ${e?.message}")
        }
        return false
    }

    private fun newApkIntent(action: String, uri: Uri, withClip: Boolean): Intent =
        Intent(action)
            .setDataAndType(uri, APK_MIME)
            .addCategory(Intent.CATEGORY_DEFAULT)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .apply { if (withClip) clipData = ClipData.newRawUri("红果TV 安装包", uri) }

    private fun installerIntentsFor(uri: Uri): List<Pair<String, Intent>> = listOf(
        "VIEW(content)" to newApkIntent(Intent.ACTION_VIEW, uri, withClip = true),
        "INSTALL_PACKAGE(content)" to newApkIntent(ACTION_INSTALL_PACKAGE, uri, withClip = true),
        // 个别安装器只读 intent.data、被 ClipData 干扰时，用不带 ClipData 的同 URI 再试一次。
        "VIEW-noClip(content)" to newApkIntent(Intent.ACTION_VIEW, uri, withClip = false),
    )

    private fun isUnderPublicStorage(apk: File): Boolean {
        val p = apk.absolutePath
        return p.startsWith("/sdcard/") || p.startsWith("/storage/emulated/") || p.startsWith("/mnt/sdcard/")
    }

    private fun publicApkFile(activity: Activity): File? = runCatching {
        File(publicDownloadDir(activity), PUBLIC_APK_NAME)
    }.getOrNull()

    private fun publicDownloadDir(activity: Context): File =
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), PUBLIC_SUBDIR)

    /** 拉起安装器后延迟清理公共目录残留副本，避免安装取消或成功后 APK 永久滞留。 */
    private fun schedulePublicCopyCleanup(context: Context) {
        val app = context.applicationContext
        cleanupHandler.removeCallbacksAndMessages(null)
        cleanupHandler.postDelayed({ cleanupStalePublicCopies(app) }, PUBLIC_STAGE_CLEANUP_DELAY_MS)
    }

    /** 清理公共 Download/红果TV 中「未被任务持有、非待恢复且已过期」的临时分片、替换备份与备用 APK。 */
    fun cleanupStalePublicCopies(context: Context) {
        val now = System.currentTimeMillis()
        synchronized(stageLock) {
            ensurePendingRestoreLoaded(context)
            if (!isManifestHealthy(context)) {
                Log.w(TAG, "pending restore manifest corrupt: keep all public copies")
                return
            }
            if (Build.VERSION.SDK_INT >= 29) {
                val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val relativePath = "${Environment.DIRECTORY_DOWNLOADS}/$PUBLIC_SUBDIR/"
                val selection = "${MediaStore.Downloads.RELATIVE_PATH}=? AND (" +
                    "${MediaStore.Downloads.DISPLAY_NAME} LIKE ? OR ${MediaStore.Downloads.DISPLAY_NAME} LIKE ? " +
                    "OR ${MediaStore.Downloads.DISPLAY_NAME} LIKE ? OR ${MediaStore.Downloads.DISPLAY_NAME}=?)"
                val args = arrayOf(
                    relativePath, "$PUBLIC_APK_NAME.%.tmp", "$PUBLIC_APK_NAME.%.old",
                    "$PUBLIC_APK_NAME.%.restore", PUBLIC_APK_NAME,
                )
                runCatching {
                    context.contentResolver.query(
                        collection,
                        arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME, MediaStore.Downloads.DATE_MODIFIED),
                        selection,
                        args,
                        null,
                    )?.use { cursor ->
                        val idIdx = cursor.getColumnIndex(MediaStore.Downloads._ID)
                        val nameIdx = cursor.getColumnIndex(MediaStore.Downloads.DISPLAY_NAME)
                        val timeIdx = cursor.getColumnIndex(MediaStore.Downloads.DATE_MODIFIED)
                        if (idIdx < 0) return@use
                        while (cursor.moveToNext()) {
                            val name = if (nameIdx >= 0) cursor.getString(nameIdx).orEmpty() else ""
                            val modified = if (timeIdx >= 0) cursor.getLong(timeIdx) * 1000L else 0L
                            if (!ApkBackupPolicy.shouldCleanup(name, modified, now, activeStageFiles, pendingRestoreNames)) continue
                            runCatching {
                                context.contentResolver.delete(collection, "${MediaStore.Downloads._ID}=?", arrayOf(cursor.getLong(idIdx).toString()))
                            }
                        }
                    }
                }
            } else {
                val dir = runCatching { publicDownloadDir(context) }.getOrNull() ?: return
                dir.listFiles()?.forEach { file ->
                    if (!file.isFile) return@forEach
                    if (!ApkBackupPolicy.shouldCleanup(
                            file.name, file.lastModified(), now, activeStageFiles, pendingRestoreNames,
                        )
                    ) return@forEach
                    runCatching { file.delete() }
                }
            }
        }
    }

    private fun isPendingRestoreName(name: String): Boolean = ApkBackupPolicy.isPendingRestoreName(name)
    private fun isBackupName(name: String): Boolean = ApkBackupPolicy.isBackupName(name)

    private fun pendingRestoreNotice(name: String): String =
        "旧安装包备份恢复失败，已保留在下载目录：$name；请确认后重试更新"

    /**
     * 把私有 cache 里的 APK 安全复制到公共 Download/红果TV/ 并返回外部存储 content:// URI。
     * 全程持有 [stageLock]，临时/备份名使用 UUID 唯一标识；先写临时文件并校验长度 + SHA-256，
     * 通过后再保留旧副本备份并替换正式副本；任何中途异常都优先恢复旧副本，绝不出现旧新双丢失。
     */
    private fun stageApkToPublicDownloads(activity: Activity, apk: File): Uri? {
        val expectedLength = apk.length()
        val expectedSha = LanProtocol.sha256Hex(apk)
        if (expectedLength <= 0L || expectedSha.isBlank()) return null
        // 仅凭 SHA-256 一致不足以认定是有效 APK：结构/签名材料核验不过直接拒绝暂存。
        if (!ApkBackupPolicy.isValidApkFile(apk)) return null
        val tempName = "$PUBLIC_APK_NAME.${UUID.randomUUID()}.tmp"
        return synchronized(stageLock) {
            activeStageFiles += tempName
            try {
                // 下一次 APK 替换前先尝试恢复上次失败留下的待恢复备份。
                recoverPendingBackups(activity)
                cleanupStalePublicCopies(activity)
                if (Build.VERSION.SDK_INT >= 29) {
                    stageViaMediaStore(activity, apk, tempName, expectedLength, expectedSha)
                } else {
                    stageViaFile(activity, apk, tempName, expectedLength, expectedSha)
                }
            } finally {
                activeStageFiles -= tempName
            }
        }
    }

    private fun stageViaMediaStore(
        activity: Activity,
        apk: File,
        tempName: String,
        expectedLength: Long,
        expectedSha: String,
    ): Uri? {
        val resolver = activity.contentResolver
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val relativePath = "${Environment.DIRECTORY_DOWNLOADS}/$PUBLIC_SUBDIR"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, tempName)
            put(MediaStore.Downloads.MIME_TYPE, APK_MIME)
            put(MediaStore.Downloads.RELATIVE_PATH, relativePath)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val tempUri = resolver.insert(collection, values) ?: return null
        val backupName = "$PUBLIC_APK_NAME.${UUID.randomUUID()}.old"
        activeStageFiles += backupName
        var committed = false
        // true 表示存在尚未确认恢复的旧备份：任何失败路径都不得删掉它，
        // 与 API 24–28 stageViaFile() 的保护等级保持一致。
        var backupPreserved = false
        var backupUri: Uri? = null
        try {
            val copied = runCatching {
                resolver.openOutputStream(tempUri)?.use { out -> apk.inputStream().use { it.copyTo(out) } }
                    ?: throw IOException("公共目录写入失败")
                true
            }.getOrDefault(false)
            if (!copied) return null
            val verified = runCatching {
                val pfd = resolver.openFileDescriptor(tempUri, "r") ?: return@runCatching false
                pfd.use { descriptor ->
                    descriptor.dup().use { dup ->
                        verifyCopy({ java.io.FileInputStream(dup.fileDescriptor) }, expectedLength, expectedSha)
                    }
                }
            }.getOrDefault(false)
            if (!verified) return null
            // 先给旧正式条目改名备份而不是删除：整个替换窗口内旧 APK 始终存在，重命名失败可原样恢复。
            backupUri = queryFormalMediaStoreUri(resolver, collection, relativePath)
            if (backupUri != null) {
                val backedUp = runCatching {
                    resolver.update(
                        backupUri,
                        ContentValues().apply { put(MediaStore.Downloads.DISPLAY_NAME, backupName) },
                        null,
                        null,
                    ) == 1
                }.getOrDefault(false)
                if (!backedUp) return null
                backupPreserved = true
            }
            val renamed = runCatching {
                resolver.update(
                    tempUri,
                    ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, PUBLIC_APK_NAME)
                        put(MediaStore.Downloads.IS_PENDING, 0)
                    },
                    null,
                    null,
                ) == 1
            }.getOrDefault(false)
            if (!renamed) {
                // 仅在确认旧备份已恢复到正式名称后才解除保留；恢复失败则标记待恢复并保留。
                if (backupPreserved && backupUri?.let { restoreFormalMediaStoreUri(resolver, it) } == true) {
                    backupPreserved = false
                } else if (backupPreserved) {
                    markBackupPendingRestore(activity, relativePath, backupName)
                }
                return null
            }
            // 新正式副本已成功提交，此时旧备份才可被安全清理。
            if (backupPreserved) {
                backupPreserved = false
                backupUri?.let { runCatching { resolver.delete(it, null, null) } }
            }
            committed = true
            return tempUri
        } finally {
            activeStageFiles -= backupName
            if (!committed) runCatching { resolver.delete(tempUri, null, null) }
            // 恢复失败的备份已标记待恢复并由持久化清单保护，不进入普通 TTL 清理，下次启动/替换前重试。
        }
    }

    /** 查找公共 Download/红果TV 下当前正式 APK 的 MediaStore 条目；查询异常向上抛出，绝不当作「无正式副本」。 */
    private fun queryFormalMediaStoreUri(
        resolver: ContentResolver,
        collection: Uri,
        relativePath: String,
    ): Uri? = resolver.query(
        collection,
        arrayOf(MediaStore.Downloads._ID),
        "${MediaStore.Downloads.DISPLAY_NAME}=? AND ${MediaStore.Downloads.RELATIVE_PATH}=?",
        arrayOf(PUBLIC_APK_NAME, "$relativePath/"),
        null,
    )?.use { cursor ->
        val idIdx = cursor.getColumnIndex(MediaStore.Downloads._ID)
        if (idIdx >= 0 && cursor.moveToFirst()) {
            ContentUris.withAppendedId(collection, cursor.getLong(idIdx))
        } else null
    }

    /**
     * 将已确认有效的备份条目恢复为正式 APK 名称。
     * 不直接删除损坏的正式条目：先把它改名保留为 `.broken.<uuid>`，再恢复备份并复核；
     * 任一步失败都尽力回滚，避免 MediaStore 更新失败后正式条目与备份双丢失。
     */
    private fun restoreFormalMediaStoreUri(
        resolver: ContentResolver,
        backupUri: Uri,
        brokenFormalUri: Uri? = null,
    ): Boolean = runCatching {
        val brokenName = brokenFormalUri?.let { "$PUBLIC_APK_NAME.${UUID.randomUUID()}.broken" }
        if (brokenFormalUri != null && brokenName != null) {
            if (resolver.update(
                    brokenFormalUri,
                    ContentValues().apply { put(MediaStore.Downloads.DISPLAY_NAME, brokenName) },
                    null,
                    null,
                ) != 1
            ) return@runCatching false
        }
        val renamed = resolver.update(
            backupUri,
            ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, PUBLIC_APK_NAME)
                put(MediaStore.Downloads.IS_PENDING, 0)
            },
            null,
            null,
        ) == 1
        if (!renamed) {
            brokenName?.let { name ->
                queryNamedMediaStoreUri(
                    resolver,
                    MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                    "",
                    name,
                )?.let { broken ->
                    runCatching {
                        resolver.update(
                            broken,
                            ContentValues().apply { put(MediaStore.Downloads.DISPLAY_NAME, PUBLIC_APK_NAME) },
                            null,
                            null,
                        )
                    }
                }
            }
            return@runCatching false
        }
        if (brokenName != null) {
            queryNamedMediaStoreUri(
                resolver,
                MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                "",
                brokenName,
            )?.let { runCatching { resolver.delete(it, null, null) } }
        }
        true
    }.getOrDefault(false)

    private fun queryNamedMediaStoreUri(
        resolver: ContentResolver,
        collection: Uri,
        relativePath: String,
        displayName: String,
    ): Uri? = runCatching {
        val selection = if (relativePath.isEmpty()) {
            "${MediaStore.Downloads.DISPLAY_NAME}=?"
        } else {
            "${MediaStore.Downloads.DISPLAY_NAME}=? AND ${MediaStore.Downloads.RELATIVE_PATH}=?"
        }
        val args = if (relativePath.isEmpty()) arrayOf(displayName) else arrayOf(displayName, "$relativePath/")
        resolver.query(
            collection,
            arrayOf(MediaStore.Downloads._ID),
            selection,
            args,
            null,
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndex(MediaStore.Downloads._ID)
            if (idIdx >= 0 && cursor.moveToFirst()) {
                ContentUris.withAppendedId(collection, cursor.getLong(idIdx))
            } else null
        }
    }.getOrNull()

    /**
     * 备份恢复失败时把 .old 改名为 .restore；无论改名是否成功都写跨进程持久化清单，
     * 文件改名失败时再写 sidecar .pending 标记。三重保护下普通清理永远不会删除该备份。
     */
    private fun markBackupPendingRestore(context: Context, relativePath: String, oldName: String): Boolean {
        synchronized(stageLock) {
            ensurePendingRestoreLoaded(context)
            val restoreName = ApkBackupPolicy.toPendingRestoreName(oldName)
            val marked = if (Build.VERSION.SDK_INT >= 29) {
                val resolver = context.contentResolver
                val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val uri = queryNamedMediaStoreUri(resolver, collection, relativePath, oldName)
                uri != null && runCatching {
                    resolver.update(
                        uri,
                        ContentValues().apply { put(MediaStore.Downloads.DISPLAY_NAME, restoreName) },
                        null,
                        null,
                    ) == 1
                }.getOrDefault(false)
            } else {
                val dir = runCatching { publicDownloadDir(context) }.getOrNull()
                dir != null && runCatching { File(dir, oldName).renameTo(File(dir, restoreName)) }.getOrDefault(false)
            }
            val keptName = if (marked) restoreName else oldName
            // 无论清单是否落盘成功都并入内存保护集合；恢复失败绝不放开删除。
            pendingRestoreNames += keptName
            if (!marked) {
                // 改名失败：写跨进程 sidecar 标记（API 24–28 公共目录），
                // API 29+ 由 MediaStore 原名 + 私有持久化清单共同保护。
                runCatching {
                    val dir = if (Build.VERSION.SDK_INT < 29) {
                        publicDownloadDir(context)
                    } else {
                        File(context.filesDir, "pending_markers")
                    }
                    File(dir, ApkBackupPolicy.toSidecarMarkerName(keptName)).writeText(keptName)
                }
            }
            val persisted = persistPendingRestore(context)
            lastRestoreNotice = pendingRestoreNotice(keptName)
            Log.w(TAG, "backup restore failed, marked pending: $keptName, persisted=$persisted")
            return persisted
        }
    }

    /**
     * 应用启动或下一次 APK 替换前检查待恢复备份：
     * 正式副本与备份均须通过 ZIP/CRC 结构完整性 + 包名/签名一致性校验才算有效；
     * 正式副本损坏或缺失时，只有确认有效备份才允许恢复；恢复或清单落盘失败一律保留备份并提示。
     * 必须在 [stageLock] 内调用；API 29+ 走 MediaStore，API 24–28 走文件路径。
     */
    fun recoverPendingBackups(context: Context) {
        synchronized(stageLock) {
            if (!ensurePendingRestoreLoaded(context) || !isManifestHealthy(context)) {
                manifestCorrupt = true
                lastRestoreNotice = "旧安装包备份清单损坏或读取不完整，已保留全部备份，请检查存储空间后重试更新"
                return
            }
            var keptName: String? = null
            var resolvedAny = false
            var manifestFailed = false
            var scanOk = true

            /** 结算：真实调用 [ApkBackupPolicy.recoveryOutcome] 判定状态闭环。 */
            fun settle(name: String, formalValid: Boolean, backupValid: Boolean, actionApplied: Boolean) {
                val cleared = if (actionApplied) clearPendingRestoreName(context, name) else false
                when (ApkBackupPolicy.recoveryOutcome(
                    manifestCorrupt = false,
                    hasPending = true,
                    formalValid = formalValid,
                    backupValid = backupValid,
                    restoreApplied = actionApplied,
                    manifestPersisted = cleared,
                )) {
                    is ApkBackupPolicy.RestoreOutcome.DeleteRedundantBackup,
                    is ApkBackupPolicy.RestoreOutcome.RestoreFormal -> resolvedAny = true
                    is ApkBackupPolicy.RestoreOutcome.RestoreFormalManifestPending -> {
                        // 恢复已生效但清单未落盘：重新纳入内存保护并保留 sidecar，防止下次重复覆盖正式文件。
                        pendingRestoreNames += name
                        manifestFailed = true
                        keptName = name
                    }
                    else -> {
                        if (actionApplied) manifestFailed = true
                        pendingRestoreNames += name
                        if (!persistPendingRestore(context)) manifestFailed = true
                        keptName = name
                        Log.w(TAG, "pending restore backup kept: $name")
                    }
                }
            }

            if (Build.VERSION.SDK_INT >= 29) {
                val resolver = context.contentResolver
                val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val relativePath = "${Environment.DIRECTORY_DOWNLOADS}/$PUBLIC_SUBDIR"
                val formalUri = try {
                    queryFormalMediaStoreUri(resolver, collection, relativePath)
                } catch (_: Exception) { scanOk = false; null }
                val pending = try {
                    queryPendingRestoreEntries(resolver, collection)
                } catch (_: Exception) { scanOk = false; emptyList() }
                if (!scanOk) {
                    lastRestoreNotice = "无法扫描旧安装包备份清单，已保留全部备份，请稍后重试更新"
                    return
                }
                val formalValid = formalUri != null && verifyCandidateMediaStore(context, formalUri)
                for ((name, uri) in pending) {
                    if (ApkBackupPolicy.isMarkerName(name)) continue
                    val backupValid = verifyCandidateMediaStore(context, uri)
                    when (ApkBackupPolicy.recoveryAction(
                        hasPending = true,
                        hasFormalCopy = formalValid,
                        // 恢复前置条件成立即进入恢复分支；最终结果由 settle + recoveryOutcome 按实际执行与清单落盘结算。
                        restoreSucceeded = !formalValid && backupValid,
                        backupValid = backupValid,
                    )) {
                        is ApkBackupPolicy.RecoveryAction.DeleteRedundantBackup -> {
                            val deleted = runCatching { resolver.delete(uri, null, null) }.getOrDefault(0) == 1
                            settle(name, formalValid = true, backupValid = backupValid, actionApplied = deleted)
                        }
                        is ApkBackupPolicy.RecoveryAction.RestoreFormal -> {
                            // 仅当正式副本已确认无效、且备份通过完整结构与包名签名校验后才允许恢复。
                            val restored = !formalValid && restoreFormalMediaStoreUri(
                                resolver = resolver,
                                backupUri = uri,
                                brokenFormalUri = formalUri,
                            ) && queryFormalMediaStoreUri(resolver, collection, relativePath)
                                ?.let { verifyCandidateMediaStore(context, it) } == true
                            settle(name, formalValid = false, backupValid = backupValid, actionApplied = restored)
                            break
                        }
                        else -> settle(name, formalValid = formalValid, backupValid = backupValid, actionApplied = false)
                    }
                    if (keptName != null) break
                }
            } else {
                val dir = runCatching { publicDownloadDir(context) }.getOrNull() ?: return
                val files = dir.listFiles()
                if (files == null) {
                    lastRestoreNotice = "无法扫描旧安装包备份目录，已保留全部备份，请检查存储权限后重试更新"
                    return
                }
                val target = File(dir, PUBLIC_APK_NAME)
                val formalValid = verifyCandidateFile(context, target)
                // 只处理已打标或进入跨进程清单的备份；活跃替换产生的未标记 .old 不得被并发恢复流程误动。
                val pending = files.filter {
                    it.isFile && !ApkBackupPolicy.isMarkerName(it.name) &&
                        (isPendingRestoreName(it.name) || it.name in pendingRestoreNames)
                }.sortedBy { it.lastModified() }
                for (file in pending) {
                    val backupValid = verifyCandidateFile(context, file)
                    when (ApkBackupPolicy.recoveryAction(
                        hasPending = true,
                        hasFormalCopy = formalValid,
                        // 恢复前置条件成立即进入恢复分支；最终结果由 settle + recoveryOutcome 按实际执行与清单落盘结算。
                        restoreSucceeded = !formalValid && backupValid,
                        backupValid = backupValid,
                    )) {
                        is ApkBackupPolicy.RecoveryAction.DeleteRedundantBackup -> {
                            val deleted = runCatching { file.delete() }.getOrDefault(false)
                            settle(file.name, formalValid = true, backupValid = backupValid, actionApplied = deleted)
                        }
                        is ApkBackupPolicy.RecoveryAction.RestoreFormal -> {
                            var brokenFormal: File? = null
                            val restored = runCatching {
                                if (target.exists()) {
                                    val broken = File(dir, "$PUBLIC_APK_NAME.${UUID.randomUUID()}.broken")
                                    if (!target.renameTo(broken)) return@runCatching false
                                    brokenFormal = broken
                                }
                                if (!file.renameTo(target)) return@runCatching false
                                if (!verifyCandidateFile(context, target)) {
                                    // 恢复后复核失败：撤回，并尽力还原损坏正式副本，绝不清理唯一备份。
                                    if (target.renameTo(file)) brokenFormal?.renameTo(target)
                                    return@runCatching false
                                }
                                brokenFormal?.delete()
                                true
                            }.getOrDefault(false)
                            settle(file.name, formalValid = false, backupValid = backupValid, actionApplied = restored)
                            break
                        }
                        else -> settle(file.name, formalValid = formalValid, backupValid = backupValid, actionApplied = false)
                    }
                    if (keptName != null) break
                }
                // sidecar 只是标记：对应备份已不在清单且实体已消失时才删除；仍待恢复的保留。
                files.filter { it.isFile && ApkBackupPolicy.isMarkerName(it.name) }.forEach { marker ->
                    val backup = marker.name.removeSuffix(".pending")
                    if (backup !in pendingRestoreNames && !File(dir, backup).exists()) {
                        runCatching { marker.delete() }
                    }
                }
            }
            if (keptName != null) {
                lastRestoreNotice = pendingRestoreNotice(keptName)
            } else if (manifestFailed || pendingRestoreNames.isNotEmpty()) {
                // 清单仍有未结算的待恢复记录（例如上次恢复成功但清单落盘失败）时必须持续提示，不得静默。
                lastRestoreNotice = "旧安装包备份清单写入失败，请检查存储空间后重试更新"
            } else if (resolvedAny) {
                lastRestoreNotice = null
            }
        }
    }

    /**
     * 从待恢复清单与 sidecar 标记中移除已结算的备份名。
     * 必须先原子落盘新清单，再更新内存集合与删除 sidecar；落盘失败则内存保护集合保持不变。
     */
    private fun clearPendingRestoreName(context: Context, name: String): Boolean {
        val next = HashSet(pendingRestoreNames).apply {
            remove(name)
            remove(ApkBackupPolicy.toPendingRestoreName(name))
        }
        if (!ApkBackupPolicy.writePendingRestoreManifest(pendingRestoreFile(context), next)) return false
        pendingRestoreNames.clear()
        pendingRestoreNames += next
        manifestCorrupt = false
        pendingRestoreLoaded.set(true)
        runCatching {
            val dir = publicDownloadDir(context)
            runCatching { File(dir, ApkBackupPolicy.toSidecarMarkerName(name)).delete() }
            runCatching { File(dir, ApkBackupPolicy.toSidecarMarkerName(ApkBackupPolicy.toPendingRestoreName(name))).delete() }
        }
        return true
    }

    /**
     * 扫描 MediaStore 中可能被标记待恢复的条目；查询异常向上抛出，由恢复流程保守保留备份。
     * 同时覆盖 .restore / .pending 与已进入持久化清单的 .old，避免改名失败时漏扫。
     */
    private fun queryPendingRestoreEntries(
        resolver: ContentResolver,
        collection: Uri,
    ): List<Pair<String, Uri>> {
        val selection = "${MediaStore.Downloads.DISPLAY_NAME} LIKE ? OR " +
            "${MediaStore.Downloads.DISPLAY_NAME} LIKE ? OR " +
            "${MediaStore.Downloads.DISPLAY_NAME} LIKE ?"
        val args = arrayOf(
            "$PUBLIC_APK_NAME.%.restore", "$PUBLIC_APK_NAME.%.pending", "$PUBLIC_APK_NAME.%.old",
        )
        return resolver.query(
            collection,
            arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME),
            selection,
            args,
            null,
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndex(MediaStore.Downloads._ID)
            val nameIdx = cursor.getColumnIndex(MediaStore.Downloads.DISPLAY_NAME)
            val found = ArrayList<Pair<String, Uri>>()
            if (idIdx < 0 || nameIdx < 0) throw IOException("MediaStore 待恢复备份查询列缺失")
            while (cursor.moveToNext()) {
                val name = cursor.getString(nameIdx).orEmpty()
                // 未打标的 .old 可能属于另一进程正在进行的替换，绝不当作待恢复备份处理。
                if (isPendingRestoreName(name) || isBackupName(name) && name in pendingRestoreNames) {
                    found += name to ContentUris.withAppendedId(collection, cursor.getLong(idIdx))
                }
            }
            found
        }.orEmpty()
    }

    /** API 24–28：写公共 Download 目录，临时文件校验通过后同目录 rename 原子替换。 */
    private fun stageViaFile(
        activity: Activity,
        apk: File,
        tempName: String,
        expectedLength: Long,
        expectedSha: String,
    ): Uri? {
        val dir = publicDownloadDir(activity)
        if (!dir.exists() && !dir.mkdirs()) return null
        // 安装器是独立 UID：确保公共目录可遍历、APK 全局可读（部分 TV sdcard 挂载默认 group 不含安装器）。
        runCatching { dir.setExecutable(true, false); dir.setReadable(true, false) }
        val temp = File(dir, tempName)
        val target = File(dir, PUBLIC_APK_NAME)
        val backupName = "$PUBLIC_APK_NAME.${UUID.randomUUID()}.old"
        val backup = File(dir, backupName)
        activeStageFiles += backupName
        var committed = false
        // true 表示存在尚未确认恢复的旧备份：任何失败路径都不得把它删掉，
        // 否则新文件 rename 失败且回滚也失败时，公共目录原本可用的备用 APK 会一并丢失。
        var backupPreserved = false
        try {
            val copied = runCatching {
                apk.inputStream().use { input -> temp.outputStream().use { output -> input.copyTo(output) } }
                true
            }.getOrDefault(false)
            if (!copied) return null
            if (!verifyCopy({ temp.inputStream() }, expectedLength, expectedSha)) return null
            runCatching { temp.setReadable(true, false) }
            // 旧目标先改名备份，确保新文件 rename 失败时可回滚，不会留下半包。
            if (target.exists()) {
                if (!target.renameTo(backup)) return null
                backupPreserved = true
            }
            if (!temp.renameTo(target)) {
                // 仅在确认旧备份已成功恢复到正式文件名后，才解除保留；否则标记待恢复。
                if (backup.exists() && backup.renameTo(target)) backupPreserved = false
                else if (backupPreserved) markBackupPendingRestore(activity, "", backupName)
                return null
            }
            // 新副本已成功就位，此时旧备份才可被安全清理。
            runCatching { backup.delete() }
            backupPreserved = false
            committed = true
            val docId = "primary:${Environment.DIRECTORY_DOWNLOADS}/$PUBLIC_SUBDIR/$PUBLIC_APK_NAME"
            val encoded = java.net.URLEncoder.encode(docId, "UTF-8").replace("+", "%20")
            return Uri.parse("content://com.android.externalstorage.documents/document/$encoded")
        } finally {
            activeStageFiles -= backupName
            if (!committed) {
                runCatching { temp.delete() }
                if (!backupPreserved) runCatching { backup.delete() }
            }
        }
    }

    /** 流式校验已落盘副本的长度与 SHA-256，防止中途异常留下不完整 APK。 */
    private fun verifyCopy(open: () -> InputStream?, expectedLength: Long, expectedSha: String): Boolean {
        val digest = MessageDigest.getInstance("SHA-256")
        var length = 0L
        val buf = ByteArray(64 * 1024)
        return runCatching {
            val input = open() ?: throw IOException("无法读取已复制的安装包")
            input.use {
                while (true) {
                    val n = it.read(buf)
                    if (n < 0) break
                    length += n
                    digest.update(buf, 0, n)
                }
            }
            length == expectedLength && LanProtocol.hex(digest.digest()).equals(expectedSha, ignoreCase = true)
        }.getOrDefault(false)
    }

    /** 应用是否已获得「安装未知应用」权限（API 26 以下天然具备）。 */
    fun canInstall(context: Context): Boolean =
        Build.VERSION.SDK_INT < 26 || context.packageManager.canRequestPackageInstalls()
}
