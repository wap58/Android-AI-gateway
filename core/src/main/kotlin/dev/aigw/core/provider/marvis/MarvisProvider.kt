package dev.aigw.core.provider.marvis

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonNull
import dev.aigw.core.util.arrayOrNull
import dev.aigw.core.util.objOrNull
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
import dev.aigw.core.provider.StreamFailureChatCall
import dev.aigw.core.provider.StreamingChatCall
import dev.aigw.core.provider.UpstreamError
import dev.aigw.core.provider.WebLoginSupport
import dev.aigw.core.provider.WebLoginTicket
import dev.aigw.core.util.HttpSupport
import dev.aigw.core.util.objOrNull
import dev.aigw.core.util.str
import java.net.HttpURLConnection

/**
 * 腾讯 Marvis（马维斯）供应商。
 *
 * 上游 `yybadaccess.3g.qq.com` 本身就是 OpenAI 兼容的 Chat Completions，
 * 所以这里是**透明转发**：只换鉴权头（`Ual-Access-*` + 每次请求现签的 uskey 票据），
 * 补模型槽位与 tool schema，流式响应按字节转发，不做二次编解码。
 *
 * 登录：QQ / 微信 OAuth（内置 WebView 拦截 `marvis_oauth` 回调拿 code）。
 * 额度：`v3/marvis_get_wallet`（md5 签名）。
 */
