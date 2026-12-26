package com.hongguotv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 资源账本与播放器释放幂等模型：
 * - 重复释放只生效一次，后续路径得到 ALREADY_RELEASED（不会二次拆资源）；
 * - 未登记资源得到 UNKNOWN，仍允许安全释放；
 * - 会话退出 forceReleaseOpen 能找出并回收遗漏资源；
 * - 快速切集压力下并发重复释放不产生泄漏/重复释放。
 */
class PlaybackResourceLedgerTest {
    private class FakeResource(val name: String) {
        val opens = AtomicInteger(0)
        fun release() { opens.incrementAndGet() }
    }

    private fun releaseOnce(ledger: PlaybackResourceLedger, r: FakeResource) {
        when (ledger.releaseRemote(r)) {
            PlaybackResourceLedger.ReleaseOutcome.RELEASED -> r.release()
            PlaybackResourceLedger.ReleaseOutcome.ALREADY_RELEASED -> Unit
            PlaybackResourceLedger.ReleaseOutcome.UNKNOWN -> r.release()
        }
    }

    @Test
    fun releaseIsStrictlyOnceAndDuplicateIsReported() {
        val ledger = PlaybackResourceLedger()
        val remote = FakeResource("r1")
        ledger.trackRemote(remote)
        releaseOnce(ledger, remote)
        releaseOnce(ledger, remote)
        releaseOnce(ledger, remote)
        assertEquals(1, remote.opens.get())
        val snap = ledger.snapshot()
        assertEquals(1L, snap.createdRemotes)
        assertEquals(1L, snap.releasedRemotes)
        assertEquals(2L, snap.duplicateReleases)
        assertEquals(0, snap.liveRemotes)
    }

    @Test
    fun unknownResourceIsReleasedButCounted() {
        val ledger = PlaybackResourceLedger()
        val stranger = FakeResource("stranger")
        assertEquals(PlaybackResourceLedger.ReleaseOutcome.UNKNOWN, ledger.releasePlayer(stranger))
        stranger.release()
        assertEquals(1, stranger.opens.get())
        val snap = ledger.snapshot()
        assertEquals(1L, snap.unknownReleases)
        assertEquals(0L, snap.createdPlayers)
    }

    @Test
    fun snapshotTracksPeakLiveResources() {
        val ledger = PlaybackResourceLedger()
        val players = (1..3).map { FakeResource("p$it") }
        players.forEach(ledger::trackPlayer)
        ledger.releasePlayer(players[1])
        val fourth = FakeResource("p4")
        ledger.trackPlayer(fourth)
        val snap = ledger.snapshot()
        assertEquals(4L, snap.createdPlayers)
        assertEquals(1L, snap.releasedPlayers)
        assertEquals(3, snap.livePlayers)
        assertEquals(3, snap.peakLivePlayers)
    }

    @Test
    fun forceReleaseOpenRecoversLeakedResourcesAndMarksThemReleased() {
        val ledger = PlaybackResourceLedger()
        val keptPlayer = FakeResource("p")
        val leakedPlayer = FakeResource("leak-p")
        val keptRemote = FakeResource("r")
        val leakedRemote = FakeResource("leak-r")
        listOf(keptPlayer, leakedPlayer).forEach(ledger::trackPlayer)
        listOf(keptRemote, leakedRemote).forEach(ledger::trackRemote)
        ledger.releasePlayer(keptPlayer)
        ledger.releaseRemote(keptRemote)

        val leaks = ledger.forceReleaseOpen()
        assertFalse(leaks.isEmpty)
        assertEquals(1, leaks.players.size)
        assertEquals(1, leaks.remotes.size)
        assertSame(leakedPlayer, leaks.players.first())
        assertSame(leakedRemote, leaks.remotes.first())
        assertEquals(0, ledger.snapshot().liveTotal)
        // 兜底回收之后再走正常释放路径应识别为重复，不再二次释放。
        assertEquals(PlaybackResourceLedger.ReleaseOutcome.ALREADY_RELEASED, ledger.releasePlayer(leakedPlayer))
        assertEquals(PlaybackResourceLedger.ReleaseOutcome.ALREADY_RELEASED, ledger.releaseRemote(leakedRemote))
        assertTrue(ledger.forceReleaseOpen().isEmpty)
    }

