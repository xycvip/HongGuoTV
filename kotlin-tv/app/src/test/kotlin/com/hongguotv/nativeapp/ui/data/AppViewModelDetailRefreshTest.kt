package com.hongguotv.nativeapp.ui.data

import android.content.Context
import android.os.Looper
import com.hongguotv.core.ActorRankBoard
import com.hongguotv.core.ActorRankPage
import com.hongguotv.core.ActorWorksPage
import com.hongguotv.core.CatalogPage
import com.hongguotv.core.ContentType
import com.hongguotv.core.DanmakuWindow
import com.hongguotv.core.Detail
import com.hongguotv.core.GuessFeedPage
import com.hongguotv.core.JsContent
import com.hongguotv.core.JsContentGateway
import com.hongguotv.core.NewSeriesGender
import com.hongguotv.core.RankBoard
import com.hongguotv.core.RankKind
import com.hongguotv.core.SeasonEntry
import com.hongguotv.core.Series
import com.hongguotv.core.TheaterCatalogPage
import com.hongguotv.core.TheaterFilterGroup
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.atomic.AtomicInteger

/** 预约剧集上线后，同一部剧再次进入详情必须刷新空分集旧详情；已有真实分集仍快速复用。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppViewModelDetailRefreshTest {

    private val app get() = RuntimeEnvironment.getApplication()
    private var vm: AppViewModel? = null
    private lateinit var gateway: FakeGateway
    private val previousGateway = JsContent.gateway

    private class FakeGateway : JsContentGateway {
        @Volatile var online = false
        @Volatile var failDetail = false
        /** 模拟 JS 详情自愈：旧 ID 的 detail 直接返回换号后的新剧。 */
        @Volatile var directAliasFrom = ""
        @Volatile var directAliasTo = ""
        /** 模拟客户端按 seasons 回退校正：旧 ID 详情为空，季列表把旧凭证绑定到新剧。 */
        @Volatile var seasonAliasFrom = ""
        @Volatile var seasonAliasTo = ""
        @Volatile var aliasTitle = ""
        /** 官方搜索预约卡的精确映射结果（按预约编号命中）。 */
        @Volatile var releaseSeriesId = ""
        @Volatile var releaseConflict = false
        val releaseQueries = java.util.concurrent.CopyOnWriteArrayList<Set<String>>()
        val detailCalls = AtomicInteger()
        @Volatile var detailGate: java.util.concurrent.CountDownLatch? = null

        override fun reservationRelease(
            title: String,
            reservationIds: Set<String>,
        ): com.hongguotv.core.ReservationRelease? {
            releaseQueries += reservationIds
            if (releaseSeriesId.isEmpty() && !releaseConflict) return null
            return com.hongguotv.core.ReservationRelease(
                seriesId = releaseSeriesId,
                conflict = releaseConflict,
            )
        }

        override fun detail(id: String): Detail {
            detailCalls.incrementAndGet()
            runCatching { detailGate?.await() }
            if (failDetail) throw java.io.IOException("网络异常")
            if (directAliasFrom.isNotEmpty() && id == directAliasFrom) {
                return Detail(
                    series = Series(id = directAliasTo, title = aliasTitle.ifBlank { "新号在播剧" }),
                    episodes = listOf("20001", "20002", "20003"),
                )
            }
            if (seasonAliasFrom.isNotEmpty() && id == seasonAliasTo) {
                return Detail(
                    series = Series(id = id, title = aliasTitle.ifBlank { "新号在播剧" }),
                    episodes = listOf("30001", "30002", "30003"),
                )
            }
            return Detail(
                series = Series(id = id, title = "预约测试剧"),
                episodes = if (online) listOf("10001", "10002", "10003") else emptyList(),
            )
        }

        override fun seasons(sourceId: String): List<SeasonEntry> {
            if (seasonAliasFrom.isEmpty() || sourceId != seasonAliasFrom) return emptyList()
            return listOf(
                SeasonEntry(
                    series = Series(id = seasonAliasTo, title = aliasTitle.ifBlank { "另一个名字" }, badge = "75集"),
                    number = 1,
                    reservationId = seasonAliasFrom,
                ),
            )
        }
        override fun related(seriesId: String, genre: String, limit: Int): List<Series> = emptyList()
        override fun home(page: Int, type: ContentType): CatalogPage = CatalogPage(emptyList(), false)
        override fun search(keyword: String, page: Int, type: ContentType?): CatalogPage = CatalogPage(emptyList(), false)
        override fun suggest(query: String): List<String> = emptyList()
        override fun rankingPage(board: RankBoard, kind: RankKind, page: Int): CatalogPage = CatalogPage(emptyList(), false)
        override fun newSeriesPage(gender: NewSeriesGender, page: Int): CatalogPage = CatalogPage(emptyList(), false)
        override fun danmakuWindow(seriesId: String, vid: String, durationMs: Long, startMs: Long): DanmakuWindow =
            DanmakuWindow(emptyList(), 0L)
        override fun theater(page: Int, type: ContentType?, selected: Map<String, String>): TheaterCatalogPage =
            TheaterCatalogPage(CatalogPage(emptyList(), false), emptyList(), null, "")
        override fun theaterFilters(type: ContentType): List<TheaterFilterGroup> = emptyList()
        override fun actorWorks(actorId: String, offset: Int, count: Int): ActorWorksPage =
            ActorWorksPage(emptyList(), false, 0, 0)
        override fun actorRank(board: ActorRankBoard, offset: Int, sessionId: String): ActorRankPage =
            ActorRankPage(emptyList(), 0, false)
        override fun feed(page: Int, scope: String): CatalogPage = CatalogPage(emptyList(), false)
        override fun guessFeed(page: Int, seen: List<String>): GuessFeedPage =
            GuessFeedPage(emptyList(), false, 1, 0)
        override fun guessFeedPersonalized(stateJson: String): GuessFeedPage =
            GuessFeedPage(emptyList(), false, 1, 0, "", stateJson)
    }

    @Before
    fun setUp() {
        app.getSharedPreferences("native-library-v1", Context.MODE_PRIVATE)
            .edit().clear().putBoolean("jsBootstrappedOnce", true).commit()
        // Library 把写队列缓存在进程级静态字段中，Robolectric 每个测试会新建 Application：
        // 重置它，避免新测试读到上一个测试的 SharedPreferences 实例与旧记录。
        runCatching {
            com.hongguotv.nativeapp.Library::class.java.getDeclaredField("processPersistence")
                .apply { isAccessible = true }.set(null, null)
        }
        gateway = FakeGateway()
        JsContent.gateway = gateway
        vm = AppViewModel(app)
    }

    @After
    fun tearDown() {
        val model = vm
        vm = null
        gateway.detailGate?.countDown()
        gateway.detailGate = null
        if (model != null) {
            // 取消后台映射任务并等待本机库写盘队列空闲，避免下一个测试读到旧记录。
            runCatching {
                AppViewModel::class.java.getDeclaredField("reservationMappingJob")
                    .apply { isAccessible = true }.get(model)
                    .let { (it as? kotlinx.coroutines.Job)?.cancel() }
            }
            runCatching {
                // 调用 ViewModel.clear()（内部取消 viewModelScope），防止残留协程在后续测试里写库。
                AppViewModel::class.java.getMethod("clear").apply { isAccessible = true }.invoke(model)
            }.onFailure {
                runCatching {
                    AppViewModel::class.java.getDeclaredMethod("onCleared").apply { isAccessible = true }.invoke(model)
                }
            }
            runCatching { model.library.closeAndAwait() }
        }
        // init 中的恢复备份检查在 IO 线程运行，结束前可能消费全局恢复通知；
        // 等其收尾并清空静态残留，避免干扰同进程其他 ViewModel 测试。
        Thread.sleep(200L)
        idleMain()
        runCatching {
            com.hongguotv.nativeapp.AppUpdateInstaller::class.java.getDeclaredField("lastRestoreNotice")
                .apply { isAccessible = true }.set(com.hongguotv.nativeapp.AppUpdateInstaller, null)
        }
        JsContent.gateway = previousGateway
    }

    private fun idleMain() {
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private fun waitUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            idleMain()
            if (condition()) return
            Thread.sleep(20L)
        }
        idleMain()
        assertTrue("等待条件超时", condition())
    }

    private fun generation(): Long =
        AppViewModel::class.java.getDeclaredField("detailGeneration")
            .apply { isAccessible = true }.getLong(vm)

    /** 模拟三个入口的统一路径：按 ID 解析最新种子，再进入详情。 */
    private fun enterDetailFromAnyEntrance(seed: Series) {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        val resolved = model.detailSeed(seed.id, seed)
        model.openDetail(resolved)
        waitUntil { !model.state.value.detail.loading && model.state.value.detail.detail != null }
    }

    @Test
    fun `空分集详情上线后再次从三个入口进入会刷新出真实集数并优先显示上线态`() {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        val seed = Series(id = "9001", title = "预约测试剧", badge = "10万人预约")
        model.library.upsertLocalReservation(seed, publishAt = System.currentTimeMillis() + 3_600_000L)

        // 第一次打开：详情接口返回空分集，旧逻辑会把这个空 Detail 缓存进复用分支。
        enterDetailFromAnyEntrance(seed)
        val first = model.state.value.detail
        assertTrue(first.detail!!.episodes.isEmpty())
        assertFalse(first.online)
        assertTrue(first.reserved)
        assertTrue(first.reservable)
        assertEquals(1, gateway.detailCalls.get())

        // 剧集上线：预约上线时间到点，且详情接口开始返回真实分集。
        assertTrue(model.library.updateLocalReservationMeta(seed.id, System.currentTimeMillis() - 1_000L))
        gateway.online = true

        // 预约弹窗、电视追剧页、手机「我的」页三次进入：第一次必须刷新，后两次直接复用。
        enterDetailFromAnyEntrance(seed)
        val refreshed = model.state.value.detail
        assertEquals(listOf("10001", "10002", "10003"), refreshed.detail!!.episodes)
        assertTrue(refreshed.online)
        assertFalse("已上线后不能再显示预约入口", refreshed.reservable)
        assertTrue("本地预约记录仍应保留", refreshed.reserved)
        assertEquals(2, gateway.detailCalls.get())
        val generationAfterRefresh = generation()

        enterDetailFromAnyEntrance(seed)
        enterDetailFromAnyEntrance(seed)
        assertEquals("已有真实分集时不应重复请求详情", 2, gateway.detailCalls.get())
        assertEquals("复用时不应推进 generation", generationAfterRefresh, generation())
    }

    @Test
    fun `已有真实分集的详情再次进入直接复用不重复请求`() {
        val model = vm!!
        gateway.online = true
        val seed = Series(id = "9002", title = "在播测试剧")

        enterDetailFromAnyEntrance(seed)
        assertEquals(3, model.state.value.detail.detail!!.episodes.size)
        assertEquals(1, gateway.detailCalls.get())
        val generation = generation()

        enterDetailFromAnyEntrance(seed)
        assertEquals(1, gateway.detailCalls.get())
        assertEquals(generation, generation())
    }

    @Test
    fun `详情仍返回空集数或接口失败时不伪造集数且已上线优先于预约态`() {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        val seed = Series(id = "9003", title = "上线暂无正片剧")
        model.library.upsertLocalReservation(seed, publishAt = System.currentTimeMillis() + 3_600_000L)

        enterDetailFromAnyEntrance(seed)
        assertTrue(model.state.value.detail.reservable)
        assertTrue(model.state.value.detail.detail!!.episodes.isEmpty())

        // 已上线但详情接口仍空：刷新后集数仍为空（绝不伪造），预约入口收回。
        assertTrue(model.library.updateLocalReservationMeta(seed.id, System.currentTimeMillis() - 1_000L))
        enterDetailFromAnyEntrance(seed)
        val emptyOnline = model.state.value.detail
        assertTrue(emptyOnline.detail!!.episodes.isEmpty())
        assertTrue(emptyOnline.online)
        assertFalse(emptyOnline.reservable)
        assertEquals(null, emptyOnline.error)
        assertEquals(2, gateway.detailCalls.get())

        // 接口失败：保留已有信息并展示错误，不伪造集数，不回退到预约按钮。
        gateway.failDetail = true
        enterDetailFromAnyEntrance(seed)
        val failed = model.state.value.detail
        assertTrue(failed.detail!!.episodes.isEmpty())
        assertTrue(failed.online)
        assertFalse(failed.reservable)
        assertTrue(failed.error.orEmpty().contains("网络异常"))
    }

    @Test
    fun `detailSeed 从同 ID 候选中优先挑选真实分集或在播特征而非第一个旧对象`() {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        val stale = Series(id = "9004", title = "预约测试剧", badge = "10万人预约")
        // 当前详情先缓存空分集，使其位于候选最前，模拟旧的空 Detail 对象。
        model.openDetail(stale)
        waitUntil { !model.state.value.detail.loading && model.state.value.detail.detail != null }
        assertTrue(model.detailSeed(stale.id, stale).episodes.isEmpty())

        val withEpisodes = Series(id = "9004", title = "预约测试剧", episodes = listOf("10001", "10002"))
        model.library.toggle(withEpisodes)
        assertEquals("应选中后面带真实分集的候选", listOf("10001", "10002"), model.detailSeed(stale.id, stale).episodes)

        // 无分集时也应优先挑选带明确在播特征的候选，而不是停在第一个待上线旧对象。
        val withHint = Series(id = "9004", title = "预约测试剧", badge = "更新至20集")
        model.library.toggle(withEpisodes)
        model.library.toggle(withHint)
        assertEquals("应选中带在播特征的候选", "更新至20集", model.detailSeed(stale.id, stale).badge)
        // 还原收藏，避免残留 favorites 触发后续测试的初始化详情预取。
        model.library.toggle(withHint)
    }

    @Test
    fun `JS 详情返回换号后的新剧时客户端立即记住别名并按新 ID 复访`() {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        gateway.directAliasFrom = "9006-old"
        gateway.directAliasTo = "9006-real"
        gateway.aliasTitle = "完全不同的剧名"
        val seed = Series(id = "9006-old", title = "预约测试剧", badge = "10万人预约")
        model.library.upsertLocalReservation(seed, publishAt = System.currentTimeMillis() - 1_000L)

        model.openDetail(seed)
        waitUntil { model.state.value.detail.detail?.episodes?.isNotEmpty() == true }

        val state = model.state.value.detail
        assertEquals("应采用真正可播的新剧 ID", "9006-real", state.series?.id)
        assertEquals(listOf("20001", "20002", "20003"), state.detail!!.episodes)
        assertTrue(state.online)
        assertFalse(state.reservable)
        assertTrue("旧预约记录仍应显示为已预约", state.reserved)
        assertEquals(1, gateway.detailCalls.get())

        // 路由/预约列表仍带着旧 ID 返回详情：别名映射后不应再触发一次旧 ID 请求或切回加载态。
        val callsBeforeReenter = gateway.detailCalls.get()
        model.setDetailContext("9006-old", seed)
        waitUntil { !model.state.value.detail.loading }
        assertEquals("9006-real", model.state.value.detail.series?.id)
        assertEquals("路由带旧 ID 时不应重新请求详情", callsBeforeReenter, gateway.detailCalls.get())

        // 再次从预约列表/开机海报用旧剧卡进入，应直接命中别名映射。
        val again = model.detailSeed(seed.id, seed)
        model.openDetail(again)
        waitUntil { !model.state.value.detail.loading }
        assertEquals("9006-real", model.state.value.detail.series?.id)
        assertEquals("旧入口再次进入不应请求旧 ID", callsBeforeReenter, gateway.detailCalls.get())
    }

    @Test
    fun `详情无分集且搜索未命中时保持入口ID不按季号猜测`() {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        gateway.seasonAliasFrom = "9005-old"
        gateway.seasonAliasTo = "9005-real"
        gateway.aliasTitle = "完全不同的剧名"
        // 搜索未命中（releaseSeriesId 为空）：不能靠季列表猜最大在播季，保持入口旧 ID。
        val seed = Series(id = "9005-old", title = "预约测试剧", badge = "10万人预约")
        model.library.upsertLocalReservation(seed, publishAt = System.currentTimeMillis() - 1_000L)

        model.openDetail(seed)
        waitUntil { !model.state.value.detail.loading && model.state.value.detail.detail != null }

        val state = model.state.value.detail
        assertEquals("未命中精确映射时应保持入口 ID", "9005-old", state.series?.id)
        assertTrue(state.detail!!.episodes.isEmpty())
        assertEquals("", model.library.localReservation("9005-old")?.resolvedSeriesId)
    }

    @Test
    fun `详情加载期不显示预约入口且点击预约不会把已上线剧写进未上线`() {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        gateway.online = true
        val gate = java.util.concurrent.CountDownLatch(1)
        gateway.detailGate = gate
        val seed = Series(id = "9007", title = "已上线海报剧", badge = "10万人预约")

        model.openDetail(seed)
        val loading = model.state.value.detail
        assertTrue(loading.loading)
        assertFalse("详情未到位时不能乐观给出预约入口", loading.reservable)
        // 模拟用户在数据到来前点到预约按钮：守卫必须拒绝写入本机预约。
        model.toggleDetailReserve()
        assertEquals(null, model.library.localReservation("9007"))

        gateway.detailGate = null
        gate.countDown()
        waitUntil { !model.state.value.detail.loading && model.state.value.detail.detail != null }
        val ready = model.state.value.detail
        assertTrue(ready.online)
        assertFalse(ready.reservable)
        assertEquals(3, ready.detail!!.episodes.size)
        model.toggleDetailReserve()
        assertEquals("已上线剧即使在详情页点预约也不能新建本机记录", null, model.library.localReservation("9007"))
    }

    @Test
    fun `未登录时按预约编号精确解析正片ID并持久化复用`() {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        gateway.seasonAliasFrom = "9020000000000000001"
        gateway.seasonAliasTo = "9020000000000000002"
        gateway.releaseSeriesId = "9020000000000000002"
        val oldSeed = Series(id = "9020000000000000001", title = "预约测试剧", badge = "10万人预约")
        model.library.upsertLocalReservation(
            oldSeed,
            publishAt = System.currentTimeMillis() - 1_000L,
            reservationId = "9020000000000000001",
        )
        model.openDetail(oldSeed)
        waitUntil { model.state.value.detail.detail?.episodes?.isNotEmpty() == true }

        val state = model.state.value.detail
        assertEquals("9020000000000000002", state.series?.id)
        assertEquals(listOf("30001", "30002", "30003"), state.detail!!.episodes)
        assertTrue(state.online)
        assertTrue("解析时入口旧 ID 应作为预约编号参与精确匹配", gateway.releaseQueries.any { "9020000000000000001" in it })
        assertEquals("9020000000000000002", model.library.localReservation("9020000000000000001")?.resolvedSeriesId)

        // 第二次从预约列表/海报用旧剧卡进入：命中持久化映射，不再请求搜索接口。
        val queriesBefore = gateway.releaseQueries.size
        model.openDetail(oldSeed)
        waitUntil { !model.state.value.detail.loading }
        assertEquals("9020000000000000002", model.state.value.detail.series?.id)
        assertEquals("已有持久化映射时不应重复搜索", queriesBefore, gateway.releaseQueries.size)

        // 详情页此时是正片 ID：取消预约仍要能命中旧 ID 的本机记录。
        assertTrue(model.state.value.detail.reserved)
        model.toggleDetailReserve()
        assertEquals(null, model.library.localReservation("9020000000000000001"))
        assertFalse(model.state.value.detail.reserved)
    }

    @Test
    fun `预约编号对应多个正片ID冲突时不猜测也不写映射`() {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        gateway.seasonAliasFrom = "9022000000000000001"
        gateway.seasonAliasTo = "9022000000000000002"
        gateway.releaseConflict = true
        val oldSeed = Series(id = "9022000000000000001", title = "预约测试剧", badge = "10万人预约")
        model.library.upsertLocalReservation(oldSeed, publishAt = System.currentTimeMillis() - 1_000L)

        model.openDetail(oldSeed)
        waitUntil { !model.state.value.detail.loading && model.state.value.detail.detail != null }

        assertEquals("冲突时保持旧 ID，不猜", "9022000000000000001", model.state.value.detail.series?.id)
        assertEquals("", model.library.localReservation("9022000000000000001")?.resolvedSeriesId)
    }

    @Test
    fun `已上线预约在后台按预约编号解析并持久化映射`() {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        gateway.seasonAliasFrom = "9021000000000000001"
        gateway.seasonAliasTo = "9021000000000000002"
        gateway.releaseSeriesId = "9021000000000000002"
        val oldSeed = Series(id = "9021000000000000001", title = "预约测试剧", badge = "10万人预约")
        model.library.upsertLocalReservation(oldSeed, publishAt = System.currentTimeMillis() - 1_000L)

        model.refreshLibraryState()
        waitUntil { model.library.localReservation("9021000000000000001")?.resolvedSeriesId == "9021000000000000002" }
        assertTrue(gateway.releaseQueries.size >= 1)
    }

    @Test
    fun `加载空窗期误约的 publishAt 为零记录在确认上线后归入已上线`() {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        gateway.online = true
        val seed = Series(id = "9008", title = "误约已上线剧", badge = "10万人预约")
        // 模拟旧版本留下的误约：publishAt=0，因此落在「我的预约·未上线」。
        model.library.upsertLocalReservation(seed, publishAt = 0L)
        model.refreshLibraryState()
        assertFalse(model.state.value.library.reservations.first { it.series.id == "9008" }.online)

        model.openDetail(seed)
        waitUntil { !model.state.value.detail.loading && model.state.value.detail.detail != null }

        val healed = model.library.localReservation("9008")
        assertTrue("确认已上线后应补齐上线时间", (healed?.publishAt ?: 0L) > 0L)
        assertTrue("自愈后不应再弹预约已上线提醒", (healed?.notifiedAt ?: 0L) > 0L)
        assertTrue(model.state.value.library.reservations.first { it.series.id == "9008" }.online)
    }

    @Test
    fun `真正待上线剧详情就绪后仍可正常预约`() {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        gateway.online = false
        val seed = Series(id = "9009", title = "待上线剧", badge = "10万人预约")

        model.openDetail(seed)
        waitUntil { !model.state.value.detail.loading && model.state.value.detail.detail != null }
        assertTrue(model.state.value.detail.reservable)
        assertFalse(model.state.value.detail.online)

        model.toggleDetailReserve()
        waitUntil { model.library.localReservation("9009") != null }
        assertTrue(model.state.value.detail.reserved)
    }

    @Test
    fun `官方已上线预约行同时给出新series_id与旧item_id时点击入口直接得到正确ID`() {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        val oldSeed = Series(id = "9011-old", title = "预约测试剧", badge = "10万人预约")
        val cloudRow = com.hongguotv.core.CloudReservation(
            series = Series(id = "9011-real", title = "预约测试剧", badge = "75集"),
            online = true,
            publishAt = 0L,
            reservationId = "9011-old",
        )
        AppViewModel::class.java.getDeclaredField("cloudReservations")
            .apply { isAccessible = true }.set(model, listOf(cloudRow))
        val flow = AppViewModel::class.java.getDeclaredField("_state")
            .apply { isAccessible = true }.get(model) as MutableStateFlow<AppState>
        flow.value = flow.value.copy(account = flow.value.account.copy(syncEnabled = true))

        val canonical = AppViewModel::class.java.getDeclaredMethod("canonicalSeries", Series::class.java)
            .apply { isAccessible = true }.invoke(model, oldSeed) as Series

        assertEquals("9011-real", canonical.id)
        assertEquals("75集", canonical.badge)
    }
}
