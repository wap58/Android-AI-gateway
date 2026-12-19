package dev.aigw.core.provider.lingxi

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * OpenAI 请求体 → 灵犀 `completions` 请求体。
 *
 * 上游只吃一个扁平的 `question` 字段，**没有 messages 数组**，
 * 所以多轮上下文只能自己拼成一段带角色的文本。
 *
 * ## ★ 2026-12-18 修复「复读机」
 * 旧实现把拼好的全文直接 `take(60000)` 字符从**尾部**截断：
 * 真实请求（DeepSeek Harness）system 提示词就有 7.6 万字符，拼完 7.8 万字符，
 * 截断把**最后的当前提问**整个切掉了 → 模型只看到半截历史，只能接着复读前文。
 *
 * 现在按**字节预算**从后往前裁剪：
 *   1. 当前用户提问（最后一条 user）永远保留在最末；
 *   2. system 段落优先保留（过长时掐头保留头尾）；
 *   3. 历史从最新往回加，装不下就丢最旧的（并标注省略了几条）；
 *   4. 最后只做「从头部删」的兜底，绝不再从尾部切掉当前提问。
 */
internal object LingxiPrompt {

    private const val MAX_HISTORY_ITEMS = 200

    /** 单条历史消息上限（字节）：超了掐头去尾，避免一条巨贴把整轮挤爆。 */
    private const val MAX_MESSAGE_BYTES = 48 * 1024

    /** 总预算（字节）。上游 token 上限约 150K，中文 ~1 字 ≈ 1.5 token，按字节保守取 300KB。 */
    private const val MAX_PROMPT_BYTES = 300 * 1024

    /** system 段最多占用的字节（留出一半给历史与当前提问）。 */
    private const val MAX_SYSTEM_BYTES = 120 * 1024

    /** 「历史已压缩」标记预留字节（见 build 的历史段）。 */
    private const val COMPRESSED_NOTE_RESERVE = 160

