package com.hongguotv.nativeapp.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.hongguotv.core.CalendarItem
import com.hongguotv.core.ContentType
import com.hongguotv.core.DramaBadge
import com.hongguotv.core.ProgressText
import com.hongguotv.core.Series
import com.hongguotv.nativeapp.ui.components.PosterCard
import com.hongguotv.nativeapp.ui.components.ReservePosterOverlay
import com.hongguotv.nativeapp.ui.components.genreLabel
import com.hongguotv.nativeapp.ui.components.categoryFromTags
import com.hongguotv.nativeapp.ui.screens.calendarCategory
import com.hongguotv.nativeapp.ui.theme.HongguoTheme
import com.hongguotv.nativeapp.ui.theme.Ink
import com.hongguotv.nativeapp.ui.theme.Paper
import com.hongguotv.nativeapp.ui.theme.d
import com.hongguotv.nativeapp.ui.theme.ui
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
 * 海报卡角标层级的视觉验证：把六种状态并排渲染成一张图，逐项核对
 * 「左上放标识、右上放状态、副标题一行说清进度」是否真的成立。
 *
 * 这是纯渲染测试，不校验像素，产出物是 `build/preview/shots/90-poster-states.png`。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w1280dp-h720dp-mdpi")
class PosterSystemTest {

    @get:Rule
    val compose = createAndroidComposeRule<PreviewActivity>()

    private fun series(
        id: String,
        title: String,
        tags: String = "都市 · 逆袭",
        badge: String = "",
        badgeInfo: DramaBadge = DramaBadge(),
        rank: Int = 0,
        heat: String = "",
        contentType: ContentType = ContentType.SHORT,
    ) = Series(
        id = id, title = title, tags = tags, badge = badge, badgeInfo = badgeInfo,
        rank = rank, heat = heat, contentType = contentType,
    )

