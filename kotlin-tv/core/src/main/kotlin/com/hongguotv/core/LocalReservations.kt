// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * 本机预约记录：不依赖账号与官方接口，保存在设备本地，可随局域网同步跨端合并。
 *
 * 生命周期与云端预约（[CloudReservation]）独立：
 *  - 预约：写入 active 记录（[removedAt] == 0），保存海报/剧名与已知上线时间；
 *  - 取消：不物理删除，写 [removedAt] 墓碑，供局域网 LWW 合并时赢过对端旧数据，避免「取消后又复活」；
 *  - 上线提醒：到 [publishAt] 且 [notifiedAt] == 0 时在应用内弹窗，用户确认后写 [notifiedAt]。
 *
 * LWW 合并规则见 [LocalReservations.merge]：活跃记录之间先比 [updatedAt]，再加已读确认；
 * 活跃与墓碑之间由「重约时刻 [LocalReservation.reservedAt] 是否晚于取消时刻 [LocalReservation.removedAt]」
 * 决定，确保已读确认 / 元数据刷新只推进 [updatedAt]，绝不会让对端已取消的预约复活。
 */
data class LocalReservation(
    val series: Series,
    val reservedAt: Long,
    val updatedAt: Long = reservedAt,
    val publishAt: Long = 0L,
    val publishText: String = "",
    val season: String = "",
    /** 官方预约凭证（subscribe_item.item_id）；仅作为登录后尝试账号预约的参考，本机预约不依赖它。 */
    val reservationId: String = "",
    /**
     * 上线后确认的正片 `series_id`（旧预约 ID → 正片 ID 的持久化映射）：
     * 来源为登录态云端已上线预约行的 `subscribe_data.series_id`，或未登录时官方季签/原始搜索
     * 按完整剧名精确匹配并经详情分集验证的目标。
     * 空表示尚未解析；记录本身仍以 [series].id（预约入口 ID）为键，不影响云端取消与本地唯一性。
     */
    val resolvedSeriesId: String = "",
    /** 取消墓碑时刻；> 0 表示已取消。 */
    val removedAt: Long = 0L,
    /** 上线弹窗已确认的时刻；0 表示尚未提示。 */
    val notifiedAt: Long = 0L,
    /**
     * 是否为账号云端预约的本机镜像：云端同步/云端提交成功时写入或标记。
     * 双向合并（MERGE）时镜子记录若云端已不存在，说明在别处已取消，应删除本机镜像而不是重新上传到云端。
     */
    val cloudMirror: Boolean = false,
    /**
     * 仅对取消墓碑有意义：true 表示这次取消已在云端确认成功（或云端记录已不存在），
     * 之后云端再出现同剧预约只可能是别处重新预约的新记录 → 双向合并应下载而不是再次取消。
     * false 表示本地取消意图尚未与云端对齐，合并时遇到云端同剧记录仍按取消推送。
     */
    val cloudCanceled: Boolean = false,
) {
    val active: Boolean get() = removedAt <= 0L

    fun isOnline(now: Long = System.currentTimeMillis()): Boolean =
        active && publishAt > 0L && publishAt <= now

    /** 是否到了需要弹「预约已上线」窗口的状态。 */
    fun pendingOnlineAlert(now: Long = System.currentTimeMillis()): Boolean =
        active && publishAt > 0L && publishAt <= now && notifiedAt <= 0L

    /** 映射成界面通用的预约卡片模型；[local] 标记供列表区分来源。 */
    fun toCloud(now: Long = System.currentTimeMillis()): CloudReservation = CloudReservation(
        series = series,
        online = isOnline(now),
        publishAt = publishAt,
        publishText = publishText,
        reservationId = reservationId,
        local = true,
    )

    fun toJson(): JSONObject = JSONObject()
        .put("series", series.toJson())
        .put("reservedAt", reservedAt)
        .put("updatedAt", updatedAt)
        .put("publishAt", publishAt)
        .put("publishText", publishText)
        .put("season", season)
        .put("reservationId", reservationId)
        .put("resolvedSeriesId", resolvedSeriesId)
        .put("removedAt", removedAt)
        .put("notifiedAt", notifiedAt)
        .put("cloudMirror", cloudMirror)
        .put("cloudCanceled", cloudCanceled)

    companion object {
        fun fromJson(o: JSONObject?): LocalReservation? {
            if (o == null) return null
            val series = runCatching {
                val raw = o.optJSONObject("series") ?: return@runCatching null
                Series.fromJson(raw)
            }.getOrNull() ?: return null
            if (series.id.isBlank()) return null
            val reservedAt = o.optLong("reservedAt").coerceAtLeast(0L)
            return LocalReservation(
                series = series,
                reservedAt = reservedAt,
                updatedAt = o.optLong("updatedAt").takeIf { it > 0L } ?: reservedAt,
                publishAt = o.optLong("publishAt").coerceAtLeast(0L),
                publishText = o.optString("publishText", "").take(120),
                season = o.optString("season", "").take(60),
                reservationId = o.optString("reservationId", "").take(120),
                resolvedSeriesId = o.optString("resolvedSeriesId", "").take(120),
                removedAt = o.optLong("removedAt").coerceAtLeast(0L),
                notifiedAt = o.optLong("notifiedAt").coerceAtLeast(0L),
                cloudMirror = o.optBoolean("cloudMirror", false),
                cloudCanceled = o.optBoolean("cloudCanceled", false),
            )
        }
    }
}

