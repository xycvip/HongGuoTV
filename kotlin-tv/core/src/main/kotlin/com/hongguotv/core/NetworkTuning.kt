// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * DNS 服务商。国内三条线路都带两台服务器，前一台超时自动换下一台；
 * 「系统」不接管解析，完全交给 Android 的 netd。
 */
enum class DnsProvider(
    val key: String,
    val label: String,
    val hint: String,
    val servers: List<String>,
) {
    SYSTEM("system", "系统", "跟随系统", emptyList()),
    TENCENT("tencent", "腾讯 DNS", "国内最快", listOf("119.29.29.29", "182.254.116.116")),
    ALI("ali", "阿里 DNS", "国内多线", listOf("223.5.5.5", "223.6.6.6")),
    GOOGLE("google", "谷歌 DNS", "海外线路", listOf("8.8.8.8", "8.8.4.4")),
    CUSTOM("custom", "自定义", "手动填写", emptyList());

    companion object {
        fun of(key: String?): DnsProvider = entries.firstOrNull { it.key == key } ?: TENCENT
    }
}

/**
 * 全局 DNS 配置。设置页改完立即生效：OkHttp 的 dns 回调每次都读这里，
 * 不需要重建 OkHttpClient（重建会丢掉已建立的连接池）。
 */
object DnsSettings {
    private val IPV4 = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")

    @Volatile
    private var provider: DnsProvider = DnsProvider.TENCENT

    @Volatile
    private var custom: List<String> = emptyList()

    fun provider(): DnsProvider = provider

    fun customText(): String = custom.joinToString(", ")

    /** 应用设置；非法 IP 会被丢弃，返回被丢弃的条目数供界面提示。 */
    fun update(providerKey: String?, customText: String?): Int {
        val next = DnsProvider.of(providerKey)
        val parsed = parseServers(customText)
        val rawCount = (customText ?: "").split(',', '，', ';', '；', ' ', '\n')
            .map { it.trim() }
            .count { it.isNotEmpty() }
        provider = next
        custom = parsed
        NetworkTuning.clearDnsCache()
        return (rawCount - parsed.size).coerceAtLeast(0)
    }

    /** 当前生效的服务器列表；空 = 交给系统。 */
    fun activeServers(): List<String> = when (provider) {
        DnsProvider.SYSTEM -> emptyList()
        DnsProvider.CUSTOM -> custom
        else -> provider.servers
    }

    fun activeLabel(): String = when (provider) {
        DnsProvider.SYSTEM -> "系统"
        DnsProvider.CUSTOM -> if (custom.isEmpty()) "自定义（未填写）" else "自定义 · ${custom.joinToString(" / ")}"
        else -> "${provider.label} · ${provider.servers.first()}"
    }

    fun describe(): String = when (provider) {
        DnsProvider.SYSTEM -> "由系统网络解析"
        DnsProvider.CUSTOM -> if (custom.isEmpty()) "未填写服务器，暂用系统解析" else custom.joinToString(", ")
        else -> provider.servers.joinToString(", ")
    }

    fun parseServers(text: String?): List<String> =
        (text ?: "").split(',', '，', ';', '；', ' ', '\n')
            .map { it.trim() }
            .filter { isIpv4(it) }
            .distinct()

    fun isIpv4(value: String): Boolean {
        if (!IPV4.matches(value)) return false
        return value.split('.').all { it.toIntOrNull()?.let { octet -> octet in 0..255 } == true }
    }
}

/**
 * 带 TTL 缓存的 DNS 解析器。
 *
 * OkHttp 的 Dns 是同步接口（调用发生在 OkHttp 自己的 IO 线程），这里直接发一条
 * UDP A 查询，不走系统的 getaddrinfo——后者在部分电视盒子上会因为 IPv6 回退
 * 多等 2~4 秒，是「首页/搜索偶尔要转很久」的常见原因。
 *
 * 公共 DNS 不可达时（企业网只放行系统 DNS）自动回退 Dns.SYSTEM，不会把网络打死。
 */
class SmartDns : Dns {
    private class CacheEntry(val addresses: List<InetAddress>, val expireAt: Long)

    private val cache = ConcurrentHashMap<String, CacheEntry>()
    /** 每个域名一把锁：不同域名的解析互不排队（启动预热与用户搜索会同时发生）。 */
    private val locks = ConcurrentHashMap<String, Any>()

