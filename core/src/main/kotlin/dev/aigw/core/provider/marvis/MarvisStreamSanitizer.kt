package dev.aigw.core.provider.marvis

import com.google.gson.JsonParser
import dev.aigw.core.util.arrayOrNull
import dev.aigw.core.util.objOrNull
import dev.aigw.core.util.str

/**
 * 增量清洗：把正文里上游吐的 DSML / `<tool_call>` 乱码抠掉，只留人话。
 *
 * 为什么需要增量：DSML 标记可能被拆到多个 SSE chunk（`<｜` 一个 chunk、`｜DSML｜｜ invoke` 下一个），
 * 所以只能「看到可能的标记开头就压住不发」，等确认后再决定丢弃还是放行。
 *
 * 三类要处理的：
 *   1. `<tool_call ...> ... </tool_call>`
 *   2. 未闭合的 `<tool_call ...>{json}` + DSML 收尾（上游常见）
 *   3. `<｜｜DSML｜｜ calls>` / `<｜｜DSML｜｜ invoke name="x">` / `<｜｜DSML｜｜ parameter ...>`（DeepSeek 原生 DSML）
 */
class MarvisContentSanitizer {

    private val pending = StringBuilder()

    /** 0 = 正常；1 = 在 `<tool_call>` 块里；2 = 在 DSML `<｜｜DSML｜｜ invoke>` 块里 */
    private var inBlock = 0

    private val dsmlPrefix = "\uFF5C\uFF5CDSML\uFF5C\uFF5C"
    private val dsmlTagStart = "<$dsmlPrefix"
    private val dsmlInvokeClose = "</$dsmlPrefix invoke>"

    private fun isPrefixOfAny(s: String): Boolean {
        val cands = listOf("<tool_call", "<toolcall", "</tool_call", "</toolcall", dsmlTagStart, "</$dsmlPrefix", dsmlPrefix)
        return cands.any { it.startsWith(s) }
    }

    fun feed(text: String): String {
        if (text.isEmpty()) return ""
        pending.append(text)
        val out = StringBuilder()
        var guard = 0
        while (pending.isNotEmpty() && guard++ < 10000) {
            if (inBlock == 1) {
                val s = pending.toString()
                val close = minOf(
                    s.indexOf("</tool_call>", ignoreCase = true).let { if (it < 0) Int.MAX_VALUE else it },
                    s.indexOf("</toolcall>", ignoreCase = true).let { if (it < 0) Int.MAX_VALUE else it },
                ).let { if (it == Int.MAX_VALUE) -1 else it }
                val dsml = s.indexOf(dsmlTagStart)
                if (close >= 0 && (dsml < 0 || close < dsml)) {
                    // 收尾可能是 </tool_call> 或 </toolcall>（长度差 1），必须按实际匹配的那种算长度，
                    // 否则会残留一个 '>' 漏给客户端（2027-01-01 自查）
                    val isLong = s.startsWith("</tool_call>", close, ignoreCase = true)
                    pending.delete(0, close + if (isLong) "</tool_call>".length else "</toolcall>".length)
                    inBlock = 0
                    continue
                }
                if (dsml >= 0) {
                    // 上游常见：<tool_call>{json} 后面直接跟 DSML 收尾标签
                    pending.delete(0, dsml)
                    inBlock = 0
                    continue
                }
                // 还没看到收尾：丢掉内容，只留可能是半个收尾标记的尾巴
                val keep = maxOf("</tool_call>".length, dsmlTagStart.length) - 1
                if (pending.length > keep) pending.delete(0, pending.length - keep)
                break
            }
            if (inBlock == 2) {
                val s = pending.toString()
                val close = s.indexOf(dsmlInvokeClose)
                if (close >= 0) {
                    pending.delete(0, close + dsmlInvokeClose.length)
                    inBlock = 0
                    continue
                }
                val keep = dsmlInvokeClose.length - 1
                if (pending.length > keep) pending.delete(0, pending.length - keep)
                break
            }

            // 正常态：找最早的 '<'
            val s = pending.toString()
            val lt = s.indexOf('<')
            if (lt < 0) {
                out.append(s)
                pending.setLength(0)
                break
            }
            if (lt > 0) {
                out.append(s, 0, lt)
                pending.delete(0, lt)
                continue
            }
            // 现在 pending 以 '<' 开头
            val lower = s.lowercase()
            when {
                lower.startsWith("<tool_call") || lower.startsWith("<toolcall") -> {
                    val gt = s.indexOf('>')
                    if (gt < 0) break            // 标签还没收完，压着等
                    pending.delete(0, gt + 1)
                    inBlock = 1
                    continue
                }
                lower.startsWith("</tool_call") || lower.startsWith("</toolcall") -> {
                    val gt = s.indexOf('>')
                    if (gt < 0) break
                    pending.delete(0, gt + 1)
                    continue
                }
                s.startsWith("</$dsmlPrefix") || s.startsWith(dsmlTagStart) -> {
                    val gt = s.indexOf('>')
                    if (gt < 0) break
                    val tag = s.substring(0, gt + 1)
                    pending.delete(0, gt + 1)
                    if (Regex("\\binvoke\\b").containsMatchIn(tag) && !tag.startsWith("</")) {
                        inBlock = 2
                    }
                    continue
                }
                isPrefixOfAny(s) -> break        // 可能是被拆开的标记开头，等下一个 chunk
                else -> {
                    out.append('<')
                    pending.delete(0, 1)
                    continue
                }
            }
        }
        return out.toString()
    }

