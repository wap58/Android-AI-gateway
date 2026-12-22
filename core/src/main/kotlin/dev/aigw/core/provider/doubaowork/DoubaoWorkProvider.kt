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
    private val store: dev.aigw.core.store.KeyValueStore? = null,
    /** 对话反代开关（默认关）：由供应商设置的 option `chatEnabled` 提供。 */
    private val chatEnabledProvider: () -> Boolean = { false },
) : Provider {

    private fun log(text: String) = hooks.onLog(text)

    override val id: String = ID
    override val displayName: String = "豆包工作"
    override val authKind: AuthKind = AuthKind.NONE

    /**
     * ★ 对话反代开关（2026-12-19 用户要求）：
     *   豆包工作当前反代质量不稳定（工具调用常失败、偶发超长等待），默认**关闭**：
     *   关闭时模型列表不出现豆包模型、对话请求也不会路由过来；
     *   但额度查询与签到照常（那两条是独立实现，与对话无关）。
     *   用户在供应商详情页打开开关后才启用对话。
     */
    override fun chatEnabled(): Boolean = chatEnabledProvider()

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
                // 倍率（对照 All-in 的 multiplier）：0.01x → 0.01，供模型页「倍率 x」与「今日免费」判定
                rateFromText(s.price)?.let { r ->
                    put("rate", "x" + trimRate(r))
                    put("multiplier", trimRate(r))
                }
                put("vision", s.imageInput.toString())
                put("tools", "true")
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

    /**
     * 「自动 / 场景 / 情景」模型不是真模型（只是上游按场景路由的占位项，选了以后
     * 请求体里没有对应的真实模型槽位，会让对话走错路），目录里一律过滤掉。
     * 判定：id 或 name 命中「自动」「场景」「情景」「智能选择」等，或 key 本身是 `auto`/`9`。
     */
    internal fun isSceneOrAutoModel(id: String, name: String, key: String): Boolean {
        val idl = id.lowercase()
        val nl = name.lowercase()
        val kl = key.lowercase()
        if (kl == "auto" || kl == "9" || idl == "auto" || idl == "fast") return true
        val markers = listOf("自动", "场景", "情景", "智能选择", "auto")
        return markers.any { nl.contains(it) || idl.contains(it) }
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
                            if (!isSceneOrAutoModel(id, name, key)) {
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
                                    // ★ 2026-12-21 对照 All-in：倍率在 tag_list[].text 里（「限时优惠 0.01x」「0.80倍」「免费」）
                                    val tagText = value.get("tag_list")?.takeIf { it.isJsonArray }?.asJsonArray
                                        ?.mapNotNull { t -> t.takeIf { it.isJsonObject }?.asJsonObject
                                            ?.get("text")?.takeIf { it.isJsonPrimitive }?.asString }
                                        ?.joinToString(" ") ?: ""
                                    val priceDesc = value.get("price_desc")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                                    val extraMap = buildMap {
                                        put("desc", "官方目录发现")
                                        put("price", priceDesc.ifEmpty { tagText })
                                        val rate = rateFromText(tagText.ifEmpty { priceDesc })
                                        if (rate != null) {
                                            put("rate", "x" + trimRate(rate))
                                            put("multiplier", trimRate(rate))
                                            put("rateNote", tagText.ifEmpty { priceDesc })
                                            if (rate == 0.0) put("rateDiscount", "免费")
                                        } else if (tagText.contains("免费")) {
                                            put("rate", "x0")
                                            put("multiplier", "0")
                                            put("rateNote", tagText)
                                        }
                                        put("vision", "true")
                                        put("tools", "true")
                                        put("reasoning", "true")
                                    }
                                    out[id] = ProviderModel(
                                        id = id,
                                        name = name,
                                        contextWindow = window,
                                        extra = extraMap,
                                    )
                                }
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
        val normalized = DoubaoWorkConstants.normalizeModel(stripped)
        // 「自动」不是真模型（场景占位），请求落到默认模型
        if (normalized.equals("auto", true) || normalized == "9" || normalized.contains("自动")) {
            return DoubaoWorkConstants.DEFAULT_MODEL
        }
        return normalized.ifEmpty { DoubaoWorkConstants.DEFAULT_MODEL }
    }

    // ------------------------------------------------------------------ 原生会话复用

    /**
     * 原生会话缓存：把一段对话钉在**同一个豆包话题**上，只发新增消息。
     *
     * ★ 2026-12-19 用户实测：我们每轮都在豆包里**新建对话**（截图里一排
     *   「工具调用协议说明」「新对话」），所以上一句刚说的就忘，像傻子。
     *   原实现默认 `need_create_conversation=true` + 空 conversation_id →
     *   上游每次都开新话题。对照 doubaowork2api 的 `native_sessions.py`：
     *   同一对话（历史前缀一致 + 同账号 + 同模型）应复用上次回的
     *   `ack_client_meta.conversation_id`，并只把**新增的那截**消息发上去。
     */
    private data class NativeSession(
        val accountUid: String,
        val modelKey: String,
        /** 已发给上游的 messages 条数（下次只发它之后的新增）。 */
        val count: Int,
        /** 前 [count] 条消息的指纹：不一致说明换了对话或被截断，不能复用。 */
        val historyHash: String,
        val conversationId: String,
        val sectionId: String,
        val expiresAt: Long,
    )

    /** 并发上限：同一 key 同时只允许一个原生会话在途（避免两轮抢同一话题）。 */
    private val sessionsActive = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val sessions = object : java.util.LinkedHashMap<String, NativeSession>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, NativeSession>?): Boolean =
            size > 512
    }
    private val sessionsLock = Any()

    /**
     * 会话 key：**账号 + 模型**（每个账号模型固定一条「主对话」）。
     *
     * ★ 2026-12-19 用户：不要再每问一句新建话题，直接固定用主对话。
     *   旧实现把「第一条 user 消息」当锚 → 客户端改写首条消息（追加 system-reminder /
     *   [Current time]）就换了 key → 每轮新建豆包话题 → 一堆「新对话」「工具调用协议说明」。
     */
    private fun sessionKey(uid: String, modelKey: String, msgs: JsonArray): String {
        val raw = uid + "\u0000" + modelKey
        val d = java.security.MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
        return d.joinToString("") { "%02x".format(it) }
    }

    /**
     * 指纹用的文本：剥掉客户端随时改写的动态片段（system-reminder、时间戳、空回执）。
     *
     * Minis 会给历史里的 user 消息追加 `<system-reminder>…</system-reminder>` 与
     * `[Current time: …]`，每轮都变；不剥掉的话历史指纹永远对不上 → 一直判成新话题。
     */
    private fun stableText(raw: String): String {
        var t = raw
        t = Regex("""(?s)<system-reminder>.*?</system-reminder>""").replace(t, "")
        t = Regex("""\[Current time:[^\]]*\]""").replace(t, "")
        return t.trim()
    }

    private fun stableMsg(el: com.google.gson.JsonElement): String {
        val m = runCatching { el.asJsonObject }.getOrNull() ?: return el.toString()
        val role = m.get("role")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        val c = m.get("content")
        val s = when {
            c == null || c.isJsonNull -> ""
            c.isJsonPrimitive -> c.asString
            else -> c.toString()
        }
        val calls = m.get("tool_calls")?.toString().orEmpty()
        return role + "\u0000" + stableText(s) + "\u0000" + calls
    }

    /**
     * 前 [count] 条消息的指纹（content + tool_calls 全算）。
     *
     * 跳过 system/developer：客户端随时会改写系统提示（记忆注入、时间戳、SOUL 变更），
     * 算进去会让「同一段对话」频繁判成换了话题 → 每轮都新建豆包话题。
     */
    private fun historyHash(msgs: JsonArray, count: Int): String {
        val d = java.security.MessageDigest.getInstance("SHA-256")
        for (i in 0 until count.coerceAtMost(msgs.size())) {
            val m = runCatching { msgs.get(i).asJsonObject }.getOrNull()
            val role = m?.get("role")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            if (role == "system" || role == "developer") continue
            d.update(stableMsg(msgs.get(i)).toByteArray(Charsets.UTF_8))
            d.update(0)
        }
        return d.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * 尝试拿可复用的原生会话：前缀指纹一致 + 同账号同模型 + 有 conversation_id → 复用。
     * @return 复用时返回 (session, 要发的尾部 messages)；否则 null。
     */
    private fun reserveSession(
        key: String, uid: String, modelKey: String, msgs: JsonArray,
    ): Pair<NativeSession, JsonArray>? {
        sessionsLoaded
        synchronized(sessionsLock) {
            if (key in sessionsActive) return null
            val s = sessions[key] ?: return null
            if (s.expiresAt < nowMillis() || s.accountUid != uid || s.modelKey != modelKey ||
                s.conversationId.isEmpty() || s.count <= 0
            ) {
                sessions.remove(key)
                return null
            }
            sessionsActive.add(key)
            if (msgs.size() <= s.count || historyHash(msgs, s.count) != s.historyHash) {
                // 指纹对不上（客户端改写了历史）：**仍然沿用同一个豆包主对话**，但只补发
                // 最后一条 assistant 之后的内容（把全量历史再塞一遍会让模型看到重复对话）。
                var k = msgs.size() - 1
                while (k >= 0) {
                    val r = runCatching { msgs.get(k).asJsonObject.get("role")?.asString.orEmpty() }.getOrDefault("")
                    if (r == "assistant") break
                    k--
                }
                val tailOnly = JsonArray()
                for (j in (k + 1) until msgs.size()) tailOnly.add(msgs.get(j))
                if (tailOnly.size() == 0) {
                    sessionsActive.remove(key)
                    return null
                }
                return s to tailOnly
            }
            // 新增部分开头的 assistant（服务端自己刚回的，上游会话里已经有了）跳过，
            // 只把真正的新输入发上去（否则会把上轮回复再喂一遍，挤乱上下文）。
            var i = s.count
            while (i < msgs.size()) {
                val role = runCatching { msgs.get(i).asJsonObject.get("role")?.asString.orEmpty() }.getOrDefault("")
                if (role == "assistant") i++ else break
            }
            if (i >= msgs.size()) {
                sessionsActive.remove(key)
                return null
            }
            val tail = JsonArray()
            for (j in i until msgs.size()) tail.add(msgs.get(j))
            return s to tail
        }
    }

    private fun saveSession(key: String, s: NativeSession) {
        synchronized(sessionsLock) {
            sessionsActive.remove(key)
            sessions[key] = s
            persistSessions()
        }
    }

    /** 把会话表落到 store（重启 App 后还能接着用同一条豆包主对话，不再每次启动新开话题）。 */
    private fun persistSessions() {
        val st = store ?: return
        runCatching {
            val arr = com.google.gson.JsonArray()
            for ((k, v) in sessions) {
                arr.add(com.google.gson.JsonObject().apply {
                    addProperty("key", k)
                    addProperty("uid", v.accountUid)
                    addProperty("modelKey", v.modelKey)
                    addProperty("count", v.count)
                    addProperty("historyHash", v.historyHash)
                    addProperty("conversationId", v.conversationId)
                    addProperty("sectionId", v.sectionId)
                    addProperty("expiresAt", v.expiresAt)
                })
            }
            st.write(SESSIONS_KEY, arr.toString())
        }
    }

    /** 启动时从 store 读回未过期的会话。 */
    private fun loadSessions() {
        val st = store ?: return
        val raw = st.read(SESSIONS_KEY).orEmpty()
        if (raw.isEmpty()) return
        runCatching {
            val arr = JsonParser.parseString(raw).asJsonArray
            val now = nowMillis()
            for (el in arr) {
                val o = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val key = o.get("key")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                if (key.isEmpty()) continue
                val s = NativeSession(
                    accountUid = o.get("uid")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
                    modelKey = o.get("modelKey")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
                    count = o.get("count")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0,
                    historyHash = o.get("historyHash")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
                    conversationId = o.get("conversationId")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
                    sectionId = o.get("sectionId")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
                    expiresAt = o.get("expiresAt")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L,
                )
                if (s.expiresAt > now && s.conversationId.isNotEmpty()) sessions[key] = s
            }
        }
    }

    private val sessionsLoaded: Boolean by lazy {
        loadSessions()
        true
    }

    /**
     * 放弃本轮占用；[invalidate] 为 true 时**连缓存一起删掉**。
     *
     * 复用失败（上游说会话不存在/报错）必须 invalidate：否则下轮还会拿着同一个
     * 死 conversation_id 去要，永远失败（参考实现 `release(..., invalidate=not complete)`）。
     */
    private fun abortSession(key: String, invalidate: Boolean = false) {
        synchronized(sessionsLock) {
            sessionsActive.remove(key)
            if (invalidate) {
                sessions.remove(key)
                persistSessions()
            }
        }
    }

    /** 清掉某账号（可选指定模型）的主对话缓存：下一轮会新建豆包话题。 */
    fun resetNativeSession(accountUid: String, modelKey: String = "") {
        synchronized(sessionsLock) {
            val drop = sessions.keys.filter { k ->
                val s = sessions[k] ?: return@filter false
                s.accountUid == accountUid && (modelKey.isEmpty() || s.modelKey == modelKey)
            }
            drop.forEach { sessions.remove(it) }
            if (drop.isNotEmpty()) persistSessions()
            log("豆包主对话已重置（$accountUid${if (modelKey.isNotEmpty()) "/$modelKey" else ""}，清 ${drop.size} 条）")
        }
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

        // ★ 2026-12-21 对照 xunianooo/All-in：工具桥改成「整次请求的 JSON 载荷」放进 prompt
        //   （messages/instructions/tools/tool_choice/parallel_tool_calls），模型按
        //   `{content, tool_calls:[{name,arguments}]}` 返回。之前是随机 marker 文本规则，
        //   模型经常不按信封回 → 用户看到「豆包只会聊天、调不动工具」。
        val tools = req.get("tools")?.takeIf { it.isJsonArray }?.asJsonArray
        val toolsArr = if (tools != null && tools.size() > 0) tools else null
        val toolChoiceRaw = req.get("tool_choice")?.let {
            when {
                it.isJsonPrimitive -> it.asString
                it.isJsonObject -> it.toString()
                else -> ""
            }
        }.orEmpty()
        val toolChoiceName: String = when {
            toolChoiceRaw.startsWith("{") -> runCatching {
                JsonParser.parseString(toolChoiceRaw).asJsonObject
                    .get("function")?.takeIf { it.isJsonObject }?.asJsonObject
                    ?.get("name")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            }.getOrDefault("")
            else -> toolChoiceRaw.trim()
        }
        val parallel = req.get("parallel_tool_calls")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: true
        val allowedNames: Set<String> = toolsArr?.let { arr ->
            arr.mapNotNull { el ->
                el.takeIf { it.isJsonObject }?.asJsonObject
                    ?.get("function")?.takeIf { it.isJsonObject }?.asJsonObject
                    ?.get("name")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotEmpty() }
            }.toSet()
        } ?: emptySet()
        // 每个工具声明的参数名（schema.properties 的键）——模型常把下划线吃掉，收到后按原名改回
        val toolParams: Map<String, Set<String>> = toolsArr?.let { arr ->
            val out = LinkedHashMap<String, Set<String>>()
            for (el in arr) {
                val fn = el.takeIf { it.isJsonObject }?.asJsonObject
                    ?.get("function")?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val nm = fn.get("name")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotEmpty() } ?: continue
                val props = fn.get("parameters")?.takeIf { it.isJsonObject }?.asJsonObject
                    ?.get("properties")?.takeIf { it.isJsonObject }?.asJsonObject
                out[nm] = props?.keySet()?.toSet() ?: emptySet()
            }
            out
        } ?: emptyMap()
        val toolActive = toolsArr != null && toolChoiceRaw.trim().lowercase() != "none"
        val toolMarker = ""
        // 图片：只上传最后一条 user 消息里的图片（对照 All-in lastUserImgs）
        val imageUrls = DoubaoWorkProtocol.lastUserImages(msgs)

        val effort = DoubaoWorkConstants.reasoningEffortOf(
            req.get("reasoning_effort")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
        ).let { if (it == 0) DoubaoWorkConstants.reasoningEffortOf("max") else it }

        val (device, webId) = ensureDevice(account, cred)
        val spec = DoubaoWorkConstants.BUILTIN_MODELS.firstOrNull { it.id == modelId }
        val botId = catalogs[account.uid]?.botId ?: DoubaoWorkConstants.DEFAULT_BOT_ID
        val workspace = "/tmp/doubaowork/${account.uid.take(24)}"
        // ★ 图片上传（四步：prepare_upload → ApplyImageUpload → TOS → CommitImageUpload）
        val attachments = JsonArray()
        if (imageUrls.isNotEmpty()) {
            for (url in imageUrls) {
                try {
                    attachments.add(DoubaoWorkImage.upload(cred, device, webId, account.uid, url))
                } catch (e: DoubaoWorkImage.Failure) {
                    return FailedChatCall(400, e.message ?: "图片上传失败")
                } catch (e: Exception) {
                    return FailedChatCall(502, "图片上传失败：" + (e.message ?: e.javaClass.simpleName))
                }
            }
            log("豆包工作图片上传 ${account.nickname}：${attachments.size()} 张，model=$modelId")
        }

        // ★ 原生会话复用（2026-12-19）：同一段对话钉在同一个豆包话题上。
        //   有 tools 的轮次（工具桥）不走复用：上游工具协议是提示词拼的，且工具轮历史
        //   含 tool_result，与上游「原生会话」里存的内容对不上（对照参考实现：
        //   `eligible = native_sessions and not tools and not images`）。
        val modelKey = spec?.upstreamKey ?: modelId
        // ★ 2026-12-19 用户纠正：Minis 的**每一轮**请求都带 tools，之前写「有 tools 不复用」
        //   → 永远新建豆包话题 → 上一句就忘。现在带 tools 也复用同一原生会话（只发新增尾部）。
        // All-in：带图片的请求不做原生会话复用（图片走 attachment_block 只发本轮）
        val canReuseNative = imageUrls.isEmpty()
        val sessionKey = sessionKey(account.uid, modelKey, msgs)
        val reused = if (canReuseNative) reserveSession(sessionKey, account.uid, modelKey, msgs) else null
        // 复用：只发新增的那截；否则发完整历史
        val promptMsgs = reused?.second ?: msgs
        // 单条纯文本消息时上游要原文（All-in：simple chat sends raw prompt without wrapper）
        val singlePlain = promptMsgs.size() == 1 && !toolActive &&
            (msgs.size() == 1 || msgs.get(0).let { it.isJsonObject && it.asJsonObject.get("role")?.asString == "user" })
        val hasSystem = msgs.any { m ->
            val r = m.takeIf { it.isJsonObject }?.asJsonObject?.get("role")?.takeIf { it.isJsonPrimitive }?.asString
            r == "system" || r == "developer"
        }
        val rawPrompt = if (singlePlain && !hasSystem) {
            msgs.get(0).asJsonObject.get("content")?.let { c ->
                when {
                    c.isJsonPrimitive -> c.asString
                    c.isJsonArray -> c.asJsonArray.mapNotNull { p ->
                        p.takeIf { it.isJsonObject }?.asJsonObject?.get("text")?.takeIf { it.isJsonPrimitive }?.asString
                    }.joinToString("\n")
                    else -> ""
                }
            }.orEmpty()
        } else {
            DoubaoWorkProtocol.renderPrompt(promptMsgs, "", toolsArr, toolChoiceRaw, parallel)
        }
        var prompt = rawPrompt
        // 超长兜底（对照 All-in）：超过安全阈值就压历史/截单条/裁工具，仍超上限则明确报错
        if (prompt.length > DoubaoWorkProtocol.SAFE_PROMPT_CHARS) {
            prompt = DoubaoWorkProtocol.compactPrompt(
                promptMsgs, "", toolsArr, toolChoiceRaw, parallel,
                keep = 12, msgLimit = 4000, toolLimit = 24,
            )
        }
        if (prompt.length > DoubaoWorkProtocol.SAFE_PROMPT_CHARS) {
            prompt = DoubaoWorkProtocol.compactPrompt(
                promptMsgs, "", toolsArr, toolChoiceRaw, parallel,
                keep = 6, msgLimit = 2000, toolLimit = 16,
            )
        }
        if (prompt.length > DoubaoWorkProtocol.MAX_PROMPT_CHARS) {
            return FailedChatCall(
                400,
                "对话历史过长（${prompt.length} 字符，豆包上限 ${DoubaoWorkProtocol.MAX_PROMPT_CHARS}）：请精简历史或工具定义后重试",
            )
        }
        if (imageUrls.isNotEmpty()) {
            if (prompt.isBlank()) prompt = DoubaoWorkProtocol.DEFAULT_IMAGE_PROMPT
        } else if (prompt.isBlank() && hasSystem) {
            prompt = ""
        }
        log(
            "豆包工作对话 ${account.nickname.ifEmpty { account.uid }}：${if (reused != null) "复用会话 " + reused.first.conversationId.take(12) + "（只发新增 ${promptMsgs.size()} 条）" else "新建会话（全量 ${promptMsgs.size()} 条）"} / 模型 $modelKey / tools=${toolsArr?.size() ?: 0}",
        )

        val payload = DoubaoWorkProtocol.buildPayload(
            prompt = prompt,
            conversationId = reused?.first?.conversationId.orEmpty(),
            sectionId = reused?.first?.sectionId.orEmpty(),
            modelKey = spec?.upstreamKey ?: modelId,
            reasoningEffort = effort,
            botId = botId,
            deviceId = device,
            deviceName = "DOUBAO-LINUX",
            appId = DoubaoWorkConstants.APP_ID,
            workspace = workspace,
            memoryProfile = spec?.memoryProfile.orEmpty(),
            contextWindow = spec?.contextWindow ?: 0L,
            attachments = if (attachments.size() > 0) attachments else null,
            // 复用原生会话时告诉上游「会话里已有多少条消息」（All-in: last_message_index = reuse.messageIndex）
            lastMessageIndex = if (reused != null) reused.first.count else 0,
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
            if (reused != null) abortSession(sessionKey)
            return FailedChatCall(0, e.message ?: "连接失败")
        }

        val status = try {
            conn.responseCode
        } catch (e: Exception) {
            conn.disconnect()
            if (reused != null) abortSession(sessionKey)
            return FailedChatCall(0, e.message ?: "连接失败")
        }
        if (status !in 200..299) {
            val (body, fullyRead) = runCatching { HttpSupport.readLimitedTracked(conn.errorStream) }
                .getOrDefault("" to false)
            HttpSupport.release(conn, fullyRead)
            // 瞬时 5xx/429 不作废主对话；只有上游明确说会话没了（400/404/710012001 等）才作废
            if (reused != null) {
                val dead = status == 400 || status == 404 || body.contains("710012001") || body.contains("conversation")
                abortSession(sessionKey, invalidate = dead)
            }
            return FailedChatCall(status, body.take(600))
        }

        val transformer = DoubaoWorkSseTransformer(
            source = conn.inputStream,
            model = modelId,
            allowedNames = allowedNames,
            toolBridge = toolActive,
            toolMarker = toolMarker,
            onClose = { conn.disconnect() },
            toolChoice = toolChoiceName,
            parallel = parallel,
            toolParams = toolParams,
        )
        // ★ 流跑完（upstream 回了 ack_client_meta 的 conversation_id）就把会话记下来：
        //   下一轮同一段对话直接复用这个豆包话题，只发新增消息。
        //   注意：这里记的是「请求前已有的 messages + 本轮 assistant 回复」（与参考实现一致），
        //   因为下一轮客户端发上来的历史会多出一条 assistant 消息。
        if (canReuseNative) {
            val baseCount = msgs.size()
            val hashBefore = historyHash(msgs, baseCount)
            // ★ 每次请求自己的「已保存」开关（不能放成 provider 字段：并发会串）
            val savedDone = java.util.concurrent.atomic.AtomicBoolean(false)
            transformer.onFinished = save@{
                if (!savedDone.compareAndSet(false, true)) return@save
                val cid = transformer.conversationId
                if (cid.isEmpty()) {
                    // ★ 泄漏点：以前直接 return，占用的 sessionsActive 永不清 → 之后每轮都判「忙/新建」
                    abortSession(sessionKey)
                    return@save
                }
                // 只有真正完成（end_type=3）的回答才当成可复用会话；被截断/出错的不能复用
                val ok = transformer.completed
                if (!ok) {
                    abortSession(sessionKey, invalidate = true)
                    return@save
                }
                // 下轮客户端会多带一条 assistant（本轮回答）→ 指纹要按「base + 这一条」存，
                // 这里存 base 的 hash 与 count=baseCount，下轮比对前缀前 baseCount 条即可。
                saveSession(
                    sessionKey,
                    NativeSession(
                        accountUid = account.uid,
                        modelKey = modelKey,
                        count = baseCount,
                        historyHash = hashBefore,
                        conversationId = cid,
                        sectionId = transformer.sectionId,
                        expiresAt = nowMillis() + SESSION_TTL_MS,
                    ),
                )
            }
        }
        transformer.onFinished = (transformer.onFinished ?: {}).let { prev ->
            {
                prev()
                log("豆包工作流诊断（${account.nickname}）：${transformer.diagnostics()}")
            }
        }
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

        /** 从标签/价格文案读倍率（「限时优惠 0.01x」「0.80倍」「０．８０倍」）；读不到返回 null。 */
        internal fun rateFromText(raw: String?): Double? {
            val text = raw.orEmpty()
                .replace('０', '0').replace('１', '1').replace('２', '2').replace('３', '3').replace('４', '4')
                .replace('５', '5').replace('６', '6').replace('７', '7').replace('８', '8').replace('９', '9')
                .replace('．', '.').replace('ｘ', 'x').replace('Ｘ', 'X')
            for (re in listOf(
                Regex("""(\d+(?:\.\d+)?)\s*[xX×]"""),
                Regex("""(\d+(?:\.\d+)?)\s*倍"""),
            )) {
                val m = re.find(text) ?: continue
                val v = m.groupValues[1].toDoubleOrNull()
                if (v != null && v.isFinite() && v >= 0) return v
            }
            return null
        }

        internal fun trimRate(v: Double): String =
            if (v == v.toLong().toDouble()) v.toLong().toString() else v.toString().trimEnd('0').trimEnd('.')

        const val ID = "doubaowork"
        /** 原生会话缓存 TTL（对照参考实现 native_sessions ttl=1800s）。 */
        private const val SESSION_TTL_MS = 30 * 60 * 1000L

        /** 会话表落盘的键（跨重启保留主对话）。 */
        private const val SESSIONS_KEY = "doubaowork/native_sessions"
        private const val CONNECT_TIMEOUT_MS = 20_000
        private const val READ_TIMEOUT_MS = 300_000
        private const val MODEL_TTL_MS = 30 * 60 * 1000L
    }
}