    override fun lookup(hostname: String): List<InetAddress> {
        val servers = DnsSettings.activeServers()
        if (servers.isEmpty()) return Dns.SYSTEM.lookup(hostname)
        // IP 字面量没有解析的必要，也避免把 "1.2.3.4" 当成域名发查询。
        if (DnsSettings.isIpv4(hostname)) return Dns.SYSTEM.lookup(hostname)

        cache[hostname]?.let { entry ->
            if (entry.expireAt > System.currentTimeMillis()) return entry.addresses
        }
        val hostLock = locks.getOrPut(hostname) { Any() }
        synchronized(hostLock) {
            val now = System.currentTimeMillis()
            cache[hostname]?.let { entry ->
                if (entry.expireAt > now) return entry.addresses
            }
            // 两台服务器并行问，谁先给出结果用谁的：单台被网络策略挡住时不会白等一轮。
            val addresses = queryAny(hostname, servers)
            if (addresses.isNotEmpty()) {
                cache[hostname] = CacheEntry(addresses, now + CACHE_TTL_MS)
                return addresses
            }
        }
        return Dns.SYSTEM.lookup(hostname)
    }

    fun clear() = cache.clear()

    private fun queryAny(host: String, servers: List<String>): List<InetAddress> {
        val tasks = servers.map { server ->
            java.util.concurrent.Callable { queryA(host, server, QUERY_TIMEOUT_MS) }
        }
        if (tasks.isEmpty()) return emptyList()
        return runCatching {
            resolver.invokeAny(tasks, QUERY_TIMEOUT_MS + 300L, TimeUnit.MILLISECONDS)
        }.getOrNull().orEmpty()
    }

    private fun queryA(host: String, server: String, timeoutMs: Int): List<InetAddress> {
        val transactionId = secureRandom.nextInt(0x10000)
        val query = buildQuery(host, transactionId)
        DatagramSocket().use { socket ->
            socket.soTimeout = timeoutMs
            val target = InetAddress.getByName(server)
            socket.send(DatagramPacket(query, query.size, InetSocketAddress(target, 53)))
            val buffer = ByteArray(1_500)
            val packet = DatagramPacket(buffer, buffer.size)
            socket.receive(packet)
            // A UDP answer is accepted only from the resolver we queried. The transaction
            // ID check below also prevents unrelated/spoofed datagrams poisoning this cache.
            if (packet.address != target || packet.port != 53) return emptyList()
            return parseAnswers(host, buffer, packet.length, transactionId)
        }
    }

    private fun buildQuery(host: String, transactionId: Int): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { data ->
            data.writeShort(transactionId)
            data.writeShort(0x0100) // RD：期望递归
            data.writeShort(1)      // QDCOUNT
            data.writeShort(0)      // ANCOUNT
            data.writeShort(0)      // NSCOUNT
            data.writeShort(0)      // ARCOUNT
            host.trimEnd('.').split('.').forEach { label ->
                val bytes = label.toByteArray(Charsets.US_ASCII)
                data.writeByte(bytes.size)
                data.write(bytes)
            }
            data.writeByte(0)
            data.writeShort(1) // A
            data.writeShort(1) // IN
        }
        return out.toByteArray()
    }

    private fun parseAnswers(host: String, buffer: ByteArray, length: Int, expectedTransactionId: Int): List<InetAddress> {
        if (length < 12) return emptyList()
        val input = DataInputStream(ByteArrayInputStream(buffer, 0, length))
        if (input.readUnsignedShort() != expectedTransactionId) return emptyList()
        val flags = input.readUnsignedShort()
        if (flags and 0x8000 == 0) return emptyList() // not a response
        if (flags and 0x7800 != 0) return emptyList() // unexpected opcode
        if (flags and 0x0200 != 0) return emptyList() // truncated UDP response
        if (flags and 0x0040 != 0) return emptyList() // reserved Z bits must be zero
        if (flags and 0x000F != 0) return emptyList() // NXDOMAIN / SERVFAIL
        val questions = input.readUnsignedShort()
        val answers = input.readUnsignedShort()
        input.readUnsignedShort() // NSCOUNT
        input.readUnsignedShort() // ARCOUNT
        if (questions != 1 || answers > 64) return emptyList()
        if (!readQuestionName(input).equals(host.trimEnd('.'), ignoreCase = true)) return emptyList()
        if (input.readUnsignedShort() != 1) return emptyList() // A
        if (input.readUnsignedShort() != 1) return emptyList() // IN
        val result = ArrayList<InetAddress>(answers.coerceAtMost(8))
        repeat(answers) {
            skipName(input)
            val type = input.readUnsignedShort()
            val recordClass = input.readUnsignedShort()
            input.readInt()           // ttl
            val dataLength = input.readUnsignedShort()
            if (type == 1 && recordClass == 1 && dataLength == 4) {
                val ip = ByteArray(4)
                input.readFully(ip)
                result += InetAddress.getByAddress(host, ip)
            } else {
                input.skipBytes(dataLength)
            }
        }
        return result
    }

    private fun readQuestionName(input: DataInputStream): String {
        val labels = ArrayList<String>()
        var totalLength = 0
        while (true) {
            val length = input.readUnsignedByte()
            if (length == 0) break
            if (length and 0xC0 != 0 || length > 63) throw java.io.IOException("Invalid DNS question label")
            totalLength += length + 1
            if (totalLength > 255) throw java.io.IOException("DNS question name is too long")
            val label = ByteArray(length)
            input.readFully(label)
            labels += label.toString(Charsets.US_ASCII)
        }
        return labels.joinToString(".")
    }

    private fun skipName(input: DataInputStream) {
        while (true) {
            val length = input.readUnsignedByte()
            when {
                length == 0 -> return
                length and 0xC0 == 0xC0 -> {
                    input.readUnsignedByte() // 压缩指针的第二字节
                    return
                }
                else -> input.skipBytes(length)
            }
        }
    }

    companion object {
        private const val QUERY_TIMEOUT_MS = 800
        private const val CACHE_TTL_MS = 5 * 60 * 1000L
        private val secureRandom = SecureRandom()

        // Process-wide DNS workers are shared by every Activity/ViewModel. Let idle
        // workers time out instead of retaining four thread stacks for the whole process.
        private val resolver = java.util.concurrent.ThreadPoolExecutor(
            4,
            4,
            30,
            TimeUnit.SECONDS,
            java.util.concurrent.LinkedBlockingQueue(),
        ) { runnable ->
            Thread(runnable, "hongguo-dns").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY
            }
        }.apply { allowCoreThreadTimeOut(true) }
    }
}

