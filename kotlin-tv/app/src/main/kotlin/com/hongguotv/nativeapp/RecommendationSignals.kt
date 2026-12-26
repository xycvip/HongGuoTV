// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import com.hongguotv.core.SearchQuery
import com.hongguotv.js.SharedPrefsJsKeyValueStore
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate

/**
 * 把端内已有的观看行为压缩成一份「推荐信号」，写进脚本侧 KV：
 * 键 `hg:signals:v1`，main.js 通过 `host.cacheGet("hg:signals:v1")` 读取。
 *
 * 为什么走脚本侧 KV 而不是改 JS 调用签名：main.js 的「猜你喜欢（guessFeedPersonalized）」
 * 「剧场（theater）」「综合找剧（catalogPage）」三条取数路径都在脚本里执行，且原生调用点
 * 很多；写同一份宿主 KV（SharedPreferences `hongguo-js-kv`）是脚本自己能读到、不改任何
 * 老签名的通道（脚本缺这段逻辑时只是忽略该键，完全向后兼容）。
 *
 * 信号只放聚合后的行为与题材，不放任何账号明文：
 *  - WatchTimeStore：近 60 天按剧累计观看秒数 + 最近观看时间；
 *  - Library.history：播放进度是否完播；
 *  - Library.favorites：收藏（强正反馈）；
 *  - 每部剧已有的题材字段（Series.tags）与内容类型（contentType）；
 *  - Library.searches 最近 20 条搜索词（显式兴趣信号）。
 * 最多 80 部，收藏优先，其次按最近时间倒序；脚本据此算标签权重与时间衰减。
 */
object RecommendationSignals {
    const val KEY = "hg:signals:v1"

    private const val MAX_SERIES = 80
    private const val MAX_FAVORITES = 30
    private const val WINDOW_DAYS = 90L
    private const val WATCH_DAYS = 60L
    private const val THROTTLE_MS = 8_000L

    @Volatile private var lastJson: String? = null
    @Volatile private var lastPublishAt: Long = 0L

    /**
     * 计算并落盘信号；8 秒内重复调用直接复用上次结果（猜你喜欢/剧场多个入口会连续触发）。
     * 本地库尚未加载完成时返回上次结果，不触发读盘。
     */
    fun publish(context: Context, library: Library, force: Boolean = false): String? {
        val now = System.currentTimeMillis()
        val cached = lastJson
        if (!force && cached != null && now - lastPublishAt < THROTTLE_MS) return cached
        if (!library.isLoaded) return cached
        val json = runCatching { build(library, now) }.getOrNull() ?: return cached
        runCatching {
            // SharedPreferences 在同一进程是同一实例：apply 写入内存立即可见，
            // 紧接着新建 QuickJS runtime 的脚本也能读到新值。
            SharedPrefsJsKeyValueStore(context.applicationContext).set(KEY, json, null)
        }
        lastJson = json
        lastPublishAt = now
        return json
    }

    private data class Row(
        val id: String,
        var tags: String = "",
        var ct: String = "",
        var sec: Long = 0L,
        var done: Boolean = false,
        var fav: Boolean = false,
        var at: Long = 0L,
    )

    private fun build(library: Library, now: Long): String {
        val rows = LinkedHashMap<String, Row>()
        fun row(id: String) = rows.getOrPut(id) { Row(id) }

        runCatching {
            library.history().forEach { p ->
                val id = p.series.id
                if (id.isBlank()) return@forEach
                val r = row(id)
                r.tags = p.series.tags
                r.ct = p.series.contentType.name
                if (p.completed) r.done = true
                if (p.updatedAt > r.at) r.at = p.updatedAt
            }
        }
        runCatching {
            library.favorites().forEach { s ->
                if (s.id.isBlank()) return@forEach
                val r = row(s.id)
                r.fav = true
                if (s.tags.isNotBlank()) r.tags = s.tags
                if (r.ct.isBlank()) r.ct = s.contentType.name
            }
        }
        runCatching {
            val today = LocalDate.now()
            library.watchTime.rangeEntries(today.minusDays(WATCH_DAYS), today).forEach { e ->
                if (e.seriesId.isBlank()) return@forEach
                val r = row(e.seriesId)
                r.sec = e.seconds
                if (e.lastAt > r.at) r.at = e.lastAt
            }
        }

        val cutoff = now - WINDOW_DAYS * 24 * 60 * 60 * 1000L
        val eligible = rows.values.filter { it.id.isNotBlank() && (it.at >= cutoff || it.fav || it.sec > 0) }
        val byRecent = eligible.sortedByDescending { it.at }
        val favorites = byRecent.filter { it.fav }.take(MAX_FAVORITES)
        val merged = (favorites + byRecent.filterNot { it.fav }).distinctBy { it.id }.take(MAX_SERIES)

        val arr = JSONArray()
        merged.forEach { r ->
            // 没有任何可画像特征的行对脚本没贡献，跳过省体积。
            if (r.tags.isBlank() && r.ct.isBlank()) return@forEach
            arr.put(JSONObject().apply {
                put("id", r.id)
                put("t", r.tags)
                put("ct", r.ct)
                put("sec", r.sec)
                if (r.done) put("done", 1)
                if (r.fav) put("fav", 1)
                put("at", r.at)
            })
        }
        // 最近搜索词（最多 20，按「最近搜索在前」顺序）：比观看更明确的显式兴趣信号，
        // 脚本用它做标题/题材/简介文本命中加权，也用来补题材权重。
        // 与搜索入口共用 SearchQuery 清洗：过滤控制符/零宽符、折叠空白、按码点截断，
        // 避免历史中残留的异常词把脚本侧文本匹配带偏或撑大信号 JSON。
        val queryArr = JSONArray()
        val seenQueries = HashSet<String>()
        runCatching {
            library.searches().forEach { q ->
                if (queryArr.length() >= 20) return@forEach
                val text = SearchQuery.sanitize(q.query, maxLength = 40)
                if (text.isNotEmpty() && seenQueries.add(text)) {
                    queryArr.put(JSONObject().apply {
                        put("q", text)
                        put("ct", q.type.name)
                    })
                }
            }
        }
        return JSONObject().apply {
            put("v", 1)
            put("at", now)
            put("series", arr)
            put("queries", queryArr)
        }.toString()
    }
}
