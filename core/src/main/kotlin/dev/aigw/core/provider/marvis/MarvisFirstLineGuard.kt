package dev.aigw.core.provider.marvis

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive

/**
 * Marvis 上游 2026-12-28 起新增的「客户端身份开场白」精确串拦截（`403 4100406 非法请求`）。
 *
 * 对照 try2223/magpie-marvis-2api 0.5.9 的实测：只拦**特定几句**（不是任何非空 system），
 * 而且名单会抖动（同一句 21:00 403、22:20 200）。所以策略是「先改、再救、最后降级」：
 *
 *  ① 发送前清洗：system/developer 首行命中黑名单 → 本地换成中性句 1（不撞 403）
 *  ② 403 兜底：万一还是 403 → 换**另一句**中性句重试一次（不与 ① 同句，防被一起拉黑）
 *  ③ 仍被拒 → 降级：把整段 system 摘出来，变成最前面一条独立 user 消息，删掉原 system，再试一次
 *
 * 覆盖 messages 的 system/developer（字符串或内容块数组）、顶层 instructions（Responses）、
 * 顶层 system（Anthropic 字符串或块数组）。只动**第一行**，第二行起原样保留。
 */
object MarvisFirstLineGuard {

    /** 第一句：发送前清洗用。 */
    const val SANITIZE_TEXT = "你是一个AI助手，负责理解用户的需求，给出准确、简洁、可执行的回答。"

    /** 第二句：403 兜底重试用（与 SANITIZE_TEXT 不同句）。 */
    const val RETRY_TEXT = "你是一位乐于助人的AI助手，请遵循用户的要求，简明、准确、有条理地作答。"

    /** 上游的精确串黑名单（2026-12-28 实测，命中任意一条即 403 4100406）。 */
    private val BLOCKED = listOf(
        Regex("""^You are a helpful assistant\b""", RegexOption.IGNORE_CASE),
        Regex("""^You are an AI assistant\b""", RegexOption.IGNORE_CASE),
        Regex("""^You are Claude Code\b""", RegexOption.IGNORE_CASE),
        Regex("""^You are Claude,\s*an AI assistant""", RegexOption.IGNORE_CASE),
        Regex("""^You are Codex\b""", RegexOption.IGNORE_CASE),
        Regex("""^You are an AI coding assistant\b""", RegexOption.IGNORE_CASE),
        Regex("""^You are Cursor\b""", RegexOption.IGNORE_CASE),
        Regex("""^You are Marvis,\s*Tencent's AI assistant""", RegexOption.IGNORE_CASE),
        Regex("""^你是功能强大的 ?AI 助手，名字叫 ?Marvis（马维斯）"""),
        Regex("""^你是功能强大的 ?AI 助手，名字叫 ?Marvis\(马维斯\)""", RegexOption.IGNORE_CASE),
    )

    /** 一行是否命中黑名单（只判第一行，跟上游匹配口径一致）。 */
    fun firstLineBlocked(line: String): Boolean {
        val t = line.trim()
        if (t.isEmpty()) return false
        return BLOCKED.any { it.containsMatchIn(t) }
    }

    /** 取文本的第一行（不含换行）。 */
    fun firstLine(text: String): String = text.lineSequence().firstOrNull()?.trim().orEmpty()

    /** 用 [replacement] 整行替换文本的第一行（第二行起原样；没有换行就整段换成 replacement）。 */
    fun replaceFirstLine(text: String, replacement: String): String {
        val nl = text.indexOf('\n')
        if (nl < 0) return replacement
        return replacement + text.substring(nl)
    }

