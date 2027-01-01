package dev.aigw.core.provider.marvis

import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.core.util.arrayOrNull
import dev.aigw.core.util.objOrNull
import dev.aigw.core.util.str

/**
 * Marvis 工具打包（对照 try2223/magpie-marvis-2api 0.5.14 / 0.5.15）。
 *
 * 上游 2026-12-31 起 `tools` 数量 ≥ 3 → 403 4100406；2027-01-01 起对部分受限账号
 * **只要 tools 非空就 403**（实测唯一放行的是「只有一个工具且工具名为 `invoke_mcp_tool`」）。
 *
 * 做法（全量打包，tools 总数恒为 1）：
 *  - 把所有工具（名称/描述/参数 schema）写进唯一别名工具 `invoke_mcp_tool` 的 description；
 *  - 它的 parameters 是 `{tool_name: enum[原名...], arguments: object}`；
 *  - 请求历史里上一轮的 `tool_calls` 名字/参数同步改写成别名形态（否则模型对不上账）；
 *  - 响应侧（流式/非流式）把别名调用拆回原工具名 + 原参数。
 */
object MarvisToolPack {

    /** 别名工具名（官方客户端在用的名字，中性）。 */
    const val PACKED_TOOL_NAME = "invoke_mcp_tool"

    data class Packed(val tools: JsonArray, val packed: Boolean, val packedNames: List<String>)

    private data class Fn(val name: String, val description: String, val parametersJson: String)

    private fun fnOf(tool: JsonObject): Fn? {
        val fn = tool.objOrNull("function") ?: tool
        val name = fn.str("name").trim()
        if (name.isEmpty()) return null
        val desc = fn.str("description").trim()
        val params = fn.get("parameters") ?: fn.get("input_schema") ?: JsonObject()
        return Fn(name, desc, params.toString())
    }

    /**
     * 打包：tools 非空就全部塞进唯一的 `invoke_mcp_tool`（PACK_THRESHOLD = 1）。
     * 已经是单个 `invoke_mcp_tool` 的原样返回（不重复包一层）。
     */
    fun packTools(tools: JsonArray?): Packed {
        if (tools == null || tools.size() == 0) return Packed(tools ?: JsonArray(), false, emptyList())
        val fns = ArrayList<Fn>()
        for (el in tools) {
            val t = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            fnOf(t)?.let { fns.add(it) }
        }
        if (fns.isEmpty()) return Packed(tools, false, emptyList())
        if (fns.size == 1 && fns[0].name == PACKED_TOOL_NAME) {
            return Packed(tools, false, emptyList())
        }

        val names = fns.map { it.name }
        val sections = fns.joinToString("\n\n") { "### ${it.name}\n${it.description}\nparameters: ${it.parametersJson}" }
        val description =
            "统一工具入口。可用的分工具如下——用 tool_name 选工具，arguments 按它下面的 parameters 填写：\n\n" + sections

        val enumArr = JsonArray()
        names.forEach { enumArr.add(it) }
        val toolNameProp = JsonObject().apply {
            addProperty("type", "string")
            add("enum", enumArr)
            addProperty("description", "要调用的分工具名，必须是上方列表里的一个")
        }
        val argumentsProp = JsonObject().apply {
            addProperty("type", "object")
            addProperty("description", "调用该分工具的参数对象，按对应 parameters 填写")
            addProperty("additionalProperties", true)
        }
        val properties = JsonObject().apply {
            add("tool_name", toolNameProp)
            add("arguments", argumentsProp)
        }
        val required = JsonArray().apply { add("tool_name"); add("arguments") }
        val parameters = JsonObject().apply {
            addProperty("type", "object")
            add("properties", properties)
            add("required", required)
        }
        val function = JsonObject().apply {
            addProperty("name", PACKED_TOOL_NAME)
            addProperty("description", description)
            add("parameters", parameters)
        }
        val packedTool = JsonObject().apply {
            addProperty("type", "function")
            add("function", function)
        }
        return Packed(JsonArray().apply { add(packedTool) }, true, names)
    }

