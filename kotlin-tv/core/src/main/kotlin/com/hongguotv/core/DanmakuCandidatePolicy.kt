// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

/**
 * 「一键生成」官方弹幕候选的时效与分层策略（纯 JVM，供电视端采集与手机端筛选共用）。
 *
 * 电视端排轨时会预排播放位置未来 120 秒的弹幕，若直接把所有排轨失败的条目都当作
 * 「此刻没显示」上报，手机端按时间就近发出后，用户会看到弹幕比剧情提前 30 秒甚至更多。
 * 因此采集与选用都必须落在播放点附近的窄窗口内：
 *  - 过去 [PAST_MS]：刚过去但确实没挤进屏幕的；
 *  - 未来 [FUTURE_MS]：即将到达、此刻还排不下的，不允许提前太多。
 */
object DanmakuCandidatePolicy {
    /** 允许被视作「此刻丢弃」的过去时间窗。 */
    const val PAST_MS = 10_000L
    /** 允许被视作「此刻丢弃」的未来时间窗（与官方弹幕 30s 拉窗相比足够窄，不会提前 30s）。 */
    const val FUTURE_MS = 5_000L

    /** 手机端兜底放宽的过去窗口，用于抵消 1.5s 心跳与网络延迟。 */
    const val MOBILE_PAST_MS = 15_000L
    /** 手机端兜底放宽的未来窗口。 */
    const val MOBILE_FUTURE_MS = 8_000L

    /** 未来的弹幕在排序时追加的惩罚，避免「未来 3s」排在「过去 1s」前面而显得提前。 */
    private const val FUTURE_PENALTY_MS = 60_000L

    fun inWindow(at: Long, anchor: Long, pastMs: Long = PAST_MS, futureMs: Long = FUTURE_MS): Boolean =
        at >= anchor - pastMs && at <= anchor + futureMs

    /** 距「此刻」的排序键：越小越优先；已过去的优先于未来的。 */
    fun recencyKey(at: Long, nowPos: Long): Long =
        if (at <= nowPos) nowPos - at else (at - nowPos) + FUTURE_PENALTY_MS

    fun <T> sortByRecency(items: List<T>, nowPos: Long, offsetOf: (T) -> Long): List<T> =
        items.sortedBy { recencyKey(offsetOf(it), nowPos) }

    /**
     * 分层抽样：每一层最多取 1 条，按层顺序轮转补足 [limit]，
     * 避免同一来源把 3 个候选位全占满（方案 4：候选分层 + 标签化展示）。
     */
    fun <T> pickLayered(groups: List<List<T>>, limit: Int): List<T> {
        if (limit <= 0) return emptyList()
        val nonEmpty = groups.filter { it.isNotEmpty() }
        if (nonEmpty.isEmpty()) return emptyList()
        val out = ArrayList<T>(limit)
        var round = 0
        while (out.size < limit) {
            var added = false
            for (group in nonEmpty) {
                val item = group.getOrNull(round) ?: continue
                if (item in out) continue
                out.add(item)
                added = true
                if (out.size >= limit) break
            }
            if (!added) break
            round++
        }
        return out
    }

    /**
     * 评论转弹幕的显示宽度上限（半角单位）：全角/中日韩字符按 2、半角按 1。
     * 手机候选卡片为单行 12.5sp、前面还带标签，约 19 个汉字可完整显示；
     * 超长评论在候选生成阶段直接剔除，不靠省略号显示不全的内容。
     */
    const val MAX_COMMENT_UNITS = 38
    /** 评论最短显示宽度，排除单字/单符号噪声。 */
    const val MIN_COMMENT_UNITS = 2

    /** 按全角 2、半角 1 估算显示宽度；增补平面字符（emoji 等）按全角 2。 */
    fun displayUnits(text: String): Int = text.sumOf { ch ->
        when {
            ch.isHighSurrogate() -> 2
            ch.isLowSurrogate() -> 0
            ch.code >= 0x2E80 || ch in '\uFF01'..'\uFF60' || ch in '\uFFE0'..'\uFFE6' -> 2
            else -> 1
        }
    }

    /** 清洗空白与控制字符后按显示宽度与有效内容过滤；不合法返回 null。 */
    fun sanitizeComment(raw: String): String? {
        val clean = raw
            .filter { ch ->
                ch !in '\u0000'..'\u001F' && ch != '\u007F' &&
                    ch !in '\u200B'..'\u200F' && ch != '\uFEFF'
            }
            .replace(Regex("\\s+"), " ")
            .trim()
        val units = displayUnits(clean)
        if (clean.count { !it.isWhitespace() } < 2 || units < MIN_COMMENT_UNITS || units > MAX_COMMENT_UNITS) return null
        // 全角标点/符号不计为有效内容，排除「！！！？？？」这类纯符号噪声。
        if (clean.none { it.isLetterOrDigit() }) return null
        return clean
    }

    /** 按点赞降序筛选评论候选：清洗、剔除过长/纯符号、去重并排除已发送文本。 */
    fun filterCommentCandidates(
        items: List<CommentFocusItem>,
        exclude: Set<String> = emptySet(),
        limit: Int = 30,
    ): List<CommentFocusItem> {
        if (limit <= 0) return emptyList()
        val seen = HashSet<String>(exclude)
        return items
            .sortedByDescending { it.likes }
            .mapNotNull { item -> sanitizeComment(item.text)?.let { it to item.likes } }
            .filter { (text, _) -> seen.add(text) }
            .take(limit)
            .map { (text, likes) -> CommentFocusItem(text, likes) }
    }
}
