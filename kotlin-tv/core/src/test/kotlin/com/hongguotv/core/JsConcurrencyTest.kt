package com.hongguotv.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 任务并发档位表的回归测试。
 *
 * 设置页直接按 [JsConcurrency.entries] 渲染选项，所以这张表同时是「产品文案」和
 * 「启动时预热的 runtime 池大小」。必须成立：
 *  - 许可严格递增，且最低档为 4（2 路保守档已删除，旧 key 回落均衡）；
 *  - key 唯一且稳定（历史版本存过 key，改 key 会让老用户的档位静默回落到默认）；
 *  - 未知/空 key 回落默认档（旧版本写入的脏值不能让 App 起不来）；
 *  - 许可不超过可选最大档 8（池容量按所选档位实际创建）。
 */
class JsConcurrencyTest {

    @Test
    fun `许可按档位严格递增`() {
        val permits = JsConcurrency.entries.map { it.permits }
        assertEquals(permits.sorted(), permits)
        assertEquals(permits.distinct(), permits)
    }

    @Test
    fun `key 唯一`() {
        val keys = JsConcurrency.entries.map { it.key }
        assertEquals(keys.size, keys.distinct().size)
    }

    @Test
    fun `历史 key 仍然可用且保守档回落到均衡`() {
        // 现行 key 保持不变；已删除的 2 路保守档不能让老用户起不来，统一回落到均衡 4 路。
        assertEquals(JsConcurrency.BALANCED, JsConcurrency.of("conservative"))
        assertEquals(4, JsConcurrency.of("conservative").permits)
        assertEquals(JsConcurrency.BALANCED, JsConcurrency.of("balanced"))
        assertEquals(JsConcurrency.EXTREME, JsConcurrency.of("extreme"))
        assertEquals(JsConcurrency.ADVANCED, JsConcurrency.of("advanced"))
    }

    @Test
    fun `最低档为四路`() {
        assertEquals(4, JsConcurrency.entries.first().permits)
        assertTrue("不应再有低于 4 路的档位", JsConcurrency.entries.all { it.permits >= 4 })
        assertEquals(listOf(4, 6, 8), JsConcurrency.entries.map { it.permits })
    }

    @Test
    fun `未知 key 回落均衡档`() {
        assertEquals(JsConcurrency.BALANCED, JsConcurrency.of(null))
        assertEquals(JsConcurrency.BALANCED, JsConcurrency.of(""))
        assertEquals(JsConcurrency.BALANCED, JsConcurrency.of("ultra"))
    }

    @Test
    fun `进阶档位于均衡与极致之间`() {
        assertEquals(6, JsConcurrency.ADVANCED.permits)
        val order = JsConcurrency.entries
        assertTrue(order.indexOf(JsConcurrency.ADVANCED) > order.indexOf(JsConcurrency.BALANCED))
        assertTrue(order.indexOf(JsConcurrency.ADVANCED) < order.indexOf(JsConcurrency.EXTREME))
    }

    @Test
    fun `许可不超过 runtime 池上限`() {
        // MAX_POOL_SIZE = 8，超过的许可会在 pool.receive() 处挂起，等于无效。
        JsConcurrency.entries.forEach { assertTrue("${it.key} 的许可超过池大小", it.permits <= 8) }
    }

    @After
    fun resetReserve() {
        // 预留是全局单例状态，用例之间必须复位，否则后续用例看到的是别人留下的值。
        JsConcurrencySettings.setInteractiveReserve(false)
        JsConcurrencySettings.set(JsConcurrency.BALANCED.key)
    }

    @Test
    fun `推荐放映预留所有档位都生效`() {
        // 最低档已是 4 路：预留 1 个后后台仍剩 3 路，所有档位都可生效 1 个专属位。
        JsConcurrencySettings.setInteractiveReserve(true)
        for (level in JsConcurrency.entries) {
            JsConcurrencySettings.set(level.key)
            assertEquals("${level.key} 应保留 1 个交互位", 1, JsConcurrencySettings.interactiveReserve())
        }

        // 关掉请求后立刻归零，与档位无关。
        JsConcurrencySettings.setInteractiveReserve(false)
        assertEquals(0, JsConcurrencySettings.interactiveReserve())
    }

    @Test
    fun `改档请求不会改变预留开关状态`() {
        JsConcurrencySettings.set(JsConcurrency.BALANCED.key)
        JsConcurrencySettings.setInteractiveReserve(true)
        assertEquals(1, JsConcurrencySettings.interactiveReserve())

        // 设置页只改档位（重启后生效）；预留请求仍在，所有档位都支持，继续保留 1 个。
        JsConcurrencySettings.set(JsConcurrency.ADVANCED.key)
        assertEquals(1, JsConcurrencySettings.interactiveReserve())
        JsConcurrencySettings.set(JsConcurrency.EXTREME.key)
        assertEquals(1, JsConcurrencySettings.interactiveReserve())
    }

    @Test
    fun `设置项落到全局配置`() {
        JsConcurrencySettings.set(JsConcurrency.ADVANCED.key)
        assertEquals(6, JsConcurrencySettings.get().permits)
        // 恢复默认，避免影响同 JVM 内的其它用例。
        JsConcurrencySettings.set(JsConcurrency.BALANCED.key)
    }
}
