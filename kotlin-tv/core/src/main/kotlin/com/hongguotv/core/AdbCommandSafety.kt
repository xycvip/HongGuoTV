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
 * 采用「保守二次确认」并递归解包：命令替换、嵌套 shell（`sh -c` / `busybox sh -c` /
 * `toybox sh -c`）、包装器（env/command/timeout/nice/nohup/su/sudo 等）、变量展开命令名、
 * 无法可靠分词/配对引号或超出递归深度的动态构造，一律要求确认。
 */
object AdbCommandSafety {
    private const val CONSERVATIVE = "复杂或动态构造的高风险命令"
    private const val DYNAMIC_EXEC = "命令替换、嵌套 shell 或动态执行"
    private const val VARIABLE_COMMAND = "变量展开或混淆的命令名"
    private const val MAX_UNWRAP_DEPTH = 8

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

    private val DYNAMIC_EXEC_KEYWORD = Regex("\\b(?:eval|exec|source)\\b")
    private val PIPE_TO_SHELL = Regex("\\|\\s*(?:sh|bash|ash|dash|mksh|su)\\b")
    private val VARIABLE_TOKEN = Regex("^\\$\\{?[A-Za-z0-9_@#?*!-]+\\}?|^\\$[0-9]+$")
    private val IFS_EXPANSION = Regex("\\$\\{?ifs\\}?")
    private val ENV_ASSIGNMENT = Regex("^[A-Za-z_][A-Za-z0-9_]*=.*")

    /** 真正执行 -c 脚本的 shell；与包装器区分，便于递归解析脚本内容。 */
    private val SHELLS = setOf("sh", "bash", "ash", "dash", "mksh", "zsh")
    /** 会转交后续命令的包装器；逐层剥离后递归分析实际命令。 */
    private val WRAPPERS = setOf(
        "env", "command", "timeout", "nice", "nohup", "sudo", "su",
        "stdbuf", "setsid", "ionice", "taskset", "chrt", "busybox", "toybox",
    )
    /** 需额外吞掉一个参数值的常见选项（数值、优先级等）。 */
    private val OPTIONS_WITH_VALUE = setOf("-n", "-t", "-k", "-p", "-A", "-a", "-u", "-C", "-S", "--timeout", "--priority")

    /** 按 shell 分隔符拆段，正确跳过单/双引号内部与反斜杠转义的分隔符。 */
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

    private data class ShellToken(val text: String, val quoted: Boolean, val start: Int, val end: Int)

    /** 按 shell 引号规则提取 token；记录原文起止以便解包包装器时保留引号边界。 */
    private fun tokenize(segment: String): List<ShellToken> {
        val out = ArrayList<ShellToken>()
        val sb = StringBuilder()
        var quote = '\u0000'
        var quoted = false
        var escaped = false
        var started = false
        var tokenStart = 0
        for ((index, ch) in segment.withIndex()) {
            if (escaped) { sb.append(ch); started = true; escaped = false; continue }
            if (ch == '\\' && quote != '\'') { escaped = true; if (!started) { started = true; tokenStart = index }; continue }
            if (quote != '\u0000') {
                if (ch == quote) quote = '\u0000' else sb.append(ch)
                continue
            }
            when (ch) {
                '\'', '"' -> { quote = ch; quoted = true; if (!started) tokenStart = index; started = true }
                ' ', '\t' -> {
                    if (started) {
                        out += ShellToken(sb.toString(), quoted, tokenStart, index)
                        sb.setLength(0); quoted = false; started = false
                    }
                }
                else -> { if (!started) tokenStart = index; sb.append(ch); started = true }
            }
        }
        if (started) out += ShellToken(sb.toString(), quoted, tokenStart, segment.length)
        return out
    }

    /** 归一化命令名转义/引号混淆，并把带空白的完整引号字符串替换为字面量占位符。 */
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

    private fun commandName(token: String): String =
        token.replace("\\", "").substringAfterLast('/').trim('\'', '"')

    private fun firstCommandIndex(tokens: List<ShellToken>): Int {
        var index = 0
        while (index < tokens.size && ENV_ASSIGNMENT.matches(tokens[index].text)) index++
        return index
    }

