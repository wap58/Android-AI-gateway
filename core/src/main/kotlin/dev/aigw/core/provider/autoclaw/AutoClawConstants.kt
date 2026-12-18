package dev.aigw.core.provider.autoclaw

import java.security.MessageDigest
import java.util.UUID

/**
 * AutoClaw（智谱 AutoGLM 客户端）的常量与签名。
 *
 * ## 协议来源
 * 从官方客户端 AutoClaw 1.17.8 逆向，交叉验证自开源反代 `hirotomaso/autoclawpi`。
 * 和 Qoder 相比简单得多：签名是**纯 MD5 拼接**，没有 RSA/AES、没有自定义 Base64、
 * 响应也是标准 OpenAI SSE（不用解双层信封）。
 *
 * ## 签名
 * ```
 * X-Auth-Sign = md5("100003" + "&" + 秒级时间戳 + "&" + APP_KEY)
 * ```
 * 其中 APP_ID / APP_KEY 是客户端内置的固定值，`X-Auth-TimeStamp` 必须与参与签名的
 * 时间戳完全一致，否则服务端验签失败。
 */
internal object AutoClawConstants {
    const val ID = "autoclaw"
    const val DISPLAY_NAME = "AutoClaw"

    /** 用户侧 API（OAuth、刷新、签到、奖励）——国际站。 */
    const val USER_API = "https://autoglm-api.autoglm.ai"

    /**
     * 国内 userapi 宿主（沙箱管理、积分、登录）。
     *
     * 与 [CN_ACCELERATION] 的区别：后者带 `/autoclaw-proxy/proxy/autoclaw` 前缀，
     * 是客户端用的推理代理；这里是**不带路径前缀**的 userapi 根，
     * 沙箱列表/申请/积分都挂在它下面（`/agentdr/...`、`/agent-assetmgr/...`）。
     */
    const val CN_USER_API = "https://autoglm-acceleration-api.zhipuai.cn"

    /** 按区域选 userapi 根（沙箱、积分、签到都挂在这下面）。 */
    fun userApiHost(realm: String): String =
        if (realm == REALM_INTL) USER_API else CN_USER_API

    /**
     * 国内站（官方客户端配置里的 `zai.baseUrl` 前缀）。
     *
     * 来自澳龙 `~/.openclaw-autoclaw/openclaw.json` 的 models.providers.zai.baseUrl。
     * 和官网 autoclaw.zhipuai.cn 是两个不同的宿主：官网只发安装包，API 在这里。
     */
    const val CN_ACCELERATION = "https://autoglm-acceleration-api.zhipuai.cn/autoclaw-proxy/proxy/autoclaw"

    /** 国际站推理前缀。 */
    const val INFERENCE_BASE = "$USER_API/autoclaw-proxy/proxy/autoclaw"

    /**
     * 按区域选推理基址。
     *
     * **国内站的 token 只能在加速域名用**：国内登录走 `autoglm.zhipuai.cn`，
     * 拿它去 `autoglm-api.autoglm.ai` 推理会 401 Invalid token。
     * 目前登录只实现了国内站，所以一律走加速域名。
     */
    fun inferenceBaseFor(realm: String): String =
        if (realm == REALM_INTL) INFERENCE_BASE else CN_ACCELERATION

    const val REALM_CN = "cn"
    const val REALM_INTL = "intl"

    /** 客户端固定值，出现在签名与 X-Auth-Appid 里。 */
    const val APP_ID = "100003"
    const val APP_KEY = "38d2391985e2369a5fb8227d8e6cd5e5"

    /**
     * 客户端版本号，服务端会校验；跟随官方客户端。
     *
     * ★ 这个值同时是**模型目录的版本门控**（参考实现实测 2026-09-22）：
     *   低于 1.18.5 时 `/autoclaw-model-config` 只下发 3~4 条（缺 zai_glm-5.3-flash
     *   与 tdpsk 那两条）；补到 1.18.5 才给全量。客户端自动更新后这里会过时，
     *   症状是「目录少了几条」而不是报错。
     */
    const val CLIENT_VERSION = "1.18.5"

    /** 来源标识，登录与刷新都要带。 */
    const val SOURCE_ID = "autoclaw"

    // ------------------------------------------------------------------ 路径
    const val PATH_OAUTH_URL = "/userapi/overseasv1/oauth-url"
    const val PATH_REFRESH = "/userapi/v1/refresh"

