// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.text.Normalizer

/** Shared season-title normalization and Chinese season-number parsing. */
internal fun baseName(title: String)=title.replace(SeasonPattern,"").trim().trim('：',':','-','·',' ')

private val SeasonPattern=Regex("""第\s*([0-9零〇一二两三四五六七八九十百千]+)\s*(?:季|部)""")

/**
 * 剧名比较用归一化：NFKC 全角转半角 → 小写 → 「第X季/第Y部」统一为阿拉伯数字「第N季」
 * → 去掉空白、标点与符号，只保留文字与数字。仅用于「是否同一部剧」的比较，不用于展示。
 */
fun normalizedSeriesTitle(title: String): String {
    val normalized = Normalizer.normalize(title.trim(), Normalizer.Form.NFKC).lowercase()
    val unified = SeasonPattern.replace(normalized) { m ->
        val n = chineseNumber(m.groupValues[1])
        if (n > 0) "第${n}季" else m.value
    }
    return buildString(unified.length) {
        for (ch in unified) if (ch.isLetterOrDigit()) append(ch)
    }
}

/**
 * 两个剧名是否指向同一部剧：归一化后相等；
 * 或去掉季号后的基础名相同且季号一致（缺省季号按第一季处理，如「某剧」与「某剧第一季」）。
 */
fun seriesTitlesMatch(a: String, b: String): Boolean {
    val na = normalizedSeriesTitle(a)
    val nb = normalizedSeriesTitle(b)
    if (na.isNotEmpty() && na == nb) return true
    val baseA = normalizedSeriesTitle(baseName(a))
    val baseB = normalizedSeriesTitle(baseName(b))
    if (baseA.isEmpty() || baseA != baseB) return false
    val sa = seasonNumber(a).let { if (it == Int.MAX_VALUE) 1 else it }
    val sb = seasonNumber(b).let { if (it == Int.MAX_VALUE) 1 else it }
    return sa == sb
}

fun seasonNumber(title: String): Int {
    val matched=SeasonPattern.find(title)?.groupValues?.get(1) ?: return Int.MAX_VALUE
    return chineseNumber(matched)
}
private fun chineseNumber(text: String): Int {
    text.toIntOrNull()?.let { return it }
    val digits=mapOf('零' to 0,'〇' to 0,'一' to 1,'二' to 2,'两' to 2,'三' to 3,'四' to 4,'五' to 5,'六' to 6,'七' to 7,'八' to 8,'九' to 9)
    val ten=text.indexOf('十')
    if(ten<0) return text.singleOrNull()?.let { digits[it] } ?: Int.MAX_VALUE
    val high=if(ten==0) 1 else digits[text.first()] ?: 1
    val low=if(ten==text.lastIndex) 0 else digits[text.last()] ?: 0
    return high*10+low
}

/**
 * 季序号的界面文案：1 → 第一季，12 → 第十二季。
 * 系列剧卡片只留「第几季」，完整剧名放副标题，列表扫读更干净。
 */
fun seasonLabel(number: Int): String {
    if (number <= 0) return "系列"
    if (number > 99) return "第${number}季"
    val digits = "零一二三四五六七八九"
    val label = when {
        number < 10 -> digits[number].toString()
        number == 10 -> "十"
        number < 20 -> "十" + digits[number % 10]
        number % 10 == 0 -> digits[number / 10].toString() + "十"
        else -> digits[number / 10].toString() + "十" + digits[number % 10]
    }
    return "第${label}季"
}
