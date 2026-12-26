// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 本机预约模型与 LWW 合并回归测试：取消墓碑防复活、同毫秒重约、过期墓碑清理、上线提醒与 JSON 容错。
 */
class LocalReservationsTest {

    private fun series(id: String, title: String = "剧$id") = Series(id = id, title = title)

    private fun record(
        id: String,
        updatedAt: Long,
        removedAt: Long = 0L,
        publishAt: Long = 0L,
        notifiedAt: Long = 0L,
        reservedAt: Long = updatedAt,
    ) = LocalReservation(
        series = series(id),
        reservedAt = reservedAt,
        updatedAt = updatedAt,
        publishAt = publishAt,
        removedAt = removedAt,
        notifiedAt = notifiedAt,
    )

    @Test
    fun `同剧取 updatedAt 较新的记录`() {
        val older = record("1", updatedAt = 100, publishAt = 500)
        val newer = record("1", updatedAt = 200, publishAt = 900)
        assertEquals(newer, LocalReservations.merge(listOf(older), listOf(newer), now = 300).single())
        assertEquals(newer, LocalReservations.merge(listOf(newer), listOf(older), now = 300).single())
    }

    @Test
    fun `时间戳相同 墓碑优先 防止取消被旧快照复活`() {
        val active = record("1", updatedAt = 100)
        val tombstone = record("1", updatedAt = 100, removedAt = 100)
        val merged = LocalReservations.merge(listOf(active), listOf(tombstone), now = 200).single()
        assertFalse(merged.active)
        assertEquals(tombstone, merged)
        // 反向合并（本地是墓碑、远端是活跃）也必须保持墓碑胜出。
        assertFalse(LocalReservations.merge(listOf(tombstone), listOf(active), now = 200).single().active)
    }

    @Test
    fun `取消后重新预约且同毫秒 新记录凭更大的 updatedAt 赢过自己的墓碑`() {
        val tombstone = record("1", updatedAt = 101, removedAt = 100)
        val reReserved = record("1", updatedAt = 102)
        val merged = LocalReservations.merge(listOf(tombstone), listOf(reReserved), now = 200).single()
        assertTrue(merged.active)
        assertEquals(reReserved, merged)
    }

    @Test
    fun `过期墓碑按 TTL 清理 未过期墓碑保留`() {
        val ttl = LocalReservations.TOMBSTONE_TTL_MS
        val now = 100 + ttl + 1
        val expired = record("1", updatedAt = 100, removedAt = 100)
        // 未过期墓碑：取消时刻在 TTL 窗口内（距 now 仅 5ms）。
        val fresh = record("2", updatedAt = now - 5, removedAt = now - 5)
        val merged = LocalReservations.merge(listOf(expired, fresh), emptyList(), now = now)
        assertEquals(listOf("2"), merged.map { it.series.id })
    }

    @Test
    fun `对端已取消 本地稍后确认已读推进了 updatedAt 也不能复活预约`() {
        // 本地旧预约在 t=200 被确认已读（updatedAt=250），对端在 t=220 取消了它（墓碑 removedAt=220）。
        val localAcked = record("1", reservedAt = 100, updatedAt = 250, notifiedAt = 230)
        val remoteTombstone = record("1", reservedAt = 100, updatedAt = 221, removedAt = 220)
        val merged1 = LocalReservations.merge(listOf(localAcked), listOf(remoteTombstone), now = 300).single()
        assertFalse(merged1.active)
        val merged2 = LocalReservations.merge(listOf(remoteTombstone), listOf(localAcked), now = 300).single()
        assertFalse(merged2.active)
    }

    @Test
    fun `取消之后真正重新预约的新记录可以赢过旧墓碑`() {
        // 旧墓碑 removedAt=200；重约记录 reservedAt=300（即使 updatedAt 相同也以重约为准）。
        val tombstone = record("1", reservedAt = 100, updatedAt = 201, removedAt = 200)
        val reReserved = record("1", reservedAt = 300, updatedAt = 300)
        assertTrue(LocalReservations.merge(listOf(tombstone), listOf(reReserved), now = 400).single().active)
        assertTrue(LocalReservations.merge(listOf(reReserved), listOf(tombstone), now = 400).single().active)
    }

    @Test
    fun `重约后又被再次取消 更新的墓碑赢`() {
        val reReserved = record("1", reservedAt = 300, updatedAt = 300)
        val secondTombstone = record("1", reservedAt = 300, updatedAt = 401, removedAt = 400)
        assertFalse(LocalReservations.merge(listOf(reReserved), listOf(secondTombstone), now = 500).single().active)
    }

