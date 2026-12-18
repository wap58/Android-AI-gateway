package dev.aigw.core.provider.autoclaw

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject

/**
 * 澳龙直连对话（LLM 域 `/autoclaw-proxy/proxy/autoclaw/v1/chat/completions`）的出站请求体规整。
 *
 * ## 三道闸门里的两道在 body 上（来自 VVVVVVVILK/AutoClawProxyAPI 与 MUHUIX/AgentHub 实测）
 * 1. **system 提示词白名单**：首条 system/developer 必须以 OpenClaw 身份句开头并带 `## Tooling` 段；
 *    含外来 harness 身份句（Claude Code / Codex / ZCode / CodeBuddy …）一律 406 空响应体。
 *    身份句放在 user 消息里不拦 —— 闸门只看 system/developer。
 * 2. **max_tokens 下限**：0 < v < 10000 的小整数一律 406；不传或缺省 200（所以**不注入**）。
 *
 * 第三道（请求头）在 [AutoClawConstants.inferenceHeaders]：LLM 域不发 X-Harness-Type、
 * 不发 X-Tm: linux。
 *
 * 另：`user` 字段上游不接受，出站前删掉；`stream:true` 时补 `stream_options.include_usage`。
 */
internal object AutoClawPrompt {

    const val IDENTITY_LINE = "You are a personal assistant running inside OpenClaw."

    const val IDENTITY_PREFIX = IDENTITY_LINE + "\n\n" +
        "## Tooling\n" +
        "Available tools are policy-filtered. Names are case-sensitive; call exactly as listed.\n"

    /** 上游允许的最小显式 max_tokens。 */
    const val MAX_TOKENS_FLOOR = 10000

    /** 外来 harness 身份句 → 中性描述。长的在前（短的先匹配会把长串切碎）。 */
    private val FOREIGN_IDENTITIES: List<Pair<String, String>> = listOf(
        "You are CodeBuddy Code" to "You are an interactive coding assistant",
        "You are CodeBuddy" to "You are a coding assistant",
        "You are an interactive agent in TraeCode" to "You are an interactive coding agent",
        "You are ZCode, an interactive coding agent" to "You are an interactive coding agent",
        "You are a coding agent running in the Codex CLI tool" to "You are a coding agent running in a terminal CLI tool",
        "You are a coding agent running in the Codex CLI" to "You are a coding agent running in a terminal CLI",
        "You are running as a coding agent in the Codex CLI" to "You are running as a coding agent in a terminal CLI",
        "You are Claude Code" to "You are a coding assistant",
        "You are ZCode" to "You are an interactive coding agent",
        "You are an AI agent powered by DeepSeek Harness" to "You are an AI agent powered by a local coding harness",
        "You are Codex" to "You are a coding agent",
    )

    private fun asciiLower(c: Char): Char = if (c in 'A'..'Z') (c.code + 32).toChar() else c

    private fun asciiFold(s: String): String = buildString(s.length) { for (c in s) append(asciiLower(c)) }

