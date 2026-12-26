// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

/**
 * QuickJS 任务并发档位（设置页显示为「任务并发」）。
 *
 * 控制本进程实际预热的 runtime 数（即脚本任务并发上限）：
 *  - 均衡：4 路并发，默认值，也是最低档（已移除 2 路保守档）。
 *  - 进阶：6 路并发，前台页面与后台预取可同时进场，比均衡更快。
 *  - 极致：8 路并发，首页/搜索/剧场同时拉数据最快，内存与竞态风险略高。
 *
 * 档位在进程内固定：启动时按档位创建对应数量的 runtime；切换档位需要重启应用生效。
 * 旧版本写入的 `conservative`（2 路）已删除，读取时统一回落到默认的均衡档。
 */
enum class JsConcurrency(
    val key: String,
    val label: String,
    val hint: String,
    val permits: Int,
) {
    BALANCED("balanced", "均衡", "4 路并发 · 默认", 4),
    ADVANCED("advanced", "进阶", "6 路并发 · 高速", 6),
    EXTREME("extreme", "极致", "8 路并发 · 最快", 8);

    companion object {
        fun of(key: String?): JsConcurrency = entries.firstOrNull { it.key == key } ?: BALANCED
    }
}

/**
 * 全局任务并发配置。档位在进程启动、首次建 runtime 池时锁定：池容量与闸门许可都按
 * 当时的档位建立，之后运行期不再 create/close runtime（会触发 quickjs-kt 的 native 竞态），
 * 因此设置页改档位需重启应用生效；本对象只负责持久化前的当前值与交互预留状态。
 */
object JsConcurrencySettings {
    @Volatile
    private var current: JsConcurrency = JsConcurrency.BALANCED

    /**
     * 交互预留的**开启请求**：进入「推荐放映」时置 true，退出时置 false。
     *
     * 最低档为 4 路，预留 1 个后后台仍剩 3 路，不会饿死预热，因此所有档位都允许预留。
     */
    @Volatile
    private var reserveRequested: Boolean = false

    /** 始终返回用户设置档位：已取消冷启动临时提档，不再有内存态覆盖。 */
    fun get(): JsConcurrency = current

    fun set(key: String?) {
        current = JsConcurrency.of(key)
    }

    /**
     * 当前**生效**的预留许可数。
     *
     * 语义是「后台任务最多用到 permits − reserve 个」，交互任务仍可用满全部许可——
     * 预留位只对后台关闭，不会因为没交互就锁死。0 表示不预留（首页/搜索）。
     * 最低档 4 路已满足预留门槛，因此只要处于推荐放映就留 1 个交互专属位。
     */
    fun interactiveReserve(): Int =
        if (reserveRequested && current.permits >= MIN_PERMITS_FOR_RESERVE) 1 else 0

    /** 开关预留请求；是否真正预留由 [interactiveReserve] 按档位裁决。 */
    fun setInteractiveReserve(active: Boolean) {
        reserveRequested = active
    }

    /** 预留的准入门槛：许可 ≥ 3 才预留（当前最低档 4 路，恒满足）。 */
    private const val MIN_PERMITS_FOR_RESERVE = 3
}
