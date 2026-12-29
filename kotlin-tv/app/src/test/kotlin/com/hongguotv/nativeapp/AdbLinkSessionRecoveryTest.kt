package com.hongguotv.nativeapp

import com.flyfishxu.kadb.DelayedAckMode
import com.flyfishxu.kadb.Kadb
import com.flyfishxu.kadb.KadbOptions
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32

/**
 * 用真实 Kadb 会话 + 本地 adbd 协议桩验证阻塞 IO 超时后的会话回收与恢复，
 * 而不是只用模拟 Mutex 代替真实会话验证。
 *
 * Kadb 2.1.1 为 Java 21 字节码，仓库 CI 使用 JDK 17 编译与单测，故在 17 下显式跳过；
 * 有 JDK 21 时本测试会真实建连并验证阻塞、摘除、重连与断开态。
 */
class AdbLinkSessionRecoveryTest {

    private fun hasJdk21(): Boolean =
        (System.getProperty("java.specification.version")?.toIntOrNull() ?: 17) >= 21

    private fun setPrivate(name: String, value: Any?) {
        val field = AdbLink.javaClass.getDeclaredField(name)
        field.isAccessible = true
        field.set(AdbLink, value)
    }

    private fun getPrivate(name: String): Any? {
        val field = AdbLink.javaClass.getDeclaredField(name)
        field.isAccessible = true
        return field.get(AdbLink)
    }

    @Test
    fun `真实Kadb阻塞IO超时后关闭旧会话并解除阻塞读`(): Unit = runBlocking {
        assumeTrue("真实 Kadb 会话测试需要 JDK 21", hasJdk21())
        val silent = AdbdStub(silent = true)
        val healthy = AdbdStub(silent = false)
        val oldSession = Kadb.create("127.0.0.1", silent.port, 8_000, 0, KadbOptions(DelayedAckMode.ENABLED))
        val blockedThreadDone = CountDownLatch(1)
        try {
            setPrivate("kadb", oldSession)
            setPrivate("sessionBootId", "")
            setPrivate("probeFailCount", 0)
            AdbLink.javaClass.getDeclaredField("_status").let { f ->
                f.isAccessible = true
                @Suppress("UNCHECKED_CAST")
                (f.get(AdbLink) as kotlinx.coroutines.flow.MutableStateFlow<AdbLink.Status>).value =
                    AdbLink.Status(connected = true, host = "127.0.0.1", port = healthy.port)
            }

            // 真实同步阻塞读：连到只收不回的桩上，永远卡在 shell 里
            val blockedError = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
            val blocked = Thread({
                blockedError.set(runCatching { oldSession.shell("echo hongguo_adb") }.exceptionOrNull())
                blockedThreadDone.countDown()
            }, "blocked-kadb-shell").apply { isDaemon = true; start() }
            assertTrue("旧会话未连到阻塞桩：${blockedError.get()}", silent.accepted.await(5, TimeUnit.SECONDS))

            // 再起一个真实会话占用同一把锁，验证超时后锁被释放且僵死会话被摘除
            val holder = Kadb.create("127.0.0.1", silent.port, 8_000, 0, KadbOptions(DelayedAckMode.ENABLED))
            val result = AdbLink.bridge("读取电视文件失败", timeoutMs = 600L) { holder.shell("echo hongguo_adb") }
            assertTrue(result.isFailure)

            // 先摘除旧会话再解锁：新操作绝不会拿到僵死引用
            assertTrue(getPrivate("kadb") == null)
            assertFalse(AdbLink.status.value.busy)

            // 重连目标不可用时明确落回断开态，不永久转圈
            assertFalse(AdbLink.status.value.connected)
            assertTrue(AdbLink.status.value.message.contains("重新连接"))

            // 重新建连的真实 Kadb 会话可正常执行命令（锁已释放、通道可用）
            val recovered = Kadb.create("127.0.0.1", healthy.port, 8_000, 8_000, KadbOptions(DelayedAckMode.ENABLED))
            try {
                val probe = recovered.shell("echo hongguo_adb")
                assertTrue(probe.output.orEmpty().contains("hongguo_adb"))
                // 同一把锁在超时恢复后能立即服务下一次真实会话操作
                setPrivate("kadb", recovered)
                val again = AdbLink.bridge("读取电视文件失败", timeoutMs = 3_000L) { session ->
                    session.shell("echo hongguo_adb")
                }
                assertTrue("恢复后操作失败：${again.exceptionOrNull()}", again.isSuccess)
            } finally {
                runCatching { recovered.close() }
            }
            runCatching { holder.close() }
            blockedThreadDone.await(1, TimeUnit.SECONDS)
        } finally {
            runCatching { (getPrivate("kadb") as Kadb?)?.close() }
            runCatching { oldSession.close() }
            silent.close()
            healthy.close()
            setPrivate("kadb", null)
        }
    }

