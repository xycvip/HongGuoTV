// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 绿屏自动降档：电视端默认开启 + 旧版本升级迁移 + 手机端不受影响。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GreenDowngradeDefaultTest {

    private fun context(): Context = ApplicationProvider.getApplicationContext()

    @Before
    fun resetPrefs() {
        // Library 的持久化队列是进程级单例，Robolectric 每个用例会重建 Application，
        // 因此必须重置缓存的 SharedPreferences 引用，避免用例间串数据。
        runCatching {
            val companionClass = Class.forName("com.hongguotv.nativeapp.Library\$Companion")
            val field = companionClass.getDeclaredField("processPersistence")
            field.isAccessible = true
            val instance = runCatching {
                Library::class.java.getDeclaredField("Companion").apply { isAccessible = true }.get(null)
            }.getOrNull()
            field.set(instance, null)
        }.onFailure {
            runCatching {
                val field = Library::class.java.getDeclaredField("processPersistence")
                field.isAccessible = true
                field.set(null, null)
            }
        }
        DeviceFormDetector::class.java.getDeclaredField("cached").apply {
            isAccessible = true
            set(null, null)
        }
        context().getSharedPreferences("native-library-v1", Context.MODE_PRIVATE).edit().clear().commit()
        context().getSharedPreferences(DeviceFormPrefs.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun `电视端新安装默认开启且重启保持开启`() {
        DeviceFormPrefs.writeMode(context(), DisplayMode.TV)
        val library = Library(context())
        assertTrue(library.autoDowngradeNonAligned)
        assertTrue(Library(context()).autoDowngradeNonAligned)
        library.close()
    }

    @Test
    fun `电视端旧版本未主动设置过则升级后默认开启`() {
        DeviceFormPrefs.writeMode(context(), DisplayMode.TV)
        // 升级前只有「设置页快照」默认值，没有任何自动降档偏好键。
        context().getSharedPreferences("native-library-v1", Context.MODE_PRIVATE)
            .edit().putBoolean("someOldPref", true).commit()
        val library = Library(context())
        assertTrue(library.autoDowngradeNonAligned)
        assertTrue(library.autoDowngradeNonAligned)
        library.close()
    }

    @Test
    fun `电视端旧版本明确关闭过则升级后仍保持关闭`() {
        DeviceFormPrefs.writeMode(context(), DisplayMode.TV)
        context().getSharedPreferences("native-library-v1", Context.MODE_PRIVATE)
            .edit().putBoolean("autoDowngradeNonAligned", false).commit()
        val library = Library(context())
        assertFalse(library.autoDowngradeNonAligned)
        // 二次启动不得强制改回开启
        assertFalse(Library(context()).autoDowngradeNonAligned)
        library.autoDowngradeNonAligned = true
        assertTrue(library.autoDowngradeNonAligned)
        library.close()
    }

    @Test
    fun `电视端手动关闭后重启不会被强制打开`() {
        DeviceFormPrefs.writeMode(context(), DisplayMode.TV)
        val library = Library(context())
        library.autoDowngradeNonAligned = false
        assertFalse(Library(context()).autoDowngradeNonAligned)
        library.close()
    }

    @Test
    fun `手机端默认行为不变仍为关闭`() {
        DeviceFormPrefs.writeMode(context(), DisplayMode.PHONE)
        val library = Library(context())
        assertFalse(library.autoDowngradeNonAligned)
        assertFalse(Library(context()).autoDowngradeNonAligned)
        library.close()
    }

    @Test
    fun `手机端即使旧偏好为开启也不生效且不允许写入开启`() {
        DeviceFormPrefs.writeMode(context(), DisplayMode.PHONE)
        context().getSharedPreferences("native-library-v1", Context.MODE_PRIVATE)
            .edit().putBoolean("autoDowngradeNonAligned", true)
            .putBoolean("autoDowngradeNonAlignedMigrated", true).commit()
        val library = Library(context())
        assertFalse(library.autoDowngradeNonAligned)
        assertFalse(Library(context()).autoDowngradeNonAligned)
        library.autoDowngradeNonAligned = true
        assertFalse(library.autoDowngradeNonAligned)
        library.close()
    }
}