    @Test
    fun `同时间戳的活跃记录 优先保留已读确认`() {
        val unread = record("1", reservedAt = 100, updatedAt = 100, notifiedAt = 0)
        val acked = record("1", reservedAt = 100, updatedAt = 100, notifiedAt = 150)
        assertEquals(150L, LocalReservations.merge(listOf(unread), listOf(acked), now = 200).single().notifiedAt)
        assertEquals(150L, LocalReservations.merge(listOf(acked), listOf(unread), now = 200).single().notifiedAt)
    }

    @Test
    fun `上线状态与待弹提醒判定`() {
        val pending = record("1", updatedAt = 1, publishAt = 1_000)
        assertFalse(pending.isOnline(now = 999))
        assertFalse(pending.pendingOnlineAlert(now = 999))
        assertTrue(pending.isOnline(now = 1_000))
        assertTrue(pending.pendingOnlineAlert(now = 1_000))

        val notified = pending.copy(notifiedAt = 1_000)
        assertTrue(notified.isOnline(now = 1_000))
        assertFalse(notified.pendingOnlineAlert(now = 2_000))

        val canceled = pending.copy(removedAt = 1_500)
        assertFalse(canceled.isOnline(now = 2_000))
        assertFalse(canceled.pendingOnlineAlert(now = 2_000))

        val unknownTime = record("2", updatedAt = 1, publishAt = 0)
        assertFalse(unknownTime.isOnline(now = 10_000))
        assertFalse(unknownTime.pendingOnlineAlert(now = 10_000))
    }

    @Test
    fun `映射到界面模型保留本机标记与上线状态`() {
        val row = record("1", updatedAt = 10, publishAt = 1_000, notifiedAt = 0)
        val online = row.toCloud(now = 2_000)
        assertTrue(online.local)
        assertTrue(online.online)
        assertEquals(1_000L, online.publishAt)

        val upcoming = row.toCloud(now = 500)
        assertTrue(upcoming.local)
        assertFalse(upcoming.online)
    }

    @Test
    fun `JSON 编解码往返保留全部字段 并容忍脏数据`() {
        val rows = listOf(
            record("1", updatedAt = 10, publishAt = 1_000, notifiedAt = 50, reservedAt = 5).copy(cloudMirror = true),
            record("2", updatedAt = 20, removedAt = 30).copy(cloudCanceled = true),
        )
        val encoded = LocalReservations.encode(rows)
        val decoded = LocalReservations.decode(encoded, now = 100)
        assertEquals(rows.map { it.series.id }.toSet(), decoded.map { it.series.id }.toSet())
        val first = decoded.first { it.series.id == "1" }
        assertEquals(10L, first.updatedAt)
        assertEquals(5L, first.reservedAt)
        assertEquals(1_000L, first.publishAt)
        assertEquals(50L, first.notifiedAt)
        assertTrue(first.cloudMirror)
        val second = decoded.first { it.series.id == "2" }
        assertFalse(second.active)
        assertEquals(30L, second.removedAt)
        assertTrue(second.cloudCanceled)

        assertTrue(LocalReservations.decode(null).isEmpty())
        assertTrue(LocalReservations.decode("not-json").isEmpty())
        // 混合有效/无效条目：坏数据跳过，不影响好数据。
        val mixed = "[{\"series\":{\"id\":\"3\",\"title\":\"好\"},\"reservedAt\":1,\"updatedAt\":2},{\"series\":{}},123]"
        assertEquals(listOf("3"), LocalReservations.decode(mixed, now = 10).map { it.series.id })
    }

    @Test
    fun `合并结果按最近变更时间倒序且限制上限`() {
        val rows = listOf(
            record("a", updatedAt = 100),
            record("b", updatedAt = 300),
            record("c", updatedAt = 200),
        )
        assertEquals(listOf("b", "c", "a"), LocalReservations.merge(rows, emptyList(), now = 400).map { it.series.id })
    }

    private fun cloudRow(
        id: String,
        publishAt: Long = 0L,
        online: Boolean = false,
        reservationId: String = "rid-$id",
    ) = CloudReservation(series = series(id), online = online, publishAt = publishAt, publishText = "", reservationId = reservationId)

