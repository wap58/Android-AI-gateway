package dev.aigw.core.provider.raccoon

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.core.provider.ACTION_CHECKIN
import dev.aigw.core.provider.ACTION_FIRST_LOGIN
import dev.aigw.core.provider.ACTION_FIRST_LOGIN_MOBILE
import dev.aigw.core.provider.AggregatedChatCall
import dev.aigw.core.provider.AuthKind
import dev.aigw.core.provider.ChatCall
import dev.aigw.core.provider.CreditInfo
import dev.aigw.core.provider.ErrorKind
import dev.aigw.core.provider.FailedChatCall
import dev.aigw.core.provider.LineTransformStream
import dev.aigw.core.provider.OpenAiSseAggregator
import dev.aigw.core.provider.Provider
import dev.aigw.core.provider.ProviderAccount
import dev.aigw.core.provider.ProviderActionResult
import dev.aigw.core.provider.ProviderCapability
import dev.aigw.core.provider.ProviderHooks
import dev.aigw.core.provider.ProviderModel
import dev.aigw.core.provider.ProviderModelCatalogView
import dev.aigw.core.provider.PointsBill
import dev.aigw.core.provider.PointsBillListView
import dev.aigw.core.provider.SSE_DONE
import dev.aigw.core.provider.StreamFailureChatCall
import dev.aigw.core.provider.StreamingChatCall
import dev.aigw.core.provider.UpstreamError
import dev.aigw.core.provider.WebLoginSupport
import dev.aigw.core.provider.WebLoginTicket
import dev.aigw.core.provider.isStreamingBody
import dev.aigw.core.provider.queryParam
import dev.aigw.core.provider.requestedModelOf
import dev.aigw.core.util.HttpSupport
import dev.aigw.core.util.arrayOrNull
import dev.aigw.core.util.boolOrNull
import dev.aigw.core.util.firstLong
import dev.aigw.core.util.firstString
import dev.aigw.core.util.jwtClaim
import dev.aigw.core.util.jwtClaimLong
import dev.aigw.core.util.longOrNull
import dev.aigw.core.util.newCompletionId
import dev.aigw.core.util.objOrNull
import dev.aigw.core.util.randomHex
import dev.aigw.core.util.stringOrNull
import java.net.HttpURLConnection
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.OffsetDateTime

/**
 * 商汤「小浣熊」（`xiaohuanxiong.com`）的插件账号通道。
 *
 * 登录是网页回调：浏览器打开 `/login?appname=Raccoon&redirect=<回调>`，用户登录后重定向回
 * 回调地址并带上 `authorization_code`，再换 access/refresh token。
 *
 * 对话端点 `POST /api/plugin/llm/v1/chat-completions` 虽然字段名接近 OpenAI，但**真正的
 * OpenAI 结构被包在 `data` 里**（外层是 `{"status":{...},"data":{...}}`），且请求体
 * `max_tokens` 保持标准名；响应流带外层包裹，需逐行翻译回标准 OpenAI SSE。
 * 这些差异全部封在本类内部，网关侧零感知。
 */
