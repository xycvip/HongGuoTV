// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.js

import com.dokar.quickjs.QuickJs
import com.hongguotv.core.JsConcurrency
import com.hongguotv.core.JsConcurrencySettings
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.ArrayDeque
import kotlin.coroutines.resume
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext

/**
 * QuickJS 专用线程池。
 *
 * 为什么要自建线程：Android 主线程与 [kotlinx.coroutines.Dispatchers.Default] 的线程栈默认
 * 只有 1MB（32 位进程更紧），而 [com.dokar.quickjs.QuickJs.maxStackSize] 设成了 4MB。
 * QuickJS 的栈溢出检查按「当前 SP − maxStackSize」算边界，边界落在真实栈底之下时检查永远
 * 不触发，稍深的调用链会直接越过线程栈 → SIGSEGV（崩溃点落在 JS_CallInternal /
 * js_async_function_resume），而不是抛出可捕获的异常。
 *
 * 这里给每个线程显式申请 8MB 栈，让 4MB 的 maxStackSize 真正生效：超限变成可捕获异常。
 */
internal object JsRuntimeThreads {
    /**
     * QuickJS runtime 初始化锁——只在**预热常驻池**时加锁，不覆盖脚本调用。
     *
     * 为什么 create 必须串行：quickjs-kt 1.0.18 的 native 层把 jclass 全局引用
     * （_cls_unit / _cls_ubyte_array 等）和 JavaVM 缓存放在**进程级 static 变量**里，
     * 且全程无锁。每次 QuickJs.create → initGlobals 会先 DeleteGlobalRef 旧引用再
     * NewGlobalRef 新的；close → clear_jni_refs_cache / clear_java_vm_cache 又会删同一批。
     * 两个 runtime 同时创建、或「一个创建另一个销毁」交错时，会对同一引用槽 ABA，
     * ART 直接 SIGABRT: "attempt to remove stale Global ... (should be ...)"。
     * 这是 native 崩溃，Kotlin 的 try/catch 和 runCatching 都挡不住。
     *
     * 稳定与并发如何兼得：create 全部集中在池预热阶段、在这把锁下串行完成；
     * 预热结束后进程级 static 槽不再变化，运行期只从池借还 runtime、不再 create/close，
     * evaluate 阶段对这些槽只读，于是池容量个 runtime 可以真正并发执行脚本。
     * 库内 jsMutex/interruptMutex 是实例级的，正好保护每个借出的 runtime。
     *
     * 锁的持有者必须是 [dispatcher] 上的协程：create 要在同一线程上下文，
     * 且 Mutex 的挂起不阻塞线程池里其他线程。
     */
    val runtimeGate = Mutex()

    private const val STACK_SIZE = 8L * 1024 * 1024
    private const val KEEP_ALIVE_SECONDS = 30L
    private val sequence = AtomicInteger(0)

    /**
     * 本进程的 runtime 池容量：启动时按已保存的「任务并发」档位决定（4 / 6 / 8），
     * 首次取用即固定。运行中改档位只写偏好，不重建本进程的池，重启后生效。
     *
     * 为什么不在运行中按新档位扩缩：quickjs-kt 的 JNI jclass 全局引用是进程级 static，
     * 运行期 create/close 会与其他正在 evaluate 的 runtime 发生引用 ABA（native SIGABRT）。
     * 因此 pool 只在启动预热阶段、[runtimeGate] 下串行建立；之后池大小不可变，只借还。
     */
    @Volatile private var poolCapacity: Int = 0
    @Volatile private var activeLevel: JsConcurrency? = null
    /** 实际建成的 runtime 数：堆余量不足时可能少于档位容量（只减不增，运行期绝不 create/close）。 */
    @Volatile private var poolSize: Int = 0

    /** 首次读档位时锁定池容量；之后即使设置页改了档位，本进程也沿用启动时的容量。 */
    private fun ensureCapacity(): Int {
        poolCapacity.takeIf { it > 0 }?.let { return it }
        synchronized(this) {
            if (poolCapacity == 0) {
                val level = JsConcurrencySettings.get()
                activeLevel = level
                poolCapacity = level.permits
            }
            return poolCapacity
        }
    }