    @Test
    fun `时钟回拨时墓碑不早于预约时刻 不会复活`() {
        val active = record("1", reservedAt = 1_000, updatedAt = 1_000)
        // 系统时钟回拨到 500：墓碑时刻仍必须晚于原预约时刻，否则 LWW 会判成「取消后重新预约」而复活。
        val removedAt = LocalReservations.tombstoneAt(active, now = 500)
        assertEquals(1_001L, removedAt)
        val tombstone = active.copy(
            removedAt = removedAt,
            updatedAt = LocalReservations.nextUpdatedAt(active.updatedAt, removedAt),
        )
        assertFalse(LocalReservations.merge(listOf(active), listOf(tombstone), now = 600).single().active)
        assertFalse(LocalReservations.merge(listOf(tombstone), listOf(active), now = 600).single().active)
        // 回拨后的重新预约：reservedAt 被抬到墓碑之后，能正确恢复为活跃。
        val reReserved = record("1", reservedAt = 1_002, updatedAt = 1_003)
        assertTrue(LocalReservations.merge(listOf(tombstone), listOf(reReserved), now = 600).single().active)
    }

    @Test
    fun `元数据回填 已读后不因多来源差异重复提醒`() {
        val acked = record("1", reservedAt = 100, updatedAt = 500, publishAt = 1_000, notifiedAt = 1_000)
        // 另一个来源给了不同的上线时间与文案：已读保持，已到点的时间不被覆盖。
        val meta = LocalReservations.reconcileMeta(acked, publishAt = 2_000, publishText = "预计下周", now = 3_000)!!
        assertEquals(1_000L, meta.publishAt)
        assertEquals("预计下周", meta.publishText)
        assertEquals(1_000L, meta.notifiedAt)
        // 时间与文案都没变化 → 返回 null，调用方不写盘。
        assertNull(LocalReservations.reconcileMeta(acked, 1_000, "", now = 3_000))
    }

    @Test
    fun `元数据首次补齐已上线 预约在前的补弹提醒 预约在后的直接已读`() {
        // 预约时未知上线时间（publishAt=0），预约发生在 100 早于上线 1_000：保持未读，补弹一次。
        val before = record("1", reservedAt = 100, updatedAt = 100, publishAt = 0)
        val metaBefore = LocalReservations.reconcileMeta(before, publishAt = 1_000, publishText = "", now = 2_000)!!
        assertEquals(1_000L, metaBefore.publishAt)
        assertEquals(0L, metaBefore.notifiedAt)
        assertTrue(
            before.copy(publishAt = metaBefore.publishAt, notifiedAt = metaBefore.notifiedAt)
                .pendingOnlineAlert(now = 2_000)
        )

        // 本机预约发生在 1_500 晚于上线 1_000：属于上线后才预约，直接记已读，不弹。
        val after = record("2", reservedAt = 1_500, updatedAt = 1_500, publishAt = 0)
        val metaAfter = LocalReservations.reconcileMeta(after, publishAt = 1_000, publishText = "", now = 2_000)!!
        assertEquals(2_000L, metaAfter.notifiedAt)
        assertFalse(
            after.copy(publishAt = 1_000, notifiedAt = metaAfter.notifiedAt)
                .pendingOnlineAlert(now = 2_000)
        )

        // 已知未来上线时间被来源提前到已到点：同样按预约时刻判断是否补弹。
        val staleFuture = record("3", reservedAt = 1_500, updatedAt = 1_500, publishAt = 9_000)
        val metaAdvanced = LocalReservations.reconcileMeta(staleFuture, publishAt = 1_000, publishText = "", now = 2_000)!!
        assertEquals(1_000L, metaAdvanced.publishAt)
        assertEquals(2_000L, metaAdvanced.notifiedAt)
        val earlierReserved = record("4", reservedAt = 500, updatedAt = 500, publishAt = 9_000)
        val metaAdvancedUnread = LocalReservations.reconcileMeta(earlierReserved, publishAt = 1_000, publishText = "", now = 2_000)!!
        assertEquals(1_000L, metaAdvancedUnread.publishAt)
        assertEquals(0L, metaAdvancedUnread.notifiedAt)
    }

