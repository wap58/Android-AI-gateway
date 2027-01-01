package dev.aigw.core.gateway

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.core.pool.AccountPool
import dev.aigw.core.pool.AccountStatus
import dev.aigw.core.pool.PoolSummary
import dev.aigw.core.provider.ChatCall
import dev.aigw.core.provider.ACTION_CHECKIN
import dev.aigw.core.provider.AuthKind
import dev.aigw.core.provider.CreditInfo
import dev.aigw.core.provider.DeviceAuthPoll
import dev.aigw.core.provider.DeviceAuthTicket
import dev.aigw.core.provider.DeviceCodeSupport
import dev.aigw.core.provider.codebuddy.CodeBuddyProvider
import dev.aigw.core.provider.marvis.MarvisConstants
import dev.aigw.core.provider.qoder.QoderProvider
import dev.aigw.core.provider.ErrorKind
import dev.aigw.core.provider.LoopbackOAuthSupport
import dev.aigw.core.provider.Provider
import dev.aigw.core.provider.ProviderAccount
import dev.aigw.core.provider.ProviderActionResult
import dev.aigw.core.provider.ProviderTaskListView
import dev.aigw.core.provider.PointsBill
import dev.aigw.core.provider.PointsBillListView
import dev.aigw.core.provider.ProviderCapability
import dev.aigw.core.provider.ProviderHooks
import dev.aigw.core.provider.doubao.DoubaoCheckin
import dev.aigw.core.provider.WebViewClaimResult
import dev.aigw.core.provider.ProviderModelCatalogView
import dev.aigw.core.provider.ProviderRegistry
import dev.aigw.core.provider.QuotaPack
import dev.aigw.core.provider.RoutedModel
import dev.aigw.core.provider.SmsLoginSupport
import dev.aigw.core.provider.WebLoginSupport
import dev.aigw.core.provider.WebLoginTicket
import dev.aigw.core.provider.custom.CustomProvider
import dev.aigw.core.provider.raccoon.RaccoonProvider
import dev.aigw.core.provider.trae.TraeProvider
import dev.aigw.core.store.KeyValueStore
import dev.aigw.core.tunnel.I996Settings
import dev.aigw.core.tunnel.I996Tunnel
import dev.aigw.core.usage.CallLogStore
import dev.aigw.core.usage.RequestLog
import dev.aigw.core.usage.StorageAudit
import dev.aigw.core.usage.StorageReport
import dev.aigw.core.usage.UsageStats
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReferenceArray

/** 登录状态。 */
enum class LoginState { SUCCESS, FAILED }

/** 一次登录/导入的结果。 */
data class LoginOutcome(
    val state: LoginState,
    val uid: String = "",
    val nickname: String = "",
    val error: String = "",
) {
    val ok: Boolean get() = state == LoginState.SUCCESS
}

/** 额度刷新结果。 */
data class CreditRefreshResult(
    val providerId: String,
    val uid: String,
    val nickname: String,
    val balance: Long,
    val known: Boolean,
    val error: String,
)

/** 批量动作的目标账号（providerId + uid）。 */
data class BatchTarget(val providerId: String, val uid: String)

/**
 * 批量动作中单个账号的结果。
 *
 * 用结构化对象逐个带回，调用方才能「成功 N 个 / 失败 M 个 + 失败逐条原因」地展示，
 * 而不是把整批失败拼成一条读不完的异常字符串。
 */
data class BatchActionResult(
    val providerId: String,
    val uid: String,
    val nickname: String,
    val ok: Boolean,
    val message: String,
)

/**
 * 批量任务进行中的进度事件（在后台线程发出，调用方自行切回 UI 线程）。
 * [done] 为已完成个数、[total] 为总个数，[nickname]/[uid] 是刚完成的那一个账号。
 */
data class BatchProgress(
    val done: Int,
    val total: Int,
    val providerId: String,
    val uid: String,
    val nickname: String,
)

/** 流式拉取模型目录时，单个供应商的就绪事件（成功带 models，失败带 error）。 */
data class ProviderModelsChunk(
    val providerId: String,
    val models: List<RoutedModel>,
    /** 非空表示该供应商拉取失败（异常消息或供应商自报的目录错误），此时 models 为空。 */
    val error: String? = null,
)

/** 全部供应商模型目录的最终聚合结果。 */
data class ModelsCatalog(
    val models: List<RoutedModel>,
    /** 拉取失败的供应商与原因，键为 providerId。 */
    val failures: Map<String, String> = emptyMap(),
)

/** 供应商概览，供「供应商」列表展示。 */
data class ProviderInfo(
    val id: String,
    val displayName: String,
    val authKind: AuthKind,
    val capabilities: Set<ProviderCapability>,
    val enabled: Boolean,
    val accountCount: Int,
    /** 当前选中的区域（有区域概念的供应商才有意义，其余为空串）。 */
    val region: String = "",
    val usableCount: Int,
    /** 用户手动导入的供应商（可编辑/删除）。 */
    val custom: Boolean,
)

/** 服务运行状态，供「首页」展示。 */
data class GatewayStatus(
    val running: Boolean,
    val port: Int,
    val localUrl: String,
    val lanUrls: List<String>,
    val pool: PoolSummary,
    val today: UsageStats,
    val missingApiKey: Boolean,
    val providerCount: Int,
)

/**
 * 模型路由结果：哪个供应商的哪个模型。
 *
 * [region] 非空时（区域型前缀，如 `codebuddy-cn/xxx`）选号只在该区域的账号中进行。
 */
data class Route(
    val providerId: String,
    val model: String,
    val region: String? = null,
    /** 频道分组（见 [dev.aigw.core.provider.ChannelGroupSupport]）；null = 默认频道。 */
    val channel: String? = null,
)

/**
 * 浏览器登录入口的返回值。
 *
 * [loginUrl] 交给系统浏览器打开；[pollState] 非空表示该供应商靠轮询换取 token
 * （WorkBuddy），调用方需要在打开浏览器后启动轮询。
 *
 * [region] 是创建本次授权所用的区域（区域型供应商）：轮询必须用同一个区域，
 * 否则会打到另一个站点、永远查不到这个 state。
 */
data class BrowserLoginTicket(val loginUrl: String, val pollState: String = "", val region: String = "")

/**
 * 内置 WebView 登录的加载目标。
 *
 * [callbackUrl] 同时用作**拦截前缀**：WebView 里出现的导航只要以它开头，
 * 就说明上游已经把 `code` 回推过来了，App 直接从 URL 取参数，不让请求真的发出去。
 */
data class InAppLoginTarget(
    val loginUrl: String,
    val callbackUrl: String,
    val providerId: String,
    val region: String = "",
    /**
     * 设备授权型（WorkBuddy）轮询用的 state。
     *
     * 设备授权没有本地回调，取结果靠轮询；而轮询必须用**打开授权页时的那个 state**，
     * 重新申请会拿到新的 state，和用户刚授权的那个对不上，永远轮询不到。
     */
    val pollState: String = "",
)

/** 模型探测结果：延迟（毫秒）与失败原因。 */
data class ProbeResult(val latencyMs: Long, val error: String = "")

/** 局域网地址来源。Android 侧用系统 API 提供，命令行/测试用默认实现。 */
fun interface LanAddressProvider {
    fun lanAddresses(): List<String>
}

/**
 * 网关引擎：把账号池、各供应商、HTTP 服务、日志与设置串起来。
 * UI 直接调用这里的方法，不需要走 HTTP。
 */