    /**
     * 线程池大小跟随池容量：runtime 数 + 2 个余量，给 QuickJs 内部派发的微任务回调接手，
     * 避免自我阻塞（例如 4 路池 = 6 线程；8 路池 = 10 线程）。
     */
    private val executorLock = Any()
    @Volatile private var executor: ThreadPoolExecutor? = null

    private fun executor(): ThreadPoolExecutor {
        executor?.let { return it }
        synchronized(executorLock) {
            executor?.let { return it }
            val threadCount = ensureCapacity() + 2
            val created = ThreadPoolExecutor(
                threadCount,
                threadCount,
                KEEP_ALIVE_SECONDS,
                TimeUnit.SECONDS,
                LinkedBlockingQueue(),
            ) { runnable ->
                Thread(null, runnable, "hongguo-js-${sequence.incrementAndGet()}", STACK_SIZE).apply {
                    isDaemon = true
                }
            }.apply { allowCoreThreadTimeOut(true) }
            executor = created
            return created
        }
    }

    val dispatcher: CoroutineDispatcher = object : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            executor().execute(block)
        }
    }

    // ---------------------------------------------------------------- 常驻 runtime 池

    /** 单 runtime 内存上限，与 JsScriptRunner 保持一致（32 位进程地址空间紧张）。 */
    private const val MEMORY_LIMIT = 96L * 1024 * 1024
    /** 系统报告内存吃紧时收紧单 runtime 上限（只是上限，不预分配）。 */
    private const val PRESSURE_MEMORY_LIMIT = 64L * 1024 * 1024
    /** 创建下一个 runtime 前要求的最小堆余量；不足时停止扩池（已建实例不 close，避免 native 引用竞态）。 */
    private const val MIN_POOL_HEADROOM_BYTES = 40L * 1024 * 1024
    /** 内存压力信号有效期：60s 内没有新的 trim 回调即恢复正常并发。 */
    private const val PRESSURE_TTL_NS = 60_000_000_000L
    private const val TRIM_RUNNING_MODERATE = 5
    private const val TRIM_RUNNING_LOW = 10
    private const val TRIM_RUNNING_CRITICAL = 15
    private const val TRIM_BACKGROUND = 40
    private const val TRIM_MODERATE = 60
    private const val TRIM_COMPLETE = 80

    internal enum class MemoryPressure { NONE, LOW, CRITICAL }

    /**
     * 空闲 runtime 队列。借出 = receive，归还 = send；空时协程挂起，不阻塞线程。
     * 容量不设上限：实际数量由 [poolCapacity] 决定，闸门另行限制并发许可。
     * 池内 runtime 全程不 close（进程生命周期常驻），因此 native 的 clear_jni_refs_cache
     * 从不触发，static 槽在预热后完全冻结。
     */
    private val pool = Channel<QuickJs>(Channel.UNLIMITED)

    /**
     * 动态并发闸门：许可上限 = 启动时锁定的池容量，支持「交互优先」的预留。
     * 运行中不再随设置页改档：升档需重启，降档同样下次启动才反映到池大小。
     */
    private val gateLazy = lazy { DynamicGate(ensureCapacity()) }
    private val gate: DynamicGate by gateLazy

    /** 进程内所有 QuickJs.create 只发生在 ensurePool 里、且在此锁与 runtimeGate 下串行。 */
    private val initGate = Mutex()
    @Volatile private var poolReady = false

    /** 当前生效的交互预留数/许可数；初值 -1 保证首次 applyConcurrency 一定同步一次闸门。 */
    @Volatile private var appliedReserve: Int = -1
    @Volatile private var appliedPermits: Int = -1

    // ------------------------------------------------------------ 内存压力保护

    private val pressureLock = Any()
    @Volatile private var pressure: MemoryPressure = MemoryPressure.NONE
    @Volatile private var pressureAtNs: Long = 0L

    /** 把 Android onTrimMemory 级别映射成并发档压力；UI_HIDDEN 等非内存信号忽略。 */
    private fun pressureOfTrimLevel(level: Int): MemoryPressure = when {
        level >= TRIM_COMPLETE || level == TRIM_RUNNING_CRITICAL -> MemoryPressure.CRITICAL
        level == TRIM_RUNNING_MODERATE || level == TRIM_RUNNING_LOW ||
            level == TRIM_BACKGROUND || level == TRIM_MODERATE -> MemoryPressure.LOW
        else -> MemoryPressure.NONE
    }

    /**
     * 系统内存吃紧：降低有效并发许可并收紧后续创建上限，避免多路 QuickJS 同时把堆吃穿。
     * 不 close 已建 runtime（quickjs-kt JNI 静态槽竞态），只降闸门许可；压力信号 60s 自动过期。
     */
    fun onTrimMemory(level: Int) {
        val mapped = pressureOfTrimLevel(level)
        if (mapped == MemoryPressure.NONE) return
        synchronized(pressureLock) {
            if (mapped.ordinal >= pressure.ordinal || pressure == MemoryPressure.NONE) pressure = mapped
            pressureAtNs = System.nanoTime()
        }
        applyConcurrency()
        JsRuntimeDiagnostics.event(
            "JS_POOL_MEMORY_PRESSURE",
            mapOf(
                "trimLevel" to level,
                "pressure" to mapped.name,
                "configured" to ensureCapacity(),
                "poolSize" to poolSize,
                "permits" to effectivePermits(),
            ),
        )
    }

    private fun currentPressure(): MemoryPressure {
        val p = pressure
        if (p == MemoryPressure.NONE) return MemoryPressure.NONE
        if (System.nanoTime() - pressureAtNs >= PRESSURE_TTL_NS) {
            synchronized(pressureLock) {
                if (System.nanoTime() - pressureAtNs >= PRESSURE_TTL_NS) pressure = MemoryPressure.NONE
            }
            return MemoryPressure.NONE
        }
        return pressure
    }

    /** 压力下的有效许可：低压力减半（至少 2 路），临界压力收敛到 1~2 路。 */
    internal fun pressurePermits(capacity: Int, level: MemoryPressure): Int {
        val base = capacity.coerceAtLeast(1)
        return when (level) {
            MemoryPressure.NONE -> base
            MemoryPressure.LOW -> maxOf(2, base / 2).coerceAtMost(base)
            MemoryPressure.CRITICAL -> maxOf(1, base / 4).coerceAtMost(base)
        }
    }

    /** 仅测试用：清除内存压力状态与已应用闸门限制，避免用例间相互污染。 */
    internal fun resetPressureForTest() {
        synchronized(pressureLock) {
            pressure = MemoryPressure.NONE
            pressureAtNs = 0L
        }
        appliedReserve = -1
        appliedPermits = -1
    }

    private fun effectivePermits(): Int {
        val base = (if (poolReady) poolSize else ensureCapacity()).coerceAtLeast(1)
        return pressurePermits(base, currentPressure())
    }

    private fun heapHeadroomBytes(): Long = runCatching {
        val rt = Runtime.getRuntime()
        rt.maxMemory() - (rt.totalMemory() - rt.freeMemory())
    }.getOrDefault(Long.MAX_VALUE)

    /**
     * 同步交互预留与内存压力许可；档位本身启动后不变。
     * 每次借 runtime 前调用，因此进出推荐放映、内存压力升降在下一次调用即生效。
     */
    private fun applyConcurrency() {
        val reserve = JsConcurrencySettings.interactiveReserve()
        val permits = effectivePermits()
        if (reserve == appliedReserve && permits == appliedPermits) return
        appliedReserve = reserve
        appliedPermits = permits
        gate.setLimits(permits, reserve)
        JsRuntimeDiagnostics.event(
            "JS_CONCURRENCY_APPLIED",
            mapOf(
                "level" to (activeLevel?.key ?: JsConcurrency.BALANCED.key),
                "permits" to permits,
                "configured" to ensureCapacity(),
                "poolSize" to poolSize,
                "reserve" to reserve,
                "pressure" to currentPressure().name,
            ),
        )
    }

    /**
     * 许可上限可变、且支持「交互优先」的挂起式闸门，语义接近
     * [kotlinx.coroutines.sync.Semaphore]，但 permits 与预留数都可在运行期增减。
     * 挂起等待而非阻塞线程（线程池要留给 QuickJs 的微任务回调）。
     *
     * 两类调用走两条队列：
     *  - **交互**（播放取流）：可用满全部许可，永远排在后台之前；
     *  - **后台**（预热、翻页、补分集）：最多用到 `permits - reserve`。
     * 推荐放映期间把 reserve 置 1，等于给取流留了一个专属位：后台再忙，按一下切剧也不用
     * 排在十几条预热后面。reserve = 0 时退化成普通的 FIFO 闸门，行为和以前完全一致。
     *
     * 为什么需要两条队列而不是一个优先级队列：后台任务在 `await` 网络期间仍占着 runtime，
     * 只要它已经进场，高优先级也插不进去。真正有用的是「进场门槛」，所以后台的准入上界
     * 必须比交互低一档，而不是排在队首先后。
     */
    internal class DynamicGate(initial: Int, initialReserve: Int = 0) {
        private val lock = Any()
        private var permits = initial.coerceAtLeast(1)
        private var reserve = 0
        private var inUse = 0
        /** 等待者记录「是否已被授予」。授予与取消可能交错，必须成对归还 inUse。 */
        private class Waiter(val cont: CancellableContinuation<Unit>) {
            var granted: Boolean = false
            var cancelled: Boolean = false
        }
        private val interactiveWaiters = ArrayDeque<Waiter>()
        private val backgroundWaiters = ArrayDeque<Waiter>()

        init {
            reserve = clampReserve(initialReserve)
        }

        fun permits(): Int = synchronized(lock) { permits }

        fun inUseCount(): Int = synchronized(lock) { inUse }

        fun waitingCount(): Int = synchronized(lock) { interactiveWaiters.size + backgroundWaiters.size }

        /** 后台可用的上界：至少留 1 个，避免预留把后台彻底饿死。 */
        private fun backgroundLimitLocked(): Int = (permits - reserve).coerceAtLeast(1)

        private fun clampReserve(value: Int): Int = value.coerceIn(0, (permits - 1).coerceAtLeast(0))

        /**
         * 申请许可；满额时挂起排队。必须用可取消原语：脚本调用有 withTimeout，
         * 等待期间被取消若只是留下一个永不消费的 CompletableDeferred，后续 drain
         * 会把这个「僵尸 waiter」算作已授权（inUse++）却无人 release，许可逐步泄漏，
         * 最终 inUse 永久占满导致闸门死锁。suspendCancellableCoroutine 在取消时回调
         * 里把 cont 摘出队列，避免幽灵授权。
         */
        suspend fun acquire(interactive: Boolean = false) = suspendCancellableCoroutine<Unit> { cont ->
            val waiter = Waiter(cont)
            val immediate = synchronized(lock) {
                if (canEnterLocked(interactive)) {
                    inUse++
                    waiter.granted = true
                    true
                } else {
                    val queue = if (interactive) interactiveWaiters else backgroundWaiters
                    queue.addLast(waiter)
                    false
                }
            }
            cont.invokeOnCancellation {
                // 两个取消边界都要还许可，否则 inUse 泄漏、闸门逐步死锁：
                // 1) 仍在排队：只从队列摘除，尚未计数；
                // 2) drain 已授予并 inUse++，但调用方在恢复前被取消：冲减并补放行等待者。
                synchronized(lock) {
                    if (!waiter.cancelled) {
                        waiter.cancelled = true
                        if (!waiter.granted) {
                            interactiveWaiters.remove(waiter)
                            backgroundWaiters.remove(waiter)
                        } else {
                            inUse = (inUse - 1).coerceAtLeast(0)
                            drainWaitersLocked()
                        }
                    }
                }
            }
            if (immediate) cont.resume(Unit)
        }

        /**
         * 能否立即进场。交互只看总许可；后台还要受预留上界限制，且不能越过正在等待的交互
         * 任务抢位——否则后台一批任务同时到达时，交互仍要等它们跑完。
         */
        private fun canEnterLocked(interactive: Boolean): Boolean = if (interactive) {
            inUse < permits && interactiveWaiters.isEmpty()
        } else {
            inUse < backgroundLimitLocked() && interactiveWaiters.isEmpty() && backgroundWaiters.isEmpty()
        }

        fun release() {
            synchronized(lock) {
                // 先冲减持有数；降档后 inUse 可能短暂超过 permits，这里逐次收敛。
                // 再统一放行等待者：仅当未超对应上界时才唤醒。
                inUse = (inUse - 1).coerceAtLeast(0)
                drainWaitersLocked()
            }
        }

        fun setPermits(value: Int) {
            synchronized(lock) {
                permits = value.coerceAtLeast(1)
                reserve = clampReserve(reserve)
                drainWaitersLocked()
            }
        }

        /** 同时更新总许可与交互预留。预留变大时后台会被挤出，已在跑的调用不受影响。 */
        fun setLimits(newPermits: Int, newReserve: Int) {
            synchronized(lock) {
                permits = newPermits.coerceAtLeast(1)
                reserve = clampReserve(newReserve)
                drainWaitersLocked()
            }
        }

        /**
         * 放行等待者：先交互（可用满 total），再后台（受预留上界约束）。
         *
         * 顺序不能反：后台先放会让它把刚腾出来的位占掉，交互又得等下一轮。
         * 后台队列里排在前面的任务优先，保持 FIFO 不插队。
         */
        private fun drainWaitersLocked() {
            while (inUse < permits) {
                // pollFirst 是平台可空类型：队列非空时才取，取不到直接结束（不预扣 inUse）。
                val waiter = interactiveWaiters.pollFirst() ?: break
                if (waiter.cancelled) continue
                waiter.granted = true
                inUse++
                waiter.cont.resume(Unit)
            }
            val bgLimit = backgroundLimitLocked()
            while (inUse < bgLimit) {
                val waiter = backgroundWaiters.pollFirst() ?: break
                if (waiter.cancelled) continue
                waiter.granted = true
                inUse++
                waiter.cont.resume(Unit)
            }
        }
    }

    /**
     * 预热池：一次性串行创建 [poolCapacity] 个 runtime（由启动时的任务并发档位决定）。
     *
     * 双重锁：runtimeGate 防止与任何其它 create 路径（如旧的 canCompile）交错；
     * initGate + poolReady 保证只预热一次。全部 create 完成后 static 槽稳定，
     * 之后脚本调用、编译校验都只从池借还，运行期零 create/close。
     */
    suspend fun ensurePool() {
        if (poolReady) return
        initGate.withLock {
            if (poolReady) return
            val capacity = ensureCapacity()
            val created = ArrayList<QuickJs>(capacity)
            var stopReason = "complete"
            try {
                withContext(dispatcher) {
                    runtimeGate.withLock {
                        for (i in 0 until capacity) {
                            // 第一个 runtime 必须建出来保证功能可用；后续每个创建前检查堆余量，
                            // 余量不足就少建几个，绝不运行期 create/close（native 静态槽竞态）。
                            if (i > 0 && heapHeadroomBytes() < MIN_POOL_HEADROOM_BYTES) {
                                stopReason = "heap_headroom"
                                break
                            }
                            val js = QuickJs.create(dispatcher)
                            runCatching {
                                js.memoryLimit = if (currentPressure() == MemoryPressure.NONE) {
                                    MEMORY_LIMIT
                                } else PRESSURE_MEMORY_LIMIT
                                js.maxStackSize = 4L * 1024 * 1024
                            }.onFailure { failure ->
                                runCatching { js.close() }
                                throw failure
                            }
                            created += js
                        }
                    }
                }
            } catch (failure: Throwable) {
                // 初始化事务回滚：半成品绝不进池，避免下次重试又建 capacity 个导致池超容；
                // close 与 create 同样在 runtimeGate + dispatcher 下串行，避免 native 引用 ABA。
                withContext(NonCancellable) {
                    withContext(dispatcher) {
                        runtimeGate.withLock {
                            created.forEach { js -> runCatching { js.close() } }
                        }
                    }
                }
                JsRuntimeDiagnostics.event(
                    "JS_POOL_INIT_FAILED",
                    mapOf(
                        "capacity" to capacity,
                        "created" to created.size,
                        "failureType" to failure.javaClass.name,
                    ),
                )
                throw failure
            }
            poolSize = created.size
            created.forEach { pool.trySend(it) }
            poolReady = true
            appliedPermits = -1
            applyConcurrency()
            JsRuntimeDiagnostics.event(
                "JS_POOL_READY",
                mapOf(
                    "size" to created.size,
                    "configured" to capacity,
                    "stopped" to stopReason,
                    "level" to (activeLevel?.key ?: JsConcurrency.BALANCED.key),
                    "pressure" to currentPressure().name,
                ),
            )
        }
    }

    /** 借一个 runtime；借用者对它有独占使用权，用完必须 [recycle]。 */
    /**
     * 借一个 runtime。
     *
     * [interactive] = true 表示「用户按下就要出结果」的调用（播放取流），可占用闸门的
     * 交互预留位，不用排在后台预热后面。其余调用一律走后台队列。
     */
    suspend fun borrow(interactive: Boolean = false): QuickJs {
        var startedNs = 0L
        var acquired = false
        var handedOff = false
        try {
            ensurePool()
            applyConcurrency()
            // 等待指标只统计闸门排队与取实例耗时，不把首次建池的冷启动时间算进去。
            startedNs = System.nanoTime()
            gate.acquire(interactive)
            acquired = true
            val js = pool.receive()
            handedOff = true
            recordBorrowSuccess(System.nanoTime() - startedNs)
            return js
        } catch (failure: Throwable) {
            // 调用方主动取消（切页/超时）不是池故障，不计入失败率。
            if (failure !is CancellationException) borrowFailures.incrementAndGet()
            throw failure
        } finally {
            // 拿到许可后若在取池中实例的挂起点被取消，许可必须归还；成功借出后由 recycle 归还。
            if (acquired && !handedOff) gate.release()
        }
    }

    /** 归还 runtime。超时/异常同样归还——官方支持中断后复用，下次借出会重建 globalThis。 */
    fun recycle(js: QuickJs) {
        pool.trySend(js)
        gate.release()
    }

    // ------------------------------------------------------------ 池指标（P2 监控）

    private val borrowedCount = AtomicLong(0L)
    private val borrowFailures = AtomicLong(0L)
    private val callTimeouts = AtomicLong(0L)
    private val totalWaitNs = AtomicLong(0L)
    private val maxWaitNs = AtomicLong(0L)

    private fun recordBorrowSuccess(waitNs: Long) {
        val safeWait = waitNs.coerceAtLeast(0L)
        totalWaitNs.addAndGet(safeWait)
        maxWaitNs.accumulateAndGet(safeWait) { old, value -> if (value > old) value else old }
        val count = borrowedCount.incrementAndGet()
        if (count % STATS_SAMPLE_INTERVAL == 0L) {
            JsRuntimeDiagnostics.event("JS_POOL_STATS", stats().toEventMap())
        }
    }

    /** 脚本调用超时计一次失败：和 borrow 等待失败一起构成池失败率。 */
    fun noteCallTimeout() {
        callTimeouts.incrementAndGet()
    }

    fun stats(): JsRuntimePoolStats {
        val gateReady = gateLazy.isInitialized()
        val permits = appliedPermits.takeIf { it > 0 } ?: effectivePermits()
        val borrowed = borrowedCount.get()
        val failures = borrowFailures.get()
        val timeouts = callTimeouts.get()
        return JsRuntimePoolStats(
            configuredCapacity = ensureCapacity(),
            poolSize = if (poolReady) poolSize else 0,
            permits = permits,
            inUse = if (gateReady) gate.inUseCount() else 0,
            waiting = if (gateReady) gate.waitingCount() else 0,
            borrowed = borrowed,
            borrowFailures = failures,
            timeouts = timeouts,
            totalWaitMs = totalWaitNs.get() / 1_000_000L,
            maxWaitMs = maxWaitNs.get() / 1_000_000L,
            pressure = currentPressure().name,
        )
    }

    private const val STATS_SAMPLE_INTERVAL = 50L
}

