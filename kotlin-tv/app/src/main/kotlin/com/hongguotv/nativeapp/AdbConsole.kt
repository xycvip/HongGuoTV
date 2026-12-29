// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.Canvas
import android.net.Uri
import android.provider.OpenableColumns
import com.flyfishxu.kadb.Kadb
import com.hongguotv.core.AdbRetryPolicy
import com.hongguotv.core.AdbUploadPolicy
import com.hongguotv.core.LanProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * ADB 调试台业务能力：健康采样、设备信息、终端命令、截屏/录屏归档、应用与文件管理。
 *
 * 所有设备访问都经 [AdbLink.bridge] 串行走同一条 ADB 会话：只读/幂等操作断线后自动重连重试，
 * 非幂等操作断线后只查询设备真实状态，无法确认则报告结果未知而不重复执行；
 * 录屏需要独占一条流运行数十秒，单独走 [AdbLink.shellLong]，不阻塞遥控与终端。
 */
object AdbConsole {

    // ---------------------------------------------------------------- 数据模型

    data class ShellOutput(val text: String, val exitCode: Int)

    data class SavedFile(
        val name: String,
        val displayPath: String,
        val sizeBytes: Long,
        /** 应用缓存目录里的本地副本，用于页面内预览；下次同类保存时清理旧文件。 */
        val previewPath: String = "",
    )

    data class Health(
        val cpuPercent: Int = -1,
        val cpuSpec: String = "",
        val memPercent: Int = -1,
        val memUsedMb: Long = 0L,
        val memTotalMb: Long = 0L,
        val storagePercent: Int = -1,
        val storageUsedGb: Double = 0.0,
        val storageTotalGb: Double = 0.0,
        val tempC: Int = -1,
        val uptimeSeconds: Long = 0L,
    ) {
        val uptimeText: String get() = formatUptime(uptimeSeconds)
    }

    data class InfoGroup(val title: String, val rows: List<Pair<String, String>>)

    data class AppInfo(
        val pkg: String,
        val versionName: String = "",
        val system: Boolean = false,
        val enabled: Boolean = true,
        val running: Boolean = false,
        val apkSizeBytes: Long = 0L,
        val apkPath: String = "",
        val firstInstallTime: String = "",
        val lastUpdateTime: String = "",
    )

    data class FileEntry(
        val name: String,
        val path: String,
        val isDir: Boolean,
        val sizeBytes: Long = 0L,
        val modifiedAtSec: Long = 0L,
    )

    data class Storage(val usedBytes: Long = 0L, val totalBytes: Long = 0L) {
        val percent: Int get() = if (totalBytes > 0L) (usedBytes * 100L / totalBytes).toInt().coerceIn(0, 100) else -1
    }

    enum class RecQuality(val label: String, val args: String) {
        FHD("1080P · 8Mbps", "--size 1920x1080 --bit-rate 8000000"),
        HD("720P · 4Mbps", "--size 1280x720 --bit-rate 4000000"),
    }

    data class RecordingState(
        val active: Boolean = false,
        val limitSec: Int = 0,
        val quality: String = "",
        val startedAtMs: Long = 0L,
        val saving: Boolean = false,
        val lastSaved: SavedFile? = null,
        val error: String = "",
    )

    // ---------------------------------------------------------------- 格式化

    fun formatUptime(seconds: Long): String {
        if (seconds <= 0L) return "—"
        val days = seconds / 86_400L
        val hours = (seconds % 86_400L) / 3_600L
        val mins = (seconds % 3_600L) / 60L
        return when {
            days > 0L -> "${days} 天 ${hours} 小时"
            hours > 0L -> "${hours} 小时 ${mins} 分钟"
            else -> "${mins.coerceAtLeast(1)} 分钟"
        }
    }

    fun formatSize(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        val kb = 1024.0
        val mb = kb * 1024
        val gb = mb * 1024
        return when {
            bytes >= gb -> String.format(Locale.US, "%.1f GB", bytes / gb)
            bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
            bytes >= kb -> String.format(Locale.US, "%.0f KB", bytes / kb)
            else -> "$bytes B"
        }
    }