    /** 历史里的 tool_calls（已打包的工具名）改写成别名形态；返回有没有改过。 */
    fun repackHistory(root: JsonObject, packedNames: List<String>): Boolean {
        if (packedNames.isEmpty()) return false
        val set = packedNames.toSet()
        var touched = false
        val messages = root.arrayOrNull("messages") ?: return false
        for (el in messages) {
            val m = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val calls = m.arrayOrNull("tool_calls")
            if (calls != null) {
                for (tc in calls) {
                    val call = tc.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    val fn = call.objOrNull("function") ?: continue
                    val name = fn.str("name")
                    if (name !in set) continue
                    fn.addProperty("name", PACKED_TOOL_NAME)
                    fn.addProperty("arguments", wrapArgs(name, fn.get("arguments")))
                    touched = true
                }
            }
            // Anthropic 形状：content 块里的 tool_use
            val content = m.get("content")
            if (content != null && content.isJsonArray) {
                for (b in content.asJsonArray) {
                    val blk = b.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    if (blk.str("type") != "tool_use") continue
                    val name = blk.str("name")
                    if (name !in set) continue
                    val input = blk.objOrNull("input") ?: JsonObject()
                    blk.addProperty("name", PACKED_TOOL_NAME)
                    blk.add("input", JsonObject().apply {
                        addProperty("tool_name", name)
                        add("arguments", input)
                    })
                    touched = true
                }
            }
        }
        // tool_choice 指到被打包的工具 → 改指别名
        val choice = root.get("tool_choice")?.takeIf { it.isJsonObject }?.asJsonObject
        if (choice != null) {
            val fn = choice.objOrNull("function")
            val name = fn?.str("name") ?: choice.str("name")
            if (name in set) {
                if (fn != null) fn.addProperty("name", PACKED_TOOL_NAME)
                if (choice.has("name")) choice.addProperty("name", PACKED_TOOL_NAME)
                touched = true
            }
        }
        return touched
    }

    private fun wrapArgs(name: String, args: Any?): String {
        // arguments 在历史里通常是 **JSON 字符串**（"{\"a\":1}"），不能直接 toString 再解析
        //（那会得到 JsonPrimitive 字符串而不是对象）。先取出纯文本再解析。
        val raw = when (args) {
            is com.google.gson.JsonElement ->
                if (args.isJsonPrimitive && args.asJsonPrimitive.isString) args.asString else args.toString()
            null -> "{}"
            else -> args.toString()
        }
        val obj = JsonObject()
        obj.addProperty("tool_name", name)
        val parsed = runCatching { JsonParser.parseString(raw) }.getOrNull()
        if (parsed != null && parsed.isJsonObject) obj.add("arguments", parsed.asJsonObject)
        else obj.add("arguments", JsonObject())
        return obj.toString()
    }

    /** 这次 tool_call 是不是别名工具发出的。 */
    fun isPackedCall(name: String): Boolean = name == PACKED_TOOL_NAME

    /**
     * 把别名 tool_call 还原成原工具调用。
     * arguments 形如 {"tool_name":"read","arguments":{...}}；解析失败返回 null（调用方原样透传）。
     */
    fun unpack(name: String, argsJson: String): Pair<String, String>? {
        if (!isPackedCall(name)) return null
        val parsed = runCatching { JsonParser.parseString(argsJson) }.getOrNull()
            ?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val toolName = parsed.str("tool_name").trim()
        if (toolName.isEmpty()) return null
        val inner = parsed.get("arguments")?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
        return toolName to inner.toString()
    }

    /** 非流式响应体：把 choices[].message.tool_calls 里的别名调用拆回。返回有没有改过。 */
    fun unpackJson(root: JsonObject): Boolean {
        val choices = root.arrayOrNull("choices") ?: return false
        var touched = false
        for (c in choices) {
            val choice = c.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val msg = choice.objOrNull("message") ?: continue
            val calls = msg.arrayOrNull("tool_calls") ?: continue
            for (tc in calls) {
                val call = tc.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val fn = call.objOrNull("function") ?: continue
                val rawArgs = fn.get("arguments")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                val u = unpack(fn.str("name"), rawArgs)
                if (u != null) {
                    fn.addProperty("name", u.first)
                    fn.addProperty("arguments", u.second)
                    touched = true
                } else {
                    val fixed = MarvisToolBridge.normalizeArgsString(rawArgs)
                    if (fixed != rawArgs) { fn.addProperty("arguments", fixed); touched = true }
                }
            }
        }
        return touched
    }
}


/**
 * 流式 SSE 拆包（对应 hub 的 createUnpackStream）。
 *
 * delta.tool_calls 是增量的（name 只在首片出现、arguments 分多片），要改 arguments 结构必须等整串凑齐，
 * 所以：收到 tool_calls 增量时先攒着不下发，等 finish_reason / [DONE] 时一次性发还原后的分片。
 * 与 `LineTransformStream` 配合：每行喂进来，返回要下发的若干段文本。
 */
