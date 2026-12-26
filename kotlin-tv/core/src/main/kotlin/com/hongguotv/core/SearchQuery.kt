// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

/**
 * 搜索词规范化：过滤粘贴/输入法带入的控制字符、零宽与双向控制符，
 * 折叠首尾与连续空白，并按 Unicode 码点截断长度。
 *
 * 说明：
 *  - 普通中文、英文、数字、标点与 emoji 全部保留，只处理不可见/异常字符；
 *  - 脚本侧会把关键词拼进请求参数与正则/匹配逻辑，异常字符（换行、NUL、RTL 覆盖符）
 *    可能让 URL 编码、日志或展示错位，因此在进入 JS 与写入搜索历史前统一清洗；
 *  - 只在边界截断码点，不会把 emoji 代理对截成半个字符。
 */
object SearchQuery {
    const val MAX_LENGTH = 50
    /** 输入框允许的最大可见字符数（比提交上限稍宽，避免打字过程中被硬截断）。 */
    private const val MAX_TYPING_LENGTH = 80
    /** 超长粘贴先截断处理，避免对超大字符串做逐码点扫描。 */
    private const val MAX_SCAN_CODE_POINTS = 256

    private fun isInvisibleFormat(cp: Int): Boolean =
        cp in 0x200B..0x200F || cp in 0x202A..0x202E || cp in 0x2060..0x206F ||
            cp == 0xFEFF || cp == 0x00AD || cp == 0x061C

    /**
     * 提交/联想/写历史前的规范形式：去首尾空白、内部连续空白折叠为一个空格、限长。
     * 结果为空表示不应发起搜索。
     */
    fun sanitize(raw: String, maxLength: Int = MAX_LENGTH): String {
        val normalized = normalize(raw, maxLength.coerceAtLeast(1), keepTrailingSpace = false)
        return normalized.trim()
    }

    /**
     * 输入框实时规范化：过滤不可见控制字符并限制长度，但保留用户正在输入的那个结尾空格
     * （否则多词搜索时一打空格就被吞掉）。
     */
    fun sanitizeTyping(raw: String, maxLength: Int = MAX_TYPING_LENGTH): String =
        normalize(raw, maxLength.coerceAtLeast(1), keepTrailingSpace = true)

    private fun normalize(raw: String, maxLength: Int, keepTrailingSpace: Boolean): String {
        if (raw.isEmpty()) return ""
        val cap = maxLength.coerceAtLeast(1)
        val sb = StringBuilder(minOf(raw.length, cap * 2))
        var produced = 0
        var pendingSpace = false
        var scanned = 0
        var i = 0
        while (i < raw.length && produced <= cap && scanned < MAX_SCAN_CODE_POINTS) {
            val cp = raw.codePointAt(i)
            i += Character.charCount(cp)
            scanned++
            if (cp == '\t'.code || cp == '\n'.code || cp == '\r'.code || Character.isISOControl(cp)) {
                pendingSpace = true
                continue
            }
            if (isInvisibleFormat(cp)) continue
            if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
                pendingSpace = true
                continue
            }
            if (pendingSpace) {
                if (sb.isNotEmpty()) {
                    if (produced >= cap) break
                    sb.append(' ')
                    produced++
                }
                pendingSpace = false
            }
            if (produced >= cap) break
            sb.appendCodePoint(cp)
            produced++
        }
        // 正在输入的空格：输入以空白结尾且已有内容时保留一个尾随空格，光标位置才自然。
        if (keepTrailingSpace && produced in 1 until cap && endsWithSpace(raw) && sb.isNotEmpty() && sb.last() != ' ') {
            sb.append(' ')
        }
        return sb.toString()
    }

    private fun endsWithSpace(raw: String): Boolean {
        if (raw.isEmpty()) return false
        val cp = raw.codePointBefore(raw.length)
        // 只认真正的空格字符（含全角空格）；换行等控制符已过滤，不当成用户想保留的尾随空格。
        return !Character.isISOControl(cp) && (Character.isWhitespace(cp) || Character.isSpaceChar(cp))
    }
}
