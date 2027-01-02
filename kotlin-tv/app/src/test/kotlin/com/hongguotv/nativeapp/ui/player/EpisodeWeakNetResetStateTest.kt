// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui.player

import com.hongguotv.core.PlaybackQuality
import com.hongguotv.core.WeakNetworkDetector
import com.hongguotv.core.WeakNetworkPolicy
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 切集弱网状态复位：普通切集、自动连播、邻集预载晋升、已播池回切等任何真正完成切集的路径，
 * 都通过 [EpisodeWeakNetResetState] 清掉上一集恢复计时/慢首块证据/重缓冲统计，
 * 同时保留当前已生效的 weakNetQualityCap。
 */
class EpisodeWeakNetResetStateTest {

    private class Harness(
        seriesId: String = "s1",
        episodeId: String = "ep1",
        index: Int = 0,
    ) {
        val detector = WeakNetworkDetector(confirmMs = 1_000L, recoverMs = 10_000L)
        var weakNetQualityCap = WeakNetworkPolicy.CAP_NONE
        var runtimeResets = 0
        val state = EpisodeWeakNetResetState(detector) { runtimeResets += 1 }

        init {
            // 模拟进入上一集：先记录上一集身份，之后累积的恢复/降档证据都属于这一集。
            state.resetForEpisodeSwitch(seriesId, episodeId, index)
            runtimeResets = 0
        }

        /** 对着真实检测器构造「上一集已降档到 540，且正在累计恢复窗口」的状态。 */
        fun seedPreviousEpisodeWeakState() {
            assertEquals(0, detector.onTick(0L, 2_500_000L, true, streamBitrateBps = 3_000_000, currentShortSide = 720))
            assertEquals(540, detector.onTick(1_000L, 2_500_000L, true, streamBitrateBps = 3_000_000, currentShortSide = 720))
            weakNetQualityCap = detector.currentCap
            // 上一集已稳定播放 5 秒，恢复窗口走了一半（不应带进下一集）。
            assertEquals(540, detector.onTick(2_000L, 9_000_000L, false))
            assertEquals(540, detector.onTick(5_000L, 9_000_000L, false))
            state.slowFirstChunkAt = 9_999L
        }

        fun assertSwitchReset(targetSeries: String, targetEpisode: String, targetIndex: Int): Boolean {
            val capBefore = weakNetQualityCap
            val switched = state.resetForEpisodeSwitch(targetSeries, targetEpisode, targetIndex)
            // 当前弱网画质限制跨集保留，用户清晰度设置不在本复位器职责内。
            assertEquals(capBefore, weakNetQualityCap)
            assertEquals(540, detector.currentCap)
            assertEquals(540, WeakNetworkPolicy.effectiveQuality(PlaybackQuality.AUTO_HIGH, weakNetQualityCap))
            // 上一集慢首块证据与重缓冲运行态已清。
            assertEquals(0L, state.slowFirstChunkAt)
            assertEquals(1, runtimeResets)
            // 恢复窗口从新集重新累计：上一集已跑的 5s 不得提前触发升档。
            assertEquals(540, detector.onTick(6_000L, 9_000_000L, false))
            assertEquals(540, detector.onTick(15_999L, 9_000_000L, false))
            assertEquals(720, detector.onTick(16_000L, 9_000_000L, false))
            return switched
        }
    }

    @Test
    fun `普通切集后弱网恢复计时重置并保留当前弱网档位`() {
        val h = Harness()
        h.seedPreviousEpisodeWeakState()
        assertTrue(h.assertSwitchReset("s1", "ep2", 1))
    }

    @Test
    fun `自动连播切集后弱网恢复计时重置并保留当前弱网档位`() {
        val h = Harness()
        h.seedPreviousEpisodeWeakState()
        assertTrue(h.assertSwitchReset("s1", "ep3", 2))
    }

    @Test
    fun `邻集预载晋升后弱网恢复计时重置并保留当前弱网档位`() {
        val h = Harness()
        h.seedPreviousEpisodeWeakState()
        assertTrue(h.assertSwitchReset("s1", "ep4", 3))
    }

    @Test
    fun `已播池回切后弱网恢复计时重置并保留当前弱网档位`() {
        // 当前在第 2 集，回切已播池里的第 1 集。
        val h = Harness(episodeId = "ep2", index = 1)
        h.seedPreviousEpisodeWeakState()
        assertTrue(h.assertSwitchReset("s1", "ep1", 0))
    }

    @Test
    fun `上一集慢首块证据不能影响下一集`() {
        val h = Harness()
        h.seedPreviousEpisodeWeakState()
        assertEquals(9_999L, h.state.slowFirstChunkAt)
        h.assertSwitchReset("s1", "ep2", 1)
        assertEquals(0L, h.state.slowFirstChunkAt)
    }

