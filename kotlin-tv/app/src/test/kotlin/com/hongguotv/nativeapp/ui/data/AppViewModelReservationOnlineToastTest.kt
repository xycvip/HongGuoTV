package com.hongguotv.nativeapp.ui.data

import android.os.Looper
import com.hongguotv.core.Detail
import com.hongguotv.core.JsContent
import com.hongguotv.core.JsContentGateway
import com.hongguotv.core.LocalReservation
import com.hongguotv.core.SeasonEntry
import com.hongguotv.core.Series
import com.hongguotv.nativeapp.DeviceFormDetector
import com.hongguotv.nativeapp.DeviceFormPrefs
import com.hongguotv.nativeapp.DisplayMode
import com.hongguotv.nativeapp.Library
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit

/** 预约剧上线提醒由自动弹窗改为统一 toast 队列：合并文案、独立去重、保持原有未读语义。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppViewModelReservationOnlineToastTest {

    private val app get() = RuntimeEnvironment.getApplication()
    private var vm: AppViewModel? = null
    private val previousGateway = JsContent.gateway

    private fun fakeGateway(): JsContentGateway = Proxy.newProxyInstance(
        JsContentGateway::class.java.classLoader,
        arrayOf(JsContentGateway::class.java),
    ) { _, method, args ->
        when (method.name) {
            "detail" -> {
                val id = args!![0] as String
                Detail(Series(id = id, title = "空分集"), emptyList())
            }
            "seasons" -> emptyList<SeasonEntry>()
            "searchCandidates" -> emptyList<Series>()
            else -> when (method.returnType) {
                java.lang.Boolean.TYPE -> false
                java.lang.Integer.TYPE -> 0
                java.lang.Long.TYPE -> 0L
                java.lang.Void.TYPE -> Unit
                else -> null
            }
        }
    } as JsContentGateway

    @Before
    fun setUp() {
        app.getSharedPreferences("native-library-v1", android.content.Context.MODE_PRIVATE)
            .edit().clear().putBoolean("jsBootstrappedOnce", true).commit()
        app.getSharedPreferences("compose-account-v1", android.content.Context.MODE_PRIVATE)
            .edit().clear().commit()
        app.getSharedPreferences(DeviceFormPrefs.PREFS_NAME, android.content.Context.MODE_PRIVATE)
            .edit().clear().commit()
        DeviceFormDetector.resetForTest()
        runCatching {
            Library::class.java.getDeclaredField("processPersistence")
                .apply { isAccessible = true }.set(null, null)
        }
        JsContent.gateway = fakeGateway()
        runCatching {
            com.hongguotv.nativeapp.AppUpdateInstaller::class.java.getDeclaredField("lastRestoreNotice")
                .apply { isAccessible = true }.set(com.hongguotv.nativeapp.AppUpdateInstaller, null)
        }
        vm = AppViewModel(app)
        waitUntil { vm!!.library.isLoaded }
        // 建立冷启动基线（此时库为空），后续新增预约才属于「本次新检测到上线」。
        idleMain()
        vm!!.checkOnlineReservations()
        idleMain()
    }

    @After
    fun tearDown() {
        val model = vm
        vm = null
        if (model != null) {
            runCatching {
                AppViewModel::class.java.getDeclaredField("reservationMappingJob")
                    .apply { isAccessible = true }.get(model)
                    .let { (it as? kotlinx.coroutines.Job)?.cancel() }
            }
            runCatching { AppViewModel::class.java.getMethod("clear").invoke(model) }
            runCatching { model.library.closeAndAwait() }
        }
        idleMain()
        runCatching {
            com.hongguotv.nativeapp.AppUpdateInstaller::class.java.getDeclaredField("lastRestoreNotice")
                .apply { isAccessible = true }.set(com.hongguotv.nativeapp.AppUpdateInstaller, null)
        }
        app.getSharedPreferences(DeviceFormPrefs.PREFS_NAME, android.content.Context.MODE_PRIVATE)
            .edit().clear().commit()
        DeviceFormDetector.resetForTest()
        JsContent.gateway = previousGateway
    }

    private fun idleMain() = Shadows.shadowOf(Looper.getMainLooper()).idle()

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

    @Suppress("UNCHECKED_CAST")
    private fun queuedNotices(): List<String> =
        (AppViewModel::class.java.getDeclaredField("noticeQueue")
            .apply { isAccessible = true }.get(vm) as ArrayDeque<Pair<String, *>>)
            .map { it.first }

    /** 推进主线程调度，让现有 toast 队列按原有自动消失机制收尾。 */
    private fun awaitToastDismissed() {
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(4_000L, TimeUnit.MILLISECONDS)
        idleMain()
        assertNull("现有 toast 应自动消失", vm!!.state.value.toast)
    }

    private fun addDueReservation(id: String, title: String, publishAt: Long): LocalReservation =
        vm!!.library.upsertLocalReservation(
            series = Series(id = id, title = title),
            publishAt = publishAt,
        )

    @Test
    fun `一部剧上线只出现一条含剧名的手机入口通知且保持未读`() {
        val model = vm!!
        val past = System.currentTimeMillis() - 1_000L
        addDueReservation("9100000000000000001", "测试剧甲", past)

        model.checkOnlineReservations()
        idleMain()

        assertEquals("《测试剧甲》已上线，请前往「我的 - 预约」查看", model.state.value.toast)
        assertTrue("合并一条通知，不应排队逐部提醒", queuedNotices().isEmpty())
        val row = model.library.localReservation("9100000000000000001")!!
        assertEquals("通知不能写入已读字段", 0L, row.notifiedAt)
        assertTrue("通知不等于已读，仍应处于待提醒状态", row.pendingOnlineAlert())

        // 通知自动消失后，预约仍保持未读；下一分钟轮询与刷新不得重复提醒。
        awaitToastDismissed()
        repeat(3) { model.checkOnlineReservations(); model.refreshLibraryState(); idleMain() }
        assertNull(model.state.value.toast)
        assertTrue(queuedNotices().isEmpty())
        assertEquals(0L, model.library.localReservation("9100000000000000001")!!.notifiedAt)
    }

    @Test
    fun `三部剧同时上线只出现一条显示3部的合并通知`() {
        val model = vm!!
        val past = System.currentTimeMillis() - 1_000L
        addDueReservation("9100000000000000011", "测试剧一", past - 2_000L)
        addDueReservation("9100000000000000012", "测试剧二", past - 1_000L)
        addDueReservation("9100000000000000013", "测试剧三", past)

        model.checkOnlineReservations()
        idleMain()

        assertEquals("你预约的 3 部剧集已上线，请前往「我的 - 预约」查看", model.state.value.toast)
        assertTrue(queuedNotices().isEmpty())
        repeat(3) { model.checkOnlineReservations(); model.refreshLibraryState(); idleMain() }
        assertEquals("你预约的 3 部剧集已上线，请前往「我的 - 预约」查看", model.state.value.toast)
        assertTrue(queuedNotices().isEmpty())
        assertTrue(model.library.localReservations().all { it.notifiedAt == 0L })
    }

    @Test
    fun `TV与手机入口文案分别正确且空剧名有非空兜底`() {
        val model = vm!!
        val row = addDueReservation("9100000000000000021", "测试剧丙", System.currentTimeMillis() - 1_000L)
        assertEquals(
            "《测试剧丙》已上线，请前往「追剧 - 预约」查看",
            model.reservationOnlineToastText(listOf(row), "追剧 - 预约"),
        )
        assertEquals(
            "《测试剧丙》已上线，请前往「我的 - 预约」查看",
            model.reservationOnlineToastText(listOf(row), "我的 - 预约"),
        )
        assertEquals(
            "你预约的 2 部剧集已上线，请前往「追剧 - 预约」查看",
            model.reservationOnlineToastText(listOf(row, row.copy(series = Series("9100000000000000022", "测试剧丁"))), "追剧 - 预约"),
        )
        val blankTitle = row.copy(series = Series("9100000000000000023", "  "))
        assertEquals(
            "《未命名剧集》已上线，请前往「我的 - 预约」查看",
            model.reservationOnlineToastText(listOf(blankTitle), "我的 - 预约"),
        )
        assertNull(model.reservationOnlineToastText(emptyList(), "我的 - 预约"))

        // 强制 TV 界面模式后，真实检查链路应给出 TV 入口文案。
        DeviceFormPrefs.writeMode(app, DisplayMode.TV)
        model.acknowledgeReservationAlert("9100000000000000021")
        addDueReservation("9100000000000000024", "测试剧戊", System.currentTimeMillis() - 1_000L)
        model.checkOnlineReservations()
        idleMain()
        assertEquals("《测试剧戊》已上线，请前往「追剧 - 预约」查看", model.state.value.toast)
    }

    @Test
    fun `staleOnline分支与重复刷新只发一次通知不漏也不重`() {
        val model = vm!!
        val past = System.currentTimeMillis() - 1_000L
        addDueReservation("9100000000000000031", "测试剧己", past)
        // 此时 state.library.reservations 仍是旧列表，首次检查必然经过 staleOnline 分支。
        assertFalse(model.state.value.library.reservations.any { it.series.id == "9100000000000000031" })

        model.checkOnlineReservations()
        idleMain()
        assertEquals("《测试剧己》已上线，请前往「我的 - 预约」查看", model.state.value.toast)
        assertTrue(queuedNotices().isEmpty())

        awaitToastDismissed()
        repeat(4) { model.checkOnlineReservations(); model.refreshLibraryState(); idleMain() }
        assertNull(model.state.value.toast)
        assertTrue(queuedNotices().isEmpty())
        assertEquals(0L, model.library.localReservation("9100000000000000031")!!.notifiedAt)
    }

    @Test
    fun `冷启动时历史未读只建立基线不当作本次新上线通知`() {
        val model = vm!!
        val past = System.currentTimeMillis() - 1_000L
        addDueReservation("9100000000000000051", "历史未读剧", past)
        // 模拟进程刚启动、基线尚未建立：已有待提醒历史未读不得触发通知。
        AppViewModel::class.java.getDeclaredField("onlineAlertBaselineReady")
            .apply { isAccessible = true }.setBoolean(model, false)

        model.checkOnlineReservations()
        idleMain()
        assertNull("冷启动历史未读不应通知", model.state.value.toast)
        assertTrue(queuedNotices().isEmpty())

        repeat(3) { model.checkOnlineReservations(); model.refreshLibraryState(); idleMain() }
        assertNull(model.state.value.toast)
        val row = model.library.localReservation("9100000000000000051")!!
        assertEquals("通知去重不能写已读", 0L, row.notifiedAt)
        assertTrue("历史未读仍应在预约列表保持待提醒", row.pendingOnlineAlert())
    }

    @Test
    fun `同文案toast被去重吞掉时不记去重ID且下次检查可补发`() {
        val model = vm!!
        val past = System.currentTimeMillis() - 1_000L
        addDueReservation("9100000000000000061", "测试剧辛", past - 1_000L)
        addDueReservation("9100000000000000062", "测试剧壬", past)
        val text = "你预约的 2 部剧集已上线，请前往「我的 - 预约」查看"
        model.toast(text)
        idleMain()
        assertEquals(text, model.state.value.toast)

        model.checkOnlineReservations()
        idleMain()
        assertEquals("同文案正在显示时不应重复入队", text, model.state.value.toast)
        assertTrue(queuedNotices().isEmpty())

        awaitToastDismissed()
        model.checkOnlineReservations()
        idleMain()
        assertEquals("上一轮被吞掉的提醒应在下次检查补发", text, model.state.value.toast)

        awaitToastDismissed()
        model.checkOnlineReservations()
        idleMain()
        assertNull("补发后不应再重复通知", model.state.value.toast)
    }

    @Test
    fun `通知后用户已读操作与普通toast仍正常`() {
        val model = vm!!
        val id = "9100000000000000041"
        addDueReservation(id, "测试剧庚", System.currentTimeMillis() - 1_000L)
        model.checkOnlineReservations()
        idleMain()
        assertEquals("《测试剧庚》已上线，请前往「我的 - 预约」查看", model.state.value.toast)

        awaitToastDismissed()
        model.acknowledgeReservationAlert(id)
        idleMain()
        assertTrue(model.library.localReservation(id)!!.notifiedAt > 0L)
        assertFalse(model.library.localReservation(id)!!.pendingOnlineAlert())

        model.toast("普通提示")
        idleMain()
        assertEquals("普通提示", model.state.value.toast)
    }
}
