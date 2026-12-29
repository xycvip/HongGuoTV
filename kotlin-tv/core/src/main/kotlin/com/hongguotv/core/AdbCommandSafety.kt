// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.util.Locale

/**
 * 手动 ADB 命令的高风险识别（纯 JVM，便于单测）。
 *
 * 预设命令中的停用/卸载已有二次确认，但用户在终端手输的命令会直接以 ADB 高权限执行。
 * 这里只做操作安全边界拦截：命中后要求再次确认，不阻止用户进入确认后执行，
 * 不影响只读查询与常规应用管理命令。
 *
 * 采用「保守二次确认」：命令替换、嵌套 shell、变量展开命令名、无法可靠分词/配对引号等
 * 动态构造形式一律要求确认，避免通过转义、拼接、$()、sh -c、find -exec 等绕过检测。
 */
object AdbCommandSafety {
    private const val CONSERVATIVE = "复杂或动态构造的高风险命令"
    private const val DYNAMIC_EXEC = "命令替换、嵌套 shell 或动态执行"
    private const val VARIABLE_COMMAND = "变量展开或混淆的命令名"

    private val RULES: List<Pair<Regex, String>> = listOf(
        Regex("\\brm(?:\\s|$)") to "删除文件/目录",
        Regex("\\b(?:rmdir|unlink|shred|wipe|mkfs(?:\\.[a-z0-9]+)?|mke2fs|blkdiscard|dd|truncate)(?:\\s|$)") to "擦除或覆盖存储",
        Regex("\\bfind\\b.*(?:-\\s*delete\\b|-\\s*exec(?:dir)?\\b|-\\s*ok(?:dir)?\\b)") to "批量删除或执行 find 操作",
        Regex(">{1,2}\\s*/(?:dev|sys|proc|data|system|vendor|sdcard)\\b") to "覆盖系统或数据分区",
        Regex("\\bpm\\s+(?:clear|uninstall|disable|disable-user|hide|delete|revoke|reset)\\b") to "停用/卸载应用或清除应用数据",
        Regex("\\bcmd\\s+package\\s+(?:clear|uninstall|disable|delete|revoke)\\b") to "停用/卸载应用或清除应用数据",
        Regex("\\b(?:settings\\s+(?:put|delete)|setprop|mount|remount|chmod|chown|chgrp|setenforce|insmod|rmmod|format)\\b") to "修改系统设置、分区挂载或权限",
        Regex("\\bam\\s+broadcast\\b.*\\bmaster_clear\\b") to "恢复出厂设置",
        Regex("\\breboot\\s+(?:bootloader|recovery)\\b|\\bfastboot\\b") to "刷机或引导模式操作",
        Regex(":\\(\\)\\{") to "异常进程构造",
    )

    /** 嵌套 shell / 动态执行关键字（仅在命令位置或带 -c 时判定，避免误伤普通参数）。 */
    private val NESTED_SHELL = Regex("\\b(?:sh|bash|ash|dash|mksh|zsh|su)\\b")
    private val DYNAMIC_EXEC_KEYWORD = Regex("\\b(?:eval|exec)\\b")
    private val PIPE_TO_SHELL = Regex("\\|\\s*(?:sh|bash|ash|dash|mksh|su)\\b")
    private val VARIABLE_TOKEN = Regex("^\\$\\{?[A-Za-z0-9_@#?*!-]+\\}?|^\\$[0-9]+$")
    private val IFS_EXPANSION = Regex("\\$\\{?ifs\\}?")

    /**
     * 按 shell 分隔符拆段，正确跳过单/双引号内部与反斜杠转义的分隔符。
     * 返回 null 表示引号未闭合，无法可靠解析，交由调用方保守确认。
     */
    private fun splitSegments(command: String): List<String>? {
        val segments = ArrayList<String>()
        val current = StringBuilder()
        var quoteChar = '\u0000'
        var escaped = false
        for (ch in command) {
            if (escaped) {
                current.append(ch)
                escaped = false
                continue
            }
            if (ch == '\\' && quoteChar != '\'') {
                escaped = true
                continue
            }
            if (quoteChar != '\u0000') {
                if (ch == quoteChar) quoteChar = '\u0000'
                current.append(ch)
                continue
            }
            when (ch) {
                '\'', '"' -> { quoteChar = ch; current.append(ch) }
                ';', '&', '|', '\n', '\r' -> {
                    val part = current.toString().trim()
                    if (part.isNotEmpty()) segments += part
                    current.setLength(0)
                }
                else -> current.append(ch)
            }
        }
        if (escaped || quoteChar != '\u0000') return null
        val part = current.toString().trim()
        if (part.isNotEmpty()) segments += part
        return segments
    }