    @Test
    fun `所有真正完成切集的路径都调用统一弱网复位`() {
        val source = playerSessionSource()
        val declarations = listOf(
            "private fun prepareNormal(",
            "private fun applyEpisodeTransition(",
            "private fun attachPreparedStream(",
            "private fun tryPromotePreload(",
            "private fun tryResumeShared(",
            "fun selectSeason(",
            "fun switchSeries(",
            "private fun switchToNextSeason(",
            "private fun promoteWarmFeedSeries(",
        )
        for (decl in declarations) {
            val body = functionBody(source, decl)
            assertTrue("$decl 缺少 resetWeakNetworkForEpisodeSwitch 调用", body.contains("resetWeakNetworkForEpisodeSwitch("))
        }
    }

    @Test
    fun `同一轮切集重复调用只重置一次`() {
        val h = Harness()
        h.seedPreviousEpisodeWeakState()
        // 外层路径（如切剧）先复位，随后内层接管路径（晋升/回切）对同一目标再次调用。
        assertTrue(h.state.resetForEpisodeSwitch("s1", "ep2", 1))
        assertEquals(1, h.runtimeResets)
        // 内层复位后新集已产生自己的慢首块证据，重复调用不得把它清掉，也不得重启恢复计时。
        h.state.slowFirstChunkAt = 7_777L
        assertEquals(540, h.detector.onTick(6_000L, 9_000_000L, false))
        assertEquals(540, h.detector.onTick(15_999L, 9_000_000L, false))
        assertFalse(h.state.resetForEpisodeSwitch("s1", "ep2", 1))
        assertEquals(1, h.runtimeResets)
        assertEquals(7_777L, h.state.slowFirstChunkAt)
        assertEquals(720, h.detector.onTick(16_000L, 9_000_000L, false))
    }

    @Test
    fun `当前主播放流可以记录当前集的慢首块证据`() {
        val h = Harness()
        val evidence = h.state.beginPrimaryPlayback("s1", "ep1", 0)
        h.state.recordPrimarySlowChunk(evidence, 12_345L)
        assertEquals(12_345L, h.state.slowFirstChunkAt)
    }

    @Test
    fun `后台预载没有主播放凭据不得污染当前集证据`() {
        val h = Harness()
        val evidence = h.state.beginPrimaryPlayback("s1", "ep1", 0)
        h.state.recordPrimarySlowChunk(evidence, 12_345L)
        // createPreparedStream 的预载/邻集预载/上一集预载路径 primaryPlayback=false、slowEvidence=null。
        h.state.recordPrimarySlowChunk(null, 20_000L)
        assertEquals(12_345L, h.state.slowFirstChunkAt)
    }

    @Test
    fun `上一集延迟完成的异步任务不得污染下一集`() {
        val h = Harness()
        val oldEvidence = h.state.beginPrimaryPlayback("s1", "ep1", 0)
        h.state.recordPrimarySlowChunk(oldEvidence, 8_000L)
        h.seedPreviousEpisodeWeakState()
        assertTrue(h.state.resetForEpisodeSwitch("s1", "ep2", 1))
        // 上一集的主播放流此时才迟到完成，不得写入已清空的下一集证据。
        h.state.recordPrimarySlowChunk(oldEvidence, 9_500L)
        assertEquals(0L, h.state.slowFirstChunkAt)
    }

    @Test
    fun `切走再切回后旧主播放任务仍不得写入新集`() {
        val h = Harness()
        val oldEvidence = h.state.beginPrimaryPlayback("s1", "ep1", 0)
        assertTrue(h.state.resetForEpisodeSwitch("s1", "ep2", 1))
        assertTrue(h.state.resetForEpisodeSwitch("s1", "ep1", 0))
        // 集身份回到同一集，但旧任务的尝试代际已过期，仍必须被拒绝。
        h.state.recordPrimarySlowChunk(oldEvidence, 9_500L)
        assertEquals(0L, h.state.slowFirstChunkAt)
    }

    @Test
    fun `切集后新集可以记录自己的慢首块并保留弱网画质上限`() {
        val h = Harness()
        val oldEvidence = h.state.beginPrimaryPlayback("s1", "ep1", 0)
        h.seedPreviousEpisodeWeakState()
        assertTrue(h.state.resetForEpisodeSwitch("s1", "ep2", 1))
        // 弱网画质上限跨集保留，下一集继续按当前弱网档位取流。
        assertEquals(540, h.detector.currentCap)
        assertEquals(540, h.weakNetQualityCap)
        assertEquals(540, WeakNetworkPolicy.effectiveQuality(PlaybackQuality.AUTO_HIGH, h.weakNetQualityCap))
        // 新集自己的主播放流可以正常写入证据。
        val newEvidence = h.state.beginPrimaryPlayback("s1", "ep2", 1)
        h.state.recordPrimarySlowChunk(newEvidence, 7_000L)
        assertEquals(7_000L, h.state.slowFirstChunkAt)
        // 旧集的迟到任务仍不能覆盖新集证据。
        h.state.recordPrimarySlowChunk(oldEvidence, 7_500L)
        assertEquals(7_000L, h.state.slowFirstChunkAt)
    }

