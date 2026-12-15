package com.hongguotv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.InetAddress

class NetworkTuningTest {
    @Test
    fun `clients share the process connection pool`() {
        val first = NetworkTuning.client()
        val second = NetworkTuning.client()
        assertSame(first.connectionPool, second.connectionPool)
    }

    private fun response(id: Int, flags: Int = 0x8180, question: String = "example.com"): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { data ->
            data.writeShort(id); data.writeShort(flags)
            data.writeShort(1); data.writeShort(1); data.writeShort(0); data.writeShort(0)
            question.split('.').forEach { label ->
                val bytes = label.toByteArray(Charsets.US_ASCII)
                data.writeByte(bytes.size); data.write(bytes)
            }
            data.writeByte(0); data.writeShort(1); data.writeShort(1)
            data.writeShort(0xC00C); data.writeShort(1); data.writeShort(1)
            data.writeInt(60); data.writeShort(4); data.write(byteArrayOf(1, 2, 3, 4))
        }
        return out.toByteArray()
    }

    private fun parse(packet: ByteArray, expectedId: Int): List<InetAddress> {
        val method = SmartDns::class.java.getDeclaredMethod(
            "parseAnswers", String::class.java, ByteArray::class.java, Integer.TYPE, Integer.TYPE
        ).apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        return method.invoke(SmartDns(), "example.com", packet, packet.size, expectedId) as List<InetAddress>
    }

    @Test
    fun `DNS parser accepts a matching answer and rejects a mismatched transaction ID`() {
        val packet = response(0x1234)
        assertEquals(listOf(InetAddress.getByAddress("example.com", byteArrayOf(1, 2, 3, 4))), parse(packet, 0x1234))
        assertTrue(parse(packet, 0x4321).isEmpty())
    }

    @Test
    fun `DNS parser rejects wrong question and truncated response`() {
        assertTrue(parse(response(0x1234, question = "attacker.example"), 0x1234).isEmpty())
        assertTrue(parse(response(0x1234, flags = 0x8380), 0x1234).isEmpty())
        assertEquals(1, parse(response(0x1234, flags = 0x81B0), 0x1234).size)
    }
}