class GatewayEngine(
    private val store: KeyValueStore,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val lanAddressProvider: LanAddressProvider = DefaultLanAddressProvider,
    private val onLog: (String) -> Unit = {},
    /**
     * 调用记录是否在构造时同步载入。一次性 CLI 工具需要同步（命令立即读数据）；
     * App 传 false，预载与过期清理改在后台线程执行，冷启动不再阻塞主线程。
     */
    preloadCallLogs: Boolean = true,
    /** 完整原文溢出目录：加密存储只留每字段 8K 摘要，超出部分写这里供详情页回读；null 时仅摘要。 */
    spillDir: java.io.File? = null,
    /** 调用记录落盘改走后台队列（App 传 true；CLI/测试保持同步）。 */
    asyncCallLogWrites: Boolean = false,
    /**
     * 是否注册内置供应商。
     *
     * 单元测试传 false：它们是针对「自己注册的那几家」写的，
     * 内置供应商会改变候选集合，
     * 让「只配一家时由它接管」这类用例失去意义。
     */
    registerBuiltins: Boolean = true,
) {
    val settingsRepository = SettingsRepository(store)
    val pool = AccountPool(store, nowMillis)
    val callLogStore = CallLogStore(
        store,
        preloadOnConstruction = preloadCallLogs,
        spillDir = spillDir,
        asyncWrites = asyncCallLogWrites,
    )
    val requestLog = RequestLog(store, nowMillis = nowMillis)

    /**
     * 请求改写链（模型别名 / system 追加 / 剥离 think 标签）。
     *
     * 设置存 [MiddlewareChain.SETTINGS_KEY]，改动后调用 [reloadMiddleware] 重建。
     * 铁律：中间件抛异常就跳过，绝不让可选增强把用户的请求弄失败。
     */
    @Volatile
    private var middlewareChain: MiddlewareChain = MiddlewareChain()

    /** 请求改写设置（界面读写用）。 */
    fun middlewareSettings(): MiddlewareSettings =
        MiddlewareSettings.fromJson(store.read(MiddlewareChain.SETTINGS_KEY))

    fun saveMiddlewareSettings(settings: MiddlewareSettings) {
        store.write(MiddlewareChain.SETTINGS_KEY, settings.toJson().toString())
        reloadMiddleware()
    }

    fun reloadMiddleware() {
        middlewareChain = MiddlewareChain.build(middlewareSettings())
    }

    fun middleware(): MiddlewareChain = middlewareChain

    // ------------------------------------------------------------------ 意图路由

    @Volatile
    private var intentRouterSettings: IntentRouterSettings = IntentRouterSettings.fromJson(store.read(IntentRouterSettings.STORE_KEY))

    /** 意图路由设置（界面读写用）。 */
    fun intentRouterSettings(): IntentRouterSettings = intentRouterSettings

    fun saveIntentRouterSettings(settings: IntentRouterSettings) {
        intentRouterSettings = settings
        store.write(IntentRouterSettings.STORE_KEY, settings.toJson().toString())
        log(
            if (settings.isActive) {
                "意图路由已更新（分类器=${settings.classifierModel}，意图 ${settings.intents.size} 类，兜底=${settings.fallbackModel.ifEmpty { "auto" }}）"
            } else {
                "意图路由已关闭"
            },
        )
    }

    /**
     * 用分类器判本轮意图，返回意图名；失败/超时/不认返回 null（调用方走兜底）。
     *
     * 这里只做一次非流式调用：超时短（[INTENT_CLASSIFY_TIMEOUT_MS]）、不换号重试
     * （分类只为省钱提速，拿用户的等待时间换它不值），失败就回 null。
     */
    fun classifyIntent(settings: IntentRouterSettings, chatBody: String): String? {
        val intents = settings.intentNames()
        if (intents.isEmpty()) return null
        val classifier = settings.classifierModel.trim()
        if (classifier.isEmpty()) return null
        val route = resolveRoute(classifier) ?: return null
        val provider = registry.get(route.providerId) ?: return null
        val picked = pickAccount(route.providerId, region = route.region) ?: return null
        // 和正常请求路径一致：临期凭证先刷（拿过期 token 打分类器会 401 → 白走兜底）
        val account = freshAccount(provider, picked)
        val userText = IntentRouting.lastUserText(chatBody).trim()
        if (userText.isEmpty()) return null
        val prompt = IntentRouting.classifierPrompt(intents, userText)
        val body = JsonObject().apply {
            addProperty("model", provider.resolveModel(route.model))
            addProperty("stream", false)
            // 不指定 max_tokens：上游对它有下限（1 会被 DeepSeek/CodeBuddy 以 11133 拒），
            // 分类器只需一个意图词，让它自然停即可；超时由看门狗兜底
            addProperty("temperature", 0)
            add("messages", com.google.gson.JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("role", "user")
                    addProperty("content", prompt)
                })
            })
        }.toString()

        // 同一条账号/全局并发闸门：分类调用也是真实打上游，不能绕过限额（单账号供应商会被双倍占满）
        val gate = try {
            concurrencyGate.tryAcquire("${route.providerId}/${account.uid}")
        } catch (e: Exception) {
            logWarn("意图分类取并发许可失败（${settings.classifierModel}）：${e.message}")
            null
        }
        if (gate == null) {
            logWarn("意图分类跳过：并发已达上限（${settings.classifierModel}），直接走兜底")
            return null
        }
        // 超时保护：放在拿到并发许可之后——tryAcquire 本身可能等 queueTimeoutMs，
        // 先起表会在等许可期间就「过期」（那时 callRef 还是 null，看门狗什么也关不掉 → 之后 openChat 无超时）。
        val callRef = java.util.concurrent.atomic.AtomicReference<ChatCall?>(null)
        val expired = java.util.concurrent.atomic.AtomicBoolean(false)
        val watchdog = scheduler.schedule(
            {
                expired.set(true)
                runCatching { callRef.get()?.close() }
            },
            INTENT_CLASSIFY_TIMEOUT_MS,
            TimeUnit.MILLISECONDS,
        )
        val call = try {
            provider.openChat(account, body).also {
                callRef.set(it)
                // 看门狗在 openChat 返回前就响了（callRef 还是 null，没关到）：这里补关
                if (expired.get()) runCatching { it.close() }
            }
        } catch (e: Exception) {
            watchdog.cancel(false)
            runCatching { gate.release() }
            logWarn("意图分类调用失败（${settings.classifierModel}）：${e.message}")
            return null
        }
        try {
            if (call.status !in 200..299 || call.failure != null) {
                logWarn("意图分类上游拒绝（${settings.classifierModel}）：HTTP ${call.status}")
                return null
            }
            val text = call.aggregated ?: call.stream?.let { dev.aigw.core.provider.OpenAiSseAggregator.aggregate(it, route.model) }
            val content = if (text.isNullOrBlank()) "" else IntentRouting.chatContent(text)
            return IntentRouting.parseIntent(content, intents)
        } catch (e: Exception) {
            logWarn("意图分类解析失败（${settings.classifierModel}）：${e.message}")
            return null
        } finally {
            watchdog.cancel(false)
            runCatching { call.close() }
            runCatching { gate.release() }
        }
    }
    val registry = ProviderRegistry()

    val sanitizer = dev.aigw.core.security.RequestSanitizer(nowMillis)

    /** 本地隐私脱敏（请求出网前把 Key/邮箱/手机号/身份证/银行卡换成占位符，响应回来还原）。 */
    val privacyRedactor = dev.aigw.core.security.PrivacyRedactor()

    /** 风控提示词替换（改写 system 轨里会被上游当成反代特征的固定句式）。 */
    val promptRewriter = dev.aigw.core.security.PromptRiskRewriter(nowMillis)
    val rateLimiter = dev.aigw.core.security.AccountRateLimiter(nowMillis)

    @Volatile
    private var failoverSettings: dev.aigw.core.failover.ModelFailoverSettings =
        dev.aigw.core.failover.ModelFailoverSettings.fromJson(store.read(dev.aigw.core.failover.ModelFailoverSettings.STORE_KEY))

    private val circuitBreakers = ConcurrentHashMap<String, dev.aigw.core.failover.ProviderCircuitBreaker>()
    private val providerMetrics = ConcurrentHashMap<String, dev.aigw.core.failover.ProviderMetricsTracker>()

    /** 模型级冷却表：该 (供应商, 模型) 暂时不可用时直接跳过，换号无意义。仅内存。 */
    private val modelCooldown = dev.aigw.core.failover.ModelCooldownTracker(nowMillis)

    /**
     * 账号级风控冷却表（Marvis `4100404` 这类）：冷却期内选号跳过该账号。
     *
     * 与模型冷却的分工：模型冷却挡「所有号撞同一道墙」；账号冷却挡「某个号被上游单独风控」——
     * 此时换号是有效的，所以只跳过该号、不换供应商。
     */
    private val accountCooldown = dev.aigw.core.failover.AccountCooldownTracker(nowMillis)

    /**
     * 设备级风控暂停（Marvis 4100404）：按「设备指纹 + 出口 IP」判定，换号也无用，
     * 整台设备暂停（10/20/40/80/120 分钟退避，落盘），暂停期内不再向任何账号发请求。
     */
    private val riskPause = dev.aigw.core.failover.RiskPauseTracker(store, nowMillis)


    /**
     * 会话粘性（2027-01-01）：`providerId|model` → 上一次**成功**用过的账号 uid。
     *
     * 为什么需要：选号原本按「priority 高 → 余额高」挑，三个 Marvis 号余额只差几千，
     * 每次额度刷新排名就翻转，于是一个对话里来回换 3 个号——
     * 打散 prompt 缓存、上游看像轮号，还可能触发账号级风控。
     * 现在的语义是：**同 (供应商, 模型) 继续用上次成功的那个号；只有在它被排除、
     * 冷却中、停用或在途已满时才换下一个**。
     */
    private val stickyAccounts = ConcurrentHashMap<String, String>()

    /** 记一次成功：把该 (供应商, 模型) 的粘性号更新为 [uid]。 */
    fun noteAccountSuccess(providerId: String, model: String, uid: String) {
        if (providerId.isEmpty() || model.isEmpty() || uid.isEmpty()) return
        stickyAccounts["$providerId|$model"] = uid
    }

    /** 该 (供应商, 模型) 当前粘着的账号 uid；没有则 null。 */
    fun stickyAccountOf(providerId: String, model: String): String? =
        stickyAccounts["$providerId|$model"]

    /** 清掉某个 (供应商, 模型) 的粘性（或整个供应商 [model] 传空串）。 */
    fun clearStickyAccount(providerId: String, model: String = "") {
        if (model.isEmpty()) stickyAccounts.keys.removeIf { it.startsWith("$providerId|") }
        else stickyAccounts.remove("$providerId|$model")
    }

    /** 上游请求并发闸门：配置随 failoverSettings 动态生效。 */
    val concurrencyGate = dev.aigw.core.failover.ConcurrencyGate { failoverSettings.concurrency }

    @Volatile
    private var securitySettings: dev.aigw.core.security.SecuritySettings =
        dev.aigw.core.security.SecuritySettings.fromJson(store.read(dev.aigw.core.security.SecuritySettings.STORE_KEY))

    @Volatile
    private var settings: GatewaySettings = settingsRepository.load()

    init {
        // 旧版本可能存过「监听局域网 + 无 Key 调用」的危险组合：启动前静默收回局域网友好开关
        val loaded = settings
        if (loaded.exposeLan && (loaded.allowNoKey || loaded.apiKey.isBlank())) {
            settings = loaded.copy(exposeLan = false)
            settingsRepository.save(settings)
        }
    }

    private val providerSettingsCache = ConcurrentHashMap<String, ProviderSettings>()

    /**
     * 供应商上游域名表的缓存：`providerHosts()` 被 [GatewayProxySelector] 在每次建连时读取
     * （仅当配置了 `excludedProviderIds`），原来每次新建一个 Map 并遍历全部 provider。
     * providers 注册变更（[reloadCustomProviders]）时失效即可，其余时间复用。
     */
    @Volatile
    private var providerHostsCache: Map<String, List<String>>? = null

    /**
     * 共享 I/O 线程池：模型目录、额度查询等会阻塞在网络上的并行任务都走这里。
     * 之前每次请求都 new 一个线程池再 shutdown，短连接 + 线程反复创建销毁纯属浪费；
     * 这里常驻复用，空闲线程 60 秒自行回收，不常占资源。
     */
    private val ioPool = ThreadPoolExecutor(
        0, 8, 60L, TimeUnit.SECONDS, SynchronousQueue(),
        { runnable -> Thread(runnable, "aigw-io").apply { isDaemon = true } },
        ThreadPoolExecutor.CallerRunsPolicy(),
    )

    /** 共享定时器：SSE 心跳等周期性小任务复用，避免每条流各建一个调度线程。 */
    private val scheduler: ScheduledExecutorService = ScheduledThreadPoolExecutor(2) { runnable ->
        Thread(runnable, "aigw-sched").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }

    /** 凭证保鲜任务是否已启动（start 可能被多次调用）。 */
    @Volatile
    private var tokenMaintenanceStarted = false

    /** 供 HTTP 层复用同一套后台线程池与定时器。 */
    internal fun ioExecutor(): ThreadPoolExecutor = ioPool

    internal fun schedulerExecutor(): ScheduledExecutorService = scheduler

    /** 对话成功后的额度补刷新：没有流内计费回报的供应商（如 Loomy）靠它让池里的数字跟上消耗。 */
    private val creditRefresher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "credit-refresh").apply { isDaemon = true }
    }
    private val lastAutoCreditRefresh = ConcurrentHashMap<String, Long>()

    private var server: GatewayHttpServer? = null

    /** 串行化 start/stop：startForegroundService 与 UI 协程可能同时调 start()，无锁会出现双建 server 或假失败。 */
    private val lifecycleLock = Any()

    @Volatile
    private var lastAutoPurgeDay: Long = -1L

    internal val hooks = ProviderHooks(
        onBilling = { providerId, uid, credits ->
            pool.updateCredits(providerId, uid, credits, known = true, detail = "来自对话计费回报")
            log("计费回报（$providerId/$uid）：可用额度=$credits")
        },
        onAccountError = { providerId, uid, error ->
            // 只有凭证失效才硬禁用；其它错误不再冷却账号，每次如实上报
            if (error.kind == ErrorKind.SESSION_DEAD) {
                pool.disable(providerId, uid, error.message)
            }
            log("供应商 [$providerId] 账号 ${uid} 流内错误：${error.message}")
        },
        onAccountUpdated = { account ->
            pool.saveAccount(account)
            log("账号凭证已自动持久化更新（${account.providerId}/${account.nickname.ifEmpty { account.uid }}）")
            onAccountsChanged?.invoke()
        },
        onLog = { log(it) },
        onVerbose = { tag, text -> logVerbose(tag, text) },
        // 网页领取（阿里云验证码）由宿主实现；CLI/测试环境保持默认（不支持）
        onWebViewClaim = { providerId, uid, token -> webViewClaimImpl(providerId, uid, token) },
    )

    /**
     * 网页领取的实现，由宿主（app 层）注入。
     *
     * core 层不能启动 Activity，所以默认实现直接返回「不支持」。
     * 小浣熊的每日积分领取需要它（阿里云验证码的 deviceToken 只能在
     * 真实 WebView 里由 SDK 生成）。
     */
    var webViewClaimImpl: (providerId: String, uid: String, token: String) -> WebViewClaimResult =
        { _, _, _ -> WebViewClaimResult(false, "当前环境不支持网页领取") }

    /** 账号池发生变化（登录成功、导入等）时回调，供 UI 刷新。 */
    var onAccountsChanged: (() -> Unit)? = null

    /** 代理设置（境外供应商需要）。 */
    @Volatile
    private var proxy: ProxySettings = ProxySettings.fromJson(store.read(ProxySettings.STORE_KEY))

    /** 内网穿透（i996.me）设置：Token、开关与本地端口。 */
    @Volatile
    private var i996Settings: I996Settings = I996Settings.load(store)

    /** 内网穿透客户端：常驻一个实例，start/stop 控制。 */
    private val i996Tunnel: I996Tunnel = I996Tunnel { text -> log(text) }

    /** 模型开放名单：独立于 [settings] 存储与保存入口，勾选模型不触发 provider 重载。 */
    @Volatile
    private var modelExposure: ModelExposureSettings = ModelExposureSettings.load(store)

    /** 当前正在监听的登录回调服务（同一时间只允许一个登录流程）。 */
    private var callbackServer: LoopbackCallbackServer? = null

    /** 首屏数据（调用记录与统计、过期清理）是否已在后台就绪。 */
    @Volatile
    private var startupDataReady = false

    @Volatile
    private var startupDataListener: (() -> Unit)? = null

    /** 自动签到配置（界面读写）。 */
    val autoCheckinPrefs: dev.aigw.core.usage.AutoCheckinPrefs by lazy {
        dev.aigw.core.usage.AutoCheckinPrefs(store)
    }

    /** 签到历史记录（独立存储，不会被请求日志的环形缓冲冲掉）。 */
    val checkinLog: dev.aigw.core.usage.CheckinLogStore by lazy {
        dev.aigw.core.usage.CheckinLogStore(store)
    }

    /**
     * 豆包签到账号表（**不是 provider**，历史包袱：接入对话反代之前只做签到）。
     *
     * 现在 `doubaowork` 是正式 provider，两者共用同一份 Cookie；
     * [syncDoubaoWorkAccounts] 会把这里的账号自动同步进账号池。
     */
    val doubaoAccounts: dev.aigw.core.provider.doubao.DoubaoAccountStore by lazy {
        dev.aigw.core.provider.doubao.DoubaoAccountStore(store)
    }

    private val autoCheckin: dev.aigw.core.gateway.AutoCheckinScheduler by lazy {
        dev.aigw.core.gateway.AutoCheckinScheduler(
            scheduler = scheduler,
            prefs = autoCheckinPrefs,
            runCheckin = { performAutoCheckin() },
            // 按供应商逐个判「本周期是否已签」。
            // 不能用全局 key：写入侧是 markChecked(scope = providerId)，
            // 读全局永远为 false，结果就是每分钟重跑一轮（2026-11-25 修复）。
            isDoneToday = { allCheckinTargetsDone() },
            nowMillis = nowMillis,
        )
    }

    /** 被用户手动删掉的豆包工作账号 uid（同步时跳过）。 */
    private val doubaoWorkSuppressed: MutableSet<String> by lazy {
        val raw = store.read(DOUBAO_SUPPRESSED_KEY).orEmpty()
        runCatching {
            JsonParser.parseString(raw).asJsonArray.mapNotNull {
                it.takeIf { e -> e.isJsonPrimitive }?.asString
            }.toMutableSet()
        }.getOrDefault(mutableSetOf())
    }

    init {
        // 加载时同样执行互斥：局域网监听 + 无 Key/空 Key → 收回局域网；
        // 无 Key/空 Key + 穿透已启用 → 收回穿透开关（不自动连接）
        val loaded0 = settings
        if (loaded0.exposeLan && (loaded0.allowNoKey || loaded0.apiKey.isBlank())) {
            settings = loaded0.copy(exposeLan = false, allowNoKey = false)
            settingsRepository.save(settings)
        }
        if (i996Settings.enabled && (settings.allowNoKey || settings.apiKey.isBlank())) {
            i996Settings = i996Settings.copy(enabled = false)
            store.write(I996Settings.STORE_KEY, i996Settings.toJson().toString())
        }
        if (registerBuiltins) registerBuiltinProviders(this)
        reloadCustomProviders()
        // 已有豆包签到账号 → 自动同步进 doubaowork 账号池（老用户不必重新贴 Cookie）
        runCatching { syncDoubaoWorkAccounts() }.onFailure {
            // 以前静默吞掉：出问题时账号就是不出现且没有任何线索
            runCatching { logWarn("启动同步豆包工作账号失败：${it.javaClass.simpleName}: ${it.message}") }
        }
        installProxy()
        sanitizer.reloadPipeline(securitySettings.extraWords)
        promptRewriter.reload(
            securitySettings.effectivePromptPresets(),
            securitySettings.promptRewriteRules,
            securitySettings.promptRewriteDisabledRules.toSet(),
        )
        lastAutoPurgeDay = nowMillis() / DAY_MILLIS
        if (preloadCallLogs) {
            runCatching { purgeExpiredRecords() }
        } else {
            // 调用记录预载与过期清理要扫全部 logs/calls/ 键并逐个解密，
            // App 冷启动时丢到后台执行，不让主线程等它；完成后通知 UI 补一次刷新。
            ioExecutor().execute {
                runCatching {
                    callLogStore.load()
                    purgeExpiredRecords()
                }
                startupDataReady = true
                startupDataListener?.invoke()
            }
        }
        // 自动签到：引擎存活期间每分钟检查一次，启动满 5 分钟且今天没成功过就执行。
        // 不放 start() 里，是因为用户可能只开 App 不开网关，签到不该被网关状态绑架。
        autoCheckin.start()
    }

    /**
     * 执行一轮批量签到，返回给界面看的结果摘要。
     *
     * 只对**支持签到能力**的账号执行；国际版没有签到制度，跳过而不是让它报错。
     */
    /**
     * 对所有供应商执行「每日领取」。
     *
     * 各家的动作名并不统一，必须按能力分发：
     * - CHECKIN 能力（Trae / WorkBuddy / 小浣熊）→ `ACTION_CHECKIN`
     * - TASKS 能力但无 CHECKIN（Loomy）→ `ACTION_COMPLETE_ALL_TASKS`
     *
     * 之前只跑 `ACTION_CHECKIN`，Loomy 因为只有 TASKS 能力被整段跳过，
     * 用户看到的就是「Loomy 从来不自动签到」。
     *
     * 返回值：全部成功才为 true（有失败就让首页按钮保持可点，方便手动重试）。
     */
    private fun performAutoCheckin(): Boolean {
        // 豆包签到账号 → doubaowork 账号池（老用户先同步再签到；之前这会漏掉）
        runCatching { syncDoubaoWorkAccounts() }
        val groups = checkinGroups()
        if (groups.isEmpty()) {
            autoCheckinPrefs.setLastResult(false, "没有支持签到/任务的账号")
            return false
        }

        var ok = 0
        var total = 0
        val failures = ArrayList<String>()
        for ((action, targets) in groups) {
            val results = runCatching { performActionAll(targets, action) }.getOrElse { emptyList() }
            total += results.size
            ok += results.count { it.ok }

            // 「本周期已签」由 performActionAll 在整批成功后按供应商写入（手动/自动共用）。
            // 这里不再重复写：本函数里再用「任一成功即标记」会把「多账号只成功一个」
            // 也当成整站完成，失败的账号次日就再也不会重试。
            results.filter { !it.ok }.forEach {
                failures.add("${it.nickname.ifEmpty { it.uid }}：${it.message}")
            }
        }

        val failed = total - ok
        val text = buildString {
            append("签到 $ok/$total")
            if (failed > 0) append("，失败 $failed")
            if (failures.isNotEmpty()) append("（${failures.take(3).joinToString("；")}）")
        }
        // ★ 落一条日志：自动签到失败时，光看界面「失败 N 个」分不清是哪个站、
        //   什么原因。调度器每小时重试一次，用户只会看到反复失败却无从下手。
        log("自动签到：$text")
        if (failures.isNotEmpty()) log("自动签到失败明细：${failures.joinToString(" | ")}")
        autoCheckinPrefs.setLastResult(failed == 0, text)
        return failed == 0
    }

    /**
     * 本轮需要签到的目标（供应商 → 动作 + 账号）。
     *
     * 抽出来供「执行」与「判断是否已完成」共用，保证两边的目标集合永远一致：
     * 判定端的集合比执行端多或少一个供应商，都会让自动签到要么漏签、要么反复重跑。
     */
    private fun checkinGroups(): List<Pair<String, List<BatchTarget>>> {
        val groups = ArrayList<Pair<String, List<BatchTarget>>>()
        for (info in providers().filter { it.enabled }) {
            val action = checkinActionFor(info) ?: continue
            val targets = accounts(info.id).map { BatchTarget(it.providerId, it.uid) }
            if (targets.isNotEmpty()) groups.add(action to targets)
        }
        return groups
    }

    /**
     * 该供应商在「每日签到」语义下应该跑的动作。
     *
     * 有 CHECKIN 能力的走 `ACTION_CHECKIN`；只有 TASKS 能力的（Loomy 这类）走 `ACTION_TASKS`。
     * 返回 null 表示不参与每日签到。
     *
     * ★ 这个映射必须唯一：Trae / WorkBuddy 同时具备两种能力，如果按「用户点了哪个动作」
     *   来判完成，用户在「批量任务」里点一次就会被误记成「今天签过了」，
     *   导致当天真正的签到被跳过。
     */
    private fun checkinActionFor(info: ProviderInfo): String? = when {
        dev.aigw.core.provider.ProviderCapability.CHECKIN in info.capabilities ->
            ACTION_CHECKIN
        dev.aigw.core.provider.ProviderCapability.TASKS in info.capabilities ->
            dev.aigw.core.provider.ACTION_TASKS
        else -> null
    }

    /** 该供应商参与每日签到时应跑的动作（不在签到范围内返回 null）。 */
    fun checkinActionOf(providerId: String): String? =
        providers().firstOrNull { it.id == providerId }?.let { checkinActionFor(it) }

    /** 某个供应商的签到周期起点（Qoder 是 10，其余 0）。 */
    private fun cycleStartHourOf(providerId: String): Int =
        runCatching { registry.get(providerId)?.checkinCycleStartHour }.getOrNull() ?: 0

    /** 记录某供应商「本周期已签」。 */
    private fun markProviderChecked(providerId: String) {
        autoCheckinPrefs.markChecked(
            nowMillis(),
            startHour = cycleStartHourOf(providerId),
            scope = providerId,
        )
    }

    /**
     * 本轮所有签到目标是否都已在各自周期内完成。
     *
     * 这是自动签到调度器的**唯一**前置判据。逐供应商比对「本周期已签」，
     * 任一供应商没签完就返回 false（让调度器继续/重试）。
     *
     * 没有任何可签目标时返回 true——否则空的账号列表会让调度器每分钟空跑一轮。
     */
    fun allCheckinTargetsDone(): Boolean {
        val groups = checkinGroups()
        if (groups.isEmpty()) return true
        val now = nowMillis()
        val today = dev.aigw.core.usage.AutoCheckinPrefs.dayKeyOf(now)
        for ((_, targets) in groups) {
            val providerId = targets.firstOrNull()?.providerId.orEmpty()
            if (providerId.isEmpty()) continue
            val done = autoCheckinPrefs.isCheckedInCycle(
                now,
                startHour = cycleStartHourOf(providerId),
                scope = providerId,
            )
            if (!done) return false
        }
        return true
    }

    /**
     * 注册首屏数据（调用记录/统计）就绪回调。
     *
     * 这些数据在后台线程预载，冷启动时可能晚于 UI 首帧；注册时若已就绪会立即触发一次。
     */
    fun setStartupDataReadyListener(listener: (() -> Unit)?) {
        startupDataListener = listener
        if (startupDataReady) listener?.invoke()
    }

    internal fun now(): Long = nowMillis()

    /** 上层（UI/CLI）复用同一个存储，避免重复打开加密容器。 */
    fun store(): KeyValueStore = store

    // ------------------------------------------------------------------ 安全防护与风控

    fun securitySettings(): dev.aigw.core.security.SecuritySettings = securitySettings

    fun updateSecuritySettings(updated: dev.aigw.core.security.SecuritySettings) {
        securitySettings = updated
        store.write(dev.aigw.core.security.SecuritySettings.STORE_KEY, updated.toJson().toString())
        sanitizer.reloadPipeline(updated.extraWords)
        promptRewriter.reload(
            updated.effectivePromptPresets(),
            updated.promptRewriteRules,
            updated.promptRewriteDisabledRules.toSet(),
        )
        log(
            "安全防护设置已更新（脱敏=${if (updated.sanitizeEnabled) "开启" else "关闭"}，" +
                "隐私脱敏=${if (updated.privacyRedactionEnabled) "开启" else "关闭"}，" +
                "提示词替换=${if (updated.promptRewriteEnabled) "开启（${promptRewriter.currentRulesCount()} 条规则）" else "关闭"}，" +
                "限速=${updated.minIntervalMillis}ms，抖动=${updated.jitterMillis}ms）",
        )
    }

    /** 风控提示词替换的取证记录（只读快照）。 */
    fun promptRewriteEvidences(): List<dev.aigw.core.security.PromptRewriteEvidence> =
        promptRewriter.evidenceList()

    fun clearPromptRewriteEvidences() = promptRewriter.clearEvidence()

    /** 切换某个内置规则预设的开关。 */
    fun togglePromptRewritePreset(setName: String) {
        val cur = securitySettings.effectivePromptPresets()
        val next = if (setName in cur) cur - setName else cur + setName
        updateSecuritySettings(securitySettings.copy(promptRewritePresets = next.toList()))
    }

    /** 新增（或覆盖同名）一条自定义替换规则。 */
    fun addPromptRewriteRule(name: String, pattern: String, replacement: String) {
        val p = pattern.trim()
        if (p.isEmpty()) return
        val n = name.trim().ifEmpty { dev.aigw.core.security.PromptRiskRewriter.CUSTOM_SET }
        val rest = securitySettings.promptRewriteRules.filterNot { it.name == n && it.pattern == p }
        updateSecuritySettings(
            securitySettings.copy(
                promptRewriteRules = rest + dev.aigw.core.security.PromptRule(n, p, replacement),
            ),
        )
    }

    /** 删除自定义规则（内置规则不能删，只能关闭对应预设）。 */
    fun removePromptRewriteRule(rule: dev.aigw.core.security.PromptRule) {
        val next = securitySettings.promptRewriteRules.filterNot { it == rule }
        if (next.size == securitySettings.promptRewriteRules.size) {
            // 内置规则：记入 disabled 列表
            updateSecuritySettings(
                securitySettings.copy(
                    promptRewriteDisabledRules = securitySettings.promptRewriteDisabledRules + rule.name,
                ),
            )
            return
        }
        updateSecuritySettings(securitySettings.copy(promptRewriteRules = next))
    }

    fun promptRewriteRulesCount(): Int = promptRewriter.currentRulesCount()

    /** 重新加载脱敏处理链与规则词表。 */
    fun reloadSanitizerPipeline(): Int {
        sanitizer.reloadPipeline(securitySettings.extraWords)
        val count = sanitizer.currentRulesCount()
        log("反审核脱敏处理链已重新加载，当前生效规则词汇数：$count")
        return count
    }

    // ------------------------------------------------------------------ 故障转移与容灾调度

    fun failoverSettings(): dev.aigw.core.failover.ModelFailoverSettings = failoverSettings

    fun updateFailoverSettings(updated: dev.aigw.core.failover.ModelFailoverSettings) {
        failoverSettings = updated
        store.write(dev.aigw.core.failover.ModelFailoverSettings.STORE_KEY, updated.toJson().toString())
        log(
            "故障转移配置已更新（启用=${updated.enabled}，单供应商最大重试=${updated.retry.maxAttempts}，" +
                "熔断阈值=${updated.circuitBreaker.failureThreshold}，并发：单账号=${updated.concurrency.maxPerAccount}，" +
                "全局=${updated.concurrency.maxGlobal}，0 表示不限；模型级冷却=${updated.modelCooldown.cooldownMs}ms）",
        )
    }

    fun circuitBreakerOf(providerId: String): dev.aigw.core.failover.ProviderCircuitBreaker =
        circuitBreakers.computeIfAbsent(providerId) {
            dev.aigw.core.failover.ProviderCircuitBreaker(providerId, config = { failoverSettings.circuitBreaker }, nowMillis = nowMillis)
        }

    fun metricsOf(providerId: String): dev.aigw.core.failover.ProviderMetricsTracker =
        providerMetrics.computeIfAbsent(providerId) { dev.aigw.core.failover.ProviderMetricsTracker() }

    fun modelCooldownOf(): dev.aigw.core.failover.ModelCooldownTracker = modelCooldown

    fun accountCooldownOf(): dev.aigw.core.failover.AccountCooldownTracker = accountCooldown

    fun riskPauseOf(): dev.aigw.core.failover.RiskPauseTracker = riskPause

    // ------------------------------------------------------------------ 模型开放名单

    fun modelExposureSettings(): ModelExposureSettings = modelExposure

    /** 更新开放名单并落盘；独立入口，不调用 reconfigureProviders。 */
    fun updateModelExposure(updated: ModelExposureSettings) {
        modelExposure = updated
        store.write(ModelExposureSettings.STORE_KEY, updated.toJson().toString())
        log("模型开放名单已更新（过滤=${if (updated.filterEnabled) "开启" else "关闭"}，已勾选=${updated.exposed.size}）")
    }

    /** [filterEnabled] 为 false 时原样返回，否则只保留在开放名单中的模型。 */
    private fun filterExposed(models: List<RoutedModel>): List<RoutedModel> =
        if (!modelExposure.filterEnabled) models else models.filter { modelExposure.allows(it.fullId) }

    /**
     * 对外暴露的模型目录：模型页 UI 用 `modelsStreaming`（不过滤，展示全量，供勾选）；
     * HTTP `/v1/models` 用本方法（按开放名单过滤）。
     */
    fun exposedModels(): List<RoutedModel> = filterExposed(models())

    // ------------------------------------------------------------------ 内网穿透（i996）

    fun i996Settings(): I996Settings = i996Settings

    fun i996Status(): I996Tunnel.Status = i996Tunnel.status()

    /** 状态变化回调（后台线程触发，UI 侧切主线程后刷新）。 */
    fun setI996StatusListener(listener: ((I996Tunnel.Status) -> Unit)?) {
        i996Tunnel.onStatus = listener
    }

    /** 保存设置；若穿透正在运行且 Token/端口有变则按新配置重连。 */
    fun updateI996Settings(updated: I996Settings) {
        // 安全闸：开公网穿透必须已关闭「无 Key 调用」并设置 API Key
        val safe = if (updated.enabled && (settings.allowNoKey || settings.apiKey.isBlank())) {
            logWarn(
                if (settings.allowNoKey) "拒绝开启内网穿透：已开启「无 Key 调用」，请先关闭它并设置 API Key"
                else "拒绝开启内网穿透：请先设置 API Key",
            )
            updated.copy(enabled = false)
        } else updated
        val prev = i996Settings
        i996Settings = safe
        store.write(I996Settings.STORE_KEY, safe.toJson().toString())
        if (i996Tunnel.status().active && (prev.token != updated.token || prev.localPort != updated.localPort)) {
            i996Tunnel.restart(safe.token, localPortForTunnel())
        }
        if (safe.enabled && !i996Tunnel.status().active) {
            i996Tunnel.start(safe.token, localPortForTunnel())
        }
        if (!safe.enabled && i996Tunnel.status().active) {
            i996Tunnel.stop()
        }
        log(if (safe.enabled) "内网穿透已开启（本地端口 ${localPortForTunnel()}）" else "内网穿透已关闭")
    }

    /** 开关：true 启动隧道，false 断开。 */
    fun setI996Enabled(enabled: Boolean) {
        updateI996Settings(i996Settings.copy(enabled = enabled))
    }

    /** 实际转发到的本地端口：设置里为 0 时用网关当前监听端口。 */
    private fun localPortForTunnel(): Int =
        i996Settings.localPort.takeIf { it in 1..65535 } ?: settings.port

    // ------------------------------------------------------------------ 代理

    fun proxySettings(): ProxySettings = proxy

    fun updateProxySettings(updated: ProxySettings) {
        proxy = updated
        store.write(ProxySettings.STORE_KEY, updated.toJson().toString())
        log(if (updated.usable) "代理已启用：${updated.host}:${updated.port}" else "代理未启用")
    }

    /**
     * 各供应商的上游域名，供代理规则匹配（按供应商开关代理）。
     *
     * provider 注册集合只在 [reloadCustomProviders] 改变，故建连热路径（ProxySelector 每次
     * `select`）复用缓存，避免每次都遍历全部 provider 现拼一个 Map。
     */
    fun providerHosts(): Map<String, List<String>> {
        providerHostsCache?.let { return it }
        val built = registry.all().associate { it.id to it.hosts() }
        providerHostsCache = built
        return built
    }

    /**
     * 安装全局代理选择器。
     *
     * 用全局 [java.net.ProxySelector] 而不是逐请求传 Proxy：各 provider 自己 new 连接，
     * 逐个改造成本高；而「按供应商」本质上就是「按上游域名」，选择器能直接表达。
     */
    private fun installProxy() {
        runCatching {
            java.net.ProxySelector.setDefault(
                GatewayProxySelector(settings = { proxy }, providerHosts = { providerHosts() }),
            )
            java.net.Authenticator.setDefault(GatewayProxyAuthenticator { proxy })
        }.onFailure { logWarn("代理设置安装失败：${it.message}") }
    }

    // ------------------------------------------------------------------ 设置

    fun settings(): GatewaySettings = settings

    fun updateSettings(updated: GatewaySettings): GatewaySettings {
        val prev = settings
        var next = updated
        var warn: String? = null

        // 互斥规则（2026-12-20 用户定）——按「这次改了哪一个」决定让谁胜出：
        //   A. 「监听局域网」与「无 Key 调用」天生互斥，不能同时为 true。
        //   B. 开局域网监听（本次把它从 false 改成 true 且仍开着无 Key）→ 联动关无 Key 调用；
        //      但开局域网前必须已设 API Key，没设则拒绝开局域网（保持原设置）。
        //   C. 打开无 Key 调用（本次把它从 false 改成 true）→ 联动关局域网监听。
        //   D. 启动穿透/开公网前必须已设 Key 且关无 Key；一旦变成无 Key/空 Key，立即断开穿透。
        val turnedOnLan = !prev.exposeLan && next.exposeLan
        val turnedOnNoKey = !prev.allowNoKey && next.allowNoKey

        if (turnedOnNoKey) {
            // 无 Key 调用优先：联动关闭局域网监听
            if (next.exposeLan) {
                warn = "已打开「无 Key 调用」，自动关闭「监听局域网」"
                next = next.copy(exposeLan = false)
            }
        } else if (turnedOnLan) {
            if (next.apiKey.isBlank()) {
                warn = "开启局域网监听前必须先设置 API Key，已保持仅本机"
                next = next.copy(exposeLan = false)
            } else if (next.allowNoKey) {
                warn = "已开启「监听局域网」，自动关闭「无 Key 调用」"
                next = next.copy(allowNoKey = false)
            }
        }
        // 兜底：无论哪条路径，两者绝不共存（无 Key 胜出）
        if (next.exposeLan && next.allowNoKey) {
            next = next.copy(exposeLan = false)
        }

        // 公网穿透：无 Key/空 Key 状态下不能开着
        if ((next.allowNoKey || next.apiKey.isBlank()) && i996Settings.enabled) {
            warn = (warn?.plus("；") ?: "") + "检测到无 Key/空 Key：已自动关闭内网穿透（公网）"
            i996Settings = i996Settings.copy(enabled = false)
            store.write(I996Settings.STORE_KEY, i996Settings.toJson().toString())
            runCatching { i996Tunnel.stop() }
        }
        if (warn != null) logWarn(warn)
        // 值未变时短路：避免每次保存都重建所有 provider 内部客户端
        if (next == settings) return settings
        val oldCapacity = settings.requestLogCapacity
        settings = next
        settingsRepository.save(next)
        if (next.requestLogCapacity != oldCapacity) requestLog.resize(next.requestLogCapacity)
        reconfigureProviders()
        return next
    }

    fun providerSettings(id: String): ProviderSettings =
        providerSettingsCache.getOrPut(id) { settingsRepository.loadProvider(id) }

    /**
     * 所有供应商的设置快照（给 AppUiState 用）。
     *
     * ★ 2026-12-19：详情页的开关直接读 [providerSettings] 时，值变了但 AppUiState 没变
     *   （providers/accounts 都没动）→ StateFlow 按 equals 去重 → 不重组 → 开关点完没反应，
     *   要杀进程重进才看到新状态。把这份快照放进 state，开关状态随刷新立刻反映到界面。
     */
    fun allProviderSettings(): Map<String, ProviderSettings> {
        val out = LinkedHashMap<String, ProviderSettings>()
        for (p in registry.all()) out[p.id] = providerSettings(p.id)
        return out
    }

    fun updateProviderSettings(id: String, value: ProviderSettings) {
        if (providerSettingsCache[id] == value) return
        providerSettingsCache[id] = value
        settingsRepository.saveProvider(id, value)
        reconfigureProviders()
    }

    /** 设置变更后让 provider 重建内部客户端（如 Trae 的版本号）。 */
    private fun reconfigureProviders() {
        // 供应商配置变了，模型目录缓存必须一并失效，否则 /v1/models 会继续吐旧清单
        invalidateModelsCache()
        for (provider in registry.all()) {
            (provider as? Reconfigurable)?.reconfigure()
        }
    }

    /** 供应商可选实现：设置变更时需要重建内部状态。 */
    interface Reconfigurable {
        fun reconfigure()
    }

    // ------------------------------------------------------------------ 生命周期

    /** 启动网关；端口被占用等错误通过异常抛出。 */
    @Throws(Exception::class)
    fun start() {
        synchronized(lifecycleLock) {
            if (server != null) return
            // 安全闸：要监听局域网 / 开公网穿透时，必须已关「无 Key 调用」并设置 API Key
            exposureGuardReason()?.let { throw IllegalStateException(it) }
            val host = if (settings.exposeLan) null else "127.0.0.1"
            val created = GatewayHttpServer(this, host, settings.port)
            created.start(0, false)
            server = created
            log("网关已启动，监听 ${created.listeningAddress()}")
            if (i996Settings.enabled && !i996Tunnel.status().active) {
                i996Tunnel.start(i996Settings.token, localPortForTunnel())
            }
            startTokenMaintenance()
        }
    }

    /**
     * 后台定时保鲜：每 10 分钟扫一遍账号，把**临期**的 token 主动刷新掉。
     *
     * ★ 为什么必须有（2026-11-15 定位到的一天一掉线根因）：
     *   只在「请求时」判断临期是不够的 —— 一段时间没人用，token 就过期了，
     *   而过期的 access token 已经无法再用 refresh 续期（上游要求 access token
     *   还有效才给换新），下一次请求必然 410000 然后账号被禁用。
     *   参考实现（Agent2Providers）靠的就是「网关维护任务 + 5 分钟窗口」。
     *
     * 只调用 `refreshAccount`（各 provider 自己判断临期），不碰对话链路。
     */
    private fun startTokenMaintenance() {
        if (tokenMaintenanceStarted) return
        tokenMaintenanceStarted = true
        val period = TOKEN_MAINTENANCE_INTERVAL_MINUTES
        scheduler.scheduleWithFixedDelay(
            {
                runCatching { refreshExpiringTokens() }
                    .onFailure { logWarn("凭证保鲜任务异常：${it.message}") }
            },
            1, period, TimeUnit.MINUTES,
        )
        log("凭证保鲜任务已启动（每 $period 分钟检查一次）")
    }

    /** 扫一遍所有账号，做一次无条件续期（保鲜）。 */
    private fun refreshExpiringTokens() {
        val providers = registry.all().filter { providerSettings(it.id).enabled }
        for (provider in providers) {
            for (stored in accounts(provider.id)) {
                if (stored.disabled || !stored.enabled) continue
                // accounts() 给的是 AccountStatus（不含 secret），要拿 ProviderAccount 才能刷新
                val full = pool.account(provider.id, stored.uid) ?: continue
                val refreshed = try {
                    provider.keepAliveCredential(full)
                } catch (e: Exception) {
                    logWarn("凭证保鲜失败（${provider.id}/${stored.nickname}）：${e.message}")
                    null
                }
                if (refreshed == null) {
                    // 未实现 keepAlive 的供应商返回 null 是常态（不打日志）；
                    // AutoClaw 实现了却返回 null 说明刷新失败，必须留痕，
                    // 否则只会看到「任务已启动」却永远没有续期记录。
                    if (provider is dev.aigw.core.provider.autoclaw.AutoClawProvider) {
                        logWarn("凭证保鲜未续期（${provider.id}/${stored.nickname}）")
                    }
                    continue
                }
                // 只回存真正拿到新凭证的（token 变了），避免每轮都写盘
                if (refreshed.secret != full.secret) {
                    pool.saveAccount(refreshed)
                    log("凭证已自动续期（${provider.id}/${stored.nickname}）")
                }
            }
        }
    }
    fun stop() {
        synchronized(lifecycleLock) {
            server?.stop()
            server = null
            runCatching { i996Tunnel.stop() }
            requestLog.flush()
            runCatching { checkinLog.flush() }
            log("网关已停止")
        }
    }

    fun isRunning(): Boolean = server != null

    fun localUrl(): String = "http://127.0.0.1:${settings.port}/v1"

    /**
     * 对局域网/公网暴露前的安全前置条件（2026-12-20 用户要求）。
     *
     * 监听 0.0.0.0 或开内网穿透时，必须同时满足：
     *   1. 关闭「无 Key 调用」（allowNoKey=false）
     *   2. 已设置非空 API Key
     * 返回 null 表示通过；否则返回可直接展示给用户的拒绝原因。
     */
    fun exposureGuardReason(
        exposeLan: Boolean = settings.exposeLan,
        i996Enabled: Boolean = i996Settings.enabled,
        allowNoKey: Boolean = settings.allowNoKey,
        apiKey: String = settings.apiKey,
    ): String? {
        if (!exposeLan && !i996Enabled) return null
        val where = if (i996Enabled) "内网穿透（公网）" else "监听局域网"
        if (allowNoKey) return "开启$where 前必须先关闭「无 Key 调用」"
        if (apiKey.isBlank()) return "开启$where 前必须先设置 API Key"
        return null
    }

    /** 局域网地址只在开启「同时监听局域网」时才算有效（开关关闭时绑定的是 127.0.0.1，局域网根本连不上）。 */
    fun lanUrls(): List<String> =
        if (!settings.exposeLan) emptyList()
        else lanAddressProvider.lanAddresses().map { "http://$it:${settings.port}/v1" }

    fun status(): GatewayStatus = GatewayStatus(
        running = isRunning(),
        port = settings.port,
        localUrl = localUrl(),
        lanUrls = lanUrls(),
        pool = pool.summary(),
        // 用注入的 nowMillis（而非系统时钟），“今天”才能在固定时钟的测试里可控
        today = callLogStore.todayStats(nowMillis()),
        missingApiKey = !settings.allowNoKey && settings.apiKey.isEmpty(),
        providerCount = registry.all().count { providerSettings(it.id).enabled },
    )

    // ------------------------------------------------------------------ 供应商

    fun providers(): List<ProviderInfo> = registry.all().map { provider ->
        val summary = pool.summary(provider.id)
        ProviderInfo(
            id = provider.id,
            displayName = provider.displayName,
            authKind = provider.authKind,
            capabilities = provider.capabilities,
            enabled = providerSettings(provider.id).enabled,
            accountCount = summary.total,
            usableCount = summary.usable,
            region = providerSettings(provider.id).option("region", ""),
            custom = provider.id.startsWith(CUSTOM_PREFIX),
        )
    }

    /** 重新读取自定义供应商配置并登记（增删改后调用）。 */
    fun reloadCustomProviders() {
        // provider 集合即将变化，先失效域名表缓存（见 [providerHosts]）与模型目录缓存
        providerHostsCache = null
        invalidateModelsCache()
        // 先摘掉已登记的，避免删掉的供应商还留在列表里
        for (provider in registry.all()) {
            if (provider.id.startsWith(CUSTOM_PREFIX)) registry.unregister(provider.id)
        }
        for (config in settingsRepository.loadCustomProviders()) {
            registry.register(
                dev.aigw.core.provider.custom.CustomProvider(
                    config = config,
                    nowMillis = nowMillis,
                ),
            )
        }
    }

    /**
     * 把自定义供应商配置里的 API Key 同步成账号池里的账号（新增加入、移除的删号）。
     *
     * 两处存储容易脱节：详情页读的是账号池，而新建时填的 key 先落在供应商配置里，
     * 不同步的话保存完进详情页会看不到刚填的 key。
     */
    fun syncCustomAccounts(config: CustomProviderConfig) {
        // 空表保护：自定义供应商的 API Key 实际由「添加账号」单独维护，配置里的 apiKeys
        // 通常恒为空（编辑基本信息时也不填）。若不拦截，wanted 为空会走到下面的删除分支，
        // 把该供应商的账号全部删光。空表时绝不动账号池。
        if (config.apiKeys.isEmpty()) return
        val providerId = config.providerId
        val wanted = config.apiKeys.map { CustomProvider.uidOf(it) }
        val existing = accounts(providerId).map { it.uid }
        config.apiKeys.forEachIndexed { index, key ->
            val uid = wanted[index]
            if (uid !in existing) {
                pool.upsert(
                    ProviderAccount(providerId, uid, config.name, CustomProvider.secretOf(key)),
                )
            }
        }
        for (uid in existing - wanted.toSet()) {
            removeAccount(providerId, uid)
        }
    }

    // ------------------------------------------------------------------ 账号

    /**
     * 账号状态列表。
     *
     * 区域在这里一次算好写进状态，界面直接用 —— 不要在渲染时再去查 engine，
     * 那会和快照不同步，表现为账号「时有时无」。
     */
    fun accounts(providerId: String? = null): List<AccountStatus> =
        pool.statuses(providerId).map { st -> st.copy(region = regionOfAccount(st)) }

    /** 用 provider 判定某个账号属于哪个区域；不支持的供应商返回空串。 */
    private fun regionOfAccount(status: AccountStatus): String {
        val provider = registry.get(status.providerId) as? dev.aigw.core.provider.RegionAwareSupport
            ?: return ""
        val account = pool.account(status.providerId, status.uid) ?: return ""
        return provider.regionOf(account).orEmpty()
    }

    /** 取账号的原始凭证（供供应商专属 UI 组件做凭证级操作，如校正设备指纹）。 */
    fun account(providerId: String, uid: String): ProviderAccount? = pool.account(providerId, uid)

    /** 直接替换账号凭证（保留状态）。 */
    fun updateAccountSecret(providerId: String, uid: String, secret: String) {
        val account = pool.account(providerId, uid) ?: return
        pool.saveAccount(account.copy(secret = secret))
    }

    // ------------------------------------------------------------------ 账号导入导出

    /**
     * 导出账号（含明文凭证）。[selection] 是 `providerId/uid` 集合，空集合表示全部。
     *
     * 只取当前确实在池里的账号：勾选后又被删掉的不会凭空出现在导出内容里。
     */
    fun exportAccounts(selection: Set<String> = emptySet()): String {
        val all = pool.accounts()
        val picked = if (selection.isEmpty()) all else all.filter { "${it.providerId}/${it.uid}" in selection }
        return dev.aigw.core.pool.AccountTransfer.encode(
            picked.sortedWith(compareBy({ it.providerId }, { it.uid })),
            nowMillis(),
        )
    }

    /**
     * 导入账号。
     *
     * [overwrite] 为 true 时同 (providerId, uid) 的已有账号被覆盖（凭证与昵称），否则跳过。
     * 未注册的 providerId 不落池，单独报出来——否则会存下一个永远选不了号的死账号。
     * [selection] 是 `providerId/uid` 集合，空集合表示导入文件里的全部账号。
     */
    fun importAccounts(
        json: String,
        overwrite: Boolean,
        selection: Set<String> = emptySet(),
    ): dev.aigw.core.pool.AccountImportResult {
        val envelope = dev.aigw.core.pool.AccountTransfer.decode(json)
        val picked = if (selection.isEmpty()) {
            envelope.accounts
        } else {
            envelope.accounts.filter { "${it.providerId}/${it.uid}" in selection }
        }
        val added = ArrayList<String>()
        val updated = ArrayList<String>()
        val skipped = ArrayList<String>()
        val unknown = ArrayList<String>()
        for (account in picked) {
            val key = "${account.providerId}/${account.uid}"
            if (registry.get(account.providerId) == null) {
                unknown.add(key)
                continue
            }
            val existing = pool.account(account.providerId, account.uid)
            when {
                existing == null -> {
                    pool.upsert(account)
                    added.add(key)
                }
                overwrite -> {
                    pool.upsert(account)
                    updated.add(key)
                }
                else -> skipped.add(key)
            }
        }
        if (added.isNotEmpty() || updated.isNotEmpty()) {
            log("账号导入：新增 ${added.size}、覆盖 ${updated.size}、跳过 ${skipped.size}")
        }
        return dev.aigw.core.pool.AccountImportResult(
            added = added,
            updated = updated,
            skipped = skipped,
            unknownProviders = unknown,
        )
    }

    /** 解析导出内容（只读、不落池），供导入前预览与勾选。 */
    fun parseAccountTransfer(json: String): List<ProviderAccount> =
        dev.aigw.core.pool.AccountTransfer.decode(json).accounts

    /**
     * 修正历史遗留的账号标识（uid 口径变过时自愈）。启动后调用一次，幂等。
     *
     * 逐账号问 provider 是否需要迁移（[Provider.migrateAccount]）：uid 变了就按新 key
     * 重新登记、删掉旧条目，凭证与账号状态（启用开关、额度）一并跟着走。
     * provider 未实现迁移时直接跳过。
     *
     * @return 实际迁移的账号数。
     */
    fun migrateAccounts(): Int {
        var moved = 0
        for (account in pool.accounts()) {
            val provider = registry.get(account.providerId) ?: continue
            val migrated = try {
                provider.migrateAccount(account)
            } catch (e: Exception) {
                logWarn("账号标识迁移失败（${account.providerId}/${account.uid}）：${e.message}")
                null
            } ?: continue
            if (migrated.uid == account.uid) continue
            if (pool.renameAccount(account.providerId, account.uid, migrated)) {
                log("账号标识已迁移：${account.providerId}/${account.uid} → ${migrated.uid}")
                moved++
            }
        }
        return moved
    }

    fun removeAccount(providerId: String, uid: String): Boolean {
        val removed = pool.remove(providerId, uid)
        if (removed) log("已删除账号：$providerId/$uid")
        // ★ 删了豆包工作账号就记一笔「别再自动同步回来」（否则下次启动同步会把它复活）
        if (removed && providerId == dev.aigw.core.provider.doubaowork.DoubaoWorkProvider.ID) {
            suppressDoubaoWork(uid)
        }
        return removed
    }

    /** 诊断：当前被记为「用户手动删掉、同步不复活」的豆包工作 uid 列表。 */
    internal fun dbgSuppressedDoubaoWork(): String = doubaoWorkSuppressed.joinToString(",")

    private fun suppressDoubaoWork(uid: String) {
        if (doubaoWorkSuppressed.add(uid)) {
            store.write(DOUBAO_SUPPRESSED_KEY, JsonArray().apply { doubaoWorkSuppressed.forEach { add(it) } }.toString())
        }
    }

    /**
     * 调整账号使用优先级：上移/下移一位。
     *
     * 排在前面的账号会被优先选中（同级才比余额），用于「先用某个号」的场景。
     */
    /** 该账号是否适用某个批量动作（用于选目标时提前排掉不适用的账号）。 */
    fun supportsAction(providerId: String, uid: String, action: String): Boolean {
        val provider = registry.get(providerId) ?: return false
        val account = pool.account(providerId, uid) ?: return false
        return runCatching { provider.supportsAction(account, action) }.getOrDefault(true)
    }

    fun moveAccountPriority(providerId: String, uid: String, up: Boolean): Boolean {
        val moved = pool.movePriority(providerId, uid, up)
        if (moved) log("账号顺序已调整：$providerId/$uid ${if (up) "上移" else "下移"}")
        return moved
    }

    fun setAccountEnabled(providerId: String, uid: String, enabled: Boolean) {
        pool.setEnabled(providerId, uid, enabled, reason = if (enabled) "" else "手动停用")
        log("${if (enabled) "启用" else "停用"}账号：$providerId/$uid")
    }

    /**
     * 对话成功后异步补刷一次该账号的额度。
     *
     * Trae 在流内回报余额（onBilling），其它供应商上游不回——对话扣了积分但池里
     * 还是上次手动刷新的旧值，看起来像「不消耗」。这里补一刷；同账号按时间窗节流。
     */
    fun refreshCreditsSoon(providerId: String, uid: String) {
        val key = "$providerId/$uid"
        val now = nowMillis()
        // 距上次不足最小间隔就直接跳过（连发对话时最多每 10s 补刷一次）。
        // 注意：判断必须用「读到的值」而不是当前值做 CAS 期望——
        // 原先的 replace(key, lastAutoCreditRefresh[key] ?: 0L, now) 期望值即当前值，
        // CAS 恒成功，节流形同虚设。
        val prev = lastAutoCreditRefresh[key]
        if (prev != null && now - prev < AUTO_CREDIT_REFRESH_MIN_INTERVAL_MS) return
        // 占坑式节流：同账号并发对话只放行一个，其余直接放弃（下一轮对话还会再试）。
        val acquired = if (prev == null) {
            lastAutoCreditRefresh.putIfAbsent(key, now) == null
        } else {
            lastAutoCreditRefresh.replace(key, prev, now)
        }
        if (acquired) creditRefresher.execute { runCatching { refreshCredits(providerId, uid) } }
    }

    fun refreshCredits(providerId: String, uid: String): CreditRefreshResult {
        val provider = registry.get(providerId)
            ?: return CreditRefreshResult(providerId, uid, "", 0, false, "未知供应商")
        val account = pool.account(providerId, uid)
            ?: return CreditRefreshResult(providerId, uid, "", 0, false, "账号不存在")
        val info: CreditInfo = try {
            // 额度刷新本身不保鲜：动作/对话成功后都会紧接着刷一次额度，这里再保鲜会让同一次动作多打一轮刷新端点，
            // 而「刷新额度」按钮所在的页面随后会走 creditPacks/pointsBills（它们会保鲜）。
            provider.creditInfo(account)
                ?: return CreditRefreshResult(providerId, uid, account.nickname, 0, false, "该供应商不支持额度刷新")
        } catch (e: Exception) {
            // 与「provider 自己报 known=false」保持一致：刷新失败不能把旧值继续当最新值展示
            logWarn("额度刷新异常（$providerId/${account.nickname.ifEmpty { uid }}）：${e.message}")
            val reason = e.message ?: "刷新额度失败"
            pool.updateCredits(providerId, uid, 0, false, reason)
            return CreditRefreshResult(providerId, uid, account.nickname, 0, false, reason)
        }
        pool.updateCredits(providerId, uid, info.balance, info.known, info.detail)
        if (info.known) {
            log("额度刷新 $providerId/${account.nickname.ifEmpty { uid }}：${info.balance}（${info.detail}）")
        } else {
            logWarn("额度刷新失败（$providerId/${account.nickname.ifEmpty { uid }}）：${info.detail}")
        }
        return CreditRefreshResult(
            providerId, uid, account.nickname, info.balance, info.known,
            if (info.known) "" else info.detail,
        )
    }

    /**
     * 刷新额度。
     *
     * [parallelism] 为并发度（默认 3）：逐个串行刷在多账号下慢得离谱，全部齐发又会同时打上游
     * 触发风控，3 是有界并发下的保守折中（见 [performActionAll]）。
     * [onProgress] 在每个账号刷完后于后台线程回调，供 UI 显示进度。
     */
    fun refreshAllCredits(
        providerId: String? = null,
        parallelism: Int = DEFAULT_BATCH_PARALLELISM,
        onProgress: ((BatchProgress) -> Unit)? = null,
    ): List<CreditRefreshResult> {
        val targets = pool.accounts(providerId).map { BatchTarget(it.providerId, it.uid) }
        return refreshCreditsBounded(targets, parallelism, onProgress)
    }

    /** 取某账号的额度包明细（会打上游，调用方自行控制频率）。 */
    fun creditPacks(providerId: String, uid: String): List<QuotaPack> {
        val provider = registry.get(providerId) ?: return emptyList()
        val account = pool.account(providerId, uid) ?: return emptyList()
        return try {
            provider.creditPacks(freshAccount(provider, account))
        } catch (e: Exception) {
            logWarn("拉取额度包失败（$providerId/$uid）：${e.message}")
            emptyList()
        }
    }

    /**
     * 取某账号的成长任务明细（会打上游，调用方自行控制频率）。
     *
     * 只读快照，供任务中心展示「哪些任务做了、哪些没做」；不支持任务中心的供应商返回 null。
     */
    fun taskList(providerId: String, uid: String): ProviderTaskListView? {
        val provider = registry.get(providerId) ?: return null
        val account = pool.account(providerId, uid) ?: return null
        return try {
            provider.taskList(freshAccount(provider, account))
        } catch (e: Exception) {
            logWarn("拉取任务列表失败（$providerId/$uid）：${e.message}")
            ProviderTaskListView(emptyList(), error = e.message ?: "拉取任务列表失败")
        }
    }

    /**
     * 取某账号的积分流水明细（会打上游，调用方自行控制频率）。
     *
     * 只读快照；不支持账本的供应商返回 null。
     */
    fun pointsBills(providerId: String, uid: String): PointsBillListView? {
        val provider = registry.get(providerId) ?: return null
        val account = pool.account(providerId, uid) ?: return null
        return try {
            provider.pointsBills(freshAccount(provider, account))
        } catch (e: Exception) {
            logWarn("拉取积分明细失败（$providerId/$uid）：${e.message}")
            PointsBillListView(emptyList(), error = e.message ?: "拉取积分明细失败")
        }
    }

    /** 执行供应商专属动作（签到、兑换码等）；成功后顺带刷新额度。 */
    fun performAction(
        providerId: String,
        uid: String,
        action: String,
        payload: JsonObject = JsonObject(),
    ): ProviderActionResult {
        val result = performActionRaw(providerId, uid, action, payload)
        // 单账号动作：成功后立刻刷一次该账号额度，用户点一下就能看到最新数字。
        // 批量路径不走这里（见 performActionAll），否则 N 个账号会多打 N 次额度接口。
        if (result.ok) refreshCredits(providerId, uid)
        // ★ 单账号签到成功也要写日锁。
        //
        //   之前只有 performActionAll（批量）末尾写，手动点单个账号不写。
        //   于是「手动点成一个，再点批量签到」时，批量不知道今天已经签过，
        //   会把整批重跑一遍 —— 小浣熊会被阿里云验证码再次拦住并报失败
        //   （同一 SceneId 短时间重复初始化会进冷却）。
        //
        //   ★ 但**只有该供应商只有一个账号时才敢写**：
        //     日锁的粒度是 providerId（整站），多账号供应商（如 Trae 两个号）
        //     成功一个就记「整站已签」，另一个号当天就再也不会重试。
        //     批量路径用「整批都成功」来判定，单账号路径没有这个信息，
        //     所以这里保守只处理单账号情形。
        if (result.ok && action == ACTION_CHECKIN) {
            val providerAction = runCatching { checkinActionOf(providerId) }.getOrNull()
            val accountCount = runCatching { accounts(providerId).size }.getOrDefault(0)
            if (providerAction == ACTION_CHECKIN && accountCount <= 1) {
                markProviderChecked(providerId)
            }
        }
        return result
    }

    /** 无参数动作的便捷重载（调用方不必依赖 JsonObject）。 */
    fun performAction(providerId: String, uid: String, action: String): ProviderActionResult =
        performAction(providerId, uid, action, JsonObject())

    /**
     * 批量执行同一动作（签到 / 任务等），**不**在动作成功后逐个补刷额度。
     *
     * 与逐个调用 [performAction] 的区别：
     * - 有界并发（默认并发 [DEFAULT_BATCH_PARALLELISM]=3）：多账号串行太慢，齐发又会被风控；
     * - 单账号失败不影响其它账号，结果逐条结构化返回（调用方才能「成功 N / 失败 M + 逐条原因」地展示）；
     * - **动作阶段不刷额度**：原先每个账号动作成功后立刻补刷，等于每个账号都要先排队等它刷完
     *   （串行的两倍耗时）；改成动作全部完成后统一刷一轮（见下方 [refreshCreditsBounded]），
     *   并把这一轮也并发起来。上游 creditInfo 天然是每账号一次，所以能省下的是重复时延与
     *   「已签到的账号不重复请求」——签到成功才补刷，失败账号不再白打一次上游。
     *
     * [targets] 会按 (providerId, uid) 去重，保证每个账号最多执行一次动作。
     * [onProgress] 在每个账号完成后于后台线程回调（已完成数 / 刚完成的账号），供 UI 显示进度；
     * 回调里不要直接碰 UI，调用方自行切线程。
     */
    /**
     * 豆包签到日锁：uid → 已成功的自然日键。
     *
     * 落盘（不放内存）：App 重启后仍然记得「今天签过了」，
     * 否则每次冷启动都会重新开页面白跑一轮。
     */
    private val doubaoCheckedDay: MutableMap<String, Int> by lazy {
        val m = java.util.concurrent.ConcurrentHashMap<String, Int>()
        runCatching { store.read("doubao/checkin/last_day") }.getOrNull()
            ?.let { raw ->
                com.google.gson.JsonParser.parseString(raw).asJsonObject.entrySet().forEach { e ->
                    runCatching { m[e.key] = e.value.asInt }.getOrNull()
                }
            }
        m
    }

    private fun saveDoubaoCheckedDay() {
        runCatching {
            val o = com.google.gson.JsonObject()
            doubaoCheckedDay.forEach { (k, v) -> o.addProperty(k, v) }
            store.write("doubao/checkin/last_day", o.toString())
        }
    }

    /**
     * 豆包签到（单账号）。从任务中心调用。
     *
     * @param force true = 忽略本地日锁，强制走一遍（「刷新额度」用）；
     *              false = 今天已成功签过就直接跳过，不再开页面白跑（签到按钮用）。
     */
    fun doubaoCheckin(uid: String, force: Boolean = false): dev.aigw.core.provider.WebViewClaimResult {
        val entry = doubaoAccounts.all().firstOrNull { it.uid == uid }
            ?: return dev.aigw.core.provider.WebViewClaimResult(false, "豆包账号不存在")

        // ★ 本地日锁：今天已经签成功过就跳过。
        //   上游确实会回「今日已签到」，但为了得出这个结论要开一次页面、
        //   加载 2~4 秒、跑一轮接口 —— 用户每天点一次签到，没必要每次都为
        //   一句「今天签过了」付一次页面启动成本。
        //   想强制校验真实状态时用 force=true（界面上的「刷新豆包额度」）。
        val today = dev.aigw.core.usage.AutoCheckinPrefs.dayKeyOf(nowMillis())
        if (!force && doubaoCheckedDay[uid] == today) {
            return dev.aigw.core.provider.WebViewClaimResult(
                true, "今日已签到", entry.points,
            )
        }

        val result = runCatching {
            webViewClaimImpl(DoubaoCheckin.ID, uid, entry.cookie)
        }.getOrElse { e ->
            dev.aigw.core.provider.WebViewClaimResult(
                false, "签到异常：" + (e.message ?: e.javaClass.simpleName),
            )
        }
        // 只有真的签到成功（claimed / already）才记日锁；失败不记，允许重试
        if (result.ok) { doubaoCheckedDay[uid] = today; saveDoubaoCheckedDay() }
        doubaoAccounts.updateResult(
            uid = uid,
            // points 表示「活动累计额度」：成功时用返回值；失败时保留旧值，
            // 否则一次网络抖动会把已经读到的额度清成 0。
            points = if (result.ok || result.points > 0) result.points else entry.points,
            // 同理：失败不要把「今日已签到」覆盖成「查询失败」——
            // 那会让用户以为今天没签上，而实际上早就签好了。
            message = if (result.ok) result.message
                // 已经签过（lastMessage 以「签到成功」或「今日已签到」开头）时，
                // 刷新失败不要把它擦掉 —— 否则界面上看起来像今天没签上。
                else if (entry.lastMessage.isNotEmpty() &&
                    (entry.lastMessage.startsWith("签到成功") || entry.lastMessage.startsWith("今日已签到"))
                ) entry.lastMessage
                else result.message,
            grantedAt = nowMillis(),
        )
        // 签到记录也落一条，和小浣熊等在同一个页面里可见
        runCatching {
            checkinLog.add(
                providerId = DoubaoCheckin.ID,
                account = entry.nickname.ifEmpty { uid },
                ok = result.ok,
                // 这里是「本次签到奖励」，不是累计额度；累计已写进 doubaoAccounts
                amount = 0,
                streak = 0,
                total = result.points,
                message = result.message,
                kind = if (result.ok) {
                    if (result.message.startsWith("签到成功")) "claimed" else "already"
                } else "failed",
            )
        }
        return result
    }

    /** 豆包还没有账号时，用 Cookie 登录态新增一条。 */
    fun doubaoUpsert(uid: String, nickname: String, cookie: String): Boolean {
        if (uid.isBlank() || !DoubaoCheckin.cookieUsable(cookie)) return false
        doubaoAccounts.upsert(
            dev.aigw.core.provider.doubao.DoubaoAccountStore.Entry(
                uid = uid,
                nickname = nickname,
                cookie = cookie,
            ),
        )
        // ★ 同一份 Cookie 就是对话反代（doubaowork）的登录态 → 自动同步进账号池，
        //   用户不需要为对话再粘一次 Cookie（2026-12-19 用户指出）。
        syncDoubaoWorkAccounts()
        return true
    }

    /**
     * 把**豆包签到账号**同步进 `doubaowork` 供应商的账号池。
     *
     * 豆包签到账号存在独立表 `doubao/checkin/accounts`（当年豆包不做反代）；
     * 现在 `doubaowork` 对话反代上线，两者用的是同一份登录 Cookie，
     * 不自动同步就会出现「明明已经登过豆包、却要我再贴一次 Cookie」。
     *
     * 规则：签到表里有、账号池里没有的 → 新增；已有的 → 只更新凭证（保留停用状态）。
     * 不反向删除（用户在池里删掉的账号不会被这里塞回来）。
     *
     * @return 实际新增的账号数。
     */
    fun syncDoubaoWorkAccounts(): Int {
        val provider = registry.get(dev.aigw.core.provider.doubaowork.DoubaoWorkProvider.ID)
            ?: return 0
        var added = 0
        for (entry in runCatching { doubaoAccounts.all() }.getOrDefault(emptyList())) {
            if (!DoubaoCheckin.cookieUsable(entry.cookie)) continue
            val cred = dev.aigw.core.provider.doubaowork.DoubaoWorkCredential.parse(entry.cookie)
                ?: continue
            val uid = cred.accountId.ifEmpty { "db_" + entry.uid }
            val secret = JsonObject().apply {
                addProperty("cookie", cred.cookie)
                if (cred.deviceId.isNotEmpty()) addProperty("deviceId", cred.deviceId)
                if (cred.webId.isNotEmpty()) addProperty("webId", cred.webId)
            }.toString()
            if (uid in doubaoWorkSuppressed) continue
            val existing = pool.account(provider.id, uid)
            if (existing != null) {
                // 只更新凭证，不动用户的启用/停用选择
                if (existing.secret != secret) {
                    pool.saveAccount(existing.copy(secret = secret))
                }
                continue
            }
            pool.upsert(
                ProviderAccount(
                    providerId = provider.id,
                    uid = uid,
                    nickname = entry.nickname.ifEmpty { "豆包 " + uid.takeLast(4) },
                    secret = secret,
                ),
            )
            added++
        }
        if (added > 0) {
            log("豆包工作账号已从签到账号自动同步：新增 $added 个")
            onAccountsChanged?.invoke()
        }
        return added
    }

    fun performActionAll(
        targets: List<BatchTarget>,
        action: String,
        payload: JsonObject = JsonObject(),
        parallelism: Int = DEFAULT_BATCH_PARALLELISM,
        onProgress: ((BatchProgress) -> Unit)? = null,
    ): List<BatchActionResult> {
        // 去重：同一账号最多执行一次动作，避免调用方传入重复目标时重复签到。
        val ordered = targets.distinctBy { it.providerId to it.uid }
        if (ordered.isEmpty()) return emptyList()

        val results = runBounded(ordered, parallelism, onDone = { done, index ->
            if (onProgress != null) {
                val target = ordered[index]
                val nickname = pool.account(target.providerId, target.uid)?.nickname ?: ""
                onProgress(BatchProgress(done, ordered.size, target.providerId, target.uid, nickname))
            }
        }) { target ->
            // 单个账号抛异常也不能拖垮整批：就地转成失败结果。
            val outcome = runCatching { performActionRaw(target.providerId, target.uid, action, payload) }
            val nickname = pool.account(target.providerId, target.uid)?.nickname ?: ""
            val result = outcome.fold(
                { BatchActionResult(target.providerId, target.uid, nickname, it.ok, it.message) },
                { BatchActionResult(target.providerId, target.uid, nickname, false, it.message ?: "操作失败") },
            )
            // ★ 所有供应商的签到动作统一落一条记录（手动批量 / 自动签到都走这里）
            if (action == ACTION_CHECKIN) {
                val raw = outcome.getOrNull()
                recordCheckin(target.providerId, target.uid, nickname, result.ok, raw, result.message)
            }
            result
        }

        // 批量结束后统一刷一次额度，替掉原先「每个账号动作成功后立刻补刷」的逐账号额外请求。
        // 只刷动作成功、余额可能已变的账号：失败的账号余额没动，再打一次上游只会徒增噪音与风控。
        val succeeded = results.filter { it.ok }.map { BatchTarget(it.providerId, it.uid) }
        if (succeeded.isNotEmpty()) refreshCreditsBounded(succeeded, parallelism)

        // ★ 签到日锁：按供应商整体判定，整批成功才记「本周期已签」。
        //   手动签到与自动签到共用这一个锁（都在本函数里写），
        //   否则用户手动点完之后自动签到仍认为没签过、再来一轮。
        //   scope 必须与 allCheckinTargetsDone 的读取口径一致（都是 providerId）。
        //
        //   ★ 只在「本次动作 == 该供应商的签到动作」时才写：
        //     Trae/WorkBuddy 同时有 CHECKIN 与 TASKS 两种能力，用户点「批量任务」
        //     跑的是 ACTION_TASKS；若那时也写日锁，当天真正的签到就会被误跳过。
        //   ★ 也要覆盖「只有 TASKS 能力」的供应商（Loomy）：它的签到就是 ACTION_TASKS，
        //     不写就会永远判未完成，调度器一直重试到当日上限。
        if (action == ACTION_CHECKIN || action == dev.aigw.core.provider.ACTION_TASKS) {
            runCatching {
                for ((providerId, group) in ordered.groupBy { it.providerId }) {
                    if (checkinActionOf(providerId) != action) continue
                    val allOk = group.all { t ->
                        results.any { it.providerId == t.providerId && it.uid == t.uid && it.ok }
                    }
                    if (allOk) markProviderChecked(providerId)
                }
            }
        }
        return results
    }

    /**
     * 追加一条签到记录。
     *
     * 统一在这里写，所有供应商、手动与自动签到都会经过 [performActionAll]，
     * 所以不必在每家 provider 里各写一遍。
     */
    private fun recordCheckin(
        providerId: String,
        uid: String,
        nickname: String,
        ok: Boolean,
        raw: ProviderActionResult?,
        fallbackMessage: String,
    ) {
        runCatching {
            val kind = when {
                raw?.kind?.isNotEmpty() == true -> raw.kind
                ok -> "claimed"
                else -> "failed"
            }
            checkinLog.add(
                providerId = providerId,
                account = uid,
                ok = ok,
                amount = raw?.amount ?: 0L,
                streak = raw?.streak ?: 0,
                total = raw?.total ?: 0L,
                message = raw?.message?.ifEmpty { fallbackMessage } ?: fallbackMessage,
                kind = kind,
            )
        }
    }

    /** 批量动作的底层执行：不做额度补刷，供 [performAction] 与 [performActionAll] 共用。 */
    private fun performActionRaw(
        providerId: String,
        uid: String,
        action: String,
        payload: JsonObject,
    ): ProviderActionResult {
        val provider = registry.get(providerId) ?: return ProviderActionResult.failure("未知供应商")
        val stored = pool.account(providerId, uid) ?: return ProviderActionResult.failure("账号不存在")
        val account = freshAccount(provider, stored)
        return provider.performAction(account, action, payload)
    }

    /**
     * 非对话路径（动作 / 模型目录）的凭证保鲜：临期则刷新并回存账号池，返回实际该用的账号。
     *
     * 与对话路径（[GatewayHttpServer] 自带换号重试语义）不同：这里保鲜失败**不能**中断操作，
     * 刷新返回 null 或抛异常都静默降级为原账号，让动作照原凭证执行——把「临期」当「可用」的
     * 代价远小于因保鲜失败直接拒绝用户操作。
     */
    private fun freshAccount(provider: Provider, account: ProviderAccount): ProviderAccount {
        return try {
            val refreshed = provider.refreshAccount(account, settings.refreshSkewSeconds)
            if (refreshed != null) {
                pool.saveAccount(refreshed)
                refreshed
            } else {
                account
            }
        } catch (_: Exception) {
            account
        }
    }

    /** 有界并发刷新一批账号的额度；结果顺序与 [targets] 一致（与串行版可比）。 */
    private fun refreshCreditsBounded(
        targets: List<BatchTarget>,
        parallelism: Int,
        onProgress: ((BatchProgress) -> Unit)? = null,
    ): List<CreditRefreshResult> = runBounded(
        targets,
        parallelism,
        onDone = { done, index ->
            if (onProgress != null) {
                val target = targets[index]
                val nickname = pool.account(target.providerId, target.uid)?.nickname ?: ""
                onProgress(BatchProgress(done, targets.size, target.providerId, target.uid, nickname))
            }
        },
    ) { target ->
        refreshCredits(target.providerId, target.uid)
    }

    /**
     * 有界并发跑一批任务，结果按 [targets] 下标存放（返回顺序与入参一致）。
     *
     * 不复用 [ioPool]：它是 0~8 线程 + SynchronousQueue + CallerRunsPolicy，
     * 队列满时会把任务丢回调用线程执行，并发度既保证不了、上限也不可控；
     * 这里每次批量调用新建一个固定大小线程池，跑完即销毁，天然把并发钉在 [parallelism] 以内。
     * 批量动作是低频操作，线程创建开销可忽略。
     */
    private fun <R> runBounded(
        targets: List<BatchTarget>,
        parallelism: Int,
        onDone: ((done: Int, index: Int) -> Unit)? = null,
        task: (BatchTarget) -> R,
    ): List<R> {
        if (targets.isEmpty()) return emptyList()
        val poolSize = parallelism.coerceIn(1, MAX_BATCH_PARALLELISM)
        val results = AtomicReferenceArray<R>(targets.size)
        val finished = AtomicInteger(0)
        val executor = ThreadPoolExecutor(
            poolSize, poolSize, 30L, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>(),
            { runnable -> Thread(runnable, "aigw-batch").apply { isDaemon = true } },
        )
        try {
            val futures = targets.mapIndexed { index, target ->
                executor.submit(Runnable {
                    try {
                        results.set(index, task(target))
                    } finally {
                        // 任务抛异常也要走完：否则进度少一拍、结果槽留 null，
                        // 下游拿到的 List<R> 会含 null（类型上不可见，运行时 NPE）。
                        onDone?.invoke(finished.incrementAndGet(), index)
                    }
                })
            }
            // 等全部完成；异常已被上面的 finally 消化（结果槽保持 null，下游需容忍）
            futures.forEach { runCatching { it.get() } }
        } finally {
            executor.shutdownNow()
        }
        return (0 until targets.size).map { index -> results.get(index) }
    }

    // ------------------------------------------------------------------ 登录

    /**
     * 打开系统浏览器完成登录，返回要打开的 URL。
     *
     * - **Trae**：临时监听 51120 接住 `/authorize` 回调；
     * - **LoopbackOAuth**：端口与路径由 provider 自己声明（上游对 redirect_uri 校验严格）；
     * - **WorkBuddy**：没有本地回调，返回授权页 URL 并附上轮询用的 state。
     *
     * 用系统浏览器而不是内置 WebView，是为了绕开设备 WebView 的渲染异常；
     * 登录期间会临时占用一个本地端口，收到回调或超时后自动释放。
     */
    fun beginBrowserLogin(providerId: String, region: String = ""): BrowserLoginTicket {
        stopCallbackServer()
        val provider = registry.get(providerId) ?: throw IllegalStateException("未知供应商：$providerId")
        // 区域优先用调用方显式传入的：供应商设置是异步写入的，登录页与之后的轮询必须用同一区域，
        // 否则会在 A 站点创建 state、却去 B 站点轮询
        val loginRegion = region.ifEmpty { providerSettings(providerId).option("region", "") }
        log("浏览器登录开始：provider=$providerId region=${loginRegion.ifEmpty { "-" }} " +
            "isWebLogin=${provider is WebLoginSupport}")
        return when {
            provider is WebLoginSupport && (providerId == TraeProvider.ID || providerId == RaccoonProvider.ID) -> {
                val (port, path) = if (providerId == RaccoonProvider.ID) {
                    RACCOON_CALLBACK_PORT to RACCOON_CALLBACK_PATH
                } else {
                    TRAE_CALLBACK_PORT to TRAE_CALLBACK_PATH
                }
                val callbackUrl = "http://127.0.0.1:$port$path"
                val ticket = provider.beginWebLogin(callbackUrl, loginRegion)
                startCallbackServer(port, path) { url ->
                    val outcome = completeWebLogin(providerId, url)
                    resultPage(outcome.ok, outcome.nickname.ifEmpty { outcome.uid }, outcome.error)
                }
                BrowserLoginTicket(ticket.loginUrl, "", loginRegion)
            }

            provider is LoopbackOAuthSupport -> {
                startCallbackServer(provider.callbackPort, provider.callbackPath) { url ->
                    val outcome = completeOAuth(providerId, url)
                    resultPage(outcome.ok, outcome.nickname.ifEmpty { outcome.uid }, outcome.error)
                }
                BrowserLoginTicket(provider.buildAuthUrl())
            }

            provider is DeviceCodeSupport -> {
                // 区域感知的登录端点（WorkBuddy：cn=copilot.tencent.com / global=workbuddy.ai）
                val ticket = provider.startDeviceAuth(loginRegion)
                BrowserLoginTicket(ticket.loginUrl, ticket.state, loginRegion)
            }

            else -> throw IllegalStateException("该供应商不支持浏览器登录")
        }
    }

    /**
     * 内置 WebView 登录：只返回要加载的 URL 与要拦截的回调前缀，**不监听本地端口**。
     *
     * 与 [beginBrowserLogin] 的差别就在这：浏览器方式需要真实监听端口，
     * 而内置 WebView 由 App 自己截下回调 URL，端口根本不需要存在。
     */
    fun inAppLoginTarget(providerId: String, region: String = ""): InAppLoginTarget {
        val provider = registry.get(providerId) ?: throw IllegalStateException("未知供应商：$providerId")
        val loginRegion = region.ifEmpty { providerSettings(providerId).option("region", "") }

        // ★ 先判设备授权型，再判 WebLoginSupport：
        //   WorkBuddy / Qoder 只有 DeviceCodeSupport，没有 WebLoginSupport，
        //   顺序反了会被前面的检查直接挡掉（现象：「该供应商不支持网页登录」）。
        if (provider is DeviceCodeSupport &&
            providerId !in setOf(RaccoonProvider.ID, TraeProvider.ID)
        ) {
            val ticket = provider.startDeviceAuth(loginRegion)
            log("应用内登录开始（设备授权）：provider=$providerId")
            return InAppLoginTarget(
                loginUrl = ticket.loginUrl,
                callbackUrl = NO_LOCAL_CALLBACK,
                providerId = providerId,
                region = loginRegion,
                pollState = ticket.state,
            )
        }

        if (provider !is WebLoginSupport) {
            throw IllegalStateException("该供应商不支持网页登录")
        }
        // Qoder 走**设备授权轮询**（不是 scheme 回调）：
        // scheme 回调只回一枚临时 access token，没有 refresh_token，
        // 几个小时后就 401 TOKEN_EXPIRE 且无法刷新——国际版额度/签到一直失败就是这个原因。
        // 轮询路径能同时拿到 access + refresh，凭证可长期自续。
        // 微信/QQ OAuth 型（Marvis）：回调地址就是上游自己的 `marvis_oauth` 地址，
        // WebView 按该前缀拦截拿 code，不需要本地回环端口。
        if (providerId == MarvisConstants.ID) {
            val ticket = provider.beginWebLogin("", loginRegion)
            log("应用内登录开始（OAuth 回调型）：provider=$providerId")
            return InAppLoginTarget(
                loginUrl = ticket.loginUrl,
                callbackUrl = ticket.callbackUrl,
                providerId = providerId,
                region = loginRegion,
            )
        }
        val (port, path) = when (providerId) {
            RaccoonProvider.ID -> RACCOON_CALLBACK_PORT to RACCOON_CALLBACK_PATH
            TraeProvider.ID -> TRAE_CALLBACK_PORT to TRAE_CALLBACK_PATH
            else -> throw IllegalStateException("该供应商暂不支持应用内登录")
        }
        val callbackUrl = "http://127.0.0.1:$port$path"
        val ticket = provider.beginWebLogin(callbackUrl, loginRegion)
        log("应用内登录开始：provider=$providerId")
        return InAppLoginTarget(ticket.loginUrl, callbackUrl, providerId, loginRegion)
    }

    /** 内置 WebView 截到回调后，用它换 token 并入库。 */
    fun completeInAppLogin(target: InAppLoginTarget, callbackUrl: String): LoginOutcome {
        val outcome = completeWebLogin(target.providerId, callbackUrl)
        log("应用内登录结果：provider=${target.providerId} ok=${outcome.ok} ${outcome.error}")
        return outcome
    }

    /** 应用内登录窗口的标题（按供应商给名字，避免所有上游都显示「登录」）。 */
    fun inAppLoginTitle(providerId: String): String = when (providerId) {
        RaccoonProvider.ID -> "小浣熊登录"
        TraeProvider.ID -> "Trae 登录"
        CodeBuddyProvider.ID -> "WorkBuddy 登录"
        MarvisConstants.ID -> "Marvis 登录"
        else -> "登录"
    }

    private fun startCallbackServer(port: Int, path: String, handler: (String) -> String) {
        val server = try {
            LoopbackCallbackServer(port, path) { url ->
                log("收到登录回调：${url.take(120)}")
                val html = handler(url)
                // 先让响应写完再关端口，否则浏览器会看到连接被重置
                stopCallbackServerSoon()
                html
            }.also { it.startServer() }
        } catch (e: Exception) {
            // 这条路径失败时必须留痕：调用方把异常转成界面提示就丢了，
            // 排查「点了登录没反应」时完全没有线索。
            logWarn("无法监听本地回调端口 $port：${e.javaClass.simpleName} ${e.message}")
            throw IllegalStateException("无法监听本地回调端口 $port：${e.message}")
        }
        callbackServer = server
        log("已监听本地回调 http://127.0.0.1:$port$path")
        Thread {
            runCatching { Thread.sleep(CALLBACK_TIMEOUT_MS) }
            if (callbackServer === server) {
                callbackServer = null
                runCatching { server.stop() }
                log("浏览器登录超时，已释放回调端口 $port")
            }
        }.start()
    }

    private fun stopCallbackServerSoon() {
        val server = callbackServer ?: return
        callbackServer = null
        Thread {
            runCatching { Thread.sleep(1_500) }
            runCatching { server.stop() }
        }.start()
    }

    /** 释放登录回调端口（登录完成或用户取消时调用）。 */
    fun stopCallbackServer() {
        val server = callbackServer ?: return
        callbackServer = null
        runCatching { server.stop() }
    }

    fun beginWebLogin(providerId: String, callbackUrl: String, region: String = ""): WebLoginTicket {
        val support = registry.get(providerId) as? WebLoginSupport
            ?: throw IllegalStateException("该供应商不支持网页登录")
        return support.beginWebLogin(callbackUrl, region)
    }

    fun completeWebLogin(providerId: String, callbackUrl: String): LoginOutcome {
        val support = registry.get(providerId) as? WebLoginSupport
            ?: return LoginOutcome(LoginState.FAILED, error = "该供应商不支持网页登录")
        return try {
            val account = support.completeWebLogin(callbackUrl)
            adopt(providerId, account, "登录")
        } catch (e: Exception) {
            logWarn("登录失败（$providerId）：${e.message}")
            LoginOutcome(LoginState.FAILED, error = e.message ?: "登录失败")
        }
    }

    /** [ccode] 为国家码（不带 `+`）；非大陆号码必须传对，否则上游短信通道会拒发。 */
    fun sendSmsCode(providerId: String, phone: String, ccode: String = SmsLoginSupport.DEFAULT_CCODE): String {
        val support = registry.get(providerId) as? SmsLoginSupport
            ?: throw IllegalStateException("该供应商不支持短信登录")
        return support.sendSmsCode(phone, ccode)
    }

    fun completeSmsLogin(
        providerId: String,
        phone: String,
        code: String,
        msgid: String,
        ccode: String = SmsLoginSupport.DEFAULT_CCODE,
    ): LoginOutcome {
        val support = registry.get(providerId) as? SmsLoginSupport
            ?: return LoginOutcome(LoginState.FAILED, error = "该供应商不支持短信登录")
        return try {
            adopt(providerId, support.loginBySmsCode(phone, code, msgid, ccode), "登录")
        } catch (e: Exception) {
            logWarn("登录失败（$providerId）：${e.message}")
            LoginOutcome(LoginState.FAILED, error = e.message ?: "登录失败")
        }
    }

    fun startDeviceAuth(providerId: String, region: String = ""): DeviceAuthTicket {
        val support = registry.get(providerId) as? DeviceCodeSupport
            ?: throw IllegalStateException("该供应商不支持设备授权登录")
        return support.startDeviceAuth(region)
    }

    fun pollDeviceAuth(providerId: String, state: String, region: String = ""): DeviceAuthPoll {
        val support = registry.get(providerId) as? DeviceCodeSupport
            ?: return DeviceAuthPoll.Failed("该供应商不支持设备授权登录")
        // ★ 兜底：轮询在 UI 的定时回调里跑，任何 provider 的解析异常都会直接
        //   崩掉整个 App（实测 Qoder 的 RFC3339 过期时间就崩过一次）。
        //   这里统一转成 Failed，让「登录失败」是一次可重试的错误，而不是闪退。
        val poll = try {
            support.pollDeviceAuth(state, region)
        } catch (t: Throwable) {
            if (t is InterruptedException) throw t
            logWarn("设备授权轮询异常（$providerId）：${t.javaClass.simpleName}: ${t.message}")
            DeviceAuthPoll.Failed("轮询异常：${t.message ?: t.javaClass.simpleName}")
        }
        if (poll is DeviceAuthPoll.Success) {
            adopt(providerId, poll.account, "登录")
        } else if (poll is DeviceAuthPoll.Failed) {
            // 授权页那边成功了、这里却失败时，先看这条日志确认轮询打的是不是同一个区域
            logWarn("设备授权轮询失败（$providerId，region=${region.ifEmpty { "默认" }}）：${poll.error}")
        }
        return poll
    }

    fun buildOAuthUrl(providerId: String): String {
        val support = registry.get(providerId) as? LoopbackOAuthSupport
            ?: throw IllegalStateException("该供应商不支持 OAuth 登录")
        return support.buildAuthUrl()
    }

    fun completeOAuth(providerId: String, callbackUrl: String): LoginOutcome {
        val support = registry.get(providerId) as? LoopbackOAuthSupport
            ?: return LoginOutcome(LoginState.FAILED, error = "该供应商不支持 OAuth 登录")
        val code = dev.aigw.core.provider.queryParam(callbackUrl, "code")
            ?: return LoginOutcome(LoginState.FAILED, error = "回调里没有 code 参数")
        return try {
            adopt(providerId, support.exchangeCode(code), "登录")
        } catch (e: Exception) {
            logWarn("OAuth 登录失败（$providerId）：${e.message}")
            LoginOutcome(LoginState.FAILED, error = e.message ?: "登录失败")
        }
    }

    /** 粘贴 JSON 凭证导入（各供应商自行解析）。 */
    fun importAccountJson(providerId: String, raw: String): LoginOutcome {
        val provider = registry.get(providerId)
            ?: return LoginOutcome(LoginState.FAILED, error = "未知供应商")
        return try {
            val account = provider.importCredentials(raw)
                ?: return LoginOutcome(LoginState.FAILED, error = "该供应商不支持粘贴导入")
            adopt(providerId, account, "导入")
        } catch (e: Exception) {
            logWarn("导入失败（$providerId）：${e.message}")
            LoginOutcome(LoginState.FAILED, error = e.message ?: "导入失败")
        }
    }

    /** 直接把账号写入账号池（自定义供应商手动添加 key 时用）。 */
    fun addAccount(providerId: String, uid: String, nickname: String, secret: String): LoginOutcome {
        if (registry.get(providerId) == null) return LoginOutcome(LoginState.FAILED, error = "未知供应商")
        return adopt(providerId, ProviderAccount(providerId, uid, nickname, secret), "添加")
    }

    private fun adopt(providerId: String, account: ProviderAccount, verb: String): LoginOutcome {
        pool.upsert(account)
        refreshCredits(providerId, account.uid)
        log("$verb 成功：${account.nickname.ifEmpty { account.uid }}（$providerId）")
        onAccountsChanged?.invoke()
        claimDesktopLoginRewardSoon(providerId, account.uid)
        return LoginOutcome(LoginState.SUCCESS, account.uid, account.nickname)
    }

    /**
     * 账号加入后自动领取小浣熊的「桌面端登录奖励」。
     *
     * 该积分不是「点一下加积分」的签到，而是服务端对官方桌面客户端登录发放的奖励；
     * 因此领取请求必须带桌面客户端标识（见 RaccoonProvider 的 desktopHeaders），
     * 不主动触发就只能等用户自己去任务中心点。异步执行：失败只记日志，不影响登录结果。
     */
    private fun claimDesktopLoginRewardSoon(providerId: String, uid: String) {
        if (providerId != dev.aigw.core.provider.raccoon.RaccoonProvider.ID) return
        ioExecutor().execute {
            val nickname = pool.account(providerId, uid)?.nickname ?: uid
            runCatching { performAction(providerId, uid, ACTION_CHECKIN) }
                .onSuccess { result ->
                    if (result.ok) {
                        log("已自动领取桌面端登录奖励（$nickname）：${result.message}")
                    } else {
                        logWarn("桌面端登录奖励自动领取未成功（$nickname）：${result.message}")
                    }
                }
                .onFailure { logWarn("桌面端登录奖励自动领取异常（$nickname）：${it.message}") }
        }
    }

    // ------------------------------------------------------------------ 模型

    /**
     * 流式拉取全部启用供应商的模型目录：每个供应商一就绪立即回调 [onChunk]，
     * 不等最慢的供应商（整体耗时从「最慢者」降到「最快者」即可见）。
     *
     * 回调在 ioPool 后台线程发出（多个供应商并发、顺序不保证），回调里不要碰 UI，
     * 调用方自行保证线程安全。返回值在全部完成后给出聚合目录与每个失败供应商的原因。
     *
     * [models] 等价于本函数丢弃回调、只取最终聚合的阻塞版本。
     *
     * [forceRefresh] 为 true 时先丢弃各供应商的模型目录缓存（部分供应商带 TTL 缓存，
     * 否则刷新按钮会命中缓存、远端已下架的模型仍滞留），保证本次真正重打上游。
     */
    fun modelsStreaming(forceRefresh: Boolean = false, onChunk: (ProviderModelsChunk) -> Unit): ModelsCatalog {
        // 对话被关掉的供应商（如豆包工作默认关闭对话反代）不出模型：
        // 模型列表里出现它、选了又调不通，比干脆不列更糟。
        val enabledProviders = registry.all().filter {
            providerSettings(it.id).enabled && it.chatEnabled()
        }
        if (enabledProviders.isEmpty()) return ModelsCatalog(emptyList())

        // 刷新按钮要求忽略 TTL 缓存：在提交拉取任务前失效，保证任务里拿到的是新鲜上游结果
        if (forceRefresh) enabledProviders.forEach { it.invalidateModelCache() }

        val futures = enabledProviders.map { provider ->
            provider.id to ioPool.submit<ProviderModelsChunk> {
                val chunk = fetchProviderModels(provider)
                onChunk(chunk)
                chunk
            }
        }

        val aggregated = ArrayList<RoutedModel>()
        val failures = LinkedHashMap<String, String>()
        for ((providerId, future) in futures) {
            val chunk = try {
                // 各 Provider 的 READ_TIMEOUT 长达 300s，/v1/models 阻塞版不能无限等，
                // 超时后取消该任务并按该供应商拉取失败处理。
                future.get(MODELS_FETCH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } catch (e: java.util.concurrent.TimeoutException) {
                future.cancel(true)
                logWarn("拉取模型目录超时（$providerId，${MODELS_FETCH_TIMEOUT_SECONDS}s）")
                failures[providerId] = "拉取模型目录超时"
                continue
            } catch (_: Exception) {
                continue
            }
            aggregated.addAll(chunk.models)
            chunk.error?.let { failures[chunk.providerId] = it }
        }
        return ModelsCatalog(aggregated, failures)
    }

    /** 阻塞聚合版：HTTP `/v1/models`、CLI 等需要一次性完整列表的场景使用。 */
    fun models(): List<RoutedModel> = cachedModels()

    /**
     * [models] 的带 TTL 缓存版本。
     *
     * 每次 `/v1/models` 都真打一遍所有上游目录（每家有各自的读超时，实测设备上单次可达 20s+），
     * 而客户端（各种 Web UI / SDK）往往只请求一次、后面反复复用 —— 每次都全量重拉纯属浪费。
     * 5 分钟内复用同一份结果；模型页的「刷新」按钮走 [modelsStreaming] 的 forceRefresh，
     * 不受此缓存影响。
     */
    private fun cachedModels(): List<RoutedModel> {
        val now = nowMillis()
        val cached = modelsCache
        if (cached != null && now - cached.atMillis < MODELS_CACHE_TTL_MS) return cached.models
        val fresh = modelsStreaming { }.models
        modelsCache = ModelsCache(fresh, now)
        return fresh
    }

    /** 丢弃模型目录缓存（供应商配置/账号变更后调用）。 */
    fun invalidateModelsCache() {
        modelsCache = null
    }

    private class ModelsCache(val models: List<RoutedModel>, val atMillis: Long)

    @Volatile
    private var modelsCache: ModelsCache? = null

    /**
     * 拉取单个供应商的模型目录（id 带 `provider/` 前缀；区域型供应商按区域拆成多组）。
     *
     * 区域型供应商（见 [dev.aigw.core.provider.RegionAwareSupport]）必须**按区域各拉一次**：
     * 国内与国际是两套不同的上游站点、两份不同的模型清单，只用一个账号拉一次再复制给所有区域
     * 会把国内清单冒充成「国际版模型」。该区域没有可用账号时不为它生成任何条目——没有账号支撑的分组
     * 点进去必然调用失败，列出来只会误导用户。
     */
    private fun fetchProviderModels(provider: Provider): ProviderModelsChunk {
        val chunk = try {
            val regionAware = provider as? dev.aigw.core.provider.RegionAwareSupport
            val base = if (regionAware != null) {
                fetchRegionalModels(provider, regionAware)
            } else {
                fetchWholeProviderModels(provider)
            }
            // 频道分组（ChannelGroupSupport）：同一批账号、不同通路（如灵犀的「网页版」0 智点）
            val grouped = provider as? dev.aigw.core.provider.ChannelGroupSupport
            if (grouped == null) {
                pruneAutoModels(base)
            } else {
                pruneAutoModels(appendChannelModels(provider, grouped, base))
            }
        } catch (e: Exception) {
            logWarn("拉取模型目录失败（${provider.id}）：${e.message}")
            return ProviderModelsChunk(provider.id, emptyList(), e.message ?: "拉取失败")
        }
        return chunk
    }

    /**
     * 剔除「自动选模型」这类官方场景条目。
     *
     * `auto` / `Auto` / `default-model` 是官方客户端的**场景选项**——由服务端按账号
     * 权益和任务类型挑一个模型。第三方反代拿不到那套上下文，选了只会落到默认模型，
     * 让用户误以为能切。列表里直接不展示。
     */
    private fun pruneAutoModels(chunk: ProviderModelsChunk): ProviderModelsChunk {
        val kept = chunk.models.filterNot { AUTO_MODEL_IDS.contains(it.model.id.trim().lowercase()) }
        return if (kept.size == chunk.models.size) chunk else chunk.copy(models = kept)
    }

    /**
     * 区域型供应商的目录拉取：每个区域各用本区域账号拉一次，**并行**执行。
     *
     * 串行会把两个区域的耗时相加，容易顶穿 [MODELS_FETCH_TIMEOUT_SECONDS] 的聚合超时
     * （目录响应带内嵌图标、可能上百 KB，慢的时候单区域就要十几秒）。
     * 某区域没有可用账号就不为该区域生成分组。
     */
    private fun fetchRegionalModels(
        provider: Provider,
        regionAware: dev.aigw.core.provider.RegionAwareSupport,
    ): ProviderModelsChunk {
        val views = ConcurrentHashMap<String, ProviderModelCatalogView>()
        val failures = ConcurrentHashMap<String, String>()
        val started = ArrayList<String>()
        val jobs = ArrayList<Thread>()

        for (region in regionAware.regions()) {
            val picked = pickAccount(provider.id, region = region) ?: continue
            started.add(region)
            jobs.add(
                Thread {
                    val startedAt = now()
                    try {
                        views[region] = fetchCatalog(provider, picked)
                    } catch (e: Exception) {
                        val message = e.message ?: "拉取失败"
                        failures[region] = message
                        logWarn("拉取模型目录失败（${provider.id}/$region，${now() - startedAt}ms）：$message")
                    }
                }.apply {
                    isDaemon = true
                    start()
                },
            )
        }

        // 各区域的 HTTP 请求自带读超时；这里再兜一层，避免个别实现把整轮拖过网关侧的聚合超时
        val deadline = now() + REGIONAL_FETCH_WAIT_MS
        for (job in jobs) {
            val remain = deadline - now()
            if (remain > 0) job.join(remain)
        }

        val models = ArrayList<RoutedModel>()
        var firstError: String? = null
        var anyFallback = false
        for (region in started) {
            val view = views[region]
            if (view == null) {
                firstError = firstError ?: failures[region] ?: "拉取超时"
                continue
            }
            // 区域后缀统一成「国内 / 国外」：各家 regions() 的值不统一
            // （qoder 是 cn/intl，trae/agnes/codebuddy 是 cn/global），
            // 直接拼原值会出现 "Qoder（intl）" 这种和别家不一致的文案。
            val label = when (region.lowercase()) {
                "cn", "china" -> "国内"
                else -> "国际"
            }
            if (view.fromFallback) anyFallback = true
            for (model in view.models) {
                if (settings.onlyUsableModels && provider.isInternalModel(model.id)) continue
                models.add(
                    RoutedModel(
                        provider.id,
                        "${provider.displayName}（$label）",
                        model,
                        routePrefix = "${provider.id}-$region",
                        region = region,
                        cached = view.fromFallback,
                    ),
                )
            }
            if (view.error.isNotEmpty()) firstError = firstError ?: view.error
        }
        // 供应商自报错误只在拿不到任何模型、或这轮是回退的旧清单时才算失败；没有内置快照兜底后，
        // 无账号/拉取失败是否报红由各家 listModels 的 error 决定
        return ProviderModelsChunk(provider.id, models, if (models.isEmpty() || anyFallback) firstError else null)
    }

    /**
     * 频道分组的模型条目（见 [dev.aigw.core.provider.ChannelGroupSupport]）。
     *
     * 分组条目与默认分组**共用同一个账号池**，只是对外前缀不同（`lingxi-web/...`），
     * 客户端拿这个前缀调用时网关把频道 id 传回 provider。
     * 该 provider 没有可用账号时不分组（同区域型的约定：没账号支撑的分组只会误导用户）。
     */
    private fun appendChannelModels(
        provider: Provider,
        grouped: dev.aigw.core.provider.ChannelGroupSupport,
        base: ProviderModelsChunk,
    ): ProviderModelsChunk {
        val picked = pool.pick(provider.id) ?: return base
        val extra = ArrayList<RoutedModel>()
        for ((channel, label) in grouped.channelGroups()) {
            val view = try {
                grouped.listChannelModels(picked, channel)
            } catch (e: Exception) {
                logWarn("拉取模型目录失败（${provider.id}/$channel）：${e.message}")
                continue
            }
            for (model in view.models) {
                if (settings.onlyUsableModels && provider.isInternalModel(model.id)) continue
                extra.add(
                    RoutedModel(
                        provider.id,
                        "${provider.displayName}（$label）",
                        model,
                        routePrefix = "${provider.id}-$channel",
                        region = null,
                        channel = channel,
                        cached = view.fromFallback,
                    ),
                )
            }
        }
        return if (extra.isEmpty()) base else base.copy(models = base.models + extra)
    }

    /** 无区域概念的供应商：用池里挑出的那一个账号拉一份目录。 */
    private fun fetchWholeProviderModels(provider: Provider): ProviderModelsChunk {
        val view = fetchCatalog(provider, pool.pick(provider.id))
        val models = view.models
            .filterNot { settings.onlyUsableModels && provider.isInternalModel(it.id) }
            .map { RoutedModel(provider.id, provider.displayName, it, cached = view.fromFallback) }
        return ProviderModelsChunk(
            provider.id,
            models,
            if (models.isEmpty() || view.fromFallback) view.error.ifEmpty { null } else null,
        )
    }

    /** 用给定账号拉一份模型目录；凭证临期或已过期时先做一次安全的 refreshAccount 保鲜。 */
    private fun fetchCatalog(provider: Provider, picked: ProviderAccount?): ProviderModelCatalogView {
        val account = picked?.let { freshAccount(provider, it) }
        return provider.listModels(account)
    }

    /**
     * 把客户端传来的模型名解析成「哪个供应商 + 哪个模型」。
     *
     * 智能路由逻辑：
     * 1. `provider/model` 形式支持大小写不敏感与别名前缀映射（如 google/gemini-... -> antigravity/gemini-...）；
     * 2. 无前缀时，按模型名特征智能识别供应商（如 gemini/claude -> antigravity，doubao/seed -> trae）；
     * 3. 若只配置了一个供应商的账号，自动由该供应商接管所有请求；
     * 4. 其它情况落到有账号的供应商或 `defaultProvider`。
     */
    fun resolveRoute(requested: String): Route? {
        var model = requested.trim()
        if (model.isEmpty()) return null

        // 剥离可能存在的 "models/" 前缀（Google/Gemini 客户端与 SDK 的常见标准命名）
        if (model.startsWith("models/", ignoreCase = true)) {
            model = model.substring(7).trim()
        }

        val slash = model.indexOf('/')
        if (slash > 0) {
            val rawPrefix = model.substring(0, slash).trim()
            val subModel = model.substring(slash + 1).trim()
            val normalized = normalizeProviderPrefix(rawPrefix)
            // 对话被关掉的供应商（如豆包工作默认关闭对话反代）不走路由：
            // 返回 null，由调用方给出明确提示，而不是把模型名改送到别家。
            if (normalized != null && registry.get(normalized)?.chatEnabled() == false) return null
            if (normalized != null && registry.get(normalized) != null) {
                // 区域型前缀（如 codebuddy-cn/glm-5.2）：路由到该供应商并把区域约束带上，
                // 选号只在该区域的账号中进行
                val region = regionPrefixOf(rawPrefix.lowercase(), normalized)
                val channel = channelPrefixOf(rawPrefix.lowercase(), normalized)
                return Route(normalized, subModel, region, channel)
            }
        }

        // 无前缀或前缀未识别：按模型名特征推导
        val inferred = inferProviderByModel(model)
        if (inferred != null && registry.get(inferred) != null) {
            // 推导出的是「对话被关掉」的供应商（如豆包工作默认关闭对话反代）：
            // 直接返回 null（调用方会给出「对话反代已关闭」的明确提示），
            // 不要把该模型名改送到别家去。
            if (!registry.get(inferred)!!.chatEnabled()) return null
            if (isDispatchable(inferred)) {
                return Route(inferred, model)
            }
        }

        // 检查当前所有已启用且配置了可用账号的供应商
        val activeProviders = registry.all()
            .map { it.id }
            .filter { isDispatchable(it) }

        // 如果用户只配置了一个供应商的账号，所有请求由该供应商接管
        if (activeProviders.size == 1) {
            return Route(activeProviders.first(), model)
        }

        // 若推导出了供应商，即使暂未检测到账号也按推导走（报错时能清晰报出该供应商）
        if (inferred != null && registry.get(inferred) != null) {
            return Route(inferred, model)
        }

        // 最终兜底：优先选第一个有账号的供应商，再看 defaultProvider
        val fallback = activeProviders.firstOrNull()
            ?: settings.defaultProvider.takeIf { registry.get(it) != null && isDispatchable(it) }
            ?: settings.defaultProvider.takeIf { registry.get(it) != null }
            ?: registry.all().firstOrNull()?.id
            ?: return null

        return Route(fallback, model)
    }

    /** 该供应商是否「可调度」：已启用且池里有账号。 */
    private fun isDispatchable(providerId: String): Boolean {
        if (!providerSettings(providerId).enabled) return false
        // 对话被关掉的供应商不参与路由（签到/额度不受影响，仍照常调度）
        if (registry.get(providerId)?.chatEnabled() == false) return false
        return pool.size(providerId) > 0
    }

    /**
     * 把路由前缀解析成区域约束。
     *
     * 两种形式都认：
     * - `codebuddy-cn` / `codebuddy-global`（模型页展示的区域后缀前缀）；
     * - `workbuddy-cn` / `workbuddy-global`。
     * 非区域型前缀（如 `trae`、`google`）返回 null。
     */
    /**
     * 把路由前缀解析成频道分组（见 [dev.aigw.core.provider.ChannelGroupSupport]）。
     *
     * 形如 `lingxi-web` → channel="web"。非分组型供应商返回 null。
     */
    private fun channelPrefixOf(rawPrefixLower: String, providerId: String): String? {
        val provider = registry.get(providerId) as? dev.aigw.core.provider.ChannelGroupSupport ?: return null
        for ((channel, _) in provider.channelGroups()) {
            if (rawPrefixLower == "${providerId.lowercase()}-${channel.lowercase()}") return channel
        }
        return null
    }

    private fun regionPrefixOf(rawPrefixLower: String, providerId: String): String? {
        val provider = registry.get(providerId) as? dev.aigw.core.provider.RegionAwareSupport ?: return null
        for (region in provider.regions()) {
            if (rawPrefixLower == "${providerId.lowercase()}-$region" ||
                rawPrefixLower == "workbuddy-$region" ||
                rawPrefixLower == "codebuddy-$region"
            ) {
                return region
            }
        }
        return null
    }

    /**
     * 在指定供应商中选号；[region] 非空时只选属于该区域且处于可用状态的账号中余额最高者。
     */
    /**
     * @param ignoreInFlight true = 不看在途数（允许选中已满载的号）。
     *   用在「所有号都在途、选号拿不到号」的兜底：此时**不该直接 503**，
     *   应让 [concurrencyGate] 的排队机制去等（queueTimeoutMs 内等一个许可），
     *   否则并发数 > 账号数 × 单账号并发时，多出来的请求立刻 503「没有可用账号」。
     */
    fun pickAccount(
        providerId: String,
        exclude: Set<String> = emptySet(),
        region: String? = null,
        ignoreInFlight: Boolean = false,
        /** 会话粘性：优先继续用这个 uid；它不可用时才退回常规选号。 */
        preferUid: String? = null,
    ): ProviderAccount? {
        // 传在途数：选号时就把已满载的账号排除掉。否则会出现「选了个满载号 → 取许可失败 → 换号重试」
        // 的空转，多账号场景下表现为本该并行却在串行。
        val cfg = failoverSettings.concurrency
        val inFlight: (String) -> Int = { uid -> concurrencyGate.inFlightOf("$providerId/$uid") }
        val maxPer = if (ignoreInFlight) Int.MAX_VALUE else cfg.maxPerAccount
        // 账号级风控（Marvis 4100404，一码一号）：暂停中的号跳过，让别的号顶上（不连坐）
        val cooled: (String) -> Boolean = { uid ->
            accountCooldown.isCooling(providerId, uid) || riskPause.isPaused("$providerId/$uid")
        }
        // ★ 会话粘性：上次成功的号还健康、没被排除、没在冷却、在途没满 → 继续用它。
        //   注释见 [stickyAccounts]。
        if (preferUid != null && preferUid !in exclude) {
            val acct = pool.accounts(providerId).firstOrNull { it.uid == preferUid }
            if (acct != null && !cooled(acct.uid) && inFlight(acct.uid) < maxPer) {
                val status = pool.status(providerId, acct.uid)
                val regionAware = registry.get(providerId) as? dev.aigw.core.provider.RegionAwareSupport
                // regionAware 为 null（该供应商不按区域分号）时不该卡 region 约束
                val regionOk = region == null || regionAware == null || regionAware.regionOf(acct) == region
                if ((status == null || status.usable) && regionOk) return acct
            }
        }
        if (ignoreInFlight) {
            // 兜底选号：在可用/未冷却/未排除的号里挑**在途最少**的那个（并列再按积分/优先级），
            // 让闸门的排队把请求串到同一个号上，而不是在这里直接返回 null 造成假 503。
            val statusByUid = pool.statuses(providerId).associateBy { it.uid }
            val regionAware2 = if (region == null) null
                else registry.get(providerId) as? dev.aigw.core.provider.RegionAwareSupport
            return pool.accounts(providerId)
                .filter { account -> account.uid !in exclude }
                .filter { account -> !cooled(account.uid) }
                .filter { account -> statusByUid[account.uid]?.usable == true }
                .filter { account -> regionAware2 == null || regionAware2.regionOf(account) == region }
                .sortedWith(
                    compareBy<dev.aigw.core.provider.ProviderAccount> { inFlight(it.uid) }
                        .thenByDescending { statusByUid[it.uid]?.credits ?: 0L },
                )
                .firstOrNull()
        }
        if (region == null) {
            // 冷却/暂停中的号直接并进 exclude（全部不可用时 pick 自然返回 null）
            val cooling = pool.accounts(providerId).filter { cooled(it.uid) }.map { it.uid }.toSet()
            return pool.pickDetailed(providerId, exclude + cooling, inFlight, maxPer).first
        }
        val regionAware = registry.get(providerId) as? dev.aigw.core.provider.RegionAwareSupport
            ?: return pool.pickDetailed(providerId, exclude, inFlight, maxPer).first
        // 一次取状态快照（单次加锁），避免对每个账号各加一次读锁
        val statusByUid = pool.statuses(providerId).associateBy { it.uid }
        return pool.accounts(providerId)
            .filter { account -> account.uid !in exclude }
            .filter { account -> !cooled(account.uid) }
            .filter { account -> statusByUid[account.uid]?.usable == true }
            .filter { account -> regionAware.regionOf(account) == region }
            .filter { account -> inFlight(account.uid) < maxPer }
            .maxByOrNull { account -> statusByUid[account.uid]?.credits ?: 0L }
    }

    /**
     * 解析请求模型的所有候选路由（支持同款模型跨供应商故障转移 Failover）。
     *
     * 1. 若配置了显式多供应商优先级映射表，按优先级（priority 降序）依次尝试；
     * 2. 否则自动回退到启发式同名/同款探测逻辑；
     * 3. 熔断中或无可用账号的供应商会被合理标记或降级。
     */
    fun resolveCandidateRoutes(requested: String): List<Route> {
        val primary = resolveRoute(requested) ?: return emptyList()
        // 开关关闭时**只**用首选路由：不得跨供应商转移。
        // 此前只在下面「显式路由表」分支判了 enabled，启发式回退照跑，
        // 导致界面上关了故障转移、实际仍会自动切到别的供应商。
        if (!failoverSettings.enabled) return listOf(primary)
        val requestedModelKey = requested.trim().removePrefix("models/").trim()
        val configuredCandidates = failoverSettings.routes[requestedModelKey]
            ?: failoverSettings.routes[primary.model]

        if (!configuredCandidates.isNullOrEmpty()) {
            val list = ArrayList<Route>()
            // 按 priority 降序
            val sorted = configuredCandidates.sortedByDescending { it.priority }
            for (c in sorted) {
                if (registry.get(c.providerId) != null && providerSettings(c.providerId).enabled) {
                    list.add(Route(c.providerId, c.upstreamModel))
                }
            }
            if (list.isNotEmpty()) return list
        }

        // 回退逻辑：启发式寻找支持同款模型的供应商
        val candidates = ArrayList<Route>()
        candidates.add(primary)
        val seen = HashSet<String>()
        seen.add(primary.providerId)

        val baseModel = primary.model.substringAfterLast('/').trim()
        val normBase = normalizeModelKey(baseModel)

        for (provider in registry.all()) {
            if (provider.id in seen) continue
            if (!providerSettings(provider.id).enabled) continue
            // 备用供应商必须有可用账号
            if (pool.pick(provider.id) == null) continue

            val matchedModel = findMatchingModel(provider, baseModel, normBase)
            if (matchedModel != null) {
                candidates.add(Route(provider.id, matchedModel))
                seen.add(provider.id)
            }
        }
        return candidates
    }

    private fun normalizeModelKey(raw: String): String {
        return raw.lowercase()
            .replace("_", "-")
            .replace(" ", "-")
            .trim()
    }

    private fun findMatchingModel(provider: Provider, baseModel: String, normBase: String): String? {
        if (provider is dev.aigw.core.provider.custom.CustomProvider) {
            for (m in provider.savedModels()) {
                if (normalizeModelKey(m) == normBase || m.equals(baseModel, ignoreCase = true) || isEquivalentModel(normalizeModelKey(m), normBase)) {
                    return m
                }
            }
            return null
        }

        val catalog = runCatching { provider.listModels(pool.pick(provider.id)) }.getOrNull()
        if (catalog != null) {
            for (m in catalog.models) {
                val norm = normalizeModelKey(m.id)
                if (norm == normBase || m.id.equals(baseModel, ignoreCase = true) || isEquivalentModel(norm, normBase)) {
                    return m.id
                }
            }
        }
        return null
    }

    private fun isEquivalentModel(a: String, b: String): Boolean {
        if (a == b) return true
        // 剥离版本或性能修饰符对比：如 deepseek-v4-pro vs deepseek-v4-flash, gemini-3.8-flash vs gemini-3.8-flash-high
        val cleanA = a.removeSuffix("-high").removeSuffix("-low").removeSuffix("-preview")
        val cleanB = b.removeSuffix("-high").removeSuffix("-low").removeSuffix("-preview")
        return cleanA == cleanB
    }

    /**
     * 探测指定供应商模型的连通性与网络延迟（毫秒）。
     *
     * 发送极轻量的探针请求，耗时低于 5000ms 返回正整数，超时或连接失败返回 -1L。
     */
    fun probeModelLatency(
        providerId: String,
        modelId: String,
        region: String? = null,
        channel: String? = null,
    ): ProbeResult {
        val provider = registry.get(providerId)
            ?: return ProbeResult(-1L, "未知供应商 $providerId")
        val account = pickAccount(providerId, region = region)
            ?: return ProbeResult(-1L, "没有可用账号")
        val resolvedModel = provider.resolveModel(modelId)
        // 不指定 max_tokens：上游对 max_output_tokens 有下限（传 1 会被模型提供方
        // 以 11133 integer_below_min_value 拒绝），而探测只需要建连与首字节时间。
        val probeBody = JsonObject().apply {
            addProperty("model", resolvedModel)
            addProperty("stream", false)
            add("messages", com.google.gson.JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("role", "user")
                    addProperty("content", "ping")
                })
            })
        }.toString()

        val start = System.currentTimeMillis()
        val call = try {
            if (channel != null && provider is dev.aigw.core.provider.ChannelGroupSupport) {
                provider.openChatInChannel(account, probeBody, channel)
            } else {
                provider.openChat(account, probeBody)
            }
        } catch (e: Exception) {
            val msg = e.message ?: "连接失败"
            logWarn("探测 $providerId/$resolvedModel 失败：$msg")
            return ProbeResult(-1L, msg)
        }

        try {
            if (call.status in 200..299 && call.failure == null) {
                return ProbeResult((System.currentTimeMillis() - start).coerceAtLeast(1L), "")
            }
            val reason = call.failure?.message ?: call.errorBody.ifEmpty { "HTTP ${call.status}" }
            logWarn("探测 $providerId/$resolvedModel 失败（HTTP ${call.status}）：${reason.take(300)}")
            return ProbeResult(-1L, "HTTP ${call.status}：${reason.take(300)}")
        } finally {
            call.close()
        }
    }

    private fun normalizeProviderPrefix(prefix: String): String? {
        val existing = registry.get(prefix)
        if (existing != null) return existing.id
        val lower = prefix.lowercase()
        return when {
            lower in listOf("antigravity", "google", "gemini", "agy", "alphabet") -> "antigravity"
            lower in listOf("codebuddy", "workbuddy", "tencent", "wb") -> "codebuddy"
            lower.startsWith("codebuddy-") || lower.startsWith("workbuddy-") -> "codebuddy"
            lower in listOf("trae", "bytedance", "doubao", "solo") -> "trae"
            // 区域型前缀：trae-cn / trae-global（少了这条，`trae-cn/模型名` 会整个
            // 当成模型名发给上游，Trae 直接以 4001「param is invalid」拒绝）
            lower.startsWith("trae-") -> "trae"
            // Qoder 的区域前缀 qoder-cn / qoder-intl。少了这条时
            // `qoder-cn/qfmodel` 会整串当成模型名发给上游，上游直接
            // 4001「param is invalid」——这正是对话一直失败的根因。
            lower.startsWith("qoder-") -> "qoder"
            lower in listOf("loomy", "iflytek", "spark", "xf") -> "loomy"
            // 频道分组前缀（lingxi-web）：归到 provider，频道 id 由 channelPrefixOf 解析
            lower.startsWith("lingxi-") -> "lingxi"
            else -> if (lower.startsWith("custom:")) lower else null
        }
    }

    private fun inferProviderByModel(model: String): String? {
        val lower = model.lowercase()
        return when {
            lower.startsWith("gemini") || lower.startsWith("antigravity") -> "antigravity"
            lower.startsWith("claude") && (lower.contains("thinking") || lower.contains("4-6") || lower.contains("sonnet") || lower.contains("opus")) -> "antigravity"
            // 豆包工作（doubaowork）模型名：`person-*`（DeepSeek/Kimi/GLM 等运行在豆包工作的
            // 官方模型键）与 `seed-lite-7b` 只属于它；必须排在下面 trae 的 seed- 规则之前，
            // 否则无前缀请求会被送到 trae，trae 不认识 → 4001 param is invalid。
            lower.startsWith("person-") || lower == "seed-lite-7b" -> "doubaowork"
            lower.startsWith("doubao") || lower.startsWith("seed-") -> "trae"
            lower.startsWith("spark") || lower.contains("星火") -> "loomy"
            // 爱思的模型名统一以 agnes- 开头（agnes-3.0-flash 等）。
            // 不认这条时，无前缀请求会被兜底路由到别的供应商，
            // 那个供应商不认识这个模型，最终给客户端的就是 4001 param is invalid。
            lower.startsWith("agnes-") -> "agnes"
            // Qoder 的模型有两种写法会进到这里：
            //   1. 上游 key（qmodel_38max / qfmodel / smodel ...）
            //   2. 显示名（Qwen3.8-Flash / Qoder-CN/Qwen3.8-Flash 去掉前缀后）
            // 只有按 key 匹配时，Qwen3.8-Flash 会先命中下面的 qwen 分支被送到
            // codebuddy/trae，那些供应商不认识这个模型，客户端收到的就是 4001。
            lower in QODER_MODEL_KEYS -> "qoder"
            lower in QODER_MODEL_NAMES -> "qoder"
            lower.startsWith("deepseek") || lower.startsWith("kimi") || lower.startsWith("minimax") || lower.startsWith("glm") || lower.startsWith("qwen") -> {
                // 只认已启用且有账号的供应商，避免推导到一个被用户关掉的供应商
                listOf("codebuddy", "trae").firstOrNull { isDispatchable(it) }
            }
            else -> null
        }
    }

    /** Qoder 的模型键（两区合集），供无前缀时的供应商推导使用。 */
    private val QODER_MODEL_KEYS: Set<String> by lazy {
        (dev.aigw.core.provider.qoder.QoderCatalog.CN +
            dev.aigw.core.provider.qoder.QoderCatalog.INTL)
            .map { it.key.lowercase() }
            .toSet()
    }

    /**
     * Qoder 的模型显示名（Qwen3.8-Flash / Sonus / Kimi-K3.1-Pro ...）。
     *
     * 客户端常直接拿显示名当 model 发（界面上看到什么就发什么），
     * 而 `qwen` / `kimi` / `deepseek` 这些前缀会先命中别的供应商分支，
     * 必须让 Qoder 的显示名优先匹配。
     */
    private val QODER_MODEL_NAMES: Set<String> by lazy {
        (dev.aigw.core.provider.qoder.QoderCatalog.CN +
            dev.aigw.core.provider.qoder.QoderCatalog.INTL)
            .map { it.displayName.lowercase() }
            .toSet()
    }

    // ------------------------------------------------------------------ 数据管理

    /** 存储占用明细。 */
    fun storageReport(): StorageReport = StorageAudit.audit(store)

    /** 清理早于「保留天数」的记录；返回删除条数。 */
    fun purgeExpiredRecords(): Int {
        val cutoff = nowMillis() - settings.logRetentionDays.toLong() * DAY_MILLIS
        val removed = callLogStore.purgeOlderThan(cutoff)
        if (removed > 0) log("按保留 ${settings.logRetentionDays} 天清理了 $removed 条过期调用记录")
        return removed
    }

    /** 服务运行时调一次：跨天则按保留天数自动清理，保证长时间挂机不会无限增重。 */
    fun autoPurgeIfDue() {
        val today = nowMillis() / DAY_MILLIS
        if (lastAutoPurgeDay == today) return
        lastAutoPurgeDay = today
        purgeExpiredRecords()
    }

    // ------------------------------------------------------------------ 日志

    internal fun log(text: String) {
        requestLog.info(text)
        onLog(text)
    }

    internal fun logWarn(text: String) {
        requestLog.warn(text)
        onLog(text)
    }

    internal fun logError(text: String) {
        requestLog.error(text)
        onLog(text)
    }

    /** 详细日志开关（全链路请求/转发/发送/返回原文）。 */
    fun verboseLogging(): Boolean = settings.verboseLogging

    /** 详细日志：分多段写入请求日志，避免单条过长被环形缓冲截断。 */
    internal fun logVerbose(tag: String, text: String) {
        if (!settings.verboseLogging) return
        val limit = VERBOSE_LINE_LIMIT
        var start = 0
        var part = 0
        while (start < text.length) {
            val end = minOf(start + limit, text.length)
            requestLog.info("[${tag}] ${if (part == 0) "" else "(续${part}) "}" + text.substring(start, end))
            start = end
            part++
        }
        if (text.isEmpty()) requestLog.info("[$tag] （空）")
    }

    private companion object {
        /** 用户手动删掉的豆包工作账号 uid（同步时不复活）。 */
        const val DOUBAO_SUPPRESSED_KEY = "doubao/work/suppressed"

        /**
         * 官方「自动选模型」的场景条目 ID（小写比较）。
         *
         * 官方客户端由服务端按账号权益与任务类型挑模型；第三方反代没有那套上下文，
         * 选中后只会落到默认模型，因此不在列表里展示。
         */
        val AUTO_MODEL_IDS = setOf("auto", "default-model", "trae-auto-model")

        const val DAY_MILLIS = 24L * 3600 * 1000

        /**
         * 凭证保鲜任务的检查间隔（分钟）。
         *
         * 6 小时：AutoClaw 的 access token 大约一天过期，6 小时一轮足够在过期前
         * 至少刷到一次；同时这个窗口也作为 refreshAccount 的 skew 传入 —— 每轮
         * 检查时「6 小时内要过期的」都先刷掉，避免 token 在两次检查之间悄悄过期。
         */
        const val TOKEN_MAINTENANCE_INTERVAL_MINUTES = 60L

        /** 意图分类调用的最长等待（毫秒）：到点就关连接、走兜底，不拖首字。 */
        const val INTENT_CLASSIFY_TIMEOUT_MS = 3000L

        /** 详细日志单条上限：环形日志每条都全量展示，太长会淹没其它日志。 */
        const val VERBOSE_LINE_LIMIT = 1500

        /**
         * `/v1/models` 单个供应商拉取模型目录的超时（秒）。
         *
         * 必须大于各家的实际读超时，否则慢的供应商会被这里判成「拉取超时」，
         * 而它的请求其实还在跑（Trae 的 READ_TIMEOUT 是 120s，20s 的上限必然误伤）。
         */
        const val MODELS_FETCH_TIMEOUT_SECONDS = 150L

        /** 模型目录缓存有效期：客户端反复请求 /v1/models 时不再每次全量打上游。 */
        private const val MODELS_CACHE_TTL_MS = 5 * 60 * 1000L

        /**
         * 区域型供应商：等待各区域目录拉取的预算（单个请求自身的读超时另算）。
         *
         * 区域是并发拉的，取「单区域最坏耗时」即可；给到 120s 略余量，
         * 避免国内/国外任一区域偏慢就把整组判成超时。
         */
        private const val REGIONAL_FETCH_WAIT_MS = 130_000L

        const val CUSTOM_PREFIX = "custom:"

        /** 自动补刷额度的同账号最小间隔：对话连发时不打爆上游积分接口。 */
        private const val AUTO_CREDIT_REFRESH_MIN_INTERVAL_MS = 10_000L

        /**
         * 批量动作的默认并发度：6 个账号同时打上游，是「吞吐较 3 明显提升」又「不齐发触发风控」
         * 的折中。上游风控与账号稳定是第一优先级，故不再往上抬；爱快的人可用显式 parallelism
         * 提到 [MAX_BATCH_PARALLELISM]。
         */
        const val DEFAULT_BATCH_PARALLELISM = 6

        /**
         * 并发度上限：给「想更快」留出的天花板（默认仍保守取 [DEFAULT_BATCH_PARALLELISM]）。
         * 再大就和「一次打全部」没区别，只会放大风控。
         */
        private const val MAX_BATCH_PARALLELISM = 12

        /** Trae 登录回调用的本地端口（避开固定端口的 OAuth 供应商）。 */
        const val TRAE_CALLBACK_PORT = 51120
        const val TRAE_CALLBACK_PATH = "/authorize"

        /** 小浣熊（商汤）登录回调用的本地端口。 */
        const val RACCOON_CALLBACK_PORT = 51122
        // 必须精确是 /auth/callback：授权页 loopback 校验的正则是
        // ^http://127.0.0.1:<port>/auth/callback$，改成别的路径会被判非法、
        // 回落 popup 投递，手机浏览器上就是空白页。
        const val RACCOON_CALLBACK_PATH = "/auth/callback"

        /**
         * 设备授权型的占位回调前缀：它永远不会出现在 URL 里，
         * 因此 WebView 不会误判为「登录完成」，只会在用户手动关闭时结束。
         */
        const val NO_LOCAL_CALLBACK = "tyd://no-local-callback"

        /** 登录回调监听的存活上限。 */
        const val CALLBACK_TIMEOUT_MS = 5L * 60 * 1000
    }
}

