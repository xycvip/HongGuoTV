package com.hongguotv.nativeapp.ui.data

import android.content.Context
import android.os.Looper
import com.hongguotv.core.ActorRankBoard
import com.hongguotv.core.ActorRankPage
import com.hongguotv.core.ActorWorksPage
import com.hongguotv.core.AccountCredentials
import com.hongguotv.core.CatalogPage
import com.hongguotv.core.CloudReservation
import com.hongguotv.core.CloudReservationPage
import com.hongguotv.core.ContentType
import com.hongguotv.core.DanmakuWindow
import com.hongguotv.core.Detail
import com.hongguotv.core.GuessFeedPage
import com.hongguotv.core.JsAccount
import com.hongguotv.core.JsAccountGateway
import com.hongguotv.core.JsContent
import com.hongguotv.core.JsContentGateway
import com.hongguotv.core.LocalReservations
import com.hongguotv.core.NewSeriesGender
import com.hongguotv.core.RankBoard
import com.hongguotv.core.RankKind
import com.hongguotv.core.RelatedWork
import com.hongguotv.core.SeasonEntry
import com.hongguotv.core.Series
import com.hongguotv.core.seriesTitlesMatch
import com.hongguotv.core.SyncMode
import com.hongguotv.core.TheaterCatalogPage
import com.hongguotv.core.TheaterFilterGroup
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import kotlinx.coroutines.flow.MutableStateFlow
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger

/** 预约剧集上线后，同一部剧再次进入详情必须刷新空分集旧详情；已有真实分集仍快速复用。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppViewModelDetailRefreshTest {

    private val app get() = RuntimeEnvironment.getApplication()
    private var vm: AppViewModel? = null
    private lateinit var gateway: FakeGateway
    private val previousGateway = JsContent.gateway
    private val previousAccountGateway = JsAccount.gateway

    /** 极简云端账号桩：只实现预约取消/回读，其余方法返回默认值。 */
    private class FakeAccount(
        val cloudRows: MutableList<CloudReservation> = mutableListOf(),
    ) : InvocationHandler {
        @Volatile var lastCancelItemId = ""
        @Volatile var failCancel = false
        @Volatile var nextCancelOk = true

        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? =
            when (method.name) {
                "reserve" -> {
                    val work = args!![1] as RelatedWork
                    if (work.upcoming) {
                        cloudRows += CloudReservation(
                            series = work.series, online = false, publishAt = 0L, reservationId = work.reservationId,
                        )
                    } else {
                        if (failCancel) throw java.io.IOException("取消失败")
                        if (nextCancelOk) {
                            lastCancelItemId = work.reservationId
                            cloudRows.removeAll { it.reservationId == work.reservationId }
                        }
                    }
                    Unit
                }
                "reservations" -> cloudRows.toList()
                "reservationsPage" -> CloudReservationPage(cloudRows.toList(), null, null)
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    java.lang.Void.TYPE -> Unit
                    else -> null
                }
            }

        fun install(): JsAccountGateway = Proxy.newProxyInstance(
            JsAccountGateway::class.java.classLoader,
            arrayOf(JsAccountGateway::class.java),
            this,
        ) as JsAccountGateway
    }

    private fun enableFakeCloudAccount(fake: FakeAccount, model: AppViewModel) {
        JsAccount.gateway = fake.install()
        app.getSharedPreferences("compose-account-v1", Context.MODE_PRIVATE)
            .edit().putString("credentials", AccountCredentials(cookie = "test-cookie").toJson()).commit()
        val flow = AppViewModel::class.java.getDeclaredField("_state")
            .apply { isAccessible = true }.get(model) as MutableStateFlow<AppState>
        flow.value = flow.value.copy(account = flow.value.account.copy(signedIn = true, syncEnabled = true))
        AppViewModel::class.java.getDeclaredField("cloudReservations")
            .apply { isAccessible = true }.set(model, fake.cloudRows.toList())
    }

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
        /** 官方原始搜索候选：未登录预约上线解析用，标题需与预约标题完全相等。 */
        @Volatile var candidates: List<Series> = emptyList()
        /** 非空时定向返回季签，用于多季标题匹配场景。 */
        @Volatile var seasonRows: List<SeasonEntry> = emptyList()
        @Volatile var seasonSourceId = ""
        /** 这些 ID 的详情返回可播分集；未列出的走 online 开关。 */
        @Volatile var playableIds: Set<String> = emptySet()
        /** 映射目标详情返回的分集；置空用于验证「无可播分集时映射失败」。 */
        @Volatile var mappedEpisodes: List<String> = listOf("30001", "30002", "30003")
        val candidateQueries = java.util.concurrent.CopyOnWriteArrayList<String>()
        val seasonQueries = java.util.concurrent.CopyOnWriteArrayList<String>()
        val detailCalls = AtomicInteger()
        @Volatile var detailGate: java.util.concurrent.CountDownLatch? = null
        /** 按 ID 覆盖 detail 返回的剧名，用于多季「详情给了旧季」场景。 */
        @Volatile var detailTitles: Map<String, String> = emptyMap()

        override fun searchCandidates(title: String): List<Series> {
            candidateQueries += title
            return candidates.filter { seriesTitlesMatch(it.title, title) }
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
                    episodes = mappedEpisodes,
                )
            }
            val title = detailTitles[id] ?: "预约测试剧"
            if (id in playableIds) {
                return Detail(
                    series = Series(id = id, title = title),
                    episodes = mappedEpisodes,
                )
            }
            return Detail(
                series = Series(id = id, title = title),
                episodes = if (online) listOf("10001", "10002", "10003") else emptyList(),
            )
        }

        override fun seasons(sourceId: String): List<SeasonEntry> {
            seasonQueries += sourceId
            if (seasonRows.isNotEmpty() && (seasonSourceId.isBlank() || sourceId == seasonSourceId)) {
                return seasonRows
            }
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
        app.getSharedPreferences("compose-account-v1", Context.MODE_PRIVATE)
            .edit().clear().commit()
        JsAccount.gateway = null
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
        JsAccount.gateway = previousAccountGateway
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
        // 季签标题与预约标题不一致、搜索也无候选：不能靠季列表猜最大在播季，保持入口旧 ID。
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
    fun `未登录时按季签标题精确解析正片ID并持久化复用`() {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        gateway.seasonAliasFrom = "9020000000000000001"
        gateway.seasonAliasTo = "9020000000000000002"
        gateway.aliasTitle = "预约测试剧"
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
        assertTrue("解析时应对入口预约 ID 请求季签", gateway.seasonQueries.contains("9020000000000000001"))
        assertTrue("多季唯一标题命中后无需再走搜索", gateway.candidateQueries.isEmpty())
        assertEquals("9020000000000000002", model.library.localReservation("9020000000000000001")?.resolvedSeriesId)

        // 第二次从预约列表/海报用旧剧卡进入：命中持久化映射，不再请求解析季签或搜索。
        // 只统计预约入口 ID 的季签请求（详情页自身对正片 ID 的季签补齐不算解析）。
        val seasonsBefore = gateway.seasonQueries.count { it == "9020000000000000001" }
        val queriesBefore = gateway.candidateQueries.size
        model.openDetail(oldSeed)
        waitUntil { !model.state.value.detail.loading }
        assertEquals("9020000000000000002", model.state.value.detail.series?.id)
        assertEquals(
            "已有持久化映射时不应重复解析季签",
            seasonsBefore,
            gateway.seasonQueries.count { it == "9020000000000000001" },
        )
        assertEquals("已有持久化映射时不应重复搜索", queriesBefore, gateway.candidateQueries.size)

        // 详情页此时是正片 ID：取消预约仍要能命中旧 ID 的本机记录。
        assertTrue(model.state.value.detail.reserved)
        model.toggleDetailReserve()
        assertEquals(null, model.library.localReservation("9020000000000000001"))
        assertFalse(model.state.value.detail.reserved)
    }

    @Test
    fun `同名多部候选时弹窗选择且不猜测也不写映射`() {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        gateway.seasonAliasFrom = "9022000000000000001"
        gateway.seasonAliasTo = "9022000000000000002"
        gateway.candidates = listOf(
            Series(id = "9022000000000000002", title = "预约测试剧", badge = "83集"),
            Series(id = "9022000000000000003", title = "预约测试剧", badge = "50集"),
        )
        gateway.playableIds = setOf("9022000000000000002", "9022000000000000003")
        val oldSeed = Series(id = "9022000000000000001", title = "预约测试剧", badge = "10万人预约")
        model.library.upsertLocalReservation(oldSeed, publishAt = System.currentTimeMillis() - 1_000L)

        model.openDetail(oldSeed)
        waitUntil { !model.state.value.detail.loading && model.state.value.detail.detail != null }

        val state = model.state.value.detail
        assertEquals("多候选时保持旧 ID，等用户选择", "9022000000000000001", state.series?.id)
        assertEquals("多候选必须给出选择弹窗数据", 2, state.reservationChoices.size)
        assertEquals("", model.library.localReservation("9022000000000000001")?.resolvedSeriesId)
    }

    @Test
    fun `已上线预约在后台按季签标题解析并持久化映射`() {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        gateway.seasonAliasFrom = "9021000000000000001"
        gateway.seasonAliasTo = "9021000000000000002"
        gateway.aliasTitle = "预约测试剧"
        val oldSeed = Series(id = "9021000000000000001", title = "预约测试剧", badge = "10万人预约")
        model.library.upsertLocalReservation(oldSeed, publishAt = System.currentTimeMillis() - 1_000L)

        model.refreshLibraryState()
        waitUntil { model.library.localReservation("9021000000000000001")?.resolvedSeriesId == "9021000000000000002" }
        assertTrue(gateway.seasonQueries.contains("9021000000000000001"))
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

    private fun waitMappingJobDone(model: AppViewModel) {
        val field = AppViewModel::class.java.getDeclaredField("reservationMappingJob")
            .apply { isAccessible = true }
        waitUntil { (field.get(model) as? kotlinx.coroutines.Job)?.isActive != true }
        idleMain()
    }

    /** 构造「旧预约 ID → 新正片 ID」已映射且云端取消成功的现场。 */
    private fun cancelMappedReservation(
        oldId: String = "9030000000000000001",
        newId: String = "9030000000000000002",
    ): FakeAccount {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        gateway.seasonAliasFrom = oldId
        gateway.seasonAliasTo = newId
        val oldSeed = Series(id = oldId, title = "预约测试剧", badge = "10万人预约")
        model.library.upsertLocalReservation(
            oldSeed,
            publishAt = System.currentTimeMillis() - 1_000L,
            reservationId = oldId,
        )
        // 模拟此前已解析并持久化的「旧预约 ID → 正片 ID」映射。
        assertTrue(model.library.updateLocalReservationResolvedSeries(oldId, newId, acknowledge = true))
        val fake = FakeAccount(mutableListOf(
            CloudReservation(
                series = Series(id = newId, title = "预约测试剧", badge = "75集"),
                online = true,
                publishAt = 0L,
                reservationId = oldId,
            ),
        ))
        enableFakeCloudAccount(fake, model)
        model.openDetail(oldSeed)
        waitUntil { model.state.value.detail.detail?.episodes?.isNotEmpty() == true }
        assertEquals(newId, model.library.localReservation(oldId)?.resolvedSeriesId)
        model.toggleDetailReserve()
        waitUntil { model.library.localReservation(oldId) == null }
        return fake
    }

    @Test
    fun `旧预约ID映射到新正片ID后云端取消会清除原始本机记录并写取消墓碑`() {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        val oldId = "9030000000000000001"
        val newId = "9030000000000000002"
        val otherId = "9039000000000000001"
        gateway.seasonAliasFrom = oldId
        gateway.seasonAliasTo = newId
        val oldSeed = Series(id = oldId, title = "预约测试剧", badge = "10万人预约")
        val otherSeed = Series(id = otherId, title = "另一部剧", badge = "10万人预约")
        model.library.upsertLocalReservation(
            oldSeed, publishAt = System.currentTimeMillis() - 1_000L, reservationId = oldId,
        )
        assertTrue(model.library.updateLocalReservationResolvedSeries(oldId, newId, acknowledge = true))
        model.library.upsertLocalReservation(
            otherSeed, publishAt = System.currentTimeMillis() - 1_000L, reservationId = otherId,
        )
        val fake = FakeAccount(mutableListOf(
            CloudReservation(series = Series(id = newId, title = "预约测试剧"), online = true, publishAt = 0L, reservationId = oldId),
            CloudReservation(series = otherSeed, online = false, publishAt = 0L, reservationId = otherId),
        ))
        enableFakeCloudAccount(fake, model)

        model.openDetail(oldSeed)
        waitUntil { model.state.value.detail.detail?.episodes?.isNotEmpty() == true }
        assertEquals(newId, model.state.value.detail.series?.id)
        assertEquals(newId, model.library.localReservation(oldId)?.resolvedSeriesId)

        model.toggleDetailReserve()
        waitUntil { model.library.localReservation(oldId) == null }

        assertEquals("云端取消必须使用官方预约记录 id", oldId, fake.lastCancelItemId)
        assertNull("正片 ID 下也不应残留本机预约", model.library.localReservation(newId))
        assertEquals("不得误删其他剧集的预约", otherId, model.library.localReservation(otherId)?.series?.id)
        val tombstone = model.library.localReservationRecords().firstOrNull { it.series.id == oldId }
        assertTrue("原始预约 ID 必须写取消墓碑", tombstone != null && !tombstone.active)
        assertTrue("云端取消成功须标记 cloudCanceled", tombstone?.cloudCanceled == true)
        assertEquals(oldId, tombstone?.reservationId)
        assertFalse(model.state.value.detail.reserved)
    }

    @Test
    fun `取消墓碑阻止局域网同步与云端刷新让旧预约重新出现`() {
        val oldId = "9030000000000000001"
        val newId = "9030000000000000002"
        val fake = cancelMappedReservation(oldId, newId)
        val model = vm!!
        val tombstone = model.library.localReservationRecords().first { it.series.id == oldId }
        assertFalse(tombstone.active)

        // 局域网对端仍持有取消前的旧活跃记录：LWW 合并后墓碑必须胜出。
        val peerOldActive = tombstone.copy(
            removedAt = 0L,
            reservedAt = tombstone.removedAt - 10_000L,
            updatedAt = tombstone.removedAt - 10_000L,
            resolvedSeriesId = "",
        )
        val merged = LocalReservations.merge(
            model.library.localReservationRecords(), listOf(peerOldActive), System.currentTimeMillis(),
        )
        assertFalse("局域网旧记录不得复活已取消预约", merged.first { it.series.id == oldId }.active)

        // 云端刷新带回旧快照：短时抑制窗口内必须过滤掉旧 ID 与正片 ID。
        fake.cloudRows += CloudReservation(
            series = Series(id = newId, title = "预约测试剧"), online = true, publishAt = 0L, reservationId = oldId,
        )
        AppViewModel::class.java.getDeclaredField("lastCloudReservationsAt")
            .apply { isAccessible = true }.set(model, 0L)
        model.loadCloudReservations(force = true)
        val jobField = AppViewModel::class.java.getDeclaredField("cloudReservationsJob")
            .apply { isAccessible = true }
        waitUntil { (jobField.get(model) as? kotlinx.coroutines.Job)?.isActive != true }
        val cloud = AppViewModel::class.java.getDeclaredField("cloudReservations")
            .apply { isAccessible = true }.get(model) as List<*>
        assertTrue("云端旧快照不得把已取消预约带回", cloud.isEmpty())
        assertTrue(model.state.value.library.reservations.none { it.series.id == oldId || it.series.id == newId })

        // 重新进入详情页仍应显示未预约。
        model.openDetail(Series(id = oldId, title = "预约测试剧", badge = "10万人预约"))
        waitUntil { !model.state.value.detail.loading }
        assertFalse(model.state.value.detail.reserved)
    }

    @Test
    fun `重新预约同一部剧后旧取消墓碑不会误删新预约`() {
        val oldId = "9030000000000000001"
        val newId = "9030000000000000002"
        cancelMappedReservation(oldId, newId)
        val model = vm!!
        val oldTombstone = model.library.localReservationRecords().first { it.series.id == oldId }
        assertFalse(oldTombstone.active)
        assertTrue(oldTombstone.cloudCanceled)

        val oldSeed = Series(id = oldId, title = "预约测试剧", badge = "10万人预约")
        model.reserveSeries(oldSeed, oldId)
        waitUntil { model.library.localReservation(oldId)?.active == true }

        val fresh = model.library.localReservation(oldId)!!
        assertTrue(fresh.active)
        assertFalse("重新预约后不应残留云端已取消标记", fresh.cloudCanceled)
        assertTrue("重新预约时刻必须晚于取消墓碑", fresh.reservedAt > oldTombstone.removedAt)

        // 局域网旧墓碑与新活跃记录合并：新预约胜出。
        val merged = LocalReservations.merge(listOf(fresh), listOf(oldTombstone), System.currentTimeMillis())
        assertTrue("旧墓碑不得压掉重新预约", merged.single().active)

        // 双向同步计划不得用旧墓碑再次取消云端新预约。
        val fake = Proxy.getInvocationHandler(JsAccount.gateway!!) as FakeAccount
        val plan = LocalReservations.plan(
            SyncMode.MERGE, model.library.localReservationRecords(), fake.cloudRows, System.currentTimeMillis(),
        )
        assertTrue("旧墓碑不得触发云端误取消", plan.cancelCloud.isEmpty())
        assertTrue(plan.removeLocal.isEmpty())
    }

    @Test
    fun `唯一匹配但没有可播放分集时即时映射与后台映射均失败并保留原入口ID`() {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        val oldId = "9031000000000000001"
        val newId = "9031000000000000002"
        gateway.seasonAliasFrom = oldId
        gateway.seasonAliasTo = newId
        gateway.aliasTitle = "预约测试剧"
        gateway.mappedEpisodes = emptyList()
        val oldSeed = Series(id = oldId, title = "预约测试剧", badge = "10万人预约")
        model.library.upsertLocalReservation(oldSeed, publishAt = System.currentTimeMillis() - 1_000L)

        // 即时映射：唯一命中但目标无分集 → 保留旧入口 ID，不写映射。
        model.openDetail(oldSeed)
        waitUntil { !model.state.value.detail.loading && model.state.value.detail.detail != null }
        assertEquals(oldId, model.state.value.detail.series?.id)
        assertTrue(model.state.value.detail.reservationChoices.isEmpty())
        assertEquals("", model.library.localReservation(oldId)?.resolvedSeriesId)

        // 后台映射：同一标准，同样拒绝写映射。
        val queriesBefore = gateway.seasonQueries.size
        model.refreshLibraryState()
        idleMain()
        waitUntil { gateway.seasonQueries.size > queriesBefore }
        waitMappingJobDone(model)
        assertEquals("", model.library.localReservation(oldId)?.resolvedSeriesId)
        assertTrue(gateway.seasonQueries.all { it == oldId })
    }

    @Test
    fun `多个候选正片时即时弹窗选择且即时与后台均不错误落盘`() {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        val oldId = "9032000000000000001"
        val newId = "9032000000000000002"
        val otherId = "9032000000000000003"
        gateway.seasonAliasFrom = oldId
        gateway.seasonAliasTo = newId
        gateway.candidates = listOf(
            Series(id = newId, title = "预约测试剧", badge = "79集"),
            Series(id = otherId, title = "预约测试剧", badge = "511集"),
        )
        gateway.playableIds = setOf(newId, otherId)
        val oldSeed = Series(id = oldId, title = "预约测试剧", badge = "10万人预约")
        model.library.upsertLocalReservation(oldSeed, publishAt = System.currentTimeMillis() - 1_000L)

        model.openDetail(oldSeed)
        waitUntil { !model.state.value.detail.loading && model.state.value.detail.detail != null }
        assertEquals(oldId, model.state.value.detail.series?.id)
        assertEquals(2, model.state.value.detail.reservationChoices.size)
        assertEquals("", model.library.localReservation(oldId)?.resolvedSeriesId)

        val queriesBefore = gateway.candidateQueries.size
        model.refreshLibraryState()
        idleMain()
        waitMappingJobDone(model)
        assertEquals("多候选结果已缓存，后台不得重复请求搜索", queriesBefore, gateway.candidateQueries.size)
        assertEquals("", model.library.localReservation(oldId)?.resolvedSeriesId)

        // 同一会话再次进入同一入口：直接复用缓存候选，不重复请求。
        model.openDetail(oldSeed)
        waitUntil { model.state.value.detail.reservationChoices.size == 2 }
        assertEquals(queriesBefore, gateway.candidateQueries.size)
    }

    @Test
    fun `未登录单剧搜索唯一命中直接进入但不持久化映射`() {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        val oldId = "9038000000000000001"
        val newId = "9038000000000000002"
        gateway.candidates = listOf(Series(id = newId, title = "预约测试剧", badge = "75集"))
        gateway.playableIds = setOf(newId)
        val oldSeed = Series(id = oldId, title = "预约测试剧", badge = "10万人预约")
        model.library.upsertLocalReservation(oldSeed, publishAt = System.currentTimeMillis() - 1_000L)

        model.openDetail(oldSeed)
        waitUntil {
            model.state.value.detail.series?.id == newId &&
                model.state.value.detail.detail?.episodes?.isNotEmpty() == true
        }
        assertTrue(model.state.value.detail.reservationChoices.isEmpty())
        assertEquals("搜索唯一命中不后台自动落盘，避免同名旧剧被持久化", "", model.library.localReservation(oldId)?.resolvedSeriesId)

        // 同一进程内已记住会话别名，再次从旧入口进入不再重复搜索。
        val queriesBefore = gateway.candidateQueries.size
        model.openDetail(oldSeed)
        waitUntil { !model.state.value.detail.loading && model.state.value.detail.detail != null }
        assertEquals(newId, model.state.value.detail.series?.id)
        assertEquals(queriesBefore, gateway.candidateQueries.size)

        // 后台映射同样不得把搜索唯一命中落盘。
        model.refreshLibraryState()
        idleMain()
        waitMappingJobDone(model)
        assertEquals("", model.library.localReservation(oldId)?.resolvedSeriesId)
    }

    @Test
    fun `季签命中但全部不可播时不回落全局搜索`() {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        val oldId = "9039000000000000001"
        val seasonId = "9039000000000000002"
        val searchId = "9039000000000000003"
        gateway.seasonSourceId = oldId
        gateway.seasonRows = listOf(
            SeasonEntry(series = Series(id = seasonId, title = "预约测试剧", badge = "79集"), number = 1),
        )
        // 搜索存在同名可播旧剧，但季签已命中同 IP 系列且不可播，不得脱离系列约束去搜旧剧。
        gateway.candidates = listOf(Series(id = searchId, title = "预约测试剧", badge = "19集"))
        gateway.playableIds = setOf(searchId)
        val oldSeed = Series(id = oldId, title = "预约测试剧", badge = "10万人预约")
        model.library.upsertLocalReservation(oldSeed, publishAt = System.currentTimeMillis() - 1_000L)

        model.openDetail(oldSeed)
        waitUntil { !model.state.value.detail.loading && model.state.value.detail.detail != null }

        assertEquals(oldId, model.state.value.detail.series?.id)
        assertTrue(model.state.value.detail.reservationChoices.isEmpty())
        assertTrue("季签命中后不得回落全局搜索", gateway.candidateQueries.isEmpty())
        assertEquals("", model.library.localReservation(oldId)?.resolvedSeriesId)
    }

    @Test
    fun `已确认的有效映射不会被后续失败查询覆盖`() {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        val oldId = "9033000000000000001"
        val validId = "9033000000000000002"
        // 季签唯一标题命中：可信来源，解析后持久化为已确认映射。
        gateway.seasonSourceId = oldId
        gateway.seasonRows = listOf(
            SeasonEntry(series = Series(id = validId, title = "预约测试剧", badge = "75集"), number = 1),
        )
        gateway.playableIds = setOf(validId)
        val oldSeed = Series(id = oldId, title = "预约测试剧", badge = "10万人预约")
        model.library.upsertLocalReservation(oldSeed, publishAt = System.currentTimeMillis() - 1_000L)

        model.openDetail(oldSeed)
        waitUntil { model.library.localReservation(oldId)?.resolvedSeriesId == validId }
        // 只统计预约解析请求（入口 ID 的季签 + 搜索）；详情页自身的季签补充不算解析。
        fun resolveQueries() = gateway.seasonQueries.count { it == oldId } + gateway.candidateQueries.size
        val queryCount = resolveQueries()

        // 后续目标详情无分集且搜索给出另一个候选：均不得覆盖已确认映射或重复查询。
        gateway.mappedEpisodes = emptyList()
        gateway.candidates = listOf(Series(id = "9033000000000000009", title = "预约测试剧"))
        model.openDetail(oldSeed)
        waitUntil { !model.state.value.detail.loading }
        assertEquals(validId, model.library.localReservation(oldId)?.resolvedSeriesId)
        assertEquals("已确认映射不应重复解析", queryCount, resolveQueries())

        model.refreshLibraryState()
        idleMain()
        assertEquals("后台不得覆盖已确认映射", queryCount, resolveQueries())
        assertEquals(validId, model.library.localReservation(oldId)?.resolvedSeriesId)
    }

    @Test
    fun `未上线预约即使存在同名搜索候选也不触发解析`() {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        val oldId = "9034000000000000001"
        val newId = "9034000000000000002"
        gateway.candidates = listOf(Series(id = newId, title = "预约测试剧", badge = "75集"))
        gateway.playableIds = setOf(newId)
        val oldSeed = Series(id = oldId, title = "预约测试剧", badge = "10万人预约")
        model.library.upsertLocalReservation(oldSeed, publishAt = System.currentTimeMillis() + 3_600_000L)

        model.openDetail(oldSeed)
        waitUntil { !model.state.value.detail.loading && model.state.value.detail.detail != null }

        assertEquals(oldId, model.state.value.detail.series?.id)
        assertTrue(model.state.value.detail.reservationChoices.isEmpty())
        // 详情页自身会正常拉季签用于展示；这里只验证未上线预约不会进入候选解析链路。
        assertTrue("未上线不得请求搜索，避免同名旧剧被误配", gateway.candidateQueries.isEmpty())
        assertEquals("", model.library.localReservation(oldId)?.resolvedSeriesId)
    }

    @Test
    fun `季签返回多部同名可播季时也弹窗选择而不落盘`() {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        val oldId = "9035000000000000001"
        val firstId = "9035000000000000002"
        val secondId = "9035000000000000003"
        gateway.seasonSourceId = oldId
        gateway.seasonRows = listOf(
            SeasonEntry(series = Series(id = firstId, title = "预约测试剧", badge = "79集"), number = 1),
            SeasonEntry(series = Series(id = secondId, title = "预约测试剧", badge = "511集"), number = 2),
        )
        gateway.playableIds = setOf(firstId, secondId)
        val oldSeed = Series(id = oldId, title = "预约测试剧", badge = "10万人预约")
        model.library.upsertLocalReservation(oldSeed, publishAt = System.currentTimeMillis() - 1_000L)

        model.openDetail(oldSeed)
        waitUntil { !model.state.value.detail.loading && model.state.value.detail.detail != null }

        assertEquals(oldId, model.state.value.detail.series?.id)
        assertEquals(2, model.state.value.detail.reservationChoices.size)
        assertTrue("季签已给出候选时无需再搜索", gateway.candidateQueries.isEmpty())
        assertEquals("", model.library.localReservation(oldId)?.resolvedSeriesId)
    }

    @Test
    fun `同名多候选选择后持久化映射并切到所选正片详情`() {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        val oldId = "9036000000000000001"
        val firstId = "9036000000000000002"
        val secondId = "9036000000000000003"
        gateway.candidates = listOf(
            Series(id = firstId, title = "预约测试剧", badge = "83集"),
            Series(id = secondId, title = "预约测试剧", badge = "50集"),
        )
        gateway.playableIds = setOf(firstId, secondId)
        val oldSeed = Series(id = oldId, title = "预约测试剧", badge = "10万人预约")
        model.library.upsertLocalReservation(oldSeed, publishAt = System.currentTimeMillis() - 1_000L)

        model.openDetail(oldSeed)
        waitUntil { model.state.value.detail.reservationChoices.size == 2 }
        val chosen = model.state.value.detail.reservationChoices.last()
        assertEquals(secondId, chosen.id)

        model.chooseReservationCandidate(chosen)
        waitUntil {
            model.state.value.detail.series?.id == chosen.id &&
                model.state.value.detail.detail?.episodes?.isNotEmpty() == true
        }
        assertTrue(model.state.value.detail.reservationChoices.isEmpty())
        assertEquals(chosen.id, model.library.localReservation(oldId)?.resolvedSeriesId)

        // 再次从旧预约入口进入：命中持久化映射，不再查询候选。
        val queriesBefore = gateway.candidateQueries.size
        model.openDetail(oldSeed)
        waitUntil { !model.state.value.detail.loading && model.state.value.detail.detail != null }
        assertEquals(chosen.id, model.state.value.detail.series?.id)
        assertEquals("已选择并落盘后不应再查询搜索", queriesBefore, gateway.candidateQueries.size)
    }

    @Test
    fun `关闭同名多候选弹窗保持入口ID且不写映射`() {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        val oldId = "9037000000000000001"
        val firstId = "9037000000000000002"
        val secondId = "9037000000000000003"
        gateway.candidates = listOf(
            Series(id = firstId, title = "预约测试剧", badge = "83集"),
            Series(id = secondId, title = "预约测试剧", badge = "50集"),
        )
        gateway.playableIds = setOf(firstId, secondId)
        val oldSeed = Series(id = oldId, title = "预约测试剧", badge = "10万人预约")
        model.library.upsertLocalReservation(oldSeed, publishAt = System.currentTimeMillis() - 1_000L)

        model.openDetail(oldSeed)
        waitUntil { model.state.value.detail.reservationChoices.size == 2 }

        model.dismissReservationChoices()
        assertTrue(model.state.value.detail.reservationChoices.isEmpty())
        assertEquals(oldId, model.state.value.detail.series?.id)
        assertEquals("", model.library.localReservation(oldId)?.resolvedSeriesId)
    }

    @Test
    fun `旧映射指向无分集旧ID时点击入口自愈到季签可播正片`() {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        val oldId = "9040000000000000001"
        val staleId = "9040000000000000002"
        val newId = "9040000000000000003"
        gateway.seasonSourceId = oldId
        gateway.seasonRows = listOf(
            SeasonEntry(series = Series(id = newId, title = "预约测试剧 第二季", badge = "80集"), number = 2),
        )
        gateway.playableIds = setOf(newId)
        val oldSeed = Series(id = oldId, title = "预约测试剧第二季", badge = "10万人预约")
        model.library.upsertLocalReservation(oldSeed, publishAt = System.currentTimeMillis() - 1_000L)
        model.library.updateLocalReservationResolvedSeries(oldId, staleId)

        model.openDetail(oldSeed)
        waitUntil {
            model.state.value.detail.series?.id == newId &&
                model.state.value.detail.detail?.episodes?.isNotEmpty() == true
        }
        assertEquals("过期旧映射应被新的可播正片替换", newId, model.library.localReservation(oldId)?.resolvedSeriesId)
        assertTrue(model.state.value.detail.reservationChoices.isEmpty())
    }

    @Test
    fun `多季季签标题被改写时按季号匹配到对应可播季`() {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        val oldId = "9041000000000000001"
        val season1Id = "9041000000000000002"
        val season12Id = "9041000000000000003"
        gateway.seasonSourceId = oldId
        gateway.seasonRows = listOf(
            SeasonEntry(series = Series(id = season1Id, title = "万妖测试剧第一季", badge = "60集"), number = 1),
            SeasonEntry(series = Series(id = season12Id, title = "万妖测试剧之第十二篇", badge = "90集"), number = 12),
        )
        gateway.playableIds = setOf(season1Id, season12Id)
        val oldSeed = Series(id = oldId, title = "万妖测试剧第十二季", badge = "10万人预约")
        model.library.upsertLocalReservation(oldSeed, publishAt = System.currentTimeMillis() - 1_000L)

        model.openDetail(oldSeed)
        waitUntil {
            model.state.value.detail.series?.id == season12Id &&
                model.state.value.detail.detail?.episodes?.isNotEmpty() == true
        }
        assertTrue("季号命中后不再走全局搜索", gateway.candidateQueries.isEmpty())
        assertEquals(season12Id, model.library.localReservation(oldId)?.resolvedSeriesId)
    }

    @Test
    fun `详情已返回旧季分集时按预约季号切到当前季`() {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        val oldId = "9042000000000000001"
        val newId = "9042000000000000002"
        gateway.playableIds = setOf(oldId, newId)
        gateway.detailTitles = mapOf(
            oldId to "多季测试剧第一季",
            newId to "多季测试剧第二季",
        )
        gateway.seasonSourceId = oldId
        gateway.seasonRows = listOf(
            SeasonEntry(series = Series(id = newId, title = "多季测试剧第二季", badge = "88集"), number = 2),
        )
        val oldSeed = Series(id = oldId, title = "多季测试剧第二季", badge = "10万人预约")
        model.library.upsertLocalReservation(oldSeed, publishAt = System.currentTimeMillis() - 1_000L)

        model.openDetail(oldSeed)
        waitUntil {
            model.state.value.detail.series?.id == newId &&
                model.state.value.detail.detail?.episodes?.isNotEmpty() == true
        }
        assertEquals(newId, model.library.localReservation(oldId)?.resolvedSeriesId)
    }

    @Test
    fun `单剧搜索按归一化标题命中候选`() {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        val oldId = "9043000000000000001"
        val newId = "9043000000000000002"
        gateway.candidates = listOf(Series(id = newId, title = "预约测试剧 第1季", badge = "75集"))
        gateway.playableIds = setOf(newId)
        val oldSeed = Series(id = oldId, title = "预约测试剧：第一季", badge = "10万人预约")
        model.library.upsertLocalReservation(oldSeed, publishAt = System.currentTimeMillis() - 1_000L)

        model.openDetail(oldSeed)
        waitUntil {
            model.state.value.detail.series?.id == newId &&
                model.state.value.detail.detail?.episodes?.isNotEmpty() == true
        }
        assertEquals("搜索唯一命中不后台自动落盘", "", model.library.localReservation(oldId)?.resolvedSeriesId)
    }

    @Test
    fun `旧记录标题缺季号时用预约记录季号匹配对应季`() {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        val oldId = "9044000000000000001"
        val season1Id = "9044000000000000002"
        val season12Id = "9044000000000000003"
        gateway.seasonSourceId = oldId
        gateway.seasonRows = listOf(
            SeasonEntry(series = Series(id = season1Id, title = "万妖测试剧前传", badge = "60集"), number = 1),
            SeasonEntry(series = Series(id = season12Id, title = "万妖测试剧之第十二篇", badge = "90集"), number = 12),
        )
        gateway.playableIds = setOf(season1Id, season12Id)
        val oldSeed = Series(id = oldId, title = "万妖测试剧", badge = "10万人预约")
        model.library.upsertLocalReservation(
            oldSeed,
            publishAt = System.currentTimeMillis() - 1_000L,
            season = "第12季",
        )

        model.openDetail(oldSeed)
        waitUntil {
            model.state.value.detail.series?.id == season12Id &&
                model.state.value.detail.detail?.episodes?.isNotEmpty() == true
        }
        assertEquals(season12Id, model.library.localReservation(oldId)?.resolvedSeriesId)
    }

    @Test
    fun `旧预约缺少上线时间时点击已上线海报仍能解析并自愈`() {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        val oldId = "9045000000000000001"
        val newId = "9045000000000000002"
        gateway.seasonSourceId = oldId
        gateway.seasonRows = listOf(
            SeasonEntry(series = Series(id = newId, title = "预约测试剧第二季", badge = "80集"), number = 2),
        )
        gateway.playableIds = setOf(newId)
        val oldSeed = Series(id = oldId, title = "预约测试剧第二季", badge = "10万人预约")
        // 旧版本留下的记录没有 publishAt：未登录态下点击已上线海报也应解析到正片。
        model.library.upsertLocalReservation(oldSeed)

        model.openDetail(oldSeed)
        waitUntil {
            model.state.value.detail.series?.id == newId &&
                model.state.value.detail.detail?.episodes?.isNotEmpty() == true
        }
        val row = model.library.localReservation(oldId)
        assertEquals(newId, row?.resolvedSeriesId)
        assertTrue("解析到可播正片后应补齐上线时间并归入已上线", (row?.publishAt ?: 0L) > 0L)
    }

    @Test
    fun `旧映射指向旧季但预约季号不同时按季号切到当前季`() {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        val oldId = "9046000000000000001"
        val season1Id = "9046000000000000002"
        val season2Id = "9046000000000000003"
        gateway.playableIds = setOf(season1Id, season2Id)
        gateway.detailTitles = mapOf(
            season1Id to "多季测试剧第一季",
            season2Id to "多季测试剧第二季",
        )
        gateway.seasonSourceId = oldId
        gateway.seasonRows = listOf(
            SeasonEntry(series = Series(id = season2Id, title = "多季测试剧第二季", badge = "88集"), number = 2),
        )
        val oldSeed = Series(id = oldId, title = "多季测试剧第二季", badge = "10万人预约")
        model.library.upsertLocalReservation(oldSeed, publishAt = System.currentTimeMillis() - 1_000L)
        model.library.updateLocalReservationResolvedSeries(oldId, season1Id)

        model.openDetail(oldSeed)
        waitUntil {
            model.state.value.detail.series?.id == season2Id &&
                model.state.value.detail.detail?.episodes?.isNotEmpty() == true
        }
        assertEquals(season2Id, model.library.localReservation(oldId)?.resolvedSeriesId)
    }

    /** 线上未登录态真实抓取的 15 条旧预约 ID → 正片 ID 与官方 /plan/v 季签：publishAt=0 的旧预约须逐条解析出可播正片。 */
    @Test
    fun `线上真实十五部旧预约未登录点入均解析到可播正片`() {
        val model = vm!!
        waitUntil { model.library.isLoaded }
        data class RealCase(val oldId: String, val expectedId: String, val title: String, val seasons: List<SeasonEntry>)
        val cases = listOf(
            RealCase("7681243765461240856", "7693487608646618174", "我的同桌兰呦呦第二季", listOf(SeasonEntry(series = Series(id = "7680913960505183256", title = "我的同桌兰呦呦"), number = 1, upcoming = false), SeasonEntry(series = Series(id = "7693487608646618174", title = "我的同桌兰呦呦第二季"), number = 2, upcoming = false), SeasonEntry(series = Series(id = "7693541261625543704", title = "我的同桌兰呦呦第三季"), number = 3, upcoming = true))),
            RealCase("7686453719050767384", "7691978484985383960", "废物垫底皇子，反倒成为千古一帝第三季", listOf(SeasonEntry(series = Series(id = "7679411071647484953", title = "废物垫底皇子，反倒成为千古一帝"), number = 1, upcoming = false), SeasonEntry(series = Series(id = "7685973096800455705", title = "废物垫底皇子，反倒成为千古一帝第二季"), number = 2, upcoming = false), SeasonEntry(series = Series(id = "7691978484985383960", title = "废物垫底皇子，反倒成为千古一帝第三季"), number = 3, upcoming = false), SeasonEntry(series = Series(id = "7703879493273799742", title = "废物垫底皇子，反倒成为千古一帝第四季"), number = 4, upcoming = false), SeasonEntry(series = Series(id = "7708293931498228798", title = "废物垫底皇子，反倒成为千古一帝第五季"), number = 5, upcoming = false), SeasonEntry(series = Series(id = "7710230447271201816", title = "废物垫底皇子，反倒成为千古一帝第六季"), number = 6, upcoming = true))),
            RealCase("7678203906190494744", "7690854407365200958", "冤种兄妹绑错系统爆红了第四季", listOf(SeasonEntry(series = Series(id = "7660771772769258521", title = "冤种兄妹绑错系统爆红了"), number = 1, upcoming = false), SeasonEntry(series = Series(id = "7675343044727557144", title = "冤种兄妹绑错系统爆红了第二季"), number = 2, upcoming = false), SeasonEntry(series = Series(id = "7675755887553694745", title = "冤种兄妹绑错系统爆红了第三季"), number = 3, upcoming = false), SeasonEntry(series = Series(id = "7690854407365200958", title = "冤种兄妹绑错系统爆红了第四季"), number = 4, upcoming = false), SeasonEntry(series = Series(id = "7717259142183799833", title = "冤种兄妹绑错系统爆红了第五季"), number = 5, upcoming = false), SeasonEntry(series = Series(id = "7721025081685593112", title = "冤种兄妹绑错系统爆红了第六季"), number = 6, upcoming = false))),
            RealCase("7681677122405944344", "7690163276214176792", "万妖图录传第十三季", listOf(SeasonEntry(series = Series(id = "7621200213801176126", title = "万妖图录传第一季"), number = 1, upcoming = false), SeasonEntry(series = Series(id = "7628202881140657177", title = "万妖图录传第二季"), number = 2, upcoming = false), SeasonEntry(series = Series(id = "7633436713011907608", title = "万妖图录传第三季"), number = 3, upcoming = false), SeasonEntry(series = Series(id = "7637517119122312254", title = "万妖图录传第四季"), number = 4, upcoming = false), SeasonEntry(series = Series(id = "7642602521285889048", title = "万妖图录传第五季"), number = 5, upcoming = false), SeasonEntry(series = Series(id = "7645616042022014014", title = "万妖图录传第六季"), number = 6, upcoming = false), SeasonEntry(series = Series(id = "7651944586545220633", title = "万妖图录传第七季"), number = 7, upcoming = false), SeasonEntry(series = Series(id = "7660437812851788862", title = "万妖图录传第八季"), number = 8, upcoming = false), SeasonEntry(series = Series(id = "7663319902001843225", title = "万妖图录传第九季"), number = 9, upcoming = false), SeasonEntry(series = Series(id = "7669384046295649342", title = "万妖图录传第十季"), number = 10, upcoming = false), SeasonEntry(series = Series(id = "7673810791547538494", title = "万妖图录传第十一季"), number = 11, upcoming = false), SeasonEntry(series = Series(id = "7681495327056071704", title = "万妖图录传第十二季"), number = 12, upcoming = false), SeasonEntry(series = Series(id = "7690163276214176792", title = "万妖图录传第十三季"), number = 13, upcoming = false), SeasonEntry(series = Series(id = "7702763145030290457", title = "万妖图录传第十四季"), number = 14, upcoming = false), SeasonEntry(series = Series(id = "7711774188112972825", title = "万妖图录传第十五季"), number = 15, upcoming = false), SeasonEntry(series = Series(id = "7719756167643155480", title = "万妖图录传第十六季"), number = 16, upcoming = false), SeasonEntry(series = Series(id = "7720663010221493272", title = "万妖图录传第十七季"), number = 17, upcoming = true), SeasonEntry(series = Series(id = "7712754013699066904", title = "万妖图录传之云州异客"), number = 18, upcoming = false))),
            RealCase("7682244170513124376", "7688372772879223870", "谁让这个文盲修仙的第四季", listOf(SeasonEntry(series = Series(id = "7668904735717477400", title = "谁让这个文盲修仙的"), number = 1, upcoming = false), SeasonEntry(series = Series(id = "7674514303201840152", title = "谁让这个文盲修仙的第二季"), number = 2, upcoming = false), SeasonEntry(series = Series(id = "7681212396911741976", title = "谁让这个文盲修仙的第三季"), number = 3, upcoming = false), SeasonEntry(series = Series(id = "7688372772879223870", title = "谁让这个文盲修仙的第四季"), number = 4, upcoming = false), SeasonEntry(series = Series(id = "7696095984266251326", title = "谁让这个文盲修仙的第五季"), number = 5, upcoming = false), SeasonEntry(series = Series(id = "7703473850738035737", title = "谁让这个文盲修仙的第六季"), number = 6, upcoming = false), SeasonEntry(series = Series(id = "7709114780467858456", title = "谁让这个文盲修仙的第七季"), number = 7, upcoming = false), SeasonEntry(series = Series(id = "7717982127119141950", title = "谁让这个文盲修仙的第八季"), number = 8, upcoming = false), SeasonEntry(series = Series(id = "7723621462992489497", title = "谁让这个文盲修仙的第九季"), number = 9, upcoming = false), SeasonEntry(series = Series(id = "7725121397105626137", title = "谁让这个文盲修仙的第十季"), number = 10, upcoming = true))),
            RealCase("7673878124165073944", "7681495327056071704", "万妖图录传第十二季", listOf(SeasonEntry(series = Series(id = "7621200213801176126", title = "万妖图录传第一季"), number = 1, upcoming = false), SeasonEntry(series = Series(id = "7628202881140657177", title = "万妖图录传第二季"), number = 2, upcoming = false), SeasonEntry(series = Series(id = "7633436713011907608", title = "万妖图录传第三季"), number = 3, upcoming = false), SeasonEntry(series = Series(id = "7637517119122312254", title = "万妖图录传第四季"), number = 4, upcoming = false), SeasonEntry(series = Series(id = "7642602521285889048", title = "万妖图录传第五季"), number = 5, upcoming = false), SeasonEntry(series = Series(id = "7645616042022014014", title = "万妖图录传第六季"), number = 6, upcoming = false), SeasonEntry(series = Series(id = "7651944586545220633", title = "万妖图录传第七季"), number = 7, upcoming = false), SeasonEntry(series = Series(id = "7660437812851788862", title = "万妖图录传第八季"), number = 8, upcoming = false), SeasonEntry(series = Series(id = "7663319902001843225", title = "万妖图录传第九季"), number = 9, upcoming = false), SeasonEntry(series = Series(id = "7669384046295649342", title = "万妖图录传第十季"), number = 10, upcoming = false), SeasonEntry(series = Series(id = "7673810791547538494", title = "万妖图录传第十一季"), number = 11, upcoming = false), SeasonEntry(series = Series(id = "7681495327056071704", title = "万妖图录传第十二季"), number = 12, upcoming = false), SeasonEntry(series = Series(id = "7690163276214176792", title = "万妖图录传第十三季"), number = 13, upcoming = false), SeasonEntry(series = Series(id = "7702763145030290457", title = "万妖图录传第十四季"), number = 14, upcoming = false), SeasonEntry(series = Series(id = "7711774188112972825", title = "万妖图录传第十五季"), number = 15, upcoming = false), SeasonEntry(series = Series(id = "7719756167643155480", title = "万妖图录传第十六季"), number = 16, upcoming = false), SeasonEntry(series = Series(id = "7720663010221493272", title = "万妖图录传第十七季"), number = 17, upcoming = true), SeasonEntry(series = Series(id = "7712754013699066904", title = "万妖图录传之云州异客"), number = 18, upcoming = false))),
            RealCase("7671300687975697432", "7673810791547538494", "万妖图录传第十一季", listOf(SeasonEntry(series = Series(id = "7621200213801176126", title = "万妖图录传第一季"), number = 1, upcoming = false), SeasonEntry(series = Series(id = "7628202881140657177", title = "万妖图录传第二季"), number = 2, upcoming = false), SeasonEntry(series = Series(id = "7633436713011907608", title = "万妖图录传第三季"), number = 3, upcoming = false), SeasonEntry(series = Series(id = "7637517119122312254", title = "万妖图录传第四季"), number = 4, upcoming = false), SeasonEntry(series = Series(id = "7642602521285889048", title = "万妖图录传第五季"), number = 5, upcoming = false), SeasonEntry(series = Series(id = "7645616042022014014", title = "万妖图录传第六季"), number = 6, upcoming = false), SeasonEntry(series = Series(id = "7651944586545220633", title = "万妖图录传第七季"), number = 7, upcoming = false), SeasonEntry(series = Series(id = "7660437812851788862", title = "万妖图录传第八季"), number = 8, upcoming = false), SeasonEntry(series = Series(id = "7663319902001843225", title = "万妖图录传第九季"), number = 9, upcoming = false), SeasonEntry(series = Series(id = "7669384046295649342", title = "万妖图录传第十季"), number = 10, upcoming = false), SeasonEntry(series = Series(id = "7673810791547538494", title = "万妖图录传第十一季"), number = 11, upcoming = false), SeasonEntry(series = Series(id = "7681495327056071704", title = "万妖图录传第十二季"), number = 12, upcoming = false), SeasonEntry(series = Series(id = "7690163276214176792", title = "万妖图录传第十三季"), number = 13, upcoming = false), SeasonEntry(series = Series(id = "7702763145030290457", title = "万妖图录传第十四季"), number = 14, upcoming = false), SeasonEntry(series = Series(id = "7711774188112972825", title = "万妖图录传第十五季"), number = 15, upcoming = false), SeasonEntry(series = Series(id = "7719756167643155480", title = "万妖图录传第十六季"), number = 16, upcoming = false), SeasonEntry(series = Series(id = "7720663010221493272", title = "万妖图录传第十七季"), number = 17, upcoming = true), SeasonEntry(series = Series(id = "7712754013699066904", title = "万妖图录传之云州异客"), number = 18, upcoming = false))),
            RealCase("7664080249713331224", "7669384046295649342", "万妖图录传第十季", listOf(SeasonEntry(series = Series(id = "7621200213801176126", title = "万妖图录传第一季"), number = 1, upcoming = false), SeasonEntry(series = Series(id = "7628202881140657177", title = "万妖图录传第二季"), number = 2, upcoming = false), SeasonEntry(series = Series(id = "7633436713011907608", title = "万妖图录传第三季"), number = 3, upcoming = false), SeasonEntry(series = Series(id = "7637517119122312254", title = "万妖图录传第四季"), number = 4, upcoming = false), SeasonEntry(series = Series(id = "7642602521285889048", title = "万妖图录传第五季"), number = 5, upcoming = false), SeasonEntry(series = Series(id = "7645616042022014014", title = "万妖图录传第六季"), number = 6, upcoming = false), SeasonEntry(series = Series(id = "7651944586545220633", title = "万妖图录传第七季"), number = 7, upcoming = false), SeasonEntry(series = Series(id = "7660437812851788862", title = "万妖图录传第八季"), number = 8, upcoming = false), SeasonEntry(series = Series(id = "7663319902001843225", title = "万妖图录传第九季"), number = 9, upcoming = false), SeasonEntry(series = Series(id = "7669384046295649342", title = "万妖图录传第十季"), number = 10, upcoming = false), SeasonEntry(series = Series(id = "7673810791547538494", title = "万妖图录传第十一季"), number = 11, upcoming = false), SeasonEntry(series = Series(id = "7681495327056071704", title = "万妖图录传第十二季"), number = 12, upcoming = false), SeasonEntry(series = Series(id = "7690163276214176792", title = "万妖图录传第十三季"), number = 13, upcoming = false), SeasonEntry(series = Series(id = "7702763145030290457", title = "万妖图录传第十四季"), number = 14, upcoming = false), SeasonEntry(series = Series(id = "7711774188112972825", title = "万妖图录传第十五季"), number = 15, upcoming = false), SeasonEntry(series = Series(id = "7719756167643155480", title = "万妖图录传第十六季"), number = 16, upcoming = false), SeasonEntry(series = Series(id = "7720663010221493272", title = "万妖图录传第十七季"), number = 17, upcoming = true), SeasonEntry(series = Series(id = "7712754013699066904", title = "万妖图录传之云州异客"), number = 18, upcoming = false))),
            RealCase("7656264613352180760", "7665257305725750297", "聚宝仙盆之杂灵根才是真BOSS第七季", listOf(SeasonEntry(series = Series(id = "7615465407347952664", title = "聚宝仙盆之杂灵根才是真BOSS"), number = 1, upcoming = false), SeasonEntry(series = Series(id = "7629943873896188990", title = "聚宝仙盆之杂灵根才是真BOSS第二季"), number = 2, upcoming = false), SeasonEntry(series = Series(id = "7637096540321893400", title = "聚宝仙盆之杂灵根才是真BOSS第三季"), number = 3, upcoming = false), SeasonEntry(series = Series(id = "7642925668568665150", title = "聚宝仙盆之杂灵根才是真BOSS第四季"), number = 4, upcoming = false), SeasonEntry(series = Series(id = "7653639205888724030", title = "聚宝仙盆之杂灵根才是真BOSS第五季"), number = 5, upcoming = false), SeasonEntry(series = Series(id = "7654979763613731864", title = "聚宝仙盆之杂灵根才是真BOSS第六季"), number = 6, upcoming = false), SeasonEntry(series = Series(id = "7665257305725750297", title = "聚宝仙盆之杂灵根才是真BOSS第七季"), number = 7, upcoming = false), SeasonEntry(series = Series(id = "7671115782083841048", title = "聚宝仙盆之杂灵根才是真BOSS第八季"), number = 8, upcoming = false), SeasonEntry(series = Series(id = "7673807696302197784", title = "聚宝仙盆之杂灵根才是真BOSS第九季"), number = 9, upcoming = false), SeasonEntry(series = Series(id = "7677914379060251673", title = "聚宝仙盆之杂灵根才是真BOSS第十季"), number = 10, upcoming = false), SeasonEntry(series = Series(id = "7681903520873729048", title = "聚宝仙盆之杂灵根才是真BOSS第十一季"), number = 11, upcoming = false), SeasonEntry(series = Series(id = "7686894628578020414", title = "聚宝仙盆之杂灵根才是真BOSS第十二季"), number = 12, upcoming = false), SeasonEntry(series = Series(id = "7691228619774905368", title = "聚宝仙盆之杂灵根才是真BOSS第十三季"), number = 13, upcoming = false), SeasonEntry(series = Series(id = "7696437705822981182", title = "聚宝仙盆之杂灵根才是真BOSS第十四季"), number = 14, upcoming = false), SeasonEntry(series = Series(id = "7701226234214108185", title = "聚宝仙盆之杂灵根才是真BOSS第十五季"), number = 15, upcoming = false), SeasonEntry(series = Series(id = "7705860541771697176", title = "聚宝仙盆之杂灵根才是真BOSS第十六季"), number = 16, upcoming = false), SeasonEntry(series = Series(id = "7711540611190377496", title = "聚宝仙盆之杂灵根才是真BOSS第十七季"), number = 17, upcoming = false), SeasonEntry(series = Series(id = "7717144511784176702", title = "聚宝仙盆之杂灵根才是真BOSS第十八季"), number = 18, upcoming = false), SeasonEntry(series = Series(id = "7718069843617909785", title = "聚宝仙盆之杂灵根才是真BOSS第十九季"), number = 19, upcoming = true), SeasonEntry(series = Series(id = "7719651985342876696", title = "聚宝仙盆之杂灵根才是真BOSS逆命归来"), number = 20, upcoming = false))),
            RealCase("7663766262853422105", "7663718826390867006", "纨绔郡主得宠日常：秦金枝第八季", listOf(SeasonEntry(series = Series(id = "7651196234929015870", title = "纨绔郡主得宠日常：秦金枝"), number = 1, upcoming = false), SeasonEntry(series = Series(id = "7652290944703679550", title = "纨绔郡主得宠日常：秦金枝第二季"), number = 2, upcoming = false), SeasonEntry(series = Series(id = "7654432418153106494", title = "纨绔郡主得宠日常：秦金枝第三季"), number = 3, upcoming = false), SeasonEntry(series = Series(id = "7656335759737097278", title = "纨绔郡主得宠日常：秦金枝第四季"), number = 4, upcoming = false), SeasonEntry(series = Series(id = "7658925631186406425", title = "纨绔郡主得宠日常：秦金枝第五季"), number = 5, upcoming = false), SeasonEntry(series = Series(id = "7660927939512372249", title = "纨绔郡主得宠日常：秦金枝第六季"), number = 6, upcoming = false), SeasonEntry(series = Series(id = "7662005639673039896", title = "纨绔郡主得宠日常：秦金枝第七季"), number = 7, upcoming = false), SeasonEntry(series = Series(id = "7663718826390867006", title = "纨绔郡主得宠日常：秦金枝第八季"), number = 8, upcoming = false), SeasonEntry(series = Series(id = "7666387540844219417", title = "纨绔郡主得宠日常：秦金枝第九季"), number = 9, upcoming = false), SeasonEntry(series = Series(id = "7668266153591966782", title = "纨绔郡主得宠日常：秦金枝第十季"), number = 10, upcoming = false), SeasonEntry(series = Series(id = "7670124668879113241", title = "纨绔郡主得宠日常：秦金枝第十一季"), number = 11, upcoming = false), SeasonEntry(series = Series(id = "7671901242389449753", title = "纨绔郡主得宠日常：秦金枝第十二季"), number = 12, upcoming = false), SeasonEntry(series = Series(id = "7674086013186083902", title = "纨绔郡主得宠日常：秦金枝第十三季"), number = 13, upcoming = false), SeasonEntry(series = Series(id = "7675667766568815641", title = "纨绔郡主得宠日常：秦金枝第十四季"), number = 14, upcoming = false), SeasonEntry(series = Series(id = "7677444325994662974", title = "纨绔郡主得宠日常：秦金枝第十五季"), number = 15, upcoming = false), SeasonEntry(series = Series(id = "7679022983272221720", title = "纨绔郡主得宠日常：秦金枝第十六季"), number = 16, upcoming = false), SeasonEntry(series = Series(id = "7680471782909807640", title = "纨绔郡主得宠日常：秦金枝第十七季"), number = 17, upcoming = false), SeasonEntry(series = Series(id = "7682633325747375166", title = "纨绔郡主得宠日常：秦金枝第十八季"), number = 18, upcoming = false), SeasonEntry(series = Series(id = "7685271125609155609", title = "纨绔郡主得宠日常：秦金枝第十九季"), number = 19, upcoming = false), SeasonEntry(series = Series(id = "7688601623815277630", title = "纨绔郡主得宠日常：秦金枝大结局"), number = 20, upcoming = false), SeasonEntry(series = Series(id = "7702675013517708312", title = "纨绔郡主得宠日常：秦金枝番外"), number = 21, upcoming = false))),
            RealCase("7655953333718355006", "7664133197101304894", "烛九阴第二季", listOf(SeasonEntry(series = Series(id = "7654947310085884990", title = "烛九阴第一季"), number = 1, upcoming = false), SeasonEntry(series = Series(id = "7664133197101304894", title = "烛九阴第二季"), number = 2, upcoming = false), SeasonEntry(series = Series(id = "7669744336673721369", title = "烛九阴第三季"), number = 3, upcoming = false), SeasonEntry(series = Series(id = "7675284312551328792", title = "烛九阴第四季"), number = 4, upcoming = false), SeasonEntry(series = Series(id = "7684119218056350782", title = "烛九阴第五季"), number = 5, upcoming = false), SeasonEntry(series = Series(id = "7690113785092131865", title = "烛九阴第六季"), number = 6, upcoming = false), SeasonEntry(series = Series(id = "7693909683811126296", title = "烛九阴第七季"), number = 7, upcoming = false), SeasonEntry(series = Series(id = "7701303541440187416", title = "烛九阴第八季"), number = 8, upcoming = false), SeasonEntry(series = Series(id = "7707659627189521470", title = "烛九阴第九季"), number = 9, upcoming = false), SeasonEntry(series = Series(id = "7714305992992754713", title = "烛九阴第十季"), number = 10, upcoming = false), SeasonEntry(series = Series(id = "7722529178523798553", title = "烛九阴第十一季"), number = 11, upcoming = false), SeasonEntry(series = Series(id = "7723614681595644952", title = "烛九阴第十二季"), number = 12, upcoming = true))),
            RealCase("7660516071488621593", "7663714172135296024", "山野奶爸，大力士老爸带娃记第二季", listOf(SeasonEntry(series = Series(id = "7658554556401339416", title = "山野奶爸，大力士老爸带娃记"), number = 1, upcoming = false), SeasonEntry(series = Series(id = "7663714172135296024", title = "山野奶爸，大力士老爸带娃记第二季"), number = 2, upcoming = false), SeasonEntry(series = Series(id = "7667839408116075582", title = "山野奶爸，大力士老爸带娃记第三季"), number = 3, upcoming = false), SeasonEntry(series = Series(id = "7677872625657334808", title = "山野奶爸，大力士老爸带娃记第四季"), number = 4, upcoming = false))),
            RealCase("7661109348139011134", "7663319902001843225", "万妖图录传第九季", listOf(SeasonEntry(series = Series(id = "7621200213801176126", title = "万妖图录传第一季"), number = 1, upcoming = false), SeasonEntry(series = Series(id = "7628202881140657177", title = "万妖图录传第二季"), number = 2, upcoming = false), SeasonEntry(series = Series(id = "7633436713011907608", title = "万妖图录传第三季"), number = 3, upcoming = false), SeasonEntry(series = Series(id = "7637517119122312254", title = "万妖图录传第四季"), number = 4, upcoming = false), SeasonEntry(series = Series(id = "7642602521285889048", title = "万妖图录传第五季"), number = 5, upcoming = false), SeasonEntry(series = Series(id = "7645616042022014014", title = "万妖图录传第六季"), number = 6, upcoming = false), SeasonEntry(series = Series(id = "7651944586545220633", title = "万妖图录传第七季"), number = 7, upcoming = false), SeasonEntry(series = Series(id = "7660437812851788862", title = "万妖图录传第八季"), number = 8, upcoming = false), SeasonEntry(series = Series(id = "7663319902001843225", title = "万妖图录传第九季"), number = 9, upcoming = false), SeasonEntry(series = Series(id = "7669384046295649342", title = "万妖图录传第十季"), number = 10, upcoming = false), SeasonEntry(series = Series(id = "7673810791547538494", title = "万妖图录传第十一季"), number = 11, upcoming = false), SeasonEntry(series = Series(id = "7681495327056071704", title = "万妖图录传第十二季"), number = 12, upcoming = false), SeasonEntry(series = Series(id = "7690163276214176792", title = "万妖图录传第十三季"), number = 13, upcoming = false), SeasonEntry(series = Series(id = "7702763145030290457", title = "万妖图录传第十四季"), number = 14, upcoming = false), SeasonEntry(series = Series(id = "7711774188112972825", title = "万妖图录传第十五季"), number = 15, upcoming = false), SeasonEntry(series = Series(id = "7719756167643155480", title = "万妖图录传第十六季"), number = 16, upcoming = false), SeasonEntry(series = Series(id = "7720663010221493272", title = "万妖图录传第十七季"), number = 17, upcoming = true), SeasonEntry(series = Series(id = "7712754013699066904", title = "万妖图录传之云州异客"), number = 18, upcoming = false))),
            RealCase("7652967994905070617", "7660437812851788862", "万妖图录传第八季", listOf(SeasonEntry(series = Series(id = "7621200213801176126", title = "万妖图录传第一季"), number = 1, upcoming = false), SeasonEntry(series = Series(id = "7628202881140657177", title = "万妖图录传第二季"), number = 2, upcoming = false), SeasonEntry(series = Series(id = "7633436713011907608", title = "万妖图录传第三季"), number = 3, upcoming = false), SeasonEntry(series = Series(id = "7637517119122312254", title = "万妖图录传第四季"), number = 4, upcoming = false), SeasonEntry(series = Series(id = "7642602521285889048", title = "万妖图录传第五季"), number = 5, upcoming = false), SeasonEntry(series = Series(id = "7645616042022014014", title = "万妖图录传第六季"), number = 6, upcoming = false), SeasonEntry(series = Series(id = "7651944586545220633", title = "万妖图录传第七季"), number = 7, upcoming = false), SeasonEntry(series = Series(id = "7660437812851788862", title = "万妖图录传第八季"), number = 8, upcoming = false), SeasonEntry(series = Series(id = "7663319902001843225", title = "万妖图录传第九季"), number = 9, upcoming = false), SeasonEntry(series = Series(id = "7669384046295649342", title = "万妖图录传第十季"), number = 10, upcoming = false), SeasonEntry(series = Series(id = "7673810791547538494", title = "万妖图录传第十一季"), number = 11, upcoming = false), SeasonEntry(series = Series(id = "7681495327056071704", title = "万妖图录传第十二季"), number = 12, upcoming = false), SeasonEntry(series = Series(id = "7690163276214176792", title = "万妖图录传第十三季"), number = 13, upcoming = false), SeasonEntry(series = Series(id = "7702763145030290457", title = "万妖图录传第十四季"), number = 14, upcoming = false), SeasonEntry(series = Series(id = "7711774188112972825", title = "万妖图录传第十五季"), number = 15, upcoming = false), SeasonEntry(series = Series(id = "7719756167643155480", title = "万妖图录传第十六季"), number = 16, upcoming = false), SeasonEntry(series = Series(id = "7720663010221493272", title = "万妖图录传第十七季"), number = 17, upcoming = true), SeasonEntry(series = Series(id = "7712754013699066904", title = "万妖图录传之云州异客"), number = 18, upcoming = false))),
            RealCase("7655984287090494489", "7657394906473712665", "护镖人之无敌镖人，开局护送灭世帝女第四季", listOf(SeasonEntry(series = Series(id = "7640331168386124862", title = "护镖人之无敌镖人，开局护送灭世帝女！"), number = 1, upcoming = false), SeasonEntry(series = Series(id = "7645976305413917721", title = "护镖人之无敌镖人，开局护送灭世帝女第二季"), number = 2, upcoming = false), SeasonEntry(series = Series(id = "7651875018946661401", title = "护镖人之无敌镖人，开局护送灭世帝女第三季"), number = 3, upcoming = false), SeasonEntry(series = Series(id = "7657394906473712665", title = "护镖人之无敌镖人，开局护送灭世帝女第四季"), number = 4, upcoming = false), SeasonEntry(series = Series(id = "7664484184081042457", title = "护镖人之无敌镖人，开局护送灭世帝女第五季"), number = 5, upcoming = false), SeasonEntry(series = Series(id = "7675706401288621118", title = "护镖人之无敌镖人，开局护送灭世帝女第六季"), number = 6, upcoming = false), SeasonEntry(series = Series(id = "7684587712967347224", title = "护镖人之无敌镖人，开局护送灭世帝女第七季"), number = 7, upcoming = false), SeasonEntry(series = Series(id = "7693073188116237337", title = "护镖人之无敌镖人，开局护送灭世帝女第八季"), number = 8, upcoming = false), SeasonEntry(series = Series(id = "7700983483383958553", title = "护镖人之无敌镖人，开局护送灭世帝女第九季"), number = 9, upcoming = false), SeasonEntry(series = Series(id = "7708205052166409241", title = "护镖人之无敌镖人，开局护送灭世帝女第十季"), number = 10, upcoming = false), SeasonEntry(series = Series(id = "7717853307858865177", title = "护镖人之无敌镖人，开局护送灭世帝女十一季"), number = 11, upcoming = false), SeasonEntry(series = Series(id = "7719111876658875417", title = "护镖人之无敌镖人，开局护送灭世帝女十二季"), number = 12, upcoming = true))),
        )
        for (c in cases) {
            val seed = Series(id = c.oldId, title = c.title, badge = "10万人预约")
            model.library.upsertLocalReservation(seed, publishAt = 0L)
            gateway.seasonSourceId = c.oldId
            gateway.seasonRows = c.seasons
            gateway.playableIds = setOf(c.expectedId)
            gateway.detailTitles = c.seasons.associate { it.series.id to it.series.title }
            model.openDetail(seed)
            waitUntil {
                val st = model.state.value.detail
                st.series?.id == c.expectedId && (st.detail?.episodes?.size ?: 0) > 0
            }
            val st = model.state.value.detail
            assertEquals("${c.title} 应命中正片 ID", c.expectedId, st.series?.id)
            assertTrue("${c.title} 应有可播分集", (st.detail?.episodes?.size ?: 0) > 0)
            assertEquals("${c.title} 应标记预约入口供手机详情页放行", c.oldId, st.reservationEntryId)
            assertEquals(c.expectedId, model.library.localReservation(c.oldId)?.resolvedSeriesId)
        }
    }
}