    @Test
    fun posterStates() {
        val hot = DramaBadge("爆剧", listOf("#FF6868", "#EFB662"), "#FFFFFF")
        val fresh = DramaBadge("新剧", listOf("#4C6DF7", "#7B4CF7"), "#FFFFFF")
        // 新剧推荐里的一张漫剧卡：tags 首词就是分类「漫剧」，题材得跳到「都市」。
        val newSeriesCard = series("7", "新剧推荐的漫剧", tags = "漫剧 · 都市 · 复仇", contentType = ContentType.COMIC)

        val cards = listOf(
            // 1. 题材 + 名次在左上，爆剧落在剧名下与「共 24 集」同排
            CardSpec(
                series("1", "爆剧带榜第三", badgeInfo = hot, rank = 3),
                progress = 0.28f,
                genre = "都市",
                episodeTotal = 24,
                subtitle = ProgressText.position(2, 754_000, false),
            ),
            // 2. 只有名次 + 一句「全 80 集」的 remark：集数已经由第二行「共 80 集」给出，
            //    第三行必须被过滤掉——否则就是货架下方多出来的那一排集数。
            CardSpec(series("2", "仅名次第一", badge = "全 80 集", rank = 1), episodeTotal = 80, subtitle = "全 80 集"),
            // 3. 已看完：右上绿牌，第三行留空（状态牌已经说过了），不画进度条
            CardSpec(
                series("3", "已看完的剧"),
                genre = "漫剧",
                episodeTotal = 24,
                completed = true,
            ),
            // 4. 纯海报：无角标无状态
            CardSpec(series("4", "干净的一张")),
            // 5. 新剧角标的卡同时有题材：题材守左上，角标占剧名下，两个位置互不干扰
            CardSpec(
                series("5", "新剧压过题材", badgeInfo = fresh),
                genre = "漫剧",
                episodeTotal = 30,
            ),
            // 6. 热度：带「红果热度值」前缀，验证剥前缀 + 流光 chip + 共 N 集，
            //    tags 里混着热度串（真实数据里出现过）：题材必须跳过它取「逆袭」，
            //    左上角绝不能出现「红果热度值89…」这种数字。
            CardSpec(
                series("6", "热度带榜第十二", tags = "红果热度值8965万 逆袭", badge = "更新至第 12 集", rank = 12, heat = "红果热度值8965万"),
                progress = 0.62f,
                episodeTotal = 36,
                subtitle = ProgressText.position(11, 1_830_000, false),
            ),
            // 7. 新剧推荐（这一页没有真人剧/漫剧 tab）：左上角两枚 chip，
            //    「漫剧」「都市」各一枚，不拼成合体字符串。
            CardSpec(
                newSeriesCard,
                category = newSeriesCard.categoryFromTags(),
                genre = newSeriesCard.genreLabel(),
                episodeTotal = 30,
            ),
        )

        compose.setContent {
            HongguoTheme {
                Column(
                    Modifier.fillMaxSize().background(Ink.Deep).padding(d(18)),
                    verticalArrangement = Arrangement.spacedBy(d(12)),
                ) {
                    Text("海报卡状态矩阵 · 左上 题材+名次 / 右上 状态 / 剧名下 角标+集数 / 第三行 进度", color = Paper.Secondary)
                    // 七张卡一行放不下（1280dp 视口里第 7 张会被裁掉半边），拆成两排：
                    // 裁切的那张 chip 看着像「被截断」，实际是视口边界，容易误判。
                    Column(verticalArrangement = Arrangement.spacedBy(d(5))) {
                        cards.chunked(4).forEach { row ->
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(d(14)),
                                verticalAlignment = Alignment.Top,
                            ) {
                                row.forEach { spec ->
                                    PosterCard(
                                        series = spec.series,
                                        onClick = {},
                                        width = ui.dp(180),
                                        progress = spec.progress,
                                        completed = spec.completed,
                                        rank = spec.series.rank.takeIf { it > 0 },
                                        // 没显式指定时走真实链路，验证 genreLabel 对脏 tags 的过滤。
                                        category = spec.category,
                                        genre = spec.genre ?: spec.series.genreLabel(),
                                        episodeTotal = spec.episodeTotal,
                                        subtitle = spec.subtitle,
                                    )
                                }
                            }
                        }
                    }
                }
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
        capture("90-poster-states")
    }

    private data class CardSpec(
        val series: Series,
        val progress: Float? = null,
        val subtitle: String? = null,
        val completed: Boolean = false,
        val genre: String? = null,
        val category: String? = null,
        val episodeTotal: Int = 0,
    )

    /**
     * 预约类海报（日历 / 新剧预约）：题材 chip 必须守在左上角，与右上状态牌分居两侧；
     * 底部只剩「剧名 → 预约人数（流光）→ 上线时间」三行，窄卡时题材被省略号截断而不是压住状态。
     */
    @Test
    fun reserveOverlay() {
        val items = listOf(
            CalendarItem(series("r1", "明日上线的新剧", tags = "都市"), online = false, publishAt = 0, reservationId = "a", contentType = 1002),
            CalendarItem(series("r2", "已经预约过的剧", tags = "悬疑"), online = false, publishAt = 0, reservationId = "b", subscribed = true, contentType = 1007),
            CalendarItem(series("r3", "已经上线的剧", tags = "古装"), online = true, publishAt = 0, contentType = 1002),
            CalendarItem(series("r4", "没有题材的剧", tags = ""), online = false, publishAt = 0, reservationId = "c", contentType = 0),
        )
        compose.setContent {
            HongguoTheme {
                Column(
                    Modifier.fillMaxSize().background(Ink.Deep).padding(d(18)),
                    verticalArrangement = Arrangement.spacedBy(d(12)),
                ) {
                    Text("预约海报 · 左上题材 / 右上状态 / 剧名下 预约人数 → 上线时间", color = Paper.Secondary)
                    Row(horizontalArrangement = Arrangement.spacedBy(d(14))) {
                        items.forEach { item ->
                            PosterCard(
                                series = item.series,
                                onClick = {},
                                width = ui.dp(180),
                                showTitle = false,
                                overlay = {
                                    ReservePosterOverlay(
                                        show = item,
                                        // 走真实链路：分类（1002/1007）+ 题材（tags）。
                                        category = calendarCategory(item.contentType),
                                        genre = item.series.genreLabel(),
                                        anticipation = "12.3万人已预约",
                                        release = "8月20日上线",
                                    )
                                },
                            )
                        }
                    }
                }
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
        capture("92-reserve-overlay")
    }

    /**
     * 窄卡（设置里 8 列时约 138dp）下的「分类 · 题材」：这是 chip 变长后最容易崩的一档——
     * 左上 chip 与右上状态牌挤同一行，题材长一点就会被压成「真人…」。
     * 产出 `93-narrow-labels.png` 供逐张核对。
     */
    @Test
    fun narrowLabels() {
        val wide = CalendarItem(
            series("n1", "真人剧长题材", tags = "玄幻仙侠"),
            online = false, publishAt = 0, reservationId = "a", contentType = 1002,
        )
        val narrow = CalendarItem(
            series("n2", "漫剧短题材", tags = "都市"),
            online = false, publishAt = 0, reservationId = "b", subscribed = true, contentType = 1007,
        )
        val card = series("n3", "新剧推荐的漫剧卡", tags = "玄幻仙侠", contentType = ContentType.COMIC)
        compose.setContent {
            HongguoTheme {
                Column(
                    Modifier.fillMaxSize().background(Ink.Deep).padding(d(18)),
                    verticalArrangement = Arrangement.spacedBy(d(12)),
                ) {
                    Text("窄卡 138dp · 分类 · 题材 与右上状态牌共存", color = Paper.Secondary)
                    Row(horizontalArrangement = Arrangement.spacedBy(d(12))) {
                        listOf(wide, narrow).forEach { item ->
                            PosterCard(
                                series = item.series,
                                onClick = {},
                                width = ui.dp(138),
                                showTitle = false,
                                overlay = {
                                    ReservePosterOverlay(
                                        show = item,
                                        category = calendarCategory(item.contentType),
                                        genre = item.series.genreLabel(),
                                        anticipation = "12.3万人已预约",
                                        release = "8月20日上线",
                                    )
                                },
                            )
                        }
                        PosterCard(
                            series = card,
                            onClick = {},
                            width = ui.dp(138),
                            category = card.categoryFromTags(),
                            genre = card.genreLabel(),
                            episodeTotal = 30,
                        )
                    }
                }
            }
        }
        val main = Shadows.shadowOf(Looper.getMainLooper())
        repeat(4) {
            Thread.sleep(200)
            main.idle()
            compose.waitForIdle()
        }
        compose.mainClock.advanceTimeBy(400)
        compose.waitForIdle()
        capture("93-narrow-labels")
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