class MarvisProvider(
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val hooks: ProviderHooks = ProviderHooks(),
    private val ticketMinter: MarvisTicketMinter = MarvisBeaconTicket,
    private val loginTypeOf: () -> MarvisConstants.LoginType = { MarvisConstants.LoginType.QQ },
    /**
     * 「每请求新 qimei36」备用模式（选项 `freshQimei`）。
     *
     * 2026-12-24 实测规则：一枚 qimei36 只能给一个账号用（一码一号），同码多号立刻被封；
     * 每请求现申请的新码连打可以过（try2223/magpie-marvis-2api 的对照结论）。
     * 代价：每请求多一次 snowflake 往返（约 50–200ms），太频繁可能被 snowflake 限流。
     */
    private val freshQimeiProvider: () -> Boolean = { false },
    /**
     * 统计「除本账号外还有几个账号在用这枚官方 qimei36」。>0 时拒绝保存（一码一号防共用）。
     */
    private val otherQimeiOwners: (qimei36: String, uid: String) -> Int = { _, _ -> 0 },
    /**
     * 工具全量打包开关（选项 `toolsPack`，默认开）。
     *
     * 上游 2026-12-31 起 tools≥3 → 403；2027-01-01 起部分账号 tools 非空就 403，
     * 唯一放行「只有一个名为 invoke_mcp_tool 的工具」。打包 = 全部工具塞进那个别名。
     */
    private val toolsPackProvider: () -> Boolean = { true },
    /**
     * 发送前把 system 折成首条 user 消息（选项 `systemToUser`，默认开）。
     * 上游 2026-12-28 起拒绝任何非空 system（403 4100406）。
     */
    private val systemToUserProvider: () -> Boolean = { true },
    /**
     * 403 兜底：改用官方 Marvis system 模板（选项 `officialSystem`，**默认开**；
     * 对齐 hub 的 official_system_fallback 默认 true。会覆盖调用方人格，只在两级都救不回来时才触发）。
     */
    private val officialSystemProvider: () -> Boolean = { true },
    /**
     * 403 工具被拒时的文本桥接（选项 `toolsBridge`，**默认开**；对齐 hub 的 tools_bridge）。
     * 上游 2027-01-01 起对部分账号「带任何 tools 都 403」→ 去掉 tools 把协议写成文本重发一次。
     */
    private val toolsBridgeProvider: () -> Boolean = { true },
) : Provider, WebLoginSupport {

    override val id: String = MarvisConstants.ID
    override val displayName: String = "腾讯 Marvis"
    override val authKind: AuthKind = AuthKind.WEBVIEW_CALLBACK
    override val capabilities: Set<ProviderCapability> = setOf(ProviderCapability.CREDIT_REFRESH)

    private val auth = MarvisAuth(ticketMinter = ticketMinter, nowMillis = nowMillis)

    /**
     * 续期串行化：refresh_token 一次性轮换，并发刷新会让后到者拿旧 refresh 失败
     * （账号直接变成「登录失效」）。所有刷新路径（请求前/401 重试/后台保鲜）共用这把锁。
     */
    private val refreshLock = Any()

    /**
     * 提前续期窗口：**微信登录的 access_token 只有约 2 小时**（上游 expires_in），
     * 过期后 refresh 也救不回来（refresh 要带旧 accessToken 且上游要求它仍有效）。
     * QQ 的 access_token 30 天，所以只有微信「一天一掉」。
     *
     * 后台保鲜每 60 分钟跑一次 keepAliveCredential：微信只要剩余 < 30 分钟就立刻续期，
     * 保证永远不会踩到「过期后无法续期」的坑。
     */
    internal fun keepAliveWindowMs(type: MarvisConstants.LoginType): Long =
        // ★ 必须大于引擎保鲜任务的间隔（TOKEN_MAINTENANCE_INTERVAL_MINUTES=60 分钟）+ 余量：
        //   窗口若小于 tick，会出现「这次 tick 时还剩 35 分钟（> 30 不算临期）→ 下次 tick 已是 95 分钟，
        //   途中过期」→ 过期后 refresh 也救不回来。90 分钟 = 60 分钟 tick + 30 分钟余量，
        //   微信 token 2 小时有效，每轮 tick 都会续期，永远不会踩到过期。
        if (type == MarvisConstants.LoginType.WECHAT) 90 * 60 * 1000L else 3 * 24 * 60 * 60 * 1000L

    override fun hosts(): List<String> = listOf("yybadaccess.3g.qq.com", "snowflake.qq.com")

    // ------------------------------------------------------------------ 登录

    /** 每次登录生成独立 guid 与 state：上游把登录态绑在登录时的 guid 上。 */
    override fun beginWebLogin(callbackUrl: String, region: String): WebLoginTicket {
        val guid = auth.newGuid()
        val state = auth.newState()
        val type = MarvisConstants.LoginType.from(region.ifEmpty { loginTypeOf().oauth })
        synchronized(pending) { pending[state] = guid to type }
        val loginUrl = auth.authorizeUrl(type, guid, state)
        // 回调地址是上游固定的 `marvis_oauth` 地址（不是本机回环）：WebView 按前缀拦截。
        return WebLoginTicket(state, loginUrl, MarvisConstants.LOGIN_CALLBACK_PREFIX)
    }

    override fun completeWebLogin(callbackUrl: String): ProviderAccount {
        val code = MarvisAuth.extractCode(callbackUrl)
            ?: throw IllegalStateException("回调链接缺少授权码（code）")
        val state = MarvisAuth.stateOf(callbackUrl)
        val pendingPair = synchronized(pending) {
            val byState = state?.let { st -> pending.entries.firstOrNull { it.key == st || it.value.first == st } }
            val picked = byState ?: pending.entries.lastOrNull()
            if (picked == null) null else picked.key to pending.remove(picked.key)!!
        }
        val pair = pendingPair
            ?: throw IllegalStateException("登录会话已失效（未找到本次登录的设备标识），请重新点击登录")
        val guid = pair.second.first
        val type = pair.second.second
        val tokens = auth.exchange(code, state, type, guid)
        // 补昵称/头像（失败不影响登录）
        val profile = runCatching { auth.fetchProfile(tokens, tokens.accessToken) }.getOrNull()
        val filled = if (profile != null && profile.first.isNotBlank()) {
            tokens.copy(nickname = profile.first, avatar = profile.second)
        } else {
            tokens
        }
        return ProviderAccount(
            providerId = id,
            uid = MarvisAccount.uidOf(filled.openid),
            nickname = filled.nickname.ifEmpty { filled.maskedOpenid() },
            secret = filled.toJson(),
        )
    }

    private val pending = LinkedHashMap<String, Pair<String, MarvisConstants.LoginType>>()

    // ------------------------------------------------------------------ 凭证

    private fun accountOf(account: ProviderAccount): MarvisAccount? = MarvisAccount.parse(account.secret)

    override fun importCredentials(raw: String): ProviderAccount? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        // 粘贴的若是完整回调地址：按回调完成登录（需要本次登录的 pending 映射）
        if (MarvisAuth.extractCode(text) != null && (text.contains("code=") || text.startsWith("{"))) {
            return runCatching { completeWebLogin(text) }.getOrNull()
        }
        return null
    }

    override fun refreshAccount(account: ProviderAccount, skewSeconds: Long): ProviderAccount? {
        return synchronized(refreshLock) { refreshLocked(account, skewSeconds) }
    }

    /**
     * 后台保鲜（每 60 分钟被引擎调一次）：按登录类型决定续期窗口。
     *
     * ★ 2026-12-21 用户反馈微信区「一天一掉」、QQ 区不掉：
     *   QQ access_token 30 天，微信只有约 2 小时 → 只靠请求前 300s 窗口刷新的话，
     *   两小时没人用就过期，过期后 refresh 也失败 → 只能重登。这里改成提前窗口续期。
     */
    override fun keepAliveCredential(account: ProviderAccount): ProviderAccount? {
        val cred = accountOf(account) ?: return null
        if (cred.refreshToken.isBlank()) return null
        return synchronized(refreshLock) {
            refreshLocked(account, keepAliveWindowMs(cred.loginType) / 1000L)
        }
    }

    /** 调用方必须已持有 [refreshLock]。 */
    private fun refreshLocked(account: ProviderAccount, skewSeconds: Long): ProviderAccount? {
        val cred = accountOf(account) ?: return null
        var changed = false
        var current = cred
        // 设备指纹缺失时申请（按账号固定，之后固定复用）；已有官方真指纹时不再申请
        if (current.officialQimei36.isEmpty() &&
            !MarvisSnowflake.QIMEI_PATTERN.matches(current.qimei36)
        ) {
            val fresh = runCatching { MarvisSnowflake.obtain(current.openid, current.epoch, nowMillis()) }.getOrNull()
            if (fresh != null) {
                current = current.withQimei(fresh)
                changed = true
            }
        }
        val expiring = current.expiresAt > 0 && current.expiresAt - nowMillis() <= skewSeconds * 1000
        if (expiring || current.accessToken.isBlank()) {
            val r = auth.refresh(current)
            current = current.withTokens(r.accessToken, r.refreshToken, r.expiresAt)
            changed = true
            hooks.onAccountUpdated(account.copy(secret = current.toJson()))
        }
        if (!changed) return null
        return account.copy(secret = current.toJson())
    }

    // ------------------------------------------------------------------ 模型

    override fun listModels(account: ProviderAccount?): ProviderModelCatalogView {
        if (account == null) return ProviderModelCatalogView(emptyList(), fromFallback = false, error = "")
        val models = MarvisConstants.MODELS.map { m ->
            ProviderModel(
                id = m.id,
                name = m.id,
                contextWindow = m.context.toLong(),
                extra = mapOf(
                    "vision" to m.vision.toString(),
                    "reasoning" to m.reasoning.toString(),
                    "slot" to m.slot,
                ),
            )
        }
        return ProviderModelCatalogView(models, fromFallback = false, error = "")
    }

    override fun resolveModel(requested: String): String = MarvisConstants.canonical(requested)

    // ------------------------------------------------------------------ 对话

    override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall {
        var cred = accountOf(account) ?: return FailedChatCall(401, "Marvis 凭证无法解析")
        val root = runCatching { JsonParser.parseString(openAiBody).asJsonObject }.getOrNull()
            ?: return FailedChatCall(400, "请求体不是合法 JSON")
        val streaming = root.get("stream")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false
        val requested = root.str("model")
        val slot = MarvisConstants.canonical(requested)

        // 请求体适配：模型槽位 + tool schema 补齐 + 身份句改写（上游 4100406 内容过滤）
        var prepared0 = MarvisRequestNormalizer.prepare(root, slot)
        // 原始（未打包/未折叠）体：403 官方 system 模板兜底要用它（hub 同样用 originalJson）
        val originalPrepared = prepared0
        // ★ 2026-12-31 / 2027-01-01 上游两轮收紧（try2223/magpie-marvis-2api 0.5.14 / 0.5.15）：
        //   tools 数量 ≥3 → 403 4100406；随后部分账号「tools 非空就 403」，
        //   唯一放行的是「只有一个工具且名为 invoke_mcp_tool」→ 全量打包进唯一别名。
        var toolsPacked = false
        if (toolsPackProvider() && prepared0.has("tools")) {
            val tools = prepared0.get("tools")?.takeIf { it.isJsonArray }?.asJsonArray
            val packed = MarvisToolPack.packTools(tools)
            if (packed.packed) {
                val copy = JsonObject()
                prepared0.entrySet().forEach { (k, v) -> copy.add(k, if (k == "tools") packed.tools else v) }
                prepared0 = copy
                toolsPacked = MarvisToolPack.repackHistory(prepared0, packed.packedNames)
                hooks.onLog("Marvis：tools 已全量打包进 invoke_mcp_tool（${packed.packedNames.size} 个工具）")
            }
        }
        // ① 发送前清洗（4100406 首行黑名单，2026-12-28 起）：命中 → 本地换成中性句 1，不撞 403
        val sanitized = MarvisFirstLineGuard.sanitize(prepared0)
        var prepared = sanitized ?: prepared0
        if (sanitized != null) hooks.onLog("Marvis：system 首行命中上游黑名单，已本地替换为通用句")
        // ★ 0.5.12：上游 12-28 起对非空 system 直接 403 → 发送前就把 system 折成首条 user（默认开）
        //   折叠时垫 DEEPEN_PREFIX 一行：把原 system 第一句顶到第二行（上游若把首行黑名单扩到
        //   任何消息的首行，这一行能挡住；对齐 try2223 0.5.12 的 foldSystemToUser）。
        if (systemToUserProvider()) {
            MarvisFirstLineGuard.systemToUser(prepared, MarvisFirstLineGuard.DEEPEN_PREFIX)?.let {
                prepared = it
                hooks.onLog("Marvis：system 已折成首条 user 消息（system_to_user）")
            }
        }
        @Suppress("UNUSED_VARIABLE") val packedFlag = toolsPacked

        // 设备指纹：
        //   ① 选项 `freshQimei` 开 → 忽略固定值，每次随机 MAC 现申请一枚（一码一号的备用方案）；
        //   ② 官方客户端真指纹（officialQimei36）→ 账号缓存 → snowflake 申请（旧兜底）
        val qimei = if (freshQimeiProvider()) {
            runCatching { MarvisSnowflake.obtain(cred.openid, cred.epoch, nowMillis(), randomMac = true) }.getOrNull()
        } else {
            qimei36For(cred)
                ?: runCatching { MarvisSnowflake.obtain(cred.openid, cred.epoch, nowMillis()) }.getOrNull()
        } ?: return FailedChatCall(503, "设备指纹（qimei36）申请失败：没有设备指纹就无法签出上游认可的 uskey")

        var refreshed = false
        var workBody = prepared
        var bodyText = workBody.toString()
        var attempt = 0
        var phase = 0
        var officialTried = false
        var bridgeTried = false
        var bridged = false
        while (attempt < 6) {
            attempt++
            val headers = try {
                auth.llmHeaders(cred, cred.accessToken, slot, qimei)
            } catch (e: Exception) {
                return FailedChatCall(503, e.message ?: "设备指纹出票失败")
            }
            val conn = try {
                HttpSupport.open(
                    url = MarvisConstants.BASE + MarvisConstants.CHAT_PATH,
                    method = "POST",
                    headers = headers,
                    body = bodyText,
                    connectTimeoutMs = MarvisConstants.CONNECT_TIMEOUT_MS,
                    readTimeoutMs = MarvisConstants.READ_TIMEOUT_MS,
                    allowCompression = false,
                )
            } catch (e: Exception) {
                return FailedChatCall(0, e.message ?: "连接失败")
            }
            val status = try {
                conn.responseCode
            } catch (e: Exception) {
                conn.disconnect()
                return FailedChatCall(0, e.message ?: "连接失败")
            }
            if (status in 200..299) {
                val contentType = conn.contentType.orEmpty()
                if (bridged) {
                    // 文本桥接响应：正文里是 <tool_call> 块 → 还原成标准 tool_calls；客户端要流式就合成 SSE
                    val (text, fullyRead) = runCatching { HttpSupport.readLimitedTracked(conn.inputStream) }
                        .getOrDefault("" to false)
                    HttpSupport.release(conn, fullyRead)
                    val obj = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
                        ?: return FailedChatCall(200, text.take(200))
                    val bridgedResult = runCatching {
                        MarvisToolBridge.applyBridgeCalls(obj)
                        if (streaming) {
                            StreamingChatCall(
                                status,
                                MarvisToolBridge.jsonToSse(obj, slot).byteInputStream(Charsets.UTF_8),
                            ) { conn.disconnect() }
                        } else {
                            AggregatedChatCall(status, obj.toString())
                        }
                    }
                    return bridgedResult.fold(
                        onSuccess = { it },
                        onFailure = { e ->
                            hooks.onLog("Marvis 桥接解析失败：${e.javaClass.simpleName}: ${e.message} @ ${e.stackTrace.firstOrNull()}")
                            FailedChatCall(200, "桥接还原失败：${e.message}")
                        },
                    )
                }
                if (contentType.contains("event-stream", ignoreCase = true)) {
                    if (streaming) {
                        val tracked = HttpSupport.tracked(conn.inputStream)
                        // 2027-01-01：上游模型会往 delta.content 里吐 DSML 工具语法（<｜｜DSML｜｜ invoke>…）和
                        // 未闭合的 <tool_call>，客户端原样显示成乱码。这里在 SSE 层把正文里的这些标记抠掉。
                        val sseSan = MarvisSseSanitizer()
                        val cleaned = LineTransformStream(
                            source = tracked,
                            transform = { line ->
                                val segs = sseSan.handle(line)
                                segs.map { if (it.endsWith("\n")) it else it + "\n" }
                            },
                        )
                        if (toolsPackProvider()) {
                            // 流式拆包：别名 tool_call 攒齐后拆回原工具名（其余行原样）
                            val unpacker = MarvisToolUnpacker()
                            val transformed = LineTransformStream(
                                source = cleaned,
                                transform = { line ->
                                    if (line.startsWith("data:")) unpacker.handle(line) else listOf(line + "\n")
                                },
                                onFinish = { unpacker.finish() },
                            )
                            return StreamingChatCall(status, transformed) {
                                runCatching { transformed.close() }
                                HttpSupport.streamingCloser(conn, tracked)()
                            }
                        }
                        return StreamingChatCall(status, cleaned, HttpSupport.streamingCloser(conn, tracked))
                    }
                    val aggregated = runCatching { OpenAiSseAggregator.aggregate(conn.inputStream, slot) }.getOrDefault("")
                    HttpSupport.release(conn, true)
                    if (aggregated.isBlank() || OpenAiSseAggregator.isEmptyCompletion(aggregated)) {
                        return StreamFailureChatCall(status, UpstreamError(ErrorKind.SERVER, "上游返回了空回复"))
                    }
                    return AggregatedChatCall(status, if (toolsPackProvider()) unpackAggregated(aggregated) else aggregated)
                }
                val (text, fullyRead) = runCatching { HttpSupport.readLimitedTracked(conn.inputStream) }
                    .getOrDefault("" to false)
                HttpSupport.release(conn, fullyRead)
                if (text.isBlank()) {
                    return StreamFailureChatCall(status, UpstreamError(ErrorKind.SERVER, "上游返回了空回复"))
                }
                val unpackedText = if (toolsPackProvider()) unpackAggregated(text) else text
                if (streaming) {
                    return StreamingChatCall(
                        status,
                        OpenAiSseAggregator.completionAsSse(unpackedText).byteInputStream(Charsets.UTF_8),
                    ) { conn.disconnect() }
                }
                return AggregatedChatCall(status, unpackedText)
            }
            val (errText, fullyRead) = runCatching { HttpSupport.readLimitedTracked(conn.errorStream) }
                .getOrDefault("" to false)
            HttpSupport.release(conn, fullyRead)
            // 401 / 登录态过期 → 串行续期后重试一次（不再递归 openChat，避免 401 死循环）
            if (!refreshed && (status == 401 || errText.contains("4100403") || errText.contains("登录态过期"))) {
                refreshed = true
                val r = synchronized(refreshLock) { runCatching { auth.refresh(cred) }.getOrNull() }
                if (r != null) {
                    val updated = cred.withTokens(r.accessToken, r.refreshToken, r.expiresAt)
                    hooks.onAccountUpdated(account.copy(secret = updated.toJson()))
                    cred = updated
                    continue
                }
            }
            // 403 4100406「非法请求」= 上游「客户端身份开场白」精确串拦截（2026-12-28 起）：
            //   ② 换另一句中性句重试一次（与 ① 不同句）
            //   ③ 还不行 → system 摘出来变成首条 user 消息再试一次
            // 403 4100406「非法请求」：先走「换句 → 折 system」两级，再走官方 system 模板兜底。
            // ★ 0.5.13：官方模板（前 3529 字逐字原文）**默认开**（hub 的 official_system_fallback
            //   默认 true）；折叠后（已无 system）仍 403 时用它重试一次。
            if (status == 403 && (errText.contains("4100406") || errText.contains("非法请求")) && phase < 2) {
                // 逐级尝试：② 换另一句中性句 → ③ system 降级成首条 user。某一级「不改就换下一级」。
                var advanced = false
                while (phase < 2 && !advanced) {
                    phase++
                    val next: JsonObject? = if (phase == 1) {
                        val cur = MarvisFirstLineGuard.currentFirstLine(workBody)
                        if (cur != MarvisFirstLineGuard.SANITIZE_TEXT && cur != MarvisFirstLineGuard.RETRY_TEXT) {
                            MarvisFirstLineGuard.rewriteFirstLine(workBody, MarvisFirstLineGuard.RETRY_TEXT)
                        } else null
                    } else {
                        MarvisFirstLineGuard.systemToUser(workBody)
                    }
                    if (next != null) {
                        workBody = next
                        bodyText = next.toString()
                        advanced = true
                        hooks.onLog(
                            if (phase == 1) "Marvis 403 非法请求：已把 system 首行换成另一句中性句重试（fallback=retried）"
                            else "Marvis 403 非法请求：已把 system 降级为首条 user 消息重试（fallback=retried_system_to_user）",
                        )
                    }
                }
                if (advanced) continue
            }
            // 两级都推进不下去（或已试完）仍 403 → 官方 system 模板兜底重试一次（默认开）
            if (status == 403 && (errText.contains("4100406") || errText.contains("非法请求")) &&
                !officialTried && officialSystemProvider()
            ) {
                officialTried = true
                // 用**原始（未折叠）**体 + 官方模板 system（hub: withOfficialSystemFallback(originalJson)）
                val withOfficial = MarvisOfficialSystem.apply(originalPrepared)
                if (withOfficial != null) {
                    workBody = withOfficial
                    bodyText = withOfficial.toString()
                    hooks.onLog("Marvis 403：已改用官方 system 模板重试（official_system_fallback）")
                    continue
                }
            }
            // ★ 2027-01-01：上游对部分受限账号「带任何 tools（连唯一 invoke_mcp_tool）都 403」→
            //   文本桥接（PR #52 tool-bridge）：去掉 tools 重发一次，把工具协议写成文本；
            //   上游强制非流式 + 官方 system 模板，回来再把 <tool_call> 还原成 tool_calls。
            if (status == 403 && (errText.contains("4100406") || errText.contains("非法请求")) &&
                !bridgeTried && toolsBridgeProvider()
            ) {
                val toolsArr = originalPrepared.get("tools")?.takeIf { it.isJsonArray }?.asJsonArray
                if (toolsArr != null && toolsArr.size() > 0) {
                    bridgeTried = true
                    val bridgeBody = runCatching {
                        MarvisToolBridge.buildToolBridgeBody(
                            originalPrepared, toolsArr, MarvisOfficialSystem.text(),
                        )
                    }.getOrElse { e ->
                        hooks.onLog("Marvis 桥接构造失败：${e.javaClass.simpleName}: ${e.message} @ ${e.stackTrace.firstOrNull()}")
                        null
                    }
                    if (bridgeBody != null) {
                        workBody = bridgeBody
                        bodyText = bridgeBody.toString()
                        bridged = true
                        hooks.onLog("Marvis 403 非法请求：tools 被拒 → 已改用文本桥接重试（tools_bridge）")
                        continue
                    }
                }
            }
            return FailedChatCall(status, errText)
        }
        return FailedChatCall(0, "Marvis 请求失败（重试耗尽）")
    }

    /**
     * 换一台「设备」：epoch +1，丢掉 qimei36 缓存（下一次请求按新 MAC 重新申请指纹、出新票）。
     *
     * 对照参考实现 `rotateDevice`：同一个 qimei36 被上游判过风控后继续用，换票也没用；
     * 换一枚设备码再试才有机会解除。返回新的 secret（UI 侧走 updateAccountSecret 落盘）。
     */
    fun rotateDevice(secret: String): String? {
        val cred = MarvisAccount.parse(secret) ?: return null
        // 换「设备代号」只对 snowflake 派生的虚拟设备有意义；官方真指纹是硬件绑定的，换不掉，
        // 调换设备对官方指纹反而无效（还会把有用的指纹清掉）→ 保留 officialQimei36
        val next = cred.withEpoch(cred.epoch + 1).copy(
            officialQimei36 = cred.officialQimei36,
        )
        return next.toJson()
    }

    /** 取账号可用指纹：官方真指纹优先，其次账号缓存（需符合 qimei36 格式）。 */
    private fun qimei36For(cred: MarvisAccount): String? =
        // 官方值是宽松 36 位 hex；账号缓存是 snowflake 派生的严格形态
        cred.officialQimei36.takeIf { MarvisSnowflake.OFFICIAL_QIMEI_PATTERN.matches(it) }
            ?: cred.qimei36.takeIf { MarvisSnowflake.QIMEI_PATTERN.matches(it) }

    override fun performAction(account: ProviderAccount, action: String, payload: JsonObject): ProviderActionResult {
        if (action == MarvisConstants.ACTION_SET_QIMEI) {
            val value = payload.str("qimei36").trim()
            if (!MarvisSnowflake.OFFICIAL_QIMEI_PATTERN.matches(value)) {
                return ProviderActionResult.failure("设备指纹格式不对：需要 36 位十六进制（官方客户端 getQimei 返回的那串）")
            }
            val cred = MarvisAccount.parse(account.secret) ?: return ProviderActionResult.failure("凭证无法解析")
            // 一码一号：同一枚官方指纹不允许挂到第二个账号（共用会立刻被上游封，且连坐）
            val owners = otherQimeiOwners(value, account.uid)
            if (owners > 0) {
                return ProviderActionResult.failure(
                    "这枚 qimei36 已被另外 $owners 个账号使用：一码一号，同一个码多账号共用会立刻被上游风控封号。" +
                        "请给每个账号配各自的官方指纹（在另一台机器上取一枚），或清空此账号的官方指纹改用「每请求新指纹」。",
                )
            }
            val next = cred.withOfficialQimei(value)
            hooks.onAccountUpdated(account.copy(secret = next.toJson()))
            return ProviderActionResult.success("已保存官方设备指纹，请重试对话")
        }
        if (action != MarvisConstants.ACTION_ROTATE_DEVICE) return ProviderActionResult.unsupported(action)
        val next = rotateDevice(account.secret) ?: return ProviderActionResult.failure("凭证无法解析")
        hooks.onAccountUpdated(account.copy(secret = next))
        return ProviderActionResult.success("已更换设备指纹（第 ${MarvisAccount.parse(next)?.epoch} 台设备），请重试对话")
    }

    /** 非流式响应里的别名 tool_call 拆回原工具名；顺带把正文里的 DSML / <tool_call> 乱码清掉。 */
    internal fun unpackAggregated(text: String): String {
        val obj = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return text
        var changed = MarvisToolPack.unpackJson(obj)
        // 2027-01-01：上游会往 content 里写 DSML 语法（<｜<｜place▁holder▁no▁572｜>｜ invoke>…）或未闭合 <tool_call>，
        // 客户端当成正文显示 → 乱码。这里解析成真 tool_calls（能解析的）或整段剥掉。
        val choices = obj.arrayOrNull("choices")
        if (choices != null) {
            for (c in choices) {
                val choice = c.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val msg = choice.objOrNull("message") ?: continue
                val contentEl = msg.get("content") ?: continue
                if (!(contentEl.isJsonPrimitive && contentEl.asJsonPrimitive.isString)) continue
                val text0 = contentEl.asString
                if (!MarvisToolBridge.hasDsml(text0) && !text0.contains("<tool_call")) continue
                val (callsAll, rest) = MarvisToolBridge.parseBridgedToolCalls(text0)
                // 过滤掉「解析失败」占位（__unparsed__）——这是 2027-01-01 自查发现的 bug：
                // 之前直接把它当工具名发出去，客户端会收到一个叫 __unparsed__ 的非法 tool_call。
                val calls = callsAll.filter { it.name != MarvisToolBridge.UNPARSED_MARK }
                if (calls.isNotEmpty() && (msg.arrayOrNull("tool_calls")?.size() ?: 0) == 0) {
                    val arr = JsonArray()
                    for (call in calls) {
                        arr.add(JsonObject().apply {
                            addProperty("id", "call_" + java.util.UUID.randomUUID().toString().replace("-", "").take(24))
                            addProperty("type", "function")
                            add("function", JsonObject().apply {
                                addProperty("name", call.name)
                                addProperty("arguments", call.args.toString())
                            })
                        })
                    }
                    msg.add("tool_calls", arr)
                    if (rest.isEmpty()) msg.add("content", JsonNull.INSTANCE) else msg.addProperty("content", rest)
                    choice.addProperty("finish_reason", "tool_calls")
                    changed = true
                } else {
                    val cleaned = MarvisToolBridge.stripDsml(text0).trim()
                    if (cleaned != text0) {
                        if (cleaned.isEmpty()) msg.add("content", JsonNull.INSTANCE)
                        else msg.addProperty("content", cleaned)
                        changed = true
                    }
                }
            }
        }
        return if (changed) obj.toString() else text
    }

    override fun classify(status: Int, body: String): UpstreamError {
        val message = runCatching {
            val o = JsonParser.parseString(body).asJsonObject
            o.objOrNull("error")?.str("message")?.ifEmpty { null }
                ?: o.str("message").ifEmpty { null }
                ?: o.str("msg").ifEmpty { null }
        }.getOrNull().orEmpty()
        return when {
            status == 401 || body.contains("4100403") || body.contains("登录态过期") ->
                UpstreamError(ErrorKind.SESSION_DEAD, message.ifEmpty { "登录态已过期，请重新登录" })
            body.contains("4100404") || body.contains("风控拦截") ->
                // 账号级风控：冷却该账号 60 秒（换号有效，同号重试只会加重拦截）
                UpstreamError(
                    ErrorKind.SOFT_RATE,
                    message.ifEmpty { "上游风控拦截（4100404），该账号已暂停 60 秒" },
                    accountCooldownMs = MarvisConstants.RISK_COOLDOWN_MS,
                )
            body.contains("4100406") ->
                UpstreamError(ErrorKind.CLIENT, message.ifEmpty { "上游内容过滤拒绝（4100406）" })
            status == 429 || body.contains("3000101") ->
                UpstreamError(ErrorKind.SOFT_RATE, message.ifEmpty { "触发限流，请稍后再试" })
            status == 402 || body.contains("quota") && body.contains("exhausted") ->
                UpstreamError(ErrorKind.QUOTA, message.ifEmpty { "额度不足" })
            status in 500..599 -> UpstreamError(ErrorKind.SERVER, message.ifEmpty { "上游 $status" })
            else -> UpstreamError(ErrorKind.CLIENT, message.ifEmpty { "HTTP $status" })
        }
    }

    // ------------------------------------------------------------------ 额度

    override fun creditInfo(account: ProviderAccount): CreditInfo? {
        val cred = accountOf(account) ?: return null
        return runCatching {
            val w = auth.wallet(cred, cred.accessToken)
            CreditInfo(
                balance = w.available,
                known = w.total > 0 || w.available > 0,
                detail = "总额 ${w.total}，已用 ${w.used}" +
                    if (w.frozen > 0) "，冻结 ${w.frozen}" else "",
            )
        }.onFailure {
            hooks.onLog("Marvis 额度查询失败（${account.nickname}）：${it.message}")
        }.getOrNull()
    }
}