/** QuickJS 池运行指标：容量、等待时间与失败率，供诊断/压测采样。 */
data class JsRuntimePoolStats(
    val configuredCapacity: Int,
    val poolSize: Int,
    val permits: Int,
    val inUse: Int,
    val waiting: Int,
    val borrowed: Long,
    val borrowFailures: Long,
    val timeouts: Long,
    val totalWaitMs: Long,
    val maxWaitMs: Long,
    val pressure: String,
) {
    val failureRate: Double
        get() {
            val total = borrowed + borrowFailures + timeouts
            return if (total <= 0L) 0.0 else (borrowFailures + timeouts).toDouble() / total
        }

    fun toEventMap(): Map<String, Any?> = mapOf(
        "configured" to configuredCapacity,
        "poolSize" to poolSize,
        "permits" to permits,
        "inUse" to inUse,
        "waiting" to waiting,
        "borrowed" to borrowed,
        "borrowFailures" to borrowFailures,
        "timeouts" to timeouts,
        "avgWaitMs" to if (borrowed > 0) totalWaitMs / borrowed else 0L,
        "totalWaitMs" to totalWaitMs,
        "maxWaitMs" to maxWaitMs,
        "failureRate" to "%.3f".format(java.util.Locale.US, failureRate),
        "pressure" to pressure,
    )
}