    fun formatTime(epochSec: Long): String {
        if (epochSec <= 0L) return ""
        return SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(epochSec * 1000L))
    }

    private fun stamp(ms: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(ms))

    // ---------------------------------------------------------------- 健康采样

    private class HealthSnapshot(
        val cpuA: LongArray?,
        val memInfo: String,
        val df: String,
        val tempRaw: String,
        val uptimeRaw: String,
        val cores: Int,
        val maxFreqKhz: Long?,
    )

    /**
     * 一次 shell 取齐健康采样所需的全部数据。
     * 以前 7 条命令逐条 `session.shell` 要开 7 条 ADB 流，电视慢时一次采样能占 1~2 秒，
     * 又每 3 秒轮询一次，等于大半时间把唯一的 ADB 通道占着，用户点击/遥控/截屏都在排队；
     * 合并成单条脚本后只有一次往返，占用时间大幅缩短。
     */
    private const val HEALTH_SNAPSHOT_SCRIPT =
        "echo @@CPU; head -n 1 /proc/stat; " +
            "echo @@MEM; cat /proc/meminfo; " +
            "echo @@DF; df -k /data; " +
            "echo @@TEMP; cat /sys/class/thermal/thermal_zone0/temp 2>/dev/null; " +
            "echo @@UP; cat /proc/uptime; " +
            "echo @@CORES; grep -c '^cpu[0-9]' /proc/stat; " +
            "echo @@FREQ; for f in /sys/devices/system/cpu/cpu*/cpufreq/cpuinfo_max_freq; " +
            "do cat \$f 2>/dev/null; done | sort -n | tail -1"

    private fun parseHealthSections(text: String): Map<String, String> {
        val map = HashMap<String, String>()
        var key: String? = null
        val buf = StringBuilder()
        fun flush() {
            val k = key ?: return
            map[k] = buf.toString().trim()
        }
        text.lineSequence().forEach { line ->
            if (line.startsWith("@@")) {
                flush()
                key = line.removePrefix("@@").trim()
                buf.setLength(0)
            } else if (key != null) {
                if (buf.isNotEmpty()) buf.append('\n')
                buf.append(line)
            }
        }
        flush()
        return map
    }

    suspend fun health(): Result<Health> {
        // 两段读取分开走 bridge：两次 /proc/stat 采样之间在锁外等待 320ms，
        // 避免三秒一次的健康轮询长时间占着 ADB 互斥锁挡住遥控与终端命令。
        // lowPriority：用户主动操作（遥控、终端、截屏等）优先，健康轮询让路。
        val snap = AdbLink.bridge("健康状态采样失败", lowPriority = true) { session ->
            val sections = parseHealthSections(session.shell(HEALTH_SNAPSHOT_SCRIPT).output.orEmpty())
            HealthSnapshot(
                cpuA = parseCpuSample(sections["CPU"].orEmpty()),
                memInfo = sections["MEM"].orEmpty(),
                df = sections["DF"].orEmpty(),
                tempRaw = sections["TEMP"].orEmpty().trim(),
                uptimeRaw = sections["UP"].orEmpty().trim(),
                cores = sections["CORES"].orEmpty().trim().toIntOrNull() ?: 0,
                maxFreqKhz = sections["FREQ"].orEmpty().trim().toLongOrNull(),
            )
        }.getOrElse { return Result.failure(it) }
        // 采样窗口内再读一次 /proc/stat，两次差值才是实时 CPU 占用。
        delay(320)
        val cpuB = AdbLink.bridge("健康状态采样失败", lowPriority = true) { session ->
            parseCpuSample(runCatching { session.shell("head -n 1 /proc/stat").output.orEmpty() }.getOrDefault(""))
        }.getOrNull()
        val cpuA = snap.cpuA
        val cpuPercent = if (cpuA != null && cpuB != null) {
            val total = cpuB[0] - cpuA[0]
            val idle = cpuB[1] - cpuA[1]
            if (total > 0L) (((total - idle).toDouble() / total) * 100.0).toInt().coerceIn(0, 100) else -1
        } else -1
        val memTotalKb = memKb(snap.memInfo, "MemTotal")
        val memAvailKb = memKb(snap.memInfo, "MemAvailable").takeIf { it > 0L }
            ?: (memKb(snap.memInfo, "MemFree") + memKb(snap.memInfo, "Buffers") + memKb(snap.memInfo, "Cached"))
        val memUsedKb = (memTotalKb - memAvailKb).coerceAtLeast(0L)
        val memPercent = if (memTotalKb > 0L) (memUsedKb * 100L / memTotalKb).toInt().coerceIn(0, 100) else -1
        val storage = parseDfK(snap.df)
        val tempC = snap.tempRaw.toDoubleOrNull()?.let { raw ->
            val celsius = if (raw > 1000.0) raw / 1000.0 else raw
            if (celsius in 1.0..150.0) celsius.toInt() else -1
        } ?: -1
        val uptimeSeconds = snap.uptimeRaw.substringBefore(' ').toDoubleOrNull()?.toLong() ?: 0L
        return Result.success(
            Health(
                cpuPercent = cpuPercent,
                cpuSpec = buildString {
                    if (snap.cores > 0) append("${snap.cores} 核")
                    val maxFreqKhz = snap.maxFreqKhz
                    if (maxFreqKhz != null && maxFreqKhz > 0L) {
                        if (isNotEmpty()) append(" · ")
                        append("最高 ")
                        append(String.format(Locale.US, "%.1f", maxFreqKhz / 1_000_000.0))
                        append("GHz")
                    }
                }.ifBlank { "实时采样" },
                memPercent = memPercent,
                memUsedMb = memUsedKb / 1024L,
                memTotalMb = memTotalKb / 1024L,
                storagePercent = storage.percent,
                storageUsedGb = storage.usedBytes / (1024.0 * 1024.0 * 1024.0),
                storageTotalGb = storage.totalBytes / (1024.0 * 1024.0 * 1024.0),
                tempC = tempC,
                uptimeSeconds = uptimeSeconds,
            ),
        )
    }

    private fun parseCpuSample(line: String): LongArray? {
        val parts = line.trim().split(Regex("\\s+"))
        if (parts.size < 5 || parts[0] != "cpu") return null
        val nums = parts.drop(1).mapNotNull { it.toLongOrNull() }
        if (nums.size < 4) return null
        // idle + iowait 都算空闲，其余为忙碌时间。
        val idle = nums[3] + nums.getOrElse(4) { 0L }
        return longArrayOf(nums.sum(), idle)
    }

    private fun memKb(text: String, key: String): Long =
        Regex("(?m)^$key:\\s+(\\d+)").find(text)?.groupValues?.get(1)?.toLongOrNull() ?: 0L

    private fun parseDfK(text: String): Storage {
        val line = text.lineSequence().map { it.trim() }.lastOrNull { row ->
            val cols = row.split(Regex("\\s+"))
            cols.size >= 6 && cols[1].toLongOrNull() != null && cols[2].toLongOrNull() != null
        } ?: return Storage()
        val cols = line.split(Regex("\\s+"))
        val totalKb = cols[1].toLongOrNull() ?: 0L
        val usedKb = cols[2].toLongOrNull() ?: 0L
        return Storage(usedKb * 1024L, totalKb * 1024L)
    }

    // ---------------------------------------------------------------- 设备信息

    suspend fun specs(): Result<List<InfoGroup>> = AdbLink.bridge("读取设备信息失败", timeoutMs = 45_000L) { session ->
        fun sh(cmd: String): String = session.shell(cmd).output.orEmpty().trim()
        fun prop(key: String): String = sh("getprop $key")
        val release = prop("ro.build.version.release")
        val sdk = prop("ro.build.version.sdk")
        val memInfo = sh("cat /proc/meminfo")
        val memTotalGb = memKb(memInfo, "MemTotal") / (1024.0 * 1024.0)
        val memText = if (memTotalGb > 0.0) String.format(Locale.US, "%.1f GB", memTotalGb) else ""
        val ip = sh("ip addr show wlan0 2>/dev/null | grep 'inet ' | head -n 1")
            .removePrefix("inet ").substringBefore('/').trim()
        val status = AdbLink.status.value
        val versionText = listOfNotNull(
            release.takeIf { it.isNotBlank() }?.let { "Android $it" },
            sdk.takeIf { it.isNotBlank() }?.let { "API $it" },
        ).joinToString(" ")
        listOf(
            InfoGroup(
                "硬件与系统",
                listOf(
                    "设备型号" to prop("ro.product.model"),
                    "设备代号" to prop("ro.product.device"),
                    "系统版本" to versionText,
                    "安全补丁" to prop("ro.build.version.security_patch"),
                    "SoC 平台" to prop("ro.hardware"),
                    "CPU 架构" to prop("ro.product.cpu.abi"),
                    "GPU" to prop("ro.hardware.egl"),
                    "运行内存" to memText,
                    "内核版本" to sh("uname -r"),
                    "序列号" to prop("ro.serialno"),
                ).map { (k, v) -> k to v.ifBlank { "未知" } },
            ),
            InfoGroup(
                "显示与连接",
                listOf(
                    "屏幕分辨率" to parseWmSize(sh("wm size")),
                    "物理密度" to parseWmDensity(sh("wm density")),
                    "网络地址" to ip.ifBlank { "未连接 Wi-Fi" },
                    "连接地址" to if (status.host.isNotBlank()) "${status.host}:${status.port}" else "",
                    "电视端红果TV" to if (status.appInstalled) "已安装" else "未安装",
                ).map { (k, v) -> k to v.ifBlank { "未知" } },
            ),
        )
    }

    private fun parseWmSize(text: String): String {
        val physical = Regex("Physical size:\\s*(\\d+x\\d+)").find(text)?.groupValues?.get(1)
        val override = Regex("Override size:\\s*(\\d+x\\d+)").find(text)?.groupValues?.get(1)
        return when {
            override != null && physical != null -> "$override（物理 $physical）"
            override != null -> override
            physical != null -> physical
            else -> ""
        }
    }

    private fun parseWmDensity(text: String): String {
        val physical = Regex("Physical density:\\s*(\\d+)").find(text)?.groupValues?.get(1)
        val override = Regex("Override density:\\s*(\\d+)").find(text)?.groupValues?.get(1)
        val dpi = override ?: physical ?: return ""
        return "$dpi dpi"
    }

    // ---------------------------------------------------------------- 终端

    private const val MAX_TERMINAL_CHARS = 24_000

    suspend fun shell(command: String): Result<ShellOutput> {
        val cmd = command.trim()
        if (cmd.isEmpty()) return Result.failure(IllegalArgumentException("请输入要执行的命令"))
        return AdbLink.bridge(
            "命令执行失败",
            retryClass = AdbRetryPolicy.Idempotency.NON_IDEMPOTENT,
            timeoutMs = 60_000L,
        ) { session ->
            // 终端命令可有任意副作用，断线后无法确认是否已执行，绝不自动重放。
            val res = session.shell(cmd)
            val text = buildString {
                res.output.orEmpty().takeIf { it.isNotBlank() }?.let { append(it.trimEnd()) }
                res.errorOutput.orEmpty().takeIf { it.isNotBlank() }?.let { err ->
                    if (isNotEmpty()) append('\n')
                    append(err.trimEnd())
                }
                if (isEmpty()) append("（无输出）")
                if (res.exitCode != 0) {
                    if (isNotEmpty() && !endsWith("\n")) append('\n')
                    append("[exit ${res.exitCode}]")
                }
            }
            val clipped = if (text.length > MAX_TERMINAL_CHARS) {
                text.take(MAX_TERMINAL_CHARS) + "\n…（输出过长，已截断）"
            } else text
            ShellOutput(clipped, res.exitCode)
        }
    }

    // ---------------------------------------------------------------- 截屏与录屏

    /** 保留一份本地预览副本（截屏/录屏各只留最新一份），用于页面内直接预览。 */
    private fun retainPreview(app: Context, src: File, name: String): String {
        val dir = File(app.cacheDir, "adb-preview").apply { mkdirs() }
        val prefix = if (name.startsWith("截屏_")) "截屏_" else "录屏_"
        dir.listFiles()?.forEach { f ->
            if (f.name.startsWith(prefix) && f.name != name) runCatching { f.delete() }
        }
        val dst = File(dir, name)
        runCatching { src.copyTo(dst, overwrite = true) }
        return dst.takeIf { it.isFile && it.length() > 0L }?.absolutePath.orEmpty()
    }

    suspend fun screenshot(context: Context): Result<SavedFile> {
        // 截屏期间暂停后台图标拉取，避免大 APK 拉取插进轮询把截屏拖慢。
        pauseIconLoadingForUser()
        val app = context.applicationContext
        val stamp = stamp()
        val name = "截屏_$stamp.png"
        val remote = "/data/local/tmp/hongguo_shot_$stamp.png"
        return AdbLink.bridge(
            "截屏失败，请检查 ADB 连接",
            retryClass = AdbRetryPolicy.Idempotency.NON_IDEMPOTENT,
            timeoutMs = 60_000L,
        ) { session ->
            // 截屏会写入并清理电视临时文件，断线后不自动重放整段流程。
            val res = session.shell("screencap -p ${AdbLink.shellQuote(remote)}")
            val out = listOfNotNull(res.output, res.errorOutput).joinToString("\n").trim()
            if (res.exitCode != 0 || out.contains("Error", ignoreCase = true) || out.contains("Exception", ignoreCase = true)) {
                runCatching { session.shell("rm -f ${AdbLink.shellQuote(remote)}") }
                error("截屏失败：${out.ifBlank { "exit=${res.exitCode}" }.take(80)}")
            }
            val tmp = File(app.cacheDir, "adb-archive/$name").also { it.parentFile?.mkdirs() }
            try {
                tmp.delete()
                if (app.cacheDir.usableSpace < 4L * 1024 * 1024) error("手机存储空间不足，无法保存截屏")
                session.pull(tmp, remote)
                if (!tmp.isFile || tmp.length() <= 0L) error("截屏文件为空，请确认电视允许截屏")
                val size = tmp.length()
                // 先在 publish 复制原图到预览缓存：publish 成功后会删除临时文件，
                // 之前先 publish 再复制导致预览副本永远取不到，页面内不显示预览。
                val preview = retainPreview(app, tmp, name)
                val published = LanIncomingFiles.publish(app, name, tmp, LanIncomingFiles.SHOT_SUBDIR)
                    ?: error("无法保存到手机 Download/红果TV/截屏（可能空间不足）")
                SavedFile(name, published, size, preview)
            } finally {
                runCatching { tmp.delete() }
                if (runCatching { session.shell("rm -f ${AdbLink.shellQuote(remote)}") }.isFailure) {
                    pendingRemoteCaptures += remote
                }
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _recording = MutableStateFlow(RecordingState())
    val recording: StateFlow<RecordingState> = _recording.asStateFlow()
    private var recJob: Job? = null
    /** 删除失败的远程临时文件：手机进程被杀、电视重启或拉取中断后，待下次 ADB 连接成功时补清。 */
    private val pendingRemoteCaptures = ConcurrentLinkedQueue<String>()

    init {
        // 连接建立瞬间清理上一轮残留的截屏/录屏临时文件，避免低内存电视 /data/local/tmp 被占满。
        scope.launch {
            var wasConnected = false
            AdbLink.status.collect { st ->
                val connected = st.connected
                if (connected && !wasConnected) scope.launch { recoverRemoteCaptures() }
                wasConnected = connected
            }
        }
    }

    private suspend fun recoverRemoteCaptures() {
        if (_recording.value.active || _recording.value.saving) return
        val leftovers = ArrayList(pendingRemoteCaptures)
        pendingRemoteCaptures.clear()
        val cmd = buildString {
            append("rm -f /data/local/tmp/hongguo_shot_*.png /data/local/tmp/hongguo_rec_*.mp4")
            leftovers.forEach { append(" ${AdbLink.shellQuote(it)}") }
        }
        runCatching { AdbLink.shellLong(cmd) }
    }

    /** 录屏结束后等 screenrecord 进程退出并确认远端文件大小稳定，避免拉到尚未写完的半截 mp4。 */
    private suspend fun waitForRemoteFileSettled(remote: String): Boolean =
        AdbLink.bridge("等待录屏写入完成", silent = true) { session ->
            // 用可提前 break 的循环：screenrecord 一退出就立刻进入文件大小稳定检查，
            // 不再因 return@repeat 只跳过当前轮次而固定多等 3 秒。
            for (attempt in 0 until 12) {
                val busy = runCatching {
                    session.shell("pgrep -x screenrecord >/dev/null 2>&1 && echo BUSY || echo IDLE")
                        .output.orEmpty().trim() == "BUSY"
                }.getOrDefault(false)
                if (!busy) break
                Thread.sleep(250)
            }
            val sizeCmd = "stat -c %s ${AdbLink.shellQuote(remote)} 2>/dev/null || wc -c < ${AdbLink.shellQuote(remote)} 2>/dev/null"
            var prev = -1L
            repeat(4) {
                val size = runCatching {
                    session.shell(sizeCmd).output.orEmpty().trim().toLongOrNull()
                }.getOrDefault(null) ?: 0L
                if (size > 0L && size == prev) return@bridge true
                prev = size
                Thread.sleep(300)
            }
            prev > 0L
        }.getOrDefault(false)

    /**
     * 开始录屏。系统 screenrecord 最长 3 分钟，超过按 180s 截断；
     * 结束后自动拉回手机归档到 Download/红果TV/录屏 并删除电视临时文件。
     */
    fun startRecording(context: Context, limitSec: Int, quality: RecQuality) {
        val current = _recording.value
        if (current.active || current.saving) return
        if (!AdbLink.status.value.connected) {
            _recording.update { it.copy(error = "请先连接 ADB") }
            return
        }
        val app = context.applicationContext
        val limit = limitSec.coerceIn(1, 180)
        val startAt = System.currentTimeMillis()
        val stamp = stamp(startAt)
        val remote = "/data/local/tmp/hongguo_rec_$stamp.mp4"
        _recording.value = RecordingState(
            active = true, limitSec = limit, quality = quality.label, startedAtMs = startAt, error = "",
        )
        pauseIconLoadingForUser()
        AdbLink.holdProbe(true)
        recJob = scope.launch {
            try {
                val cmd = "screenrecord --time-limit $limit ${quality.args} ${AdbLink.shellQuote(remote)}"
                val res = AdbLink.shellLong(cmd)
                finalizeRecording(app, remote, stamp, startAt, quality.label, res)
            } finally {
                withContext(NonCancellable) {
                    AdbLink.holdProbe(false)
                }
            }
        }
    }

    /** 手动停止当前录屏：向电视上的 screenrecord 发送 SIGINT 让文件正常收尾。 */
    fun stopRecording() {
        if (!_recording.value.active) return
        scope.launch { sendStopSignal() }
    }

    /**
     * 断开 ADB 前调用：先让电视端收尾，再等待本次录屏拉回归档（最长 [timeoutMs]）。
     * 超时后强制复位录制态，避免断开后 UI 永久停在「录制中」且无法再次开始。
     */
    suspend fun stopRecordingAndAwait(timeoutMs: Long = 6_000L) {
        val job = recJob
        if (_recording.value.active) sendStopSignal()
        if (job != null && withTimeoutOrNull(timeoutMs) { job.join() } == null) {
            job.cancel()
            // 给 finally 里的锁释放与本地临时文件清理一点收尾时间，再继续断开。
            withTimeoutOrNull(800L) { job.join() }
            recJob = null
            _recording.update { it.copy(active = false, saving = false, error = "已断开 ADB，录屏未保存") }
        }
    }

    private suspend fun sendStopSignal() {
        val first = AdbLink.shellLong("pkill -INT screenrecord 2>/dev/null || killall -INT screenrecord 2>/dev/null")
        if (first.isFailure) AdbLink.shellLong("killall -INT screenrecord")
    }

    fun dismissRecordingNotice() {
        _recording.update { it.copy(error = "", lastSaved = null) }
    }

    private suspend fun finalizeRecording(
        app: Context,
        remote: String,
        stamp: String,
        startAt: Long,
        quality: String,
        res: Result<AdbLink.ShellResult>,
    ) {
        _recording.update { it.copy(active = false, saving = true) }
        val elapsedSec = ((System.currentTimeMillis() - startAt + 500L) / 1000L).coerceAtLeast(1L).toInt()
        val name = "录屏_${stamp}_${elapsedSec}s.mp4"
        val tmp = File(app.cacheDir, "adb-archive/$name").also { it.parentFile?.mkdirs() }
        val outcome = runCatching {
            val shell = res.getOrThrow()
            val failText = shell.text
            // 正常录屏被 SIGINT 结束时退出码可能非 0，只把明确的错误/命令缺失当失败。
            if (shell.exitCode != 0 && (failText.contains("error", ignoreCase = true) ||
                    failText.contains("not found", ignoreCase = true))
            ) {
                error("录屏失败：${failText.take(80)}")
            }
            // 录屏结束（尤其 SIGINT 手动停止或 180s 截断）后 mp4 可能仍在刷盘，先等写完再拉。
            if (!waitForRemoteFileSettled(remote)) error("录屏文件尚未写完或电视已重启，本次未保存")
            val pulled = AdbLink.bridge(
                "拉取录屏失败",
                retryClass = AdbRetryPolicy.Idempotency.NON_IDEMPOTENT,
                timeoutMs = 90_000L,
            ) { session ->
                try {
                    tmp.delete()
                    if (app.cacheDir.usableSpace < 4L * 1024 * 1024) error("手机存储空间不足，无法保存录屏")
                    session.pull(tmp, remote)
                } finally {
                    if (runCatching { session.shell("rm -f ${AdbLink.shellQuote(remote)}") }.isFailure) {
                        pendingRemoteCaptures += remote
                    }
                }
            }
            pulled.getOrThrow()
            if (!tmp.isFile || tmp.length() <= 0L) error("录屏文件为空，请确认电视允许屏幕录制")
            val size = tmp.length()
            // 同样先保留本地预览副本，publish 会删除临时文件。
            val preview = retainPreview(app, tmp, name)
            val published = LanIncomingFiles.publish(app, name, tmp, LanIncomingFiles.REC_SUBDIR)
                ?: error("无法保存到手机 Download/红果TV/录屏")
            SavedFile(name, published, size, preview)
        }
        outcome.onSuccess { saved ->
            _recording.update {
                it.copy(active = false, saving = false, lastSaved = saved, error = "")
            }
        }.onFailure { e ->
            runCatching { tmp.delete() }
            // 拉取中断或电视重启时远端文件可能还在，登记待下次连接成功时补清。
            pendingRemoteCaptures += remote
            val message = e.message?.takeIf { it.isNotBlank() }?.let { raw ->
                if (raw.any { ch -> ch.code > 127 }) raw else AdbLink.friendlyAdbError(e, "录屏未保存，请检查 ADB 连接")
            } ?: "录屏未保存，请检查 ADB 连接"
            _recording.update { it.copy(active = false, saving = false, error = message) }
        }
        recJob = null
    }

    // ---------------------------------------------------------------- 应用图标 / 本地安装

    private val iconScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** 全局唯一的图标传输队列：同一时间只有一个图标任务能进入 ADB 通道，可见行优先。 */
    internal val iconQueue = AdbIconQueue()
    private val iconRetryAt = ConcurrentHashMap<String, Long>()
    private val iconAttempts = ConcurrentHashMap<String, Int>()
    /** listApps 时批量获取的包名 → APK 路径，省掉每个图标单独 pm path 的一次 shell。 */
    private val iconApkPaths = ConcurrentHashMap<String, String>()
    /** 正在真正执行拉取（已拿到 ADB 锁）的包名；滚动取消时跳过它，避免打断已开始的传输。 */
    @Volatile private var iconRunningPkg: String = ""
    /** 用户主动下载/上传/安装/文件列表期间暂停图标队列，避免后台 APK 拉取抢占同一条 ADB 通道。 */
    @Volatile private var iconPauseUntil: Long = 0L
    /** 与 iconQueue 在同一把锁下交接，保证入队/清空与 worker 挂起之间不会丢唤醒信号。 */
    private var iconSignal: CompletableDeferred<Unit>? = null
    @Volatile private var iconStaleCleaned = false
    /** 队列任务复用同一个 applicationContext，避免队列持有 Activity 上下文。 */
    @Volatile private var iconAppContext: Context? = null
    private var iconRetryJob: Job? = null
    private val _iconRevision = MutableStateFlow(0L)
    /** 每次有图标写入缓存就 +1，列表里的字母图标据此重新读取本地缓存。 */
    val iconRevision: StateFlow<Long> = _iconRevision.asStateFlow()
    private val _iconBusy = MutableStateFlow(false)
    /** 当前是否还有图标在后台拉取/解析，供列表头部显示进度提示。 */
    val iconBusy: StateFlow<Boolean> = _iconBusy.asStateFlow()

    private sealed class IconWorkerAction {
        data class Run(val request: AdbIconQueue.Request) : IconWorkerAction()
        data class Pause(val remainingMs: Long) : IconWorkerAction()
        data class Wait(val signal: CompletableDeferred<Unit>) : IconWorkerAction()
    }

    init {
        iconScope.launch { iconWorkerLoop() }
    }

    /** 进程上次被杀时可能留下未删完的临时 APK，首次请求图标时清理一次。 */
    private fun cleanStaleIconApksOnce(app: Context) {
        if (iconStaleCleaned) return
        iconStaleCleaned = true
        iconScope.launch {
            File(app.cacheDir, "adb-icons").listFiles { f ->
                f.name.startsWith("tmp-") && f.name.endsWith(".apk")
            }?.forEach { runCatching { it.delete() } }
        }
    }

    private fun signalIconWorker() {
        val signal = synchronized(iconQueue) {
            iconSignal?.let { pending ->
                iconSignal = null
                pending
            }
        }
        signal?.complete(Unit)
    }

    private fun updateIconBusy() {
        val busy = synchronized(iconQueue) { iconRunningPkg.isNotEmpty() || !iconQueue.isEmpty() }
        _iconBusy.value = busy
    }

    /** 唯一图标 worker：串行执行；用户主动操作期间只等待，不占用 ADB 通道；空闲时挂起等信号。 */
    private suspend fun iconWorkerLoop() {
        while (true) {
            val action: IconWorkerAction = synchronized(iconQueue) {
                val pauseLeft = iconPauseUntil - System.currentTimeMillis()
                if (pauseLeft > 0L) {
                    IconWorkerAction.Pause(pauseLeft)
                } else {
                    // 单次 poll 判空：队列清空与 worker 持锁不是同一把锁，不能用 isEmpty + poll()!!。
                    val next = iconQueue.poll()
                    if (next != null) IconWorkerAction.Run(next)
                    else IconWorkerAction.Wait(CompletableDeferred<Unit>().also { iconSignal = it })
                }
            }
            when (action) {
                is IconWorkerAction.Wait -> action.signal.await()
                is IconWorkerAction.Pause -> {
                    delay(action.remainingMs)
                    // 暂停结束触发一次 UI 刷新，让主动操作前未排上队的可见行继续补齐图标。
                    if (iconPauseUntil <= System.currentTimeMillis()) _iconRevision.update { it + 1 }
                }
                is IconWorkerAction.Run -> runIconRequest(action.request)
            }
        }
    }

    private suspend fun runIconRequest(request: AdbIconQueue.Request) {
        val pkg = request.pkg
        val app = iconAppContext ?: return
        try {
            val now = System.currentTimeMillis()
            if (cachedAppIcon(app, pkg) != null) return
            if (now < (iconRetryAt[pkg] ?: 0L) || (iconAttempts[pkg] ?: 0) >= ICON_MAX_ATTEMPTS) return
            iconRunningPkg = pkg
            updateIconBusy()
            val file = loadAppIconInternal(app, pkg)
            if (file != null) {
                iconRetryAt.remove(pkg)
                iconAttempts.remove(pkg)
                _iconRevision.update { it + 1 }
            } else {
                registerIconFailure(pkg)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            registerIconFailure(pkg)
        } finally {
            // 无论成功、失败、取消或 ADB 超时都复位，防止队列永久停在「有任务执行中」。
            if (iconRunningPkg == pkg) iconRunningPkg = ""
            updateIconBusy()
        }
    }

    /** 已缓存的应用图标文件；命中时 UI 可立即显示，无需等待 ADB。 */
    fun cachedAppIcon(context: Context, pkg: String): File? {
        val file = File(File(context.applicationContext.cacheDir, "adb-icons"), "${iconKey(pkg)}.png")
        return file.takeIf { it.isFile && it.length() > 0L }
    }

    private fun iconKey(pkg: String): String = pkg.replace(Regex("[^A-Za-z0-9._-]"), "_")

    /**
     * 后台排队拉取应用图标（与 Compose 行生命周期解耦：列表滚动/重组不会误记失败）。
     * 全局单 worker 串行；同一包名去重；失败后进入冷却，成功后写入缓存并通知 UI 刷新。
     */
    fun requestAppIcon(context: Context, pkg: String, visible: Boolean = true) {
        if (pkg.isBlank()) return
        val app = context.applicationContext
        iconAppContext = app
        if (cachedAppIcon(app, pkg) != null) return
        val now = System.currentTimeMillis()
        if (now < (iconRetryAt[pkg] ?: 0L)) return
        if ((iconAttempts[pkg] ?: 0) >= ICON_MAX_ATTEMPTS) return
        if (iconRunningPkg == pkg) return
        cleanStaleIconApksOnce(app)
        if (iconQueue.enqueue(pkg, visible)) {
            updateIconBusy()
            signalIconWorker()
        }
    }

    /** 某一行滚出屏幕时取消它还在排队的图标请求，让当前可见应用的图标优先加载。 */
    fun cancelIconRequest(pkg: String) {
        if (pkg.isBlank() || iconRunningPkg == pkg) return
        if (iconQueue.remove(pkg)) updateIconBusy()
    }

    /**
     * 用户主动发起下载/上传/安装/卸载/文件列表等操作时调用：清空尚未开始的图标排队并暂停数秒，
     * 让用户操作优先使用 ADB 通道；已在传输中的那一个不强制打断，避免破坏 ADB 会话。
     */
    fun pauseIconLoadingForUser(pauseMs: Long = 4_000L) {
        iconPauseUntil = maxOf(iconPauseUntil, System.currentTimeMillis() + pauseMs)
        iconQueue.clear()
        updateIconBusy()
        signalIconWorker()
    }

    private fun registerIconFailure(pkg: String) {
        val attempts = (iconAttempts[pkg] ?: 0) + 1
        iconAttempts[pkg] = attempts
        iconRetryAt[pkg] = System.currentTimeMillis() + ICON_RETRY_COOLDOWN_MS
        if (attempts < ICON_MAX_ATTEMPTS) scheduleIconRetryTick()
    }

    /** 失败冷却结束后统一触发一次 UI 刷新，让未加载的行自动重试，不再永久停在字母图标。 */
    private fun scheduleIconRetryTick() {
        if (iconRetryJob?.isActive == true) return
        iconRetryJob = iconScope.launch {
            delay(ICON_RETRY_COOLDOWN_MS + 300L)
            iconRetryJob = null
            _iconRevision.update { it + 1 }
        }
    }

    /** 离开应用管理页时清空队列，避免后台继续无意义拉取；已在传输中的那一个完成后自动结束。 */
    fun cancelPendingIcons() {
        iconQueue.clear()
        // 重新进入应用管理页时允许之前失败的应用再试一轮，避免一次临时失败被永久判定无图标。
        iconAttempts.clear()
        iconRetryAt.clear()
        updateIconBusy()
    }

    private const val ICON_RETRY_COOLDOWN_MS = 20_000L
    private const val ICON_MAX_ATTEMPTS = 4
    private const val ICON_MAX_APK_BYTES = 320L * 1024 * 1024

    /**
     * 从电视拉取目标应用 APK，用 PackageManager 解析真实应用图标并缓存为 PNG。
     * 失败（无图标/APK 过大/拉取失败/解析失败）返回 null，UI 仍然回退到字母图标。
     */
    private suspend fun loadAppIconInternal(app: Context, pkg: String): File? {
        cachedAppIcon(app, pkg)?.let { return it }
        val iconDir = File(app.cacheDir, "adb-icons").apply { mkdirs() }
        val iconFile = File(iconDir, "${iconKey(pkg)}.png")
        val tmpApk = File(iconDir, "tmp-${iconKey(pkg)}-${System.currentTimeMillis()}.apk")
        return try {
            val pulled = AdbLink.bridge(
                "读取应用图标失败",
                silent = true,
                lowPriority = true,
                timeoutMs = 90_000L,
            ) { session ->
                var remote = iconApkPaths[pkg].orEmpty()
                if (remote.isBlank()) {
                    val paths = session.shell("pm path ${AdbLink.shellQuote(pkg)}").output.orEmpty()
                        .lineSequence().map { it.trim() }
                        .filter { it.startsWith("package:") }
                        .map { it.removePrefix("package:") }
                        .filter { it.isNotBlank() }
                        .toList()
                    // 分包应用优先取 base.apk，避免拿到 split 配置包解析不到应用图标。
                    remote = paths.firstOrNull { it.endsWith("/base.apk") } ?: paths.firstOrNull().orEmpty()
                    if (remote.isNotBlank()) iconApkPaths[pkg] = remote
                }
                if (remote.isBlank()) return@bridge null
                val size = session.shell("stat -c %s ${AdbLink.shellQuote(remote)}").output.orEmpty()
                    .trim().toLongOrNull() ?: 0L
                if (size > ICON_MAX_APK_BYTES) return@bridge null
                tmpApk.parentFile?.mkdirs()
                tmpApk.delete()
                session.pull(tmpApk, remote)
                tmpApk.takeIf { it.isFile && it.length() > 0L }
            }.getOrNull() ?: return null
            if (!pulled.isFile) return null
            val pm = app.packageManager
            val info = pm.getPackageArchiveInfo(pulled.absolutePath, 0) ?: return null
            val appInfo = info.applicationInfo ?: return null
            @Suppress("DEPRECATION")
            appInfo.sourceDir = pulled.absolutePath
            @Suppress("DEPRECATION")
            appInfo.publicSourceDir = pulled.absolutePath
            val drawable = runCatching { appInfo.loadIcon(pm) }.getOrNull() ?: return null
            val raw = when (drawable) {
                is BitmapDrawable -> drawable.bitmap
                else -> {
                    val w = drawable.intrinsicWidth.takeIf { it > 0 } ?: 108
                    val h = drawable.intrinsicHeight.takeIf { it > 0 } ?: 108
                    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(bmp)
                    drawable.setBounds(0, 0, w, h)
                    drawable.draw(canvas)
                    bmp
                }
            }
            val maxSide = 108
            val bitmap = if (raw.width > maxSide || raw.height > maxSide) {
                val ratio = maxSide.toFloat() / maxOf(raw.width, raw.height)
                Bitmap.createScaledBitmap(
                    raw,
                    (raw.width * ratio).toInt().coerceAtLeast(1),
                    (raw.height * ratio).toInt().coerceAtLeast(1),
                    true,
                )
            } else raw
            iconFile.parentFile?.mkdirs()
            FileOutputStream(iconFile).use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 92, out)
            }
            iconFile.takeIf { it.length() > 0L }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { tmpApk.delete() }
            if (iconRunningPkg == pkg) iconRunningPkg = ""
        }
    }

    /**
     * 选择手机里的 APK 文件安装到电视：复制到缓存后经 ADB 推送并安装，
     * 成功后由电视端清除临时安装包，避免残留。
     */
    suspend fun installLocalApk(context: Context, uri: Uri): Result<AdbLink.InstallOutcome> {
        pauseIconLoadingForUser()
        val app = context.applicationContext
        val dir = File(app.cacheDir, "adb-upload").apply { mkdirs() }
        var name = ""
        val owned = HashSet<File>()
        val copied = runCatching {
            var display = ""
            runCatching {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) display = c.getString(0).orEmpty()
                }
            }
            val clean = display.trim().ifBlank { "selected-${System.currentTimeMillis()}.apk" }
                .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            require(clean.lowercase().endsWith(".apk")) { "请选择 .apk 安装包" }
            name = clean
            val tmp = File(dir, "upload-${System.currentTimeMillis()}-$clean")
            owned += tmp
            val input = context.contentResolver.openInputStream(uri) ?: error("无法打开所选文件")
            input.use { ins -> tmp.outputStream().use { outs -> ins.copyTo(outs) } }
            require(tmp.length() > 0L) { "所选文件为空" }
            tmp
        }
        val apk = copied.getOrElse { e ->
            owned.forEach { runCatching { it.delete() } }
            return Result.failure(e)
        }
        return try {
            AdbLink.installLocalApk(apk, name)
        } finally {
            owned.forEach { runCatching { it.delete() } }
        }
    }

    // ---------------------------------------------------------------- 应用管理

    private fun pmPackages(session: Kadb, flag: String): List<String> =
        session.shell("pm list packages $flag").output.orEmpty().lineSequence()
            .map { it.trim().removePrefix("package:").trim() }
            .filter { it.isNotBlank() }
            .toList()

    private fun runningPackages(session: Kadb): Set<String> {
        val out = runCatching { session.shell("ps -A").output.orEmpty() }.getOrDefault("")
        return out.lineSequence().mapNotNull { line ->
            val tokens = line.trim().split(Regex("\\s+"))
            if (tokens.size < 2) return@mapNotNull null
            tokens.lastOrNull()?.substringBefore(':')?.takeIf { it.isNotBlank() }
        }.toSet()
    }

    /** 解析 `pm list packages -f`：`package:/path/base.apk=com.pkg`，同一包多个 split 时保留 base.apk。 */
    private fun packageApkPaths(session: Kadb): Map<String, String> {
        val out = runCatching { session.shell("pm list packages -f").output.orEmpty() }.getOrDefault("")
        val map = HashMap<String, String>()
        out.lineSequence().forEach { line ->
            val clean = line.trim().removePrefix("package:")
            val eq = clean.lastIndexOf('=')
            if (eq <= 0 || eq >= clean.length - 1) return@forEach
            val path = clean.substring(0, eq).trim()
            val pkg = clean.substring(eq + 1).trim()
            if (path.isBlank() || pkg.isBlank()) return@forEach
            val prev = map[pkg]
            if (prev == null || path.endsWith("/base.apk")) map[pkg] = path
        }
        return map
    }

    private fun isRunning(session: Kadb, pkg: String): Boolean = pkg in runningPackages(session)

    suspend fun listApps(): Result<List<AppInfo>> = AdbLink.bridge("读取电视应用列表失败") { session ->
        val user = pmPackages(session, "-3")
        val system = pmPackages(session, "-s")
        val disabled = pmPackages(session, "-d").toHashSet()
        val running = runningPackages(session)
        // 一次 shell 批量取所有包名对应的 APK 路径，后续图标加载不必每个包再 pm path。
        runCatching { iconApkPaths.putAll(packageApkPaths(session)) }
        val seen = HashSet<String>()
        val apps = ArrayList<AppInfo>(user.size + system.size)
        user.forEach { pkg ->
            if (seen.add(pkg)) {
                apps += AppInfo(pkg = pkg, system = false, enabled = pkg !in disabled, running = pkg in running)
            }
        }
        system.forEach { pkg ->
            if (seen.add(pkg)) {
                apps += AppInfo(pkg = pkg, system = true, enabled = pkg !in disabled, running = pkg in running)
            }
        }
        apps.sortWith(compareBy<AppInfo> { it.system }.thenBy { it.pkg.lowercase(Locale.US) })
        apps
    }

    suspend fun appDetail(pkg: String): Result<AppInfo> = AdbLink.bridge("读取应用信息失败") { session ->
        val dump = session.shell("dumpsys package ${AdbLink.shellQuote(pkg)}").output.orEmpty()
        val version = Regex("versionName=(\\S+)").find(dump)?.groupValues?.get(1).orEmpty()
        val first = Regex("firstInstallTime=(.+)").find(dump)?.groupValues?.get(1)?.trim().orEmpty()
        val updated = Regex("lastUpdateTime=(.+)").find(dump)?.groupValues?.get(1)?.trim().orEmpty()
        val flags = Regex("(?:pkgFlags|flags)=\\[([^\\]]*)]").find(dump)?.groupValues?.get(1).orEmpty()
        val system = Regex("\\bSYSTEM\\b").containsMatchIn(flags) ||
            listOf("codePath=/system", "codePath=/product", "codePath=/vendor", "codePath=/system_ext")
                .any { dump.contains(it) }
        val enabledState = Regex("User 0:.*?\\benabled=(\\d+)").find(dump)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val apkPath = session.shell("pm path ${AdbLink.shellQuote(pkg)}").output.orEmpty().lineSequence()
            .map { it.trim().removePrefix("package:") }
            .filter { it.endsWith(".apk") }
            .let { paths -> paths.firstOrNull { it.endsWith("/base.apk") } ?: paths.firstOrNull().orEmpty() }
        val size = if (apkPath.isNotBlank()) {
            session.shell("stat -c %s ${AdbLink.shellQuote(apkPath)}").output.trim().toLongOrNull() ?: 0L
        } else 0L
        AppInfo(
            pkg = pkg,
            versionName = version.ifBlank { "—" },
            system = system,
            enabled = enabledState < 2,
            running = isRunning(session, pkg),
            apkSizeBytes = size,
            apkPath = apkPath,
            firstInstallTime = first,
            lastUpdateTime = updated,
        )
    }

    private fun launchPackage(session: Kadb, pkg: String): String? {
        val resolved = session.shell(
            "cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER ${AdbLink.shellQuote(pkg)}",
        ).output.orEmpty().lineSequence().map { it.trim() }.firstOrNull { it.startsWith("$pkg/") }
        val commands = buildList {
            if (resolved != null) add("am start -n ${AdbLink.shellQuote(resolved)}")
            add("monkey -p ${AdbLink.shellQuote(pkg)} -c android.intent.category.LEANBACK_LAUNCHER 1")
            add("am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p ${AdbLink.shellQuote(pkg)}")
        }
        val failWords = listOf("Error:", "Exception", "unable to resolve", "No activities found", "does not exist")
        var last = ""
        for (cmd in commands) {
            val res = session.shell(cmd)
            val out = listOfNotNull(res.output, res.errorOutput).joinToString("\n").trim()
            last = out
            val failed = res.exitCode != 0 || failWords.any { out.contains(it, ignoreCase = true) }
            if (!failed) return null
        }
        return last.ifBlank { "启动失败" }.take(120)
    }

    suspend fun launchApp(pkg: String): Result<Unit> = AdbLink.bridge(
        "启动应用失败",
        retryClass = AdbRetryPolicy.Idempotency.NON_IDEMPOTENT,
        verify = { s ->
            // 启动动作可能已成功但回执丢失；只有确认进程已运行才报告成功，否则结果未知。
            if (isRunning(s, pkg)) AdbRetryPolicy.Verification.Applied(Unit) else AdbRetryPolicy.Verification.Unknown
        },
    ) { session ->
        launchPackage(session, pkg)?.let { error("启动失败：$it") }
    }

    suspend fun forceStop(pkg: String): Result<Unit> = AdbLink.bridge(
        "强制停止失败",
        retryClass = AdbRetryPolicy.Idempotency.NON_IDEMPOTENT,
        verify = { s ->
            if (!isRunning(s, pkg)) AdbRetryPolicy.Verification.Applied(Unit) else AdbRetryPolicy.Verification.Unknown
        },
    ) { session ->
        val res = session.shell("am force-stop ${AdbLink.shellQuote(pkg)}")
        val out = listOfNotNull(res.output, res.errorOutput).joinToString("\n").trim()
        if (res.exitCode != 0 || listOf("Error", "Exception", "not found").any { out.contains(it, ignoreCase = true) }) {
            error("强制停止失败：${out.ifBlank { "exit=${res.exitCode}" }.take(80)}")
        }
    }

    suspend fun setEnabled(pkg: String, enabled: Boolean): Result<Unit> = AdbLink.bridge(
        "切换应用状态失败",
        retryClass = AdbRetryPolicy.Idempotency.NON_IDEMPOTENT,
        verify = { s ->
            // 查询禁用包列表确认目标状态；状态不符时不擅自重放，交用户确认。
            val disabled = pmPackages(s, "-d").toHashSet()
            val matches = if (enabled) pkg !in disabled else pkg in disabled
            if (matches) AdbRetryPolicy.Verification.Applied(Unit) else AdbRetryPolicy.Verification.Unknown
        },
    ) { session ->
        val cmd = if (enabled) "pm enable ${AdbLink.shellQuote(pkg)}"
        else "pm disable-user --user 0 ${AdbLink.shellQuote(pkg)}"
        val res = session.shell(cmd)
        val out = listOfNotNull(res.output, res.errorOutput).joinToString("\n").trim()
        val failed = res.exitCode != 0 ||
            listOf("Error", "Exception", "Failure", "not found", "SecurityException").any { out.contains(it, ignoreCase = true) }
        if (failed) error((if (enabled) "启用失败：" else "停用失败：") + out.ifBlank { "exit=${res.exitCode}" }.take(80))
    }

    suspend fun uninstallApp(pkg: String): Result<Unit> {
        pauseIconLoadingForUser()
        return AdbLink.bridge(
            "卸载应用失败",
            retryClass = AdbRetryPolicy.Idempotency.NON_IDEMPOTENT,
            verify = { s ->
                if (pkg !in pmPackages(s, "")) AdbRetryPolicy.Verification.Applied(Unit) else AdbRetryPolicy.Verification.Unknown
            },
        ) { session ->
            val res = session.shell("pm uninstall --user 0 ${AdbLink.shellQuote(pkg)}")
            val out = listOfNotNull(res.output, res.errorOutput).joinToString("\n").trim()
            if (res.exitCode != 0 || !out.contains("Success", ignoreCase = true)) {
                error("卸载失败：${out.ifBlank { "exit=${res.exitCode}" }.take(80)}")
            }
        }
    }

    // ---------------------------------------------------------------- 文件管理

    fun remoteParent(path: String): String? {
        val p = path.trim().trimEnd('/')
        if (p.isEmpty() || p == "/sdcard" || p == "/") return null
        val parent = p.substringBeforeLast('/', "")
        return if (parent.isEmpty() || parent == "/") null else parent
    }

    fun isSafeSharedPath(path: String): Boolean {
        val p = path.trim().trimEnd('/')
        return p.startsWith("/sdcard/") && p.length > "/sdcard".length && ".." !in p.split('/')
    }

    private fun normalizeRemoteDir(path: String): String {
        val cleaned = path.trim().trimEnd('/').ifBlank { "/sdcard" }
        val safe = if (cleaned == "/sdcard" || cleaned.startsWith("/sdcard/")) cleaned else "/sdcard"
        return if (".." in safe.split('/')) "/sdcard" else safe
    }

    private fun joinRemote(dir: String, name: String): String = if (dir == "/") "/$name" else "$dir/$name"

    private fun sanitizeName(name: String): String {
        val clean = name.trim()
        require(
            clean.isNotEmpty() && clean != "." && clean != ".." &&
                '/' !in clean && '\\' !in clean && '\u0000' !in clean,
        ) { "名称无效，不能包含斜杠或特殊路径" }
        return clean
    }

    suspend fun storage(path: String = "/sdcard"): Result<Storage> = AdbLink.bridge("读取存储空间失败") { session ->
        parseDfK(session.shell("df -k ${AdbLink.shellQuote(normalizeRemoteDir(path))}").output.orEmpty())
    }

    suspend fun listFiles(path: String): Result<List<FileEntry>> {
        // 进入文件夹属于用户主动操作：立即清掉尚未开始的图标排队，避免它们排在文件列表前面。
        pauseIconLoadingForUser()
        return AdbLink.bridge("读取电视文件失败", timeoutMs = 45_000L) { session ->
            val dir = normalizeRemoteDir(path)
            val dirArg = AdbLink.shellQuote(dir)
            // 一次 stat 批量取齐类型/大小/修改时间：整目录只 fork 一次，不再逐文件 [ -e ] / stat。
            // stat 默认不跟随符号链接，%A 只接受 d/-，跳过链接、FIFO、设备节点等异常条目；
            // 个别条目 stat 失败只写 stderr（屏蔽），不会拖垮其余条目的输出。
            // 统一加 ./ 前缀，避免以 '-' 开头的文件名被当作 stat 选项。
            val script = "if [ ! -d $dirArg ]; then echo missing >&2; exit 2; fi; " +
                "cd $dirArg || exit 3; " +
                "stat -c '%A|%s|%Y|%n' ./* ./.[!.]* 2>/dev/null"
            val res = session.shell(script)
            // 空目录或通配符无匹配会让 stat 返回非 0，只把「目录不存在 / 无法进入」当失败。
            if (res.exitCode == 2) error("目录不存在或已被移除")
            if (res.exitCode == 3) error("无法进入目录：${res.errorOutput.orEmpty().trim().ifBlank { "权限不足" }.take(80)}")
            parseFileEntries(dir, res.output.orEmpty())
        }
    }

    /** 解析单次批量 stat 的输出；畸形行、符号链接与特殊文件直接跳过，不影响其余条目。 */
    internal fun parseFileEntries(dir: String, output: String): List<FileEntry> =
        output.lineSequence().mapNotNull { line ->
            val parts = line.split("|", limit = 4)
            if (parts.size < 4) return@mapNotNull null
            val kind = parts[0].firstOrNull() ?: return@mapNotNull null
            if (kind != 'd' && kind != '-') return@mapNotNull null
            val size = parts[1].toLongOrNull() ?: return@mapNotNull null
            val modified = parts[2].toLongOrNull() ?: return@mapNotNull null
            val name = parts[3].removePrefix("./")
            if (name.isBlank() || name == "." || name == "..") return@mapNotNull null
            FileEntry(
                name = name,
                path = joinRemote(dir, name),
                isDir = kind == 'd',
                sizeBytes = size,
                modifiedAtSec = modified,
            )
        }.sortedWith(
            compareByDescending<FileEntry> { it.isDir }.thenBy { it.name.lowercase(Locale.US) },
        ).toList()

    suspend fun createFolder(parent: String, name: String): Result<String> = AdbLink.bridge("新建文件夹失败") { session ->
        val safeName = sanitizeName(name)
        val target = joinRemote(normalizeRemoteDir(parent), safeName)
        val res = session.shell("mkdir -p ${AdbLink.shellQuote(target)}")
        if (res.exitCode != 0) {
            error("新建失败：${res.errorOutput.orEmpty().ifBlank { res.output.orEmpty() }.trim().take(80)}")
        }
        target
    }

    private fun remoteExists(session: Kadb, path: String): Boolean =
        session.shell("test -e ${AdbLink.shellQuote(path)} && echo 1 || echo 0")
            .output.orEmpty().trim() == "1"

    private fun remoteSize(session: Kadb, path: String): Long =
        session.shell("stat -c %s ${AdbLink.shellQuote(path)} 2>/dev/null")
            .output.orEmpty().trim().toLongOrNull() ?: -1L

    suspend fun renamePath(path: String, newName: String): Result<String> {
        val target = runCatching {
            require(isSafeSharedPath(path)) { "仅支持重命名共享存储中的文件" }
            val safeName = sanitizeName(newName)
            val parent = path.trimEnd('/').substringBeforeLast('/')
            joinRemote(parent, safeName)
        }.getOrElse { return Result.failure(it) }
        return AdbLink.bridge(
            "重命名失败",
            retryClass = AdbRetryPolicy.Idempotency.NON_IDEMPOTENT,
            verify = { s ->
                val src = remoteExists(s, path)
                val dst = remoteExists(s, target)
                when {
                    !src && dst -> AdbRetryPolicy.Verification.Applied(target)
                    src && !dst -> AdbRetryPolicy.Verification.NotApplied
                    else -> AdbRetryPolicy.Verification.Unknown
                }
            },
        ) { session ->
            val res = session.shell("mv ${AdbLink.shellQuote(path)} ${AdbLink.shellQuote(target)}")
            if (res.exitCode != 0) {
                error("重命名失败：${res.errorOutput.orEmpty().ifBlank { res.output.orEmpty() }.trim().take(80)}")
            }
            target
        }
    }

    suspend fun deletePath(path: String): Result<Unit> = AdbLink.bridge(
        "删除失败",
        retryClass = AdbRetryPolicy.Idempotency.NON_IDEMPOTENT,
        verify = { s ->
            // 路径已不存在即确认删除已生效；仍存在时不能判定是「未执行」还是「执行失败」，结果未知。
            if (!remoteExists(s, path)) AdbRetryPolicy.Verification.Applied(Unit) else AdbRetryPolicy.Verification.Unknown
        },
    ) { session ->
        require(isSafeSharedPath(path)) { "仅支持删除共享存储 /sdcard 下的文件" }
        // 只允许逐条删文件：目录一律拒绝，避免 rm -rf 误删整个文件夹。
        val res = session.shell(
            "if [ -d ${AdbLink.shellQuote(path)} ]; then echo __HONGGUO_DIR__; exit 3; fi; rm -- ${AdbLink.shellQuote(path)}",
        )
        if (res.exitCode == 3 || res.output.orEmpty().contains("__HONGGUO_DIR__")) {
            error("不支持删除文件夹，请进入文件夹逐个删除文件")
        }
        if (res.exitCode != 0) {
            error("删除失败：${res.errorOutput.orEmpty().ifBlank { res.output.orEmpty() }.trim().take(80)}")
        }
    }

    suspend fun downloadFile(context: Context, entry: FileEntry): Result<SavedFile> {
        if (entry.isDir) return Result.failure(IllegalArgumentException("请选择文件"))
        pauseIconLoadingForUser()
        val app = context.applicationContext
        val tmp = File(app.cacheDir, "adb-archive/${entry.name}").also { it.parentFile?.mkdirs() }
        return AdbLink.bridge("下载文件失败", timeoutMs = 180_000L) { session ->
            try {
                tmp.delete()
                session.pull(tmp, entry.path)
                if (!tmp.isFile || tmp.length() <= 0L) error("文件为空或无法读取")
                val size = tmp.length()
                val published = LanIncomingFiles.publish(app, entry.name, tmp)
                    ?: error("无法保存到手机 Download/红果TV")
                SavedFile(entry.name, published, size)
            } finally {
                runCatching { tmp.delete() }
            }
        }
    }

    suspend fun pushFile(local: File, remoteDir: String): Result<String> {
        pauseIconLoadingForUser()
        val dir = normalizeRemoteDir(remoteDir)
        val target = runCatching { joinRemote(dir, sanitizeName(local.name)) }
            .getOrElse { return Result.failure(it) }
        val localContent = AdbUploadPolicy.localContent(local)
            ?: return Result.failure(java.io.IOException("文件不存在或为空"))
        // 断线后先查远端真实状态：只有内容哈希与本地一致才算已生效；
        // 远端不存在才允许有限重试一次；内容不一致或哈希命令不可用一律报告结果未知。
        val checkRemote: (Kadb) -> AdbUploadPolicy.ContentCheck = { s ->
            val size = remoteSize(s, target)
            val hash = if (size >= 0L) remoteHash(s, target) else null
            AdbUploadPolicy.verifyContent(localContent, size, hash)
        }
        return AdbLink.bridge(
            "上传文件失败",
            retryClass = AdbRetryPolicy.Idempotency.NON_IDEMPOTENT,
            timeoutMs = 180_000L,
            verify = { s ->
                when (checkRemote(s)) {
                    AdbUploadPolicy.ContentCheck.Verified -> AdbRetryPolicy.Verification.Applied(target)
                    AdbUploadPolicy.ContentCheck.NotApplied -> AdbRetryPolicy.Verification.NotApplied
                    AdbUploadPolicy.ContentCheck.Mismatch, AdbUploadPolicy.ContentCheck.Unverifiable ->
                        AdbRetryPolicy.Verification.Unknown
                }
            },
        ) { session ->
            session.shell("mkdir -p ${AdbLink.shellQuote(dir)}")
            session.push(local, target, 420, lastModifiedMs = local.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis())
            val size = remoteSize(session, target)
            val hash = if (size >= 0L) remoteHash(session, target) else null
            when (AdbUploadPolicy.verifyContent(localContent, size, hash)) {
                AdbUploadPolicy.ContentCheck.Verified -> target
                AdbUploadPolicy.ContentCheck.NotApplied -> throw AdbLink.AdbOutcomeUnknownException(
                    "上传后电视端找不到目标文件，结果未知；请查看电视上的文件，勿直接重复上传。",
                )
                AdbUploadPolicy.ContentCheck.Mismatch -> throw AdbLink.AdbOutcomeUnknownException(
                    "电视端文件内容与本地不一致（远端大小=$size，校验算法=${hash?.algorithm?.label ?: "无"}）；" +
                        "请查看电视上的文件，勿直接重复上传。",
                )
                AdbUploadPolicy.ContentCheck.Unverifiable -> throw AdbLink.AdbOutcomeUnknownException(
                    "电视端不支持可用的内容哈希命令，无法验证文件一致性（远端大小=$size）；" +
                        "请查看电视上的文件，勿直接重复上传。",
                )
            }
        }
    }

    /**
     * 按 SHA-256 → MD5 顺序尝试读取远端内容哈希，兼容老旧电视盒缺少 sha256sum 或不支持 `--` 的情况。
     * 所有命令不可用时返回 null，绝不退化为只比较文件大小或推断上传成功。
     */
    private fun remoteHash(session: Kadb, path: String): AdbUploadPolicy.HashValue? {
        val quoted = AdbLink.shellQuote(path)
        for ((algorithm, command) in AdbUploadPolicy.remoteHashCommands(quoted)) {
            val res = runCatching { session.shell(command) }.getOrNull() ?: continue
            if (res.exitCode != 0) continue
            AdbUploadPolicy.parseHash(res.output.orEmpty(), algorithm)?.let { return it }
        }
        return null
    }

    /** 把电视上某个应用的安装包（分包优先 base.apk）拉回手机并归档到 Download/红果TV/应用。 */
    suspend fun downloadAppApk(context: Context, app: AppInfo): Result<SavedFile> {
        val pkg = app.pkg.trim()
        if (pkg.isEmpty()) return Result.failure(IllegalArgumentException("包名不能为空"))
        pauseIconLoadingForUser()
        val ctx = context.applicationContext
        val safePkg = pkg.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val safeVer = app.versionName.trim()
            .takeIf { it.isNotBlank() && it != "—" }
            ?.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val fileName = if (safeVer != null) "$safePkg-$safeVer.apk" else "$safePkg.apk"
        val tmp = File(ctx.cacheDir, "adb-archive/$fileName").also { it.parentFile?.mkdirs() }
        return AdbLink.bridge("下载应用安装包失败", timeoutMs = 180_000L) { session ->
            try {
                val remote = (
                    app.apkPath.takeIf { it.isNotBlank() && it.endsWith("/base.apk") }
                        ?: iconApkPaths[pkg].orEmpty().takeIf { it.isNotBlank() }
                        ?: app.apkPath.takeIf { it.isNotBlank() }
                        ?: run {
                            val paths = session.shell("pm path ${AdbLink.shellQuote(pkg)}").output.orEmpty()
                                .lineSequence().map { it.trim().removePrefix("package:") }
                                .filter { it.endsWith(".apk") }.toList()
                            (paths.firstOrNull { it.endsWith("/base.apk") } ?: paths.firstOrNull()).orEmpty()
                        }
                    ).takeIf { it.isNotBlank() } ?: error("电视上找不到该应用的安装包路径")
                if (iconApkPaths[pkg].isNullOrBlank()) iconApkPaths[pkg] = remote
                tmp.delete()
                session.pull(tmp, remote)
                if (!tmp.isFile || tmp.length() <= 0L) error("安装包为空或无法读取")
                val size = tmp.length()
                val published = LanIncomingFiles.publish(ctx, fileName, tmp, LanIncomingFiles.APK_SUBDIR)
                    ?: error("无法保存到手机 Download/红果TV/应用")
                SavedFile(fileName, published, size)
            } finally {
                runCatching { tmp.delete() }
            }
        }
    }
}

