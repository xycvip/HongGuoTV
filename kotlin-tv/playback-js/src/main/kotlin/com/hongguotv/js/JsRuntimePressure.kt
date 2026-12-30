// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.js

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration

/**
 * QuickJS runtime 池的对外压力/指标入口。
 *
 * 进程级注册一次系统内存回调：onTrimMemory 时降低有效并发许可、收紧后续创建上限，
 * 避免多路 QuickJS 同时把堆吃穿；压力信号 60s 自动过期，恢复正常并发。
 * 不重建/关闭已建 runtime（quickjs-kt 的 native 静态槽竞态），只调节闸门许可。
 */
object JsRuntimePressure {
    @Volatile
    private var installed = false
    private var attachedApp: Context? = null
    private var registeredCallback: ComponentCallbacks2? = null

    /** 进程级注册；重复调用安全。 */
    fun attach(context: Context) {
        if (installed) return
        synchronized(this) {
            if (installed) return
            val app = context.applicationContext
            runCatching {
                val callback = object : ComponentCallbacks2 {
                    override fun onTrimMemory(level: Int) {
                        JsRuntimeThreads.onTrimMemory(level)
                    }

                    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
                    override fun onLowMemory() {
                        JsRuntimeThreads.onTrimMemory(80)
                    }

                    override fun onConfigurationChanged(newConfig: Configuration) = Unit
                }
                app.registerComponentCallbacks(callback)
                attachedApp = app
                registeredCallback = callback
                installed = true
            }
        }
    }

    /** 仅用于 JVM 单测隔离：注销进程级内存回调并清掉持有的 Context，不触碰正式版行为。 */
    fun resetForTest() {
        synchronized(this) {
            val app = attachedApp
            val callback = registeredCallback
            if (app != null && callback != null) runCatching { app.unregisterComponentCallbacks(callback) }
            attachedApp = null
            registeredCallback = null
            installed = false
        }
    }

    fun onTrimMemory(level: Int) = JsRuntimeThreads.onTrimMemory(level)

    fun onLowMemory() = JsRuntimeThreads.onTrimMemory(80)

    /** 当前池容量、等待时间、失败率与压力状态快照。 */
    fun stats(): JsRuntimePoolStats = JsRuntimeThreads.stats()

    /** 记一次脚本调用超时（计入池失败率）。 */
    fun noteCallTimeout() = JsRuntimeThreads.noteCallTimeout()
}
