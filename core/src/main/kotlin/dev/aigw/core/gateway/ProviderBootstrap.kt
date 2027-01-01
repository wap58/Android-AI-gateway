package dev.aigw.core.gateway

import dev.aigw.core.provider.ProviderRegistry
import dev.aigw.core.provider.agnes.AgnesProvider
import dev.aigw.core.provider.codebuddy.CodeBuddyProvider
import dev.aigw.core.provider.doubaowork.DoubaoWorkProvider
import dev.aigw.core.provider.lingxi.LingxiProvider
import dev.aigw.core.provider.loomy.LoomyProvider
import dev.aigw.core.provider.marvis.MarvisAccount
import dev.aigw.core.provider.marvis.MarvisConstants
import dev.aigw.core.provider.marvis.MarvisProvider
import dev.aigw.core.provider.autoclaw.AutoClawProvider
import dev.aigw.core.provider.qoder.QoderProvider
import dev.aigw.core.provider.raccoon.RaccoonProvider
import dev.aigw.core.provider.trae.TraeAgentTaskKey
import dev.aigw.core.provider.trae.TraeConstants
import dev.aigw.core.provider.trae.TraeProvider
import dev.aigw.core.provider.trae.TraeVersion

/**
 * 内置供应商的登记处。
 *
 * 新增一个内置供应商时，只在这里加一行 `register(...)`，网关与其它 provider 都不需要改。
 */
