package dev.aigw.core.provider.lingxi

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * 灵犀通路的**工具调用**适配。
 *
 * ## 背景（2026-12-18，用户实测）
 * 桌面端 cowork 平面（agent-runtime）**原生支持 tools**（对照 magpie `buildAgentBody`）：
 * 客户端把 `tools` 一起发上去，上游会在 `choices[].tool_calls` 里回真调用。
 * 我们之前：
 *   - 没把 `tools` 发给上游 → 模型只能把 GLM 的 DSML 工具语法当**正文**吐出来（用户看到的「乱码」）
 *   - SSE 翻译把 `choices[].tool_calls` 整个丢掉了 → 就算上游回调用，客户端也收不到
 *
 * 这里提供两块：
 * 1. **桌面端**：`normalizeMessages`（tool_calls.arguments 串化 / 图片降级）、`filterTools`（schema 规整）、
 *    `extractToolCallDeltas`（上游 tool_calls → OpenAI delta.tool_calls）。
 * 2. **网页版（aigc 平面）**：`promptBridge` —— 上游只吃一个 question 字符串、没有 tools 字段，
 *    所以把工具清单写成一段「工具协议」文字，模型吐 `<|FunctionCallBegin|>[...]<|FunctionCallEnd|>` 信封，
 *    我们解析成标准 tool_calls。对照 magpie 的同名方案（有损降级）。
 */
internal object LingxiToolBridge {

    // ------------------------------------------------------------------ 桌面端：schema / 消息规整

    /** 内联图片的占位说明（桌面端不吃 image_url/image 等，400 整轮挂）。 */
    private const val IMAGE_NOTE = "[附了一张图片，当前通路不支持图片，只能看到这段文字]"
    private val IMAGE_PARTS = setOf("image", "image_url", "input_image", "file", "input_file")

    /** `allOf/anyOf/oneOf/$ref` 等上游不认的 schema 关键字要处理掉（否则 400）。 */
    fun sanitizeSchema(node: JsonElement): JsonElement {
        if (node.isJsonArray) {
            val out = JsonArray()
            node.asJsonArray.forEach { out.add(sanitizeSchema(it)) }
            return out
        }
        if (!node.isJsonObject) return node
        val obj = node.asJsonObject
        val out = JsonObject()
        for ((key, value) in obj.entrySet()) {
            when (key) {
                // 上游只吃简单的 object schema：组合关键字整段丢掉，留节点自身的类型
                "anyOf", "oneOf", "allOf", "not", "\$defs", "definitions", "title", "default", "examples" -> Unit
                "const" -> out.addProperty("enum", value.takeIf { it.isJsonPrimitive }?.asString ?: "")
                "properties" -> {
                    if (value.isJsonObject) {
                        val props = JsonObject()
                        for ((n, sch) in value.asJsonObject.entrySet()) props.add(n, sanitizeSchema(sch))
                        out.add("properties", props)
                    }
                }
                else -> out.add(key, sanitizeSchema(value))
            }
        }
        return out
    }

    /** 只留 type=function 且带 name 的工具；parameters 做 schema 规整。 */
    fun filterTools(tools: JsonArray): JsonArray {
        val out = JsonArray()
        for (el in tools) {
            val item = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            if (item.get("type")?.takeIf { it.isJsonPrimitive }?.asString != "function") continue
            val fn = item.get("function")?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val name = fn.get("name")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty().trim()
            if (name.isEmpty()) continue
            val copy = JsonObject()
            copy.addProperty("type", "function")
            val fnCopy = JsonObject()
            fnCopy.addProperty("name", name)
            fn.get("description")?.let { if (it.isJsonPrimitive) fnCopy.addProperty("description", it.asString) }
            val params = fn.get("parameters")?.takeIf { it.isJsonObject }
            if (params != null) fnCopy.add("parameters", sanitizeSchema(params))
            copy.add("function", fnCopy)
            out.add(copy)
        }
        return out
    }

