package dev.aigw.core.provider.marvis

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.core.util.arrayOrNull
import dev.aigw.core.util.asObjectOrNull
import dev.aigw.core.util.objOrNull
import dev.aigw.core.util.str

/**
 * Marvis 文本桥接（对照 try2223/magpie-marvis-2api PR #52 的 tool-bridge.mjs）。
 *
 * 上游 2027-01-01 起对部分受限账号「只要带 tools（连唯一一个 invoke_mcp_tool）就 403 4100406」。
 * 0.5.15 的全量打包已经绕不过去 → 403 后去掉 tools 重发一次，把工具调用协议写成文本：
 *  1. 工具定义（名字 / 说明 / 参数 schema）与调用格式写进最后一条 user 消息；
 *  2. 历史里的 assistant.tool_calls / role:tool 摊平成纯文本；
 *  3. 上游强制 stream:false，拿到完整正文后解析 `<tool_call>{...}</tool_call>`；
 *  4. 还原成标准 OpenAI tool_calls（客户端要流式就合成 SSE）。
 */
object MarvisToolBridge {

    private val TOOL_CALL_BLOCK = Regex(
        "<tool_call([^>]*)>\\s*([\\s\\S]*?)\\s*</tool_call>",
        RegexOption.IGNORE_CASE,
    )

    /** 开标签上的 name 属性：`<tool_call name="user_ask">{...}</tool_call>`（上游另一种写法）。 */
    private val TOOL_CALL_NAME_ATTR = Regex("name\\s*=\\s*[\"']([^\"']+)[\"']")

    /**
     * 上游模型（deepseek-v4.1-flash）除了吐 `<tool_call>`，还会吐 **DeepSeek 原生 DSML**
     * 工具语法（训练里带出来的），例如：
     *
     *   <｜｜DSML｜｜ calls>
     *   <｜｜DSML｜｜ invoke name="memory_write">
     *   <｜｜DSML｜｜ parameter name="tool_title" string="true">记录蓝奏云技能建立</｜｜DSML｜｜ parameter>
     *   <｜｜DSML｜｜ parameter name="content" string="true">## …</｜｜DSML｜｜ parameter>
     *   </｜｜DSML｜｜ invoke>
     *   </｜｜DSML｜｜ calls>
     *
     * 2027-01-01 实测用户会话里 14 条请求都带着这种乱码（客户端原样显示在正文里）。
     * 下面是 DSML 的四个标记（`｜` 是全角 U+FF5C，不是 ASCII 竖线）。
     */
    private const val DSML = "\uFF5C\uFF5CDSML\uFF5C\uFF5C"

    /** `<｜｜DSML｜｜ invoke name="x">` … `</｜｜DSML｜｜ invoke>` */
    private val DSML_INVOKE = Regex(
        "<" + Regex.escape(DSML) + "\\s*invoke\\s+name\\s*=\\s*\"([^\"]+)\"[^>]*>([\\s\\S]*?)</" +
            Regex.escape(DSML) + "\\s*invoke\\s*>",
    )

    /** `<｜｜DSML｜｜ parameter name="x" string="true">值</｜｜DSML｜｜ parameter>` */
    private val DSML_PARAM = Regex(
        "<" + Regex.escape(DSML) + "\\s*parameter\\s+name\\s*=\\s*\"([^\"]+)\"([^>]*)>([\\s\\S]*?)</" +
            Regex.escape(DSML) + "\\s*parameter\\s*>",
    )

    /** 任意 DSML 残留标签（开/闭），解析完要清干净，否则正文里仍会出现乱码。 */
    private val DSML_ANY_TAG = Regex(
        "<(?:/?)" + Regex.escape(DSML) + "\\s*[a-zA-Z_]+[^>]*>",
    )

    /** `<tool_call>` 块的长度上限防线：内容过长会被认为不是工具调用（防止整篇正文被吞掉）。 */
    private const val MAX_BLOCK_CHARS = 20000

    /** 解析失败的 <tool_call> 占位名（applyBridgeCalls 会丢掉，只把正文吐给客户端）。 */
    internal const val UNPARSED_MARK = "__unparsed__"