internal fun registerBuiltinProviders(engine: GatewayEngine) {
    val registry: ProviderRegistry = engine.registry

    registry.register(
        TraeProvider(
            store = engine.store(),
            version = {
                val settings = engine.providerSettings(TraeProvider.ID)
                TraeVersion(
                    ideVersion = settings.option("ideVersion", "0.1.52"),
                    ideVersionCode = settings.option("ideVersionCode", "20260811"),
                )
            },
            defaultModel = {
                engine.providerSettings(TraeProvider.ID).defaultModel
                    .ifEmpty { TraeConstants.DEFAULT_CONFIG_NAME }
            },
            hooks = engine.hooks,
            nowMillis = { engine.now() },
            // create_agent_task 的 AES-256-GCM 根密钥（官方桌面客户端固定协议常量）
            agentTaskKey = { TraeAgentTaskKey.rootKey },
            // 对话开关（默认开）：设置里 option "chatEnabled" = "0" 才关
            chatEnabledProvider = {
                engine.providerSettings(TraeProvider.ID).option("chatEnabled", "1") != "0"
            },
        ),
    )

    registry.register(
        LoomyProvider(
            defaultModel = { engine.providerSettings(LoomyProvider.ID).defaultModel },
            nowMillis = { engine.now() },
            hooks = engine.hooks,
        ),
    )

    // Antigravity（Google 账号 OAuth）已从内置列表移除：
    // 用户反馈用不上，且它的 OAuth 流程在部分网络环境下不可达。
    // 实现类保留，需要时可在此处恢复注册。

    registry.register(
        CodeBuddyProvider(
            region = { engine.providerSettings(CodeBuddyProvider.ID).option("region", CodeBuddyProvider.REGION_CN) },
            nowMillis = { engine.now() },
            // 接上 hooks：刷新失败从前静默无日志，排查「登录失效」时看不到任何原因
            hooks = engine.hooks,
            // 对话开关（默认关）：设置里 option "chatEnabled" = "1" 才算开。
            // 国内版对话目前一对话就被 401 吊销，先默认关；签到/任务/额度照常。
            chatEnabledProvider = {
                engine.providerSettings(CodeBuddyProvider.ID).option("chatEnabled", "0") == "1"
            },
            // 出站身份（仅国内版）：vscode（默认）/ workbuddy / cli。
            // 社区实测只有 vscode 身份未被批量 12153 吊销；2027-01-01 用户实测确实不掉线 → 设为默认。
            identityProvider = {
                engine.providerSettings(CodeBuddyProvider.ID).option("identity", CodeBuddyProvider.IDENTITY_VSCODE)
            },
        ),
    )

    // Qoder（国内 qoder.com.cn / 国际 qoder.sh）：设备授权 + COSY 签名的推理网关
    registry.register(
        QoderProvider(
            hooks = engine.hooks,
            nowMillis = { engine.now() },
        ),
    )

    // AutoClaw（智谱 AutoGLM 客户端）：MD5 签名，route id 走 X-Request-Model
    registry.register(
        AutoClawProvider(hooks = engine.hooks),
    )

    registry.register(
        RaccoonProvider(
            hooks = engine.hooks,
            nowMillis = { engine.now() },
        ),
    )


    // Agnes AI：标准 OpenAI 兼容接口，国内/国际两个独立站点，各自的 API Key。
    // 无签到、无余额可查，限制是每分钟 10 次。
    registry.register(AgnesProvider(nowMillis = { engine.now() }))

    // WPS 灵犀（lingxi.kdocs.cn）：登录态就是一个 wps_sid cookie，
    // 对话走「建会话 → 会话内 completions」，额度单位是智点。
    registry.register(LingxiProvider(nowMillis = { engine.now() }, onLog = engine.hooks.onLog))

    // 腾讯 Marvis（马维斯）：QQ/微信 OAuth 登录，上游是 OpenAI 兼容 Chat Completions，
    // 每次请求要现签 uskey（libqimei.so 出票）+ qimei36 设备指纹。
    registry.register(
        MarvisProvider(
            nowMillis = { engine.now() },
            hooks = engine.hooks,
            loginTypeOf = {
                MarvisConstants.LoginType.from(engine.providerSettings(MarvisConstants.ID).option("loginType", "qq"))
            },
            // 每请求新 qimei36 备用模式（选项 freshQimei=1）：一码一号，同码多号立刻被封；
            // 每请求现申请新码可过（2026-12-24 对照实测）。
            freshQimeiProvider = { engine.providerSettings(MarvisConstants.ID).option("freshQimei", "0") == "1" },
            // tools 全量打包（2026-12-31 / 2027-01-01 上游收紧：tools 非空即 403）—— 默认开
            toolsPackProvider = { engine.providerSettings(MarvisConstants.ID).option("toolsPack", "1") != "0" },
            // 发送前把 system 折成首条 user（2026-12-28 起上游拒绝任何非空 system）—— 默认开
            systemToUserProvider = { engine.providerSettings(MarvisConstants.ID).option("systemToUser", "1") != "0" },
            // 403 兜底：改用官方 system 模板（会覆盖调用方人格，默认关）
            officialSystemProvider = { engine.providerSettings(MarvisConstants.ID).option("officialSystem", "1") != "0" },
            // 403 工具被拒时的文本桥接（2027-01-01 起「带任何 tools 都 403」）—— 默认开
            toolsBridgeProvider = { engine.providerSettings(MarvisConstants.ID).option("toolsBridge", "1") != "0" },
            // 一码一号查重：同一枚官方 qimei36 已被别的账号占用就拒绝保存。
            otherQimeiOwners = { qimei36, uid ->
                engine.pool.accounts(MarvisConstants.ID).count { other ->
                    if (other.uid == uid) return@count false
                    val cred = MarvisAccount.parse(other.secret) ?: return@count false
                    cred.officialQimei36.equals(qimei36, ignoreCase = true)
                }
            },
        ),
    )

    // 豆包工作（www.doubao.com 电脑版）：Cookie + deviceId，对话走 /chat/completion（SSE，提示词桥工具）
    registry.register(
        DoubaoWorkProvider(
            nowMillis = { engine.now() },
            hooks = engine.hooks,
            store = engine.store(),
            // 对话反代开关（默认关）：设置里 option "chatEnabled" = "1" 才算开
            chatEnabledProvider = { engine.providerSettings(DoubaoWorkProvider.ID).option("chatEnabled", "0") == "1" },
        ),
    )

}
