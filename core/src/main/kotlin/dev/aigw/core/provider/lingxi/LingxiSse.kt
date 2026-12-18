package dev.aigw.core.provider.lingxi

import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream

/**
 * 把灵犀的 SSE 事件流转换成 OpenAI `chat.completion.chunk` 字节流。
 *
 * 上游事件形态（每行 `data: {json}`）：
 * ```
 * {"type":"reasoning","data":{"text":"..."}}   深度思考增量
 * {"type":"text","data":{"text":"..."}}        正文增量
 * {"type":"text_end"} / {"type":"end"}         结束
 * ```
 * 与 OpenAI 的差异只有「事件形状」，语义是 1:1 的，所以这里做纯转发式改写。
 */
internal class LingxiSseTransformer(
    private val source: InputStream,
    private val model: String,
    private val onClose: () -> Unit,
    /** 允许的工具名（网页版提示词桥：只认这些名字的调用；空集 = 不启用工具桥）。 */
    private val allowedTools: Set<String> = emptySet(),
    /** 工具信封解析器（非空时才启用：缓冲正文、切出信封 → 发 tool_calls 帧）。 */
    private val toolBridge: Boolean = false,
) {

    /** 已缓冲、尚未发出的正文（工具桥开着时暂存，用于识别跨 chunk 的信封）。 */
    private val pendingText = StringBuilder()
    /** 当前轮是否已经发过 tool_calls（决定 finish_reason）。 */
    private var sawToolCall = false


    private val pipeOut = PipedOutputStream()
    private val pipeIn = PipedInputStream(pipeOut, 64 * 1024)

    /**
     * 是否已关闭。
     *
     * PipedOutputStream 的写端在无人读取时会**永久阻塞**（缓冲 64KB 写满之后）：
     * 网关那边如果不再读（客户端断开、超时），pump 线程就会卡死并泄漏。
     * 所以关闭时必须显式把写端关掉，让泵线程抛 IOException 退出。
     */
    @Volatile
    private var closed = false

    /** 由调用方在 close 时调用：立刻停止泵线程并释放上游连接。 */
    fun close() {
        closed = true
        runCatching { pipeOut.close() }
        runCatching { source.close() }
        onClose()
    }

    fun start(): InputStream {
        val worker = Thread({ pump() }, "lingxi-sse")
        worker.isDaemon = true
        worker.start()
        return pipeIn
    }

    private fun pump() {
        try {
            BufferedReader(InputStreamReader(source, Charsets.UTF_8)).use { reader ->
                var line = reader.readLine()
                while (line != null) {
                    handleLine(line)
                    line = reader.readLine()
                }
            }
            emit("[DONE]")
        } catch (_: Throwable) {
            // 上游断开：尽力补一个结束标记，让客户端不会一直挂着
            runCatching { emit("[DONE]") }
        } finally {
            runCatching { pipeOut.close() }
            runCatching { source.close() }
            onClose()
        }
    }

    private fun handleLine(line: String) {
        val trimmed = line.trim()
        if (!trimmed.startsWith("data:")) return
        val raw = trimmed.removePrefix("data:").trim()
        if (raw.isEmpty()) return
        if (raw == "[DONE]") {
            emit("[DONE]")
            return
        }

        val obj = runCatching {
            com.google.gson.JsonParser.parseString(raw).asJsonObject
        }.getOrNull() ?: return

        val type = runCatching { obj.get("type")?.asString.orEmpty() }.getOrDefault("")
        val data = obj.get("data")

        // 排障：把上游的未知事件全部留档。模型身份（如是否真的 deepseek-v4.1-flash）
        // 很可能就藏在被忽略的元信息事件里。确认后删除。
        if (type !in setOf("reasoning", "text", "text_end", "end")) {
        }

        when (type) {
            "reasoning" -> emitChunk("reasoning_content", textOf(data))
            "text" -> {
                val chunkText = textOf(data)
                if (chunkText.isEmpty()) return
                if (!toolBridge) {
                    emitChunk("content", chunkText)
                } else {
                    // 工具桥：只扣住「可能是信封开头/结尾」的尾巴，其余立刻当正文发出，
                    // 保持流式体验（不能整段缓冲到 text_end，那样用户要等整轮才见字）。
                    pendingText.append(chunkText)
                    emitBridgeReady()
                    if (pendingText.length > MAX_BRIDGE_BUFFER) flushBridge()
                }
            }
            "text_end", "end" -> {
                if (toolBridge) flushBridge()
                emitFinish(sawToolCall)
            }
            // 其他事件（心跳、元信息）忽略即可
        }
    }

    /** data 可能是对象 `{text:...}`，也可能是裸字符串。 */
    private fun textOf(data: com.google.gson.JsonElement?): String {
        if (data == null || data.isJsonNull) return ""
        if (data.isJsonPrimitive) return runCatching { data.asString }.getOrDefault("")
        return runCatching {
            val o = data.asJsonObject
            o.get("text")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
        }.getOrDefault("")
    }

    private fun emitChunk(field: String, text: String) {
        if (text.isEmpty()) return
        val delta = com.google.gson.JsonObject().apply { addProperty(field, text) }
        emitDelta(delta, finish = null)
    }

    /**
     * 增量放行：把缓冲里「确定不是信封的一部分」的正文立刻发出。
     *
     * 规则：
     * - 缓冲里出现完整的开始/结束标记 → 先按完整解析走一遍（flushBridge）
     * - 否则检查缓冲末尾有多长的后缀是某个标记的前缀（如 `<|Function`）→ 那一段扣住等下一块
     *   其余全部当正文发出。
     */
    private fun emitBridgeReady() {
        if (pendingText.isEmpty()) return
        val text = pendingText.toString()
        if (hasCompleteMarker(text)) {
            flushBridge()
            return
        }
        val hold = partialMarkerSuffixLen(text)
        val cut = text.length - hold
        if (cut <= 0) return
        val ready = text.substring(0, cut)
        pendingText.delete(0, cut)
        if (ready.isNotEmpty()) emitChunk("content", ready)
    }

    private fun hasCompleteMarker(text: String): Boolean {
        for (m in LingxiToolBridge.markers()) {
            if (text.contains(m)) return true
        }
        return false
    }

    /** 缓冲末尾「疑似标记前半截」的长度。 */
    private fun partialMarkerSuffixLen(text: String): Int {
        var best = 0
        for (m in LingxiToolBridge.markers()) {
            val max = minOf(m.length - 1, text.length)
            for (len in max downTo 1) {
                if (text.regionMatches(text.length - len, m, 0, len)) {
                    if (len > best) best = len
                    break
                }
            }
        }
        return best
    }

    /**
     * 把缓冲的正文按工具信封切开：信封 → tool_calls 帧，其余 → content 帧。
     * 信封未闭合（被截断）时按纯文本原样发出，不丢字。
     */
    private fun flushBridge() {
        if (pendingText.isEmpty()) return
        val raw = pendingText.toString()
        pendingText.setLength(0)
        val parsed = LingxiToolBridge.parseToolBlocks(raw, allowedTools)
        if (parsed.text.isNotEmpty()) emitChunk("content", parsed.text)
        if (parsed.calls.isNotEmpty()) {
            sawToolCall = true
            for (call in parsed.calls) {
                val delta = com.google.gson.JsonObject().apply {
                    add(
                        "tool_calls",
                        com.google.gson.JsonArray().apply {
                            add(
                                com.google.gson.JsonObject().apply {
                                    addProperty("index", 0)
                                    addProperty("id", call.get("id")?.asString ?: "call_lingxi")
                                    addProperty("type", "function")
                                    add("function", call.getAsJsonObject("function"))
                                },
                            )
                        },
                    )
                }
                emitDelta(delta, finish = null)
            }
        }
    }

    private fun emitFinish(withToolCalls: Boolean = false) =
        emitDelta(com.google.gson.JsonObject(), finish = if (withToolCalls) "tool_calls" else "stop")

    companion object {
        /** 工具桥缓冲上限：超过就先冲刷，避免长文本一直攒在内存里。 */
        private const val MAX_BRIDGE_BUFFER = 256 * 1024
    }

    private fun emitDelta(delta: com.google.gson.JsonObject, finish: String?) {
        val chunk = com.google.gson.JsonObject().apply {
            addProperty("id", "chatcmpl-lingxi")
            addProperty("object", "chat.completion.chunk")
            addProperty("created", System.currentTimeMillis() / 1000)
            addProperty("model", model)
            add(
                "choices",
                com.google.gson.JsonArray().apply {
                    add(
                        com.google.gson.JsonObject().apply {
                            addProperty("index", 0)
                            add("delta", delta)
                            if (finish == null) {
                                add("finish_reason", com.google.gson.JsonNull.INSTANCE)
                            } else {
                                addProperty("finish_reason", finish)
                            }
                        },
                    )
                },
            )
        }
        emit(chunk.toString())
    }

    private fun emit(payload: String) {
        write("data: $payload\n\n")
    }

    private fun write(s: String) {
        if (closed) return
        val out: OutputStream = pipeOut
        out.write(s.toByteArray(Charsets.UTF_8))
        out.flush()
    }
}
