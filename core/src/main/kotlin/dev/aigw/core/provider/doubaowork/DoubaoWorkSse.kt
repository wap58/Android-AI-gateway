package dev.aigw.core.provider.doubaowork

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream

/**
 * 豆包工作 SSE → OpenAI `chat.completion.chunk` 字节流。
 *
 * 上游事件形状（对照 `doubaowork2api/transport.py` + `upstream_text.py`）：
 * ```
 * event: STREAM_MSG_NOTIFY / CHUNK_DELTA / FULL_MSG_NOTIFY / SSE_REPLY_END
 * data: {json}
 * ```
 * - `CHUNK_DELTA`：`text` 是增量；`_thinking:true` 表示推理
 * - 其它：`content.content_block[]` / `patch_op[].patch_value.content_block[]` 里
 *   `block_type=10000` 的 `text_block.text` 是快照，需对账成增量
 * - `SSE_REPLY_END` 带 `end_type=3` 表示完成
 *
 * 工具桥：客户端带 tools 时，正文在流结束前缓冲，按 JSON 信封解析成 tool_calls。
 */
internal class DoubaoWorkSseTransformer(
    private val source: InputStream,
    private val model: String,
    private val allowedNames: Set<String> = emptySet(),
    private val toolBridge: Boolean = false,
    /** 每轮随机的工具信封 key（见 DoubaoWorkProtocol.newToolMarker）。 */
    private val toolMarker: String = "",
    private val onClose: () -> Unit = {},
    /** 工具桥：tool_choice（"auto"/"required"/工具名）；决定是否属「需要工具」 */
    private val toolChoice: String = "auto",
    /** parallel_tool_calls：false 时只允许一个工具调用 */
    private val parallel: Boolean = true,
    /** 各工具声明的参数名（用于把模型吃掉下划线的键名改回 schema 原名） */
    private val toolParams: Map<String, Set<String>> = emptyMap(),
) {

    private val pipeOut = PipedOutputStream()
    private val pipeIn = PipedInputStream(pipeOut, 64 * 1024)

    @Volatile
    private var closed = false

    /** 工具桥：先缓冲，等首个可见字符判断是否为 JSON 工具信封（All-in 的 MODE_UNDECIDED）。 */
    private val buffered = StringBuilder()
    /** 判定状态：0 未决定，1 普通正文（边收边吐），2 缓冲（JSON 工具信封） */
    private var mode = 0
    /** 是否已经决定为「JSON 工具信封」，结束时要解析 */
    private var decidedJson = false
    /** 已发正文（非工具桥时的流式输出）。 */
    private val collected = StringBuilder()
    private val collectedReasoning = StringBuilder()
    private var sawToolCall = false
    /** 已向上游报了错误（流内业务错误）：不再发后续内容，也不再补 finish 帧。 */
    private var sawError = false

    fun close() {
        closed = true
        runCatching { pipeOut.close() }
        runCatching { source.close() }
        onClose()
    }

    fun start(): InputStream {
        val t = Thread({ pump() }, "doubaowork-sse")
        t.isDaemon = true
        t.start()
        return pipeIn
    }

    /**
     * 非流式聚合：把已收到的 chunk 拼成 `chat.completion` JSON。
     * 需在流结束后调用（pump 已结束）。
     */
    fun aggregate(): String {
        val content = collected.toString()
        val msg = JsonObject().apply {
            addProperty("role", "assistant")
            addProperty("content", content)
            if (collectedReasoning.isNotEmpty()) addProperty("reasoning_content", collectedReasoning.toString())
            if (toolBridge && mode != 1) {
                val parsed = DoubaoWorkProtocol.decodeToolReply(
                    buffered.toString(), allowedNames, toolChoice, parallel, toolParams,
                )
                if (parsed.calls.size() > 0) {
                    addProperty("content", parsed.text)
                    add("tool_calls", parsed.calls)
                }
            }
        }
        return JsonObject().apply {
            addProperty("id", "chatcmpl-db")
            addProperty("object", "chat.completion")
            addProperty("created", System.currentTimeMillis() / 1000)
            addProperty("model", model)
            add("choices", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("index", 0)
                    add("message", msg)
                    addProperty("finish_reason", if (sawToolCall) "tool_calls" else "stop")
                })
            })
        }.toString()
    }

    /** 上游已回复完结（`SSE_REPLY_END` + `end_type=3`）：不再读后续字节。 */
    private var replyDone = false

    /**
     * 上游回的会话标识（`ack_client_meta`）：复用同一个原生会话要用。
     * 对照 doubaowork2api：`ack.conversation_id` / `ack.section_id`。
     */
    @Volatile
    var conversationId: String = ""
        private set
    @Volatile
    var sectionId: String = ""
        private set

    /** 本次回答是否真正完成了（`SSE_REPLY_END` end_type=3）；未完成则不能把它记成可复用会话。 */
    @Volatile
    var completed: Boolean = false
        private set

    /** 本次可见正文（不含推理）——会话复用要塞回下轮 history 的 assistant 内容。 */
    @Volatile
    var collectedContent: String = ""
        private set
    @Volatile
    var collectedReasoningText: String = ""
        private set

    /** 结束时的回调（pump 收尾后调用）：供 provider 把 conversation_id 存进会话缓存。 */
    var onFinished: (() -> Unit)? = null

    private fun pump() {
        val parser = DoubaoWorkProtocol.TextParser()
        try {
            BufferedReader(InputStreamReader(source, Charsets.UTF_8)).use { reader ->
                var eventName = ""
                val dataLines = ArrayList<String>()
                while (!replyDone) {
                    val line = reader.readLine() ?: break
                    when {
                        line.startsWith("event:") -> eventName = line.substring(6).trim()
                        line.startsWith("data:") -> dataLines.add(line.substring(5).trimStart())
                        line.isBlank() -> {
                            if (dataLines.isNotEmpty()) {
                                handleEvent(eventName, dataLines.joinToString("\n"), parser)
                                dataLines.clear()
                            }
                            eventName = ""
                            if (replyDone) break
                        }
                        else -> Unit
                    }
                }
                if (!replyDone && dataLines.isNotEmpty()) handleEvent(eventName, dataLines.joinToString("\n"), parser)
            }
        } catch (_: Throwable) {
            // 中途断开：保留已收内容
        } finally {
            finishTurn()
            collectedContent = collected.toString()
            collectedReasoningText = collectedReasoning.toString()
            runCatching { pipeOut.close() }
            runCatching { source.close() }
            onClose()
            runCatching { onFinished?.invoke() }
        }
    }

    /** 诊断：收到的事件名计数（最近 200 个），排查「上游零内容」用。 */
    internal val eventLog = java.util.concurrent.ConcurrentLinkedDeque<String>()
    private fun noteEvent(name: String, len: Int) {
        eventLog.addLast("$name($len)")
        while (eventLog.size > 200) eventLog.pollFirst()
    }

    /** 诊断：最近一次 FULL_MSG_NOTIFY 的 message 摘要。 */
    @Volatile
    private var lastFullMsgSummary: String = ""

    /** 诊断串（只读）。 */
    fun diagnostics(): String = "events=" + eventLog.toList().takeLast(30).joinToString(",") +
        " collected=" + collected.length + " buffered=" + buffered.length + " reasoning=" + collectedReasoning.length +
        " fullMsg{" + lastFullMsgSummary + "}"

    private fun handleEvent(eventName: String, raw: String, parser: DoubaoWorkProtocol.TextParser) {
        if (closed || sawError) return
        noteEvent(eventName, raw.length)
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "{}" || trimmed == "[DONE]") return
        val o = runCatching { JsonParser.parseString(trimmed).asJsonObject }.getOrNull() ?: return
        if (eventName.isNotEmpty()) o.addProperty("_event", eventName)
        if (eventName == "FULL_MSG_NOTIFY") {
            val msg = o.get("message")?.takeIf { it.isJsonObject }?.asJsonObject
            val cb = msg?.get("content_block")?.takeIf { it.isJsonArray }?.asJsonArray
            val types = cb?.mapNotNull { e ->
                e.takeIf { it.isJsonObject }?.asJsonObject?.get("block_type")?.takeIf { it.isJsonPrimitive }?.asString
            }?.joinToString("|").orEmpty()
            fun f(k: String): String = runCatching {
                msg?.get(k)?.takeIf { !it.isJsonNull }?.toString()?.take(60).orEmpty()
            }.getOrDefault("")
            lastFullMsgSummary = "keys=" + msg?.keySet()?.take(24) + " blockTypes=$types" +
                " status=" + f("status") + " user_type=" + f("user_type") +
                " cg=" + f("content_generation_status") +
                " err=" + f("error") + f("error_msg") + f("error_message")
        }
        // ★ 2026-12-19：上游在事件里带 `ack_client_meta.{conversation_id,section_id}`，
        //   这是「原生会话复用」的钥匙（不记下来每轮都会新建话题 → 上一句就忘）。
        o.get("ack_client_meta")?.takeIf { it.isJsonObject }?.asJsonObject?.let { ack ->
            ack.get("conversation_id")?.takeIf { it.isJsonPrimitive }?.asString
                ?.takeIf { it.isNotEmpty() }?.let { conversationId = it }
            ack.get("section_id")?.takeIf { it.isJsonPrimitive }?.asString
                ?.takeIf { it.isNotEmpty() }?.let { sectionId = it }
        }
        // 错误码
        DoubaoWorkProtocol.classifyBodyError(o)?.let { err ->
            emitError(err.kind, err.message, err.code)
            sawError = true
            return
        }
        // ★ 2026-12-19 实测（豆包工作）：`SSE_REPLY_END` + `end_type=3` 表示回答完成，
        //   **但上游不断开连接**。不在这里收尾 → pump 一直挂着 → SseResponse 的 onClosed
        //   不触发 → 并发许可（gateHandle）永不释放 → 该账号在途数卡在 1 →
        //   之后每次请求都 503「可能都在途/已试过」（用户截图）。
        //   参考实现（doubaowork2api transport.py）同样在此 return。
        if (trimmed.contains("SSE_REPLY_END") || eventName == "SSE_REPLY_END") {
            val endType = o.get("end_type")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            if (endType == "3" || endType.isEmpty()) {
                replyDone = true
                completed = true
                // 仍要把这一帧里可能的文本块吃掉（end_type=3 一般不带内容，稳妥起见）
                val frags = parser.feed(o)
                for ((kind, text) in frags) {
                    if (text.isEmpty()) continue
                    if (kind == "reasoning") {
                        collectedReasoning.append(text)
                        emitDelta("reasoning_content", text, null)
                    } else if (toolBridge) feedContent(text) else {
                        collected.append(text)
                        emitDelta("content", text, null)
                    }
                }
                return
            }
        }
        val fragments = parser.feed(o)
        for ((kind, text) in fragments) {
            if (text.isEmpty()) continue
            if (kind == "reasoning") {
                collectedReasoning.append(text)
                // ★ 2026-12-19：工具桥模式以前把推理全吞了；模型只回 thinking、没正文时
                //   网关看到「有 data 无 payload」→ 报「流式响应零内容」（用户改一句就报错）。
                emitDelta("reasoning_content", text, null)
            } else {
                if (toolBridge) feedContent(text)
                else {
                    collected.append(text)
                    if (text.isNotEmpty()) emitDelta("content", text, null)
                }
            }
        }
    }

    /**
     * 工具桥下的正文流：All-in 的思路——先攒到能判断（首个非空白字符是不是 `{` 或 ```），
     * 是 JSON 工具信封就继续攒到结束解析；不是就立刻流式吐出去（用户不必等整段回复完才看到字）。
     */
    private fun feedContent(text: String) {
        if (text.isEmpty()) return
        if (mode == 0) {
            buffered.append(text)
            val head = buffered.toString().trimStart()
            if (head.isEmpty()) return
            if (head.startsWith("{")) {
                mode = 2
                decidedJson = true
                return
            }
            if (head.startsWith("`")) {
                // 可能是 ```json 围栏：攒到至少 3 个 ` 再决定
                if (head.startsWith("```")) { mode = 2; decidedJson = true }
                return
            }
            // 普通正文：吐出去并转入流式模式
            val pending = buffered.toString()
            buffered.setLength(0)
            mode = 1
            collected.append(pending)
            emitDelta("content", pending, null)
            return
        }
        if (mode == 1) {
            collected.append(text)
            emitDelta("content", text, null)
        } else {
            buffered.append(text)
        }
    }

    private fun finishTurn() {
        if (closed) return
        if (sawError) {
            write("data: [DONE]\n\n")
            return
        }
        if (toolBridge && mode == 1) {
            // 已经流式吐完的普通正文：直接收尾
            emitDelta(null, "", "stop")
            write("data: [DONE]\n\n")
            return
        }
        if (toolBridge) {
            val raw = buffered.toString()
            if (raw.isBlank()) {
                emitDelta(null, "", "stop")
                write("data: [DONE]\n\n")
                return
            }
            val parsed = DoubaoWorkProtocol.decodeToolReply(raw, allowedNames, toolChoice, parallel, toolParams)
            if (parsed.calls.size() > 0) {
                sawToolCall = true
                val arr = JsonArray()
                for ((i, call) in parsed.calls.withIndex()) {
                    val c = call.asJsonObject
                    arr.add(JsonObject().apply {
                        addProperty("index", i)
                        addProperty("id", c.get("id")?.asString ?: "call_db_$i")
                        addProperty("type", "function")
                        add("function", c.getAsJsonObject("function"))
                    })
                }
                emitToolCalls(arr)
            }
            // ★ 诊断：带 tools 但模型没回信封时，把原文摘要写进事件日志（排查「只会聊天不调工具」）
            if (!sawToolCall) {
                noteEvent("NO_ENVELOPE:" + raw.take(160).replace("\n", " "), raw.length)
            }
            // 信封外还有正文
            val visible = if (sawToolCall) parsed.text else raw
            if (visible.isNotEmpty()) {
                collected.append(visible)
                emitDelta("content", visible, null)
            }
        }
        emitDelta(null, "", if (sawToolCall) "tool_calls" else "stop")
        write("data: [DONE]\n\n")
    }

    private fun emitToolCalls(arr: JsonArray) {
        val chunk = JsonObject().apply {
            addProperty("id", "chatcmpl-db")
            addProperty("object", "chat.completion.chunk")
            addProperty("created", System.currentTimeMillis() / 1000)
            addProperty("model", model)
            add("choices", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("index", 0)
                    add("delta", JsonObject().apply { add("tool_calls", arr) })
                    add("finish_reason", com.google.gson.JsonNull.INSTANCE)
                })
            })
        }
        write("data: $chunk\n\n")
    }

    private fun emitDelta(field: String?, text: String, finishReason: String?) {
        val delta = JsonObject().apply {
            if (field != null && text.isNotEmpty()) addProperty(field, text)
        }
        val chunk = JsonObject().apply {
            addProperty("id", "chatcmpl-db")
            addProperty("object", "chat.completion.chunk")
            addProperty("created", System.currentTimeMillis() / 1000)
            addProperty("model", model)
            add("choices", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("index", 0)
                    add("delta", delta)
                    if (finishReason == null) add("finish_reason", com.google.gson.JsonNull.INSTANCE)
                    else addProperty("finish_reason", finishReason)
                })
            })
        }
        write("data: $chunk\n\n")
    }

    private fun emitError(kind: String, message: String, code: String) {
        val errFrame = JsonObject().apply {
            add("error", JsonObject().apply {
                addProperty("message", message)
                addProperty("type", "upstream_error")
                addProperty("code", code.ifEmpty { kind })
            })
        }
        write("data: $errFrame\n\n")
    }

    private fun write(s: String) {
        if (closed) return
        runCatching {
            val out: OutputStream = pipeOut
            out.write(s.toByteArray(Charsets.UTF_8))
            out.flush()
        }
    }
}