    @Test
    fun `镜像墓碑遇到云端重新预约的新记录 id 时下载而不是再次取消`() {
        val now = 10_000L
        // 本机镜像取消后留下墓碑；云端此时是一条新的预约记录（预约记录 id 与旧的不同）。
        val oldMirrorTomb = record("1", updatedAt = 200, removedAt = 200, reservedAt = 100)
            .copy(reservationId = "rid-old", cloudMirror = true)
        val renewed = cloudRow("1", reservationId = "rid-new")
        val mergeRenewed = LocalReservations.plan(SyncMode.MERGE, listOf(oldMirrorTomb), listOf(renewed), now)
        assertEquals(listOf("1"), mergeRenewed.download.map { it.series.id })
        assertTrue(mergeRenewed.cancelCloud.isEmpty())

        // 云端仍是同一预约记录 id → 视为未取消的旧快照，继续推送取消。
        val stale = cloudRow("1", reservationId = "rid-old")
        val mergeStale = LocalReservations.plan(SyncMode.MERGE, listOf(oldMirrorTomb), listOf(stale), now)
        assertEquals(listOf("1"), mergeStale.cancelCloud.map { it.series.id })
        assertTrue(mergeStale.download.isEmpty())

        // 纯本机预约（非镜像）的墓碑没有可信的云端记录 id，保持取消云端。
        val localTomb = record("2", reservedAt = 100, updatedAt = 200, removedAt = 200)
            .copy(reservationId = "hongguo:2")
        val cloudOtherId = cloudRow("2", reservationId = "rid-2")
        val mergeLocalTomb = LocalReservations.plan(SyncMode.MERGE, listOf(localTomb), listOf(cloudOtherId), now)
        assertEquals(listOf("2"), mergeLocalTomb.cancelCloud.map { it.series.id })
        assertTrue(mergeLocalTomb.download.isEmpty())
    }

    @Test
    fun `云端已确认取消的墓碑 之后同剧重新预约即使记录id相同也下载而不是再次取消`() {
        val now = 10_000L
        // 云端取消已确认成功（cloudCanceled=true）：之后云端再出现同剧预约，只可能是重新预约的新记录。
        // 即使官方重新预约复用了同一个预约记录 id，也不能被本机旧墓碑再次取消。
        val confirmedTomb = record("1", reservedAt = 100, updatedAt = 200, removedAt = 200)
            .copy(reservationId = "rid-1", cloudMirror = true, cloudCanceled = true)
        val renewed = cloudRow("1", reservationId = "rid-1")
        val merge = LocalReservations.plan(SyncMode.MERGE, listOf(confirmedTomb), listOf(renewed), now)
        assertEquals(listOf("1"), merge.download.map { it.series.id })
        assertTrue(merge.cancelCloud.isEmpty())

        // 云端暂无记录：不产生动作，墓碑保留用于局域网防复活。
        val emptyCloud = LocalReservations.plan(SyncMode.MERGE, listOf(confirmedTomb), emptyList(), now)
        assertTrue(emptyCloud.upload.isEmpty() && emptyCloud.cancelCloud.isEmpty())
        assertTrue(emptyCloud.download.isEmpty() && emptyCloud.removeLocal.isEmpty())

        // 本地覆盖模式是明确的「以本机为准」，云端多出的预约仍要取消。
        val localWins = LocalReservations.plan(SyncMode.LOCAL_WINS, listOf(confirmedTomb), listOf(renewed), now)
        assertEquals(listOf("1"), localWins.cancelCloud.map { it.series.id })

        // 本地取消尚未确认（cloudCanceled=false）时，云端同记录 id 仍视为旧记录，继续推送取消。
        val pendingTomb = confirmedTomb.copy(cloudCanceled = false)
        val pendingPlan = LocalReservations.plan(SyncMode.MERGE, listOf(pendingTomb), listOf(renewed), now)
        assertEquals(listOf("1"), pendingPlan.cancelCloud.map { it.series.id })
        assertTrue(pendingPlan.download.isEmpty())
    }

    @Test
    fun `云端已确认取消后重新预约 新活跃记录赢过旧墓碑并重新计算提醒`() {
        val tomb = record("1", reservedAt = 100, updatedAt = 200, removedAt = 200)
            .copy(cloudMirror = true, cloudCanceled = true, publishAt = 5_000, notifiedAt = 1_000)
        val reReserved = record("1", reservedAt = 300, updatedAt = 300, publishAt = 5_000, notifiedAt = 0)
        val merged = LocalReservations.merge(listOf(tomb), listOf(reReserved), now = 400).single()
        assertTrue(merged.active)
        assertEquals(0L, merged.notifiedAt)
        assertTrue(merged.pendingOnlineAlert(now = 6_000))
    }

