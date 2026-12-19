package dev.aigw.core.provider.doubaowork

import com.google.gson.JsonArray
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
import dev.aigw.core.provider.ACTION_CHECKIN
import dev.aigw.core.provider.ProviderActionResult
import dev.aigw.core.provider.ProviderHooks
import dev.aigw.core.provider.ProviderModelCatalogView
import dev.aigw.core.provider.StreamingChatCall
import dev.aigw.core.provider.UpstreamError
import dev.aigw.core.util.HttpSupport
import java.io.InputStream

/**
 * 豆包工作（Doubao Work，www.doubao.com 电脑版）对话反代。
 *
 * 协议与实现对照 `niyouqianma/doubaowork2api`（Python v1.0.0）与
 * `ProvidersPlugin/Agent2Providers` 的 `wasm/doubaowork`（Rust）。
 *
 * ## 凭证
 * 一个 Cookie（`sessionid`/`sessionid_ss` 必需）+ `deviceId`/`webId`。
 * 缺 `deviceId` 时首次请求向 `/alice/user/launch` 取 `data.config.web_id` 补齐（与插件一致）。
 *
 * ## 对话
 * `POST {BASE}/chat/completion?<query>`，SSE 事件 → OpenAI chunk。
 * 上游是「一整个 prompt 字符串」的协议，tools 走**提示词桥**（模型回 JSON 信封）。
 *
 * ## 模型
 * 目录优先实时拉 `/alice/slot/action_bar_v3/brief_list`；失败用内置表兜底。
 */