    /** 检查命令位置是否为变量展开（如 `$CMD -rf /`、`${RM} -rf`、`X=rm; $X ...`）或 `$IFS` 混淆。 */
    private fun hasVariableCommand(cleanSegment: String): Boolean {
        if (IFS_EXPANSION.containsMatchIn(cleanSegment)) return true
        val tokens = cleanSegment.split(Regex("\\s+")).filter { it.isNotEmpty() }
        var index = 0
        while (index < tokens.size && ENV_ASSIGNMENT.matches(tokens[index])) index++
        val commandToken = tokens.getOrNull(index) ?: return false
        return VARIABLE_TOKEN.containsMatchIn(commandToken) || commandToken.contains("$")
    }

    /** 从 shell 命令的 token 中提取 `-c` 后的脚本；无法定位脚本时返回 null。 */
    private fun extractShellScript(tokens: List<ShellToken>, shellIndex: Int): String? {
        var i = shellIndex + 1
        while (i < tokens.size) {
            val t = tokens[i].text
            if (t == "-c" || t == "-lc" || t == "-ec" ||
                (t.startsWith("-") && !t.startsWith("--") && t.drop(1).all { it in setOf('l', 'e', 'u', 'c', 'x') } && t.contains('c'))
            ) {
                return tokens.getOrNull(i + 1)?.text
            }
            if (t.startsWith("-")) { i++; continue }
            return null
        }
        return null
    }

    /** 剥离一层包装器选项与赋值，返回剩余原始命令文本（保留引号边界）；遇到 `-c '<script>'` 返回脚本内容。 */
    private fun unwrapWrapper(segment: String, tokens: List<ShellToken>, wrapperIndex: Int): String {
        var i = wrapperIndex + 1
        while (i < tokens.size) {
            val t = tokens[i].text
            if (t == "--") return tokens.getOrNull(i + 1)?.let { segment.substring(it.start) }.orEmpty()
            if (t == "-c" && i + 1 < tokens.size) return tokens[i + 1].text
            if (t.startsWith("-")) {
                i++
                if (t in OPTIONS_WITH_VALUE && i < tokens.size) i++
                continue
            }
            if (ENV_ASSIGNMENT.matches(t) || Regex("^\\d+[smhd]?$").matches(t)) { i++; continue }
            break
        }
        return tokens.getOrNull(i)?.let { segment.substring(it.start) }.orEmpty()
    }

    private fun matchRules(clean: String): String? {
        for ((regex, reason) in RULES) {
            if (regex.containsMatchIn(clean)) return reason
        }
        return null
    }

    /** 递归分析命令段（含复合命令与包装器），深度上限防止恶意多层包装导致栈溢出。 */
    private fun analyzeSegment(rawSegment: String, depth: Int): String? {
        if (depth > MAX_UNWRAP_DEPTH) return CONSERVATIVE
        val segment = rawSegment.trim().removePrefix("adb shell").trim()
        if (segment.isEmpty()) return null
        if (hasDynamicConstruct(segment)) return DYNAMIC_EXEC
        val parts = splitSegments(segment) ?: return CONSERVATIVE
        if (parts.size > 1) {
            for (part in parts) analyzeSegment(part, depth)?.let { return it }
            return null
        }
        val clean = deobfuscate(segment).trim()
        if (clean.isEmpty()) return null
        if (hasVariableCommand(clean)) return VARIABLE_COMMAND

        val tokens = tokenize(segment)
        val headIndex = firstCommandIndex(tokens)
        val head = tokens.getOrNull(headIndex)?.let { commandName(it.text) }.orEmpty()
        if (head.isEmpty()) return null
        if (DYNAMIC_EXEC_KEYWORD.matches(head)) return DYNAMIC_EXEC

        if (head in SHELLS) {
            val script = extractShellScript(tokens, headIndex)
                ?: return DYNAMIC_EXEC // sh <script>、sh 无参数等动态执行一律保守确认
            return analyzeSegment(script, depth + 1)
        }
        if (head in WRAPPERS) {
            val rest = unwrapWrapper(segment, tokens, headIndex)
            if (rest.isEmpty()) return matchRules(clean)
            return analyzeSegment(rest, depth + 1) ?: matchRules(clean)
        }
        return matchRules(clean)
    }

    /**
     * 返回命中的风险类别；安全或未命中时返回 null。
     * 分段逐段递归检查复合命令，并在遇到无法可靠解析的动态构造时保守返回风险原因。
     */
    fun riskyReason(command: String): String? {
        val normalized = command.lowercase(Locale.ROOT)
        if (hasDynamicConstruct(normalized)) return DYNAMIC_EXEC
        val segments = splitSegments(normalized) ?: return CONSERVATIVE
        for (rawSegment in segments) {
            analyzeSegment(rawSegment, 0)?.let { return it }
        }
        return null
    }
}