    /** 流结束：块内残留直接丢弃；正常态把缓冲吐出来。 */
    fun finish(): String {
        if (inBlock != 0) {
            pending.setLength(0)
            inBlock = 0
            return ""
        }
        val rest = pending.toString()
        pending.setLength(0)
        return rest
    }
}

/**
 * SSE 层：把上游 SSE 行里的 `delta.content` 过一遍 [MarvisContentSanitizer]。
 * 丢掉 content 后变成空 delta 的行直接不发（避免客户端收一堆空帧）。
 */
class MarvisSseSanitizer {
    private val san = MarvisContentSanitizer()
    private var chunkId = ""

    fun handle(line: String): List<String> {
        if (!line.startsWith("data:")) return listOf(line)
        val payload = line.substring(5).trim()
        if (payload == "[DONE]") {
            val rest = san.finish()
            val out = ArrayList<String>()
            if (rest.isNotEmpty()) out.add(restContentChunk(rest))
            out.add(line)
            return out
        }
        val json = runCatching { JsonParser.parseString(payload).asJsonObject }.getOrNull() ?: return listOf(line)
        json.str("id").takeIf { it.isNotEmpty() }?.let { chunkId = it }
        val choices = json.arrayOrNull("choices") ?: return listOf(line)
        var touched = false
        for (c in choices) {
            val choice = c.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val delta = choice.objOrNull("delta") ?: continue
            val contentEl = delta.get("content") ?: continue
            if (!contentEl.isJsonPrimitive || !contentEl.asJsonPrimitive.isString) continue
            val cleaned = san.feed(contentEl.asString)
            if (cleaned == contentEl.asString) continue
            touched = true
            if (cleaned.isEmpty()) delta.remove("content") else delta.addProperty("content", cleaned)
        }
        if (!touched) return listOf(line)
        val hasSomething = choices.any { el ->
            val o = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@any false
            val fr = o.get("finish_reason")
            val finished = fr != null && !fr.isJsonNull && fr.isJsonPrimitive && fr.asString.isNotEmpty()
            (o.objOrNull("delta")?.size() ?: 0) > 0 || finished
        }
        return if (hasSomething) listOf("data: $json\n\n") else emptyList()
    }

    /** 流结束时把压住的尾巴补发。 */
    fun finish(): List<String> = emptyList()

    private fun restContentChunk(text: String): String {
        val chunk = com.google.gson.JsonObject().apply {
            addProperty("id", chunkId.ifEmpty { "chatcmpl-marvis-sanitized" })
            addProperty("object", "chat.completion.chunk")
            add("choices", com.google.gson.JsonArray().apply {
                add(com.google.gson.JsonObject().apply {
                    addProperty("index", 0)
                    add("delta", com.google.gson.JsonObject().apply { addProperty("content", text) })
                    add("finish_reason", com.google.gson.JsonNull.INSTANCE)
                })
            })
        }
        return "data: $chunk\n\n"
    }
}
