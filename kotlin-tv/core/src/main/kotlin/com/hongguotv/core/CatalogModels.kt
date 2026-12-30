// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.json.JSONObject
import java.io.IOException

/**
 * 官方运营角标（爆剧/爆款新剧/新剧等），来自脚本透传的 tag_info。
 * 颜色存原始 hex 字符串（core 不依赖 Compose，由 UI 层解析成 Color）：
 * [bgColors] 可能有 1~2 个（渐变），[textColor] 是文字色，空串表示让 UI 用主题兜底色。
 */
data class DramaBadge(
    val text: String = "",
    val bgColors: List<String> = emptyList(),
    val textColor: String = "",
) {
    val isUsable: Boolean get() = text.isNotBlank()
}

data class Series(
    val id: String,
    val title: String,
    val cover: String = "",
    val description: String = "",
    val badge: String = "",
    val tags: String = "",
    /** 内容类型：收藏分组（真人剧/漫剧/AI剧）用。默认 SHORT 保持旧备份与旧调用兼容。 */
    val contentType: ContentType = ContentType.SHORT,
    /**
     * feed 信息流直出的分集 vid（与 Detail.episodes 同构，去掉 hongguo-cenc:// 前缀的纯数字串）。
     * 只用于启动选剧层：拿到剧卡即可起播，省掉逐部拉 detail。其他来源（详情/榜单/搜索）为空，
     * 需要播放时仍走 detail。默认空集保持所有旧构造点兼容。
     */
    val episodes: List<String> = emptyList(),
    /** 官方运营角标（爆剧/上新等），脚本已下发，启动选剧层剧名下方展示。空表示无角标。 */
    val badgeInfo: DramaBadge = DramaBadge(),
    /** 榜单名次（>0 有效），用于拼「榜 No.N」角标；非榜单来源为 0。 */
    val rank: Int = 0,
    /** 热度文本（如「红果热度值7368万」），非空时展示为热度标签。 */
    val heat: String = "",
) {
    fun toJson() = JSONObject()
        .put("id", id).put("title", title).put("cover", cover)
        .put("description", description).put("badge", badge).put("tags", tags)
        .put("contentType", contentType.storedValue)
        .put("rank", rank).put("heat", heat)
        .put("badgeInfo", JSONObject()
            .put("text", badgeInfo.text)
            .put("textColor", badgeInfo.textColor)
            .put("bgColors", org.json.JSONArray(badgeInfo.bgColors)))
    companion object {
        fun fromJson(o: JSONObject) = Series(
            o.str("id"), o.str("title"), o.str("cover"), o.str("description"),
            // 榜单/搜索等来源不下发 badge，集数在 totalEpisode/episodeCount/remark 里。
            // 补成统一的「全 N 集」，让海报的 badgeEpisodeCount() 能提取到集数并显示「共 N 集」。
            o.str("badge").ifBlank { badgeFromCount(o) }, o.str("tags"),
            ContentType.fromStored(o.optString("contentType")),
            rank = o.optInt("rank"), heat = o.str("heat"),
            badgeInfo = o.optJSONObject("badgeInfo")?.let { b ->
                val arr = b.optJSONArray("bgColors")
                DramaBadge(
                    text = b.str("text"), textColor = b.str("textColor"),
                    bgColors = if (arr == null) emptyList() else
                        (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() },
                )
            } ?: DramaBadge(),
        )

        /**
         * 榜单/搜索来源没有 badge，但会带 totalEpisode / episodeCount / remark（如 "655集"）。
         * 补成「全 N 集」文案，让海报的 [Series.badgeEpisodeCount] 能提取到集数、显示「共 N 集」。
         * 待上线剧 remark 是预约文案、没有数字集数，此时返回空串，交由预约角标自己显示。
         */
        private fun badgeFromCount(o: JSONObject): String {
            val n = o.optString("totalEpisode").toLongOrNull()?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt()
                ?: o.optString("episodeCount").toLongOrNull()?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt()
                ?: Regex("(\\d+)\\s*集").find(o.optString("remark"))?.groupValues?.getOrNull(1)
                    ?.toLongOrNull()?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt()
            return if (n != null && n > 0) "全 $n 集" else ""
        }
    }
}
/**
 * 详情页演员：来自官方 details 响应的 celebrities。
 * 漫剧/AI 剧没有真人演员，[Detail.actors] 为空，UI 按需隐藏整块。
 */
data class Actor(
    val id: String,
    val name: String,
    val role: String = "",
    val avatar: String = "",
    val intro: String = "",
    /**
     * 来源补充：榜单里是官方给的两段说明（「32部作品 · 双周追剧161万人」），
     * 详情页的演职员没有这个字段，保持空串。弹窗用它替代「共 N 部作品」那行。
     */
    val meta: String = "",
) {
    /** 官方演员作品接口要求纯数字 celebrity_id；缺 id 时整张卡不可进作品页。 */
    val worksCapable: Boolean get() = id.matches(Regex("[0-9]{1,30}"))
}