/**
 * 全局网络参数。整个进程共用一套连接池，接口与播放地址共享 TCP/TLS 连接，
 * 避免每类请求各建一条长连接。
 */
object NetworkTuning {
    /** 数据接口的域名：启动后预热一次 DNS + TLS，首次搜索/联想/播放少一次握手。 */
    val API_HOSTS = listOf(
        "hongguoduanju.com",
        "api5-normal-sinfonlineb.fqnovel.com",
        "reading.snssdk.com",
        "api5-normal.fqnovel.com",
    )

    private val dns = SmartDns()
    // Keep one pool for the process. Creating a fresh ConnectionPool in client() silently
    // defeats connection reuse when repositories/ViewModels ask for their own OkHttpClient.
    private val sharedConnectionPool = ConnectionPool(12, 5, TimeUnit.MINUTES)

    fun client(): OkHttpClient = OkHttpClient.Builder()
        // 连接阶段超时压到 8 秒：坏线路尽快失败，交给上层换镜像/重试，而不是干等 15 秒。
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .connectionPool(sharedConnectionPool)
        .dns(dns)
        .retryOnConnectionFailure(true)
        .build()

    fun clearDnsCache() = dns.clear()

    /** 启动后预热接口域名：只做 DNS 解析，不额外打请求，也不会和首屏抢连接。 */
    fun warmDns() {
        API_HOSTS.forEach { host -> runCatching { dns.lookup(host) } }
    }

    /** 上一次真正打 HEAD 的时间：预热是「让连接池热起来」，不是业务请求，没必要每次都做。 */
    private val lastWarmAt = java.util.concurrent.atomic.AtomicLong(0L)

    /**
     * HEAD 的间隔下限。连接池的 keepAlive 是 5 分钟，10 分钟内连接一定还活着；
     * 更密的预热除了多打两轮 RTT 没有任何收益。
     */
    private const val WARM_INTERVAL_MS = 10 * 60 * 1000L

    /**
     * 打开详情页 / 切剧前预热播放域名：一次 HEAD 把 TLS 握手留在共享连接池里，
     * 用户点播放时少一次 1~2 个 RTT。必须在 IO 线程调用。
     *
     * **10 分钟内只做一次**：早前每部邻剧预取都调这个函数，一次切剧就要往外打
     * 2 个 HEAD（每个 3 秒超时），十几部邻剧就是几十个请求，和真正取流抢连接池。
     * 预热只是「顺手让连接热一下」，不需要随预取次数线性放大。
     */
    fun warmPlayback(client: OkHttpClient) {
        val now = System.currentTimeMillis()
        val last = lastWarmAt.get()
        if (now - last < WARM_INTERVAL_MS) return
        // 抢不到就说明别的线程刚做过，直接跳过，不阻塞调用方。
        if (!lastWarmAt.compareAndSet(last, now)) return
        val quick = client.newBuilder().callTimeout(3, TimeUnit.SECONDS).build()
        PLAY_HOSTS.forEach { host ->
            runCatching { dns.lookup(host) }
            runCatching {
                quick.newCall(Request.Builder().url("https://$host/").head().build()).execute().close()
            }
        }
    }

    private val PLAY_HOSTS = listOf(
        "reading.snssdk.com",
        "api5-normal-sinfonlineb.fqnovel.com",
    )
}
