// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.hongguotv.core.*
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// The backup and native library use the same immutable progress shape.
typealias WatchProgress = BackupProgress

/** Memory-only UI access; disk reads, JSON serialization and commits run on workers. */
class Library(context: Context) {
    /**
     * Persistence belongs to the process, not to an Activity/ViewModel.
     * Reusing the serial queues avoids waiting up to 30 seconds for a retired
     * Activity's writer when the app is opened again in the same process.
     */
    private class PersistenceQueues(context: Context) {
        val prefs: SharedPreferences = context.getSharedPreferences("native-library-v1", Context.MODE_PRIVATE)
        val homePrefs: SharedPreferences = context.getSharedPreferences("native-home-cache-v1", Context.MODE_PRIVATE)
        val writes = LatestWriteQueue<String, () -> Any?>(
            "hongguotv-library-write",
            write = { batch -> commit(prefs, batch) },
            failed = { Log.w("HongGuoTV", "Local library commit failed; pending changes retained for retry") },
        )
        val homeWrites = LatestWriteQueue<String, () -> Any?>(
            "hongguotv-home-write",
            write = { batch -> commit(homePrefs, batch) },
            failed = { Log.w("HongGuoTV", "Home cache commit failed; pending changes retained for retry") },
        )

        private fun commit(target: SharedPreferences, values: Map<String, () -> Any?>): Boolean {
            val edit = target.edit()
            values.forEach { (key, encode) ->
                when (val value = encode()) {
                    null -> edit.remove(key)
                    is String -> edit.putString(key, value)
                    is Int -> edit.putInt(key, value)
                    is Float -> edit.putFloat(key, value)
                    is Boolean -> edit.putBoolean(key, value)
                    is Set<*> -> edit.putStringSet(key, value.filterIsInstance<String>().toSet())
                    else -> error("Unsupported library value")
                }
            }
            return edit.commit()
        }
    }

    private companion object {
        const val KEY_EPISODE_PROGRESS = "episodeProgress-v1"
        const val KEY_RESERVATIONS = "reservations-v1"
        const val KEY_AUTO_DOWNGRADE = "autoDowngradeNonAligned"
        const val KEY_AUTO_DOWNGRADE_MIGRATED = "autoDowngradeNonAlignedMigrated"
        @Volatile private var processPersistence: PersistenceQueues? = null

        private fun persistenceFor(context: Context): PersistenceQueues {
            processPersistence?.let { return it }
            return synchronized(this) {
                processPersistence ?: PersistenceQueues(context.applicationContext).also { processPersistence = it }
            }
        }
    }

    private val app = context.applicationContext
    /**
     * 绿屏降档是电视硬解驱动专属功能：仅电视端形态允许启用，手机端任何情况下都为关闭
     * （即使旧偏好/迁移残留了 true 也不生效）。
     */
    private val defaultAutoDowngradeNonAligned: Boolean
        get() = DeviceFormDetector.detect(app) == DeviceForm.TV
    private val persistence = persistenceFor(app)

    /** 观看时长账本（按天+剧累加真实秒数），与观看历史解耦，供「观看统计」页使用。 */
    val watchTime = WatchTimeStore(app)

    private val main = Handler(Looper.getMainLooper())
    private val loader = Executors.newSingleThreadExecutor { task -> Thread(task, "hongguotv-library-load") }
    private val prefs = persistence.prefs
    private val homePrefs = persistence.homePrefs
    private val writes = persistence.writes
    private val homeWrites = persistence.homeWrites
    private var index: LibraryIndex? = null
    private val homes = mutableMapOf<ContentType, CatalogPage>()
    private val homeSavedAt = mutableMapOf<ContentType, Long>()
    // 启动播放 feed 候选快照：与首页缓存分开存放，命中即零网络起播。
    private var startupFeed: List<Series> = emptyList()
    private var startupFeedSavedAt = 0L

    private data class LoadedState(
        val index: LibraryIndex,
        val homes: Map<ContentType, CatalogPage>,
        val stamps: Map<ContentType, Long>,
        val feed: List<Series>,
        val feedAt: Long,
        val reservations: List<LocalReservation>,
    )
    private var loading = false
    private var closed = false
    private val readyCallbacks = mutableListOf<() -> Unit>()
    private val errorCallbacks = mutableListOf<(Throwable) -> Unit>()
    val isLoaded get() = index != null