    /**
     * 安全取字符串字段。
     *
     * ★ 不能直接用 `JsonObject.str(key)`：`dev.aigw.core.util.str` 是带默认参数的扩展，
     * 在 object 内部只传一个参数时，Kotlin 会**优先解析成 `JsonObject.get(String)`**（成员函数优先），
     * 返回的是 `JsonElement`，上面的 `.trim()` / `.lowercase()` / `.ifEmpty{}` 全部会走到
     * `JsonElement` 的兜底实现并抛 `UnsupportedOperationException("q")` ——
     * 服务端就变成 500 `internal_error` / message=`q`。这里显式传 fallback 就避开了重载歧义。
     */
    private fun sf(o: JsonObject?, key: String): String = o?.str(key, "").orEmpty().trim()

    private class Def(val name: String, val description: String, val parameters: String)

    private fun textOf(el: com.google.gson.JsonElement?): String {
        if (el == null || el.isJsonNull) return ""
        if (el.isJsonPrimitive) return if (el.asJsonPrimitive.isString) el.asString else el.toString()
        if (el.isJsonArray) {
            val out = ArrayList<String>()
            for (b in el.asJsonArray) {
                if (b.isJsonPrimitive && b.asJsonPrimitive.isString) out.add(b.asString)
                else b.asObjectOrNull()?.let { o -> sf(o, "text").takeIf { it.isNotEmpty() }?.let { out.add(it) } }
            }
            return out.joinToString("\n")
        }
        return sf(el.asObjectOrNull(), "text")
    }

    private fun defOf(tool: JsonObject): Def? {
        val fn = tool.objOrNull("function") ?: tool
        val name = sf(fn, "name")
        if (name.isEmpty()) return null
        val desc = sf(fn, "description")
        val params = fn.get("parameters") ?: fn.get("input_schema") ?: JsonObject()
        return Def(name, desc, params.toString())
    }

    /** 工具定义 + 调用格式说明（写进最后一条 user 消息）。 */
    fun toolBridgePrompt(tools: JsonArray): String {
        val defs = ArrayList<Def>()
        for (el in tools) {
            (el.takeIf { it.isJsonObject }?.asJsonObject)?.let { defOf(it) }?.let { defs.add(it) }
        }
        if (defs.isEmpty()) return ""
        val lines = ArrayList<String>()
        lines.add("【工具调用协议】")
        lines.add("本次对话没有原生工具接口。需要调用工具时，请在回复正文里输出 <tool_call> 块；系统会执行它，并把结果放到下一条用户消息里返回给你。")
        lines.add("可用工具（名称 / 说明 / 参数 JSON Schema）：")
        for (d in defs) {
            lines.add("### ${d.name}\n${d.description}\nparameters: ${d.parameters}")
        }
        lines.add("调用格式（每个工具调用一个块，需要多个就连续输出多个）：")
        lines.add("<tool_call>{\"name\": \"工具名\", \"arguments\": {参数对象}}</tool_call>")
        lines.add("要求：name 必须是上面列出的工具名；arguments 必须是符合对应 parameters 的 JSON 对象；不需要调用工具时直接正常回答，不要输出 <tool_call>；不要自己编造工具结果。")
        lines.add("★ 禁止使用 DSML / <｜｜DSML｜｜ invoke> / <｜｜DSML｜｜ parameter> 这类工具标记，也禁止输出 </｜｜DSML｜｜ calls>；结束标记只能是 </tool_call>。")
        return lines.joinToString("\n")
    }

