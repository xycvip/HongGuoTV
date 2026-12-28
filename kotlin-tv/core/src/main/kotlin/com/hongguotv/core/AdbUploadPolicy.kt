// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

/**
 * ADB 上传内容校验策略（纯 JVM，便于单测）。
 *
 * 不允许仅凭远端文件大小相同就认定上传成功：同名同大小但内容不同的旧文件必须被识别为
 * 未确认，设备不支持 SHA-256 或哈希不匹配时也不能虚报成功。
 */
object AdbUploadPolicy {
    private val HEX64 = Regex("^[0-9a-fA-F]{64}$")

    /** 解析远端 `sha256sum` 的输出，兼容 `<64hex>  <path>` 与 `SHA256 (<path>) = <64hex>`。 */
    fun parseSha256(output: String): String? {
        val line = output.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return null
        val first = line.split(Regex("\\s+"), limit = 2).firstOrNull().orEmpty()
        if (HEX64.matches(first)) return first.lowercase()
        val afterEq = line.substringAfterLast("= ", "").trim()
        if (HEX64.matches(afterEq)) return afterEq.lowercase()
        return null
    }

    /**
     * 比对本地与远端文件内容状态：
     * - 远端不存在 → [AdbRetryPolicy.Verification.NotApplied]，允许一次安全重试；
     * - 大小一致且 SHA-256 一致 → [AdbRetryPolicy.Verification.Applied]，目标内容已确认；
     * - 大小不同 / 哈希不同 / 哈希不可用 → [AdbRetryPolicy.Verification.Unknown]，
     *   绝不把「同名同大小」或「无法计算哈希」误报为上传成功。
     */
    fun verifyContent(
        localSize: Long,
        localSha256: String,
        remoteSize: Long,
        remoteSha256: String?,
    ): AdbRetryPolicy.Verification<Unit> {
        val local = localSha256.trim().lowercase()
        if (localSize <= 0L || !HEX64.matches(local)) return AdbRetryPolicy.Verification.Unknown
        if (remoteSize < 0L) return AdbRetryPolicy.Verification.NotApplied
        if (remoteSize != localSize) return AdbRetryPolicy.Verification.Unknown
        val remote = remoteSha256?.trim()?.lowercase() ?: return AdbRetryPolicy.Verification.Unknown
        return if (HEX64.matches(remote) && remote == local) {
            AdbRetryPolicy.Verification.Applied(Unit)
        } else {
            AdbRetryPolicy.Verification.Unknown
        }
    }
}