    /** 旧刷新端点：`refresh` 返回 400002（签名校验失败）时降级重试。 */
    const val PATH_REFRESH_LEGACY = "/userapi/v1/agent-refresh"
    const val PATH_TASK_COMPLETE = "$USER_API/autoclaw-proxy/proxy/autoclaw-task-complete"
    const val PATH_NEWBIE_TOKEN = "$USER_API/autoclaw-proxy/proxy/autoclaw-newbie-guide/token"
    const val PATH_PROMOTION_REWARD = "$USER_API/autoclaw-proxy/proxy/autoclaw-promotion-reward"

    /** 签到任务 id（官方「每日签到」）。 */
    const val TASK_DAILY_SIGNIN = "daily_signin"

    // ------------------------------------------------------------------ 2026-12 新旧交替的签到/活动端点
    //
    // 2026-12-18 实测：旧 `autoclaw-task-list` / `autoclaw-task-complete`
    // （daily_signin）两个 host 全部 404 —— 官方已下线旧签到接口，改成两套并存的新机制：
    //   A. **连续签到卡片**（2.6 客户端，identity_gateway）：
    //        GET  /asset-operation/api/v1/checkin/card
    //        POST /asset-operation/api/v1/checkin/claim  body {client_request_id}
    //      卡片字段：biz_date / card_visible / claim_status(claimed|processing|未领) /
    //                claimed_amount / daily.streak.current_streak_days
    //      拒绝码：650301 不可领 / 650302 发放中 / 650303 身份不可用 / 650304 已领
    //   B. **登录活跃 / Weekly Perks 福利**（活动奖励，无领取接口）：
    //        POST /userapi/v1/user-info  body {source_id:"autoclaw", device_id}
    //        ★ 必须带 2.x 客户端指纹头：X-Version: 2.2.0 / X-Tm: win-x64 /
    //          X-Channel: AutoClaw20 / User-Agent: AutoClaw/2.2.0 (win-x64)
    //        （旧的 X-Tm: linux + X-Channel: official 不会触发发放）
    //      到账核对：GET /agent-assetmgr/api/v1/ledgers_std?asset_type=point&wallet_type=all
    //                &cursor=&page_size=50&flow_direction=income
    //        metadata.event_type 前缀：autoclaw_user_active / autoclaw_user_signup_day /
    //                                  autoclaw_weekly_perks（或 activity_id 同前缀）
    //   C. **新手任务**（已从 task-list 挪到 identity-tasks）：
    //        GET  /agent-assetmgr/api/v1/identity-tasks?biz_app_id=autoclaw&client_version=2.2.0&os=win
    //        POST /agent-assetmgr/api/v1/identity-tasks/complete
    //   D. **兑换码**（可选，本应用不做）：POST /agent-assetmgr/api/v1/autoglm-codes/redeem
    const val PATH_CHECKIN_CARD = "/asset-operation/api/v1/checkin/card"
    const val PATH_CHECKIN_CLAIM = "/asset-operation/api/v1/checkin/claim"
    const val PATH_LEDGERS_STD = "/agent-assetmgr/api/v1/ledgers_std?asset_type=point&wallet_type=all&cursor=&page_size=50&flow_direction=income"
    const val PATH_IDENTITY_TASKS = "/agent-assetmgr/api/v1/identity-tasks?biz_app_id=autoclaw&client_version=2.2.0&os=win"
    const val PATH_IDENTITY_COMPLETE = "/agent-assetmgr/api/v1/identity-tasks/complete"

    /** 新签到卡片 / 活动福利的 2.x 客户端指纹（对齐 Agent2Providers / magpie 实测）。 */
    const val CARD_VERSION = "2.6.0"
    const val ACTIVE_VERSION = "2.2.0"
    const val CARD_UA_CHROME = "152.0.7977.130"
    const val CARD_UA_ELECTRON = "44.7.0"

    /** 签到卡片拒绝码。 */
    const val CODE_CHECKIN_NOT_ELIGIBLE = 650301L
    const val CODE_CHECKIN_PROCESSING = 650302L
    const val CODE_CHECKIN_IDENTITY_UNAVAILABLE = 650303L
    const val CODE_CHECKIN_ALREADY_CLAIMED = 650304L

    // ------------------------------------------------------------------ 签名

