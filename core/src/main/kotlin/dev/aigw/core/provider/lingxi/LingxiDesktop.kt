package dev.aigw.core.provider.lingxi

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.core.provider.LineTransformStream
import dev.aigw.core.provider.OpenAiSseAggregator
import dev.aigw.core.provider.SSE_DONE
import dev.aigw.core.util.HttpSupport
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID

/**
 * WPS 灵犀「桌面端 cowork 平面」：真正扣智点的反代链路。
 *
 * ## 三步（对照 schvinkk/dsh-lingxi-tabbit-models `src/upstream/lingxi.ts`，2026-12-15）
 * ```
 * 1. POST /api/aioffice/v1/cowork/sessions      {session_type:"cowork_client", agent_version:2, env:{...}}
 *      → data.session_id（会话可复用）
 * 2. POST /api/public/v1/credits/runs           {client_request_id, session_id, model_provider:"lingxi",
 *                                                model_id, agent_input:{text, expect_model, ...}}
 *      → data.run_id（**每轮一个 run = 扣一次智点**）
 * 3. POST /api/public/v1/agent-runtime/chat/completions
 *      extra headers: x-cc-session-id / x-cc-run-id；body {model, messages, stream:true}
 *      SSE 每帧：{code:"Success", usage, choices:[{text, reasoning_content, finish_reason}]}
 *      —— `choices[0].text` 是**增量**，不是累积全文
 * ```
 *
 * 与网页 aigc 平面的区别：网页平面（[LingxiWebProvider]）不扣智点、质量弱；
 * 本通路会扣智点，模型为账号对应的真实模型。
 */
