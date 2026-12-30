package com.hongguotv.nativeapp

import com.hongguotv.js.JsRuntimePressure
import com.hongguotv.nativeapp.ui.player.PlaybackDiagnostics
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

/**
 * JVM 单测的进程级状态隔离：快照默认未捕获异常处理器，测试结束后恢复处理器并
 * 清理 CrashReporter / PlaybackDiagnostics / JsRuntimePressure 持有的静态 Context 与回调，
 * 避免启动过 Activity 的测试污染后续测试。正式版初始化链路不受影响。
 */
class ProcessStateIsolationRule : TestRule {
    override fun apply(base: Statement, description: Description): Statement = object : Statement() {
        override fun evaluate() {
            val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
            try {
                base.evaluate()
            } finally {
                PlaybackDiagnostics.resetForTest()
                CrashReporter.resetForTest()
                JsRuntimePressure.resetForTest()
                Thread.setDefaultUncaughtExceptionHandler(previousHandler)
            }
        }
    }
}
