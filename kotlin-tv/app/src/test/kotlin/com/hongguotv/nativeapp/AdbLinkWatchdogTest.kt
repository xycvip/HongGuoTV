package com.hongguotv.nativeapp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 持锁 ADB 操作超时后必须释放互斥锁，避免一次阻塞 IO 让整个调试台永久假死。 */
class AdbLinkWatchdogTest {

    @Test
    fun `阻塞IO超时后释放锁并可继续操作`() = runBlocking {
        with(AdbLink) {
            val mutex = Mutex()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            try {
                val first = mutex.withAdbLock(
                    timeoutMs = 200L,
                    recover = false,
                    onTimeout = { "timeout" },
                    onLockWaitTimeout = { "lock-timeout" },
                ) {
                    entered.countDown()
                    // 模拟 Kadb 同步阻塞读永不返回
                    release.await(10, TimeUnit.SECONDS)
                    "done"
                }
                assertEquals("timeout", first)
                assertTrue(entered.await(1, TimeUnit.SECONDS))
                assertTrue(mutex.isLocked.not())

                // 旧阻塞线程尚未退出时，新操作也必须立即拿到锁
                val second = withContext(Dispatchers.IO) {
                    mutex.withAdbLock(
                        timeoutMs = 1_000L,
                        recover = false,
                        onTimeout = { "timeout" },
                        onLockWaitTimeout = { "lock-timeout" },
                    ) { "ok" }
                }
                assertEquals("ok", second)
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun `正常结果与异常原样透传`() = runBlocking {
        with(AdbLink) {
            val mutex = Mutex()
            val ok = mutex.withAdbLock(
                recover = false,
                onTimeout = { "timeout" },
                onLockWaitTimeout = { "lock-timeout" },
            ) { "value" }
            assertEquals("value", ok)

            val error = runCatching {
                mutex.withAdbLock(
                    recover = false,
                    onTimeout = { "timeout" },
                    onLockWaitTimeout = { "lock-timeout" },
                ) { error("boom") }
            }.exceptionOrNull()
            assertEquals("boom", error?.message)
            assertTrue(mutex.isLocked.not())
        }
    }
}