internal class LingxiDesktop(
    private val hooks: (String) -> Unit = {},
) {

    /** 账号的稳定 device 指纹：sha256("lingxi2api:" + (uid || sid)) 前 32 位。 */
    fun deviceIdOf(cred: LingxiCredential): String {
        val seed = cred.accountId.ifEmpty { cred.cookie.substringAfter("wps_sid=").substringBefore(';') }
        val d = MessageDigest.getInstance("SHA-256").digest("lingxi2api:$seed".toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it) }.take(32)
    }

    /** 桌面端请求头（Cookie 里附带 x-kso-* 设备指纹）。 */
    private fun desktopHeaders(cred: LingxiCredential, extra: Map<String, String>, accept: String): Map<String, String> {
        val raw = cred.chatCookie.trim()
        val parts = ArrayList<String>()
        parts += if (raw.contains("wps_sid=")) raw else "wps_sid=${raw.removePrefix("wps_sid=")}"
        parts += "x-kso-app-name=win-lingxi-desktop"
        parts += "x-kso-app-version=${LingxiConstants.DESKTOP_APP_VERSION}"
        parts += "x-kso-device-id=${deviceIdOf(cred)}"
        if (cred.accountId.isNotEmpty()) parts += "uid=${cred.accountId}"
        return mapOf(
            "Cookie" to parts.joinToString("; "),
            "Content-Type" to "application/json",
            "Accept" to accept,
            "X-Client-Type" to LingxiConstants.DESKTOP_CLIENT_TYPE,
            "X-Client-Lang" to "zh-CN",
            "X-Cc-Agent-Type" to LingxiConstants.DESKTOP_CLIENT_TYPE,
            "X-Request-Id" to UUID.randomUUID().toString(),
            "Referer" to LingxiConstants.REFERER,
            "User-Agent" to LingxiConstants.DESKTOP_UA,
        ) + extra
    }

    /** 响应信封：result 非 success/ok/0/true 且有 data 时才视为失败。 */
    private fun checkEnvelope(status: Int, body: String): String? {
        if (status !in 200..299) return "HTTP $status ${body.take(200)}"
        val o = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return "上游返回非 JSON：${body.take(120)}"
        val result = o.get("result")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty().trim().lowercase()
        val ok = result.isEmpty() || result in setOf("success", "ok", "0", "true")
        if (!ok) return (o.get("hint")?.asString ?: o.get("msg")?.asString ?: result).ifEmpty { "上游返回 result=$result" }
        return null
    }

    private fun postJson(cred: LingxiCredential, path: String, body: String): Pair<JsonObject?, String?> {
        val conn = try {
            HttpSupport.open(
                url = LingxiConstants.BASE + path,
                method = "POST",
                headers = desktopHeaders(cred, emptyMap(), "application/json"),
                body = body,
                connectTimeoutMs = 20_000,
                readTimeoutMs = 60_000,
            )
        } catch (e: Exception) {
            return null to "连接失败：${e.message}"
        }
        return try {
            val st = conn.responseCode
            val (text, _) = HttpSupport.readLimitedTracked(if (st in 200..299) conn.inputStream else conn.errorStream, 2 * 1024 * 1024)
            conn.disconnect()
            val err = checkEnvelope(st, text)
            if (err != null) null to err
            else (runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()) to null
        } catch (e: Exception) {
            runCatching { conn.disconnect() }
            null to "读取响应失败：${e.message}"
        }
    }

    /** 建 cowork 会话 → session_id。 */
    fun createSession(cred: LingxiCredential): Pair<String?, String?> {
        val body = JsonObject().apply {
            addProperty("session_type", "cowork_client")
            addProperty("agent_version", 2)
            add("env", JsonObject().apply {
                addProperty("device_id", deviceIdOf(cred))
                addProperty("device_name", "aigw-desktop")
                addProperty("work_space_dir", "/tmp")
            })
        }.toString()
        val (o, err) = postJson(cred, LingxiConstants.DESKTOP_SESSIONS_PATH, body)
        if (err != null) return null to err
        val sid = o?.getAsJsonObject("data")?.get("session_id")?.asString
        if (sid.isNullOrEmpty()) return null to "建会话未返回 session_id"
        return sid to null
    }

    /** 领 run（= 本轮计费单元）。 */
    fun createRun(cred: LingxiCredential, sessionId: String, model: String, text: String): Pair<String?, String?> {
        val body = JsonObject().apply {
            addProperty("client_request_id", System.currentTimeMillis().toString())
            addProperty("session_id", sessionId)
            addProperty("model_provider", "lingxi")
            addProperty("model_id", model)
            add("agent_input", JsonObject().apply {
                addProperty("text", text.ifEmpty { "hi" }.take(48 * 1024))
                add("files", com.google.gson.JsonArray())
                add("file_ids", com.google.gson.JsonArray())
                addProperty("expect_model", model)
                add("refs", com.google.gson.JsonArray())
                addProperty("permission_mode", "default")
                addProperty("current_mode", "agent")
                addProperty("browser_plugin_enabled", false)
            })
        }.toString()
        val (o, err) = postJson(cred, LingxiConstants.DESKTOP_RUNS_PATH, body)
        if (err != null) return null to err
        val runId = o?.getAsJsonObject("data")?.get("run_id")?.asString
        if (runId.isNullOrEmpty()) return null to "领 run 未返回 run_id"
        return runId to null
    }

    /**
     * 打开对话流（SSE，已转成 OpenAI chunk）。
     *
     * @param messages OpenAI messages 数组（原样 JSON，上游认标准 messages）
     * @return (HTTP 状态, 流, 错误文本)；非 2xx 时流为 null
     */
    fun openStream(
        cred: LingxiCredential,
        sessionId: String,
        runId: String,
        model: String,
        messagesJson: String,
        toolsJson: String? = null,
        toolChoiceJson: String? = null,
    ): Triple<Int, InputStream?, String> {
        val body = JsonObject().apply {
            addProperty("model", model)
            add("messages", LingxiToolBridge.normalizeMessages(JsonParser.parseString(messagesJson).asJsonArray))
            addProperty("stream", true)
            // ★ 必须把客户端（Minis 等）的 tools 一起发上去：桌面端 agent-runtime 原生支持
            //   工具调用。不发的话模型只能把 DSML 工具语法当**正文**吐出来（用户看到的「乱码」）。
            val tools = toolsJson?.takeIf { it.isNotBlank() }
                ?.let { runCatching { JsonParser.parseString(it).asJsonArray }.getOrNull() }
            if (tools != null && tools.size() > 0) {
                val kept = LingxiToolBridge.filterTools(tools)
                if (kept.size() > 0) {
                    add("tools", kept)
                    // tool_choice 上游只认字符串 auto/none/required；对象形态会 400
                    toolChoiceJson?.takeIf { it.isNotBlank() }?.let { raw ->
                        val choice = runCatching { JsonParser.parseString(raw) }.getOrNull()
                        if (choice != null && choice.isJsonPrimitive) {
                            val v = choice.asString.trim().lowercase()
                            if (v in setOf("auto", "none", "required")) addProperty("tool_choice", v)
                        }
                    }
                }
            }
        }.toString()
        val conn = try {
            HttpSupport.open(
                url = LingxiConstants.BASE + LingxiConstants.DESKTOP_CHAT_PATH,
                method = "POST",
                headers = desktopHeaders(
                    cred,
                    mapOf("x-cc-session-id" to sessionId, "x-cc-run-id" to runId),
                    "text/event-stream",
                ),
                body = body,
                connectTimeoutMs = 20_000,
                readTimeoutMs = 180_000,
                allowCompression = false,
            )
        } catch (e: Exception) {
            return Triple(0, null, "连接失败：${e.message}")
        }
        val status = try {
            conn.responseCode
        } catch (e: Exception) {
            runCatching { conn.disconnect() }
            return Triple(0, null, "读取响应失败：${e.message}")
        }
        if (status !in 200..299) {
            val (text, _) = runCatching { HttpSupport.readLimitedTracked(conn.errorStream, 512 * 1024) }.getOrDefault("" to false)
            runCatching { conn.disconnect() }
            return Triple(status, null, text)
        }
        return Triple(status, translateSse(conn.inputStream, model), "")
    }

    /** 桌面端 SSE → OpenAI chunk 的逐行翻译。 */
    private fun translateSse(source: InputStream, model: String): InputStream =
        LineTransformStream(
            source = source,
            transform = { line ->
                val t = line.trim()
                if (!t.startsWith("data:")) emptyList()
                else {
                    val raw = t.removePrefix("data:").trim()
                    when {
                        raw.isEmpty() -> emptyList()
                        raw == "[DONE]" -> listOf(SSE_DONE)
                        else -> {
                            val o = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull()
                            val code = o?.get("code")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty().lowercase()
                            if (code.isNotEmpty() && code != "success") {
                                // 上游在流中报业务错（典型：智点不足 InsufficientCredits / 限流）：
                                // 发规范错误帧（网关会识别 error 字段并收尾），而不是静默 [DONE]
                                // （静默会让客户端看到「正常结束但没有内容」）。
                                val msg = o?.get("message")?.asString.orEmpty()
                                    .ifEmpty { o?.get("msg")?.asString.orEmpty() }
                                    .ifEmpty { code }
                                val errFrame = JsonObject().apply {
                                    add("error", JsonObject().apply {
                                        addProperty("message", msg)
                                        addProperty("type", "upstream_error")
                                        addProperty("code", code)
                                    })
                                }
                                listOf("data: $errFrame\n\n", SSE_DONE)
                            } else {
                                val ch = o?.getAsJsonArray("choices")?.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
                                if (ch == null) listOf(SSE_DONE)
                                else {
                                    val text = ch.get("text")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                                    val reason = ch.get("reasoning_content")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                                    val finish = ch.get("finish_reason")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                                    val calls = LingxiToolBridge.extractToolCallDeltas(ch.get("tool_calls"))
                                    val delta = JsonObject().apply {
                                        if (text.isNotEmpty()) addProperty("content", text)
                                        if (reason.isNotEmpty()) addProperty("reasoning_content", reason)
                                        if (calls.size() > 0) add("tool_calls", calls)
                                    }
                                    val chunk = JsonObject().apply {
                                        addProperty("id", "chatcmpl-lingxi")
                                        addProperty("object", "chat.completion.chunk")
                                        addProperty("created", System.currentTimeMillis() / 1000)
                                        addProperty("model", model)
                                        add("choices", com.google.gson.JsonArray().apply {
                                            add(JsonObject().apply {
                                                addProperty("index", 0)
                                                add("delta", delta)
                                                if (finish.isEmpty()) add("finish_reason", com.google.gson.JsonNull.INSTANCE)
                                                else addProperty("finish_reason", finish)
                                            })
                                        })
                                    }
                                    val frames = ArrayList<String>()
                                    frames += "data: $chunk\n\n"
                                    if (finish == "stop" || finish == "length") frames += SSE_DONE
                                    frames
                                }
                            }
                        }
                    }
                }
            },
            onFinish = { listOf(SSE_DONE) },
        )

    /**
     * 非流式：就地聚合桌面端 SSE 为 chat.completion JSON。
     */
    fun aggregate(stream: InputStream, model: String): String {
        val text = runCatching { OpenAiSseAggregator.aggregate(stream, model) }.getOrDefault("")
        return text.ifEmpty { "{}" }
    }
}
