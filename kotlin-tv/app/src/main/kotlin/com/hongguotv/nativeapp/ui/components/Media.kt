// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui.components

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hongguotv.core.ProgressText
import com.hongguotv.core.Series
import com.hongguotv.nativeapp.ui.theme.Gold
import com.hongguotv.nativeapp.ui.theme.Ink
import com.hongguotv.nativeapp.ui.theme.Paper
import com.hongguotv.nativeapp.ui.theme.Rouge
import com.hongguotv.nativeapp.ui.theme.d
import com.hongguotv.nativeapp.ui.theme.ui

/**
 * 竖版海报卡。海报本身是视觉主体，文字只在下方保留一行极简信息；
 * 聚焦时描边点亮、外发光并浮出播放图标，遥控器上的「选中感」非常明确。
 *
 * 注意：这里刻意不做聚焦缩放（graphicsLayer scale）。海报位于 LazyRow/LazyColumn 内，
 * 聚焦瞬间尺寸逐帧涨缩会让焦点项边界变化，带动外层列表反复 bringIntoView 校正，
 * 表现为「左右换一张封面整页都在抖」；焦点反馈只使用稳定的描边、阴影、高亮与播放键。
 */
@Composable
fun PosterCard(
    series: Series,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    width: Dp = ui.dp(168),
    fillWidth: Boolean = false,
    subtitle: String? = null,
    progress: Float? = null,
    rank: Int? = null,
    showTitle: Boolean = true,
    onLongClick: (() -> Unit)? = null,
    focusRequester: FocusRequester? = null,
    upFocus: FocusRequester? = null,
    /**
     * 把「左」方向钉在指定节点上。横滑货架的第一张卡传自身 requester，
     * 按左键就停在原地，不会被几何搜索抓到相邻栏（如账号页左栏的「立即同步」）。
     * 不传时保持默认几何搜索，不影响其它页面。
     */
    leftFocus: FocusRequester? = null,
    completed: Boolean = false,
    /** 多选勾选态：null=不显示勾选框；true/false=显示已勾选/未勾选圆圈（右上角）。 */
    selection: Boolean? = null,
    /**
     * 左上角的题材标签（黑金 chip），一般传 `series.genreLabel()`。
     *
     * 题材是作品的**长期属性**，位置固定在左上角、全站一致；它和右上角的状态牌
     * （已看完 / 已预约）分居两侧，一个说「这是什么」，一个说「我看得怎么样」。
     */
    genre: String? = null,
    /**
     * 左上角的分类标签（真人剧 / 漫剧 / AI剧），一般传 `series.contentType.posterCategoryLabel()`。
     *
     * 只有**没有分类 tab 的页面**才传（新剧推荐）：那一屏是三种剧混在一起的流，
     * 不标就分不出哪个是漫剧；首页与剧场顶部已经有 tab，再标一遍是同一句话说两遍。
     * 它排在题材左边，两枚 chip 并排，不做「真人剧 · 都市」那种合体字符串——
     * 合一之后既看不出是两个维度，窄卡还会被截成半句。
     */
    category: String? = null,
    /** 总集数，0 表示未知（旧备份 / 从未播过）。非 0 时在剧名下方跟一句「共 N 集」。 */
    episodeTotal: Int = 0,
    /** 嵌在海报图内部底部的自定义标签层（如新剧预约的题材/预约人数/上线时间），绘制在渐变之上。 */
    overlay: (@Composable BoxScope.() -> Unit)? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()

    Column(
        modifier = modifier
            .then(if (fillWidth) Modifier.fillMaxWidth() else Modifier.width(width)),
        verticalArrangement = Arrangement.spacedBy(d(9)),
    ) {
        Box(
            Modifier
                // 焦点属性放在 clickable 之前（官方推荐顺序），方向定义与 requester 绑定更稳。
                .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
                .focusUpTo(upFocus)
                .then(if (leftFocus != null) Modifier.focusProperties { left = leftFocus } else Modifier)
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                // 阴影常驻但未聚焦时 elevation=0：避免焦点切换时增删 Modifier 节点，
                // 只改绘制参数，布局与滚动边界全程不变。
                .shadow(
                    elevation = if (focused) d(22f) else d(0f),
                    shape = RoundedCornerShape(d(14)),
                    ambientColor = Rouge.Core.copy(alpha = if (focused) 0.55f else 0f),
                    spotColor = Rouge.Core.copy(alpha = if (focused) 0.5f else 0f),
                )
                .clip(RoundedCornerShape(d(14)))
                .background(Ink.SurfaceHigh)
                .border(
                    d(2),
                    if (focused) Brush.linearGradient(listOf(Color.White, Rouge.Bright, Rouge.Core))
                    else Brush.linearGradient(listOf(Ink.LineSoft, Ink.LineSoft)),
                    RoundedCornerShape(d(14)),
                )
                .combinedClickable(
                    interactionSource = interaction,
                    indication = null,
                    onClick = onClick,
                    onLongClick = onLongClick,
                ),
        ) {
            // 列表里滚动/换焦点时不要每次淡入：260ms 交叉淡入叠在缩放上，看着就是画面在晃。
            SmartImage(series.cover, Modifier.fillMaxSize(), fallbackTitle = series.title, crossfadeMillis = 0)
            // 底部压暗：剧名与角标现在住在海报内部，压暗区要更早开始、更深，
            // 否则浅色海报（白底定妆照）上的白字会糊成一片。
            Box(
                Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0.40f to Color.Transparent,
                            0.66f to Color(0x80000000),
                            1f to Color(0xE6000000),
                        ),
                    ),
            )
            // 海报内嵌标签层：绘制在压暗渐变之上、角标/播放按钮之下，供新剧预约等页叠加信息。
            overlay?.invoke(this)
            // 角标分两个区，各自只回答一个问题：
            //   左上 =「这是什么作品」→ 题材（黑金，长期属性）+ 名次
            //   剧名下方 =「它多值得看、有多长」→ 运营角标或热度 + 共 N 集
            // 题材必须留在左上角：它和右上角的状态牌分居两侧，一张卡扫过去先认出类型、
            // 再看到自己看到哪，两个问题各占一个角，不用在同一行里分辨主次。
            val official = series.badgeInfo.takeIf { it.isUsable }
            val heat = series.heatLabel()
            // 季号不再单独 chips：按需求「没热度值就不显示」，第二行只有热度/运营角标/集数，
            // 拿不到热度时留白，不拿季号顶上（季号仍原样留在剧名文字里）。
            // 列表接口（剧场/搜索/收藏）不给 episodes，集数只能从 remark 里抠；
            // 调用方传了 [episodeTotal]（播放历史、详情转来的剧集）就以它为准。
            val totalCount = if (episodeTotal > 0) episodeTotal else series.badgeEpisodeCount()
            val total = ProgressText.total(totalCount)
            // 第三行的文案：调用方常常把 remark（「全 80 集」）直接当副标题传进来，
            // 而第二行已经固定有「共 80 集」——同一张卡说两遍集数，就是货架下方多出来的那一排。
            // 只在第二行确实有集数位时才过滤，否则这行是唯一的集数来源，不能丢。
            val caption = subtitle?.trim()?.takeIf {
                it.isNotBlank() && !(total != null && it.isEpisodeOnlyText())
            }
            val plainBadge = series.badge.trim().takeIf {
                it.isNotBlank() && official == null && !series.badgeIsEpisodeOnly() &&
                    // 有些数据源把热度写进 remark：热度已经在左边用红金 chip 讲过了，
                    // 这里再挂一枚「红果热度值89…」就是同一张卡上两处热度。
                    !(heat.isNotBlank() && it.contains("热度")) &&
                    !it.equals(caption, ignoreCase = true)
            }?.let { raw -> if (raw.length > 8) raw.take(7) + "…" else raw }
            // 左上角只画两样东西：调用方明确给出的分类，或者真题材。
            // 不再从 contentType / tags 里「猜」一个分类顶上——列表接口普遍不下发类型编码，
            // 猜出来就是清一色「真人剧」，用户一眼就知道那是瞎填的。留白比错牌强。
            val leftCategory = category?.takeIf { it.isNotBlank() }
            if (overlay == null && (leftCategory != null || !genre.isNullOrBlank() || rank != null)) {
                Row(
                    Modifier.align(Alignment.TopStart).padding(d(8)),
                    horizontalArrangement = Arrangement.spacedBy(d(5)),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // 分类在前、题材在后：先说「是哪一类」，再说「讲什么」。
                    // 只有后一枚带 weight：前一枚按自身宽度量，剩下的才交给题材，
                    // 题材再长也只是自己省略，不会把分类挤掉。
                    if (leftCategory != null) GenreChip(leftCategory)
                    if (!genre.isNullOrBlank()) GenreChip(genre, Modifier.weight(1f, fill = false))
                    if (rank != null) RankChip(rank)
                }
            }
            // 右上角：只放状态。多选勾选框优先（临时操作态），其次「已看完」。
            // 预约类海报（日历/新剧）由 overlay 自己画预约状态 chip，这里让位，避免两枚 chip 顶在一起。
            if (selection != null) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(d(8))
                        .size(d(30))
                        .clip(CircleShape)
                        .background(if (selection) Gold.Core else Color(0x990B0D12))
                        .border(d(2), if (selection) Gold.Bright else Color.White.copy(alpha = 0.7f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    if (selection) {
                        Icon(Icons.Rounded.Check, null, tint = Color(0xFF1A1206), modifier = Modifier.size(d(20)))
                    }
                }
            } else if (completed && overlay == null) {
                // 已看完：与追剧页/账户页文案口径一致（文案里不再重复写「已看完」，只留状态牌）。
                Box(Modifier.align(Alignment.TopEnd).padding(d(8))) {
                    CornerBadge(ProgressText.FINISHED, background = Color(0xCC1B8A4C))
                }
            }
            if (focused) {
                Box(
                    Modifier
                        .align(Alignment.Center)
                        .size(d(46))
                        .clip(CircleShape)
                        .background(Color(0xCCF2415A))
                        .border(d(1.5f), Color.White.copy(alpha = 0.65f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Rounded.PlayArrow, null, tint = Color.White, modifier = Modifier.size(d(26)))
                }
            }
            // 剧名、标签、集数全部画进海报内部。
            //
            // 之前剧名挂在卡片下方、副标题再挂一行，一张卡是「图 + 两行字」两截；
            // 收进图里后，一张卡就是一块完整的封面，读法也更接近影视海报——
            // 先看画面，视线落下时正好读到片名和体量。
            if (showTitle && overlay == null) {
                Column(
                    Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        // 底部留白：有进度条时把 3dp 进度条 + 6dp 内距让出来，再多给 3dp；
                        // 没有进度条也留 12dp。贴到 9dp 时最后一行的字底几乎压在圆角上，
                        // TV 的过扫描一裁就像「被挡住半截」。
                        .padding(start = d(9), end = d(9), top = d(4), bottom = if (progress != null) d(15) else d(12)),
                    verticalArrangement = Arrangement.spacedBy(d(4)),
                ) {
                    Text(
                        // 剧名一律原样显示：「第X季」本就是剧名的一部分（如「持械入宋第一季」），
                        // 不能剥。热度/季号的二选一只在第二行的 chip 上做，不碰剧名文字。
                        series.title,
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    // 有几行画几行，不再用固定空槽把片名顶到半空：
                    // 没标签、没集数的卡整块贴底，有内容的卡往上长。
                    // 代价是同一排的片名不在同一水平线——这里按「贴底」优先，
                    // 横向扫货架时眼睛跟的是卡片底边，不是片名基线。
                    // 运营文案（新剧/爆剧这类 plainBadge）也要带框呈现，跟首页口径一致：
                    // 榜单来源没下发 tagInfo 时它落在 badge 里，仍需在第二行占一席画框。
                    val hasSecondRow = official != null || heat.isNotBlank() || plainBadge != null || total != null
                    if (hasSecondRow) {
                        // 行高按放大后的集数字号（14*s*1.2 + 上下 d(3) ≈ 22.8*s）留足，
                        // 用 d(24) 略有余量，避免字形贴边；chip 与集数仍居中在同一水平线。
                        Box(Modifier.fillMaxWidth().height(d(24)), contentAlignment = Alignment.CenterStart) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(d(6)),
                            ) {
                                // 一枚强调标签 + 一句集数。顺位是 运营角标 > 热度 > remark：
                                // 运营角标是编辑给出的推荐理由（爆剧/新剧），一句话为什么该点它；
                                // 没有推荐理由时，热度的数字就是最硬的证据，用红金流光讲，
                                // 和「新剧预约」上那个预约人数用的是同一套视觉语言。
                                // remark 排最后：它是自由文本，很多数据源直接往里塞题材串。
                                when {
                                    official != null -> OfficialBadge(official, Modifier.weight(1f, fill = false))
                                    // 扫光只在聚焦时跑：剧场一屏二十多张卡，每张都挂一个无限动画，
                                    // TV 上横向掠过时肉眼可见发涩。失焦的卡留静态红金渐变，
                                    // 数字照样读得到，动画开销归零。
                                    heat.isNotBlank() -> HeatChip(heat, Modifier.weight(1f, fill = false), shimmer = focused)
                                    // 「新剧/爆剧」这类运营文案带框呈现，和首页口径一致。
                                    // 榜单来源没下发 tagInfo 时它落在 badge 里，这里补一枚框，
                                    // 不能让它变成无框裸文字（用户明确要求新剧必须有框）。
                                    plainBadge != null -> CornerBadge(plainBadge, Modifier.weight(1f, fill = false), background = Color(0xCC0B0D12))
                                }
                                if (total != null) {
                                    // chip 有背景框、视觉重量更大；集数没有背景，按 14/12 等比把
                                    // 字号放大到比 labelSmall 略大，抵消「有框看着大、无框看着小」的
                                    // 观感差。行高同步等比放大（仍是 1.2×字号），字重字距保持不变。
                                    // 与 chip 同处 Row + CenterVertically：两者字形中心都对齐到行盒
                                    // 中心，再对齐 Row 中线，因此仍在同一水平线；缩放时同比变化。
                                    val totalBase = MaterialTheme.typography.labelSmall
                                    val totalStyle = totalBase.copy(
                                        fontSize = totalBase.fontSize * (14f / 12f),
                                        lineHeight = totalBase.lineHeight * (14f / 12f),
                                    )
                                    Text(
                                        total,
                                        style = totalStyle,
                                        // 提到米白：chip 是纯白+Bold+有底，集数是次要信息，
                                        // 用 Paper.Primary 拉近亮度又不与 chip 抢注意力。
                                        color = Paper.Primary,
                                        maxLines = 1,
                                        modifier = Modifier.padding(vertical = d(3)),
                                    )
                                }
                            }
                        }
                    }
                    // 第三行：看到哪 / 运营文案。集数在上一行，这里不重复「共 N 集」。
                    // 季号不再补画：没热度值就不显示，剧名里仍原样带「第X季」。
                    val thirdLine = when {
                        caption != null -> caption
                        // 运营文案已在第二行带框显示，这里只在有热度（第二行被红金框占据）时
                        // 才补一行纯文字；无热度时第二行就是它的框，第三行不重复。
                        else -> plainBadge?.takeIf { heat.isNotBlank() }
                    }
                    if (thirdLine != null) {
                        Text(
                            thirdLine,
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                            color = Paper.Tertiary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            if (progress != null) {
                ThinProgress(
                    progress = progress,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(horizontal = d(8), vertical = d(6)),
                    color = Rouge.Bright,
                    height = d(3),
                )
            }
        }
    }
}

/**
 * 首页主视觉：整幅剧照 + 左侧渐层文案。
 * 背景图会以极慢的速度推近（Ken Burns），轮播切换时交叉淡入，画面不死板。
 */
@Composable
fun HeroBanner(
    series: Series,
    eyebrow: String,
    meta: List<String>,
    summary: String,
    progressPercent: Float?,
    resumeLabel: String?,
    onPlay: () -> Unit,
    onDetail: () -> Unit,
    onFavorite: () -> Unit,
    isFavorite: Boolean,
    modifier: Modifier = Modifier,
    height: Dp = ui.dp(452),
    /**
     * 外层共享的缩放相位。轮播交叉淡入时新旧两张海报必须共用同一个缩放值，
     * 否则一张在放大、一张在缩小，整幅画面会肉眼可见地抖。
     */
    imageScale: State<Float>? = null,
    /** 为空表示沿用全局淡入时长；hero 传 0，避免和 Crossfade 叠成双重淡入。 */
    imageCrossfadeMillis: Int? = null,
    downFocus: FocusRequester? = null,
    playFocus: FocusRequester? = null,
    favoriteFocus: FocusRequester? = null,
    detailFocus: FocusRequester? = null,
    upFocus: FocusRequester? = null,
    /** 仅「立即播放」按钮开启：获焦时叠加金色跑马灯描边；收藏/详情按钮保持普通焦点态。 */
    heroEmphasis: Boolean = false,
) {
    val breathe = rememberInfiniteTransition(label = "hero")
    val zoom by breathe.animateFloat(
        initialValue = 1f,
        targetValue = 1.07f,
        animationSpec = infiniteRepeatable(tween(18000), RepeatMode.Reverse),
        label = "hero-zoom",
    )
    Box(modifier.fillMaxWidth().height(height).clipToBounds()) {
        // 在 draw 阶段读缩放值：每帧只重绘这一层，不触发整块 hero 重组。
        Box(Modifier.fillMaxSize().graphicsLayer {
            val scale = imageScale?.value ?: zoom
            scaleX = scale
            scaleY = scale
        }) {
            SmartImage(
                series.cover,
                Modifier.fillMaxSize(),
                fallbackTitle = series.title,
                crossfadeMillis = imageCrossfadeMillis,
            )
        }
        // 左→右压暗 + 底部融入页面底色，让文字区域绝对干净
        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.horizontalGradient(
                        0f to Ink.Deep.copy(alpha = 0.97f),
                        0.34f to Ink.Deep.copy(alpha = 0.88f),
                        0.62f to Ink.Deep.copy(alpha = 0.35f),
                        1f to Color.Transparent,
                    ),
                ),
        )
        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0f to Ink.Deep.copy(alpha = 0.55f),
                        0.35f to Color.Transparent,
                        0.72f to Ink.Deep.copy(alpha = 0.45f),
                        1f to Ink.Deep,
                    ),
                ),
        )
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth(0.62f)
                .padding(start = ui.gutter, bottom = d(62), end = d(20)),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(d(6))
                        .clip(CircleShape)
                        .background(Rouge.Bright),
                )
                Spacer(Modifier.width(d(8)))
                Text(
                    eyebrow,
                    style = MaterialTheme.typography.labelMedium,
                    color = Gold.Bright,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Spacer(Modifier.height(d(14)))
            Text(
                series.title,
                style = MaterialTheme.typography.displayMedium,
                color = Paper.Pure,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(d(12)))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d(10))) {
                meta.forEachIndexed { index, item ->
                    if (index > 0) DotDivider()
                    Text(item, style = MaterialTheme.typography.bodyMedium, color = Paper.Secondary)
                }
            }
            if (summary.isNotBlank()) {
                Spacer(Modifier.height(d(12)))
                Text(
                    summary,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Paper.Secondary.copy(alpha = 0.92f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (progressPercent != null && resumeLabel != null) {
                Spacer(Modifier.height(d(16)))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d(10))) {
                    ThinProgress(
                        progress = progressPercent,
                        modifier = Modifier.width(d(150)),
                        height = d(3),
                    )
                    Text(resumeLabel, style = MaterialTheme.typography.labelSmall, color = Paper.Tertiary)
                }
            }
            Spacer(Modifier.height(d(26)))
            Row(horizontalArrangement = Arrangement.spacedBy(d(14)), verticalAlignment = Alignment.CenterVertically) {
                TvButton(
                    text = if (progressPercent != null) "继续观看" else "立即播放",
                    onClick = onPlay,
                    icon = Icons.Rounded.PlayArrow,
                    tone = ButtonTone.Primary,
                    focusRequester = playFocus,
                    downFocus = downFocus,
                    upFocus = upFocus,
                    heroEmphasis = heroEmphasis,
                    modifier = Modifier.focusProperties {
                        if (playFocus != null) left = playFocus
                        if (favoriteFocus != null) right = favoriteFocus
                    },
                )
                TvButton(
                    text = if (isFavorite) "已收藏" else "加入收藏",
                    onClick = onFavorite,
                    icon = if (isFavorite) Icons.Rounded.Check else Icons.Rounded.Add,
                    tone = ButtonTone.Ghost,
                    focusRequester = favoriteFocus,
                    downFocus = downFocus,
                    upFocus = upFocus,
                    modifier = Modifier.focusProperties {
                        if (playFocus != null) left = playFocus
                        if (detailFocus != null) right = detailFocus
                    },
                )
                TvButton(
                    text = "剧集详情",
                    onClick = onDetail,
                    tone = ButtonTone.Quiet,
                    focusRequester = detailFocus,
                    downFocus = downFocus,
                    upFocus = upFocus,
                    modifier = Modifier.focusProperties {
                        if (favoriteFocus != null) left = favoriteFocus
                        if (detailFocus != null) right = detailFocus
                    },
                )
            }
        }
        // 右侧悬浮的评分徽标
        if (series.badge.isNotBlank()) {
            Row(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = d(104), end = ui.gutter)
                    .clip(RoundedCornerShape(d(999)))
                    .background(Color(0x66090B10))
                    .border(d(1f), Gold.Core.copy(0.35f), RoundedCornerShape(d(999)))
                    .padding(horizontal = d(14), vertical = d(8)),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.Star, null, tint = Gold.Bright, modifier = Modifier.size(d(15)))
                Spacer(Modifier.width(d(6)))
                Text(series.badge, style = MaterialTheme.typography.labelMedium, color = Gold.Bright)
            }
        }
    }
}