/**
 * 请求体适配（对齐 marvis-gateway 的 `RequestNormalizer`）：
 *  - 客户端传真实模型名 → 换成上游槽位名
 *  - 补齐 tools[].function.parameters 的 `type: "object"`（上游校验很严，缺一个就 400）
 *  - 空 `tools` 整键删除
 *  - system / developer 里的英文身份句换成中性中文句（上游内容过滤会拦）
 */
object MarvisRequestNormalizer {

    fun prepare(root: JsonObject, slot: String): JsonObject {
        var body = root
        val requested = root.str("model")
        if (requested.isNotEmpty() && requested != slot) {
            body = JsonObject().also { out -> root.entrySet().forEach { (k, v) -> out.add(k, v) } }
                .apply { addProperty("model", slot) }
        }
        val toolsEl = body.get("tools")
        if (toolsEl != null && toolsEl.isJsonArray) {
            val tools = toolsEl.asJsonArray
            if (tools.size() == 0) {
                val copy = JsonObject()
                body.entrySet().forEach { (k, v) -> if (k != "tools") copy.add(k, v) }
                body = copy
            } else {
                val normalized = normalizeTools(tools)
                if (normalized !== tools) {
                    val copy = JsonObject()
                    body.entrySet().forEach { (k, v) -> copy.add(k, if (k == "tools") normalized else v) }
                    body = copy
                }
            }
        }
        // 请求历史清洗：客户端回传的历史里可能带着上游吐过的 DSML / <tool_call> 乱码
        // （2027-01-01 实测 14 条请求全带）。不清掉，上游会继续照着学（而且用户界面一直显示乱码）。
        if (MarvisToolBridge.sanitizeHistory(body)) {
            body = JsonObject().also { out -> body.entrySet().forEach { (k, v) -> out.add(k, v) } }
        }
        return IdentityRewriter.rewriteMessages(body)
    }

