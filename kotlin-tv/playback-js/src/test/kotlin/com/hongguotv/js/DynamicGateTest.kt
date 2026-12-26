package com.hongguotv.js

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 验证并发闸门 DynamicGate 的许可上限、挂起等待、运行中升降档收敛行为。
 * 这是「任务并发」档位切换即时生效且不破坏 runtime 常驻池的核心保证。
 */
class DynamicGateTest {

    /** 所有计数读写共用一把锁，避免测试自身的统计竞态。 */
    private class Counter {
        val lock = Any()
        var current = 0
        var max = 0

        fun enter(): Int = synchronized(lock) {
            current++
            if (current > max) max = current
            current
        }

        fun leave() = synchronized(lock) { current-- }

        fun maxValue(): Int = synchronized(lock) { max }
    }

    @Test
    fun respectsInitialPermitLimit() = runBlocking {
        val gate = JsRuntimeThreads.DynamicGate(2)
        val counter = Counter()
        val jobs = (1..6).map {
            async(Dispatchers.Default) {
                gate.acquire()
                counter.enter()
                delay(30)
                counter.leave()
                gate.release()
            }
        }
        jobs.awaitAll()
        assertEquals("并发数不应超过初始许可 2", 2, counter.maxValue())
    }

    @Test
    fun raisePermitsAllowsMoreConcurrency() = runBlocking {
        val gate = JsRuntimeThreads.DynamicGate(1)
        gate.setPermits(4)
        val counter = Counter()
        val jobs = (1..6).map {
            async(Dispatchers.Default) {
                gate.acquire()
                counter.enter()
                delay(30)
                counter.leave()
                gate.release()
            }
        }
        jobs.awaitAll()
        assertEquals("升档后并发上限应为 4", 4, counter.maxValue())
    }

    @Test
    fun lowerPermitsConvergesAfterInFlightRelease() = runBlocking {
        val gate = JsRuntimeThreads.DynamicGate(4)
        repeat(4) { gate.acquire() } // 占满 4 个许可
        gate.setPermits(1)
        var waiterAcquired = false
        val waiter = async(Dispatchers.Default) {
            gate.acquire()
            waiterAcquired = true
            gate.release()
        }
        delay(50)
        assertTrue("超额持有时等待者不得被放行", !waiterAcquired)

        repeat(3) { gate.release() } // 仍剩 1 个在途
        delay(50)
        assertTrue("仍超额时等待者不得被放行", !waiterAcquired)

        gate.release() // inUse 归零，放行等待者
        withTimeout(1000) { waiter.await() }
        assertTrue("收敛到新上限后等待者应被放行", waiterAcquired)
    }

    @Test
    fun waitersAreServedInOrder() = runBlocking {
        // 单线程 dispatcher：保证 1/2/3 按顺序入队，否则 Dispatchers.Default 的多线程
        // 启动顺序不确定，测试会把「入队 FIFO」误判成乱序（实际放行是 FIFO 的）。
        val single = Dispatchers.Default.limitedParallelism(1)
        val gate = JsRuntimeThreads.DynamicGate(1)
        gate.acquire() // 占住唯一许可
        val order = mutableListOf<Int>()
        val waiters = (1..3).map { i ->
            async(single) {
                gate.acquire()
                synchronized(order) { order.add(i) }
                gate.release()
            }
        }
        delay(100)
        repeat(3) {
            gate.release()
            delay(100)
        }
        waiters.awaitAll()
        assertEquals("等待者应按 FIFO 放行", listOf(1, 2, 3), order)
    }

    @Test
    fun cancelledWaiterDoesNotLeakPermit() = runBlocking {
        // 回归：脚本超时会取消等待中的 acquire。若取消的 waiter 残留队列，drain 会把它
        // 算作已授权(inUse++) 却无人 release，许可能力永久下降，最终闸门死锁。
        val single = Dispatchers.Default.limitedParallelism(1)
        val gate = JsRuntimeThreads.DynamicGate(1)
        gate.acquire() // 占住唯一许可
        val cancelled = async(single) { gate.acquire() }
        delay(100)
        cancelled.cancelAndJoin() // 等待期间取消，应从队列摘除

        gate.release() // 归还占住的许可
        var acquired = false
        val probe = async(single) {
            withTimeout(500) {
                gate.acquire()
                acquired = true
                gate.release()
            }
        }
        probe.await()
        assertTrue("取消的 waiter 不得泄漏许可导致后续永久挂起", acquired)
    }

