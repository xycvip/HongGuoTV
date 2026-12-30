package com.hongguotv.nativeapp

import com.hongguotv.js.JsRuntimePressure
import com.hongguotv.nativeapp.ui.player.PlaybackDiagnostics
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** 验证进程级初始化后的默认异常处理器与单例安装态可被测试隔离规则完整恢复。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProcessStateIsolationTest {

    @get:Rule
    val isolation = ProcessStateIsolationRule()

    @Test
    fun `安装全局初始化后隔离规则恢复异常处理器与静态状态`() {
        val app = RuntimeEnvironment.getApplication()
        val before = Thread.getDefaultUncaughtExceptionHandler()
        var installedHandler: Thread.UncaughtExceptionHandler? = null

        isolation.apply(object : Statement() {
            override fun evaluate() {
                CrashReporter.install(app)
                PlaybackDiagnostics.initialize(app)
                JsRuntimePressure.attach(app)
                installedHandler = Thread.getDefaultUncaughtExceptionHandler()
            }
        }, Description.EMPTY).evaluate()

        assertNotSame("三个进程级初始化应接管默认异常处理器", before, installedHandler)
        assertSame("隔离规则应恢复测试前的默认异常处理器", before, Thread.getDefaultUncaughtExceptionHandler())

        // 安装态已清空：再次初始化应重新接管（不会被旧 installed 标志短路），且再次隔离仍可恢复。
        isolation.apply(object : Statement() {
            override fun evaluate() {
                CrashReporter.install(app)
                PlaybackDiagnostics.initialize(app)
                JsRuntimePressure.attach(app)
                assertNotSame(before, Thread.getDefaultUncaughtExceptionHandler())
            }
        }, Description.EMPTY).evaluate()
        assertSame(before, Thread.getDefaultUncaughtExceptionHandler())
    }
}