    private fun normalizeTools(tools: JsonArray): JsonArray {
        var changed = false
        val out = JsonArray()
        for (el in tools) {
            val tool = runCatching { el.asJsonObject }.getOrNull()
            val function = tool?.objOrNull("function")
            val parameters = function?.get("parameters")
            if (tool == null || function == null || parameters == null) {
                out.add(el)
                continue
            }
            val filled = withObjectType(parameters)
            if (filled === parameters) {
                out.add(el)
                continue
            }
            changed = true
            val newFn = JsonObject()
            function.entrySet().forEach { (k, v) -> newFn.add(k, if (k == "parameters") filled else v) }
            val newTool = JsonObject()
            tool.entrySet().forEach { (k, v) -> newTool.add(k, if (k == "function") newFn else v) }
            out.add(newTool)
        }
        return if (changed) out else tools
    }

    private fun withObjectType(element: com.google.gson.JsonElement): com.google.gson.JsonElement {
        if (element.isJsonArray) {
            val arr = element.asJsonArray
            var changed = false
            val out = JsonArray()
            for (it in arr) {
                val next = withObjectType(it)
                if (next !== it) changed = true
                out.add(next)
            }
            return if (changed) out else element
        }
        if (element.isJsonObject) {
            val obj = element.asJsonObject
            var changed = false
            val out = JsonObject()
            for ((key, value) in obj.entrySet()) {
                val next = withObjectType(value)
                if (next !== value) changed = true
                out.add(key, next)
            }
            if (out.has("properties") && !out.has("type")) {
                out.addProperty("type", "object")
                changed = true
            }
            return if (changed) out else element
        }
        return element
    }
}

