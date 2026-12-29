package com.hongguotv.nativeapp.ui.data

import android.content.Context
import android.os.Looper
import com.hongguotv.nativeapp.AppUpdateInstaller
import com.hongguotv.nativeapp.LanHub
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Issue #53：通知锁必须在异步任务启动前就绪，并保持原有队列语义。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppViewModelNoticeTest {

    private val app get() = RuntimeEnvironment.getApplication()
    private val created = mutableListOf<AppViewModel>()

    @Before
    fun setUp() {
        app.getSharedPreferences("native-library-v1", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("jsBootstrappedOnce", true)
            .commit()
    }

    @After
    fun tearDown() {
        created.toList().forEach { destroy(it) }
        created.clear()
        runCatching {
            AppUpdateInstaller::class.java.getDeclaredField("lastRestoreNotice")
                .apply { isAccessible = true }
                .set(AppUpdateInstaller, null)
        }
    }

    private fun createVm(restoreNotice: String? = null): AppViewModel {
        if (restoreNotice != null) {
            AppUpdateInstaller::class.java.getDeclaredField("lastRestoreNotice")
                .apply { isAccessible = true }
                .set(AppUpdateInstaller, restoreNotice)
        }
        return AppViewModel(app).also { created += it }
    }

    private fun destroy(vm: AppViewModel) {
        created.remove(vm)
        runCatching { vm.clearToast() }
        runCatching {
            AppViewModel::class.java.getDeclaredMethod("onCleared")
                .apply { isAccessible = true }
                .invoke(vm)
        }
    }

    private fun idleMain() {
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private fun advanceMain(ms: Long) {
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)
    }

    private fun waitUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            idleMain()
            if (condition()) return
            Thread.sleep(20L)
        }
        idleMain()
        assertTrue("等待条件超时", condition())
    }

    @Test
    fun `构造期间启动的异步通知与 startBoot 状态在成员初始化后才可安全访问`() {
        val vm = createVm(restoreNotice = "旧安装包恢复失败，已保留备份")

        // init 内会同步调用 startBoot()，该标志不能被 init 之后的属性初始化器重置为 false。
        val bootStarted = AppViewModel::class.java.getDeclaredField("bootStarted")
            .apply { isAccessible = true }
            .getBoolean(vm)
        assertTrue("startBoot 状态被初始化顺序重置", bootStarted)

        waitUntil { vm.state.value.toast == "旧安装包恢复失败，已保留备份" }
        assertEquals(NoticeKind.ERROR, vm.state.value.toastKind)
        assertTrue(LanHub.get(app).hooks != null)
    }

    @Test
    fun `通知按顺序展示且相同文案去重并按时自动消失`() {
        val vm = createVm()
        vm.clearToast()
        idleMain()
        val base = vm.state.value.settingsRevision

        vm.toast("保存成功", NoticeKind.SUCCESS)
        vm.toast("保存成功", NoticeKind.SUCCESS)
        idleMain()
        assertEquals("保存成功", vm.state.value.toast)
        assertEquals(NoticeKind.SUCCESS, vm.state.value.toastKind)
        assertEquals(base + 1, vm.state.value.settingsRevision)

        // SUCCESS 原有 3000ms 自动消失规则不变。
        advanceMain(2_900)
        assertEquals("保存成功", vm.state.value.toast)
        advanceMain(200)
        idleMain()
        assertNull(vm.state.value.toast)
    }

    @Test
    fun `快速连续提示排队展示且队列最多保留四条不覆盖当前提示`() {
        val vm = createVm()
        vm.clearToast()
        idleMain()

        vm.toast("第一条成功", NoticeKind.SUCCESS)
        vm.toast("第二条普通", NoticeKind.INFO)
        vm.toast("第三条失败", NoticeKind.ERROR)
        vm.toast("第四条普通", NoticeKind.INFO)
        vm.toast("第五条普通", NoticeKind.INFO)
        vm.toast("第六条普通", NoticeKind.INFO)
        idleMain()

        // 当前展示第一条；待展示队列容量为 4，超出的最早排队项被挤出。
        assertEquals("第一条成功", vm.state.value.toast)
        advanceMain(3_100)
        assertEquals("第三条失败", vm.state.value.toast)
        assertEquals(NoticeKind.ERROR, vm.state.value.toastKind)
        advanceMain(3_700)
        assertEquals("第四条普通", vm.state.value.toast)
        assertEquals(NoticeKind.INFO, vm.state.value.toastKind)
        advanceMain(2_500)
        assertEquals("第五条普通", vm.state.value.toast)
        advanceMain(2_500)
        assertEquals("第六条普通", vm.state.value.toast)
        advanceMain(2_500)
        idleMain()
        assertNull(vm.state.value.toast)
    }

    @Test
    fun `并发线程快速连续提示不崩溃且全部自动消失`() {
        val vm = createVm()
        vm.clearToast()
        idleMain()
        val failure = AtomicReference<Throwable?>()
        val start = CountDownLatch(1)
        val threads = (0 until 8).map { index ->
            Thread {
                try {
                    start.await()
                    vm.toast("并发提示$index", NoticeKind.INFO)
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                }
            }.also { it.start() }
        }
        start.countDown()
        threads.forEach { it.join(5_000L) }
        assertNull(failure.get())
        idleMain()
        // 逐条走过自动消失计时，确认并发入队后队列仍能全部排空。
        repeat(6) { advanceMain(2_500) }
        idleMain()
        assertNull(vm.state.value.toast)
    }

    @Test
    fun `LAN钩子可立即处理投播且开播序号已初始化`() {
        val vm = createVm()
        val hooks = checkNotNull(LanHub.get(app).hooks)
        val failure = AtomicReference<Throwable?>()
        val thread = Thread {
            try {
                hooks.acceptHandoff(
                    com.hongguotv.core.LanModels.Playback(
                        seriesId = "series-init-order",
                        title = "初始化顺序回归",
                        episodeId = "ep-2",
                        episodeIndex = 1,
                        episodeCount = 2,
                        positionMs = 12_345L,
                        episodes = listOf("ep-1", "ep-2"),
                    ),
                )
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            }
        }
        thread.start()
        thread.join(5_000L)
        assertNull(failure.get())
        val open = checkNotNull(vm.state.value.lanOpen)
        assertEquals("series-init-order", open.series.id)
        assertEquals(1, open.episodeIndex)
        assertEquals(12_345L, open.positionMs)
        assertTrue("开播序号应已初始化并递增", open.nonce > 0L)
    }

    @Test
    fun `销毁只解绑本实例安装的LAN钩子不覆盖新实例`() {
        val first = createVm()
        val firstHooks = LanHub.get(app).hooks
        assertTrue(firstHooks != null)

        val second = createVm()
        val secondHooks = LanHub.get(app).hooks
        assertTrue(secondHooks != null)
        assertTrue("新实例应安装自己的钩子", secondHooks !== firstHooks)

        // 旧实例稍后销毁时不能清掉新实例已经注册的钩子。
        destroy(first)
        assertTrue("旧实例销毁误清了新实例钩子", LanHub.get(app).hooks === secondHooks)

        destroy(second)
        assertNull("当前实例销毁后应解绑全部钩子", LanHub.get(app).hooks)
    }
}