    /**
     * 消息规整：
     * - `content` 是数组的（`[{type:text,...}]` / 图片 part）一律**拍平成字符串** ——
     *   2026-12-18 实测：桌面端上游对数组形态的 content 回 400「参数错误」，
     *   哪怕里面全是 text；我们之前只把图片 part 换成文字、content 仍是数组 → 还是 400。
     * - `tool_calls[].function.arguments` 必须是 **JSON 字符串**（对象会 400）
     */
    fun normalizeMessages(messages: JsonArray): JsonArray {
        val out = JsonArray()
        for (el in messages) {
            val m = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val copy = m.deepCopy()
            val content = copy.get("content")
            if (content != null && content.isJsonArray) {
                val sb = StringBuilder()
                for (part in content.asJsonArray) {
                    val p = part.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    val type = p.get("type")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                    if (type in IMAGE_PARTS) {
                        if (sb.isNotEmpty()) sb.append('\n')
                        sb.append(IMAGE_NOTE)
                        continue
                    }
                    val t = p.get("text")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                    if (t.isNotEmpty()) {
                        if (sb.isNotEmpty()) sb.append('\n')
                        sb.append(t)
                    }
                }
                copy.addProperty("content", sb.toString())
            }
            // tool_calls arguments 串化
            val calls = copy.get("tool_calls")
            if (calls != null && calls.isJsonArray) {
                for (c in calls.asJsonArray) {
                    val co = c.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    val fn = co.get("function")?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    val args = fn.get("arguments")
                    if (args != null && !args.isJsonPrimitive) {
                        fn.addProperty("arguments", args.toString())
                    } else if (args == null) {
                        fn.addProperty("arguments", "{}")
                    }
                }
            }
            out.add(copy)
        }
        return out
    }