    /** Call before showing the first page. Successful/error callbacks run on the main thread. */
    fun loadAsync(onFailure: (Throwable) -> Unit = { Log.e("HongguoTV", "Local library failed to load", it) }, onReady: () -> Unit) {
        check(!closed)
        if (isLoaded) { onReady(); return }
        readyCallbacks += onReady
        errorCallbacks += onFailure
        if (loading) return
        loading = true
        loader.execute {
            val result = runCatching {
                // Flush the previous session's checkpoints, but never let a failed disk
                // commit hold the second launch behind the old queue for 30 seconds.
                // Both sessions share the same serial writers, so later values still win.
                writes.flush()
                homeWrites.flush()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                val libraryWritesReady = writes.awaitIdle(2, TimeUnit.SECONDS)
                val remaining = (deadline - System.nanoTime()).coerceAtLeast(0L)
                val homeWritesReady = homeWrites.awaitIdle(remaining, TimeUnit.NANOSECONDS)
                if (!libraryWritesReady || !homeWritesReady) {
                    Log.w("HongGuoTV", "Previous library checkpoint is still pending; continuing startup")
                }
                // Read disk and overlay pending/in-flight writes under each queue's state
                // lock. A writer may finish disk I/O concurrently, but cannot clear its
                // in-flight snapshot until this read completes.
                val values = writes.readWithPending(
                    read = { prefs.all.toMutableMap() },
                    overlay = { disk, pending ->
                        pending.forEach { (key, encode) ->
                            val value = encode()
                            if (value == null) disk.remove(key) else disk[key] = value
                        }
                        disk
                    },
                )
                val homeValues = homeWrites.readWithPending(
                    read = { homePrefs.all.toMutableMap() },
                    overlay = { disk, pending ->
                        pending.forEach { (key, encode) ->
                            val value = encode()
                            if (value == null) disk.remove(key) else disk[key] = value
                        }
                        disk
                    },
                )
                val loaded = LibraryDisk.decode(values)
                val now = System.currentTimeMillis()
                // 本机预约：active 记录 + 取消墓碑一起保留，供 LWW 合并与局域网同步防复活。
                val reservations = LocalReservations.decode(values[KEY_RESERVATIONS] as? String, now)
                val cached = mutableMapOf<ContentType, CatalogPage>()
                val stamps = mutableMapOf<ContentType, Long>()
                val migration = homePrefs.edit()
                val oldKeys = mutableListOf<String>()
                ContentType.entries.forEach { type ->
                    val key = "home-${type.storedValue}"
                    val legacy = values[key] as? String
                    val raw = (homeValues[key] as? String) ?: legacy.orEmpty()
                    CatalogSnapshot.decode(raw, now)?.let { page ->
                        cached[type] = page
                        stamps[type] = org.json.JSONObject(raw).getLong("savedAt")
                        if (!homeValues.containsKey(key)) migration.putString(key, raw)
                    }
                    if (legacy != null) oldKeys += key
                }
                // Do not race an older process-session cache write with migration.
                // A later launch can retry migration after the shared writer becomes idle.
                if (homeWritesReady && oldKeys.isNotEmpty() && migration.commit()) {
                    prefs.edit().also { edit -> oldKeys.forEach(edit::remove) }.commit()
                }
                // 启动 feed 快照：独立 key，坏数据/过期由 StartupFeedSnapshot.decode 挡掉。
                val feedRaw = homeValues["startup-feed"] as? String
                val feed = feedRaw?.let { StartupFeedSnapshot.decode(it, now) }.orEmpty()
                val feedAt = feedRaw?.let { raw ->
                    if (feed.isNotEmpty()) runCatching { org.json.JSONObject(raw).getLong("savedAt") }.getOrDefault(0L) else 0L
                } ?: 0L
                LoadedState(loaded, cached, stamps, feed, feedAt, reservations)
            }
            // 观看账本懒加载 + 清理过期（90 天前），同样在 loader 线程完成，不阻塞首屏。
            runCatching { watchTime.prune() }
            main.post {
                loading = false
                if (closed) { readyCallbacks.clear(); errorCallbacks.clear(); return@post }
                val ready = readyCallbacks.toList(); readyCallbacks.clear()
                val errors = errorCallbacks.toList(); errorCallbacks.clear()
                result.onSuccess { state ->
                    index = state.index
                    homes.putAll(state.homes); homeSavedAt.putAll(state.stamps)
                    startupFeed = state.feed; startupFeedSavedAt = state.feedAt
                    localReservationRows = state.reservations
                    ready.forEach { it() }
                }.onFailure { failure -> errors.forEach { it(failure) } }
            }
        }
    }
    private fun state(): LibraryIndex = checkNotNull(index) { "Load the local library before accessing it" }
    private fun put(key: String, value: Any?) { writes.submit(mapOf(key to { value })) }
    private fun persist(vararg keys: String) {
        val state = state()
        val batch = linkedMapOf<String, () -> Any?>()
        keys.forEach { key ->
            // Each lambda captures an immutable snapshot; JSON is built by the serial writer.
            batch[key] = when (key) {
                "favorites" -> state.favorites().let { rows -> { LibraryDisk.series(rows) } }
                "later" -> state.later().let { rows -> { LibraryDisk.series(rows) } }
                "progress" -> state.history().let { rows -> { LibraryDisk.history(rows) } }
                "favoriteUpdates" -> state.updates().let { rows -> { LibraryDisk.updates(rows) } }
                "favoriteGroups" -> state.groupsSnapshot().let { rows -> { LibraryDisk.groups(rows) } }
                "searches" -> state.searches().let { rows -> { SearchHistory.encode(rows) } }
                "watched" -> state.watched().let { ids -> { ids } }
                "hidden" -> state.hidden().let { ids -> { ids } }
                else -> error("Unknown library partition")
            }
        }
        writes.submit(batch)
    }
    fun favorites() = state().favorites()
    fun favorite(id: String) = state().favorite(id)
    fun later() = state().later()
    fun queued(id: String) = state().queued(id)
    fun history(): List<WatchProgress> = state().history()
    fun progress(id: String): WatchProgress? = state().progress(id)
    fun searches() = state().searches()
    fun watched(id: String) = state().watched(id)
    fun hidden() = state().hidden()
    fun favoriteUpdate(id: String) = state().favoriteUpdate(id)
    fun updatedFavorites() = state().updatedFavorites()
    fun updates() = state().updates()
    fun groups() = state().groups()
    fun groupOf(id: String) = state().groupOf(id)
    fun setGroup(id: String, group: String?): Boolean = state().setGroup(id, group).also { if (it) persist("favoriteGroups") }
    fun favoriteLabel(id: String): String = favoriteUpdate(id)?.let {
        val season = if (it.hasNewSeason) "《${it.newSeasonTitle ?: "新季"}》已上线" else ""
        val episodes = if (it.added > 0) "新增 ${it.added} 集 · 更新至 ${it.total} 集" else "更新至 ${it.total} 集"
        listOf(season, episodes).filter { it.isNotEmpty() }.joinToString(" · ")
    } ?: ""
    // 云端收藏没有本地「更新检查」概念，旧版这里返回「尚未检查更新」占位文案，
    // 且 subtitle 非空导致 Media.kt 不会回退到 tags，于是每张云端收藏卡下方都挂着
    // 一句像故障的「尚未检查更新」。无更新记录时返回空串，副标题行自然不渲染。
    fun toggle(series: Series) = state().toggle(series).also { persist("favorites", "favoriteUpdates") }
    fun toggleLater(series: Series) = state().toggleLater(series).also { persist("later") }
    fun save(progress: WatchProgress) { if (state().save(progress)) persist("progress") }
    fun setWatched(id: String, value: Boolean) { if (state().setWatched(id, value)) persist("watched") }
    fun hide(id: String) { state().hide(id); persist("hidden") }
    fun unhideAll() { state().unhideAll(); persist("hidden") }
    fun rememberSearch(query: String, type: ContentType) { state().rememberSearch(query, type); persist("searches") }
    fun clearSearches() { state().clearSearches(); persist("searches") }
    fun removeSearch(query: String) { state().removeSearch(query); persist("searches") }
    fun removeHistory(id: String) { state().removeHistory(id); persist("progress", "watched"); removeEpisodeProgress(id) }
    fun clearHistory() { state().clearHistory(); persist("progress", "watched"); clearEpisodeProgress() }