    /** 把历史里的工具调用 / 工具结果摊平成纯文本。 */
    private fun flattenToolHistory(messages: JsonArray): JsonArray {
        val callNames = HashMap<String, String>()
        val out = JsonArray()
        for (el in messages) {
            val raw = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val role = sf(raw, "role").lowercase()
            when {
                role == "assistant" && raw.has("tool_calls") && raw.get("tool_calls").isJsonArray &&
                    raw.getAsJsonArray("tool_calls").size() > 0 -> {
                    val blocks = ArrayList<String>()
                    for (tcEl in raw.getAsJsonArray("tool_calls")) {
                        val tc = tcEl.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                        // 0.5.15 把历史里的 tool_call 改成了 invoke_mcp_tool 别名，这里先还原成原工具名
                        var name = ""
                        var argsStr = ""
                        val fn = tc.objOrNull("function")
                        name = sf(fn, "name").ifEmpty { sf(tc, "name") }
                        var args: com.google.gson.JsonElement? = fn?.get("arguments") ?: tc.get("arguments")
                        if (name == MarvisToolPack.PACKED_TOOL_NAME) {
                            val unpacked = MarvisToolPack.unpack(name, args?.let { if (it.isJsonPrimitive) it.asString else it.toString() } ?: "{}")
                            if (unpacked != null) {
                                name = unpacked.first
                                args = JsonParser.parseString(unpacked.second).let { if (it.isJsonObject) it else JsonObject() }
                                argsStr = unpacked.second
                            }
                        }
                        if (name.isEmpty()) continue
                        val obj: JsonObject = when {
                            args == null || args.isJsonNull -> JsonObject()
                            args.isJsonObject -> args.asJsonObject
                            args.isJsonPrimitive && args.asJsonPrimitive.isString ->
                                runCatching { JsonParser.parseString(args.asString).asJsonObject }.getOrNull()
                                    ?: JsonObject()
                            else -> JsonObject()
                        }
                        if (tc.has("id")) callNames[sf(tc, "id")] = name
                        blocks.add("<tool_call>{\"name\":${JsonObject().apply { addProperty("name", name) }["name"]},\"arguments\":$obj}</tool_call>")
                        if (argsStr.isEmpty()) argsStr = obj.toString()
                    }
                    val m = JsonObject()
                    for ((k, v) in raw.entrySet()) if (k != "tool_calls" && k != "function_call") m.add(k, v)
                    val text = textOf(raw.get("content"))
                    m.addProperty("content", (listOf(text, blocks.joinToString("\n"))).filter { it.isNotEmpty() }.joinToString("\n"))
                    out.add(m)
                }
                role == "tool" || role == "function" -> {
                    val name = callNames[sf(raw, "tool_call_id")].orEmpty().ifEmpty { sf(raw, "name") }
                    val text = textOf(raw.get("content"))
                    val m = JsonObject()
                    m.addProperty("role", "user")
                    m.addProperty("content", "【工具结果${if (name.isNotEmpty()) " $name" else ""}】\n$text")
                    out.add(m)
                }
                role == "system" || role == "developer" -> {
                    val m = JsonObject()
                    m.addProperty("role", "user")
                    m.addProperty("content", textOf(raw.get("content")))
                    out.add(m)
                }
                else -> out.add(raw)
            }
        }
        return mergeAdjacentUser(out)
    }

    private fun mergeAdjacentUser(messages: JsonArray): JsonArray {
        val out = JsonArray()
        for (el in messages) {
            val m = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val prev = if (out.size() > 0) out[out.size() - 1].takeIf { it.isJsonObject }?.asJsonObject else null
            if (prev != null && sf(prev, "role") == "user" && sf(m, "role") == "user") {
                val merged = JsonObject()
                for ((k, v) in prev.entrySet()) merged.add(k, v)
                merged.addProperty("content", listOf(textOf(prev.get("content")), textOf(m.get("content"))).filter { it.isNotEmpty() }.joinToString("\n\n"))
                out.set(out.size() - 1, merged)
            } else {
                out.add(m)
            }
        }
        return out
    }

    private fun injectPrompt(messages: JsonArray, prompt: String) {
        if (prompt.isEmpty()) return
        for (i in messages.size() - 1 downTo 0) {
            val m = messages[i].takeIf { it.isJsonObject }?.asJsonObject ?: continue
            if (sf(m, "role") != "user") continue
            val text = textOf(m.get("content"))
            m.addProperty("content", if (text.isNotEmpty()) "$text\n\n$prompt" else prompt)
            return
        }
        val m = JsonObject()
        m.addProperty("role", "user")
        m.addProperty("content", prompt)
        messages.add(m)
    }