/** [LocalReservations.reconcileMeta] 的计算结果：本机记录应采用的上线时间 / 文案 / 已读时刻。 */
data class ReservationMeta(
    val publishAt: Long,
    val publishText: String,
    val notifiedAt: Long,
)

/**
 * 预约同步动作计划：首次同步三选一（合并 / 云端覆盖 / 本地覆盖）与之后的双向合并共用一套纯逻辑。
 *
 * 与收藏/历史同步同构：
 *  - [SyncMode.MERGE]：双向合并。本机活跃（纯本机、未同步过云端）且云端无 → [upload]；
 *    云端有且本机无任何记录 → [download]；云端有且本机有取消墓碑 → [cancelCloud]（推送删除、防复活），
 *    但取消已在云端确认成功（[LocalReservation.cloudCanceled]）或墓碑来自云端镜像且云端预约记录 id
 *    已变化（取消后别处重新预约的新记录）→ [download]；
 *    本机镜像记录（[LocalReservation.cloudMirror]）且云端已无 → [removeLocal]（别处已取消，删除本机镜像，不重新上传）；
 *    本机活跃且云端也有但尚未标记镜像 → [markMirror]。
 *  - [SyncMode.CLOUD_WINS]：云端覆盖到本地。云端有且本机无活跃记录（含墓碑）→ [download]；
 *    云端没有的本机记录（活跃与仅本机墓碑）→ [removeLocal]（丢弃本机独有，不写墓碑，避免后续误取消云端新预约）。
 *  - [SyncMode.LOCAL_WINS]：本地覆盖到云端。本机活跃且云端无 → [upload]；
 *    云端有但本机无活跃记录 → [cancelCloud]（从云端移除）；不下载也不丢弃本机。
 *  - [SyncMode.OFF]：严格隔离，不产生任何动作。
 *
 * 已上线的预约（[LocalReservation.isOnline]）不再上传到云端（官方预约接口通常不再接受已上线剧），
 * 本机保留该记录；其余动作由调用方执行。
 */
data class ReservationSyncPlan(
    val upload: List<LocalReservation> = emptyList(),
    val cancelCloud: List<CloudReservation> = emptyList(),
    val download: List<CloudReservation> = emptyList(),
    /** 删除本机记录（不写墓碑）：云端覆盖时丢弃本机独有，或双向合并时移除云端已消失的本机镜像。 */
    val removeLocal: List<LocalReservation> = emptyList(),
    /** 本机活跃且云端也有、但尚未标记为云端镜像：对齐后补标记，后续云端取消才能同步删除本机。 */
    val markMirror: List<LocalReservation> = emptyList(),
)

object LocalReservations {
    /** 取消墓碑保留时长：覆盖局域网多端同步窗口后清理，避免无限增长。 */
    const val TOMBSTONE_TTL_MS = 90L * 24 * 60 * 60 * 1000L
    const val MAX_RECORDS = 500

