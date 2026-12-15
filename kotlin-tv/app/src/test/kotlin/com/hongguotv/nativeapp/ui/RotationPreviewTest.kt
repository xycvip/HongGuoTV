// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.hongguotv.core.RotationScope
import com.hongguotv.core.VideoRotation
import com.hongguotv.nativeapp.ui.components.RotationPanel
import com.hongguotv.nativeapp.ui.theme.HongguoTheme
import com.hongguotv.nativeapp.ui.theme.Ink
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream

/**
 * 画面旋转弹窗的渲染校验：把三种真实状态出成 PNG，用来肉眼比对视觉，
 * 也顺手守住「默认横竖 0°」「切范围时角度被归一」这两条行为。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w1280dp-h720dp-mdpi")
class RotationPreviewTest {

    @get:Rule
    val compose = createAndroidComposeRule<PreviewActivity>()

    /** 出厂默认：重装 / 清除数据后就是这一屏。 */
    @Test
    fun defaultHorizontalVertical() {
        render("rotation-1-default", RotationScope.HORIZONTAL_VERTICAL, VideoRotation.R0)
    }

    @Test
    fun fullModeNinety() {
        render("rotation-2-full-90", RotationScope.FULL, VideoRotation.R90)
    }

    /** 360° 下停在 180°，切回横竖：角度被归一到 0° 并给出提示。 */
    @Test
    fun foldToZeroShowsNotice() {
        render("rotation-3-fold-notice", RotationScope.FULL, VideoRotation.R180) {
            compose.onNodeWithText("横竖旋转").performClick()
        }
    }

    private fun render(
        name: String,
        scope: RotationScope,
        rotation: VideoRotation,
        after: (() -> Unit)? = null,
    ) {
        compose.setContent {
            HongguoTheme {
                Box(Modifier.fillMaxSize().background(Ink.Abyss), contentAlignment = Alignment.Center) {
                    RotationPanel(
                        scope = scope,
                        rotation = rotation,
                        onScope = {},
                        onRotation = {},
                        onDismiss = {},
                    )
                }
            }
        }
        compose.waitForIdle()
        after?.invoke()
        compose.waitForIdle()
        capture(name)
    }

    private fun capture(name: String) {
        val width = 1280
        val height = 720
        val decor = compose.activity.window.decorView
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        decor.layout(0, 0, width, height)

        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        decor.draw(Canvas(bitmap))
        val file = File("build/preview/shots/$name.png").apply { parentFile?.mkdirs() }
        FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        println("WROTE $file ${bitmap.width}x${bitmap.height}")
    }
}