    @Test
    fun `同集重新取流后上一轮主播放任务不得再写证据`() {
        val h = Harness()
        val first = h.state.beginPrimaryPlayback("s1", "ep1", 0)
        val second = h.state.beginPrimaryPlayback("s1", "ep1", 0)
        h.state.recordPrimarySlowChunk(first, 6_000L)
        assertEquals(0L, h.state.slowFirstChunkAt)
        h.state.recordPrimarySlowChunk(second, 7_000L)
        assertEquals(7_000L, h.state.slowFirstChunkAt)
    }

    @Test
    fun `记录慢首块证据不影响自动降档与恢复计时`() {
        val baseline = Harness()
        val subject = Harness()
        baseline.seedPreviousEpisodeWeakState()
        subject.seedPreviousEpisodeWeakState()
        val evidence = subject.state.beginPrimaryPlayback("s1", "ep1", 0)
        subject.state.recordPrimarySlowChunk(evidence, 12_000L)
        // 记录证据不改变检测器状态：相同 tick 序列下两边的档位变化完全一致。
        for (tickAt in listOf(6_000L, 12_000L, 15_000L, 16_000L)) {
            assertEquals(
                baseline.detector.onTick(tickAt, 9_000_000L, false),
                subject.detector.onTick(tickAt, 9_000_000L, false),
            )
        }
        assertEquals(540, subject.weakNetQualityCap)
    }

    @Test
    fun `慢首块证据必须同时匹配剧集集号与代际`() {
        val h = Harness()
        val evidence = h.state.beginPrimaryPlayback("s1", "ep1", 0)
        // 任一身分字段或代际不匹配都不能写入。
        h.state.recordPrimarySlowChunk(evidence.copy(seriesId = "s2"), 1_000L)
        h.state.recordPrimarySlowChunk(evidence.copy(episodeId = "ep9"), 2_000L)
        h.state.recordPrimarySlowChunk(evidence.copy(episodeIndex = 9), 3_000L)
        h.state.recordPrimarySlowChunk(evidence.copy(token = evidence.token - 1), 4_000L)
        assertEquals(0L, h.state.slowFirstChunkAt)
        h.state.recordPrimarySlowChunk(evidence, 5_000L)
        assertEquals(5_000L, h.state.slowFirstChunkAt)
    }

    @Test
    fun `只有主播放取流路径携带慢首块凭据且不存在直接写证据的旁路`() {
        val source = playerSessionSource()
        // 不允许再直接给全局慢首块字段赋值。
        assertFalse(
            "PlayerSession 不应直接写全局慢首块证据",
            Regex("\\bslowFirstChunkAt\\s*=").containsMatchIn(source),
        )
        // 主播放两处取流 + 两处递归回落必须透传归属凭据。
        assertEquals(4, Regex("slowEvidence\\s*=\\s*slowEvidence").findAll(source).count())
        // 所有后台预载取流函数不得携带或写入慢首块证据。
        for (decl in listOf(
            "private fun scheduleAuxPrefetch(",
            "private fun loadAuxSlot(",
            "private fun queueNextEpisode(",
            "private fun queuePreviousEpisode(",
        )) {
            val body = functionBody(source, decl)
            assertFalse("$decl 不得携带慢首块凭据", body.contains("slowEvidence"))
            assertFalse("$decl 不得直接写慢首块证据", body.contains("slowFirstChunkAt"))
        }
        // 主播放取流在 prepareNormal 内登记并携带凭据，慢首块只在创建流内经归属校验写入。
        val prepareBody = functionBody(source, "private fun prepareNormal(")
        assertTrue(prepareBody.contains("beginPrimaryPlayback("))
        assertTrue(prepareBody.contains("slowEvidence = slowEvidence"))
        val createBody = functionBody(source, "private fun createPreparedStream(")
        assertTrue(createBody.contains("recordPrimarySlowChunk("))
    }
}

private fun playerSessionSource(): String {
    val relative = "kotlin-tv/app/src/main/kotlin/com/hongguotv/nativeapp/ui/player/PlayerSession.kt"
    val moduleRelative = "src/main/kotlin/com/hongguotv/nativeapp/ui/player/PlayerSession.kt"
    var dir: File? = File(System.getProperty("user.dir").orEmpty()).absoluteFile
    while (dir != null) {
        for (candidate in listOf(File(dir, relative), File(dir, moduleRelative))) {
            if (candidate.isFile) return candidate.readText()
        }
        dir = dir.parentFile
    }
    error("找不到 PlayerSession.kt")
}

private fun functionBody(source: String, declaration: String): String {
    val start = source.indexOf(declaration)
    require(start >= 0) { "找不到声明：$declaration" }
    val next = Regex("\\n    (?:private |internal |public )?fun ").find(source, start + declaration.length)
    val end = next?.range?.first ?: source.length
    return source.substring(start, end)
}
