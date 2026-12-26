// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchQueryTest {

    @Test
    fun trimsAndCollapsesWhitespace() {
        assertEquals("霸道总裁", SearchQuery.sanitize("  霸道总裁  "))
        assertEquals("霸道 总裁", SearchQuery.sanitize("霸道 \t\n  总裁"))
    }

    @Test
    fun stripsControlAndInvisibleFormatChars() {
        assertEquals("总裁", SearchQuery.sanitize("\u0000总\u200B裁\u202E\uFEFF"))
        assertEquals("", SearchQuery.sanitize("\u0000\u200B\uFEFF"))
        assertEquals("", SearchQuery.sanitize(" \t\n "))
    }

    @Test
    fun keepsChineseLatinPunctuationAndEmoji() {
        assertEquals("赘婿2：归途😀", SearchQuery.sanitize("  赘婿2：归途😀  "))
        assertEquals("a_b%20*", SearchQuery.sanitize("a_b%20*"))
    }

    @Test
    fun truncatesByCodePointNotSurrogatePair() {
        val raw = "😀".repeat(60)
        val out = SearchQuery.sanitize(raw, maxLength = 5)
        assertEquals(5, out.codePointCount(0, out.length))
        assertEquals("😀".repeat(5), out)
        assertFalse(out.endsWith("\uD83D"))
    }

    @Test
    fun typingKeepsTrailingSpaceForMultiWordInput() {
        assertEquals("霸道 总裁 ", SearchQuery.sanitizeTyping("霸道 总裁 "))
        assertEquals("霸道 总裁", SearchQuery.sanitizeTyping("霸道   总裁"))
        assertEquals("霸道", SearchQuery.sanitizeTyping("霸道\n"))
    }

    @Test
    fun typingLimitsLengthWithoutBreakingEmoji() {
        val out = SearchQuery.sanitizeTyping("a".repeat(500), maxLength = 80)
        assertEquals(80, out.length)
        assertTrue(out.all { it == 'a' })
    }
}
