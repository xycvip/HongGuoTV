// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

/**
 * 双向同步回发请求的确认/重试/去重策略（纯 JVM，便于单测）。
 *
 * 把「本机资料发送」「回发请求发送」「对端资料接收」「双向同步完成」四件事分开：
 * 回发请求未送达、对端未确认或确认失败时，绝不报告双向同步成功；
 * 请求使用唯一 reqId 并对已处理请求去重，且响应方永不再次请求回发，避免双端死循环。
 */
object LanSyncRequestPolicy {
    /** 等待对端确认/回发完成的超时时间。 */
    const val ACK_TIMEOUT_MS = 8_000L
    /** 回发请求未送达时最多重发次数（不含首次）。 */
    const val MAX_REQUEST_RETRIES = 2
    /** 已处理请求 ID 的容量上限（有界 LRU）。 */
    const val MAX_HANDLED_REQUESTS = 64
    const val STAGE_ACCEPTED = "accepted"
    const val STAGE_DONE = "done"

    sealed class SendDecision {
        /** 请求已送达，等待对端 accepted/done 确认。 */
        object WaitForAck : SendDecision()
        /** 请求未送达但仍有有限重试额度，使用同一 reqId 重发。 */
        object RetryRequest : SendDecision()
        /** 请求彻底未送达：本机资料已发出，但双向同步未达成。 */
        object ReportPartial : SendDecision()
    }

    sealed class AckOutcome {
        object Ignore : AckOutcome()
        object Waiting : AckOutcome()
        object Complete : AckOutcome()
        object PeerReplyFailed : AckOutcome()
    }

    sealed class TimeoutOutcome {
        /** 对端已受理请求但回发未完成：结果未知/部分完成。 */
        object Unknown : TimeoutOutcome()
        /** 请求未被受理且还有重试额度。 */
        object RetryRequest : TimeoutOutcome()
        /** 请求未被受理且重试耗尽。 */
        object ReportPartial : TimeoutOutcome()
    }

    fun onRequestSendResult(sent: Boolean, attemptsUsed: Int): SendDecision = when {
        sent -> SendDecision.WaitForAck
        attemptsUsed <= MAX_REQUEST_RETRIES -> SendDecision.RetryRequest
        else -> SendDecision.ReportPartial
    }

    fun onAck(reqId: String, pendingReqId: String?, stage: String, ok: Boolean): AckOutcome {
        if (pendingReqId == null || reqId.isBlank() || reqId != pendingReqId) return AckOutcome.Ignore
        return when (stage) {
            STAGE_ACCEPTED -> AckOutcome.Waiting
            STAGE_DONE -> if (ok) AckOutcome.Complete else AckOutcome.PeerReplyFailed
            else -> AckOutcome.Waiting
        }
    }

    fun onTimeout(accepted: Boolean, attemptsUsed: Int): TimeoutOutcome = when {
        accepted -> TimeoutOutcome.Unknown
        attemptsUsed <= MAX_REQUEST_RETRIES -> TimeoutOutcome.RetryRequest
        else -> TimeoutOutcome.ReportPartial
    }

    /** 有界 LRU：记录已经响应过的同步请求 reqId，重复请求不重复回发数据。 */
    class HandledRequestCache(private val maxEntries: Int = MAX_HANDLED_REQUESTS) {
        private val ids = LinkedHashSet<String>()

        @Synchronized
        fun checkAndRemember(reqId: String): Boolean {
            if (reqId.isBlank()) return false
            if (reqId in ids) return false
            ids += reqId
            while (ids.size > maxEntries) ids.remove(ids.first())
            return true
        }

        @Synchronized
        fun size(): Int = ids.size

        @Synchronized
        fun clear() {
            ids.clear()
        }
    }
}
