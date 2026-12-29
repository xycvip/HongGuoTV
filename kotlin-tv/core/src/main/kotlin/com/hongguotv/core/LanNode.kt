// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 局域网双向长连接节点：一端监听、一端主动连入，建连后双向收发 JSON 消息与文件块。
 *
 * 连接策略（避免双端同时互连产生重复会话）：
 * - 两端都开 [ServerSocket]（端口写在发现广播里），但固定由 [LanProtocol.Role.PHONE]
 *   主动连 [LanProtocol.Role.TV]；TV 永远只接受入站连接，消息通过同一条连接双向流动。
 * - 握手（双向认证）：
 *   首次配对走 SPAKE2：手机发 HELLO（仅含设备信息与掩盖公钥 XA，绝不含配对码），
 *   电视用当前 6 位码回 HELLO_CHALLENGE（含 YB 与 HMAC 证明），手机校验后发
 *   HELLO_AUTH 证明双方持有同一码；电视再用 SPAKE2 派生密钥加密下发 32 字节
 *   长期共享密钥 [secret]。监听者既看不到配对码，也无法离线字典破解。
 *   免密重连手机发 HMAC([secret], nonceC)，电视校验持有同一密钥后才回加密 HELLO_ACK
 *   （含自身 HMAC 证明），手机同样校验回执。角色也严格校验（电视只收手机入站）。
 * - 会话帧：握手后所有 JSON 与文件块均以 AES-256-GCM 加密，AAD 绑定帧类型，
 *   每方向独立密钥与递增 nonce 防重放；加密与落盘写同一个串行任务，计数顺序即发送顺序。
 * - 心跳：周期 PING/PONG，超时自动断开，手机侧按退避重连。
 *
 * 仅接受 IPv4 站点本地地址（测试可开 allowLoopback），不建立任何公网连接。
 */
