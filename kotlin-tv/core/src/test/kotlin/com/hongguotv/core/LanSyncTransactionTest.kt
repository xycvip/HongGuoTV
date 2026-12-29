// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LanSyncTransactionTest {
    private fun payload(count: Int, tag: String = "a"): JSONObject {
        val arr = JSONArray()
        repeat(count) { i ->
            arr.put(JSONObject().put("id", "$tag-$i").put("title", "${tag}标题${i}_${"x".repeat(64)}"))
        }
        return JSONObject().put("favorites", arr).put("manualSync", true)
    }

    private fun acceptWrapper(
        peerId: String,
        w: JSONObject,
        now: Long,
    ): LanSyncAssembler.Result = LanSyncAssembler.accept(
        peerId = peerId,
        syncId = w.getString("syncId"),
        total = w.getInt("total"),
        seq = w.getInt("seq"),
        chunk = w.getJSONObject("part"),
        now = now,
        txEpoch = w.optString("txEpoch"),
        txSeq = w.optLong("txSeq", -1L),
    )

    @Test fun senderStopsImmediatelyOnFailedChunk() {
        val sent = mutableListOf<JSONObject>()
        val outcome = LanSyncSender.send(payload(6000)) { wrapper ->
            sent += wrapper
            sent.size < 2 // 第 2 片发送失败
        }
        assertFalse(outcome.ok)
        assertFalse(outcome.oversized)
        assertTrue("负载应被切成多片", outcome.totalParts >= 3)
        assertEquals("失败后不得继续发送后续分片", 2, sent.size)
        assertEquals(outcome.syncId, sent.first().getString("syncId"))
        assertTrue(sent.all { it.getString("syncId") == outcome.syncId })
        assertTrue(outcome.txEpoch.isNotBlank())
        assertTrue(outcome.txSeq > 0L)
        assertTrue(sent.all { it.getString("txEpoch") == outcome.txEpoch })
        assertTrue(sent.all { it.getLong("txSeq") == outcome.txSeq })
        assertEquals(0, sent.first().getInt("seq"))
        assertEquals(1, sent[1].getInt("seq"))
        assertEquals(outcome.totalParts, sent.first().getInt("total"))
    }

    @Test fun senderUsesProcessEpochAndMonotonicSequenceWithoutClock() {
        val a = LanSyncSender.nextTransactionId()
        val b = LanSyncSender.nextTransactionId()
        assertEquals(a.first, b.first)
        assertTrue("同一发送进程内事务序号必须单调递增", b.second > a.second)
    }

    @Test fun senderStopsWhenFrameOversized() {
        val sent = mutableListOf<JSONObject>()
        val outcome = LanSyncSender.send(payload(40), maxFrameBytes = 1024) { sent += it; true }
        assertFalse(outcome.ok)
        assertTrue(outcome.oversized)
        assertTrue("超限分片不得发送", sent.isEmpty())
        assertTrue(outcome.syncId.isNotBlank())
    }

    @Test fun completeOnlyAfterAllChunksArrive_evenOutOfOrder() {
        val wrappers = mutableListOf<JSONObject>()
        val outcome = LanSyncSender.send(payload(6000)) { wrappers += it; true }
        assertTrue(outcome.ok)
        assertEquals(outcome.totalParts, wrappers.size)

        LanSyncAssembler.clear()
        val reordered = wrappers.reversed()
        reordered.dropLast(1).forEachIndexed { index, w ->
            val res = acceptWrapper("tv-1", w, 1_000L + index)
            assertTrue("未收齐不得提交半包", res is LanSyncAssembler.Result.Progress)
        }
        val last = reordered.last()
        val complete = acceptWrapper("tv-1", last, 2_000L)
        assertTrue(complete is LanSyncAssembler.Result.Complete)
        val merged = (complete as LanSyncAssembler.Result.Complete).payload
        assertEquals(6000, merged.getJSONArray("favorites").length())
        assertTrue(merged.getBoolean("manualSync"))
        assertEquals(0, LanSyncAssembler.pendingCount())
    }

    @Test fun abortClearsPendingAssembly() {
        LanSyncAssembler.clear()
        val a = LanSyncSender.abortFrame("tx-abort")
        assertEquals("tx-abort", a.getString("syncId"))
        assertTrue(LanProtocol.decodeEnvelope(
            LanProtocol.envelope(LanProtocol.Type.SYNC_ABORT, a).toString().toByteArray(Charsets.UTF_8),
        )?.first == LanProtocol.Type.SYNC_ABORT)

        val first = LanSyncAssembler.accept(
            "tv-1", "tx-abort", 3, 0, JSONObject().put("favorites", JSONArray()),
            1_000L, txEpoch = "e1", txSeq = 1L,
        )
        assertTrue(first is LanSyncAssembler.Result.Progress)
        assertEquals(1, LanSyncAssembler.pendingCount())
        LanSyncAssembler.abort("tv-1", "tx-abort")
        assertEquals(0, LanSyncAssembler.pendingCount())
        val second = LanSyncAssembler.accept(
            "tv-1", "tx-abort", 3, 1, JSONObject().put("favorites", JSONArray()),
            1_100L, txEpoch = "e1", txSeq = 1L,
        )
        assertTrue("已中止事务的迟到分片不得复活", second is LanSyncAssembler.Result.Dropped)
        val third = LanSyncAssembler.accept(
            "tv-1", "tx-abort", 3, 2, JSONObject().put("favorites", JSONArray()),
            1_200L, txEpoch = "e1", txSeq = 1L,
        )
        assertTrue("中止后的剩余分片不得凑成完整包", third is LanSyncAssembler.Result.Dropped)
        // 同一设备后续更高序号的新事务不受影响。
        val fresh = LanSyncAssembler.accept(
            "tv-1", "tx-after-abort", 3, 0, JSONObject().put("favorites", JSONArray()),
            1_300L, txEpoch = "e1", txSeq = 2L,
        )
        assertTrue(fresh is LanSyncAssembler.Result.Progress)
        LanSyncAssembler.clear()
    }

    @Test fun newTransactionIsolatesOldPartialChunks() {
        LanSyncAssembler.clear()
        val oldPart = JSONObject().put("favorites", JSONArray().put(JSONObject().put("id", "stale")))
        val newPart = JSONObject().put("favorites", JSONArray().put(JSONObject().put("id", "fresh")))
        LanSyncAssembler.accept("tv-1", "old-tx", 2, 0, oldPart, now = 1_000L, txEpoch = "e1", txSeq = 1L)
        // 同设备序号更高的新事务到达，旧事务残留分片必须被隔离。
        val p1 = LanSyncAssembler.accept("tv-1", "new-tx", 2, 0, newPart, now = 1_100L, txEpoch = "e1", txSeq = 2L)
        assertTrue(p1 is LanSyncAssembler.Result.Progress)
        assertEquals(1, LanSyncAssembler.pendingCount())
        // 乱序到达的旧事务尾片不得误清新事务，也不得与新事务混装。
        val stale = LanSyncAssembler.accept("tv-1", "old-tx", 2, 1, oldPart, now = 1_200L, txEpoch = "e1", txSeq = 1L)
        assertTrue(stale is LanSyncAssembler.Result.Dropped)
        val complete = LanSyncAssembler.accept("tv-1", "new-tx", 2, 1, newPart, now = 1_300L, txEpoch = "e1", txSeq = 2L)
        assertTrue(complete is LanSyncAssembler.Result.Complete)
        val items = (complete as LanSyncAssembler.Result.Complete).payload.getJSONArray("favorites")
        assertEquals(2, items.length())
        assertEquals("fresh", items.getJSONObject(0).getString("id"))
        assertEquals("fresh", items.getJSONObject(1).getString("id"))
    }

    @Test fun clockRollbackOfEitherSideDoesNotRejectNewTransaction() {
        LanSyncAssembler.clear()
        val stale = JSONObject().put("favorites", JSONArray().put(JSONObject().put("id", "stale")))
        val fresh = JSONObject().put("favorites", JSONArray().put(JSONObject().put("id", "fresh")))
        // 单调时钟正常推进、单调 txSeq 递增：新事务必须正常被接受，与任何墙钟值无关。
        LanSyncAssembler.accept("tv-1", "tx-old", 2, 0, stale, now = 1_000L, txEpoch = "e1", txSeq = 7L)
        val first = LanSyncAssembler.accept(
            "tv-1", "tx-new", 2, 0, fresh,
            now = 1_050L, txEpoch = "e1", txSeq = 8L,
        )
        assertTrue("单调序号递增的新事务不得被拒绝", first is LanSyncAssembler.Result.Progress)
        val dropped = LanSyncAssembler.accept(
            "tv-1", "tx-old", 2, 1, stale,
            now = 1_100L, txEpoch = "e1", txSeq = 7L,
        )
        assertTrue(dropped is LanSyncAssembler.Result.Dropped)
        val complete = LanSyncAssembler.accept(
            "tv-1", "tx-new", 2, 1, fresh,
            now = 1_150L, txEpoch = "e1", txSeq = 8L,
        )
        assertTrue(complete is LanSyncAssembler.Result.Complete)
        val items = (complete as LanSyncAssembler.Result.Complete).payload.getJSONArray("favorites")
        assertEquals("fresh", items.getJSONObject(0).getString("id"))
        assertEquals("fresh", items.getJSONObject(1).getString("id"))
        LanSyncAssembler.clear()
    }

    @Test fun newSenderEpochImmediatelySupersedesOldSender() {
        LanSyncAssembler.clear()
        val oldPart = JSONObject().put("favorites", JSONArray().put(JSONObject().put("id", "old")))
        val newPart = JSONObject().put("favorites", JSONArray().put(JSONObject().put("id", "new")))
        LanSyncAssembler.accept("tv-2", "tx-old", 2, 0, oldPart, now = 1_000L, txEpoch = "boot-A", txSeq = 99L)
        // 发送端进程重启：epoch 变化且序号从 1 重新计数，旧事务立即作废。
        val p1 = LanSyncAssembler.accept("tv-2", "tx-new", 2, 0, newPart, now = 1_050L, txEpoch = "boot-B", txSeq = 1L)
        assertTrue(p1 is LanSyncAssembler.Result.Progress)
        assertEquals(1, LanSyncAssembler.pendingCount())
        val stale = LanSyncAssembler.accept("tv-2", "tx-old", 2, 1, oldPart, now = 1_100L, txEpoch = "boot-A", txSeq = 99L)
        assertTrue(stale is LanSyncAssembler.Result.Dropped)
        val complete = LanSyncAssembler.accept("tv-2", "tx-new", 2, 1, newPart, now = 1_150L, txEpoch = "boot-B", txSeq = 1L)
        assertTrue(complete is LanSyncAssembler.Result.Complete)
        LanSyncAssembler.clear()
    }

    @Test fun legacyChunksWithoutSequenceStillAssemble() {
        LanSyncAssembler.clear()
        val part = JSONObject().put("favorites", JSONArray().put(JSONObject().put("id", "legacy")))
        val p1 = LanSyncAssembler.accept("tv-3", "legacy-tx", 2, 0, part, now = 1_000L)
        val p2 = LanSyncAssembler.accept("tv-3", "legacy-tx", 2, 1, part, now = 1_100L)
        assertTrue(p1 is LanSyncAssembler.Result.Progress)
        assertTrue(p2 is LanSyncAssembler.Result.Complete)
        assertEquals(2, (p2 as LanSyncAssembler.Result.Complete).payload.getJSONArray("favorites").length())
        LanSyncAssembler.clear()
    }

    @Test fun duplicateChunkAndTtlExpiry() {
        LanSyncAssembler.clear()
        val chunk = JSONObject().put("favorites", JSONArray().put(JSONObject().put("id", "dup")))
        LanSyncAssembler.accept("tv-1", "tx-ttl", 2, 0, chunk, 1_000L, txEpoch = "e1", txSeq = 3L)
        LanSyncAssembler.accept("tv-1", "tx-ttl", 2, 0, chunk, 1_010L, txEpoch = "e1", txSeq = 3L)
        // 过期清理应在下一次 accept 时淘汰旧事务；其迟到分片不得复活。
        val expiredAt = 1_010L + LanSyncAssembler.SYNC_ASSEMBLY_TTL_MS + 1L
        val stale = LanSyncAssembler.accept(
            "tv-1", "tx-ttl", 2, 1, chunk,
            now = expiredAt, txEpoch = "e1", txSeq = 3L,
        )
        assertTrue(stale is LanSyncAssembler.Result.Dropped)
        val fresh = LanSyncAssembler.accept(
            "tv-1", "tx-after-ttl", 2, 0, chunk,
            now = expiredAt, txEpoch = "e1", txSeq = 4L,
        )
        assertTrue(fresh is LanSyncAssembler.Result.Progress)
        assertEquals(1, LanSyncAssembler.pendingCount())
        LanSyncAssembler.clear()
        assertEquals(0, LanSyncAssembler.pendingCount())
    }

    @Test fun peerHistoryIsBoundedWhenManyDevicesConnect() {
        LanSyncAssembler.clear()
        val chunk = JSONObject().put("favorites", JSONArray().put(JSONObject().put("id", "x")))
        val total = LanSyncAssembler.MAX_PEER_TX_HISTORY + 12
        repeat(total) { i ->
            LanSyncAssembler.accept(
                "device-$i", "tx-$i", 2, 0, chunk,
                now = 1_000L + i, txEpoch = "epoch-$i", txSeq = 1L,
            )
        }
        assertEquals(
            "新设备持续连接不得让设备历史无界增长",
            LanSyncAssembler.MAX_PEER_TX_HISTORY,
            LanSyncAssembler.peerHistoryCount(),
        )
        // 最近活跃设备仍可继续同步，不因淘汰而失效。
        val latest = LanSyncAssembler.accept(
            "device-${total - 1}", "tx-${total - 1}", 2, 1, chunk,
            now = 1_000L + total, txEpoch = "epoch-${total - 1}", txSeq = 2L,
        )
        assertTrue(latest is LanSyncAssembler.Result.Complete)
        // 已被淘汰的最旧设备重新出现时建立新基线，不会污染当前设备。
        val revived = LanSyncAssembler.accept(
            "device-0", "tx-revived", 2, 0, chunk,
            now = 2_000L, txEpoch = "epoch-new", txSeq = 1L,
        )
        assertTrue(revived is LanSyncAssembler.Result.Progress)
        assertTrue(LanSyncAssembler.peerHistoryCount() <= LanSyncAssembler.MAX_PEER_TX_HISTORY)
        LanSyncAssembler.clear()
    }

    @Test fun knownEpochsAreBoundedAcrossAppRestarts() {
        LanSyncAssembler.clear()
        val chunk = JSONObject().put("favorites", JSONArray().put(JSONObject().put("id", "x")))
        val epochs = LanSyncAssembler.MAX_KNOWN_EPOCHS_PER_PEER + 10
        repeat(epochs) { i ->
            val res = LanSyncAssembler.accept(
                "tv-restart", "tx-$i", 2, 0, chunk,
                now = 1_000L + i * 10, txEpoch = "boot-$i", txSeq = 1L,
            )
            assertTrue(res is LanSyncAssembler.Result.Progress)
        }
        assertEquals(
            "同一设备反复重启不得让 knownEpochs 无界增长",
            LanSyncAssembler.MAX_KNOWN_EPOCHS_PER_PEER,
            LanSyncAssembler.knownEpochCount("tv-restart"),
        )
        // 当前 epoch 必须始终保留，其后续分片可正常组装完成。
        val current = LanSyncAssembler.accept(
            "tv-restart", "tx-${epochs - 1}", 2, 1, chunk,
            now = 1_000L + epochs * 10, txEpoch = "boot-${epochs - 1}", txSeq = 1L,
        )
        assertTrue(current is LanSyncAssembler.Result.Complete)
        // 已淘汰的极旧 epoch 迟到分片不再被当作「已知旧实例」永久占据历史。
        val evictedOld = LanSyncAssembler.accept(
            "tv-restart", "tx-old-arrival", 2, 0, chunk,
            now = 1_000L + epochs * 10 + 1, txEpoch = "boot-0", txSeq = 1L,
        )
        assertTrue(evictedOld is LanSyncAssembler.Result.Progress)
        assertTrue(LanSyncAssembler.knownEpochCount("tv-restart") <= LanSyncAssembler.MAX_KNOWN_EPOCHS_PER_PEER)
        LanSyncAssembler.clear()
    }

    @Test fun idlePeerHistoryExpiresAfterTtl() {
        LanSyncAssembler.clear()
        val chunk = JSONObject().put("favorites", JSONArray().put(JSONObject().put("id", "x")))
        LanSyncAssembler.accept("tv-idle", "tx-1", 2, 0, chunk, 1_000L, txEpoch = "e1", txSeq = 1L)
        assertEquals(1, LanSyncAssembler.peerHistoryCount())
        val later = 1_000L + LanSyncAssembler.PEER_TX_IDLE_TTL_MS + 1L
        LanSyncAssembler.accept("tv-active", "tx-2", 2, 0, chunk, later, txEpoch = "e2", txSeq = 1L)
        assertEquals("空闲设备的历史应被回收", 1, LanSyncAssembler.peerHistoryCount())
        assertEquals(0, LanSyncAssembler.knownEpochCount("tv-idle"))
        assertEquals(1, LanSyncAssembler.knownEpochCount("tv-active"))
        LanSyncAssembler.clear()
    }

    @Test fun fullAbortClearsEpochHistoryAndBlocksLateChunks() {
        LanSyncAssembler.clear()
        val chunk = JSONObject().put("favorites", JSONArray().put(JSONObject().put("id", "x")))
        LanSyncAssembler.accept("tv-1", "tx-abort-all", 2, 0, chunk, 1_000L, txEpoch = "e1", txSeq = 1L)
        assertEquals(1, LanSyncAssembler.knownEpochCount("tv-1"))
        LanSyncAssembler.abort("tv-1", "")
        assertEquals(0, LanSyncAssembler.pendingCount())
        assertEquals("全量中止应清理该设备的 Epoch 历史", 0, LanSyncAssembler.knownEpochCount("tv-1"))
        assertEquals(0, LanSyncAssembler.peerHistoryCount())
        val late = LanSyncAssembler.accept("tv-1", "tx-abort-all", 2, 1, chunk, 1_100L, txEpoch = "e1", txSeq = 1L)
        assertTrue("已中止事务的迟到分片不得复活", late is LanSyncAssembler.Result.Dropped)
        val fresh = LanSyncAssembler.accept("tv-1", "tx-after", 2, 0, chunk, 1_200L, txEpoch = "e2", txSeq = 1L)
        assertTrue(fresh is LanSyncAssembler.Result.Progress)
        LanSyncAssembler.clear()
    }

    @Test fun abortedSyncIdRegistryIsBounded() {
        LanSyncAssembler.clear()
        val count = LanSyncAssembler.MAX_ABORTED_SYNC_IDS + 20
        repeat(count) { i -> LanSyncAssembler.abort("tv-1", "abort-$i") }
        assertTrue("中止记录必须留有上限", LanSyncAssembler.abortedSyncCount() <= LanSyncAssembler.MAX_ABORTED_SYNC_IDS)
        assertEquals(LanSyncAssembler.MAX_ABORTED_SYNC_IDS, LanSyncAssembler.abortedSyncCount())
        LanSyncAssembler.clear()
        assertEquals(0, LanSyncAssembler.abortedSyncCount())
    }

    @Test fun defaultClockIsMonotonicAndIndependentOfWallClock() {
        LanSyncAssembler.clear()
        val chunk = JSONObject().put("favorites", JSONArray().put(JSONObject().put("id", "mono")))
        // 不传 now：内部使用 System.nanoTime() 派生单调时钟，系统时间前跳/回拨均无法污染回收计时。
        val first = LanSyncAssembler.accept(
            "tv-mono", "tx-mono", 2, 0, chunk, txEpoch = "e1", txSeq = 1L,
        )
        assertTrue(first is LanSyncAssembler.Result.Progress)
        assertEquals(1, LanSyncAssembler.peerHistoryCount())
        val second = LanSyncAssembler.accept(
            "tv-mono", "tx-mono", 2, 1, chunk, txEpoch = "e1", txSeq = 1L,
        )
        assertTrue(second is LanSyncAssembler.Result.Complete)
        assertEquals(0, LanSyncAssembler.pendingCount())
        LanSyncAssembler.clear()
    }

    @Test fun perPeerLimitIsEnforcedForBothSequencedAndLegacyTransactions() {
        LanSyncAssembler.clear()
        val chunk = JSONObject().put("favorites", JSONArray().put(JSONObject().put("id", "x")))
        // 新协议：连续发起更高序号事务时，单设备在途数始终受上限约束且旧事务被清理。
        repeat(LanSyncAssembler.MAX_INCOMING_SYNCS_PER_PEER + 2) { i ->
            val res = LanSyncAssembler.accept(
                "tv-limit-new", "seq-tx-$i", 2, 0, chunk,
                now = 1_000L + i, txEpoch = "e1", txSeq = 1L + i.toLong(),
            )
            assertTrue(res is LanSyncAssembler.Result.Progress)
            assertTrue("单设备新协议并发不得超过上限", LanSyncAssembler.pendingCount() <= LanSyncAssembler.MAX_INCOMING_SYNCS_PER_PEER)
        }
        val revived = LanSyncAssembler.accept(
            "tv-limit-new", "seq-tx-0", 2, 1, chunk,
            now = 1_100L, txEpoch = "e1", txSeq = 1L,
        )
        assertTrue("被新序号或单设备上限淘汰的事务不得被迟到分片复活", revived is LanSyncAssembler.Result.Dropped)

        // 旧协议（无 Epoch/序号）同样受单设备并发上限约束。
        LanSyncAssembler.clear()
        repeat(LanSyncAssembler.MAX_INCOMING_SYNCS_PER_PEER + 2) { i ->
            val res = LanSyncAssembler.accept("tv-limit-old", "legacy-$i", 2, 0, chunk, now = 2_000L + i)
            assertTrue(res is LanSyncAssembler.Result.Progress)
            assertTrue("单设备旧协议并发不得超过上限", LanSyncAssembler.pendingCount() <= LanSyncAssembler.MAX_INCOMING_SYNCS_PER_PEER)
        }
        val oldRevived = LanSyncAssembler.accept("tv-limit-old", "legacy-0", 2, 1, chunk, now = 2_100L)
        assertTrue("旧协议被淘汰事务的迟到分片不得复活", oldRevived is LanSyncAssembler.Result.Dropped)
        LanSyncAssembler.clear()
    }

    @Test fun legacyFloodCannotStarveSequencedTransaction() {
        LanSyncAssembler.clear()
        val chunk = JSONObject().put("favorites", JSONArray().put(JSONObject().put("id", "x")))
        // 旧协议先占满全部槽位，新协议合法事务仍能进入并淘汰旧半包。
        repeat(LanSyncAssembler.MAX_INCOMING_SYNCS_PER_PEER) { i ->
            LanSyncAssembler.accept("tv-mix", "legacy-fill-$i", 2, 0, chunk, now = 1_000L + i)
        }
        val sequenced = LanSyncAssembler.accept(
            "tv-mix", "fresh-seq", 2, 0, chunk, now = 1_100L, txEpoch = "e2", txSeq = 1L,
        )
        assertTrue("旧协议占槽不得阻止新协议建立基线", sequenced is LanSyncAssembler.Result.Progress)
        assertEquals(1, LanSyncAssembler.pendingCount())
        // 新协议 + 一个旧协议已占满 2 个槽位时，新的旧协议半包不得挤掉新协议事务。
        assertTrue(LanSyncAssembler.accept("tv-mix", "legacy-one", 2, 0, chunk, now = 1_120L) is LanSyncAssembler.Result.Progress)
        val flood = LanSyncAssembler.accept("tv-mix", "legacy-flood", 2, 0, chunk, now = 1_150L)
        assertTrue("旧协议恶意占槽不得挤掉新协议事务", flood is LanSyncAssembler.Result.Dropped)
        val complete = LanSyncAssembler.accept(
            "tv-mix", "fresh-seq", 2, 1, chunk, now = 1_200L, txEpoch = "e2", txSeq = 1L,
        )
        assertTrue(complete is LanSyncAssembler.Result.Complete)
        LanSyncAssembler.clear()
    }

    @Test fun globalCapacityEvictionDoesNotAllowLateChunkRevival() {
        LanSyncAssembler.clear()
        val chunk = JSONObject().put("favorites", JSONArray().put(JSONObject().put("id", "x")))
        // 用旧协议填满全局在途上限，确保没有 Epoch/序号基线兜底。
        repeat(LanSyncAssembler.MAX_INCOMING_SYNCS) { i ->
            assertTrue(LanSyncAssembler.accept("peer-$i", "cap-$i", 2, 0, chunk, now = 1_000L + i) is LanSyncAssembler.Result.Progress)
        }
        assertTrue(LanSyncAssembler.accept("peer-new", "cap-new", 2, 0, chunk, now = 2_000L) is LanSyncAssembler.Result.Progress)
        assertEquals(LanSyncAssembler.MAX_INCOMING_SYNCS, LanSyncAssembler.pendingCount())
        val late = LanSyncAssembler.accept("peer-0", "cap-0", 2, 1, chunk, now = 2_100L)
        assertTrue("全局容量淘汰的事务不得被迟到分片复活", late is LanSyncAssembler.Result.Dropped)
        LanSyncAssembler.clear()
    }

    @Test fun ttlAndIdleEvictionDoNotAllowLateChunkRevival() {
        LanSyncAssembler.clear()
        val chunk = JSONObject().put("favorites", JSONArray().put(JSONObject().put("id", "x")))
        // 旧协议 TTL 过期后的迟到分片不得重建半包。
        LanSyncAssembler.accept("tv-ttl-old", "old-ttl", 2, 0, chunk, now = 1_000L)
        val expired = 1_000L + LanSyncAssembler.SYNC_ASSEMBLY_TTL_MS + 1L
        val late = LanSyncAssembler.accept("tv-ttl-old", "old-ttl", 2, 1, chunk, now = expired)
        assertTrue("TTL 淘汰后的旧协议迟到分片不得复活", late is LanSyncAssembler.Result.Dropped)
        assertEquals(0, LanSyncAssembler.pendingCount())

        // 设备历史空闲回收后，同 syncId 的迟到分片不得重建基线。
        LanSyncAssembler.accept("tv-idle-old", "idle-tx", 2, 0, chunk, now = 1_000L, txEpoch = "e1", txSeq = 1L)
        val afterIdle = 1_000L + LanSyncAssembler.PEER_TX_IDLE_TTL_MS + 1L
        val lateAfterIdle = LanSyncAssembler.accept("tv-idle-old", "idle-tx", 2, 1, chunk, now = afterIdle, txEpoch = "e1", txSeq = 1L)
        assertTrue("空闲历史回收后的迟到分片不得复活", lateAfterIdle is LanSyncAssembler.Result.Dropped)
        LanSyncAssembler.clear()
    }

    @Test fun peerHistoryEvictionDoesNotAllowOldTransactionRevival() {
        LanSyncAssembler.clear()
        val chunk = JSONObject().put("favorites", JSONArray().put(JSONObject().put("id", "x")))
        LanSyncAssembler.accept("device-0", "evicted-peer-tx", 2, 0, chunk, now = 1_000L, txEpoch = "epoch-0", txSeq = 1L)
        repeat(LanSyncAssembler.MAX_PEER_TX_HISTORY + 5) { i ->
            LanSyncAssembler.accept("other-$i", "other-tx-$i", 2, 0, chunk, now = 1_100L + i, txEpoch = "e-$i", txSeq = 1L)
        }
        val late = LanSyncAssembler.accept("device-0", "evicted-peer-tx", 2, 1, chunk, now = 2_000L, txEpoch = "epoch-0", txSeq = 1L)
        assertTrue("设备历史被淘汰后，其旧事务迟到分片不得复活", late is LanSyncAssembler.Result.Dropped)
        LanSyncAssembler.clear()
    }

    @Test fun legacyReplayIsBlockedEvenAfter128AbortedRecordsEvicted() {
        LanSyncAssembler.clear()
        val chunk = JSONObject().put("favorites", JSONArray().put(JSONObject().put("id", "replay")))
        val count = LanSyncAssembler.MAX_ABORTED_SYNC_IDS + 40
        repeat(count) { i -> LanSyncAssembler.abort("tv-replay", "legacy-old-$i") }
        assertEquals("精确中止集合必须有界", LanSyncAssembler.MAX_ABORTED_SYNC_IDS, LanSyncAssembler.abortedSyncCount())
        val replayed = LanSyncAssembler.accept("tv-replay", "legacy-old-0", 2, 0, chunk, now = 1_000L)
        assertTrue("超过 128 条中止记录后，最早旧协议事务仍不得重放", replayed is LanSyncAssembler.Result.Dropped)
        val replayedSecond = LanSyncAssembler.accept("tv-replay", "legacy-old-0", 2, 1, chunk, now = 1_010L)
        assertTrue("重放事务的所有分片都必须拒绝", replayedSecond is LanSyncAssembler.Result.Dropped)
        assertEquals(0, LanSyncAssembler.pendingCount())
        // 有界防重放不得误拦全新事务。
        assertTrue(LanSyncAssembler.accept("tv-replay", "legacy-fresh-${java.util.UUID.randomUUID()}", 2, 0, chunk, now = 1_020L)
            is LanSyncAssembler.Result.Progress)
        LanSyncAssembler.clear()
    }

    @Test fun newEpochSwitchBlocksLateLegacyFragments() {
        LanSyncAssembler.clear()
        val chunk = JSONObject().put("favorites", JSONArray().put(JSONObject().put("id", "epoch")))
        assertTrue(LanSyncAssembler.accept("tv-switch", "legacy-inflight", 2, 0, chunk, now = 1_000L)
            is LanSyncAssembler.Result.Progress)
        assertTrue("首次建立新协议基线时应清理旧协议在途事务",
            LanSyncAssembler.accept("tv-switch", "epoch-tx", 2, 0, chunk, now = 1_010L, txEpoch = "e2", txSeq = 1L)
                is LanSyncAssembler.Result.Progress)
        val late = LanSyncAssembler.accept("tv-switch", "legacy-inflight", 2, 1, chunk, now = 1_020L)
        assertTrue("旧协议事务被新 Epoch 清理后不得由迟到分片复活", late is LanSyncAssembler.Result.Dropped)
        assertTrue(LanSyncAssembler.accept("tv-switch", "epoch-tx", 2, 1, chunk, now = 1_030L, txEpoch = "e2", txSeq = 1L)
            is LanSyncAssembler.Result.Complete)
        assertTrue("Epoch 切换后再次重启并清理也必须登记旧协议中止",
            LanSyncAssembler.accept("tv-switch", "legacy-second", 2, 0, chunk, now = 1_040L) is LanSyncAssembler.Result.Progress)
        assertTrue(LanSyncAssembler.accept("tv-switch", "epoch-tx-2", 2, 0, chunk, now = 1_050L, txEpoch = "e3", txSeq = 1L)
            is LanSyncAssembler.Result.Progress)
        assertTrue(LanSyncAssembler.accept("tv-switch", "legacy-second", 2, 1, chunk, now = 1_060L)
            is LanSyncAssembler.Result.Dropped)
        LanSyncAssembler.clear()
    }

    @Test fun alternatingPeersReconnectEvictionAndCompletedReplayStayClosed() {
        LanSyncAssembler.clear()
        val chunk = JSONObject().put("favorites", JSONArray().put(JSONObject().put("id", "loop")))
        // 多设备交替发送（旧协议 + 新协议混合）。
        repeat(6) { i ->
            val peer = "alt-$i"
            assertTrue(LanSyncAssembler.accept(peer, "alt-old-$i", 2, 0, chunk, now = 1_000L + i) is LanSyncAssembler.Result.Progress)
            assertTrue(LanSyncAssembler.accept(peer, "alt-new-$i", 2, 0, chunk,
                now = 1_100L + i, txEpoch = "e-$i", txSeq = 1L) is LanSyncAssembler.Result.Progress)
            assertTrue("新 Epoch 建立必须中止同设备旧协议事务",
                LanSyncAssembler.accept(peer, "alt-old-$i", 2, 1, chunk, now = 1_200L + i) is LanSyncAssembler.Result.Dropped)
        }
        // 断连重连（abort(peer, "")）清理全量事务与历史，旧事务不得复活。
        LanSyncAssembler.abort("alt-0", "")
        assertTrue(LanSyncAssembler.accept("alt-0", "alt-new-0", 2, 1, chunk,
            now = 1_300L, txEpoch = "e-0", txSeq = 1L) is LanSyncAssembler.Result.Dropped)
        assertTrue(LanSyncAssembler.accept("alt-0", "after-reconnect", 2, 0, chunk,
            now = 1_310L, txEpoch = "e-0-new", txSeq = 1L) is LanSyncAssembler.Result.Progress)
        // 设备历史容量淘汰后，旧协议迟到分片仍被防重放位图挡住。
        repeat(LanSyncAssembler.MAX_PEER_TX_HISTORY + 4) { i ->
            LanSyncAssembler.accept("filler-$i", "filler-$i", 2, 0, chunk,
                now = 2_000L + i, txEpoch = "ef-$i", txSeq = 1L)
        }
        assertTrue(LanSyncAssembler.accept("alt-1", "alt-old-1", 2, 1, chunk, now = 3_000L)
            is LanSyncAssembler.Result.Dropped)
        // 完成后重放：既不能复活，也不能把正式结果重复提交。
        assertTrue(LanSyncAssembler.accept("done-peer", "done-tx", 2, 0, chunk, now = 3_100L) is LanSyncAssembler.Result.Progress)
        assertTrue(LanSyncAssembler.accept("done-peer", "done-tx", 2, 1, chunk, now = 3_110L) is LanSyncAssembler.Result.Complete)
        assertTrue(LanSyncAssembler.accept("done-peer", "done-tx", 2, 0, chunk, now = 3_120L) is LanSyncAssembler.Result.Dropped)
        assertTrue(LanSyncAssembler.accept("done-peer", "done-tx", 2, 1, chunk, now = 3_130L) is LanSyncAssembler.Result.Dropped)
        LanSyncAssembler.clear()
    }

    @Test fun longRunningTrafficKeepsReplayFilterBoundedAndNeverFalsePositives() {
        LanSyncAssembler.clear()
        val chunk = JSONObject().put("favorites", JSONArray().put(JSONObject().put("id", "long-run")))
        // 模拟长期高频旧协议同步，超过防重放集合容量以保证容量淘汰路径被真实执行。
        val count = LanSyncAssembler.MAX_SEEN_LEGACY_SYNCS + 64
        repeat(count) { i ->
            val id = "long-legacy-$i"
            assertTrue(LanSyncAssembler.accept("tv-long", id, 2, 0, chunk, now = 1_000L + i) is LanSyncAssembler.Result.Progress)
            assertTrue(LanSyncAssembler.accept("tv-long", id, 2, 1, chunk, now = 1_000L + i) is LanSyncAssembler.Result.Complete)
        }
        assertEquals("长期运行后防重放集合必须严格有界",
            LanSyncAssembler.MAX_SEEN_LEGACY_SYNCS, LanSyncAssembler.seenLegacySyncCount())
        assertEquals(0, LanSyncAssembler.pendingCount())
        // 精确指纹无假阳性：大量已完成事务后，全新 UUID 的旧协议事务仍须正常组装。
        repeat(64) { i ->
            val fresh = "fresh-${java.util.UUID.randomUUID()}"
            assertTrue(LanSyncAssembler.accept("tv-long", fresh, 2, 0, chunk, now = 50_000L + i) is LanSyncAssembler.Result.Progress)
            assertTrue(LanSyncAssembler.accept("tv-long", fresh, 2, 1, chunk, now = 50_000L + i) is LanSyncAssembler.Result.Complete)
        }
        // 刚结束的旧协议事务仍不得被重放。
        assertTrue(LanSyncAssembler.accept("tv-long", "long-legacy-${count - 1}", 2, 0, chunk, now = 51_000L)
            is LanSyncAssembler.Result.Dropped)
        LanSyncAssembler.clear()
        assertEquals(0, LanSyncAssembler.seenLegacySyncCount())
    }

    @Test fun sequencedTransactionsNeverConsumeLegacyReplayFilter() {
        LanSyncAssembler.clear()
        val chunk = JSONObject().put("favorites", JSONArray().put(JSONObject().put("id", "seq")))
        repeat(128) { i ->
            assertTrue(LanSyncAssembler.accept(
                "tv-seq", "seq-$i", 2, 0, chunk,
                now = 1_000L + i, txEpoch = "epoch-long", txSeq = 1L + i.toLong(),
            ) is LanSyncAssembler.Result.Progress)
            assertTrue(LanSyncAssembler.accept(
                "tv-seq", "seq-$i", 2, 1, chunk,
                now = 1_000L + i, txEpoch = "epoch-long", txSeq = 1L + i.toLong(),
            ) is LanSyncAssembler.Result.Complete)
        }
        assertEquals("新协议由 Epoch + 序号独立防护，不应消耗旧协议防重放集合",
            0, LanSyncAssembler.seenLegacySyncCount())
        val legacy = "legacy-after-seq-${java.util.UUID.randomUUID()}"
        assertTrue(LanSyncAssembler.accept("tv-seq", legacy, 2, 0, chunk, now = 2_000L) is LanSyncAssembler.Result.Progress)
        assertTrue(LanSyncAssembler.accept("tv-seq", legacy, 2, 1, chunk, now = 2_010L) is LanSyncAssembler.Result.Complete)
        LanSyncAssembler.clear()
    }
}