    /** 云同步合并后一次性写回，避免逐条上传/下载造成 N 次磁盘提交。返回是否真的写了盘。 */
    fun replaceFavoritesMerged(rows: List<Series>): Boolean {
        if (!state().replaceFavorites(rows)) return false
        persist("favorites", "favoriteUpdates", "favoriteGroups")
        return true
    }

    /** 逐条修补收藏元数据（后台补齐剧种等），有变化才落盘。 */
    fun patchFavorites(updates: Map<String, Series>): Boolean {
        if (!state().patchFavorites(updates)) return false
        persist("favorites")
        return true
    }
    fun replaceHistoryMerged(rows: List<BackupProgress>): Boolean {
        if (!state().replaceHistory(rows)) return false
        persist("progress", "watched")
        return true
    }

    fun observeFavorite(id: String, count: Int, now: Long, acknowledge: Boolean = false, newSeason: Series? = null) {
        if (state().observeFavorite(id, count, now, acknowledge, newSeason)) persist("favoriteUpdates")
    }
    fun cachedHome(type: ContentType): CatalogPage? {
        state()
        val age = System.currentTimeMillis() - (homeSavedAt[type] ?: return null)
        return homes[type].takeIf { age in 0..7 * 24 * 60 * 60 * 1000L }
    }
    fun cacheHome(type: ContentType, items: List<Series>, hasMore: Boolean) {
        state()
        if (items.isEmpty()) return
        val now = System.currentTimeMillis()
        val retained = items.take(30).map { it.copy(description = it.description.take(1500)) }
        homes[type] = CatalogPage(retained, hasMore)
        homeSavedAt[type] = now
        homeWrites.submit(mapOf("home-${type.storedValue}" to { CatalogSnapshot.encode(retained, hasMore, now) }))
    }

    /** 启动播放 feed 候选：命中返回带分集的剧，未加载/过期/坏数据返回空。 */
    fun cachedStartupFeed(): List<Series> {
        state()
        val age = System.currentTimeMillis() - startupFeedSavedAt
        return startupFeed.takeIf { it.isNotEmpty() && age in 0..7 * 24 * 60 * 60 * 1000L } ?: emptyList()
    }

    /** 起播后把最新 feed 快照落盘，下次启动即可零网络起播。 */
    fun cacheStartupFeed(items: List<Series>) {
        state()
        if (items.isEmpty()) return
        val now = System.currentTimeMillis()
        val retained = items.take(30)
        startupFeed = retained
        startupFeedSavedAt = now
        homeWrites.submit(mapOf("startup-feed" to { StartupFeedSnapshot.encode(retained, now) }))
    }

    /** 脚本切换后剧 ID / 分集 vid 可能对不上，清掉快照避免下次起播旧剧失败。 */
    fun clearStartupFeed() {
        startupFeed = emptyList()
        startupFeedSavedAt = 0L
        homeWrites.submit(mapOf("startup-feed" to { null }))
    }
    var maxQuality: Int
        get() = state().settings.quality
        set(value) { val next = PlaybackQuality.normalize(value); if (next != maxQuality) { state().settings = state().settings.copy(quality = next); put("quality", next) } }
    var autoNext: Boolean
        get() = state().settings.autoNext
        set(value) { if (value != autoNext) { state().settings = state().settings.copy(autoNext = value); put("autoNext", value) } }
    var autoSeason: Boolean
        get() = state().settings.autoSeason
        set(value) { if (value != autoSeason) { state().settings = state().settings.copy(autoSeason = value); put("autoSeason", value) } }
    var danmaku: Boolean
        get() = state().settings.danmaku
        set(value) { if (value != danmaku) { state().settings = state().settings.copy(danmaku = value); put("danmaku", value) } }
    var danmakuOpacity: Int
        get() = state().settings.danmakuOpacity
        set(value) { val next = DanmakuPrefs.opacity(value); if (next != danmakuOpacity) { state().settings = state().settings.copy(danmakuOpacity = next); put("danmakuOpacity", next) } }
    var danmakuFont: Int
        get() = state().settings.danmakuFont
        set(value) { val next = DanmakuPrefs.font(value); if (next != danmakuFont) { state().settings = state().settings.copy(danmakuFont = next); put("danmakuFont", next) } }
    var danmakuSpeed: Int
        get() = state().settings.danmakuSpeed
        set(value) { val next = DanmakuPrefs.speed(value); if (next != danmakuSpeed) { state().settings = state().settings.copy(danmakuSpeed = next); put("danmakuSpeed", next) } }
    var danmakuRows: Int
        get() = state().settings.danmakuRows
        set(value) { val next = DanmakuPrefs.rows(value); if (next != danmakuRows) { state().settings = state().settings.copy(danmakuRows = next); put("danmakuRows", next) } }
    /** 合并弹幕：同一文本 [danmakuWindowSec] 秒内的重复合并为一条。设备本地显示偏好，默认开启。 */
    var danmakuMergeRepeat: Boolean
        get() = prefs.getBoolean("danmakuMergeRepeat", true)
        set(value) { prefs.edit().putBoolean("danmakuMergeRepeat", value).apply() }
    /**
     * 合并规则（全部设备本地偏好，不进备份协议）：
     * - danmakuShowN：滚动弹幕是否显示 ×N。焦点弹幕永远带 N，不受此项影响。
     * - danmakuFocus：是否把刷屏文案升格为焦点弹幕。
     * - danmakuWindowSec：统计时间窗，合并去重与焦点峰值共用；两开关全关也仍生效。
     * - danmakuFocusThreshold：焦点升格条数（滑动窗峰值）。
     * - danmakuHoldSteps：定格总时长，单位 0.5 秒（见 [DanmakuPrefs.holdSteps]）。
     * - danmakuCommentFocus：剧集评论是否参与互动补位（默认关闭；彩蛋档永不参与）。
     */
    var danmakuShowN: Boolean
        get() = prefs.getBoolean("danmakuShowN", true)
        set(value) { prefs.edit().putBoolean("danmakuShowN", value).apply() }
    var danmakuFocus: Boolean
        get() = prefs.getBoolean("danmakuFocus", true)
        set(value) { prefs.edit().putBoolean("danmakuFocus", value).apply() }
    var danmakuWindowSec: Int
        get() = DanmakuPrefs.windowSec(prefs.getInt("danmakuWindowSec", DanmakuPrefs.WINDOW_SEC_DEFAULT))
        set(value) { prefs.edit().putInt("danmakuWindowSec", DanmakuPrefs.windowSec(value)).apply() }
    var danmakuFocusThreshold: Int
        get() = DanmakuPrefs.focusThreshold(prefs.getInt("danmakuFocusThreshold", DanmakuPrefs.FOCUS_THRESHOLD_DEFAULT))
        set(value) { prefs.edit().putInt("danmakuFocusThreshold", DanmakuPrefs.focusThreshold(value)).apply() }
    var danmakuHoldSteps: Int
        get() = DanmakuPrefs.holdSteps(prefs.getInt("danmakuHoldSteps", DanmakuPrefs.HOLD_STEPS_DEFAULT))
        set(value) { prefs.edit().putInt("danmakuHoldSteps", DanmakuPrefs.holdSteps(value)).apply() }
    var danmakuCommentFocus: Boolean
        get() = prefs.getBoolean("danmakuCommentFocus", DanmakuPrefs.COMMENT_FOCUS_DEFAULT)
        set(value) { prefs.edit().putBoolean("danmakuCommentFocus", value).apply() }

