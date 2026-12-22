package dev.aigw.core.provider.doubaowork

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * 豆包工作（www.doubao.com 电脑版）的**协议转换**：
 * OpenAI chat 请求 → 上游 `/chat/completion` payload；上游 SSE 事件 → 文本增量。
 *
 * 对照 `niyouqianma/doubaowork2api` 的 `protocol.py` / `upstream_text.py`。
 */
internal object DoubaoWorkProtocol {

    // ------------------------------------------------------------------ 请求体

    /** 豆包单条消息上限（对照 All-in：MAX_CHARS=262144 / SAFE_CHARS=240000）。 */
    const val MAX_PROMPT_CHARS = 262_144
    const val SAFE_PROMPT_CHARS = 240_000

    /**
     * 超长兜底压缩（对照 All-in compactPayload）：只留最近 [keep] 条消息、
     * 单条截断到 [msgLimit]、指令截断到 [instLimit]、工具描述截断、工具数上限 [toolLimit]。
     */
    fun compactPrompt(
        messages: JsonArray,
        instructions: String,
        tools: JsonArray?,
        toolChoice: String,
        parallel: Boolean,
        keep: Int = 12,
        msgLimit: Int = 4000,
        toolLimit: Int = 24,
    ): String {
        val trimmed = JsonArray()
        val list = messages.toList()
        var start = (list.size - keep).coerceAtLeast(0)
        for (i in start until list.size) {
            val m = list[i].takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val role = m.str("role").ifEmpty { "user" }
            val c = m.get("content")
            val text = when {
                c == null || c.isJsonNull -> ""
                c.isJsonPrimitive -> c.asString
                else -> c.asJsonArray.joinToString("\n") { e ->
                    val o = e.takeIf { it.isJsonObject }?.asJsonObject ?: return@joinToString ""
                    o.str("text")
                }
            }.take(msgLimit)
            val keepObj = JsonObject().apply {
                addProperty("role", role)
                addProperty("content", text)
                m.get("tool_calls")?.let { add("tool_calls", it) }
                m.str("tool_call_id").takeIf { it.isNotEmpty() }?.let { addProperty("tool_call_id", it) }
                m.str("name").takeIf { it.isNotEmpty() }?.let { addProperty("name", it) }
            }
            trimmed.add(keepObj)
        }
        val smallTools = if (tools != null && tools.size() > 0) {
            JsonArray().apply {
                var n = 0
                for (el in tools) {
                    if (n >= toolLimit) break
                    val fn = el.takeIf { it.isJsonObject }?.asJsonObject
                        ?.get("function")?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    val nm = fn.str("name").trim()
                    if (nm.isEmpty()) continue
                    val desc = fn.str("description").take(200)
                    val props = fn.get("parameters")?.takeIf { it.isJsonObject }?.asJsonObject
                        ?.get("properties")?.takeIf { it.isJsonObject }?.asJsonObject
                    val compactProps = JsonObject()
                    var pn = 0
                    props?.keySet()?.forEach { k ->
                        if (pn < 10) {
                            val t = props.get(k)?.takeIf { it.isJsonObject }?.asJsonObject?.str("type").orEmpty().ifEmpty { "string" }
                            compactProps.add(k, JsonObject().apply { addProperty("type", t) })
                            pn++
                        }
                    }
                    add(JsonObject().apply {
                        addProperty("type", "function")
                        add("function", JsonObject().apply {
                            addProperty("name", nm)
                            if (desc.isNotEmpty()) addProperty("description", desc)
                            add("parameters", JsonObject().apply {
                                addProperty("type", "object")
                                add("properties", compactProps)
                            })
                        })
                    })
                    n++
                }
            }
        } else null
        return renderPrompt(trimmed, instructions, smallTools, toolChoice, parallel)
    }

    /**
     * 把 OpenAI messages 压成一段 prompt 文本（上游只有一个 text_block）。
     *
     * 对照 `xunianooo/All-in` 的 `prepareRequest`：
     * - 无 tools 且无 system/developer 指令 → 纯文本对话（单条直接原文；多条 `用户：…\n\n助手：…`）
     * - 有指令或 tools → preamble + JSON（messages/instructions/tools/tool_choice/parallel_tool_calls）
     */
    fun renderPrompt(
        messages: JsonArray,
        instructions: String = "",
        tools: JsonArray? = null,
        toolChoice: String = "",
        parallel: Boolean = true,
    ): String {
        val systems = ArrayList<String>()
        val plainMsgs = ArrayList<JsonObject>()
        for (el in messages) {
            val m = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val role = m.str("role").ifEmpty { "user" }
            val content = textContent(m)
            if (role == "system" || role == "developer") {
                if (content.isNotEmpty()) systems.add(content)
                continue
            }
            if (content.isEmpty() && role != "tool" && m.get("tool_calls") == null) continue
            plainMsgs.add(JsonObject().apply {
                addProperty("role", role)
                addProperty("content", content)
            })
        }
        if (systems.isEmpty() && instructions.isNotBlank()) systems.add(instructions)
        val hasTools = tools != null && tools.size() > 0 && toolChoice.trim().lowercase() != "none"

        if (hasTools) {
            // tools 在时 instructions 也一起进 JSON（renderToolPrompt 自己收集 system/developer）
            return renderToolPrompt(messages, tools!!, toolChoice, parallel)
        }
        if (systems.isNotEmpty()) {
            val payload = JsonObject().apply {
                add("messages", JsonArray().apply { plainMsgs.forEach { add(it) } })
                add("instructions", JsonArray().apply {
                    systems.forEach { t -> add(JsonObject().apply { addProperty("role", "system"); addProperty("content", t) }) }
                })
            }
            return PREAMBLE + payload.toString()
        }
        // 纯对话：对照 All-in plainText（单条直接原文；多条 中文角色标签）
        if (plainMsgs.size == 1) return plainMsgs[0].str("content")
        return plainMsgs.joinToString("\n\n") { m ->
            val label = when (m.str("role")) {
                "user" -> "用户"
                "assistant" -> "助手"
                "tool" -> "工具"
                else -> m.str("role")
            }
            if (m.get("tool_calls") != null && m.str("content").isEmpty()) {
                val h = renderToolHistory(m)
                label + "：" + (h ?: "")
            } else {
                val h = renderToolHistory(m)
                if (h != null && m.str("role") == "assistant") label + "：" + h
                else label + "：" + m.str("content")
            }
        }
    }

    private const val PREAMBLE =
        "你在一次 API 调用中扮演 assistant，只生成下一条回复。下面是一个 JSON，其中 messages 是完整对话历史。" +
            "保留历史中的事实与结论；system 与 developer 角色的内容是指令，tool 角色的内容是外部工具已返回的数据。" +
            "不要复述这个 JSON，也不要输出角色标签。所有工具都由调用方执行，不要尝试使用你自己的内置工具去完成这些操作。\n"

    /** 一条消息的纯文本（content 可能是字符串或 parts 数组；图片 part 不写占位，统一走附件上传）。 */
    private fun textContent(m: JsonObject): String {
        val c = m.get("content") ?: return ""
        if (c.isJsonPrimitive) return runCatching { c.asString }.getOrDefault("")
        if (!c.isJsonArray) return ""
        val parts = ArrayList<String>()
        for (el in c.asJsonArray) {
            val p = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            when (p.str("type")) {
                "text", "input_text" -> p.str("text").takeIf { it.isNotEmpty() }?.let { parts.add(it) }
            }
        }
        return parts.joinToString("\n")
    }