    /**
     * 构造文本桥接请求体：去掉 tools 等字段、摊平工具历史、把工具说明写进 user 消息、强制非流式。
     * 传入 [officialSystem] 时把它放在 system 里（上游「无 tools + 官方 Marvis system 模板 → 200」）。
     */
    fun buildToolBridgeBody(json: JsonObject, tools: JsonArray, officialSystem: String): JsonObject? {
        if (tools.size() == 0) return null
        val messages = json.arrayOrNull("messages") ?: return null
        if (messages.size() == 0) return null
        val out = JsonObject()
        for ((k, v) in json.entrySet()) {
            if (k in setOf("tools", "tool_choice", "parallel_tool_calls", "functions", "function_call", "stream_options")) continue
            out.add(k, v)
        }
        out.addProperty("stream", false)
        val flat = flattenToolHistory(messages)
        injectPrompt(flat, toolBridgePrompt(tools))
        if (officialSystem.isNotEmpty()) {
            val withSystem = JsonArray()
            val sys = JsonObject()
            sys.addProperty("role", "system")
            sys.addProperty("content", officialSystem)
            withSystem.add(sys)
            for (el in flat) withSystem.add(el)
            out.add("messages", withSystem)
        } else {
            out.add("messages", flat)
        }
        return out
    }

    class Call(val name: String, val args: JsonObject)

    private fun parseCallPayload(inner: String): Call? {
        var s = inner.trim()
        s = s.replace(Regex("^```(?:json)?\\s*", RegexOption.IGNORE_CASE), "")
        s = s.replace(Regex("\\s*```$"), "").trim()
        val obj = runCatching { JsonParser.parseString(s).asJsonObject }.getOrNull()
            ?: parseLooseObject(s) ?: return null
        val fn = obj.objOrNull("function") ?: obj
        val name = sf(fn, "name").ifEmpty { sf(obj, "tool_name") }.ifEmpty { sf(obj, "tool") }
        if (name.isEmpty()) return null
        var argsEl: com.google.gson.JsonElement? = fn.get("arguments") ?: fn.get("parameters") ?: fn.get("input") ?: obj.get("arguments")
        val args: JsonObject = when {
            argsEl == null || argsEl.isJsonNull -> JsonObject()
            argsEl.isJsonObject -> argsEl.asJsonObject
            argsEl.isJsonPrimitive && argsEl.asJsonPrimitive.isString ->
                runCatching { JsonParser.parseString(argsEl.asString).asJsonObject }.getOrNull() ?: JsonObject()
            else -> JsonObject()
        }
        return Call(name, unwrapArgs(args))
    }

    /**
     * 从模型正文里解析工具调用；返回 calls 与去掉调用块后的正文（乱码会被清干净）。
     *
     * 支持三种写法（上游 deepseek 会混着吐）：
     *  ① 标准 `<tool_call>{json}</tool_call>`
     *  ② 未闭合的 `<tool_call>{json}` + DSML 收尾标签（上游常见）
     *  ③ DeepSeek 原生 DSML：`<｜｜DSML｜｜ invoke name="x"><｜｜DSML｜｜ parameter name="y">…`
     */
    fun parseBridgedToolCalls(text: String): Pair<List<Call>, String> {
        if (text.isEmpty()) return emptyList<Call>() to text
        val calls = ArrayList<Call>()
        var rest = text

        // ① 闭合的 <tool_call> 块（两种：`<tool_call>{json}</tool_call>` 与 `<tool_call name="x">{args}</tool_call>`）
        rest = TOOL_CALL_BLOCK.replace(rest) { m ->
            val attrs = m.groupValues[1]
            val body = m.groupValues[2]
            val attrName = TOOL_CALL_NAME_ATTR.find(attrs)?.groupValues?.get(1)?.trim().orEmpty()
            val call = if (attrName.isNotEmpty()) attrCall(attrName, body) else parseCallPayload(body)
            if (call == null) {
                // 解析不了也别把整块吐给客户端（那正是用户看到的乱码）；记下来由调用方决定
                calls.add(Call(UNPARSED_MARK, JsonObject()))
                ""
            } else {
                calls.add(call); ""
            }
        }

        // ② 未闭合的 <tool_call ...>：从标签到第一个 DSML 标签（或 </tool_call> / 文末）
        if (calls.isEmpty()) {
            val open = Regex("<tool_call([^>]*)>", RegexOption.IGNORE_CASE).find(rest)
            if (open != null) {
                val head = rest.substring(0, open.range.first)
                var body = rest.substring(open.range.last + 1)
                var tail = ""
                val cut = DSML_ANY_TAG.find(body) ?: Regex("</tool_call>", RegexOption.IGNORE_CASE).find(body)
                if (cut != null) {
                    tail = body.substring(cut.range.first)
                    body = body.substring(0, cut.range.first)
                }
                val attrName = TOOL_CALL_NAME_ATTR.find(open.groupValues[1])?.groupValues?.get(1)?.trim().orEmpty()
                val call = if (attrName.isNotEmpty()) attrCall(attrName, body) else parseCallPayload(body)
                if (call != null) {
                    calls.add(call)
                    rest = head + tail
                }
            }
        }

        // ③ DeepSeek 原生 DSML invoke 块
        if (calls.isEmpty()) {
            rest = DSML_INVOKE.replace(rest) { m ->
                val name = m.groupValues[1].trim()
                val body = m.groupValues[2]
                if (name.isEmpty()) {
                    m.value
                } else {
                    calls.add(Call(name, dsmlArgs(body)))
                    ""
                }
            }
        }

        // ④ 残余的 DSML 标签（开/闭、孤立）一律清掉，别再漏进正文被用户看到
        rest = DSML_ANY_TAG.replace(rest, "")
        // 顺手清掉 DSML 结构里孤立的花括号/尖括号残渣行
        rest = rest.replace(Regex("(?m)^\\s*[{}]\\s*$"), "")

        if (calls.isEmpty()) return emptyList<Call>() to text
        return calls to rest.replace(Regex("\\n{3,}"), "\n\n").trim()
    }