    /** 严格单调推进更新时刻：即使系统时钟回拨或同毫秒连续写入，也必须大于上一次。 */
    fun nextUpdatedAt(previous: Long, now: Long): Long = now.coerceAtLeast(previous + 1L)

    /** 墓碑取消时刻：不早于原预约时刻 + 1，防止时钟回拨时被 LWW 误判成「取消后重新预约」而复活。 */
    fun tombstoneAt(prev: LocalReservation, now: Long): Long = now.coerceAtLeast(prev.reservedAt + 1L)

    /**
     * 生成本机取消墓碑（保留 LWW 时间戳规则），并保证墓碑上的 [LocalReservation.reservationId]
     * 只承载「被取消的那条云端记录 id」语义：
     *  - 明确给出 [cloudReservationId]（来自云端列表 row.item_id）或已在云端确认取消（[cloudCanceled]）：
     *    墓碑标记 cloudMirror=true，之后若云端再出现不同 row.item_id 的记录，plan 判定为别处重约并下载；
     *  - 未确认云端取消且不知道云端当前记录 id（例如本机离线取消/云端列表尚未拉取）：墓碑 cloudMirror=false，
     *    即使原记录带有预约前的凭证 id，也不参与「id 变化=重约」推断，后续 MERGE 会继续向云端推送取消。
     *
     * 背景（真机实测）：待上线预约提交 item_id 通常等于 series_id，但云端预约列表的 row.item_id 在剧上线后
     * 或跨来源时可能变成另一串预约记录编号；预约前存的 id 不等于云端当前 row.item_id 并不说明用户重约过。
     */
    fun canceledTombstone(
        prev: LocalReservation,
        now: Long,
        cloudCanceled: Boolean,
        cloudReservationId: String = "",
    ): LocalReservation {
        val removedAt = tombstoneAt(prev, now)
        val canceledCloudRid = cloudReservationId.trim()
        val nextCloudMirror = cloudCanceled || canceledCloudRid.isNotEmpty()
        return prev.copy(
            reservationId = canceledCloudRid.ifBlank { prev.reservationId },
            removedAt = removedAt,
            updatedAt = nextUpdatedAt(prev.updatedAt, removedAt),
            cloudMirror = nextCloudMirror,
            cloudCanceled = cloudCanceled,
        )
    }

    /**
     * 根据外部来源（日历 / 新剧预约 / 云端预约）给出的上线元数据，计算本机记录应更新的字段；
     * 无实质变化返回 null（调用方据此跳过写盘）。
     *
     * 已读状态策略（既避免重复弹窗，也不漏提醒）：
     *  - 已确认过（[LocalReservation.notifiedAt] > 0）：元数据回填不再重置已读，避免多个来源的
     *    上线时间 / 文案不一致导致「预约已上线」反复弹出；
     *  - 首次拿到上线时间（原 publishAt <= 0），或上线时间被提前到已到点：
     *    - 预约发生在其后（用户是上线后才预约的）→ 直接标记已读，不打扰；
     *    - 预约发生在其前（预约之后才上线）→ 保持未读，补弹一次提醒；
     *  - 已到点的上线时间不再被其它来源覆盖（都已上线，避免时间戳来回跳导致写盘与列表抖动）。
     */
    fun reconcileMeta(
        prev: LocalReservation,
        publishAt: Long,
        publishText: String,
        now: Long,
    ): ReservationMeta? {
        val incomingAt = publishAt.coerceAtLeast(0L)
        val incomingText = publishText.trim().take(120)
        val nextPublishAt = when {
            incomingAt <= 0L -> prev.publishAt
            prev.publishAt <= 0L -> incomingAt
            prev.publishAt <= now -> prev.publishAt
            else -> incomingAt
        }
        val nextText = incomingText.ifBlank { prev.publishText }
        if (nextPublishAt == prev.publishAt && nextText == prev.publishText) return null
        val nextNotifiedAt = when {
            prev.notifiedAt > 0L -> prev.notifiedAt
            nextPublishAt > 0L && nextPublishAt <= now && prev.reservedAt >= nextPublishAt -> now
            else -> prev.notifiedAt
        }
        return ReservationMeta(nextPublishAt, nextText, nextNotifiedAt)
    }

