// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import com.flyfishxu.kadb.DelayedAckMode
import com.flyfishxu.kadb.Kadb
import com.flyfishxu.kadb.KadbOptions
import com.flyfishxu.kadb.cert.KadbCert
import com.flyfishxu.kadb.cert.KadbCertPolicy
import com.flyfishxu.kadb.cert.OkioFilePrivateKeyStore
import com.hongguotv.core.AdbProbe
import com.hongguotv.core.AdbRetryPolicy
import com.hongguotv.core.LanProtocol
import com.hongguotv.core.LanSubnet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okio.Buffer
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import okio.Source
import okio.Timeout
import okio.source
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 正式 ADB 直连通道：面向「任意已开启无线调试/ADB 的 Android TV」。
 *
 * 与 [LanHub] 的 9898/9899 红果TV 专属通道互补：设备未安装红果TV 时，
 * 仍可通过本通道遥控、推送 APK 并引导本地安装；装好后可走配对解锁视频流转与数据同步。
 *
 * 所有 Kadb 调用串行化在单把互斥锁内，连接常驻到用户主动断开或进程结束。
 */
object AdbLink {

    data class Status(
        val connected: Boolean = false,
        val host: String = "",
        val port: Int = 5555,
        val deviceModel: String = "",
        val androidVersion: String = "",
        val appInstalled: Boolean = false,
        /** 已推送到电视公共目录的 APK 路径，便于厂商拦截安装时引导本地安装。 */
        val apkPathOnTv: String = "",
        /** 厂商安装校验策略拦截（TCL/雷鸟等），非连接或遥控失败。 */
        val installBlocked: Boolean = false,
        /** 已通过 ADB 在电视上拉起系统安装器（等用户用遥控器确认安装）。 */
        val installerOpened: Boolean = false,
        val message: String = "",
        val busy: Boolean = false,
        /** 安装子阶段：""=空闲，"transfer"=传输安装包，"install"=电视端安装。 */
        val phase: String = "",
        /** 传输进度百分比 0..100；-1 表示无进度。 */
        val transferPercent: Int = -1,
        val transferredBytes: Long = 0L,
        val totalBytes: Long = 0L,
        /** 实时传输速率文案，如 "2.4 MB/s"。 */
        val speedText: String = "",
    ) {
        val transferring: Boolean get() = phase == PHASE_TRANSFER
        val installing: Boolean get() = phase == PHASE_INSTALL
    }

    enum class InstallOutcome { INSTALLED, BLOCKED_BY_VENDOR, FAILED, ALREADY_INSTALLED }

    private const val PHASE_TRANSFER = "transfer"
    private const val PHASE_INSTALL = "install"
    /** 扫描总超时：低性能电视、手机热点、大网段或 VPN 下保证扫描任务必定退出。 */
    private const val SCAN_TOTAL_TIMEOUT_MS = 12_000L
    /** `am start` 输出中代表真正拉起失败的关键字；命中则换下一种 URI 写法重试。 */
    private val INSTALLER_START_ERRORS = listOf(
        "Error:", "Exception", "Permission Denial", "SecurityException",
        "unable to resolve", "does not exist", "doesn't exist", "Activity class", "not found",
    )
    /** 底层异常文本里代表传输中断的关键字（Kadb/Okio/Socket 各层写法不同）。 */
    private val TRANSPORT_ERROR_HINTS = listOf(
        "broken pipe", "connection reset", "econnreset", "connection aborted", "econnaborted",
        "socket closed", "socket is closed", "stream closed", "stream is closed",
        "is closed", "closed for localid", "closed channel", "channel closed",
        "eof", "unexpected end", "not connected", "timed out", "timeout", "adb session",
        "check failed", "failed to create session", "connection closed", "transport",
    )
    /** 明显属于「电视端命令/文件错误」而不是连接断开的关键字：绝不据此替换会话或判断开。 */
    private val NON_TRANSPORT_ERROR_HINTS = listOf(
        "sync lstat", "lstat failed", "sync failed", "sync stat", "no such file",
        "not found", "does not exist", "permission denied", "is a directory",
        "not a directory", "read-only file system", "no space left", "cannot open",
        "failed to open", "failed to stat", "install_failed", "parse failed",
    )
    private const val REMOTE_DIR = "/sdcard/Download/红果TV"
    /** ADB sync DATA 文件权限 0644，与 Kadb 内部 pmInstall 一致。 */
    private const val REMOTE_FILE_MODE = 420
    private const val PREFS_NAME = "hongguotv_adb"
    private const val KEY_LAST_HOST = "last_host"
    private const val KEY_LAST_PORT = "last_port"

    /** 最近一次扫描的诊断摘要，供空结果时提示用户定位是网络不可达还是握手未通过。 */
    @Volatile var lastScanSummary: String = ""
        private set

    /** Kadb 的 RSA 私钥存储配置每进程只需执行一次。 */
    @Volatile private var certConfigured = false

    /** 单次持锁 ADB 操作看门狗：常驻会话无读超时，一次卡死的 IO 不能永久锁死整个调试台。 */
    private const val ADB_OP_TIMEOUT_MS = 25_000L
    /** 传输/安装等长操作看门狗上限。 */
    private const val ADB_LONG_OP_TIMEOUT_MS = 180_000L
    /** 排队等待 ADB 锁的上限：不打断持锁者的合法长传输，只让排队操作有界失败。 */
    private const val ADB_LOCK_WAIT_TIMEOUT_MS = 60_000L
    /** 摘除僵死会话时等待 close 的上限，确保解锁前旧会话已停用。 */
    private const val ADB_CHANNEL_DETACH_TIMEOUT_MS = 2_000L
    /** 自动重连握手（带读超时的短会话）看门狗上限。 */
    private const val ADB_RECONNECT_TIMEOUT_MS = 30_000L
    /** 独占长命令（录屏最长 180s）看门狗上限，留 30s 收尾余量。 */
    private const val ADB_LONG_SHELL_TIMEOUT_MS = 210_000L

    private val mutex = Mutex()
    /** 看门狗专用协程作用域：阻塞 IO 独立于调用方协程，超时后由会话回收让线程退出。 */
    private val watchdogScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var kadb: Kadb? = null
    /** 本次 ADB 会话建立时电视的 boot_id，用于识别电视重启（重启后旧会话必须重新连接）。 */
    @Volatile private var sessionBootId: String = ""
    /** 录屏等独占长命令期间暂停周期探活，避免探活与长命令抢流或误判超时断联。 */
    @Volatile private var probeHold: Boolean = false
    /** App 是否在前台：后台时探活失败不立即判断开，回前台再以真实探测校准，避免切后台就掉线。 */
    @Volatile private var appInForeground: Boolean = true
    @Volatile private var appContext: Context? = null
    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status

    /** 正在进行/排队的用户主动 ADB 操作计数，低优先级任务据此让路。 */
    private val foregroundOps = java.util.concurrent.atomic.AtomicInteger(0)
    /** 正在独占长连接的长时间命令（录屏等）计数：期间绝不探活、绝不替换会话。 */
    private val longOps = java.util.concurrent.atomic.AtomicInteger(0)
    /** 连续探活失败次数：单次网络抖动/电视繁忙不立刻判定开，连续两次才落回断开态。 */
    @Volatile private var probeFailCount = 0
    /** 包名动态取自己，兼容 HONGGUOTV_APPLICATION_ID 覆盖构建。 */
    private fun pkg(): String = appContext?.packageName ?: "com.x.hongguotv"

    /** 录屏等独占 ADB 流的长命令期间暂停探活（由 AdbConsole 成对调用）。 */
    internal fun holdProbe(hold: Boolean) {
        probeHold = hold
    }

    /** 当前是否有存活的 ADB 会话（供后台保活前台服务与唤醒锁判断）。 */
    fun hasLiveSession(): Boolean = _status.value.connected && kadb != null

    /**
     * App 前后台切换回调：切后台时启动/维持保活服务与唤醒锁并放宽探活判定；
     * 回到前台立刻补一次真实探测，把后台期间可能已失效的连接及时落回断开态。
     */
    fun setAppForeground(foreground: Boolean) {
        val changed = appInForeground != foreground
        appInForeground = foreground
        if (!changed) return
        appContext?.let { ctx -> runCatching { LanHub.get(ctx).refreshKeepAlive() } }
        if (foreground && _status.value.connected) {
            Thread({
                kotlinx.coroutines.runBlocking { runCatching { probeAlive() } }
            }, "adb-foreground-probe").apply { isDaemon = true; start() }
        }
    }

    /** ADB 连接状态变化时刷新局域网保活服务与锁，保证仅连 ADB 时切后台也不被冻结。 */
    private fun notifyKeepAliveChanged() {
        val ctx = appContext ?: return
        runCatching { LanHub.get(ctx).refreshKeepAlive() }
    }

