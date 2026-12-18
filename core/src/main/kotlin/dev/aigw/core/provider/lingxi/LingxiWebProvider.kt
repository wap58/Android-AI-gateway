package dev.aigw.core.provider.lingxi

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.core.provider.AuthKind
import dev.aigw.core.provider.ChatCall
import dev.aigw.core.provider.CreditInfo
import dev.aigw.core.provider.ErrorKind
import dev.aigw.core.provider.FailedChatCall
import dev.aigw.core.provider.Provider
import dev.aigw.core.provider.ProviderAccount
import dev.aigw.core.provider.ProviderCapability
import dev.aigw.core.provider.ProviderModel
import dev.aigw.core.provider.ProviderModelCatalogView
import dev.aigw.core.provider.StreamingChatCall
import dev.aigw.core.provider.UpstreamError
import dev.aigw.core.util.HttpSupport

/**
 * WPS 灵犀「网页 aigc 平面」独立节点（**0 智点消耗**）。
 *
 * ## 为什么单独拆一个节点（2026-12-18 用户要求）
 * 灵犀有两条通路（对照 schvinkk/dsh-lingxi-tabbit-models 与 Sliverkiss/magpie-wps-lingxi）：
 * ```
 * A. 桌面端 cowork 平面（计智点，质量好）：cowork/sessions → credits/runs → agent-runtime/chat/completions
 * B. 网页 aigc 平面（0 智点，质量弱）：aigc/v3/assistant/sessions → .../completions
 * ```
 * 本应用原来只接了 B（网页 aigc）—— 智点永远不扣、回答质量一般（而且因为 prompt 被
 * 截断把当前提问切掉，还会复读）。现在：
 *   - `lingxi` 主节点改走 A（桌面端真反代：会扣智点，模型为真实模型）
 *   - `lingxi-web`（本类）保留 B，作为一个单独的便宜节点，偶尔用得上就切过来
 *
 * 本节点共用同一个 `wps_sid` cookie 凭证（login 由主节点页面完成，用户同一份 cookie 填过来即可）。
 */