    /**
     * 焦点外观（全部设备本地偏好，不进备份协议，全部存档位下标/模式值）：
     * - danmakuFocusScale：字号倍数档位（联动普通弹幕字号）。
     * - danmakuFocusSlots：同屏数量档位（1/2/3/4/全屏）。
     * - danmakuFocusPosition：位置样式档位（四面环绕/上方横排/左右两侧/随机铺满）。
     * - danmakuFocusFontColor：字体色模式（跟随原色/纯白/鎏金/暖白）。
     * - danmakuFocusBg：背景配色（0 推荐 / 1..32 指定 / 33 随机）。
     * - danmakuFocusBgAlpha：背景透明度档位（下标，默认 80%）。
     */
    var danmakuFocusScale: Int
        get() = DanmakuPrefs.focusScaleIdx(prefs.getInt("danmakuFocusScale", DanmakuPrefs.FOCUS_SCALE_DEFAULT))
        set(value) { prefs.edit().putInt("danmakuFocusScale", DanmakuPrefs.focusScaleIdx(value)).apply() }
    var danmakuFocusSlots: Int
        get() = DanmakuPrefs.focusSlotsIdx(prefs.getInt("danmakuFocusSlots", DanmakuPrefs.FOCUS_SLOTS_DEFAULT))
        set(value) { prefs.edit().putInt("danmakuFocusSlots", DanmakuPrefs.focusSlotsIdx(value)).apply() }
    var danmakuFocusPosition: Int
        get() = DanmakuPrefs.focusPosition(prefs.getInt("danmakuFocusPosition", DanmakuPrefs.FOCUS_POSITION_DEFAULT))
        set(value) { prefs.edit().putInt("danmakuFocusPosition", DanmakuPrefs.focusPosition(value)).apply() }
    var danmakuFocusFontColor: Int
        get() = DanmakuPrefs.focusFontColor(prefs.getInt("danmakuFocusFontColor", DanmakuPrefs.FOCUS_FONT_COLOR_DEFAULT))
        set(value) { prefs.edit().putInt("danmakuFocusFontColor", DanmakuPrefs.focusFontColor(value)).apply() }
    var danmakuFocusBg: Int
        get() = DanmakuPrefs.focusBg(prefs.getInt("danmakuFocusBg", DanmakuPrefs.FOCUS_BG_DEFAULT))
        set(value) { prefs.edit().putInt("danmakuFocusBg", DanmakuPrefs.focusBg(value)).apply() }
    var danmakuFocusBgAlpha: Int
        get() = DanmakuPrefs.focusBgAlphaIdx(prefs.getInt("danmakuFocusBgAlpha", DanmakuPrefs.FOCUS_BG_ALPHA_DEFAULT))
        set(value) { prefs.edit().putInt("danmakuFocusBgAlpha", DanmakuPrefs.focusBgAlphaIdx(value)).apply() }
    /**
     * 播控跟随画面旋转：开启后进度条、剧名、选项行、信息行、面板与弹幕都跟着画面一起转，
     * 关掉则只有画面转、播控始终横排。设备本地显示偏好，默认开启。
     *
     * 老 key（danmakuFollowRotation）只作为回退默认值读一次——早期版本只有「弹幕跟随」这一个
     * 开关，把它的值直接继承过来，老用户升级后行为不变，不会被重置成默认值。
     */
    var controlFollowRotation: Boolean
        get() = prefs.getBoolean("controlFollowRotation", prefs.getBoolean("danmakuFollowRotation", true))
        set(value) { prefs.edit().putBoolean("controlFollowRotation", value).apply() }

    // ---- 本机预约（不依赖登录账号）----------------------------------------------------
    // 独立 prefs key 保存完整记录（含取消墓碑与上线已读时间），不进 BackupData / 云同步协议；
    // 只由主线程读写（与 LibraryIndex 同口径），局域网同步在 applySyncPayload 内切回主线程后合并。
    private var localReservationRows: List<LocalReservation> = emptyList()

    private fun persistReservations(rows: List<LocalReservation>) {
        val snapshot = rows
        writes.submit(mapOf(KEY_RESERVATIONS to { LocalReservations.encode(snapshot) }))
    }

    /** 本机有效预约（不含墓碑）。 */
    fun localReservations(): List<LocalReservation> = localReservationRows.filter { it.active }

    /** 本机预约全集（含取消墓碑），供局域网同步合并使用。 */
    fun localReservationRecords(): List<LocalReservation> = localReservationRows

    fun localReservation(seriesId: String): LocalReservation? =
        localReservationRows.firstOrNull { it.series.id == seriesId && it.active }

    fun isLocallyReserved(seriesId: String): Boolean = localReservation(seriesId) != null

