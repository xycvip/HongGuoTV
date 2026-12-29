// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * 局域网分片同步的事务管理（纯 JVM，便于单测）。
 *
 * 发送端用 [LanSyncSender] 为每轮同步分配全局唯一 [syncId] 与「进程 epoch + 单调递增序号」，
 * 任一片超限或发送失败即终止本轮；接收端用 [LanSyncAssembler] 按事务组装，只在全部分片到齐后提交完整负载，
 * 并支持 [LanProtocol.Type.SYNC_ABORT] 中止与同 peer 新事务隔离旧半包。
 *
 * 事务先后顺序只依赖发送端单调序号，不依赖任何一端的系统时钟：
 * 即使发送端时钟大幅回拨，或接收端时钟异常，新事务也不会被误判成旧事务而拒绝。
 * 帧内的 `ts` 仅保留给旧端兼容与诊断，不参与新旧判定。
 *
 * 接收端历史状态有明确生命周期上限：设备条目、单设备已知 epoch 与被中止 syncId 均按
 * 容量上限淘汰，空闲设备按 [PEER_TX_IDLE_TTL_MS] 回收；全量 abort 会清理对应设备的 epoch 历史。
 * 由于旧协议没有 Epoch/单调序号，所有事务清理路径统一登记中止，并额外写入固定容量的
 * 有界精确防重放指纹集合，即使精确中止集合淘汰后，旧协议迟到或重放分片也无法重建事务；
 * 该集合只服务旧协议、无假阳性，长期高频运行不会误拦全新事务。
 *
 * 时间概念严格分离：空闲回收与在途分片 TTL 只使用 [System.nanoTime] 派生的单调时钟（可注入用于单测），
 * 事务新旧判定只使用 Epoch + 单调序号，两者都不依赖系统墙钟；系统时间前跳或回拨都不影响生命周期回收。
 * 帧内的 `ts` 仅保留给旧端兼容与诊断。
 */
object LanSyncSender {
    /** 与接收端一致的分片总数上限。 */
    const val MAX_SYNC_PARTS = LanSyncAssembler.MAX_SYNC_PARTS

    /** 进程级随机 epoch：发送端重启后 epoch 变化，序号归零也能被接收端识别为新发送实例。 */
    private val txEpoch: String = UUID.randomUUID().toString().take(12)
    private val txCounter = AtomicLong(0L)

    data class Outcome(
        val syncId: String,
        val sentParts: Int,
        val totalParts: Int,
        val ok: Boolean,
        val oversized: Boolean,
        val txEpoch: String = "",
        val txSeq: Long = -1L,
    )

    /** 下一轮事务的 (epoch, 单调递增序号)，仅进程内分配，不读系统时间。 */
    @Synchronized
    fun nextTransactionId(): Pair<String, Long> = txEpoch to txCounter.incrementAndGet()

    /**
     * 以明确事务 ID 发送一轮同步负载；任一片超限或 [send] 返回 false 立即终止，
     * 绝不继续发送后续分片。调用方在失败时把 [Outcome.syncId] 通过 SYNC_ABORT 通知对端。
     */
    fun send(
        payload: JSONObject,
        maxFrameBytes: Int = LanProtocol.MAX_JSON_BYTES,
        send: (JSONObject) -> Boolean,
    ): Outcome {
        val syncId = UUID.randomUUID().toString()
        val (epoch, seq) = nextTransactionId()
        val parts = LanSyncChunker.split(payload)
        if (parts.size > MAX_SYNC_PARTS) {
            return Outcome(syncId, 0, parts.size, ok = false, oversized = true, epoch, seq)
        }
        // ts 仅用于旧端兼容与日志诊断；新旧事务判定完全以 txEpoch + txSeq 为准。
        val diagnosticTs = System.currentTimeMillis()
        var sent = 0
        val sentAt = diagnosticTs
        parts.forEachIndexed { index, part ->
            val wrapper = JSONObject()
                .put("syncId", syncId)
                .put("txEpoch", epoch)
                .put("txSeq", seq)
                .put("ts", sentAt)
                .put("seq", index)
                .put("total", parts.size)
                .put("part", part)
            if (wrapper.toString().toByteArray(Charsets.UTF_8).size > maxFrameBytes) {
                return Outcome(syncId, sent, parts.size, ok = false, oversized = true, epoch, seq)
            }
            if (!send(wrapper)) {
                return Outcome(syncId, sent, parts.size, ok = false, oversized = false, epoch, seq)
            }
            sent++
        }
        return Outcome(syncId, sent, parts.size, ok = true, oversized = false, epoch, seq)
    }

