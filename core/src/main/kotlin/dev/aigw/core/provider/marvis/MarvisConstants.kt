package dev.aigw.core.provider.marvis

/**
 * 腾讯 Marvis（马维斯）网关协议常量。
 *
 * 上游只有两个用途的域名：
 *  - `yybadaccess.3g.qq.com`：`/v1/chat/completions` 是 OpenAI 兼容推理接口，
 *    只要 `Ual-Access-*` 头 + `uskey` 票据；登录 OAuth、续期与 `v3` 额度接口也在这个域
 *  - `snowflake.qq.com`：申请设备指纹 qimei36（见 [MarvisQimei]）
 *
 * 协议移植自 Android 参考实现 `mod1900/marvis-gateway`（`app/src/main/java/app/marvis/gateway/marvis/`）。
 */
object MarvisConstants {
    const val ID = "marvis"

    const val BASE = "https://yybadaccess.3g.qq.com"

    const val CHAT_PATH = "/v1/chat/completions"
    const val LOGIN_PATH = "/marvis_client_login/marvis_oauth"
    const val REFRESH_PATH = "/marvis_client_login/marvis_refresh_token"
    const val USER_INFO_PATH = "/marvis_client/marvis_get_user_info"
    const val WALLET_PATH = "/v3/marvis_get_wallet"

    const val QQ_AUTHORIZE = "https://graph.qq.com/oauth2.0/authorize"
    const val WX_AUTHORIZE = "https://open.weixin.qq.com/connect/qrconnect"

    const val QQ_APP_ID = "1903794758"
    const val WX_APP_ID = "wxb650708317d56f88"

    const val BUSINESS_ID = "marvis_client"

    /** v3 业务接口签名用的 accessKey —— 明文写在 Marvis 渲染层里，不是密钥。 */
    const val ACCESS_KEY = "fpzkeTlcGLVP37qiOWd29MyaOqaJYxMi"

    /** 模型网关的准入 UA，换成浏览器 UA 会被风控。 */
    const val CLIENT_UA = "AsyncOpenAI/Python 2.32.0"

    const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Marvis/1.60.3300.408 Chrome/152.0.7977.130 Electron/44.7.0 Safari/537.36"

    /**
     * 官方客户端 MarvisAgent 观测值（MarvisExt 用这一组）。
     *
     * 2026-12-23 对照最新 fork（magpie-marvis）更新：Windows 版
     * `clientVersion 1.60.3800.870` / `platformVersion 1.60.3800.92` /
     * `osVersion Windows-10-10.0.26200`，并补 `clientPlatform / clientPlatformVersion`。
     * 形状与旧值混用会被判 4100404——「形状和指纹缺一不可」。
     */
    const val CLIENT_AGENT_VERSION = "1.60.3800.870"
    const val CLIENT_OS_VERSION = "Windows-10-10.0.26200"
    const val CLIENT_PLATFORM = "Windows"
    const val CLIENT_PLATFORM_VERSION = "1.60.3800.92"

    /** 对话链路的 `Ual-Access-Login-Type`：固定 6（PC 客户端）。 */
    const val CHAT_LOGIN_TYPE = "6"

    /** `MarvisExt.reqScene`：agent_chat 新形状必须为 0（旧形状是 1）。 */
    const val CHAT_REQ_SCENE = 0

    /** 上游内容过滤拦 system 首行时用的兜底句（不含任何 agent 产品名）。 */
    const val FALLBACK_FIRST_LINE = "你是运行在开发者终端里的编程助手"

    /** WebView 要拦截的回调地址前缀（QQ/微信授权完会重定向到这里带 code）。 */
    const val LOGIN_CALLBACK_PREFIX = "$BASE$LOGIN_PATH"

    /** 出票 SDK 的 appKey / busId（与参考实现一致）。 */
    const val QIMEI_APP_KEY = "0WIN06Y06DKV1IUQ"
    const val QIMEI_BUS_ID = "marvis"

    /**
     * 4100404 风控冷却时长（对照参考实现 `mod1900/marvis-gateway`：`RISK_COOLDOWN_MS = 60_000`）。
     *
     * 上游按账号 + 设备指纹 + 出口 IP 判定；被拦后继续请求只会把风控坐实，
     * 冷却期内选号应跳过该账号（有别的号就自动用它）。
     */
    const val RISK_COOLDOWN_MS = 60_000L

    /** Marvis 专属动作：换一台「设备」（epoch+1，丢掉 qimei36 缓存），被 4100404 风控时用。 */
    const val ACTION_ROTATE_DEVICE = "marvis_rotate_device"

    /**
     * Marvis 专属动作：写入**官方客户端算出的真 qimei36**。
     *
     * 上游 2026-11-18 起按「官方 Beacon SDK 生成的设备指纹 + 新请求形状」双重校验，
     * 第三方脚本向 snowflake 申请的指纹实测一律 4100404（2026-12-23 对照结论）。
     * payload: `{"qimei36": "<36 位十六进制>"}`。
     */
    const val ACTION_SET_QIMEI = "marvis_set_qimei"

