// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.json.JSONObject

/**
 * 官方搜索综合页里预约卡给出的上线映射结果（`search_tabs[].data[].subscribe_items[]`）。
 *
 * 只认预约编号完全相同的卡片；剧名仅作搜索词，不参与匹配。
 *  - [seriesId]：该预约卡明确给出的正片 `series_id`（仅当唯一时非空）；
 *  - [conflict]：同一预约编号出现多个不同的 `series_id`，调用方必须放弃、不得猜测。
 */
data class ReservationRelease(
    val seriesId: String = "",
    val conflict: Boolean = false,
)

/** 解析官方搜索响应里的预约卡映射，逻辑对齐 OOIUa/hongguo-android 的 parseUpcomingRelease。 */
object ReservationReleaseParser {
    private val ID = Regex("[1-9][0-9]{0,29}")

    /**
     * @param responseJson `fetchAppSignedRaw` 返回的完整 JSON 文本。
     * @param reservationIds 该预约可能使用的官方预约编号（`subscribe_item.item_id`）。
     * 响应里没有任何一行命中时返回 null（搜索未给出结果，不代表预约已上线）。
     */
    fun parse(responseJson: String?, reservationIds: Set<String>): ReservationRelease? {
        val ids = reservationIds.mapNotNull { it.trim().takeIf(ID::matches) }.toSet()
        if (responseJson.isNullOrBlank() || ids.isEmpty()) return null
        val root = runCatching { JSONObject(responseJson) }.getOrNull() ?: return null
        val tabs = root.optJSONArray("search_tabs") ?: return null
        val linked = LinkedHashSet<String>()
        var matched = false
        for (tabIndex in 0 until tabs.length()) {
            val cells = tabs.optJSONObject(tabIndex)?.optJSONArray("data") ?: continue
            for (cellIndex in 0 until cells.length()) {
                val items = cells.optJSONObject(cellIndex)?.optJSONArray("subscribe_items") ?: continue
                for (itemIndex in 0 until items.length()) {
                    val row = items.optJSONObject(itemIndex) ?: continue
                    if (idOf(row, "item_id") !in ids) continue
                    matched = true
                    listOfNotNull(
                        row,
                        row.optJSONObject("subscribe_data"),
                        row.optJSONObject("video_data"),
                    ).forEach { source ->
                        val linkedId = idOf(source, "series_id")
                        if (linkedId.isNotEmpty()) linked += linkedId
                    }
                }
            }
        }
        if (!matched) return null
        return ReservationRelease(
            seriesId = linked.singleOrNull().orEmpty(),
            conflict = linked.size > 1,
        )
    }

    /** 读取 `<key>_str`（精确大整数字符串）优先，回退数值型 `<key>`；非合法 ID 返回空串。 */
    private fun idOf(row: JSONObject, key: String): String {
        val exact = row.optString(key + "_str").trim()
        if (ID.matches(exact)) return exact
        val raw = row.optString(key).trim()
        return if (ID.matches(raw)) raw else ""
    }
}