/**
 * 首帧闸门：对齐官方 `firstFramePrepareTimeout` 的「主路优先」思路，且更严格——
 * 冷起播第一集首帧出画前，所有后台 JS 调用（详情、弹幕、账号、目录、搜索、剧场、
 * 剧内地址预热）一律挂起，让首集 `resolveMedia` 独占 JS 运行时与弱网出口带宽。
 *
 * 17:19 弱网实测：首集取流 POST 与 5 路后台预热同时发出，3 个 POST 均分带宽各耗 6.7s，
 * 首帧拖到 9.4s。闸门只挡后台，交互取流（[JsPriority.INTERACTIVE]）始终立即放行。
 *
 * 由 PlayerSession 在冷起播 prepare 时 [hold]、主路 FIRST_FRAME_RENDERED 时 [open]；
 * 12s 超时兜底自动放开，避免首帧失败时把列表/账号/弹幕永久卡住。
 */
object JsFirstFrameGate {
    private const val MAX_HOLD_MS = 12_000L

    /**
     * 会话闸门凭证：每次 [hold] 产生唯一令牌，只有持有者本人能解除自己的挂起。
     * 同进程可能有多个播放会话重叠（快速切剧/返回再进），旧会话释放绝不能放行新会话。
     */
    class Ticket internal constructor(internal val id: Long)