    @Test
    fun concurrentDuplicateReleaseOfSameResourceOnlyReleasesOnce() {
        val ledger = PlaybackResourceLedger()
        repeat(200) { round ->
            val player = FakeResource("p$round")
            val remote = FakeResource("r$round")
            ledger.trackPlayer(player)
            ledger.trackRemote(remote)
            val threads = 8
            val pool = Executors.newFixedThreadPool(threads)
            val ready = CountDownLatch(threads)
            val go = CountDownLatch(1)
            try {
                repeat(threads) {
                    pool.execute {
                        ready.countDown()
                        go.await()
                        releaseOnce(ledger, remote)
                        when (ledger.releasePlayer(player)) {
                            PlaybackResourceLedger.ReleaseOutcome.RELEASED -> player.release()
                            PlaybackResourceLedger.ReleaseOutcome.ALREADY_RELEASED -> Unit
                            PlaybackResourceLedger.ReleaseOutcome.UNKNOWN -> player.release()
                        }
                    }
                }
                ready.await(5, TimeUnit.SECONDS)
                go.countDown()
            } finally {
                pool.shutdown()
                pool.awaitTermination(10, TimeUnit.SECONDS)
            }
            assertEquals(1, player.opens.get())
            assertEquals(1, remote.opens.get())
        }
        val snap = ledger.snapshot()
        assertEquals(200L, snap.createdPlayers)
        assertEquals(200L, snap.releasedPlayers)
        assertEquals(200L, snap.createdRemotes)
        assertEquals(200L, snap.releasedRemotes)
        // 每轮 8 个线程同时释放同一对资源：各 1 次真正释放，其余 7×2 次被账本识别为重复。
        assertEquals(200L * 14L, snap.duplicateReleases)
        assertEquals(0, snap.liveTotal)
    }

    /**
     * 快速切集压力测试：模拟连续 300 次切集，每次会话同时持有主播放器、当前流与
     * 多个「延迟退役」旧流，并让正常释放/取消任务/延迟回调三条路径竞争关闭同一批资源。
     * 断言每次只关闭一次、无残留泄漏。
     */
    @Test
    fun rapidEpisodeSwitchingStressLeavesNoLeaksAndNoDoubleClose() {
        val ledger = PlaybackResourceLedger()
        val closedCounts = Collections.synchronizedMap(IdentityHashMap<FakeResource, AtomicInteger>())
        fun track(resource: FakeResource, isPlayer: Boolean) {
            closedCounts[resource] = AtomicInteger(0)
            if (isPlayer) ledger.trackPlayer(resource) else ledger.trackRemote(resource)
        }
        fun close(resource: FakeResource, isPlayer: Boolean) {
            val outcome = if (isPlayer) ledger.releasePlayer(resource) else ledger.releaseRemote(resource)
            if (outcome != PlaybackResourceLedger.ReleaseOutcome.ALREADY_RELEASED) {
                resource.release()
                closedCounts[resource]!!.incrementAndGet()
            }
        }
        var currentRemote: FakeResource? = null
        val retired = ArrayDeque<FakeResource>()
        repeat(300) { i ->
            val player = FakeResource("player$i")
            track(player, true)
            val remote = FakeResource("remote$i")
            track(remote, false)
            currentRemote?.let { retired.addLast(it) }
            currentRemote = remote
            // 模拟并发触发的清理路径：当前流同时被主路与取消任务关闭。
            close(remote, false)
            close(remote, false)
            // 延迟退役队列每条流也只有一条路径真正关闭。
            while (retired.isNotEmpty()) {
                val old = retired.removeFirst()
                close(old, false)
                close(old, false)
            }
            close(player, true)
        }
        currentRemote?.let { close(it, false) }
        val leaks = ledger.forceReleaseOpen()
        assertTrue("快速切集后不应有泄漏资源：$leaks", leaks.isEmpty)
        assertTrue(closedCounts.values.all { it.get() == 1 })
        val snap = ledger.snapshot()
        assertEquals(300L, snap.createdPlayers)
        assertEquals(300L, snap.releasedPlayers)
        assertEquals(300L, snap.createdRemotes)
        assertEquals(300L, snap.releasedRemotes)
        assertEquals(0, snap.liveTotal)
        assertTrue("峰值存活数不应超过单次会话预期", snap.peakLivePlayers <= 2)
    }
}