    /**
     * 写入/刷新一条本机预约（幂等）。
     *  - 已存在有效记录：保留原 reservedAt、已读状态与上线时间/文案（本次未给时），
     *    仅更新有变化的元数据并严格推进 updatedAt；上线时间被明确改动时重置已读，到新时间再提醒；
     *  - 不存在或此前已取消（墓碑）：按新预约创建，updatedAt 推进以赢过对端旧墓碑；
     *  - [cloudMirror] 表示这条记录来自账号云端预约：已有有效记录时只置为 true，不会被本次调用改回 false。
     */
    fun upsertLocalReservation(
        series: Series,
        publishAt: Long = 0L,
        publishText: String = "",
        season: String = "",
        reservationId: String = "",
        now: Long = System.currentTimeMillis(),
        cloudMirror: Boolean = false,
    ): LocalReservation {
        if (series.id.isBlank()) return LocalReservation(series, now)
        val prev = localReservationRows.firstOrNull { it.series.id == series.id }
        val activePrev = prev?.takeIf { it.active }
        val normalizedPublishAt = publishAt.coerceAtLeast(0L)
        val normalizedText = publishText.trim().take(120)
        // 严格单调推进 updatedAt：同一毫秒内「取消→重新预约」也必须赢过自己的墓碑。
        val stamp = LocalReservations.nextUpdatedAt(prev?.updatedAt ?: 0L, now)
        val merged = if (activePrev != null) {
            val publishChanged = normalizedPublishAt > 0L && normalizedPublishAt != activePrev.publishAt
            val nextPublishAt = if (normalizedPublishAt > 0L) normalizedPublishAt else activePrev.publishAt
            val nextText = normalizedText.ifBlank { activePrev.publishText }
            val nextMirror = activePrev.cloudMirror || cloudMirror
            val same = activePrev.series == series &&
                activePrev.publishAt == nextPublishAt &&
                activePrev.publishText == nextText &&
                activePrev.cloudMirror == nextMirror &&
                (season.isBlank() || season == activePrev.season) &&
                (reservationId.isBlank() || reservationId == activePrev.reservationId)
            if (same) return activePrev
            activePrev.copy(
                series = series,
                updatedAt = stamp,
                publishAt = nextPublishAt,
                publishText = nextText,
                season = season.ifBlank { activePrev.season },
                reservationId = reservationId.ifBlank { activePrev.reservationId },
                // 上线时间被改动：重置已读，让新时间到达时还能再提醒一次。
                notifiedAt = if (publishChanged) 0L else activePrev.notifiedAt,
                cloudMirror = nextMirror,
            )
        } else {
            // 新预约（含「取消后重新预约」）：上线时间/文案与凭证若本次没给，继承该剧上一条记录
            // （包括墓碑）里的已知信息，避免从详情页重约时丢掉上线时间导致不再触发上线提醒。
            LocalReservation(
                series = series,
                // 重新预约（prev 为墓碑）时保证 reservedAt 严格晚于取消时刻：
                // LWW 合并靠「reservedAt > removedAt」识别真正的重约，同毫秒也不能输给旧墓碑。
                reservedAt = if (prev != null && !prev.active) now.coerceAtLeast(prev.removedAt + 1L) else now,
                updatedAt = stamp,
                publishAt = normalizedPublishAt.takeIf { it > 0L } ?: (prev?.publishAt ?: 0L),
                publishText = normalizedText.ifBlank { prev?.publishText.orEmpty() },
                season = season.ifBlank { prev?.season.orEmpty() },
                reservationId = reservationId.ifBlank { prev?.reservationId.orEmpty() },
                removedAt = 0L,
                notifiedAt = 0L,
                cloudMirror = cloudMirror,
                // 重新预约后是新活跃预约，清除旧墓碑上的「云端已取消」标记。
                cloudCanceled = false,
            )
        }
        localReservationRows = mergeReservationRows(localReservationRows, merged, now)
        persistReservations(localReservationRows)
        return merged
    }

    /**
     * 把已有取消墓碑标记为「云端已确认取消」：用于本地已写墓碑、随后才通过同步向云端推送取消成功的场景
     * （如首次同步 LOCAL_WINS 删除云端多出的预约）。已有活跃预约或已是该状态时返回 false。
     */
    fun markLocalReservationCloudCanceled(
        seriesId: String,
        now: Long = System.currentTimeMillis(),
        reservationId: String = "",
    ): Boolean {
        val prev = localReservationRows.firstOrNull { it.series.id == seriesId } ?: return false
        val nextRid = reservationId.trim().ifBlank { prev.reservationId }
        if (prev.active || (prev.cloudCanceled && nextRid == prev.reservationId)) return false
        val next = prev.copy(
            reservationId = nextRid,
            cloudCanceled = true,
            updatedAt = LocalReservations.nextUpdatedAt(prev.updatedAt, now),
        )
        localReservationRows = mergeReservationRows(localReservationRows, next, now)
        persistReservations(localReservationRows)
        return true
    }

    /**
     * 把已有本机有效预约标记为「账号云端预约的本机镜像」（对齐确认云端也有时调用）。
     * [reservationId] 传云端列表当前的真实 `row.item_id`：预约时提交的凭证 id 与云端记录 id 可能不同
     * （例如剧上线后 `row.item_id` 变为独立预约记录 id），镜像必须存云端当前 id，后续墓碑比对/取消才准确。
     */
    fun markLocalReservationCloudMirror(
        seriesId: String,
        now: Long = System.currentTimeMillis(),
        reservationId: String = "",
    ): Boolean {
        val prev = localReservation(seriesId) ?: return false
        val nextRid = reservationId.trim().ifBlank { prev.reservationId }
        if (prev.cloudMirror && nextRid == prev.reservationId) return false
        val next = prev.copy(
            reservationId = nextRid,
            cloudMirror = true,
            updatedAt = LocalReservations.nextUpdatedAt(prev.updatedAt, now),
        )
        localReservationRows = mergeReservationRows(localReservationRows, next, now)
        persistReservations(localReservationRows)
        return true
    }

    /**
     * 取消本机预约：写墓碑而非物理删除，供局域网同步防复活；返回是否确有有效记录被取消。
     *
     * @param cloudCanceled true 表示这次取消已在账号云端确认成功：之后云端若再出现同剧预约，
     *   只可能是重新预约的新记录，双向合并会下载而不是被本机墓碑再次取消；本地取消意图未对齐云端时传 false。
     */
    fun removeLocalReservation(
        seriesId: String,
        now: Long = System.currentTimeMillis(),
        cloudCanceled: Boolean = false,
        cloudReservationId: String = "",
    ): Boolean {
        val prev = localReservation(seriesId) ?: return false
        val tombstone = LocalReservations.canceledTombstone(prev, now, cloudCanceled, cloudReservationId)
        localReservationRows = mergeReservationRows(localReservationRows, tombstone, now)
        persistReservations(localReservationRows)
        return true
    }

    private fun mergeReservationRows(
        rows: List<LocalReservation>,
        next: LocalReservation,
        now: Long,
    ): List<LocalReservation> =
        LocalReservations.merge(rows.filterNot { it.series.id == next.series.id } + next, emptyList(), now)

