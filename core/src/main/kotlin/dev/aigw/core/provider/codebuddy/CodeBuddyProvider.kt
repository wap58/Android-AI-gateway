package dev.aigw.core.provider.codebuddy

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.core.provider.ACTION_CHECKIN
import dev.aigw.core.provider.ACTION_TASKS
import dev.aigw.core.provider.AggregatedChatCall
import dev.aigw.core.provider.AuthKind
import dev.aigw.core.provider.ChatCall
import dev.aigw.core.provider.CreditInfo
import dev.aigw.core.provider.DeviceAuthPoll
import dev.aigw.core.provider.DeviceAuthTicket
import dev.aigw.core.provider.DeviceCodeSupport
import dev.aigw.core.provider.ErrorKind
import dev.aigw.core.provider.FailedChatCall
import dev.aigw.core.provider.OpenAiSseAggregator
import dev.aigw.core.provider.Provider
import dev.aigw.core.provider.ProviderAccount
import dev.aigw.core.provider.ProviderActionResult
import dev.aigw.core.provider.ProviderCapability
import dev.aigw.core.provider.ProviderModel
import dev.aigw.core.provider.ProviderModelCatalogView
import dev.aigw.core.provider.ProviderTask
import dev.aigw.core.provider.ProviderTaskListView
import dev.aigw.core.provider.QuotaPack
import dev.aigw.core.provider.StreamFailureChatCall
import dev.aigw.core.provider.StreamingChatCall
import dev.aigw.core.provider.UpstreamError
import dev.aigw.core.util.arrayOrNull
import dev.aigw.core.protocol.FALLBACK_CONVERSATION_ID
import dev.aigw.core.protocol.stableConversationId
import dev.aigw.core.util.HttpSupport
import dev.aigw.core.util.firstLong
import dev.aigw.core.util.firstString
import dev.aigw.core.util.jwtClaim
import dev.aigw.core.util.longOrNull
import dev.aigw.core.util.objOrNull
import dev.aigw.core.util.str
import java.net.HttpURLConnection
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 腾讯 WorkBuddy / CodeBuddy（`copilot.tencent.com`，国际版 `workbuddy.ai`）。
 *
 * 登录是设备授权：`POST /v2/plugin/auth/state?platform=CLI` 拿授权链接，
 * 用户在 WebView 里扫码/登录后，`GET /v2/plugin/auth/token?state=…` 轮询拿 token。
 * 对话走 `/v2/chat/completions`（OpenAI 兼容，但**上游拒绝非流式**，必须强制 `stream:true`）。
 */