    /**
     * 合并两端的本机预约全集（LWW）：
     *  - 同一剧集（series.id）只保留一条；
     *  - 活跃 vs 取消：只有「取消之后真正重新预约」的新记录（[LocalReservation.reservedAt]
     *    晚于取消时刻）才能赢过墓碑；已读确认/元数据刷新只推进 updatedAt，绝不能让对端已取消的预约复活；
     *  - 同为活跃：updatedAt 较新者胜出；时间戳相同时已读确认（notifiedAt 更大）优先；
     *  - 同为墓碑：取更晚取消的；完全平局时按内容键确定性择一，结果与合并顺序无关；
     *  - 过期墓碑按 [now] 清理，结果按最近变更时间倒序；
     *  - 数量上限见 [MAX_RECORDS]：墓碑优先保留（体积小且是防复活凭据），剩余名额给最新活跃记录。
     */
    fun merge(
        local: List<LocalReservation>,
        remote: List<LocalReservation>,
        now: Long = System.currentTimeMillis(),
    ): List<LocalReservation> {
        val byId = LinkedHashMap<String, LocalReservation>()
        (local + remote).forEach { row ->
            if (row.series.id.isBlank()) return@forEach
            val previous = byId[row.series.id]
            byId[row.series.id] = if (previous == null) row else winner(previous, row)
        }
        val kept = byId.values.filterNot { !it.active && it.removedAt > 0L && now - it.removedAt > TOMBSTONE_TTL_MS }
        val tombstones = kept.filterNot { it.active }.sortedByDescending { it.removedAt }
        val actives = kept.filter { it.active }.sortedByDescending { maxOf(it.reservedAt, it.updatedAt) }
        val keptTombstones = tombstones.take(MAX_RECORDS)
        val keptActives = actives.take((MAX_RECORDS - keptTombstones.size).coerceAtLeast(0))
        return (keptActives + keptTombstones)
            .sortedByDescending { maxOf(it.reservedAt, it.updatedAt, it.removedAt) }
    }

    /** 单剧两条记录的胜负判定，规则见 [merge]；完全平局时按内容确定性择一，保证合并结果与顺序无关。 */
    fun winner(a: LocalReservation, b: LocalReservation): LocalReservation {
        if (a.active != b.active) {
            val active = if (a.active) a else b
            val tomb = if (a.active) b else a
            // 重约记录的 reservedAt 一定晚于被取消那次的 removedAt（见 Library.upsertLocalReservation）。
            return if (active.reservedAt > tomb.removedAt) active else tomb
        }
        if (a.active) {
            if (a.updatedAt != b.updatedAt) return if (a.updatedAt > b.updatedAt) a else b
            if (a.notifiedAt != b.notifiedAt) return if (a.notifiedAt > b.notifiedAt) a else b
            if (a.reservedAt != b.reservedAt) return if (a.reservedAt > b.reservedAt) a else b
            return deterministicPick(a, b)
        }
        // 双方都是取消墓碑：取更晚取消的一条。
        if (a.updatedAt != b.updatedAt) return if (a.updatedAt > b.updatedAt) a else b
        if (a.removedAt != b.removedAt) return if (a.removedAt > b.removedAt) a else b
        if (a.reservedAt != b.reservedAt) return if (a.reservedAt > b.reservedAt) a else b
        return deterministicPick(a, b)
    }

    /** 完全平局（时间戳与关键字段相同）时按内容键择一，避免结果依赖合并参数顺序。 */
    private fun deterministicPick(a: LocalReservation, b: LocalReservation): LocalReservation {
        fun key(row: LocalReservation): String = buildString {
            append(row.series.title).append('\u0001')
            append(row.series.cover).append('\u0001')
            append(row.series.description).append('\u0001')
            append(row.publishAt).append('\u0001')
            append(row.publishText).append('\u0001')
            append(row.season).append('\u0001')
            append(row.reservationId).append('\u0001')
            append(row.resolvedSeriesId).append('\u0001')
            append(row.notifiedAt).append('\u0001')
            append(row.removedAt).append('\u0001')
            append(row.cloudMirror).append('\u0001')
            append(row.cloudCanceled)
        }
        return if (key(a) >= key(b)) a else b
    }