    /**
     * 用拉取到的日历/上新/云端信息补齐本机预约的上线时间与文案。
     * 无变化返回 false，避免自动轮询反复写盘；上线时间冲突与已读状态取舍见
     * [LocalReservations.reconcileMeta]（已读后不再因多来源差异重复提醒）。
     */
    fun updateLocalReservationMeta(
        seriesId: String,
        publishAt: Long,
        publishText: String = "",
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val prev = localReservation(seriesId) ?: return false
        val meta = LocalReservations.reconcileMeta(prev, publishAt, publishText, now) ?: return false
        val next = prev.copy(
            publishAt = meta.publishAt,
            publishText = meta.publishText,
            notifiedAt = meta.notifiedAt,
            updatedAt = LocalReservations.nextUpdatedAt(prev.updatedAt, now),
        )
        localReservationRows = mergeReservationRows(localReservationRows, next, now)
        persistReservations(localReservationRows)
        return true
    }

    /**
     * 持久化「旧预约 ID → 正片 series_id」映射（来源为登录态云端已上线预约行，或未登录时
     * 季签/原始搜索按完整剧名精确匹配并经详情可播验证的目标）。
     * [acknowledge] 为 true 时同时标记上线提醒已读（通常由用户点进详情确认正片时调用）。
     * 无变化或记录不存在返回 false。
     */
    fun updateLocalReservationResolvedSeries(
        seriesId: String,
        resolvedSeriesId: String,
        acknowledge: Boolean = false,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val prev = localReservation(seriesId) ?: return false
        val target = resolvedSeriesId.trim().take(120)
        if (target.isEmpty() || (target == prev.resolvedSeriesId && !(acknowledge && prev.notifiedAt <= 0L))) return false
        val next = prev.copy(
            resolvedSeriesId = target,
            notifiedAt = if (acknowledge && prev.notifiedAt <= 0L) now else prev.notifiedAt,
            updatedAt = LocalReservations.nextUpdatedAt(prev.updatedAt, now),
        )
        localReservationRows = mergeReservationRows(localReservationRows, next, now)
        persistReservations(localReservationRows)
        return true
    }

    /** 标记某条本机预约的上线提醒已确认（notifiedAt），预约列表不再作为待提醒展示；不删除预约记录。 */
    fun acknowledgeLocalReservation(seriesId: String, now: Long = System.currentTimeMillis()): Boolean {
        val prev = localReservation(seriesId) ?: return false
        if (prev.notifiedAt > 0L) return false
        val next = prev.copy(notifiedAt = now, updatedAt = LocalReservations.nextUpdatedAt(prev.updatedAt, now))
        localReservationRows = mergeReservationRows(localReservationRows, next, now)
        persistReservations(localReservationRows)
        return true
    }

    /** 局域网同步合并后整体写回（LWW），返回是否确有变化。 */
    fun replaceLocalReservationsMerged(rows: List<LocalReservation>, now: Long = System.currentTimeMillis()): Boolean {
        val next = LocalReservations.merge(rows, emptyList(), now)
        if (next == localReservationRows) return false
        localReservationRows = next
        persistReservations(next)
        return true
    }

    /**
     * 物理删除某剧的本机预约记录（含墓碑）：用于「云端覆盖到本地」丢弃本机独有预约。
     * 不写墓碑，避免后续双向同步把云端没有的预约误当成「本机取消过」而反过来取消云端新预约。
     */
    fun dropLocalReservation(seriesId: String, now: Long = System.currentTimeMillis()): Boolean {
        if (localReservationRows.none { it.series.id == seriesId }) return false
        localReservationRows = localReservationRows.filterNot { it.series.id == seriesId }
        persistReservations(localReservationRows)
        return true
    }

    /**
     * 为「云端多出、本机无活跃记录」的预约写墓碑（LOCAL_WINS 的删除意图）：
     * 云端取消失败后，后续双向同步看到墓碑仍会继续取消云端，而不是把它下载回本机。
     * 本机已有活跃预约时不写墓碑（返回 false）。
     */
    fun writeLocalReservationTombstone(
        series: Series,
        reservationId: String = "",
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        if (series.id.isBlank()) return false
        val prev = localReservationRows.firstOrNull { it.series.id == series.id }
        if (prev != null && prev.active) return false
        val removedAt = now.coerceAtLeast((prev?.removedAt ?: 0L) + 1L)
        val tombstone = LocalReservation(
            series = series,
            reservedAt = prev?.reservedAt ?: removedAt,
            updatedAt = LocalReservations.nextUpdatedAt(prev?.updatedAt ?: 0L, removedAt),
            publishAt = prev?.publishAt ?: 0L,
            publishText = prev?.publishText.orEmpty(),
            season = prev?.season.orEmpty(),
            reservationId = reservationId.ifBlank { prev?.reservationId.orEmpty() },
            removedAt = removedAt,
            notifiedAt = 0L,
            // 这条墓碑针对的是账号云端那一条预约记录：传入的是云端真实 row.item_id 时带上镜像标记，
            // 以后云端出现不同记录 id 的重约才识别为新预约；若 rid 为空则不启用 id 比对（保持 false）。
            cloudMirror = reservationId.isNotBlank(),
            // 取消云端尚未成功，仍需合并时继续推送取消。
            cloudCanceled = false,
        )
        localReservationRows = mergeReservationRows(localReservationRows, tombstone, now)
        persistReservations(localReservationRows)
        return true
    }

    // ---- 每集观看进度（选集进度环）----------------------------------------------------
    // 历史库按剧只存一条当前集，无法表达「每集看过多少」。这里用独立 prefs key 存一份
    // seriesId -> (集号 -> 0..1) 的映射，JSON 编解码，与「按剧一条」的 history 完全解耦，
    // 也不进 BackupData / 云同步协议。数据量小（一剧几十集），读写都走这一段同步 prefs，
    // 详情页打开时无需等 library.loadAsync 即可拿到进度。
    private val episodeProgressMap = java.util.concurrent.ConcurrentHashMap<String, MutableMap<Int, Float>>()
    private val episodeProgressLoaded = java.util.concurrent.atomic.AtomicBoolean(false)
    private val _episodeProgressRevision = kotlinx.coroutines.flow.MutableStateFlow(0L)
    /** 每集进度被跨端同步合并/清空时自增，供已打开的选集面板刷新进度环。 */
    val episodeProgressRevision: kotlinx.coroutines.flow.StateFlow<Long> = _episodeProgressRevision

