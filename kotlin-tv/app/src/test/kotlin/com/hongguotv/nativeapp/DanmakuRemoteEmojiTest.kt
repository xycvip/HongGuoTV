// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import org.junit.Assert.assertEquals
import org.junit.Test

/** 远端弹幕展示文本：与本地弹幕、评论焦点弹幕共用 DanmakuEmoji 映射。 */
class DanmakuRemoteEmojiTest {

    @Test
    fun remoteTextExpandsPlatformEmojiCodes() {
        assertEquals("😍太绝了", remoteDanmakuDisplayText("[爱慕]太绝了"))
        assertEquals("😄🤦", remoteDanmakuDisplayText("[大笑][捂脸]"))
        assertEquals("原样保持[未知表情]", remoteDanmakuDisplayText("原样保持[未知表情]"))
    }

    @Test
    fun remoteTextDisplayIsIdempotentForAlreadyExpandedEmoji() {
        assertEquals("😍太绝了", remoteDanmakuDisplayText("😍太绝了"))
        assertEquals("😂🤦", remoteDanmakuDisplayText("😂🤦"))
    }

    @Test
    fun remoteTextDropsStickerPlaceholder() {
        // U+FFFC 是官方客户端自绘贴图占位符，无法还原图片，与弹幕链路一样直接丢弃。
        assertEquals("你好", remoteDanmakuDisplayText("你\uFFFC好"))
    }

    @Test
    fun remoteTextIsCappedAtEightyCharsAfterExpansion() {
        val long = "[大笑]".repeat(50)
        assertEquals(80, remoteDanmakuDisplayText(long).length)
    }
}