/**
 * 身份句改写（对齐 marvis-gateway 的 `IdentityRewriter`）：
 * 上游内容过滤实测会拦 system / developer 角色里的英文身份句（4100406）。
 * 只换身份本体，其它内容一字不动。
 */
object IdentityRewriter {

    const val NEUTRAL_IDENTITY = "你是运行在开发者终端里的编程助手"

    private val IDENTITY_SENTENCE = Regex(
        """(?:You\s+are|You['’]re|I\s+am|I['’]m|This\s+is)\s+""" +
            """(?!Claude\s+Code['’]s)([^,.;!?。！？；\n]{1,120})(?!['’]s)""" +
            """(?=\s*(?:,|[.:;!?。！？；]|$))""",
        RegexOption.IGNORE_CASE,
    )

    private val IDENTITY_MARK = Regex(
        """claude|codex|anthropic|openai|chatgpt|gpt-\d|gemini|copilot|cursor|windsurf""" +
            """|deepseek\s+harness|ai\s+coding\s+assistant|minis""",
        RegexOption.IGNORE_CASE,
    )

    private val REWRITE_ROLES = setOf("system", "developer")

    fun rewriteText(text: String): String? {
        if (text.isEmpty()) return null
        var changed = false
        val out = IDENTITY_SENTENCE.replace(text) { match ->
            val head = match.groupValues.getOrNull(1).orEmpty()
            if (!IDENTITY_MARK.containsMatchIn(head)) return@replace match.value
            changed = true
            NEUTRAL_IDENTITY
        }
        return if (changed) out else null
    }