    private fun loadEpisodeProgress() {
        if (episodeProgressLoaded.compareAndSet(false, true)) {
            val raw = prefs.getString(KEY_EPISODE_PROGRESS, null) ?: return
            runCatching {
                val root = org.json.JSONObject(raw)
                root.keys().forEach { sid ->
                    val obj = root.optJSONObject(sid) ?: return@forEach
                    val perSeries = HashMap<Int, Float>()
                    obj.keys().forEach { key ->
                        key.toIntOrNull()?.let { idx -> obj.optDouble(key).toFloat().coerceIn(0f, 1f).let { perSeries[idx] = it } }
                    }
                    if (perSeries.isNotEmpty()) episodeProgressMap[sid] = perSeries
                }
            }
        }
    }

    private fun persistEpisodeProgress() {
        val root = org.json.JSONObject()
        episodeProgressMap.forEach { (sid, perSeries) ->
            val obj = org.json.JSONObject()
            perSeries.forEach { (idx, ratio) -> obj.put(idx.toString(), ratio.toDouble()) }
            root.put(sid, obj)
        }
        prefs.edit().putString(KEY_EPISODE_PROGRESS, root.toString()).apply()
    }

    /** 读取某剧的每集进度快照（集号 -> 0..1）。 */
    fun episodeProgress(seriesId: String): Map<Int, Float> {
        loadEpisodeProgress()
        return episodeProgressMap[seriesId]?.toMap() ?: emptyMap()
    }

    /** 记录某剧某集的观看进度（0..1）。退出/切集/播完时由 PlayerSession 调用。 */
    fun saveEpisodeProgress(seriesId: String, index: Int, ratio: Float) {
        loadEpisodeProgress()
        val perSeries = episodeProgressMap.getOrPut(seriesId) { HashMap() }
        perSeries[index] = ratio.coerceIn(0f, 1f)
        persistEpisodeProgress()
    }

    /** 全部剧集的每集进度快照（seriesId -> 集号 -> 0..1），供局域网「数据同步」打包。 */
    fun allEpisodeProgress(): Map<String, Map<Int, Float>> {
        loadEpisodeProgress()
        return episodeProgressMap.mapValues { (_, perSeries) -> perSeries.toMap() }
    }

    /**
     * 合并对端同步来的每集进度（同一剧同一集取较大值，进度环只前进不倒退），
     * 返回发生变化的剧 id 集合。写入后落盘并推进 [episodeProgressRevision]。
     */
    fun mergeEpisodeProgressMerged(remote: Map<String, Map<Int, Float>>): Set<String> {
        if (remote.isEmpty()) return emptySet()
        loadEpisodeProgress()
        val changed = HashSet<String>()
        remote.forEach { (sid, incoming) ->
            if (sid.isBlank() || incoming.isEmpty()) return@forEach
            val perSeries = episodeProgressMap.getOrPut(sid) { HashMap() }
            var seriesChanged = false
            incoming.forEach { (idx, ratio) ->
                val v = ratio.coerceIn(0f, 1f)
                if (v <= 0f) return@forEach
                val cur = perSeries[idx] ?: 0f
                if (v > cur + 0.0001f) {
                    perSeries[idx] = v
                    seriesChanged = true
                }
            }
            if (seriesChanged) changed += sid
        }
        if (changed.isNotEmpty()) {
            persistEpisodeProgress()
            _episodeProgressRevision.value = _episodeProgressRevision.value + 1
        }
        return changed
    }

    /** 删除某剧的全部每集进度（清除观看记录时调用）。 */
    fun removeEpisodeProgress(seriesId: String) {
        loadEpisodeProgress()
        if (episodeProgressMap.remove(seriesId) != null) {
            persistEpisodeProgress()
            _episodeProgressRevision.value = _episodeProgressRevision.value + 1
        }
    }