/**
 * 应用图标串行传输队列：同一包名去重；当前屏幕可见的请求优先，
 * 同优先级按入队顺序 FIFO，保证滚动时先补齐眼前的应用图标。
 */
internal class AdbIconQueue {
    data class Request(val pkg: String, val visible: Boolean, val seq: Long)

    private val lock = Any()
    private val requests = ArrayList<Request>()
    private var nextSeq = 0L

    fun enqueue(pkg: String, visible: Boolean): Boolean = synchronized(lock) {
        if (requests.any { it.pkg == pkg }) return@synchronized false
        requests.add(Request(pkg, visible, ++nextSeq))
        true
    }

    fun remove(pkg: String): Boolean = synchronized(lock) {
        requests.removeAll { it.pkg == pkg }
    }

    fun clear(): List<Request> = synchronized(lock) {
        val removed = requests.toList()
        requests.clear()
        removed
    }

    fun contains(pkg: String): Boolean = synchronized(lock) { requests.any { it.pkg == pkg } }

    fun isEmpty(): Boolean = synchronized(lock) { requests.isEmpty() }

    fun snapshot(): List<Request> = synchronized(lock) { requests.toList() }

    fun poll(): Request? = synchronized(lock) {
        if (requests.isEmpty()) return@synchronized null
        var best = 0
        for (i in 1 until requests.size) {
            val cur = requests[i]
            val top = requests[best]
            val better = if (cur.visible == top.visible) cur.seq < top.seq else cur.visible
            if (better) best = i
        }
        requests.removeAt(best)
    }
}