    private val lock = Any()
    /** ticket.id -> 挂起开始时刻（单调毫秒）。每个持有者独立计时、独立超时。 */
    private val holds = LinkedHashMap<Long, Long>()
    private var nextId = 0L
    /** 放行后的后台宽限期：首帧刚出来时先让交互取流/邻槽首帧跑一会儿，后台 JS 稍后进场。 */
    @Volatile private var backgroundGraceUntil = 0L

    private fun nowMs(): Long = System.nanoTime() / 1_000_000L

    /** 注册一个挂起者；返回的令牌必须交回 [open] 才能解除本次挂起。 */
    fun hold(): Ticket = synchronized(lock) {
        val ticket = Ticket(++nextId)
        holds[ticket.id] = nowMs()
        ticket
    }

    /**
     * 解除 [ticket] 对应的挂起；只有持票会话能解除自己的挂起，其它会话的挂起不受影响。
     * 传 null 或重复调用是安全的 no-op；[graceMs] 是全局后台宽限提示，不影响仍被持有的挂起。
     */
    fun open(ticket: Ticket?, graceMs: Long = 0L) {
        if (ticket != null) synchronized(lock) { holds.remove(ticket.id) }
        if (graceMs > 0L) {
            val until = nowMs() + graceMs
            if (until > backgroundGraceUntil) backgroundGraceUntil = until
        }
    }

    private fun pruneLocked(now: Long) {
        val iterator = holds.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (now - entry.value >= MAX_HOLD_MS) iterator.remove()
        }
    }

    /** 当前仍有效的挂起数（到期持有者会被清理）。 */
    internal fun activeHoldCount(nowMs: Long = nowMs()): Int = synchronized(lock) {
        pruneLocked(nowMs)
        holds.size
    }

    internal fun owns(ticket: Ticket?): Boolean = ticket != null && synchronized(lock) {
        pruneLocked(nowMs())
        holds.containsKey(ticket.id)
    }

    internal fun resetForTest() {
        synchronized(lock) { holds.clear() }
        backgroundGraceUntil = 0L
    }

    private fun isHeld(): Boolean = synchronized(lock) {
        pruneLocked(nowMs())
        holds.isNotEmpty()
    }

    suspend fun awaitIfBackground(interactive: Boolean) {
        if (interactive) return
        while (isHeld()) {
            delay(40L)
        }
        while (nowMs() < backgroundGraceUntil) {
            delay(40L)
        }
    }
}
