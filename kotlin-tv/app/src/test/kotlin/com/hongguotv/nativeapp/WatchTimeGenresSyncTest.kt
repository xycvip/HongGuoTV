// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import com.hongguotv.core.ContentType
import com.hongguotv.core.Series
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDate

/**
 * 观看统计账本题材快照的落盘、旧数据兼容与局域网同步合并验证：
 *  - 题材随账本落盘，重新加载后仍在；只带标题/ID 的入口不会清空已有题材；
 *  - 旧版无题材字段的账本/同步包按空处理，不崩溃、不伪造；
 *  - 手机/TV 互发快照时题材随包同步，合并幂等，旧端/缺字段不覆盖本地已有题材。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WatchTimeGenresSyncTest {

    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("native-watch-time-v1", Context.MODE_PRIVATE)

    private fun newStore(): WatchTimeStore {
        prefs.edit().clear().commit()
        return WatchTimeStore(app)
    }

    private fun series(id: String, type: ContentType, tags: String) =
        Series(id = id, title = "剧$id", cover = "", contentType = type, tags = tags)

    @Test
    fun genresPersistAndBlankTagsDoNotWipeExisting() {
        val store = newStore()
        val today = LocalDate.of(2026, 4, 15)
        store.addSeconds(series("A", ContentType.SHORT, "真人剧 都市 逆袭"), 600, today.atTime(10, 0), flush = true)
        assertEquals(
            listOf("都市", "逆袭"),
            store.snapshot().genres[today.toString()]?.get("A"),
        )
        // 同剧后续从无 tags 的入口累加，不应把已有题材清空。
        store.addSeconds(series("A", ContentType.SHORT, ""), 60, today.atTime(10, 5), flush = true)

        val reopened = WatchTimeStore(app)
        assertEquals(660L, reopened.dayTotal(today))
        assertEquals(listOf("都市", "逆袭"), reopened.snapshot().genres[today.toString()]?.get("A"))
        assertEquals(
            mapOf("都市" to 660L, "逆袭" to 660L),
            reopened.rangeGenreTotals(today, today),
        )
    }

    @Test
    fun legacyLedgerWithoutGenresLoadsAndCanBeEnrichedByRemote() {
        val raw = """{"2026-04-15":{"old1":{"s":900,"t":"旧版剧","c":""}}}"""
        prefs.edit().clear().putString("watchTime-v1", raw).commit()
        val store = WatchTimeStore(app)
        val today = LocalDate.of(2026, 4, 15)

        assertEquals(900L, store.dayTotal(today))
        assertTrue(store.snapshot().genres.isEmpty())
        assertTrue(store.rangeGenreTotals(today, today).isEmpty())

        // 旧条目没有题材：远端同秒数带题材时补上，不改变秒数，视为有更新。
        val changed = store.mergeRemote(
            remoteDays = mapOf("2026-04-15" to mapOf("old1" to 900L)),
            remoteSessions = emptyList(),
            remoteGenres = mapOf("2026-04-15" to mapOf("old1" to listOf("都市", "逆袭"))),
        )
        assertTrue(changed)
        assertEquals(900L, store.dayTotal(today))
        // 两题材同为 900s，并列按题材名升序固定顺序（逆 < 都）。
        assertEquals(listOf("逆袭", "都市"), store.rangeGenreTotals(today, today).keys.toList())
        // 再次合并同包幂等。
        assertFalse(
            store.mergeRemote(
                remoteDays = mapOf("2026-04-15" to mapOf("old1" to 900L)),
                remoteSessions = emptyList(),
                remoteGenres = mapOf("2026-04-15" to mapOf("old1" to listOf("都市", "逆袭"))),
            ),
        )
    }

    @Test
    fun lanRoundTripSyncsGenresBothWaysAndIsIdempotent() {
        val today = LocalDate.of(2026, 4, 15)
        val day = today.toString()
        val phone = newStore()
        phone.addSeconds(series("A", ContentType.SHORT, "真人剧 都市 逆袭"), 1200, today.atTime(10, 0), flush = true)
        phone.addSeconds(series("B", ContentType.COMIC, "漫剧 都市 玄幻"), 300, today.atTime(11, 0), flush = true)
        val phoneSnap = phone.snapshot()
        assertEquals(listOf("都市", "逆袭"), phoneSnap.genres[day]?.get("A"))
        assertEquals(listOf("都市", "玄幻"), phoneSnap.genres[day]?.get("B"))

        // 模拟另一台设备（TV）：清空本机后接收手机快照。
        prefs.edit().clear().commit()
        val tv = WatchTimeStore(app)
        assertTrue(
            tv.mergeRemote(
                remoteDays = phoneSnap.days,
                remoteSessions = phoneSnap.sessions,
                remoteHours = phoneSnap.hours,
                remoteGenres = phoneSnap.genres,
            ),
        )
        val tvSnap = tv.snapshot()
        assertEquals(phoneSnap.days, tvSnap.days)
        assertEquals(phoneSnap.genres, tvSnap.genres)
        assertEquals(listOf("都市", "逆袭", "玄幻"), tv.rangeGenreTotals(today, today).keys.toList())

        // TV 再发回手机：手机无任何变化，幂等不重复写。
        assertFalse(
            phone.mergeRemote(
                remoteDays = tvSnap.days,
                remoteSessions = tvSnap.sessions,
                remoteHours = tvSnap.hours,
                remoteGenres = tvSnap.genres,
            ),
        )
        // 落盘后重新加载仍在。
        val reopened = WatchTimeStore(app)
        assertEquals(tvSnap.genres, reopened.snapshot().genres)
        assertEquals(listOf("都市", "逆袭", "玄幻"), reopened.rangeGenreTotals(today, today).keys.toList())
    }

    @Test
    fun mergeKeepsLocalGenresUnlessRemoteIsNewer() {
        val today = LocalDate.of(2026, 4, 15)
        val day = today.toString()
        val store = newStore()
        store.addSeconds(series("A", ContentType.SHORT, "真人剧 都市"), 600, today.atTime(10, 0), flush = true)

        // 远端更旧或同秒数带不同题材：不覆盖本地已有题材。
        assertFalse(
            store.mergeRemote(
                remoteDays = mapOf(day to mapOf("A" to 300L)),
                remoteSessions = emptyList(),
                remoteGenres = mapOf(day to mapOf("A" to listOf("玄幻"))),
            ),
        )
        assertFalse(
            store.mergeRemote(
                remoteDays = mapOf(day to mapOf("A" to 600L)),
                remoteSessions = emptyList(),
                remoteGenres = mapOf(day to mapOf("A" to listOf("玄幻"))),
            ),
        )
        assertEquals(listOf("都市"), store.rangeGenreTotals(today, today).keys.toList())

        // 远端秒数更新但缺题材（旧端同步包）：更新秒数，保留本地题材。
        assertTrue(
            store.mergeRemote(
                remoteDays = mapOf(day to mapOf("A" to 900L)),
                remoteSessions = emptyList(),
            ),
        )
        assertEquals(listOf("都市"), store.rangeGenreTotals(today, today).keys.toList())
        assertEquals(900L, store.rangeGenreTotals(today, today)["都市"])

        // 远端秒数更新且带题材：跟随较新的一端，并清洗重复/空白/超量题材。
        assertTrue(
            store.mergeRemote(
                remoteDays = mapOf(day to mapOf("A" to 1200L)),
                remoteSessions = emptyList(),
                remoteGenres = mapOf(
                    day to mapOf("A" to listOf("", "玄幻", "玄幻", " 科幻 ", "悬疑", "古装", "重生", "穿越", "多余")),
                ),
            ),
        )
        assertEquals(
            listOf("玄幻", "科幻", "悬疑", "古装", "重生"),
            WatchTimeStore.sanitizeGenres(listOf("", "玄幻", "玄幻", " 科幻 ", "悬疑", "古装", "重生", "穿越", "多余")),
        )
        assertEquals(
            setOf("玄幻", "科幻", "悬疑", "古装", "重生"),
            store.rangeGenreTotals(today, today).keys.toSet(),
        )
        assertEquals(1200L, store.rangeGenreTotals(today, today)["玄幻"])
    }
}