    const val CONNECT_TIMEOUT_MS = 20_000
    const val READ_TIMEOUT_MS = 300_000

    /** 登录方式：QQ / 微信。code 用作 `Ual-Access-Login-Type`（加号时），oauth 用作授权回调的 login_type。 */
    enum class LoginType(val code: String, val oauth: String, val label: String) {
        QQ("1", "QC", "QQ"),
        WECHAT("2", "WX", "微信");

        companion object {
            fun from(raw: String?): LoginType {
                val value = raw?.trim()?.uppercase().orEmpty()
                return if (value == "2" || value == "WECHAT" || value == "WX" || value.startsWith("WX")) WECHAT else QQ
            }
        }
    }

    /**
     * 模型目录。
     *
     * 上游的 `model` 是**槽位名**，不是展示名；客户端传展示 id，这里映射成槽位再发给上游。
     */
    data class MarvisModel(
        val id: String,
        val slot: String,
        val context: Int = 1_000_000,
        val output: Int = 32_000,
        val vision: Boolean = false,
        val reasoning: Boolean = true,
    )

    val MODELS: List<MarvisModel> = listOf(
        MarvisModel(
            id = "deepseek-v4-1-flash-261017-antidowngrade",
            slot = "deepseek-v4-pro-external",
            vision = true,
        ),
        MarvisModel(
            id = "deepseek-v4.1-flash-1017",
            slot = "deepseek-v4.1-flash-external",
            vision = true,
        ),
        MarvisModel(id = "hy4", slot = "hy4"),
    )

    const val DEFAULT_SLOT = "deepseek-v4-pro-external"
    val defaultModel: MarvisModel get() = MODELS.first()

    private val legacyModels: List<MarvisModel> = listOf(
        MarvisModel("deepseek-v4-flash-ga-260731", "hy3-preview-agent"),
        MarvisModel("hy3", "hy3-preview-agent-real"),
        MarvisModel("claude-sonnet-4-6", "claude-sonnet-4-6", vision = true),
        MarvisModel("claude-opus-4-6", "claude-opus-4-6", vision = true),
        MarvisModel("gpt-5.4-2026-03-05", "gpt-5.4", vision = true),
        MarvisModel("hy-vision-2.0-instruct", "hunyuan-turbos-vision", 32_000, vision = true),
    )

    private val allModels = MODELS + legacyModels
    private val byId = allModels.associateBy { it.id.lowercase() }
    private val bySlot = allModels.associateBy { it.slot.lowercase() }
    private val legacySlots = mapOf(
        "main-auto" to defaultModel,
        "deepseek-v4-1-flash-261017" to defaultModel,
        "deepseek-v4-pro-202606" to defaultModel,
    )

    /** 去掉 `marvis/` 前缀。 */
    fun withoutProvider(id: String?): String {
        val value = id?.trim().orEmpty()
        return if (value.startsWith("$ID/", ignoreCase = true)) value.substring(ID.length + 1) else value
    }

    fun find(id: String?): MarvisModel? {
        val key = withoutProvider(id).lowercase()
        if (key.isEmpty()) return null
        return byId[key] ?: bySlot[key] ?: legacySlots[key]
    }

    /** 客户端传来的模型名 → 上游槽位名；未知值去前缀后原样交给上游判定。 */
    fun canonical(id: String?): String {
        val key = withoutProvider(id)
        if (key.isEmpty()) return DEFAULT_SLOT
        return find(key)?.slot ?: key
    }

    /**
     * 一次模型网关请求的身份字段。
     *
     * 上游要求 uskey 与「本次请求」的这七个字段一一对应（bus_info），
     * 同时这些值要原样写进 `Marvis-*` 请求头，两边对不上就是 4100404。
     */
    data class RequestIdentity(
        val agentTag: String,
        val conversationId: String,
        val responseId: String,
        val scene: String,
        val model: String,
        val nonce: String,
    ) {
        fun busInfo(openid: String): String = listOf(
            "marvisAgentTag=$agentTag",
            "marvisConversationID=$conversationId",
            "marvisResponseID=$responseId",
            "marvisScene=$scene",
            "model=$model",
            "nonce=$nonce",
            "originOpenID=$openid",
        ).joinToString("&")

        companion object {
            /** 每次请求一组新的 id —— 票据是一次性的，重试不能复用旧票。 */
            fun fresh(model: String): RequestIdentity = RequestIdentity(
                agentTag = "main",
                // 官方/magpie 实测值：原样 UUID（不带 conv_/resp_ 前缀）。带前缀会被上游判形状不对（4100404）
                conversationId = java.util.UUID.randomUUID().toString(),
                responseId = java.util.UUID.randomUUID().toString(),
                scene = "agent_chat",
                model = model,
                nonce = java.util.UUID.randomUUID().toString(),
            )
        }
    }
}
