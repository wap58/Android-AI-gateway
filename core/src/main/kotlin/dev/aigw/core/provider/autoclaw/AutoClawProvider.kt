package dev.aigw.core.provider.autoclaw

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.core.provider.ACTION_CHECKIN
import dev.aigw.core.provider.ACTION_CHECKIN_DAILY
import dev.aigw.core.provider.ACTION_TASKS
import dev.aigw.core.provider.AuthKind
import dev.aigw.core.provider.ChatCall
import dev.aigw.core.provider.CreditInfo
import dev.aigw.core.provider.ErrorKind
import dev.aigw.core.provider.FailedChatCall
import dev.aigw.core.provider.Provider
import dev.aigw.core.provider.ProviderAccount
import dev.aigw.core.provider.ProviderActionResult
import dev.aigw.core.provider.ProviderCapability
import dev.aigw.core.provider.ProviderHooks
import dev.aigw.core.provider.ProviderModel
import dev.aigw.core.provider.ProviderModelCatalogView
import dev.aigw.core.provider.StreamingChatCall
import dev.aigw.core.provider.AggregatedChatCall
import dev.aigw.core.provider.UpstreamError
import java.net.HttpURLConnection
import java.net.URL

/**
 * AutoClaw（智谱 AutoGLM 客户端）供应商。
 *
 * ## 和别家最大的不同
 * 推理不是走标准 OpenAI 路径，而是 `autoclaw-proxy/proxy/autoclaw/v1/chat/completions`，
 * 且模型名必须换成 **route id**（`zai_glm-5-turbo`、`tdpsk_deepseek-v4-pro-202606` 之类），
 * 通过 `X-Request-Model` 头传递。响应本身是标准 OpenAI 格式，不用解包。
 *
 * ## 登录
 * OAuth（zai 智谱 / google）。本类只做「拿授权码换 token」和「刷新」，拉起浏览器
 * 交授权页由 WebLoginSupport 负责——但 AutoClaw 的 OAuth 页带着验证码，
 * 实际更常用的是「粘贴凭证导入」。
 */