    @Test
    fun `合并完全平局时结果与参数顺序无关`() {
        val a = record("1", updatedAt = 100, reservedAt = 100).copy(publishAt = 1_000, publishText = "A")
        val b = record("1", updatedAt = 100, reservedAt = 100).copy(publishAt = 2_000, publishText = "B")
        assertEquals(
            LocalReservations.merge(listOf(a), listOf(b), now = 200).single(),
            LocalReservations.merge(listOf(b), listOf(a), now = 200).single(),
        )
    }

    @Test
    fun `超过上限时优先保留墓碑 不被活跃记录挤掉`() {
        val max = LocalReservations.MAX_RECORDS
        val tombstones = listOf(record("tomb", updatedAt = 10, removedAt = 10))
        val actives = (1..max).map { record("a$it", updatedAt = 100L + it) }
        val merged = LocalReservations.merge(actives + tombstones, emptyList(), now = 200)
        assertEquals(max, merged.size)
        assertTrue(merged.any { it.series.id == "tomb" && !it.active })
        assertEquals(max - 1, merged.count { it.active })
    }

    @Test
    fun `旧 JSON 缺少 updatedAt 时回退 reservedAt`() {
        val raw = "[{\"series\":{\"id\":\"9\",\"title\":\"旧\"},\"reservedAt\":123,\"publishAt\":0}]"
        val row = LocalReservations.decode(raw, now = 500).single()
        assertEquals(123L, row.reservedAt)
        assertEquals(123L, row.updatedAt)
        assertTrue(row.active)
    }

    @Test
    fun `同步计划 三种模式与严格隔离`() {
        val now = 10_000L
        val localOnly = record("local-only", updatedAt = 100, reservedAt = 100)
        val localOnline = record("local-online", updatedAt = 100, reservedAt = 100, publishAt = 1_000)
        val both = record("both", updatedAt = 100, reservedAt = 100, publishAt = 5_000)
        val tomb = record("tomb", updatedAt = 100, removedAt = 100)
        // 仅本机存在的取消墓碑（云端早已没有该剧）：MERGE 保留作跨端防复活凭据，CLOUD_WINS 应清理。
        val tombLocalOnly = record("tomb-local", updatedAt = 100, removedAt = 100)
        val mirrorGone = record("mirror-gone", updatedAt = 100, reservedAt = 100).copy(cloudMirror = true)
        val cloudOnly = cloudRow("cloud-only")
        val cloudOfTomb = cloudRow("tomb")
        val cloudOfBoth = cloudRow("both")
        val localRecords = listOf(localOnly, localOnline, both, tomb, tombLocalOnly, mirrorGone)
        val cloud = listOf(cloudOnly, cloudOfTomb, cloudOfBoth)

        // MERGE：双向合并。纯本机独有（未上线）上传；云端独有下载；本机墓碑命中云端推送取消；
        // 两边都有不动并补镜像标记；本机镜像但云端已消失 → 删除本机（别处已取消），不重新上传；
        // 云端没有的纯本机墓碑保留（跨端防复活）；已上线预约不上传。
        val merge = LocalReservations.plan(SyncMode.MERGE, localRecords, cloud, now)
        assertEquals(listOf("local-only"), merge.upload.map { it.series.id })
        assertEquals(listOf("tomb"), merge.cancelCloud.map { it.series.id })
        assertEquals(listOf("cloud-only"), merge.download.map { it.series.id })
        assertEquals(listOf("mirror-gone"), merge.removeLocal.map { it.series.id })
        assertEquals(listOf("both"), merge.markMirror.map { it.series.id })

        // CLOUD_WINS：云端覆盖本机。云端独有/本机仅墓碑的下载；云端没有的本机记录全部丢弃（含纯本机墓碑）。
        val cloudWins = LocalReservations.plan(SyncMode.CLOUD_WINS, localRecords, cloud, now)
        assertTrue(cloudWins.upload.isEmpty() && cloudWins.cancelCloud.isEmpty())
        assertEquals(setOf("cloud-only", "tomb"), cloudWins.download.map { it.series.id }.toSet())
        assertEquals(
            setOf("local-only", "local-online", "mirror-gone", "tomb-local"),
            cloudWins.removeLocal.map { it.series.id }.toSet(),
        )
        assertEquals(listOf("both"), cloudWins.markMirror.map { it.series.id })

        // LOCAL_WINS：本机覆盖云端。本机活跃（未上线，含镜像）上传，云端多出的取消，不下载也不丢本机。
        val localWins = LocalReservations.plan(SyncMode.LOCAL_WINS, localRecords, cloud, now)
        assertEquals(setOf("local-only", "mirror-gone"), localWins.upload.map { it.series.id }.toSet())
        assertEquals(setOf("cloud-only", "tomb"), localWins.cancelCloud.map { it.series.id }.toSet())
        assertTrue(localWins.download.isEmpty() && localWins.removeLocal.isEmpty())
        assertEquals(listOf("both"), localWins.markMirror.map { it.series.id })

        // OFF（云同步关闭 = 严格隔离）：不产生任何账号侧动作。
        val off = LocalReservations.plan(SyncMode.OFF, localRecords, cloud, now)
        assertTrue(
            off.upload.isEmpty() && off.cancelCloud.isEmpty() && off.download.isEmpty() &&
                off.removeLocal.isEmpty() && off.markMirror.isEmpty()
        )
    }