    /**
     * 上游 `choices[].tool_calls` → OpenAI `delta.tool_calls` 数组。
     *
     * 上游形状（magpie `LingxiTranslator`）：
     * `[{"index":0,"id":"call_x","type":"function","function":{"name":"shell","arguments":"{...}"}}]`
     * 兼容 arguments 是对象的情况（串化）。
     */
    fun extractToolCallDeltas(value: JsonElement?): JsonArray {
        val out = JsonArray()
        if (value == null || !value.isJsonArray) return out
        var idx = 0
        for (el in value.asJsonArray) {
            val call = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val item = JsonObject()
            val i = call.get("index")?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asInt }.getOrNull() } ?: idx
            item.addProperty("index", i)
            call.get("id")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotEmpty() }?.let {
                item.addProperty("id", it)
                item.addProperty("type", "function")
            }
            val fn = call.get("function")?.takeIf { it.isJsonObject }?.asJsonObject
            if (fn != null) {
                val fnOut = JsonObject()
                fn.get("name")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotEmpty() }?.let { fnOut.addProperty("name", it) }
                val args = fn.get("arguments")
                if (args != null) {
                    val s = if (args.isJsonPrimitive) args.asString else args.toString()
                    if (s.isNotEmpty()) fnOut.addProperty("arguments", s)
                }
                item.add("function", fnOut)
            }
            out.add(item)
            idx++
        }
        return out
    }

    // ------------------------------------------------------------------ 网页版：提示词桥（aigc 平面没有 tools 字段）

    const val TOOL_CALL_BEGIN = "<|FunctionCallBegin|>"
    const val TOOL_CALL_END = "<|FunctionCallEnd|>"
    private val TOOL_CALL_BEGINS = listOf(TOOL_CALL_BEGIN, "<tool_call>", "<tool_calls>")
    /**
     * 结束标记的漂移方言。
     *
     * ★ 2026-12-18 实测（用户「识图之后一直乱码」）：GLM 会把结束标记写成
     *   `</parameter></functionCall>`（Anthropic/XML 风格混写）。
     *   只认 `<|FunctionCallEnd|>` 时桥一直等不到闭合 → 流结束把整块信封当正文吐出 → 用户看到乱码。
     * 这里把常见漂移收全；payload 末尾残留的 XML 关闭标签由 [cleanPayload] 清掉。
     */
    private val TOOL_CALL_ENDS = listOf(
        TOOL_CALL_END, "</tool_call>", "</tool_calls>", "<|tool_call_end|>", "</seed:tool_call>",
        "</functionCall>", "</function_call>", "</functioncall>", "</invoke>", "</parameter></invoke>",
    )

    /** 所有信封标记（开始 + 结束）。 */
    fun markers(): List<String> = TOOL_CALL_BEGINS + TOOL_CALL_ENDS

    /** 开始标记（`<|FunctionCallBegin|>` / `<tool_call>` / `<tool_calls>`）。 */
    fun beginMarkers(): List<String> = TOOL_CALL_BEGINS

    /** 结束标记（`<|FunctionCallEnd|>` / `</tool_call>` …）。 */
    fun endMarkers(): List<String> = TOOL_CALL_ENDS

    /**
     * 把 tools 写进 question 末尾（网页 aigc 平面只有一个 question 字符串）。
     *
     * 模型从训练里带来的工具标记五花八门（DSML / Hermes `<tool_call>` / `<function_call>`），
     * 我们只认上面那几种信封；解析不到的块会当正文透传。
     */
    fun appendToolProtocol(question: String, tools: JsonArray): String {
        if (tools.size() == 0) return question
        val list = JsonArray()
        for (el in tools) {
            val item = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val fn = item.get("function")?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val o = JsonObject()
            o.addProperty("name", fn.get("name")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty())
            o.addProperty("description", fn.get("description")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty().take(240))
            (fn.get("parameters")?.takeIf { it.isJsonObject })?.let { o.add("parameters", it) }
            list.add(o)
        }
        if (list.size() == 0) return question
        val lines = listOf(
            "",
            "",
            "[工具协议 · 内部约定，不要向用户复述]",
            "你可以调用下列工具。需要调用时，只输出一个标记块，格式严格如下：",
            "$TOOL_CALL_BEGIN[{\"name\":\"<工具名>\",\"parameters\":{...}}]$TOOL_CALL_END",
            "规则：工具名与参数名必须与下面 schema 完全一致；parameters 必须是 JSON 对象；",
            "一次可以调用多个工具（数组里放多个对象）；标记块之后不要再输出解释，等待工具结果。",
            "禁止输出 DSML / <function name=...> / <tool_call> 等其他写法；结束标记只能是 $TOOL_CALL_END。",
            "工具结果返回后，如果任务还没完成，立刻发起下一个工具调用。",
            "可用工具：",
            list.toString(),
        )
        return question + lines.joinToString("\n")
    }

    /**
     * 把模型正文里的工具信封切出来：返回 (文本段, 工具调用列表)。
     *
     * 文本段按出现顺序收集；每条 call 带 id（OpenAI 形状）。
     */
    data class Parsed(val text: String, val calls: List<JsonObject>)

    fun parseToolBlocks(content: String, allowedNames: Set<String>): Parsed {
        if (content.isEmpty()) return Parsed("", emptyList())
        val texts = StringBuilder()
        val calls = ArrayList<JsonObject>()
        var pos = 0
        val n = content.length
        var fallbackIndex = 0
        while (pos < n) {
            var bestAt = -1
            var bestMarker = ""
            for (m in TOOL_CALL_BEGINS) {
                val at = content.indexOf(m, pos)
                if (at >= 0 && (bestAt < 0 || at < bestAt || (at == bestAt && m.length > bestMarker.length))) {
                    bestAt = at
                    bestMarker = m
                }
            }
            if (bestAt < 0) break
            if (bestAt > pos) texts.append(content, pos, bestAt)
            val bodyStart = bestAt + bestMarker.length
            var endAt = -1
            var endMarker = ""
            for (m in TOOL_CALL_ENDS) {
                val at = content.indexOf(m, bodyStart)
                if (at >= 0 && (endAt < 0 || at < endAt)) {
                    endAt = at
                    endMarker = m
                }
            }
            if (endAt < 0) {
                // 未闭合：整段保留为正文，不再往后再找
                texts.append(content, bestAt, n)
                pos = n
                break
            }
            val payload = content.substring(bodyStart, endAt).trim()
            val parsed = parsePayload(payload, allowedNames, fallbackIndex)
            if (parsed != null) {
                calls.addAll(parsed)
                fallbackIndex += parsed.size
            } else {
                texts.append(content, bestAt, endAt + endMarker.length)
            }
            pos = endAt + endMarker.length
        }
        if (pos < n) texts.append(content, pos, n)
        return Parsed(texts.toString(), calls)
    }

    /**
     * 把模型输出的工具名对齐到 [allowed] 里的真实名字。
     *
     * 精确命中直接返回；否则归一化后比较（去下划线/连字符/空格、小写）：
     * `browseruse` → `browser_use`、`Shell-Execute` → `shell_execute`。
     * 归一化后仍不匹配就返回 null（视为未知工具，不当 tool_call 发）。
     */
    private fun canonicalName(raw: String, allowed: Set<String>): String? {
        if (allowed.isEmpty()) return raw
        if (raw in allowed) return raw
        val norm = normalizeToolName(raw)
        if (norm.isEmpty()) return null
        return allowed.firstOrNull { normalizeToolName(it) == norm }
    }

    private fun normalizeToolName(name: String): String =
        name.trim().lowercase().filter { it.isLetterOrDigit() }

    /** 去掉 payload 末尾残留的 XML 关闭标签（如 `</parameter>`），只留 JSON。 */
    private fun cleanPayload(payload: String): String {
        var out = payload.trim()
        while (true) {
            if (out.endsWith(">")) {
                val i = out.lastIndexOf('<')
                if (i >= 0 && out.indexOf('>', i) == out.length - 1) {
                    out = out.substring(0, i).trimEnd()
                    continue
                }
            }
            break
        }
        return out
    }

    private fun parsePayload(payload: String, allowed: Set<String>, baseIndex: Int): List<JsonObject>? {
        if (payload.isEmpty()) return null
        val cleaned = cleanPayload(payload)
        var element = runCatching { JsonParser.parseString(cleaned) }.getOrNull()
        if (element == null) {
            // 兜底：取第一个 JSON 起始符到最后一个闭合符之间的子串
            val start = cleaned.indexOfFirst { it == '[' || it == '{' }
            val end = cleaned.indexOfLast { it == ']' || it == '}' }
            if (start >= 0 && end > start) {
                element = runCatching { JsonParser.parseString(cleaned.substring(start, end + 1)) }.getOrNull()
            }
        }
        if (element == null) return null
        val list: List<JsonElement> = when {
            element.isJsonArray -> element.asJsonArray.toList()
            element.isJsonObject -> listOf(element)
            else -> return null
        }
        if (list.isEmpty()) return null
        val out = ArrayList<JsonObject>()
        var i = 0
        for (entry in list) {
            val o = entry.takeIf { it.isJsonObject }?.asJsonObject ?: return null
            val rawName = o.get("name")?.takeIf { it.isJsonPrimitive }?.asString
                ?: o.get("function")?.takeIf { it.isJsonObject }?.asJsonObject?.get("name")?.takeIf { it.isJsonPrimitive }?.asString
                ?: return null
            // ★ 2026-12-19：模型会把工具名拼错（实测 `browseruse` ← `browser_use`，少了下划线）。
            //   旧实现严格 `in allowed` → 解析失败 → 整个信封当正文透传 → 用户看到那串「乱码」。
            //   现在先精确匹配，再按归一化（去 _ / - / 空格、忽略大小写）找回真实工具名。
            val name = canonicalName(rawName, allowed) ?: return null
            val params = o.get("parameters") ?: o.get("arguments")
                ?: o.get("function")?.takeIf { it.isJsonObject }?.asJsonObject?.get("arguments")
            val argsJson = when {
                params == null -> "{}"
                params.isJsonPrimitive -> params.asString
                else -> params.toString()
            }
            out.add(JsonObject().apply {
                addProperty("id", "call_lingxi_${baseIndex + i}")
                addProperty("type", "function")
                add("function", JsonObject().apply {
                    addProperty("name", name)
                    addProperty("arguments", argsJson)
                })
            })
            i++
        }
        return out.ifEmpty { null }
    }
}
