package com.hongguotv.core

import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** RemoteVideo 多路径重复 close 必须幂等且不抛异常，关闭后读取应立即失败而非卡死。 */
class RemoteVideoCloseTest {
    private fun server(): HttpServer {
        // 合法 MP4 容器头（ftyp + moov），否则 RemoteVideo.warm() 会在探测容器阶段失败。
        fun be32(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
        fun box(type: String, body: ByteArray) = be32(body.size + 8) + type.toByteArray() + body
        val head = box("ftyp", "isom0000".toByteArray()) + box("moov", ByteArray(0))
        val data = head + ByteArray(256 * 1024 - head.size) { (it % 241).toByte() }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/video") { exchange ->
            val range = exchange.requestHeaders.getFirst("Range")
            if (range != null && range.startsWith("bytes=")) {
                val (start, requested) = range.removePrefix("bytes=").split('-').map(String::toInt)
                val end = minOf(data.lastIndex, requested)
                val bytes = data.copyOfRange(start, end + 1)
                exchange.responseHeaders.add("Content-Range", "bytes $start-$end/${data.size}")
                exchange.sendResponseHeaders(206, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            } else {
                exchange.sendResponseHeaders(200, data.size.toLong())
                exchange.responseBody.use { it.write(data) }
            }
        }
        server.executor = Executors.newFixedThreadPool(4)
        server.start()
        return server
    }

    @Test fun repeatedAndConcurrentCloseIsIdempotent() {
        val server = server()
        val client = OkHttpClient()
        try {
            val remote = RemoteVideo(
                client,
                StreamInfo("http://127.0.0.1:${server.address.port}/video", null, "720P"),
                aheadBytes = 0,
            ).warm()
            remote.read(0, 64 * 1024)

            val threads = 8
            val pool = Executors.newFixedThreadPool(threads)
            val ready = CountDownLatch(threads)
            val go = CountDownLatch(1)
            val errors = AtomicInteger(0)
            try {
                repeat(threads) {
                    pool.execute {
                        ready.countDown()
                        go.await()
                        runCatching { remote.close() }.onFailure { errors.incrementAndGet() }
                    }
                }
                ready.await(5, TimeUnit.SECONDS)
                go.countDown()
            } finally {
                pool.shutdown()
                pool.awaitTermination(10, TimeUnit.SECONDS)
            }
            assertTrue("并发 close 不应抛异常", errors.get() == 0)
            // 重复关闭直接返回，不阻塞、不重复拆资源。
            val started = System.nanoTime()
            remote.close()
            remote.close()
            assertTrue((System.nanoTime() - started) / 1_000_000L < 500L)

            // 已关闭的流再发起读取必须立即失败（IOException），不能继续下载或死等。
            val failed = try {
                remote.read(0, 64 * 1024)
                false
            } catch (_: IOException) {
                true
            }
            assertTrue("关闭后读取应抛 IOException", failed)
        } finally {
            server.stop(0)
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdownNow()
        }
    }

    @Test fun closeWithoutWarmIsSafeAndIdempotent() {
        val client = OkHttpClient()
        try {
            val remote = RemoteVideo(client, StreamInfo("http://127.0.0.1:1/never", null, "720P"), aheadBytes = 0)
            remote.close()
            remote.close()
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdownNow()
        }
    }
}