/**
 * 演员作品分页。
 *
 * 官方接口的游标语义是「已消耗行数」而不是页码：[nextOffset] 原样回传，
 * 不要用 page × count 反推——上游返回的条目里偶有畸形行被丢弃，页码会越翻越偏。
 */
data class ActorWorksPage(
    val items: List<Series>,
    val hasMore: Boolean,
    val nextOffset: Int,
    val totalCount: Int,
)

/**
 * 演员榜口径。
 *
 * [scriptId] 是官方 `bookmall/cell/change/v` 的子榜 id，固定写死而不是按名字猜：
 * 两个榜的语义完全不同（剧星看参演剧，星光看粉丝互动），
 * 官方改 id 时宁可报错，也不能把两个榜的数据混在一起。
 */
enum class ActorRankBoard(val label: String, val tagline: String, val scriptId: String) {
    DRAMA("剧星榜", "按参演剧集热度排序", "ranklist_series_actor"),
    STAR("星光榜", "按粉丝互动与动态排序", "ranklist_actor_fans"),
}

/**
 * 演员榜的一条。
 *
 * [changeType] 是官方 `rank_change_type`：实测 1=上升、2=下降、3=持平；
 * [changePlaces] 是变动名次，持平时为 0。两榜都按「位置」从 1 开始连续编号。
 */
data class ActorRankEntry(
    val actor: Actor,
    val rank: Int,
    val popularity: String = "",
    val details: List<String> = emptyList(),
    val changeType: Int = 0,
    val changePlaces: Int = 0,
) {
    val trendUp: Boolean get() = changeType == 1 && changePlaces > 0
    val trendDown: Boolean get() = changeType == 2 && changePlaces > 0

    /** 名次变动文案：上升/下降带位数，持平显示一条短横，不留空白。 */
    val changeText: String
        get() = when {
            trendUp -> "↑$changePlaces"
            trendDown -> "↓$changePlaces"
            else -> "—"
        }

    /** 卡片副标题：官方给的两段说明优先，拼不出来退回人气值。 */
    val note: String
        get() = details.filter { it.isNotBlank() }.joinToString(" · ").ifBlank { popularity }
}

/**
 * 演员榜分页。
 *
 * [sessionId] 是官方排行榜会话：首屏不带，第 2 页起必须原样回传，
 * 否则上游会重放第一页（实测第 2 页与第 1 页完全重合）。
 */
data class ActorRankPage(
    val items: List<ActorRankEntry>,
    val nextOffset: Int,
    val hasMore: Boolean,
    val sessionId: String = "",
)

/** 详情页附带的社交数据，缺失时各字段保持默认空值，调用方按需隐藏。 */
data class SeriesSocial(val rating: Double = 0.0, val ratingCount: String = "", val favoriteText: String = "", val heatText: String = "") {
    val isEmpty get() = rating<=0.0 && favoriteText.isBlank() && heatText.isBlank()
}
/**
 * 系列剧的一条：官方多季接口给出的季序号 + 该季剧集。
 * 标题里的「第二季」常带着完整剧名，列表里统一显示 [label]。
 */
data class SeasonEntry(
    val series: Series,
    val number: Int,
    /** 待上线季：无分集、不可播放，可直接本机预约（登录且有官方凭证时优先走云端预约）。 */
    val upcoming: Boolean = false,
    /** 官方预约凭证（官方 subscribe_item.item_id）；仅登录后走云端预约/取消时使用，空表示只能本机预约。 */
    val reservationId: String = "",
    /** 官方状态文案（如「待上线」「暂不可播放」）。 */
    val status: String = "",
    /** 该季是否已在「我的预约」里：季签据此显示 立即预约/取消预约。由 VM 按预约状态回写。 */
    val subscribed: Boolean = false,
) {
    val label: String get() = seasonLabel(number)
    /** 待上线季均可预约：没有官方凭证时也能记为本机预约。 */
    val reservable: Boolean get() = upcoming
}
data class Detail(
    val series: Series,
    val episodes: List<String>,
    val related: List<Series> = emptyList(),
    val sameName: List<Series> = emptyList(),
    val social: SeriesSocial = SeriesSocial(),
    val actors: List<Actor> = emptyList(),
    /** 由脚本「详情为空/无分集」错误码兜底出的空分集详情（非脚本正常下发的详情结构）。 */
    val fromEmptyError: Boolean = false,
) {
    /** Same-name entries with a finite season number beyond the current one (untitled season counts as 1). */
    val newerSeasons: List<Series> get() {
        val current=seasonNumber(series.title).let { if(it==Int.MAX_VALUE) 1 else it }
        return sameName.filter { val n=seasonNumber(it.title); n!=Int.MAX_VALUE && n>current }
    }
    /** The immediately following season, so auto-play continues in order instead of jumping to the latest. */
    val nextSeason: Series? get() = newerSeasons.minByOrNull { seasonNumber(it.title) }
}