    @Test
    fun `镜像取消时不知道云端记录 id 生成的墓碑不会拿旧预约凭证 id 误判别处重约`() {
        val now = 10_000L
        // 预约时本机存的是 seasons subscribe_item.item_id（旧凭证，假设为 series_id）；剧上线/跨来源后云端
        // 当前 row.item_id 已变成独立预约记录编号（如已上线列表实测 id != reservationId）。
        val prevMirror = record("1", updatedAt = 100, reservedAt = 100)
            .copy(reservationId = "series-id-before", cloudMirror = true)
        val tomb = LocalReservations.canceledTombstone(prevMirror, now = 500, cloudCanceled = false)
        assertTrue(!tomb.active && tomb.cloudCanceled == false)
        assertEquals(false, tomb.cloudMirror)

        val cloudCurrent = cloudRow("1", reservationId = "row-item-id-after-online")
        val plan = LocalReservations.plan(SyncMode.MERGE, listOf(tomb), listOf(cloudCurrent), now)
        // 必须继续推送取消云端（用 cloudCurrent.reservationId），而不是误判「别处重约」download 复活。
        assertEquals(listOf("1"), plan.cancelCloud.map { it.series.id })
        assertTrue(plan.download.isEmpty())
    }

    @Test
    fun `墓碑带明确被取消的云端记录 id 时云端同记录仍取消 云端换 id 才视为重约下载`() {
        val now = 10_000L
        val prev = record("1", updatedAt = 100, reservedAt = 100)
            .copy(reservationId = "subscribe-item-before", cloudMirror = true)
        val tomb = LocalReservations.canceledTombstone(prev, now = 500, cloudCanceled = false, cloudReservationId = "cloud-row-old")
        assertEquals("cloud-row-old", tomb.reservationId)
        assertTrue(tomb.cloudMirror && !tomb.cloudCanceled)

        // 云端仍是同一条预约记录（row.item_id 未变）：继续推取消。
        val sameCloud = LocalReservations.plan(
            SyncMode.MERGE, listOf(tomb), listOf(cloudRow("1", reservationId = "cloud-row-old")), now,
        )
        assertEquals(listOf("1"), sameCloud.cancelCloud.map { it.series.id })
        assertTrue(sameCloud.download.isEmpty())

        // 云端 row.item_id 已变化（别处重约产生新记录）：下载新预约，不误取消。
        val renewedCloud = LocalReservations.plan(
            SyncMode.MERGE, listOf(tomb), listOf(cloudRow("1", reservationId = "cloud-row-new")), now,
        )
        assertEquals(listOf("1"), renewedCloud.download.map { it.series.id })
        assertTrue(renewedCloud.cancelCloud.isEmpty())
    }

    @Test
    fun `云端已确认取消的墓碑记录被取消的云端 id 后续同剧重约直接下载`() {
        val now = 10_000L
        val prev = record("1", updatedAt = 100, reservedAt = 100)
            .copy(reservationId = "old-submit-id", cloudMirror = false)
        val tomb = LocalReservations.canceledTombstone(prev, now = 500, cloudCanceled = true, cloudReservationId = "canceled-row-item")
        assertTrue(tomb.cloudCanceled)
        assertEquals("canceled-row-item", tomb.reservationId)
        // 云端取消确认后，即使之后云端同剧记录复用或换了 id，一律按新预约下载。
        val cloud = listOf(cloudRow("1", reservationId = "whatever-new-or-same"))
        assertEquals(listOf("1"), LocalReservations.plan(SyncMode.MERGE, listOf(tomb), cloud, now).download.map { it.series.id })
    }
}