class MarvisToolUnpacker {
    private class Rec(var id: String = "", var type: String = "function", var name: String = "", val args: StringBuilder = StringBuilder())

    private val buffers = LinkedHashMap<Int, LinkedHashMap<Int, Rec>>()
    private var chunkId = ""

    private fun flushChoice(ci: Int): List<String> {
        val m = buffers.remove(ci) ?: return emptyList()
        if (m.isEmpty()) return emptyList()
        val calls = JsonArray()
        for ((idx, rec) in m.entries.sortedBy { it.key }) {
            var name = rec.name
            var args = rec.args.toString()
            val u = MarvisToolPack.unpack(name, args)
            if (u != null) { name = u.first; args = u.second }
            else { args = MarvisToolBridge.normalizeArgsString(args) }
            calls.add(JsonObject().apply {
                addProperty("index", idx)
                addProperty("id", rec.id)
                addProperty("type", rec.type)
                add("function", JsonObject().apply {
                    addProperty("name", name)
                    addProperty("arguments", args)
                })
            })
        }
        val chunk = JsonObject().apply {
            addProperty("id", chunkId.ifEmpty { "chatcmpl-tool-unpacked" })
            addProperty("object", "chat.completion.chunk")
            add("choices", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("index", ci)
                    add("delta", JsonObject().apply { add("tool_calls", calls) })
                    add("finish_reason", JsonNull.INSTANCE)
                })
            })
        }
        return listOf("data: $chunk\n\n")
    }

    /** 处理一行（不含换行）。返回要下发的文本片段。 */
    fun handle(line: String): List<String> {
        if (!line.startsWith("data:")) return listOf(line + "\n")
        val payload = line.substring(5).trim()
        if (payload == "[DONE]") {
            val out = ArrayList<String>()
            for (ci in buffers.keys.toList()) out.addAll(flushChoice(ci))
            out.add(line + "\n")
            return out
        }
        val json = runCatching { JsonParser.parseString(payload).asJsonObject }.getOrNull() ?: return listOf(line + "\n")
        json.str("id").takeIf { it.isNotEmpty() }?.let { chunkId = it }
        val choices = json.arrayOrNull("choices") ?: return listOf(line + "\n")

        val out = ArrayList<String>()
        var sawTools = false
        for (c in choices) {
            val choice = c.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val ci = runCatching { choice.get("index").asInt }.getOrNull() ?: 0
            val delta = choice.objOrNull("delta")
            val tcArr = delta?.arrayOrNull("tool_calls")
            if (tcArr != null) {
                sawTools = true
                val b = buffers.getOrPut(ci) { LinkedHashMap() }
                for (tcEl in tcArr) {
                    val tc = tcEl.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    val idx = runCatching { tc.get("index").asInt }.getOrNull() ?: 0
                    val rec = b.getOrPut(idx) { Rec() }
                    if (tc.has("id") && !tc.get("id").isJsonNull) rec.id = tc.str("id")
                    if (tc.has("type") && !tc.get("type").isJsonNull) rec.type = tc.str("type")
                    val fn = tc.objOrNull("function")
                    if (fn != null) {
                        val n = fn.str("name")
                        if (n.isNotEmpty() && rec.name.isEmpty()) rec.name = n
                        val a = fn.get("arguments")
                        if (a != null && a.isJsonPrimitive) rec.args.append(a.asString)
                    }
                }
                delta.remove("tool_calls")
            }
            // finish_reason 到了：先把这个 choice 攒好的 tool_calls 发出去（finish 帧随后）
            val fr = choice.get("finish_reason")
            if (fr != null && !fr.isJsonNull && fr.isJsonPrimitive) {
                out.addAll(flushChoice(ci))
            }
        }
        // 去掉 tool_calls 的这帧本身照发（content / finish_reason 还在里面）
        if (sawTools) {
            val anyDeltaLeft = json.getAsJsonArray("choices").any { el ->
                val o = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@any false
                (o.objOrNull("delta")?.size() ?: 0) > 0 || o.has("finish_reason")
            }
            if (anyDeltaLeft) out.add("data: $json\n\n")
        } else {
            out.add(line + "\n")
        }
        return out
    }

    /** 流结束（没收到 [DONE]）：把剩下的攒着 tool_calls 全部发出。 */
    fun finish(): List<String> {
        val out = ArrayList<String>()
        for (ci in buffers.keys.toList()) out.addAll(flushChoice(ci))
        return out
    }
}
