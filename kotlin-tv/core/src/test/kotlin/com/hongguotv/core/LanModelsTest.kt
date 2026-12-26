// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LanModelsTest {
    @Test fun playbackRoundTrip() {
        val pb = LanModels.Playback(
            seriesId = "hongguo:123", title = "悲仙路", cover = "https://x/c.jpg",
            episodeId = "ep-9", episodeIndex = 8, episodeCount = 40, episodeLabel = "第9集",
            positionMs = 125_000L, durationMs = 600_000L, playing = true,
            episodes = listOf("ep-1", "ep-2", "ep-9"), senderName = "客厅电视",
        )
        val parsed = LanModels.Playback.fromJson(JSONObject(pb.toJson().toString()))
        assertEquals(pb, parsed)
    }

    @Test fun idlePlaybackAndWatchdog() {
        assertEquals(LanProtocol.Type.PLAY_IDLE, LanProtocol.Type.from("play_idle"))
        val envelope = LanProtocol.envelope(LanProtocol.Type.PLAY_IDLE, JSONObject().put("senderName", "客厅电视"))
        val (decodedType, decodedData) = LanProtocol.decodeEnvelope(envelope.toString().toByteArray(Charsets.UTF_8))!!
        assertEquals(LanProtocol.Type.PLAY_IDLE, decodedType)
        assertEquals("客厅电视", decodedData.optString("senderName"))
        // 未知消息类型对旧端安全忽略（decodeEnvelope 返回 null 而不是抛错或断流）。
        val unknown = envelope.put("t", "future_unknown_type").toString().toByteArray(Charsets.UTF_8)
        assertNull(LanProtocol.decodeEnvelope(unknown))
        // 空 Playback 默认即未播放态。
        val idle = LanModels.Playback(senderName = "客厅电视")
        val parsedIdle = LanModels.Playback.fromJson(JSONObject(idle.toJson().toString()))
        assertEquals("", parsedIdle.seriesId)
        assertFalse(parsedIdle.playing)
        assertEquals("客厅电视", parsedIdle.senderName)

        // 从未收到过播放状态（含建连首包未到）：不误触发索取或清空。
        assertEquals(LanModels.PlaybackWatchdog.Decision(false, false), LanModels.PlaybackWatchdog.evaluate(10_000L, 0L, 0L))
        // 4.5s 内仍有心跳：不动作。
        assertEquals(LanModels.PlaybackWatchdog.Decision(false, false), LanModels.PlaybackWatchdog.evaluate(14_499L, 10_000L, 0L))
        // 静默满 4.5s 且从未索取过：立即发 STATE_REQUEST，但暂不删卡片。
        assertEquals(LanModels.PlaybackWatchdog.Decision(true, false), LanModels.PlaybackWatchdog.evaluate(14_500L, 10_000L, 0L))
        // 1.5s 后又到 tick：请求被节流，不刷屏。
        assertEquals(LanModels.PlaybackWatchdog.Decision(false, false), LanModels.PlaybackWatchdog.evaluate(16_000L, 10_000L, 14_500L))
        // 静默超 15s 仍无回应：清空残留卡片，同时按节流继续索取。
        assertEquals(LanModels.PlaybackWatchdog.Decision(true, true), LanModels.PlaybackWatchdog.evaluate(25_000L, 10_000L, 20_000L))
        // 时钟回拨/时间戳异常时不误判过期。
        assertEquals(LanModels.PlaybackWatchdog.Decision(false, false), LanModels.PlaybackWatchdog.evaluate(5_000L, 10_000L, 0L))
    }

    @Test fun transferWatchdog() {
        // 未确认接收：60 秒才超时，59 秒时（差 1s 满 60s）尚未超时。
        assertFalse(LanModels.TransferWatchdog.isExpired(59_000L, 1_000L, outgoing = true, accepted = false))
        assertTrue(LanModels.TransferWatchdog.isExpired(61_000L, 1_000L, outgoing = true, accepted = false))
        // 已确认接收的发送方与接收方：45 秒无字节进展即超时。
        assertFalse(LanModels.TransferWatchdog.isExpired(45_999L, 1_000L, outgoing = true, accepted = true))
        assertFalse(LanModels.TransferWatchdog.isExpired(45_999L, 1_000L, outgoing = false, accepted = false))
        assertTrue(LanModels.TransferWatchdog.isExpired(46_000L, 1_000L, outgoing = false, accepted = false))
        // 未初始化或时钟回拨不误判。
        assertFalse(LanModels.TransferWatchdog.isExpired(99_000L, 0L, outgoing = true, accepted = false))
        assertFalse(LanModels.TransferWatchdog.isExpired(5_000L, 10_000L, outgoing = false, accepted = false))
    }

    @Test fun playbackActualVolumeRoundTrip() {
        val pb = LanModels.Playback(volume = 47, volumeLevel = 7, volumeMax = 15)
        val parsed = LanModels.Playback.fromJson(JSONObject(pb.toJson().toString()))
        assertEquals(47, parsed.volume)
        assertEquals(7, parsed.volumeLevel)
        assertEquals(15, parsed.volumeMax)
        // 老电视只报百分比时，档位字段保持未知，手机端回退到百分比显示。
        val legacy = LanModels.Playback.fromJson(JSONObject().put("volume", 30))
        assertEquals(30, legacy.volume)
        assertEquals(-1, legacy.volumeLevel)
        assertEquals(0, legacy.volumeMax)
        // 异常/超大档位字段直接丢弃，避免对端报文污染本地显示与滑条范围。
        val bogus = LanModels.Playback.fromJson(JSONObject()
            .put("volume", 50).put("volumeLevel", 99999).put("volumeMax", 5000))
        assertEquals(-1, bogus.volumeLevel)
        assertEquals(0, bogus.volumeMax)
    }

    @Test fun volumeLevelPercentConversionRoundTrip() {
        // 常见电视音量档位（15 档 / 100 档）下，档位 → 百分比 → 档位都能精确还原，
        // 保证手机端 ±1 微调在真实系统刻度上就是 ±1 档。
        for (max in listOf(1, 15, 30, 100)) {
            for (level in 0..max) {
                val percent = LanModels.volumePercent(level, max)
                assertEquals(level, LanModels.volumeLevel(percent, max))
            }
        }
        assertEquals(-1, LanModels.volumePercent(3, 0))
        assertEquals(-1, LanModels.volumeLevel(50, 0))
        assertEquals(-1, LanModels.volumeLevel(-1, 15))
    }

    @Test fun commandAndDanmaku() {
        val cmd = LanModels.Command(LanProtocol.Action.SEEK, positionMs = 30_000L)
        assertEquals(cmd, LanModels.Command.fromJson(JSONObject(cmd.toJson().toString())))
        val d = LanModels.Danmaku("好看！", 0xFFFFFF, "手机", 12L)
        assertEquals(d, LanModels.Danmaku.fromJson(JSONObject(d.toJson().toString())))
        assertNull(LanModels.Danmaku.fromJson(JSONObject().put("text", "   ")))
        assertNull(LanModels.Command.fromJson(JSONObject()))
    }

    @Test fun danmakuPositionRepeatAndSeasonCommand() {
        val d = LanModels.Danmaku(
            text = "太燃了", color = null, sender = "手机", atMs = 99L,
            position = 2, repeat = 999,
        )
        assertEquals(d, LanModels.Danmaku.fromJson(JSONObject(d.toJson().toString())))
        assertEquals(0, LanModels.danmakuPosition(-5))
        assertEquals(3, LanModels.danmakuPosition(9))
        assertEquals(1, LanModels.danmakuRepeat(0))
        assertEquals(999, LanModels.danmakuRepeat(5000))
        // 老端报文缺字段时回退到兼容默认
        val legacy = LanModels.Danmaku.fromJson(JSONObject().put("text", "老弹幕"))
        assertEquals(0, legacy?.position)
        assertEquals(1, legacy?.repeat)

        val cmd = LanModels.Command(LanProtocol.Action.SERIES, episodeIndex = 7, seriesId = "season-2")
        assertEquals(cmd, LanModels.Command.fromJson(JSONObject(cmd.toJson().toString())))
    }

    @Test fun remoteKeyCommandRoundTrip() {
        assertEquals(LanProtocol.Action.KEY, LanProtocol.Action.from("key"))
        val cmd = LanModels.Command(LanProtocol.Action.KEY, keyCode = 19) // KEYCODE_DPAD_UP
        assertEquals(cmd, LanModels.Command.fromJson(JSONObject(cmd.toJson().toString())))
        // 旧端报文缺 keyCode 时回退到 0
        val legacy = LanModels.Command.fromJson(JSONObject().put("action", "key"))
        assertEquals(0, legacy?.keyCode)
    }

    @Test fun handoffAckAndFallbackPacket() {
        val pb = LanModels.Playback("s1", "剧A", episodes = listOf("e1", "e2"), positionMs = 5_000L)
        val full = LanModels.handoffJson(pb, 42L)
        assertEquals(42L, full.optLong("requestId"))
        assertEquals(2, full.optJSONArray("episodes")!!.length())
        val lean = LanModels.handoffJson(pb, 42L, includeEpisodes = false)
        assertEquals(0, lean.optJSONArray("episodes")!!.length())
        assertEquals(5_000L, lean.optLong("positionMs"))

        val ack = LanModels.HandoffAck(42L, true, "剧A")
        assertEquals(ack, LanModels.HandoffAck.fromJson(JSONObject(ack.toJson().toString())))
        assertEquals(LanProtocol.Type.HANDOFF_ACK, LanProtocol.Type.from("handoff_ack"))
        assertEquals(LanProtocol.Type.SYNC_REQUEST, LanProtocol.Type.from("sync_request"))
    }

    @Test fun syncMergeFavoritesAndHistory() {
        val a = Series("s1", "剧A", cover = "", tags = "古装", episodes = listOf("e1"))
        val b = Series("s1", "", cover = "https://c", tags = "", episodes = listOf("e1", "e2"))
        val merged = LanModels.SyncMerge.favorites(listOf(a), listOf(b))
        assertEquals(1, merged.size)
        assertEquals("剧A", merged[0].title)
        assertEquals("https://c", merged[0].cover)
        assertEquals("古装", merged[0].tags)
        assertEquals(2, merged[0].episodes.size)

        val old = BackupProgress(a, "e1", 0, 1000L, 60_000L, false, 100L)
        val newer = BackupProgress(a, "e2", 1, 5000L, 60_000L, false, 200L)
        assertEquals("e2", LanModels.SyncMerge.history(listOf(old), listOf(newer)).first().episodeId)
        assertEquals("e2", LanModels.SyncMerge.history(listOf(newer), listOf(old)).first().episodeId)
    }

    @Test fun syncMergeWatchTimeAndSessions() {
        val local = mapOf("2026-12-22" to mapOf("s1" to 100L, "s2" to 40L))
        val remote = mapOf("2026-12-22" to mapOf("s1" to 60L, "s3" to 30L))
        val merged = LanModels.SyncMerge.watchDays(local, remote)
        assertEquals(100L, merged["2026-12-22"]!!["s1"])
        assertEquals(40L, merged["2026-12-22"]!!["s2"])
        assertEquals(30L, merged["2026-12-22"]!!["s3"])

        val row = LanModels.SyncMerge.SessionRow("s1", "剧A", "short", 1000L, 2000L, 60L)
        assertEquals(1, LanModels.SyncMerge.sessions(listOf(row), listOf(row)).size)
        assertEquals(2, LanModels.SyncMerge.sessions(listOf(row), listOf(row.copy(startAt = 3000L))).size)
    }
}
