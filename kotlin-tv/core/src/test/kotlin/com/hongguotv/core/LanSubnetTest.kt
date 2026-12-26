// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LanSubnetTest {

    @Test
    fun slash24_keepsClassicHostRange() {
        val local = LanSubnet.Local("192.168.1.100", 24)
        val hosts = LanSubnet.orderedHosts(local)
        assertEquals(254, hosts.size)
        assertEquals("192.168.1.1", hosts.first())
        assertEquals("192.168.1.254", hosts.last())
        // orderedHosts 是子网全部可用主机（含本机）；scanTargets 会剔除本机地址。
        assertTrue(hosts.contains("192.168.1.100"))
        assertEquals(254, LanSubnet.hostCount(local))
    }

    @Test
    fun missingMask_fallsBackToSlash24() {
        val hosts = LanSubnet.orderedHosts(LanSubnet.Local("192.168.31.7", null))
        assertEquals(254, hosts.size)
        assertTrue(hosts.all { it.startsWith("192.168.31.") })
    }

    @Test
    fun slash23_coversBothAdjacent24Blocks() {
        val local = LanSubnet.Local("192.168.1.100", 23)
        val hosts = LanSubnet.orderedHosts(local)
        assertEquals(510, hosts.size)
        // 本机所在 /24 优先（整块 256 个可用主机），再扫相邻段。
        assertEquals("192.168.1.0", hosts[0])
        assertEquals("192.168.1.254", hosts[254])
        assertEquals("192.168.0.1", hosts[255])
        assertEquals("192.168.0.255", hosts[509])
        assertFalse(hosts.contains("192.168.0.0"))
        assertTrue(hosts.contains("192.168.1.0"))
    }

    @Test
    fun slash16_isCappedAndStartsWithOwnBlock() {
        val local = LanSubnet.Local("10.20.30.40", 16)
        val hosts = LanSubnet.orderedHosts(local)
        assertEquals(LanSubnet.MAX_SCAN_TARGETS, hosts.size)
        assertEquals("10.20.30.0", hosts.first())
        // 本机 /24 块整块 256 个地址在前，再按距离展开相邻 /24 块。
        assertEquals("10.20.30.255", hosts[255])
        assertEquals("10.20.29.0", hosts[256])
        assertEquals("10.20.31.0", hosts[512])
    }

    @Test
    fun slash25_staysInsideSubnet() {
        val hosts = LanSubnet.orderedHosts(LanSubnet.Local("192.168.1.200", 25))
        assertEquals(126, hosts.size)
        assertEquals("192.168.1.129", hosts.first())
        assertEquals("192.168.1.254", hosts.last())
    }

    @Test
    fun slash30_hasTwoHosts() {
        val hosts = LanSubnet.orderedHosts(LanSubnet.Local("192.168.1.5", 30))
        assertEquals(listOf("192.168.1.5", "192.168.1.6"), hosts)
    }

    @Test
    fun pointToPointAnd32_fallBackToSlash24() {
        val hosts = LanSubnet.orderedHosts(LanSubnet.Local("192.168.1.5", 32))
        assertEquals(254, hosts.size)
        assertEquals("192.168.1.1", hosts.first())
    }

    @Test
    fun hugeSlash8_isClampedTo16AndCapped() {
        val local = LanSubnet.Local("10.1.2.3", 8)
        val hosts = LanSubnet.orderedHosts(local)
        assertEquals(LanSubnet.MAX_SCAN_TARGETS, hosts.size)
        assertTrue(hosts.all { it.startsWith("10.1.") })
    }

    @Test
    fun scanTargets_putsPreferredFirstAndExcludesSelfAndRespectsLimit() {
        val locals = listOf(
            LanSubnet.Local("192.168.1.100", 24),
            LanSubnet.Local("192.168.1.100", 24),
        )
        val targets = LanSubnet.scanTargets(locals, listOf("1.2.3.4", "192.168.1.100", "bad", "1.2.3.4"), limit = 10)
        assertEquals(10, targets.size)
        assertEquals("1.2.3.4", targets.first())
        assertFalse(targets.contains("192.168.1.100"))
        assertEquals(targets.size, targets.toSet().size)
        assertTrue(targets.drop(1).all { it.startsWith("192.168.1.") })
    }

    @Test
    fun scanTargets_multiInterfaceMergesWithoutDuplicates() {
        val targets = LanSubnet.scanTargets(
            listOf(
                LanSubnet.Local("192.168.1.10", 24),
                LanSubnet.Local("10.0.0.5", 24),
            ),
            limit = 600,
        )
        // 每段 /24 各排除本机地址：254 × 2 - 2 = 506。
        assertEquals(506, targets.size)
        assertEquals(506, targets.toSet().size)
    }

    @Test
    fun broadcastAndNetworkMath() {
        val ip = LanSubnet.parseIpv4("192.168.1.100")!!
        assertEquals("192.168.1.0", LanSubnet.formatIpv4(LanSubnet.network(ip, 24)))
        assertEquals("192.168.1.255", LanSubnet.formatIpv4(LanSubnet.broadcast(ip, 24)))
        assertEquals("192.168.0.0", LanSubnet.formatIpv4(LanSubnet.network(ip, 23)))
        assertEquals("192.168.1.255", LanSubnet.formatIpv4(LanSubnet.broadcast(ip, 23)))
    }
}