    fun encode(rows: List<LocalReservation>): String =
        JSONArray().also { arr -> rows.forEach { arr.put(it.toJson()) } }.toString()

    /** 按同步模式计算本机预约与云端预约的差异动作，规则见 [ReservationSyncPlan]。 */
    fun plan(
        mode: SyncMode,
        localRecords: List<LocalReservation>,
        cloud: List<CloudReservation>,
        now: Long = System.currentTimeMillis(),
    ): ReservationSyncPlan {
        if (mode == SyncMode.OFF) return ReservationSyncPlan()
        val cloudById = cloud.filter { it.series.id.isNotBlank() }.associateBy { it.series.id }
        val localById = localRecords.filter { it.series.id.isNotBlank() }.associateBy { it.series.id }
        val upload = ArrayList<LocalReservation>()
        val cancelCloud = ArrayList<CloudReservation>()
        val download = ArrayList<CloudReservation>()
        val removeLocal = ArrayList<LocalReservation>()
        val markMirror = ArrayList<LocalReservation>()
        when (mode) {
            SyncMode.MERGE -> {
                localById.forEach { (id, row) ->
                    val cloudRow = cloudById[id]
                    if (!row.active) {
                        if (cloudRow != null) {
                            // 墓碑 vs 云端记录：
                            //  - 取消已在云端确认成功（cloudCanceled）：之后云端再出现同剧只可能是重新预约的新记录
                            //    （可能复用同一个预约记录 id），应下载新预约而不是再次取消；
                            //  - 未确认的镜像墓碑（cloudMirror=true 保证 reservationId 是取消时的云端 row.item_id，
                            //    见 canceledTombstone）：若云端 row.item_id 已变化说明别处已重新预约，下载新记录；
                            //  - 其余（cloudMirror=false 的普通墓碑/预约凭证 id 不可信、或云端仍是同一条旧记录）→ 推送取消。
                            val renewedInCloud = row.cloudCanceled || (
                                row.cloudMirror &&
                                    row.reservationId.isNotBlank() &&
                                    cloudRow.reservationId.isNotBlank() &&
                                    row.reservationId != cloudRow.reservationId
                                )
                            if (renewedInCloud) download += cloudRow
                            else cancelCloud += cloudRow
                        }
                    } else if (cloudRow == null) {
                        // 云端已不存在：本机镜像说明别处已取消，删除本机；纯本机预约才上传。
                        if (row.cloudMirror) removeLocal += row
                        else if (!row.isOnline(now)) upload += row
                    } else if (!row.cloudMirror) {
                        markMirror += row
                    }
                }
                cloudById.forEach { (id, row) ->
                    if (localById[id] == null) download += row
                }
            }
            SyncMode.CLOUD_WINS -> {
                localById.forEach { (id, row) ->
                    val cloudRow = cloudById[id]
                    if (cloudRow == null) {
                        // 云端没有：活跃记录与仅本机墓碑都丢弃，避免以后误取消云端新预约。
                        removeLocal += row
                    } else if (row.active && !row.cloudMirror) {
                        markMirror += row
                    }
                }
                cloudById.forEach { (id, row) ->
                    val local = localById[id]
                    if (local == null || !local.active) download += row
                }
            }
            SyncMode.LOCAL_WINS -> {
                localById.forEach { (id, row) ->
                    val cloudRow = cloudById[id]
                    if (row.active && cloudRow == null) {
                        if (!row.isOnline(now)) upload += row
                    } else if (row.active && cloudRow != null && !row.cloudMirror) {
                        markMirror += row
                    }
                }
                cloudById.forEach { (id, row) ->
                    val local = localById[id]
                    if (local == null || !local.active) cancelCloud += row
                }
            }
            SyncMode.OFF -> Unit
        }
        return ReservationSyncPlan(upload, cancelCloud, download, removeLocal, markMirror)
    }

    fun decode(raw: String?, now: Long = System.currentTimeMillis()): List<LocalReservation> {
        if (raw.isNullOrBlank()) return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val rows = (0 until arr.length()).mapNotNull { i ->
            runCatching { LocalReservation.fromJson(arr.optJSONObject(i)) }.getOrNull()
        }
        return merge(rows, emptyList(), now)
    }
}