    /** `md5("100003&<ts>&<APP_KEY>")`，小写十六进制。 */
    fun sign(epochSeconds: Long): String {
        val raw = "$APP_ID&$epochSeconds&$APP_KEY"
        val digest = MessageDigest.getInstance("MD5").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * 普通用户侧请求头（非推理）。
     *
     * 注意 `X-Auth-TimeStamp` 与签名用的时间戳必须是同一个值，
     * 所以这里统一在函数内取一次 now，不要外部再生成。
     */
    fun userApiHeaders(nowSeconds: Long = System.currentTimeMillis() / 1000): MutableMap<String, String> =
        mutableMapOf(
            "Content-Type" to "application/json",
            "Accept" to "*/*",
            "X-Product" to "autoclaw",
            "X-Version" to CLIENT_VERSION,
            "X-Tm" to "linux",
            // ★ 官方客户端指纹的一部分。缺这两个头时上游仍会 200，
            //   但**不会真正轮换 refresh_token**——表现就是「24 小时后必掉线，
            //   刷新时报 400000 User not logged in」（refresh_token 有绝对有效期，
            //   只有真正轮换才延长）。2026-11-16 对照参考实现 refresh.rs:241-284 补齐。
            "X-Harness-Type" to "zcode",
            "X-Channel" to "official",
            "X-Auth-Appid" to APP_ID,
            "X-Auth-TimeStamp" to nowSeconds.toString(),
            "X-Auth-Sign" to sign(nowSeconds),
            "X-Trace-Id" to UUID.randomUUID().toString(),
            "X-Lang" to "zh-CN",
            "X-Client-Type" to "pc",
        )

    /**
     * 循环剥掉 `Bearer ` 前缀（对齐 Agent2Providers `crypto.rs::strip_bearer`）。
     *
     * ★ 为什么必须循环：历史数据里出现过 `Bearer Bearer eyJ…` 双前缀
     *   （一次剥不完），单次 removePrefix 只会留下第二层。
     *   另外「恰好等于 Bearer」要返回空串——那是只有前缀没有凭证的脏值，
     *   原样返回会让调用方拼出 `Bearer Bearer`。
     */
    fun stripBearer(value: String): String {
        var current = value.trim()
        while (true) {
            if (current.length < 6 || !current.regionMatches(0, "bearer", 0, 6, ignoreCase = true)) {
                return current
            }
            val rest = current.substring(6)
            if (rest.isEmpty()) return ""
            if (!rest[0].isWhitespace()) return current  // `Bearerxyz` 不构成前缀
            current = rest.trimStart()
        }
    }

    /**
     * 带凭证的 userapi 请求头。
     *
     * ★ 必须带 authorization：刷新、余额、签到、任务列表这些 userapi 接口都是
     *   Bearer 鉴权的，漏了会返回 `400000 User not logged in`（看起来像 refresh_token
     *   失效，实际是根本没带 token —— 2026-11-11 踩过这个坑）。
     *
     * 剥一次 `Bearer ` 再拼：登录拿到的 access_token 本身可能已带前缀，
     * 直接拼会得到 `Bearer Bearer eyJ…`，上游按空格切分出非法 JWT → 恒定 401。
     */
    fun userApiHeaders(
        accessToken: String,
        nowSeconds: Long = System.currentTimeMillis() / 1000,
    ): MutableMap<String, String> {
        val headers = userApiHeaders(nowSeconds)
        val raw = AutoClawConstants.stripBearer(accessToken)
        if (raw.isNotEmpty()) headers["authorization"] = "Bearer $raw"
        return headers
    }

    /**
     * LLM 域（对话）客户端版本号。
     *
     * 与 userapi 域的 [CLIENT_VERSION] 分开：userapi 的版本是模型目录的版本门控
     * （1.18.5 才下发全量模型），而对话域跟的是桌面客户端本体版本。
     * 四个在维护的反代（VVVVVVVILK/AutoClawProxyAPI v1.4.0、MUHUIX/AgentHub、
     * ShinRyu04/Autoclaw、hirotomasato/autoclawpi）的对话域取值：
     * 2.8.3 / 2.2.0 / 2.0.3 / 1.17.9 —— 2.x 是现在的桌面客户端线。
     */
    const val LLM_CLIENT_VERSION = "2.2.0"

    /** LLM 域对话基址（与沙箱网关无关，走 [CN_ACCELERATION] 同一前缀）。 */
    const val PATH_CHAT = "/v1/chat/completions"

    /**
     * 推理请求头（LLM 域）。
     *
     * ## 四个正在维护的反代在此处的实测结论（2026-12 汇总）
     * ```
     * X-Authorization / Authorization  两个都发（ShinRyu04：「单独 X-Authorization 回 406、
     *                                  单独 Authorization 回 401，两个同值才是桌面端发的」）
     * X-Request-Model                  = 完整 route id（zai_glm-5.3-flash / zaicoding_glm-5.3）
     * X-Request-Id / X-Trace-Id        = 同一个随机 UUID
     * X-Session-Id                     每会话 UUID（按账号隔离）
     * X-Agent-Id                       main
     * x_trace_id                       autoclaw-desktop（字面量，小写 x + 下划线）
     * X-Client-Type                    pc
     * X-Channel                        official
     * X-Version                        LLM_CLIENT_VERSION（2.x）
     * X-Tm                             win —— ★ LLM 域**绝不能发 linux**：
     *                                  AgentHub 实测「上游只拒恰好等于 linux 的值」
     * X-Harness-Type                   ★ LLM 域禁发（上游回 406 / 403 pay-view 810001）
     * X-Auth-* 签名头                  ★ LLM 域不发（那是 userapi 域的）
     * ```
     *
     * 之前这里发的是 `X-Client-Type: web` + `X-Channel` + `X-Tm: linux`，且**没有
     * Authorization**——沙箱网关那套契约；直连 LLM 域时会被判成非桌面客户端。
     */
    fun inferenceHeaders(
        accessToken: String,
        routeModelId: String,
        sessionId: String = "",
    ): MutableMap<String, String> {
        val raw = stripBearer(accessToken)
        val bearer = if (raw.isEmpty()) "" else "Bearer $raw"
        val traceId = UUID.randomUUID().toString()
        return mutableMapOf(
            "Content-Type" to "application/json",
            "Accept" to "application/json, text/event-stream",
            "X-Authorization" to bearer,
            "Authorization" to bearer,
            "X-Request-Model" to routeModelId,
            "X-Request-Id" to traceId,
            "X-Trace-Id" to traceId,
            "X-Session-Id" to sessionId.ifEmpty { UUID.randomUUID().toString() },
            "X-Agent-Id" to "main",
            "x_trace_id" to "autoclaw-desktop",
            "X-Tm" to "win",
            "X-Version" to LLM_CLIENT_VERSION,
            "X-Product" to "autoclaw",
            "X-Channel" to "official",
            "X-Lang" to "zh-CN",
            "X-Client-Type" to "pc",
        )
    }

    // ------------------------------------------------------------------ 模型映射

    /**
     * OpenAI 风格模型名 → AutoClaw route id。
     *
     * 规则来自参考实现，实测坑点：DeepSeek 系列必须带**版本日期**后缀，
     * 否则 upstream 报模型不存在；glm-5.3 / glm-5.2 走 `zaicoding_`，
     * 其余走 `zai_`。
     */
    fun routeId(model: String): String {
        val m = model.trim()
        if (m.isEmpty()) return "zai_auto"
        if (m.contains('_')) return m // 已经是 route id
        return when (m) {
            "deepseek-v4-pro" -> "tdpsk_deepseek-v4-pro-202606"
            "deepseek-v4-flash" -> "tdpsk_deepseek-v4-flash-202605"
            "glm-5.3", "glm-5.2" -> "zaicoding_$m"
            else -> "zai_$m"
        }
    }

    /** route id → 裸模型名（`zaicoding_glm-5.3` → `glm-5.3`）。 */
    fun bodyModel(routeId: String): String {
        val i = routeId.indexOf('_')
        return if (i >= 0) routeId.substring(i + 1) else routeId
    }

    /**
     * 按账号令牌隔离的会话 ID（`X-Session-Id`）。
     *
     * VVVVVVVILK/AutoClawProxyAPI v1.4.0：「对话请求头 X-Session-Id 按账号令牌隔离生成
     * （SHA-256 键控独立 UUID v4），避免多账号共用会话指纹」。
     * 同一 token 始终返回同一个 UUID；进程内缓存，重启后会换一个新的（无害）。
     */
    private val sessionIds = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun sessionIdFor(credential: AutoClawCredential): String {
        val raw = stripBearer(credential.accessToken)
        if (raw.isEmpty()) return UUID.randomUUID().toString()
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        val key = digest.joinToString("") { "%02x".format(it) }
        return sessionIds.getOrPut(key) { UUID.randomUUID().toString() }
    }
}