/** 登录回调结果页（在系统浏览器里展示）。 */
private fun resultPage(ok: Boolean, who: String, error: String): String {
    val title = if (ok) "登录成功" else "登录失败"
    val message = if (ok) "账号 $who 已添加，可以关闭本页并返回应用。" else error.ifEmpty { "请回到应用重试" }
    return """
        <!doctype html>
        <html lang="zh-CN"><head><meta charset="utf-8">
        <meta name="viewport" content="width=device-width,initial-scale=1">
        <title>$title</title>
        <style>
          body{margin:0;height:100vh;display:flex;align-items:center;justify-content:center;
               font-family:system-ui,-apple-system,"PingFang SC",sans-serif;background:#f6f8fb;color:#1b1c1e}
          .card{max-width:22rem;padding:2rem;border-radius:1.75rem;background:#fff;text-align:center;
                box-shadow:0 8px 30px rgba(0,0,0,.06)}
          h1{font-size:1.25rem;margin:0 0 .75rem}
          p{font-size:.95rem;line-height:1.6;color:#5a5f66;margin:0}
        </style></head>
        <body><div class="card"><h1>$title</h1><p>$message</p></div></body></html>
    """.trimIndent()
}

/** 默认用网络接口枚举局域网地址；Android 侧注入系统实现更准。 */
object DefaultLanAddressProvider : LanAddressProvider {
    override fun lanAddresses(): List<String> = try {
        java.net.NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { nic -> nic.inetAddresses.toList() }
            .filterIsInstance<java.net.Inet4Address>()
            .filter { !it.isLoopbackAddress }
            .map { it.hostAddress.orEmpty() }
            .filter { it.isNotEmpty() }
    } catch (_: Exception) {
        emptyList()
    }
}