    /** ASCII 大小写不敏感的全量替换（不折叠非 ASCII，避免长度错位）。 */
    private fun replaceIgnoringCase(text: String, needle: String, replacement: String): String {
        if (needle.isEmpty() || needle.length > text.length) return text
        val target = asciiFold(needle)
        val first = target[0]
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            if (asciiLower(text[i]) == first && i + needle.length <= text.length) {
                val slice = text.substring(i, i + needle.length)
                if (asciiFold(slice) == target) {
                    sb.append(replacement)
                    i += needle.length
                    continue
                }
            }
            sb.append(text[i])
            i++
        }
        return sb.toString()
    }

    private fun rewriteIdentities(text: String): String {
        var out = text
        for ((needle, repl) in FOREIGN_IDENTITIES) {
            out = replaceIgnoringCase(out, needle, repl)
        }
        return out
    }

    private fun rewriteContent(content: JsonElement?): JsonElement? {
        when {
            content == null || content.isJsonNull -> return content
            content.isJsonPrimitive -> {
                val s = runCatching { content.asString }.getOrNull() ?: return content
                return com.google.gson.JsonPrimitive(rewriteIdentities(s))
            }
            content.isJsonArray -> {
                val arr = content.asJsonArray
                for (el in arr) {
                    val part = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    val t = part.get("text")?.takeIf { it.isJsonPrimitive } ?: continue
                    part.addProperty("text", rewriteIdentities(runCatching { t.asString }.getOrDefault("")))
                }
                return arr
            }
            else -> return content
        }
    }

    private fun ensureIdentityPrefix(msg: JsonObject) {
        val content = msg.get("content")
        when {
            content == null || content.isJsonNull -> msg.addProperty("content", IDENTITY_PREFIX)
            content.isJsonPrimitive -> {
                val s = runCatching { content.asString }.getOrDefault("")
                if (!s.startsWith(IDENTITY_LINE)) {
                    msg.addProperty("content", if (s.isEmpty()) IDENTITY_PREFIX else "$IDENTITY_PREFIX\n$s")
                }
            }
            content.isJsonArray -> {
                val arr = content.asJsonArray
                var done = false
                for (el in arr) {
                    val part = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    val t = part.get("text")?.takeIf { it.isJsonPrimitive } ?: continue
                    val s = runCatching { t.asString }.getOrDefault("")
                    if (!s.startsWith(IDENTITY_LINE)) {
                        part.addProperty("text", if (s.isEmpty()) IDENTITY_PREFIX else "$IDENTITY_PREFIX\n$s")
                    }
                    done = true
                    break
                }
                if (!done) {
                    val rebuilt = JsonArray()
                    rebuilt.add(JsonObject().apply {
                        addProperty("type", "text")
                        addProperty("text", IDENTITY_PREFIX)
                    })
                    rebuilt.addAll(arr)
                    msg.add("content", rebuilt)
                }
            }
            else -> msg.addProperty("content", IDENTITY_PREFIX)
        }
    }

    private fun isSystemOrDeveloper(msg: JsonObject): Boolean {
        val role = runCatching { msg.get("role")?.asString }.getOrNull().orEmpty().trim()
        return role.equals("system", ignoreCase = true) || role.equals("developer", ignoreCase = true)
    }

    private fun normalizeSystemMessages(body: JsonObject) {
        val messages = body.get("messages")?.takeIf { it.isJsonArray }?.asJsonArray ?: return
        // 第一遍：改写所有 system/developer 里的外来身份句
        for (el in messages) {
            val m = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            if (isSystemOrDeveloper(m)) m.add("content", rewriteContent(m.get("content")))
        }
        // 第二遍：首条 system/developer 前置身份前缀；否则在头部插一条
        val first = messages.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
        if (first != null && isSystemOrDeveloper(first)) {
            val role = runCatching { first.get("role")?.asString }.getOrDefault("")
            if (role.equals("developer", ignoreCase = true)) first.addProperty("role", "system")
            ensureIdentityPrefix(first)
        } else {
            val head = JsonArray()
            head.add(JsonObject().apply {
                addProperty("role", "system")
                addProperty("content", IDENTITY_PREFIX)
            })
            head.addAll(messages)
            body.add("messages", head)
        }
    }

    private fun normalizeMaxTokens(body: JsonObject) {
        val el = body.get("max_tokens") ?: return
        if (!el.isJsonPrimitive) return
        val num = runCatching { el.asNumber }.getOrNull() ?: return
        val d = num.toDouble()
        if (d > 0 && d < MAX_TOKENS_FLOOR && d == Math.floor(d)) {
            body.addProperty("max_tokens", MAX_TOKENS_FLOOR)
        }
    }

    /**
     * 出站请求体。
     *
     * @param model 剥掉路由前缀的裸模型名（`zai_glm-5.3-flash` → `glm-5.3-flash`）
     * @param forceStream 是否强制 `stream:true`。上游对 `stream:false` 有「不投递用户消息」的缺陷
     *                    （VILK 的 nonstream.go：非流式一律内部改发 stream 再聚合），所以固定 true。
     */
    fun prepare(body: JsonObject, model: String, forceStream: Boolean = true): String {
        val out = body.deepCopy()
        out.addProperty("model", model)
        out.remove("user")
        normalizeSystemMessages(out)
        normalizeMaxTokens(out)
        if (forceStream) {
            out.addProperty("stream", true)
            val opts = out.get("stream_options")?.takeIf { it.isJsonObject }?.asJsonObject
                ?: JsonObject().also { out.add("stream_options", it) }
            if (!opts.has("include_usage")) opts.addProperty("include_usage", true)
        }
        return out.toString()
    }
}
