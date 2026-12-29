// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.File
import java.security.MessageDigest

/**
 * ADB 上传内容校验策略（纯 JVM，便于单测）。
 *
 * 绝不允许仅凭远端文件大小相同就认定上传成功：同名同大小但内容不同的旧文件必须被识别为
 * 内容不一致；设备不支持 SHA-256 时可回退到 MD5 等可靠内容哈希；所有哈希命令均不可用时
 * 明确报告「无法验证」，不得虚报成功。
 */
object AdbUploadPolicy {
    enum class HashAlgorithm(val hexLength: Int, val label: String) {
        SHA256(64, "SHA-256"),
        MD5(32, "MD-5"),
    }

    data class HashValue(val algorithm: HashAlgorithm, val hex: String)
    data class LocalContent(val size: Long, val sha256: String, val md5: String)

    sealed class ContentCheck {
        /** 远端不存在：对于非幂等上传，允许一次安全重试。 */
        object NotApplied : ContentCheck()
        /** 内容与本地完全一致（大小和所选算法哈希均匹配）。 */
        object Verified : ContentCheck()
        /** 远端存在但大小或哈希与本地不同。 */
        object Mismatch : ContentCheck()
        /** 远端大小一致，但设备不支持任何可用哈希算法，无法确认内容。 */
        object Unverifiable : ContentCheck()
    }

    private fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        val digits = "0123456789abcdef"
        for (b in bytes) {
            append(digits[(b.toInt() ushr 4) and 0xF])
            append(digits[b.toInt() and 0xF])
        }
    }

    private fun hashRegex(algorithm: HashAlgorithm): Regex =
        Regex("^[0-9a-fA-F]{${algorithm.hexLength}}$")

    /** 一次流式读取同时计算本地长度、SHA-256 与 MD5；空文件或不可读返回 null。 */
    fun localContent(file: File): LocalContent? = runCatching {
        if (!file.isFile) return@runCatching null
        val sha = MessageDigest.getInstance("SHA-256")
        val md5 = MessageDigest.getInstance("MD5")
        var length = 0L
        val buf = ByteArray(64 * 1024)
        file.inputStream().buffered().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                length += n
                sha.update(buf, 0, n)
                md5.update(buf, 0, n)
            }
        }
        if (length <= 0L) return@runCatching null
        LocalContent(length, hex(sha.digest()), hex(md5.digest()))
    }.getOrNull()

    /**
     * 按设备兼容性从强到弱返回远端哈希命令；仅使用内容哈希，绝不退化为「只比较文件大小」。
     * [pathQuoted] 必须是已按 shell 规则转义的远端路径。
     */
    fun remoteHashCommands(pathQuoted: String): List<Pair<HashAlgorithm, String>> = listOf(
        HashAlgorithm.SHA256 to "sha256sum -- $pathQuoted 2>/dev/null",
        HashAlgorithm.SHA256 to "sha256sum $pathQuoted 2>/dev/null",
        HashAlgorithm.SHA256 to "toybox sha256sum $pathQuoted 2>/dev/null",
        HashAlgorithm.MD5 to "md5sum -- $pathQuoted 2>/dev/null",
        HashAlgorithm.MD5 to "md5sum $pathQuoted 2>/dev/null",
        HashAlgorithm.MD5 to "toybox md5sum $pathQuoted 2>/dev/null",
    )

    /** 解析 `<hex>  <path>` 与 `SHA256 (<path>) = <hex>` 两类常见输出。 */
    fun parseHash(output: String, algorithm: HashAlgorithm): HashValue? {
        val pattern = hashRegex(algorithm)
        val line = output.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return null
        val first = line.split(Regex("\\s+"), limit = 2).firstOrNull().orEmpty()
        if (pattern.matches(first)) return HashValue(algorithm, first.lowercase())
        val afterEq = line.substringAfterLast("=", "").trim()
        if (pattern.matches(afterEq)) return HashValue(algorithm, afterEq.lowercase())
        return null
    }

    /** 解析远端 `sha256sum` 输出，兼容旧调用与单测。 */
    fun parseSha256(output: String): String? = parseHash(output, HashAlgorithm.SHA256)?.hex

    /** 明确区分「远端不存在」「内容一致」「内容不一致」「无法验证」四种结果。 */
    fun verifyContent(
        local: LocalContent,
        remoteSize: Long,
        remoteHash: HashValue?,
    ): ContentCheck {
        if (local.size <= 0L || !hashRegex(HashAlgorithm.SHA256).matches(local.sha256)) return ContentCheck.Unverifiable
        if (remoteSize < 0L) return ContentCheck.NotApplied
        if (remoteSize != local.size) return ContentCheck.Mismatch
        val remote = remoteHash ?: return ContentCheck.Unverifiable
        val expected = when (remote.algorithm) {
            HashAlgorithm.SHA256 -> local.sha256
            HashAlgorithm.MD5 -> local.md5
        }
        if (!hashRegex(remote.algorithm).matches(expected) ||
            !hashRegex(remote.algorithm).matches(remote.hex)
        ) return ContentCheck.Unverifiable
        return if (expected.equals(remote.hex, ignoreCase = true)) ContentCheck.Verified else ContentCheck.Mismatch
    }

    /**
     * 兼容旧调用：仅 SHA-256 情形映射到重试策略的三态校验。
     * 不支持哈希或哈希不匹配都归为 Unknown，绝不报告 Applied。
     */
    fun verifyContent(
        localSize: Long,
        localSha256: String,
        remoteSize: Long,
        remoteSha256: String?,
    ): AdbRetryPolicy.Verification<Unit> {
        val local = LocalContent(localSize, localSha256.trim().lowercase(), "")
        if (!hashRegex(HashAlgorithm.SHA256).matches(local.sha256)) return AdbRetryPolicy.Verification.Unknown
        return when (verifyContent(local, remoteSize, remoteSha256?.let { HashValue(HashAlgorithm.SHA256, it) })) {
            ContentCheck.NotApplied -> AdbRetryPolicy.Verification.NotApplied
            ContentCheck.Verified -> AdbRetryPolicy.Verification.Applied(Unit)
            ContentCheck.Mismatch, ContentCheck.Unverifiable -> AdbRetryPolicy.Verification.Unknown
        }
    }
}