    /**
     * 把 OpenAI 的 messages 拼成一段对话文本（**已按预算裁剪**）。
     *
     * 返回的文本保证以当前提问结尾；超预算时丢弃的是最旧的历史。
     */
    fun build(messages: JsonArray?): String {
        if (messages == null || messages.isEmpty) return "你好"

        val items = messages.toList()
            .takeLast(MAX_HISTORY_ITEMS)
            .mapNotNull { el ->
                val m = runCatching { el.asJsonObject }.getOrNull() ?: return@mapNotNull null
                val role = m.str("role").ifEmpty { "user" }
                // ★ 工具调用要写进文本：assistant.tool_calls（信封）+ tool 结果。
                //   不写的话模型下一轮看不到「自己刚调过什么、结果如何」→ 反复重调或复读。
                val raw = contentOf(m)
                val text = when (role) {
                    "assistant" -> renderAssistant(raw, m)
                    "tool", "function" -> {
                        val name = m.str("name").ifEmpty { m.str("tool_call_id") }.ifEmpty { "tool" }
                        "Tool ($name): $raw"
                    }
                    else -> raw
                }
                if (text.isEmpty()) null else role to text
            }

        if (items.isEmpty()) return "你好"

        // 单轮：直接用；超预算时只从头部裁（保留尾部，提问/报错通常在末尾）
        if (items.size == 1) return trimKeepingTail(items[0].second)

        val lastUserIndex = items.indexOfLast { it.first == "user" }
        if (lastUserIndex < 0) {
            // 没有 user 消息（少见）：整段拼接，过预算时只裁头部保住末尾
            val all = items.joinToString("\n\n") { label(it.first, it.second) }
            return trimKeepingTail(all)
        }

        val current = items[lastUserIndex].second
        val historyAll = items.take(lastUserIndex)
        // ★ 最后一条 user 之后还有消息（assistant 尾巴 / 工具结果）：旧实现直接丢弃，
        //   模型看不到自己刚说的那句 → 接着重复。这里把尾巴作为「继续」接在末尾。
        val trailing = items.drop(lastUserIndex + 1)
        val tailSection = if (trailing.isEmpty()) "" else buildString {
            append("\n\n")
            append(trailing.joinToString("\n\n") { label(it.first, it.second) })
            append("\n\n（请基于以上内容继续回答。）")
        }

        // system/developer 抽出来放最前（[System: ...]），不进历史顺序里
        val systemTexts = historyAll
            .filter { it.first == "system" || it.first == "developer" }
            .map { it.second.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        val history = historyAll.filter { it.first != "system" && it.first != "developer" }

        val currentSection = "User: $current$tailSection"
        val currentBytes = byteLen(currentSection)

        // 预算是硬上限：当前提问自己就超了 → 掐当前提问的头（保留尾部，问题一般在中后段）
        val fixedCurrent = if (currentBytes > MAX_PROMPT_BYTES) {
            headTailBytes(currentSection, MAX_PROMPT_BYTES)
        } else {
            currentSection
        }
        val fixedCurrentBytes = byteLen(fixedCurrent)

        var remaining = MAX_PROMPT_BYTES - fixedCurrentBytes

        // 1) system 段（优先保留，最多 MAX_SYSTEM_BYTES）
        var systemSection = ""
        if (systemTexts.isNotEmpty()) {
            var body = systemTexts.joinToString("\n\n")
            val budget = minOf(MAX_SYSTEM_BYTES, remaining)
            if (budget > 0) {
                if (byteLen(body) > budget) body = headTailBytes(body, budget - 8) + "\n…"
                systemSection = "SYSTEM:\n$body"
                remaining = (remaining - byteLen(systemSection) - 2).coerceAtLeast(0)
            }
        }

        // 2) 历史：从最新往回加，装不下就丢最旧的
        //    ★ 先给「历史已压缩」标记预留 ~160 字节：否则标记本身会把总长顶出预算。
        val kept = ArrayList<String>()
        var dropped = 0
        var used = 0
        remaining = (remaining - COMPRESSED_NOTE_RESERVE).coerceAtLeast(0)
        for (i in history.indices.reversed()) {
            val (role, text) = history[i]
            var line = label(role, text)
            if (byteLen(line) > MAX_MESSAGE_BYTES) line = headTailBytes(line, MAX_MESSAGE_BYTES)
            val need = byteLen(line) + 2
            if (used + need > remaining) {
                dropped = i + 1
                break
            }
            kept.add(line)
            used += need
        }
        kept.reverse()

        val sections = ArrayList<String>()
        if (systemSection.isNotEmpty()) sections.add(systemSection)
        if (dropped > 0 || (history.isNotEmpty() && kept.isEmpty())) {
            sections.add("[历史已压缩：更早的 $dropped 条消息已省略（上游单次请求长度上限）]")
        }
        if (kept.isNotEmpty()) sections.add(kept.joinToString("\n\n"))
        sections.add(fixedCurrent)

        return sections.joinToString("\n\n")
    }

    /**
     * assistant 消息的文本渲染：正文 + `tool_calls` 转成信封块（与网页版提示词桥同一语法）。
     *
     * tool_calls 里的 arguments 可能是字符串也可能是对象，统一成 JSON 文本。
     */
    private fun renderAssistant(text: String, m: JsonObject): String {
        val calls = m.get("tool_calls")?.takeIf { it.isJsonArray }?.asJsonArray ?: return text
        if (calls.size() == 0) return text
        val arr = JsonArray()
        for (el in calls) {
            val co = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val fn = co.get("function")?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val name = fn.get("name")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            if (name.isEmpty()) continue
            val args = fn.get("arguments")
            val obj = JsonObject()
            obj.addProperty("name", name)
            if (args != null) {
                if (args.isJsonPrimitive) {
                    val p = runCatching { JsonParser.parseString(args.asString).asJsonObject }.getOrNull()
                    if (p != null) obj.add("parameters", p) else obj.addProperty("parameters", args.asString)
                } else {
                    obj.add("parameters", args)
                }
            }
            arr.add(obj)
        }
        if (arr.size() == 0) return text
        val block = LingxiToolBridge.TOOL_CALL_BEGIN + arr.toString() + LingxiToolBridge.TOOL_CALL_END
        return if (text.isEmpty()) block else text + "\n" + block
    }

    private fun label(role: String, text: String): String = when (role) {
        "system", "developer" -> "[System: $text]"
        "assistant" -> "Assistant: $text"
        "tool", "function" -> text
        else -> "User: $text"
    }

    /** content 可以是字符串，也可以是 `[{type:text,text:...}]` 数组。 */
    private fun contentOf(m: JsonObject): String {
        val c = m.get("content") ?: return ""
        if (c.isJsonPrimitive) {
            return runCatching { c.asString }.getOrDefault("")
        }
        if (c.isJsonArray) {
            val sb = StringBuilder()
            c.asJsonArray.forEach { part ->
                val p = runCatching { part.asJsonObject }.getOrNull() ?: return@forEach
                val type = p.str("type").lowercase()
                // ★ 2026-12-19：图片 part **不能直接丢**（旧实现只取 text → 模型完全不知道有图，
                //   于是「你看不到图」；而把 image_url 原样发给上游会 400）。
                //   改成一句占位说明（对照 magpie-wps-lingxi 的 dropImageParts）。
                if (type in IMAGE_PART_TYPES) {
                    if (sb.isNotEmpty()) sb.append('\n')
                    sb.append("[用户附了一张图片；当前通道不支持图片输入，看不到图片内容]")
                    return@forEach
                }
                if (type == "text" || type.isEmpty()) sb.append(p.str("text"))
                else {
                    val t = p.str("text")
                    if (t.isNotEmpty()) sb.append(t)
                }
            }
            return sb.toString()
        }
        return ""
    }

    /**
     * 构造上游请求体。
     *
     * 带上 `expect_model`（指定到具体模型；不带时上游可能走默认模型）、
     * `thinking: "auto"`、`with_mcp/with_expert: false`（对照 magpie 的 makePayload）。
     */
    fun payload(question: String, model: String, reasoningEffort: String = ""): String {
        val body = JsonObject().apply {
            addProperty("question", question)
            addProperty("model", model)
            addProperty("expect_model", model)
            addProperty("thinking", "auto")
            addProperty("with_mcp", false)
            addProperty("with_expert", false)
            val effort = when (reasoningEffort.trim().lowercase()) {
                "low", "minimal" -> "0"
                "medium", "high" -> "1"
                "max" -> "2"
                "0", "1", "2" -> reasoningEffort.trim()
                else -> ""
            }
            if (effort.isNotEmpty()) addProperty("reasoning_effort", effort)
            add("user_input", JsonObject().apply { addProperty("text", question) })
        }
        return body.toString()
    }

    /** 从 OpenAI 请求体里取 reasoning_effort（缺省空串）。 */
    fun effortOf(openAiBody: String): String = runCatching {
        JsonParser.parseString(openAiBody).asJsonObject.get("reasoning_effort")?.asString.orEmpty()
    }.getOrDefault("")

    /**
     * 图片/生图类请求的**硬拒绝**判定（2026-12-18 用户要求：灵犀不支持文生图、图生文、图生图，
     * 直接写死拒绝 —— 实测带图轮之后模型会把工具信封当正文吐，全是乱码）。
     *
     * 两种形态都要拦：
     * 1. 结构化图片 part（`image_url` / `image` / `input_image` / `file`）；
     * 2. Minis 客户端把图片降级成的文本占位（`[attached image: ...]` / `[Image attached at ...]`）——
     *    它已经在请求里了，模型看到"有图"就会尝试去 OCR/分析，进而触发乱码。
     *
     * @return 非空表示应拒绝（文案直接回给客户端）；null 表示可以正常对话。
     */
    fun imageRejectReason(openAiBody: String): String? {
        val root = runCatching { JsonParser.parseString(openAiBody).asJsonObject }.getOrNull() ?: return null
        val msgs = root.get("messages")?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
        // ★ 只查**本轮**（最后一条 user 消息）：历史消息里的图片占位被永久保留，
        //   若扫全量（原实现），只要这一段对话曾发过一次图，之后每一轮都会被 400 拒 →
        //   「给它说任何东西都是 400」（2026-12-18 用户实测）。
        val lastUser = findLastUser(msgs) ?: return null
        if (containsImage(lastUser)) {
            return "WPS 灵犀不支持图像输入/输出（文生图、图生文、图生图都没有），请去掉图片后重试"
        }
        return null
    }

    /** 从后往前找最后一条带 role=user 的消息（工具轮里 user 后面可能还有 tool）。 */
    private fun findLastUser(msgs: JsonArray): JsonObject? {
        for (i in msgs.size() - 1 downTo 0) {
            val m = runCatching { msgs.get(i).asJsonObject }.getOrNull() ?: continue
            val role = m.str("role")
            if (role == "user") return m
        }
        return null
    }

    private fun containsImage(m: JsonObject): Boolean {
        val content = m.get("content") ?: return false
        if (content.isJsonArray) {
            for (part in content.asJsonArray) {
                val p = part.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val type = p.get("type")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty().lowercase()
                if (type in IMAGE_PART_TYPES) return true
                if (hasImageMarker(p.str("text"))) return true
            }
            return false
        }
        if (content.isJsonPrimitive) return hasImageMarker(content.asString)
        return false
    }

    private val IMAGE_PART_TYPES = setOf("image_url", "image", "input_image", "input_file", "file")

    private fun hasImageMarker(text: String): Boolean =
        text.contains("[attached image:", ignoreCase = true) ||
            text.contains("[Image attached at", ignoreCase = true)

    /** 从 OpenAI 请求体里取模型名并剥掉网关前缀（`wps-lingxi/`、`lingxi-`）。 */
    fun modelOf(openAiBody: String): String {
        val raw = runCatching {
            JsonParser.parseString(openAiBody).asJsonObject.get("model")?.asString.orEmpty()
        }.getOrDefault("")

        val stripped = raw
            .substringAfterLast('/')
            .removePrefix("lingxi-")
            .trim()

        return if (stripped.isEmpty() || stripped == "default") {
            LingxiConstants.DEFAULT_MODEL
        } else {
            stripped
        }
    }

    /** 调用方要不要流式。 */
    fun isStreaming(openAiBody: String): Boolean = runCatching {
        val o = JsonParser.parseString(openAiBody).asJsonObject
        val s = o.get("stream")
        s != null && !s.isJsonNull && s.asBoolean
    }.getOrDefault(false)

    // ------------------------------------------------------------------ 字节工具

    private fun byteLen(s: String): Int = s.toByteArray(Charsets.UTF_8).size

    /**
     * 把字符串压到 maxBytes 内：保留头尾（头占 30%，尾占 70%）。
     *
     * 为什么要留尾：提问/报错通常落在末尾，只留头会把真正的问题丢掉。
     */
    private fun headTailBytes(s: String, maxBytes: Int): String {
        if (maxBytes <= 16) return ""
        if (byteLen(s) <= maxBytes) return s
        val ELLIPSIS_BYTES = 3 // '…' 在 UTF-8 里是 E2 80 A6（3 字节），预算是字节数必须扣掉
        val headBudget = (maxBytes * 30) / 100
        val tailBudget = maxBytes - headBudget - ELLIPSIS_BYTES
        val head = takeHeadBytes(s, headBudget)
        val tail = takeTailBytes(s, tailBudget)
        return head + "…" + tail
    }

    private fun takeHeadBytes(s: String, budget: Int): String {
        val b = s.toByteArray(Charsets.UTF_8)
        if (b.size <= budget) return s
        // 不在多字节字符中间切断
        var n = budget
        while (n > 0 && (b[n].toInt() and 0xC0) == 0x80) n--
        return String(b, 0, n, Charsets.UTF_8)
    }

    private fun takeTailBytes(s: String, budget: Int): String {
        val b = s.toByteArray(Charsets.UTF_8)
        if (b.size <= budget) return s
        var start = b.size - budget
        while (start < b.size && (b[start].toInt() and 0xC0) == 0x80) start++
        return String(b, start, b.size - start, Charsets.UTF_8)
    }

    /** 兜底：整段过预算时只从头部删（保住末尾的当前提问）。 */
    private fun trimKeepingTail(s: String): String =
        if (byteLen(s) <= MAX_PROMPT_BYTES) s else takeTailBytes(s, MAX_PROMPT_BYTES)
}

/** Gson 取字符串的小工具（缺键或 null 都返回空串）。 */
private fun JsonObject.str(key: String): String = runCatching {
    get(key)?.takeIf { !it.isJsonNull }?.asString.orEmpty()
}.getOrDefault("")
