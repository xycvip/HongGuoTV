package com.hongguotv.nativeapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 应用图标串行队列：可见优先、同优先级保序、去重、滚出取消与主动操作清队。 */
class AdbConsoleIconQueueTest {

    @Test
    fun `可见图标优先于非可见图标且同优先级按入队顺序`() {
        val q = AdbIconQueue()
        assertTrue(q.enqueue("bg.first", visible = false))
        assertTrue(q.enqueue("visible.first", visible = true))
        assertTrue(q.enqueue("bg.second", visible = false))
        assertTrue(q.enqueue("visible.second", visible = true))

        assertEquals(
            listOf("visible.first", "visible.second", "bg.first", "bg.second"),
            buildList { repeat(4) { add(q.poll()!!.pkg) } },
        )
        assertNull(q.poll())
        assertTrue(q.isEmpty())
    }

    @Test
    fun `同包名去重不覆盖原有优先级和顺序`() {
        val q = AdbIconQueue()
        assertTrue(q.enqueue("a", visible = false))
        assertFalse(q.enqueue("a", visible = true))
        assertEquals(1, q.snapshot().size)
        assertEquals("a", q.poll()!!.pkg)
    }

    @Test
    fun `滚出屏幕取消排队且不影响已在传输的包名`() {
        val q = AdbIconQueue()
        q.enqueue("offscreen", visible = true)
        q.enqueue("onscreen", visible = true)
        assertTrue(q.remove("offscreen"))
        assertFalse(q.contains("offscreen"))
        assertFalse(q.remove("already.running"))
        assertEquals("onscreen", q.poll()!!.pkg)
        assertNull(q.poll())
    }

    @Test
    fun `主动操作与离开页面一次性清空尚未开始的图标任务`() {
        val q = AdbIconQueue()
        listOf("a", "b", "c").forEach { q.enqueue(it, visible = true) }
        val removed = q.clear()
        assertEquals(listOf("a", "b", "c"), removed.map { it.pkg })
        assertTrue(q.isEmpty())
        assertNull(q.poll())
        // 清空后新请求仍可正常入队，队列不会卡死
        assertTrue(q.enqueue("d", visible = true))
        assertEquals("d", q.poll()!!.pkg)
    }
}
