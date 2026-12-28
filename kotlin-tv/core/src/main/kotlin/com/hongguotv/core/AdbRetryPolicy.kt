// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

/**
 * ADB 操作断线重试决策（纯 JVM，便于单测）。
 *
 * 传输层中断且自动重连成功后，[idempotency] 决定能否自动重放原操作：
 * - [Idempotency.IDEMPOTENT]：只读或确认幂等，可安全重放一次；
 * - [Idempotency.NON_IDEMPOTENT]：绝不依据「重连成功」推断原操作未执行；
 *   只有设备状态核查给出 [Verification.Applied]（确认已生效）或
 *   [Verification.NotApplied]（确认未生效）才分别返回真实结果或允许重放，
 *   否则必须报告结果未知，交由用户确认。
 */
object AdbRetryPolicy {
    enum class Idempotency { IDEMPOTENT, NON_IDEMPOTENT }

    sealed class Verification<out T> {
        data class Applied<T>(val value: T) : Verification<T>()
        object NotApplied : Verification<Nothing>()
        object Unknown : Verification<Nothing>()
    }

    sealed class Decision<out T> {
        object RetryOnce : Decision<Nothing>()
        data class ReturnVerified<T>(val value: T) : Decision<T>()
        object ReportUnknown : Decision<Nothing>()
    }

    fun <T> decideAfterReconnect(
        idempotency: Idempotency,
        verification: Verification<T>?,
    ): Decision<T> = when {
        idempotency == Idempotency.IDEMPOTENT -> Decision.RetryOnce
        verification is Verification.Applied<*> -> {
            @Suppress("UNCHECKED_CAST")
            Decision.ReturnVerified(verification.value as T)
        }
        verification is Verification.NotApplied -> Decision.RetryOnce
        else -> Decision.ReportUnknown
    }
}
