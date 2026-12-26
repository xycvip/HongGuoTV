// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Locale

/**
 * 局域网 IPv4 子网计算：按网卡真实掩码（/24、/23、/16 …）枚举扫描候选地址。
 *
 * 过去 ADB 扫描固定只扫本机 /24（x.y.z.1~254）：
 *  - 掩码是 /23、/20、/16 的企业网/酒店网/多 AP 网络里，电视落在相邻 /24，
 *    直接扫不到；
 *  - /25、/28 等小子网又会扫到不属于本子网的地址，白耗超时。
 *
 * 这里拆成纯 JVM 逻辑便于单测：优先本机同 /24 段（绝大多数家庭网络），
 * 大子网再按 /24 块由近到远扩展，并用 [MAX_SCAN_TARGETS] 封顶，
 * 避免 /8 内网一次枚举 1600 万地址。
 */
object LanSubnet {
    /** 拿不到掩码或 /31、/32 点对点地址时的保守回退。 */
    const val DEFAULT_PREFIX = 24
    /** 单次扫描候选上限：覆盖 /22 全段，更大的子网只扫本机附近。 */
    const val MAX_SCAN_TARGETS = 1022
    /** 内网掩码小于 /16（如 10.0.0.0/8）时，枚举窗口收窄到本机所在 /16。 */
    private const val MIN_ENUM_PREFIX = 16
    /** /31、/32 无常规主机段，回退到 /24 邻域。 */
    private const val MAX_ENUM_PREFIX = 30

    /** 一个本机局域网地址及其掩码（null 表示系统未给出）。 */
    data class Local(val ipv4: String, val prefixLength: Int?)

    internal fun normalizePrefix(prefixLength: Int?): Int {
        val p = prefixLength ?: return DEFAULT_PREFIX
        if (p !in 1..32) return DEFAULT_PREFIX
        return when {
            p > MAX_ENUM_PREFIX -> DEFAULT_PREFIX
            p < MIN_ENUM_PREFIX -> MIN_ENUM_PREFIX
            else -> p
        }
    }

    internal fun parseIpv4(text: String): Long? {
        val parts = text.trim().split('.')
        if (parts.size != 4) return null
        var out = 0L
        for (p in parts) {
            if (p.isEmpty() || (p.length > 1 && p.startsWith('0'))) return null
            val v = p.toIntOrNull() ?: return null
            if (v !in 0..255) return null
            out = (out shl 8) or v.toLong()
        }
        return out
    }

    internal fun formatIpv4(ip: Long): String = String.format(
        Locale.US, "%d.%d.%d.%d",
        (ip shr 24) and 0xFF, (ip shr 16) and 0xFF, (ip shr 8) and 0xFF, ip and 0xFF,
    )

    internal fun network(ip: Long, prefix: Int): Long =
        if (prefix <= 0) 0L else ip and (((1L shl prefix) - 1L) shl (32 - prefix)) and 0xFFFFFFFFL

    internal fun broadcast(ip: Long, prefix: Int): Long =
        if (prefix >= 32) ip and 0xFFFFFFFFL
        else (network(ip, prefix) or ((1L shl (32 - prefix)) - 1L)) and 0xFFFFFFFFL

    /** 真实可用主机数（排除网络地址与广播地址）；/31、/32 按回退后的 /24 计算。 */
    fun hostCount(local: Local): Int {
        val ip = parseIpv4(local.ipv4) ?: return 0
        val p = normalizePrefix(local.prefixLength)
        val range = broadcast(ip, p) - network(ip, p) - 1L
        return if (range > Int.MAX_VALUE) Int.MAX_VALUE else range.coerceAtLeast(0L).toInt()
    }

    /**
     * 按扫描优先级排序的候选主机地址。
     *
     * - /24 及更小子网：网络地址+1 ~ 广播地址-1；
     * - 大于 /24：以本机所在 /24 块为中心，按块距离由近到远展开，
     *   每块内仍按末段 1..254 升序（与旧行为一致）。
     */
    fun orderedHosts(local: Local, limit: Int = MAX_SCAN_TARGETS): List<String> {
        if (limit <= 0) return emptyList()
        val ip = parseIpv4(local.ipv4) ?: return emptyList()
        val prefix = normalizePrefix(local.prefixLength)
        val first = network(ip, prefix) + 1L
        val last = broadcast(ip, prefix) - 1L
        if (last < first) return emptyList()
        val out = ArrayList<String>(minOf(limit, (last - first + 1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()))
        if (prefix >= 24) {
            var cur = first
            while (cur <= last && out.size < limit) {
                out += formatIpv4(cur)
                cur++
            }
            return out
        }
        val localBlock = (ip ushr 8) and 0xFFFFFFL
        val firstBlock = (first ushr 8) and 0xFFFFFFL
        val lastBlock = (last ushr 8) and 0xFFFFFFL
        val blocks = ArrayList<Long>()
        var b = firstBlock
        while (b <= lastBlock) {
            blocks += b
            b++
        }
        blocks.sortBy { kotlin.math.abs(it - localBlock) }
        for (block in blocks) {
            if (out.size >= limit) break
            // 块内必须遍历 0..255：/23 等大子网的中间 /24 块里 .0 与 .255 也是可用主机
            // （只有整体网络地址与广播地址才排除），否则会漏掉合法地址。
            for (host in 0..255) {
                val cur = (block shl 8) or host.toLong()
                if (cur < first || cur > last) continue
                out += formatIpv4(cur)
                if (out.size >= limit) break
            }
        }
        return out
    }

    /**
     * 汇总多网卡 + 历史偏好地址的扫描清单。
     * 偏好地址（上次连接/已连接设备/已发现电视）排最前且不受数量上限截断。
     */
    fun scanTargets(
        locals: List<Local>,
        preferred: Collection<String> = emptyList(),
        limit: Int = MAX_SCAN_TARGETS,
    ): List<String> {
        val own = locals.mapNotNull { parseIpv4(it.ipv4)?.let(::formatIpv4) }.toSet()
        val out = LinkedHashSet<String>()
        for (p in preferred) {
            val ip = parseIpv4(p)?.let(::formatIpv4) ?: continue
            if (ip !in own) out += ip
        }
        var remaining = (limit - out.size).coerceAtLeast(0)
        if (remaining <= 0) return out.toList()
        for (local in locals) {
            if (remaining <= 0) break
            val hosts = orderedHosts(local, MAX_SCAN_TARGETS)
            for (host in hosts) {
                if (host in own) continue
                if (out.add(host)) remaining--
                if (remaining <= 0) break
            }
        }
        return out.toList()
    }

    /** 取某个本机地址的掩码长度；系统未提供时返回 null。 */
    fun prefixLengthOf(address: Inet4Address): Int? = runCatching {
        NetworkInterface.getByInetAddress(address)?.interfaceAddresses
            ?.firstOrNull { it.address == address }
            ?.networkPrefixLength
            ?.toInt()
            ?.takeIf { it in 1..32 }
    }.getOrNull()

    /** 按文本形式的 IPv4 字面量取掩码长度（不触发 DNS；非本机地址返回 null）。 */
    fun prefixLengthOf(ipv4: String): Int? = runCatching {
        val addr = InetAddress.getByName(ipv4) as? Inet4Address ?: return@runCatching null
        prefixLengthOf(addr)
    }.getOrNull()
}