    /** 清空全部每集进度（清空观看历史时调用）。 */
    fun clearEpisodeProgress() {
        loadEpisodeProgress()
        if (episodeProgressMap.isNotEmpty()) {
            episodeProgressMap.clear()
            persistEpisodeProgress()
            _episodeProgressRevision.value = _episodeProgressRevision.value + 1
        }
    }
    /**
     * 自动降低分辨率：检测到长边非 8 倍数对齐的 1080p 档（部分设备会顶部绿屏并卡死）时，
     * 自动降到低分辨率播放。电视端专属功能：仅电视端形态可启用，手机端默认关闭且硬关闭。
     *
     * 旧版本升级迁移：单个 boolean 无法区分「从未设置」与「主动关闭」，用一次性迁移标记区分——
     * 电视端从未设置过（旧 key 不存在）→ 默认开启；之前明确关闭过（旧 key 为 false）→ 保持关闭。
     * 之后每次启动直接读持久化值，绝不强制覆盖用户手动选择。
     */
    var autoDowngradeNonAligned: Boolean
        get() {
            // 手机端硬关闭：不吃旧偏好、不吃迁移结果，播放器读取时永远返回 false。
            if (!defaultAutoDowngradeNonAligned) return false
            if (!prefs.getBoolean(KEY_AUTO_DOWNGRADE_MIGRATED, false)) {
                val initial = if (prefs.contains(KEY_AUTO_DOWNGRADE)) {
                    prefs.getBoolean(KEY_AUTO_DOWNGRADE, false)
                } else true
                prefs.edit()
                    .putBoolean(KEY_AUTO_DOWNGRADE_MIGRATED, true)
                    .putBoolean(KEY_AUTO_DOWNGRADE, initial).apply()
                return initial
            }
            return prefs.getBoolean(KEY_AUTO_DOWNGRADE, true)
        }
        set(value) {
            // 非电视端不允许写入开启状态，避免设备形态切换/备份恢复把该功能带到手机端。
            if (!defaultAutoDowngradeNonAligned) return
            prefs.edit()
                .putBoolean(KEY_AUTO_DOWNGRADE_MIGRATED, true)
                .putBoolean(KEY_AUTO_DOWNGRADE, value).apply()
        }
    var playbackSpeed: Float
        get() = state().settings.speed
        set(value) { val next = PlaybackSpeed.normalize(value); if (next != playbackSpeed) { state().settings = state().settings.copy(speed = next); put("playbackSpeed", next) } }
    var frameMode: VideoFrameMode
        get() = state().settings.frame
        set(value) { if (value != frameMode) { state().settings = state().settings.copy(frame = value); put("frameMode", value.name) } }
    /** 画面旋转：全局设置，播放器进入时读它作默认角度；仅作用播放页画面。 */
    var screenRotation: VideoRotation
        get() = state().settings.rotation
        set(value) { if (value != screenRotation) { state().settings = state().settings.copy(rotation = value); put("screenRotation", value.name) } }
    /** 旋转范围：设备本地偏好（不进云备份），决定播放页旋转图标可切的角度集合，默认横竖旋转。 */
    var rotationScope: RotationScope
        get() = RotationScope.fromStored(prefs.getString("rotationScope", null))
        set(value) { prefs.edit().putString("rotationScope", value.name).apply() }
    var showClock: Boolean
        get() = state().settings.showClock
        set(value) { if (value != showClock) { state().settings = state().settings.copy(showClock = value); put("showClock", value) } }
    /** Player overlays are device-local display preferences, independent of playback and clock visibility. */
    var videoInfoMode: Int
        get() = prefs.getInt("videoInfoMode", 0).coerceIn(0, 3)
        set(value) { prefs.edit().putInt("videoInfoMode", value.coerceIn(0, 3)).apply() }
    /** 界面整体缩放百分比：100 为原尺寸，供字体偏小的电视调大。范围 80–200。 */
    var uiScale: Int
        get() = prefs.getInt("uiScale", 100).coerceIn(80, 200)
        set(value) { prefs.edit().putInt("uiScale", value.coerceIn(80, 200)).apply() }
    var showNetworkSpeed: Boolean
        get() = prefs.getBoolean("showNetworkSpeed", false)
        set(value) { prefs.edit().putBoolean("showNetworkSpeed", value).apply() }
    /** 屏幕最底部常驻一条极细进度条；设备本地显示偏好，默认关闭。 */
    var persistentProgress: Boolean
        get() = prefs.getBoolean("persistentProgress", false)
        set(value) { prefs.edit().putBoolean("persistentProgress", value).apply() }
    /** 是否在页面顶部显示可点击的返回箭头；默认关闭，遥控器返回键始终可用。 */
    var showScreenBack: Boolean
        get() = prefs.getBoolean("showScreenBack", false)
        set(value) { prefs.edit().putBoolean("showScreenBack", value).apply() }
    /** Reset only playback preferences; preserve catalog filters and device/interface preferences. */
    fun resetPlaybackPreferences() {
        val defaults = LibraryDisk.decode(emptyMap<String, Any?>()).settings
        maxQuality = defaults.quality
        playbackSpeed = defaults.speed
        autoNext = defaults.autoNext
        autoSeason = defaults.autoSeason
        frameMode = defaults.frame
        danmaku = defaults.danmaku
        danmakuOpacity = defaults.danmakuOpacity
        danmakuFont = defaults.danmakuFont
        danmakuSpeed = defaults.danmakuSpeed
        danmakuRows = defaults.danmakuRows
        danmakuMergeRepeat = true
        controlFollowRotation = true
        rotationScope = RotationScope.HORIZONTAL_VERTICAL
        autoDowngradeNonAligned = defaultAutoDowngradeNonAligned
    }

    /** Restore playback/interface preferences while retaining all user library data. */
    fun resetSettings() {
        val defaults = LibraryDisk.decode(emptyMap<String, Any?>()).settings
        state().settings = defaults
        prefs.edit().remove("videoInfoMode").remove("showNetworkSpeed")
            .remove("persistentProgress").remove("showScreenBack")
            .remove("danmakuMergeRepeat")
            .remove("danmakuFollowRotation").remove("controlFollowRotation")
            .remove("rotationScope")
            .remove(KEY_AUTO_DOWNGRADE).remove(KEY_AUTO_DOWNGRADE_MIGRATED).apply()
        writes.submit(mapOf(
            "quality" to { defaults.quality }, "playbackSpeed" to { defaults.speed },
            "autoNext" to { defaults.autoNext },
            "frameMode" to { defaults.frame.name }, "autoSeason" to { defaults.autoSeason },
            "danmaku" to { defaults.danmaku }, "danmakuOpacity" to { defaults.danmakuOpacity },
            "danmakuFont" to { defaults.danmakuFont }, "danmakuSpeed" to { defaults.danmakuSpeed },
            "danmakuRows" to { defaults.danmakuRows }, "showClock" to { defaults.showClock }
        ))
    }

    /**
     * Permanently stop this process-owned persistence pair before destructive storage reset.
     * The loader is stopped first because it can still migrate cache data directly; only after
     * it exits are both serial writers closed and drained. A timeout means callers MUST NOT
     * delete preferences, because an in-flight commit could otherwise recreate cleared data.
     */
    fun shutdownAndAwait(timeoutSeconds: Long = 30): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        close()
        if (!loader.awaitTermination(timeoutSeconds, TimeUnit.SECONDS)) return false

        writes.close()
        homeWrites.close()
        val remainingWrites = (deadline - System.nanoTime()).coerceAtLeast(0L)
        if (!writes.awaitClosed(remainingWrites, TimeUnit.NANOSECONDS)) return false
        val remainingHomes = (deadline - System.nanoTime()).coerceAtLeast(0L)
        return homeWrites.awaitClosed(remainingHomes, TimeUnit.NANOSECONDS)
    }

    /** Wait for currently queued writes without permanently shutting down process queues. */
    fun closeAndAwait(timeoutSeconds: Long = 15): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        close()
        val loaderDone = loader.awaitTermination(timeoutSeconds, TimeUnit.SECONDS)
        val afterLoader = (deadline - System.nanoTime()).coerceAtLeast(0L)
        val writesDone = writes.awaitIdle(afterLoader, TimeUnit.NANOSECONDS)
        val remaining = (deadline - System.nanoTime()).coerceAtLeast(0L)
        val homesDone = homeWrites.awaitIdle(remaining, TimeUnit.NANOSECONDS)
        return loaderDone && writesDone && homesDone
    }

    /** Requests prompt background commit, without lifecycle-thread disk waits. */
    fun flush() {
        writes.flush(); homeWrites.flush()
    }
    /** Close this Library view; process-owned persistence queues remain reusable for relaunch. */
    fun close() {
        if (closed) return
        closed = true
        readyCallbacks.clear(); errorCallbacks.clear()
        loader.shutdown()
        // Keep the process-owned queues alive for a quick relaunch; flush without blocking
        // the lifecycle thread. Their single writer preserves ordering across Library instances.
        writes.flush()
        homeWrites.flush()
    }
}