internal class AutoClawProvider(
    private val hooks: ProviderHooks = ProviderHooks(),
) : Provider, dev.aigw.core.provider.SmsLoginSupport {

    private val smsLogin = AutoClawSmsLogin { hooks.onLog(it) }

    override val id: String = AutoClawConstants.ID
    override val displayName: String = AutoClawConstants.DISPLAY_NAME
    override val authKind: AuthKind = AuthKind.SMS_CODE
    override val capabilities: Set<ProviderCapability> = setOf(ProviderCapability.CHECKIN)

    override fun hosts(): List<String> = listOf("autoglm.ai")

    // ------------------------------------------------------------------ 模型目录

    /**
     * 参考实现里**实测能推理**的模型集合（2026-09 验证）。
     *
     * 上游没有 `/models` 接口可直接拉，所以这里是静态目录；模型一旦新增，
     * 用户仍可用「route id 直填」的方式绕过（[resolveModel] 会原样放行含下划线的名字）。
     */
    /**
     * 内置模型，来自官方文档（`docs/advanced/models/`，2026-11 核实）：
     * 「Autoclaw 平台内置智谱旗舰大模型 GLM-5.3，GLM-5-Turbo、GLM-5V-Turbo 和 Auto 模式四种模型」。
     *
     * 之前按第三方反代猜的 glm-5.3-flash / deepseek-v4-* 并不在官方清单里；
     * 用户要接入 Coding Plan 或其他第三方模型时，用 `model: 自定义名` 直填即可，
     * [resolveModel] 会原样放行。
     */
    /**
     * 官方客户端实际配置的 5 个模型（取自澳龙 `openclaw.json` 的
     * `models.providers.zai.models`，2026-11 核实）。
     *
     * 之前按官网文档写的 4 个（auto/glm-5-turbo/glm-5v-turbo/glm-5.3）是产品宣传口径；
     * 真正可用的 route id 是下面这些，其中 `zai_glm-5.3-flash` 和
     * `zai_glm-5.3-flashx-legal` 只在客户端配置里出现。
     */
    /**
     * 澳龙客户端「选择模型」面板里的 5 个模型（2026-12 截图核实）：
     *
     *   GLM-5.4 / GLM-5.3 / GLM-5.3-Flash / GLM-5.3-FlashX / GLM-5.3-FlashX-Legal
     *
     * 顺序与客户端一致（5.4 在前）。描述文案取自客户端面板的副标题。
     */
    private val catalog = listOf(
        ProviderModel(id = "glm-5.4", name = "GLM-5.4", contextWindow = 1_048_576,
            extra = mapOf("desc" to "首个Loop架构旗舰，开启泛Coding")),
        ProviderModel(id = "glm-5.3", name = "GLM-5.3", contextWindow = 1_048_576,
            extra = mapOf("desc" to "全新旗舰，Coding 与安全能力升级")),
        ProviderModel(id = "glm-5.3-flash", name = "GLM-5.3-Flash", contextWindow = 1_048_576,
            extra = mapOf("desc" to "适合截图理解、看图分析、视觉问答")),
        ProviderModel(id = "glm-5.3-flashx", name = "GLM-5.3-FlashX", contextWindow = 1_048_576,
            extra = mapOf("desc" to "适合截图理解、看图分析、视觉问答")),
        ProviderModel(id = "glm-5.3-flashx-legal", name = "GLM-5.3-FlashX-Legal", contextWindow = 1_048_576,
            extra = mapOf("desc" to "面向法律专业工作优化：法律检索")),
    )

    /**
     * 官方客户端的模型目录接口（远程，优先）：
     *
     *   GET {configBase}/autoclaw-model-config   →  {"models":[...]}
     *
     * 参考实现 `Agent2Providers/crates/providers/.../autoclaw/catalog.rs` 的结论：
     *   - 路径在「上一级」：对话走 `.../autoclaw-proxy/proxy/autoclaw/chat/completions`，
     *     目录在 `.../autoclaw-proxy/proxy/autoclaw-model-config`（`/proxy/` 那一级）
     *   - 无 `{code,data}` 信封，顶层直接 `{models:[...]}`
     *   - 必须带签名头（X-Auth-Appid/TimeStamp/Sign = md5(appId&ts&appKey)）
     *   - **必须带 X-Version**（版本门控：低于 1.18.5 时上游只下发 3~4 条，缺 flash 系列）
     */
    private val remoteCatalog = java.util.concurrent.ConcurrentHashMap<String, RemoteCatalog>()

    private data class RemoteCatalog(val models: List<ProviderModel>, val at: Long)

    /** 拉取远程模型目录；失败返回 null（调用方回落静态表）。 */
    private fun fetchRemoteCatalog(credential: AutoClawCredential): List<ProviderModel>? {
        val token = AutoClawConstants.stripBearer(credential.accessToken)
        if (token.isEmpty()) return null
        // 配置基址 = CN_ACCELERATION 砍掉尾部 /autoclaw，补 /：
        //   .../autoclaw-proxy/proxy/ + autoclaw-model-config
        val base = if (credential.realm == AutoClawConstants.REALM_INTL) {
            AutoClawConstants.INFERENCE_BASE
        } else {
            AutoClawConstants.CN_ACCELERATION
        }.removeSuffix("/autoclaw")
        val url = "$base/autoclaw-model-config"
        val (status, text) = try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 15_000
                AutoClawConstants.userApiHeaders().forEach { (k, v) -> setRequestProperty(k, v) }
                setRequestProperty("authorization", "Bearer $token")
            }
            val st = conn.responseCode
            val body = runCatching {
                (if (st in 200..299) conn.inputStream else conn.errorStream)
                    ?.readBytes()?.toString(Charsets.UTF_8).orEmpty()
            }.getOrDefault("")
            runCatching { conn.disconnect() }
            st to body
        } catch (e: Exception) {
            hooks.onLog("AutoClaw 模型目录请求异常：${e.message}")
            return null
        }
        if (status !in 200..299) {
            hooks.onLog("AutoClaw 模型目录 HTTP $status")
            return null
        }
        val arr = runCatching {
            JsonParser.parseString(text).asJsonObject.getAsJsonArray("models")
        }.getOrNull() ?: return null
        val out = ArrayList<ProviderModel>()
        for (el in arr) {
            val o = runCatching { el.asJsonObject }.getOrNull() ?: continue
            // 条目可能是裸字符串（上游允许 models:["zai_auto"]）
            val rawId = el.takeIf { it.isJsonPrimitive }?.asString
                ?: o.str("id")
            val id = rawId.trim()
            if (id.isEmpty()) continue
            val route = id  // 目录里 id 本身就是完整 route id（zai_glm-5.3-flash 等）
            val stripped = route.removePrefix("zaicoding_").removePrefix("zai_")
            // ★ 过滤场景项（"让服务端自己挑模型"）：auto / auto-fast 之类。
            //   参考实现实测：远程目录会多出 zai_auto / zai_auto-fast，
            //   它们不是可指定的模型本体，选上只会静默回落到默认路由。
            //   规则：剥前缀后以 auto 开头，或名字里有「自动」。
            val lowId = stripped.lowercase()
            val lowName = o.str("name").lowercase()
            if (lowId.startsWith("auto") || lowName.contains("自动")) continue
            out.add(
                ProviderModel(
                    id = stripped,
                    name = o.str("name").ifEmpty { stripped },
                    contextWindow = o.get("contextWindow")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L,
                    extra = buildMap {
                        put("routeId", route)
                        o.str("creditConsumptionLevel").takeIf { it.isNotEmpty() }?.let { put("desc", it) }
                    },
                )
            )
        }
        return out.ifEmpty { null }
    }

    override fun listModels(account: ProviderAccount?): ProviderModelCatalogView {
        if (account == null) {
            // 没有账号不算「失败」——登录前本就不该有模型，不能报红吓人。
            // （约定与 CodeBuddy / 小浣熊 一致：空目录 + 无 error）
            return ProviderModelCatalogView(models = emptyList(), fromFallback = false, error = "")
        }
        val credential = AutoClawCredential.parse(account.secret)
            ?: return ProviderModelCatalogView(models = catalog, fromFallback = true, error = "")

        val key = credential.userId.ifEmpty { account.uid }
        val cached = remoteCatalog[key]
        if (cached != null && nowMs() - cached.at < REMOTE_CATALOG_TTL_MS) {
            return ProviderModelCatalogView(cached.models, fromFallback = false, error = "")
        }
        val remote = fetchRemoteCatalog(credential)
        if (remote != null) {
            remoteCatalog[key] = RemoteCatalog(remote, nowMs())
            hooks.onLog("AutoClaw 远程模型目录 ${remote.size} 个：${remote.joinToString { it.id }}")
            return ProviderModelCatalogView(remote, fromFallback = false, error = "")
        }
        // 拉不到就用上次成功的；再不然用静态表
        if (cached != null) return ProviderModelCatalogView(cached.models, fromFallback = true, error = "")
        return ProviderModelCatalogView(models = catalog, fromFallback = true, error = "")
    }

    private fun nowMs(): Long = System.currentTimeMillis()

    /** 「刷新模型目录」按钮会先调这个：清掉远程缓存，强制重拉。 */
    override fun invalidateModelCache() {
        remoteCatalog.clear()
    }

    /** 从缓存的远程目录里按 id/name 找真实 routeId（找不到返回 null → 调用方走前缀猜测）。 */
    private fun remoteRouteIdOf(credential: AutoClawCredential, modelKey: String): String? {
        val key = credential.userId.ifEmpty { credential.accessToken }
        val list = remoteCatalog[key]?.models ?: return null
        val want = modelKey.trim().lowercase()
        return list.firstOrNull { it.id.lowercase() == want || it.name.lowercase() == want }
            ?.let { it.extra["routeId"] }
    }

    override fun resolveModel(requested: String): String {
        val key = requested.substringAfterLast('/').trim()
        if (key.isEmpty()) return "glm-5.3-flash"
        // 含下划线的已经是 route id，原样放行供高级用户直填
        if (key.contains('_')) return key
        // 目录里没有也放行：上游可能已上线新模型，交给它自己判定
        return key
    }

    // ------------------------------------------------------------------ 对话

    private val sandbox = AutoClawSandbox { hooks.onLog(it) }

    override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall {
        val credential = AutoClawCredential.parse(account.secret)
            ?: return FailedChatCall(401, "凭证损坏，请重新登录")

        val body = runCatching { JsonParser.parseString(openAiBody).asJsonObject }.getOrNull()
            ?: return FailedChatCall(400, "请求体不是合法 JSON")
        val stream = body.get("stream")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false

        val modelKey = resolveModel(body.str("model"))
        // 远程目录里记录的真实 routeId 优先（zai_glm-5.3-flashx 这种靠猜前缀得不到）
        val routeId = remoteRouteIdOf(credential, modelKey) ?: AutoClawConstants.routeId(modelKey)

        // body 里的 model 给裸名；推理不认 route id 前缀，只认裸名 + x-openclaw-model
        val outbound = body.deepCopy().apply {
            // ★ 沙箱网关的路由规则（来自 autoclaw2api 的 prepareModelBody）：
            // body.model 固定写 "openclaw"（agent 目标名），真正的后端模型走
            // x-openclaw-model 头。直接传裸模型名会让网关串号（请求 glm 却返回 DeepSeek）。
            addProperty("model", "openclaw")
            // 官方声明 requiresReasoningContentOnAssistantMessages：
            // assistant 消息缺 reasoning_content 会 400，补空串
            body.get("messages")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { el ->
                val m = runCatching { el.asJsonObject }.getOrNull() ?: return@forEach
                if (m.str("role") == "assistant" && m.get("reasoning_content") == null) {
                    m.addProperty("reasoning_content", "")
                }
            }
        }.toString()

        // 1) 准备沙箱（缓存 → list → apply），没有沙箱无法对话
        // ★ 先保鲜凭证：access token 过期时上游会回 410000 / 401，
        //   流式下更糟——错误 JSON 会被当成流数据转发，客户端只看到「上游流式响应没有任何数据」。
        var usedCred = credential
        var box: AutoClawSandbox.Box = sandbox.ensure(usedCred)
            ?: run {
                hooks.onLog("AutoClaw 拿不到沙箱，无法对话")
                return FailedChatCall(503, "拿不到 AutoClaw 沙箱，请稍后重试")
            }
        // 2) 唤醒（不唤醒会超时/503）
        //    ★ wake 404 = 这个沙箱在服务端已经不存在（被回收/销毁）。ensure() 只看
        //      endTimestamp，本地还以为它活着 → 这时必须重建，否则后面 chat 必然 404。
        if (!sandbox.wake(usedCred, box)) {
            hooks.onLog("AutoClaw 唤醒失败（沙箱可能已回收），重建沙箱")
            val rebuilt = sandbox.forceApply(usedCred, excludeId = box.id) ?: sandbox.ensure(usedCred.copy(sandboxId = "", sandboxEndpoint = "", sandboxEnd = 0L))
            if (rebuilt != null) {
                box = rebuilt
                sandbox.wake(usedCred, box)
                hooks.onAccountUpdated(
                    account.copy(
                        secret = usedCred.copy(
                            sandboxId = rebuilt.id,
                            sandboxEndpoint = rebuilt.endpoint,
                            sandboxEnd = rebuilt.endTimestamp,
                        ).toSecret(),
                    ),
                )
            }
        }

        hooks.onLog("AutoClaw 对话 model=$modelKey route=$routeId stream=$stream sandbox=${box.id} bodyLen=${outbound.length}")

        // 3) 打沙箱网关
        var (status, input, err) = sandbox.chat(
            usedCred, box, outbound, stream,
            backendModel = AutoClawConstants.bodyModel(routeId),
        )

        // ★ token 过期：刷新一次再重试。410000 / 401 / access token expired 都是同一个问题。
        if (isTokenExpired(status, err)) {
            hooks.onLog("AutoClaw token 已过期（HTTP $status），刷新后重试")
            val refreshed = refreshAccount(account, 0)
            if (refreshed != null) {
                val newCred = AutoClawCredential.parse(refreshed.secret)
                if (newCred != null) {
                    hooks.onAccountUpdated(refreshed)
                    usedCred = newCred
                    val newBox = sandbox.ensure(usedCred)
                    if (newBox != null) {
                        box = newBox
                        sandbox.wake(usedCred, box)
                        val retry = sandbox.chat(
                            usedCred, box, outbound, stream,
                            backendModel = AutoClawConstants.bodyModel(routeId),
                        )
                        status = retry.first
                        input = retry.second
                        err = retry.third
                    }
                }
            }
        }

        // ★ 沙箱 404「Not found」：服务端已把缓存里的 sandboxId 清掉（长时间空闲 / 被回收），
        //   而 ensure() 只看 endTimestamp 判断过期，本地还以为它活着 → 一直打同一个死沙箱。
        //   回应：从沙箱列表重新挑一个（或重新申请）并重试一次。
        //   ★ 重试不要求「新 id 与旧 id 不同」：list 里可能还挂着那个已回收的旧沙箱，
        //     ensure() 选中它 id 就没变化，但重新 wake 之后它可能已被重建；也可能确实没变
        //     （服务端列表缓存）。不管怎样，多打一次比直接 503 强。
        if (status == 404 || err.contains("Not found", ignoreCase = true)) {
            hooks.onLog("AutoClaw 沙箱 ${box.id.take(12)} 已失效（404），重新申请后重试")
            val fresh = sandbox.forceApply(usedCred, excludeId = box.id)
                ?: sandbox.ensure(usedCred.copy(sandboxId = "", sandboxEndpoint = "", sandboxEnd = 0L))
            if (fresh != null) {
                box = fresh
                sandbox.wake(usedCred, box)
                hooks.onAccountUpdated(
                    account.copy(
                        secret = usedCred.copy(
                            sandboxId = fresh.id,
                            sandboxEndpoint = fresh.endpoint,
                            sandboxEnd = fresh.endTimestamp,
                        ).toSecret(),
                    ),
                )
                val retry = sandbox.chat(
                    usedCred, box, outbound, stream,
                    backendModel = AutoClawConstants.bodyModel(routeId),
                )
                status = retry.first
                input = retry.second
                err = retry.third
            }
        }

        if (status !in 200..299 || input == null) {
            hooks.onLog("AutoClaw 对话失败 HTTP $status：${err.take(300)}")
            return FailedChatCall(if (status == 0) 0 else status, mapError(status, err))
        }

        // 4) 沙箱端点可能轮换，把最新的沙箱信息写回账号
        if (box.id != credential.sandboxId || box.endpoint != credential.sandboxEndpoint) {
            runCatching {
                hooks.onAccountUpdated(
                    account.copy(
                        secret = credential.copy(
                            sandboxId = box.id,
                            sandboxEndpoint = box.endpoint,
                            sandboxEnd = box.endTimestamp,
                        ).toSecret(),
                    ),
                )
            }
        }

        if (!stream) {
            val text = runCatching { input.readBytes().toString(Charsets.UTF_8) }.getOrDefault("")
            return AggregatedChatCall(status, text)
        }
        return StreamingChatCall(status, input) { runCatching { input.close() } }
    }

    /** 上游的「凭证过期」判据：410000 / 401 / access token expired。 */
    private fun isTokenExpired(status: Int, err: String): Boolean {
        if (status == 401) return true
        val text = err.lowercase()
        return "410000" in text || "access token expired" in text || "token expired" in text
    }

    /**
     * access token 是否临期（该刷新了）。
     *
     * 解析 JWT 的 `exp`；解析不出来时返回 **true**（宁可按临期处理，
     * 因为刷新的代价远小于拿过期 token 去撞 401 后禁用账号）。
     */
    private fun isTokenExpiring(accessToken: String, skewSeconds: Long): Boolean {
        val raw = AutoClawConstants.stripBearer(accessToken)
        val parts = raw.split('.')
        // ★ 解析不出就**不刷新**（与参考实现一致：`None => false`）。
        //   之前返回 true 的后果：token 若不是标准 JWT，每个请求都触发刷新，
        //   高频刷新把 refresh_token 轮换掉 → 一天后集体掉线。
        if (parts.size < 2) return false
        val exp = runCatching {
            var b64 = parts[1].replace('-', '+').replace('_', '/')
            val remainder = b64.length % 4
            if (remainder != 0) b64 += "=".repeat(4 - remainder)
            val payload = java.util.Base64.getDecoder().decode(b64)
            val obj = JsonParser.parseString(String(payload, Charsets.UTF_8)).asJsonObject
            obj.get("exp")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
        }.getOrDefault(0L)
        if (exp <= 0L) return false
        val now = System.currentTimeMillis() / 1000
        val skew = if (skewSeconds > 0) skewSeconds else 300L
        return now >= exp - skew
    }

    /** 诊断：返回 token 的 exp（秒），解析不出返回 -1。 */
    private fun tokenExp(accessToken: String): Long {
        val raw = AutoClawConstants.stripBearer(accessToken)
        val parts = raw.split('.')
        if (parts.size < 2) return -1L
        return runCatching {
            var b64 = parts[1].replace('-', '+').replace('_', '/')
            val remainder = b64.length % 4
            if (remainder != 0) b64 += "=".repeat(4 - remainder)
            val payload = java.util.Base64.getDecoder().decode(b64)
            val obj = JsonParser.parseString(String(payload, Charsets.UTF_8)).asJsonObject
            obj.get("exp")?.takeIf { it.isJsonPrimitive }?.asLong ?: -1L
        }.getOrDefault(-1L)
    }

    // ------------------------------------------------------------------ 刷新

    /**
     * 刷新单飞锁：同一账号并发刷新只让一个真正发请求，其余等它的结果。
     *
     * ★ 为什么必须有（2026-11-11 线上掉线事故的根因）：
     *   AutoClaw 的 refresh 会**轮换 refresh_token** —— 响应里给新的，
     *   旧的立即作废。没有单飞时，两个并发请求各拿同一个 refresh_token 去刷，
     *   第一个成功（旧 token 作废），第二个必然 `400000 User not logged in`。
     *   配合「每次对话都刷新」的旧逻辑，账号会被高频并发刷新打成掉线。
     *
     * 参考实现用进程级 `refresh_flight` 表做同样的事（见 Agent2Providers 的 refresh.rs）。
     */
    private val refreshLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    /** 最近一次刷新结果缓存：并发等待者直接复用它，不再发请求。 */
    private val refreshResults = java.util.concurrent.ConcurrentHashMap<String, ProviderAccount>()

    /**
     * 定期无条件刷新一次（保鲜任务专用）。
     *
     * ★ 为什么必须无条件：AutoClaw 服务端会**轮换 refresh_token**，长期不用的
     *   那份会被判定失效，此后刷新只会返回 `400000 User not logged in`，
     *   只能重新登录。官方桌面端每小时无条件刷一次（`reason: hourly_forced`）
     *   正是为了把 refresh_token「温着」。这就是「一天掉一次线」的根因。
     */
    override fun keepAliveCredential(account: ProviderAccount): ProviderAccount? {
        val credential = AutoClawCredential.parse(account.secret) ?: return null
        if (credential.refreshToken.isEmpty()) return null
        // 与 refreshAccount 共用同一把单飞锁，避免和请求路径的刷新撞车
        val lock = refreshLocks.computeIfAbsent(account.uid) { Any() }
        return synchronized(lock) { doRefresh(account, credential) }
    }

    override fun refreshAccount(account: ProviderAccount, skewSeconds: Long): ProviderAccount? {
        val credential = AutoClawCredential.parse(account.secret) ?: return null
        if (credential.refreshToken.isEmpty()) {
            hooks.onLog("AutoClaw 刷新 → 该账号没有 refresh_token，无法刷新")
            return null
        }
        // 没临期就别刷：每次对话都刷会多一次上游往返，还会因高频刷新触发 token 轮换
        // 判断依据优先用凭证里存的 expiresAt（登录/刷新时写入），
        // 它解析不出再退回解析 JWT —— 避免每次都做 Base64 解码。
        val expiring = if (credential.expiresAt > 0L) {
            System.currentTimeMillis() / 1000 >= credential.expiresAt - (if (skewSeconds > 0) skewSeconds else 300L)
        } else {
            isTokenExpiring(credential.accessToken, skewSeconds)
        }
        hooks.onLog("AutoClaw 刷新判断 expiring=$expiring skew=$skewSeconds exp=${tokenExp(credential.accessToken)}")
        if (!expiring) {
            return null
        }

        // ★ 单飞：同一账号串行刷新，后到者复用前者的结果
        val lock = refreshLocks.computeIfAbsent(account.uid) { Any() }
        synchronized(lock) {
            // 拿到锁后先看别人是不是刚刷完（refresh_token 指纹变了就是刷过了）
            val cached = refreshResults[account.uid]
            if (cached != null) {
                val cachedCred = AutoClawCredential.parse(cached.secret)
                if (cachedCred != null && cachedCred.refreshToken != credential.refreshToken) {
                    hooks.onLog("AutoClaw 刷新 → 复用并发刷新的结果")
                    return cached
                }
            }
            val result = doRefresh(account, credential)
            if (result != null) refreshResults[account.uid] = result
            return result
        }
    }

    /** 实际发刷新请求（调用方已持单飞锁）。 */
    private fun doRefresh(account: ProviderAccount, credential: AutoClawCredential): ProviderAccount? {

        val body = JsonObject().apply {
            // ★ 必须剥掉可能的 `Bearer ` 前缀：登录响应的 refresh_token 有时自带前缀，
            //   原样发给上游会得到 `400000 用户未登录`（上游把 "Bearer eyJ..." 整体当 token 校验）。
            addProperty(
                "refresh_token",
                AutoClawConstants.stripBearer(credential.refreshToken),
            )
            // ★ device_id 的取舍（对齐参考实现 refresh.rs:311-323）：
            //   凭证里已经存了就用它，没有才回落到 JWT / 本地派生。
            //   登录时上游可能改签自己的 device_id 进 JWT，来回切换会让上游
            //   认为「设备变了」而拒绝刷新（400000）。
            val fromJwt = deviceIdFromToken(credential.accessToken)
            val dev = credential.deviceId.ifEmpty { fromJwt.ifEmpty { deviceId() } }
            addProperty("device_id", dev)
            addProperty("source_id", AutoClawConstants.SOURCE_ID)
            hooks.onLog(
                "AutoClaw 刷新请求 device=${dev.take(12)} stored=${credential.deviceId.take(12)} " +
                    "jwtDevice=${fromJwt.take(12)} local=${deviceId().take(12)} " +
                    "rt=${credential.refreshToken.take(10)}",
            )
        }.toString()

        // ★ 必须带 authorization：漏了上游回 `400000 User not logged in`，
        //   看起来像 refresh_token 失效，实际是没带 token（2026-11-11 修复）。
        // ★ 必须按账号地区选域名：国内号只有 acceleration 域能刷新。
        //   之前写死 AutoClawConstants.USER_API（国际版 autoglm-api.autoglm.ai），
        //   国内账号刷新时上游根本认不出这个 refresh_token，恒定回
        //   `400000 用户未登录`——看起来像凭证失效，实际是打错了域。
        //   这是「24 小时必掉线」的真正根因（2026-11-16）。
        val userApi = AutoClawConstants.userApiHost(credential.realm)
        var (status, text) = httpPost(
            "$userApi${AutoClawConstants.PATH_REFRESH}",
            body,
            AutoClawConstants.userApiHeaders(credential.accessToken),
        )
        if (status !in 200..299) {
            hooks.onLog("AutoClaw 刷新 → HTTP $status ${text.take(200)}（域=$userApi）")
            return null
        }

        var root = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return null
        var code = root.get("code")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
        // 400002 = 刷新签名校验失败：参考实现会降级打 agent-refresh 再试一次
        if (code == 400002) {
            hooks.onLog("AutoClaw refresh 签名失败（400002），降级打 agent-refresh")
            val (s2, t2) = httpPost(
                "$userApi${AutoClawConstants.PATH_REFRESH_LEGACY}",
                body,
                AutoClawConstants.userApiHeaders(credential.accessToken),
            )
            if (s2 in 200..299) {
                status = s2
                text = t2
                root = runCatching { JsonParser.parseString(t2).asJsonObject }.getOrNull() ?: root
                code = root.get("code")?.takeIf { it.isJsonPrimitive }?.asInt ?: code
            }
        }
        if (code != 0) {
            // 原样打出来：400000 既可能是 refresh_token 真失效，也可能是请求没带/带错 token
            hooks.onLog("AutoClaw 刷新失败 code=$code msg=${root.str("msg").take(80)} | 原文=${text.take(200)}")
            return null
        }
        val data = root.obj("data") ?: root
        // 字段名以实测为准；这里同时容忍驼峰/下划线两种写法，取不到就不动原值
        // ★ 剥掉可能的 Bearer 前缀再存：上游给的 access_token 自带前缀时，
        //   后面拼接 authorization 会变成 `Bearer Bearer eyJ…` → 非法 JWT → 恒定 401。
        val newToken = data.str("access_token").ifEmpty { data.str("accessToken") }
            .let { AutoClawConstants.stripBearer(it) }
        if (newToken.isEmpty()) {
            hooks.onLog("AutoClaw 刷新拿不到 access_token，响应字段=${data.keySet().joinToString(",")}")
            return null
        }
        val newRefresh = data.str("refresh_token").ifEmpty { data.str("refreshToken") }
            .let { AutoClawConstants.stripBearer(it) }
            .ifEmpty { credential.refreshToken }

        // ★ 上游对已失效的 refresh_token 会「宽容地返回旧值」而不报错。
        //   此时 token/refresh 都没变，若旧 token 已过期，就是彻底失效了 ——
        //   必须明确失败，否则会静默失效（对齐上游 3.4.1 的修复）。
        if (newToken == credential.accessToken && newRefresh == credential.refreshToken) {
            // 判断旧 token 还有没有效：优先看存的 expiresAt，没有再解析 JWT
            val expNow = tokenExp(credential.accessToken)
            val effectiveExp = when {
                credential.expiresAt > 0L -> credential.expiresAt
                expNow > 0L -> expNow
                else -> 0L
            }
            val stillValid = effectiveExp <= 0L || effectiveExp > System.currentTimeMillis() / 1000
            if (!stillValid) {
                hooks.onLog("AutoClaw 刷新未返回新 token（上游按旧值返回）且旧 token 已过期，需重新登录")
                return null
            }
            hooks.onLog("AutoClaw 刷新返回旧 token（服务端未轮换，但仍在有效期内）")
            // ★ 返回原账号而不是 null：调用方据此知道「凭证没问题」。
            //   返回 null 会被上层当成刷新失败（保鲜任务会记「未续期」）。
            return account
        }

        // 新 token 的到期时间：优先 JWT 的 exp，解析不出就沿用旧值
        val newExp = tokenExp(newToken).let { if (it > 0L) it else credential.expiresAt }

        hooks.onLog("AutoClaw 刷新成功 token=${newToken.take(12)}… exp=$newExp")
        val updated = credential.copy(
            accessToken = newToken,
            refreshToken = newRefresh,
            // 新 token 的 sub/uid 可能为空，沿用旧值（参考实现同样保留）
            userId = credential.userId,
            userName = credential.userName,
            expiresAt = newExp,
        )
        return account.copy(secret = updated.toSecret())
    }

    // ------------------------------------------------------------------ 短信登录（国内站）

    override fun sendSmsCode(phone: String, ccode: String): String = smsLogin.sendSmsCode(phone, ccode)

    override fun loginBySmsCode(
        phone: String,
        code: String,
        msgid: String,
        ccode: String,
    ): ProviderAccount = smsLogin.loginBySmsCode(phone, code, msgid, ccode)

    override fun importCredentials(raw: String): ProviderAccount? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null

        // 支持三种形态：完整 JSON / 直接粘贴 access token / "账号<TAB>access<TAB>refresh"
        val credential = if (trimmed.startsWith("{")) {
            runCatching { JsonParser.parseString(trimmed).asJsonObject }.getOrNull()?.let { o ->
                val token = o.str("access_token").ifEmpty { o.str("accessToken") }
                if (token.isEmpty()) null
                else AutoClawCredential(
                    accessToken = token,
                    refreshToken = o.str("refresh_token").ifEmpty { o.str("refreshToken") },
                    userId = o.str("user_id").ifEmpty { o.str("userId") },
                    userName = o.str("user_name").ifEmpty { o.str("userName") },
                )
            }
        } else {
            val parts = trimmed.split('\t', '|').map { it.trim() }.filter { it.isNotEmpty() }
            when (parts.size) {
                1 -> AutoClawCredential(accessToken = parts[0])
                2 -> AutoClawCredential(accessToken = parts[0], refreshToken = parts[1])
                else -> AutoClawCredential(
                    accessToken = parts[0],
                    refreshToken = parts[1],
                    userName = parts[2],
                )
            }
        } ?: return null

        if (credential.accessToken.isEmpty()) return null
        val uid = credential.userId.ifEmpty {
            // 没有 user_id 时用 token 的哈希做稳定标识，保证重复导入不会产生新账号
            val digest = java.security.MessageDigest.getInstance("MD5")
                .digest(credential.accessToken.toByteArray())
            digest.joinToString("") { "%02x".format(it) }.take(16)
        }
        return ProviderAccount(
            providerId = id,
            uid = uid,
            nickname = credential.userName.ifEmpty { displayName },
            secret = credential.toSecret(),
        )
    }

    // ------------------------------------------------------------------ 任务

    /**
     * 任务清单（硬编码，2026-11-10 实机流水验证）。
     *
     * 为什么不读 task-list：那份列表只有 4 条 daily，**不含两个 lobster 新手任务**，
     * 但 `task-complete` 提交 lobster id 确实能领到 500+500（14:55 流水实证）。
     * 所以新手任务只能硬编码提交，不能以 task-list 为准。
     *
     * 另一类「每周限时激励 +5000」「随时随地使用 AutoClaw +500」是登录型奖励，
     * 上游只在官方 App 登录时下发，API 领不了，这里不做也不假装能做。
     */
    private val dailyTasks = listOf("daily_signin" to 200)
    private val newbieTasks = listOf(
        "newbie_cloud_lobster" to 500,
        "newbie_local_lobster" to 500,
    )

    override fun performAction(
        account: ProviderAccount,
        action: String,
        payload: JsonObject,
    ): ProviderActionResult {
        val credential = AutoClawCredential.parse(account.secret)
            ?: return ProviderActionResult.failure("凭证损坏")
        return when (action) {
            // 每日签到 = 签到 + 灵感中心 + 登录活跃（活动福利，见 claimDaily）
            ACTION_CHECKIN_DAILY -> claimDaily(credential, account.uid)

            // 新手任务：只领旧版两个 lobster，不触发活跃钩子
            ACTION_TASKS -> claimTasks(credential, newbieTasks, "新手任务")

            // 批量签到：全领一遍，含活跃触发
            ACTION_CHECKIN -> claimDaily(credential, account.uid, includeNewbie = true)

            else -> ProviderActionResult.unsupported(action)
        }
    }

    /**
     * 每日签到（含活动福利触发）。
     *
     * 照搬 ProvidersPlugin/Agent2Providers 的分层：
     *   1. 先领任务，成败就是这条结果行的成败
     *   2. 看本次有没有涨分
     *   3. 没涨 → 打一次 user-info（客户端启动同款「登录」动作）让服务端发 campaign 奖
     *      涨了就不打（用户当天开过客户端时零浪费）
     *
     * 这样「每日签到」的文案只反映签到本身，不再和 5000 混在一起。
     */
    private fun claimDaily(
        credential: AutoClawCredential,
        uid: String = "",
        includeNewbie: Boolean = false,
    ): ProviderActionResult {
        val tasks = if (includeNewbie) dailyTasks + newbieTasks else dailyTasks
        val base = claimTasks(credential, tasks, "签到", withInspiration = true)

        // 本次已涨分就不再打钩子
        if (base.kind != "already") return base

        // 没涨分（今天已领过或上游幂等）：补一次登录活跃。
        // 活动奖（周激励 5000 / 新手 7 天礼）和签到是两套发放，签到「已领过」不代表活动奖也到了。
        val before = sandbox.points(credential)
        if (uid.isNotEmpty()) {
            if (activeTriggeredOn[uid] == todayKey()) return base
            activeTriggeredOn[uid] = todayKey()
        }
        if (!triggerLoginActive(credential)) return base
        Thread.sleep(PROMOTION_SETTLE_MS)
        val after = sandbox.points(credential)
        val gained = if (before != null && after != null) (after - before).toInt() else 0
        return if (gained > 0) {
            ProviderActionResult.success("签到 +$gained 积分（当前 ${after?.toLong() ?: "-"}）")
        } else {
            base
        }
    }

    /**
     * 领取一组任务。
     *
     * **判定只信积分增量**：上游 `task-complete` 的响应里没有 `success` 字段，
     * 之前按 `success == true` 判定，缺字段就当成「已领完」，
     * 于是明明领到了（流水 +500 已入账）界面却报「已领完」。
     *
     * 现在：只要 HTTP 2xx 就算提交成功；涨分才算真到账；
     * 提交了但没涨分，如实说「已提交」而不是谎报「已领完」。
     */
    private fun claimTasks(
        credential: AutoClawCredential,
        tasks: List<Pair<String, Int>>,
        label: String,
        withInspiration: Boolean = false,
    ): ProviderActionResult {
        val before = sandbox.points(credential)
        var submitted = 0
        var already = 0
        val failures = mutableListOf<String>()

        for ((taskId, _) in tasks) {
            val body = JsonObject().apply { addProperty("task_id", taskId) }.toString()
            val (status, text) = signedPost(
                "${AutoClawConstants.userApiHost(credential.realm)}/autoclaw-proxy/proxy/autoclaw-task-complete",
                credential,
                body,
            )
            if (status !in 200..299) {
                failures.add("$taskId(HTTP $status)")
                continue
            }
            submitted++
            // 上游对已领过的任务回 already_completed=true；这个字段可信，如实计数
            val done = runCatching { JsonParser.parseString(text).asJsonObject }
                .getOrNull()?.obj("data")
                ?.get("already_completed")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false
            if (done) already++
            hooks.onLog("AutoClaw $label $taskId → ${text.take(200)}")
        }
        if (withInspiration) claimInspiration(credential)?.let { submitted++ }

        val after = sandbox.points(credential)
        val gained = if (before != null && after != null) (after - before).toInt() else 0
        val allAlready = submitted > 0 && already == submitted
        return when {
            gained > 0 -> ProviderActionResult.success("$label +$gained 积分（当前 ${after?.toLong() ?: "-"}）")
            failures.isNotEmpty() -> ProviderActionResult.failure("$label 失败：${failures.joinToString(",")}")
            allAlready -> ProviderActionResult.success("${label}今日已领取").copy(kind = "already")
            // 提交成功但没涨分：上游幂等，通常是今天已经领过（task-list 状态滞后）
            submitted > 0 -> ProviderActionResult.success("${label}今日已领取").copy(kind = "already")
            else -> ProviderActionResult.failure("没有可领取的任务")
        }
    }

    /**
     * 领灵感中心奖励。返回「已领过/无条目」的计数用于文案。
     *
     * 链路：`inspiration-center` 取 `inspiration_id` → `inspiration-task-complete` 领奖。
     * 之前直接调 `daily_inspiration_center` 任务 id 是错的，那个 task 不存在。
     * 幂等：560118 = 今日已完成。
     */
    private fun claimInspiration(credential: AutoClawCredential): Int? {
        val host = AutoClawConstants.userApiHost(credential.realm)
        val listBody = JsonObject().apply {
            addProperty("source_id", AutoClawConstants.SOURCE_ID)
            addProperty("device_id", deviceId())
            addProperty("biz_app_id", "autoclaw")
        }.toString()
        val (ls, lt) = signedPost("$host/agentdr/v1/assistant/inspiration-center", credential, listBody)
        if (ls !in 200..299) return null
        val root = runCatching { JsonParser.parseString(lt).asJsonObject }.getOrNull() ?: return null
        val arr = (root.obj("data")?.get("list") ?: root.get("list"))
            ?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
        var already = 0
        for (el in arr) {
            val o = runCatching { el.asJsonObject }.getOrNull() ?: continue
            val id = o.str("inspiration_id").ifEmpty { o.str("id") }
            if (id.isEmpty()) continue
            val body = JsonObject().apply {
                addProperty("source_id", AutoClawConstants.SOURCE_ID)
                addProperty("device_id", deviceId())
                addProperty("inspiration_id", id)
            }.toString()
            val (cs, ct) = signedPost(
                "$host/agentdr/v1/assistant/inspiration-task-complete",
                credential,
                body,
            )
            if (cs !in 200..299) continue
            val code = runCatching { JsonParser.parseString(ct).asJsonObject }
                .getOrNull()?.get("code")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
            if (code != 0) already++
        }
        return already
    }

    /**
     * 打「登录活跃」钩子，触发服务端 `event_type=autoclaw_user_active` 的活动奖。
     *
     * ★ 关键发现（来源：ProvidersPlugin/Agent2Providers 插件源码 checkin.rs 注释，
     *   ​2026-10-15 实测）：服务端把「登录」的判据挂在 `POST /userapi/v1/user-info` 上，
     *   这是客户端每次启动都会打的接口。签到本身、`refresh` 强制刷新、home-fetch
     *   **都不触发**发放；只有 user-info 打下去，「每周限时激励 5000」「随时随地使用
     *   AutoClaw 500」这类无 grant_id 的 campaign 奖才立刻入账。
     *
     * 特性：只带 access token（不轮换 token，无副作用）、幂等（重复调用不重复入账）、
     * 版本无关。body 与客户端 `withWebInfo` 一致：source_id + device_id。
     */
    private fun triggerLoginActive(credential: AutoClawCredential): Boolean {
        val body = JsonObject().apply {
            addProperty("source_id", AutoClawConstants.SOURCE_ID)
            addProperty("device_id", deviceId())
        }.toString()
        val (status, text) = signedPost(
            "${AutoClawConstants.userApiHost(credential.realm)}/userapi/v1/user-info",
            credential,
            body,
        )
        val ok = status in 200..299
        hooks.onLog("AutoClaw 登录活跃钩子 HTTP $status${if (ok) "" else "：" + text.take(150)}")
        return ok
    }

    /** 触发活跃钩子后的等待：服务端发放有延迟，参考实现用 1500ms 复核。 */
    private val PROMOTION_SETTLE_MS = 1500L

    /** 带签名的 POST（userapi 走小写 authorization）。 */
    private fun signedPost(url: String, credential: AutoClawCredential, body: String): Pair<Int, String> {
        val ts = System.currentTimeMillis() / 1000
        val token = if (credential.accessToken.startsWith("Bearer ")) {
            credential.accessToken
        } else {
            "Bearer ${credential.accessToken}"
        }
        return try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("X-Version", AutoClawConstants.CLIENT_VERSION)
                setRequestProperty("X-Tm", "linux")
                setRequestProperty("X-Product", "autoclaw")
                setRequestProperty("X-Client-Type", "pc")
                setRequestProperty("X-Channel", "official")
                setRequestProperty("X-Auth-Appid", AutoClawConstants.APP_ID)
                setRequestProperty("X-Auth-TimeStamp", ts.toString())
                setRequestProperty("X-Auth-Sign", AutoClawConstants.sign(ts))
                setRequestProperty("X-Trace-Id", java.util.UUID.randomUUID().toString())
                setRequestProperty("X-Lang", "zh-CN")
                // ★ 小写 authorization：大写会被拒（参考实现实测）
                setRequestProperty("authorization", token)
                val bytes = body.toByteArray(Charsets.UTF_8)
                setFixedLengthStreamingMode(bytes.size)
                outputStream.use { it.write(bytes) }
            }
            val status = conn.responseCode
            val text = runCatching {
                (if (status in 200..299) conn.inputStream else conn.errorStream)
                    ?.readBytes()?.toString(Charsets.UTF_8).orEmpty()
            }.getOrDefault("")
            runCatching { conn.disconnect() }
            status to text
        } catch (e: Exception) {
            hooks.onLog("AutoClaw 签到异常 ${e.javaClass.simpleName}：${e.message}")
            0 to ""
        }
    }

    /** 带签名的 GET（userapi 走小写 authorization），用于读任务列表。 */
    private fun signedGet(url: String, credential: AutoClawCredential): Pair<Int, String> {
        val ts = System.currentTimeMillis() / 1000
        val token = if (credential.accessToken.startsWith("Bearer ")) {
            credential.accessToken
        } else {
            "Bearer ${credential.accessToken}"
        }
        return try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/json")
                setRequestProperty("X-Version", AutoClawConstants.CLIENT_VERSION)
                setRequestProperty("X-Tm", "linux")
                setRequestProperty("X-Product", "autoclaw")
                setRequestProperty("X-Client-Type", "pc")
                setRequestProperty("X-Channel", "official")
                setRequestProperty("X-Auth-Appid", AutoClawConstants.APP_ID)
                setRequestProperty("X-Auth-TimeStamp", ts.toString())
                setRequestProperty("X-Auth-Sign", AutoClawConstants.sign(ts))
                setRequestProperty("X-Trace-Id", java.util.UUID.randomUUID().toString())
                setRequestProperty("X-Lang", "zh-CN")
                setRequestProperty("authorization", token)
            }
            val status = conn.responseCode
            val text = runCatching {
                (if (status in 200..299) conn.inputStream else conn.errorStream)
                    ?.readBytes()?.toString(Charsets.UTF_8).orEmpty()
            }.getOrDefault("")
            runCatching { conn.disconnect() }
            status to text
        } catch (e: Exception) {
            hooks.onLog("AutoClaw GET 异常 ${e.javaClass.simpleName}：${e.message}")
            0 to ""
        }
    }

    /**
     * 积分。接口来自开源项目 `ZFXing-lite/autoclaw2api`：
     * `GET /agent-assetmgr/api/v2/wallets?biz_app_id=autoclaw` → `total_balance`。
     *
     * 之前猜的 `/autoclaw-proxy/proxy/autoclaw-user-info` 不存在，所以额度永远刷不出来。
     */
    /** 活跃钩子的日锁：key = uid，value = 已触发的北京日期。 */
    private val activeTriggeredOn = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** 北京日期键（与上游 grant_date 同口径）。 */
    private fun todayKey(): String {
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
        return fmt.format(java.util.Date())
    }

    /**
     * 每天自动打一次「登录活跃」，让服务端发放 campaign 奖。
     *
     * 覆盖三类「活跃即发」的活动（判据来自 ProvidersPlugin/Agent2Providers 的实测记录）：
     * - `autoclaw_user_active_reward`：周/日福利（如每周限时激励 5000）
     * - `autoclaw_user_active_bonus`：一次性大礼包（如 20000）
     * - `autoclaw_user_signup_day_N`：新手 7 天登录礼（新号每天都有）
     *
     * 接口幂等，重复调用不重复入账；用日锁避免同一账号一天打多次。
     * 从额度刷新（creditInfo）和签到两条链路都会调用，谁先跑谁触发。
     */
    private fun maybeTriggerLoginActive(credential: AutoClawCredential, uid: String) {
        val today = todayKey()
        if (activeTriggeredOn[uid] == today) return
        // 先占位再触发：并发调用时只打一次
        activeTriggeredOn[uid] = today
        triggerLoginActive(credential)
    }

    override fun creditInfo(account: ProviderAccount): CreditInfo? {
        val credential = AutoClawCredential.parse(account.secret) ?: return null
        // 每次刷新额度先补一次活跃钩子：这是最稳的每日触发点（App 启动/手动刷新都会走）
        maybeTriggerLoginActive(credential, account.uid)
        val points = sandbox.points(credential) ?: return null
        return CreditInfo(balance = points.toLong(), known = true, detail = "AutoClaw 积分")
    }

    // ------------------------------------------------------------------ 错误分类

    override fun classify(status: Int, body: String): UpstreamError {
        val kind = when {
            status == 401 -> ErrorKind.SESSION_DEAD
            status == 429 -> ErrorKind.SOFT_RATE
            status == 404 -> ErrorKind.NOT_FOUND
            status == 0 -> ErrorKind.NETWORK
            // 限流可能以 HTTP 400 + 业务码 4011 出现（"requests have exceeded the rate limit"）：
            // 不识别会落进下面的 CLIENT 分支 → 立即中止、不换号不重试。
            status in 400..499 && isRateLimited(body) -> ErrorKind.SOFT_RATE
            status in 400..499 -> ErrorKind.CLIENT
            else -> ErrorKind.SERVER
        }
        return UpstreamError(kind = kind, message = extractMessage(body).ifEmpty { "上游 HTTP $status" })
    }

    /** 限流判定：业务码 4011 或响应文案含限流关键词。 */
    private fun isRateLimited(body: String): Boolean {
        val code = runCatching { JsonParser.parseString(body).asJsonObject.get("code")?.asLong }.getOrNull()
        if (code == 4011L) return true
        val lower = body.lowercase()
        return RATE_LIMIT_MARKERS.any { lower.contains(it) }
    }

    private fun mapError(status: Int, raw: String): String {
        val msg = extractMessage(raw)
        return when {
            msg.isNotEmpty() -> msg
            status == 401 -> "登录已过期，请重新登录"
            status == 429 -> "上游限流，请稍后重试"
            else -> "上游 HTTP $status"
        }
    }

    /** 上游错误体形如 `{"code":x,"msg":"..."}`，优先取 msg。 */
    private fun extractMessage(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        runCatching {
            val o = JsonParser.parseString(trimmed).asJsonObject
            val m = o.str("msg").ifEmpty { o.str("message") }
            if (m.isNotEmpty()) return m
        }
        return trimmed.take(200)
    }

    // ------------------------------------------------------------------ HTTP 工具

    private fun httpPost(
        url: String,
        body: String,
        headers: Map<String, String> = AutoClawConstants.userApiHeaders(),
    ): Pair<Int, String> = httpRequest(url, "POST", body, headers)

    private fun httpGet(url: String, headers: Map<String, String>): Pair<Int, String> =
        httpRequest(url, "GET", null, headers)

    private fun httpRequest(
        url: String,
        method: String,
        body: String?,
        headers: Map<String, String>,
    ): Pair<Int, String> = try {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 30_000
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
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
        hooks.onLog("AutoClaw 请求异常 ${e.javaClass.simpleName}：${e.message}")
        0 to ""
    }

    /** 设备标识：固定派生即可，服务端只用于风控关联，不做强校验。 */
    /**
     * 从 access token 的 JWT 里取 `device_id`（上游在登录时签进去的那个）。
     *
     * ★ 刷新接口要带登录时的同一个 device_id，否则上游可能判定
     *   `400000 User not logged in`（2026-11-14 排查方向）。
     * 取不到时回落到本地派生值。
     */
    private fun deviceIdFromToken(accessToken: String): String {
        val raw = AutoClawConstants.stripBearer(accessToken)
        val parts = raw.split('.')
        if (parts.size < 2) return ""
        return runCatching {
            var b64 = parts[1].replace('-', '+').replace('_', '/')
            val remainder = b64.length % 4
            if (remainder != 0) b64 += "=".repeat(4 - remainder)
            val payload = java.util.Base64.getDecoder().decode(b64)
            val obj = JsonParser.parseString(String(payload, Charsets.UTF_8)).asJsonObject
            obj.get("device_id")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        }.getOrDefault("")
    }

    private fun deviceId(): String {
        val digest = java.security.MessageDigest.getInstance("SHA-1")
            .digest("autoclaw-device".toByteArray())
        return digest.joinToString("") { "%02x".format(it) }.take(32)
    }

    // ------------------------------------------------------------------ Json 扩展

    private fun JsonObject.str(key: String): String =
        get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString.orEmpty()

    private fun JsonObject.arr(key: String): List<com.google.gson.JsonElement>? =
        get(key)?.takeIf { it.isJsonArray }?.asJsonArray?.toList()

    private fun JsonObject.obj(key: String): JsonObject? =
        get(key)?.takeIf { it.isJsonObject }?.asJsonObject

    private fun JsonObject.num(key: String): Double? =
        get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.let {
            runCatching { it.asDouble }.getOrNull()
        }

    private companion object {
        /** 远程模型目录缓存时长：5 分钟（与桌面端轮询周期一致）。 */
        private const val REMOTE_CATALOG_TTL_MS = 5 * 60 * 1000L

        /** 限流文案兜底（上游 400 + 4011 时用）。 */
        private val RATE_LIMIT_MARKERS = listOf(
            "exceeded the rate limit", "rate limit", "too many requests",
            "请求过于频繁", "限流",
        )
    }
}