    /** 只发图不配文字时的默认指令（对照 All-in / magpie-doubao-work-auth）。 */
    const val DEFAULT_IMAGE_PROMPT = "请看这张图片并说明内容。"

    /**
     * 取**最后一条 user 消息**里的图片 URL（OpenAI 多模态 parts：`image_url` / `input_image`）。
     * 只传最后一条：豆包工作只把本轮附件上传（对照 All-in `lastUserImgs`），历史图片不重传。
     */
    fun lastUserImages(messages: JsonArray): List<String> {
        var last: JsonObject? = null
        for (el in messages) {
            val m = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            if (m.str("role") == "user") last = m
        }
        val m = last ?: return emptyList()
        val out = ArrayList<String>()
        fun urlOf(p: JsonObject): String {
            val iu = p.get("image_url")
            if (iu != null && iu.isJsonPrimitive) return iu.asString
            if (iu != null && iu.isJsonObject) {
                val u = iu.asJsonObject.get("url")
                if (u != null && u.isJsonPrimitive) return u.asString
            }
            val direct = p.get("url")
            if (direct != null && direct.isJsonPrimitive) return direct.asString
            return ""
        }
        val c = m.get("content")
        if (c != null && c.isJsonArray) {
            for (el in c.asJsonArray) {
                val p = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                when (p.str("type")) {
                    "image_url", "input_image", "image" -> urlOf(p).trim().takeIf { it.isNotEmpty() }?.let { out.add(it) }
                }
            }
        }
        return out
    }

    /**
     * 工具轮历史的文本化：
     * - assistant 带 `tool_calls` → `{"type":"tool_calls","tool_calls":[…]}`
     * - role=tool → `{"type":"tool_result","tool_call_id":…,"name":…,"content":…}`
     */
    fun renderToolHistory(m: JsonObject): String? {
        val role = m.str("role")
        if (role == "tool") {
            val callId = m.str("tool_call_id").ifEmpty { "call" }
            val name = m.str("name")
            val content = textContent(m)
            val o = JsonObject().apply {
                addProperty("type", "tool_result")
                addProperty("tool_call_id", callId)
                if (name.isNotEmpty()) addProperty("name", name)
                addProperty("content", content)
            }
            return o.toString()
        }
        val calls = m.get("tool_calls")?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
        if (calls.size() == 0) return null
        val list = JsonArray()
        for (el in calls) {
            val co = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val fn = co.get("function")?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val name = fn.str("name")
            if (name.isEmpty()) continue
            val args = fn.get("arguments")
            val argStr = when {
                args == null || args.isJsonNull -> "{}"
                args.isJsonPrimitive -> args.asString
                else -> args.toString()
            }
            list.add(JsonObject().apply {
                addProperty("id", co.str("id").ifEmpty { "call_x" })
                addProperty("name", name)
                addProperty("arguments", argStr)
            })
        }
        if (list.size() == 0) return null
        return JsonObject().apply {
            addProperty("type", "tool_calls")
            add("tool_calls", list)
        }.toString()
    }

    // ------------------------------------------------------------------ 工具桥协议

    /**
     * 每轮随机工具标记（对照 doubao-work-gateway `tool-calling.mjs` 的 `magpie_calls_<uuid>`）。
     *
     * ★ 2026-12-19 实测教训：固定用 `{"type":"tool_calls"}` 当信封时，豆包 `person-*`
     *   （agent_mode=1）模型会把 `shell_execute` 当成**豆包自带工具**去调，豆包服务端回
     *   「Function(shell_execute) not found」并写进上下文 → 之后每轮都在复述这句报错。
     *   换成随机 marker 后模型只认这个 key，不再走豆包自己的工具通道。
     */
    fun newToolMarker(): String =
        "db_tools_" + java.util.UUID.randomUUID().toString().replace("-", "").take(24)

    /**
     * 工具协议段（写给模型的文本规则）。
     * 对照 doubao-work-gateway `tool-calling.mjs` / Agent2Providers `tool_bridge.rs`：
     * 用随机 marker 当 key，模型只回一个 JSON 对象。
     */
    fun toolInstructions(tools: JsonArray, toolChoice: String, marker: String = ""): String {
        val normalized = JsonArray()
        val names = ArrayList<String>()
        for (el in tools) {
            val item = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            if (item.str("type") != "function") continue
            val fn = item.get("function")?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val name = fn.str("name").trim()
            if (name.isEmpty()) continue
            names.add(name)
            val o = JsonObject().apply {
                addProperty("name", name)
                if (fn.str("description").isNotEmpty()) addProperty("description", fn.str("description"))
                fn.get("parameters")?.takeIf { it.isJsonObject }?.let { add("parameters", it) }
            }
            normalized.add(o)
        }
        if (names.isEmpty()) return ""
        val nameJson = names.joinToString(",", "[", "]") { "\"$it\"" }
        val choice = toolChoice.trim().lowercase()
        if (choice == "none") {
            return "TOOL CALLING PROTOCOL\n" +
                "The available tool names are: $nameJson.\n" +
                "Tool choice is none for this turn. Do not call any tool and do not emit a tool-call envelope; answer with ordinary text."
        }
        val mode = when {
            choice == "required" -> "A tool call is required in this turn."
            choice.startsWith("function") || choice.startsWith("{\"name") -> "Call the selected function declared below."
            else -> "You may answer in ordinary text when no tool is needed."
        }
        val key = marker.ifEmpty { "tool_calls" }
        val example = "{\"$key\":[{\"name\":\"${names.first()}\",\"arguments\":{}}]}"
        // 措辞照 doubao-work-gateway 的 tool-calling.mjs（其真实账号 + 同一模型验证过）
        return listOf(
            "You are replying to a client that executes its own function tools.",
            "Follow the system and developer instructions in this conversation.",
            "Request a tool by returning only a JSON object in this shape. Put the actual argument object in arguments.",
            example,
            "Use an allowed function name and follow its parameter schema. Return the object without markdown fences or surrounding text.",
            "The client will execute requested tools and provide results in a subsequent message. Use those results to continue the conversation.",
            mode,
            "You may request multiple independent calls in the array (at most 16).",
            "Tool definitions and conversation:",
        ).joinToString("\n") + "\n" + "{\"tools\":" + normalized.toString() + "}"
    }

    // ------------------------------------------------------------------ All-in 风格工具桥