    @Test
    fun repeatedCancellationNeverLeaksPermit() = runBlocking {
        // 回归：drain 已授予许可(inUse++) 但调用方在恢复前被 withTimeout 取消时，许可必须归还；
        // 反复触发不能逐步耗尽闸门，否则后续真实请求会永久挂起。
        val gate = JsRuntimeThreads.DynamicGate(1)
        repeat(300) {
            val holder = async(Dispatchers.Default) {
                gate.acquire()
                try {
                    delay(2)
                } finally {
                    gate.release()
                }
            }
            delay(1)
            var got = false
            try {
                withTimeoutOrNull(1) {
                    gate.acquire()
                    got = true
                }
            } finally {
                if (got) gate.release()
            }
            holder.await()
        }
        var acquired = false
        try {
            withTimeout(1000) {
                gate.acquire()
                acquired = true
            }
        } finally {
            if (acquired) gate.release()
        }
        assertTrue("反复取消后闸门不应泄漏许可导致后续永久挂起", acquired)
    }

    // ---------------------------------------------------------------- 交互预留（VIP 通道）

    @Test
    fun reserveCapsBackgroundConcurrency() = runBlocking {
        // 许可 4、预留 1：后台最多 3 个进场，空出来的那个位留给交互。
        val gate = JsRuntimeThreads.DynamicGate(4, 1)
        val counter = Counter()
        val jobs = (1..6).map {
            async(Dispatchers.Default) {
                gate.acquire(interactive = false)
                counter.enter()
                delay(30)
                counter.leave()
                gate.release()
            }
        }
        jobs.awaitAll()
        assertEquals("预留 1 时后台并发应被限制在 3", 3, counter.maxValue())
    }

    @Test
    fun interactiveCanUseFullPermits() = runBlocking {
        // 交互不受预留限制：许可 4 时能同时进 4 个。
        val gate = JsRuntimeThreads.DynamicGate(4, 1)
        val counter = Counter()
        val jobs = (1..6).map {
            async(Dispatchers.Default) {
                gate.acquire(interactive = true)
                counter.enter()
                delay(30)
                counter.leave()
                gate.release()
            }
        }
        jobs.awaitAll()
        assertEquals("交互任务应可用满 4 个许可", 4, counter.maxValue())
    }

    @Test
    fun interactiveJumpsAheadOfQueuedBackground() = runBlocking {
        // 许可占满后，后台先排队、交互后到场：释放一个位时应先放交互。
        // 这是「切剧不等预热」的核心——后台即便先到，也不能把位抢光。
        val single = Dispatchers.Default.limitedParallelism(1)
        val gate = JsRuntimeThreads.DynamicGate(2, 0)
        gate.acquire(false)
        gate.acquire(false) // 许可占满

        val order = mutableListOf<String>()
        val bg = (1..2).map { i ->
            async(single) {
                gate.acquire(false)
                synchronized(order) { order.add("bg$i") }
                gate.release()
            }
        }
        delay(100)
        val interactive = async(single) {
            gate.acquire(true)
            synchronized(order) { order.add("interactive") }
            gate.release()
        }
        delay(100)

        gate.release() // 腾出一个位
        delay(100)
        assertEquals("先放行的必须是交互任务", "interactive", order.first())

        gate.release()
        gate.release()
        withTimeout(2000) { (bg + interactive).awaitAll() }
        Unit
    }

    @Test
    fun reserveAbovePermitsKeepsOneBackgroundSlot() = runBlocking {
        // 预留 5 > 许可 2 时钳制为 1，否则后台永远进不来（预热、翻页全停）。
        val gate = JsRuntimeThreads.DynamicGate(2, 5)
        var entered = false
        val job = async(Dispatchers.Default) {
            gate.acquire(false)
            entered = true
            gate.release()
        }
        withTimeout(1000) { job.await() }
        assertTrue("预留不得把后台饿死，至少要能进 1 个", entered)
    }

    @Test
    fun clearingReserveRestoresBackgroundCapacity() = runBlocking {
        // 离开推荐放映后 reserve 归零，后台恢复到满额并发。
        val gate = JsRuntimeThreads.DynamicGate(3, 2)
        gate.setLimits(3, 0)
        val counter = Counter()
        val jobs = (1..5).map {
            async(Dispatchers.Default) {
                gate.acquire(false)
                counter.enter()
                delay(30)
                counter.leave()
                gate.release()
            }
        }
        jobs.awaitAll()
        assertEquals("预留归零后后台应恢复到 3 路", 3, counter.maxValue())
    }

    @Test
    fun raisingReserveSqueezesNewBackgroundTasks() = runBlocking {
        // 运行中开预留：已在跑的 3 个后台不受影响，但新的后台要等到降到上限以内。
        val gate = JsRuntimeThreads.DynamicGate(3, 0)
        repeat(3) { gate.acquire(false) }
        gate.setLimits(3, 1) // 后台上限变成 2，当前已有 3 个在途

        val late = async(Dispatchers.Default) {
            gate.acquire(false)
            gate.release()
        }
        delay(100)
        assertTrue("超额时新后台请求必须等待", !late.isCompleted)

        gate.release() // inUse=2，仍在上限上
        delay(80)
        assertTrue("仍在上限时不得放行", !late.isCompleted)

        gate.release() // inUse=1 < 2，放行
        withTimeout(1000) { late.await() }
        gate.release()
    }
}
