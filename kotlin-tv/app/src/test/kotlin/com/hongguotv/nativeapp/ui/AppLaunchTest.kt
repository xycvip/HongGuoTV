package com.hongguotv.nativeapp.ui

import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import com.hongguotv.nativeapp.ProcessStateIsolationRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Activity 生命周期冒烟：用轻量空壳 Activity 验证创建、RESUMED 与正常销毁，不启动完整业务应用。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1280dp-h720dp-mdpi")
class AppLaunchTest {

    @get:Rule
    val processIsolation = ProcessStateIsolationRule()

    @Test
    fun launchesWithoutCrash() {
        val scenario = ActivityScenario.launch(PreviewActivity::class.java)
        scenario.moveToState(Lifecycle.State.RESUMED)
        scenario.onActivity { activity ->
            assertEquals(Lifecycle.State.RESUMED, activity.lifecycle.currentState)
        }
        scenario.close()
        assertEquals(Lifecycle.State.DESTROYED, scenario.state)
    }
}