class CodeBuddyProvider(
    private val region: () -> String = { REGION_CN },
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val hooks: dev.aigw.core.provider.ProviderHooks = dev.aigw.core.provider.ProviderHooks(),
    /**
     * 对话开关（默认关）：由供应商设置的 option `chatEnabled` 提供。
     *
     * 2026-12-31 用户要求：国内版的对话目前一对话就被上游 401 吊销（图灵盾风控），
     * 与其让模型列表里挂着「一选就掉号」的模型，不如先关掉对话；
     * 签到、任务、额度查询这些**不走对话**的能力照常可用。
     */
    private val chatEnabledProvider: () -> Boolean = { false },
    /**
     * 出站身份（仅国内版生效）：`vscode`（默认）/ `workbuddy` / `cli`。
     *
     * 2026-12-31 社区实测（niyouqianma/workbuddy2api-hub #199/#301/#305）：
     * 三种身份头族不同，上游按「客户端画像」判；**vscode 身份未被批量吊销**。
     * 2027-01-01 用户实测：选 VSCode 后对话不再掉线 → 改为默认（未设置过的人直接用 vscode）。
     */
    private val identityProvider: () -> String = { IDENTITY_VSCODE },
) : Provider, DeviceCodeSupport, dev.aigw.core.provider.RegionAwareSupport {

    /** 当前出站身份（归一化）；未知值回退到默认身份（vscode，实测不掉线的那套）。 */
    private fun identityOf(): String = when (identityProvider().trim().lowercase()) {
        IDENTITY_WORKBUDDY -> IDENTITY_WORKBUDDY
        IDENTITY_CLI -> IDENTITY_CLI
        else -> IDENTITY_VSCODE
    }

    private fun isVscodeCn(credential: Credential?): Boolean =
        regionOf(credential) == REGION_CN && identityOf() == IDENTITY_VSCODE

    private fun isCliCn(credential: Credential?): Boolean =
        regionOf(credential) == REGION_CN && identityOf() == IDENTITY_CLI

    /** 这几种 CN 身份的 chat 请求体要 gzip（官方 VSCode 扩展 / CLI 都开 RequestBodyGzip）。 */
    private fun usesGzipBody(credential: Credential?): Boolean = isVscodeCn(credential) || isCliCn(credential)

    override val id: String = ID
    override val displayName: String = "WorkBuddy"
    override val authKind: AuthKind = AuthKind.DEVICE_CODE
    override val capabilities: Set<ProviderCapability> =
        setOf(ProviderCapability.CREDIT_REFRESH, ProviderCapability.CHECKIN, ProviderCapability.TASKS)

    override fun chatEnabled(): Boolean = chatEnabledProvider()

    // ------------------------------------------------------------------ 模型

    /**
     * 模型目录**只在登录后**向官方接口拉取。
     *
     * 没有账号时不返回任何模型：拉取不到真实目录就返回空列表，
     * 不能把硬编码清单当成可用模型列出来，否则用户会以为能直接调用，实际一发请求就 401。
     */
    override fun listModels(account: ProviderAccount?): ProviderModelCatalogView {
        // 没有账号不算「失败」——登录前本就不该有模型，不能报红吓人。
        val credential = account?.let { parse(it) }
            ?: return ProviderModelCatalogView(emptyList(), fromFallback = false, error = "")
        return try {
            val models = fetchModels(credential)
            if (models.isEmpty()) {
                ProviderModelCatalogView(emptyList(), fromFallback = false, error = "上游返回空模型列表")
            } else {
                ProviderModelCatalogView(models, fromFallback = false, error = "")
            }
        } catch (e: Exception) {
            ProviderModelCatalogView(emptyList(), fromFallback = false, error = e.message ?: "拉取模型失败")
        }
    }

    override fun resolveModel(requested: String): String {
        val model = requested.trim()
        // 默认走官方的 Auto（id = default-model）；模型列表里首位顺序会随上游变化，不能拿它当默认。
        if (model.isEmpty() || model == "auto") return DEFAULT_MODEL_ID
        return model
    }

    /**
     * 上游域名后缀（代理分流的判定依据）。
     *
     * 注意成长中心分为**插件链路**（`copilot.tencent.com` / `codebuddy.cn`）与
     * **网页链路**（`workbuddy.cn`），两条路用的是不同身份头，域名都要列上，
     * 否则代理开关对网页链路不生效。
     */
    override fun hosts(): List<String> =
        listOf("copilot.tencent.com", "codebuddy.cn", "workbuddy.cn", "codebuddy.ai", "workbuddy.ai")

    // ------------------------------------------------------------------ 对话

    override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall {
        val credential = parse(account) ?: return FailedChatCall(401, "凭证无法解析")

        // ★ 已确定过期、且刷新刚连续失败：如实报一个**可重试**的错误。
        //   不能带着过期 token 打上游——那会拿到 401，被分类成 SESSION_DEAD 把账号硬禁用，
        //   一次瞬时刷新失败就变成了用户看到的「登录失效」。
        val streak = synchronized(refreshLock) { refreshFailureStreak[account.uid] ?: 0 }
        if (shouldShieldExpiredCredential(credential.expiresAt, streak, nowMillis() / 1000)) {
            return FailedChatCall(503, "凭证已过期且刷新未成功，稍后会自动重试")
        }

        val streaming = isStreaming(openAiBody)
        val model = resolveModel(requestedModel(openAiBody))
        val request = prepareCodeBuddyRequest(openAiBody)
        // 国内版：补 prompt_cache_key（按账号隔离）→ 前缀缓存命中（模块实测 0 → ~7808 tok）
        // 同时它就是 X-Conversation-ID 的派生源
        val prepared = if (regionOf(credential) == REGION_CN) {
            injectCodeBuddyCacheKey(request.body, credential.uid)
        } else {
            request.body
        }
        // 工具名被改写过时，响应里的调用名要还原（空表 = 直接透传）
        val restoreNames = request.toolNameRestore

        // 先拿当前凭证发一次；401/403 时用 refreshToken 强刷一次再重试（原实现 401 直接
        // 变 SESSION_DEAD → 账号被硬禁用，刷新 404 的 bug 期间用户就只看到「登录失效」）。
        val first = sendChatOnce(credential, prepared, streaming, model, restoreNames)
        val retryable = first is FailedChatCall && (first.status == 401 || first.status == 403)
        if (!retryable) return first
        val refreshed = forceRefreshNow(account, credential)
        if (refreshed == null) return first
        return sendChatOnce(refreshed, prepared, streaming, model, restoreNames)
    }

    /** 强刷一次（不走冷却、不看 expiresAt）；供 401/403 重试用，不直接改调用方 token。 */
    private fun forceRefreshNow(account: ProviderAccount, credential: Credential): Credential? {
        if (credential.refreshToken.isEmpty()) return null
        val nowSeconds = nowMillis() / 1000
        val uid = account.uid
        synchronized(refreshLock) {
            // ★ 并发单飞复用：同一账号并发请求同时撞 401 时，先到的那条已经用旧 refresh token
            //   换出新凭证（上游 refresh token 旋转，旧值随即作废）。后到的若再拿旧值去刷新，
            //   必被上游回 12153 → 账号被硬禁用。缓存里已有更新且未过期的凭证就直接用。
            val cached = lastRefreshed[uid]
            if (cached != null && cached.accessToken.isNotEmpty() &&
                cached.accessToken != credential.accessToken &&
                (cached.expiresAt <= 0 || cached.expiresAt > nowSeconds)
            ) {
                return cached
            }
            return try {
                val (status, text) = postJson(
                    "${apiBase(credential)}$PATH_TOKEN_REFRESH",
                    credential,
                    "{}",
                    refreshHeaders(credential),
                )
                if (status !in 200..299) return null
                val data = refreshEnvelopeData(text) ?: return null
                val parsed = credentialOf(data)
                if (parsed.accessToken.isEmpty()) return null
                val newCred = credential.copy(
                    accessToken = parsed.accessToken,
                    refreshToken = parsed.refreshToken.ifEmpty { credential.refreshToken },
                    domain = parsed.domain.ifEmpty { credential.domain },
                    expiresAt = resolveRefreshedExpiry(parsed.expiresAt, parsed.accessToken, nowSeconds),
                )
                lastRefreshed = lastRefreshed + (uid to newCred)
                if (lastRefreshFailedAt.containsKey(uid)) lastRefreshFailedAt = lastRefreshFailedAt - uid
                if (refreshFailureStreak.containsKey(uid)) refreshFailureStreak = refreshFailureStreak - uid
                hooks.onAccountUpdated(toProviderAccount(newCred))
                newCred
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun sendChatOnce(
        credential: Credential,
        prepared: String,
        streaming: Boolean,
        model: String,
        restoreNames: Map<String, String>,
    ): ChatCall {
        val conn = try {
            if (usesGzipBody(credential)) {
                // VSCode / CLI 身份：请求体 gzip（官方都开 RequestBodyGzip），头里带 Content-Encoding: gzip
                val headers = chatHeaders(credential, prepared) + mapOf("Content-Type" to "application/json")
                val gz = gzipUtf8(prepared)
                HttpSupport.openBytes(
                    url = "${chatBase(credential)}$PATH_CHAT",
                    method = "POST",
                    connectTimeoutMs = CONNECT_TIMEOUT_MS,
                    readTimeoutMs = READ_TIMEOUT_MS,
                    bytes = gz,
                ) { c -> headers.forEach { (k, v) -> c.setRequestProperty(k, v) } }
            } else {
                open("${chatBase(credential)}$PATH_CHAT", credential, prepared, chatHeaders(credential, prepared))
            }
        } catch (e: Exception) {
            return FailedChatCall(0, e.message ?: "连接失败")
        }
        val status = try {
            conn.responseCode
        } catch (e: Exception) {
            conn.disconnect()
            return FailedChatCall(0, e.message ?: "连接失败")
        }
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
            if (streaming) {
                val body = if (restoreNames.isEmpty()) trackedSource else ToolNameRestoringStream(trackedSource, restoreNames)
                return StreamingChatCall(status, body) {
                    runCatching { body.close() }
                    HttpSupport.release(conn, trackedSource.eofReached)
                }
            }
            val aggregated = try {
                OpenAiSseAggregator.aggregate(trackedSource, model)
            } finally {
                HttpSupport.release(conn, trackedSource.eofReached)
            }
            return AggregatedChatCall(status, restoreToolNames(aggregated, restoreNames))
        }

        val (text, fullyRead) = runCatching { HttpSupport.readLimitedTracked(trackedSource) }
            .getOrDefault("" to false)
        HttpSupport.release(conn, fullyRead)
        // 200 也可能是「HTTP 200 + 业务错误码」（与 Loomy 同形）：不校验会把真实错误
        // 当成正常聚合结果，下游只会报「上游返回了空回复」，用户看不到真正原因。
        val businessCode = runCatching { JsonParser.parseString(text).asJsonObject.get("code")?.asLong }
            .getOrNull()
        if (businessCode != null && businessCode != 0L) {
            return StreamFailureChatCall(200, classify(200, text))
        }
        return AggregatedChatCall(status, restoreToolNames(text, restoreNames))
    }

    override fun classify(status: Int, body: String): UpstreamError {
        val message = extractMessage(body)
        val kind = when {
            // 401/403 是凭证失效：必须判 SESSION_DEAD，网关才会禁用该账号并换家。
            // 落到下面的 400..499 → CLIENT 的话会被当作客户端错误早返回，
            // 死账号被反复选中、用户持续收到「请求被上游拒绝」。其余五家都这么映射。
            status == 401 || status == 403 -> ErrorKind.SESSION_DEAD
            status == 402 -> ErrorKind.QUOTA
            // 429 分两种：业务码 6004 是**该模型**超限（换号无用，换模型立刻可用），
            // 其余 429（无业务码/账号级限流）才按可退避的限流处理。
            status == 429 -> if (businessCode(body) == CODE_MODEL_LIMITED) ErrorKind.MODEL_LIMIT else ErrorKind.SOFT_RATE
            status == 404 -> ErrorKind.NOT_FOUND
            status in 500..599 -> ErrorKind.SERVER
            businessCode(body) == CODE_MODEL_LIMITED -> ErrorKind.MODEL_LIMIT
            // 限流也会以 HTTP 400 + 业务码 4011 出现（「requests have exceeded the rate limit」）：
            // 未识别时会落进下面的 CLIENT 分支 → 立即中止、不换号不重试，用户直接看到报错。
            businessCode(body) == CODE_RATE_LIMITED -> ErrorKind.SOFT_RATE
            matchesRateLimit(body) -> ErrorKind.SOFT_RATE
            matchesQuota(body) -> ErrorKind.QUOTA
            matchesSessionDead(body) -> ErrorKind.SESSION_DEAD
            status in 400..499 -> ErrorKind.CLIENT
            else -> ErrorKind.CLIENT
        }
        return UpstreamError(kind, message.ifEmpty { "上游 HTTP $status" })
    }

    /** 取响应体里的业务码；取不到/非数字返回 null。 */
    private fun businessCode(body: String): Long? =
        runCatching { JsonParser.parseString(body).asJsonObject.get("code")?.asLong }.getOrNull()

    /** 限流文案兜底（业务码缺失时用）。 */
    private fun matchesRateLimit(body: String): Boolean {
        val lower = body.lowercase()
        return RATE_LIMIT_MARKERS.any { lower.contains(it) }
    }

    override fun creditInfo(account: ProviderAccount): CreditInfo? {
        val credential = parse(account) ?: return null
        return try {
            val (status, text) = postJson(
                "${billingBase(credential)}$PATH_USER_RESOURCE",
                credential,
                userResourceBody(),
                billingHeaders(credential),
            )
            if (status !in 200..299) {
                // 401/403 是登录态掉了（上游返回 openresty 的 HTML 401 页）：
                // 直接给用户一句「掉线了，请重新登录」，不要甩一整页 HTML 报错。
                if (status == 401 || status == 403) {
                    return CreditInfo(0, known = false, detail = "登录已掉线，请重新登录授权")
                }
                return CreditInfo(
                    0,
                    known = false,
                    detail = failure("额度接口", endpoint(credential), "${billingBase(credential)}$PATH_USER_RESOURCE", status, text),
                )
            }
            val data = envelopeData(text) ?: return CreditInfo(0, known = false, detail = "响应缺少 data")
            val accounts = data.objOrNull("Response")?.objOrNull("Data")?.arrayOrNull("Accounts")
                ?: return CreditInfo(0, known = false, detail = "响应缺少 Response.Data.Accounts")
            var remain = 0L
            var fieldSeen = false
            accounts.forEach { element ->
                val item = runCatching { element.asJsonObject }.getOrNull() ?: return@forEach
                // 字段缺失（结构改口径）不能当成「额度就是 0」：三个键全缺时视为解析不了，报 known=false
                val size = item.longOrNull("CycleCapacitySize")
                val cycleRemain = item.longOrNull("CycleCapacityRemain")
                val capacityRemain = item.longOrNull("CapacityRemain")
                if (size == null && cycleRemain == null && capacityRemain == null) return@forEach
                fieldSeen = true
                val value = if ((size ?: 0L) > 0 || (cycleRemain ?: 0L) > 0) {
                    cycleRemain ?: 0L
                } else {
                    capacityRemain ?: 0L
                }
                if (value > 0) remain += value
            }
            if (!fieldSeen) return CreditInfo(0, known = false, detail = "响应里没有可识别的额度字段")
            CreditInfo(remain, known = true, detail = "周期剩余 $remain")
        } catch (e: Exception) {
            CreditInfo(0, known = false, detail = e.message ?: "查询额度失败")
        }
    }

    override fun performAction(
        account: ProviderAccount,
        action: String,
        payload: JsonObject,
    ): ProviderActionResult {
        // 国际版（workbuddy.ai）没有签到制度与成长中心，这两个操作只对国内版有意义
        val credential = parse(account)
        if (credential != null && regionOf(credential) == REGION_GLOBAL) {
            return when (action) {
                ACTION_CHECKIN, ACTION_TASKS ->
                    ProviderActionResult.failure("国际版没有签到与成长中心")
                else -> ProviderActionResult.unsupported(action)
            }
        }
        // 企业账号没有个人成长体系：签到/成长/连签类调用上游必失败
        // （`400 code 10001` 或 `403 growth system is only available for personal users`），
        // 直接短路不发请求；企业额度走 billing 的 get-enterprise-user-usage。
        if (credential != null && credential.enterpriseId.isNotEmpty()) {
            return when (action) {
                ACTION_CHECKIN, ACTION_TASKS ->
                    ProviderActionResult.failure("企业账号没有个人成长体系（签到/任务仅个人账号可用）")
                else -> ProviderActionResult.unsupported(action)
            }
        }
        return when (action) {
            ACTION_CHECKIN -> {
                val result = checkin(account)
                // ★ 签到之外顺带点亮「今日活跃」。
                //
                //   活跃地图（连登日历）的判据是 `POST /v2/report` 的 chat_request_send，
                //   签到接口本身不产生该事件；不补这一步连登日历会是空的。
                //
                //   ★★★ 但**绝不能让它影响签到的成败判定**（2026-12-09 修复）。
                //   1.1.1/1.1.2 里这里做过两件多余的事，把签到弄坏了：
                //     1) 用 todayCellLit() 回读活跃格，格子没亮就 `return failure(...)`
                //        —— 签到接口明明成功了，却被改判成失败，日锁不写、记录记成失败；
                //     2) 活跃格判据本身依赖 heatmap 接口，那个接口一抖就误判。
                //   现在：签到成功与否**只看 checkin() 的返回值**；活跃上报纯属附加动作，
                //   失败只记日志，绝不改变 result。
                if (result.ok && credential != null) {
                    val extra = ArrayList<String>()
                    val streak = runCatching { activeReport(credential, extra) }.getOrNull()
                    if (extra.isNotEmpty()) {
                        return result.copy(
                            message = result.message + "；" + extra.joinToString("；"),
                            streak = streak?.toInt() ?: result.streak,
                        )
                    }
                }
                result
            }
            ACTION_TASKS -> growth(account)
            else -> ProviderActionResult.unsupported(action)
        }
    }

    /**
     * 成长中心一键领取（WorkBuddy 的「任务」就在这里）。
     *
     * 顺序按官方客户端的行为链：
     *   签到日历 → 新手礼包 / 补偿 → 领养 Buddy → 连登档位兑奖 → 抽奖
     *   → 领旅行礼物 / 派 Buddy 出发 → 领任务 → 开盲盒 → 开学季
     *
     * 各步单独容错：某一步的业务拒绝（活动未开、无配额、条件未达）不该让其它步失败。
     */
    private fun growth(account: ProviderAccount): ProviderActionResult {
        val credential = parse(account) ?: return ProviderActionResult.failure("凭证无法解析")
        val base = "${apiBase(credential)}$PATH_GROWTH"
        val headers = billingHeaders(credential)
        val parts = ArrayList<String>()

        // ★★ 第一步必须是「活跃上报点亮连登」。
        //
        //   活跃地图（11月活跃地图 / 连登日历）的判据是 `POST /v2/report` 上的单条
        //   `chat_request_send` + userId 必填——**不是**任务中心的事件链。缺了这一步，
        //   后面补签/兑奖全都没东西可补、没档位可兑，连登永远断在 1 天。
        //   顺序也不能挪：先点亮当天格子，再补签才有「昨天→今天」的连续。
        val reported = activeReport(credential, parts)

        // 任务中心的「完成类」事件链（桌面指纹 6 事件），点亮任务而非活跃格。
        runAutoTasks(credential, parts)

        claimGiftAndCompensation(credential, base, headers, parts)
        // 刚发满活跃上报 → chat_5 门槛可能刚好达成，豁免当日领养防抖
        adoptBuddy(credential, base, headers, parts, force = reported != null)
        // 先补签再兑奖：连登天数上去了，高档次兑换才够格
        makeupStreak(credential, parts)
        redeemStreak(credential, base, headers, parts)
        drawLottery(credential, base, headers, parts)
        claimTravel(credential, base, headers, parts)
        claimTasks(credential, base, headers, parts) {
            adoptBuddy(credential, base, headers, parts)
        }
        openBlindBox(credential, base, headers, parts)
        claimSchoolSeason(credential, base, headers, parts)

        return ProviderActionResult.success(
            if (parts.isEmpty()) "没有可完成或可领取的任务" else parts.joinToString("；"),
        )
    }

    /**
     * 活跃上报：点亮当日活跃格（连登日历）+ 累加 chat_5 对话进度。
     *
     * 移植自反代 `internal/scheduler/growth.go` 的 `stepReports` + `stepStreakCheck`：
     *  1. 发 [REPORTS_PER_DAY] 条 `chat_request_send`（同会话、独立 requestId、间隔 1.5s）
     *  2. 回读 `streak.days` 做自检——上报**回 200 不代表计入**，上游会静默丢弃
     *  3. days==0 明说"疑似静默丢弃"，别让用户以为成功了
     *
     * 日锁：同一天只跑一轮。成长链可能被多次触发（定时 + 手动 + 启动补跑），
     * 不锁的话每轮都发 10 条事件，半小时内就上百条，风控必中。
     */
    private fun activeReport(credential: Credential, parts: MutableList<String>): Long? {
        val uid = credential.uid
        val today = shanghaiDateKey(nowMillis())
        if (activeReportedOn[uid] == today) {
            parts.add("活跃上报今日已完成")
            return null
        }
        return runCatching {
            val base = apiBase(credential)
            val headers = billingHeaders(credential)
            val reporter = CodeBuddyActiveReport(
                uid = uid,
                nickname = credential.nickname,
                post = { path, body -> postJson("$base$path", credential, body, headers) },
                now = nowMillis,
            )
            val result = reporter.report(REPORTS_PER_DAY)
            parts.add(result.describe())
            if (!result.full) {
                // 没发满就不回读：进度必然没到，回读只会白打一次接口
                hooks.onLog("CodeBuddy 活跃上报未完成：${result.describe()}")
                return@runCatching null
            }
            // 占位放在发满之后：中途失败允许下一次触发重试（幂等，服务端去重）
            activeReportedOn[uid] = today

            // 自检：回读连登天数。回 200 但 days 不涨 = 上游静默丢弃，必须告诉用户。
            val (ss, sb) = getJson("$base$PATH_GROWTH/streak", headers)
            if (ss !in 200..299) return@runCatching null
            val streak = jsonOf(sb)?.let { dataOrRoot(it) }
                ?.objOrNull("streak")?.longOrNull("days") ?: return@runCatching null
            parts.add("连登 $streak 天")
            if (streak == 0L) {
                parts.add("⚠ 上报成功但连登仍为 0，疑似被上游静默丢弃")
                hooks.onLog("CodeBuddy 活跃上报回 200 但 streak.days=0（静默丢弃）")
            }
            streak
        }.getOrElse { e ->
            parts.add("活跃上报失败：" + (e.message ?: e.javaClass.simpleName))
            null
        }
    }


    /** 活跃上报的日锁：key = uid，value = 已上报的上海日期。 */
    private val activeReportedOn = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** 上海时区日期键（上游按 CST 切自然日，用本地时区会跨日误判）。 */
    private fun shanghaiDateKey(millis: Long): String {
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
        return fmt.format(java.util.Date(millis))
    }

    /**
     * 跑「完成类」任务：对话上报、应用事件、模型体验等。
     *
     * 判据来自 `linguo2625469/workbuddy2api-panel` 的实测结论——这些任务
     * 本质是**事件上报**，不是真的要在客户端点一遍。整体失败不影响后续领取链。
     */
    private fun runAutoTasks(credential: Credential, parts: MutableList<String>) {
        runCatching {
            val bill = apiBase(credential)
            // 三种客户端形态各有各的域与头：
            //   cli     → chatBase + BillingHeaders（对话上报、领养）
            //   desktop → chatBase + 桌面指纹头（需电脑端类任务）
            //   web     → webBase + web 头（成长中心领奖 / 页面事件）
            fun doPost(path: String, body: String, mode: String): Pair<Int, String> = when (mode) {
                "desktop" -> postJson("$bill$path", credential, body, desktopHeaders(credential, bill))
                "web" -> postJson("${webBase(credential)}$path", credential, body, webHeaders(credential))
                // mp = 小程序形态：小程序链式任务（Sequential_Tasks_*）只认这个域和这套指纹
                "mp" -> postJson("$CBDOMAIN$path", credential, body, mpHeaders(credential))
                // abs = 传入的就是完整 URL（技能分享渠道这类跨域接口），头用桌面族
                "abs" -> postJson(path, credential, body, desktopHeaders(credential, bill))
                else -> postJson("$bill$path", credential, body, billingHeaders(credential))
            }

            val list = fetchTasks(credential) ?: return@runCatching
            if (list.isEmpty()) return@runCatching

            val runner = CodeBuddyAutoTask(
                chatBaseUrl = bill,
                webBaseUrl = webBase(credential),
                accessToken = credential.accessToken,
                uid = credential.uid.ifEmpty { "unknown" },
                nickname = credential.nickname.ifEmpty { "user" },
                post = ::doPost,
                reload = { fetchTasks(credential) ?: emptyList() },
                chatOnce = { prompt ->
                    runCatching {
                        webChatWithId(credential, bill, desktopHeaders(credential, bill), prompt, "deepseek-v4-flash")
                    }.getOrDefault("" to "")
                },
            )
            val outcomes = runner.runAll(list)
            val done = outcomes.filter { it.ok && !it.detail.contains("跳过") }
            val failed = outcomes.filter { !it.ok }
            if (done.isNotEmpty()) {
                parts.add("自动完成 " + done.size + " 项（" + done.joinToString("、") { it.title } + "）")
            }
            if (failed.isNotEmpty()) {
                parts.add("未完成 " + failed.joinToString("、") { it.title + ":" + it.detail.take(40) })
            }
        }
    }

    /**
     * 桌面客户端指纹头。
     *
     * 上游对 `需电脑端` 类任务的判据不是独立端点，而是**同一 /v2/report 上的客户端指纹**：
     * 带这套头 + 桌面事件字段才计入，否则照样回 200 但静默丢弃
     * （原项目抓包实测：WorkBuddy Desktop 5.5.6）。
     */
    private fun desktopHeaders(credential: Credential, base: String): Map<String, String> = buildMap {
        put("Authorization", "Bearer " + credential.accessToken)
        put("Accept", "application/json, text/plain, */*")
        put("Content-Type", "application/json;charset=UTF-8")
        put("User-Agent", "WorkBuddy/5.5.6 WorkBuddy/5.5.6 CLI/2.137.1")
        put("X-Domain", base)
        put("X-Product", "SaaS")
        credential.uid.takeIf { it.isNotEmpty() }?.let { put("X-User-Id", it) }
    }

    /** 直接取任务数组（内部用，失败返回 null）。 */
    private fun fetchTasks(credential: Credential): List<dev.aigw.core.provider.ProviderTask>? = runCatching {
        val (status, body) = getJson(
            "${apiBase(credential)}$PATH_GROWTH/tasks",
            billingHeaders(credential),
        )
        if (status !in 200..299) return@runCatching null
        val root = com.google.gson.JsonParser.parseString(body).asJsonObject
        val data = root.getAsJsonObject("data") ?: root
        val arr = data.getAsJsonArray("tasks") ?: return@runCatching null
        arr.mapNotNull { el ->
            val o = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val code = o.get("task_code")?.takeIf { it.isJsonPrimitive }?.asString
                ?: o.get("code")?.takeIf { it.isJsonPrimitive }?.asString ?: return@mapNotNull null
            // ★ 进度在 progress 对象里（{current,target}），不是顶层数字；
            //   领取态也不是 claimed 布尔，而是 accept_status == "claimed"。
            //   之前三个字段全读错 → 自动任务永远看到 0/0，判定「进度未变化」。
            var cur = o.get("current")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
            var tgt = o.get("target")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
            o.objOrNull("progress")?.let { pr ->
                val pc = pr.get("current")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
                val pt = pr.get("target")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
                if (pt > 0 || pc > 0) { cur = pc; tgt = pt }
            }
            val acc = o.get("accept_status")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
            dev.aigw.core.provider.ProviderTask(
                code = code,
                title = o.get("title")?.takeIf { it.isJsonPrimitive }?.asString ?: code,
                current = cur,
                target = tgt,
                status = acc,
                claimed = acc == "claimed",
            )
        }
    }.getOrNull()

    /** 新手礼包与补偿：两个独立的一次性领取，各自容错。 */
    private fun claimGiftAndCompensation(
        credential: Credential,
        base: String,
        headers: Map<String, String>,
        parts: MutableList<String>,
    ) {
        val billingRoot = apiBase(credential)
        for ((path, label) in listOf(
            "/billing/meter/claim-gift" to "新手礼包",
            "/billing/meter/claim-compensation" to "补偿",
        )) {
            runCatching {
                val (status, body) = postJson("${billingRoot}$path", credential, "{}", headers)
                if (status !in 200..299) return@runCatching
                val credit = jsonOf(body)?.firstNumber("credit", "reward_credit", "amount")
                if (credit != null) parts.add("$label +$credit")
            }
        }
    }

    /**
     * 领养 Buddy：先报「完成任务」，再同意协议，最后触发领养。
     *
     * 三步有先后依赖，任一步失败就停（上游会以 `first_buddy task not completed yet` 拒绝）。
     * 注意路径**没有 /v2 前缀**（与其它成长接口不同）。
     */
    private fun adoptBuddy(
        credential: Credential,
        base: String,
        headers: Map<String, String>,
        parts: MutableList<String>,
        force: Boolean = false,
    ): Boolean {
        var ok = false
        val root = apiBase(credential)
        val uid = credential.uid
        // 日防抖：门槛（chat_5）未达时，当天不再反复重试。
        // 反代 `stepAdopt` 同款语义——每次 growth 都回 403 只会白白拉高请求频率。
        // force=true 用于「本轮刚发满活跃上报」这种确知门槛已变的场景。
        val today = shanghaiDateKey(nowMillis())
        if (!force && adoptTriedOn[uid] == today) {
            return false
        }
        runCatching {
            val (infoStatus, infoBody) = getJson("$root$PATH_GROWTH/buddy/info", headers)
            if (infoStatus !in 200..299) return@runCatching
            val adopted = jsonOf(infoBody)?.let { obj ->
                val buddy = obj.objOrNull("buddy") ?: obj.objOrNull("data")?.objOrNull("buddy")
                buddy != null && buddy.entrySet().isNotEmpty()
            } ?: false
            if (adopted) { ok = true; return@runCatching }

            val agree = "${apiBase(credential)}/activity/growth/buddy/agreement"
            runCatching { postJson(agree, credential, """{"agree":true}""", headers) }
            val first = "${apiBase(credential)}/activity/growth/buddy/first"
            val (status, body) = postJson(first, credential, "{}", headers)
            if (status in 200..299) {
                val credit = jsonOf(body)?.firstNumber("credit", "reward_credit")
                parts.add(if (credit != null) "领养 Buddy +$credit" else "领养 Buddy")
                ok = true
            } else if (body.contains("task not completed") || body.contains("10001")) {
                // 门槛未达（chat_5 没满）：当天不再重试，等下一轮活跃上报补足
                adoptTriedOn[uid] = today
                parts.add("领养待解锁（对话次数未达）")
            }
        }
        return ok
    }

    /** 领养日防抖：key = uid，value = 已尝试的上海日期。 */
    private val adoptTriedOn = java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * 连登档位兑奖：查连登状态，对**已达标但未领取**的档位调 redeem。
     *
     * 档位固定 `7d` / `14d` / `28d`；每次请求要带一个全新的小写 UUIDv4 作为幂等键。
     */
    /**
     * 补签：用补签卡把本月的漏签补上，保住连登天数。
     *
     * 连登档位是 7d / 14d / 28d，漏一天就从当前天数重新算，
     * 所以补签的价值在「断签前保住进度」而不是直接给积分。
     *
     * 判定（对齐参考实现，口径全部来自服务端，不做本地推断）：
     *   1. `/activity/growth/streak` 拿 make_up_cards.balance 与 makeup_dates（已补过的）
     *   2. `/activity/growth/heatmap` 拿本月每日 score；score==0 且早于今天 = 漏签
     *   3. 补签卡 > 0 才提交，上限 1 张/轮（多发会被上游判异常）
     *   4. `POST /activity/growth/makeup-cards/use {target_date}`，成功后再回读 streak
     */
    private fun makeupStreak(credential: Credential, parts: MutableList<String>) {
        runCatching {
            val root = apiBase(credential)
            val headers = billingHeaders(credential)

            val (ss, sb) = getJson("$root/activity/growth/streak", headers)
            if (ss !in 200..299) return@runCatching
            val sObj = jsonOf(sb)?.let { dataOrRoot(it) } ?: return@runCatching

            val cards = sObj.objOrNull("makeup_cards")
            val balance = cards?.longOrNull("balance")
                ?: sObj.longOrNull("makeup_card_count") ?: 0L
            if (balance <= 0L) return@runCatching

            // 已补过的日期：不重复提交
            val done = HashSet<String>()
            sObj.objOrNull("streak")?.getAsJsonArray("makeup_dates")?.forEach {
                runCatching { done.add(it.asString) }
            }

            val (hs, hb) = getJson("$root/activity/growth/heatmap", headers)
            if (hs !in 200..299) return@runCatching
            val hObj = jsonOf(hb)?.let { dataOrRoot(it) } ?: return@runCatching

            // 今天（服务端给，没有就用本地日期）
            val todayStr = (hObj.objOrNull("today")?.str("date").orEmpty())
                .ifEmpty { hObj.str("today") }
                .ifEmpty { java.time.LocalDate.now().toString() }
            val today = runCatching { java.time.LocalDate.parse(todayStr) }.getOrNull()
                ?: return@runCatching

            // 可补范围：本月 1 号 ~ 昨天
            val monthStart = today.withDayOfMonth(1)
            val yesterday = today.minusDays(1)
            val cells = hObj.getAsJsonArray("cells") ?: return@runCatching
            val missing = ArrayList<String>()
            for (el in cells) {
                val o = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val ds = o.str("date")
                if (ds.isEmpty()) continue
                val day = runCatching { java.time.LocalDate.parse(ds) }.getOrNull() ?: continue
                if (day < monthStart || !day.isBefore(today)) continue
                val score = o.longOrNull("score") ?: 0L
                if (score == 0L && ds !in done) missing.add(ds)
            }
            if (missing.isEmpty()) return@runCatching

            // ★ 排序口径：昨天优先，其余由近及远。
            //
            //   连登是按「连续」算的，缺的那天只要在昨天，今天一签就是一串；
            //   但如果昨天已经补上、前天还缺，链条仍然断着——所以补签要贪心地把
            //   「今天往前连续的一段空洞」全填掉，而不是只补一张就收工。
            //   反代那边每天只补昨天一张（它的 cron 每天跑），我们可能一天才跑一轮，
            //   所以这里按余额尽量多补，但单轮仍设上限（同作者备注：多发会被判异常）。
            val yStr = yesterday.toString()
            missing.sortWith(compareByDescending<String> { it == yStr }.thenByDescending { it })

            val useCount = minOf(balance, MAX_MAKEUP_PER_ROUND.toLong(), missing.size.toLong()).toInt()
            var repaired = 0
            for (date in missing.take(useCount)) {
                val (rs, _) = postJson(
                    "$root/activity/growth/makeup-cards/use",
                    credential,
                    """{"target_date":"$date"}""",
                    headers,
                )
                if (rs in 200..299) repaired++ else break
            }
            if (repaired > 0) {
                val (ns, nb) = getJson("$root/activity/growth/streak", headers)
                val days = if (ns in 200..299) {
                    jsonOf(nb)?.let { dataOrRoot(it) }?.objOrNull("streak")?.longOrNull("days")
                } else null
                parts.add(
                    if (days != null) "补签 $repaired 天（连签 $days 天）" else "补签 $repaired 天",
                )
            }
        }
    }

    private fun redeemStreak(
        credential: Credential,
        base: String,
        headers: Map<String, String>,
        parts: MutableList<String>,
    ) {
        runCatching {
            val root = apiBase(credential)
            val (status, body) = getJson("$root/activity/growth/streak", headers)
            if (status !in 200..299) return@runCatching
            val obj = jsonOf(body) ?: return@runCatching
            val entitle = obj.objOrNull("redemption_status") ?: obj.objOrNull("data")?.objOrNull("redemption_status")
            for (tier in listOf("7d", "14d", "28d")) {
                val state = entitle?.str("tier_${tier}_status").orEmpty().lowercase()
                // 已领过 / 未达标都跳过；只处理明确可领的
                if (state.isEmpty() || state == "claimed" || state == "redeemed" || state == "false") continue
                if (state != "true" && state != "available" && state != "claimable") continue
                val (rs, _) = postJson("$root/activity/growth/redeem", credential, """{"tier":"$tier","client_token":"${uuid4()}"}""", headers)
                if (rs in 200..299) parts.add("连登 $tier 兑奖")
            }
        }
    }

    /** 抽奖：先查次数，有剩余就抽（每次全新 client_token）。 */
    private fun drawLottery(
        credential: Credential,
        base: String,
        headers: Map<String, String>,
        parts: MutableList<String>,
    ) {
        runCatching {
            val root = apiBase(credential)
            val (status, body) = getJson("$root/activity/growth/lottery/summary", headers)
            if (status !in 200..299) return@runCatching
            val chances = jsonOf(body)?.firstNumber("chances", "chance", "count") ?: return@runCatching
            if (chances <= 0) return@runCatching
            val draws = minOf(chances.toInt(), MAX_LOTTERY_DRAWS)
            repeat(draws) {
                val (rs, rb) = postJson(
                    "$root/activity/growth/lottery/draw",
                    credential,
                    """{"client_token":"${uuid4()}"}""",
                    headers,
                )
                if (rs in 200..299) {
                    val prize = jsonOf(rb)?.firstString("prize_code").orEmpty()
                    parts.add(if (prize.isEmpty()) "抽奖" else "抽奖 $prize")
                }
            }
        }
    }

    /** 开学季：活动在期时领任务奖、再用获得的机会抽转盘。 */
    private fun claimSchoolSeason(
        credential: Credential,
        base: String,
        headers: Map<String, String>,
        parts: MutableList<String>,
    ) {
        runCatching {
            val root = apiBase(credential)
            val (status, body) = getJson("$root/portal/activity/school/tasks", headers)
            if (status !in 200..299) return@runCatching
            val obj = jsonOf(body) ?: return@runCatching
            val payload = obj.objOrNull("data") ?: obj
            if (payload.get("in_period")?.asBoolean != true) return@runCatching
            payload.arrayOrNull("tasks")?.forEach { element ->
                val task = runCatching { element.asJsonObject }.getOrNull() ?: return@forEach
                val code = task.firstString("task_code")
                if (code.isEmpty()) return@forEach
                val done = task.objOrNull("progress")?.let { p ->
                    val cur = p.firstNumber("current", "progress") ?: 0.0
                    val target = p.firstNumber("target", "target_count") ?: 1.0
                    cur >= target && target > 0
                } ?: false
                val st = task.firstString("status").lowercase()
                if (!done || st == "claimed" || st == "received") return@forEach
                val (rs, _) = postJson("$root/portal/activity/school/tasks/$code/claim", credential, "{}", headers)
                if (rs in 200..299) parts.add("开学季任务 $code")
            }
            // 有抽奖机会就转一次
            val (cs, cb) = getJson("$root/portal/activity/school/config", headers)
            if (cs in 200..299) {
                val balance = jsonOf(cb)?.let { o ->
                    (o.objOrNull("chance") ?: o.objOrNull("data")?.objOrNull("chance"))?.let {
                        it.firstNumber("balance", "count")
                    }
                } ?: 0.0
                if (balance > 0) {
                    val (ws, wb) = postJson(
                        "$root/portal/activity/school/wheel/draw",
                        credential,
                        """{"draw_uuid":"${uuid4()}"}""",
                        headers,
                    )
                    if (ws in 200..299) {
                        val prize = jsonOf(wb)?.firstString("prize_code").orEmpty()
                        parts.add(if (prize.isEmpty()) "开学季转盘" else "开学季转盘 $prize")
                    }
                }
            }
        }
    }

    /** 旅行：已到达先领礼物，空闲则派 Buddy 出发。 */
    private fun claimTravel(
        credential: Credential,
        base: String,
        headers: Map<String, String>,
        parts: MutableList<String>,
    ) {
        runCatching {
            val (status, body) = getJson("$base/buddy/travel/status", headers)
            if (status !in 200..299) return@runCatching
            val obj = jsonOf(body) ?: return@runCatching
            val state = obj.firstString("state")
            val dailyLimit = obj.get("daily_limit_reached")?.asBoolean ?: false
            when {
                state == "arrived" -> {
                    val recordId = obj.firstString("record_id")
                    if (recordId.isEmpty()) return@runCatching
                    val payload = JsonObject().apply { addProperty("record_id", recordId) }.toString()
                    val (code, text) = postJson("$base/buddy/travel/claim", credential, payload, headers)
                    if (code in 200..299) {
                        val credit = jsonOf(text)?.firstLong("reward_credit") ?: 0L
                        parts.add(if (credit > 0) "旅行礼物 +$credit" else "已领旅行礼物")
                    }
                }
                state == "idle" && !dailyLimit -> {
                    val (cfgCode, cfgBody) = getJson("$base/buddy/travel/config", headers)
                    if (cfgCode !in 200..299) return@runCatching
                    val location = jsonOf(cfgBody)?.arrayOrNull("locations")?.firstOrNull()
                        ?.let { runCatching { it.asJsonObject }.getOrNull() } ?: return@runCatching
                    val locationId = location.firstString("id")
                    if (locationId.isEmpty()) return@runCatching
                    val payload = JsonObject().apply { addProperty("location_id", locationId) }.toString()
                    val (code, text) = postJson("$base/buddy/travel/depart", credential, payload, headers)
                    if (code in 200..299) {
                        val name = jsonOf(text)?.objOrNull("location")?.firstString("name").orEmpty()
                        parts.add(if (name.isEmpty()) "已派 Buddy 出发" else "派 Buddy 去$name")
                    }
                }
            }
        }
    }
    /**
     * 任务：未领取的先接单（进度从接单那刻才开始计），已接单且达标的领奖。
     *
     * 三个关键点（照上游 WorkBuddy-Daily 的实现）：
     * 1. **批量 accept**：单条逐次调用慢且容易被限流；
     * 2. **前置补救**：accept 回执若是 `prerequisite not met: <code>`
     *    （典型是 first_buddy——账号还没有 Buddy 实例时，服务端拒绝其余任务登记），
     *    先补跑前置任务，再整批重试一次；
     * 3. **回读验证**：上游存在「200 + status=accepted 但没落账」的形态，
     *    所以接受完要重新读一遍任务列表，仍未登记的逐个重试。
     */
    private fun claimTasks(
        credential: Credential,
        base: String,
        headers: Map<String, String>,
        parts: MutableList<String>,
        ensureFirstBuddy: (() -> Boolean)? = null,
    ) {
        runCatching {
            val tasks = readTasks(base, headers) ?: return@runCatching

            // ---- 1. 收集待登记的任务 ----
            val todo = ArrayList<String>()
            for (element in tasks) {
                val task = runCatching { element.asJsonObject }.getOrNull() ?: continue
                if (task.get("locked")?.asBoolean == true) continue
                val acceptStatus = task.firstString("accept_status")
                if (acceptStatus == "claimed") continue
                val progress = task.objOrNull("progress")
                val target = progress?.firstLong("target")?.takeIf { it > 0 } ?: 1L
                val current = progress?.firstLong("current") ?: 0L
                // 已接单但没做完：等用户完成，别重复提交
                if (current < target && acceptStatus.isNotEmpty()) continue
                val code = task.firstString("task_code")
                if (code.isNotEmpty() && acceptStatus != "accepted") todo.add(code)
            }
            if (todo.isEmpty()) return@runCatching

            // ---- 2. 批量 accept ----
            val payload = JsonObject().apply {
                add("task_codes", com.google.gson.JsonArray().apply { todo.forEach { add(it) } })
            }.toString()
            val (code, text) = postJson("$base/tasks/accept", credential, payload, headers)
            if (code !in 200..299) return@runCatching

            // ---- 3. 解析逐项结果，收集前置缺失 ----
            val preconditionMiss = HashMap<String, MutableList<String>>()
            val results = jsonOf(text)?.objOrNull("data")?.arrayOrNull("results")
            results?.forEach { el ->
                val row = runCatching { el.asJsonObject }.getOrNull() ?: return@forEach
                val st = row.firstString("status")
                if (st == "accepted") return@forEach
                val msg = row.firstString("message")
                val idx = msg.indexOf("prerequisite not met:")
                if (idx >= 0) {
                    val pre = msg.substring(idx + "prerequisite not met:".length)
                        .trim().substringBefore(' ').trim('(', ')', '[', ']')
                    if (pre.isNotEmpty()) {
                        preconditionMiss.getOrPut(pre) { ArrayList() }
                            .add(row.firstString("task_code"))
                    }
                }
            }

            // ---- 4. 前置补救：只认得 first_buddy，其它前置暂无法自动完成 ----
            for ((pre, blocked) in preconditionMiss) {
                if (pre == "first_buddy" && ensureFirstBuddy != null && ensureFirstBuddy()) {
                    parts.add("补领 Buddy 后重试 ${blocked.size} 项")
                    // 整批重试一次
                    postJson("$base/tasks/accept", credential, payload, headers)
                } else {
                    parts.add("${blocked.size} 项待前置「$pre」未满足")
                }
            }

            // ---- 5. 回读验证 + 逐个重试未落账的 ----
            val after = readTasks(base, headers) ?: return@runCatching
            val pending = ArrayList<String>()
            val claimable = ArrayList<String>()
            for (element in after) {
                val task = runCatching { element.asJsonObject }.getOrNull() ?: continue
                val taskCode = task.firstString("task_code")
                if (taskCode !in todo) continue
                val st = task.firstString("accept_status")
                if (st != "accepted" && st != "claimed") {
                    pending.add(taskCode)
                    continue
                }
                // 已接单且进度达标、但还没领奖的：奖励不在 accept 响应里，要单独 claim
                val progress = task.objOrNull("progress")
                val target = progress?.firstLong("target")?.takeIf { it > 0 } ?: 1L
                val current = progress?.firstLong("current") ?: 0L
                if (st != "claimed" && current >= target) claimable.add(taskCode)
            }
            for (taskCode in pending) {
                val one = JsonObject().apply { addProperty("task_code", taskCode) }.toString()
                runCatching { postJson("$base/tasks/accept", credential, one, headers) }
            }

            // ---- 5b. 领奖：官方客户端上「领取奖励」那一步，与接单是两条链路 ----
            var claimedCredit = 0L
            for (taskCode in claimable) {
                runCatching {
                    // 注意路径：/tasks/{code}/claim（不带 /v2 前缀，响应里是 data.credit）
                    val url = "${apiBase(credential)}$PATH_GROWTH/tasks/$taskCode/claim"
                    val (status, body) = postJson(url, credential, "{}", headers)
                    if (status !in 200..299) return@runCatching
                    val envelope = jsonOf(body)
                    // 200 + 非 0 业务码（典型 task not completed）算失败，不能当领到
                    if (envelope?.get("code")?.asLong?.let { it != 0L } == true) return@runCatching
                    val credit = envelope?.let { dataOrRoot(it) }?.firstLong("credit") ?: 0L
                    if (credit > 0) claimedCredit += credit
                }
            }
            if (claimedCredit > 0) parts.add("领奖 +$claimedCredit 积分")

            // ---- 6. 汇总 ----
            val accepted = todo.size - pending.size
            if (accepted > 0) parts.add("登记 $accepted 项任务")
            if (pending.isNotEmpty()) parts.add("${pending.size} 项未落账")
        }
    }

    /**
     * 真实网页对话：建会话 → 流式对话 → 释放会话。
     *
     * 为什么必须真跑一遍：上游会校验 `conversationId` 是否存在、服务端消息 id 是否为
     * 真实形态。只发事件上报不带真实会话，任务进度不会增长（实测）。
     *
     * @return 回复正文；失败返回空串（调用方按未完成处理）。
     */
    /** 真跑一次网页对话，返回 (conversationId, 回复正文)。 */
    private fun webChatWithId(
        credential: Credential,
        base: String,
        headers: Map<String, String>,
        prompt: String,
        model: String,
    ): Pair<String, String> {
        val convId = createWebConversation(base, headers) ?: return "" to ""
        return try {
            val payload = JsonObject().apply {
                add("messages", com.google.gson.JsonArray().apply {
                    add(JsonObject().apply {
                        addProperty("role", "user")
                        addProperty("content", prompt)
                    })
                })
                addProperty("model", model)
                addProperty("stream", true)
                addProperty("conversationId", convId)
            }.toString()

            val conn = java.net.URL("$base/console/chat/completions").openConnection() as HttpURLConnection
            var text = ""
            try {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.connectTimeout = 15_000
                conn.readTimeout = 90_000
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("Accept", "text/event-stream")
                headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
                conn.outputStream.use { it.write(payload.toByteArray()) }

                if (conn.responseCode !in 200..299) return convId to text
                conn.inputStream.bufferedReader().use { reader ->
                    var line = reader.readLine()
                    while (line != null) {
                        if (line.startsWith("data: ")) {
                            val d = line.removePrefix("data: ").trim()
                            if (d == "[DONE]") break
                            runCatching {
                                val json = JsonParser.parseString(d).asJsonObject
                                json.getAsJsonArray("choices")?.forEach { c ->
                                    c.asJsonObject.objOrNull("delta")
                                        ?.firstString("content")
                                        ?.let { if (it.isNotEmpty()) text += it }
                                }
                            }
                        }
                        if (text.length > 2000) break
                        line = reader.readLine()
                    }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { conn.disconnect() }
            }
            convId to text
        } finally {
            // 网页会话占上游活跃名额，无论成败都要释放
            runCatching {
                postJson("$base/console/webchat/conversations/$convId/stop", credential, "{}", headers)
            }
        }
    }

    /** 建网页会话并返回 conversationId；失败返回 null。 */
    private fun createWebConversation(base: String, headers: Map<String, String>): String? {
        val body = JsonObject().apply {
            addProperty("name", "wb-" + java.util.UUID.randomUUID().toString().take(8))
        }.toString()
        val (code, text) = postJson("$base/console/webchat/conversations", null, body, headers)
        if (code !in 200..299) return null
        return jsonOf(text)?.objOrNull("data")?.firstString("conversationId")
            ?.takeIf { it.isNotEmpty() }
    }

    /** 读成长任务列表；失败返回 null（不抛异常，调用方按「没有任务」处理）。 */
    private fun readTasks(base: String, headers: Map<String, String>): com.google.gson.JsonArray? {
        val (status, body) = getJson("$base/tasks", headers)
        if (status !in 200..299) return null
        return jsonOf(body)?.arrayOrNull("tasks")
    }

    /** 盲盒：有配额才开。 */
    private fun openBlindBox(
        credential: Credential,
        base: String,
        headers: Map<String, String>,
        parts: MutableList<String>,
    ) {
        runCatching {
            val (status, body) = getJson("$base/buddy/quota", headers)
            if (status !in 200..299) return@runCatching
            val quota = jsonOf(body) ?: return@runCatching
            val remain = quota.firstLong("remaining", "quota", "count", "balance", "left")
            if (remain <= 0) return@runCatching
            val (code, text) = postJson("$base/buddy/open", credential, "{}", headers)
            if (code !in 200..299) return@runCatching
            val credit = jsonOf(text)?.firstLong("credit", "reward_credit") ?: 0L
            parts.add(if (credit > 0) "开盲盒 +$credit" else "已开盲盒")
        }
    }

    /**
     * 取响应里的 `data` 外层；没有包装时返回顶层对象。
     */
    private fun dataOrRoot(obj: JsonObject): JsonObject = obj.objOrNull("data") ?: obj

    /**
     * 成长任务明细：读 `/v2/activity/growth/tasks`，把 `tasks[]` 映射成 [ProviderTask]。
     *
     * 只读，不触发任何领取动作，供任务中心展示「哪些做了、哪些没做」。
     * 国际版（workbuddy.ai）没有成长中心，直接返回空列表。
     */
    /**
     * 批量选目标时就会把国际版与企业账号排掉，不会跑完再报错。
     */
    override fun supportsAction(account: ProviderAccount, action: String): Boolean {
        val credential = parse(account) ?: return false
        if (regionOf(credential) == REGION_GLOBAL) return false
        if (credential.enterpriseId.isNotEmpty()) return false
        return true
    }

    override fun taskList(account: ProviderAccount): ProviderTaskListView? {
        val credential = parse(account) ?: return ProviderTaskListView(emptyList(), error = "凭证无法解析")
        if (regionOf(credential) == REGION_GLOBAL) return ProviderTaskListView(emptyList())
        // 企业账号没有个人成长体系，不发请求（上游会回 403/10001）
        if (credential.enterpriseId.isNotEmpty()) return ProviderTaskListView(emptyList())
        return try {
            // ★ 双口径合并（关键）：上游按「端」分流下发任务，两套**互有交集但不是包含关系**
            //   （实测：默认口径有 Library_read / skill_share，小程序口径没有；
            //    小程序口径有 Sequential_Tasks_* / school_season，默认口径没有）。
            //   所以必须两个口径都拉、按 task_code 合并去重，否则任务中心永远只剩五六条。
            // ★ 三源任务发现（对齐参考实现）：三个接口的任务清单**互不为超集**，
            //   必须全部拉取再按 task_code 合并，否则会漏掉整整一批任务：
            //     1. 桌面   /v2/activity/growth/tasks        （基础任务）
            //     2. 小程序 /v2/activity/growth/tasks + X-Client-Platform: miniprogram
            //     3. 等级族 /activity/growth/tasks           （**没有 /v2 前缀**，first_chat 等）
            val base = apiBase(credential)
            val url = "$base$PATH_GROWTH/tasks"
            val defaultResp = getJson(url, billingHeaders(credential))
            val mpResp = getJson(url, taskListHeaders(credential))
            val levelResp = getJson("$base/activity/growth/tasks", billingHeaders(credential))
            val (status, body) = if (defaultResp.first in 200..299) defaultResp else mpResp
            if (status !in 200..299) {
                return ProviderTaskListView(
                    emptyList(),
                    error = failure("成长中心", endpoint(credential), url, status, body),
                )
            }
            val root = jsonOf(body) ?: return ProviderTaskListView(emptyList(), error = "响应不是合法 JSON")
            // ★ 该供应商大部分接口把业务字段包在 {code,msg,data} 里，个别接口直接给顶层对象。
            //   少了这一步会静默地「什么都读不到」——而且看上去像上游没有数据
            //   （成长任务中心会显示「活动未开启」、「领取」按钮点了没反应）。
            val obj = dataOrRoot(root)
            // 三态：null 表示上游没给这个字段，别当成「活动已结束」
            val inPeriod = obj.get("in_period")?.takeIf { it.isJsonPrimitive }?.asBoolean
            val array = obj.arrayOrNull("tasks")
                ?: return ProviderTaskListView(emptyList(), inPeriod = inPeriod)
            val tasks = array.mapNotNull { element -> parseTask(element) }
            // 合并小程序口径：两套互有交集，按 task_code 去重（默认口径优先，
            // 因为它的 accept_status 更准；mp 独有的任务补在后面）。
            val merged = LinkedHashMap<String, ProviderTask>()
            tasks.forEach { merged[it.code] = it }
            val mpTasks = parseTaskArray(mpResp.second)
            mpTasks.forEach { if (!merged.containsKey(it.code)) merged[it.code] = it }
            // 第三源：等级族（无 /v2）
            val levelTasks = parseTaskArray(levelResp.second)
            levelTasks.forEach { if (!merged.containsKey(it.code)) merged[it.code] = it }
            ProviderTaskListView(merged.values.toList(), inPeriod = inPeriod)
        } catch (e: Exception) {
            ProviderTaskListView(emptyList(), error = e.message ?: "拉取任务列表失败")
        }
    }

    /** WorkBuddy 的额度包明细（周期额度 / 容量包）。 */
    override fun creditPacks(account: ProviderAccount): List<QuotaPack> {
        val credential = parse(account) ?: return emptyList()
        return try {
            val (status, text) = postJson(
                "${billingBase(credential)}$PATH_USER_RESOURCE",
                credential,
                userResourceBody(),
                billingHeaders(credential),
            )
            if (status !in 200..299) return emptyList()
            val data = envelopeData(text) ?: return emptyList()
            val accounts = data.objOrNull("Response")?.objOrNull("Data")
                ?.arrayOrNull("Accounts") ?: return emptyList()
            accounts.mapNotNull { element ->
                val item = runCatching { element.asJsonObject }.getOrNull() ?: return@mapNotNull null
                val cycleSize = item.get("CycleCapacitySize")?.asLong ?: 0L
                val capacitySize = item.get("CapacitySize")?.asLong ?: 0L
                QuotaPack(
                    name = item.firstString("PackageName").ifEmpty { "额度包" },
                    group = if (cycleSize > 0) "周期额度" else "容量包",
                    limit = if (cycleSize > 0) cycleSize else capacitySize,
                    used = if (cycleSize > 0) {
                        item.get("CycleCapacityUsed")?.asLong ?: 0L
                    } else {
                        item.get("CapacityUsed")?.asLong ?: 0L
                    },
                    remain = if (cycleSize > 0) {
                        item.get("CycleCapacityRemain")?.asLong ?: 0L
                    } else {
                        item.get("CapacityRemain")?.asLong ?: 0L
                    },
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun checkin(account: ProviderAccount): ProviderActionResult {
        val credential = parse(account) ?: return ProviderActionResult.failure("凭证无法解析")
        return try {
            val (status, text) = postJson(
                "${billingBase(credential)}$PATH_CHECKIN",
                credential,
                "{}",
                billingHeaders(credential),
            )
            val code = runCatching { JsonParser.parseString(text).asJsonObject.get("code")?.asLong }.getOrNull() ?: -1L
            val message = extractMessage(text)
            // ★「今天已签到」上游用 HTTP 400 + code 10001 返回，属于正常状态，不能算失败。
            //   必须在状态码判断**之前**识别，否则今天第二次点签到就必然报错。
            //
            //   ★★ 但「已签到」有歧义：日期刚翻过、上游还没重置时，它指的是**昨天**。
            //   光看这句话无法区分。区别在于后果——如果误判成「今天已完成」，
            //   全天不会再重试，用户就得每天手动补一次（2026-11-28 的真实故障）。
            //   症状：活跃格看着是亮的（手动那次点亮），但自动签到从没成功过。
            //
            //   不过这里**不改返回语义**：签到接口本身确实没签成，属于幂等成功。
            //   真正能区分「今天到底签没签」的唯一可靠判据是回读 activeReport 里的
            //   streak.days 是否已经包含今天。这由调用方（ACTION_CHECKIN 分支）
            //   在 activeReport 里完成：只要今天没点亮，streak 就不会计入今天，
            //   调度器会按退避继续重试，直到真正签上。
            if (message.contains("已签到") || message.contains("already")) {
                return ProviderActionResult.success("今日已签到")
            }
            if (status !in 200..299) {
                return ProviderActionResult.failure(
                    failure("签到", endpoint(credential), "${billingBase(credential)}$PATH_CHECKIN", status, text),
                )
            }
            // ★★ 解析签到奖励。
            //
            //   上游 `daily-checkin` 在成功时会在响应里带回本次到账的积分
            //   （用户实测电脑端点一下就到账 100 分，说明奖励是随这个接口一起发的）。
            //   旧实现直接 `return success("签到成功")` 把整条响应丢掉了，
            //   于是：
            //     - `amount` 恒为 0，界面永远显示「+0」，看起来像没签到；
            //     - 签到记录里也看不出到底给了多少，无法核对是否到账。
            //
            //   这里只做**读取**，不改任何判定语义：签到成功与否仍由 code 决定，
            //   奖励数字只是补充信息（拿不到就是 0，不影响成功判定）。
            if (code == 0L) {
                val reward = extractCheckinReward(text)
                return ProviderActionResult.success(
                    if (reward > 0) "签到成功 +$reward 积分" else "签到成功",
                ).copy(amount = reward, kind = "claimed")
            }
            ProviderActionResult.failure(message.ifEmpty { "签到失败（code=$code）" })
        } catch (e: Exception) {
            ProviderActionResult.failure(e.message ?: "签到失败")
        }
    }

    /**
     * 从签到响应里取本次到账的积分。
     *
     * 上游的字段名在不同版本里出现过 `credit` / `reward_credit` / `amount` / `points`，
     * 且可能在 `data` 里也可能在根上；逐个试，取第一个正数。
     * 全部拿不到就返回 0——**不能因为读不到奖励数字就把签到判成失败**。
     */
    private fun extractCheckinReward(body: String): Long {
        val root = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return 0L
        val candidates = listOf(root, root.objOrNull("data") ?: root)
        for (obj in candidates) {
            for (key in REWARD_KEYS) {
                val v = obj.get(key)?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
                if (v > 0) return v
            }
            // 有些版本把奖励包在 reward / detail 子对象里
            for (wrap in listOf("reward", "detail", "result")) {
                val sub = obj.objOrNull(wrap) ?: continue
                for (key in REWARD_KEYS) {
                    val v = sub.get(key)?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
                    if (v > 0) return v
                }
            }
        }
        return 0L
    }

    // ------------------------------------------------------------------ 凭证

    private val refreshLock = Any()

    /**
     * 最近一次成功刷新的凭证，按账号 uid 记录。
     *
     * 用 uid 而不是 refresh_token 作键：上游会轮换 refresh_token，旧值随即作废，
     * 以旧值为键会查不到刚写入的缓存而重复刷新。
     */
    @Volatile
    private var lastRefreshed: Map<String, Credential> = emptyMap()

    /** 各账号最近一次刷新失败的秒级时间戳（按 uid），用于失败冷却。 */
    @Volatile
    private var lastRefreshFailedAt: Map<String, Long> = emptyMap()

    /**
     * 定期无条件刷新（保鲜任务专用，与 buddy2api 的 KeepaliveAll 同思路）：
     * 上游会滚动轮换 refresh_token，长期不用的那份会被判失效 → 只能重登。
     * 每天把每个账号强刷一次，让 refresh_token「温着」。
     *
     * 不看 expiresAt（即使 access token 还很新也刷）；与 refreshAccount 共用同一把锁，
     * 不碰失败冷却（刻意：日常刷新失败照样要对复检者如实失败，不是静默返回 null 躲开）。
     */
    /** 各账号上次保活刷新成功的秒级时间（按账号 + 区域）：每天刷一次即可。 */
    @Volatile
    private var lastKeepAliveAt: Map<String, Long> = emptyMap()

    override fun keepAliveCredential(account: ProviderAccount): ProviderAccount? {
        val credential = parse(account) ?: return null
        if (credential.refreshToken.isEmpty()) return null
        val nowSeconds = nowMillis() / 1000
        val uid = account.uid
        // 一天一次就够（不跟随引擎每小时的节奏）：flush 太勤反而像异常客户端
        val lastAt = lastKeepAliveAt[uid]
        if (lastAt != null && nowSeconds - lastAt < KEEPALIVE_INTERVAL_SECONDS) return null
        synchronized(refreshLock) {
            val again = lastKeepAliveAt[uid]
            if (again != null && nowSeconds - again < KEEPALIVE_INTERVAL_SECONDS) return null
            return try {
                val (status, text) = postJson(
                    "${apiBase(credential)}$PATH_TOKEN_REFRESH",
                    credential,
                    "{}",
                    refreshHeaders(credential),
                )
                if (status !in 200..299) {
                    refreshFailed(uid, nowSeconds, "保活 HTTP $status" + describeBody(text))
                    null
                } else {
                    val data = refreshEnvelopeData(text)
                    val parsed = data?.let { credentialOf(it) }
                    if (parsed == null || parsed.accessToken.isEmpty()) {
                        refreshFailed(uid, nowSeconds, "保活：响应里没有 accessToken" + describeBody(text))
                        null
                    } else {
                        val refreshed = credential.copy(
                            accessToken = parsed.accessToken,
                            refreshToken = parsed.refreshToken.ifEmpty { credential.refreshToken },
                            domain = parsed.domain.ifEmpty { credential.domain },
                            expiresAt = resolveRefreshedExpiry(parsed.expiresAt, parsed.accessToken, nowSeconds),
                        )
                        lastKeepAliveAt = lastKeepAliveAt + (uid to nowSeconds)
                        lastRefreshed = lastRefreshed + (uid to refreshed)
                        if (lastRefreshFailedAt.containsKey(uid)) lastRefreshFailedAt = lastRefreshFailedAt - uid
                        if (refreshFailureStreak.containsKey(uid)) refreshFailureStreak = refreshFailureStreak - uid
                        val saved = toProviderAccount(refreshed)
                        hooks.onAccountUpdated(saved)
                        saved
                    }
                }
            } catch (e: Exception) {
                refreshFailed(uid, nowSeconds, "保活异常：${e.message}")
                null
            }
        }
    }

    override fun refreshAccount(account: ProviderAccount, skewSeconds: Long): ProviderAccount? {
        val credential = parse(account) ?: return null
        val nowSeconds = nowMillis() / 1000
        if (credential.expiresAt > 0 && credential.expiresAt - nowSeconds > skewSeconds) return null
        if (credential.refreshToken.isEmpty()) return null
        val uid = account.uid
        synchronized(refreshLock) {
            // 锁内复查：并发请求跨入同一临期窗口时，复用别的线程刚刷出的凭证，绝不重复刷新。
            // 必须返回新凭证——返回 null 会让调用方拿旧 token 去请求（直接 401）。
            val cached = lastRefreshed[uid]
            if (cached != null && cached.expiresAt - nowSeconds > skewSeconds) {
                return toProviderAccount(cached)
            }
            // 失败冷却：刷新失败后短时间内不再重打，否则 token 被吊销后会按请求频率轰炸端点。
            val failedAt = lastRefreshFailedAt[uid]
            if (failedAt != null && nowSeconds - failedAt < REFRESH_COOLDOWN_SECONDS) return null
            return try {
                // ★ body 必须非 null：postJson 的 method 是「body==null 则 GET」
                //   （见 open() 默认值），传 null 会变成 GET /v2/plugin/auth/token/refresh →
                //   上游回「404 page not found」（Go 风格），刷新永远失败、账号只能重登。
                val (status, text) = postJson(
                    "${apiBase(credential)}$PATH_TOKEN_REFRESH",
                    credential,
                    "{}",
                    refreshHeaders(credential),
                )
                if (status !in 200..299) {
                    return refreshFailed(uid, nowSeconds, "HTTP $status" + describeBody(text))
                }
                val data = refreshEnvelopeData(text)
                    ?: return refreshFailed(uid, nowSeconds, "响应不是预期信封" + describeBody(text))
                // ★ 走 credentialOf 而不是逐字段 get("accessToken")：上游两个站点用过
                //   camelCase 与 snake_case 两套命名，只认 camelCase 时国际版的刷新会被
                //   误判成失败 → 冷却期内继续用旧 token → 上游 401 → 账号被硬禁用。
                val parsed = credentialOf(data)
                if (parsed.accessToken.isEmpty()) {
                    return refreshFailed(uid, nowSeconds, "响应里没有 accessToken" + describeBody(text))
                }
                val refreshed = credential.copy(
                    accessToken = parsed.accessToken,
                    refreshToken = parsed.refreshToken.ifEmpty { credential.refreshToken },
                    domain = parsed.domain.ifEmpty { credential.domain },
                    // ★ 绝不能沿用旧 expiresAt：能走到刷新就说明旧值已临期，沿用会让之后
                    //   每个请求都再刷一次，刷新频率=请求频率——正是上游风控吊销 token 的触发条件。
                    expiresAt = resolveRefreshedExpiry(parsed.expiresAt, parsed.accessToken, nowSeconds),
                )
                hooks.onVerbose("刷新凭证", "len=${text.length}")
                lastRefreshed = lastRefreshed + (uid to refreshed)
                if (lastRefreshFailedAt.containsKey(uid)) lastRefreshFailedAt = lastRefreshFailedAt - uid
                // 成功一次就把连续失败计数清零：否则「过期盾」在 streak=1..2 时会一直拦请求
                if (refreshFailureStreak.containsKey(uid)) refreshFailureStreak = refreshFailureStreak - uid
                // 通知宿主落盘（否则刷新出的新 token 只在内存，重启后回到旧 refresh_token）
                hooks.onAccountUpdated(toProviderAccount(refreshed))
                toProviderAccount(refreshed)
            } catch (_: Exception) {
                refreshFailed(uid, nowSeconds)
            }
        }
    }

    /** 记录一次刷新失败并返回 null（调用方据此沿用旧凭证/除障）。 */
    private fun refreshFailed(uid: String, nowSeconds: Long, detail: String = ""): ProviderAccount? {
        // 刷新失败从前是静默的（返回 null 而不抛异常），用户只看到「登录失效」却查不到原因；
        // 这里把状态码与响应片段写进日志，排查时能直接看出是哪一侧的问题。
        if (detail.isNotEmpty()) hooks.onLog("WorkBuddy 刷新凭证失败（$uid）：$detail")
        lastRefreshFailedAt = lastRefreshFailedAt + (uid to nowSeconds)
        refreshFailureStreak = refreshFailureStreak + (uid to ((refreshFailureStreak[uid] ?: 0) + 1))
        return null
    }

    /** 连续刷新失败次数（按账号）：用于决定还要不要护着过期凭证。 */
    private var refreshFailureStreak: Map<String, Int> = emptyMap()

    /**
     * 刷新响应的 `data`：对 `code` 比对其它端点宽容。
     *
     * 其它端点的信封只有 `code == 0` 才算成功；刷新这条不行——有站点回 200 却不带 `code`
     * （或把 token 平铺在顶层）。一律当失败会让刷新永远失败、账号被反复判成失效。
     * 带了 `code` 且非 0 仍按失败处理（那确实是业务错误）。
     */
    internal fun refreshEnvelopeData(body: String): JsonObject? {
        val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return null
        val code = obj.get("code")
        if (code != null && code.takeIf { it.isJsonPrimitive }?.asLong != 0L) return null
        obj.objOrNull("data")?.let { return it }
        val looksLikeCredential = obj.get("accessToken") != null || obj.get("access_token") != null
        return obj.takeIf { looksLikeCredential }
    }

    /**
     * 刷新后的绝对过期时间：响应里的绝对时间 → 新 token 的 JWT `exp` → 保守兜底 TTL。
     */
    internal fun resolveRefreshedExpiry(responseExpiresAt: Long, accessToken: String, nowSeconds: Long): Long =
        when {
            responseExpiresAt > nowSeconds -> responseExpiresAt
            else -> dev.aigw.core.util.jwtClaimLong(accessToken, "exp")
                ?: (nowSeconds + REFRESH_FALLBACK_TTL_SECONDS)
        }

    /**
     * 是否应该拦住「带过期凭证去打上游」。
     *
     * 条件：凭证确实已过期 + 刷新刚失败过 + 连续失败次数没超过上限。
     * 上限存在的意义：真正被吊销的会话也得能走到 401 → 禁用 → 提醒重新登录，
     * 不能被这个护盾永久堵住。
     */
    internal fun shouldShieldExpiredCredential(expiresAt: Long, streak: Int, nowSeconds: Long): Boolean {
        if (expiresAt <= 0) return false
        if (expiresAt > nowSeconds) return false
        return streak in 1..MAX_SHIELD_STREAK
    }

    /** 只取响应体前 200 字做日志，避免把整段 SSE 写进日志。 */
    private fun describeBody(text: String): String =
        if (text.isEmpty()) "" else "：" + text.take(200).replace("\n", " ")

    /**
     * 粘贴凭证 JSON 导入。
     *
     * 上游没有回调链接端点，浏览器授权错过后只能手工把凭证 JSON 贴进来。
     * 解析走与设备授权相同的 [credentialOf] → [toProviderAccount] 链路，
     * 因此导入的账号与轮询登录得到的账号结构完全一致，账号池无需区分来源。
     *
     * [credentialOf] 已经兼容 camelCase / snake_case 两套字段名并在 uid 缺失时从 JWT 兜底，
     * 这里只负责报错——非法输入必须给出可读原因（`importAccountJson` 会把 message 当错误回传）。
     */
    override fun importCredentials(raw: String): ProviderAccount? {
        val text = raw.trim()
        if (text.isEmpty()) throw IllegalStateException("凭证 JSON 不能为空")
        val obj = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            ?: throw IllegalStateException("不是合法的 JSON，请粘贴完整凭证")
        val credential = credentialOf(obj)
        if (credential.accessToken.isEmpty()) {
            throw IllegalStateException("凭证缺少 accessToken（access_token）字段")
        }
        return toProviderAccount(credential)
    }

    // ------------------------------------------------------------------ 设备授权登录

    /**
     * 授权端点的「不带鉴权」声明头。
     *
     * state / token 两个端点必须**显式声明自己不携带鉴权信息**，否则上游会把它当
     * 「缺凭据的普通请求」直接拒掉（国内版登录回来就报错的根因）。
     * 参考两套独立实现（cainiao1992/dsh-codebuddy-auth、CLIProxyAPIPlus）。
     */
    private fun noAuthHeaders(base: String): Map<String, String> = mapOf(
        "X-Requested-With" to "XMLHttpRequest",
        "X-Domain" to base,
        "X-No-Authorization" to "true",
        "X-No-User-Id" to "true",
        "X-No-Enterprise-Id" to "true",
        "X-No-Department-Info" to "true",
        "X-Product" to "SaaS",
        "X-Request-ID" to java.util.UUID.randomUUID().toString(),
    )

    override fun startDeviceAuth(region: String): DeviceAuthTicket {
        val base = endpointOf(region).chatBase
        val (status, text) = try {
            postJson("$base$PATH_AUTH_STATE?platform=CLI", null, "{}", noAuthHeaders(base))
        } catch (e: Exception) {
            throw IllegalStateException("请求授权链接失败：${e.message}")
        }
        if (status !in 200..299) throw IllegalStateException("请求授权链接失败（HTTP $status）")
        val data = envelopeData(text) ?: throw IllegalStateException("授权响应异常：${text.take(200)}")
        val state = data.get("state")?.asString.orEmpty()
        val authUrl = data.get("authUrl")?.asString.orEmpty()
        if (state.isEmpty() || authUrl.isEmpty()) throw IllegalStateException("授权响应缺少 state 或 authUrl")
        return DeviceAuthTicket(loginUrl = authUrl, state = state)
    }

    override fun pollDeviceAuth(state: String, region: String): DeviceAuthPoll {
        val base = endpointOf(region).chatBase
        val encoded = URLEncoder.encode(state, "UTF-8")
        val (status, text) = try {
            getJson("$base$PATH_AUTH_TOKEN?state=$encoded", noAuthHeaders(base))
        } catch (e: Exception) {
            return DeviceAuthPoll.Failed(e.message ?: "轮询失败")
        }
        if (status !in 200..299) return DeviceAuthPoll.Failed("轮询失败（HTTP $status）")
        val obj = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            ?: return DeviceAuthPoll.Failed("轮询响应不是合法 JSON")
        val code = obj.get("code")?.asLong ?: -1L
        if (code == CODE_LOGIN_PENDING) return DeviceAuthPoll.Pending
        if (code != 0L) {
            val message = obj.get("msg")?.asString.orEmpty()
            return DeviceAuthPoll.Failed(message.ifEmpty { "登录未完成（code=$code）" })
        }
        val data = obj.objOrNull("data") ?: return DeviceAuthPoll.Failed("登录响应缺少 data")
        // 只有拿到 accessToken 才算成功；其余业务码继续等（不把「还没好」当错误弹给用户）
        val account = toProviderAccount(credentialOf(data))
        if (account.secret.isBlank()) return DeviceAuthPoll.Pending
        return DeviceAuthPoll.Success(account)
    }

    // ------------------------------------------------------------------ 上游

    private fun fetchModels(credential: Credential): List<ProviderModel> {
        val ep = endpoint(credential)
        val host = ep.modelsBase.ifEmpty { ep.chatBase }
        val path = ep.modelsPath
        val (status, text) = try {
            // 目录响应带内嵌图标，可能上百 KB：允许 gzip（平台自己带上并透明解压）
            getJson("$host$path", modelsHeaders(credential), MODELS_READ_TIMEOUT_MS, allowCompression = true)
        } catch (e: Exception) {
            throw IllegalStateException("模型接口请求失败（${ep.label} $host$path）：${e.message}", e)
        }
        if (status !in 200..299) {
            // 401/403 是登录态掉了：给用户一句可执行的提醒，不要把上游错误页/长串原文甩出来
            if (status == 401 || status == 403) {
                throw IllegalStateException("登录已掉线，请重新登录授权")
            }
            throw IllegalStateException(failure("模型接口", ep, "$host$path", status, text))
        }
        val obj = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            ?: throw IllegalStateException("模型响应不是合法 JSON：${text.trim().take(160)}")
        if (obj.get("code")?.asLong != 0L) {
            throw IllegalStateException("模型接口 code=${obj.get("code")}" + describeBody(text))
        }
        return parseModelsCatalog(obj.objOrNull("data") ?: return emptyList())
    }

    /**
     * 从目录响应解析模型清单。
     *
     * 国内（网页控制台）与国际（客户端 product config）两份响应的结构相同：
     * `data.models[]` 是模型定义，`data.agents[name=cli].models` 是 CLI 可用的白名单，
     * 所以解析逻辑共用。
     */
    internal fun parseModelsCatalog(data: JsonObject): List<ProviderModel> {
        val cliIds = LinkedHashSet<String>()
        data.arrayOrNull("agents")?.forEach { element ->
            val agent = runCatching { element.asJsonObject }.getOrNull() ?: return@forEach
            if (agent.get("name")?.asString == "cli") {
                agent.arrayOrNull("models")?.forEach { cliIds.add(it.asString) }
            }
        }
        val result = ArrayList<ProviderModel>()
        val seen = HashSet<String>()
        data.arrayOrNull("models")?.forEach { element ->
            val item = runCatching { element.asJsonObject }.getOrNull() ?: return@forEach
            val modelId = item.get("id")?.asString.orEmpty()
            if (modelId.isEmpty() || seen.contains(modelId)) return@forEach
            if (cliIds.isNotEmpty() && !cliIds.contains(modelId)) return@forEach
            if (item.get("disabled")?.asBoolean == true) return@forEach
            seen.add(modelId)
            result.add(
                ProviderModel(
                    id = modelId,
                    name = item.get("name")?.asString.orEmpty().ifEmpty { modelId },
                    contextWindow = item.get("maxInputTokens")?.asLong ?: 0L,
                    extra = buildMap {
                        // 上游给的是 "x0.79 credits" 这种串，抽出数值作为倍率展示
                        parseCreditsStatic(item.get("credits")?.asString)?.let { put("rate", "$it×") }
                        item.get("maxOutputTokens")?.asLong?.takeIf { it > 0 }?.let {
                            put("maxOutput", it.toString())
                        }
                        if (item.get("supportsReasoning")?.asBoolean == true) put("reasoning", "true")
                        if (item.get("supportsImages")?.asBoolean == true) put("vision", "true")
                        if (item.get("supportsToolCall")?.asBoolean == true) put("tools", "true")
                        item.get("vendor")?.asString?.takeIf { it.isNotBlank() }?.let { put("vendor", it) }
                    },
                ),
            )
        }
        return result
    }

    // ------------------------------------------------------------------ HTTP

    private fun open(
        url: String,
        credential: Credential?,
        body: String?,
        headers: Map<String, String>,
        method: String = if (body == null) "GET" else "POST",
        readTimeoutMs: Int = READ_TIMEOUT_MS,
        allowCompression: Boolean = false,
    ): HttpURLConnection {
        val merged = buildMap {
            putAll(headers)
            if (body != null) put("Content-Type", "application/json")
        }
        return HttpSupport.open(url, method, merged, body, CONNECT_TIMEOUT_MS, readTimeoutMs, allowCompression)
    }

    private fun postJson(
        url: String,
        credential: Credential?,
        body: String?,
        headers: Map<String, String>,
    ): Pair<Int, String> {
        val conn = open(url, credential, body, headers)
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

    private fun getJson(
        url: String,
        headers: Map<String, String> = emptyMap(),
        readTimeoutMs: Int = READ_TIMEOUT_MS,
        allowCompression: Boolean = false,
    ): Pair<Int, String> {
        val conn = open(url, null, null, headers, method = "GET", readTimeoutMs = readTimeoutMs, allowCompression = allowCompression)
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

    /**
     * 通用头。
     *
     * 国内版（cn）对齐「工作版 buddy2api 模块」（EchoPing07/Buddy-2API-Go 的定制版，
     * 5.5.6 桌面 UA + codebuddy.cn Origin + X-B3 头族）——它在本机手机上实测可用；
     * 不要换回 5.13.2 桌面 + 图灵盾那套（实测首条 200、第二条就 401 12153）。
     */
    private fun commonHeaders(credential: Credential?): Map<String, String> {
        val origin = originFor(credential)
        val cn = regionOf(credential) == REGION_CN
        return mapOf(
            "Content-Type" to "application/json",
            "Accept" to "application/json, text/plain, */*",
            "X-Requested-With" to "XMLHttpRequest",
            "Origin" to origin,
            "Referer" to "$origin/",
            "User-Agent" to if (cn) WB_CLIENT_UA else CLIENT_UA,
        )
    }

    private fun chatHeaders(credential: Credential, body: String? = null): Map<String, String> = buildMap {
        val cn = regionOf(credential) == REGION_CN
        putAll(commonHeaders(credential))
        put("Authorization", "Bearer ${credential.accessToken}")
        if (credential.uid.isNotEmpty()) put("X-User-Id", credential.uid)
        if (credential.enterpriseId.isNotEmpty()) {
            // 企业账号必须两个都带（与 billingHeaders 口径一致）：
            // 官方客户端每个请求都同时发 X-Enterprise-Id 与 X-Tenant-Id；
            // 只带一个时上游会按**个人账号**回答——模型目录/能力会退化成个人套餐。
            put("X-Enterprise-Id", credential.enterpriseId)
            put("X-Tenant-Id", credential.enterpriseId)
        }
        if (cn) {
            put("X-Domain", credential.domain.ifEmpty { "www.codebuddy.cn" })
        } else if (credential.domain.isNotEmpty()) {
            put("X-Domain", credential.domain)
        }
        put("X-Product", "SaaS")
        if (isVscodeCn(credential)) {
            // —— VSCode 扩展身份（对标 workbuddy2api-hub 的 PRODUCT_VSCODE 分支）——
            // 2026-12-31 社区实测：三种身份里只有 vscode 未被批量 12153 吊销。
            // 官方 VSCode 扩展 5.1.46889733：UA=VSCode/<宿主版本> CodeBuddy/<扩展版本>，
            // b3 四段带 parent，无 traceparent，X-Request-ID == X-Conversation-Request-ID，
            // 会话 id 每请求新生成 32hex；请求体 gzip（Content-Encoding: gzip）。
            val convId = randomHex32()
            val convReqId = randomHex32()
            val msgId = randomHex32()
            val trace = randomHex32()
            val span = randomHex16()
            val parent = randomHex16()
            put("User-Agent", VSCODE_UA)
            put("X-IDE-Type", "VSCode")
            put("X-IDE-Name", "VSCode")
            put("X-IDE-Version", VSCODE_IDE_VERSION)
            put("X-Product-Version", VSCODE_PRODUCT_VERSION)
            put("X-Env-ID", "production")
            put("X-Agent-Intent", "craft")
            put("X-Agent-Type", "main")
            put("X-Request-Trace-Id", uuid4())
            put("X-Conversation-ID", convId)
            put("X-Conversation-Request-ID", convReqId)
            put("X-Conversation-Message-ID", msgId)
            put("X-Request-ID", convReqId)
            put("X-Trace-ID", trace)
            put("X-B3-TraceId", trace)
            put("X-B3-SpanId", span)
            put("X-B3-ParentSpanId", parent)
            put("X-B3-Sampled", "1")
            put("b3", "$trace-$span-1-$parent")
            put("X-CodeBuddy-Request", "1")
            put("Accept-Language", "zh-CN")
            // X-Domain 用 vscode 的 www.workbuddy.cn（hub: _ENDPOINTS[("cn", VSCODE)]）
            put("X-Domain", "www.workbuddy.cn")
            put("Origin", "https://www.workbuddy.cn")
            put("Referer", "https://www.workbuddy.cn/")
            // Content-Encoding / X-Model-ID 只属于「带请求体的 chat POST」——
            // modelsHeaders 复用本函数发 GET，不能带上这两类（没有 body 的 gzip 是非法请求）。
            if (body != null) {
                put("Content-Encoding", "gzip")
                val modelName = runCatching {
                    JsonParser.parseString(body).asJsonObject.get("model")?.asString.orEmpty()
                }.getOrDefault("")
                if (modelName.isNotEmpty()) {
                    put("X-Model-ID", modelName)
                    val nowMs = nowMillis().toString()
                    put("monitor_promptPrepareStartTime", nowMs)
                    put("monitor_httpSendTime", nowMs)
                }
            }
            // 非企业号：没有真实设备令牌就发官方失败态占位（hub: token || error 二选一）
            if (credential.enterpriseId.isEmpty()) {
                put("X-Device-Token-Error", DEVICE_TOKEN_ERROR_SDK)
            }
            return@buildMap
        }
        if (isCliCn(credential)) {
            // —— CodeBuddy CLI 2.192.0 身份（hub: PRODUCT_CLI 分支）——
            val convId = randomHex32()
            val convReqId = randomHex32()
            val msgId = randomHex32()
            val trace = randomHex32()
            val span = randomHex16()
            val parent = randomHex16()
            put("User-Agent", CLI_UA)
            put("X-IDE-Type", "CLI")
            put("X-IDE-Name", "CLI")
            put("X-IDE-Version", CLI_IDE_VERSION)
            put("X-Agent-Intent", "craft")
            put("X-Agent-Purpose", "conversation")
            put("X-Agent-Runtime", "other")
            put("X-Agent-Core", "agent-cli")
            put("X-Agent-Type", "main")
            put("X-Private-Data", if (credential.enterpriseId.isNotEmpty()) "true" else "false")
            put("X-Domain", "www.codebuddy.cn")
            put("Origin", "https://www.codebuddy.cn")
            put("Referer", "https://www.codebuddy.cn/")
            put("X-CodeBuddy-Request", "1")
            put("Accept-Language", "zh-CN")
            put("X-Conversation-ID", convId)
            put("X-Conversation-Request-ID", convReqId)
            put("X-Conversation-Message-ID", msgId)
            put("X-Request-ID", msgId)
            put("X-Root-Request-ID", convReqId)
            put("X-Trace-ID", trace)
            put("X-B3-TraceId", trace)
            put("X-B3-SpanId", span)
            put("X-B3-ParentSpanId", parent)
            put("X-B3-Sampled", "1")
            put("b3", "$trace-$span-1-$parent")
            put("traceparent", "00-$trace-$span-01")
            // 官方 CLI 的 OpenAI Node SDK 7.39.0 指纹头
            put("x-stainless-lang", "js")
            put("x-stainless-package-version", CLI_SDK_VERSION)
            put("x-stainless-os", "Linux")
            put("x-stainless-arch", "x64")
            put("x-stainless-runtime", "node")
            put("x-stainless-runtime-version", CLI_NODE_VERSION)
            put("x-stainless-retry-count", "0")
            put("x-stainless-timeout", "1200")
            if (body != null) put("Content-Encoding", "gzip")
            return@buildMap
        }
        if (cn) {
            // —— 以下为工作版 buddy2api（v2.6.6，本机模块）CN chat 指纹 ——
            // B3 追踪头族：X-Request-ID 与 X-B3-TraceId 同值（模块 fingerprint.go commonHeaders）
            val requestId = randomHex32()
            val spanId = randomHex16()
            put("X-Request-ID", requestId)
            put("X-B3-TraceId", requestId)
            put("X-B3-SpanId", spanId)
            put("X-B3-Sampled", "1")
            put("b3", "$requestId-$spanId-1-")
            // WorkBuddy 客户端标识（5.5.6 / CLI 2.137.1）
            put("X-IDE-Type", "WorkBuddy")
            put("X-IDE-Name", "WorkBuddy")
            put("X-IDE-Version", WB_APP_VERSION)
            put("x-codebuddy-request", "1")
            put("X-Agent-Intent", "craft")
            // 内置 OpenAI SDK（stainless）指纹；Android 的 Go runtime.GOOS 落默认 Linux
            put("x-stainless-arch", "x64")
            put("x-stainless-lang", "js")
            put("x-stainless-os", "Linux")
            put("x-stainless-package-version", "5.10.1")
            put("x-stainless-retry-count", "0")
            put("x-stainless-runtime", "node")
            put("x-stainless-runtime-version", "v22.13.1")
            if (body != null) putAll(conversationHeaders(body, cn = true))
        } else if (body != null) {
            putAll(conversationHeaders(body))
        }
    }

    /**
     * 会话 ID 头族。
     *
     * 两个必须区分开的语义：
     * - `X-Conversation-ID` **在同一个会话内必须稳定**：上游按它给提示词缓存分桶，
     *   每请求一个新 id 会让每次请求落到不同桶——长上下文下实测 0% 前缀命中、
     *   积分多花约 3 倍。所以它由消息前缀确定性派生（同会话同值）。
     * - `X-Conversation-Request-ID` / `X-Conversation-Message-ID` / `X-Request-ID`
     *   每个请求都换新（官方 CLI 也是如此，参照实现用抓包验证过）。
     */
    private fun conversationHeaders(body: String, cn: Boolean = false): Map<String, String> {
        val traceId = uuid4()
        // 派生不出会话指纹时**不能**改成随机：那会让每次请求落到不同缓存桶。
        // 退回一个固定 UUID（与官方 CLI 的「会话内稳定」语义一致）。
        val conversationId = if (cn) cnConversationId(body) else stableConversationId(body).ifEmpty { FALLBACK_CONVERSATION_ID }
        if (cn) {
            // CN 分支：会话头族已在 chatHeaders 里按模块口径放了 B3 追踪头，
            // 这里只补三个会话 ID（模块用 uuidHex：无连字符 32 位）。
            return mapOf(
                "X-Conversation-ID" to conversationId,
                "X-Conversation-Request-ID" to randomHex32(),
                "X-Conversation-Message-ID" to randomHex32(),
            )
        }
        return mapOf(
            "X-Conversation-ID" to conversationId,
            "X-Conversation-Request-ID" to uuid4(),
            "X-Conversation-Message-ID" to uuid4(),
            "X-Request-ID" to traceId,
            "X-Trace-ID" to traceId,
            "X-Agent-Intent" to "craft",
            "X-Agent-Purpose" to "conversation",
            "X-IDE-Type" to "CLI",
            "X-IDE-Name" to "CLI",
            "x-codebuddy-request" to "1",
        )
    }

    /**
     * 模型目录请求头：同 [chatHeaders]，再叠加该区域的附加头（国际版要 `X-Agent-Type: main`）。
     */
    private fun modelsHeaders(credential: Credential): Map<String, String> = buildMap {
        if (isVscodeCn(credential) || isCliCn(credential)) {
            // 目录请求不走 chat 头族：对齐 hub 的 remote_config_headers（轻量 Web 头）。
            // 带上 chat 那套 X-IDE-* / B3 / Content-Encoding 反而可能被判非法（GET 无 body 不能 gzip）。
            put("Accept", "application/json, text/plain, */*")
            put("X-Requested-With", "XMLHttpRequest")
            put("User-Agent", WB_CLIENT_UA)
            put("Origin", "https://www.codebuddy.cn")
            put("Referer", "https://www.codebuddy.cn/")
            put("Authorization", "Bearer ${credential.accessToken}")
            if (credential.uid.isNotEmpty()) put("X-User-Id", credential.uid)
            return@buildMap
        }
        putAll(chatHeaders(credential))
        putAll(endpoint(credential).extraHeaders)
    }

    /**
     * 任务列表专用头：在 billing 基础上叠加 `X-Client-Platform: miniprogram`。
     *
     * 上游对任务下发做了端分流：默认口径只有基础任务（五六条），
     * 小程序口径是**超集**，多出 Sequential_Tasks_*、school_season 等。
     * accept / claim 也要求同款头（缺头会返回 task not found）。
     */
    /** 解析单个任务条目（两个口径共用同一套字段）。 */
    private fun parseTask(element: com.google.gson.JsonElement): ProviderTask? {
        val task = runCatching { element.asJsonObject }.getOrNull() ?: return null
        val code = task.firstString("task_code")
        if (code.isEmpty()) return null
        // 进度既可能在顶层 current/target，也可能藏在 progress 对象里，后者优先
        var current = task.firstLong("current")
        var target = task.firstLong("target")
        task.objOrNull("progress")?.let { progress ->
            val pc = progress.firstLong("current")
            val pt = progress.firstLong("target")
            if (pt > 0 || pc > 0) {
                current = pc
                target = pt
            }
        }
        val acceptStatus = task.firstString("accept_status")
        return ProviderTask(
            code = code,
            title = task.firstString("title").ifEmpty { code },
            description = task.firstString("description"),
            current = current,
            target = target,
            status = acceptStatus,
            locked = task.get("locked")?.asBoolean ?: false,
            claimed = acceptStatus == "claimed",
            rewardCredit = task.firstLong("reward_credit"),
        )
    }

    /** 从任务列表响应原文里解析出全部任务（口径无关）。 */
    private fun parseTaskArray(body: String): List<ProviderTask> {
        val root = jsonOf(body) ?: return emptyList()
        val obj = dataOrRoot(root)
        val arr = obj.arrayOrNull("tasks") ?: return emptyList()
        return arr.mapNotNull { parseTask(it) }
    }

    private fun taskListHeaders(credential: Credential): Map<String, String> =
        billingHeaders(credential) + mapOf("X-Client-Platform" to "miniprogram")

    private fun billingHeaders(credential: Credential): Map<String, String> = buildMap {
        val cn = regionOf(credential) == REGION_CN
        put("Authorization", "Bearer ${credential.accessToken}")
        put("Accept", "application/json")
        put("Content-Type", "application/json")
        val vsc = isVscodeCn(credential)
        if (!cn) put("X-Requested-With", "XMLHttpRequest")
        // 与 hub 的 billing 头一致：UA 不随产品身份变（它用固定的 billing_ua）
        put("User-Agent", if (cn) WB_CLIENT_UA else CLIENT_UA)
        val origin = originFor(credential)
        if (!cn) {
            put("Origin", origin)
            put("Referer", "$origin/")
        }
        put("X-Product", "SaaS")
        if (credential.uid.isNotEmpty()) put("X-User-Id", credential.uid)
        if (credential.enterpriseId.isNotEmpty()) {
            put("X-Enterprise-Id", credential.enterpriseId)
            put("X-Tenant-Id", credential.enterpriseId)
        }
        if (cn) {
            // vscode 身份的 X-Domain 对齐 hub：www.workbuddy.cn
            put("X-Domain", if (vsc) "www.workbuddy.cn" else credential.domain.ifEmpty { "www.codebuddy.cn" })
        } else if (credential.domain.isNotEmpty()) {
            put("X-Domain", credential.domain)
        }
    }

    /** refresh 是唯一允许携带 X-Refresh-Token 的端点。 */
    private fun refreshHeaders(credential: Credential): Map<String, String> = buildMap {
        val cn = regionOf(credential) == REGION_CN
        putAll(commonHeaders(credential))
        if (cn) {
            put("Accept", "application/json")
            put("Cache-Control", "no-cache")
            put("Pragma", "no-cache")
        }
        put("X-Refresh-Token", credential.refreshToken)
        if (credential.enterpriseId.isNotEmpty()) {
            put("X-Enterprise-Id", credential.enterpriseId)
            put("X-Tenant-Id", credential.enterpriseId)
        }
        // 工作版模块（可用的那个）CN 用 plugin；国际版沿用原来的 workbuddy
        put("X-Auth-Refresh-Source", if (cn) "plugin" else "workbuddy")
    }

    /**
     * 上游失败的统一描述：`<前缀>（<区域> <URL>）HTTP <状态码>：<上游原文>`。
     *
     * 只报状态码无法定位（同一个 500 可能来自完全不同的原因），所以原文一律带出来。
     */
    private fun failure(prefix: String, endpoint: Endpoint, url: String, status: Int, body: String): String =
        "$prefix（${endpoint.label} $url）HTTP $status" + describeBody(body).ifEmpty { "（响应体为空）" }

    private fun userResourceBody(): String {
        val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val now = Date(nowMillis())
        val far = Date(nowMillis() + 101L * 365 * 24 * 3600 * 1000)
        return JsonObject().apply {
            addProperty("PageNumber", 1)
            addProperty("PageSize", 100)
            addProperty("ProductCode", PRODUCT_CODE)
            add("Status", JsonArray().apply { add(0); add(3) })
            addProperty("PackageEndTimeRangeBegin", format.format(now))
            addProperty("PackageEndTimeRangeEnd", format.format(far))
        }.toString()
    }

    // ------------------------------------------------------------------ 工具

    /**
     * 区域判定：
     * 1. access_token 的 JWT `iss` 是权威依据——上游两个 realm（国内 codebuddy.cn / 国际
     *    workbuddy.ai）就靠它区分，而拿国际版 token 打国内站点会被直接回 500；
     * 2. 否则看凭证里的 `domain`：`workbuddy.ai` / `codebuddy.ai`（国际历史域名）为国际，
     *    其余非空值为国内；
     * 3. 都没有时回退到供应商设置里的区域。
     */
    private fun regionOf(credential: Credential?): String {
        val issuer = jwtClaim(credential?.accessToken.orEmpty(), "iss", "issuer").lowercase()
        if (issuer.contains("workbuddy.ai") || issuer.contains("codebuddy.ai")) return REGION_GLOBAL

        val domain = credential?.domain.orEmpty().trim().lowercase()
        if (
            domain == REGION_GLOBAL ||
            domain == "workbuddy.ai" ||
            domain.endsWith(".workbuddy.ai") ||
            domain == "codebuddy.ai" ||
            domain.endsWith(".codebuddy.ai")
        ) {
            return REGION_GLOBAL
        }
        if (domain.isNotEmpty()) return REGION_CN
        return region()
    }

    /** 网关按账号区域选号用的公开入口（见 [RegionAwareSupport]）。 */
    override fun regionOf(account: ProviderAccount): String? = regionOf(parse(account))

    override fun regions(): List<String> = listOf(REGION_CN, REGION_GLOBAL)

    /** 该凭证的区域端点；所有按区域分叉的 host / 路径 / 头都从这里取。 */
    private fun endpoint(credential: Credential?): Endpoint {
        val region = regionOf(credential)
        if (region == REGION_CN && identityOf() == IDENTITY_VSCODE) return CN_VSCODE_ENDPOINT
        if (region == REGION_CN && identityOf() == IDENTITY_CLI) return CN_CLI_ENDPOINT
        return endpointOf(region)
    }

    private fun chatBase(credential: Credential?): String = endpoint(credential).chatBase

    /** 非对话接口（refresh / growth / 任务）的 base：vscode 身份下仍是 copilot.tencent.com。 */
    private fun apiBase(credential: Credential?): String {
        val ep = endpoint(credential)
        return ep.apiBase.ifEmpty { ep.chatBase }
    }

    private fun billingBase(credential: Credential?): String = endpoint(credential).billingBase

    /**
     * 成长中心 Web 域（领取奖励、页面事件用）。
     *
     * 与 CLI 域（copilot.tencent.com）不同：领奖端点是
     * `POST {web}/activity/growth/tasks/{code}/claim`（任务码在路径、无 body）。
     */
    private fun webBase(credential: Credential?): String =
        if (regionOf(credential) == REGION_GLOBAL) "https://www.workbuddy.ai" else "https://www.workbuddy.cn"

    /** Web 端请求头（对照浏览器实际请求，成长中心页面来源）。 */
    /**
     * 小程序形态请求头：小程序链式任务（Sequential_Tasks_*）与活动埋点走这套。
     *
     * 官方小程序固定打 www.codebuddy.cn，Referer 是活动页；带桌面 UA 反而对不上，
     * 所以这里用小程序 UA（对齐参考实现 `MP_REPORT_HEADERS`）。
     */
    private fun mpHeaders(credential: Credential): Map<String, String> = buildMap {
        put("Authorization", "Bearer " + credential.accessToken)
        put("Accept", "application/json, text/plain, */*")
        put("Content-Type", "application/json")
        put("Origin", CBDOMAIN)
        put("Referer", CBDOMAIN + "/")
        put("x-client-platform", "mp")
        put("User-Agent", MP_UA)
        credential.uid.takeIf { it.isNotEmpty() }?.let { put("X-User-Id", it) }
    }

    /** 小程序 / 活动埋点域（与 chat 域 `chatBase` 不同）。 */
    private val CBDOMAIN = "https://www.codebuddy.cn"

    /** 小程序 UA：微信内置浏览器形状，与桌面 UA 区分开。 */
    private val MP_UA = "Mozilla/5.0 (Linux; Android 13; Pixel 7 Build/TQ3A.230805.001; wv) " +
        "AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/116.0.0.0 " +
        "Mobile Safari/537.36 MicroMessenger/8.0.49.2600(0x28003135) WeChat/arm64 Weixin NetType/WIFI"

    private fun webHeaders(credential: Credential): Map<String, String> = buildMap {
        put("Authorization", "Bearer " + credential.accessToken)
        put("Accept", "application/json, text/plain, */*")
        put("Content-Type", "application/json")
        put("Origin", webBase(credential))
        put("Referer", webBase(credential) + "/profile/growth-center")
        put("x-client-platform", "web")
        put("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/152.0.0.0 Safari/537.36")
        credential.uid.takeIf { it.isNotEmpty() }?.let { put("X-User-Id", it) }
        credential.enterpriseId.takeIf { it.isNotEmpty() }?.let {
            put("X-Enterprise-Id", it)
            put("X-Tenant-Id", it)
        }
    }

    private fun originFor(credential: Credential?): String = endpoint(credential).origin

    private fun parse(account: ProviderAccount): Credential? {
        val obj = runCatching { JsonParser.parseString(account.secret).asJsonObject }.getOrNull() ?: return null
        return credentialOf(obj).takeIf { it.accessToken.isNotEmpty() }
    }

    private fun credentialOf(obj: JsonObject): Credential {
        // 上游不同版本/站点用过 camelCase 与 snake_case 两套字段名，都要兼容：
        // 少一个 uid 就会让 billing 接口缺 X-User-Id 头而报 400。
        val accessToken = obj.firstString("accessToken", "access_token")
        return Credential(
            accessToken = accessToken,
            refreshToken = obj.firstString("refreshToken", "refresh_token"),
            // 设备授权/刷新返回的是**相对的** expiresIn（秒），没有绝对时间戳。不换算成绝对时间的话
            // expiresAt 恒为 0，[refreshAccount] 的「距过期还早就不刷」判断失效，
            // 每个请求都会先做一次 token 刷新往返（首字延迟平白多一跳）。
            expiresAt = obj.firstLong("expiresAt", "expires_at").takeIf { it > 0 }
                ?: obj.firstLong("expiresIn", "expires_in").takeIf { it > 0 }
                    ?.let { nowMillis() / 1000 + it }
                ?: 0L,
            domain = obj.firstString("domain"),
            // 响应里没给时从 access_token（JWT）里解，旧的存量账号也能自动修好
            uid = obj.firstString("uid", "userId", "user_id")
                .ifEmpty { jwtClaim(accessToken, "user_id", "userId", "uid", "sub") },
            enterpriseId = obj.firstString("enterpriseId", "enterprise_id", "entId", "tenantId", "tenant_id")
                .ifEmpty { jwtClaim(accessToken, "tenant_id", "tenantId", "enterprise_id", "enterpriseId") },
            // 昵称：响应里通常没有，从 JWT 兜底取手机号/邮箱，比裸 UUID 好认得多
            nickname = obj.firstString("nickname", "nickName", "name")
                .ifEmpty { jwtClaim(accessToken, "nickname", "name", "user_name", "userName") }
                .ifEmpty { jwtClaim(accessToken, "email", "mail") }
                .ifEmpty { jwtClaim(accessToken, "phone", "mobile", "phoneNumber", "phone_number") },
        )
    }

    /** 从 access_token（JWT）的 payload 里取某个声明；取不到返回空串。 */

    private fun toProviderAccount(credential: Credential): ProviderAccount {
        val secret = JsonObject().apply {
            addProperty("accessToken", credential.accessToken)
            addProperty("refreshToken", credential.refreshToken)
            addProperty("expiresAt", credential.expiresAt)
            addProperty("domain", credential.domain)
            addProperty("uid", credential.uid)
            addProperty("enterpriseId", credential.enterpriseId)
            addProperty("nickname", credential.nickname)
        }.toString()
        val uid = credential.uid.ifEmpty {
            "codebuddy-" + credential.accessToken.hashCode().toUInt().toString(16)
        }
        return ProviderAccount(id, uid, credential.nickname, secret)
    }

    private fun envelopeData(body: String): JsonObject? {
        val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return null
        if (obj.get("code")?.asLong != 0L) return null
        return obj.objOrNull("data")
    }

    private fun extractMessage(body: String): String {
        if (body.isEmpty()) return ""
        val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return ""
        obj.get("msg")?.asString?.takeIf { it.isNotEmpty() }?.let { return it }
        obj.objOrNull("error")?.get("message")?.asString?.takeIf { it.isNotEmpty() }?.let { return it }
        obj.get("message")?.asString?.takeIf { it.isNotEmpty() }?.let { return it }
        return ""
    }

    private fun matchesQuota(body: String): Boolean {
        val lower = body.lowercase()
        return QUOTA_MARKERS.any { lower.contains(it) || body.contains(it) }
    }

    private fun matchesSessionDead(body: String): Boolean =
        SESSION_DEAD_MARKERS.any { body.contains(it) }

    private fun requestedModel(body: String): String =
        runCatching { JsonParser.parseString(body).asJsonObject.get("model")?.asString.orEmpty() }
            .getOrDefault("")

    private fun isStreaming(body: String): Boolean =
        runCatching { JsonParser.parseString(body).asJsonObject.get("stream")?.asBoolean ?: false }
            .getOrDefault(false)

    private data class Credential(
        val accessToken: String,
        val refreshToken: String,
        val expiresAt: Long,
        val domain: String,
        val uid: String,
        val enterpriseId: String,
        val nickname: String,
    )

    companion object {
        const val ID = "codebuddy"

        const val ACTION_CHECKIN = dev.aigw.core.provider.ACTION_CHECKIN

        const val REGION_CN = "cn"
        const val REGION_GLOBAL = "global"

        /** 业务码：该模型已超限（换号无用，换模型立刻可用）。 */
        const val CODE_MODEL_LIMITED = 6004L

        /** 刷新失败后的冷却秒数：期间不再重打上游刷新端点。 */
        /** 连续刷新失败几次之后不再拦过期凭证（把真正的死会话还给 401 路径去禁用+提醒重登）。 */
        internal const val MAX_SHIELD_STREAK = 2

        /** 刷新响应既没给过期时间、新 token 也不是 JWT 时的兜底有效期（30 分钟）。 */
        internal const val REFRESH_FALLBACK_TTL_SECONDS = 1800L

        const val REFRESH_COOLDOWN_SECONDS = 60L

        /** WorkBuddy 每日保活刷新的最小间隔（20 小时，留余量不影响 Android 调度抖动）。 */
        internal const val KEEPALIVE_INTERVAL_SECONDS = 20L * 3600L

        /**
         * 一个区域对应的出站端点。
         *
         * 按区域分叉的一切（host / Origin / 模型目录路径 / 附加头 / 展示名）都收在这里：
         * 同一个账号的每个请求都必须从同一处取端点，否则会出现「一部分请求打到另一个站点」
         * （见项目记忆 provider-region-consistency）。
         */
        internal data class Endpoint(
            val label: String,
            val chatBase: String,
            val billingBase: String,
            val origin: String,
            val modelsPath: String,
            val extraHeaders: Map<String, String> = emptyMap(),
            /** 目录请求的 host；空则同 [chatBase]。vscode 身份：目录仍走 copilot.tencent.com。 */
            val modelsBase: String = "",
            /**
             * 非对话类接口（refresh / growth / 任务）的 host；空则同 [chatBase]。
             * vscode 身份下 chat 走 www.workbuddy.cn，但这些仍按 hub 口径打 copilot.tencent.com。
             */
            val apiBase: String = "",
        )

        internal val CN_ENDPOINT = Endpoint(
            label = "国内版",
            chatBase = "https://copilot.tencent.com",
            billingBase = "https://www.codebuddy.cn",
            origin = "https://www.codebuddy.cn",
            modelsPath = PATH_MODELS_CN,
        )

        /**
         * 国内版 · VSCode 插件身份端点（2026-12-31，对齐 workbuddy2api-hub 的 `_ENDPOINTS[("cn", vscode)]`）：
         * 对话/目录走 `www.workbuddy.cn`，X-Domain 也是 `www.workbuddy.cn`。
         * 计费（签到/额度/任务）仍留在 codebuddy.cn，与 hub 的 billing_upstream 一致。
         */
        internal val CN_VSCODE_ENDPOINT = Endpoint(
            label = "国内版(VSCode)",
            chatBase = "https://www.workbuddy.cn",
            billingBase = "https://www.codebuddy.cn",
            origin = "https://www.workbuddy.cn",
            modelsPath = PATH_MODELS_GLOBAL,
            // 目录仍打 copilot.tencent.com（hub 的 remote_config_headers 用 cfg["chat_upstream"]，与身份无关）
            modelsBase = "https://copilot.tencent.com",
            apiBase = "https://copilot.tencent.com",
        )

        /**
         * 国内版 · CLI 身份端点（hub: _ENDPOINTS[("cn", PRODUCT_CLI)]）：
         * 对话 copilot.tencent.com，X-Domain www.codebuddy.cn，目录 /v3/config。
         */
        internal val CN_CLI_ENDPOINT = Endpoint(
            label = "国内版(CLI)",
            chatBase = "https://copilot.tencent.com",
            billingBase = "https://www.codebuddy.cn",
            origin = "https://www.codebuddy.cn",
            modelsPath = PATH_MODELS_GLOBAL,
        )

        internal val GLOBAL_ENDPOINT = Endpoint(
            label = "国际版",
            chatBase = "https://www.workbuddy.ai",
            billingBase = "https://www.workbuddy.ai",
            origin = "https://www.workbuddy.ai",
            modelsPath = PATH_MODELS_GLOBAL,
            // WorkBuddy AI 客户端的客户端类型标识，国际版站点要求
            extraHeaders = mapOf("X-Agent-Type" to "main"),
        )

        internal fun endpointOf(region: String): Endpoint =
            if (region == REGION_GLOBAL) GLOBAL_ENDPOINT else CN_ENDPOINT

        const val CLIENT_UA = "CLI/2.63.2 CodeBuddy/2.63.2"

        // ---- 出站身份（仅 CN） ----
        const val IDENTITY_WORKBUDDY = "workbuddy"
        const val IDENTITY_VSCODE = "vscode"
        const val IDENTITY_CLI = "cli"

        // VSCode 官方扩展 5.1.46889733（Open VSX Tencent-Cloud.coding-copilot 解包）：
        // UA = VSCode/<宿主版本> CodeBuddy/<扩展版本>；宿主版本取扩展从 vscode.env 读到的值。
        const val VSCODE_IDE_VERSION = "1.151.1"
        const val VSCODE_PRODUCT_VERSION = "5.1.46889733"
        const val VSCODE_UA = "VSCode/$VSCODE_IDE_VERSION CodeBuddy/$VSCODE_PRODUCT_VERSION"
        /** 官方 VSCode 扩展非企业号在 token 为空时的失败态占位头值。 */
        const val DEVICE_TOKEN_ERROR_SDK = "sdk_not_initialized"

        // 官方 CodeBuddy CLI 2.192.0（npm @tencent-ai/codebuddy-code 解包），配 OpenAI Node SDK 7.39.0
        const val CLI_IDE_VERSION = "2.192.0"
        const val CLI_UA = "CLI/$CLI_IDE_VERSION CodeBuddy/$CLI_IDE_VERSION"
        const val CLI_SDK_VERSION = "7.39.0"
        const val CLI_NODE_VERSION = "v22.21.1"
        /** 国内版：工作版 buddy2api 模块的 UA 形状（WorkBuddy 5.5.6 / CLI 2.137.1）。 */
        const val WB_APP_VERSION = "5.5.6"
        const val WB_CLI_VERSION = "2.137.1"
        const val WB_CLIENT_UA = "WorkBuddy/$WB_APP_VERSION WorkBuddy/$WB_APP_VERSION CLI/$WB_CLI_VERSION"

        const val PATH_AUTH_STATE = "/v2/plugin/auth/state"
        const val PATH_AUTH_TOKEN = "/v2/plugin/auth/token"
        const val PATH_TOKEN_REFRESH = "/v2/plugin/auth/token/refresh"
        const val PATH_CHAT = "/v2/chat/completions"
        const val PATH_MODELS_CN = "/console/enterprises/personal/models"

        /**
         * 国际版的模型目录来源：客户端 product config（`/v3/config`）。
         *
         * 国内那条 `/console/...` 只服务网页会话：无凭证时 302 跳 OIDC 登录页，拿 Bearer token 打
         * 它会被后端直接 500；`/v2/enterprises/personal/models` 则会一直不返回（请求挂死）。
         * 国际版客户端（CLI / 桌面端）实际读 `/v3/config` 的 `data.agents[cli].models`，
         * 与国内那份响应同构，解析逻辑共用。
         */
        const val PATH_MODELS_GLOBAL = "/v3/config"

        /**
         * 模型目录路径：国内走网页控制台接口，国际版走客户端 product config。
         */
        internal fun modelsPath(region: String): String = endpointOf(region).modelsPath
        const val PATH_USER_RESOURCE = "/v2/billing/meter/get-user-resource"
        const val PATH_CHECKIN = "/v2/billing/meter/daily-checkin"

        /**
         * 签到响应里可能装「本次到账积分」的字段名。
         *
         * 上游不同版本用过不同叫法，且可能在 data 或 reward 子对象里。
         * 逐个试，拿不到就当 0（不影响签到成功判定）。
         */
        private val REWARD_KEYS = listOf("credit", "credits", "reward_credit", "amount", "points", "score")

        /** 成长中心：任务、Buddy 旅行、盲盒都在这个前缀下。 */
        const val PATH_GROWTH = "/v2/activity/growth"

        /** 抽奖单次最多抽几次（官方客户端有硬上限，这里取一个保守值）。 */
        const val MAX_LOTTERY_DRAWS = 10

        /**
         * 每日活跃上报条数。
         *
         * 与反代 `GrowthReportCount` 默认值一致（10，可配 1~10）。为什么不是 1 条：
         *  - 一条上报只把当日活跃格 score 加 1，分数太低容易被判敷衍；
         *  - `chat_5` 任务要求 5 次对话，领养 Buddy 的前置就是它，条数不足领养必失败。
         * 上限 10 是反代实测的风控边界，超过只会招人机判定。
         */
        const val REPORTS_PER_DAY = 10

        /**
         * 单轮补签上限。
         *
         * 反代一天只补昨天 1 张（它每天跑）；天元鼎可能几个小时才触发一轮，
         * 所以允许一轮多补，但仍设上限：同作者注释写明「多发会被上游判异常」。
         */
        const val MAX_MAKEUP_PER_ROUND = 3

        /** 官方默认模型（`name = "Auto"`）。 */
        const val DEFAULT_MODEL_ID = "default-model"

        /** 设备授权等待中的业务码。 */
        const val CODE_LOGIN_PENDING = 11217L

        const val PRODUCT_CODE = "p_tcaca"

        /** 限流业务码：HTTP 400 + code 4011（"requests have exceeded the rate limit"）。 */
        const val CODE_RATE_LIMITED = 4011L

        /** 余额不足关键词（上游没有稳定错误码，按文案兜底）。 */
        private val QUOTA_MARKERS = listOf(
            "insufficient credit", "no credit", "credit exhausted", "out of credit",
            "quota exceeded", "quota exhaust", "payment required", "credit not enough",
            "not enough credit", "积分不足", "额度不足", "余额不足", "积分用完", "额度用尽", "没有积分",
        )

        /** 限流文案兜底（业务码缺失时用）。 */
        private val RATE_LIMIT_MARKERS = listOf(
            "exceeded the rate limit", "rate limit", "too many requests",
            "请求过于频繁", "限流",
        )

        private val SESSION_DEAD_MARKERS = listOf("Offline user session not found", "12153")

        /** 解析 `"x0.79 credits"` 这类串；不合法返回 null。 */
        fun parseCreditsStatic(raw: String?): String? {
            val text = raw?.trim().orEmpty()
            if (text.isEmpty()) return null
            val token = text.removePrefix("x").removePrefix("X").trim().split(' ').firstOrNull().orEmpty()
            val value = token.toDoubleOrNull() ?: return null
            if (!value.isFinite() || value < 0) return null
            return if (value == value.toLong().toDouble()) value.toLong().toString()
            else value.toString().trimEnd('0').trimEnd('.')
        }

        private const val CONNECT_TIMEOUT_MS = 30_000
        private const val READ_TIMEOUT_MS = 300_000

        /** 模型目录是普通 JSON 接口（非流式），给它一个短超时：
         *  用对话那套 300s 会被网关侧的 20s 聚合超时盖掉，看不到真实错误。 */
        private const val MODELS_READ_TIMEOUT_MS = 15_000
    }
}

/**
 * 改写发往 CodeBuddy 的请求体：
 * 1. 强制 `stream:true`（上游拒绝非流式）；
 * 2. `tool_choice` 归一化成字符串（上游该字段是 string，对象形式会 400）；
 * 3. 消息形状对齐上游要求（首条必须 system、`developer` 改叫 `system`）
 *    与 `max_completion_tokens` → `max_tokens`；
 * 4. 去掉上游会拦的特征文本（Claude Code / Codex CLI 的系统提示词片段）。
 */
internal fun prepareCodeBuddyBody(src: String): String = prepareCodeBuddyRequest(src).body

/** 归一化后的请求体 + 工具名还原表（空表 = 无需还原，响应可原样透传）。 */
internal data class PreparedCodeBuddyRequest(
    val body: String,
    val toolNameRestore: Map<String, String>,
)

internal fun prepareCodeBuddyRequest(src: String): PreparedCodeBuddyRequest {
    val obj = runCatching { JsonParser.parseString(src).asJsonObject }.getOrNull()
        ?: return PreparedCodeBuddyRequest(src, emptyMap())
    obj.addProperty("stream", true)
    normalizeCodeBuddyToolChoice(obj)
    normalizeCodeBuddyMessages(obj)
    normalizeCodeBuddyMaxTokens(obj)
    unflagCodeBuddyMessages(obj)
    val restore = normalizeCodeBuddyTools(obj)
    return PreparedCodeBuddyRequest(obj.toString(), restore)
}

/**
 * 工具形状归一：schema 按上游能接受的形状改写，工具名里的非法字符换成 `_`。
 *
 * 不做这两件事时，国际版会直接回 400「Invalid request parameters」（11133）。
 * 返回「改写后的名字 → 原名」，供响应侧还原调用名。
 */
private fun normalizeCodeBuddyTools(obj: JsonObject): Map<String, String> {
    val tools = obj.arrayOrNull("tools") ?: return emptyMap()
    val restore = LinkedHashMap<String, String>()
    for (element in tools) {
        val tool = runCatching { element.asJsonObject }.getOrNull() ?: continue
        val function = tool.objOrNull("function") ?: continue
        function.get("name")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.let { name ->
            val original = name.asString
            val sanitized = sanitizeToolName(original)
            if (sanitized != original) {
                function.addProperty("name", sanitized)
                restore.putIfAbsent(sanitized, original)
            }
        }
        function.get("parameters")?.let { function.add("parameters", normalizeToolParameters(it)) }
    }
    return restore
}

/** 上游不认 `max_completion_tokens`（新版 OpenAI 客户端会发它），只认 `max_tokens`。 */
private fun normalizeCodeBuddyMaxTokens(obj: JsonObject) {
    val legacy = obj.get("max_completion_tokens") ?: return
    obj.remove("max_completion_tokens")
    if (!obj.has("max_tokens")) obj.add("max_tokens", legacy)
}

/** 缺 system 消息时补的默认提示词（与公开实现一致的中性文本，能过上游的内容检查）。 */
private const val DEFAULT_SYSTEM_PROMPT = "You are a helpful assistant."

/**
 * 消息形状归一。
 *
 * 上游把「首条消息不是 system」当成错误拒绝（HTTP 400 code=11128
 * "first message is not system prompt"），所以缺就补一条；
 * 只要不是 system 的 `developer` 角色也改叫 `system`。
 */
private fun normalizeCodeBuddyMessages(obj: JsonObject) {
    val messages = obj.arrayOrNull("messages") ?: return
    for (element in messages) {
        val message = runCatching { element.asJsonObject }.getOrNull() ?: continue
        if (message.get("role")?.asString == "developer") message.addProperty("role", "system")
    }

    // 11153「the conversation must end with a user message」：工具结果之后紧跟 user 消息
    // （Claude Code 的提醒、任务中途输入、工具图片）会被上游拒；中间插一条空 assistant 即可通过。
    // Gson 的 JsonArray 没有 add(index, e)，所以新数组重建。
    val rebuilt = JsonArray()
    var prevRole: String? = null
    for (element in messages) {
        val role = runCatching { element.asJsonObject.get("role")?.asString }.getOrNull()
        if (prevRole == "tool" && role == "user") {
            rebuilt.add(
                JsonObject().apply {
                    addProperty("role", "assistant")
                    addProperty("content", "")
                },
            )
        }
        rebuilt.add(element)
        prevRole = role
    }
    obj.add("messages", rebuilt)

    val first = rebuilt.firstOrNull()?.let { runCatching { it.asJsonObject }.getOrNull() }
    if (first != null && first.get("role")?.asString == "system") return
    val withSystem = JsonArray()
    withSystem.add(
        JsonObject().apply {
            addProperty("role", "system")
            addProperty("content", DEFAULT_SYSTEM_PROMPT)
        },
    )
    for (element in rebuilt) withSystem.add(element)
    obj.add("messages", withSystem)
}

/**
 * 上游会以「Illegal API invocation from an unapproved channel」拦下带第三方 CLI 特征文本的请求
 * （Claude Code / Codex CLI 的系统提示词片段），这几处按等义写法替换即可通过。
 *
 * 替换表来自公开实现 magpie（MIT，yetone，https://github.com/yetone/magpie；
 * 用真实客户端逐词实测得出），两套发行版都适用。
 */
private val FLAGGED_TEXT = listOf(
    Regex("x-anthropic-billing-header:[^\\n]*\\n?", RegexOption.IGNORE_CASE) to "",
    Regex("You are Claude Code, Anthropic['’]s official CLI for Claude", RegexOption.IGNORE_CASE) to
        "You are Claude Code, Anthropic's CLI for Claude",
    Regex("Main branch \\(you will usually use this for PRs\\)", RegexOption.IGNORE_CASE) to
        "Main branch (usually the base for PRs)",
    Regex("(?<!the )Codex CLI is an open source project led by OpenAI\\.", RegexOption.IGNORE_CASE) to
        "The Codex CLI is an open source project led by OpenAI.",
)

/** 去掉消息里的敏感特征文本；字符串内容与多模态 parts 都处理。 */
private fun unflagCodeBuddyMessages(obj: JsonObject) {
    val messages = obj.arrayOrNull("messages") ?: return
    for (element in messages) {
        val message = runCatching { element.asJsonObject }.getOrNull() ?: continue
        val content = message.get("content") ?: continue
        when {
            content.isJsonPrimitive && content.asJsonPrimitive.isString ->
                message.addProperty("content", unflagText(content.asString))
            content.isJsonArray -> {
                for (part in content.asJsonArray) {
                    val partObj = runCatching { part.asJsonObject }.getOrNull() ?: continue
                    val text = partObj.get("text") ?: continue
                    if (text.isJsonPrimitive && text.asJsonPrimitive.isString) {
                        partObj.addProperty("text", unflagText(text.asString))
                    }
                }
            }
        }
    }
}

internal fun unflagText(text: String): String {
    var result = text
    for ((pattern, replacement) in FLAGGED_TEXT) result = pattern.replace(result, replacement)
    return result
}

internal fun normalizeCodeBuddyToolChoice(obj: JsonObject) {
    val choice = obj.get("tool_choice") ?: return
    when {
        choice.isJsonPrimitive -> {
            if (choice.asString.equals("none", ignoreCase = true)) {
                obj.remove("tool_choice")
                obj.remove("tools")
                obj.remove("functions")
            }
        }
        choice.isJsonObject -> {
            val type = choice.asJsonObject.get("type")?.asString.orEmpty().lowercase()
            when (type) {
                "none" -> {
                    obj.remove("tool_choice")
                    obj.remove("tools")
                    obj.remove("functions")
                }
                "auto", "required" -> obj.addProperty("tool_choice", type)
                "function" -> {
                    val name = choice.asJsonObject.objOrNull("function")?.get("name")?.asString.orEmpty()
                    obj.addProperty("tool_choice", name.ifEmpty { "auto" })
                }
                else -> obj.remove("tool_choice")
            }
        }
        else -> obj.remove("tool_choice")
    }
}

/** 解析响应体；不是合法 JSON 时返回 null。 */
private fun jsonOf(body: String): JsonObject? =
    runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()

/** 按顺序取第一个能解析成数字的字段（用于 credits / reward_credit 这类可能是字符串的字段）。 */
internal fun JsonObject.firstNumber(vararg keys: String): Double? {
    for (key in keys) {
        val value = get(key) ?: continue
        if (value.isJsonNull) continue
        if (value.isJsonPrimitive) {
            val prim = value.asJsonPrimitive
            if (prim.isNumber) return prim.asDouble
            prim.asString.trim().toDoubleOrNull()?.let { return it }
        }
    }
    return null
}

/** 生成一个小写 UUIDv4（幂等键用，每次请求都要全新）。 */
internal fun uuid4(): String = java.util.UUID.randomUUID().toString()

/** 32 位无连字符随机 hex（工作版模块的 uuidHex 形态：X-Request-ID / X-Conversation-*）。 */
internal fun randomHex32(): String = java.util.UUID.randomUUID().toString().replace("-", "")

/** 16 位随机 hex（X-B3-SpanId）。 */
internal fun randomHex16(): String = randomHex32().substring(0, 16)

/**
 * 国内版：按工作版 buddy2api 的算法从 `prompt_cache_key` 派生稳定的 `X-Conversation-ID`
 * （`sha256("conv|" + key)` 前 16 字节，按 RFC 4122 v4 置位）。
 *
 * 没有 `prompt_cache_key` 时退回 [stableConversationId]（同样是会话稳定的）。
 */
internal fun cnConversationId(body: String): String {
    val key = runCatching {
        JsonParser.parseString(body).asJsonObject.get("prompt_cache_key")?.asString.orEmpty()
    }.getOrDefault("").trim()
    if (key.isEmpty()) return stableConversationId(body).ifEmpty { FALLBACK_CONVERSATION_ID }
    val digest = java.security.MessageDigest.getInstance("SHA-256").digest(("conv|" + key).toByteArray(Charsets.UTF_8))
    val b = digest.copyOfRange(0, 16)
    b[6] = ((b[6].toInt() and 0x0f) or 0x40).toByte()
    b[8] = ((b[8].toInt() and 0x3f) or 0x80).toByte()
    val hex = b.joinToString("") { "%02x".format(it) }
    return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-" +
        "${hex.substring(16, 20)}-${hex.substring(20, 32)}"
}

/**
 * 国内版出站 body：补 `prompt_cache_key`（按账号隔离、同会话稳定）。
 *
 * 工作版 buddy2api 的键形：`b2a-<uid8>-<sha256(uid|conversation)[:8] hex>`。
 * 上游前缀缓存按这个键分桶：同一段 8k 前缀带键命中 ~7808 tok、不带命中 0。
 * 已带非空 `prompt_cache_key` 时原样保留（客户端自己知道复用哪个键）。
 */
internal fun injectCodeBuddyCacheKey(body: String, uid: String): String {
    val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return body
    val existing = obj.get("prompt_cache_key")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty().trim()
    if (existing.isNotEmpty()) return body
    val conversation = conversationOfCodeBuddyBody(obj)
    val uid8 = if (uid.length > 8) uid.substring(0, 8) else uid
    val sum = java.security.MessageDigest.getInstance("SHA-256")
        .digest((uid + "|" + conversation).toByteArray(Charsets.UTF_8))
    val hex8 = sum.joinToString("") { "%02x".format(it) }.substring(0, 16)
    obj.addProperty("prompt_cache_key", "b2a-${uid8.ifEmpty { "-" }}-$hex8")
    return obj.toString()
}

/** 从 body 里找会话线索（显式 conversation_id 等；没有就空串）。 */
private fun conversationOfCodeBuddyBody(obj: JsonObject): String {
    val meta = obj.objOrNull("metadata")
    for (key in listOf("conversation_id", "conversationId")) {
        val v = meta?.get(key)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty().trim()
        if (v.isNotEmpty()) return v
    }
    for (key in listOf("conversation_id", "conversationId", "conversation")) {
        val v = obj.get(key)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty().trim()
        if (v.isNotEmpty()) return v
    }
    return ""
}

/**
 * 把上游响应体整理成一句可读的补充说明。
 *
 * 上游报错时只给 HTTP 状态码是不够的（400 可能是参数、头、或账号状态问题），
 * 必须把 `msg` 或响应原文带出来，用户才能反馈、我们才能定位。
 */
private fun describeBody(body: String): String {
    if (body.isBlank()) return ""
    val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
    val message = obj?.firstString("msg", "message", "desc", "error") ?: ""
    if (message.isNotEmpty()) return "：$message"
    return "：${body.trim().take(160)}"
}


/** UTF-8 文本 → gzip 字节（VSCode 身份的 chat 请求体用；官方扩展 RequestBodyGzip=true）。 */
internal fun gzipUtf8(text: String): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    java.util.zip.GZIPOutputStream(out).use { it.write(text.toByteArray(Charsets.UTF_8)) }
    return out.toByteArray()
}