class DoubaoWorkProvider(
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val hooks: ProviderHooks = ProviderHooks(),
) : Provider {

    private fun log(text: String) = hooks.onLog(text)

    override val id: String = ID
    override val displayName: String = "豆包工作"
    override val authKind: AuthKind = AuthKind.NONE

    /**
     * 额度查询 + 每日签到（签到通过宿主 WebView 打开官方活动页完成，
     * 与任务中心原来的豆包签到是同一套 [DoubaoCheckin] 脚本）。
     */
    override val capabilities: Set<ProviderCapability> = setOf(
        ProviderCapability.CREDIT_REFRESH,
        ProviderCapability.CHECKIN,
    )

    override fun supportsAction(account: ProviderAccount, action: String): Boolean =
        action == ACTION_CHECKIN

    /**
     * 每日签到：委托宿主 WebView 跑官方活动页脚本（[ProviderHooks.onWebViewClaim]；
     * app 层按 providerId 分派到 PageTasks.doubaoCheckin，token 位传 cookie）。
     */
    override fun performAction(
        account: ProviderAccount,
        action: String,
        payload: JsonObject,
    ): ProviderActionResult {
        if (action != ACTION_CHECKIN) return ProviderActionResult.unsupported(action)
        val cred = credentialOf(account) ?: return ProviderActionResult.failure("凭证无法解析")
        if (!cred.hasSession) return ProviderActionResult.failure("缺少豆包登录 Cookie（sessionid）")
        val r = hooks.onWebViewClaim(ID, account.uid, cred.cookie)
        return if (r.ok) {
            ProviderActionResult(
                ok = true,
                message = r.message.ifEmpty { "签到成功" },
                amount = r.points,
                total = r.points,
                kind = if (r.message.startsWith("签到成功")) "claimed" else "already",
            )
        } else {
            ProviderActionResult.failure(r.message.ifEmpty { "豆包签到失败" })
        }
    }

    override fun hosts(): List<String> = listOf("doubao.com", "www.doubao.com", "mcs.doubao.com")

    // ------------------------------------------------------------------ 凭证

    private fun credentialOf(account: ProviderAccount): DoubaoWorkCredential? =
        DoubaoWorkCredential.parse(account.secret)

    override fun importCredentials(raw: String): ProviderAccount? {
        val cred = DoubaoWorkCredential.parse(raw) ?: return null
        val uid = cred.accountId.ifEmpty { "db_" + cred.cookie.hashCode().toString(16) }
        return ProviderAccount(
            providerId = ID,
            uid = uid,
            nickname = cred.nickname.ifEmpty { "豆包工作" },
            secret = cred.let { c ->
                JsonObject().apply {
                    addProperty("cookie", c.cookie)
                    if (c.deviceId.isNotEmpty()) addProperty("deviceId", c.deviceId)
                    if (c.webId.isNotEmpty()) addProperty("webId", c.webId)
                    if (c.clientVersion.isNotEmpty()) addProperty("clientVersion", c.clientVersion)
                    if (c.userAgent.isNotEmpty()) addProperty("userAgent", c.userAgent)
                }.toString()
            },
        )
    }

    // ------------------------------------------------------------------ 账号状态（设备标识补齐）

    /** uid → 已补齐的设备标识（launch 回填，进程内缓存）。 */
    private val deviceCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()

    /**
     * 确保账号有 deviceId / webId：缺失时向官方启动接口取 `data.config.web_id`。
     *
     * 对照插件 `account.rs`：`launch` 返回 `data.config.web_id`（数字串）→ 同时当 device_id 用。
     */
    private fun ensureDevice(account: ProviderAccount, cred: DoubaoWorkCredential): Pair<String, String> {
        deviceCache[account.uid]?.let { (d, w) ->
            if (d.isNotEmpty()) return d to w
        }
        if (cred.deviceId.isNotEmpty()) {
            val pair = cred.deviceId to cred.webId.ifEmpty { cred.deviceId }
            deviceCache[account.uid] = pair
            return pair
        }
        // 走 launch 取 web_id
        val launch = runCatching { metadataPost(cred, DoubaoWorkConstants.PATH_LAUNCH, "{}", "launch") }.getOrNull()
        val webId = launch?.let { o ->
            val data = o.get("data")?.takeIf { it.isJsonObject }?.asJsonObject ?: return@let ""
            val cfg = data.get("config")?.takeIf { it.isJsonObject }?.asJsonObject
            cfg?.get("web_id")?.takeIf { it.isJsonPrimitive }?.asString
                ?: data.get("web_id")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        }.orEmpty()
        val device = webId.ifEmpty { syntheticDeviceId(account.uid) }
        log("豆包工作 deviceId 补齐（${account.nickname}）：${if (webId.isNotEmpty()) "launch" else "本地合成"}")
        deviceCache[account.uid] = device to device
        return device to device
    }

    private fun syntheticDeviceId(uid: String): String {
        // 18 位数字（上游按数字串校验）
        val h = java.security.MessageDigest.getInstance("SHA-256").digest(uid.toByteArray())
        var n = 0L
        for (i in 0 until 8) n = (n * 31 + (h[i].toInt() and 0xff)) % 9_000_000_000_000_000_000L
        return (n.coerceAtLeast(1_000_000_000_000_000_000L)).toString()
    }

    // ------------------------------------------------------------------ 模型

    private class CatalogCache(val models: List<ProviderModel>, val botId: String, val at: Long)

    private val catalogs = java.util.concurrent.ConcurrentHashMap<String, CatalogCache>()

    override fun invalidateModelCache() {
        catalogs.clear()
    }

    override fun listModels(account: ProviderAccount?): ProviderModelCatalogView {
        if (account == null) {
            // ★ 没有账号**不出任何模型**（2026-12-19 用户指出：无账号却列出一堆
            //   「缓存」的豆包模型，还标「失败：没有可用账号」，容易被当成能用）。
            //   约定与 CodeBuddy / 小浣熊 / 灵犀一致：空目录 + 无 error。
            return ProviderModelCatalogView(models = emptyList(), fromFallback = false, error = "")
        }
        val cred = credentialOf(account) ?: return ProviderModelCatalogView(builtinModels(), true, "凭证无法解析")
        val cached = catalogs[account.uid]
        if (cached != null && nowMillis() - cached.at < MODEL_TTL_MS) {
            return ProviderModelCatalogView(cached.models, fromFallback = false, error = "")
        }
        return try {
            val (models, botId) = fetchModels(account, cred)
            if (models.isEmpty()) {
                ProviderModelCatalogView(builtinModels(), true, "")
            } else {
                catalogs[account.uid] = CatalogCache(models, botId, nowMillis())
                ProviderModelCatalogView(models, false, "")
            }
        } catch (e: Exception) {
            log("豆包工作模型目录拉取失败：${e.message}")
            ProviderModelCatalogView(builtinModels(), true, "")
        }
    }

    private fun builtinModels(): List<ProviderModel> = DoubaoWorkConstants.BUILTIN_MODELS.map { s ->
        ProviderModel(
            id = s.id, name = s.name, contextWindow = s.contextWindow,
            extra = buildMap {
                put("desc", s.description)
                put("price", s.price)
                put("vision", s.imageInput.toString())
                put("reasoning", (s.reasoningLevels.isNotEmpty()).toString())
                if (s.reasoningLevels.isNotEmpty()) put("reasoningLevels", s.reasoningLevels.joinToString(","))
            },
        )
    }

    /**
     * 拉实时目录（`/alice/slot/action_bar_v3/brief_list`），同时得到账号的 `bot_id`。
     *
     * 解析逻辑对照 `live_catalog.parse_models`：在响应树里找带 `model_item_key` 的节点。
     */
    private fun fetchModels(account: ProviderAccount, cred: DoubaoWorkCredential): Pair<List<ProviderModel>, String> {
        val (device, webId) = ensureDevice(account, cred)
        val launch = runCatching { metadataPost(cred, DoubaoWorkConstants.PATH_LAUNCH, "{}", "models", device, webId) }.getOrNull()
        val botId = launch?.let { o ->
            o.get("data")?.takeIf { it.isJsonObject }?.asJsonObject
                ?.get("assistant_bot_id")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        }.orEmpty().ifEmpty { DoubaoWorkConstants.DEFAULT_BOT_ID }

        val body = JsonObject().apply {
            addProperty("language_code", "zh")
            addProperty("bot_id", botId)
        }
        val resp = metadataPost(cred, DoubaoWorkConstants.PATH_MODELS, body.toString(), "models", device, webId)
            ?: return emptyList<ProviderModel>() to botId
        val found = parseModelTree(resp)
        return found to botId
    }

    /** 递归找 `model_item_key` 节点，返回模型列表（对照 `live_catalog.parse_models`）。 */
    private fun parseModelTree(root: JsonObject): List<ProviderModel> {
        val known = DoubaoWorkConstants.BUILTIN_MODELS.associateBy { it.id }
        val out = LinkedHashMap<String, ProviderModel>()
        val seenDepth = HashSet<Any>()

        fun visit(value: Any?, depth: Int) {
            if (depth > 20 || value == null) return
            when (value) {
                is JsonArray -> value.forEach { visit(it, depth + 1) }
                is JsonObject -> {
                    val cfg = value.get("active_switch_conf")?.takeIf { it.isJsonObject }?.asJsonObject
                    if (cfg != null) {
                        val useV2 = cfg.get("use_menu_conf_v2")?.takeIf { it.isJsonPrimitive }?.asBoolean
                            ?: cfg.get("menu_conf_v2")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false
                        val inner = cfg.get(if (useV2) "menu_conf_v2" else "menu_conf")
                        visit(inner, depth + 1)
                        return
                    }
                    val key = value.get("model_item_key")?.takeIf { it.isJsonPrimitive }?.asString
                    val name = value.get("name")?.takeIf { it.isJsonPrimitive }?.asString
                    if (!key.isNullOrEmpty() && !name.isNullOrEmpty() && key.length <= 160) {
                        val agentMode = value.get("agent_mode")?.takeIf { it.isJsonPrimitive }?.asString
                        val modes = value.get("conversation_mode_list")?.takeIf { it.isJsonArray }?.asJsonArray
                        val modeOk = modes == null || modes.size() == 0 ||
                            modes.any { it.isJsonPrimitive && it.asString in setOf("3", "office", "creation", "work") }
                        if ((agentMode == null || agentMode == "1") && modeOk) {
                            val id = DoubaoWorkConstants.normalizeModel(key)
                            val base = known[id]
                            val extraObj = runCatching {
                                val e = value.get("model_extra_params")
                                when {
                                    e == null || e.isJsonNull -> null
                                    e.isJsonObject -> e.asJsonObject
                                    e.isJsonPrimitive -> JsonParser.parseString(e.asString).asJsonObject
                                    else -> null
                                }
                            }.getOrNull()
                            val window = extraObj?.get("total_window_size")?.takeIf { it.isJsonPrimitive }?.asString?.toLongOrNull()
                                ?: base?.contextWindow ?: 0L
                            if (!out.containsKey(id)) {
                                out[id] = ProviderModel(
                                    id = id,
                                    name = name,
                                    contextWindow = window,
                                    extra = buildMap {
                                        put("desc", "官方目录发现")
                                        put("price", value.get("price_desc")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty())
                                        put("vision", (base?.imageInput ?: true).toString())
                                        put("reasoning", "true")
                                    },
                                )
                            }
                        }
                    }
                    for ((_, v) in value.entrySet()) {
                        if (v.isJsonObject || v.isJsonArray) visit(v, depth + 1)
                    }
                }
            }
        }
        val data = root.get("data") ?: return emptyList()
        visit(data, 0)
        // 官方目录可能少某些内置项，保留内置表里没被官方列出的（避免用户选不到常用模型）
        return out.values.toList()
    }

    override fun resolveModel(requested: String): String {
        val stripped = requested.substringAfterLast('/').trim()
        return DoubaoWorkConstants.normalizeModel(stripped).ifEmpty { DoubaoWorkConstants.DEFAULT_MODEL }
    }

    // ------------------------------------------------------------------ 对话

    override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall {
        val cred = credentialOf(account) ?: return FailedChatCall(401, "凭证无法解析")
        if (!cred.hasSession) return FailedChatCall(401, "缺少豆包登录 Cookie（sessionid）")

        val req = runCatching { JsonParser.parseString(openAiBody).asJsonObject }.getOrNull()
            ?: return FailedChatCall(400, "请求体不是合法 JSON")
        val msgs = req.get("messages")?.takeIf { it.isJsonArray }?.asJsonArray
            ?: return FailedChatCall(400, "缺少 messages")

        val modelId = DoubaoWorkConstants.normalizeModel(
            req.get("model")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty().substringAfterLast('/'),
        ).ifEmpty { DoubaoWorkConstants.DEFAULT_MODEL }
        val streaming = req.get("stream")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false

        // 工具桥：tools 非空时把协议段写进 prompt；模型回复按 JSON 信封解析
        val tools = req.get("tools")?.takeIf { it.isJsonArray }?.asJsonArray
        val toolsArr = if (tools != null && tools.size() > 0) tools else null
        val toolChoice = req.get("tool_choice")?.let {
            when {
                it.isJsonPrimitive -> it.asString
                it.isJsonObject -> it.toString()
                else -> ""
            }
        }.orEmpty()
        val allowedNames: Set<String> = toolsArr?.let { arr ->
            arr.mapNotNull { el ->
                el.takeIf { it.isJsonObject }?.asJsonObject
                    ?.get("function")?.takeIf { it.isJsonObject }?.asJsonObject
                    ?.get("name")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotEmpty() }
            }.toSet()
        } ?: emptySet()
        val toolInstr = if (toolsArr != null) DoubaoWorkProtocol.toolInstructions(toolsArr, toolChoice) else ""

        val prompt = DoubaoWorkProtocol.renderPrompt(msgs, toolInstr)
        val effort = DoubaoWorkConstants.reasoningEffortOf(
            req.get("reasoning_effort")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
        ).let { if (it == 0) DoubaoWorkConstants.reasoningEffortOf("max") else it }

        val (device, webId) = ensureDevice(account, cred)
        val spec = DoubaoWorkConstants.BUILTIN_MODELS.firstOrNull { it.id == modelId }
        val botId = catalogs[account.uid]?.botId ?: DoubaoWorkConstants.DEFAULT_BOT_ID
        val workspace = "/tmp/doubaowork/${account.uid.take(24)}"

        val payload = DoubaoWorkProtocol.buildPayload(
            prompt = prompt,
            modelKey = spec?.upstreamKey ?: modelId,
            reasoningEffort = effort,
            botId = botId,
            deviceId = device,
            deviceName = "DOUBAO-LINUX",
            appId = DoubaoWorkConstants.APP_ID,
            workspace = workspace,
            memoryProfile = spec?.memoryProfile.orEmpty(),
            contextWindow = spec?.contextWindow ?: 0L,
        )

        val url = DoubaoWorkConstants.BASE + DoubaoWorkConstants.PATH_CHAT + "?" +
            DoubaoWorkProtocol.query(cred, device, webId)

        val conn = try {
            HttpSupport.open(
                url = url,
                method = "POST",
                headers = chatHeaders(cred),
                body = payload.toString(),
                connectTimeoutMs = CONNECT_TIMEOUT_MS,
                readTimeoutMs = READ_TIMEOUT_MS,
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
        if (status !in 200..299) {
            val (body, fullyRead) = runCatching { HttpSupport.readLimitedTracked(conn.errorStream) }
                .getOrDefault("" to false)
            HttpSupport.release(conn, fullyRead)
            return FailedChatCall(status, body.take(600))
        }

        val transformer = DoubaoWorkSseTransformer(
            source = conn.inputStream,
            model = modelId,
            allowedNames = allowedNames,
            toolBridge = toolsArr != null,
            onClose = { conn.disconnect() },
        )
        val stream = transformer.start()
        if (streaming) {
            return StreamingChatCall(status, stream) { transformer.close() }
        }
        // 非流式：先把流读完（pump 结束），再聚合
        runCatching { stream.readBytes() }
        val aggregated = transformer.aggregate()
        transformer.close()
        return dev.aigw.core.provider.AggregatedChatCall(status, aggregated)
    }

    private fun chatHeaders(cred: DoubaoWorkCredential): Map<String, String> {
        val ua = cred.userAgent.ifEmpty { DoubaoWorkConstants.USER_AGENT }
        val h = LinkedHashMap<String, String>()
        h["Cookie"] = cred.cookie
        h["Accept"] = "text/event-stream"
        h["Content-Type"] = "application/json"
        h["Origin"] = DoubaoWorkConstants.BASE
        h["Referer"] = DoubaoWorkConstants.BASE + "/chat/"
        h["User-Agent"] = ua
        h["agw-js-conv"] = "str"
        h["last-event-id"] = "undefined"
        h["x-lgw-req-sdk-type"] = "3"
        h["x-net-sdk-domain-dispatch"] = "1"
        h["x-request-id"] = java.util.UUID.randomUUID().toString()
        h["x-ttnet-bypass-decompression"] = "1"
        h["x-flow-trace"] = "04-" + java.util.UUID.randomUUID().toString().replace("-", "")
        val csrf = cred.csrfToken
        if (csrf.isNotEmpty()) h["x-tt-passport-csrf-token"] = csrf
        return h
    }

    // ------------------------------------------------------------------ 元数据请求（launch / models / quota）

    private fun metadataPost(
        cred: DoubaoWorkCredential,
        path: String,
        body: String,
        tag: String,
        deviceId: String = "",
        webId: String = "",
    ): JsonObject? {
        val device = deviceId.ifEmpty { cred.deviceId }
        val web = webId.ifEmpty { cred.webId }.ifEmpty { device }
        val url = DoubaoWorkConstants.BASE + path + "?" + DoubaoWorkProtocol.query(cred, device, web)
        val h = LinkedHashMap<String, String>()
        h["Cookie"] = cred.cookie
        h["Accept"] = "application/json"
        h["Content-Type"] = "application/json"
        h["User-Agent"] = cred.userAgent.ifEmpty { DoubaoWorkConstants.USER_AGENT }
        h["Origin"] = DoubaoWorkConstants.BASE
        h["Referer"] = DoubaoWorkConstants.BASE + "/chat/"
        h["agw-js-conv"] = "str"
        val csrf = cred.csrfToken
        if (csrf.isNotEmpty()) h["x-tt-passport-csrf-token"] = csrf
        val conn = runCatching {
            HttpSupport.open(
                url = url, method = "POST", headers = h, body = body,
                connectTimeoutMs = 15_000, readTimeoutMs = 25_000,
            )
        }.getOrNull() ?: return null
        return try {
            if (conn.responseCode !in 200..299) {
                HttpSupport.release(conn, false)
                return null
            }
            val (text, fullyRead) = HttpSupport.readLimitedTracked(conn.inputStream, 4 * 1024 * 1024)
            HttpSupport.release(conn, fullyRead)
            JsonParser.parseString(text).asJsonObject
        } catch (e: Exception) {
            runCatching { conn.disconnect() }
            null
        }
    }

    // ------------------------------------------------------------------ 额度

    override fun creditInfo(account: ProviderAccount): CreditInfo? {
        val cred = credentialOf(account) ?: return null
        val (device, webId) = ensureDevice(account, cred)
        val resp = metadataPost(cred, DoubaoWorkConstants.PATH_QUOTA, "{}", "quota", device, webId)
            ?: return null
        readQuota(resp)?.let { return it }
        // 参照实现（doubaowork2api benefits.quota）：quota 没有窗口时退回 overview
        val ov = metadataPost(
            cred, DoubaoWorkConstants.PATH_OVERVIEW,
            """{"product_line":"membership"}""", "overview", device, webId,
        ) ?: return null
        return readQuota(ov)
    }

    /**
     * 解析额度响应里的全部 `window_limits`。
     *
     * ★ 2026-12-19 实测：`total_amount` / `used_amount` 是带千分位的**字符串**
     *   （`"7,300"` / `"4,073"`）—— 原来直接 `toDoubleOrNull()` 永远 null →
     *   `found=false` → 返回 null → 界面报「该供应商不支持额度刷新」。
     *   参考实现也不把 5h/7d/月 窗口相加（「Retain independent allowance windows」），
     *   这里各窗口独立展示在 detail 里，余额取「主窗口（非活动赠送）剩余」。
     */
    /** `feature_group` → 可读名（feature_group_name 为空时的兜底）。 */
    private fun quotaGroupLabel(group: String): String? = when (group.lowercase()) {
        "monthly_quota" -> "月度额度"
        "doubao_activity_reward_quota" -> "活动赠送额度"
        else -> null
    }

    internal fun readQuota(resp: JsonObject): CreditInfo? {
        val windows = ArrayList<Triple<String, Long, Long>>() // 名称, 剩余, 总量
        fun num(v: com.google.gson.JsonElement?): Double? {
            val raw = v?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            if (raw.isEmpty()) return null
            return raw.replace(",", "").replace("%", "").toDoubleOrNull()
        }
        fun walk(v: com.google.gson.JsonElement?, group: String, depth: Int) {
            if (v == null || depth > 20) return
            if (v.isJsonArray) {
                for (el in v.asJsonArray) walk(el, group, depth + 1)
                return
            }
            if (!v.isJsonObject) return
            val o = v.asJsonObject
            // ★ 2026-12-19 实测：月度那组 `feature_group_name` 是**空字符串**，
            //   要按 `feature_group`（monthly_quota）兜底给可读名，否则 detail 里是「 剩 7200/7200」。
            val name = o.get("feature_group_name")?.takeIf { it.isJsonPrimitive }?.asString
                ?.takeIf { it.isNotEmpty() }
                ?: quotaGroupLabel(o.get("feature_group")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty())
                ?: group
            val limits = o.get("window_limits")?.takeIf { it.isJsonArray }?.asJsonArray
            if (limits != null) {
                for (el in limits) {
                    val row = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    val total = num(row.get("total_amount")) ?: continue
                    val used = num(row.get("used_amount")) ?: 0.0
                    windows.add(Triple(name, (total - used).toLong().coerceAtLeast(0), total.toLong()))
                }
            }
            for ((_, child) in o.entrySet()) {
                if (child.toString().length > 200_000) continue
                walk(child, name, depth + 1)
            }
        }
        walk(resp.get("data"), "", 0)

        // ★ 2026-12-19 修：余额必须是**总可用额度**（`quota_remaining_amount` 顶层汇总），
        //   不是单个窗口的剩余。截图里官方「可用额度 10,427 = 套餐 7,200 + 赠送 3,227」；
        //   旧实现只取「主窗口」（不含活动/赠送那个）或兜底取活动窗口 → 只显示 2000 或 7200。
        val data = resp.get("data")?.takeIf { it.isJsonObject }?.asJsonObject
        val totalRemaining = num(data?.get("quota_remaining_amount"))?.toLong()
        // 明细优先用官方汇总的 quota_blance_usage（套餐 / 赠送 各一条）
        val usage: JsonArray? = data?.get("quota_blance_usage")?.takeIf { it.isJsonArray }?.asJsonArray
        val usageDetail = ArrayList<String>()
        if (usage != null) {
            for (el in usage) {
                val o = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val title = o.get("title")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                    .ifEmpty { o.get("name")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty() }
                    .ifEmpty { "额度" }
                val total = num(o.get("total_amount")) ?: continue
                val used = num(o.get("used_amount")) ?: 0.0
                val left = (total - used).toLong().coerceAtLeast(0)
                usageDetail.add("$title 剩 $left/${total.toLong()}")
            }
        }
        val detail = when {
            usageDetail.isNotEmpty() -> usageDetail.joinToString("；")
            windows.isNotEmpty() -> windows.joinToString("；") { "${it.first.ifEmpty { "额度" }} 剩 ${it.second}/${it.third}" }
            else -> ""
        }
        if (totalRemaining != null) {
            return CreditInfo(balance = totalRemaining, known = true, detail = detail)
        }
        if (windows.isEmpty()) return null
        // 兜底（响应里没有顶层汇总时）：各窗口剩余求和（不再只取一个窗口）
        return CreditInfo(balance = windows.sumOf { it.second }, known = true, detail = detail)
    }

    // ------------------------------------------------------------------ 错误分类

    override fun classify(status: Int, body: String): UpstreamError {
        val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
        val code = obj?.get("error_code")?.takeIf { it.isJsonPrimitive }?.asString
            ?: obj?.get("code")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        val message = obj?.get("message")?.takeIf { it.isJsonPrimitive }?.asString
            ?: obj?.get("msg")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        if (code == "710012001") return UpstreamError(ErrorKind.SESSION_DEAD, "豆包登录已失效，请重新导入 Cookie")
        if (code in setOf("710022002", "710022004", "712010702")) {
            return UpstreamError(ErrorKind.CLIENT, "豆包要求账号验证（$code），请在官方客户端完成验证")
        }
        if (code in setOf("710022005", "710022006") || status == 429) {
            return UpstreamError(ErrorKind.SOFT_RATE, message.ifEmpty { "豆包账号被限流（$code）" })
        }
        return when {
            status == 401 -> UpstreamError(ErrorKind.SESSION_DEAD, message.ifEmpty { "豆包登录已失效" })
            status == 403 || status == 412 -> UpstreamError(ErrorKind.CLIENT, message.ifEmpty { "豆包拒绝请求（$status）" })
            status == 429 -> UpstreamError(ErrorKind.SOFT_RATE, message.ifEmpty { "豆包限流" })
            status in 500..599 -> UpstreamError(ErrorKind.SERVER, message.ifEmpty { "上游 $status" })
            else -> UpstreamError(ErrorKind.CLIENT, message.ifEmpty { "HTTP $status" })
        }
    }

    companion object {
        /** 测试入口：解析额度响应（[readQuota] 是 internal）。 */
        fun readQuotaForTest(resp: JsonObject): CreditInfo? = DoubaoWorkProvider().readQuota(resp)

        const val ID = "doubaowork"
        private const val CONNECT_TIMEOUT_MS = 20_000
        private const val READ_TIMEOUT_MS = 300_000
        private const val MODEL_TTL_MS = 30 * 60 * 1000L
    }
}
