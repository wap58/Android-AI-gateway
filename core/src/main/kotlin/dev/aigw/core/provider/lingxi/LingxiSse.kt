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
    /** 日志回调。 */
    private val onLog: (String) -> Unit = {},
) {

    /**
     * 工具桥状态。
     *
     * ★ 2026-12-18 修：上一版「看到开始标记就 flushBridge()」是错的 ——
     * 那时结束标记还没到，parseToolBlocks 把「未闭合」当纯文本原样吐出，
     * 于是模型明明按协议吐了 `<|FunctionCallBegin|>…<|FunctionCallEnd|>`，客户端仍看到乱码正文。
     * 现在改成真正的状态机：inCall 期间一律缓存不吐，直到见到结束标记才解析。
     */
    private val bridgeBuf = StringBuilder()
    private var bridgeInCall = false
    private var bridgeOpenMarker = ""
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
                if (!toolBridge) emitChunk("content", chunkText)
                else {
                    bridgeBuf.append(chunkText)
                    bridgeStep(final = false)
                }
            }
            "text_end", "end" -> {
                if (toolBridge) bridgeStep(final = true)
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
     * 工具桥状态机的一步：
     * - 不在信封内：找最早出现的开始标记；其前正文先发；找不到就把「疑似标记前缀的尾巴」扣住，其余发掉。
     * - 在信封内：等结束标记；见到就把 payload 解析成 tool_calls（解析不了 / 未知工具名 →
     *   整块按正文原样发出，不丢字）；没见到就继续缓存（直到缓冲超上限才原样放行）。
     */
    private fun bridgeStep(final: Boolean) {
        while (true) {
            if (!bridgeInCall) {
                var at = -1
                var marker = ""
                for (m in LingxiToolBridge.beginMarkers()) {
                    val i = bridgeBuf.indexOf(m)
                    if (i >= 0 && (at < 0 || i < at || (i == at && m.length > marker.length))) {
                        at = i; marker = m
                    }
                }
                if (at >= 0) {
                    if (at > 0) {
                        emitChunk("content", bridgeBuf.substring(0, at))
                        bridgeBuf.delete(0, at)
                    }
                    bridgeBuf.delete(0, marker.length)
                    bridgeInCall = true
                    bridgeOpenMarker = marker
                    continue
                }
                if (final) {
                    emitBridgeRemainder()
                    return
                }
                val hold = partialSuffixLen(bridgeBuf, LingxiToolBridge.beginMarkers())
                val cut = bridgeBuf.length - hold
                if (cut > 0) {
                    emitChunk("content", bridgeBuf.substring(0, cut))
                    bridgeBuf.delete(0, cut)
                }
                return
            }
            // inCall：等结束标记
            var endAt = -1
            var endMarker = ""
            for (m in LingxiToolBridge.endMarkers()) {
                val i = bridgeBuf.indexOf(m)
                if (i >= 0 && (endAt < 0 || i < endAt)) {
                    endAt = i; endMarker = m
                }
            }
            if (endAt >= 0) {
                val payload = bridgeBuf.substring(0, endAt)
                bridgeBuf.delete(0, endAt + endMarker.length)
                val envelope = bridgeOpenMarker + payload + endMarker
                bridgeInCall = false
                bridgeOpenMarker = ""
                val parsed = LingxiToolBridge.parseToolBlocks(envelope, allowedTools)
                if (parsed.calls.isNotEmpty()) {
                    emitToolCallDeltas(parsed.calls)
                    if (parsed.text.isNotEmpty()) emitChunk("content", parsed.text)
                } else {
                    // ★ 2026-12-19：解析失败（未知工具名 / JSON 坏了）时**不再把信封原样当正文** ——
                    //   用户看到的就是那串 <|FunctionCallBegin|>… 的「乱码」。
                    //   看起来像工具调用（payload 以 [ 或 { 开头）就直接丢弃并留日志；
                    //   只有真的像普通文字时才放行。
                    val payloadTrim = payload.trim()
                    val looksLikeCall = payloadTrim.startsWith("[") || payloadTrim.startsWith("{")
                    if (looksLikeCall) {
                        onLog("灵犀工具调用解析失败，已丢弃信封：${payloadTrim.take(200)}")
                    } else {
                        emitChunk("content", envelope)
                    }
                }
                continue
            }
            if (final) {
                // 流结束信封仍未闭合：把「开始标记 + 已收内容」按正文原样发出（不丢字）
                emitBridgeRemainder()
                return
            }
            if (bridgeBuf.length > MAX_BRIDGE_BUFFER) {
                // 缓冲超上限：整块按正文放行，避免 OOM / 长回复被无限扣住
                emitChunk("content", bridgeOpenMarker + bridgeBuf.toString())
                bridgeBuf.setLength(0)
                bridgeInCall = false
                bridgeOpenMarker = ""
            }
            return
        }
    }

    /** 把残留缓冲按正文发出（final 时用）。 */
    private fun emitBridgeRemainder() {
        if (bridgeInCall) {
            val text = bridgeOpenMarker + bridgeBuf.toString()
            bridgeBuf.setLength(0)
            bridgeInCall = false
            bridgeOpenMarker = ""
            emitChunk("content", text)
            return
        }
        if (bridgeBuf.isEmpty()) return
        val text = bridgeBuf.toString()
        bridgeBuf.setLength(0)
        emitChunk("content", text)
    }

    /** 缓冲末尾「疑似某个标记前半截」的长度（要扣住等下一块，不能提前当正文发）。 */
    private fun partialSuffixLen(buf: StringBuilder, markers: List<String>): Int {
        var best = 0
        for (m in markers) {
            val max = minOf(m.length - 1, buf.length)
            for (len in max downTo 1) {
                if (buf.regionMatches(buf.length - len, m, 0, len)) {
                    if (len > best) best = len
                    break
                }
            }
        }
        return best
    }

    private fun emitToolCallDeltas(calls: List<com.google.gson.JsonObject>) {
        sawToolCall = true
        calls.forEachIndexed { idx, call ->
            val delta = com.google.gson.JsonObject().apply {
                add(
                    "tool_calls",
                    com.google.gson.JsonArray().apply {
                        add(
                            com.google.gson.JsonObject().apply {
                                addProperty("index", idx)
                                addProperty("id", call.get("id")?.takeIf { it.isJsonPrimitive }?.asString ?: "call_lingxi_$idx")
                                addProperty("type", "function")
                                add("function", call.get("function")?.takeIf { it.isJsonObject }?.asJsonObject ?: com.google.gson.JsonObject())
                            },
                        )
                    },
                )
            }
            emitDelta(delta, finish = null)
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