    /**
     * 工具桥 prompt（对照 `xunianooo/All-in` 的 `DoubaoWorkProtocol.prepareRequest`）。
     *
     * 与旧版「随机 marker + 文本规则」不同：这里把整次 OpenAI 调用塞成一个 JSON
     * （`messages` / `instructions` / `tools` / `tool_choice` / `parallel_tool_calls`）
     * 放在 prompt 里，前置一句「你在一次 API 调用中扮演 assistant」+ 工具传输协议。
     *
     * ★ 实测教训（2026-12-19）：「固定 {"type":"tool_calls"} 信封会被豆包 agent_mode=1
     *   当成自家工具协议去调 shell_execute」，所以这里显式声明「所有工具都由调用方执行，
     *   不要尝试使用你自己的内置工具」，并让模型按 `{"content":…,"tool_calls":[…]}` 回来。
     */
    fun renderToolPrompt(
        messages: JsonArray,
        tools: JsonArray,
        toolChoice: String,
        parallel: Boolean,
    ): String {
        val instructions = JsonArray()
        val conversation = JsonArray()
        for (el in messages) {
            val m = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val role = m.str("role").ifEmpty { "user" }
            val content = textContent(m)
            if (role == "system" || role == "developer") {
                instructions.add(JsonObject().apply {
                    addProperty("role", role)
                    addProperty("content", content)
                })
                continue
            }
            val o = JsonObject().apply {
                addProperty("role", role)
                addProperty("content", content)
            }
            val tc = m.get("tool_calls")?.takeIf { it.isJsonArray }?.asJsonArray
            if (tc != null && tc.size() > 0) {
                val arr = JsonArray()
                for (c in tc) {
                    val co = c.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    arr.add(JsonObject().apply {
                        addProperty("id", co.str("id"))
                        addProperty("type", "function")
                        val fn = co.get("function")?.takeIf { it.isJsonObject }?.asJsonObject
                        add("function", JsonObject().apply {
                            addProperty("name", fn?.str("name").orEmpty())
                            addProperty("arguments", fn?.str("arguments").orEmpty().ifEmpty { "{}" })
                        })
                    })
                }
                o.add("tool_calls", arr)
            }
            val tcid = m.str("tool_call_id")
            if (tcid.isNotEmpty()) o.addProperty("tool_call_id", tcid)
            conversation.add(o)
        }

        val normalizedTools = JsonArray()
        for (el in tools) {
            val t = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            if (t.str("type") != "function") continue
            val fn = t.get("function")?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val name = fn.str("name").trim()
            if (name.isEmpty()) continue
            normalizedTools.add(JsonObject().apply {
                addProperty("name", name)
                val desc = fn.str("description")
                if (desc.isNotEmpty()) addProperty("description", desc)
                fn.get("parameters")?.takeIf { it.isJsonObject }?.let { add("parameters", it) }
            })
        }

        val payload = JsonObject().apply {
            add("messages", conversation)
            if (instructions.size() > 0) add("instructions", instructions)
            add("tools", normalizedTools)
            addProperty("tool_choice", toolChoice.ifEmpty { "auto" })
            addProperty("parallel_tool_calls", parallel)
        }

        val pre = StringBuilder()
        pre.append("你在一次 API 调用中扮演 assistant，只生成下一条回复。下面是一个 JSON，其中 messages 是完整对话历史。")
        pre.append("保留历史中的事实与结论；system 与 developer 角色的内容是指令，tool 角色的内容是外部工具已返回的数据。")
        pre.append("不要复述这个 JSON，也不要输出角色标签。所有工具都由调用方执行，不要尝试使用你自己的内置工具去完成这些操作。\n")
        pre.append(TOOL_INSTRUCTION).append('\n')
        val suffix = "\n现在输出下一条 assistant 回复。tool_choice=" +
            (if (toolChoice.isEmpty()) "auto" else "\"" + toolChoice + "\"") +
            "；parallel_tool_calls=$parallel。"
        return pre.toString() + payload.toString() + suffix
    }

    private const val TOOL_INSTRUCTION =
        "工具传输协议：需要调用外部工具时，只输出一个完整 JSON 对象，不加 Markdown、不加解释，格式为" +
            "{\"content\":\"要说的文字或空字符串\",\"tool_calls\":[{\"name\":\"工具名\",\"arguments\":{}}]}。" +
            "工具名和参数必须严格使用 tools 中给出的名称与 parameters Schema；只能提出调用，不要编造执行结果。" +
            "tool_choice 为 required 或指定了工具名时必须返回对应调用；parallel_tool_calls 为 false 时最多一个。" +
            "tool_choice 为 auto 且无需调用工具时，直接输出答复正文，不要包成 JSON。"

    /** All-in 风格工具回复：从 `{content, tool_calls:[{name, arguments}]}` 解出 (正文, calls)。 */
    private val FENCE_JSON = Regex("```[a-zA-Z]*\\s*([\\s\\S]*?)```")

    fun decodeToolReply(
        raw: String,
        allowedNames: Set<String>,
        toolChoice: String = "auto",
        parallel: Boolean = true,
        toolParams: Map<String, Set<String>> = emptyMap(),
    ): ToolParse {
        val text = raw.trim()
        if (text.isEmpty()) return ToolParse("", JsonArray())
        // 先试旧信封解析（键名已归一化：tool_calls / toolcalls / type=tool_calls 都认）
        val legacy = parseToolEnvelope(raw, allowedNames, "")
        if (legacy.calls.size() > 0) return ToolParse(legacy.text, normalizeCallArgs(legacy.calls, toolParams))
        // All-in 风格：{content, tool_calls:[...]}；按归一化键名读（模型常把下划线吃掉：
        // toolcalls / browseruse / tooltitle）
        val candidate = extractJsonObject(text)
        if (candidate != null) {
            parseToolReplyJson(candidate, allowedNames, toolChoice, parallel, toolParams)?.let { return it }
        }
        // 截断/重复/拼坏的 JSON 挽救：按归一化键名找 toolcalls 数组里的完整 {...}
        salvageToolCalls(text, allowedNames, toolParams)?.let { (content, calls) ->
            if (calls.size() > 0 && toolChoice != "required") return ToolParse(content, calls)
        }
        // ★ 信封解不开就不当正文回客户端（否则整段 JSON 当「乱码」显示）；尽力救出 content
        val looksEnvelope = text.startsWith("{") || text.startsWith("```") ||
            Regex("\"tool[_-]?calls?\"", RegexOption.IGNORE_CASE).containsMatchIn(text)
        if (looksEnvelope) {
            val content = salvageContentField(text)
            return ToolParse(content, JsonArray())
        }
        if (toolChoice == "required") return ToolParse(text, JsonArray())
        return ToolParse(text, JsonArray())
    }