class LingxiWebProvider(
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : Provider {

    override val id: String = ID
    override val displayName: String = "WPS 灵犀（网页 0 智点）"
    override val authKind: AuthKind = AuthKind.NONE

    /**
     * 只保留额度刷新：签到是**账号级**动作，由主节点 `lingxi` 负责
     * （两个节点共用同一份 wps_sid，这里再放签到会重复触发）。
     */
    override val capabilities: Set<ProviderCapability> = setOf(
        ProviderCapability.CREDIT_REFRESH,
    )

    override fun hosts(): List<String> = listOf("lingxi.kdocs.cn", "kdocs.cn")

    // ------------------------------------------------------------------ 凭证

    private fun credentialOf(account: ProviderAccount): LingxiCredential? =
        LingxiCredential.parse(account.secret)

    override fun importCredentials(raw: String): ProviderAccount? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val cookieInJson = runCatching {
            JsonParser.parseString(trimmed).asJsonObject.get("wps_sid")?.asString
        }.getOrNull()
        val source = cookieInJson?.let { "wps_sid=$it" } ?: trimmed
        val cred = LingxiCredential.parse(source) ?: return null
        return ProviderAccount(
            providerId = ID,
            uid = cred.accountId.ifEmpty { cred.nickname },
            nickname = cred.nickname,
            secret = cred.cookie,
        )
    }

    // ------------------------------------------------------------------ 模型

    private class CatalogCache(val models: List<ProviderModel>, val at: Long)

    private val catalogs = java.util.concurrent.ConcurrentHashMap<String, CatalogCache>()

    override fun invalidateModelCache() {
        catalogs.clear()
    }

    override fun listModels(account: ProviderAccount?): ProviderModelCatalogView {
        if (account == null) {
            return ProviderModelCatalogView(models = emptyList(), fromFallback = false, error = "")
        }
        val cred = credentialOf(account)
            ?: return ProviderModelCatalogView(models = emptyList(), fromFallback = false, error = "凭证无法解析，请重新登录")
        val key = account.uid
        val cached = catalogs[key]
        if (cached != null && nowMillis() - cached.at < MODEL_TTL_MS) {
            return ProviderModelCatalogView(cached.models, fromFallback = false, error = "")
        }
        return try {
            val models = fetchModels(cred)
            if (models.isEmpty()) {
                val stale = cached?.models
                ProviderModelCatalogView(
                    models = stale ?: emptyList(),
                    fromFallback = stale != null,
                    error = if (stale != null) "刷新失败，显示的是上次结果" else "上游没有返回任何模型",
                )
            } else {
                catalogs[key] = CatalogCache(models, nowMillis())
                ProviderModelCatalogView(models, fromFallback = false, error = "")
            }
        } catch (e: Exception) {
            val stale = cached?.models
            ProviderModelCatalogView(
                models = stale ?: emptyList(),
                fromFallback = stale != null,
                error = e.message?.take(120) ?: "拉取模型失败",
            )
        }
    }

    private fun fetchModels(cred: LingxiCredential): List<ProviderModel> {
        var lastError: Exception? = null
        cred.cookieVariants().forEach { cookie ->
            try {
                return fetchModelsWith(cookie)
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: IllegalStateException("没有可用的凭证")
    }

    private fun fetchModelsWith(cookie: String): List<ProviderModel> {
        val conn = HttpSupport.open(
            url = LingxiConstants.PLANS_URL,
            method = "GET",
            headers = baseHeaders(cookie),
            body = null,
            connectTimeoutMs = CONNECT_TIMEOUT_MS,
            readTimeoutMs = READ_TIMEOUT_MS,
        )
        val status = conn.responseCode
        if (status !in 200..299) {
            val (body, fullyRead) = runCatching { HttpSupport.readLimitedTracked(conn.errorStream) }
                .getOrDefault("" to false)
            HttpSupport.release(conn, fullyRead)
            throw IllegalStateException(
                (if (status == 401 || status == 403) "登录态已失效，请重新登录" else "上游 HTTP $status") + " ${body.take(80)}",
            )
        }
        val (text, fullyRead) = HttpSupport.readLimitedTracked(conn.inputStream, 4 * 1024 * 1024)
        HttpSupport.release(conn, fullyRead)
        val root = JsonParser.parseString(text).asJsonObject
        if (root.get("result")?.asString == "UserUnauthorized") throw IllegalStateException("登录态已失效，请重新登录")
        val data = root.getAsJsonObject("data") ?: return emptyList()

        val out = mutableListOf<ProviderModel>()
        val seen = mutableSetOf<String>()
        data.getAsJsonArray("models")?.forEach { el ->
            val o = runCatching { el.asJsonObject }.getOrNull() ?: return@forEach
            val key = o.str("key")
            if (key.isEmpty() || !seen.add(key)) return@forEach
            out += ProviderModel(
                id = key,
                name = o.str("name").ifEmpty { key },
                contextWindow = runCatching { o.get("max_context_tokens")?.asLong ?: 0L }.getOrDefault(0L),
                extra = mapOf(
                    "desc" to "网页 0 智点平面 · " + o.str("desc"),
                    "multiplier" to o.str("multiplier"),
                    "tag" to o.str("tag"),
                    "reasoning" to runCatching { o.get("support_reasoning")?.asBoolean ?: false }
                        .getOrDefault(false).toString(),
                ),
            )
        }
        return out
    }

    override fun resolveModel(requested: String): String {
        val stripped = requested.substringAfterLast('/').removePrefix("lingxi-").trim()
        return stripped.ifEmpty { LingxiConstants.DEFAULT_MODEL }
    }

    // ------------------------------------------------------------------ 对话（网页 aigc 平面）

    override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall {
        val cred = credentialOf(account) ?: return FailedChatCall(401, "凭证无法解析")
        val streaming = LingxiPrompt.isStreaming(openAiBody)
        val model = LingxiPrompt.modelOf(openAiBody)

        val question = runCatching {
            val msgs = JsonParser.parseString(openAiBody).asJsonObject.getAsJsonArray("messages")
            LingxiPrompt.build(msgs)
        }.getOrDefault("你好")

        val payload = LingxiPrompt.payload(question, model, LingxiPrompt.effortOf(openAiBody))

        // 每次对话各建一个会话（网页 aigc 平面：同会话并发会返回 event:error）
        val result = trySend(cred, payload = payload, streaming = streaming, model = model)
        return when (result) {
            is Ok -> result.call
            is Fatal -> result.failure
        }
    }

    private sealed interface Attempt
    private class Ok(val call: ChatCall) : Attempt
    private class Fatal(val failure: ChatCall) : Attempt

    private fun trySend(
        cred: LingxiCredential,
        payload: String,
        streaming: Boolean,
        model: String,
    ): Attempt {
        val session = createSession(cred, model) ?: return Fatal(FailedChatCall(502, "创建会话失败"))

        val conn = try {
            HttpSupport.open(
                url = LingxiConstants.completionsUrl(session),
                method = "POST",
                headers = completionsHeaders(cred.chatCookie),
                body = payload,
                connectTimeoutMs = CONNECT_TIMEOUT_MS,
                readTimeoutMs = READ_TIMEOUT_MS,
                allowCompression = false,
            )
        } catch (e: Exception) {
            return Fatal(FailedChatCall(0, e.message ?: "连接失败"))
        }

        val status = try {
            conn.responseCode
        } catch (e: Exception) {
            conn.disconnect()
            return Fatal(FailedChatCall(0, e.message ?: "连接失败"))
        }

        if (status !in 200..299) {
            val (body, fullyRead) = runCatching { HttpSupport.readLimitedTracked(conn.errorStream) }
                .getOrDefault("" to false)
            HttpSupport.release(conn, fullyRead)
            return Fatal(FailedChatCall(status, body))
        }

        val input = conn.inputStream
        val transformer = LingxiSseTransformer(input, model) { conn.disconnect() }
        val transformed = transformer.start()
        return if (streaming) {
            Ok(StreamingChatCall(status, transformed) { transformer.close() })
        } else {
            Ok(LingxiAggregatedCall(status, transformed) { conn.disconnect() })
        }
    }

    private fun createSession(cred: LingxiCredential, sessionMode: String = ""): String? {
        val body = if (sessionMode.isEmpty()) "{}" else JsonObject().apply {
            addProperty("session_mode", sessionMode)
        }.toString()
        val conn = runCatching {
            HttpSupport.open(
                url = LingxiConstants.SESSIONS_URL,
                method = "POST",
                headers = completionJsonHeaders(cred.chatCookie),
                body = body,
                connectTimeoutMs = CONNECT_TIMEOUT_MS,
                readTimeoutMs = READ_TIMEOUT_MS,
            )
        }.getOrNull() ?: return null

        return try {
            if (conn.responseCode !in 200..299) {
                HttpSupport.release(conn, false)
                return null
            }
            val (text, fullyRead) = HttpSupport.readLimitedTracked(conn.inputStream, 512 * 1024)
            HttpSupport.release(conn, fullyRead)
            JsonParser.parseString(text).asJsonObject
                .getAsJsonObject("data")
                ?.get("session_id")?.asString
                ?.takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            runCatching { conn.disconnect() }
            null
        }
    }

    // ------------------------------------------------------------------ 额度 / 签到（与主节点共用同一 cookie）

    override fun creditInfo(account: ProviderAccount): CreditInfo? {
        val cred = credentialOf(account) ?: return null
        var result: CreditInfo? = null
        cred.cookieVariants().forEach { cookie ->
            if (result != null) return result
            result = creditInfoWith(cookie)
        }
        return result
    }

    private fun creditInfoWith(cookie: String): CreditInfo? {
        val conn = runCatching {
            HttpSupport.open(
                url = LingxiConstants.CREDITS_URL,
                method = "GET",
                headers = baseHeaders(cookie),
                body = null,
                connectTimeoutMs = CONNECT_TIMEOUT_MS,
                readTimeoutMs = READ_TIMEOUT_MS,
            )
        }.getOrNull() ?: return null
        return try {
            if (conn.responseCode !in 200..299) {
                HttpSupport.release(conn, false)
                return null
            }
            val (text, fullyRead) = HttpSupport.readLimitedTracked(conn.inputStream, 512 * 1024)
            HttpSupport.release(conn, fullyRead)
            val data = JsonParser.parseString(text).asJsonObject.getAsJsonObject("data") ?: return null
            val total = runCatching {
                data.get("total_balance")?.asLong ?: data.get("balance")?.asLong ?: 0L
            }.getOrDefault(0L)
            CreditInfo(balance = total, known = true, detail = "智点")
        } catch (e: Exception) {
            runCatching { conn.disconnect() }
            null
        }
    }

    // ------------------------------------------------------------------ 错误分类 / 头部

    override fun classify(status: Int, body: String): UpstreamError {
        val message = runCatching {
            val o = JsonParser.parseString(body).asJsonObject
            o.getAsJsonObject("error")?.get("message")?.asString
                ?: o.get("message")?.asString
                ?: o.get("msg")?.asString
        }.getOrNull().orEmpty()
        return when {
            status == 401 || status == 403 ->
                UpstreamError(ErrorKind.SESSION_DEAD, message.ifEmpty { "登录态失效，请重新粘贴 wps_sid" })
            status == 429 || body.contains("rate_limit") || body.contains("quota") ->
                UpstreamError(ErrorKind.SOFT_RATE, message.ifEmpty { "智点不足或触发限流" })
            status in 500..599 ->
                UpstreamError(ErrorKind.SERVER, message.ifEmpty { "上游 $status" })
            else -> UpstreamError(ErrorKind.CLIENT, message.ifEmpty { "HTTP $status" })
        }
    }

    private fun baseHeaders(cookie: String): Map<String, String> = mapOf(
        "Cookie" to cookie,
        "User-Agent" to LingxiConstants.USER_AGENT,
        "Referer" to LingxiConstants.REFERER,
        "Accept" to "application/json, text/plain, */*",
    )

    private fun completionJsonHeaders(cookie: String): Map<String, String> =
        baseHeaders(cookie) + mapOf("Content-Type" to "application/json")

    private fun completionsHeaders(cookie: String): Map<String, String> =
        completionJsonHeaders(cookie) + mapOf(
            "X-Cc-Version" to LingxiConstants.X_CC_VERSION,
            "X-Client-Type" to LingxiConstants.X_CLIENT_TYPE,
            "X-Cc-Entrance" to LingxiConstants.X_CC_ENTRANCE,
            "Accept" to "text/event-stream",
        )

    private fun JsonObject.str(key: String): String = runCatching {
        get(key)?.takeIf { !it.isJsonNull }?.asString.orEmpty()
    }.getOrDefault("")

    companion object {
        const val ID = "lingxi-web"
        private const val CONNECT_TIMEOUT_MS = 20_000
        private const val READ_TIMEOUT_MS = 180_000
        private const val MODEL_TTL_MS = 30 * 60 * 1000L
    }
}