/** 横向剧照卡，用于「接着看」等需要展示进度的场景。 */
@Composable
fun ResumeCard(
    series: Series,
    label: String,
    /** null 表示不画进度条（已看完的剧）：满格线配「已看完」比不画更容易误读。 */
    progress: Float?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    width: Dp = ui.dp(300),
    focusRequester: FocusRequester? = null,
    upFocus: FocusRequester? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    // 与 PosterCard 一致：不通过缩放卡片表达焦点，避免触发外层列表 bringIntoView 抖动。
    Column(
        modifier
            .width(width),
        verticalArrangement = Arrangement.spacedBy(d(8)),
    ) {
        Box(
            Modifier
                .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
                .focusUpTo(upFocus)
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .shadow(
                    elevation = if (focused) d(22f) else d(0f),
                    shape = RoundedCornerShape(d(14)),
                    ambientColor = Rouge.Core.copy(alpha = if (focused) 0.55f else 0f),
                    spotColor = Rouge.Core.copy(alpha = if (focused) 0.5f else 0f),
                )
                .clip(RoundedCornerShape(d(14)))
                .background(Ink.SurfaceHigh)
                // 描边、圆角、阴影全部对齐竖版 PosterCard：首页「接着看」与普通货架上下相邻，
                // 两套规范并排会被一眼看出（原来这里圆角 13、纯色描边、播放键常驻）。
                .border(
                    d(2),
                    if (focused) Brush.linearGradient(listOf(Color.White, Rouge.Bright, Rouge.Core))
                    else Brush.linearGradient(listOf(Ink.LineSoft, Ink.LineSoft)),
                    RoundedCornerShape(d(14)),
                )
                .combinedClickable(interactionSource = interaction, indication = null, onClick = onClick),
        ) {
            SmartImage(series.cover, Modifier.fillMaxSize(), fallbackTitle = series.title)
            // 底部压暗与竖版海报同一套：横向卡现在也要放「剧名 + 进度」两行白字，
            // 原来那条从 50% 才开始、最深只有 0xCC 的渐变盖不住浅色剧照。
            Box(
                Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0.40f to Color.Transparent,
                            0.66f to Color(0x80000000),
                            1f to Color(0xE6000000),
                        ),
                    ),
            )
            // 播放键与竖版海报同一条规则：只在获焦时出现。常驻的黑色播放圆会在整屏海报里
            // 形成一串「假按钮」，而真正能点的是整张卡。
            if (focused) {
                Box(
                    Modifier
                        .align(Alignment.Center)
                        .size(d(46))
                        .clip(CircleShape)
                        .background(Color(0xCCF2415A))
                        .border(d(1.5f), Color.White.copy(alpha = 0.65f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Rounded.PlayArrow, null, tint = Color.White, modifier = Modifier.size(d(26)))
                }
            }
            // 剧名和进度一起压在海报里：横向卡原来只有一句「看至第 3 集/共 24 集」，
            // 扫一排过去根本认不出是哪部剧。读法与竖版海报对齐——先片名，再看到哪儿了。
            Column(
                Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .padding(
                        start = d(11),
                        end = d(11),
                        bottom = if (progress != null) d(13) else d(11),
                    ),
                verticalArrangement = Arrangement.spacedBy(d(2)),
            ) {
                Text(
                    series.title,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (label.isNotBlank()) {
                    Text(
                        label,
                        style = MaterialTheme.typography.labelSmall,
                        color = Paper.Secondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (progress != null) {
                ThinProgress(
                    progress,
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
                    height = d(3),
                )
            }
        }
        Text(
            series.title,
            style = MaterialTheme.typography.titleSmall,
            color = if (focused) Paper.Pure else Paper.Primary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