    fun rewriteMessages(root: JsonObject): JsonObject {
        val messagesEl = root.get("messages") ?: return root
        if (!messagesEl.isJsonArray) return root
        val messages = messagesEl.asJsonArray
        var rewritten = false
        val out = JsonArray()
        for (el in messages) {
            val msg = runCatching { el.asJsonObject }.getOrNull()
            if (msg == null || msg.str("role") !in REWRITE_ROLES || !msg.has("content")) {
                out.add(el)
                continue
            }
            val content = msg.get("content")!!
            val next = rewriteContent(content)
            if (next == null) {
                out.add(el)
            } else {
                rewritten = true
                val copy = JsonObject()
                msg.entrySet().forEach { (k, v) -> copy.add(k, if (k == "content") next else v) }
                out.add(copy)
            }
        }
        if (!rewritten) return root
        val result = JsonObject()
        root.entrySet().forEach { (k, v) -> result.add(k, if (k == "messages") out else v) }
        return result
    }

    private fun rewriteContent(content: com.google.gson.JsonElement): com.google.gson.JsonElement? {
        if (content.isJsonPrimitive && content.asJsonPrimitive.isString) {
            val next = rewriteText(content.asString) ?: return null
            return com.google.gson.JsonPrimitive(next)
        }
        if (content.isJsonArray) {
            val arr = content.asJsonArray
            var changed = false
            val out = JsonArray()
            for (part in arr) {
                val obj = runCatching { part.asJsonObject }.getOrNull()
                val textEl = obj?.get("text")?.takeIf { it.isJsonPrimitive }
                val next = if (obj != null && textEl != null) rewriteText(textEl.asString) else null
                if (obj == null || textEl == null || next == null) {
                    out.add(part)
                    continue
                }
                changed = true
                val copy = JsonObject()
                obj.entrySet().forEach { (k, v) -> copy.add(k, if (k == "text") com.google.gson.JsonPrimitive(next) else v) }
                out.add(copy)
            }
            if (changed) return out
        }
        return null
    }
}
