// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class LanNodeTest {
    private val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address

    @Test fun pairAndExchangeMessages() {
        val tvMessages = java.util.Collections.synchronizedList(mutableListOf<Pair<LanProtocol.Type, JSONObject>>())
        val phoneMessages = java.util.Collections.synchronizedList(mutableListOf<Pair<LanProtocol.Type, JSONObject>>())
        val tvGotHandoff = CountDownLatch(1)
        val phoneGotState = CountDownLatch(1)
        val tvDevice = LanProtocol.Device("tv-1", "客厅电视", LanProtocol.Role.TV, 0, "127.0.0.1")
        val phoneDevice = LanProtocol.Device("phone-1", "我的手机", LanProtocol.Role.PHONE, 0, "127.0.0.1")
        val tv = LanNode(loopback, tvDevice, LanProtocol.Role.TV,
            onMessage = { t, d, _ -> tvMessages += t to d; if (t == LanProtocol.Type.HANDOFF) tvGotHandoff.countDown() },
            allowLoopback = true, port = 0)
        val phone = LanNode(loopback, phoneDevice, LanProtocol.Role.PHONE,
            onMessage = { t, d, _ -> phoneMessages += t to d; if (t == LanProtocol.Type.PLAY_STATE) phoneGotState.countDown() },
            allowLoopback = true, port = 0)
        try {
            val pin = tv.issuePin()
            assertEquals(6, pin.length)
            val tvPeer = LanProtocol.Device("tv-1", "客厅电视", LanProtocol.Role.TV, tv.tcpPort, "127.0.0.1")
            assertTrue(phone.connectTo(tvPeer, pin = pin))
            assertTrue(phone.send("tv-1", LanProtocol.Type.HANDOFF, JSONObject().put("seriesId", "s1")))
            assertTrue(tvGotHandoff.await(3, TimeUnit.SECONDS))
            assertTrue(tv.send("phone-1", LanProtocol.Type.PLAY_STATE, JSONObject().put("positionMs", 1234)))
            assertTrue(phoneGotState.await(3, TimeUnit.SECONDS))
            assertEquals("s1", tvMessages.first { it.first == LanProtocol.Type.HANDOFF }.second.optString("seriesId"))
            assertEquals(1234L, phoneMessages.first { it.first == LanProtocol.Type.PLAY_STATE }.second.optLong("positionMs"))
        } finally {
            phone.close(); tv.close()
        }
    }

    @Test fun wrongPinRejected() {
        val tvDevice = LanProtocol.Device("tv-2", "电视", LanProtocol.Role.TV, 0, "127.0.0.1")
        val phoneDevice = LanProtocol.Device("phone-2", "手机", LanProtocol.Role.PHONE, 0, "127.0.0.1")
        val tv = LanNode(loopback, tvDevice, LanProtocol.Role.TV, { _, _, _ -> }, allowLoopback = true, port = 0)
        val phone = LanNode(loopback, phoneDevice, LanProtocol.Role.PHONE, { _, _, _ -> }, allowLoopback = true, port = 0)
        try {
            tv.issuePin()
            val peer = LanProtocol.Device("tv-2", "电视", LanProtocol.Role.TV, tv.tcpPort, "127.0.0.1")
            assertFalse(phone.connectTo(peer, pin = "000000"))
            assertTrue(tv.connectedPeers.isEmpty())
        } finally {
            phone.close(); tv.close()
        }
    }

    @Test fun allInteractionMessagesFlow() {
        val tvSeen = java.util.Collections.synchronizedList(mutableListOf<LanProtocol.Type>())
        val phoneSeen = java.util.Collections.synchronizedList(mutableListOf<LanProtocol.Type>())
        val tvReady = CountDownLatch(4)
        val phoneReady = CountDownLatch(1)
        val tvDevice = LanProtocol.Device("tv-4", "电视", LanProtocol.Role.TV, 0, "127.0.0.1")
        val phoneDevice = LanProtocol.Device("phone-4", "手机", LanProtocol.Role.PHONE, 0, "127.0.0.1")
        val tv = LanNode(loopback, tvDevice, LanProtocol.Role.TV,
            onMessage = { t, _, _ -> tvSeen += t; tvReady.countDown() }, allowLoopback = true, port = 0)
        val phone = LanNode(loopback, phoneDevice, LanProtocol.Role.PHONE,
            onMessage = { t, _, _ -> phoneSeen += t; phoneReady.countDown() }, allowLoopback = true, port = 0)
        try {
            val pin = tv.issuePin()
            val peer = LanProtocol.Device("tv-4", "电视", LanProtocol.Role.TV, tv.tcpPort, "127.0.0.1")
            assertTrue(phone.connectTo(peer, pin = pin))
            tv.trustDevice("phone-4")
            // 手机 → 电视：4 类消息
            phone.send("tv-4", LanProtocol.Type.HANDOFF, LanModels.handoffJson(LanModels.Playback("s1", "剧"), 1L))
            phone.send("tv-4", LanProtocol.Type.COMMAND, LanModels.Command(LanProtocol.Action.PLAY).toJson())
            phone.send("tv-4", LanProtocol.Type.DANMAKU, LanModels.Danmaku("好看", null, "手机").toJson())
            phone.send("tv-4", LanProtocol.Type.SYNC_DATA, JSONObject().put("favorites", org.json.JSONArray()))
            // 电视 → 手机：播放状态
            tv.send("phone-4", LanProtocol.Type.PLAY_STATE, LanModels.Playback("s1", "剧").toJson())
            assertTrue("tv seen=$tvSeen", tvReady.await(3, TimeUnit.SECONDS))
            assertTrue("phone seen=$phoneSeen", phoneReady.await(3, TimeUnit.SECONDS))
            assertTrue(LanProtocol.Type.HANDOFF in tvSeen)
            assertTrue(LanProtocol.Type.COMMAND in tvSeen)
            assertTrue(LanProtocol.Type.DANMAKU in tvSeen)
            assertTrue(LanProtocol.Type.SYNC_DATA in tvSeen)
            assertTrue(LanProtocol.Type.PLAY_STATE in phoneSeen)
        } finally {
            phone.close(); tv.close()
        }
    }

    @Test fun knownDeviceWithValidSecretSkipsPin() {
        val tvDevice = LanProtocol.Device("tv-3", "电视", LanProtocol.Role.TV, 0, "127.0.0.1")
        val phoneDevice = LanProtocol.Device("phone-3", "手机", LanProtocol.Role.PHONE, 0, "127.0.0.1")
        val secret = LanCrypto.randomHex()
        val tv = LanNode(loopback, tvDevice, LanProtocol.Role.TV, { _, _, _ -> },
            allowLoopback = true, trustedTokens = mapOf("phone-3" to secret), port = 0)
        val phone = LanNode(loopback, phoneDevice, LanProtocol.Role.PHONE, { _, _, _ -> },
            allowLoopback = true, selfToken = secret, port = 0)
        try {
            val peer = LanProtocol.Device("tv-3", "电视", LanProtocol.Role.TV, tv.tcpPort, "127.0.0.1")
            assertTrue(phone.connectTo(peer))
            assertEquals(1, tv.connectedPeers.size)
        } finally {
            phone.close(); tv.close()
        }
    }

    @Test fun phoneRejectsForgedTvAck() {
        // 伪电视不知道真实 secret，无法构造能通过手机校验的加密 HELLO_ACK。
        val secret = LanCrypto.randomHex()
        val fakeTvDevice = LanProtocol.Device("tv-fake", "伪电视", LanProtocol.Role.TV, 0, "127.0.0.1")
        val phoneDevice = LanProtocol.Device("phone-fake", "手机", LanProtocol.Role.PHONE, 0, "127.0.0.1")
        val fakeTv = LanNode(loopback, fakeTvDevice, LanProtocol.Role.TV, { _, _, _ -> },
            allowLoopback = true, trustedTokens = mapOf("phone-fake" to LanCrypto.randomHex()), port = 0)
        val phone = LanNode(loopback, phoneDevice, LanProtocol.Role.PHONE, { _, _, _ -> },
            allowLoopback = true, selfToken = secret, port = 0)
        try {
            val peer = LanProtocol.Device("tv-fake", "伪电视", LanProtocol.Role.TV, fakeTv.tcpPort, "127.0.0.1")
            assertFalse(phone.connectTo(peer))
            assertTrue(phone.connectedPeers.isEmpty())
        } finally {
            phone.close(); fakeTv.close()
        }
    }

    @Test fun forgedDeviceIdWithoutTokenIsRejected() {
        // 电视已信任 phone-3（绑定了 token）；攻击者伪造同一 id 但不持有 token，必须拒绝。
        val tvDevice = LanProtocol.Device("tv-3", "电视", LanProtocol.Role.TV, 0, "127.0.0.1")
        val forgedPhone = LanProtocol.Device("phone-3", "手机", LanProtocol.Role.PHONE, 0, "127.0.0.1")
        var boundId: String? = null
        var boundToken: String? = null
        val tv = LanNode(loopback, tvDevice, LanProtocol.Role.TV, { _, _, _ -> },
            allowLoopback = true, trustedTokens = mapOf("phone-3" to "real-token"),
            onPairBound = { id, token -> boundId = id; boundToken = token }, port = 0)
        val attacker = LanNode(loopback, forgedPhone, LanProtocol.Role.PHONE, { _, _, _ -> },
            allowLoopback = true, selfToken = "fake-token", port = 0)
        try {
            val peer = LanProtocol.Device("tv-3", "电视", LanProtocol.Role.TV, tv.tcpPort, "127.0.0.1")
            assertFalse(attacker.connectTo(peer))
            assertTrue(tv.connectedPeers.isEmpty())
            assertNull(boundId)
            assertNull(boundToken)
        } finally {
            attacker.close(); tv.close()
        }
    }

    @Test fun firstPairBindsSharedSecret() {
        val tvDevice = LanProtocol.Device("tv-5", "电视", LanProtocol.Role.TV, 0, "127.0.0.1")
        val phoneDevice = LanProtocol.Device("phone-5", "手机", LanProtocol.Role.PHONE, 0, "127.0.0.1")
        var boundId: String? = null
        var boundSecret: String? = null
        var phoneSecret: String? = null
        val tv = LanNode(loopback, tvDevice, LanProtocol.Role.TV, { _, _, _ -> },
            allowLoopback = true, onPairBound = { id, secret -> boundId = id; boundSecret = secret }, port = 0)
        val phone = LanNode(loopback, phoneDevice, LanProtocol.Role.PHONE, { _, _, _ -> },
            onPairResult = { ok, _, info -> if (ok) phoneSecret = info },
            allowLoopback = true, port = 0)
        try {
            val pin = tv.issuePin()
            val peer = LanProtocol.Device("tv-5", "电视", LanProtocol.Role.TV, tv.tcpPort, "127.0.0.1")
            assertTrue(phone.connectTo(peer, pin = pin))
            assertEquals("phone-5", boundId)
            assertNotNull(boundSecret)
            assertEquals(64, boundSecret!!.length)
            assertEquals(boundSecret, phoneSecret)
        } finally {
            phone.close(); tv.close()
        }
    }

    @Test fun tvRejectsTvPeer() {
        val tvDevice = LanProtocol.Device("tv-6", "电视", LanProtocol.Role.TV, 0, "127.0.0.1")
        val otherTv = LanProtocol.Device("tv-7", "另一台电视", LanProtocol.Role.TV, 0, "127.0.0.1")
        val tv = LanNode(loopback, tvDevice, LanProtocol.Role.TV, { _, _, _ -> }, allowLoopback = true, port = 0)
        // 伪造 TV 角色的节点：connectTo 本身就会因角色守卫返回 false，握手侧同样拒绝。
        val peer = LanProtocol.Device("tv-6", "电视", LanProtocol.Role.TV, tv.tcpPort, "127.0.0.1")
        val fake = LanNode(loopback, otherTv, LanProtocol.Role.TV, { _, _, _ -> }, allowLoopback = true, port = 0)
        try {
            assertFalse(fake.connectTo(peer, pin = tv.issuePin()))
            assertTrue(tv.connectedPeers.isEmpty())
        } finally {
            fake.close(); tv.close()
        }
    }

    @Test fun rotatedSecretRequiresNewPin() {
        // 模拟「删除信任设备」：手机轮换共享密钥后，旧绑定失效，必须重新输配对码。
        val tvDevice = LanProtocol.Device("tv-rot", "电视", LanProtocol.Role.TV, 0, "127.0.0.1")
        val phoneDevice = LanProtocol.Device("phone-rot", "手机", LanProtocol.Role.PHONE, 0, "127.0.0.1")
        var boundSecret: String? = null
        val tv = LanNode(loopback, tvDevice, LanProtocol.Role.TV, { _, _, _ -> },
            allowLoopback = true, onPairBound = { _, secret -> boundSecret = secret }, port = 0)
        val phone = LanNode(loopback, phoneDevice, LanProtocol.Role.PHONE, { _, _, _ -> },
            allowLoopback = true, port = 0)
        try {
            val peer = LanProtocol.Device("tv-rot", "电视", LanProtocol.Role.TV, tv.tcpPort, "127.0.0.1")
            assertTrue(phone.connectTo(peer, pin = tv.issuePin()))
            val firstSecret = boundSecret
            assertNotNull(firstSecret)
            phone.setSelfToken(firstSecret!!)
            phone.disconnect("tv-rot")
            assertTrue(phone.connectTo(peer))
            phone.disconnect("tv-rot")
            // 删除信任后换用新密钥：无配对码的免码连接必须被拒。
            phone.setSelfToken(LanCrypto.randomHex())
            assertFalse(phone.connectTo(peer))
            assertTrue(tv.connectedPeers.isEmpty())
            // 重新输电视上的 6 位码后绑定新密钥，恢复免码。
            assertTrue(phone.connectTo(peer, pin = tv.issuePin()))
            assertNotEquals(firstSecret, boundSecret)
            phone.setSelfToken(boundSecret!!)
            phone.disconnect("tv-rot")
            assertTrue(phone.connectTo(peer))
        } finally {
            phone.close(); tv.close()
        }
    }

    @Test fun oversizedMessageDoesNotKillSession() {
        val tvDevice = LanProtocol.Device("tv-big", "电视", LanProtocol.Role.TV, 0, "127.0.0.1")
        val phoneDevice = LanProtocol.Device("phone-big", "手机", LanProtocol.Role.PHONE, 0, "127.0.0.1")
        val tv = LanNode(loopback, tvDevice, LanProtocol.Role.TV, { _, _, _ -> }, allowLoopback = true, port = 0)
        val phone = LanNode(loopback, phoneDevice, LanProtocol.Role.PHONE, { _, _, _ -> }, allowLoopback = true, port = 0)
        try {
            val pin = tv.issuePin()
            val peer = LanProtocol.Device("tv-big", "电视", LanProtocol.Role.TV, tv.tcpPort, "127.0.0.1")
            assertTrue(phone.connectTo(peer, pin = pin))
            // 超过单帧上限的单个 JSON 帧必须只发送失败，不能把已建立的会话关掉。
            val huge = JSONObject().put("blob", "x".repeat(LanProtocol.MAX_JSON_BYTES + 1024))
            assertFalse(phone.send("tv-big", LanProtocol.Type.SYNC_DATA, huge))
            Thread.sleep(200)
            assertTrue(phone.connectedPeers.isNotEmpty())
            assertTrue(tv.connectedPeers.isNotEmpty())
            assertTrue(phone.send("tv-big", LanProtocol.Type.NOTICE, JSONObject().put("text", "still-alive")))
        } finally {
            phone.close(); tv.close()
        }
    }

    @Test fun pinNeverAppearsInPlainHandshake() {
        val pin = "486920"
        val server = java.net.ServerSocket(0, 8, loopback).apply { soTimeout = 3_000 }
        val seen = java.util.Collections.synchronizedList(mutableListOf<String>())
        val capture = Thread({
            runCatching {
                val socket = server.accept()
                val (flags, payload) = LanProtocol.readFrame(socket.getInputStream())
                assertEquals(LanProtocol.FLAG_JSON, flags)
                seen += String(payload, Charsets.UTF_8)
                socket.close()
            }
        }, "capture-hello").apply { isDaemon = true; start() }
        val phone = LanNode(loopback,
            LanProtocol.Device("phone-cap", "手机", LanProtocol.Role.PHONE, 0, "127.0.0.1"),
            LanProtocol.Role.PHONE, { _, _, _ -> }, allowLoopback = true, port = 0)
        try {
            val peer = LanProtocol.Device("tv-cap", "电视", LanProtocol.Role.TV, server.localPort, "127.0.0.1")
            assertFalse(phone.connectTo(peer, pin = pin))
            capture.join(3_000)
            assertEquals(1, seen.size)
            val hello = seen.first()
            assertFalse("配对码不得出现在明文握手包", hello.contains(pin))
            assertFalse("明文握手包不得含 pin 字段", hello.contains("\"pin\""))
            assertTrue("应携带 SPAKE2 公钥 XA", hello.contains("\"xa\""))
        } finally {
            phone.close(); server.close()
        }
    }

    @Test fun concurrentSendsKeepNonceOrder() {
        val threads = 8
        val perThread = 60
        val chunkCount = 20
        val total = threads * perThread
        val received = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        val chunks = java.util.Collections.synchronizedList(mutableListOf<LanProtocol.FileChunk>())
        val allDone = CountDownLatch(total + chunkCount)
        val tv = LanNode(loopback,
            LanProtocol.Device("tv-conc", "电视", LanProtocol.Role.TV, 0, "127.0.0.1"),
            LanProtocol.Role.TV,
            onMessage = { t, d, _ ->
                if (t == LanProtocol.Type.NOTICE) { received += d.optString("text"); allDone.countDown() }
            },
            onFileChunk = { c, _ -> chunks += c; allDone.countDown() },
            allowLoopback = true, port = 0)
        val phone = LanNode(loopback,
            LanProtocol.Device("phone-conc", "手机", LanProtocol.Role.PHONE, 0, "127.0.0.1"),
            LanProtocol.Role.PHONE, { _, _, _ -> }, allowLoopback = true, port = 0)
        try {
            assertTrue(phone.connectTo(
                LanProtocol.Device("tv-conc", "电视", LanProtocol.Role.TV, tv.tcpPort, "127.0.0.1"),
                pin = tv.issuePin(),
            ))
            val pool = java.util.concurrent.Executors.newFixedThreadPool(threads)
            try {
                val futures = (0 until threads).map { t ->
                    pool.submit {
                        repeat(perThread) { i ->
                            assertTrue(phone.send("tv-conc", LanProtocol.Type.NOTICE,
                                JSONObject().put("text", "$t-$i")))
                        }
                    }
                }
                futures.forEach { it.get(10, TimeUnit.SECONDS) }
                repeat(chunkCount) { i ->
                    assertTrue(phone.sendChunk("tv-conc", LanProtocol.FileChunk(42L, i, ByteArray(1024) { i.toByte() })))
                }
            } finally {
                pool.shutdownNow()
            }
            assertTrue("应收齐全部并发帧，timeout received=${received.size} chunks=${chunks.size}",
                allDone.await(10, TimeUnit.SECONDS))
            assertEquals(total, received.size)
            assertEquals(chunkCount, chunks.size)
            assertTrue("会话不得因乱序帧被关闭", phone.connectedPeers.isNotEmpty())
            assertTrue(tv.connectedPeers.isNotEmpty())
        } finally {
            phone.close(); tv.close()
        }
    }

    @Test fun playStateHeartbeatContinuouslyDelivered() {
        val ticks = 20
        val positions = java.util.Collections.synchronizedList(mutableListOf<Long>())
        val gotAll = CountDownLatch(ticks)
        val tv = LanNode(loopback,
            LanProtocol.Device("tv-hb", "电视", LanProtocol.Role.TV, 0, "127.0.0.1"),
            LanProtocol.Role.TV, { _, _, _ -> }, allowLoopback = true, port = 0)
        val phone = LanNode(loopback,
            LanProtocol.Device("phone-hb", "手机", LanProtocol.Role.PHONE, 0, "127.0.0.1"),
            LanProtocol.Role.PHONE,
            onMessage = { t, d, _ ->
                if (t == LanProtocol.Type.PLAY_STATE) {
                    positions += d.optLong("positionMs")
                    gotAll.countDown()
                }
            }, allowLoopback = true, port = 0)
        try {
            assertTrue(phone.connectTo(
                LanProtocol.Device("tv-hb", "电视", LanProtocol.Role.TV, tv.tcpPort, "127.0.0.1"),
                pin = tv.issuePin(),
            ))
            repeat(ticks) { i ->
                assertTrue(tv.send("phone-hb", LanProtocol.Type.PLAY_STATE,
                    JSONObject().put("seriesId", "s1").put("positionMs", (i + 1) * 1_500L).put("durationMs", 60_000L).put("playing", true)))
                Thread.sleep(100)
            }
            assertTrue("position received=${positions.size}", gotAll.await(5, TimeUnit.SECONDS))
            assertEquals((1..ticks).map { it * 1_500L }, positions)
            assertTrue(tv.connectedPeers.isNotEmpty())
            assertTrue(phone.connectedPeers.isNotEmpty())
        } finally {
            phone.close(); tv.close()
        }
    }

    @Test fun backgroundPongTimeoutWidensSocketReadTimeout() {
        val tv = LanNode(loopback,
            LanProtocol.Device("tv-bg", "电视", LanProtocol.Role.TV, 0, "127.0.0.1"),
            LanProtocol.Role.TV, { _, _, _ -> }, allowLoopback = true, port = 0)
        val phone = LanNode(loopback,
            LanProtocol.Device("phone-bg", "手机", LanProtocol.Role.PHONE, 0, "127.0.0.1"),
            LanProtocol.Role.PHONE, { _, _, _ -> }, allowLoopback = true, port = 0)
        try {
            assertTrue(phone.connectTo(
                LanProtocol.Device("tv-bg", "电视", LanProtocol.Role.TV, tv.tcpPort, "127.0.0.1"),
                pin = tv.issuePin(),
            ))
            val foregroundTimeout = LanProtocol.PONG_TIMEOUT_MS + LanProtocol.PING_INTERVAL_MS
            assertEquals(listOf(foregroundTimeout.toInt()), phone.sessionSocketTimeouts())
            // 切后台放宽到 45s：socket 读超时必须同步放宽，否则 20s 就被读超时抢先掐断。
            phone.setPongTimeoutMs(45_000L)
            assertEquals(listOf((45_000L + LanProtocol.PING_INTERVAL_MS).toInt()), phone.sessionSocketTimeouts())
            assertTrue(phone.connectedPeers.isNotEmpty())
            assertTrue(tv.connectedPeers.isNotEmpty())
            // 回前台恢复快速发现真断联。
            phone.setPongTimeoutMs(LanProtocol.PONG_TIMEOUT_MS)
            assertEquals(listOf(foregroundTimeout.toInt()), phone.sessionSocketTimeouts())
        } finally {
            phone.close(); tv.close()
        }
    }

    @Test fun handshakeRateLimitRejectsSingleIpFlood() {
        val tv = LanNode(loopback,
            LanProtocol.Device("tv-rate", "电视", LanProtocol.Role.TV, 0, "127.0.0.1"),
            LanProtocol.Role.TV, { _, _, _ -> }, allowLoopback = true, port = 0)
        try {
            val start = 1_000L
            repeat(LanNode.MAX_HANDSHAKES_PER_IP_PER_WINDOW) { i ->
                assertTrue("窗口内第 ${i + 1} 次应允许", tv.allowHandshakeFrom("192.168.1.77", start + i))
            }
            assertFalse("超过单 IP 频率上限必须立即拒绝", tv.allowHandshakeFrom("192.168.1.77", start + 100))
            assertTrue("其它来源 IP 不受影响", tv.allowHandshakeFrom("192.168.1.78", start + 100))
            assertTrue("窗口过期后恢复允许",
                tv.allowHandshakeFrom("192.168.1.77",
                    start + LanNode.HANDSHAKE_RATE_WINDOW_MS + LanNode.MAX_HANDSHAKES_PER_IP_PER_WINDOW + 1))
        } finally {
            tv.close()
        }
    }

    @Test fun handshakeConcurrencyIsBoundedAndAcceptLoopStaysResponsive() {
        val tv = LanNode(loopback,
            LanProtocol.Device("tv-hs", "电视", LanProtocol.Role.TV, 0, "127.0.0.1"),
            LanProtocol.Role.TV, { _, _, _ -> }, allowLoopback = true, port = 0)
        val blocked = ArrayList<Socket>()
        val phone = LanNode(loopback,
            LanProtocol.Device("phone-hs", "手机", LanProtocol.Role.PHONE, 0, "127.0.0.1"),
            LanProtocol.Role.PHONE, { _, _, _ -> }, allowLoopback = true, port = 0)
        try {
            // 占满握手槽位但暂不发 HELLO；数量小于单 IP 频率上限，以便随后验证正常配对。
            repeat(LanNode.MAX_CONCURRENT_HANDSHAKES + 2) {
                val s = Socket()
                s.connect(InetSocketAddress(loopback, tv.tcpPort), 1_000)
                blocked += s
            }
            val deadline = System.currentTimeMillis() + 2_000
            while (System.currentTimeMillis() < deadline &&
                tv.handshakeStats().second < LanNode.MAX_CONCURRENT_HANDSHAKES
            ) {
                Thread.sleep(20)
            }
            assertEquals("握手并发必须封顶，超出的连接立即关闭不排队",
                LanNode.MAX_CONCURRENT_HANDSHAKES, tv.handshakeStats().second)
            blocked.forEach { runCatching { it.close() } }
            Thread.sleep(300)
            val pin = tv.issuePin()
            assertTrue("握手槽位释放后正常设备仍可配对",
                phone.connectTo(LanProtocol.Device("tv-hs", "电视", LanProtocol.Role.TV, tv.tcpPort, "127.0.0.1"), pin = pin))
            assertTrue(phone.send("tv-hs", LanProtocol.Type.NOTICE, JSONObject().put("text", "alive")))
            assertTrue(tv.connectedPeers.isNotEmpty())
        } finally {
            blocked.forEach { runCatching { it.close() } }
            phone.close(); tv.close()
        }
    }

    @Test fun writeQueueBoundsBytesAndReleasesQuotaOnClose() {
        val tv = LanNode(loopback,
            LanProtocol.Device("tv-wq", "电视", LanProtocol.Role.TV, 0, "127.0.0.1"),
            LanProtocol.Role.TV, { _, _, _ -> },
            onFileChunk = { _, _ -> }, allowLoopback = true, port = 0)
        val phone = LanNode(loopback,
            LanProtocol.Device("phone-wq", "手机", LanProtocol.Role.PHONE, 0, "127.0.0.1"),
            LanProtocol.Role.PHONE, { _, _, _ -> }, allowLoopback = true, port = 0)
        try {
            assertTrue(phone.connectTo(
                LanProtocol.Device("tv-wq", "电视", LanProtocol.Role.TV, tv.tcpPort, "127.0.0.1"),
                pin = tv.issuePin(),
            ))
            val chunks = 40
            val size = 60 * 1024
            val done = CountDownLatch(chunks)
            val success = java.util.concurrent.atomic.AtomicInteger(0)
            val sender = Thread({
                repeat(chunks) { i ->
                    if (phone.sendChunk("tv-wq", LanProtocol.FileChunk(7L, i, ByteArray(size) { i.toByte() }))) {
                        success.incrementAndGet()
                    }
                    done.countDown()
                }
            }, "test-write-sender").apply { isDaemon = true; start() }
            var peakFile = 0
            var peakTotal = 0
            val watchUntil = System.currentTimeMillis() + 8_000
            while (done.count > 0 && System.currentTimeMillis() < watchUntil) {
                val (control, file, queuedTasks) = phone.writeQueueStats()
                peakFile = maxOf(peakFile, file)
                peakTotal = maxOf(peakTotal, control + file)
                assertTrue("有界任务队列不得超限", queuedTasks <= LanNode.MAX_WRITE_TASKS)
                assertTrue("文件排队字节不得超文件额度", file <= LanNode.MAX_FILE_QUEUE_BYTES)
                assertTrue("总排队字节不得超总额度", control + file <= LanNode.MAX_WRITE_QUEUE_BYTES)
                Thread.sleep(5)
            }
            assertTrue("全部分片应在背压等待窗口内完成", done.await(8, TimeUnit.SECONDS))
            assertEquals("背压等待不应静默丢包", chunks, success.get())
            val drainUntil = System.currentTimeMillis() + 8_000
            while (System.currentTimeMillis() < drainUntil && phone.writeQueueStats().let { it.first + it.second } > 0) {
                Thread.sleep(10)
            }
            assertEquals("写完后控制额度必须归还", 0, phone.writeQueueStats().first)
            assertEquals("写完后文件额度必须归还", 0, phone.writeQueueStats().second)
            sender.join(2_000)
            // 关闭时队列与线程释放，不得残留已占额度。
            phone.close()
            assertEquals(0, phone.writeQueueStats().first + phone.writeQueueStats().second)
        } finally {
            phone.close(); tv.close()
        }
    }

    @Test fun closeDuringPendingWritesReleasesQuota() {
        val tv = LanNode(loopback,
            LanProtocol.Device("tv-close", "电视", LanProtocol.Role.TV, 0, "127.0.0.1"),
            LanProtocol.Role.TV, { _, _, _ -> }, allowLoopback = true, port = 0)
        val phone = LanNode(loopback,
            LanProtocol.Device("phone-close", "手机", LanProtocol.Role.PHONE, 0, "127.0.0.1"),
            LanProtocol.Role.PHONE, { _, _, _ -> }, allowLoopback = true, port = 0)
        try {
            assertTrue(phone.connectTo(
                LanProtocol.Device("tv-close", "电视", LanProtocol.Role.TV, tv.tcpPort, "127.0.0.1"),
                pin = tv.issuePin(),
            ))
            val sender = Thread({
                repeat(120) { i ->
                    phone.sendChunk("tv-close", LanProtocol.FileChunk(9L, i, ByteArray(48 * 1024) { i.toByte() }))
                }
            }, "test-close-sender").apply { isDaemon = true; start() }
            Thread.sleep(20)
            phone.close()
            sender.join(3_000)
            assertFalse("关闭后发送线程必须退出，不得永久等待背压", sender.isAlive)
            assertEquals("关闭后必须归还全部队列字节额度", 0, phone.writeQueueStats().first + phone.writeQueueStats().second)
        } finally {
            phone.close(); tv.close()
        }
    }

    @Test fun interruptedAfterQuotaReservedReleasesQuotaAndRestoresInterruptFlag() {
        val tv = LanNode(loopback,
            LanProtocol.Device("tv-int", "电视", LanProtocol.Role.TV, 0, "127.0.0.1"),
            LanProtocol.Role.TV, { _, _, _ -> }, allowLoopback = true, port = 0)
        val phone = LanNode(loopback,
            LanProtocol.Device("phone-int", "手机", LanProtocol.Role.PHONE, 0, "127.0.0.1"),
            LanProtocol.Role.PHONE, { _, _, _ -> }, allowLoopback = true, port = 0)
        val gate = CountDownLatch(1)
        try {
            assertTrue(phone.connectTo(
                LanProtocol.Device("tv-int", "电视", LanProtocol.Role.TV, tv.tcpPort, "127.0.0.1"),
                pin = tv.issuePin(),
            ))
            // 1 个任务占用写线程 + MAX_WRITE_TASKS 个填满 ArrayBlockingQueue：
            // 此时字节额度仍很宽裕，下一个任务会先预留额度，再在等待队列空位时被中断。
            val blockingTasks = LanNode.MAX_WRITE_TASKS + 1
            repeat(blockingTasks) {
                assertTrue(phone.enqueueWrite(control = true, bytes = 1, onFailure = {}) {
                    gate.await(5, TimeUnit.SECONDS)
                })
            }
            val accepted = AtomicBoolean(true)
            val interrupted = AtomicBoolean(false)
            val waiter = Thread({
                accepted.set(phone.enqueueWrite(control = true, bytes = 1, onFailure = {}) {})
                interrupted.set(Thread.currentThread().isInterrupted)
            }, "test-interrupted-submit").apply { isDaemon = true; start() }
            Thread.sleep(100)
            waiter.interrupt()
            waiter.join(3_000)
            assertFalse("中断后不得提交成功", accepted.get())
            assertTrue("必须恢复线程中断状态", interrupted.get())
            assertEquals("已预留但提交失败的额度必须归还",
                blockingTasks, phone.writeQueueStats().first)
            gate.countDown()
            val drainUntil = System.currentTimeMillis() + 5_000
            while (System.currentTimeMillis() < drainUntil && phone.writeQueueStats().first > 0) {
                Thread.sleep(10)
            }
            assertEquals("写线程执行完毕后额度必须归零", 0, phone.writeQueueStats().first)
        } finally {
            gate.countDown()
            phone.close(); tv.close()
        }
    }

    @Test fun handshakeRateEvictsInsteadOfClearingAndSupportsConcurrentAccess() {
        val tv = LanNode(loopback,
            LanProtocol.Device("tv-rate2", "电视", LanProtocol.Role.TV, 0, "127.0.0.1"),
            LanProtocol.Role.TV, { _, _, _ -> }, allowLoopback = true, port = 0)
        try {
            val base = 10_000L
            repeat(LanNode.MAX_HANDSHAKES_PER_IP_PER_WINDOW) { i ->
                assertTrue(tv.allowHandshakeFrom("10.0.0.1", base + i))
            }
            repeat(LanNode.MAX_HANDSHAKE_RATE_IPS - 1) { i ->
                assertTrue(tv.allowHandshakeFrom("10.0.1.$i", base + 100))
            }
            assertEquals(LanNode.MAX_HANDSHAKE_RATE_IPS, tv.handshakeStats().first)
            assertTrue("容量满应淘汰 LRU 而非拒绝或清表", tv.allowHandshakeFrom("10.0.2.1", base + 200))
            assertEquals(LanNode.MAX_HANDSHAKE_RATE_IPS, tv.handshakeStats().first)
            assertEquals("持续连接来源的限流计数不得被清表绕过",
                LanNode.MAX_HANDSHAKES_PER_IP_PER_WINDOW.toLong(), tv.handshakeAttemptsFrom("10.0.0.1"))
            assertFalse("已达上限的来源仍须被限流", tv.allowHandshakeFrom("10.0.0.1", base + 201))
            assertTrue("窗口过期的记录可被回收",
                tv.allowHandshakeFrom("10.0.3.1", base + LanNode.HANDSHAKE_RATE_WINDOW_MS + 300))
            val threads = (0 until 4).map { idx ->
                Thread({
                    repeat(200) { i ->
                        tv.allowHandshakeFrom("10.1.$idx.${i % 20}", base + 300 + i)
                        tv.handshakeStats()
                    }
                }, "test-rate-concurrent-$idx").apply { isDaemon = true }
            }
            threads.forEach { it.start() }
            threads.forEach { it.join(3_000) }
            threads.forEach { assertFalse("并发频率表读写线程必须结束", it.isAlive) }
        } finally {
            tv.close()
        }
        assertEquals("close 后频率表必须清空", 0, tv.handshakeStats().first)
    }

    @Test fun fullTableOfMaxedAttackersStillAllowsBoundedNewDeviceAdmission() {
        val tv = LanNode(loopback,
            LanProtocol.Device("tv-rate3", "电视", LanProtocol.Role.TV, 0, "127.0.0.1"),
            LanProtocol.Role.TV, { _, _, _ -> }, allowLoopback = true, port = 0)
        try {
            val base = 20_000L
            // 64 个不同攻击来源各自用满窗口配额，占满主表。
            repeat(LanNode.MAX_HANDSHAKE_RATE_IPS) { i ->
                repeat(LanNode.MAX_HANDSHAKES_PER_IP_PER_WINDOW) { n ->
                    assertTrue(tv.allowHandshakeFrom("10.20.$i.1", base + n))
                }
            }
            assertEquals(LanNode.MAX_HANDSHAKE_RATE_IPS, tv.handshakeStats().first)
            assertEquals(0, tv.handshakeOverflowCount())
            // 正常新设备仍可通过有界溢出额度握手配对。
            assertTrue("主表全满不得让正常设备永久无法配对", tv.allowHandshakeFrom("192.168.50.10", base + 100))
            assertEquals("溢出准入不得删除任何主表攻击来源", LanNode.MAX_HANDSHAKE_RATE_IPS, tv.handshakeStats().first)
            assertEquals(LanNode.MAX_HANDSHAKES_PER_IP_PER_WINDOW.toLong(), tv.handshakeAttemptsFrom("10.20.0.1"))
            assertFalse("活跃攻击来源的计数不得被挤表重置", tv.allowHandshakeFrom("10.20.0.1", base + 101))
            // 同一溢出来源在窗口内可完成后续握手尝试，但溢出表容量有界。
            assertTrue(tv.allowHandshakeFrom("192.168.50.10", base + 102))
            repeat(LanNode.MAX_HANDSHAKE_OVERFLOW_IPS - 1) { i ->
                assertTrue(tv.allowHandshakeFrom("192.168.51.$i", base + 103))
            }
            assertEquals(LanNode.MAX_HANDSHAKE_OVERFLOW_IPS, tv.handshakeOverflowCount())
            assertFalse("溢出准入同样必须有上限", tv.allowHandshakeFrom("192.168.52.1", base + 104))
            // 窗口过期的溢出记录可回收。
            assertTrue("窗口过期后应回收溢出记录",
                tv.allowHandshakeFrom("192.168.52.1", base + LanNode.HANDSHAKE_RATE_WINDOW_MS + 200))
        } finally {
            tv.close()
        }
        assertEquals("close 后溢出表必须清空", 0, tv.handshakeOverflowCount())
    }

    @Test fun authenticatedSourceReleasesSlotButStillCannotBypassOwnLimit() {
        val tv = LanNode(loopback,
            LanProtocol.Device("tv-rate4", "电视", LanProtocol.Role.TV, 0, "127.0.0.1"),
            LanProtocol.Role.TV, { _, _, _ -> }, allowLoopback = true, port = 0)
        try {
            val base = 30_000L
            repeat(LanNode.MAX_HANDSHAKES_PER_IP_PER_WINDOW) { i ->
                assertTrue(tv.allowHandshakeFrom("10.30.0.1", base + i))
            }
            repeat(LanNode.MAX_HANDSHAKE_RATE_IPS - 1) { i ->
                assertTrue(tv.allowHandshakeFrom("10.30.1.$i", base + 100))
            }
            // 已认证设备释放自身槽位，后续重连仍受单 IP 配额约束。
            tv.onSessionEstablished("10.30.1.0")
            assertEquals(LanNode.MAX_HANDSHAKE_RATE_IPS - 1, tv.handshakeStats().first)
            repeat(LanNode.MAX_HANDSHAKES_PER_IP_PER_WINDOW) { i ->
                assertTrue(tv.allowHandshakeFrom("10.30.1.0", base + 200 + i))
            }
            assertFalse("认证后重连同样不得超过单 IP 窗口配额",
                tv.allowHandshakeFrom("10.30.1.0", base + 250))
        } finally {
            tv.close()
        }
    }
}