    /**
     * 有界等待互斥锁：用 tryLock 轮询避免 withTimeout 取消锁等待时与加锁成功竞态导致漏解锁；
     * 只约束「排队等待」，绝不影响已持锁协程的合法长传输。
     */
    private suspend fun Mutex.waitForLock(timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            if (tryLock()) return true
            val remainMs = (deadline - System.nanoTime()) / 1_000_000L
            if (remainMs <= 0) return false
            delay(minOf(remainMs, 20L))
        }
    }

    private suspend fun <T> Mutex.withLockOrNull(timeoutMs: Long, block: () -> T): T? {
        if (!waitForLock(timeoutMs)) return null
        try {
            return block()
        } finally {
            unlock()
        }
    }

    /**
     * 持锁 ADB 操作看门狗：常驻会话没有读超时（录屏与传输需要），一旦某条 shell/pull 卡在
     * 半开连接或异常挂载上（例如文件管理点进某个目录后 stat 不返回），[mutex] 会被永久
     * 占住，遥控/终端/健康采样全部排队，只能清后台杀进程恢复。
     *
     * 锁等待与持锁执行各有明确超时边界：排队超时只让该次操作有界失败，不回收会话、不清
     * 传输状态，不打断持锁者的合法长传输；持锁执行超时则在解锁前先摘除并关闭僵死会话，
     * 保证新操作绝不会拿到旧会话，再在锁外尝试有界重连。
     * withTimeout 只能打断协程挂起点、无法中断 Kadb 的同步阻塞读，因此持锁后的 IO 放在
     * 独立协程执行，靠关闭旧会话让底层读线程退出。
     */
    internal suspend fun <T> Mutex.withAdbLock(
        timeoutMs: Long = ADB_OP_TIMEOUT_MS,
        lockWaitTimeoutMs: Long = ADB_LOCK_WAIT_TIMEOUT_MS,
        recover: Boolean = true,
        onTimeout: suspend () -> T,
        onLockWaitTimeout: suspend () -> T,
        block: suspend () -> T,
    ): T {
        if (!waitForLock(lockWaitTimeoutMs)) return onLockWaitTimeout()
        var timedOut = false
        try {
            val task = watchdogScope.async { block() }
            val outcome = try {
                withTimeoutOrNull(timeoutMs) { runCatching { task.await() } }
            } catch (e: CancellationException) {
                task.cancel()
                throw e
            }
            if (outcome != null) return outcome.getOrThrow()
            timedOut = true
            task.cancel()
        } finally {
            // 顺序关键：先在锁内摘除+关闭僵死会话，再解锁，避免新操作抢到旧会话。
            if (timedOut) detachStalledChannel()
            unlock()
            if (timedOut) withContext(NonCancellable) { finishStalledChannelRecovery(recover) }
        }
        return onTimeout()
    }

    /** 不持互斥锁的独占长命令（shellLong）看门狗：超时后同样摘除僵死会话并尝试恢复。 */
    private suspend fun <T> withShellWatchdog(
        timeoutMs: Long,
        onTimeout: suspend () -> T,
        block: suspend () -> T,
    ): T {
        val task = watchdogScope.async { block() }
        try {
            val result = withTimeoutOrNull(timeoutMs) { runCatching { task.await() } }
            if (result != null) return result.getOrThrow()
            task.cancel()
            withContext(NonCancellable) {
                detachStalledChannel()
                finishStalledChannelRecovery(recover = true)
            }
            return onTimeout()
        } catch (e: CancellationException) {
            task.cancel()
            throw e
        }
    }

    /** 锁内调用：摘除并关闭卡死会话，让同步阻塞读退出；先于 unlock 执行。 */
    private suspend fun detachStalledChannel() = withContext(NonCancellable + Dispatchers.IO) {
        val dead = kadb
        kadb = null
        sessionBootId = ""
        probeFailCount = 0
        withTimeoutOrNull(ADB_CHANNEL_DETACH_TIMEOUT_MS) { runCatching { dead?.close() } }
    }

    /** 锁外调用：按需要尝试一次有界重连自愈。 */
    private suspend fun finishStalledChannelRecovery(recover: Boolean) = withContext(Dispatchers.IO) {
        if (recover) {
            recoverStalledChannel("ADB 长时间无响应，已自动重置，请重新连接电视")
        } else {
            notifyKeepAliveChanged()
        }
    }

    /** 锁外调用：尝试一次有界重连；失败则直接落回断开态供一键重连，不允许页面永久转圈。 */
    private suspend fun recoverStalledChannel(disconnectedMessage: String) = withContext(Dispatchers.IO) {
        val recovered = withTimeoutOrNull(ADB_RECONNECT_TIMEOUT_MS) {
            mutex.withLockOrNull(timeoutMs = 2_000L) {
                val ok = reconnectLocked()
                if (ok) {
                    publish {
                        it.copy(
                            connected = true, busy = false, phase = "", transferPercent = -1,
                            transferredBytes = 0L, totalBytes = 0L, speedText = "",
                            message = "ADB 响应超时，已自动恢复连接，请重试刚才的操作",
                        )
                    }
                }
                ok
            }
        } == true
        if (!recovered) {
            // 旧会话已摘除，无需再抢锁；直接明确标记断开。
            markDisconnected(disconnectedMessage)
        }
        notifyKeepAliveChanged()
    }

    private fun publish(transform: (Status) -> Status) {
        _status.value = transform(_status.value)
    }

    /** 看门狗超时后的兜底：清掉连接/传输中状态，避免 UI 一直停在「正在连接/安装」。 */
    private fun clearBusyState() = publish {
        it.copy(
            busy = false, phase = "", transferPercent = -1,
            transferredBytes = 0L, totalBytes = 0L, speedText = "",
        )
    }

    private fun requireKadb(): Kadb = kadb ?: throw IllegalStateException("尚未连接电视 ADB")

    /** 命令通道统一结果：退出码 + 标准输出与错误输出合并文本。 */
    data class ShellResult(val exitCode: Int, val text: String)

    /** 非幂等操作结果未知：既不谎报成功，也不谎报失败。 */
    internal class AdbOutcomeUnknownException(message: String) : IOException(message)

    /**
     * 在共享 ADB 会话上执行一段短操作：自动串行化；仅 [AdbRetryPolicy.Idempotency.IDEMPOTENT]
     * 在传输层中断时重连并重放一次。非幂等操作（删除/重命名/卸载/启停/改状态/任意终端命令）
     * 断线后必须先重连并通过 [verify] 查询设备当前状态：能确认才返回真实结果，
     * 无法确认则返回 [AdbOutcomeUnknownException]，绝不重复执行或伪装成功/失败。
     * 长时间阻塞命令（录屏）走 [shellLong]，避免占着互斥锁挡住遥控与终端。
     */
    internal suspend fun <T> bridge(
        fallback: String,
        silent: Boolean = false,
        lowPriority: Boolean = false,
        retryClass: AdbRetryPolicy.Idempotency = AdbRetryPolicy.Idempotency.IDEMPOTENT,
        verify: (suspend (Kadb) -> AdbRetryPolicy.Verification<T>)? = null,
        timeoutMs: Long = ADB_OP_TIMEOUT_MS,
        block: (Kadb) -> T,
    ): Result<T> = withContext(Dispatchers.IO) {
        // 低优先级任务（应用图标等后台拉取）让用户主动操作优先拿到 ADB 通道，
        // 避免打开应用管理后几十个大 APK 的图标拉取把下载/上传/命令堵在后面。
        if (lowPriority) {
            while (foregroundOps.get() > 0) delay(50L)
        } else {
            foregroundOps.incrementAndGet()
        }
        try {
            mutex.withAdbLock(
                timeoutMs = timeoutMs,
                onTimeout = {
                    clearBusyState()
                    Result.failure(IOException("$fallback：操作超时（${timeoutMs / 1000} 秒），已自动重置连接，请重试"))
                },
                // 排队超时不重置会话、不清传输状态，避免打断正在进行的合法长传输。
                onLockWaitTimeout = { Result.failure(IOException("$fallback：等待 ADB 通道超时，请稍后重试")) },
            ) {
                val session = runCatching { requireKadb() }.getOrElse { e ->
                    if (!silent) publish { it.copy(message = friendlyAdbError(e, "ADB 未连接，请先连接电视")) }
                    return@withAdbLock Result.failure(e)
                }
                val first = runCatching { block(session) }
                if (first.isSuccess) return@withAdbLock first
                val e = first.exceptionOrNull()!!
                if (isTransportFailure(e)) {
                    if (!reconnectLocked()) {
                        // reconnectLocked 可能已给出更具体的原因（如「电视已重启」），不要覆盖。
                        if (_status.value.connected) markDisconnected("ADB 连接已断开，请重新连接电视")
                        return@withAdbLock first
                    }
                    // 非幂等操作绝不依据「重连成功」重放；决策统一走纯 JVM 策略便于单测。
                    val checked = if (retryClass == AdbRetryPolicy.Idempotency.IDEMPOTENT) {
                        null
                    } else {
                        runCatching { verify?.invoke(requireKadb()) }
                            .getOrNull() ?: AdbRetryPolicy.Verification.Unknown
                    }
                    when (AdbRetryPolicy.decideAfterReconnect(retryClass, checked)) {
                        is AdbRetryPolicy.Decision.RetryOnce -> {
                            val retry = runCatching { block(requireKadb()) }
                            if (retry.isSuccess) return@withAdbLock retry
                            val retryError = retry.exceptionOrNull() ?: e
                            if (isTransportFailure(retryError)) {
                                markDisconnected("ADB 连接再次中断，请重新连接电视")
                            } else if (!silent) {
                                publish { it.copy(message = friendlyAdbError(retryError, fallback)) }
                            }
                            return@withAdbLock retry
                        }
                        is AdbRetryPolicy.Decision.ReturnVerified<*> -> {
                            @Suppress("UNCHECKED_CAST")
                            return@withAdbLock Result.success(
                                (checked as AdbRetryPolicy.Verification.Applied<T>).value,
                            )
                        }
                        AdbRetryPolicy.Decision.ReportUnknown -> {
                            val unknown = AdbOutcomeUnknownException(
                                "$fallback：连接在操作过程中中断，无法确认电视端是否已生效；请先查看电视状态，不要直接重复该操作。",
                            )
                            if (!silent) publish { it.copy(message = unknown.message.orEmpty()) }
                            return@withAdbLock Result.failure(unknown)
                        }
                    }
                }
                if (!silent) publish { it.copy(message = friendlyAdbError(e, fallback)) }
                first
            }
        } finally {
            if (!lowPriority) foregroundOps.decrementAndGet()
        }
    }

    /**
     * 独占一条 ADB 流执行长时间 shell 命令（如 screenrecord）：不持互斥锁，
     * 期间仍可发送按键、终端命令或 pkill 结束录制。仅在已连接时可用。
     */
    internal suspend fun shellLong(command: String): Result<ShellResult> = withShellWatchdog(
        timeoutMs = ADB_LONG_SHELL_TIMEOUT_MS,
        onTimeout = { Result.failure(IOException("ADB 长命令超时，已自动重置连接")) },
    ) {
        val session = kadb ?: return@withShellWatchdog Result.failure(IllegalStateException("尚未连接电视 ADB"))
        longOps.incrementAndGet()
        foregroundOps.incrementAndGet()
        try {
            runCatching {
                val res = session.shell(command)
                val text = listOfNotNull(res.output, res.errorOutput)
                    .filter { it.isNotBlank() }.joinToString("\n").trim()
                ShellResult(res.exitCode, text)
            }
        } finally {
            foregroundOps.decrementAndGet()
            longOps.decrementAndGet()
        }
    }

    /** POSIX shell 单引号转义，供文件路径、包名等拼接命令参数。 */
    internal fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    /**
     * 把 Kadb 的 ADB RSA 私钥持久化到应用私有目录，跨进程复用同一把钥匙。
     *
     * KadbCert 默认使用 InMemoryPrivateKeyStore：每次 App 进程重启都会生成一把全新 RSA 公钥，
     * 电视端即使点了「一律允许」，记住的也只是上一次的公钥指纹，于是每次冷启动重连
     * 都会再弹一次「允许 USB/ADB 调试」。改为 OkioFilePrivateKeyStore 后指纹稳定，
     * 「一律允许」才真正生效；Kadb.pair 与 Kadb.create 共用 CertUtils.loadKeyPair，
     * 因此一处配置同时覆盖无线调试配对与 5555 直连。
     */
    private fun ensurePersistentAdbKey(context: Context) {
        if (certConfigured) return
        synchronized(this) {
            if (certConfigured) return
            runCatching {
                val keyPath = File(context.applicationContext.filesDir, "adbkey.pem").toOkioPath()
                KadbCert.configure(
                    OkioFilePrivateKeyStore(keyPath, FileSystem.SYSTEM),
                    KadbCertPolicy(),
                    emptyList(),
                )
                certConfigured = true
            }
        }
    }

    private fun formatSpeed(bytesPerSec: Long): String =
        if (bytesPerSec >= 1024L * 1024L) {
            String.format(Locale.US, "%.1f MB/s", bytesPerSec / (1024.0 * 1024.0))
        } else {
            String.format(Locale.US, "%.0f KB/s", bytesPerSec / 1024.0)
        }

    private fun formatMb(bytes: Long): String =
        String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))

    /** 统计 okio.Source 已读字节并节流上报传输进度与速率。 */
    private class ProgressSource(
        private val delegate: Source,
        private val total: Long,
        private val onProgress: (Long, String) -> Unit,
    ) : Source {
        private var transferred = 0L
        private var lastReportAt = System.currentTimeMillis()
        private var lastReportBytes = 0L

        override fun read(sink: Buffer, byteCount: Long): Long {
            if (byteCount <= 0L) return 0L
            // Okio 的 Okio.source(File) 底层是 8KB segment：即使请求 64KB，
            // 单次 read 也只返回 8192 字节。Kadb 的 AdbSyncStream 会把每次
            // read 的结果当作一个 DATA 帧并 flush，直接透传就退化成 8KB/帧，
            // 34MB 包要发 4300+ 帧，停等 ACK 下只剩几百 KB/s，且与延迟 ACK 设置无关。
            // 这里把多次 8KB 读累积成 64KB 整帧再交给 Kadb。
            val target = minOf(byteCount, 65536L)
            var readTotal = 0L
            var eof = false
            while (readTotal < target) {
                val n = delegate.read(sink, minOf(target - readTotal, 65536L))
                if (n <= 0L) {
                    eof = true
                    break
                }
                readTotal += n
                transferred += n
            }
            if (readTotal > 0L) {
                val now = System.currentTimeMillis()
                if (now - lastReportAt >= 200L || transferred >= total) {
                    val dt = (now - lastReportAt).coerceAtLeast(100L)
                    val bps = (transferred - lastReportBytes) * 1000L / dt
                    onProgress(transferred, formatSpeed(bps))
                    lastReportAt = now
                    lastReportBytes = transferred
                }
                return readTotal
            }
            return if (eof) -1L else 0L
        }

        override fun timeout(): Timeout = delegate.timeout()
        override fun close() = delegate.close()
    }

    /** 记住上次输入的电视地址与端口，跨页面/进程重启自动回填。 */
    fun rememberTarget(context: Context, host: String, port: Int) {
        val clean = host.trim()
        if (clean.isBlank()) return
        runCatching {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_LAST_HOST, clean)
                .putInt(KEY_LAST_PORT, port)
                .apply()
        }
    }

    /** 上次输入的电视地址与端口；无记录时默认 5555。 */
    fun lastTarget(context: Context): Pair<String, Int> {
        val prefs = runCatching {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }.getOrNull() ?: return "" to 5555
        val port = prefs.getInt(KEY_LAST_PORT, 5555).takeIf { it in 1..65535 } ?: 5555
        return prefs.getString(KEY_LAST_HOST, "").orEmpty() to port
    }

    /** 严格 IPv4 字面量判断；不依赖 isSiteLocalAddress，兼容非标准私有网段/热点网段。 */
    private fun isIpv4Literal(text: String): Boolean {
        val parts = text.split('.')
        if (parts.size != 4) return false
        return parts.all { p -> p.toIntOrNull() in 0..255 && (p.length == 1 || !p.startsWith('0')) }
    }

    /**
     * 取本机全部局域网 IPv4 及网卡掩码：Wi-Fi 优先，以太网/热点用网卡兜底。
     * 掩码用于按真实子网枚举（/23、/20、/16 等），不再固定假设 /24。
     */
    private fun localIpv4s(context: Context): List<LanSubnet.Local> {
        val out = LinkedHashMap<String, LanSubnet.Local>()
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        @Suppress("DEPRECATION")
        val wifiIp = wm?.connectionInfo?.ipAddress ?: 0
        if (wifiIp != 0) {
            val ip = String.format(
                Locale.US, "%d.%d.%d.%d",
                wifiIp and 0xFF, (wifiIp shr 8) and 0xFF, (wifiIp shr 16) and 0xFF, (wifiIp shr 24) and 0xFF,
            )
            if (ip != "0.0.0.0" && ip != "127.0.0.1") {
                out[ip] = LanSubnet.Local(ip, LanSubnet.prefixLengthOf(ip))
            }
        }
        LanProtocol.localLanAddresses().forEach { addr ->
            val host = addr.hostAddress ?: return@forEach
            if (isIpv4Literal(host) && host != "0.0.0.0" && !host.startsWith("127.")) {
                out.putIfAbsent(host, LanSubnet.Local(host, LanSubnet.prefixLengthOf(addr)))
            }
        }
        return out.values.toList().filter { isIpv4Literal(it.ipv4) && it.ipv4 != "0.0.0.0" && !it.ipv4.startsWith("127.") }
    }

    /**
     * 自动扫描同一局域网内开启 ADB 5555 端口的设备 IP，两阶段执行避免慢超时叠加：
     * 1. 短超时高并发只做 TCP 连通筛选，迅速把数百个地址压缩到个位数；
     * 2. 仅对连通地址发 CNXN 握手，识别 CNXN / AUTH(1..3) 回包；
     *    TCP 通但暂时无回包（多为主机尚未授权无线调试）保留为低优先级候选，
     *    明确返回非 ADB 数据的服务（如 HTTP）则过滤掉，避免误报。
     */
    suspend fun scanHosts(context: Context): List<String> = withContext(Dispatchers.IO) {
        appContext = context.applicationContext
        val startedAt = System.currentTimeMillis()
        val locals = localIpv4s(context)
        if (locals.isEmpty()) {
            lastScanSummary = "未获取到本机局域网 IP"
            return@withContext emptyList()
        }
        val preferred = LinkedHashSet<String>()
        lastTarget(context).first.takeIf { it.isNotBlank() }?.let { preferred += it }
        _status.value.host.takeIf { it.isNotBlank() }?.let { preferred += it }
        runCatching { LanHub.get(context).lastKnownTvAddress() }
            .getOrNull().takeIf { !it.isNullOrBlank() }?.let { preferred += it }
        // 按真实掩码生成候选：家庭 /24 行为不变；/23、/20、/16 覆盖相邻段；
        // /25、/30 等小子网不再扫到子网外；超大子网只扫本机附近 LanSubnet.MAX_SCAN_TARGETS 个。
        val localSet = locals.mapTo(HashSet()) { it.ipv4 }
        // VPN 场景：扫描 socket 必须显式绑定到物理 Wi-Fi / 有线网络，否则对子网地址并发建连会被系统
        // 默认路由送进 tun0，表现为「一点扫描就跑 VPN 流量」；同时丢弃不在任何物理子网内的偏好地址
        // （多为上次 VPN / 蜂窝会话遗留的 10.x 地址）。VPN 开启且找不到物理网络时宁可不扫。
        val netState = physicalLanState(context)
        val targets = LanSubnet.scanTargets(locals, preferred, LanSubnet.MAX_SCAN_TARGETS)
            .filter { it !in localSet && isIpv4Literal(it) }
            .mapNotNull { ip ->
                val bind = bindingFor(ip, netState.bindings)
                when {
                    bind != null -> ScanTarget(ip, bind)
                    netState.vpnActive -> null
                    else -> ScanTarget(ip, null)
                }
            }
        if (targets.isEmpty()) {
            lastScanSummary = if (netState.vpnActive) {
                "VPN 开启时只扫描物理局域网，当前没有可扫描的本机局域网地址"
            } else {
                "未找到可扫描的局域网地址"
            }
            return@withContext emptyList()
        }

        // 低内存 / 低核数电视或手机热点下自动降低并发，避免 socket 与线程瞬时堆积；
        // 所有 socket 纳入 openSockets，取消或总超时时在 finally 统一关闭，让阻塞读/连立即退出。
        val lowRam = runCatching {
            (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.isLowRamDevice == true
        }.getOrDefault(false)
        val cores = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
        val gateALimit = if (lowRam || cores <= 4) 32 else if (targets.size <= 64) 48 else 96
        val gateBLimit = if (lowRam || cores <= 4) 8 else 24
        val openSockets = ConcurrentHashMap.newKeySet<Socket>()
        try {
            val result = withTimeoutOrNull(SCAN_TOTAL_TIMEOUT_MS) {
                // 阶段 A：短超时纯 TCP 筛选，不等待对端回包；连通的 socket 直接复用给阶段 B。
                val gateA = Semaphore(gateALimit)
                val alive = coroutineScope {
                    targets.map { target ->
                        async {
                            if (!isActive) return@async null
                            gateA.withPermit {
                                if (!isActive) return@withPermit null
                                val socket = Socket()
                                openSockets += socket
                                try {
                                    target.bind?.network?.bindSocket(socket)
                                    socket.connect(InetSocketAddress(target.ip, 5555), 350)
                                    socket.soTimeout = 900
                                    target.ip to socket
                                } catch (e: Exception) {
                                    runCatching { socket.close() }
                                    openSockets -= socket
                                    null
                                }
                            }
                        }
                    }.awaitAll().filterNotNull()
                }

                // 阶段 B：仅对连通地址做 CNXN 握手，复用同一 socket，避免电视 adbd 二次断连漏扫。
                val gateB = Semaphore(gateBLimit)
                val replies = coroutineScope {
                    alive.map { (ip, socket) ->
                        async {
                            gateB.withPermit {
                                if (!isActive) return@withPermit ip to AdbProbe.Reply.NOT_ADB
                                val reply = try {
                                    looksLikeAdb(socket)
                                } catch (_: java.net.SocketTimeoutException) {
                                    AdbProbe.Reply.NO_REPLY
                                } catch (_: Exception) {
                                    AdbProbe.Reply.NOT_ADB
                                }
                                ip to reply
                            }
                        }
                    }.awaitAll()
                }
                alive.forEach { (_, socket) ->
                    runCatching { socket.close() }
                    openSockets -= socket
                }
                val confirmed = replies.filter { it.second == AdbProbe.Reply.CONFIRMED }.map { it.first }
                val uncertain = replies.filter { it.second == AdbProbe.Reply.NO_REPLY }.map { it.first }
                val sorted = (confirmed + uncertain).sortedWith(
                    compareBy<String> { if (it in preferred) 0 else 1 }
                        .thenBy { it.substringAfterLast('.').toIntOrNull() ?: 0 },
                )
                val cost = (System.currentTimeMillis() - startedAt) / 1000.0
                val subnetTotal = locals.sumOf { LanSubnet.hostCount(it) }
                val scopeNote = if (subnetTotal > targets.size + localSet.size + preferred.size.coerceAtMost(2) &&
                    subnetTotal > LanSubnet.MAX_SCAN_TARGETS
                ) {
                    "（子网约 $subnetTotal 个地址，优先扫描邻近 ${targets.size} 个）"
                } else ""
                lastScanSummary = "已扫描 ${targets.size} 个地址$scopeNote，${alive.size} 个开放 5555，" +
                    "${confirmed.size} 个确认 ADB，${uncertain.size} 个待授权，耗时 ${"%.1f".format(Locale.US, cost)}s" +
                    if (gateALimit < 96) "（已按设备性能限流）" else ""
                sorted
            }
            if (result == null) {
                lastScanSummary = "扫描超时（超过 ${SCAN_TOTAL_TIMEOUT_MS / 1000}s），请检查网络后重试"
                emptyList()
            } else result
        } finally {
            openSockets.forEach { runCatching { it.close() } }
            openSockets.clear()
            if (!isActive) lastScanSummary = "扫描已取消"
        }
    }

    /** 一个物理局域网网络及本机在其中的地址（用于将扫描 socket 绑回物理 Wi-Fi / 有线）。 */
    private data class LanBind(val network: Network, val local: Inet4Address, val prefixLength: Int)

    private data class LanNetworkState(val bindings: List<LanBind>, val vpnActive: Boolean)

    private data class ScanTarget(val ip: String, val bind: LanBind?)

    /** 枚举非 VPN 的 Wi-Fi / 有线网络及其站点本地 IPv4；顺带标记当前是否存在 VPN 网络。 */
    private fun physicalLanState(context: Context): LanNetworkState {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return LanNetworkState(emptyList(), false)
        val candidates = linkedSetOf<Network>().apply {
            runCatching { cm.activeNetwork }.getOrNull()?.let { add(it) }
            runCatching { cm.allNetworks }.getOrNull()?.let { addAll(it) }
        }
        val bindings = ArrayList<LanBind>()
        var vpn = false
        for (network in candidates) {
            val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull() ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                vpn = true
                continue
            }
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            ) continue
            val lp = runCatching { cm.getLinkProperties(network) }.getOrNull() ?: continue
            for (la in lp.linkAddresses.orEmpty()) {
                val ip = la.address as? Inet4Address ?: continue
                if (!ip.isSiteLocalAddress) continue
                val prefix = la.prefixLength.takeIf { it in 1..32 } ?: 24
                bindings += LanBind(network, ip, prefix)
            }
        }
        return LanNetworkState(bindings, vpn)
    }

    /** 目标地址属于哪个物理局域网；不属于则返回 null（VPN 开启时会被丢弃，避免走隧道）。 */
    private fun bindingFor(ip: String, bindings: List<LanBind>): LanBind? {
        val target = LanProtocol.parseLanIpv4(ip) ?: return null
        return bindings.firstOrNull { LanProtocol.sameSubnet(it.local, target, it.prefixLength) }
    }

    /** 发送 CNXN 握手并交给 [AdbProbe] 判定回包；读超时由调用方归为「待授权」。 */
    private fun looksLikeAdb(socket: Socket): AdbProbe.Reply {
        // 不能用 use 关闭输出流：关闭 Socket 输出流会连带关闭整个 socket，读不到回包。
        socket.getOutputStream().apply { write(AdbProbe.cnxnPacket()); flush() }
        val head = ByteArray(8)
        val input = socket.getInputStream()
        var read = 0
        while (read < head.size) {
            val n = input.read(head, read, head.size - read)
            if (n < 0) break
            read += n
        }
        return AdbProbe.replyOf(head, read)
    }

    /** 连接电视 ADB；Android 11+ 无线调试可先传配对端口与 6 位配对码。 */
    suspend fun connect(
        context: Context,
        host: String,
        port: Int = 5555,
        pairPort: Int = 0,
        pairCode: String = "",
    ): Result<Status> = withContext(Dispatchers.IO) {
        mutex.withAdbLock(
            timeoutMs = 60_000L,
            lockWaitTimeoutMs = 15_000L,
            recover = false,
            onTimeout = {
                clearBusyState()
                publish { it.copy(message = "连接电视超时，请检查网络后重试") }
                Result.failure(IOException("连接电视超时，请检查网络后重试"))
            },
            onLockWaitTimeout = {
                clearBusyState()
                publish { it.copy(message = "ADB 通道繁忙，请稍后重试连接") }
                Result.failure(IOException("ADB 通道繁忙，请稍后重试连接"))
            },
        ) {
            val target = runCatching {
                LanProtocol.parseLanIpv4(host.trim())?.hostAddress
                    ?: throw IllegalArgumentException("请输入同一局域网的 IPv4 地址，如 192.168.1.3")
            }.getOrElse { return@withAdbLock Result.failure(it) }
            if (port !in 1..65535) {
                return@withAdbLock Result.failure(IllegalArgumentException("连接端口无效"))
            }
            publish { it.copy(busy = true, message = "正在连接 $target:$port …") }
            val result = runCatching {
                ensurePersistentAdbKey(context)
                runCatching { kadb?.close() }
                kadb = null
                sessionBootId = ""
                appContext = context.applicationContext
                if (pairPort in 1..65535 && pairCode.length == 6) {
                    Kadb.pair(target, pairPort, pairCode)
                }
                // 必须启用 delayed_ack：CNXN 广播该特性后，adbd 才给 sync 流 32MB 发送窗口，
                // 可连续灌 64KB DATA 帧；AOSP_DEFAULT(Android 上=false) 与 DISABLED 等价，
                // 都会让每帧 flush 同步等一个 OKAY，退化成「帧大小 / RTT」停等。
                // 另见 ProgressSource：Okio 文件源单次只读 8KB，需先凑满 64KB 一帧。
                val options = KadbOptions(DelayedAckMode.ENABLED)
                // 首次连接会弹电视端调试授权框：先用带读超时的短会话完成授权握手，
                // 避免主会话 socket 无读超时一直卡在「连接中」；授权完成后同一把持久化密钥
                // 再开无读超时的常驻会话（录屏等长命令需要），后续重连即秒连。
                val probe = Kadb.create(target, port, 4_000, AUTH_WAIT_TIMEOUT_MS, options)
                try {
                    val probeRes = probe.shell("echo hongguo_adb")
                    if (probeRes.exitCode != 0 && !probeRes.output.orEmpty().contains("hongguo_adb")) {
                        throw IllegalStateException("电视未允许 ADB 调试，请在电视弹窗点「允许」后重试")
                    }
                } catch (e: Exception) {
                    if (isTimeoutError(e)) {
                        throw IllegalStateException("连接电视超时：请确认电视已开启 ADB，并在电视弹窗点「允许」后重试")
                    }
                    throw e
                } finally {
                    runCatching { probe.close() }
                }
                val session = Kadb.create(target, port, 8_000, 0, options)
                kadb = session
                rememberTarget(context, target, port)
                val model = session.shell("getprop ro.product.model").output.trim()
                val version = session.shell("getprop ro.build.version.release").output.trim()
                val installed = session.shell("pm path ${pkg()}").let { it.exitCode == 0 && it.output.isNotBlank() }
                sessionBootId = bootIdOf(session)
                // 清理上次异常中断（断线/进程被杀）残留在电视上的截屏/录屏临时文件。
                runCatching {
                    session.shell("rm -f /data/local/tmp/hongguo_shot_* /data/local/tmp/hongguo_rec_*")
                }
                val ready = Status(
                    connected = true,
                    host = target,
                    port = port,
                    deviceModel = model.ifBlank { "Android TV" },
                    androidVersion = version,
                    appInstalled = installed,
                    message = if (installed) "已连接，电视上已安装红果TV" else "已连接，电视上尚未安装红果TV",
                )
                _status.value = ready
                probeFailCount = 0
                notifyKeepAliveChanged()
                ready
            }.onFailure { e ->
                runCatching { kadb?.close() }
                kadb = null
                sessionBootId = ""
                appContext = null
                probeFailCount = 0
                publish {
                    it.copy(
                        connected = false, busy = false, phase = "", transferPercent = -1,
                        message = friendlyAdbError(e, "无法连接电视，请确认电视已开启 ADB / 无线调试"),
                    )
                }
                notifyKeepAliveChanged()
            }
            publish { it.copy(busy = false) }
            result
        }
    }

    private const val AUTH_WAIT_TIMEOUT_MS = 30_000

    private fun isTimeoutError(e: Throwable): Boolean {
        var cur: Throwable? = e
        while (cur != null) {
            if (cur is SocketTimeoutException) return true
            val msg = cur.message.orEmpty().lowercase(Locale.US)
            if ("timeout" in msg || "timed out" in msg) return true
            cur = cur.cause
        }
        return false
    }

    private fun bootIdOf(session: Kadb): String =
        runCatching {
            session.shell("cat /proc/sys/kernel/random/boot_id").output.orEmpty().trim()
        }.getOrDefault("")

    /**
     * 带超时执行一次短 shell：超时返回 null。
     * 超时只关闭本次探活的 shell 流来解除阻塞，绝不关闭底层连接：
     * 之前用后台线程跑 `session.shell` 且超时后不回收，僵尸线程会继续挂在旧会话上读流，
     * 后续一旦重连还会与新会话交错，造成「操作中就断开」。
     */
    private fun shellOutputWithTimeout(session: Kadb, command: String, timeoutMs: Long): String? {
        val stream = runCatching { session.openShell(command) }.getOrNull() ?: return null
        val latch = CountDownLatch(1)
        var output: String? = null
        val worker = Thread({
            output = runCatching { stream.readAll().output }.getOrNull()
            latch.countDown()
        }, "adb-probe")
        worker.isDaemon = true
        worker.start()
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            runCatching { stream.close() }
            return null
        }
        runCatching { stream.close() }
        return output
    }

    /**
     * 传输层中断（电视重启/Wi-Fi 抖动/无线调试失效）统一归为可尝试自动重连的失败。
     * 电视端文件不存在、同步 lstat 失败等远程 IOException 不算断线——
     * 之前一刀切把所有 IOException 都当断线，拉取失败（文件被删/权限不足）就会触发重连并提示「连接已断开」。
     */
    private fun isTransportFailure(e: Throwable): Boolean {
        var cur: Throwable? = e
        while (cur != null) {
            val raw = cur.message.orEmpty().lowercase(Locale.US)
            if (NON_TRANSPORT_ERROR_HINTS.any { it in raw }) return false
            if (cur is java.net.SocketException || cur is java.io.EOFException) return true
            if (TRANSPORT_ERROR_HINTS.any { it in raw }) return true
            cur = cur.cause
        }
        return false
    }

    /**
     * 把断线状态落回 UI：清掉会话、保留 host/port 便于一键重连，结束传输/安装进度态。
     * 必须在 mutex 内调用。
     */
    private fun markDisconnected(message: String) {
        val ctx = appContext
        runCatching { kadb?.close() }
        kadb = null
        sessionBootId = ""
        probeFailCount = 0
        publish {
            it.copy(
                connected = false, busy = false, phase = "", transferPercent = -1,
                transferredBytes = 0L, totalBytes = 0L, speedText = "", message = message,
            )
        }
        ctx?.let { c -> runCatching { LanHub.get(c).refreshKeepAlive() } }
    }

    /**
     * 断线后一次自动重连（无交互、复用已保存地址与同一把持久化密钥）。
     * 成功则恢复 connected 状态与可用会话；失败保持断开并交由调用方给出提示。
     * 必须在 mutex 内调用。
     */
    private fun reconnectLocked(): Boolean {
        val ctx = appContext ?: return false
        val current = _status.value
        val fallback = lastTarget(ctx)
        val host = current.host.ifBlank { fallback.first }
        val port = current.port.takeIf { it in 1..65535 } ?: fallback.second
        if (host.isBlank()) return false
        return runCatching {
            runCatching { kadb?.close() }
            kadb = null
            val options = KadbOptions(DelayedAckMode.ENABLED)
            // 先用带读超时的短会话完成 echo/boot_id 握手：半开连接下 adbd 不回包时，
            // 重连不能自己永久卡死在全局锁里；握手通过后再开无读超时的常驻会话。
            val probeSession = Kadb.create(host, port, 10_000, 8_000, options)
            val boot = try {
                val probe = probeSession.shell("echo hongguo_adb")
                if (probe.exitCode != 0 && probe.output.isBlank()) return@runCatching false
                probeSession.shell("cat /proc/sys/kernel/random/boot_id").output.orEmpty().trim()
            } finally {
                runCatching { probeSession.close() }
            }
            if (sessionBootId.isNotBlank() && boot.isNotBlank() && boot != sessionBootId) {
                markDisconnected("电视已重启，请重新连接 ADB")
                return@runCatching false
            }
            val session = Kadb.create(host, port, 10_000, 0, options)
            kadb = session
            if (boot.isNotBlank()) sessionBootId = boot
            publish {
                it.copy(
                    connected = true, host = host, port = port, busy = false,
                    phase = "", transferPercent = -1, transferredBytes = 0L, totalBytes = 0L,
                    speedText = "", message = "ADB 连接已自动恢复",
                )
            }
            true
        }.getOrDefault(false)
    }

    /** 发送 Android 按键码（方向、确定、返回、主页、音量等）。断线自动重连并重试一次。 */
    suspend fun sendKey(keyCode: Int): Result<Unit> = withContext(Dispatchers.IO) {
        mutex.withAdbLock(
            onTimeout = { Result.failure(IOException("遥控指令超时，已自动重置连接，请重试")) },
            onLockWaitTimeout = { Result.failure(IOException("ADB 通道繁忙，遥控指令未发送，请稍后重试")) },
        ) {
            fun dispatch(): Result<Unit> = runCatching {
                val res = requireKadb().shell("input keyevent $keyCode")
                if (res.exitCode != 0) throw IllegalStateException("遥控指令失败 exit=${res.exitCode}")
            }
            val first = dispatch()
            if (first.isSuccess) return@withAdbLock first
            val e = first.exceptionOrNull()!!
            if (e.message?.contains("尚未连接") == true) return@withAdbLock first
            if (isTransportFailure(e)) {
                // 按键是非幂等操作：重连可恢复通道，但绝不重放同一次按键（如电源/音量键会重复生效）。
                val reconnected = reconnectLocked()
                val unknown = AdbOutcomeUnknownException(
                    "遥控指令发送时连接中断，无法确认电视是否已收到该按键；请查看电视状态后再决定是否重按。",
                )
                publish { it.copy(message = unknown.message.orEmpty()) }
                return@withAdbLock if (reconnected) Result.failure(unknown) else first
            }
            if (isTransportFailure(e)) {
                markDisconnected("ADB 连接已断开，请重新连接电视")
            } else {
                publish { it.copy(message = "遥控失败：${friendlyAdbError(e, "指令未送达，请检查 ADB 连接")}") }
            }
            first
        }
    }

    /**
     * 安装用户从手机里选择的第三方 APK：推送到电视 Download/红果TV/ 后本地 `pm install`，
     * 部分电视拦截静默安装时自动拉起系统安装器；流式安装作为回退。
     */
    suspend fun installLocalApk(localApk: File, displayName: String): Result<InstallOutcome> = withContext(Dispatchers.IO) {
        mutex.withAdbLock(
            timeoutMs = ADB_LONG_OP_TIMEOUT_MS,
            onTimeout = {
                clearBusyState()
                Result.failure(IOException("安装超时，已自动重置连接，请重试"))
            },
            onLockWaitTimeout = { Result.failure(IOException("ADB 通道繁忙，请稍候再安装")) },
        ) {
            val session = runCatching { requireKadb() }.getOrElse { e ->
                publish { it.copy(message = friendlyAdbError(e, "ADB 未连接，请先连接电视")) }
                return@withAdbLock Result.failure(e)
            }
            val base = displayName.trim().replace(Regex("[^A-Za-z0-9._-]"), "_")
                .ifBlank { "app-${System.currentTimeMillis()}" }
            val safeName = if (base.lowercase().endsWith(".apk")) base else "$base.apk"
            val remoteApk = "$REMOTE_DIR/$safeName"
            val total = localApk.length()
            publish {
                it.copy(
                    busy = true, phase = PHASE_TRANSFER, transferPercent = 0,
                    installBlocked = false, installerOpened = false, apkPathOnTv = "",
                    transferredBytes = 0L, totalBytes = total, speedText = "",
                    message = "正在传输安装包 $safeName…",
                )
            }
            runCatching {
                session.shell("mkdir -p '$REMOTE_DIR'")
                val counting = ProgressSource(localApk.source(), total) { bytes, speed ->
                    val pct = if (total > 0L) (bytes * 100L / total).toInt().coerceIn(0, 100) else 100
                    val done = pct >= 100
                    publish {
                        it.copy(
                            transferredBytes = bytes, totalBytes = total,
                            phase = if (done) PHASE_INSTALL else PHASE_TRANSFER,
                            transferPercent = pct,
                            speedText = if (done) "" else speed,
                            message = if (done) "传输完成，正在电视上安装 $safeName…"
                            else "正在传输安装包 $safeName · $pct% · ${formatMb(bytes)}/${formatMb(total)} · $speed",
                        )
                    }
                }
                counting.use { src -> session.push(src, remoteApk, REMOTE_FILE_MODE, System.currentTimeMillis()) }
                publish {
                    it.copy(
                        apkPathOnTv = remoteApk, phase = PHASE_INSTALL, transferPercent = 100,
                        speedText = "", message = "传输完成，正在电视上安装 $safeName…",
                    )
                }
                val res = session.shell("pm install -r -d '$remoteApk'")
                val out = res.output.orEmpty()
                val ok = res.exitCode == 0 && out.contains("Success", ignoreCase = true)
                if (ok) {
                    publish {
                        it.copy(
                            installBlocked = false, installerOpened = false, busy = false, phase = "",
                            transferPercent = -1, speedText = "", message = "安装成功：$safeName",
                        )
                    }
                    return@runCatching InstallOutcome.INSTALLED
                }
                val reason = out.ifBlank { "exit=${res.exitCode}" }
                when {
                    reason.contains("INSTALL_FAILED_VERIFICATION_FAILURE", ignoreCase = true) ||
                        reason.contains("INSTALL_FAILED_USER_RESTRICTED", ignoreCase = true) -> {
                        val opened = startInstallerOnTv(session, remoteApk)
                        publish {
                            it.copy(
                                installBlocked = true, installerOpened = opened, busy = false,
                                phase = "", transferPercent = -1, speedText = "",
                                message = if (opened) {
                                    "电视系统拦截了 ADB 安装，已在电视上打开系统安装界面，请用遥控器确认。"
                                } else {
                                    "ADB 安装被电视系统拦截。APK 已放到 $remoteApk，可在电视上本地安装。"
                                },
                            )
                        }
                        InstallOutcome.BLOCKED_BY_VENDOR
                    }
                    reason.contains("INSTALL_FAILED_ALREADY_EXISTS", ignoreCase = true) -> {
                        publish {
                            it.copy(
                                installBlocked = false, installerOpened = false, busy = false, phase = "",
                                transferPercent = -1, speedText = "", message = "电视已安装同一应用：$safeName",
                            )
                        }
                        InstallOutcome.ALREADY_INSTALLED
                    }
                    else -> {
                        publish {
                            it.copy(
                                phase = PHASE_INSTALL, transferPercent = 100, speedText = "",
                                message = "本地路径安装不可用，正在改用流式安装…",
                            )
                        }
                        val fallbackOk = runCatching { session.install(localApk) }.isSuccess
                        if (fallbackOk) {
                            publish {
                                it.copy(
                                    installBlocked = false, installerOpened = false, busy = false, phase = "",
                                    transferPercent = -1, speedText = "", message = "安装成功：$safeName",
                                )
                            }
                            InstallOutcome.INSTALLED
                        } else {
                            val opened = startInstallerOnTv(session, remoteApk)
                            publish {
                                it.copy(
                                    installBlocked = false, installerOpened = opened, busy = false,
                                    phase = "", transferPercent = -1, speedText = "",
                                    message = if (opened) {
                                        "已推送安装包并在电视上打开系统安装界面，请用遥控器确认安装。"
                                    } else {
                                        "安装失败：${friendlyInstallReason(reason)}。APK 已放到 $remoteApk，可本地安装。"
                                    },
                                )
                            }
                            InstallOutcome.FAILED
                        }
                    }
                }
            }.onFailure { e ->
                if (isTransportFailure(e)) {
                    if (reconnectLocked()) {
                        publish {
                            it.copy(
                                busy = false, phase = "", transferPercent = -1, speedText = "",
                                message = "ADB 连接中断后已自动恢复，安装未完成，请重新选择安装包",
                            )
                        }
                    } else {
                        markDisconnected("ADB 连接已断开，安装未完成，请重新连接电视后重试")
                    }
                } else {
                    publish {
                        it.copy(
                            busy = false, phase = "", transferPercent = -1, speedText = "",
                            message = "传输或安装失败：${friendlyAdbError(e, "请检查电视存储空间与 ADB 连接")}",
                        )
                    }
                }
            }
        }
    }

    /**
     * 推送自身 APK 到电视 Download/红果TV/HongGuoTV-版本号.apk 并安装。
     *
     * 关键优化：只经 ADB sync 传输**一遍** APK，随后由电视本地执行 `pm install -r -d`，
     * 避免 Kadb.install(File) 内部再推一遍完整安装包（35MB 包直接翻倍耗时）。
     * 传输阶段按字节上报百分比与实时速率；安装阶段单独提示。
     */
    suspend fun installApp(context: Context): Result<InstallOutcome> = withContext(Dispatchers.IO) {
        mutex.withAdbLock(
            timeoutMs = ADB_LONG_OP_TIMEOUT_MS,
            onTimeout = {
                clearBusyState()
                Result.failure(IOException("安装超时，已自动重置连接，请重试"))
            },
            onLockWaitTimeout = { Result.failure(IOException("ADB 通道繁忙，请稍候再安装")) },
        ) {
            val session = runCatching { requireKadb() }.getOrElse { return@withAdbLock Result.failure(it) }
            val localVersion = runCatching {
                context.packageManager.getPackageInfo(context.packageName, 0).versionName
            }.getOrNull().orEmpty().ifBlank { "unknown" }
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
            val apk = File(context.applicationInfo.sourceDir)
            val apkName = "HongGuoTV-$localVersion.apk"
            val remoteApk = "$REMOTE_DIR/$apkName"
            val p = pkg()
            publish {
                it.copy(
                    busy = true, phase = PHASE_TRANSFER, transferPercent = 0,
                    installBlocked = false, installerOpened = false, apkPathOnTv = "",
                    transferredBytes = 0L, totalBytes = apk.length(), speedText = "",
                    message = "正在传输安装包 $apkName…",
                )
            }
            runCatching {
                session.shell("mkdir -p '$REMOTE_DIR'")
                // 已安装同版本时连传输都省掉，直接提示可启动。
                val installedVersion = session.shell("dumpsys package $p")
                    .output.lineSequence()
                    .firstOrNull { it.contains("versionName=") }
                    ?.substringAfter("versionName=")?.trim().orEmpty()
                if (installedVersion == localVersion && localVersion != "unknown") {
                    publish {
                        it.copy(
                            appInstalled = true, installBlocked = false, installerOpened = false,
                            busy = false, phase = "",
                            transferPercent = -1, speedText = "",
                            message = "电视已安装相同版本 $localVersion，可直接启动",
                        )
                    }
                    return@runCatching InstallOutcome.ALREADY_INSTALLED
                }
                val counting = ProgressSource(apk.source(), apk.length()) { bytes, speed ->
                    val pct = if (apk.length() > 0L) (bytes * 100L / apk.length()).toInt().coerceIn(0, 100) else 100
                    val done = pct >= 100
                    publish {
                        it.copy(
                            transferredBytes = bytes, totalBytes = apk.length(),
                            // 进度一走到 100% 就立刻切到安装态，不必等 push 收尾，
                            // 界面上「传输安装包」顺着进度条直接过渡到「正在安装」。
                            phase = if (done) PHASE_INSTALL else PHASE_TRANSFER,
                            transferPercent = pct,
                            speedText = if (done) "" else speed,
                            message = if (done) {
                                "传输完成，正在电视上安装 $apkName…"
                            } else {
                                "正在传输安装包 $apkName · $pct% · ${formatMb(bytes)}/${formatMb(apk.length())} · $speed"
                            },
                        )
                    }
                }
                counting.use { src -> session.push(src, remoteApk, REMOTE_FILE_MODE, System.currentTimeMillis()) }
                publish {
                    it.copy(
                        apkPathOnTv = remoteApk, phase = PHASE_INSTALL, transferPercent = 100,
                        speedText = "", message = "传输完成，正在电视上安装 $apkName…",
                    )
                }
                val res = session.shell("pm install -r -d '$remoteApk'")
                val out = res.output.orEmpty()
                val ok = res.exitCode == 0 && out.contains("Success", ignoreCase = true)
                if (ok || isTargetVersionInstalled(session, p, localVersion)) {
                    publish {
                        it.copy(
                            appInstalled = true, installBlocked = false, installerOpened = false,
                            busy = false, phase = "",
                            transferPercent = -1, message = "安装成功，正在启动红果TV…",
                        )
                    }
                    return@runCatching InstallOutcome.INSTALLED
                }
                val reason = out.ifBlank { "exit=${res.exitCode}" }
                when {
                    reason.contains("INSTALL_FAILED_VERIFICATION_FAILURE", ignoreCase = true) -> {
                        val opened = startInstallerOnTv(session, remoteApk)
                        publish {
                            it.copy(
                                installBlocked = true, installerOpened = opened,
                                busy = false, phase = "", transferPercent = -1,
                                message = if (opened) {
                                    "电视系统拦截了 ADB 安装，已在电视上打开系统安装界面，请用遥控器确认。"
                                } else {
                                    "ADB 安装被电视系统拦截（厂商校验策略）。APK 已放到 $remoteApk，可在电视上本地安装。"
                                },
                            )
                        }
                        InstallOutcome.BLOCKED_BY_VENDOR
                    }
                    reason.contains("INSTALL_FAILED_ALREADY_EXISTS", ignoreCase = true) -> {
                        publish {
                            it.copy(
                                appInstalled = true, installBlocked = false, installerOpened = false,
                                busy = false, phase = "",
                                transferPercent = -1, message = "电视已安装红果TV",
                            )
                        }
                        InstallOutcome.ALREADY_INSTALLED
                    }
                    else -> {
                        // 少数电视不允许从 /sdcard 走 pm install，回退一次 Kadb 流式安装。
                        // 流式安装期间保持「正在安装」态，不能退回空的传输进度条让用户以为回到起点。
                        publish {
                            it.copy(
                                phase = PHASE_INSTALL, transferPercent = 100, speedText = "",
                                message = "本地路径安装不可用，正在改用流式安装…",
                            )
                        }
                        val fallbackOk = runCatching { session.install(apk) }.isSuccess
                        if (fallbackOk) {
                            publish {
                                it.copy(
                                    appInstalled = true, installBlocked = false, installerOpened = false,
                                    busy = false, phase = "",
                                    transferPercent = -1, message = "安装成功，正在启动红果TV…",
                                )
                            }
                            InstallOutcome.INSTALLED
                        } else {
                            val opened = startInstallerOnTv(session, remoteApk)
                            publish {
                                it.copy(
                                    installBlocked = false, installerOpened = opened,
                                    busy = false, phase = "", transferPercent = -1,
                                    message = if (opened) {
                                        "已推送安装包并在电视上打开系统安装界面，请用遥控器确认安装。"
                                    } else {
                                        "安装失败：${friendlyInstallReason(reason)}。APK 已放到 $remoteApk，可本地安装。"
                                    },
                                )
                            }
                            InstallOutcome.FAILED
                        }
                    }
                }
            }.onFailure { e ->
                if (isTransportFailure(e)) {
                    if (reconnectLocked()) {
                        publish {
                            it.copy(
                                busy = false, phase = "", transferPercent = -1, speedText = "",
                                message = "ADB 连接中断后已自动恢复，安装未完成，请重新点击推送安装",
                            )
                        }
                    } else {
                        markDisconnected("ADB 连接已断开，安装未完成，请重新连接电视后重试")
                    }
                } else {
                    publish {
                        it.copy(
                            busy = false, phase = "", transferPercent = -1, speedText = "",
                            message = "传输或安装失败：${friendlyAdbError(e, "请检查电视存储空间与 ADB 连接")}",
                        )
                    }
                }
            }
        }
    }

    /**
     * 手动在电视上重新唤起系统安装器（复用已推送到电视的 APK，无需再次传输）。
     * 适合首次拦截后安装界面被遥控器误关、或电视端完成「允许未知来源」后重试。
     */
    suspend fun openInstallerOnTv(): Result<Unit> = withContext(Dispatchers.IO) {
        mutex.withAdbLock(
            onTimeout = { Result.failure(IOException("唤起安装器超时，请重试")) },
            onLockWaitTimeout = { Result.failure(IOException("ADB 通道繁忙，请稍后重试")) },
        ) {
            val session = runCatching { requireKadb() }.getOrElse { e ->
                publish { it.copy(message = friendlyAdbError(e, "ADB 未连接，请先连接电视")) }
                return@withAdbLock Result.failure(e)
            }
            val path = _status.value.apkPathOnTv
            if (path.isBlank()) {
                publish { it.copy(message = "还没有推送安装包，请先点「推送并安装」") }
                return@withAdbLock Result.failure(IllegalStateException("尚未推送安装包"))
            }
            val opened = runCatching { startInstallerOnTv(session, path) }.getOrElse { e ->
                if (isTransportFailure(e)) {
                    if (reconnectLocked()) {
                        publish {
                            it.copy(
                                installerOpened = false,
                                message = "ADB 连接中断后已自动恢复，请重新点击「打开电视安装器」",
                            )
                        }
                    } else {
                        markDisconnected("ADB 连接已断开，请重新连接电视")
                    }
                } else {
                    publish {
                        it.copy(
                            installerOpened = false,
                            message = friendlyAdbError(e, "未能唤起电视安装界面，请在电视「文件管理」中打开安装包"),
                        )
                    }
                }
                return@withAdbLock Result.failure(e)
            }
            if (opened) {
                publish {
                    it.copy(
                        installerOpened = true,
                        message = "已在电视上打开系统安装界面，请用遥控器确认安装。",
                    )
                }
            } else {
                publish {
                    it.copy(
                        installerOpened = false,
                        message = "未能唤起电视安装界面，请在电视「文件管理」中打开 $path",
                    )
                }
            }
            Result.success(Unit)
        }
    }

    /**
     * 校验目标版本是否真的已装到电视：个别 ROM 的 `pm install` 返回成功文本不标准，
     * 通过 `pm path` 与版本号二次确认，避免误判失败后又走一遍流式安装。
     */
    private fun isTargetVersionInstalled(session: Kadb, pkg: String, expectedVersion: String): Boolean {
        if (expectedVersion.isBlank() || expectedVersion == "unknown") return false
        val present = runCatching { session.shell("pm path $pkg") }.getOrNull() ?: return false
        if (present.exitCode != 0 || present.output.isBlank()) return false
        val version = runCatching {
            session.shell("dumpsys package $pkg").output.lineSequence()
                .firstOrNull { it.contains("versionName=") }
                ?.substringAfter("versionName=")?.trim().orEmpty()
        }.getOrDefault("")
        return version == expectedVersion ||
            version.replace(Regex("[^A-Za-z0-9._-]"), "_") == expectedVersion
    }

    /**
     * 在电视上使用系统 PackageInstaller 打开已推送的 APK（与局域网收到安装包时一致，由用户遥控确认）。
     *
     * 依次尝试三种写法，适配不同 Android TV 版本对 file:// 与 content:// 的限制：
     * 1. ACTION_VIEW + file://（多数电视 / 老系统安装器直接接受）
     * 2. ExternalStorage DocumentsProvider 的 content:// + 读权限授权（Android 7+ 更稳）
     * 3. 旧版 ACTION_INSTALL_PACKAGE + file://
     */
    private fun startInstallerOnTv(session: Kadb, remoteApk: String): Boolean {
        val mime = "application/vnd.android.package-archive"
        val fileUri = "file://$remoteApk"
        val docUri = externalStorageDocUri(remoteApk)
        val commands = listOf(
            "am start -a android.intent.action.VIEW -d '$fileUri' -t $mime",
            "am start -a android.intent.action.VIEW -d '$docUri' -t $mime --grant-read-uri-permission",
            "am start -a android.intent.action.INSTALL_PACKAGE -d '$fileUri'",
        )
        for (cmd in commands) {
            val res = try {
                session.shell(cmd)
            } catch (e: Exception) {
                // 传输层断开时不能当成「换下一种写法」静默吞掉：向上抛给调用方走重连/断线提示。
                if (isTransportFailure(e)) throw e else continue
            }
            val out = listOfNotNull(res.output, res.errorOutput).joinToString("\n").trim()
            val failed = res.exitCode != 0 || INSTALLER_START_ERRORS.any { out.contains(it, ignoreCase = true) }
            if (!failed && (out.contains("Starting:", ignoreCase = true) ||
                    out.contains("Activity not started", ignoreCase = true))
            ) {
                return true
            }
        }
        return false
    }

    /** `/sdcard/Download/红果TV/x.apk` → `content://com.android.externalstorage.documents/document/primary%3ADownload%2F...`。 */
    private fun externalStorageDocUri(remoteApk: String): String {
        val relative = remoteApk.removePrefix("/sdcard/").removePrefix("/storage/emulated/0/")
        val docId = "primary:$relative"
        val encoded = URLEncoder.encode(docId, "UTF-8").replace("+", "%20")
        return "content://com.android.externalstorage.documents/document/$encoded"
    }

    /** 启动电视上已安装的红果TV。 */
    suspend fun launchApp(): Result<Unit> = withContext(Dispatchers.IO) {
        mutex.withAdbLock(
            onTimeout = { Result.failure(IOException("启动应用超时，请重试")) },
            onLockWaitTimeout = { Result.failure(IOException("ADB 通道繁忙，请稍后重试")) },
        ) {
            val session = runCatching { requireKadb() }.getOrElse { e ->
                publish { it.copy(message = friendlyAdbError(e, "ADB 未连接，请先连接电视")) }
                return@withAdbLock Result.failure(e)
            }
            runCatching {
                val p = pkg()
                val present = session.shell("pm path $p")
                val installed = present.exitCode == 0 && present.output.isNotBlank()
                publish { it.copy(appInstalled = installed) }
                if (!installed) throw IllegalStateException("电视尚未安装红果TV，请先推送安装包")
                // 先向电视 PackageManager 查询真实 launcher 组件，不依赖硬编码或隐式解析；
                // 用 -W 等待 Activity 真正启动完成，再校验前台包名确认没闪退。
                val resolved = session.shell(
                    "cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER $p",
                ).output.orEmpty().lineSequence().map { it.trim() }
                    .firstOrNull { it.startsWith("$p/") }
                val component = resolved ?: "$p/.ui.ComposeActivity"
                val commands = listOfNotNull(
                    "am start -W -n $component",
                    "am start -W -a android.intent.action.MAIN -c android.intent.category.LEANBACK_LAUNCHER -p $p",
                    "monkey -p $p -c android.intent.category.LEANBACK_LAUNCHER 1".takeIf { resolved == null },
                )
                for (cmd in commands) {
                    val res = runCatching { session.shell(cmd) }.getOrNull() ?: continue
                    val out = listOf(res.output, res.errorOutput).filterNotNull().joinToString("\n").trim()
                    // "Warning: Activity not started, intent has been delivered to currently running top-most instance"
                    // 表示应用已在前台，不能误判成失败；宽泛的 "error" 关键词也会误伤正常输出。
                    val alreadyTop = out.contains("delivered to currently running top-most instance", ignoreCase = true)
                    val explicitFail = listOf(
                        "permission denial", "unable to resolve", "does not exist",
                        "activity class does not exist", "java.lang.exception",
                    ).any { out.contains(it, ignoreCase = true) }
                    if ((res.exitCode == 0 || alreadyTop) && !explicitFail && isPackageForeground(session, p)) {
                        publish { it.copy(message = "已启动电视上的红果TV") }
                        return@runCatching
                    }
                }
                // 启动命令成功但电视端没进前台时，读一次崩溃日志判断是否闪退；命令输出与堆栈不直出界面。
                val crash = session.shell("logcat -d -t 150 AndroidRuntime:E *:S")
                    .output.orEmpty().lineSequence().filter { it.isNotBlank() }.toList().takeLast(4).joinToString(" | ")
                val hint = if (crash.isNotBlank()) "，电视端启动时出现异常" else ""
                throw IllegalStateException("启动失败：电视未能进入前台$hint")
            }.onFailure { e ->
                if (isTransportFailure(e)) {
                    if (reconnectLocked()) {
                        publish { it.copy(message = "ADB 连接中断后已自动恢复，请重新点击启动") }
                    } else {
                        markDisconnected("ADB 连接已断开，请重新连接电视")
                    }
                } else {
                    publish { it.copy(message = friendlyAdbError(e, "启动失败，请确认电视已安装红果TV")) }
                }
            }
        }
    }

    /** 校验电视端当前前台 Activity 是否属于目标包；命令不可用时按「未知」放行，避免误判。 */
    private fun isPackageForeground(session: Kadb, p: String): Boolean {
        val res = runCatching {
            session.shell("dumpsys activity activities | grep -E 'mResumedActivity|topResumedActivity|ResumedActivity'")
        }.getOrNull() ?: return true
        val text = listOf(res.output, res.errorOutput).filterNotNull().joinToString("\n").trim()
        if (text.isBlank() || text.contains("permission denial", ignoreCase = true) ||
            text.contains("not found", ignoreCase = true)
        ) return true
        return text.contains(p, ignoreCase = true)
    }

    /** 用户在电视上完成本地安装后刷新安装状态；断线重连后自动重试一次。 */
    suspend fun refresh(): Result<Unit> = withContext(Dispatchers.IO) {
        mutex.withAdbLock(
            onTimeout = { Result.failure(IOException("刷新状态超时，请重试")) },
            onLockWaitTimeout = { Result.failure(IOException("ADB 通道繁忙，请稍后重试")) },
        ) {
            fun probe(): Result<Unit> = runCatching {
                val session = requireKadb()
                val installed = session.shell("pm path ${pkg()}").let { it.exitCode == 0 && it.output.isNotBlank() }
                publish {
                    it.copy(
                        appInstalled = installed,
                        message = if (installed) "检测到电视已安装红果TV，可启动并走配对" else "电视上仍未检测到红果TV",
                    )
                }
            }
            val first = probe()
            if (first.isSuccess) return@withAdbLock first
            val e = first.exceptionOrNull()!!
            if (isTransportFailure(e) && reconnectLocked()) {
                val retry = probe()
                if (retry.isSuccess) return@withAdbLock retry
                val retryError = retry.exceptionOrNull() ?: e
                if (isTransportFailure(retryError)) {
                    markDisconnected("ADB 连接再次中断，请重新连接电视")
                } else {
                    publish { it.copy(message = friendlyAdbError(retryError, "刷新安装状态失败，请稍后重试")) }
                }
                return@withAdbLock retry
            }
            if (isTransportFailure(e)) {
                markDisconnected("ADB 连接已断开，请重新连接电视")
            } else {
                publish { it.copy(message = friendlyAdbError(e, "刷新安装状态失败，请稍后重试")) }
            }
            first
        }
    }

    /**
     * 轻量存活探测：供「连接电视」主页核对已连 ADB 会话是否仍存活，避免电视关机/断网后
     * 底部卡片一直停在「ADB 已连接」。失败沿用一次自动重连，仍失败则落回断开态。
     *
     * 误断联防线（用户操作途中绝不能因为探活把会话掐掉）：
     *  - 用户操作/长命令/互斥锁被占用时直接跳过探活，不排队、不抢锁、不关闭正在用的会话；
     *  - 单次 TCP 探测失败不代表掉线（电视 Wi-Fi 抖动/高负载时会瞬时超时），重试 3 次；
     *  - 探活只发轻量 echo，不再每 4 秒读一次 boot_id；重启检测留在真正重连成功时校验 boot_id；
     *  - echo 超时只关闭本次探活流，不遗留后台线程；重连仍失败时连续两次才判定开。
     */
    suspend fun probeAlive(): Boolean = withContext(Dispatchers.IO) {
        val st = _status.value
        if (!st.connected) return@withContext false
        if (!canProbeNow()) return@withContext true
        val host = st.host
        val port = st.port
        var tcpAlive = false
        if (host.isNotBlank()) {
            for ((index, timeoutMs) in listOf(1_500, 2_000, 2_500).withIndex()) {
                if (runCatching {
                        Socket().use { s ->
                            s.connect(InetSocketAddress(host, port), timeoutMs)
                            true
                        }
                    }.getOrDefault(false)
                ) {
                    tcpAlive = true
                    break
                }
                if (index < 2) kotlinx.coroutines.delay(350L)
            }
        }
        if (!tcpAlive) {
            // 探测器期间用户可能刚开始操作：有在途操作就不下结论，交给操作自身的结果。
            if (!canProbeNow()) return@withContext true
            return@withContext mutex.withLockOrNull(timeoutMs = 3_000L) {
                if (!_status.value.connected) return@withLockOrNull false
                if (!canProbeNow(insideLock = true)) return@withLockOrNull true
                // 端口确实不通：给一次无感重连机会（路由切换/旧会话失效可自愈），
                // 重连成功会校验 boot_id 识别电视重启；失败按连续次数判断是否落回断开态。
                if (reconnectLocked()) {
                    probeFailCount = 0
                    return@withLockOrNull true
                }
                onProbeFailed("ADB 连接已断开，请重新连接电视")
            } ?: true
        }
        if (!canProbeNow()) return@withContext true
        mutex.withLockOrNull(timeoutMs = 3_000L) {
            if (!_status.value.connected) return@withLockOrNull false
            if (!canProbeNow(insideLock = true)) return@withLockOrNull true
            val session = kadb ?: run {
                if (reconnectLocked()) {
                    probeFailCount = 0
                    return@withLockOrNull true
                }
                return@withLockOrNull onProbeFailed("ADB 连接已断开，请重新连接电视")
            }
            val echo = shellOutputWithTimeout(session, "echo hongguo_adb", 5_000)
            if (echo != null && echo.contains("hongguo_adb")) {
                probeFailCount = 0
                return@withLockOrNull true
            }
            // echo 超时/失败：先用新会话无感重连（顺带校验 boot_id），旧会话卡住也能自愈；
            // 仍失败按连续次数判断，避免电视短暂繁忙被误判为断联。
            if (reconnectLocked()) {
                probeFailCount = 0
                return@withLockOrNull true
            }
            onProbeFailed("ADB 连接已断开，请重新连接电视")
        } ?: true
    }

    /** 探活前置条件：用户操作/长命令/持久操作正占用通道时直接跳过。 */
    private fun canProbeNow(insideLock: Boolean = false): Boolean {
        if (_status.value.busy || probeHold || longOps.get() > 0 || foregroundOps.get() > 0) return false
        if (!insideLock && mutex.isLocked) return false
        return true
    }

    /** 须在 mutex 内调用：单次失败先容忍，连续两次（或后台确认不可达）才落回断开态。 */
    private fun onProbeFailed(message: String): Boolean {
        if (!_status.value.connected) return false
        probeFailCount += 1
        if (!appInForeground || probeFailCount >= 2) {
            probeFailCount = 0
            markDisconnected(message)
            return false
        }
        return true
    }

    /** 主动断开 ADB 会话；与其余操作共用互斥锁，避免和进行中的传输/安装竞态。 */
    suspend fun disconnect() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val ctx = appContext
            kadb?.close()
            kadb = null
            sessionBootId = ""
            probeFailCount = 0
            appContext = null
            _status.value = Status(message = "已断开 ADB 连接")
            ctx?.let { c -> runCatching { LanHub.get(c).refreshKeepAlive() } }
        }
    }

    /**
     * 把 ADB / Socket 底层英文异常翻成中文操作提示。
     * 页面底部提示只显示可行动的中文说明，绝不直出 `failed to connect ... after 2500ms` 这类英文堆栈。
     */
    internal fun friendlyAdbError(e: Throwable, fallback: String): String {
        val raw = e.message.orEmpty()
        // 本模块自己抛出的中文提示原样保留；夹带英文底层信息的仍走下面的映射。
        if (raw.any { it.code > 127 } && !raw.contains("failed to", ignoreCase = true) &&
            !raw.contains("exception", ignoreCase = true)
        ) return raw
        val lower = raw.lowercase(Locale.US)
        return when {
            "pair" in lower -> "无线调试配对失败，请核对电视上的配对端口与 6 位配对码"
            "timeout" in lower || "timed out" in lower ->
                "连接电视超时，请确认手机与电视在同一 Wi-Fi，并检查 IP 与端口"
            "econnrefused" in lower || "connection refused" in lower || "failed to connect" in lower ->
                "电视拒绝了 ADB 连接，请确认电视已开启 ADB / 无线调试，且 IP 与端口正确"
            "enetunreach" in lower || "ehostunreach" in lower || "no route to host" in lower ||
                "network is unreachable" in lower ->
                "找不到电视设备，请确认两端连在同一个局域网"
            "econnreset" in lower || "broken pipe" in lower || "connection reset" in lower ->
                "连接被电视中断，请重试或重启电视的无线调试"
            "econnaborted" in lower || "aborted" in lower ->
                "连接被中断，请检查电视 ADB 开关后重试"
            "eacces" in lower || "permission denied" in lower || "unauthorized" in lower ->
                "电视未授权这台手机的 ADB 调试，请在电视上确认授权弹窗"
            "auth" in lower -> "ADB 授权未完成，请在电视上确认允许这台手机调试"
            else -> fallback
        }
    }

    /** 把 `pm install` 的英文返回码翻成中文原因，避免底部提示直出 INSTALL_FAILED_*。 */
    internal fun friendlyInstallReason(reason: String): String = when {
        reason.contains("INSTALL_FAILED_VERIFICATION_FAILURE", ignoreCase = true) -> "电视系统拦截了安装校验"
        reason.contains("INSTALL_FAILED_ALREADY_EXISTS", ignoreCase = true) -> "电视上已安装相同应用"
        reason.contains("INSTALL_FAILED_INSUFFICIENT_STORAGE", ignoreCase = true) -> "电视存储空间不足"
        reason.contains("INSTALL_FAILED_UPDATE_INCOMPATIBLE", ignoreCase = true) -> "电视上已有签名不同的版本，请先卸载"
        reason.contains("INSTALL_FAILED_NO_MATCHING_ABIS", ignoreCase = true) -> "电视处理器架构与安装包不匹配"
        reason.contains("INSTALL_PARSE_FAILED", ignoreCase = true) -> "安装包解析失败，请重新推送"
        reason.contains("exit=", ignoreCase = true) -> "电视拒绝执行安装"
        else -> "电视未能完成安装"
    }
}
