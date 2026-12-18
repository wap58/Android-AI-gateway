package dev.aigw.core.provider.autoclaw

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.HttpURLConnection
import java.net.URL

/**
 * AutoClaw 上游封装（直连桌面端 LLM 域 + 积分查询）。
 *
 * ## 历史：为什么不再走云端沙箱
 * 早期对话走沙箱网关（`{relay}/proxy/{id}/v1/chat/completions`），
 * 2026-12 实测账号清空重登后 `sandbox/apply` 恒回 650001「沙箱创建失败」、
 * list 只剩僵尸项 → 永远 404 `{"ok":false,"error":"Not found"}`。
 * 四个在维护的反代（VVVVVVVILK/AutoClawProxyAPI、MUHUIX/AgentHub、ShinRyu04/Autoclaw、
 * hirotomasato/autoclawpi）**全都不走沙箱**，改直连桌面端 LLM 域：
 * ```
 * POST {inferenceBase}/autoclaw-proxy/proxy/autoclaw/v1/chat/completions
 * ```
 * 沙箱相关方法（relayBase/list/apply/wake/ensure/forceApply/chat）已全部删除。
 *
 * 2026-12-18 起：本类只保留 `directChat`（对话）、`aggregateSse`（非流式聚合）与 `points`（积分）。
 */