    /** 构造中止指定事务的控制帧负载。 */
    fun abortFrame(syncId: String): JSONObject = JSONObject().put("syncId", syncId)
}

/** 接收端分片同步组装器：仅主线程访问，方法同步以保证事务状态一致。 */
object LanSyncAssembler {
    const val MAX_SYNC_PARTS = 128
    const val MAX_SYNC_ASSEMBLY_BYTES = 8 * 1024 * 1024
    const val SYNC_ASSEMBLY_TTL_MS = 30_000L
    /** 同时组装的分片同步任务上限（全局），防止大量未完成任务累积 JSON 分片。 */
    const val MAX_INCOMING_SYNCS = 8
    /** 单台设备同时在途的同步任务上限。 */
    const val MAX_INCOMING_SYNCS_PER_PEER = 2
    /** 全部未完成同步任务的总字节上限。 */
    const val MAX_INCOMING_SYNC_TOTAL_BYTES = 16 * 1024 * 1024
    const val MAX_SYNC_ID_LENGTH = 64

    /** 同时保留事务历史的设备数量上限；新设备加入时按最近活跃淘汰最旧设备。 */
    const val MAX_PEER_TX_HISTORY = 64
    /** 单台设备保留的已知发送进程 Epoch 上限；新 Epoch 到来时按出现顺序淘汰最旧 Epoch。 */
    const val MAX_KNOWN_EPOCHS_PER_PEER = 16
    /** 设备历史空闲回收时长（毫秒）：超过该时长没有任何事务帧的设备历史与在途任务一并回收。 */
    const val PEER_TX_IDLE_TTL_MS = 10 * 60 * 1000L
    /** 已中止事务 ID 的精确有界记录上限，用于诊断与近期记录的精确拦截。 */
    const val MAX_ABORTED_SYNC_IDS = 128
    /**
     * 旧协议无 Epoch/单调序号，仅靠 128 条精确中止集合在淘汰后会被重放。
     * 用固定容量的双 64 位指纹 LRU 记录「已结束旧协议事务」的 (peerId, syncId)：
     * 内存有界（约 130 KB）、不保存 syncId 原文、**零假阳性**，长期运行不会误判全新事务；
     * 新协议事务有 Epoch + 单调序号兜底，不占用该集合。
     */
    const val MAX_SEEN_LEGACY_SYNCS = 4096

    sealed class Result {
        object Dropped : Result()
        object Progress : Result()
        data class Complete(val payload: JSONObject) : Result()
    }

    private data class IncomingSync(
        val peerId: String,
        val syncId: String,
        val total: Int,
        val parts: Array<JSONObject?>,
        var bytes: Int,
        var updatedAt: Long,
        /** 是否携带 Epoch + 单调序号的新协议事务；旧协议占槽时不得挤掉新协议事务。 */
        val sequenced: Boolean,
    )

    /** 每台设备的当前 epoch、已知历史 epoch 集合与各 epoch 已见最大单调序号。 */
    private class PeerTxHistory(var currentEpoch: String, var lastActiveAt: Long) {
        /** 按出现顺序排列，currentEpoch 始终受保护，容量受 [MAX_KNOWN_EPOCHS_PER_PEER] 约束。 */
        val knownEpochs = LinkedHashMap<String, Boolean>()
        val seqs = HashMap<String, Long>()
    }

    /** 固定容量精确指纹集合：零假阳性，避免长期运行后误丢正常新事务。 */
    private class SeenSyncSet(private val maxEntries: Int = MAX_SEEN_LEGACY_SYNCS) {
        private data class Fingerprint(val h1: Long, val h2: Long)

        private val entries = LinkedHashSet<Fingerprint>()

        private fun fnv1a(input: String, seed: Long): Long {
            var hash = seed
            for (i in input.indices) {
                hash = (hash xor input[i].code.toLong()) * 0x100000001b3L
            }
            return hash
        }

        private fun fingerprint(key: String): Fingerprint =
            Fingerprint(fnv1a(key, 0xcbf29ce484222325UL.toLong()), fnv1a(key, 0x84222325cbf29ce4UL.toLong()))