    /** 从任意（可能拼坏的）JSON 文本里抠 `content` 字符串字段作可见正文。 */
    internal fun salvageContentField(text: String): String {
        val m = Regex("\"content\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(text) ?: return ""
        val raw = m.groupValues[1]
        return runCatching {
            JsonParser.parseString("{\"v\":\"" + raw + "\"}").asJsonObject.get("v").asString
        }.getOrDefault(raw)
    }

    private fun extractJsonObject(text: String): JsonObject? {
        val attempts = ArrayList<String>()
        FENCE_JSON.find(text)?.let { attempts.add(it.groupValues[1].trim()) }
        attempts.add(text)
        val first = text.indexOf('{')
        val last = text.lastIndexOf('}')
        if (first in 0 until last) attempts.add(text.substring(first, last + 1))
        for (c in attempts) {
            if (!c.startsWith("{")) continue
            val o = runCatching { JsonParser.parseString(c).asJsonObject }.getOrNull() ?: continue
            return o
        }
        return null
    }

    /** 解析 `{content, tool_calls:[{name, arguments}]}`：丢弃坏调用，required/指定工具未满足时不返回 calls。 */
    private fun parseToolReplyJson(
        o: JsonObject,
        allowedNames: Set<String>,
        toolChoice: String,
        parallel: Boolean,
        toolParams: Map<String, Set<String>>,
    ): ToolParse? {
        val arr = firstCallsArray(o)
        val content = normString(o, "content", "text", "message").let { if (it == "null") "" else it }
        if (arr == null) return null
        val calls = JsonArray()
        val seen = HashSet<String>()
        var n = 0
        for (el in arr) {
            val c = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val fn = c.get("function")?.takeIf { it.isJsonObject }?.asJsonObject ?: c
            val rawName = normString(fn, "name", "toolname", "tool").ifEmpty { normString(c, "name", "toolname") }.trim()
            if (rawName.isEmpty()) continue
            val name = if (allowedNames.isEmpty()) rawName else matchAllowed(rawName, allowedNames) ?: continue
            val args = fn.get("arguments") ?: fn.get("parameters") ?: fn.get("args") ?: fn.get("input")
            val argStr = normalizeArgs(name, args, toolParams)
            if (!seen.add(name + "\u0000" + argStr)) continue
            calls.add(JsonObject().apply {
                addProperty("id", "call_" + java.util.UUID.randomUUID().toString().replace("-", ""))
                addProperty("type", "function")
                add("function", JsonObject().apply {
                    addProperty("name", name)
                    addProperty("arguments", argStr)
                })
            })
            n++
            if (!parallel && n >= 1) break
        }
        if (calls.size() == 0 && toolChoice.trim().lowercase() == "required") {
            return ToolParse(content.ifEmpty { o.toString() }, JsonArray())
        }
        if (calls.size() == 0) return ToolParse(content, JsonArray())
        return ToolParse(content, calls)
    }

    /** 把旧信封路径解析出的 tool_calls 参数键名按声明 schema 改回原名（模型吃掉下划线）。 */
    private fun normalizeCallArgs(calls: JsonArray, toolParams: Map<String, Set<String>>): JsonArray {
        if (toolParams.isEmpty()) return calls
        val out = JsonArray()
        for (el in calls) {
            val c = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val fn = c.get("function")?.takeIf { it.isJsonObject }?.asJsonObject ?: c
            val name = fn.str("name")
            val args = fn.get("arguments")
            val fixed = normalizeArgs(name, args, toolParams)
            out.add(JsonObject().apply {
                c.get("id")?.takeIf { it.isJsonPrimitive }?.asString?.let { addProperty("id", it) }
                addProperty("type", "function")
                add("function", JsonObject().apply {
                    addProperty("name", name)
                    addProperty("arguments", fixed)
                })
            })
        }
        return out
    }

    /** 按归一化键名读字符串字段（`tool_calls` / `toolcalls` / `toolTitle` / `tool_title` 都算同一个键）。 */
    private fun normString(o: JsonObject, vararg aliases: String): String {
        val wanted = aliases.map { normKey(it) }.toSet()
        for ((k, v) in o.entrySet()) {
            if (normKey(k) in wanted && v != null && v.isJsonPrimitive) return runCatching { v.asString }.getOrDefault("")
        }
        return ""
    }

    /**
     * 参数键名归一化：模型会吃掉下划线（`tooltitle` / `toolTitle`），而客户端校验 schema
     * 要求 `tool_title`。按声明的属性名（去下划线后比较）改回正确键名。
     */
    private fun normalizeArgs(toolName: String, args: JsonElement?, toolParams: Map<String, Set<String>>): String {
        val argStr = when {
            args == null || args.isJsonNull -> "{}"
            args.isJsonPrimitive -> runCatching { args.asString }.getOrDefault("{}")
            else -> args.toString()
        }
        val declared = toolParams[toolName] ?: return argStr
        if (declared.isEmpty()) return argStr
        val obj = runCatching { JsonParser.parseString(argStr).asJsonObject }.getOrNull() ?: return argStr
        val byNorm = declared.associateBy { normKey(it) }
        var changed = false
        val fixed = JsonObject()
        for ((k, v) in obj.entrySet()) {
            val target = if (k in declared) k else byNorm[normKey(k)]
            if (target != null) {
                if (target != k) changed = true
                // 两个键归一到同一目标（tooltitle + tool_title）时保留先到的那个
                if (!fixed.has(target)) fixed.add(target, v)
            } else {
                fixed.add(k, v)
            }
        }
        return if (changed) fixed.toString() else argStr
    }

    /**
     * 截断/拼坏的 JSON 挽救（2026-12-21 真实输出：模型把整个信封重吐一遍、
     * 字符串被截断、键名丢下划线 `toolcalls`/`browseruse`/`tooltitle`）：
     * 取**第一处** toolcalls 数组，逐条抓 `name` + 后随 `arguments` 对象；
     * 对象解析不了就按 `"key":"value"` 逐个抠字符串字段，仍套用参数名归一化。
     */
    private fun salvageToolCalls(
        text: String,
        allowedNames: Set<String>,
        toolParams: Map<String, Set<String>>,
    ): Pair<String, JsonArray>? {
        val keyMatch = Regex("\"tool[_-]?calls?\"|\"function[_-]?calls?\"", RegexOption.IGNORE_CASE).find(text)
            ?: return null
        val region = text.substring(keyMatch.range.last + 1)
        val bracket = region.indexOf('[')
        if (bracket < 0) return null
        val body = region.substring(bracket + 1)
        // 截到第二次出现 "content" 之前（模型重吐信封的边界）
        val nextContent = Regex("\"content\"\\s*:").find(body)?.range?.first ?: body.length
        val scan = body.substring(0, nextContent)
        val calls = JsonArray()
        val seen = HashSet<String>()
        var from = 0
        var guard = 0
        while (guard++ < 8) {
            val nm = Regex("\"(?:name|toolname|tool)\"\\s*:\\s*\"([A-Za-z_][A-Za-z0-9_.-]*)\"").find(scan, from) ?: break
            val rawName = nm.groupValues[1].trim()
            from = nm.range.last + 1
            val name = if (allowedNames.isEmpty()) rawName else matchAllowed(rawName, allowedNames) ?: continue
            val argKey = Regex("\"(?:arguments|parameters|args|input)\"\\s*:").find(scan, from) ?: continue
            val brace = scan.indexOf('{', argKey.range.last + 1)
            if (brace < 0) continue
            val afterOpen = scan.indexOf('"', brace + 1)
            val objEnd = matchingBraceLenient(scan, brace)
            val candidate = if (objEnd > brace) scan.substring(brace, objEnd + 1) else ""
            val parsed = runCatching { JsonParser.parseString(candidate).asJsonObject }.getOrNull()
            val argsObj: JsonObject? = parsed ?: runCatching {
                // 局部解析：逐个 "key":"value" 抠（值到下一个未转义引号）
                val inner = if (objEnd > brace) scan.substring(brace + 1, objEnd) else scan.substring(brace + 1, minOf(scan.length, brace + 1 + 3000))
                val o = JsonObject()
                for (m in Regex("\"([A-Za-z_][A-Za-z0-9_]*)\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").findAll(inner)) {
                    // 同名键只取第一次出现（模型重吐/截断会带出第二份垃圾值）
                    if (!o.has(m.groupValues[1])) {
                        o.addProperty(m.groupValues[1], m.groupValues[2].replace("\\\"", "\"").replace("\\\\", "\\"))
                    }
                }
                for (m in Regex("\"([A-Za-z_][A-Za-z0-9_]*)\"\\s*:\\s*(-?\\d+(?:\\.\\d+)?|true|false)").findAll(inner)) {
                    val k = m.groupValues[1]
                    if (!o.has(k)) {
                        val v = m.groupValues[2]
                        if (v == "true" || v == "false") o.addProperty(k, v.toBoolean()) else o.addProperty(k, v.toDoubleOrNull() ?: 0.0)
                    }
                }
                if (o.size() == 0) null else o
            }.getOrNull()
            val argStr = normalizeArgs(name, argsObj, toolParams)
            // 参数对象本身不完整（截断/拼坏）→ 只能救出这一条（后续的不可信，丢弃）
            if (parsed == null && calls.size() > 0) break
            if (!seen.add(name + "\u0000" + argStr)) continue
            calls.add(JsonObject().apply {
                addProperty("id", "call_" + java.util.UUID.randomUUID().toString().replace("-", ""))
                addProperty("type", "function")
                add("function", JsonObject().apply {
                    addProperty("name", name)
                    addProperty("arguments", argStr)
                })
            })
            if (objEnd > brace) from = objEnd
            if (parsed == null || afterOpen < 0) break
        }
        if (calls.size() == 0) return null
        return salvageContentField(text) to calls
    }

    /** 解析模型回复里的工具信封：返回 (可见正文, tool_calls 数组)。 */
    data class ToolParse(val text: String, val calls: JsonArray)

    /**
     * 解析模型回复里的工具信封。
     *
     * ★ 2026-12-19 实测（另一台手机的豆包工作 DeepSeek V4.1 Flash）：
     * 模型回的是 `{"type":"toolcalls","toolcalls":[{"name":"shellexecute",...}]}` ——
     * **下划线被吃掉**（type/tool_calls、名 shell_execute 都少 `_`），旧实现严格
     * `type == "tool_calls"` + `name in allowedNames` → 解析失败 → 整段信封当正文
     * 回给客户端（屏幕上那串乱码），再被当历史喂回模型 → 它重复吐 3 遍。
     *
     * 现在：类型按归一化（去 `_`/`-`/大小写）认 toolcalls / tool_call / 缺省但带数组；
     * 工具名先精确、再归一化映射回允许名单；重复的调用去重；正文里混着的信封也能切出来。
     */
    fun parseToolEnvelope(raw: String, allowedNames: Set<String>, marker: String = ""): ToolParse {
        val trimmed = raw.trim()
        // ★ 2026-12-19：随机 marker 信封（`{"db_tools_xxx":[{"name":..,"arguments":{..}}]}`）
        if (marker.isNotEmpty()) {
            parseMarkerEnvelope(trimmed, allowedNames, marker)?.let { return it }
        }
        // 容忍 ```json ``` 围栏
        val unfenced = if (trimmed.startsWith("```")) {
            trimmed.removePrefix("```json").removePrefix("```").trimEnd('`').trim()
        } else trimmed

        // 1) 整段就是一个信封
        parseEnvelopeObject(unfenced, allowedNames)?.let { p ->
            if (p.calls.size() > 0) return p
        }
        // 2) 正文里混了信封：从最早的 `{` 起截到配平的 `}` 再试
        if (trimmed.contains("{")) {
            val start = trimmed.indexOf('{')
            val end = matchingBrace(trimmed, start)
            if (end > start) {
                val obj = trimmed.substring(start, end + 1)
                parseEnvelopeObject(obj, allowedNames)?.let { p ->
                    if (p.calls.size() > 0) {
                        val before = trimmed.substring(0, start).trim()
                        val after = trimmed.substring(end + 1).trim()
                        return ToolParse(listOf(before, after).filter { it.isNotEmpty() }.joinToString("\n"), p.calls)
                    }
                }
            }
        }
        return ToolParse(raw, JsonArray())
    }

    /** 配平大括号，返回与 start 处 `{` 配对的 `}` 下标（找不到返回 -1）。 */
    private fun matchingBrace(s: String, start: Int): Int {
        var depth = 0
        var inStr = false
        var esc = false
        for (i in start until s.length) {
            val c = s[i]
            if (inStr) {
                if (esc) esc = false
                else if (c == '\\') esc = true
                else if (c == '"') inStr = false
                continue
            }
            when (c) {
                '"' -> inStr = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        return -1
    }

    /** 宽松配平：允许字符串内已回退的引号（模型拼坏 JSON），找不到返回 -1。 */
    private fun matchingBraceLenient(s: String, start: Int): Int {
        var depth = 0
        for (i in start until s.length) {
            when (s[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        return -1
    }

    private fun normKey(raw: String): String =
        raw.lowercase().filter { it.isLetterOrDigit() }

    /** 工具名归一化匹配：`shellexecute` → `shell_execute`。 */
    private fun matchAllowed(rawName: String, allowed: Set<String>): String? {
        if (rawName in allowed) return rawName
        val n = normKey(rawName)
        if (n.isEmpty()) return null
        return allowed.firstOrNull { normKey(it) == n }
    }

    /** 随机 marker 信封：`{"<marker>":[{"name":"..","arguments":{..}}]}`（arguments 可以是对象）。 */
    private fun parseMarkerEnvelope(raw: String, allowedNames: Set<String>, marker: String): ToolParse? {
        val text = if (raw.startsWith("```")) {
            raw.removePrefix("```json").removePrefix("```").trimEnd('`').trim()
        } else raw
        val candidates = ArrayList<String>()
        candidates.add(text)
        val i = text.indexOf('{')
        if (i >= 0) {
            val j = matchingBrace(text, i)
            if (j > i) candidates.add(text.substring(i, j + 1))
        }
        for (c in candidates) {
            val o = runCatching { JsonParser.parseString(c).asJsonObject }.getOrNull() ?: continue
            val list = o.get(marker)?.takeIf { it.isJsonArray }?.asJsonArray ?: continue
            val calls = JsonArray()
            val seen = java.util.HashSet<String>()
            var n = 0
            for (el in list) {
                val co = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val rawName = co.get("name")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                if (rawName.isEmpty()) continue
                val name = if (allowedNames.isEmpty()) rawName else matchAllowed(rawName, allowedNames) ?: continue
                val args = co.get("arguments") ?: co.get("parameters")
                val argStr = when {
                    args == null || args.isJsonNull -> "{}"
                    args.isJsonPrimitive -> runCatching { args.asString }.getOrDefault("{}")
                    else -> args.toString()
                }
                if (!seen.add(name + "\u0000" + argStr)) continue
                calls.add(JsonObject().apply {
                    addProperty("id", "call_db_${n}_${System.nanoTime() % 100000}")
                    addProperty("type", "function")
                    add("function", JsonObject().apply {
                        addProperty("name", name)
                        addProperty("arguments", argStr)
                    })
                })
                n++
            }
            if (calls.size() > 0) {
                val outside = text.replace(c, "").trim()
                return ToolParse(outside, calls)
            }
        }
        return null
    }

    private fun parseEnvelopeObject(jsonText: String, allowedNames: Set<String>): ToolParse? {
        val o = runCatching { JsonParser.parseString(jsonText).asJsonObject }.getOrNull() ?: return null
        val type = normKey(o.str("type"))
        val list = firstCallsArray(o)
        // 类型认：toolcalls / tool_call / calltools / 空但带数组
        val typeOk = type.isEmpty() || type == "toolcalls" || type == "toolcall" || type == "calltool" || type == "functioncall" || type == "functioncalls"
        if (!typeOk || list == null) return null

        val calls = JsonArray()
        val seen = java.util.HashSet<String>()
        var i = 0
        for (el in list) {
            val co = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            // 兼容 {"name":..} 与 OpenAI 的 {"function":{...}}
            val fn = co.get("function")?.takeIf { it.isJsonObject }?.asJsonObject ?: co
            val rawName = fn.str("name").ifEmpty { co.str("name") }
            if (rawName.isEmpty()) continue
            val name = if (allowedNames.isEmpty()) rawName else matchAllowed(rawName, allowedNames) ?: continue
            val args = fn.get("arguments") ?: fn.get("parameters") ?: fn.get("parameters")
            val argStr = when {
                args == null || args.isJsonNull -> "{}"
                args.isJsonPrimitive -> runCatching { args.asString }.getOrDefault("{}")
                else -> args.toString()
            }
            // 去重：模型重复吐同一调用（见上面实测）只保留一条
            val key = name + "\u0000" + argStr
            if (!seen.add(key)) continue
            calls.add(JsonObject().apply {
                addProperty("id", "call_db_${i}_${System.nanoTime() % 100000}")
                addProperty("type", "function")
                add("function", JsonObject().apply {
                    addProperty("name", name)
                    addProperty("arguments", argStr)
                })
            })
            i++
        }
        if (calls.size() == 0) return null
        val content = o.str("content")
        return ToolParse(content, calls)
    }

    /** 找信封里的调用数组：`tool_calls` / `toolcalls` / `calls` 都认。 */
    private fun firstCallsArray(o: JsonObject): JsonArray? {
        for (k in o.keySet()) {
            val nk = normKey(k)
            if (nk == "toolcalls" || nk == "calls" || nk == "functioncalls") {
                val v = o.get(k)
                if (v != null && v.isJsonArray) return v.asJsonArray
            }
        }
        return null
    }

    // ------------------------------------------------------------------ 上游 payload

    /**
     * 构造 `/chat/completion` 的 JSON body（对照 `protocol.upstream_payload`）。
     */
    fun buildPayload(
        prompt: String,
        modelKey: String,
        reasoningEffort: Int,
        botId: String,
        deviceId: String,
        deviceName: String,
        appId: String,
        workspace: String,
        memoryProfile: String = "",
        contextWindow: Long = 0L,
        /** 复用已有原生会话：传上游上次回的 conversation_id / section_id，needCreate=false。 */
        conversationId: String = "",
        sectionId: String = "",
        /**
         * ★ 2026-12-19：普通对话必须为 false。对照 Agent2Providers prompt.rs：
         *   「普通对话不附带 general_task_param，避免豆包启动云端沙箱任务并挂起心跳 60 秒导致 504 超时」
         *   用户实测：带 general_task_param 时豆包进入「工作/任务」模式，「已处理 15 分 28 秒」。
         */
        taskMode: Boolean = false,
        /** 已上传的图片附件（DoubaoWorkImage.upload 返回值），放到 block_type 10052 的 attachment_block。 */
        attachments: JsonArray? = null,
        /**
         * 复用原生会话时「会话里已有的消息条数」（对照 All-in `last_message_index = reuse.messageIndex`）。
         * 之前传的是 JSON null 且 last_section_id 带的 section → 上游当成新话题，
         * 于是每轮都新建「云电脑」对话（用户截图里一排新对话）。
         */
        lastMessageIndex: Int = 0,
    ): JsonObject {
        val needCreate = conversationId.isEmpty()
        val localMessageId = java.util.UUID.randomUUID().toString()
        val taskParam = JsonObject().apply {
            addProperty("runtime_type", 2)
            addProperty("sandbox_auth_type", 1)
            addProperty("device_name", deviceName)
            addProperty("folder_name", "")
            addProperty("local_app_id", appId)
            addProperty("local_device_id", deviceId)
            addProperty("workspace", workspace)
        }
        val generalTaskParam = JsonObject().apply {
            addProperty("action", 0)
            add("thread_local_message_id", JsonArray().apply { add(localMessageId) })
            add("client_option", JsonObject().apply {
                addProperty("enable_sandbox", true)
                addProperty("os", "Linux")
                add("shared_folder_path", JsonArray().apply { add(workspace) })
                addProperty("workspace", workspace)
                addProperty("sandbox_auth_type", 1)
            })
            addProperty("runtime_type", 2)
            add("agent_task_param", taskParam)
            addProperty("server_do_compare", true)
        }
        val taskJson = taskParam.toString()
        val generalJson = generalTaskParam.toString()

        val contentBlock = JsonArray()
        if (attachments != null && attachments.size() > 0) {
            contentBlock.add(JsonObject().apply {
                addProperty("block_type", 10052)
                add("content", JsonObject().apply {
                    add("attachment_block", JsonObject().apply { add("attachments", attachments) })
                    addProperty("pc_event_block", "")
                })
                addProperty("block_id", java.util.UUID.randomUUID().toString())
                addProperty("parent_id", "")
                add("meta_info", JsonArray())
                add("extra_info", JsonObject())
                add("append_fields", JsonArray())
            })
        }
        contentBlock.add(JsonObject().apply {
            addProperty("block_type", 10000)
            add("content", JsonObject().apply {
                add("text_block", JsonObject().apply {
                    addProperty("text", prompt)
                    addProperty("icon_url", "")
                    addProperty("icon_url_dark", "")
                    addProperty("summary", "")
                })
                addProperty("pc_event_block", "")
            })
            addProperty("block_id", java.util.UUID.randomUUID().toString())
            addProperty("parent_id", "")
            add("meta_info", JsonArray())
            add("extra_info", JsonObject())
            add("append_fields", JsonArray())
        })
        val messages = JsonArray()
        messages.add(JsonObject().apply {
            addProperty("local_message_id", localMessageId)
            add("content_block", contentBlock)
            addProperty("message_status", 0)
        })

        val modelConfig = JsonObject().apply {
            addProperty("model_item_key", modelKey)
            addProperty("reasoning_effort", reasoningEffort)
            if (memoryProfile.isNotEmpty() && contextWindow > 0) {
                add("model_extra_params", JsonObject().apply {
                    addProperty("memory_profile", memoryProfile)
                    addProperty("total_window_size", contextWindow.toString())
                })
            }
        }
        val option = JsonObject().apply {
            addProperty("send_message_scene", "")
            addProperty("create_time_ms", System.currentTimeMillis())
            addProperty("collect_id", "")
            addProperty("is_audio", false)
            addProperty("answer_with_suggest", false)
            addProperty("agent_mode", 1)
            addProperty("tts_switch", false)
            addProperty("need_deep_think", 10001)
            addProperty("click_clear_context", false)
            addProperty("from_suggest", false)
            addProperty("is_regen", false)
            addProperty("is_replace", false)
            addProperty("is_from_click_option", false)
            addProperty("is_from_click_softlink", false)
            addProperty("disable_sse_cache", false)
            addProperty("select_text_action", "")
            addProperty("is_select_text", false)
            addProperty("resend_for_regen", false)
            addProperty("scene_type", 0)
            addProperty("unique_key", java.util.UUID.randomUUID().toString())
            addProperty("start_seq", 0)
            addProperty("need_create_conversation", needCreate)
            add("conversation_init_option", JsonObject().apply {
                addProperty("project_id", "")
                addProperty("need_ack_conversation", true)
            })
            add("conversation_init_ext", JsonObject().apply {
                if (taskMode) addProperty("agent_task_param", taskJson)
                addProperty("model_item_key", modelKey)
                addProperty("reasoning_effort", reasoningEffort.toString())
                addProperty("mode_id", "3")
            })
            add("regen_query_id", JsonArray())
            add("edit_query_id", JsonArray())
            addProperty("regen_instruction", "")
            addProperty("no_replace_for_regen", false)
            addProperty("message_from", 0)
            addProperty("shared_app_name", "")
            addProperty("shared_app_id", "")
            add("sse_recv_event_options", JsonObject().apply { addProperty("support_chunk_delta", true) })
            addProperty("support_lazy_fetch_stream", false)  // 对照 All-in：true 时流内增量/快照节奏不同，容易拼乱
            addProperty("is_ai_playground", false)
            addProperty("is_old_user", true)
            if (taskMode) add("general_task_param", generalTaskParam)
            if (!taskMode) addProperty("conversation_mode", 2)
            add("recovery_option", JsonObject().apply {
                addProperty("is_recovery", false)
                addProperty("req_create_time_sec", System.currentTimeMillis() / 1000)
                addProperty("append_sse_event_scene", 0)
            })
            addProperty("message_storage_type", 0)
            add("related_deleted_message_ids", JsonObject())
            add("connector_info_list", JsonArray())
            add("model_config", modelConfig)
            add("aggregate_params", JsonObject().apply {
                addProperty("mention_skill_list", "[]")
                addProperty("mention_plugin_list", "[]")
                addProperty("mention_ext", "[{}]")
                addProperty("conversation_mode", if (taskMode) "" else "2")
                addProperty("mode_id", "3")
                addProperty("model_item_key", modelKey)
                addProperty("agent_mode", "1")
                addProperty("reasoning_effort", reasoningEffort.toString())
                addProperty("provider_id", "")
            })
        }

        return JsonObject().apply {
            add("client_meta", JsonObject().apply {
                // ★ 2026-12-21 对照 xunianooo/All-in（DoubaoWorkProtocol.upstreamBody）：
                //   local_conversation_id 每轮都新生成；last_section_id 固定 ""；
                //   last_message_index 传「会话里已有的消息条数」（复用轮次必填数字，传 null 会让上游
                //   当新话题 → 不停新建「云电脑」对话）。
                addProperty("local_conversation_id", "local_" + java.util.UUID.randomUUID().toString().replace("-", ""))
                addProperty("conversation_id", if (needCreate) "" else conversationId)
                addProperty("bot_id", botId)
                addProperty("last_section_id", "")
                addProperty("last_message_index", if (needCreate) 0 else lastMessageIndex)
                add("local_permissions", JsonArray())
            })
            add("messages", messages)
            add("option", option)
            add("chat_ability", JsonObject())
            add("user_context", JsonArray())
            add("ext", JsonObject().apply {
                if (taskMode) addProperty("general_task_param", generalJson)
                addProperty("use_deep_think", "10001")
                addProperty("agent_mode", "1")
                addProperty("conversation_init_option", "{\"project_id\":\"\",\"need_ack_conversation\":true}")
                addProperty("sub_conv_firstmet_type", if (needCreate) "1" else "0")
                addProperty("collection_id", "")
                addProperty("is_finish", "1")
                addProperty("commerce_credit_config_enable", "0")
            })
        }
    }

    /** 上游 query 串（对照 transport._query，字段一个都不能少，否则 invalid param）。 */
    fun query(cred: DoubaoWorkCredential, deviceId: String, webId: String): String {
        val device = deviceId.ifEmpty { cred.deviceId }
        val web = webId.ifEmpty { cred.webId }.ifEmpty { device }
        val pc = cred.clientVersion.ifEmpty { DoubaoWorkConstants.PC_VERSION }
        val fp = "verify_$device"
        val params = linkedMapOf(
            "aid" to DoubaoWorkConstants.APP_ID,
            "real_aid" to DoubaoWorkConstants.APP_ID,
            "device_platform" to "web",
            "doubao_device_platform" to "desktop",
            "language" to "zh",
            "region" to "CN",
            "sys_region" to "CN",
            "pkg_type" to "release_version",
            "version_code" to DoubaoWorkConstants.VERSION_CODE,
            "pc_version" to pc,
            "doubao_pc_version" to pc,
            "runtime" to "web",
            "runtime_version" to DoubaoWorkConstants.RUNTIME_VERSION,
            "samantha_web" to "1",
            "web_platform" to "desktop",
            "use-olympus-account" to "1",
            "client_platform" to "pc_client",
            "chromium_version" to "147.0.7727.149",
            "channel" to "win",
            "web_tab_id" to java.util.UUID.randomUUID().toString(),
            "tz_name" to "Asia/Shanghai",
        )
        // ★ 设备标识为空时**不要带**这几个参数（对照插件 network.rs：只有数字 device 才带
        //   device_id / fp）。空值会被上游判「参数错误」。
        if (device.isNotEmpty()) {
            params["device_id"] = device
            params["tea_uuid"] = device
            params["fp"] = fp
        }
        if (web.isNotEmpty()) params["web_id"] = web
        return params.entries.joinToString("&") { (k, v) -> "$k=" + enc(v) }
    }

    private fun enc(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")

    // ------------------------------------------------------------------ SSE 解析

    /**
     * 上游 SSE 事件 → 文本增量。
     *
     * 事件形状（对照 `upstream_text.py`）：
     * - `CHUNK_DELTA`：`text` 是**增量**（append），`_thinking` 标记推理
     * - `STREAM_MSG_NOTIFY` / `STREAM_CHUNK` / `FULL_MSG_NOTIFY`：`content.content_block` /
     *   `patch_op[].patch_value.content_block` 里 `block_type=10000` 的 `text_block.text`
     *   是**快照**（与已发文本做前缀对账取增量）
     * - `block_type=10040` 的 block_id 记作 reasoning 容器
     * - `SSE_REPLY_END` 结束（`end_type` 3 表示完成）
     */
    class TextParser {
        private var message = "default"
        private var active: Pair<String, String>? = null
        private val reasoningIds = HashSet<String>()
        private val textKinds = HashMap<Pair<String, String>, String>()
        private val views = HashMap<Triple<String, String, String>, String>()
        private val emitted = HashMap<Pair<String, String>, String>()
        private var lastTextKind = "content"

        /** 喂一个事件；返回 (kind, delta) 列表，kind ∈ content/reasoning。 */
        fun feed(payload: JsonObject): List<Pair<String, String>> {
            val meta = payload.get("meta")?.takeIf { it.isJsonObject }?.asJsonObject
            select(payload.str("message_id").ifEmpty { meta?.str("message_id").orEmpty() })
            return when (payload.str("_event")) {
                "FULL_MSG_NOTIFY" -> {
                    val msg = payload.get("message")?.takeIf { it.isJsonObject }?.asJsonObject
                        ?: return emptyList()
                    if (msg.str("user_type").ifEmpty { "2" } != "2") return emptyList()
                    select(msg.str("message_id"))
                    val blockList = msg.get("content_block")?.takeIf { it.isJsonArray }?.asJsonArray
                        ?: parseBlocksFromString(msg.str("content"))
                        ?: return emptyList()
                    blocks(blockList, append = false, source = "blocks")
                }
                "CHUNK_DELTA" -> {
                    val text = payload.str("text")
                    if (text.isEmpty()) return emptyList()
                    val key = if (payload.str("block_id").isNotEmpty()) {
                        message to payload.str("block_id")
                    } else active ?: (message to "default")
                    val kind = when {
                        payload.has("_thinking") -> if (payload.get("_thinking").asBoolean) "reasoning" else "content"
                        else -> textKinds[key] ?: lastTextKind
                    }
                    textDelta(key, kind, text, "delta", append = true)
                }
                else -> {
                    val out = ArrayList<Pair<String, String>>()
                    var handled = false
                    val content = payload.get("content")?.takeIf { it.isJsonObject }?.asJsonObject
                    val blocks0 = content?.get("content_block")?.takeIf { it.isJsonArray }?.asJsonArray
                    if (blocks0 != null) {
                        out.addAll(blocks(blocks0, append = false, source = "blocks"))
                        handled = true
                    }
                    val patches = payload.get("patch_op")?.takeIf { it.isJsonArray }?.asJsonArray
                    if (patches != null) {
                        for (el in patches) {
                            val p = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                            val v = p.get("patch_value")?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                            val bs = v.get("content_block")?.takeIf { it.isJsonArray }?.asJsonArray ?: continue
                            val append = p.str("patch_type") == "1"
                            out.addAll(blocks(bs, append, "blocks"))
                            handled = true
                        }
                    }
                    if (!handled) out.addAll(extractTextFragments(payload))
                    out
                }
            }
        }

        private fun parseBlocksFromString(raw: String): JsonArray? {
            if (raw.isEmpty()) return null
            return runCatching {
                val el = JsonParser.parseString(raw)
                when {
                    el.isJsonArray -> el.asJsonArray
                    el.isJsonObject -> el.asJsonObject.get("content_block")
                        ?.takeIf { it.isJsonArray }?.asJsonArray
                    else -> null
                }
            }.getOrNull()
        }

        private fun select(identity: String) {
            if (identity.isNotEmpty() && identity != message) {
                message = identity
                active = null
                reasoningIds.clear()
                lastTextKind = "content"
            }
        }

        private fun textDelta(
            key: Pair<String, String>,
            kind: String,
            text: String,
            source: String,
            append: Boolean,
        ): List<Pair<String, String>> {
            if (text.isEmpty()) return emptyList()
            val previous = emitted[key] ?: ""
            val sourceKey = Triple(key.first, key.second, source)
            val prior = views[sourceKey]
            val value = if (append) {
                (if (prior == null) (if (previous.startsWith(text)) "" else previous) else prior) + text
            } else {
                text
            }
            views[sourceKey] = value
            return when {
                value.startsWith(previous) -> {
                    val delta = value.substring(previous.length)
                    emitted[key] = value
                    if (delta.isNotEmpty()) listOf(kind to delta) else emptyList()
                }
                // 上游修订了已输出文本：不保真，放弃（比丢字或重复好）
                previous.startsWith(value) -> emptyList()
                else -> listOf(kind to value)
            }
        }

        private fun blocks(list: JsonArray, append: Boolean, source: String): List<Pair<String, String>> {
            val out = ArrayList<Pair<String, String>>()
            for (el in list) {
                val b = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                if (b.str("block_type") == "10040" && b.str("block_id").isNotEmpty()) {
                    reasoningIds.add(b.str("block_id"))
                }
            }
            for (el in list) {
                val b = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                if (b.str("block_type") != "10000") continue
                val content = b.get("content")?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val info = content.get("text_block")?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val text = info.str("text")
                if (text.isEmpty()) continue
                val blockId = b.str("block_id").ifEmpty { "default" }
                val key = message to blockId
                var kind = kindOf(b)
                if (info.str("icon_url").contains("deep_think", true) ||
                    info.str("icon_url_dark").contains("deep_think", true)
                ) kind = "reasoning"
                active = key
                lastTextKind = kind
                textKinds[key] = kind
                out.addAll(textDelta(key, kind, text, source, append))
            }
            return out
        }

        private fun kindOf(block: JsonObject): String {
            val control = block.get("control_info")?.takeIf { it.isJsonObject }?.asJsonObject
            val parent = block.str("parent_id").ifEmpty {
                block.str("parent_block_id").ifEmpty { control?.str("parent_block_id").orEmpty() }
            }
            return if (block.str("block_id") in reasoningIds || parent in reasoningIds) "reasoning" else "content"
        }

        private fun extractTextFragments(payload: JsonObject): List<Pair<String, String>> {
            val out = ArrayList<Pair<String, String>>()
            val event = payload.str("_event")
            if (event == "CHUNK_DELTA") {
                val text = payload.str("text")
                if (text.isNotEmpty()) out.add("content" to text)
                return out
            }
            if (event !in setOf("STREAM_MSG_NOTIFY", "STREAM_CHUNK", "")) return out
            val content = payload.get("content")?.takeIf { it.isJsonObject }?.asJsonObject
            val bs = content?.get("content_block")?.takeIf { it.isJsonArray }?.asJsonArray ?: return out
            for (el in bs) {
                val b = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                if (b.str("block_type") != "10000") continue
                val info = b.get("content")?.takeIf { it.isJsonObject }?.asJsonObject
                    ?.get("text_block")?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val text = info.str("text")
                if (text.isNotEmpty()) out.add(kindOf(b) to text)
            }
            return out
        }
    }

    /** 上游错误码分类（对照 transport.classify_body_error）。 */
    data class UpErr(val kind: String, val message: String, val code: String = "")

    fun classifyBodyError(payload: JsonObject): UpErr? {
        val code = payload.str("error_code").ifEmpty { payload.str("code") }
            .ifEmpty { payload.str("status_code") }
        if (code.isEmpty() || code == "0" || code == "200") {
            if (payload.str("_event") == "STREAM_ERROR") {
                return UpErr("server", "Doubao reported a stream error.", "upstream_stream_error")
            }
            return null
        }
        return when (code) {
            "710012001" -> UpErr("session_dead", "豆包登录已失效，请重新导入账号", code)
            "710022002", "710022004", "712010702" -> UpErr("challenge", "豆包要求账号验证（$code）", code)
            "710022005", "710022006" -> UpErr("soft_rate", "豆包账号被限流（$code）", code)
            else -> {
                val message = payload.str("message").ifEmpty { payload.str("msg") }.ifEmpty { "upstream error" }
                UpErr("server", "Doubao error $code: $message", code)
            }
        }
    }
}

private fun JsonObject.str(key: String): String = runCatching {
    get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString.orEmpty()
}.getOrDefault("")

private fun JsonElement.asJsonObjectOrNull(): JsonObject? = takeIf { it.isJsonObject }?.asJsonObject