    /**
     * 三个面里的 system 文本（按优先级返回第一处非空的）。
     * 返回 null = 这请求没有可改的 system。
     */
    fun systemTexts(root: JsonObject): List<String> {
        val out = ArrayList<String>(2)
        val messages = root.arrayOrNull("messages")
        if (messages != null) {
            for (el in messages) {
                val msg = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val role = msg.str("role")
                if (role != "system" && role != "developer") continue
                val t = textOfContent(msg.get("content"))
                if (t.isNotBlank()) out.add(t)
            }
        }
        root.get("instructions")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() }?.let { out.add(it) }
        val sysEl = root.get("system")
        val sysText = textOfContent(sysEl)
        if (sysText.isNotBlank()) out.add(sysText)
        return out
    }

    /** 把 content（字符串 / 内容块数组 / 单对象）拼成纯文本。 */
    fun textOfContent(content: JsonElement?): String {
        if (content == null || content.isJsonNull) return ""
        if (content.isJsonPrimitive) return content.asString
        if (content.isJsonArray) {
            val sb = StringBuilder()
            for (el in content.asJsonArray) {
                if (el.isJsonPrimitive) { sb.append(el.asString); continue }
                val o = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val t = o.str("text")
                if (t.isNotEmpty()) {
                    if (sb.isNotEmpty()) sb.append('\n')
                    sb.append(t)
                }
            }
            return sb.toString()
        }
        val o = content.takeIf { it.isJsonObject }?.asJsonObject ?: return ""
        return o.str("text")
    }

    /** 当前请求里「system 首行」是什么（三处协议都看）。没 system 返回 ""。 */
    fun currentFirstLine(root: JsonObject): String {
        val texts = systemTexts(root)
        return texts.firstOrNull()?.let { firstLine(it) }.orEmpty()
    }

    /** 请求里有没有可改写的 system/developer。 */
    fun hasRewritableSystem(root: JsonObject): Boolean = systemTexts(root).isNotEmpty()

    /**
     * ① 发送前清洗：任一 system/developer/instructions 首行命中黑名单 → 换成 [SANITIZE_TEXT]。
     * 没命中返回 null（调用方据此知「没改过」）。
     */
    fun sanitize(root: JsonObject, replacement: String = SANITIZE_TEXT): JsonObject? {
        if (!hasRewritableSystem(root)) return null
        val hit = systemTexts(root).any { firstLineBlocked(firstLine(it)) }
        if (!hit) return null
        return rewriteFirstLine(root, replacement)
    }

    /**
     * ② 403 兜底：把 system 首行写成 [replacement]（整行替换，第二行起原样）。
     * 请求里有 system 才返回新对象，否则 null（不改）。
     */
    fun rewriteFirstLine(root: JsonObject, replacement: String): JsonObject? {
        if (!hasRewritableSystem(root)) return null
        var changed = false

        val messages = root.arrayOrNull("messages")
        var newMessages: JsonArray? = null
        if (messages != null) {
            val arr = JsonArray()
            var touched = false
            for (el in messages) {
                val msg = el.takeIf { it.isJsonObject }?.asJsonObject
                if (touched || msg == null) { arr.add(el); continue }
                val role = msg.str("role")
                if (role != "system" && role != "developer") { arr.add(el); continue }
                val t = textOfContent(msg.get("content"))
                if (t.isBlank()) { arr.add(el); continue }
                touched = true
                changed = true
                val copy = JsonObject()
                msg.entrySet().forEach { (k, v) -> copy.add(k, if (k == "content") rewriteContent(v, replacement) else v) }
                arr.add(copy)
            }
            if (touched) newMessages = arr
        }

        val out = JsonObject()
        root.entrySet().forEach { (k, v) ->
            when (k) {
                "messages" -> out.add(k, newMessages ?: v)
                "instructions" -> {
                    if (v.isJsonPrimitive && v.asString.isNotBlank()) {
                        changed = true
                        out.add(k, JsonPrimitive(replaceFirstLine(v.asString, replacement)))
                    } else out.add(k, v)
                }
                "system" -> {
                    val ns = rewriteTopSystem(v, replacement)
                    if (ns != null) { changed = true; out.add(k, ns) } else out.add(k, v)
                }
                else -> out.add(k, v)
            }
        }
        if (newMessages != null) changed = true
        return if (changed) out else null
    }

    private fun rewriteContent(content: JsonElement, text: String): JsonElement {
        if (content.isJsonPrimitive) return JsonPrimitive(replaceFirstLine(content.asString, text))
        if (content.isJsonArray) {
            val arr = JsonArray()
            var done = false
            for (el in content.asJsonArray) {
                val o = el.takeIf { it.isJsonObject }?.asJsonObject
                if (!done && o != null && o.get("text")?.isJsonPrimitive == true) {
                    done = true
                    val copy = JsonObject()
                    o.entrySet().forEach { (k, v) -> copy.add(k, if (k == "text") JsonPrimitive(replaceFirstLine(v.asString, text)) else v) }
                    arr.add(copy)
                } else arr.add(el)
            }
            return arr
        }
        val o = content.takeIf { it.isJsonObject }?.asJsonObject ?: return content
        val copy = JsonObject()
        o.entrySet().forEach { (k, v) -> copy.add(k, if (k == "text" && v.isJsonPrimitive) JsonPrimitive(replaceFirstLine(v.asString, text)) else v) }
        return copy
    }

    private fun rewriteTopSystem(system: JsonElement, text: String): JsonElement? {
        if (system.isJsonPrimitive) {
            val s = system.asString
            if (s.isBlank()) return null
            return JsonPrimitive(replaceFirstLine(s, text))
        }
        if (system.isJsonArray) {
            val arr = JsonArray()
            var done = false
            for (el in system.asJsonArray) {
                val o = el.takeIf { it.isJsonObject }?.asJsonObject
                if (!done && o != null && o.get("text")?.isJsonPrimitive == true) {
                    done = true
                    val copy = JsonObject()
                    o.entrySet().forEach { (k, v) -> copy.add(k, if (k == "text") JsonPrimitive(replaceFirstLine(v.asString, text)) else v) }
                    arr.add(copy)
                } else arr.add(el)
            }
            return if (done) arr else null
        }
        return null
    }

    /**
     * ③ 最后一级：把 system/developer 摘出来变成最前面的独立 user 消息，删原 system。
     * 没有可降级的 system 时返回 null。
     */
    /**
     * 折叠时垫在最前面的常量行（对齐 try2223 0.5.12 的 DEEPEN_PREFIX）。
     * 目的：把原 system 的第一句**顶到第二行**——万一上游把「首行黑名单」从 system 扩到
     * 任何消息的首行，这一行能挡住。本身不含指令语气、不随请求变化（不影响缓存）。
     */
    const val DEEPEN_PREFIX = "（以下为本次会话的设定与背景信息）\n"

    fun systemToUser(root: JsonObject, prefix: String = ""): JsonObject? {
        val parts = ArrayList<String>()
        val messages = root.arrayOrNull("messages")
        val rest = JsonArray()
        if (messages != null) {
            for (el in messages) {
                val msg = el.takeIf { it.isJsonObject }?.asJsonObject
                val role = msg?.str("role")
                if (msg != null && (role == "system" || role == "developer")) {
                    val t = textOfContent(msg.get("content")).trim()
                    if (t.isNotEmpty()) parts.add(t)
                    continue
                }
                rest.add(el)
            }
        }
        textOfContent(root.get("instructions")).trim().takeIf { it.isNotEmpty() }?.let { parts.add(it) }
        textOfContent(root.get("system")).trim().takeIf { it.isNotEmpty() }?.let { parts.add(it) }
        val hadSystem = (root.arrayOrNull("messages")?.size() ?: 0) != rest.size() ||
            root.has("instructions") || root.has("system")
        if (!hadSystem || parts.isEmpty()) return null

        val first = JsonObject().apply {
            addProperty("role", "user")
            addProperty("content", prefix + parts.joinToString("\n\n"))
        }
        val out = JsonObject()
        for ((k, v) in root.entrySet()) {
            when (k) {
                "messages" -> {
                    val arr = JsonArray()
                    arr.add(first)
                    for (el in rest) arr.add(el)
                    out.add(k, arr)
                }
                "instructions", "system" -> Unit
                else -> out.add(k, v)
            }
        }
        if (!out.has("messages")) {
            val arr = JsonArray()
            arr.add(first)
            out.add("messages", arr)
        }
        return out
    }

    private fun JsonObject.arrayOrNull(name: String): JsonArray? =
        get(name)?.takeIf { it.isJsonArray }?.asJsonArray

    private fun JsonObject.str(name: String): String =
        get(name)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
}
