// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import com.hongguotv.core.RecommendationCursor
import org.json.JSONArray
import org.json.JSONObject

/**
 * 「猜你喜欢」官方分页状态（跨进程持久化）。
 *
 * 新版 main.js 的 recommendations() 不再使用页码，而是返回 offset + sessionId +
 * cellId + showType 组合游标；同时需要把已消费 ID 通过 seen 回传。只保存页码会在
 * 重启后重新从推荐流头部开始，造成重复推荐或分页错位。
 *
 * TTL 与 main.js 推荐会话保持一致（2 小时）。会话过期后必须从 cursor=null 建立新会话，
 * 不能拿旧 cell/session 去请求已经失效的官方分页。
 */
data class FeedRecommendationState(
    val cursor: RecommendationCursor,
    val seen: List<String>,
)

class FeedCursorStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("feed-cursor-v1", Context.MODE_PRIVATE)

    private data class Stored(
        val nextPage: Int,
        val cursor: RecommendationCursor,
        val seen: List<String>,
    )

    /** 逻辑请求计数仅供原生端限制每轮补页数；真正的分页位置以 loadState() 的游标为准。 */
    fun load(): Int = read()?.nextPage ?: 1

    /** 完整的官方分页游标与已消费 ID。过期或坏数据一律清空。 */
    fun loadState(): FeedRecommendationState? =
        read()?.let { FeedRecommendationState(it.cursor, it.seen) }

    /** 更新逻辑请求计数。写 1 表示当前信息流已到底，清空游标以便下次建立新会话。 */
    fun save(nextPage: Int) {
        if (nextPage <= 1) {
            clear()
            return
        }
        val current = read()
        val cursor = current?.cursor ?: RecommendationCursor(genre = HOME_FEED, offset = 0)
        write(nextPage, cursor, current?.seen.orEmpty())
    }

    /** 每次成功消费推荐页后保存 JS 返回的游标，并把本页 ID 追加到 seen。 */
    fun saveRecommendation(cursor: RecommendationCursor, seen: List<String>) {
        require(cursor.genre == HOME_FEED)
        val current = read()
        write(current?.nextPage ?: 1, cursor, seen.asSequence()
            .filter { it.matches(Regex("[0-9]{1,32}")) }
            .distinct()
            .toList()
            .takeLast(MAX_SEEN))
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    private fun read(): Stored? {
        val raw = prefs.getString(KEY_STATE, null) ?: return null
        val parsed = runCatching { JSONObject(raw) }.getOrNull()
        if (parsed == null) {
            clear()
            return null
        }
        val savedAt = parsed.optLong("savedAt")
        if (savedAt <= 0L || System.currentTimeMillis() - savedAt !in 0..TTL_MS) {
            clear()
            return null
        }
        val rawCursor = parsed.optJSONObject("cursor") ?: run {
            clear()
            return null
        }
        val genre = rawCursor.optString("genre")
        val offset = rawCursor.optInt("offset", -1)
        if (genre != HOME_FEED || offset < 0) {
            clear()
            return null
        }
        val rows = parsed.optJSONArray("seen") ?: JSONArray()
        val seen = (0 until rows.length()).map { rows.optString(it) }
            .filter { it.matches(Regex("[0-9]{1,32}")) }
            .distinct()
            .takeLast(MAX_SEEN)
        return Stored(
            nextPage = parsed.optInt("nextPage", 1).coerceAtLeast(1),
            cursor = RecommendationCursor(
                genre = genre,
                offset = offset,
                sessionId = rawCursor.optString("sessionId"),
                cellId = rawCursor.optString("cellId"),
                showType = rawCursor.optString("showType"),
            ),
            seen = seen,
        )
    }

    private fun write(nextPage: Int, cursor: RecommendationCursor, seen: List<String>) {
        val cursorJson = JSONObject()
            .put("genre", cursor.genre)
            .put("offset", cursor.offset)
            .put("sessionId", cursor.sessionId)
            .put("cellId", cursor.cellId)
            .put("showType", cursor.showType)
        val state = JSONObject()
            .put("nextPage", nextPage.coerceAtLeast(1))
            .put("savedAt", System.currentTimeMillis())
            .put("cursor", cursorJson)
            .put("seen", JSONArray(seen.takeLast(MAX_SEEN)))
        prefs.edit().putString(KEY_STATE, state.toString()).apply()
    }

    companion object {
        private const val KEY_STATE = "recommendation_state_v2"
        private const val HOME_FEED = "home_feed"
        private const val MAX_SEEN = 540
        /** 与 main.js 的 FEED_STATE_TTL / recommendation session TTL 一致（2 小时）。 */
        private const val TTL_MS = 2L * 60 * 60 * 1000
    }
}
