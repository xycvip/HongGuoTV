package com.hongguotv.nativeapp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** 图标 worker 状态机：缓存优先、失败后队列继续、主动操作暂停与离开页面清队。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AdbConsoleIconFlowTest {

    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        AdbConsole.cancelPendingIcons()
    }

    private fun waitUntil(timeoutMs: Long = 4_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20L)
        }
        assertTrue("等待条件超时", condition())
    }

    @Test
    fun `已有图标缓存优先命中且不进入传输队列`() {
        val dir = File(app.cacheDir, "adb-icons").apply { mkdirs() }
        File(dir, "cached.pkg.png").writeBytes(byteArrayOf(1, 2, 3))
        assertNotNull(AdbConsole.cachedAppIcon(app, "cached.pkg"))
        AdbConsole.requestAppIcon(app, "cached.pkg")
        assertFalse(AdbConsole.iconQueue.contains("cached.pkg"))
        assertFalse(AdbConsole.iconBusy.value)
    }

    @Test
    fun `单个图标加载失败后队列与运行状态复位后续任务仍能继续`() {
        AdbConsole.requestAppIcon(app, "icon.fail.first")
        waitUntil { !AdbConsole.iconBusy.value && !AdbConsole.iconQueue.contains("icon.fail.first") }
        AdbConsole.requestAppIcon(app, "icon.fail.second")
        waitUntil { !AdbConsole.iconBusy.value && !AdbConsole.iconQueue.contains("icon.fail.second") }
        assertFalse(AdbConsole.iconBusy.value)
    }

    @Test
    fun `主动操作暂停期间不执行图标任务暂停结束后自动续跑`() {
        AdbConsole.pauseIconLoadingForUser(600L)
        AdbConsole.requestAppIcon(app, "icon.paused")
        assertTrue(AdbConsole.iconQueue.contains("icon.paused"))
        Thread.sleep(150L)
        // 暂停未结束，请求仍留在队列，不会被 worker 取走占用 ADB 通道。
        assertTrue(AdbConsole.iconQueue.contains("icon.paused"))
        waitUntil { !AdbConsole.iconBusy.value && !AdbConsole.iconQueue.contains("icon.paused") }
    }

    @Test
    fun `离开页面清空尚未开始的图标任务`() {
        AdbConsole.pauseIconLoadingForUser(600L)
        AdbConsole.requestAppIcon(app, "icon.leaving.a")
        AdbConsole.requestAppIcon(app, "icon.leaving.b")
        AdbConsole.cancelPendingIcons()
        assertFalse(AdbConsole.iconQueue.contains("icon.leaving.a"))
        assertFalse(AdbConsole.iconQueue.contains("icon.leaving.b"))
        assertFalse(AdbConsole.iconBusy.value)
        Thread.sleep(700L)
    }
}