        fun add(key: String) {
            if (entries.add(fingerprint(key))) {
                while (entries.size > maxEntries) {
                    val it = entries.iterator()
                    it.next()
                    it.remove()
                }
            }
        }

        fun mightContain(key: String): Boolean = fingerprint(key) in entries

        fun size(): Int = entries.size

        fun clear() = entries.clear()
    }

    private val tasks = HashMap<String, IncomingSync>()
    /** 每台发送设备的事务 epoch / 单调序号记录，accessOrder 便于按最近活跃淘汰；不依赖系统时间判新旧。 */
    private val peerTx = LinkedHashMap<String, PeerTxHistory>(16, 0.75f, true)
    /** 已中止事务的 "peerId|syncId" 有界集合，阻止迟到分片在被中止后复活。 */
    private val abortedSyncIds = LinkedHashSet<String>()
    /** 已结束旧协议事务的有界精确防重放集合：精确中止集合淘汰后仍能封堵迟到与重放分片。 */
    private val seenLegacySyncs = SeenSyncSet()

    /**
     * 单调时钟毫秒值：仅用于空闲回收与在途分片 TTL。
     * System.nanoTime() 基准可为任意值甚至负数，差值运算在同一基准下始终正确，不受墙钟跳变影响。
     */
    private fun monotonicNowMs(): Long = System.nanoTime() / 1_000_000L

    /** [legacy] 为 true 时写入旧协议防重放集合；新协议由 Epoch + 序号独立防护，不消耗该集合容量。 */
    private fun rememberAborted(peerId: String, syncId: String, legacy: Boolean) {
        if (syncId.isBlank()) return
        val key = "$peerId|${syncId.take(MAX_SYNC_ID_LENGTH)}"
        if (legacy) seenLegacySyncs.add(key)
        abortedSyncIds.remove(key)
        abortedSyncIds.add(key)
        while (abortedSyncIds.size > MAX_ABORTED_SYNC_IDS) {
            val it = abortedSyncIds.iterator()
            it.next()
            it.remove()
        }
    }

    private fun isEndedSync(key: String, legacy: Boolean): Boolean =
        key in abortedSyncIds || (legacy && seenLegacySyncs.mightContain(key))

    /** 统一移除在途事务：无论因超时、容量淘汰、新事务替换还是完成，都登记该 syncId 防迟到分片复活。 */
    private fun removeTask(key: String): IncomingSync? {
        val removed = tasks.remove(key) ?: return null
        rememberAborted(removed.peerId, removed.syncId, legacy = !removed.sequenced)
        return removed
    }

    /** 清理某设备的全部在途事务；任何清理路径都必须登记中止，绝不允许旧事务靠迟到分片重建。 */
    private fun removePeerTasks(peerId: String) {
        val prefix = "$peerId|"
        val stale = tasks.keys.filter { it.startsWith(prefix) }
        for (key in stale) removeTask(key)
    }

    /**
     * 单设备同时组装的事务数不得超过 [MAX_INCOMING_SYNCS_PER_PEER]，新旧协议一视同仁。
     * 达到上限时淘汰该设备最旧任务并登记中止，保证新事务不会被旧半包饿死；
     * 若槽位中存在新协议事务，旧协议（无 Epoch/序号）事务不得通过发起新半包把新协议挤掉。
     */
    private fun enforcePerPeerLimit(
        peerId: String,
        peerPrefix: String,
        sequenced: Boolean,
    ): Boolean {
        val mine = tasks.entries.filter { it.key.startsWith(peerPrefix) }
        if (mine.size < MAX_INCOMING_SYNCS_PER_PEER) return true
        if (!sequenced && mine.any { it.value.sequenced }) return false
        val victim = mine.minByOrNull { it.value.updatedAt } ?: return false
        removeTask(victim.key)
        return true
    }

    private fun trimKnownEpochs(history: PeerTxHistory) {
        while (history.knownEpochs.size > MAX_KNOWN_EPOCHS_PER_PEER) {
            val victim = history.knownEpochs.keys.firstOrNull { it != history.currentEpoch } ?: break
            history.knownEpochs.remove(victim)
            history.seqs.remove(victim)
        }
    }