    /** 正文里是否带 DSML 工具标记（U+FF5C 全角竖线，不是 ASCII |）。 */
    fun hasDsml(text: String): Boolean = text.contains(DSML) || text.contains("｜DSML｜")

    /**
     * 把正文里的 DSML / <tool_call> 全部清掉，只留人话。
     * 用途：客户端把上游吐的乱码原样带回来做第二问时，请求历史里要洗掉它们。
     */
    fun stripDsml(text: String): String {
        if (text.isEmpty()) return text
        val (calls, rest) = parseBridgedToolCalls(text)
        if (calls.isNotEmpty()) return rest
        // 解析不成调用（结构残缺）也要把标签清掉，否则乱码照样留在正文里
        return DSML_ANY_TAG.replace(text, "")
            .replace(Regex("</?tool_call[^>]*>", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
    }

    /**
     * 请求历史清洗（就地改 root）：把历史里残留的 DSML / `<tool_call>` 乱码从 content 里剥干净。
     *
     * ★ 只剥离，不补 `tool_calls`：客户端那一轮没有返回匹配的 tool 结果，
     *   硬补 tool_calls 会破坏 OpenAI 协议（assistant.tool_calls 后面必须跟 role=tool），上游直接 400。
     * 返回是否改动过。
     */
    fun sanitizeHistory(root: JsonObject): Boolean {
        val messages = root.arrayOrNull("messages") ?: return false
        var changed = false
        for (el in messages) {
            val m = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val contentEl = m.get("content") ?: continue
            if (!(contentEl.isJsonPrimitive && contentEl.asJsonPrimitive.isString)) continue
            val text = contentEl.asString
            if (!hasDsml(text) && !text.contains("<tool_call")) continue
            val cleaned = stripDsml(text).trim()
            if (cleaned == text.trim()) continue
            // ★ 不能写 JsonNull：这条 assistant 没有 tool_calls，content:null 会被上游判 400；空串最安全
            m.addProperty("content", cleaned)
            changed = true
        }
        return changed
    }

    /** 把 DSML 的 `<｜｜DSML｜｜ parameter name="x" string="true">值</｜｜DSML｜｜ parameter>` 收成 JsonObject。 */
    private fun dsmlArgs(body: String): JsonObject {
        val out = JsonObject()
        for (m in DSML_PARAM.findAll(body)) {
            val name = m.groupValues[1].trim()
            if (name.isEmpty()) continue
            val attrs = m.groupValues[2]
            val raw = m.groupValues[3].removePrefix("\n").removeSuffix("\n")
            if (Regex("string\\s*=\\s*\"false\"").containsMatchIn(attrs)) {
                val parsed = runCatching { JsonParser.parseString(raw.trim()) }.getOrNull()
                if (parsed != null && !parsed.isJsonNull) { out.add(name, parsed) ; continue }
            }
            out.addProperty(name, raw)
        }
        return out
    }

    /** `<tool_call name="x">{args}</tool_call>`：名字在属性里，块体是参数对象本身。 */
    /**
     * 宽松 JSON 解析：模型写的 `"command":"… exec "pm dump …" …"` 里嵌了**未转义双引号**，
     * 严格 JSON 会直接解析失败（实测 16:00 那轮就这么把整块当正文吐回客户端 → 用户看到乱码）。
     *
     * 修法：逐字符走一遍字符串状态机——遇到字符串内的引号时，看它后面是否紧跟
     * `,` / `}` / `]` / `:` 加可选空白（合法的串结束）或行尾；否则把它当内容，转义成 \"。
     * 另外把字符串里未转义的裸换行也转成 \n。
     */
    internal fun parseLooseObject(s: String): JsonObject? {
        val fixed = jsonEscapeInnerQuotes(s)
        return runCatching { JsonParser.parseString(fixed).asJsonObject }.getOrNull()
    }

    /** 把 JSON 文本里「字符串内部的裸引号 / 裸换行 / 裸制表符」补齐成合法转义。 */
    internal fun jsonEscapeInnerQuotes(src: String): String {
        val sb = StringBuilder(src.length + 32)
        var inStr = false
        var i = 0
        val n = src.length
        while (i < n) {
            val c = src[i]
            if (!inStr) {
                if (c == '"') inStr = true
                sb.append(c)
                i++
                continue
            }
            // inStr
            if (c == '\\' && i + 1 < n) {
                sb.append(c).append(src[i + 1])
                i += 2
                continue
            }
            if (c == '"') {
                // 判断：这个引号是「串结束」还是「内容里的裸引号」？
                var k = i + 1
                while (k < n && (src[k] == ' ' || src[k] == '\t' || src[k] == '\n' || src[k] == '\r')) k++
                val nextChar = if (k < n) src[k] else '\u0000'
                val looksLikeEnd = nextChar == ',' || nextChar == '}' || nextChar == ']' || nextChar == ':' ||
                    k >= n
                if (looksLikeEnd) {
                    inStr = false
                    sb.append('"')
                } else {
                    // 内容里的裸引号：转义
                    sb.append("\\\"")
                }
                i++
                continue
            }
            when (c) {
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> sb.append(c)
            }
            i++
        }
        return sb.toString()
    }

    /**
     * 上游模型还会把参数套两层：`{"arguments":{"command":"…"}}` / `{"parameters":{…}}`。
     * 不剥的话客户端会报「missing required parameter command」（2027-01-01 16:00 实测）。
     */
    internal fun unwrapArgs(a: JsonObject): JsonObject {
        var cur = a
        var guard = 0
        while (guard++ < 4) {
            val keys = cur.keySet()
            if (keys.size != 1) break
            val k = keys.first()
            if (k != "arguments" && k != "parameters" && k != "args" && k != "input") break
            val inner = cur.objOrNull(k) ?: break
            cur = inner
        }
        return cur
    }

    /**
     * 工具调用的 arguments 字符串被套了两层（`{"arguments":{"command":…}}`）时剥一层。
     * 客户端会报 missing required parameter / Blocked invalid tool call（实测 16:00 那一轮）。
     */
    fun normalizeArgsString(argsJson: String): String {
        val o = runCatching { JsonParser.parseString(argsJson).asJsonObject }.getOrNull() ?: return argsJson
        val inner = unwrapArgs(o)
        return if (inner === o) argsJson else inner.toString()
    }

    private fun attrCall(name: String, body: String): Call? {
        var s = body.trim()
        s = s.replace(Regex("^```(?:json)?\\s*", RegexOption.IGNORE_CASE), "")
        s = s.replace(Regex("\\s*```$"), "").trim()
        val obj = runCatching { JsonParser.parseString(s).asJsonObject }.getOrNull()
            ?: parseLooseObject(s) ?: return null
        val args = obj.objOrNull("arguments") ?: obj.objOrNull("parameters") ?: obj
        return Call(name.trim(), unwrapArgs(args))
    }

    private fun newCallId(): String =
        "call_" + java.util.UUID.randomUUID().toString().replace("-", "").take(24)

    /**
     * 把非流式 chat.completion 的 message.content 里的 `<tool_call>` 块变成标准 tool_calls（就地改）。
     * 返回改动过的调用数量。
     */
    fun applyBridgeCalls(json: JsonObject): Int {
        val choices = json.arrayOrNull("choices") ?: return 0
        var count = 0
        for (chEl in choices) {
            val choice = chEl.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val msg = choice.objOrNull("message") ?: continue
            val content = msg.get("content")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString ?: continue
            val (calls, rest) = parseBridgedToolCalls(content)
            if (calls.isEmpty()) continue
            val arr = JsonArray()
            for (c in calls) {
                if (c.name == UNPARSED_MARK) continue          // 解析不了的块：丢弃，绝不当正文给用户
                arr.add(JsonObject().apply {
                    addProperty("id", newCallId())
                    addProperty("type", "function")
                    add("function", JsonObject().apply {
                        addProperty("name", c.name)
                        addProperty("arguments", c.args.toString())
                    })
                })
            }
            if (arr.size() == 0) {
                if (rest.isEmpty()) msg.add("content", com.google.gson.JsonNull.INSTANCE) else msg.addProperty("content", rest)
                count++
                continue
            }
            msg.add("tool_calls", arr)
            if (rest.isEmpty()) msg.add("content", com.google.gson.JsonNull.INSTANCE) else msg.addProperty("content", rest)
            choice.addProperty("finish_reason", "tool_calls")
            count += calls.size
        }
        return count
    }

    /** 把非流式 JSON 合成 OpenAI SSE（客户端要流式时用）。 */
    fun jsonToSse(json: JsonObject, fallbackModel: String): String {
        val id = sf(json, "id").ifEmpty { "chatcmpl-" + java.util.UUID.randomUUID().toString().take(8) }
        val created = runCatching { json.get("created").asLong }.getOrNull() ?: (System.currentTimeMillis() / 1000)
        val model = sf(json, "model").ifEmpty { fallbackModel }
        val sb = StringBuilder()
        fun emit(delta: JsonObject, finish: String? = null) {
            val chunk = JsonObject().apply {
                addProperty("id", id)
                addProperty("object", "chat.completion.chunk")
                addProperty("created", created)
                addProperty("model", model)
                add("choices", JsonArray().apply {
                    add(JsonObject().apply {
                        addProperty("index", 0)
                        add("delta", delta)
                        if (finish == null) add("finish_reason", com.google.gson.JsonNull.INSTANCE)
                        else addProperty("finish_reason", finish)
                    })
                })
            }
            sb.append("data: ").append(chunk).append("\n\n")
        }
        val choice = json.arrayOrNull("choices")?.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
        val msg = choice.objOrNull("message") ?: JsonObject()
        emit(JsonObject().apply { addProperty("role", "assistant") })
        val reasoning = sf(msg, "reasoning_content")
        if (reasoning.isNotEmpty()) emit(JsonObject().apply { addProperty("reasoning_content", reasoning) })
        val content = msg.get("content")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString.orEmpty()
        if (content.isNotEmpty()) emit(JsonObject().apply { addProperty("content", content) })
        val tcs = msg.arrayOrNull("tool_calls")
        if (tcs != null && tcs.size() > 0) {
            val out = JsonArray()
            var idx = 0
            for (tc in tcs) {
                val o = tc.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                out.add(JsonObject().apply {
                    addProperty("index", idx++)
                    addProperty("id", sf(o, "id").ifEmpty { newCallId() })
                    addProperty("type", "function")
                    add("function", o.objOrNull("function") ?: JsonObject())
                })
            }
            emit(JsonObject().apply { add("tool_calls", out) })
        }
        emit(JsonObject(), sf(choice, "finish_reason").ifEmpty { "stop" })
        // ★ usage 也要带上：客户端（RikkaHub 等）按 stream_options.include_usage 收尾统计 token，
        //   桥接是「非流式上游 → 合成 SSE」，不补这条客户端就永远显示 0 token（2027-01-01 自查）。
        val usage = json.objOrNull("usage")
        if (usage != null && usage.size() > 0) {
            val usageChunk = JsonObject().apply {
                addProperty("id", id)
                addProperty("object", "chat.completion.chunk")
                addProperty("created", created)
                addProperty("model", model)
                add("choices", JsonArray())
                add("usage", usage)
            }
            sb.append("data: ").append(usageChunk).append("\n\n")
        }
        sb.append("data: [DONE]\n\n")
        return sb.toString()
    }
}