/**
 * 详情页「待上线可预约」的判定口径。
 *
 * JS 收紧后待上线剧的详情不再返回 1 集占位，而是直接没有分集（脚本可能正常返回空 chapters，
 * 也可能抛 EMPTY_CHAPTERS / EMPTY_DETAIL，由桥接层统一转成 episodes 为空的可渲染详情）。
 * 这里统一判定：
 *  - 分集为空、且季信息未否定（未出现 / seasons 未返回 / 单季剧 seasons 为空都算未否定）→ 待上线，可预约；
 *  - 季列表里明确存在当前剧且 upcoming=false（脚本 seasons 只保留有分集可播的非预约季）→ 不给预约入口；
 *  - 入口剧卡明确带有正片分集或「全N集 / 更新至 / 完结」备注（在播剧特征）→ 不给预约入口，
 *    避免在播剧详情接口风控返回空数据时被误当成待上线；
 *  - 有真实分集的剧按正常播放处理（已预约记录的取消入口由 reserved 单独决定）。
 */
object DetailReservationPolicy {
    fun reservable(episodeCount: Int, seasonUpcoming: Boolean?, series: Series? = null): Boolean {
        if (episodeCount > 0 || seasonUpcoming == false) return false
        if (seasonUpcoming == true) return true
        if (series != null && hasKnownPlayableHint(series)) return false
        return true
    }

    /**
     * 兼容旧版脚本的一集占位（唯一一集 vid == 剧 ID）：不是可播分集，按 0 集处理。
     * 正常桥接层已剥除占位，这里保留给外部直接构造的 Detail 兜底。
     */
    fun playableEpisodeCount(episodes: List<String>, seriesId: String): Int =
        if (episodes.size == 1 && episodes[0] == seriesId) 0 else episodes.size

    /** 剧卡信息是否明确说明它已有正片（区别于「xx万人预约 / 预计上线」等待上线文案）。 */
    fun hasKnownPlayableHint(series: Series): Boolean {
        if (series.episodes.isNotEmpty()) return true
        val remark = series.badge.trim()
        if (remark.isBlank() || remark.contains("预约") || remark.contains("待上线") || remark.contains("上线")) {
            return false
        }
        return PLAYABLE_REMARK_REGEX.containsMatchIn(remark)
    }

    private val PLAYABLE_REMARK_REGEX = Regex("""全\s*\d+\s*集|更新至|已完结|完结""")

    /** 季签角标是「83集」这种裸集数（没有「全」）时，同样代表明确有正片。 */
    fun hasSeasonEpisodeHint(series: Series): Boolean {
        if (hasKnownPlayableHint(series)) return true
        val remark = series.badge.trim()
        if (remark.isBlank() || remark.contains("预约") || remark.contains("待上线") || remark.contains("上线")) {
            return false
        }
        return Regex("""\d+\s*集""").containsMatchIn(remark)
    }
}

/**
 * 预约凭证 ID（item_id）与上线后可播剧集 ID（series_id）不一致时的解析策略。
 *
 * 官方 /plan/v 的每一季都带 `subscribe_item.item_id`（即预约凭证），远端 JS 的
 * `seasons()` 将其作为 `SeasonEntry.reservationId` 透出。预约入口若仍拿着旧的预约
 * 凭证 ID 调 detail()，会得到空分集；而 `seasons(旧 ID)` 中官方已把该凭证绑定到
 * 换号后的在播季。因此只按 `reservationId == currentReservationId` 精确匹配，
 * 完全不依赖剧名：未预约的上一季凭证为空/不同，绝不会被误选。
 */
object DetailIdResolver {
    fun resolveFromSeasons(
        currentId: String,
        currentReservationId: String,
        seasons: List<SeasonEntry>,
    ): SeasonEntry? {
        val rid = currentReservationId.trim()
        if (rid.isEmpty()) return null
        val self = seasons.firstOrNull { it.series.id == currentId }
        if (self != null && !self.upcoming) return null
        return seasons.firstOrNull { entry ->
            !entry.upcoming && entry.series.id != currentId &&
                entry.reservationId.trim() == rid &&
                DetailReservationPolicy.hasSeasonEpisodeHint(entry.series)
        }
    }
}
data class RankPosition(val rank: Int?, val heat: String)
data class ComicRanking(val positions: Map<String,RankPosition>, val totalPages: Int, val updatedText: String)
data class CatalogPage(val items: List<Series>, val hasMore: Boolean, val ranking: ComicRanking? = null)
data class TheaterFilterOption(val id: String, val label: String)
data class TheaterFilterGroup(val type: String, val label: String, val options: List<TheaterFilterOption>)
data class TheaterCatalogPage(val catalog: CatalogPage, val filters: List<TheaterFilterGroup>, val nextOffset: Int?, val sessionId: String)
class SearchSessionExpiredException: IOException("搜索结果已过期，请从第 1 页重新搜索")
/** 平台对该集只产出了 ByteVC2 等电视无法解码的编码，重试与换清晰度都不会成功。 */
/** 播放信息接口返回了 HTTP 200 空体；已按有界退避重读仍未成功。 */