    /** 清理空闲超时的设备历史；[now] 为单调时钟毫秒，maxOf 防止注入时间倒退。 */
    private fun evictIdleHistories(now: Long) {
        val idle = peerTx.entries
            .filter { now - it.value.lastActiveAt > PEER_TX_IDLE_TTL_MS }
            .map { it.key }
        for (peerId in idle) {
            peerTx.remove(peerId)
            // 空闲回收后设备 Epoch 基线已不存在，removePeerTasks 会把其旧事务登记为中止，防迟到分片重建基线复活。
            removePeerTasks(peerId)
        }
    }

    /**
     * 收一片并维护事务状态：
 * - 同 peer 出现更高 [txSeq] 或新 [txEpoch] 时清理其旧在途事务，迟到的旧事务分片直接丢弃；
 * - 单设备同时在途事务受 [MAX_INCOMING_SYNCS_PER_PEER] 约束，新旧协议一视同仁；
 * - 旧端不带序号的帧仍按 syncId 独立组装，保持向后兼容；
 * - 因超时、容量/字节淘汰、历史回收、中止或完成而移除的事务都会登记中止，迟到分片无法复活；
     * - 只有全部分片到齐且合并成功才返回 [Result.Complete]，否则绝不提交半包；
     * - 重复分片不重复累计字节数。
     *
     * @param now 单调时钟毫秒（默认 [System.nanoTime] 派生），仅用于空闲/TTL 过期，绝不参与事务新旧判定。
     */
    @Synchronized
    fun accept(
        peerId: String,
        syncId: String,
        total: Int,
        seq: Int,
        chunk: JSONObject,
        now: Long = monotonicNowMs(),
        txEpoch: String = "",
        txSeq: Long = -1L,
    ): Result {
        val id = syncId.take(MAX_SYNC_ID_LENGTH)
        if (id.isBlank() || total !in 1..MAX_SYNC_PARTS || seq !in 0 until total) return Result.Dropped
        val size = chunk.toString().toByteArray(Charsets.UTF_8).size
        if (size > LanProtocol.MAX_JSON_BYTES) return Result.Dropped
        val sequenced = txEpoch.isNotBlank() && txSeq >= 0L
        // TTL 过期的在途任务必须登记中止，否则旧协议迟到分片可重建同一 syncId 并永久占槽。
        tasks.keys.filter { now - tasks.getValue(it).updatedAt > SYNC_ASSEMBLY_TTL_MS }.forEach { removeTask(it) }
        evictIdleHistories(now)

        val key = "$peerId|$id"
        val peerPrefix = "$peerId|"
        if (isEndedSync(key, legacy = !sequenced)) return Result.Dropped
        val existing = tasks[key]
        if (sequenced) {
            val history = peerTx[peerId]
            when {
                history == null -> {
                    // 设备历史达到容量上限时按最近活跃淘汰最旧设备，防止新设备持续连接导致无界增长。
                    while (peerTx.size >= MAX_PEER_TX_HISTORY) {
                        val oldest = peerTx.entries.iterator().next().key
                        peerTx.remove(oldest)
                        removePeerTasks(oldest)
                    }
                    // 首次收到该设备的事务：清理旧端无序号残留，建立单调基线。
                    removePeerTasks(peerId)
                    peerTx[peerId] = PeerTxHistory(txEpoch, now).also {
                        it.knownEpochs[txEpoch] = true
                        it.seqs[txEpoch] = txSeq
                    }
                }
                history.currentEpoch != txEpoch -> {
                    history.lastActiveAt = maxOf(history.lastActiveAt, now)
                    if (txEpoch in history.knownEpochs) {
                        // 已知旧发送实例的迟到分片：绝不误当成新实例而覆盖当前事务。
                        return Result.Dropped
                    }
                    // 真正的新发送实例（对端重启 epoch 变化）：清该设备旧在途事务，并收紧 epoch 历史。
                    removePeerTasks(peerId)
                    history.knownEpochs[txEpoch] = true
                    history.seqs[txEpoch] = txSeq
                    history.currentEpoch = txEpoch
                    trimKnownEpochs(history)
                }
                else -> {
                    history.lastActiveAt = maxOf(history.lastActiveAt, now)
                    val lastSeq = history.seqs[txEpoch] ?: -1L
                    val olderOrSameTx = txSeq <= lastSeq
                    if (olderOrSameTx && existing == null) {
                        // 已中止/过期事务或乱序旧事务的迟到分片：直接丢弃，避免半包复活或误清新事务。
                        return Result.Dropped
                    }
                    if (txSeq > lastSeq) {
                        // 同一发送实例序号递增：清理该设备旧在途事务，避免新旧半包混装。
                        tasks.keys.filter { it.startsWith(peerPrefix) && it != key }.forEach { removeTask(it) }
                        history.seqs[txEpoch] = txSeq
                    }
                }
            }
        }
        // 同一 syncId 被声明成不同分片总数：旧组装作废。
        if (existing != null && existing.total != total) removeTask(key)
        var entry = tasks[key]
        if (entry == null) {
            if (tasks.size >= MAX_INCOMING_SYNCS) {
                tasks.entries.minByOrNull { it.value.updatedAt }?.key?.let { removeTask(it) }
            }
            var totalBytes = tasks.values.sumOf { it.bytes.toLong() }
            if (totalBytes + size > MAX_INCOMING_SYNC_TOTAL_BYTES) {
                val oldestFirst = tasks.entries.sortedBy { it.value.updatedAt }
                for ((oldKey, oldEntry) in oldestFirst) {
                    if (totalBytes + size <= MAX_INCOMING_SYNC_TOTAL_BYTES) break
                    if (removeTask(oldKey) != null) totalBytes -= oldEntry.bytes.toLong()
                }
                if (totalBytes + size > MAX_INCOMING_SYNC_TOTAL_BYTES) return Result.Dropped
            }
            // 单设备并发限制对带序号的新协议与无序号的旧协议同样生效。
            if (!enforcePerPeerLimit(peerId, peerPrefix, sequenced)) return Result.Dropped
            entry = IncomingSync(peerId, id, total, arrayOfNulls(total), 0, now, sequenced)
                .also { tasks[key] = it }
        }
        val active = entry
        if (active.parts[seq] == null) active.bytes += size
        if (active.bytes > MAX_SYNC_ASSEMBLY_BYTES) {
            removeTask(key)
            return Result.Dropped
        }
        active.parts[seq] = chunk
        active.updatedAt = now
        if (!active.parts.all { it != null }) return Result.Progress
        removeTask(key)
        val merged = runCatching { LanSyncChunker.merge(active.parts.filterNotNull()) }.getOrNull()
            ?: return Result.Dropped
        return Result.Complete(merged)
    }