class RaccoonProvider(
    private val hooks: ProviderHooks = ProviderHooks(),
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val host: String = HOST,
) : Provider, WebLoginSupport {

    override val id: String = ID
    override val displayName: String = "小浣熊"
    override val authKind: AuthKind = AuthKind.WEBVIEW_CALLBACK
    override val capabilities: Set<ProviderCapability> =
        setOf(ProviderCapability.CREDIT_REFRESH, ProviderCapability.CHECKIN, ProviderCapability.POINTS_BILLS)

    // ------------------------------------------------------------------ 模型

    override fun listModels(account: ProviderAccount?): ProviderModelCatalogView {
        val credential = account?.let { parse(it) }
        if (credential == null) {
            // 没有账号不算「失败」——登录前本就不该有模型，不能报红吓人。
            return ProviderModelCatalogView(emptyList(), fromFallback = false, error = "")
        }
        return try {
            val models = fetchModels(credential)
            if (models.isEmpty()) {
                ProviderModelCatalogView(emptyList(), fromFallback = false, error = "上游返回空模型列表")
            } else {
                ProviderModelCatalogView(models, fromFallback = false, error = "")
            }
        } catch (e: Exception) {
            hooks.onLog("小浣熊拉取模型目录失败：${e.message ?: "未知错误"}")
            ProviderModelCatalogView(emptyList(), fromFallback = false, error = e.message ?: "拉取模型失败")
        }
    }

    override fun resolveModel(requested: String): String {
        val model = requested.trim()
        if (model.isEmpty() || model == "auto") return DEFAULT_MODEL
        return model
    }

    override fun hosts(): List<String> = listOf("xiaohuanxiong.com")

    // ------------------------------------------------------------------ 对话

    override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall {
        val credential = parse(account) ?: return FailedChatCall(401, "凭证无法解析")
        val streaming = isStreamingBody(openAiBody)
        val model = resolveModel(requestedModelOf(openAiBody))
        val body = prepareRaccoonBody(openAiBody)

        val conn = try {
            openChatConnection(credential, body)
        } catch (e: Exception) {
            return FailedChatCall(0, e.message ?: "连接失败")
        }
        val status = try {
            conn.responseCode
        } catch (e: Exception) {
            conn.disconnect()
            return FailedChatCall(0, e.message ?: "连接失败")
        }
        // 优先用 v2（桌面客户端通道，与能用的反代实现一致）；v1 只在 v2 不存在时回退。
        if (status == 404) {
            conn.disconnect()
            val fallback = try {
                open("$host$PATH_CHAT_V1", body, chatHeaders(credential, body))
            } catch (e: Exception) {
                return FailedChatCall(0, e.message ?: "连接失败")
            }
            val v1Status = try {
                fallback.responseCode
            } catch (e: Exception) {
                fallback.disconnect()
                return FailedChatCall(0, e.message ?: "连接失败")
            }
            return finishChat(fallback, v1Status, streaming, model)
        }
        return finishChat(conn, status, streaming, model)
    }

    /** v2 优先，v2 不存在时回退 v1。 */
    private fun openChatConnection(credential: Credential, body: String): HttpURLConnection =
        open("$host$PATH_CHAT", body, chatHeaders(credential, body))

    private fun finishChat(
        conn: HttpURLConnection,
        status: Int,
        streaming: Boolean,
        model: String,
    ): ChatCall {
        if (status !in 200..299) {
            val (errorBody, fullyRead) = runCatching { HttpSupport.readLimitedTracked(conn.errorStream) }
                .getOrDefault("" to false)
            HttpSupport.release(conn, fullyRead)
            return FailedChatCall(status, errorBody)
        }

        val contentType = conn.contentType.orEmpty()
        // 追踪是否读到 EOF：读到 → 连接回池复用；没读到 → 断开，避免半截 body 污染池子
        val trackedSource = HttpSupport.tracked(conn.inputStream)
        if (contentType.contains("event-stream", ignoreCase = true)) {
            // ★ 上游的限流/风控可能是「HTTP 200 + SSE 首帧就是 {"status":{"code":200113/200109...}}」：
            //   直接返回 StreamingChatCall 的话，这段错误会被当正文透传，客户端只看到一句怪话，
            //   网关也不会换号/冷却。所以先嗅必要的第一帧数据。
            val source: java.io.InputStream = run {
                val buf = java.io.BufferedInputStream(trackedSource, 16 * 1024)
                buf.mark(1 shl 20)
                val line = readLineUpTo(buf, 8 * 1024)
                buf.reset()
                val payload = line?.trim()?.removePrefix("data:")?.trim().orEmpty()
                if (payload.isNotEmpty() && payload != "[DONE]") {
                    val env = runCatching { JsonParser.parseString(payload).asJsonObject }.getOrNull()
                    val code = env?.objOrNull("status")?.longOrNull("code") ?: 0L
                    if (code != 0L) {
                        runCatching { buf.close() }
                        HttpSupport.release(conn, false)
                        return StreamFailureChatCall(status, classify(429, payload))
                    }
                }
                buf
            }
            val translator = RaccoonSseTranslator(newCompletionId(), model, nowMillis() / 1000)
            val transformed = LineTransformStream(
                source = source,
                transform = { line -> translator.translate(line) },
                onFinish = { translator.close() },
            )
            if (streaming) {
                return StreamingChatCall(status, transformed) {
                    runCatching { transformed.close() }
                    HttpSupport.release(conn, trackedSource.eofReached)
                }
            }
            val aggregated = try {
                OpenAiSseAggregator.aggregate(transformed, model)
            } finally {
                HttpSupport.release(conn, trackedSource.eofReached)
            }
            if (OpenAiSseAggregator.isEmptyCompletion(aggregated)) {
                return emptyUpstreamFailure(status, contentType, aggregated)
            }
            return AggregatedChatCall(status, aggregated)
        }

        val (text, fullyRead) = runCatching { HttpSupport.readLimitedTracked(trackedSource) }
            .getOrDefault("" to false)
        HttpSupport.release(conn, fullyRead)
        if (text.isBlank()) return emptyUpstreamFailure(status, contentType, text)
        val parsed = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            ?: return StreamFailureChatCall(
                status,
                UpstreamError(ErrorKind.CLIENT, "上游响应不是合法 JSON（HTTP $status）：${text.trim().take(200)}"),
            )
        val bizCode = parsed.objOrNull("status")?.longOrNull("code") ?: 0L
        if (bizCode != 0L) {
            // 200 信封里的业务码：按 classify 归一（200113 短限流 / 200109 账号限制 / 2000xx 登录过期）
            val err = classify(status, text)
            return StreamFailureChatCall(
                status,
                if (err.kind == ErrorKind.CLIENT) err
                else err.copy(message = err.message.ifEmpty { "上游业务错误（code=$bizCode）" }),
            )
        }
        val completion = jsonToCompletion(parsed, model) ?: return StreamFailureChatCall(
            status,
            UpstreamError(ErrorKind.CLIENT, "上游响应缺少 choices（HTTP $status）：${text.trim().take(200)}"),
        )
        if (OpenAiSseAggregator.isEmptyCompletion(completion)) {
            return emptyUpstreamFailure(status, contentType, completion)
        }
        if (streaming) {
            return StreamingChatCall(
                status,
                OpenAiSseAggregator.completionAsSse(completion).byteInputStream(StandardCharsets.UTF_8),
            )
        }
        return AggregatedChatCall(status, completion)
    }

    /** 上游 200 但没给出任何内容：保持可检测的失败，不能报成「成功的空回复」。 */
    private fun emptyUpstreamFailure(status: Int, contentType: String, raw: String): ChatCall = StreamFailureChatCall(
        status,
        UpstreamError(
            ErrorKind.CLIENT,
            "上游返回了空响应（HTTP $status，Content-Type: ${contentType.ifEmpty { "—" }}" +
                if (raw.isBlank()) "）" else "，片段：${raw.trim().take(120)}）",
        ),
    )

    /** 把上游响应里的 choices 包成标准 `chat.completion`。 */
    private fun jsonToCompletion(envelope: JsonObject, model: String): String? {
        val data = envelope.objOrNull("data")
        val rawChoices = data?.arrayOrNull("choices") ?: envelope.arrayOrNull("choices") ?: return null
        // web 通道非流式的 choices[].delta 是字符串，需转成标准 message；OpenAI 风格的 message 直接透传。
        val choices = JsonArray().apply {
            for (element in rawChoices) {
                val choice = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val out = JsonObject()
                out.addProperty("index", choice.longOrNull("index")?.toInt() ?: 0)
                val message = choice.objOrNull("message")
                when {
                    message != null -> out.add("message", message)
                    choice.get("delta")?.isJsonPrimitive == true -> out.add(
                        "message",
                        JsonObject().apply {
                            addProperty("role", "assistant")
                            addProperty("content", choice.get("delta").asString)
                        },
                    )
                    else -> out.add("message", JsonObject().apply { addProperty("role", "assistant"); addProperty("content", "") })
                }
                out.addProperty("finish_reason", choice.stringOrNull("finish_reason").orEmpty().ifEmpty { "stop" })
                add(out)
            }
        }
        return JsonObject().apply {
            addProperty("id", data?.stringOrNull("id")?.takeIf { it.isNotEmpty() } ?: newCompletionId())
            addProperty("object", "chat.completion")
            addProperty("created", nowMillis() / 1000)
            addProperty("model", model)
            add("choices", choices)
            (data?.objOrNull("usage") ?: envelope.objOrNull("usage"))?.let { add("usage", it) }
        }.toString()
    }

    /** 查询可用积分余额（web 通道）。 */
    override fun creditInfo(account: ProviderAccount): CreditInfo? {
        val credential = parse(account) ?: return null
        return try {
            val (status, text) = getJson("$host$PATH_BALANCE", jsonHeaders(credential))
            if (status !in 200..299) return CreditInfo(0, known = false, detail = "上游 HTTP $status")
            val data = envelopeData(text) ?: return CreditInfo(0, known = false, detail = "响应缺少 data")
            // 不能走 firstLong：它把 0 当「未提供」，而积分真的是 0 与字段缺失必须区分——
            // 字段缺失要报 known=false（界面显示「—」），不能显示成「积分 0」。
            val points = BALANCE_POINT_KEYS.firstNotNullOfOrNull { data.longOrNull(it) }
                ?: return CreditInfo(0, known = false, detail = "响应里没有积分字段（键：${data.keySet().joinToString(",")}）")
            CreditInfo(points, known = true, detail = "可用积分 $points")
        } catch (e: Exception) {
            CreditInfo(0, known = false, detail = e.message ?: "查询积分失败")
        }
    }

    override fun classify(status: Int, body: String): UpstreamError {
        val message = extractMessage(body).ifEmpty { "上游 HTTP $status" }
        val biz = bizCodeOf(body)
        // 业务码优先（上游 2026-12 起：429 里可能裹着 200113/200109 的 JSON 信封）
        when (biz) {
            // 200109：账号被临时限制（异常调用 / 非官方客户端）→ 整号冻结 4 小时（fork 实测值）
            200109L, 200108L -> return UpstreamError(
                ErrorKind.SOFT_RATE,
                message.ifEmpty { "小浣熊账号被临时限制（$biz）" } + "；该账号已暂停 4 小时",
                code = biz,
                accountCooldownMs = ACCOUNT_RESTRICT_MS,
                exactCooldown = true,
            )
            // 200113：短时限流（短时间内使用量较高）→ 该账号休息 60 秒，避免马上再撞
            200113L -> return UpstreamError(
                ErrorKind.SOFT_RATE,
                "小浣熊短时限流（200113）" + (if (message.isNotEmpty()) "：$message" else "") + "；该账号暂停 60 秒",
                code = biz,
                accountCooldownMs = RATE_LIMIT_REST_MS,
                exactCooldown = true,
            )
            // 200001/200003/200009：登录态过期
            200001L, 200003L, 200009L -> return UpstreamError(
                ErrorKind.SESSION_DEAD,
                message.ifEmpty { "小浣熊登录已过期，请重新登录" },
                code = biz,
            )
            // 200114：账号模型服务受限（Agent2Providers 2026-12-29 实测）——**不是登录过期**，
            // 冷却该账号（300s 起，实测 1800s 封顶）并换号，不能把账号硬禁用掉。
            200114L -> return UpstreamError(
                ErrorKind.SOFT_RATE,
                message.ifEmpty { "小浣熊账号模型服务受限（200114），非登录过期；该账号已暂停 5 分钟" },
                code = biz,
                accountCooldownMs = MODEL_SERVICE_DENIED_MS,
                exactCooldown = true,
            )
        }
        // 无业务码但文案里是风控限制（「异常调用」「暂时受限」）→ 同 200109
        if (message.contains("异常调用") || message.contains("暂时受限") || message.contains("非官方客户端")) {
            return UpstreamError(
                ErrorKind.SOFT_RATE,
                "$message；该账号已暂停 4 小时",
                code = biz,
                accountCooldownMs = ACCOUNT_RESTRICT_MS,
                exactCooldown = true,
            )
        }
        if (message.contains("积分余额不足") || message.contains("余额不足")) {
            return UpstreamError(ErrorKind.QUOTA, message, code = biz)
        }
        // 403 没有业务码、响应是空/HTML/无 message —— Agent2Providers 实测这是**边缘防火墙/出口 IP 拦截**，
        // 不是登录过期（否则会把好账号硬禁用，双双 503「没有可用账号」）。冷却 60s 换号即可。
        if (status == 403 && biz == 0L && (body.isBlank() || body.trimStart().startsWith("<"))) {
            return UpstreamError(
                ErrorKind.SOFT_RATE,
                message.ifEmpty { "小浣熊出口 IP 或请求被防火墙拦截（403）；该账号暂停 60 秒" } + "；该账号暂停 60 秒",
                code = biz,
                accountCooldownMs = RATE_LIMIT_REST_MS,
                exactCooldown = true,
            )
        }
        val kind = when {
            status == 401 || status == 403 -> ErrorKind.SESSION_DEAD
            status == 402 -> ErrorKind.QUOTA
            status == 404 -> ErrorKind.NOT_FOUND
            status == 429 -> ErrorKind.SOFT_RATE
            status in 500..599 -> ErrorKind.SERVER
            else -> ErrorKind.CLIENT
        }
        // HTTP 429（没有业务码的）：按 fork 的短限流口径 —— 该账号休息 60 秒再试
        val cooldown = if (status == 429) RATE_LIMIT_REST_MS else 0L
        return UpstreamError(kind, message, code = biz, accountCooldownMs = cooldown, exactCooldown = cooldown > 0)
    }

    /** 取响应信封里的业务码（`status.code` / `code` / `error.code`），没有回 0。 */
    private fun bizCodeOf(body: String): Long {
        if (body.isEmpty()) return 0L
        val o = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return 0L
        return o.objOrNull("status")?.longOrNull("code")
            ?: o.longOrNull("code")
            ?: o.objOrNull("error")?.longOrNull("code")
            ?: 0L
    }

    // ------------------------------------------------------------------ 凭证刷新

    override fun refreshAccount(account: ProviderAccount, skewSeconds: Long): ProviderAccount? {
        val credential = parse(account) ?: return null
        val nowSeconds = nowMillis() / 1000
        if (credential.expiresAt > 0 && credential.expiresAt - nowSeconds > skewSeconds) return null
        if (credential.refreshToken.isEmpty()) return null
        // 上游该端点若不可用（404/405/400），安全降级为 null：宁可过期后由 401 触发重新登录，
        // 也不要在这里抛异常或清空凭证误伤账号。
        return runCatching {
            val (status, text) = postJson(
                "$host$PATH_REFRESH",
                JsonObject().apply { addProperty("refresh_token", credential.refreshToken) }.toString(),
                jsonHeaders(credential),
            )
            if (status !in 200..299) return@runCatching null
            val data = envelopeData(text) ?: return@runCatching null
            val access = data.firstString("access_token", "accessToken")
            if (access.isEmpty()) return@runCatching null
            val refreshed = credential.copy(
                accessToken = access,
                refreshToken = data.firstString("refresh_token", "refreshToken").ifEmpty { credential.refreshToken },
                expiresAt = jwtClaimLong(access, "exp") ?: credential.expiresAt,
            )
            toProviderAccount(refreshed, existingUid = account.uid)
        }.getOrNull()
    }

    // ------------------------------------------------------------------ 网页登录

    override fun beginWebLogin(callbackUrl: String, region: String): WebLoginTicket {
        // ★ 必须走 `desktop_callback=loopback` 通道，否则手机浏览器上登录成功后是空白页。
        //
        // 授权页（/authorize）的投递逻辑有三种分支：
        //   1. redirect 命中 home.51cto.com 白名单 → 直接 window.location.assign（不需要）
        //   2. login_source=desktop → T() 里 r.navigate() 直接导航  ← 任何浏览器都能用
        //   3. 其余 → popup.location.href = 回调地址
        //      而 popup 来自 window.open("about:blank")，手机浏览器基本都拦截，
        //      得到 null 后投递静默失败：登录成功但停在空白页，账号进不来。
        //
        // 实测（2026-11-06）：系统自带浏览器、Alook 走分支 3 → 空白页；
        // Edge、360 极速允许 popup → 能添加账号。差异只在这里。
        //
        // 走 loopback 分支要同时满足授权页 v() 的硬校验：
        //   - redirect 必须精确匹配 `http://127.0.0.1:<1024-65535>/auth/callback`
        //   - state 必须是 64 位小写十六进制（不是随便的串）
        //   - 不能带 ide；login_source 必须是 desktop
        // 且桌面模式下回调参数名是 `code` 而不是 `authorization_code`（见 completeWebLogin）。
        val state = randomHex(32) // 32 字节 = 64 位十六进制
        val loginUrl = "$host$PATH_LOGIN" +
            "?appname=" + enc(APP_NAME) +
            "&redirect=" + enc(callbackUrl) +
            "&state=" + enc(state) +
            "&login_source=desktop" +
            "&desktop_callback=loopback"
        return WebLoginTicket(state, loginUrl, callbackUrl)
    }

    override fun completeWebLogin(callbackUrl: String): ProviderAccount {
        // loopback（desktop）通道回推的参数名是 `code`；普通通道是 `authorization_code`。
        // 两个都认，避免回调来源变化后静默失败。
        val code = queryParam(callbackUrl, "code").orEmpty()
            .ifEmpty { queryParam(callbackUrl, "authorization_code").orEmpty() }
        if (code.isEmpty()) throw IllegalStateException("回调链接缺少授权码（code）")
        val (status, text) = postJson(
            "$host$PATH_LOGIN_WITH_CODE",
            JsonObject().apply { addProperty("authorization_code", code) }.toString(),
            emptyMap(),
        )
        if (status !in 200..299) {
            throw IllegalStateException(extractMessage(text).ifEmpty { "换取凭证失败（HTTP $status）" })
        }
        val data = envelopeData(text) ?: throw IllegalStateException("换取凭证响应异常：${text.take(200)}")
        val accessToken = data.firstString("access_token", "accessToken")
        val refreshToken = data.firstString("refresh_token", "refreshToken")
        if (accessToken.isEmpty()) throw IllegalStateException("换取凭证响应缺少 access_token")

        var nickname = jwtClaim(accessToken, "name")
        var pro = false
        var orgCode = ""
        val userInfo = runCatching { fetchUserInfo(accessToken) }.getOrNull()
        if (userInfo != null) {
            nickname = userInfo.firstString("name", "nickname", "nick_name", "username").ifEmpty { nickname }
            pro = userInfo.boolOrNull("pro") == true
            orgCode = firstOrgCode(userInfo)
        }
        // ★ 不能用 JWT 的 iss 当用户 id：iss 是签发方，同站点所有用户同一个值。
        //   拿它做账号池主键会让后登录的账号覆盖前一个，表现为「只能登一个号」。
        //
        // 取值顺序（稳定性递减，对照 Buddy2api 的 providers/xiaohuanxiong/store.py）：
        //   1. JWT 的用户声明——每个账号都不同且稳定，首选
        //   2. user_info 里的 id 字段（仅当 JWT 没给）——上游该接口的 id 语义不稳定，不首选
        //   3. 由 **refresh_token** 派生——绝不能用 access_token：
        //      后者每次登录都轮换，派生的 uid 每次都变，等于每登一次多一个账号。
        var userId = jwtClaim(accessToken, "user_id", "userId", "uid", "sub")
        if (userId.isEmpty() && userInfo != null) {
            userId = userInfo.firstString("userId", "user_id", "uid", "id", "sub")
        }
        if (userId.isEmpty()) {
            // refresh_token 为空的老账号退回 access_token（有轮换风险，但比没有强）
            val material = refreshToken.ifEmpty { accessToken }
            userId = "token-" + material.hashCode().toUInt().toString(16)
        }

        val credential = Credential(
            accessToken = accessToken,
            refreshToken = refreshToken,
            expiresAt = jwtClaimLong(accessToken, "exp") ?: 0L,
            userId = userId,
            nickname = nickname,
            orgCode = orgCode,
        )
        if (pro) hooks.onLog("小浣熊：账号为 Pro，可用 Pro 模型")
        return toProviderAccount(credential)
    }

    /** 粘贴回调链接导入：与网页登录同一条换取链路。 */
    override fun importCredentials(raw: String): ProviderAccount? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        return completeWebLogin(trimmed)
    }

    /** 供应商专属动作（web 通道）。 */
    override fun performAction(
        account: ProviderAccount,
        action: String,
        payload: JsonObject,
    ): ProviderActionResult = when (action) {
        ACTION_CHECKIN -> checkin(account)
        ACTION_FIRST_LOGIN -> firstLoginReward(account)
        // 移动端登录奖励（3000）。与桌面端是两条独立链路：
        // 上游按请求头里的客户端平台判定发哪一份，所以必须换一整套移动端头。
        ACTION_FIRST_LOGIN_MOBILE -> firstLoginRewardMobile(account)
        else -> ProviderActionResult.unsupported(action)
    }

    /**
     * 首登任务：领**桌面端登录奖励**（3000 积分）。
     *
     * ## 为什么单独做成一个按钮
     *
     * 这笔奖励和每日签到是**两条完全不同的链路**：
     *
     *   | 奖励             | 接口                                          | 触发条件 |
     *   |------------------|-----------------------------------------------|----------|
     *   | 新人注册礼包 3000 | 注册时服务端自动发                            | 无需操作 |
     *   | **桌面端登录 3000** | `POST /api/web/desktop/v1/login/points/grant` | **必须带桌面客户端头** |
     *   | 每日积分 300      | `POST .../daily-claim`（需阿里云验证码）      | 每天手动领 |
     *
     * 上游靠 `X-Client-Platform: desktop-windows` + `X-Client-Version` 判定
     * 「请求来自官方桌面客户端」，缺了这两个头就**不发**（但也不报错）。
     *
     * 2026-12-09 改签到机制时，这段逻辑被整段替换掉了，导致新账号拿不到这 3000 分。
     * 现在恢复为独立动作，不参与每日签到流程（它是**一次性**的，重复调会被上游幂等拒绝）。
     */
    private fun firstLoginReward(account: ProviderAccount): ProviderActionResult =
        firstLoginRewardInternal(account, mobile = false)

    /** 领**移动端**登录奖励（3000 积分）。与桌面端同一套逻辑，只换路径与客户端头。 */
    private fun firstLoginRewardMobile(account: ProviderAccount): ProviderActionResult =
        firstLoginRewardInternal(account, mobile = true)

    private fun firstLoginRewardInternal(account: ProviderAccount, mobile: Boolean): ProviderActionResult {
        val credential = parse(account) ?: return ProviderActionResult.failure("凭证无法解析")
        val label = if (mobile) "移动端" else "桌面端"
        return try {
            val before = balanceOf(credential)
            val (status, text) = postJson(
                "$host" + if (mobile) PATH_GRANT_MOBILE else PATH_GRANT,
                "{}",
                jsonHeaders(credential) + if (mobile) mobileHeaders() else desktopHeaders(),
            )
            if (status !in 200..299) {
                return ProviderActionResult.failure(
                    "${label}首登任务失败（HTTP $status）：" +
                        extractMessage(text).ifEmpty { text.take(120) },
                )
            }
            val obj = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            val data = obj?.objOrNull("data")

            // 上游成功时积分在 data.popup.points（不是 data.points）
            val granted = data?.boolOrNull("granted") == true
            val popupPoints = data?.objOrNull("popup")?.firstLong("points")
                ?: data?.firstLong("points")
                ?: 0L

            // 用余额差兜底（上游口径变动时不至于漏报）
            val after = balanceOf(credential)
            val delta = if (before != null && after != null) after - before else 0L
            val points = maxOf(popupPoints, delta)

            if (points > 0) {
                return ProviderActionResult(
                    ok = true,
                    message = "${label}首登奖励 +$points 积分" +
                        if (after != null) "（余额 $after）" else "",
                    amount = points,
                    total = after ?: 0L,
                    kind = "claimed",
                )
            }
            if (granted) {
                return ProviderActionResult.success("${label}首登奖励已发放")
            }
            // 没有 granted 也没有积分变化 = 之前已经领过（上游幂等，不报错）
            ProviderActionResult(
                ok = true,
                message = "${label}首登奖励已领取过" + if (after != null) "（余额 $after）" else "",
                kind = "already",
            )
        } catch (e: Exception) {
            ProviderActionResult.failure(e.message ?: "${label}首登任务失败")
        }
    }

    /**
     * 领桌面端登录奖励（`/api/web/desktop/v1/login/points/grant`）。
     *
     * 上游不是「点一下就加积分」的签到：这笔奖励由服务端判定 `data.granted`，
     * 而且只认官方桌面客户端——调用必须带 `X-Client-Platform` / `X-Client-Version`，
     * 否则不发。发成功时积分在 `data.popup.points`（不是 `data.points`）。
     */
    private fun checkin(account: ProviderAccount): ProviderActionResult {
        val credential = parse(account) ?: return ProviderActionResult.failure("凭证无法解析")
        return try {
            // ★★ 2026-12-09 起上游改了签到机制：**不再自动发放，改为手动领取**
            //   并且要过阿里云验证码。旧逻辑（请求 setting_info 顺带发放）已失效，
            //   它会返回「成功」但积分一分不涨——就是用户看到的「签到失败」。
            //
            //   新流程（实测于 2026-12-10）：
            //     ① POST /api/web/points/v2/daily-claim/prepare → claim_token
            //     ② 阿里云 SDK 生成 captcha_param（deviceToken 需真实浏览器环境）
            //     ③ POST /api/web/points/v2/daily-claim {claim_token, captcha_param}
            //
            //   ②的 deviceToken 是 433 字符的设备指纹，纯 HTTP 造不出来，
            //   所以委托给宿主用 WebView 跑（见 ProviderHooks.onWebViewClaim）。
            //
            //   关键技巧：**手机 UA 下阿里云走无痕验证，自动通过**；
            //   桌面 UA 会被判 SLIDING（必须人工拖滑块）。这一条是实测出来的。

            // ★★ 先做纯 HTTP 前置判断：今天是不是已经领过了？
            //
            //   prepare 是普通接口，不需要验证码。如果它回「已领取」或拿不到
            //   claim_token，就直接返回「今日已领取」，**完全不必开 WebView**。
            //   否则每次批量签到都会为一句「今天签过了」付一次页面启动（3~5 秒
            //   + 一次验证码流程），用户看到的就是「明明签过了还在跑、还失败」。
            val pre = prepareClaimToken(credential)
            when {
                pre.alreadyClaimed -> return ProviderActionResult(
                    ok = true,
                    message = "今日已领取",
                    total = balanceOf(credential) ?: 0L,
                    kind = "already",
                )
                pre.error != null -> {
                    // 接口本身报错（凭证失效等）：如实报，别用 WebView 白跑
                    return ProviderActionResult.failure(pre.error)
                }
            }

            val webResult = hooks.onWebViewClaim(ID, credential.userId, credential.accessToken)
            if (webResult.ok && webResult.points > 0) {
                val after = balanceOf(credential)
                return ProviderActionResult(
                    ok = true,
                    message = "领取成功，+${webResult.points} 积分" +
                        if (after != null) "（余额 $after）" else "",
                    amount = webResult.points,
                    total = after ?: 0L,
                    kind = "claimed",
                )
            }
            if (webResult.ok) {
                // 成功但没涨分：已领过 / 今天没有了
                return ProviderActionResult(
                    ok = true,
                    message = webResult.message.ifEmpty { "今日已领取" },
                    kind = "already",
                )
            }
            // WebView 也失败：如实报错，不再假成功
            return ProviderActionResult.failure(
                "小浣熊改为手动领取（需过阿里云验证码）：" +
                    webResult.message.ifEmpty { "网页领取失败" },
            )
        } catch (e: Exception) {
            ProviderActionResult.failure(e.message ?: "领取失败")
        }
    }

    /**
     * 前置探测：今天还能不能领。
     *
     * 只发一个纯 HTTP 请求（不需要验证码），用来判断「今天是不是已经领过了」。
     * 结果三态：
     *  - [Prepared.alreadyClaimed] = true → 今天已领，直接返回，不开 WebView
     *  - [Prepared.error] 非空 → 接口报错（凭证失效等），如实上报
     *  - 两者都没有 → 可以领，claimToken 里带着 token
     */
    private data class Prepared(
        val alreadyClaimed: Boolean = false,
        val claimToken: String = "",
        val error: String? = null,
    )

    private fun prepareClaimToken(credential: Credential): Prepared {
        return runCatching {
            val (status, text) = postJson(
                "$host/api/web/points/v2/daily-claim/prepare",
                "{}",
                jsonHeaders(credential),
            )
            val json = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
                ?: return Prepared(error = "prepare 响应非 JSON：HTTP $status")
            val biz = json.get("biz_code")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            // 已领取：上游用这个业务码表示（HTTP 通常也是 400，但语义是幂等成功）
            if (biz.contains("ALREADY_CLAIMED", ignoreCase = true)) {
                return Prepared(alreadyClaimed = true)
            }
            val token = json.getAsJsonObject("data")
                ?.get("claim_token")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            if (token.isEmpty()) {
                if (status !in 200..299) {
                    return Prepared(
                        error = "领取准备接口失败（HTTP $status）：" +
                            (json.get("message")?.takeIf { it.isJsonPrimitive }?.asString ?: text.take(120)),
                    )
                }
                // ★ 200 但没有 token，还要看业务码：只有明确「已领取」才算已经领过。
                //   鉴权失败 / 活动下线等也会返回 200 + 空 token，
                //   当成「已领取」会把真实故障伪装成正常状态（用户以为签过了）。
                val authLike = biz.contains("AUTH", ignoreCase = true) ||
                    biz.contains("UNAUTHORIZED", ignoreCase = true) ||
                    biz.contains("FORBIDDEN", ignoreCase = true)
                if (authLike) {
                    val msg = json.get("message")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                    return Prepared(error = "登录态失效（$biz）：$msg")
                }
                // 其余情况（活动下线、今天没开放等）按「今天没有可领的」处理
                return Prepared(alreadyClaimed = true)
            }
            Prepared(claimToken = token)
        }.getOrElse { e ->
            Prepared(error = "领取准备异常：" + (e.message ?: e.javaClass.simpleName))
        }
    }

    /**
     * 上游回执多是英文短词，直接透出对中文用户不友好；认得的翻成中文，
     * **不认识的原样返回**（不猜、不吞掉上游信息）。
     */
    private fun friendlyCheckinResult(raw: String): String {
        val text = raw.trim()
        return when (text.lowercase()) {
            "success", "ok", "true", "succeeded", "successful" -> "签到成功"
            "already checked in", "already_checkin", "already signed", "already_sign" -> "今日已签到"
            "not checked in", "not_checkin" -> "今日尚未签到"
            else -> text
        }
    }

    /** 只取余额数字，失败返回 null（用于签到前后对比）。 */
    private fun balanceOf(credential: Credential): Long? = try {
        val (status, text) = getJson("$host$PATH_BALANCE", jsonHeaders(credential))
        if (status !in 200..299) {
            null
        } else {
            // 与 creditInfo 用同一套字段名，避免两处口径漂移
            envelopeData(text)?.let { d -> BALANCE_POINT_KEYS.firstNotNullOfOrNull { d.longOrNull(it) } }
        }
    } catch (_: Exception) {
        null
    }

    /** 积分流水（`/api/web/points/v1/bills`），最近 [POINTS_BILLS_LIMIT] 条。 */
    override fun pointsBills(account: ProviderAccount): PointsBillListView? {
        val credential = parse(account) ?: return null
        val url = "$host$PATH_BILLS?paging.limit=$POINTS_BILLS_LIMIT&paging.offset=0&type=all"
        val (status, text) = getJson(url, jsonHeaders(credential))
        if (status !in 200..299) throw IllegalStateException("积分明细 HTTP $status")
        val data = envelopeData(text) ?: throw IllegalStateException("积分明细响应缺少 data")
        val items = data.arrayOrNull("items") ?: return PointsBillListView(emptyList())
        return PointsBillListView(
            items.mapNotNull { element ->
                val item = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                PointsBill(
                    id = item.firstString("bill_id", "id"),
                    title = item.firstString("event_name", "title", "biz_type").ifEmpty { "积分变动" },
                    // 不能用 firstLong：它把 ≤ 0 当作「未提供」，会把支出（负数）吞成 0。
                    points = item.longOrNull("points") ?: item.longOrNull("amount") ?: 0L,
                    bizType = item.firstString("biz_type"),
                    createdAtMillis = isoMillisOf(item.firstString("created_at", "createdAt")),
                )
            },
        )
    }

    // ------------------------------------------------------------------ 上游

    private fun fetchModels(credential: Credential): List<ProviderModel> {
        val (status, text) = getJson("$host$PATH_MODELS", jsonHeaders(credential))
        if (status !in 200..299) throw IllegalStateException("模型接口 HTTP $status")
        val root = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            ?: throw IllegalStateException("模型响应不是合法 JSON")
        // 上游目录结构不稳定（data 可能是数组，也可能嵌套在任意键下），递归找「最像模型列表」的数组。
        val array = findModelArray(root)
            ?: throw IllegalStateException("模型响应里找不到模型数组（顶层键：${root.keySet().joinToString(",")}）")
        val result = ArrayList<ProviderModel>()
        val seen = HashSet<String>()
        for (element in array) {
            val item = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val modelId = item.firstString("id", "model", "model_id", "modelId", "name", "code")
            if (modelId.isEmpty() || !seen.add(modelId)) continue
            result.add(
                ProviderModel(
                    id = modelId,
                    name = item.firstString("display_name", "displayName", "title", "name", "model_name")
                        .ifEmpty { modelId },
                    contextWindow = item.firstLong(
                        "context_window", "contextWindow", "max_input_tokens", "maxInputTokens", "max_context",
                    ),
                ),
            )
        }
        return result
    }

    /**
     * 在任意嵌套层级里找「最像模型列表」的数组：元素是对象、且带 id/model/model_id/name 之一。
     * 取命中元素最多的那个数组。
     */
    private fun findModelArray(root: JsonElement): JsonArray? {
        val candidates = ArrayList<JsonArray>()
        fun idOf(obj: JsonObject): String =
            obj.firstString("id", "model", "model_id", "modelId", "name", "code")
        fun walk(element: JsonElement) {
            when {
                element.isJsonArray -> {
                    val arr = element.asJsonArray
                    val looksLikeModels = arr.size() > 0 &&
                        arr.count { it.isJsonObject && idOf(it.asJsonObject).isNotEmpty() } >= arr.size() / 2 + 1
                    if (looksLikeModels) candidates.add(arr)
                    arr.forEach { walk(it) }
                }
                element.isJsonObject -> element.asJsonObject.entrySet().forEach { walk(it.value) }
            }
        }
        walk(root)
        return candidates.maxByOrNull { it.size() }
    }

    private fun fetchUserInfo(accessToken: String): JsonObject? {
        val (status, text) = getJson("$host$PATH_USER_INFO", bearerHeaders(accessToken))
        if (status !in 200..299) return null
        return envelopeData(text)
    }

    private fun firstOrgCode(userInfo: JsonObject): String {
        val orgs = userInfo.arrayOrNull("orgs") ?: userInfo.arrayOrNull("organizations") ?: return ""
        for (element in orgs) {
            val org = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val code = org.firstString("code", "org_code", "orgCode", "id")
            if (code.isNotEmpty()) return code
        }
        return ""
    }

    // ------------------------------------------------------------------ HTTP

    private fun open(url: String, body: String?, headers: Map<String, String>): HttpURLConnection {
        val merged = buildMap {
            put("Accept", "text/event-stream, application/json")
            putAll(headers)
            if (body != null) put("Content-Type", "application/json")
        }
        return HttpSupport.open(
            url = url,
            method = if (body == null) "GET" else "POST",
            headers = merged,
            body = body,
            connectTimeoutMs = CONNECT_TIMEOUT_MS,
            readTimeoutMs = READ_TIMEOUT_MS,
        )
    }

    private fun postJson(url: String, body: String?, headers: Map<String, String>): Pair<Int, String> {
        val conn = open(url, body, headers)
        var fullyRead = false
        return try {
            val status = conn.responseCode
            val (text, complete) = runCatching { HttpSupport.readResponseTracked(conn) }
                .getOrDefault("" to false)
            fullyRead = complete
            status to text
        } finally {
            // 读完（EOF）→ 连接回池；提前中断 → 断开，避免半截 body 污染池子
            HttpSupport.release(conn, fullyRead)
        }
    }

    private fun getJson(url: String, headers: Map<String, String>): Pair<Int, String> {
        val conn = open(url, null, headers)
        var fullyRead = false
        return try {
            val status = conn.responseCode
            val (text, complete) = runCatching { HttpSupport.readResponseTracked(conn) }
                .getOrDefault("" to false)
            fullyRead = complete
            status to text
        } finally {
            // 读完（EOF）→ 连接回池；提前中断 → 断开，避免半截 body 污染池子
            HttpSupport.release(conn, fullyRead)
        }
    }

    private fun jsonHeaders(credential: Credential): Map<String, String> = buildMap {
        putAll(bearerHeaders(credential.accessToken))
        put("User-Agent", CLIENT_UA)
        put("Accept-Language", "zh-Hans")
        if (credential.orgCode.isNotEmpty()) put("X-Org-Code", credential.orgCode)
    }

    /**
     * 桌面客户端标识头。上游靠它判定「调用方是官方桌面端」，缺了就不发登录奖励。
     */
    private fun desktopHeaders(): Map<String, String> = mapOf(
        "X-Client-Platform" to CLIENT_PLATFORM,
        "X-Client-Version" to CLIENT_VERSION,
    )

    /**
     * 移动端客户端标识头。
     *
     * 上游按这套头判定「请求来自手机 App」，从而发放移动端登录奖励（另一份 3000）。
     * 与桌面端那套互斥：带桌面头只发桌面奖励，带移动头只发移动奖励。
     */
    private fun mobileHeaders(): Map<String, String> = mapOf(
        "X-Client-Platform" to CLIENT_PLATFORM_MOBILE,
        "X-Client-Version" to CLIENT_VERSION_MOBILE,
    )

    /** 上游 `created_at` 是 ISO-8601 字符串，转毫秒；解析不了就当未知（0）。 */
    private fun isoMillisOf(value: String): Long = runCatching {
        OffsetDateTime.parse(value.trim()).toInstant().toEpochMilli()
    }.getOrDefault(0L)

    private fun bearerHeaders(accessToken: String): Map<String, String> = mapOf(
        "Accept" to "application/json",
        "Authorization" to "Bearer $accessToken",
    )

    /** 对话请求头。web 通道需要伪装成官方桌面客户端。 */
    /** 供单测断言请求头形状（内部用）。 */
    internal fun chatHeadersForTest(token: String, orgCode: String): Map<String, String> =
        chatHeaders(Credential(token, "", 0L, "", "", orgCode))

    /**
     * 会话/轮次关联头（对齐 ProviderPlugin/Agent2Providers 2026-12-29 的实现）：
     * 上游按「同账号同会话的连续请求」判亲和，会话 id 稳定、轮次 id 每轮新 →
     * 减少被看成「单账号乱序并发」而触发 429/200113 的概率。
     * 取值：账号盐 + 账号身份 + 首条 user 文本（无则整 body）派生不透明 UUID。
     */
    private fun conversationHeaders(credential: Credential, body: String): Map<String, String> {
        val root = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return emptyMap()
        val msgs = root.getAsJsonArray("messages") ?: return emptyMap()
        val firstUser = msgs.firstOrNull {
            it.isJsonObject && it.asJsonObject.get("role")?.takeIf { r -> r.isJsonPrimitive }?.asString == "user"
        }?.toString() ?: body
        val seed = "${credential.userId}|${credential.orgCode}|$firstUser"
        val sessionId = java.util.UUID.nameUUIDFromBytes(("rc-session|$seed").toByteArray()).toString()
        val turnId = java.util.UUID.nameUUIDFromBytes(("rc-turn|$sessionId|${msgs.size()}|${body.hashCode()}" ).toByteArray()).toString()
        return mapOf("X-RACCOON-Session-ID" to sessionId, "X-RACCOON-Turn-ID" to turnId)
    }

    private fun chatHeaders(credential: Credential, body: String = ""): Map<String, String> = buildMap {
        if (body.isNotEmpty()) putAll(conversationHeaders(credential, body))
        // 对齐「小浣熊桌面客户端 1.3.0 内置 agent（openai-python 2.8.0）」的请求头形状：
        // 上游按这套头判定「是否官方客户端」，「检测到异常调用或非官方客户端访问」的限制码
        // 200109 正是靠这些头判断的（nircikt/magpie-raccoon anti-throttle fork 的审计结论）。
        put("Accept", "text/event-stream, application/json")
        put("Content-Type", "application/json")
        put("Authorization", "Bearer ${credential.accessToken}")
        put("User-Agent", "AsyncOpenAI/Python $OPENAI_PYTHON_VERSION")
        put("Accept-Language", "zh-Hans")
        put("X-Stainless-Lang", "python")
        put("X-Stainless-Package-Version", OPENAI_PYTHON_VERSION)
        put("X-Stainless-OS", "Windows")
        put("X-Stainless-Arch", "x64")
        put("X-Stainless-Runtime", "CPython")
        put("X-Stainless-Runtime-Version", CPYTHON_VERSION)
        put("X-Stainless-Async", "async:asyncio")
        put("x-stainless-retry-count", "0")
        put("x-stainless-read-timeout", "1200.0")
        put("x-client-name", CLIENT_PACKAGE)
        put("x-client-platform", CLIENT_PLATFORM_FULL)
        put("x-client-version", CLIENT_APP_VERSION)
        put("x-client-channel", "official")
        put("x-client-os-version", CLIENT_OS_VERSION)
        if (credential.orgCode.isNotEmpty()) put("X-Org-Code", credential.orgCode)
    }

    // ------------------------------------------------------------------ 工具

    private fun parse(account: ProviderAccount): Credential? {
        val obj = runCatching { JsonParser.parseString(account.secret).asJsonObject }.getOrNull() ?: return null
        val access = obj.firstString("accessToken", "access_token")
        if (access.isEmpty()) return null
        return Credential(
            accessToken = access,
            refreshToken = obj.firstString("refreshToken", "refresh_token"),
            expiresAt = obj.firstLong("expiresAt", "expires_at"),
            userId = obj.firstString("userId", "user_id", "uid"),
            nickname = obj.firstString("nickname", "nickName", "name"),
            orgCode = obj.firstString("orgCode", "org_code"),
        )
    }

    /**
     * 修历史遗留的 uid：早期版本把 JWT 的 `iss`（签发方，同站点所有用户同一个值）
     * 当成了用户 id，于是所有小浣熊账号在池里共用一个 key，后登录的覆盖前一个。
     *
     * 只在**能确定**旧 uid 就是那个 iss、且能从 JWT 算出真实用户标识时才返回新账号；
     * 拿不准一律返回 null，交给用户手动处理，不猜。
     */
    override fun migrateAccount(account: ProviderAccount): ProviderAccount? {
        val credential = parse(account) ?: return null
        val issuer = jwtClaim(credential.accessToken, "iss")
        if (issuer.isEmpty() || account.uid != issuer) return null
        val userId = jwtClaim(credential.accessToken, "user_id", "userId", "uid", "sub")
        if (userId.isEmpty() || userId == issuer) return null
        // secret 里的脏 userId 也要一并改过来，否则 refresh 时又会算回旧值
        return toProviderAccount(credential.copy(userId = userId), existingUid = userId)
    }

    private fun toProviderAccount(credential: Credential, existingUid: String = ""): ProviderAccount {
        val secret = JsonObject().apply {
            addProperty("accessToken", credential.accessToken)
            addProperty("refreshToken", credential.refreshToken)
            addProperty("expiresAt", credential.expiresAt)
            addProperty("userId", credential.userId)
            addProperty("nickname", credential.nickname)
            if (credential.orgCode.isNotEmpty()) addProperty("orgCode", credential.orgCode)
        }.toString()
        // uid 兜底必须用 **refresh_token** 的哈希：它只在重新授权时轮换，同一账号多次登录保持稳定；
        // access_token 每次登录都换，拿它做哈希会让同一账号反复变成新条目（看起来像「只能登一个号」）
        val uid = existingUid.ifEmpty { credential.userId }.ifEmpty {
            val material = credential.refreshToken.ifEmpty { credential.accessToken }
            "raccoon-" + material.hashCode().toUInt().toString(16)
        }
        return ProviderAccount(id, uid, credential.nickname, secret)
    }

    private fun envelopeData(body: String): JsonObject? {
        val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return null
        return obj.objOrNull("data")
    }

    /** 从输入流读一行（最多 [max] 字节），失败返回 null。按字节收集再 UTF-8 解码（中文消息不乱码）。 */
    private fun readLineUpTo(stream: java.io.InputStream, max: Int): String? = try {
        val buf = java.io.ByteArrayOutputStream()
        var n = 0
        while (n < max) {
            val b = stream.read()
            if (b < 0) break
            if (b == '\n'.code) break
            buf.write(b)
            n++
        }
        String(buf.toByteArray(), Charsets.UTF_8).trimEnd('\r')
    } catch (_: Exception) {
        null
    }

    private fun extractMessage(body: String): String {
        if (body.isEmpty()) return ""
        val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return ""
        obj.objOrNull("error")?.stringOrNull("message")?.takeIf { it.isNotEmpty() }?.let { return it }
        for (key in listOf("message", "msg", "details", "detail")) {
            obj.stringOrNull(key)?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return ""
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private data class Credential(
        val accessToken: String,
        val refreshToken: String,
        val expiresAt: Long,
        val userId: String,
        val nickname: String,
        val orgCode: String,
    )

    companion object {
        const val ID = "raccoon"

        const val HOST = "https://xiaohuanxiong.com"

        const val APP_NAME = "Raccoon"

        // ---- web 通道（官网/桌面客户端在用）----
        const val PATH_LOGIN = "/code/authorize"
        const val PATH_LOGIN_WITH_CODE = "/api/web/auth/v1/login_with_authorization_code"
        const val PATH_USER_INFO = "/api/web/auth/v1/user_info"
        const val PATH_REFRESH = "/api/web/auth/v1/refresh"
        const val PATH_CHAT = "/api/web/llm/v2/chat/completions"
        const val PATH_CHAT_V1 = "/api/web/llm/v1/chat/completions"
        const val PATH_MODELS = "/api/web/llm/v2/model_catalog"
        const val PATH_BALANCE = "/api/web/points/v1/balance"

        /** 余额响应里可能放可用积分的键（按优先级）。字段缺失与「真是 0」必须区分。 */
        private val BALANCE_POINT_KEYS =
            listOf("available_points", "availablePoints", "points", "balance", "credits")

        /** 桌面端登录奖励（不是每日签到）。 */
        const val PATH_GRANT = "/api/web/desktop/v1/login/points/grant"

        /**
         * **移动端**登录奖励（3000 积分），与桌面端是两条独立链路。
         *
         * 上游按请求头里的客户端平台判定发哪一份：桌面发 desktop 那份，
         * 移动端发 mobile 那份。同一个账号可以两份都拿（各 3000）。
         */
        const val PATH_GRANT_MOBILE = "/api/web/mobile/v1/login/points/grant"

        /**
         * 移动端客户端标识（**必须逐字是 `app-android`**）。
         *
         * 上游按这个值判定「请求来自安卓 App」，只认这一个：
         * `app-ios` / `h5` / `android` 都会返回 `granted:false`（静默不发）。
         * 来源：ShourGG/xhx-manager 的 server/services/xhx.py（2026-12-11 更新）。
         */
        const val CLIENT_PLATFORM_MOBILE = "app-android"

        const val CLIENT_VERSION_MOBILE = "1.0.0"


        /** 积分流水明细。 */
        const val PATH_BILLS = "/api/web/points/v1/bills"

        /**
         * 每日积分发放的触发接口。
         *
         * 上游没有独立的"领取"接口：服务端在处理这个请求时顺带记账发放当日积分，
         * 结果放在响应的 `point_grant_popups` 里。请求一次即可。
         */
        const val PATH_SETTING_INFO = "/api/web/office/v3/setting_info?lang=zh"

        /** 桌面客户端标识：上游只给「官方桌面端」发登录奖励，伪装成 Windows 桌面端（与 [CLIENT_UA] 一致）。 */
        const val CLIENT_PLATFORM = "desktop-windows"

        const val CLIENT_VERSION = "v1.0.38"

        // ---- 对话请求的「官方桌面客户端」指纹（对齐 anti-throttle fork 的实测值）----
        /** 桌面客户端版本：上游按它判「是否官方/过时头」，过时头会触发 200109。 */
        const val CLIENT_APP_VERSION = "v1.3.0"
        /** 桌面客户端 npm 包名（x-client-name）。 */
        const val CLIENT_PACKAGE = "@raccoon/office-desktop"
        /** 客户端平台全名（x-client-platform）：desktop-<os>-<arch>。 */
        const val CLIENT_PLATFORM_FULL = "desktop-windows-x64"
        /** 客户端系统版本（x-client-os-version）。 */
        const val CLIENT_OS_VERSION = "10.0.26100"
        /** 内置 agent 的 openai-python 版本（User-Agent / X-Stainless-*）。 */
        const val OPENAI_PYTHON_VERSION = "2.8.0"
        /** 内置 python 版本（X-Stainless-Runtime-Version）。 */
        const val CPYTHON_VERSION = "3.12.13"

        /** 短限流（200113）默认休息秒数；与 fork 的 RACCOON_RATE_LIMIT_REST_S=60 一致。 */
        const val RATE_LIMIT_REST_MS = 60_000L
        /** 账号限制（200109）默认冻结毫秒：fork 用 4 小时（14400s）。 */
        const val ACCOUNT_RESTRICT_MS = 4 * 60 * 60 * 1000L
        /** 无业务码的泛化风控措辞（"异常调用"/"暂时受限"）默认 TTL：4 小时。 */
        const val GENERIC_RESTRICT_MS = 4 * 60 * 60 * 1000L
        /** 200114 模型服务受限（Agent2Providers 实测：冷却 300s 起，1800s 封顶，换号即可）。 */
        const val MODEL_SERVICE_DENIED_MS = 5 * 60 * 1000L

        /** 积分明细一次拉取的条数（官方客户端用 20）。 */
        const val POINTS_BILLS_LIMIT = 20

        /** 伪装成官方桌面 Web 客户端的 UA（web 通道的调用方就是它）。 */
        const val CLIENT_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"


        /** 对话默认停止符，与官方 Web 前端一致。 */
        const val DEFAULT_STOP = "<|endofmessage|>"

        /** 默认模型（官网标注为「默认」的 Raccoon Chat）。 */
        const val DEFAULT_MODEL = "raccoon-chat-ml-5-5"

        private const val CONNECT_TIMEOUT_MS = 30_000
        private const val READ_TIMEOUT_MS = 300_000
    }
}

/**
 * 把标准 OpenAI 请求体改写为小浣熊上游格式。
 *
 * - 字段名保持 OpenAI 标准（上游 v2 是 LiteLLM 兼容层，`max_tokens` 等标准名直接认；
 *   改名成 `max_new_tokens` 会被上游以 500 unexpected keyword argument 拒绝）；
 * - 保留 `max_tokens`/`temperature`/`top_p`/`frequency_penalty`/`presence_penalty`/`stop`；
 *   新版 OpenAI 客户端的 `max_completion_tokens` 按同义映射到 `max_tokens`，否则会被静默丢弃；
 * - **强制 `stream:true`**（上游拒绝非流式），非流式由本类聚合；
 * - `tools` 原样映射，并带上 `tool_choice:"auto"`。
 *
 * 上游只接受上述字段，其它字段（`n`/`user`/`response_format` 等）一律丢弃。
 */
internal fun prepareRaccoonBody(src: String): String {
    val obj = runCatching { JsonParser.parseString(src).asJsonObject }.getOrNull() ?: return src
    return JsonObject().apply {
        obj.stringOrNull("model")?.let { addProperty("model", it) }
        obj.arrayOrNull("messages")?.let { add("messages", it) }
        // 新版 OpenAI 客户端发 max_completion_tokens：按同义映射，否则会被上游静默丢弃
        (obj.longOrNull("max_tokens") ?: obj.longOrNull("max_completion_tokens"))
            ?.let { addProperty("max_tokens", it) }
        obj.doubleOrNull("temperature")?.let { addProperty("temperature", it) }
        obj.doubleOrNull("top_p")?.let { addProperty("top_p", it) }
        obj.doubleOrNull("frequency_penalty")?.let { addProperty("frequency_penalty", it) }
        obj.doubleOrNull("presence_penalty")?.let { addProperty("presence_penalty", it) }
        addProperty("n", 1)
        addProperty("stream", true)
        // 官方 Web 前端固定用这个停止符；客户端没传时补上，传了则尊重客户端
        val stop = obj.get("stop")?.takeIf { !it.isJsonNull }
        if (stop != null) add("stop", stop) else addProperty("stop", RaccoonProvider.DEFAULT_STOP)
        obj.arrayOrNull("tools")?.let { tools ->
            add("tools", tools)
            addProperty("tool_choice", "auto")
        }
    }.toString()
}

/**
 * 小浣熊上游 SSE → 标准 OpenAI SSE 的逐行翻译器。
 *
 * 上游每行形如 `data: {"status":{"code":0},"data":{"choices":[...]}}`，真正的 OpenAI
 * 结构在 `data` 里；以 `data: [DONE]` 结束，另有 `: ping` 心跳行需忽略。逐行转换，
 * 返回值即待写出的 SSE 文本，便于单测断言。
 */
internal class RaccoonSseTranslator(
    private val id: String,
    private val model: String,
    private val created: Long,
) {
    private var done = false
    private var frameId = id

    fun translate(rawLine: String): List<String> {
        val line = rawLine.trim()
        if (line.isEmpty() || line.startsWith(":")) return emptyList()
        if (!line.startsWith("data:")) return emptyList()
        val payload = line.removePrefix("data:").trim()
        if (payload.isEmpty()) return emptyList()
        if (payload == "[DONE]") {
            done = true
            return listOf(SSE_DONE)
        }
        val envelope = runCatching { JsonParser.parseString(payload).asJsonObject }.getOrNull()
            ?: return emptyList()
        val status = envelope.objOrNull("status")
        val code = status?.longOrNull("code") ?: 0L
        if (code != 0L) {
            done = true
            val message = status?.stringOrNull("message").orEmpty().ifEmpty { "上游流内错误（code=$code）" }
            return listOf(errorFrame(code, message), SSE_DONE)
        }
        // 上游流式帧带外层包裹（`{"status":..,"data":{...}}`）；也兼容直接是 OpenAI chunk 的情形。
        val data = envelope.objOrNull("data") ?: envelope
        envelope.objOrNull("data")?.stringOrNull("id")?.let { frameId = it }
        val choices = data.arrayOrNull("choices") ?: return emptyList()
        val out = ArrayList<String>(1)
        for (element in choices) {
            val choice = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            // web 通道的 delta 是**字符串**（正文片段）；OpenAI 风格的 delta 是对象，两者都兼容。
            val deltaElement = choice.get("delta")
            val delta: JsonObject = when {
                deltaElement == null || deltaElement.isJsonNull -> JsonObject()
                deltaElement.isJsonObject -> deltaElement.asJsonObject
                deltaElement.isJsonPrimitive -> JsonObject().apply {
                    addProperty("role", "assistant")
                    addProperty("content", deltaElement.asString)
                }
                else -> JsonObject()
            }
            val finishReason = choice.stringOrNull("finish_reason")
            if (delta.size() == 0 && finishReason == null) continue
            out.add(chunk(choice.longOrNull("index")?.toInt() ?: 0, delta, finishReason))
        }
        return out
    }

    fun close(): List<String> = if (done) emptyList() else listOf(SSE_DONE)

    private fun chunk(index: Int, delta: JsonObject, finishReason: String?): String {
        val choice = JsonObject().apply {
            addProperty("index", index)
            add("delta", delta)
            if (finishReason != null) addProperty("finish_reason", finishReason)
        }
        val obj = JsonObject().apply {
            addProperty("id", frameId)
            addProperty("object", "chat.completion.chunk")
            addProperty("created", created)
            addProperty("model", model)
            add("choices", JsonArray().apply { add(choice) })
        }
        return "data: $obj\n\n"
    }

    /** 用 OpenAI 标准错误帧（顶层 error 对象）：网关的 parseChunk 能识别它并把调用记为失败。 */
    private fun errorFrame(code: Long, message: String): String {
        val obj = JsonObject().apply {
            add("error", JsonObject().apply {
                addProperty("code", code)
                addProperty("message", message)
                addProperty("type", ErrorKind.CLIENT.name)
            })
        }
        return "data: $obj\n\n"
    }
}

private fun JsonObject.doubleOrNull(name: String): Double? =
    get(name)?.takeIf { it.isJsonPrimitive }?.asDouble