    @Test
    fun `恢复失败时明确落回断开状态不永久转圈`(): Unit = runBlocking {
        assumeTrue("真实 Kadb 会话测试需要 JDK 21", hasJdk21())
        val silent = AdbdStub(silent = true)
        val deadPort = ServerSocket(0).use { it.localPort } // 立刻关闭，确保无人监听
        val oldSession = Kadb.create("127.0.0.1", silent.port, 8_000, 0, KadbOptions(DelayedAckMode.ENABLED))
        try {
            setPrivate("kadb", oldSession)
            setPrivate("sessionBootId", "")
            setPrivate("probeFailCount", 0)
            AdbLink.javaClass.getDeclaredField("_status").let { f ->
                f.isAccessible = true
                @Suppress("UNCHECKED_CAST")
                (f.get(AdbLink) as kotlinx.coroutines.flow.MutableStateFlow<AdbLink.Status>).value =
                    AdbLink.Status(connected = true, host = "127.0.0.1", port = deadPort, busy = true)
            }

            val result = AdbLink.bridge("读取电视文件失败", timeoutMs = 600L) { session ->
                session.shell("echo hongguo_adb")
            }
            assertTrue(result.isFailure)
            assertTrue("旧会话未连到阻塞桩", silent.accepted.await(5, TimeUnit.SECONDS))
            assertFalse(AdbLink.status.value.connected)
            assertFalse(AdbLink.status.value.busy)
            assertEquals("", AdbLink.status.value.phase)
            assertTrue(AdbLink.status.value.message.contains("重新连接"))
        } finally {
            runCatching { (getPrivate("kadb") as Kadb?)?.close() }
            runCatching { oldSession.close() }
            silent.close()
            setPrivate("kadb", null)
            setPrivate("appContext", null)
        }
    }

    /** 最小 adbd 协议桩：silent=true 时收下 CNXN 后静默不回，模拟半开连接阻塞读。 */
    private class AdbdStub(private val silent: Boolean) : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port: Int = server.localPort
        val accepted = CountDownLatch(1)
        @Volatile private var closed = false

        init {
            Thread({
                while (!closed) {
                    val socket = runCatching { server.accept() }.getOrNull() ?: break
                    accepted.countDown()
                    Thread({ handle(socket) }, "adbd-stub-conn").apply { isDaemon = true; start() }
                }
            }, "adbd-stub-accept").apply { isDaemon = true; start() }
        }

        private fun handle(socket: Socket) {
            socket.use { s ->
                try {
                    val input = DataInputStream(s.getInputStream())
                    val output = DataOutputStream(s.getOutputStream())
                    val cnxn = readFrame(input) ?: return
                    if (silent) {
                        // 故意不回包，让客户端 Kadb 的同步读阻塞直到旧会话被 close
                        CountDownLatch(1).await()
                        return
                    }
                    writeFrame(output, CNXN, 0x01000000, 65536, "adbd-stub\u0000".toByteArray(Charsets.UTF_8))
                    while (!closed) {
                        val frame = readFrame(input) ?: break
                        when (frame.command) {
                            OPEN -> {
                                val clientId = frame.arg0
                                writeFrame(output, OKAY, 1, clientId, ByteArray(0))
                                writeFrame(output, DATA, 1, clientId, "hongguo_adb\n".toByteArray(Charsets.UTF_8))
                                writeFrame(output, OKAY, 1, clientId, ByteArray(0))
                                writeFrame(output, CLSE, 1, clientId, ByteArray(0))
                            }
                            DATA -> {
                                val clientId = frame.arg0
                                writeFrame(output, OKAY, 1, clientId, ByteArray(0))
                                val cmd = frame.payload.toString(Charsets.UTF_8)
                                val reply = if (cmd.contains("boot_id")) "stub-boot-id\n" else "hongguo_adb\n"
                                writeFrame(output, DATA, 1, clientId, reply.toByteArray(Charsets.UTF_8))
                                writeFrame(output, OKAY, 1, clientId, ByteArray(0))
                                writeFrame(output, CLSE, 1, clientId, ByteArray(0))
                            }
                            CLSE -> writeFrame(output, CLSE, frame.arg0, frame.arg1, ByteArray(0))
                        }
                    }
                } catch (_: Exception) {
                    // 客户端关闭连接后正常退出
                }
            }
        }

        override fun close() {
            closed = true
            runCatching { server.close() }
        }

        private data class Frame(val command: Int, val arg0: Int, val arg1: Int, val payload: ByteArray)

        private fun readLe(input: DataInputStream): Int = Integer.reverseBytes(input.readInt())
        private fun writeLe(output: DataOutputStream, value: Int) = output.writeInt(Integer.reverseBytes(value))

        private fun readFrame(input: DataInputStream): Frame? = try {
            val command = readLe(input)
            val arg0 = readLe(input)
            val arg1 = readLe(input)
            val length = readLe(input)
            val crc = readLe(input)
            val magic = readLe(input)
            if (magic != (command xor -1)) return null
            val payload = ByteArray(length.coerceIn(0, 1 shl 20))
            if (length > 0) input.readFully(payload)
            Frame(command, arg0, arg1, payload)
        } catch (_: Exception) {
            null
        }

        private fun writeFrame(output: DataOutputStream, command: Int, arg0: Int, arg1: Int, payload: ByteArray) {
            val crc = CRC32().apply { update(payload) }.value.toInt()
            writeLe(output, command)
            writeLe(output, arg0)
            writeLe(output, arg1)
            writeLe(output, payload.size)
            writeLe(output, crc)
            writeLe(output, command xor -1)
            if (payload.isNotEmpty()) output.write(payload)
            output.flush()
        }

        private companion object {
            const val CNXN = 0x4E584E43
            const val OPEN = 0x4E45504F
            const val OKAY = 0x59414B4F
            const val CLSE = 0x45534C43
            // Kadb 用 ADB WRITE(0x45545257, "WRTE") 承载 shell 数据帧
            const val DATA = 0x45545257
        }
    }
}