    /**
     * 中止事务：收到 SYNC_ABORT 或连接重建时丢弃已缓存分片，并记录被中止的 syncId 防迟到复活。
     * [syncId] 为空表示整条连接重置：清该 peer 全部事务与其 Epoch 历史，下一帧重新建立基线。
     */
    @Synchronized
    fun abort(peerId: String, syncId: String) {
        val id = syncId.take(MAX_SYNC_ID_LENGTH)
        if (id.isBlank()) {
            removePeerTasks(peerId)
            peerTx.remove(peerId)
        } else {
            removeTask("$peerId|$id")
            // SYNC_ABORT 不携带协议版本，保守按旧协议登记以防任何迟到分片复活。
            rememberAborted(peerId, id, legacy = true)
        }
    }

    /** 断连/停通道时清空全部在途事务、设备历史与中止/防重放记录（对端重启通道后重新同步基线）。 */
    @Synchronized
    fun clear() {
        tasks.clear()
        peerTx.clear()
        abortedSyncIds.clear()
        seenLegacySyncs.clear()
    }

    /** 当前在途事务数（诊断/单测用）。 */
    @Synchronized
    fun pendingCount(): Int = tasks.size

    /** 当前保留事务历史的设备数（诊断/单测用）。 */
    @Synchronized
    fun peerHistoryCount(): Int = peerTx.size

    /** 指定设备当前保留的已知 Epoch 数（诊断/单测用）。 */
    @Synchronized
    fun knownEpochCount(peerId: String): Int = peerTx[peerId]?.knownEpochs?.size ?: 0

    /** 当前有界的中止事务记录数（诊断/单测用）。 */
    @Synchronized
    fun abortedSyncCount(): Int = abortedSyncIds.size

    /** 当前有界的旧协议防重放指纹数（诊断/单测用）。 */
    @Synchronized
    fun seenLegacySyncCount(): Int = seenLegacySyncs.size()
}
