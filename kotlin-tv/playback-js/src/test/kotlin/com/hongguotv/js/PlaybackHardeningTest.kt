package com.hongguotv.js

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * 播放会话首帧闸门与 QuickJS 池内存压力/监控的回归与压力测试。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackHardeningTest {

    @After
    fun tearDown() {
        JsFirstFrameGate.resetForTest()
        JsRuntimeThreads.resetPressureForTest()
    }

    // ------------------------------------------------------------ 首帧闸门会话所有权

    @Test
    fun openingOldSessionTicketNeverReleasesNewSessionHold() {
        JsFirstFrameGate.resetForTest()
        val a = JsFirstFrameGate.hold()
        val b = JsFirstFrameGate.hold()
        assertEquals(2, JsFirstFrameGate.activeHoldCount())
        assertTrue(JsFirstFrameGate.owns(a))
        assertTrue(JsFirstFrameGate.owns(b))

        // 会话 A 释放：只移除 A 自己的挂起，B 仍被持有。
        JsFirstFrameGate.open(a)
        assertFalse(JsFirstFrameGate.owns(a))
        assertTrue("旧会话释放不得提前解除新会话闸门", JsFirstFrameGate.owns(b))
        assertEquals(1, JsFirstFrameGate.activeHoldCount())

        // 重复 open / null open 都是安全 no-op，不影响其它持有者。
        JsFirstFrameGate.open(a)
        JsFirstFrameGate.open(null)
        assertTrue(JsFirstFrameGate.owns(b))
        assertEquals(1, JsFirstFrameGate.activeHoldCount())

        JsFirstFrameGate.open(b)
        assertEquals(0, JsFirstFrameGate.activeHoldCount())
    }

    @Test
    fun backgroundAwaitResumesOnlyAfterOwnSessionOpens() = runTest {
        JsFirstFrameGate.resetForTest()
        val a = JsFirstFrameGate.hold()
        val b = JsFirstFrameGate.hold()
        val resumed = AtomicInteger(0)
        val job = launch {
            JsFirstFrameGate.awaitIfBackground(interactive = false)
            resumed.incrementAndGet()
        }
        runCurrent()
        assertEquals("后台任务在闸门持有期间必须挂起", 0, resumed.get())

        JsFirstFrameGate.open(a)
        advanceTimeBy(200)
        runCurrent()
        assertEquals("旧会话放开后，仍被 B 持有的后台任务不得恢复", 0, resumed.get())

        JsFirstFrameGate.open(b)
        advanceTimeBy(200)
        runCurrent()
        assertEquals(1, resumed.get())
        job.join()
    }

    @Test
    fun interactiveCallAlwaysBypassesGate() = runTest {
        JsFirstFrameGate.resetForTest()
        JsFirstFrameGate.hold()
        // 交互取流不应等待挂起；若错误地等待，会在此处挂起而不是立即返回。
        JsFirstFrameGate.awaitIfBackground(interactive = true)
        assertEquals(1, JsFirstFrameGate.activeHoldCount())
    }

    @Test
    fun holdTimesOutIndependentlyAfterTwelveSeconds() {
        JsFirstFrameGate.resetForTest()
        val ticket = JsFirstFrameGate.hold()
        val now = System.nanoTime() / 1_000_000L
        assertEquals(1, JsFirstFrameGate.activeHoldCount(now))
        assertEquals(1, JsFirstFrameGate.activeHoldCount(now + 11_000L))
        // 超过 12s 超时兜底：即使会话异常未释放，挂起也会自动失效。
        assertEquals(0, JsFirstFrameGate.activeHoldCount(now + 12_100L))
        // 已经超时清理的 ticket 再 open 仍是安全 no-op。
        JsFirstFrameGate.open(ticket)
        assertEquals(0, JsFirstFrameGate.activeHoldCount())
    }

    @Test
    fun gracePeriodDelaysBackgroundWithoutBeingClearedByOthers() {
        JsFirstFrameGate.resetForTest()
        val ticket = JsFirstFrameGate.hold()
        JsFirstFrameGate.open(ticket, graceMs = 120L)
        val started = System.nanoTime()
        runBlocking { JsFirstFrameGate.awaitIfBackground(interactive = false) }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        assertTrue("首帧后宽限期内后台应继续让路，实际等待 ${elapsedMs}ms", elapsedMs >= 90L)
    }

    /**
     * 快速切剧/连点进入压力：大量会话令牌交错释放，每个会话只能解除自己的挂起；
     * 全部释放后不允许留下任何残留挂起。
     */
    @Test
    fun rapidSessionSwitchingStressKeepsOwnershipIsolated() {
        JsFirstFrameGate.resetForTest()
        val sessionCount = 64
        val tickets = (1..sessionCount).map { JsFirstFrameGate.hold() }
        assertEquals(sessionCount, JsFirstFrameGate.activeHoldCount())
        // 打乱释放顺序（偶数下标先放一半，再按序释放其余），并混入重复 open。
        val order = (0 until sessionCount).filter { it % 2 == 0 } + (0 until sessionCount).filter { it % 2 == 1 }
        var expectedRemaining = sessionCount
        for ((seq, index) in order.withIndex()) {
            val ticket = tickets[index]
            JsFirstFrameGate.open(ticket)
            expectedRemaining--
            assertFalse(JsFirstFrameGate.owns(ticket))
            assertEquals(expectedRemaining, JsFirstFrameGate.activeHoldCount())
            if (seq % 7 == 0) JsFirstFrameGate.open(ticket) // 重复释放安全
        }
        assertEquals(0, JsFirstFrameGate.activeHoldCount())
        // 全部解除后新会话可立即获得干净状态。
        val fresh = JsFirstFrameGate.hold()
        assertEquals(1, JsFirstFrameGate.activeHoldCount())
        JsFirstFrameGate.open(fresh)
        assertEquals(0, JsFirstFrameGate.activeHoldCount())
    }

    // ------------------------------------------------------------ 池内存压力与指标

    @Test
    fun pressurePermitsShrinksConcurrencyByTier() {
        assertEquals(8, JsRuntimeThreads.pressurePermits(8, JsRuntimeThreads.MemoryPressure.NONE))
        assertEquals(4, JsRuntimeThreads.pressurePermits(8, JsRuntimeThreads.MemoryPressure.LOW))
        assertEquals(2, JsRuntimeThreads.pressurePermits(8, JsRuntimeThreads.MemoryPressure.CRITICAL))

        assertEquals(6, JsRuntimeThreads.pressurePermits(6, JsRuntimeThreads.MemoryPressure.NONE))
        assertEquals(3, JsRuntimeThreads.pressurePermits(6, JsRuntimeThreads.MemoryPressure.LOW))
        assertEquals(1, JsRuntimeThreads.pressurePermits(6, JsRuntimeThreads.MemoryPressure.CRITICAL))

        assertEquals(4, JsRuntimeThreads.pressurePermits(4, JsRuntimeThreads.MemoryPressure.NONE))
        assertEquals(2, JsRuntimeThreads.pressurePermits(4, JsRuntimeThreads.MemoryPressure.LOW))
        assertEquals(1, JsRuntimeThreads.pressurePermits(4, JsRuntimeThreads.MemoryPressure.CRITICAL))

        // 极小容量不会因收缩变成 0 路死锁。
        assertEquals(1, JsRuntimeThreads.pressurePermits(1, JsRuntimeThreads.MemoryPressure.LOW))
        assertEquals(1, JsRuntimeThreads.pressurePermits(1, JsRuntimeThreads.MemoryPressure.CRITICAL))
        assertEquals(1, JsRuntimeThreads.pressurePermits(2, JsRuntimeThreads.MemoryPressure.CRITICAL))
        assertEquals(1, JsRuntimeThreads.pressurePermits(0, JsRuntimeThreads.MemoryPressure.NONE))
    }

    @Test
    fun trimMemoryLevelsDriveEffectivePermitsAndExpireSafely() {
        JsRuntimeThreads.resetPressureForTest()
        val capacity = JsRuntimeThreads.stats().configuredCapacity
        assertEquals("NONE", JsRuntimeThreads.stats().pressure)

        // UI_HIDDEN 等非内存信号忽略，不改变许可。
        JsRuntimeThreads.onTrimMemory(20)
        assertEquals("NONE", JsRuntimeThreads.stats().pressure)
        assertEquals(capacity, JsRuntimeThreads.stats().permits)

        // RUNNING_LOW(10) → 低压力，许可减半（至少 2）。
        JsRuntimeThreads.onTrimMemory(10)
        val low = JsRuntimeThreads.stats()
        assertEquals("LOW", low.pressure)
        assertEquals(JsRuntimeThreads.pressurePermits(capacity, JsRuntimeThreads.MemoryPressure.LOW), low.permits)
        assertTrue(low.permits <= capacity)

        // RUNNING_CRITICAL(15) → 临界压力，许可继续收紧到 1~2 路。
        JsRuntimeThreads.onTrimMemory(15)
        val critical = JsRuntimeThreads.stats()
        assertEquals("CRITICAL", critical.pressure)
        assertEquals(JsRuntimeThreads.pressurePermits(capacity, JsRuntimeThreads.MemoryPressure.CRITICAL), critical.permits)
        assertTrue(critical.permits <= 2)
        assertEquals(0, critical.poolSize)

        // 低优先级 trim 不会覆盖已处于的临界压力。
        JsRuntimeThreads.onTrimMemory(40)
        assertEquals("CRITICAL", JsRuntimeThreads.stats().pressure)

        // 压力信号过期后恢复完整许可。
        JsRuntimeThreads.resetPressureForTest()
        val recovered = JsRuntimeThreads.stats()
        assertEquals("NONE", recovered.pressure)
        assertEquals(capacity, recovered.permits)
    }

    @Test
    fun poolStatsExposeFailureRateAndWaitMetrics() {
        val empty = JsRuntimePoolStats(
            configuredCapacity = 6, poolSize = 0, permits = 6, inUse = 0, waiting = 0,
            borrowed = 0, borrowFailures = 0, timeouts = 0, totalWaitMs = 0, maxWaitMs = 0, pressure = "NONE",
        )
        assertEquals(0.0, empty.failureRate, 0.0001)
        assertEquals(0L, empty.toEventMap()["avgWaitMs"])

        val busy = JsRuntimePoolStats(
            configuredCapacity = 6, poolSize = 6, permits = 3, inUse = 2, waiting = 4,
            borrowed = 10, borrowFailures = 1, timeouts = 1, totalWaitMs = 500, maxWaitMs = 220, pressure = "LOW",
        )
        // 失败率 = (借用失败 + 脚本超时) / (成功借用 + 失败 + 超时) = 2 / 12
        assertEquals(2.0 / 12.0, busy.failureRate, 0.0001)
        val map = busy.toEventMap()
        assertEquals(50L, map["avgWaitMs"])
        assertEquals("0.167", map["failureRate"])
        assertEquals("LOW", map["pressure"])
        assertEquals(4, map["waiting"])
        assertEquals(6, map["poolSize"])
        assertEquals(3, map["permits"])
    }

    /**
     * 低内存压力下闸门收缩后的并发压力：模拟 QuickJS 池许可从 8 降到临界压力的 2，
     * 大量请求排队执行，实际并发不得超过压力许可且全部完成、无许可泄漏。
     */
    @Test
    fun lowMemoryContractedGateBoundsConcurrencyWithoutDeadlock() = runBlocking {
        val gate = JsRuntimeThreads.DynamicGate(8)
        gate.setLimits(JsRuntimeThreads.pressurePermits(8, JsRuntimeThreads.MemoryPressure.CRITICAL), 0)
        assertEquals(2, gate.permits())
        val current = AtomicInteger(0)
        val max = AtomicInteger(0)
        val jobs = (1..80).map {
            async(Dispatchers.Default) {
                gate.acquire(interactive = it % 5 == 0)
                val now = current.incrementAndGet()
                max.accumulateAndGet(now) { old, value -> if (value > old) value else old }
                delay(2)
                current.decrementAndGet()
                gate.release()
            }
        }
        withTimeout(10_000) { jobs.awaitAll() }
        assertTrue("压力收缩后并发不得超过 2，实际 ${max.get()}", max.get() <= 2)
        assertEquals(0, gate.inUseCount())
        assertEquals(0, gate.waitingCount())
    }
}