    private data class ShellToken(val text: String, val quoted: Boolean)

    /** 按 shell 引号规则提取 token；引号内的空白不作为分隔符。 */
    private fun tokenize(segment: String): List<ShellToken> {
        val out = ArrayList<ShellToken>()
        val sb = StringBuilder()
        var quote = '\u0000'
        var quoted = false
        var escaped = false
        var started = false
        for (ch in segment) {
            if (escaped) { sb.append(ch); started = true; escaped = false; continue }
            if (ch == '\\' && quote != '\'') { escaped = true; started = true; continue }
            if (quote != '\u0000') {
                if (ch == quote) quote = '\u0000' else sb.append(ch)
                continue
            }
            when (ch) {
                '\'', '"' -> { quote = ch; quoted = true; started = true }
                ' ', '\t' -> {
                    if (started) {
                        out += ShellToken(sb.toString(), quoted)
                        sb.setLength(0); quoted = false; started = false
                    }
                }
                else -> { sb.append(ch); started = true }
            }
        }
        if (started) out += ShellToken(sb.toString(), quoted)
        return out
    }

    /**
     * 归一化命令名转义/引号混淆（r\m、"rm"、"$CMD"），同时把带空白的完整引号字符串
     * 替换为字面量占位符，避免 "echo 'rm -rf /'" 之类纯文本输出被误判为危险命令。
     */
    private fun deobfuscate(segment: String): String =
        tokenize(segment).joinToString(" ") { token ->
            if (token.quoted && token.text.any { it.isWhitespace() }) "__literal__"
            else token.text.replace("\\", "")
        }

    private fun hasDynamicConstruct(normalized: String): Boolean =
        normalized.indexOf("$(") >= 0 ||
            normalized.indexOf('`') >= 0 ||
            normalized.indexOf("<(") >= 0 ||
            normalized.indexOf(">(") >= 0 ||
            PIPE_TO_SHELL.containsMatchIn(normalized)

    /**
     * 检查命令位置是否为变量展开（如 `$CMD -rf /`、`${RM} -rf`、`X=rm; $X ...`），
     * 或出现 `$IFS` 这类命令名拼接混淆；参数位置的普通变量（如 `echo $var`）不误拦。
     */
    private fun hasVariableCommand(cleanSegment: String): Boolean {
        if (IFS_EXPANSION.containsMatchIn(cleanSegment)) return true
        val tokens = cleanSegment.split(Regex("\\s+")).filter { it.isNotEmpty() }
        var index = 0
        while (index < tokens.size && Regex("^[A-Za-z_][A-Za-z0-9_]*=").matches(tokens[index])) index++
        val commandToken = tokens.getOrNull(index) ?: return false
        return VARIABLE_TOKEN.containsMatchIn(commandToken) || commandToken.contains("$")
    }

    private fun hasNestedShell(cleanSegment: String): Boolean {
        val tokens = cleanSegment.split(Regex("\\s+")).filter { it.isNotEmpty() }
        var index = 0
        while (index < tokens.size && Regex("^[A-Za-z_][A-Za-z0-9_]*=").matches(tokens[index])) index++
        val head = tokens.getOrNull(index).orEmpty()
        if (DYNAMIC_EXEC_KEYWORD.matches(head)) return true
        if (NESTED_SHELL.matches(head) && cleanSegment.contains(" -c")) return true
        // env / nice / nohup 等前缀包装后再调用 sh -c 或 eval。
        if (head in setOf("env", "nice", "nohup", "timeout", "command", "sudo") &&
            tokens.drop(index + 1).any { NESTED_SHELL.matches(it) && cleanSegment.contains(" -c") }
        ) return true
        return false
    }

    /**
     * 返回命中的风险类别；安全或未命中时返回 null。
     * 分段逐段检查复合命令，并在遇到无法可靠解析的动态构造时保守返回风险原因。
     */
    fun riskyReason(command: String): String? {
        val normalized = command.lowercase(Locale.ROOT)
        if (hasDynamicConstruct(normalized)) return DYNAMIC_EXEC
        val segments = splitSegments(normalized) ?: return CONSERVATIVE
        for (rawSegment in segments) {
            val segment = rawSegment.trim().removePrefix("adb shell").trim()
            if (segment.isEmpty()) continue
            if (hasDynamicConstruct(segment)) return DYNAMIC_EXEC
            val clean = deobfuscate(segment).trim()
            if (clean.isEmpty()) continue
            if (hasVariableCommand(clean)) return VARIABLE_COMMAND
            if (hasNestedShell(clean)) return DYNAMIC_EXEC
            for ((regex, reason) in RULES) {
                if (regex.containsMatchIn(clean)) return reason
            }
        }
        return null
    }
}
