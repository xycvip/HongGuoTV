// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.js

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 验证 Android 6 可用的单飞等待槽保留了原有 CompletableFuture 语义：
 * 正常/异常传递、首次完成生效、并发等待共享结果、中断恢复标记。
 */
class FlightResultTest {

    @Test
    fun `完成后等待立即拿到同一个结果`() {
        val result = FlightResult<String>()
        result.complete("ok")
        assertEquals("ok", result.await())
    }

    @Test
    fun `异常完成按 IOException 原样抛出`() {
        val result = FlightResult<String>()
        val failure = IOException("取流失败")
        result.completeExceptionally(failure)
        try {
            result.await()
            fail("应抛出 IOException")
        } catch (actual: IOException) {
            assertSame(failure, actual)
        }
    }

    @Test
    fun `异常完成按 RuntimeException 原样抛出`() {
        val result = FlightResult<String>()
        val failure = IllegalStateException("状态异常")
        result.completeExceptionally(failure)
        try {
            result.await()
            fail("应抛出 RuntimeException")
        } catch (actual: RuntimeException) {
            assertSame(failure, actual)
        }
    }

    @Test
    fun `非 IO 的受检异常转换成 InterruptedIOException`() {
        val result = FlightResult<String>()
        result.completeExceptionally(Exception("其他失败"))
        try {
            result.await()
            fail("应抛出 InterruptedIOException")
        } catch (actual: InterruptedIOException) {
            assertEquals("其他失败", actual.message)
        }
    }

    @Test
    fun `重复完成只保留第一次结果`() {
        val result = FlightResult<String>()
        result.complete("first")
        result.complete("second")
        result.completeExceptionally(IOException("late"))
        assertEquals("first", result.await())
    }

    @Test
    fun `先异常完成后结果完成被忽略`() {
        val result = FlightResult<String>()
        val failure = IOException("first")
        result.completeExceptionally(failure)
        result.complete("late")
        try {
            result.await()
            fail("应抛出 IOException")
        } catch (actual: IOException) {
            assertSame(failure, actual)
        }
    }

    @Test
    fun `等待被中断时抛 InterruptedIOException 并恢复中断状态`() {
        val result = FlightResult<String>()
        val started = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>(null)
        val interruptedFlag = AtomicBoolean(false)
        val worker = Thread {
            started.countDown()
            try {
                result.await()
            } catch (t: Throwable) {
                failure.set(t)
            }
            interruptedFlag.set(Thread.currentThread().isInterrupted)
        }
        worker.start()
        assertTrue(started.await(2, TimeUnit.SECONDS))
        worker.interrupt()
        worker.join(2000)
        assertFalse("等待线程应在中断后退出", worker.isAlive)
        assertTrue("应抛出 InterruptedIOException", failure.get() is InterruptedIOException)
        assertTrue("中断状态应被恢复", interruptedFlag.get())
    }

    @Test
    fun `多个等待线程共享同一个完成结果`() {
        val result = FlightResult<Int>()
        data class Waiter(
            val thread: Thread,
            val started: CountDownLatch,
            val outcome: AtomicReference<Any?>,
        )
        val waiters = (1..4).map {
            val started = CountDownLatch(1)
            val outcome = AtomicReference<Any?>(null)
            val thread = Thread {
                started.countDown()
                outcome.set(result.await())
            }
            Waiter(thread, started, outcome)
        }
        waiters.forEach { it.thread.start() }
        waiters.forEach { assertTrue(it.started.await(2, TimeUnit.SECONDS)) }
        result.complete(7)
        waiters.forEach {
            it.thread.join(2000)
            assertFalse("等待线程应已退出", it.thread.isAlive)
            assertEquals(7, it.outcome.get())
        }
    }
}