class LanNode(
    private val address: Inet4Address,
    private val self: LanProtocol.Device,
    private val role: LanProtocol.Role,
    private val onMessage: (LanProtocol.Type, JSONObject, LanProtocol.Device) -> Unit,
    private val onPeersChanged: (List<LanProtocol.Device>) -> Unit = {},
    private val onPairResult: (Boolean, LanProtocol.Device?, String) -> Unit = { _, _, _ -> },
    private val onFileChunk: (LanProtocol.FileChunk, LanProtocol.Device) -> Unit = { _, _ -> },
    private val onStateChanged: (Boolean, LanProtocol.Device?) -> Unit = { _, _ -> },
    private val allowLoopback: Boolean = false,
    @Deprecated("仅凭 deviceId 不可信，改用 trustedTokens；保留参数仅为兼容旧调用")
    private val trustedDeviceIds: Set<String> = emptySet(),
    private val port: Int = LanProtocol.DEFAULT_TCP_PORT,
    /** 手机端按目标电视持有的长期共享密钥 secret（32B hex）；电视端留空。 */
    private var selfToken: String = "",
    /** 电视端已配对设备的长期共享密钥（deviceId → secret），免码重连时以 HMAC 校验。 */
    private val trustedTokens: Map<String, String> = emptyMap(),
    /** 电视端首次配对成功时回调（deviceId → secret），由上层持久化。 */
    private val onPairBound: (String, String) -> Unit = { _, _ -> },
    /** 手机端免密重连被电视拒绝（电视已移除信任/凭证失效）时回调，用于清掉本地过期的「已信任」记录。 */
    private val onTrustRevoked: (LanProtocol.Device) -> Unit = {},
    /** 手机主动连电视前把 TCP socket 绑定到物理 Wi-Fi 网络（绕开 VPN TUN）；抛异常则放弃本次连接。 */
    private val connectSocketBinder: ((Socket, Inet4Address) -> Unit)? = null,
) : Closeable {
    private val stopped = AtomicBoolean(false)
    private val peers = ConcurrentHashMap<String, Session>()
    /** 运行时首次配对绑定/更新的共享密钥（deviceId → secret），无需重启即可免码重连。 */
    private val runtimeTrustedTokens = ConcurrentHashMap<String, String>()
    /** 已由用户移除信任的设备 id：即使初始 trustedTokens 快照里仍有，也必须拒绝免码重连。 */
    private val revokedTrustedIds = ConcurrentHashMap.newKeySet<String>()
    private val listener: ServerSocket
    /** 当前有效的 6 位配对码（电视端生成并在界面展示；手机端为空）。 */
    @Volatile private var currentPin: String? = null
    @Volatile private var pinExpiresAt = 0L
    /** 单个配对码允许的在线失败校验次数，防在线暴力猜码。 */
    private val pinFailures = AtomicInteger(0)
    private val seq = AtomicLong(0L)
    private val acceptThread: Thread
    private val tickThread: Thread
    /**
     * 统一写线程：Android 禁止主线程做网络 IO（BlockGuard 抛 NetworkOnMainThreadException）。
     * 状态回调/播控/同步都在主线程触发，直接写 socket 会抛异常并被 send 当作网络错误关掉会话，
     * 表现为刚提示「已连接」就秒断。所有帧的加密与写 socket 投递到本线程串行执行，
     * 保证 nonce 计数器顺序与实际发送顺序严格一致；任务队列有界并受字节额度约束。
     */
    private val writeQueueLock = ReentrantLock()
    private val writeQueueCondition = writeQueueLock.newCondition()
    /** 已入队但尚未写完的控制消息字节数（控制消息独占预留额度，避免被文件数据挤占）。 */
    private var queuedControlBytes = 0
    /** 已入队但尚未写完的文件数据字节数。 */
    private var queuedFileBytes = 0
    private val writer = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue<Runnable>(MAX_WRITE_TASKS),
        { r -> Thread(r, "hongguotv-lan-write").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    )

    /**
     * 入站握手线程池：无等待队列，达到并发上限立即拒绝并关连接，避免大量连接耗尽线程与内存。
     * 来源 IP 频率窗口按单调时钟计数，防止单设备反复发起连接占满握手槽位。
     */
    private val handshakePool = ThreadPoolExecutor(
        0, MAX_CONCURRENT_HANDSHAKES, 30L, TimeUnit.SECONDS,
        java.util.concurrent.SynchronousQueue(),
        { r -> Thread(r, "hongguotv-lan-handshake").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    )
    /** 握手频率表的所有读写统一由本锁保护，禁止不同锁保护同一 HashMap。 */
    private val handshakeRateLock = Any()
    private val handshakeRate = HashMap<String, LongArray>()
    /**
     * 主表被已满额来源占满时的有界溢出准入表（ip → 首次准入的单调毫秒）。
     * 不为新来源腾出主表槽位，因此绝不会重置活跃攻击 IP 的限流计数；
     * 同时保证正常设备在极端占表情况下仍可在窗口内完成一次握手与配对。
     */
    private val handshakeOverflow = HashMap<String, Long>()

    /** 单调时钟毫秒，仅用于握手频率窗口与背压计时，不参与任何协议判定。 */
    private fun monotonicMs(): Long = System.nanoTime() / 1_000_000L

    /**
     * 单个来源 IP 在频率窗口内允许的握手尝试次数；超限的新连接直接关闭。
     * 容量满时先淘汰过期记录，再淘汰最久未使用且未达上限的记录；
     * 若主表全部是已满额活跃来源，则走独立的有界溢出准入，绝不 clear 整表或重置攻击来源计数。
     */
    internal fun allowHandshakeFrom(ip: String, now: Long): Boolean = synchronized(handshakeRateLock) {
        handshakeRate.entries.removeAll { now - it.value[1] > HANDSHAKE_RATE_WINDOW_MS }
        handshakeOverflow.entries.removeAll { now - it.value > HANDSHAKE_RATE_WINDOW_MS }
        val bucket = handshakeRate[ip]
        if (bucket == null) {
            if (ip in handshakeOverflow) return@synchronized true
            if (handshakeRate.size >= MAX_HANDSHAKE_RATE_IPS) {
                // 只淘汰窗口内最久未使用且计数未满的条目；满额活跃来源计数绝不重置。
                val victim = handshakeRate.entries
                    .filter { it.value[0] < MAX_HANDSHAKES_PER_IP_PER_WINDOW }
                    .minByOrNull { it.value[1] }
                if (victim != null) {
                    handshakeRate.remove(victim.key)
                } else {
                    // 主表全为已满额来源：通过有界溢出额度放行新来源一次，不删除任何主表条目。
                    if (handshakeOverflow.size >= MAX_HANDSHAKE_OVERFLOW_IPS) return@synchronized false
                    handshakeOverflow[ip] = now
                    return@synchronized true
                }
            }
            handshakeRate[ip] = longArrayOf(1L, now)
            return@synchronized true
        }
        if (bucket[0] >= MAX_HANDSHAKES_PER_IP_PER_WINDOW) return@synchronized false
        bucket[0] += 1
        bucket[1] = now
        return@synchronized true
    }

    /** 仅对已完成加密/配对认证的来源解除限流表占用；重连仍受单 IP 窗口次数约束。 */
    internal fun onSessionEstablished(ip: String) {
        if (ip.isBlank()) return
        synchronized(handshakeRateLock) {
            handshakeRate.remove(ip)
            handshakeOverflow.remove(ip)
        }
    }

    val tcpPort: Int get() = listener.localPort
    val connectedPeers: List<LanProtocol.Device> get() = peers.values.mapNotNull { it.peer }

    /**
     * PONG 超时可按前后台动态调整：前台保持 15s 快速发现真断联，
     * 手机切后台时放宽到 45s，避免短暂系统调度/网络抖动被误判为掉线。
     *
     * socket 读超时必须同步放宽：否则后台刚过 20s 没有帧到达，readFrame 就先抛
     * SocketTimeoutException 关掉会话，45s 的 PONG 容忍窗口根本起不到作用。
     */
    @Volatile private var pongTimeoutMs: Long = LanProtocol.PONG_TIMEOUT_MS
    fun setPongTimeoutMs(timeoutMs: Long) {
        pongTimeoutMs = timeoutMs.coerceAtLeast(LanProtocol.PONG_TIMEOUT_MS)
        val readTimeout = effectiveReadTimeoutMs()
        peers.values.forEach { session ->
            runCatching { session.socket.soTimeout = readTimeout }
        }
    }

    private fun effectiveReadTimeoutMs(): Int =
        (pongTimeoutMs + LanProtocol.PING_INTERVAL_MS).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    /** 供单测断言前后台切换时 socket 读超时随 PONG 超时同步调整。 */
    internal fun sessionSocketTimeouts(): List<Int> = peers.values.map { it.socket.soTimeout }

    init {
        require(LanProtocol.isLanAddress(address, allowLoopback)) { "局域网节点必须绑定局域网 IPv4" }
        // 通配监听：多网卡（Wi-Fi / 网线）时广播可能从任意网卡发出，手机会连广播包里的真实源 IP；
        // 只绑定 primaryLanAddress 会导致连到其它网卡 IP 时无人监听。来源地址仍由 acceptLoop 校验。
        listener = runCatching {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(port), 8)
                soTimeout = 400
            }
        }.recoverCatching { error ->
            if (error is java.net.BindException && port != 0) {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(0), 8)
                    soTimeout = 400
                }
            } else throw error
        }.getOrThrow()
        acceptThread = Thread({ acceptLoop() }, "hongguotv-lan-accept").apply { isDaemon = true; start() }
        tickThread = Thread({ tickLoop() }, "hongguotv-lan-tick").apply { isDaemon = true; start() }
    }

    /** 手机端按目标电视设置本次握手使用的共享密钥（每电视独立，删除信任后可单独失效）。 */
    fun setSelfToken(secret: String) {
        if (role == LanProtocol.Role.PHONE && secret.isNotBlank()) selfToken = secret
    }

    /** 配对成功后登记设备与共享密钥，使本次会话内掉线重连免码；无密钥不登记。 */
    fun trustDevice(id: String, secret: String = "") {
        if (id.isBlank() || secret.isBlank()) return
        revokedTrustedIds.remove(id)
        runtimeTrustedTokens[id] = secret
    }

    /** 移除某台设备的信任：运行时密钥与初始快照一并失效，下次连接必须重新配对。 */
    fun untrustDevice(id: String) {
        if (id.isBlank()) return
        revokedTrustedIds.add(id)
        runtimeTrustedTokens.remove(id)
    }

    /** 电视端生成并显示 6 位配对码；有效期内手机可用它完成首次配对。 */
    fun issuePin(digits: Int = 6): String {
        val random = SecureRandom()
        val pin = buildString { repeat(digits) { append(random.nextInt(10)) } }
        currentPin = pin
        pinExpiresAt = System.currentTimeMillis() + LanProtocol.PIN_TTL_MS
        pinFailures.set(0)
        return pin
    }

    fun clearPin() {
        currentPin = null
        pinExpiresAt = 0L
        pinFailures.set(0)
    }

    /** 配对码是否已失效（无码或超过有效期）。电视端据此自动换新码，避免手机输到过期码。 */
    fun pinExpired(): Boolean = currentPin == null || System.currentTimeMillis() >= pinExpiresAt

    /** 配对码剩余有效毫秒数（电视端用于展示倒计时）。 */
    fun pinRemainingMs(): Long = (pinExpiresAt - System.currentTimeMillis()).coerceAtLeast(0L)

    /** 手机主动连接电视；pin 非空走 SPAKE2 首次配对，已配对设备用共享密钥 secret 免密认证。 */
    fun connectTo(device: LanProtocol.Device, pin: String? = null, token: String? = null): Boolean {
        if (role != LanProtocol.Role.PHONE || device.role != LanProtocol.Role.TV) return false
        if (device.id == self.id || peers.containsKey(device.id)) return true
        return runCatching {
            // 建连前严格校验目标为站点本地 IPv4 字面量，绝不触发 DNS（防域名指向公网）。
            val target = LanProtocol.parseLanIpv4(device.address, allowLoopback) ?: return false
            val socket = Socket()
            try {
                socket.tcpNoDelay = true
                tuneSocketBuffers(socket)
                socket.soTimeout = LanProtocol.CONNECT_TIMEOUT_MS.toInt()
                connectSocketBinder?.invoke(socket, target)
                socket.connect(InetSocketAddress(target, device.tcpPort), LanProtocol.CONNECT_TIMEOUT_MS.toInt())
            } catch (e: Exception) {
                runCatching { socket.close() }
                throw e
            }
            if (!LanProtocol.isLanAddress(socket.inetAddress, allowLoopback)) {
                socket.close()
                return false
            }
            // 握手阶段覆盖 SPAKE2 大数运算与额外一轮往返；通过后切回长连接超时。
            socket.soTimeout = HANDSHAKE_TIMEOUT_MS.toInt()
            val input = socket.getInputStream()
            val out = socket.getOutputStream()
            val freshPair = !pin.isNullOrBlank()
            val secret = (token?.takeIf { it.isNotBlank() } ?: selfToken.takeIf { it.isNotBlank() })
                ?.takeIf { !freshPair }
            val nonceC = LanCrypto.randomHex(16)
            val spake = if (freshPair) LanSpake2(pin.orEmpty(), nonceC) else null
            val hello = JSONObject()
                .put("id", self.id).put("name", self.name).put("role", self.role.wire)
                .put("port", tcpPort).put("addr", address.hostAddress)
                .put("vcode", self.appVersionCode).put("ver", self.appVersionName)
                .put("nc", nonceC)
                .put("chunk", LanProtocol.MAX_CHUNK_DATA)
            if (freshPair) {
                // 首次配对仅交换 SPAKE2 掩盖公钥，绝不把配对码放进任何明文包。
                hello.put("pair", 1).put("xa", spake!!.publicHex)
            } else if (secret != null) {
                // HMAC 挑战应答：secret 与 token 都不明文上线，nonceC 保证每次挑战唯一。
                hello.put("authC", LanCrypto.hmacHex(secret, "hello-c|$nonceC|${self.id}"))
            }
            LanProtocol.sendPlainJson(out, LanProtocol.Type.HELLO, hello)
            var (flags, payload) = LanProtocol.readFrame(input)
            var baseFlags = flags and LanProtocol.FLAG_ENCRYPTED.inv()
            var encryptedAck = (flags and LanProtocol.FLAG_ENCRYPTED) != 0
            var ackKey: ByteArray? = null
            var ackAad = LanCrypto.ackAad(nonceC)
            var challengeNonceS = ""
            var peerChunkData = 0
            // 拒绝与 SPAKE2 挑战均为明文帧；只有 HELLO_ACK 为加密帧。
            while (baseFlags == LanProtocol.FLAG_JSON && !encryptedAck) {
                val (type, data) = LanProtocol.decodeEnvelope(payload) ?: run { socket.close(); return false }
                if (type == LanProtocol.Type.HELLO_REJECT) {
                    val reason = data.optString("reason").ifBlank { "电视拒绝了配对" }
                    val staleTrust = !freshPair
                    socket.close()
                    if (staleTrust) {
                        // 这次是拿旧凭证免密重连被拒：电视已不再信任本机（移除信任/重装），
                        // 通知上层清掉本地过期的「已信任」记录，下次直接走配对码。
                        runCatching { onTrustRevoked(device) }
                    }
                    onPairResult(
                        false,
                        device,
                        if (staleTrust) "电视已移除本机信任，请在电视上重新获取配对码" else reason,
                    )
                    return false
                }
                if (type != LanProtocol.Type.HELLO_CHALLENGE || spake == null) {
                    socket.close()
                    onPairResult(false, device, "电视身份校验失败：未返回加密握手回执")
                    return false
                }
                peerChunkData = data.optInt("chunk", peerChunkData)
                val nonceS = data.optString("ns")
                val tvId = data.optString("id").ifBlank { device.id }
                val sk = runCatching {
                    if (nonceS.length == 32) spake.clientKey(data.optString("yb"), nonceS, self.id, tvId) else null
                }.getOrNull()
                val expectedProof = sk?.let { LanCrypto.hmacHex(it, "spake2-s-challenge|$nonceC|$nonceS") }
                if (expectedProof == null || !LanCrypto.constantTimeEquals(expectedProof, data.optString("proofS"))) {
                    socket.close()
                    onPairResult(false, device, "配对码不正确或已过期，请在电视上重新获取")
                    return false
                }
                LanProtocol.sendPlainJson(
                    out, LanProtocol.Type.HELLO_AUTH,
                    JSONObject().put("authC", LanCrypto.hmacHex(sk, "spake2-c-auth|$nonceC|$nonceS")),
                )
                val next = LanProtocol.readFrame(input)
                flags = next.first
                payload = next.second
                baseFlags = flags and LanProtocol.FLAG_ENCRYPTED.inv()
                encryptedAck = (flags and LanProtocol.FLAG_ENCRYPTED) != 0
                ackKey = LanCrypto.hmac(sk, "spake2-ack-key")
                ackAad = LanCrypto.ackAad("$nonceC|$nonceS")
                challengeNonceS = nonceS
                if (encryptedAck) break
                // 否则继续读取并处理 HELLO_REJECT。
            }
            if (baseFlags != LanProtocol.FLAG_JSON || !encryptedAck) {
                socket.close()
                onPairResult(false, device, "电视身份校验失败：未返回加密握手回执")
                return false
            }
            // 首次用 SPAKE2 派生密钥解密下发长期共享密钥；免密重连直接用已保存的 secret 验明电视身份。
            val finalAckKey = ackKey ?: (LanCrypto.unhex(secret.orEmpty()) ?: run { socket.close(); return false })
            val ackBytes = LanCrypto.open(finalAckKey, payload, ackAad)
            val (ackType, data) = LanProtocol.decodeEnvelope(ackBytes) ?: run { socket.close(); return false }
            if (ackType != LanProtocol.Type.HELLO_ACK) {
                val reason = data.optString("reason").ifBlank { "电视拒绝了配对" }
                socket.close()
                onPairResult(false, device, reason)
                return false
            }
            val agreedSecret = if (secret != null) secret else data.optString("secret")
            val nonceS = challengeNonceS.ifBlank { data.optString("ns") }
            val authS = data.optString("authS")
            if (agreedSecret.isBlank() || nonceS.length != 32 ||
                !LanCrypto.constantTimeEquals(LanCrypto.hmacHex(agreedSecret, "hello-s|$nonceC|$nonceS"), authS)
            ) {
                socket.close()
                onPairResult(false, device, "电视身份校验失败：回执签名不匹配")
                return false
            }
            socket.soTimeout = effectiveReadTimeoutMs()
            val peer = LanProtocol.Device(
                id = data.optString("id").ifBlank { device.id },
                name = data.optString("name").ifBlank { device.name },
                role = LanProtocol.Role.TV,
                tcpPort = data.optInt("port", device.tcpPort),
                address = device.address,
                lastSeenMs = System.currentTimeMillis(),
                appVersionCode = data.optLong("vcode").takeIf { it > 0L } ?: device.appVersionCode,
                appVersionName = data.optString("ver").ifBlank { device.appVersionName },
            )
            val (c2s, s2c) = LanCrypto.deriveSessionKeys(agreedSecret, nonceC, nonceS)
            val session = Session(socket, peer)
            session.peerMaxChunkData = normalizePeerChunk(data.optInt("chunk", peerChunkData))
            session.cipher = LanFrameCipher(
                sendKey = c2s, recvKey = s2c,
                sendPrefix = LanCrypto.unhex(nonceC)!!.copyOf(4),
                recvPrefix = LanCrypto.unhex(nonceS)!!.copyOf(4),
            )
            peers[peer.id] = session
            onPairResult(true, peer, agreedSecret)
            onPeersChanged(connectedPeers)
            onStateChanged(true, peer)
            startPeerReadLoop(session)
            true
        }.getOrElse {
            onPairResult(false, device, it.message ?: "无法连接电视")
            false
        }
    }

    /** 对端会话是否已完成加密握手且仍存活，可用于避免连接瞬间误判「发送失败」。 */
    fun hasReadyPeer(peerId: String): Boolean = peers[peerId]?.isReady == true

    /** 向指定对端发送 JSON 控制消息。 */
    fun send(peerId: String, type: LanProtocol.Type, data: JSONObject = JSONObject()): Boolean =
        peers[peerId]?.send(type, data) ?: false

    /** 向所有已连接对端广播 JSON 消息。 */
    fun broadcast(type: LanProtocol.Type, data: JSONObject = JSONObject()) {
        peers.values.forEach { it.send(type, data) }
    }

    /** 发送文件块（离线片源互传）。 */
    fun sendChunk(peerId: String, chunk: LanProtocol.FileChunk): Boolean =
        peers[peerId]?.sendChunk(chunk) ?: false

    /** 对端握手声明可接收的单块数据上限（未声明时按旧版 64KB 兼容）。 */
    fun maxChunkData(peerId: String): Int =
        peers[peerId]?.peerMaxChunkData ?: LanProtocol.LEGACY_CHUNK_DATA

    private fun normalizePeerChunk(value: Int): Int =
        if (value <= 0) LanProtocol.LEGACY_CHUNK_DATA
        else value.coerceIn(LanProtocol.LEGACY_CHUNK_DATA, LanProtocol.MAX_CHUNK_DATA)

    /** 尽量放大 TCP 收发缓冲，减少大文件传输时 socket 缓冲反复阻塞写线程。 */
    private fun tuneSocketBuffers(socket: Socket) {
        runCatching { socket.sendBufferSize = maxOf(socket.sendBufferSize, 256 * 1024) }
        runCatching { socket.receiveBufferSize = maxOf(socket.receiveBufferSize, 256 * 1024) }
    }

    fun disconnect(peerId: String) {
        peers.remove(peerId)?.close()
        onPeersChanged(connectedPeers)
        onStateChanged(false, null)
    }

    override fun close() {
        stopped.set(true)
        writeQueueLock.withLock { writeQueueCondition.signalAll() }
        // shutdownNow 返回的未执行任务必须逐一归还队列字节额度，否则关闭后等待者可能永久挂起。
        runCatching { writer.shutdownNow() }.getOrDefault(emptyList<Runnable>()).forEach { (it as? WriteJob)?.release() }
        runCatching { handshakePool.shutdownNow() }.getOrDefault(emptyList()).forEach { (it as? HandshakeJob)?.release() }
        runCatching { listener.close() }
        peers.values.forEach { it.close() }
        peers.clear()
        synchronized(handshakeRateLock) {
            handshakeRate.clear()
            handshakeOverflow.clear()
        }
        if (Thread.currentThread() != acceptThread) runCatching { acceptThread.join(500L) }
        if (Thread.currentThread() != tickThread) runCatching { tickThread.join(500L) }
    }

    /**
     * 单条写任务的字节额度：以可靠的一次性状态保证「预留后无论提交失败、中断、
     * 任务取消、Socket 断开、发送异常还是 LanNode 关闭」都只归还一次。
     */
    private inner class WriteQuota(val control: Boolean, val size: Int) {
        private val released = AtomicBoolean(false)
        fun release() {
            if (released.compareAndSet(false, true)) {
                writeQueueLock.withLock {
                    if (control) queuedControlBytes -= size else queuedFileBytes -= size
                    writeQueueCondition.signalAll()
                }
            }
        }
    }

    /** 单条写任务：无论执行成功、失败还是被 shutdownNow 取消，都保证归还字节额度。 */
    private inner class WriteJob(
        private val quota: WriteQuota,
        val onFailure: () -> Unit,
        val block: () -> Unit,
    ) : Runnable {
        override fun run() {
            try {
                if (!stopped.get()) runCatching(block).onFailure { onFailure() }
            } finally {
                quota.release()
            }
        }

        fun release() = quota.release()
    }

    /**
     * 有界写队列投递：控制消息有独立预留额度且不阻塞（避免主线程 ANR）；
     * 文件数据受总字节与文件字节双重上限约束，队列满时等待发送能力恢复而不是静默丢包。
     * 任何等待点被中断时归还已预留但尚未提交任务的额度，并恢复线程中断标志。
     */
    internal fun enqueueWrite(
        control: Boolean,
        bytes: Int,
        onFailure: () -> Unit,
        block: () -> Unit,
    ): Boolean {
        if (stopped.get()) return false
        val size = bytes.coerceAtLeast(1)
        val quota = WriteQuota(control, size)
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WRITE_BACKPRESSURE_WAIT_MS)
        var acquired = false
        var submitted = false
        try {
            writeQueueLock.withLock {
                while (!stopped.get()) {
                    val total = queuedControlBytes + queuedFileBytes
                    val accepted = if (control) {
                        total + size <= MAX_WRITE_QUEUE_BYTES && queuedControlBytes + size <= MAX_CONTROL_QUEUE_BYTES
                    } else {
                        total + size <= MAX_WRITE_QUEUE_BYTES && queuedFileBytes + size <= MAX_FILE_QUEUE_BYTES
                    }
                    if (accepted) {
                        if (control) queuedControlBytes += size else queuedFileBytes += size
                        acquired = true
                        break
                    }
                    if (control) break
                    val remain = deadlineNs - System.nanoTime()
                    if (remain <= 0L) break
                    writeQueueCondition.awaitNanos(remain)
                }
            }
            if (!acquired) return false
            val job = WriteJob(quota, onFailure, block)
            // ArrayBlockingQueue 满时按有界时间等待队列腾出空位，不直接丢弃控制帧或文件分片；
            // 控制帧只作极短等待，避免主线程被突发大文件队列拖住。
            val submitDeadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(
                if (control) CONTROL_TASK_WAIT_MS else WRITE_BACKPRESSURE_WAIT_MS,
            )
            while (true) {
                try {
                    writer.execute(job)
                    submitted = true
                    return true
                } catch (_: RejectedExecutionException) {
                    if (stopped.get()) {
                        quota.release()
                        return false
                    }
                    val remain = submitDeadlineNs - System.nanoTime()
                    if (remain <= 0L) {
                        quota.release()
                        return false
                    }
                    writeQueueLock.withLock {
                        writeQueueCondition.awaitNanos(minOf(TimeUnit.MILLISECONDS.toNanos(20L), remain))
                    }
                }
            }
        } catch (e: InterruptedException) {
            // 额度已预留但任务尚未交给写线程：必须归还，否则后续发送会被残留额度永久背压。
            if (acquired && !submitted) quota.release()
            Thread.currentThread().interrupt()
            return false
        }
    }

    /** 入站握手任务：完成后移交给 readLoop，拒绝或关闭时释放 socket。 */
    private inner class HandshakeJob(val session: Session) : Runnable {
        private val released = AtomicBoolean(false)
        override fun run() {
            if (stopped.get()) {
                release()
                return
            }
            try {
                if (handshake(session)) {
                    val peer = session.peer ?: return
                    session.socket.soTimeout = effectiveReadTimeoutMs()
                    val existing = peers.put(peer.id, session)
                    existing?.close()
                    onPeersChanged(connectedPeers)
                    onStateChanged(true, peer)
                    startPeerReadLoop(session)
                    released.set(true)
                }
            } catch (_: Exception) {
                // 握手异常由下面统一关闭 socket。
            } finally {
                release()
            }
        }

        fun release() {
            if (released.compareAndSet(false, true)) session.close()
        }
    }

    private fun acceptLoop() {
        try {
            while (!stopped.get()) {
                val socket = try { listener.accept() } catch (_: SocketTimeoutException) { continue } catch (_: Exception) { break }
                if (!LanProtocol.isLanAddress(socket.inetAddress, allowLoopback)) {
                    socket.close()
                    continue
                }
                val ip = socket.inetAddress.hostAddress.orEmpty()
                if (!allowHandshakeFrom(ip, monotonicMs())) {
                    // 单来源连接过于频繁：立即关闭，避免占满握手槽位。
                    socket.close()
                    continue
                }
                socket.tcpNoDelay = true
                tuneSocketBuffers(socket)
                // 握手阶段使用短超时，防止慢速/半开连接长期占据线程池；建立会话后恢复长连接读超时。
                socket.soTimeout = HANDSHAKE_TIMEOUT_MS.toInt()
                val session = Session(socket, null)
                try {
                    // 线程池无等待队列：达到并发上限立即拒绝并关闭该连接，不阻塞 acceptLoop。
                    handshakePool.execute(HandshakeJob(session))
                } catch (_: RejectedExecutionException) {
                    session.close()
                }
            }
        } catch (_: Exception) {
            // 关闭监听 socket 时正常退出。
        }
    }

    private fun rejectHandshake(
        session: Session,
        peer: LanProtocol.Device,
        reason: String,
        untrusted: Boolean = false,
    ) {
        runCatching {
            val payload = JSONObject().put("reason", reason)
            if (untrusted) payload.put("untrusted", true)
            LanProtocol.sendPlainJson(session.output, LanProtocol.Type.HELLO_REJECT, payload)
        }
        onPairResult(false, peer, reason)
    }

    /** 电视端校验入站 HELLO；双向认证通过并回加密 HELLO_ACK 后返回 true。 */
    private fun handshake(session: Session): Boolean {
        return try {
            val (flags, payload) = LanProtocol.readFrame(session.input)
            if (flags != LanProtocol.FLAG_JSON) return false
            val (type, data) = LanProtocol.decodeEnvelope(payload) ?: return false
            if (type != LanProtocol.Type.HELLO) return false
            val id = data.optString("id").takeIf { it.isNotBlank() } ?: return false
            val remoteRole = LanProtocol.Role.from(data.optString("role")) ?: return false
            // 角色严格校验：电视只接受手机入站，手机只接受电视应答，杜绝角色混淆。
            if (remoteRole == role) return false
            if (role == LanProtocol.Role.TV && remoteRole != LanProtocol.Role.PHONE) return false
            if (role == LanProtocol.Role.PHONE && remoteRole != LanProtocol.Role.TV) return false
            val remotePort = data.optInt("port")
            if (remotePort <= 0 || remotePort > 65535) return false
            val nonceC = data.optString("nc")
            if (nonceC.length != 32) return false
            val peer = LanProtocol.Device(
                id = id,
                name = LanProtocol.safeText(data.optString("name"), 40).ifBlank { "红果手机" },
                role = remoteRole,
                tcpPort = remotePort,
                address = data.optString("addr").ifBlank { session.socket.inetAddress.hostAddress },
                lastSeenMs = System.currentTimeMillis(),
                appVersionCode = data.optLong("vcode"),
                appVersionName = LanProtocol.safeText(data.optString("ver"), 32),
            )
            val freshPair = data.optInt("pair") == 1
            session.peerMaxChunkData = normalizePeerChunk(data.optInt("chunk", 0))
            // 免密重连：手机必须证明持有该 id 绑定的长期共享密钥（HMAC 挑战应答），
            // 仅凭可伪造的 deviceId 或明文 token 一律拒绝。
            val boundSecret = if (id in revokedTrustedIds) null else
                (runtimeTrustedTokens[id] ?: trustedTokens[id])
            val expectedAuthC = boundSecret?.takeIf { it.isNotBlank() }
                ?.let { LanCrypto.hmacHex(it, "hello-c|$nonceC|$id") }
            val tokenOk = !freshPair && expectedAuthC != null &&
                LanCrypto.constantTimeEquals(expectedAuthC, data.optString("authC"))
            val secret: String
            val ackKey: ByteArray
            val ackAad: ByteArray
            var nonceS = ""
            if (freshPair) {
                // 首次配对：SPAKE2 挑战应答，配对码只参与本地运算，绝不上线。
                val pin = currentPin.takeIf { System.currentTimeMillis() < pinExpiresAt }
                if (pin == null) {
                    val reason = "配对码不正确或已过期，请在电视上重新获取"
                    rejectHandshake(session, peer, reason)
                    return false
                }
                nonceS = LanCrypto.randomHex(16)
                val (yb, sk) = runCatching {
                    LanSpake2.server(pin, nonceC, data.optString("xa"), nonceS, id, self.id)
                }.getOrNull() ?: run {
                    rejectHandshake(session, peer, "配对请求无效")
                    return false
                }
                LanProtocol.sendPlainJson(
                    session.output, LanProtocol.Type.HELLO_CHALLENGE,
                    JSONObject()
                        .put("id", self.id).put("name", self.name).put("role", self.role.wire)
                        .put("port", tcpPort).put("addr", address.hostAddress)
                        .put("vcode", self.appVersionCode).put("ver", self.appVersionName)
                        .put("chunk", LanProtocol.MAX_CHUNK_DATA)
                        .put("ns", nonceS).put("yb", yb)
                        .put("proofS", LanCrypto.hmacHex(sk, "spake2-s-challenge|$nonceC|$nonceS")),
                )
                val (authFlags, authPayload) = LanProtocol.readFrame(session.input)
                if (authFlags != LanProtocol.FLAG_JSON) return false
                val (authType, authData) = LanProtocol.decodeEnvelope(authPayload) ?: return false
                if (authType != LanProtocol.Type.HELLO_AUTH) return false
                val expectedAuth = LanCrypto.hmacHex(sk, "spake2-c-auth|$nonceC|$nonceS")
                if (!LanCrypto.constantTimeEquals(expectedAuth, authData.optString("authC"))) {
                    if (pinFailures.incrementAndGet() >= MAX_PIN_FAILURES) clearPin()
                    val reason = "配对码不正确或已过期，请在电视上重新获取"
                    rejectHandshake(session, peer, reason)
                    return false
                }
                secret = LanCrypto.randomHex(LanCrypto.KEY_BYTES)
                ackKey = LanCrypto.hmac(sk, "spake2-ack-key")
                ackAad = LanCrypto.ackAad("$nonceC|$nonceS")
            } else if (tokenOk) {
                nonceS = LanCrypto.randomHex(16)
                secret = boundSecret
                ackKey = LanCrypto.unhex(secret) ?: return false
                ackAad = LanCrypto.ackAad(nonceC)
            } else {
                // 免密重连被拒：电视这边已没有本机有效凭证（被移除信任/重装/换凭证）。
                val reason = if (boundSecret.isNullOrBlank()) "电视已移除本机信任，请重新输入电视上的配对码"
                else "设备身份校验失败，请在电视上重新获取配对码"
                rejectHandshake(session, peer, reason, untrusted = true)
                return false
            }
            session.peer = peer
            val ack = JSONObject()
                .put("id", self.id).put("name", self.name).put("role", self.role.wire)
                .put("port", tcpPort).put("addr", address.hostAddress)
                .put("vcode", self.appVersionCode).put("ver", self.appVersionName)
                .put("chunk", LanProtocol.MAX_CHUNK_DATA)
                .put("ns", nonceS)
                .put("authS", LanCrypto.hmacHex(secret, "hello-s|$nonceC|$nonceS"))
            // 首次配对先登记新密钥并通知上层持久化，再写回执：
            // 保证手机侧 connectTo 返回成功时电视端绑定已经就绪，避免并发读到旧的 boundSecret。
            if (freshPair) {
                runtimeTrustedTokens[id] = secret
                onPairBound(id, secret)
                clearPin()
            }
            // 首次配对用 SPAKE2 派生密钥加密下发长期共享密钥；免密重连用该 secret 加密回执。
            if (freshPair) ack.put("secret", secret)
            val sealed = LanCrypto.seal(
                ackKey, LanCrypto.ackNonce(nonceC),
                LanProtocol.envelope(LanProtocol.Type.HELLO_ACK, ack).toString().toByteArray(Charsets.UTF_8),
                ackAad,
            )
            LanProtocol.writeFrame(session.output, LanProtocol.FLAG_ENCRYPTED or LanProtocol.FLAG_JSON, sealed)
            val (c2s, s2c) = LanCrypto.deriveSessionKeys(secret, nonceC, nonceS)
            session.cipher = LanFrameCipher(
                sendKey = s2c, recvKey = c2s,
                sendPrefix = LanCrypto.unhex(nonceS)!!.copyOf(4),
                recvPrefix = LanCrypto.unhex(nonceC)!!.copyOf(4),
            )
            if (freshPair) onPairResult(true, peer, secret)
            onSessionEstablished(session.socket.inetAddress.hostAddress.orEmpty())
            true
        } catch (_: Exception) {
            false
        }
    }

    /** 已在握手阶段完成读第一条帧，这里从第二条帧继续读并负责超时清理。 */
    private fun startPeerReadLoop(session: Session) {
        Thread({
            session.readLoop()
            val peer = session.peer
            if (peer != null && peers.remove(peer.id, session)) {
                onPeersChanged(connectedPeers)
                onStateChanged(false, null)
            } else session.close()
        }, "hongguotv-lan-read").apply { isDaemon = true; start() }
    }

    private fun tickLoop() {
        while (!stopped.get()) {
            Thread.sleep(LanProtocol.PING_INTERVAL_MS)
            val now = System.currentTimeMillis()
            peers.values.forEach { session ->
                if (now - session.lastPongAt > pongTimeoutMs) {
                    session.close()
                    val peer = session.peer
                    if (peer != null && peers.remove(peer.id, session)) {
                        onPeersChanged(connectedPeers)
                        onStateChanged(false, null)
                    }
                } else {
                    session.send(LanProtocol.Type.PING, JSONObject().put("n", seq.incrementAndGet()))
                }
            }
        }
    }

    private inner class Session(val socket: Socket, var peer: LanProtocol.Device?) : Closeable {
        // 握手阶段已用 socket 原始流读过第一帧，这里必须用同一个原始流，不能套 buffered
        // （否则缓冲预读会把后续帧吞进缓冲区，readLoop 永远读不到）。
        val input = socket.getInputStream()
        val output = socket.getOutputStream()
        @Volatile var lastPongAt = System.currentTimeMillis()
        /** 对端握手声明可接收的单块上限；发送时按此切块，兼容旧版固定 64KB。 */
        @Volatile var peerMaxChunkData: Int = LanProtocol.LEGACY_CHUNK_DATA
        /** 握手完成后建立，负责本会话全部业务帧的 AES-256-GCM 加解密。 */
        @Volatile var cipher: LanFrameCipher? = null
        private val closed = AtomicBoolean(false)
        val isReady: Boolean get() = !closed.get() && cipher != null

        fun send(type: LanProtocol.Type, data: JSONObject): Boolean {
            if (closed.get() || cipher == null) return false
            // 先编码再查上限：超限只丢弃这一条消息并返回 false，绝不关闭整条会话。
            // 之前 writeFrame 抛「帧过大」被 runCatching 当成网络异常直接 close()，
            // 连接成功后的首包同步一旦超单帧上限，就会把刚建立的连接瞬间掐断。
            val payload = runCatching {
                LanProtocol.envelope(type, data).toString().toByteArray(Charsets.UTF_8)
            }.getOrNull() ?: return false
            return enqueueFrame(LanProtocol.FLAG_JSON, payload)
        }

        fun sendChunk(chunk: LanProtocol.FileChunk): Boolean {
            if (closed.get() || cipher == null) return false
            if (chunk.data.size > peerMaxChunkData) return false
            val payload = runCatching {
                LanProtocol.chunkPayload(chunk.transferId, chunk.seq, chunk.data)
            }.getOrNull() ?: return false
            return enqueueFrame(LanProtocol.FLAG_FILE_CHUNK, payload)
        }

        /**
         * 加密与写 socket 必须在写线程内同一个任务里串行完成：
         * 否则多线程各自先取 nonce 序号再竞争入队，实际发出顺序可能与序号顺序相反，
         * 接收端会按重放/乱序帧直接掐断连接。
         */
        private fun enqueueFrame(baseFlags: Int, payload: ByteArray): Boolean {
            if (payload.isEmpty()) return false
            val limit = if (baseFlags == LanProtocol.FLAG_JSON) LanProtocol.MAX_JSON_BYTES else LanProtocol.MAX_CHUNK_BYTES
            if (payload.size > limit) return false
            // JSON 控制/心跳帧属于控制消息，走独立预留额度；文件块走文件额度并支持背压等待。
            return enqueueWrite(
                control = baseFlags == LanProtocol.FLAG_JSON,
                bytes = payload.size,
                onFailure = { close() },
            ) {
                val frameCipher = cipher ?: return@enqueueWrite
                val sealed = frameCipher.seal(baseFlags, payload)
                LanProtocol.writeFrame(output, LanProtocol.FLAG_ENCRYPTED or baseFlags, sealed)
            }
        }

        fun readLoop() {
            try {
                while (!stopped.get() && !closed.get()) {
                    val (flags, payload) = try {
                        LanProtocol.readFrame(input)
                    } catch (e: java.net.SocketTimeoutException) {
                        // 空闲读超时只代表这一轮没有帧到达，不能据此判掉线；
                        // 真断联统一由 tickLoop 按 pongTimeoutMs 裁决（前台 15s / 后台 45s）。
                        if (System.currentTimeMillis() - lastPongAt <= pongTimeoutMs) continue else break
                    }
                    val frameCipher = cipher ?: break
                    val baseFlags = flags and LanProtocol.FLAG_ENCRYPTED.inv()
                    if ((flags and LanProtocol.FLAG_ENCRYPTED) == 0) break
                    // GCM 验签失败 / 重放帧直接终止会话，绝不把未验真的 payload 交给业务层。
                    val plain = frameCipher.open(baseFlags, payload)
                    val current = peer ?: break
                    if (baseFlags == LanProtocol.FLAG_FILE_CHUNK) {
                        val chunk = LanProtocol.FileChunk.parse(plain)
                        if (chunk != null) runCatching { onFileChunk(chunk, current) }
                        continue
                    }
                    val (type, data) = LanProtocol.decodeEnvelope(plain) ?: continue
                    if (type == LanProtocol.Type.PING) {
                        send(LanProtocol.Type.PONG, JSONObject().put("n", data.optLong("n")))
                        continue
                    }
                    if (type == LanProtocol.Type.PONG) {
                        lastPongAt = System.currentTimeMillis()
                        continue
                    }
                    runCatching { onMessage(type, data, current) }
                }
            } catch (_: Exception) {
                // EOF / 连接重置 / 密文校验失败：由外层清理会话。
            } finally {
                close()
            }
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) runCatching { socket.close() }
        }
    }

    /** 供单测/诊断读取写队列当前占用：(控制字节, 文件字节, 排队任务数)。 */
    internal fun writeQueueStats(): Triple<Int, Int, Int> = writeQueueLock.withLock {
        Triple(queuedControlBytes, queuedFileBytes, writer.queue.size)
    }

    /** 供单测/诊断读取握手频率窗口状态：(活跃来源数, 正在执行的握手数)。 */
    internal fun handshakeStats(): Pair<Int, Int> = synchronized(handshakeRateLock) {
        handshakeRate.size to handshakePool.activeCount
    }

    /** 供单测/诊断读取指定来源 IP 的窗口内握手次数。 */
    internal fun handshakeAttemptsFrom(ip: String): Long = synchronized(handshakeRateLock) {
        handshakeRate[ip]?.get(0) ?: 0L
    }

    /** 供单测/诊断读取主表满载时的有界溢出准入来源数。 */
    internal fun handshakeOverflowCount(): Int = synchronized(handshakeRateLock) {
        handshakeOverflow.size
    }

    companion object {
        private const val MAX_PIN_FAILURES = 8
        /** 入站并发握手上限；无等待队列，超限立即拒绝并关闭连接。 */
        const val MAX_CONCURRENT_HANDSHAKES = 8
        /** 单条握手的读超时（毫秒），防止半开连接长期占用握手线程。 */
        const val HANDSHAKE_TIMEOUT_MS = 6_000L
        /** 单个来源 IP 在频率窗口内允许的握手尝试次数。 */
        const val MAX_HANDSHAKES_PER_IP_PER_WINDOW = 12
        const val HANDSHAKE_RATE_WINDOW_MS = 10_000L
        /** 握手频率表最多保留的来源 IP 数量，超出时按过期/LRU 淘汰。 */
        const val MAX_HANDSHAKE_RATE_IPS = 64
        /** 主表被满额活跃来源占满时，一个窗口内允许的有界溢出准入来源数。 */
        const val MAX_HANDSHAKE_OVERFLOW_IPS = 16
        /** 单写线程的有界任务队列长度。 */
        const val MAX_WRITE_TASKS = 64
        /** 待发送队列的总字节上限（防止大文件分片无限堆积 ByteArray）。 */
        const val MAX_WRITE_QUEUE_BYTES = 4 * 1024 * 1024
        /** 控制消息预留字节额度：文件数据无法吃满，保证心跳/控制消息始终可入队。 */
        const val MAX_CONTROL_QUEUE_BYTES = 1024 * 1024
        /** 文件数据可占用的最大排队字节数，超出后由发送线程背压等待。 */
        const val MAX_FILE_QUEUE_BYTES = 2 * 1024 * 1024
        /** 控制帧遇到写队列短时满时的最大等待；避免主线程长时间阻塞。 */
        const val CONTROL_TASK_WAIT_MS = 400L
        /** 文件分片等待发送能力恢复的最长时间；超时视为明确发送失败，不静默丢包。 */
        const val WRITE_BACKPRESSURE_WAIT_MS = 5_000L
    }
}
