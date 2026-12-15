package com.hongguotv.nativeapp.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.hongguotv.core.BackupProgress
import com.hongguotv.core.CloudReservation
import com.hongguotv.core.Series
import com.hongguotv.nativeapp.ui.data.AccountState
import com.hongguotv.nativeapp.ui.data.LibraryState
import com.hongguotv.nativeapp.ui.screens.AccountScreen
import com.hongguotv.nativeapp.ui.theme.HongguoTheme
import com.hongguotv.nativeapp.ui.theme.Ink
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream

/**
 * 账户页右栏改成三段网格后的视觉验证。
 *
 * 重点看三件事：分组标题是否占满一行、卡片是否按 3 列等分、空分组是否只剩一句提示。
 * 产出物 `/workspace/preview/shots/91-account-grid.png`。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w1280dp-h720dp-mdpi")
class AccountGridTest {

    @get:Rule
    val compose = createAndroidComposeRule<PreviewActivity>()

    private fun series(id: String, title: String, tags: String = "都市 · 逆袭") =
        Series(id = id, title = title, tags = tags, badge = "爆剧")

    @Test
    fun accountGrid() {
        val items = (1..9).map { series("$it", "测试剧集 $it") }
        val history = items.take(3).mapIndexed { index, s ->
            BackupProgress(s, "ep-$index", index + 2, 30_000L + index * 600_000, 120_000L, false, 0L, 24)
        }
        val library = LibraryState(
            favorites = items.drop(3).take(3),
            history = history,
            // 真实的收藏标签是追更信息（「更新至 24 集」），不是题材；用真实形态验证第三行。
            favoriteLabels = items.drop(3).associate { it.id to "更新至 ${20 + it.id.toInt()} 集" },
            completedIds = setOf(items[5].id),
            reservations = items.takeLast(2).map {
                CloudReservation(it, online = false, publishAt = 0L, publishText = "12月18日上线", reservationId = "9${it.id}")
            },
        )
        val state = AccountState(
            signedIn = true,
            nickname = "红果用户",
            cloudFavorites = library.favorites.size,
            cloudHistory = history.size,
            cloudReservationCount = library.reservations.size,
            syncEnabled = true,
            pendingUploads = 2,
        )

        compose.setContent {
            HongguoTheme {
                AccountScreen(
                    state = state,
                    library = library,
                    onLogin = {}, onSignOut = {}, onSwitchMode = {}, onPhone = {}, onCode = {}, onSendCode = {},
                    onVerify = {}, onResetPhone = {}, onCountryCode = {}, onOpenLibrary = {}, onDetail = {},
                    onResume = {}, onToggleSync = { _, _ -> }, onSyncNow = {},
                    modifier = Modifier.fillMaxSize().background(Ink.Deep),
                )
            }
        }

        val main = Shadows.shadowOf(Looper.getMainLooper())
        repeat(6) {
            Thread.sleep(200)
            main.idle()
            compose.waitForIdle()
        }
        compose.mainClock.advanceTimeBy(600)
        compose.waitForIdle()
        capture("91-account-grid")
    }

    private fun capture(name: String) {
        val width = 1280
        // 比屏幕高：三段网格一屏放不下，截高一点才能看到收藏/预约两段的卡片底部文字，
        // 否则第二排会被视口裁掉，看着像「剧名没渲染」。
        val height = 1120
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