internal class AutoClawSandbox(
    private val hooks: (String) -> Unit = {},
) {

    // ------------------------------------------------------------------ 直连 LLM 域（对话）

    /**
     * 直连对话：`POST {inferenceBase}/v1/chat/completions`。
     *
     * ★ 这是修复「澳龙一直 503 / 404 {ok:false,error:Not found}」的关键。
     *   之前对话打的是**云端沙箱网关**（`{relay}/proxy/{sandboxId}/v1/chat/completions`）：
     *   沙箱在服务端已回收/申请失败（650001 沙箱创建失败）时，这条路永远 404。
     *   而四个正在维护的反代**全都不走沙箱**，走的是桌面端 LLM 域（上面这个地址）。
     *
     * 2026-12-18 实测：`POST .../autoclaw-proxy/proxy/autoclaw/v1/chat/completions`
     * 无 token 回 `HTTP 401 {"code":401001,"message":"Invalid token"}`（说明路由存在、只认鉴权），
     * 而沙箱路径同参数回 200 + `{"code":11002}` 或 404 Not found。
     *
     * 非流式：上游一律按流式收，本地聚合成一条 `chat.completion` JSON
     * （上游对 stream:false 有「不投递用户消息」缺陷，VILK 的 nonstream.go 同款处理）。
     */
    fun directChat(
        credential: AutoClawCredential,
        bodyJson: String,
        routeModelId: String,
        stream: Boolean,
        sessionId: String,
    ): Triple<Int, java.io.InputStream?, String> {
        val base = AutoClawConstants.inferenceBaseFor(credential.realm).trimEnd('/')
        val url = base + AutoClawConstants.PATH_CHAT
        val headers = AutoClawConstants.inferenceHeaders(credential.accessToken, routeModelId, sessionId)

        val conn = try {
            (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 20_000
                readTimeout = 600_000
                doOutput = true
                for ((k, v) in headers) setRequestProperty(k, v)
                val bytes = bodyJson.toByteArray(Charsets.UTF_8)
                setFixedLengthStreamingMode(bytes.size)
                outputStream.use { it.write(bytes) }
            }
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
            val err = runCatching { conn.errorStream?.readBytes()?.toString(Charsets.UTF_8) }.getOrNull().orEmpty()
            runCatching { conn.disconnect() }
            hooks("AutoClaw 直连对话 HTTP $status url=$url：${err.take(300)}")
            return Triple(status, null, err)
        }

        val input = runCatching { conn.inputStream }.getOrNull()
            ?: return Triple(status, null, "上游未返回内容")

        // 上游在 token 失效等情况下会回 HTTP 200 + {"code":410000,...} 错误信封：
        // 不识别的话会被当流数据转发，客户端只看到「上游流式响应没有任何数据」。
        val probe = java.io.ByteArrayOutputStream()
        val head = input.buffered()
        runCatching {
            var read = 0
            while (read < 256) {
                val b = head.read()
                if (b < 0) break
                probe.write(b)
                read++
                if (b == '}'.code) break
            }
        }
        val headText = probe.toString(Charsets.UTF_8.name())
        if (headText.trimStart().startsWith("{\"code\"") || headText.contains("\"code\":410000")) {
            val code = Regex(""""code"\s*:\s*(\d+)""").find(headText)?.groupValues?.get(1).orEmpty()
            if (code.isNotEmpty() && code != "0") {
                runCatching { conn.disconnect() }
                hooks("AutoClaw 直连对话 HTTP $status 但返回错误 JSON：${headText.take(200)}")
                return Triple(if (code == "410000") 401 else 500, null, headText)
            }
        }
        val merged = java.io.SequenceInputStream(java.io.ByteArrayInputStream(probe.toByteArray()), head)
        return Triple(status, merged, "")
    }

    /**
     * 把直连拿到的 SSE 流聚合成一条非流式 `chat.completion`。
     * 上游被强制 `stream:true` 后，非流式客户端拿到的必须是完整 JSON。
     */
    fun aggregateSse(input: java.io.InputStream, fallbackModel: String): String =
        dev.aigw.core.provider.OpenAiSseAggregator.aggregate(input, fallbackModel)

    // ------------------------------------------------------------------ 积分

    /** 查积分：`/agent-assetmgr/api/v2/wallets?biz_app_id=autoclaw` → `total_balance`。 */
    fun points(credential: AutoClawCredential): Double? {
        val (status, text) = userApiGet(
            credential,
            "/agent-assetmgr/api/v2/wallets?biz_app_id=autoclaw",
        )
        if (status !in 200..299) {
            hooks("AutoClaw 积分 HTTP $status：${text.take(200)}")
            return null
        }
        val root = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return null
        val data = root.obj("data") ?: root
        // total_balance 可能是数字也可能是字符串
        val el = data.get("total_balance") ?: data.get("totalBalance") ?: return run {
            hooks("AutoClaw 积分字段缺失：${data.keySet().joinToString(",")}")
            null
        }
        return runCatching { el.asDouble }.getOrNull()
            ?: el.toString().trim('"').toDoubleOrNull()
    }

    // ------------------------------------------------------------------ HTTP

    private fun userApiGet(credential: AutoClawCredential, path: String): Pair<Int, String> =
        userApiRequest(credential, path, null, "GET")

    /**
     * userapi 请求（带签名头 + Authorization）。
     *
     * 注意 region：国内账号必须打国内 host，用国际 host 会 401。
     */
    private fun userApiRequest(
        credential: AutoClawCredential,
        path: String,
        body: String?,
        method: String,
    ): Pair<Int, String> {
        val host = if (credential.realm == AutoClawConstants.REALM_INTL) {
            AutoClawConstants.USER_API
        } else {
            AutoClawConstants.CN_USER_API
        }
        val ts = nowSeconds()
        val url = host + path
        return try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "*/*")
                setRequestProperty("X-Version", AutoClawConstants.CLIENT_VERSION)
                setRequestProperty("X-Tm", "web")
                setRequestProperty("X-Product", "autoclaw")
                setRequestProperty("X-Client-Type", "web")
                setRequestProperty("X-Channel", "official")
                setRequestProperty("X-Auth-Appid", AutoClawConstants.APP_ID)
                setRequestProperty("X-Auth-TimeStamp", ts.toString())
                setRequestProperty("X-Auth-Sign", AutoClawConstants.sign(ts))
                setRequestProperty("X-Trace-Id", java.util.UUID.randomUUID().toString())
                setRequestProperty("X-Lang", "zh-CN")
                setRequestProperty("Authorization", bearer(credential.accessToken))
                if (body != null) {
                    doOutput = true
                    val bytes = body.toByteArray(Charsets.UTF_8)
                    setFixedLengthStreamingMode(bytes.size)
                    outputStream.use { it.write(bytes) }
                }
            }
            val status = conn.responseCode
            val text = runCatching {
                (if (status in 200..299) conn.inputStream else conn.errorStream)
                    ?.readBytes()?.toString(Charsets.UTF_8).orEmpty()
            }.getOrDefault("")
            runCatching { conn.disconnect() }
            status to text
        } catch (e: Exception) {
            hooks("AutoClaw userapi 异常 ${e.javaClass.simpleName}：${e.message}")
            0 to ""
        }
    }

    private fun bearer(token: String): String =
        if (token.startsWith("Bearer ", ignoreCase = true)) token else "Bearer $token"

    private fun nowSeconds(): Long = System.currentTimeMillis() / 1000

    private fun JsonObject.obj(key: String): JsonObject? =
        get(key)?.takeIf { it.isJsonObject }?.asJsonObject
}
