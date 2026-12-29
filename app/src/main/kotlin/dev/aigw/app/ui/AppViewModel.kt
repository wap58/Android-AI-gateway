package dev.aigw.app.ui

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.service.quicksettings.TileService
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.app.data.GatewayIntent
import dev.aigw.app.data.KeepAlive
import dev.aigw.app.data.KeepAlivePrefs
import dev.aigw.app.data.KeepAliveStatus
import dev.aigw.app.data.ModelSnapshotStore
import dev.aigw.app.gatewayEngine
import dev.aigw.app.ui.theme.ThemeMode
import dev.aigw.app.ui.theme.defaultAppColors
import dev.aigw.app.ui.theme.formatHex
import dev.aigw.app.ui.theme.parseHexColor
import dev.aigw.app.service.GatewayService
import dev.aigw.app.service.GatewayTileService
import dev.aigw.core.gateway.BatchActionResult
import dev.aigw.core.gateway.BatchProgress
import dev.aigw.core.gateway.BatchTarget
import dev.aigw.core.gateway.CreditRefreshResult
import dev.aigw.core.gateway.CustomProviderConfig
import dev.aigw.core.gateway.GatewayEngine
import dev.aigw.core.gateway.GatewaySettings
import dev.aigw.core.gateway.LoginOutcome
import dev.aigw.core.gateway.ModelExposureSettings
import dev.aigw.core.gateway.ModelsCatalog
import dev.aigw.core.gateway.ProviderInfo
import dev.aigw.core.gateway.ProviderModelsChunk
import dev.aigw.core.gateway.ProviderSettings
import dev.aigw.core.gateway.ProxySettings
import dev.aigw.core.tunnel.I996Settings
import dev.aigw.core.tunnel.I996Tunnel
import dev.aigw.core.pool.AccountStatus
import dev.aigw.core.pool.PoolSummary
import dev.aigw.core.provider.ACTION_CHECKIN
import dev.aigw.core.provider.ACTION_TASKS
import dev.aigw.core.provider.DeviceAuthPoll
import dev.aigw.core.provider.ProviderActionResult
import dev.aigw.core.provider.ProviderCapability
import dev.aigw.core.provider.QuotaPack
import dev.aigw.core.provider.custom.CustomProvider
import dev.aigw.core.provider.RoutedModel
import dev.aigw.core.provider.trae.TraeRegion
import dev.aigw.core.provider.trae.TraeProvider
import dev.aigw.core.store.KeyValueStore
import dev.aigw.core.usage.CallRecord
import dev.aigw.core.usage.LogLine
import dev.aigw.core.usage.StorageReport
import dev.aigw.core.usage.UsageStats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/** 验证码重发间隔（秒）：上游有频率限制，连点只会被拒。 */
private const val SMS_RESEND_INTERVAL_MS = 60_000L

/** 金色渐变落盘去抖：取色拖动每帧都调 setGoldColors，攒一小段再写加密存储。 */
private const val GOLD_PERSIST_DEBOUNCE_MS = 300L

/** 项目仓库地址（GitHub）。 */
private const val PROJECT_URL = "https://github.com/wap58/Android-AI-gateway"

/** 上游原项目（本仓库是它的 fork，界面里让用户自己选去哪个）。 */
private const val UPSTREAM_URL = "https://github.com/xibai6668/Android-AI-gateway"

/** GitHub 最新 Release 接口（API 地址；网页地址 .../releases/latest 返回 HTML，不能当 JSON 解析）。 */
private const val RELEASES_API = "https://api.github.com/repos/wap58/Android-AI-gateway/releases/latest"
/**
 * 测试版通道：CI 的固定 tag `ci-latest`（每次 CI 构建覆盖同一份资产）。
 * 不遍历 Release 列表、不看 prerelease 标记 —— 一个地址永远指向最新的 CI 包。
 */
private const val CI_RELEASE_API = "https://api.github.com/repos/wap58/Android-AI-gateway/releases/tags/ci-latest"

/** GitHub API 要求请求带 User-Agent。 */
private const val UPDATE_UA = "ai-gateway-android"

/** 外观偏好：动态取色、明暗模式、页面底色与金色渐变两端。 */
class AppearanceStore(private val store: KeyValueStore) {
    fun dynamicColor(): Boolean = store.read(KEY_DYNAMIC) == "1"

    /**
     * 落盘（同步写加密存储，必须在 IO 线程调用）：界面先更新内存状态，
     * 这里只负责持久化。拖动取色每帧都会调，落盘时机由调用方去抖。
     */
    fun setDynamicColor(enabled: Boolean) {
        store.write(KEY_DYNAMIC, if (enabled) "1" else "0")
    }

    fun themeMode(): ThemeMode = when (store.read(KEY_MODE)) {
        "light" -> ThemeMode.Light
        "dark" -> ThemeMode.Dark
        else -> ThemeMode.System
    }

    fun setThemeMode(mode: ThemeMode) {
        store.write(
            KEY_MODE,
            when (mode) {
                ThemeMode.Light -> "light"
                ThemeMode.Dark -> "dark"
                ThemeMode.System -> "system"
            },
        )
    }

    /** 页面底色覆盖；null 或空串表示无覆盖（用默认底色）。 */
    fun backgroundHex(): String? = store.read(KEY_BG)?.takeIf { it.isNotBlank() }

    fun setBackgroundHex(hex: String?) {
        if (hex.isNullOrBlank()) store.delete(KEY_BG) else store.write(KEY_BG, hex)
    }

    fun goldStartHex(): String = store.read(KEY_GOLD_START) ?: DEFAULT_GOLD_START

    fun setGoldStartHex(hex: String) {
        store.write(KEY_GOLD_START, hex)
    }

    fun goldEndHex(): String = store.read(KEY_GOLD_END) ?: DEFAULT_GOLD_END

    fun setGoldEndHex(hex: String) {
        store.write(KEY_GOLD_END, hex)
    }

    /** 悬浮底栏：导航栏改为浮在内容上的液态玻璃胶囊（默认开，与上游一致）。 */
    fun floatingNavBar(): Boolean = store.read(KEY_FLOATING_NAV) != "0"

    fun setFloatingNavBar(enabled: Boolean) {
        store.write(KEY_FLOATING_NAV, if (enabled) "1" else "0")
    }

    /** 清空全部自定义外观，恢复默认。 */
    fun reset() {
        store.delete(KEY_MODE)
        store.delete(KEY_BG)
        store.delete(KEY_GOLD_START)
        store.delete(KEY_GOLD_END)
        store.delete(KEY_FLOATING_NAV)
    }

    companion object {
        const val DEFAULT_GOLD_START = "#D4A843"
        const val DEFAULT_GOLD_END = "#B88A20"

        private const val KEY_DYNAMIC = "settings/appearance.dynamicColor"
        private const val KEY_MODE = "settings/appearance.themeMode"
        private const val KEY_BG = "settings/appearance.backgroundHex"
        private const val KEY_GOLD_START = "settings/appearance.goldStartHex"
        private const val KEY_GOLD_END = "settings/appearance.goldEndHex"
        private const val KEY_FLOATING_NAV = "settings/appearance.floatingNavBar"
    }
}

/** 更新通道。 */
enum class UpdateChannel(val label: String, val detail: String) {
    /** 公开版：只跟随正式 Release（非预发布）。 */
    Release("公开版", "从 Release 获取，稳定可日常使用"),

    /** 测试版：直接跟随 CI 构建（每次推送都用 ci-latest 覆盖发布），更新最勤。 */
    Beta("测试版", "跟随 CI 构建，每改一次就有一个新包，可能带问题"),
    ;

    companion object {
        fun parse(raw: String?): UpdateChannel =
            if (raw == "beta") Beta else Release
    }
}

/** 更新检查偏好与上次检查日期。 */
class UpdateStore(private val store: KeyValueStore) {
    /** 是否自动检查更新，默认开启。 */
    fun autoCheck(): Boolean = store.read(KEY_AUTO) != "0"

    fun setAutoCheck(enabled: Boolean) {
        store.write(KEY_AUTO, if (enabled) "1" else "0")
    }

    /** 更新通道，默认公开版（与既有行为一致，老用户升级后无感）。 */
    fun channel(): UpdateChannel = UpdateChannel.parse(store.read(KEY_CHANNEL))

    fun setChannel(channel: UpdateChannel) {
        store.write(KEY_CHANNEL, if (channel == UpdateChannel.Beta) "beta" else "release")
    }

    /** 上次自动检查的日期（epoch day），从未检查过返回 Long.MIN_VALUE。 */
    fun lastCheckEpochDay(): Long = store.read(KEY_LAST)?.toLongOrNull() ?: Long.MIN_VALUE

    fun setLastCheckEpochDay(day: Long) {
        store.write(KEY_LAST, day.toString())
    }

    /**
     * 自定义 GitHub 镜像（每行一个，带 `https://` 与结尾 `/`）——空表示用内置默认表。
     * 更新页可编辑，免得镜像失效后还要改软件。
     */
    fun customMirrors(): List<String> =
        store.read(KEY_MIRRORS).orEmpty().split('\n').map { it.trim() }.filter { it.isNotEmpty() }

    fun setCustomMirrors(mirrors: List<String>) {
        store.write(KEY_MIRRORS, mirrors.joinToString("\n"))
    }

    private companion object {
        const val KEY_AUTO = "settings/update.autoCheck"
        const val KEY_CHANNEL = "settings/update.channel"
        const val KEY_LAST = "settings/update.lastCheckEpochDay"
        const val KEY_MIRRORS = "settings/update.mirrors"
    }
}

/** 检查更新发现的新版本信息。 */
/**
 * 远端最新版本信息。
 *
 * @param apkUrl Release 里 APK 资产的直链；为空时只能跳浏览器下载
 */
data class UpdateInfo(
    val version: String,
    val url: String,
    val notes: String,
    val apkUrl: String = "",
    /** 该 Release 的发布时间（毫秒）；0 表示未知。CI 通道靠它识别「同版本号但更新的构建」。 */
    val publishedAt: Long = 0L,
    /**
     * 远端包的 versionCode（从 release 正文「构建版本：v1.2.2 (vc244)」里解析）；0 表示没解析到。
     *
     * ★ 2026-12-19：只比版本字符串会把「公开版 1.2.2 (vc244)」判成比「CI 1.2.2-ci.34 (vc285)」新
     *   （同主版本时正式版 > 测试版），于是 CI 用户一直被提示「发现新版本 1.2.2」。
     *   有 vc 就直接按 vc 比：vc244 比 vc285 旧 → 不算更新。
     */
    val versionCode: Int = 0,
)

sealed interface ModelTestStatus {
    data object Testing : ModelTestStatus
    data class Success(val latencyMs: Long) : ModelTestStatus
    data class Failed(val reason: String) : ModelTestStatus
}

/**
 * 单个供应商模型目录的流式加载状态（键为 providerId，见 [AppUiState.modelLoadStates]）。
 * 模型页可用它画骨架屏/逐组点亮的动画，而不必等全部供应商拉完。
 */
sealed interface ModelLoadState {
    /** 已发起、尚未就绪。 */
    data object Loading : ModelLoadState
    /** 就绪，[count] 为该供应商贡献的模型条数（区域型供应商按区域拆分后合计）。 */
    data class Done(val count: Int) : ModelLoadState
    /** 拉取失败，[reason] 为异常消息或供应商自报的目录错误。 */
    data class Failed(val reason: String) : ModelLoadState
}

/**
 * 批量动作进行中的进度（供 UI 显示「已完成 X/N（当前：某账号）」）。
 */
@Immutable
data class BatchProgressUi(val done: Int, val total: Int, val current: String)

/** 批量结果里的单个失败账号条目。 */
@Immutable
data class BatchItem(val account: String, val message: String)

/**
 * 一次批量动作的结构化结果：UI 据此展示「成功 N 个 / 失败 M 个」+ 逐条原因，
 * 而不是把整批失败拼成一条读不完的字符串。
 */
@Immutable
data class BatchOutcome(
    val title: String,
    val succeeded: Int,
    val failed: Int,
    val items: List<BatchItem>,
)

/**
 * 界面状态的唯一快照。
 *
 * 标 [Immutable]：字段虽含 List/Map，但都是每次整体替换、不再就地修改，
 * 让 Compose 能把接收它的页面当作稳定参数，字段未变时跳过重组。
 */
@Immutable
/** 已拿到登录票据、等用户选浏览器打开。 */
data class PendingLogin(
    val providerId: String,
    val url: String,
    val pollState: String,
    val region: String,
)

data class AppUiState(
    val running: Boolean = false,
    val port: Int = GatewaySettings.DEFAULT_PORT,
    val localUrl: String = "",
    val lanUrls: List<String> = emptyList(),
    val pool: PoolSummary = PoolSummary(0, 0, 0, 0, 0, 0),
    val today: UsageStats = UsageStats(),
    /** 最近 30 天的每日聚合（下标 0 最早、末尾今天）。 */
    val daily: List<UsageStats> = emptyList(),
    /** 全部记录汇总（今日 + 历史）。 */
    val total: UsageStats = UsageStats(),
    val providers: List<ProviderInfo> = emptyList(),
    /**
     * 各供应商的设置快照（含 options，如豆包工作的 chatEnabled）。
     *
     * ★ 2026-12-19：以前详情页开关直接读 engine.providerSettings()，值变了但 state 没变
     *   → Compose 不重组 → 点了开关看不出状态，必须重启。放进 state 后随 refresh 立即反映。
     */
    val providerSettings: Map<String, dev.aigw.core.gateway.ProviderSettings> = emptyMap(),
    val accounts: List<AccountStatus> = emptyList(),
    val customProviders: List<CustomProviderConfig> = emptyList(),
    val models: List<RoutedModel> = emptyList(),
    val modelsError: String = "",
    /** 模型目录是否正在流式加载（各供应商就绪即增量写入 [models]）。 */
    val modelsLoading: Boolean = false,
    /** 进行中这轮加载里每个供应商的状态，键为 providerId；加载结束后保留终态供回看。 */
    val modelLoadStates: Map<String, ModelLoadState> = emptyMap(),
    /** 模型测速状态，键为 `model.fullId`。 */
    val modelTestLatencies: Map<String, ModelTestStatus> = emptyMap(),
    val calls: List<CallRecord> = emptyList(),
    /** 签到历史记录（最新在前）。 */
    val checkinRecords: List<dev.aigw.core.usage.CheckinRecord> = emptyList(),
    /** 豆包签到账号（不是 provider，只出现在任务中心）。 */
    val doubaoAccounts: List<dev.aigw.core.provider.doubao.DoubaoAccountStore.Entry> = emptyList(),
    /** 已拿到登录票据、等用户选浏览器。非空时界面弹选择框。 */
    val pendingLogin: PendingLogin? = null,
    /** 存储中的记录条数（含未载入内存的）。 */
    val storedCalls: Int = 0,
    /** 已拉取的额度包明细，键为 `providerId/uid`。 */
    val creditPacks: Map<String, List<QuotaPack>> = emptyMap(),
    /** 已拉取的成长任务明细，键为 `providerId/uid`。 */
    val taskLists: Map<String, dev.aigw.core.provider.ProviderTaskListView> = emptyMap(),
    /** 已拉取的积分流水明细，键为 `providerId/uid`。 */
    val pointsBills: Map<String, dev.aigw.core.provider.PointsBillListView> = emptyMap(),
    val logs: List<LogLine> = emptyList(),
    val settings: GatewaySettings = GatewaySettings(),
    /** 代理设置。 */
    val proxy: ProxySettings = ProxySettings(),
    /** 内网穿透设置与当前连接状态。 */
    val i996: I996Settings = I996Settings(),
    val i996Status: I996Tunnel.Status = I996Tunnel.Status(),
    val dynamicColor: Boolean = false,
    /** 悬浮底栏：导航栏浮在内容上的液态玻璃胶囊。 */
    val floatingNavBar: Boolean = true,
    /** 请求改写设置（别名 / system 追加 / 剥离 think 标签）。 */
    val middleware: dev.aigw.core.gateway.MiddlewareSettings = dev.aigw.core.gateway.MiddlewareSettings(),
    /** 意图路由（按意图自动选模型）：客户端写 auto 时先分类再改派目标模型。 */
    val intentRouter: dev.aigw.core.gateway.IntentRouterSettings = dev.aigw.core.gateway.IntentRouterSettings(),
    /** 明暗模式。 */
    val themeMode: ThemeMode = ThemeMode.System,
    /** 页面底色覆盖；null 表示用默认底色。 */
    val backgroundOverride: Color? = null,
    /** 金色渐变起始色。 */
    val goldStart: Color = defaultAppColors.goldStart,
    /** 金色渐变结束色（也是金色文字色）。 */
    val goldEnd: Color = defaultAppColors.goldEnd,
    val keepAlive: KeepAliveStatus? = null,
    /** 存储占用明细（含各类记录与设置）。 */
    val storage: StorageReport? = null,
    /** 安全防护与风控设置。 */
    val security: dev.aigw.core.security.SecuritySettings = dev.aigw.core.security.SecuritySettings(),
    /** 可选的悬浮窗保活是否开启（需「显示在其他应用上层」权限）。 */
    val overlayKeepAlive: Boolean = false,
    /** 开机自启：系统启动后自动拉起网关服务。 */
    val autoStart: Boolean = false,
    /** 后台自动开启：退到后台满 1 分钟且网关没在跑时自动拉起。 */
    val bgAutoStart: Boolean = true,
    /** 隐藏多任务：离开应用后从最近任务列表移除。 */
    val hideRecents: Boolean = false,
    /** 今天是否已签到成功（成功则首页按钮置灰）。 */
    val checkedInToday: Boolean = false,
    /** 上次签到结果文案（成功/失败都会写，界面直接展示）。 */
    val checkinStatusText: String = "",
    /** 模型开放名单：只对外暴露勾选的模型。 */
    val modelExposure: dev.aigw.core.gateway.ModelExposureSettings = dev.aigw.core.gateway.ModelExposureSettings(),
    /** 故障转移与并发配置。 */
    val failover: dev.aigw.core.failover.ModelFailoverSettings = dev.aigw.core.failover.ModelFailoverSettings(),
    /** 出网取证记录列表。 */
    val evidences: List<dev.aigw.core.security.OutboundEvidence> = emptyList(),
    /** 风控提示词替换取证（只展示 system 改写前后）。 */
    val promptRewriteEvidences: List<dev.aigw.core.security.PromptRewriteEvidence> = emptyList(),
    /** 当前生效的脱敏规则词汇数。 */
    val sanitizerRulesCount: Int = 0,
    val busy: String = "",
    val notice: String = "",
    /** 批量动作进行中的进度；非空时 UI 显示「已完成 X/N（当前：某账号）」。 */
    val batchProgress: BatchProgressUi? = null,
    /** 批量动作结束后要展示的结构化结果；非空时弹结果面板，逐条列出失败原因。 */
    val batchOutcome: BatchOutcome? = null,
    /** 是否正在检查更新。 */
    val updateChecking: Boolean = false,
    /** 检查到的新版本；非空时界面弹更新窗。 */
    val updateInfo: UpdateInfo? = null,
    /** 是否自动检查更新（启动时每天最多一次）。 */
    val autoCheckUpdate: Boolean = true,
    /** 更新通道：公开版 / 测试版。 */
    val updateChannel: UpdateChannel = UpdateChannel.Release,
    /** 自定义下载镜像（空 = 用内置默认表）。 */
    val updateCustomMirrors: List<String> = emptyList(),
) {
    /** 某个供应商的账号。 */
    fun accountsOf(providerId: String): List<AccountStatus> = accounts.filter { it.providerId == providerId }

    fun providerOf(providerId: String): ProviderInfo? = providers.firstOrNull { it.id == providerId }
}

private class Snapshot(
    val running: Boolean,
    val port: Int,
    val localUrl: String,
    val lanUrls: List<String>,
    val pool: PoolSummary,
    val today: UsageStats,
    val daily: List<UsageStats>,
    val total: UsageStats,
    val providers: List<ProviderInfo>,
    val providerSettings: Map<String, dev.aigw.core.gateway.ProviderSettings>,
    val accounts: List<AccountStatus>,
    val customProviders: List<CustomProviderConfig>,
    val calls: List<CallRecord>,
    val logs: List<LogLine>,
    val settings: GatewaySettings,
    val proxy: ProxySettings,
    val i996: I996Settings,
    val i996Status: I996Tunnel.Status,
    val keepAlive: KeepAliveStatus,
    val security: dev.aigw.core.security.SecuritySettings,
    val intentRouter: dev.aigw.core.gateway.IntentRouterSettings,
    val evidences: List<dev.aigw.core.security.OutboundEvidence>,
    val promptRewriteEvidences: List<dev.aigw.core.security.PromptRewriteEvidence>,
    val sanitizerRulesCount: Int,
    val modelExposure: dev.aigw.core.gateway.ModelExposureSettings,
    val failover: dev.aigw.core.failover.ModelFailoverSettings,
    val overlayKeepAlive: Boolean,
    val autoStart: Boolean,
    val bgAutoStart: Boolean,
    val hideRecents: Boolean,
    val checkedInToday: Boolean,
    val checkinStatusText: String,
)

class AppViewModel(
    private val app: Application,
    private val engine: GatewayEngine = app.gatewayEngine,
) : ViewModel() {

    private val appearance = AppearanceStore(engine.store())
    private val updateStore = UpdateStore(engine.store())

    private val _state = MutableStateFlow(
        AppUiState(
            dynamicColor = appearance.dynamicColor(),
            floatingNavBar = appearance.floatingNavBar(),
            middleware = engine.middlewareSettings(),
            intentRouter = engine.intentRouterSettings(),
            autoCheckUpdate = updateStore.autoCheck(),
            updateChannel = updateStore.channel(),
            updateCustomMirrors = updateStore.customMirrors(),
            themeMode = appearance.themeMode(),
            // 存储里的非法 HEX 一律回落到默认值，不让坏数据把界面卡死
            backgroundOverride = appearance.backgroundHex()?.let { parseHexColor(it) },
            goldStart = parseHexColor(appearance.goldStartHex()) ?: defaultAppColors.goldStart,
            goldEnd = parseHexColor(appearance.goldEndHex()) ?: defaultAppColors.goldEnd,
        ),
    )
    val state: StateFlow<AppUiState> = _state.asStateFlow()

    /** 短信验证码的 msgid，按供应商暂存（发送与登录是两次调用）。 */
    private val smsMsgIds = HashMap<String, String>()

    /** 下次可重新发送验证码的时间，按供应商记（界面倒计时会随页面重置，不能只靠界面拦）。 */
    private val smsResendAt = HashMap<String, Long>()

    /** 金色渐变去抖落盘的挂起任务；每次取色取消上一轮，松手后才真正写盘。 */
    private var persistAppearanceJob: Job? = null

    /** 账号集合签名：判断账号变化是否真的影响模型目录，避免刷新凭证也重复拉取。 */
    private var lastAccountSignature: String = ""

    /** 流式加载代次：连发多次刷新时，只有最新一轮的增量与终态能写入 state。 */
    @Volatile
    private var modelsGeneration = 0

    /** 上次发起模型目录刷新的时刻；为 0 表示本次进程内还没拉过。 */
    /**
     * 应用打开时恢复上次的运行状态。
     *
     * 只在「用户意图为运行中」且「引擎确实没跑」时动作一次——不会和用户的手动操作打架。
     * 主要覆盖 force-stop 场景：那是 Android 唯一让应用彻底无法自救的状态
     * （粘性服务与所有 alarm/job 一并被清），只能等下次打开时补回来。
     */
    private fun maybeAutoResume() {
        runCatching {
            if (engine.isRunning()) return
            val desired = KeepAlivePrefs.desiredRunning(engine.store()) ||
                GatewayIntent.isMarkedRunning(app)
            if (!desired) return
            startGateway()
            _state.value = _state.value.copy(notice = "已自动恢复上次的运行状态")
        }
    }

    @Volatile
    private var modelsFetchedAt = 0L

    init {
        // 被系统强停过（force-stop 会清掉粘性服务与所有定时唤醒，应用无法自救）时，
        // 打开应用就地恢复，不再要求用户多点一次「启动网关服务」。
        maybeAutoResume()

        // 登录在浏览器里完成、由网关的回调监听落池，这里接住通知刷新界面。
        // 只有账号集合真的变了才重拉模型：刷新凭证（refreshAccount 回存）也会触发本回调，
        // 那类更新不影响模型列表，重复拉取只是白白多打一轮上游。
        engine.onAccountsChanged = {
            viewModelScope.launch {
                val signature = withContext(Dispatchers.IO) { accountSignature(engine.accounts()) }
                if (signature != lastAccountSignature) {
                    lastAccountSignature = signature
                    refreshModels(silent = true)
                }
                refresh()
            }
        }
        // 历史遗留的账号标识自愈（如小浣熊早期把 JWT 的 iss 当 uid，导致多账号在池里共用一个 key）：
        // 后台跑一次，真搬了 key 再刷界面；没搬动就不打扰
        viewModelScope.launch {
            val moved = withContext(Dispatchers.IO) { engine.migrateAccounts() }
            if (moved > 0) refresh()
        }
        // 调用记录与统计改在引擎后台预载（冷启动不阻塞主线程），就绪后补一次刷新
        engine.setStartupDataReadyListener { refresh() }
        // 模型目录先回填上次的快照：进程重启后不再是一片空白，
        // 之后由 ensureModelsLoaded / 手动刷新去更新（到货逐组替换）。
        //
        // ★ 快照为空（首次使用 / 重装清过数据）时自动拉一次：
        //   否则首页「聚合模型」会一直是 0，用户以为功能坏了，
        //   必须先进模型页才会触发 —— 这个交互太隐蔽。
        viewModelScope.launch {
            val cached = withContext(Dispatchers.IO) {
                runCatching { ModelSnapshotStore.load(engine.store()) }.getOrDefault(emptyList())
            }
            if (cached.isNotEmpty() && _state.value.models.isEmpty()) {
                _state.value = _state.value.copy(models = cached)
                // 有快照也仍然重拉一次（静默）：快照可能已经过时
                refreshModels(silent = true)
                return@launch
            }
            // 无快照：稍等账号池就绪再拉（没账号时拉了也是空，白打一轮上游）。
            // 不用 setStartupDataReadyListener —— 那是个单值字段，重复注册会覆盖
            // 上面那个负责刷新统计的监听器，导致调用记录不再更新。
            kotlinx.coroutines.delay(1_500)
            ensureModelsLoaded()
        }
        // 内网穿透状态变化（后台线程）→ 直接写 state（StateFlow 线程安全）
        engine.setI996StatusListener { st ->
            val cur = _state.value
            if (cur.i996Status != st) {
                _state.value = cur.copy(i996Status = st)
            }
        }
        refresh()
        // 自动检查更新：默认开启，每天最多一次，失败静默
        maybeAutoCheckUpdate()
    }

    private fun accountSignature(accounts: List<AccountStatus>): String =
        accounts.joinToString("|") { "${it.providerId}/${it.uid}/${it.disabled}/${it.enabled}" }

    override fun onCleared() {
        engine.onAccountsChanged = null
        engine.setStartupDataReadyListener(null)
        engine.setI996StatusListener(null)
    }

    // ------------------------------------------------------------------ 读取

    fun refresh() {
        viewModelScope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                Snapshot(
                    running = engine.isRunning(),
                    port = engine.settings().port,
                    localUrl = engine.localUrl(),
                    lanUrls = engine.lanUrls(),
                    pool = engine.pool.summary(),
                    today = engine.callLogStore.todayStats(System.currentTimeMillis()),
                    daily = engine.callLogStore.dailyStats(System.currentTimeMillis()),
                    total = engine.callLogStore.totalStats(),
                    providers = engine.providers(),
                    providerSettings = engine.allProviderSettings(),
                    accounts = engine.accounts(),
                    customProviders = engine.settingsRepository.loadCustomProviders(),
                    calls = engine.callLogStore.list(),
                    logs = engine.requestLog.lines(),
                    settings = engine.settings(),
                    proxy = engine.proxySettings(),
                    i996 = engine.i996Settings(),
                    i996Status = engine.i996Status(),
                    keepAlive = KeepAlive.status(app),
                    security = engine.securitySettings(),
                    intentRouter = engine.intentRouterSettings(),
                    evidences = engine.sanitizer.evidenceList(),
                    promptRewriteEvidences = engine.promptRewriteEvidences(),
                    sanitizerRulesCount = engine.sanitizer.currentRulesCount(),
                    modelExposure = engine.modelExposureSettings(),
                    failover = engine.failoverSettings(),
                    overlayKeepAlive = dev.aigw.app.data.KeepAlivePrefs.overlayEnabled(engine.store()),
                    autoStart = dev.aigw.app.data.KeepAlivePrefs.autoStartEnabled(engine.store()),
                    bgAutoStart = dev.aigw.app.data.KeepAlivePrefs.bgAutoStartEnabled(engine.store()),
                    // 与能力相与：Android 11 以下没有运行期接口，开关不该显示为「已开」
                    hideRecents = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                        dev.aigw.app.data.KeepAlivePrefs.hideRecentsEnabled(engine.store()),
                    // 与自动签到调度器同一判据：按供应商逐一比对周期内的签到记录。
                    // 用全局 key（isCheckedToday）永远读不到 markChecked(scope=providerId) 写下的值，
                    // 按钮会一直显示「批量签到」，与实际状态不符。
                    checkedInToday = runCatching { engine.allCheckinTargetsDone() }.getOrDefault(false),
                    checkinStatusText = engine.autoCheckinPrefs.lastResultParsed().second,
                )
            }
            _state.value = _state.value.copy(
                running = snapshot.running,
                port = snapshot.port,
                localUrl = snapshot.localUrl,
                lanUrls = snapshot.lanUrls,
                pool = snapshot.pool,
                today = snapshot.today,
                daily = snapshot.daily,
                total = snapshot.total,
                providers = snapshot.providers,
                providerSettings = snapshot.providerSettings,
                accounts = snapshot.accounts,
                customProviders = snapshot.customProviders,
                calls = snapshot.calls,
                checkinRecords = engine.checkinLog.all(),
                doubaoAccounts = engine.doubaoAccounts.all(),
                logs = snapshot.logs,
                settings = snapshot.settings,
                proxy = snapshot.proxy,
                i996 = snapshot.i996,
                i996Status = snapshot.i996Status,
                keepAlive = snapshot.keepAlive,
                security = snapshot.security,
                intentRouter = snapshot.intentRouter,
                evidences = snapshot.evidences,
                promptRewriteEvidences = snapshot.promptRewriteEvidences,
                sanitizerRulesCount = snapshot.sanitizerRulesCount,
                modelExposure = snapshot.modelExposure,
                failover = snapshot.failover,
                overlayKeepAlive = snapshot.overlayKeepAlive,
                autoStart = snapshot.autoStart,
                bgAutoStart = snapshot.bgAutoStart,
                hideRecents = snapshot.hideRecents,
                checkedInToday = snapshot.checkedInToday,
                checkinStatusText = snapshot.checkinStatusText,
            )
        }
    }

    /**
     * 只刷新记录（调用记录 + 请求日志）。
     *
     * 供「记录」页的定时轮询用：那里每 5 秒刷一次，没必要顺带枚举局域网、
     * 复制账号池状态与设置（这些都是低频变化的数据）。
     */
    fun refreshRecords() {
        viewModelScope.launch {
            val (calls, logs) = withContext(Dispatchers.IO) {
                engine.callLogStore.list() to engine.requestLog.lines()
            }
            val current = _state.value
            // 记录页每 5 秒轮询一次：内容没变就不赋值。CallRecord 带大段请求/响应原文，
            // 整体 equals 在主线程上是 O(总字符数) 的开销。
            if (calls.size == current.calls.size && logs.size == current.logs.size &&
                calls.firstOrNull()?.id == current.calls.firstOrNull()?.id &&
                // 用 seq（单调自增）而不是时间戳：同一毫秒内的多条新日志时间戳相同，会漏刷一轮
                logs.firstOrNull()?.seq == current.logs.firstOrNull()?.seq
            ) {
                return@launch
            }
            _state.value = current.copy(calls = calls, logs = logs)
        }
    }

    /**
     * 单独刷新存储占用（用量统计页展示用）。
     *
     * 刻意不放在 [refresh] 里：它要扫全部加密存储键并遍历缓存目录，代价高，
     * 而记录页每 5 秒就会调一次 refresh。
     */
    fun refreshStorage() {
        viewModelScope.launch {
            val (report, count) = withContext(Dispatchers.IO) {
                engine.storageReport() to engine.callLogStore.storedCount()
            }
            _state.value = _state.value.copy(storage = report, storedCalls = count)
        }
    }

    fun refreshModels(silent: Boolean = false, forceRefresh: Boolean = false) {
        val gen = ++modelsGeneration
        modelsFetchedAt = System.currentTimeMillis()
        viewModelScope.launch {
            // 已有目录可展示时降级为静默：旧数据立即可见，新数据分批到货逐组替换，不弹全屏 busy
            val quiet = silent || _state.value.models.isNotEmpty()
            if (!quiet) _state.value = _state.value.copy(busy = "正在拉取模型目录")
            val participants = withContext(Dispatchers.IO) {
                engine.providers().filter { it.enabled }.map { it.id }
            }
            if (gen != modelsGeneration) return@launch
            _state.value = _state.value.copy(
                modelsLoading = true,
                modelsError = "",
                modelLoadStates = participants.associateWith { ModelLoadState.Loading as ModelLoadState },
            )
            val (catalog, error) = withContext(Dispatchers.IO) {
                runCatching {
                    engine.modelsStreaming(forceRefresh = forceRefresh) { chunk ->
                        viewModelScope.launch {
                            if (gen == modelsGeneration) applyModelsChunk(chunk)
                        }
                    }
                }.fold(
                    { it to "" },
                    { ModelsCatalog(emptyList()) to (it.message ?: "拉取失败") },
                )
            }
            if (gen != modelsGeneration) return@launch
            // 全部完成后用最终聚合覆盖：失败供应商的旧条目随之清除（与整体刷新语义一致）。
            // ★ 唯一的例外：整轮结果为空时不能覆盖 —— 那多半是全部供应商都失败（无账号、
            //   上游故障、断网），覆盖等于把界面上原有的目录（含冷启动回填的快照）清成 0 个，
            //   用户看到的就是「模型列表空了」。此时保留旧列表，只报错。
            val providerError = catalog.failures.entries.joinToString("；") { "${it.key}：${it.value}" }
            val keepOld = catalog.models.isEmpty()
            if (keepOld) {
                // ★ 只有真的「有东西失败」才报错。全空但没有任何 failure（例如账号全清、
                //   所有供应商都还没登录）属于正常状态，不该在模型页顶一条红色报错。
                val realError = listOf(error, providerError).filter { it.isNotEmpty() }.joinToString("；")
                val hasModelsToKeep = _state.value.models.isNotEmpty()
                _state.value = _state.value.copy(
                    modelsLoading = false,
                    modelsError = when {
                        realError.isNotEmpty() -> realError
                        hasModelsToKeep -> "本次没有取到任何模型，先显示上次的列表"
                        else -> ""
                    },
                    busy = if (quiet) _state.value.busy else "",
                )
                pruneStaleExposure(catalog.models)
                return@launch
            }
            _state.value = _state.value.copy(
                models = catalog.models,
                modelsLoading = false,
                modelsError = listOf(error, providerError).filter { it.isNotEmpty() }.joinToString("；"),
                busy = if (quiet) _state.value.busy else "",
            )
            // 全量成功后落盘快照：下次冷启动直接有内容可用
            if (catalog.models.isNotEmpty()) {
                withContext(Dispatchers.IO) {
                    runCatching { ModelSnapshotStore.save(engine.store(), catalog.models, force = true) }
                }
            }
            // 清名单要读写加密存储（同步落盘），放到 IO 线程，避免主线程卡帧
            pruneStaleExposure(catalog.models)
        }
    }

    /**
     * 清掉开放名单里远端已不存在的模型。
     *
     * 只处理「本轮真的拉到了模型」的前缀：拉不到（无账号、上游临时故障）时目录可能只是暂时取不到，
     * 不能凭此抹掉用户的勾选。
     */
    private suspend fun pruneStaleExposure(live: List<RoutedModel>) {
        if (live.isEmpty()) return
        val current = engine.modelExposureSettings()
        if (current.exposed.isEmpty()) return
        val liveIds = live.map { it.fullId }.toSet()
        val prefixes = live.map { it.routePrefix }.toSet()
        val stale = current.exposed.filter { it.substringBefore('/') in prefixes && it !in liveIds }
        if (stale.isEmpty()) return
        // 同步落盘（加密存储 commit），必须在 IO 线程
        withContext(Dispatchers.IO) {
            engine.updateModelExposure(current.copy(exposed = current.exposed - stale.toSet()))
        }
        _state.value = _state.value.copy(modelExposure = engine.modelExposureSettings())
    }

    /**
     * 进入模型页时首次拉取：本次进程内还没拉过才拉，之后进入不再自动重拉。
     *
     * 模型目录只在「首次进入模型页」与「手动刷新」时更新，避免每次切页都打上游。
     */
    fun ensureModelsLoaded() {
        // 正在拉的时候不要叠加：模型页每次进入都会调本方法，连点几下会同时起多轮
        if (_state.value.modelsLoading) return
        // 两条触发条件缺一不可：
        //   1. 本次进程还没拉过（modelsFetchedAt == 0）
        //   2. 列表为空 —— 上一轮可能整体失败（无账号、上游故障、超时），
        //      此时 modelsFetchedAt 已被置位，只靠第 1 条会导致「空着也不重拉」，
        //      用户必须手动点刷新，看上去就是「模型列表空了」。
        if (modelsFetchedAt == 0L || _state.value.models.isEmpty()) refreshModels()
    }

    /**
     * 流式增量：把一个供应商就绪的目录合并进 state（已在主线程串行执行，替换该供应商旧条目）。
     *
     * 顺带落盘快照：某个供应商超时会让整轮等不到「全部完成」，那样一条都不存，
     * 下次启动又是空的。这里到货即存，保证「有多少存多少」。
     */
    private fun applyModelsChunk(chunk: ProviderModelsChunk) {
        val current = _state.value
        val states = current.modelLoadStates.toMutableMap()
        val failure = chunk.error
        states[chunk.providerId] =
            if (failure != null) ModelLoadState.Failed(failure) else ModelLoadState.Done(chunk.models.size)
        val merged = current.models.filter { it.providerId != chunk.providerId } + chunk.models
        _state.value = current.copy(models = merged, modelLoadStates = states)
        if (chunk.models.isNotEmpty()) {
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { ModelSnapshotStore.save(engine.store(), merged) }
            }
        }
    }

    /** 对指定模型执行一次轻量连通性与延迟探测。 */
    fun testModel(routedModel: RoutedModel) {
        val fullId = routedModel.fullId
        val current = _state.value.modelTestLatencies.toMutableMap()
        current[fullId] = ModelTestStatus.Testing
        _state.value = _state.value.copy(modelTestLatencies = current)

        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                engine.probeModelLatency(routedModel.providerId, routedModel.model.id, routedModel.region, routedModel.channel)
            }
            val updated = _state.value.modelTestLatencies.toMutableMap()
            updated[fullId] = if (result.latencyMs > 0) {
                ModelTestStatus.Success(result.latencyMs)
            } else {
                ModelTestStatus.Failed(result.error.ifEmpty { "连接失败" })
            }
            _state.value = _state.value.copy(modelTestLatencies = updated)
        }
    }

    // ------------------------------------------------------------------ 模型开放名单

    fun modelExposure(): ModelExposureSettings = engine.modelExposureSettings()

    fun updateModelExposure(updated: ModelExposureSettings) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { engine.updateModelExposure(updated) }
            _state.value = _state.value.copy(modelExposure = updated)
        }
    }

    /** 单个模型勾选/取消勾选。 */
    fun toggleModelExposed(fullId: String, checked: Boolean) {
        val current = engine.modelExposureSettings()
        val exposed = current.exposed.toMutableSet()
        if (checked) exposed.add(fullId) else exposed.remove(fullId)
        updateModelExposure(current.copy(exposed = exposed))
    }

    /** 按分组（routePrefix）批量勾选/取消勾选当前已加载的模型。 */
    fun toggleGroupExposed(routePrefix: String, checked: Boolean) {
        val current = engine.modelExposureSettings()
        val exposed = current.exposed.toMutableSet()
        val groupIds = _state.value.models.filter { it.routePrefix == routePrefix }.map { it.fullId }
        if (checked) exposed.addAll(groupIds) else exposed.removeAll(groupIds.toSet())
        updateModelExposure(current.copy(exposed = exposed))
    }

    fun consumeNotice() {
        _state.value = _state.value.copy(notice = "")
    }

    /** 直接弹一条提示（供 UI 组件上报本地错误）。 */
    fun notice(message: String) {
        _state.value = _state.value.copy(notice = message)
    }

    // ------------------------------------------------------------------ 服务

    fun startGateway() {
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = "正在启动服务")
            // ★ 先落「用户要它开着」，再起服务：
            //   服务里会根据这个状态决定 START_STICKY / NOT_STICKY，
            //   晚写就会让「首次开启」的这次运行退化成「进程被回收后不自恢复」。
            withContext(Dispatchers.IO) { GatewayIntent.markRunning(app, true) }
            // 先拉前台服务再启动引擎：startForegroundService 立即弹出通知，
            // engine.start() 幂等（server != null 直接返回），Service 里会再调一次兑底。
            // 后台起前台服务在部分 ROM 上会抛异常，包起来：失败也不影响引擎启动。
            runCatching {
                ContextCompat.startForegroundService(app, Intent(app, GatewayService::class.java))
            }
            val error = withContext(Dispatchers.IO) {
                runCatching { engine.start() }.exceptionOrNull()?.let { it.message ?: "启动失败" }
            }
            _state.value = _state.value.copy(busy = "")
            if (error != null) {
                // 引擎没起来就撤掉前台通知，避免「通知说运行中、端口没人听」
                app.stopService(Intent(app, GatewayService::class.java))
                _state.value = _state.value.copy(notice = "启动失败：$error")
            } else {
                // 记住「用户要它开着」：开机自启 / Root 守护据此恢复，而不是无条件拉起
                withContext(Dispatchers.IO) { GatewayIntent.markRunning(app, true) }
            }
            refresh()
            requestTileUpdate()
        }
    }

    fun stopGateway() {
        viewModelScope.launch {
            // 先落盘「用户主动停止」：守护脚本看到标记没了才不会在 20 秒后把它拉回来
            withContext(Dispatchers.IO) { GatewayIntent.markRunning(app, false) }
            withContext(Dispatchers.IO) { engine.stop() }
            app.stopService(Intent(app, GatewayService::class.java))
            _state.value = _state.value.copy(notice = "服务已停止")
            refresh()
            requestTileUpdate()
        }
    }

    /** App 内启停后让控制中心磁贴同步状态。 */
    private fun requestTileUpdate() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            TileService.requestListeningState(
                app,
                ComponentName(app, GatewayTileService::class.java),
            )
        }
    }

    // ------------------------------------------------------------------ 设置

    /**
     * 保存网关设置。
     *
     * ★ 端口 / 是否监听局域网这两项只在 start() 时生效：改完不重启的话，
     * 界面和 /v1/credits 显示的是新端口，实际仍在监听旧的 ——
     * 客户端按新端口去连必然连不上，用户只会看到「网关明明在跑却连不通」。
     * 所以这里检测到这两项变化且网关正在运行时，自动重启一次。
     */
    fun updateSettings(updated: GatewaySettings) {
        // 安全要求（2026-12-20）：API Key 必填；留空保存时自动随机生成（tyd- 前缀 32 位）
        val autoKey = updated.apiKey.isBlank()
        val fixed = if (autoKey) updated.copy(apiKey = dev.aigw.core.gateway.ApiKeys.random()) else updated
        viewModelScope.launch {
            val before = withContext(Dispatchers.IO) { engine.settings() }
            // 引擎内部做互斥联动与安全兜底，返回真正生效的设置：
            //  - 开局域网监听但未设 Key → 拒绝并保持只本机
            //  - 开局域网监听且仍开着无 Key 调用 → 联动关闭无 Key 调用
            //  - 打开无 Key 调用 → 联动关闭局域网监听
            val applied = withContext(Dispatchers.IO) { engine.updateSettings(fixed) }
            val deniedLan = fixed.exposeLan && !applied.exposeLan
            val needRestart = before.port != applied.port || before.exposeLan != applied.exposeLan
            val restarting = needRestart && engine.isRunning()
            if (restarting) {
                withContext(Dispatchers.IO) {
                    engine.stop()
                    runCatching { engine.start() }
                }
            }
            val notice = when {
                autoKey -> "API Key 已自动生成并保存"
                deniedLan && fixed.apiKey.isBlank() -> "开启局域网监听前先设置 API Key（已保持仅本机）"
                deniedLan -> "已开启局域网监听，自动关闭了「无 Key 调用」；再点一次可开启"
                fixed.allowNoKey && before.exposeLan && !applied.exposeLan -> "已打开「无 Key 调用」，自动关闭了局域网监听"
                restarting -> "设置已保存，网关已按新配置重启"
                else -> ""
            }
            _state.value = _state.value.copy(notice = notice)
            refresh()
        }
    }

    fun updateSecuritySettings(updated: dev.aigw.core.security.SecuritySettings) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { engine.updateSecuritySettings(updated) }
            refresh()
        }
    }

    fun updateFailoverSettings(updated: dev.aigw.core.failover.ModelFailoverSettings) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { engine.updateFailoverSettings(updated) }
            refresh()
        }
    }

    /**
     * 开关「悬浮窗保活」：落盘后立即生效。
     *
     * 悬浮窗只在**网关服务运行时**显示（它服务于保活，网关没跑时没有意义）；
     * 未启动时只记开关，下次启动网关时由前台服务拉起。
     */
    fun setOverlayKeepAlive(enabled: Boolean) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { dev.aigw.app.data.KeepAlivePrefs.setOverlayEnabled(engine.store(), enabled) }
            if (enabled) {
                if (!engine.isRunning()) {
                    notice("已开启，悬浮窗将在网关服务启动后显示")
                } else {
                    val label = "网关 ${engine.settings().port}"
                    val shown = dev.aigw.app.service.FloatingKeepAlive.show(app, label)
                    notice(
                        if (shown) "悬浮窗保活已开启"
                        else "已开启，但缺少「显示在其他应用上层」权限，请在上方授权",
                    )
                }
            } else {
                dev.aigw.app.service.FloatingKeepAlive.hide(app)
                notice("悬浮窗保活已关闭")
            }
            refresh()
        }
    }

    /**
     * 开关「开机自启」：落盘后由 BootReceiver 在系统启动时读取并拉起服务。
     *
     * 注意：开关只写自己的存储，真正的自启还需要系统「自启动」白名单放行
     * （国产 ROM 默认拦截），所以这里同时提示去厂商后台设置里放行。
     */
    /** 开关「后台自动开启」：落盘后 BackgroundAutoStart 实时读取，下一轮后台即按新值判断。 */
    fun setBgAutoStart(enabled: Boolean) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                dev.aigw.app.data.KeepAlivePrefs.setBgAutoStartEnabled(engine.store(), enabled)
            }
            notice(if (enabled) "后台自动开启已打开（退到后台 1 分钟后生效）" else "后台自动开启已关闭")
            refresh()
        }
    }

    fun setAutoStart(enabled: Boolean) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                dev.aigw.app.data.KeepAlivePrefs.setAutoStartEnabled(engine.store(), enabled)
            }
            notice(if (enabled) "开机自启已开启（需系统自启动白名单放行）" else "开机自启已关闭")
            refresh()
        }
    }

    /**
     * 开关「隐藏多任务」：落盘后立即生效。
     *
     * 不做「立即移除」——用户此刻就在应用里看这个开关，把自己从最近任务里踢掉
     * 会让系统把当前任务也结束掉。真正的移除发生在下次退到后台时。
     */
    fun setHideRecents(enabled: Boolean) {
        // Android 11 以下没有「运行期把任务排除出最近列表」的公开 API，
        // 只有清单里的静态属性。这里直接告知用户，别让开关看着打开却毫无效果。
        if (enabled && Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            notice("当前系统不支持隐藏多任务（需 Android 11 及以上）")
            return
        }
        viewModelScope.launch {
            withContext(Dispatchers.IO) { dev.aigw.app.data.KeepAlivePrefs.setHideRecentsEnabled(engine.store(), enabled) }
            // 立即同步标记，无需等下次退后台（只改标记，不销毁任务）
            runCatching { dev.aigw.app.service.HideRecents.syncNow(app, enabled) }
            notice(if (enabled) "已开启，本应用不再出现在最近任务列表" else "隐藏多任务已关闭")
            refresh()
        }
    }

    // ------------------------------------------------------------------ Root 守护





    /** 自检是否正在进行（防止 3 秒轮询叠出多轮）。 */
    @Volatile
    private var rootKeeperChecking = false

    /** 只刷新「网关是否在运行」这一个字段（磁贴/守护可能在后台改了它）。 */
    fun refreshRunning() {
        val running = runCatching { engine.isRunning() }.getOrDefault(_state.value.running)
        if (running != _state.value.running) {
            _state.value = _state.value.copy(running = running)
        }
    }

    /** 轻量刷新内网穿透状态（不重扫账号/记录）。 */
    fun refreshI996Status() {
        val st = runCatching { engine.i996Status() }.getOrNull() ?: return
        val cur = _state.value
        if (st != cur.i996Status) _state.value = cur.copy(i996Status = st)
    }









    // ------------------------------------------------------------------ Shizuku 增强









    /**
     * 授权返回后重新应用悬浮窗：仅在网关服务运行时补显示（开关开着且未在显示）。
     */
    fun reapplyOverlayIfEnabled() {
        if (!engine.isRunning()) return
        if (!dev.aigw.app.data.KeepAlivePrefs.overlayEnabled(engine.store())) return
        if (dev.aigw.app.service.FloatingKeepAlive.isShowing()) return
        dev.aigw.app.service.FloatingKeepAlive.show(app, "网关 ${engine.settings().port}")
    }

    /** 重新加载反审核脱敏处理链。 */
    fun reloadSanitizerPipeline() = action {
        val count = engine.reloadSanitizerPipeline()
        "处理链已重载，生效规则数：$count"
    }

    /** 清空出网取证流水。 */
    fun clearEvidences() {
        engine.sanitizer.clearEvidence()
        _state.value = _state.value.copy(evidences = emptyList())
    }

    fun clearPromptRewriteEvidences() {
        engine.clearPromptRewriteEvidences()
        _state.value = _state.value.copy(promptRewriteEvidences = emptyList())
    }

    fun togglePromptRewritePreset(setName: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { engine.togglePromptRewritePreset(setName) }
            refresh()
        }
    }

    fun addPromptRewriteRule(name: String, pattern: String, replacement: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { engine.addPromptRewriteRule(name, pattern, replacement) }
            refresh()
        }
    }

    fun removePromptRewriteRule(rule: dev.aigw.core.security.PromptRule) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { engine.removePromptRewriteRule(rule) }
            refresh()
        }
    }

    fun setDynamicColor(enabled: Boolean) {
        _state.value = _state.value.copy(dynamicColor = enabled)
        viewModelScope.launch { withContext(Dispatchers.IO) { appearance.setDynamicColor(enabled) } }
    }

    /** 切换明暗模式（立即生效并落盘）。 */
    fun setThemeMode(mode: ThemeMode) {
        _state.value = _state.value.copy(themeMode = mode)
        viewModelScope.launch { withContext(Dispatchers.IO) { appearance.setThemeMode(mode) } }
    }

    /** 切换悬浮底栏（立即生效并落盘）。 */
    fun setFloatingNavBar(enabled: Boolean) {
        _state.value = _state.value.copy(floatingNavBar = enabled)
        viewModelScope.launch { withContext(Dispatchers.IO) { appearance.setFloatingNavBar(enabled) } }
    }

    /** 请求改写中间件最近一次失败信息（键为中间件 id）。 */
    fun middlewareFailures(): Map<String, String> = engine.middleware().failures()

    /** 保存请求改写设置（立即重建中间件链）。 */
    fun updateMiddleware(settings: dev.aigw.core.gateway.MiddlewareSettings) {
        _state.value = _state.value.copy(middleware = settings)
        viewModelScope.launch {
            withContext(Dispatchers.IO) { engine.saveMiddlewareSettings(settings) }
            notice(if (settings.isActive) "请求改写已生效" else "请求改写已关闭")
        }
    }

    /** 保存意图路由设置（立即生效；开关打开时 /v1/models 会多列一个 auto 模型）。 */
    fun updateIntentRouter(settings: dev.aigw.core.gateway.IntentRouterSettings) {
        _state.value = _state.value.copy(intentRouter = settings)
        viewModelScope.launch {
            withContext(Dispatchers.IO) { engine.saveIntentRouterSettings(settings) }
            notice(if (settings.isActive) "意图路由已开启：客户端选 auto 即可" else "意图路由已关闭")
        }
    }

    /** 设置页面底色；[hex] 为 null 表示清除覆盖（恢复默认底色）。 */
    fun setBackgroundOverride(hex: String?) {
        if (hex == null) {
            _state.value = _state.value.copy(backgroundOverride = null)
            viewModelScope.launch { withContext(Dispatchers.IO) { appearance.setBackgroundHex(null) } }
            return
        }
        val parsed = parseHexColor(hex)
        if (parsed == null) {
            notice("颜色代码需要是 #RRGGBB 格式")
            return
        }
        _state.value = _state.value.copy(backgroundOverride = parsed)
        val code = formatHex(parsed)
        viewModelScope.launch { withContext(Dispatchers.IO) { appearance.setBackgroundHex(code) } }
    }

    /**
     * 设置金色渐变两端；任一非法则整组忽略并提示。
     *
     * 界面状态立即更新（取色拖动时每帧都会调用），落盘走 300ms 去抖：
     * 加密存储的写入是同步阻塞的，逐帧落盘会让拖动明显掉帧。
     */
    fun setGoldColors(startHex: String, endHex: String) {
        val start = parseHexColor(startHex)
        val end = parseHexColor(endHex)
        if (start == null || end == null) {
            notice("颜色代码需要是 #RRGGBB 格式")
            return
        }
        _state.value = _state.value.copy(goldStart = start, goldEnd = end)
        val startCode = formatHex(start)
        val endCode = formatHex(end)
        persistAppearanceJob?.cancel()
        persistAppearanceJob = viewModelScope.launch {
            delay(GOLD_PERSIST_DEBOUNCE_MS)
            withContext(Dispatchers.IO) {
                appearance.setGoldStartHex(startCode)
                appearance.setGoldEndHex(endCode)
            }
        }
    }

    /** 恢复默认外观（明暗模式、页面底色、金色渐变）。 */
    fun resetAppearance() {
        persistAppearanceJob?.cancel()
        _state.value = _state.value.copy(
            themeMode = ThemeMode.System,
            backgroundOverride = null,
            goldStart = defaultAppColors.goldStart,
            goldEnd = defaultAppColors.goldEnd,
        )
        viewModelScope.launch {
            withContext(Dispatchers.IO) { appearance.reset() }
            _state.value = _state.value.copy(notice = "外观主题已恢复默认")
        }
    }

    fun providerSettings(providerId: String): ProviderSettings = engine.providerSettings(providerId)

    fun updateProviderSettings(providerId: String, settings: ProviderSettings) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { engine.updateProviderSettings(providerId, settings) }
            refresh()
        }
    }

    // ------------------------------------------------------------------ 登录

    /**
     * 设备授权的区域感知版本（WorkBuddy）：先把区域同步写进供应商设置，
     * 引擎开登录页时才能读到正确的端点（cn=copilot.tencent.com / global=workbuddy.ai）。
     */
    fun beginDeviceLogin(providerId: String, region: String) {
        val settings = providerSettings(providerId)
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                engine.updateProviderSettings(providerId, settings.copy(options = settings.options + ("region" to region)))
            }
        }
        beginBrowserLogin(providerId, region)
    }

    /** 用户在内置 WebView 里完成设备授权后关闭窗口，用**同一个** state 起轮询。 */
    fun startDevicePollAfterInApp(providerId: String, region: String, state: String) {
        if (state.isEmpty()) return
        pollDeviceLogin(providerId, state, region)
    }

    fun providerOption(providerId: String, key: String, fallback: String = ""): String =
        providerSettings(providerId).option(key, fallback)

    fun updateProviderOption(providerId: String, key: String, value: String) {
        val settings = providerSettings(providerId)
        updateProviderSettings(providerId, settings.copy(options = settings.options + (key to value)))
    }

    /**
     * 打开系统浏览器完成登录（Trae / Antigravity / WorkBuddy）。
     *
     * 网关会在本地临时监听回调端口（Trae 51120、Antigravity 51121），
     * 浏览器完成登录后由网关接住回调并落池；WorkBuddy 没有本地回调，
     * 返回轮询用的 state，由 [pollDeviceLogin] 换取 token。
     */
    /**
     * 开始浏览器登录：先向引擎要票据，再**让用户选一个浏览器**打开。
     *
     * 选浏览器不是偏好问题——多个同上游账号在同一个浏览器里登录会互相顶掉，
     * 每个账号换一个浏览器就能各自保留 Cookie，不用反复退出重登。
     */
    fun beginBrowserLogin(providerId: String, region: String = "") {
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = "正在准备登录")
            val result = withContext(Dispatchers.IO) {
                runCatching { engine.beginBrowserLogin(providerId, region) }
            }
            _state.value = _state.value.copy(busy = "")
            result.fold(
                onSuccess = { ticket ->
                    // 交给界面弹选择框；用户选完调 launchLoginIn(browser)
                    _state.value = _state.value.copy(
                        pendingLogin = PendingLogin(
                            providerId = providerId,
                            url = ticket.loginUrl,
                            pollState = ticket.pollState,
                            region = ticket.region,
                        ),
                    )
                },
                onFailure = { _state.value = _state.value.copy(notice = it.message ?: "打开登录页失败") },
            )
        }
    }

    /**
     * 内置 WebView 登录：拿到要加载的 URL 与拦截前缀后交给界面拉起 WebView。
     *
     * 与 [beginBrowserLogin] 并列：那条路交给系统浏览器并监听本地端口，
     * 遇到禁止访问 127.0.0.1 的浏览器（Alook）就只能停在空白页。
     */
    fun inAppLoginTarget(
        providerId: String,
        region: String = "",
        onReady: (dev.aigw.core.gateway.InAppLoginTarget) -> Unit,
    ) {
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = "正在准备登录")
            val result = withContext(Dispatchers.IO) {
                runCatching { engine.inAppLoginTarget(providerId, region) }
            }
            _state.value = _state.value.copy(busy = "")
            result.fold(
                onSuccess = onReady,
                onFailure = { _state.value = _state.value.copy(notice = it.message ?: "无法开始登录") },
            )
        }
    }

    /** 应用内登录窗口标题（按供应商给名字）。 */
    fun inAppLoginTitle(providerId: String): String =
        runCatching { engine.inAppLoginTitle(providerId) }.getOrDefault("登录")

    /** 内置 WebView 截到回调后换 token 并入库。 */
    fun completeInAppLogin(
        target: dev.aigw.core.gateway.InAppLoginTarget,
        callbackUrl: String,
    ) {
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = "正在添加账号")
            val outcome = withContext(Dispatchers.IO) {
                engine.completeInAppLogin(target, callbackUrl)
            }
            _state.value = _state.value.copy(busy = "")
            _state.value = _state.value.copy(
                notice = if (outcome.ok) {
                    "已添加账号：${outcome.nickname.ifEmpty { outcome.uid }}"
                } else {
                    outcome.error.ifEmpty { "登录失败" }
                },
            )
            refreshAllCredits()
        }
    }

    /** 用户在浏览器选择框里选定之后真正打开登录页。 */    fun launchLoginIn(browserPackage: String) {
        val pending = _state.value.pendingLogin ?: return
        _state.value = _state.value.copy(pendingLogin = null)
        if (!BrowserLauncher.open(app, pending.url, browserPackage)) {
            _state.value = _state.value.copy(notice = "没有可用的浏览器，无法打开登录页")
            return
        }
        // 纯跳转（申请 Key 等）没有轮询票据，打开就结束
        if (pending.providerId.isEmpty()) return
        if (pending.pollState.isNotEmpty()) {
            // 用票据自带的区域轮询：授权页创建在哪个区域，就只能在该区域查这个 state
            pollDeviceLogin(pending.providerId, pending.pollState, pending.region)
        } else {
            _state.value = _state.value.copy(notice = "已在浏览器打开登录页，完成后会自动添加账号")
        }
    }

    fun dismissPendingLogin() {
        _state.value = _state.value.copy(pendingLogin = null)
    }

    /**
     * 纯跳转（申请 API Key、看文档等）：也弹浏览器选择。
     *
     * 这类页面通常要登录上游账号，同一上游多个账号同样需要浏览器隔离，
     * 所以和登录流程共用一套选择框，而不是直接丢给系统默认浏览器。
     */
    fun openUrlWithChoice(url: String) {
        _state.value = _state.value.copy(
            pendingLogin = PendingLogin(
                providerId = "",
                url = url,
                pollState = "",
                region = "",
            ),
        )
    }

    /** 用偏好浏览器打开；未指定时走系统默认。 */
    private fun openBrowser(url: String): Boolean =
        BrowserLauncher.open(app, url, _state.value.settings.browserPackage)

    /**
     * 设备授权（WorkBuddy）：浏览器里登录完成后轮询换取 token，最长 5 分钟。
     */
    fun pollDeviceLogin(providerId: String, state: String, region: String = "") {
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = "等待授权完成")
            val deadline = System.currentTimeMillis() + 5 * 60 * 1000
            var message = "授权超时，请重试"
            while (System.currentTimeMillis() < deadline) {
                val poll = withContext(Dispatchers.IO) { engine.pollDeviceAuth(providerId, state, region) }
                when (poll) {
                    is DeviceAuthPoll.Pending -> delay(3_000)
                    is DeviceAuthPoll.Success -> {
                        _state.value = _state.value.copy(busy = "", notice = "登录成功：${poll.account.nickname.ifEmpty { poll.account.uid }}")
                        // 登录已成功：后续刷新即使抛异常也不该把 App 带走（它在主线程协程里）
                        runCatching { refresh() }
                        return@launch
                    }
                    is DeviceAuthPoll.Failed -> {
                        message = poll.error
                        break
                    }
                }
            }
            _state.value = _state.value.copy(busy = "", notice = message)
            refresh()
        }
    }

    /** 用当前填写的地址与 Key 拉取模型列表（新建供应商时还没保存也能用）。 */
    fun fetchCustomModels(baseUrl: String, apiKey: String, onResult: (List<String>, String) -> Unit) {
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = "正在拉取模型")
            val result = withContext(Dispatchers.IO) {
                runCatching { CustomProvider.fetchModels(baseUrl, apiKey) }
            }
            _state.value = _state.value.copy(busy = "")
            result.fold(
                onSuccess = { models ->
                    if (models.isEmpty()) {
                        onResult(emptyList(), "没有拉到模型，检查接口地址与 API Key")
                    } else {
                        onResult(models, "")
                    }
                },
                onFailure = { onResult(emptyList(), it.message ?: "拉取失败") },
            )
        }
    }

    /** 发短信验证码（msgid 内部暂存）；[onResult] 回传错误信息（空串表示成功）。 */
    fun sendSmsCode(
        providerId: String,
        phone: String,
        ccode: String = "86",
        onResult: (String) -> Unit = {},
    ) {
        val remain = smsResendRemaining(providerId)
        if (remain > 0) {
            val message = "请 $remain 秒后再获取验证码"
            notice(message)
            onResult(message)
            return
        }
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = "正在发送验证码")
            val result = withContext(Dispatchers.IO) {
                runCatching { engine.sendSmsCode(providerId, phone, ccode.ifBlank { "86" }) }
            }
            _state.value = _state.value.copy(busy = "")
            result.fold(
                onSuccess = {
                    smsMsgIds[providerId] = it
                    smsResendAt[providerId] = System.currentTimeMillis() + SMS_RESEND_INTERVAL_MS
                    _state.value = _state.value.copy(notice = "验证码已发送")
                    onResult("")
                },
                onFailure = {
                    val message = it.message ?: "发送验证码失败"
                    _state.value = _state.value.copy(notice = message)
                    onResult(message)
                },
            )
        }
    }

    /** 距离下次可发送验证码还有多少秒（0 表示可以发）。 */
    fun smsResendRemaining(providerId: String): Int {
        val at = smsResendAt[providerId] ?: return 0
        val remain = (at - System.currentTimeMillis()) / 1000
        return remain.coerceAtLeast(0).toInt()
    }

    fun smsLogin(
        providerId: String,
        phone: String,
        code: String,
        ccode: String = "86",
        onResult: (String) -> Unit = {},
    ) {
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = "正在登录")
            val msgid = smsMsgIds[providerId].orEmpty()
            val outcome = withContext(Dispatchers.IO) {
                engine.completeSmsLogin(providerId, phone, code, msgid, ccode.ifBlank { "86" })
            }
            _state.value = _state.value.copy(busy = "", notice = noticeOf(outcome))
            onResult(if (outcome.ok) "" else outcome.error)
            refresh()
        }
    }

    /** 粘贴凭证导入（Trae 的凭证 JSON、自定义供应商的 API Key）。 */
    fun importCredentials(providerId: String, raw: String) {
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = "正在导入")
            val outcome = withContext(Dispatchers.IO) { engine.importAccountJson(providerId, raw) }
            _state.value = _state.value.copy(busy = "", notice = noticeOf(outcome))
            refresh()
        }
    }

    /** 添加自定义供应商账号：每个 key 一个账号，名称可选（默认用供应商名）；同时保存供应商的模型列表。 */
    fun addCustomAccount(providerId: String, nickname: String, apiKey: String, models: List<String>) = action {
        val key = apiKey.trim()
        if (key.isEmpty()) throw IllegalStateException("API Key 不能为空")
        val provider = engine.registry.get(providerId) as? CustomProvider
            ?: throw IllegalStateException("供应商不存在")
        val uid = CustomProvider.uidOf(key)
        if (engine.account(providerId, uid) != null) throw IllegalStateException("这个 API Key 已经添加过了")
        engine.addAccount(providerId, uid, nickname.trim().ifEmpty { provider.displayName }, CustomProvider.secretOf(key))
        saveCustomModels(providerId, models)
        "账号已添加"
    }

    /** 把模型列表写入供应商配置（供「添加账号」时一并保存）。 */
    private fun saveCustomModels(providerId: String, models: List<String>) {
        val repository = engine.settingsRepository
        if (repository.loadCustomProviders().none { it.providerId == providerId }) return
        repository.saveCustomProviders(
            repository.loadCustomProviders().map { if (it.providerId == providerId) it.copy(models = models) else it },
        )
        engine.reloadCustomProviders()
    }

    /** 修改自定义账号的 API Key。uid 由 key 派生，换了 key 就是另一个账号，所以整条挪过去。 */
    fun updateCustomAccountKey(providerId: String, uid: String, apiKey: String) = action {
        val key = apiKey.trim()
        if (key.isEmpty()) throw IllegalStateException("API Key 不能为空")
        val old = engine.account(providerId, uid) ?: throw IllegalStateException("账号不存在")
        val newUid = CustomProvider.uidOf(key)
        if (newUid == uid) {
            "API Key 没有变化"
        } else {
            if (engine.account(providerId, newUid) != null) throw IllegalStateException("这个 API Key 已经有账号了")
            // 先加新的再删旧的：addAccount 万一失败，旧账号还在，不至于把用户号搞丢。
            engine.addAccount(providerId, newUid, old.nickname.orEmpty(), CustomProvider.secretOf(key))
            engine.removeAccount(providerId, uid)
            "API Key 已更新"
        }
    }

    /** 保存自定义供应商的模型列表（账号卡里的「编辑模型列表」用它）。 */
    fun saveCustomModelsFromUi(providerId: String, models: List<String>) = action {
        saveCustomModels(providerId, models)
        "模型列表已保存（${models.size} 个）"
    }

    /** 修改账号显示名称。 */
    fun renameAccount(providerId: String, uid: String, nickname: String) = action {
        val account = engine.account(providerId, uid) ?: throw IllegalStateException("账号不存在")
        val name = nickname.trim()
        if (name.isEmpty()) throw IllegalStateException("名称不能为空")
        // 只改备注：不走 addAccount/upsert（那会清掉已停用状态）
        if (!engine.pool.setNickname(providerId, uid, name)) throw IllegalStateException("账号不存在")
        "名称已更新"
    }

    /** 读账号的 API Key（仅自定义供应商的凭证里有）。 */
    fun accountApiKey(providerId: String, uid: String): String {
        val account = engine.account(providerId, uid) ?: return ""
        return runCatching {
            com.google.gson.JsonParser.parseString(account.secret).asJsonObject.get("apiKey")?.asString.orEmpty()
        }.getOrDefault("")
    }

    /** 读自定义供应商已保存的模型列表。 */
    fun customModels(providerId: String): List<String> {
        val provider = engine.registry.get(providerId) as? CustomProvider ?: return emptyList()
        return provider.savedModels()
    }

    /** 读自定义供应商的接口地址。 */
    fun customBaseUrl(providerId: String): String {
        val provider = engine.registry.get(providerId) as? CustomProvider ?: return ""
        return provider.baseUrl
    }

    private fun noticeOf(outcome: LoginOutcome): String =
        if (outcome.ok) "登录成功：${outcome.nickname.ifEmpty { outcome.uid }}" else "失败：${outcome.error}"

    // ------------------------------------------------------------------ 账号

    /**
     * 调整账号使用顺序（上移/下移一位）。
     *
     * 已在顶部/底部时**静默返回**而不是报错：这两个按钮常点，
     * 弹一句「已经在最前面」只是噪音，界面本身已经能看出位置。
     */
    fun moveAccountPriority(providerId: String, uid: String, up: Boolean) {
        viewModelScope.launch {
            val moved = withContext(Dispatchers.IO) {
                engine.moveAccountPriority(providerId, uid, up)
            }
            if (moved) refresh()
        }
    }

    fun setAccountEnabled(providerId: String, uid: String, enabled: Boolean) = action {
        engine.setAccountEnabled(providerId, uid, enabled)
        if (enabled) "已启用该账号" else "已停用该账号"
    }

    fun removeAccount(providerId: String, uid: String) = action {
        if (!engine.removeAccount(providerId, uid)) throw IllegalStateException("账号不存在")
        "账号已删除"
    }

    // ------------------------------------------------------------------ 账号导入导出

    /** 导出选中账号的 JSON（含明文凭证）；空集合表示全部。 */
    fun exportAccountsJson(selection: Set<String>): String = engine.exportAccounts(selection)

    /** 解析导出内容（只读），供导入前预览；格式不对抛错，消息可直接展示。 */
    fun parseAccountTransfer(json: String) = engine.parseAccountTransfer(json)

    /** 导入勾选的账号；返回逐条结果。 */
    fun importAccountsJson(json: String, selection: Set<String>, overwrite: Boolean) =
        engine.importAccounts(json, overwrite, selection)

    /**
     * 刷新额度；uid 为空表示刷新该供应商的全部账号。
     *
     * 单账号与「某个供应商全部账号」都可能从供应商详情页这类没有批量结果面板的页面触发，
     * 所以走提示（notice）而不是结果面板；全局的「刷新全部额度」才走 [runBatch]（首页/任务中心有面板）。
     */
    fun refreshCredits(providerId: String, uid: String?) {
        if (uid != null) {
            action {
                val result = engine.refreshCredits(providerId, uid)
                if (result.error.isNotEmpty()) throw IllegalStateException(result.error)
                "额度已刷新"
            }
            return
        }
        // 有界并发（默认并发度）替掉串行；结果汇总成一句话，避免整批失败拼成一条读不完的串。
        action {
            val results = engine.refreshAllCredits(providerId)
            if (results.isEmpty()) throw IllegalStateException("该供应商还没有账号")
            summarizeCredits(results, "（${results.size} 个账号）")
        }
    }

    /** 刷新全部供应商的额度（首页 / 任务中心入口）：有进度与结构化结果面板。 */
    fun refreshAllCredits() = runBatch("刷新额度") { onProgress ->
        if (engine.accounts().isEmpty()) throw IllegalStateException("还没有账号，先去「账号」页添加")
        engine.refreshAllCredits(onProgress = onProgress).map { it.toBatchResult() }
    }

    /** 额度刷新结果 → 批量结果条目（error 为空即成功）。 */
    private fun CreditRefreshResult.toBatchResult(): BatchActionResult =
        BatchActionResult(providerId, uid, nickname, error.isEmpty(), error)

    /** 无结果面板的场景：把额度刷新结果压成一句提示（失败最多列 3 个，其余折叠）。 */
    private fun summarizeCredits(results: List<CreditRefreshResult>, suffix: String): String {
        val failed = results.filter { it.error.isNotEmpty() }
        if (failed.isEmpty()) return "额度已刷新$suffix"
        val head = failed.take(3).joinToString("；") { "${it.nickname.ifEmpty { it.uid }}：${it.error}" }
        val rest = if (failed.size > 3) "…等 ${failed.size} 个" else ""
        return "额度刷新完成：成功 ${results.size - failed.size} 个，失败 ${failed.size} 个（$head$rest）"
    }

    /**
     * 对所有支持签到的账号批量签到。
     *
     * 只签到 Trae 与 WorkBuddy 国内版（cn）：WorkBuddy 国际版（global）与 Trae 国际版
     * 没有签到制度，跳过可避免每次批量签到都报错。
     * 并发与失败隔离由 [GatewayEngine.performActionAll] 负责；这里只负责选目标与汇总结果。
     */
    fun checkinAll() = runBatch("批量签到") { onProgress ->
        val targets = engine.providers()
            .filter { ProviderCapability.CHECKIN in it.capabilities }
            .flatMap { info -> engine.accounts(info.id) }
            // 区域型供应商的国际版没有签到制度（Trae INTL / WorkBuddy global），跳过避免整批报错
            // 区域型供应商的国际版本来就没有签到，选目标时就排掉，
            // 而不是批量跑完了才逐个报「国际版没有⋯」
            .filter { account -> account.region != TraeRegion.INTL.id }
            .filter { account -> engine.supportsAction(account.providerId, account.uid, ACTION_CHECKIN) }
            .map { BatchTarget(it.providerId, it.uid) }
        if (targets.isEmpty()) throw IllegalStateException("还没有支持签到的账号")
        engine.performActionAll(targets, ACTION_CHECKIN, onProgress = onProgress)
    }

    /**
     * 豆包签到（独立于 provider 体系）。
     *
     * 豆包不能做对话反代，所以不在账号池里；它的签到单独跑，结果同样写进签到记录。
     * 多账号由 PageRunner 的串行锁保证不互相踩 cookie。
     */
    fun doubaoCheckinAll() = runBatch("豆包签到") { onProgress ->
        val list = engine.doubaoAccounts.all()
        if (list.isEmpty()) throw IllegalStateException("还没有豆包账号，先在任务中心添加")
        val results = ArrayList<BatchActionResult>()
        var done = 0
        for (entry in list) {
            val r = engine.doubaoCheckin(entry.uid)
            results.add(
                BatchActionResult(
                    providerId = dev.aigw.core.provider.doubao.DoubaoCheckin.ID,
                    uid = entry.uid,
                    nickname = entry.nickname.ifEmpty { entry.uid },
                    ok = r.ok,
                    message = r.message,
                ),
            )
            done++
            onProgress(BatchProgress(done, list.size, "豆包", entry.uid, entry.nickname))
        }
        refresh()
        results
    }

    /**
     * 只刷新豆包额度，不做签到。
     *
     * 复用签到脚本里的查询分支（脚本会先查状态，已签就直接返回累计额度），
     * 所以这里等价于「跑一次签到流程」，只是语义上叫刷新。
     */
    fun doubaoRefreshAll() = runBatch("刷新豆包额度") { onProgress ->
        val list = engine.doubaoAccounts.all()
        if (list.isEmpty()) throw IllegalStateException("还没有豆包账号")
        val results = ArrayList<BatchActionResult>()
        var done = 0
        for (entry in list) {
            // force=true：刷新额度就是要看上游真实状态，不能吃本地日锁
            val r = engine.doubaoCheckin(entry.uid, force = true)
            results.add(
                BatchActionResult(
                    providerId = dev.aigw.core.provider.doubao.DoubaoCheckin.ID,
                    uid = entry.uid,
                    nickname = entry.nickname.ifEmpty { entry.uid },
                    ok = r.ok,
                    message = if (r.ok) "额度 ${r.points}" else r.message,
                ),
            )
            done++
            onProgress(BatchProgress(done, list.size, "豆包", entry.uid, entry.nickname))
        }
        refresh()
        results
    }

    /** 保存豆包登录态（Cookie）。 */
    fun addDoubaoAccount(uid: String, nickname: String, cookie: String): Boolean {
        val ok = engine.doubaoUpsert(uid, nickname, cookie)
        if (ok) refresh()
        return ok
    }

    fun removeDoubaoAccount(uid: String) {
        engine.doubaoAccounts.remove(uid)
        refresh()
    }

    /**
     * 对所有支持任务的账号批量执行任务（目前是 Loomy 的新手任务）。
     *
     * Trae / WorkBuddy 的「任务」实际就是每日签到，已由 [checkinAll] 覆盖。
     * 全部成功时把各账号的上游原话拼进提示（如 Loomy 的领取结果），失败时走结果面板逐条展示。
     */
    /**
     * 批量动作会实际动到哪些账号（供应商 → 账号数）。
     *
     * 与批量执行用同一套筛选（能力 + supportsAction），避免「按钮能点但一个都不会跑」。
     */
    fun batchTargetSummary(
        action: String,
        capability: dev.aigw.core.provider.ProviderCapability,
    ): Map<String, Int> = runCatching {
        val out = LinkedHashMap<String, Int>()
        for (p in _state.value.providers) {
            if (capability !in p.capabilities) continue
            val n = _state.value.accountsOf(p.id).count { acc ->
                engine.supportsAction(p.id, acc.uid, action)
            }
            if (n > 0) out[p.displayName] = n
        }
        out
    }.getOrDefault(emptyMap())

    fun runAllTasks() = runBatch(
        busyText = "批量任务",
        successNotice = { results ->
            results.filter { it.message.isNotEmpty() }
                .joinToString("；") { "${it.nickname.ifEmpty { it.uid }}：${it.message}" }
                .ifEmpty { "任务完成（${results.size} 个账号）" }
        },
    ) { onProgress ->
        val targets = engine.providers()
            .filter { ProviderCapability.TASKS in it.capabilities }
            .flatMap { info -> engine.accounts(info.id) }
            .filter { engine.supportsAction(it.providerId, it.uid, ACTION_TASKS) }
            .map { BatchTarget(it.providerId, it.uid) }
        if (targets.isEmpty()) throw IllegalStateException("还没有支持任务的账号")
        engine.performActionAll(targets, ACTION_TASKS, onProgress = onProgress)
    }

    /**
     * 跑一批批量动作：后台 IO 执行、过程中把进度写回状态、结束后给结构化结果并刷新界面。
     *
     * [block] 在 IO 线程执行，[onProgress] 由引擎在后台线程回调（不保证顺序），
     * 这里只负责把它翻译成 [BatchProgressUi]；窗口内的 Composable 直接读这个字段画进度。
     * [successNotice] 只在全部成功时决定提示文案（默认「成功 N 个」）。
     */
    private fun runBatch(
        busyText: String,
        successNotice: ((List<BatchActionResult>) -> String)? = null,
        block: (onProgress: (BatchProgress) -> Unit) -> List<BatchActionResult>,
    ) {
        viewModelScope.launch {
            // 先置空上一次的结果面板，避免新一轮的进度被旧面板挡住
            _state.value = _state.value.copy(batchProgress = BatchProgressUi(0, 0, ""), batchOutcome = null)
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    val results = block { progress -> onBatchProgress(progress) }
                    val failed = results.filter { !it.ok }
                    BatchOutcome(
                        title = busyText,
                        succeeded = results.count { it.ok },
                        failed = failed.size,
                        // 只把失败账号进结果面板：成功账号的文案千篇一律，逐条列出反而淹没真正要看的原因
                        items = failed.map { BatchItem(it.nickname.ifEmpty { it.uid }, it.message) },
                    ) to results
                }
            }
            _state.value = _state.value.copy(batchProgress = null)
            outcome.fold(
                { (result, results) ->
                    if (result.failed > 0) {
                        _state.value = _state.value.copy(
                            batchOutcome = result,
                            notice = "${busyText}完成：成功 ${result.succeeded} 个，失败 ${result.failed} 个",
                        )
                    } else {
                        val text = successNotice?.invoke(results)
                            ?: "${busyText}完成：成功 ${result.succeeded} 个"
                        _state.value = _state.value.copy(notice = text)
                    }
                },
                { error -> _state.value = _state.value.copy(notice = error.message ?: "操作失败") },
            )
            refresh()
        }
    }

    private fun onBatchProgress(progress: BatchProgress) {
        // 多个账号在后台线程并发回调：CAS 循环逐个重试，避免并发写把已完成数覆盖回去。
        val next = BatchProgressUi(progress.done, progress.total, progress.nickname.ifEmpty { progress.uid })
        while (true) {
            val prev = _state.value
            if (_state.compareAndSet(prev, prev.copy(batchProgress = next))) return
        }
    }

    /** 关闭批量结果面板。 */
    fun dismissBatchOutcome() {
        _state.value = _state.value.copy(batchOutcome = null)
    }

    fun performAction(providerId: String, uid: String, action: String, payload: JsonObject = JsonObject()) = action {
        val result: ProviderActionResult = engine.performAction(providerId, uid, action, payload)
        if (!result.ok) throw IllegalStateException(result.message)
        result.message.ifEmpty { "操作完成" }
    }

    fun updateAccountSecret(providerId: String, uid: String, secret: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { engine.updateAccountSecret(providerId, uid, secret) }
            refresh()
        }
    }

    // ------------------------------------------------------------------ 设备指纹（Trae 专属）

    private fun traeProvider(): TraeProvider =
        engine.registry.get(TraeProvider.ID) as? TraeProvider
            ?: throw IllegalStateException("Trae 供应商不可用")

    /** 读账号原始凭证 JSON（界面侧做供应商专属修正时用）。 */
    fun secretOf(providerId: String, uid: String): String =
        engine.account(providerId, uid)?.secret.orEmpty()

    fun deviceIdOf(providerId: String, uid: String): String {
        if (providerId != TraeProvider.ID) return ""
        val provider = engine.registry.get(providerId) as? TraeProvider ?: return ""
        val account = engine.account(providerId, uid) ?: return ""
        return provider.deviceIdOf(account)
    }

    /**
     * 账号所属区域（无区域概念的供应商返回空串）；判定统一走 provider 的
     * [dev.aigw.core.provider.RegionAwareSupport.regionOf]——各家的凭证结构与区域字段口径
     * 都不同（Trae 的 secret 是嵌套结构且存区域 id，WorkBuddy 是扁平结构且存主机名），
     * UI 再解析一遍 secret 必然走样。
     */
    /** 该供应商支持的区域 id 列表；没有区域概念时返回空。 */
    fun regionsOf(providerId: String): List<String> {
        val provider = engine.registry.get(providerId) as? dev.aigw.core.provider.RegionAwareSupport
            ?: return emptyList()
        return provider.regions()
    }

    /** 当前选中区域（存在供应商 settings 的 region 选项里）。 */
    fun selectedRegionOf(providerId: String): String =
        providerSettings(providerId).option("region", "")

    /** 账号所属区域（已登录账号的真实归属）。 */
    fun regionOfAccount(providerId: String, uid: String): String =
        accountRegion(providerId, uid)

    fun accountRegion(providerId: String, uid: String): String {
        val provider = engine.registry.get(providerId) as? dev.aigw.core.provider.RegionAwareSupport
            ?: return ""
        val account = engine.account(providerId, uid) ?: return ""
        return provider.regionOf(account).orEmpty()
    }

    fun regenerateDeviceId(providerId: String, uid: String) = action {
        val provider = traeProvider()
        val account = engine.account(providerId, uid) ?: throw IllegalStateException("账号不存在")
        engine.updateAccountSecret(providerId, uid, provider.regenerateDeviceIds(account))
        "已重新生成设备指纹，重新签到试试"
    }

    fun setDeviceId(providerId: String, uid: String, value: String) = action {
        val provider = traeProvider()
        val error = provider.validateDeviceId(value)
        if (error.isNotEmpty()) throw IllegalStateException(error)
        val account = engine.account(providerId, uid) ?: throw IllegalStateException("账号不存在")
        engine.updateAccountSecret(providerId, uid, provider.withDeviceId(account, value))
        "设备指纹已更新，重新签到试试"
    }

    // ------------------------------------------------------------------ 自定义供应商

    fun saveCustomProvider(config: CustomProviderConfig) = action {
        val list = engine.settingsRepository.loadCustomProviders().toMutableList()
        val index = list.indexOfFirst { it.key == config.key }
        if (index >= 0) list[index] = config else list.add(config)
        engine.settingsRepository.saveCustomProviders(list)
        engine.reloadCustomProviders()
        engine.syncCustomAccounts(config)
        "供应商已保存"
    }

    fun removeCustomProvider(key: String) = action {
        val providerId = "custom:$key"
        // 先清掉账号池里的 key，再删配置
        for (account in engine.accounts(providerId)) {
            engine.removeAccount(providerId, account.uid)
        }
        val list = engine.settingsRepository.loadCustomProviders().filterNot { it.key == key }
        engine.settingsRepository.saveCustomProviders(list)
        engine.reloadCustomProviders()
        "供应商已删除"
    }

    // ------------------------------------------------------------------ 代理

    fun proxySettings(): ProxySettings = engine.proxySettings()

    fun updateProxySettings(settings: ProxySettings) {
        _state.value = _state.value.copy(proxy = settings)
        viewModelScope.launch { withContext(Dispatchers.IO) { engine.updateProxySettings(settings) } }
    }

    // ------------------------------------------------------------------ 内网穿透（i996）

    /** 保存内网穿透设置（Token/端口改动时若在运行会自动重连）。 */
    fun updateI996Settings(settings: I996Settings) {
        viewModelScope.launch {
            val g = withContext(Dispatchers.IO) { engine.settings() }
            // 安全前置：开公网穿透必须已关闭「无 Key 调用」并设置 API Key
            if (settings.enabled && (g.allowNoKey || g.apiKey.isBlank())) {
                _state.value = _state.value.copy(
                    notice = if (g.allowNoKey) "开公网穿透前先关闭「无 Key 调用」并设置 API Key"
                    else "开公网穿透前先设置 API Key",
                )
                refresh()
                return@launch
            }
            _state.value = _state.value.copy(i996 = settings)
            withContext(Dispatchers.IO) { engine.updateI996Settings(settings) }
            refresh()
        }
    }

    /** 开关内网穿透。 */
    fun setI996Enabled(enabled: Boolean) {
        val updated = engine.i996Settings().copy(enabled = enabled)
        updateI996Settings(updated)
    }

    // ------------------------------------------------------------------ 额度包

    /** 拉取某账号的额度包明细（会打上游）。 */
    fun loadCreditPacks(providerId: String, uid: String) {
        viewModelScope.launch {
            val packs = withContext(Dispatchers.IO) { engine.creditPacks(providerId, uid) }
            _state.value = _state.value.copy(
                creditPacks = _state.value.creditPacks + ("$providerId/$uid" to packs),
            )
        }
    }

    /** 拉取某账号的成长任务明细（会打上游）；支持任务中心的供应商才返回结果。 */
    fun loadTaskList(providerId: String, uid: String) {
        viewModelScope.launch {
            val view = withContext(Dispatchers.IO) { engine.taskList(providerId, uid) }
            if (view == null) return@launch
            _state.value = _state.value.copy(
                taskLists = _state.value.taskLists + ("$providerId/$uid" to view),
            )
        }
    }

    /** 拉取某账号的积分流水明细（会打上游）；支持账本的供应商才返回结果。 */
    fun loadPointsBills(providerId: String, uid: String) {
        viewModelScope.launch {
            val view = withContext(Dispatchers.IO) { engine.pointsBills(providerId, uid) }
            if (view == null) return@launch
            _state.value = _state.value.copy(
                pointsBills = _state.value.pointsBills + ("$providerId/$uid" to view),
            )
        }
    }

    // ------------------------------------------------------------------ 数据管理

    /** 更新保留天数（越界由 core 夹回 1~3650）。 */
    fun setLogRetentionDays(days: Int) = action {
        val clamped = GatewaySettings.clampRetentionDays(days)
        engine.updateSettings(engine.settings().copy(logRetentionDays = clamped))
        if (clamped != days) "保留天数需在 1~3650 之间，已按 $clamped 天保存" else "保留天数已设为 $clamped 天"
    }

    // ------------------------------------------------------------------ 记录

    fun deleteCall(id: String) = action(alsoRefreshStorage = true) {
        engine.callLogStore.delete(id)
        "记录已删除"
    }

    fun clearCalls() = action(alsoRefreshStorage = true) {
        engine.callLogStore.clear()
        "调用记录已清空"
    }

    fun clearLogs() = action(alsoRefreshStorage = true) {
        engine.requestLog.clear()
        "请求日志已清空"
    }

    /** 回读调用记录某字段的完整原文（溢出文件缺失时返回 null，调用方回落用摘要）。 */
    fun engineFullText(id: String, field: dev.aigw.core.usage.CallTextField): String? =
        engine.callLogStore.fullText(id, field)

    // ------------------------------------------------------------------ 关于与更新

    /** 手动检查更新：无论有无新版本都给出提示。 */
    fun checkUpdate() = performUpdateCheck(manual = true)

    /**
     * 自动检查更新：默认开启，每天最多一次（当天检查过即跳过），失败静默。
     * 启动进入主页时调用。
     */
    fun maybeAutoCheckUpdate() {
        if (!_state.value.autoCheckUpdate) return
        // 读「今天检查过没有」也要解密存储，同样不能在主线程做
        viewModelScope.launch {
            val checkedToday = withContext(Dispatchers.IO) {
                updateStore.lastCheckEpochDay() == currentEpochDay()
            }
            if (!checkedToday) performUpdateCheck(manual = false)
        }
    }

    fun setAutoCheckUpdate(enabled: Boolean) {
        _state.value = _state.value.copy(autoCheckUpdate = enabled)
        viewModelScope.launch { withContext(Dispatchers.IO) { updateStore.setAutoCheck(enabled) } }
    }

    /**
     * 保存自定义下载镜像。传空列表 = 恢复内置默认表。
     * 顺便清掉「今天已检查」：不影响检查更新，但让下一次测速用新地址。
     */
    fun setUpdateCustomMirrors(mirrors: List<String>) {
        val cleaned = mirrors.map { it.trim() }.filter { it.isNotEmpty() }
        _state.value = _state.value.copy(updateCustomMirrors = cleaned)
        viewModelScope.launch {
            withContext(Dispatchers.IO) { updateStore.setCustomMirrors(cleaned) }
            notice(if (cleaned.isEmpty()) "已清空镜像：直连 GitHub" else "已保存 ${cleaned.size} 个自定义镜像")
        }
    }

    /**
     * 切换更新通道。
     *
     * 切换后立刻重置「今天已检查」：否则用户在测试版通道上等到明天才会看到预发布版本，
     * 体验像是「切了没反应」。同时清掉已弹出的更新提示，避免残留旧通道的结果。
     */
    fun setUpdateChannel(channel: UpdateChannel) {
        _state.value = _state.value.copy(updateChannel = channel, updateInfo = null)
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                updateStore.setChannel(channel)
                updateStore.setLastCheckEpochDay(Long.MIN_VALUE)
            }
            notice("已切换到${channel.label}通道")
        }
    }

    fun dismissUpdate() {
        _state.value = _state.value.copy(updateInfo = null)
    }

    /** 打开指定仓库地址（由「项目地址」的选择弹窗调用）。 */
    fun openRepo(url: String) {
        if (!openBrowser(url)) {
            _state.value = _state.value.copy(notice = "没有可用的浏览器，无法打开项目地址")
        }
    }

    fun openProjectRepo() = openRepo(PROJECT_URL)

    fun openUpstreamRepo() = openRepo(UPSTREAM_URL)

    fun openReleasePage(url: String) {
        if (!openBrowser(url)) {
            _state.value = _state.value.copy(notice = "没有可用的浏览器，无法打开下载页")
        }
    }

    // ------------------------------------------------------------------ 应用内更新

    /**
     * 应用内下载最新 APK。
     *
     * 没有 APK 直链（Release 里没传资产）时退回浏览器，不给用户一个「点了没反应」的按钮。
     */
    /** 当前下载尝试到第几个地址（镜像失败会自动换下一个）。 */
    private var downloadAttempt = 0

    /** 测速排序后的下载地址：每次更新流程测一次，重试直接复用，避免反复探。 */
    private var rankedDownloadUrls: List<String>? = null

    /**
     * 正在进行的下载轮询任务。
     *
     * 必须持有并取消：用户连点两次「立即更新」会起两个轮询协程，
     * 它们盯着同一个 activeDownloadId —— 下载完成时**两次**拉起安装器，
     * 表现为连续弹两个安装界面；而且旧的协程还会拿着过期的 downloadAttempt
     * 把新一轮的计数改乱，镜像轮换彻底失控。
     */
    private var downloadWatchJob: Job? = null

    fun startInAppUpdate() {
        val info = _state.value.updateInfo ?: return
        if (info.apkUrl.isEmpty()) {
            notice("该版本没有提供安装包直链，已打开下载页")
            openReleasePage(info.url)
            return
        }
        // 已经在下载中：不重复发起，只提示一句
        if (downloadWatchJob?.isActive == true) {
            notice("正在下载中，请稍候…")
            return
        }
        downloadAttempt = 0
        rankedDownloadUrls = null
        // 测速是网络 IO（最多 8 秒），必须在后台线程：主线程探测会卡住界面
        viewModelScope.launch {
            notice("正在选择最快的下载线路…")
            withContext(Dispatchers.IO) {
                rankedDownloadUrls = dev.aigw.app.update.ApkUpdater.rankedCandidates(
                    info.apkUrl,
                    _state.value.updateCustomMirrors,
                )
            }
            beginDownload(info)
        }
    }

    /**
     * 启动一次下载尝试。
     *
     * GitHub 直链在国内经常拉不动，所以优先走加速镜像；某个镜像失败时
     * 自动换下一个（GitHub 直链留作最后兜底），避免「一次失败就让用户手动去点浏览器」。
     */
    private fun beginDownload(info: UpdateInfo) {
        // 候选地址由 startInAppUpdate 测速后写入（重试时复用，不再重复探测）
        val candidates = rankedDownloadUrls
            ?: dev.aigw.app.update.ApkUpdater.downloadCandidates(info.apkUrl, _state.value.updateCustomMirrors)
        if (downloadAttempt >= candidates.size) {
            notice("所有下载地址都失败了，已打开下载页")
            openReleasePage(info.url)
            return
        }
        val id = dev.aigw.app.update.ApkUpdater.download(
            app,
            candidates[downloadAttempt],
            info.version,
            attempt = downloadAttempt,
        )
        if (id < 0) {
            downloadAttempt++
            beginDownload(info)
            return
        }
        notice("开始下载（第 ${downloadAttempt + 1}/${candidates.size} 个地址），完成后会弹出安装")
        watchDownload(info.version, info)
    }

    /** 轮询下载状态：完成就拉起安装器，失败就提示。 */
    private fun watchDownload(version: String, info: UpdateInfo) {
        // 每轮新下载都取代旧的轮询（旧协程可能因镜像失败已 return，这里再兜一次）
        downloadWatchJob?.cancel()
        downloadWatchJob = viewModelScope.launch {
            repeat(600) {  // 600 × 2s = 最多等 20 分钟（大包在慢网下需要）
                delay(2_000)
                when (val st = dev.aigw.app.update.ApkUpdater.downloadState(app)) {
                    dev.aigw.app.update.ApkUpdater.DownloadState.Done -> {
                        val uri = dev.aigw.app.update.ApkUpdater.downloadedUri(app)
                        if (uri == null) {
                            notice("下载完成但无法读取安装包")
                            return@launch
                        }
                        // 未授权「安装未知应用」时先引导授权，下次点更新即可直接装
                        if (!dev.aigw.app.update.ApkUpdater.canInstall(app)) {
                            notice("请先允许「安装未知应用」，然后到 ${dev.aigw.app.update.ApkUpdater.downloadDirLabel()} 手动安装")
                            dev.aigw.app.update.ApkUpdater.openInstallPermission(app)
                            return@launch
                        }
                        val err = dev.aigw.app.update.ApkUpdater.install(app, uri)
                        if (err != null) {
                            notice(err)
                            return@launch
                        }
                        // 更新只留当前这一个包：把 Download/TYD 里的历史版本清掉（留着本次安装的这个）
                        launch {
                            val removed = withContext(Dispatchers.IO) {
                                runCatching { dev.aigw.app.update.ApkUpdater.cleanupOldDownloads(app, uri) }
                                    .getOrDefault(0)
                            }
                            if (removed > 0) notice("已清理 $removed 个历史安装包")
                        }
                        return@launch
                    }
                    is dev.aigw.app.update.ApkUpdater.DownloadState.Failed -> {
                        // 镜像挂了就换下一个地址再试，别让用户看到一次失败就结束
                        downloadAttempt++
                        val next = rankedDownloadUrls
                            ?: dev.aigw.app.update.ApkUpdater.downloadCandidates(info.apkUrl, _state.value.updateCustomMirrors)
                        if (downloadAttempt < next.size) {
                            notice("该地址下载失败（${st.message}），正在换下一个…")
                            beginDownload(info)
                        } else {
                            notice("下载失败：${st.message}")
                        }
                        return@launch
                    }
                    else -> Unit
                }
            }
            notice("下载超时，请到 ${dev.aigw.app.update.ApkUpdater.downloadDirLabel()} 查看")
        }
    }

    /**
     * 检查更新的统一实现。
     *
     * [manual] 为 true（用户点「检查更新」）时无论结果都给提示；false（自动检查）只在
     * 发现新版本时弹窗，其余情况静默，避免打扰。
     */
    private fun performUpdateCheck(manual: Boolean) {
        if (_state.value.updateChecking) return
        _state.value = _state.value.copy(updateChecking = true)
        viewModelScope.launch {
            // ★ try/finally 兜住 updateChecking：中间任何一处抛异常（JSON 解析、NPE 等）
            //   都会让这个标志永远停在 true —— 此后手动「检查更新」被开头的 return 挡掉、
            //   自动检查也再不会跑，按钮永久置灰，只能杀进程重来。
            try {
                val outcome = withContext(Dispatchers.IO) { runCatching { fetchLatestRelease() } }
                // 自动检查无论成败都记一次「今天已检查」，保证每天最多一次。
                // ★ 必须放 IO 线程：加密存储的 write 是「全量重加密 + fsync」，几百毫秒，
                //   在主线程做就是一次可见的卡顿（冷启动自动检查时正好压在首帧上）。
                if (!manual) {
                    withContext(Dispatchers.IO) { updateStore.setLastCheckEpochDay(currentEpochDay()) }
                }
                outcome.fold(
                    onSuccess = { info ->
                        if (info.version.isEmpty()) {
                            // 通道里还没发布过任何版本（例如测试版通道刚开）
                            if (manual) {
                                _state.value = _state.value.copy(
                                    notice = "已是最新版本（${installedVersionName()}）；${_state.value.updateChannel.label}通道暂无新版本",
                                )
                            }
                            return@fold
                        }
                        // 测试通道同版本号会反复重建（CI 每次都是新包），
                        // 仅比版本号会永远显示「已是最新」。补一条：发布晚于本机安装时间也算有更新。
                        val local = installedVersionForCompare()
                        val rebuilt = _state.value.updateChannel == UpdateChannel.Beta &&
                            !isNewer(info.version, local) &&
                            info.publishedAt > installedUpdateTime() + 60_000L
                        // ★ 2026-12-19 修「CI 最新版还提示更新到公开版 1.2.2」：
                        //   vc 是唯一单调序列（CI 与正式版共用）。远端能解析出 vc 且**不比本机大**
                        //   → 绝对不是更新（同版本号 1.2.2 的公开版 vc244 比 CI 的 vc285 旧）。
                        val localCode = installedVersionCode()
                        val newer = if (localCode > 0 && info.versionCode > 0) {
                            info.versionCode > localCode
                        } else {
                            isNewer(info.version, local)
                        }
                        if (newer || rebuilt) {
                            _state.value = _state.value.copy(updateInfo = info)
                        } else if (manual) {
                            _state.value = _state.value.copy(notice = "已是最新版本（${installedVersionName()}）")
                        }
                    },
                    onFailure = { e ->
                        if (manual) {
                            _state.value = _state.value.copy(notice = "检查更新失败：${e.message ?: "网络异常"}")
                        }
                    },
                )
            } finally {
                _state.value = _state.value.copy(updateChecking = false)
            }
        }
    }

    /**
     * 直连 GitHub 取最新版本。
     *
     * 两个通道用不同地址：
     * - 公开版：`/releases/latest` —— GitHub 保证返回最新**正式** Release
     * - 测试版：`/releases/tags/ci-latest` —— CI 每次构建覆盖发布的固定 tag
     *
     * 测试版刻意不遍历 Release 列表：CI 天天出包，逐个建 Release 只会让列表变垃圾堆，
     * 还要在 App 端按版本号挑最大（发布顺序 ≠ 版本顺序，容易挑错）。
     * 固定 tag + 覆盖资产 = 一个永不变的地址，指向最新 CI 包。
     */
    private fun fetchLatestRelease(): UpdateInfo {
        val beta = _state.value.updateChannel == UpdateChannel.Beta
        val api = if (beta) CI_RELEASE_API else RELEASES_API
        val conn = (URL(api).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 10_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", UPDATE_UA)
        }
        try {
            val status = conn.responseCode
            if (status == 404) {
                throw IllegalStateException(if (beta) "测试通道暂无构建包" else "暂无发布版本")
            }
            if (status !in 200..299) throw IllegalStateException("HTTP $status")
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val obj = JsonParser.parseString(body).asJsonObject
            // ci-latest 的 tag 恒为 "ci-latest"，真正的版本号在 Release 名字里（v0.1.1.44-beta）
            val tag = obj.get("tag_name")?.asString?.trim().orEmpty()
            val nameVersion = obj.get("name")?.asString.orEmpty()
                .trim().removePrefix("v").removePrefix("V")
            val version = if (beta) {
                nameVersion.ifBlank { tag.removePrefix("v") }
            } else {
                tag.removePrefix("v")
            }
            if (version.isEmpty()) throw IllegalStateException("未找到版本信息")
            val url = obj.get("html_url")?.asString.orEmpty().ifEmpty { "$PROJECT_URL/releases" }
            val notes = obj.get("body")?.asString.orEmpty().trim()
            // 找 APK 资产直链：有了它才能应用内下载，否则只能跳浏览器
            val apkAsset = obj.getAsJsonArray("assets")
                ?.mapNotNull { it.asJsonObject }
                ?.firstOrNull { it.get("name")?.asString?.endsWith(".apk", ignoreCase = true) == true }
            val apkUrl = apkAsset?.get("browser_download_url")?.asString.orEmpty()
            // ★ 时间取「Release 发布时间」与「APK 资产更新时间」中较新的那个。
            //   测试通道是覆盖发布到固定 tag ci-latest：Release 的 published_at 恒为第一次创建的时间，
            //   每次覆盖只更新资产的 updated_at。只读 published_at 会让「同版本号重新打包」
            //   永远判不出更新（rebuilt 分支形同虚设）。
            val releaseTime = runCatching {
                java.time.Instant.parse(obj.get("published_at")?.asString.orEmpty()).toEpochMilli()
            }.getOrDefault(0L)
            val assetTime = runCatching {
                java.time.Instant.parse(apkAsset?.get("updated_at")?.asString.orEmpty()).toEpochMilli()
            }.getOrDefault(0L)
            val publishedAt = maxOf(releaseTime, assetTime)
            // 远端 vc：只从公开版 release 正文「构建版本：v1.2.2 (vc244)」里取。
            // ★ 测试通道不取：版本名里的 -ci.N 是 CI 构建号，不是 versionCode（拿它跟本机 vc 比会全乱）。
            val remoteCode = if (beta) 0 else dev.aigw.core.util.VersionCompare.remoteVersionCode(notes)
            return UpdateInfo(
                version = version,
                url = url,
                notes = notes,
                apkUrl = apkUrl,
                publishedAt = publishedAt,
                versionCode = remoteCode,
            )
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 逐段比较版本号，远端更大返回 true。
     *
     * 规则见 [dev.aigw.core.util.VersionCompare]（core 里有单元测试锁着）：
     * 测试版 `1.0.0-ci.153` 不算比正式版 `1.0.0` 新，这样从测试通道切回公开版
     * 能检测到更新，不会永远卡在 CI 包上。
     */
    private fun isNewer(remote: String, local: String): Boolean =
        dev.aigw.core.util.VersionCompare.isNewer(remote, local)

    /** 本机 APK 的安装/更新时间（毫秒）；读不到返回 0。 */
    private fun installedUpdateTime(): Long = runCatching {
        app.packageManager.getPackageInfo(app.packageName, 0).lastUpdateTime
    }.getOrDefault(0L)

    private fun installedVersionName(): String = runCatching {
        app.packageManager.getPackageInfo(app.packageName, 0).versionName.orEmpty()
    }.getOrDefault("")

    private fun installedVersionCode(): Int = runCatching {
        @Suppress("DEPRECATION")
        app.packageManager.getPackageInfo(app.packageName, 0).versionCode
    }.getOrDefault(0)

    /**
     * 用于「有没有新版本」比较的本地版本号。
     *
     * ★ 2026-12-18：CI 包与正式版的 versionName 都是 `1.2.2`（命名规则不改），
     *   仅凭字符串分不出本机是测试包还是正式包 → 这里按构建注入的 build_channel 补一个 `-ci` 标记：
     *   - 本机是 CI 包：本地当 `1.2.2-ci`（比正式版 `1.2.2` 旧）→ 切回公开通道能检测到正式版更新；
     *   - 本机是正式版：本地保持 `1.2.2` → CI 包 `1.2.2-ci.N` 不会判成更新。
     */
    private fun installedVersionForCompare(): String {
        val name = installedVersionName()
        if (name.isEmpty()) return name
        if (name.contains("-ci", ignoreCase = true)) return name
        if (!dev.aigw.app.BuildChannel.isCi(app)) return name
        // ★ 2026-12-19 修「一直提示有新版本」：CI 包的 versionName 是 1.2.2（命名规则不改），
        //   以前只补 "-ci" → 与远端 `1.2.2-ci.33` 比时同为预发布、比完整序列 33 > 0，
        //   于是永远判成有新版本。现在把**构建时注入的 CI 号**拼回去：本地 = 1.2.2-ci.33。
        val n = dev.aigw.app.BuildChannel.ciNumber(app)
        return if (n > 0) "$name-ci.$n" else "$name-ci"
    }

    private fun currentEpochDay(): Long = java.time.LocalDate.now().toEpochDay()

    // ------------------------------------------------------------------ 内部

    /**
     * 执行一个操作并在完成后刷新界面。
     *
     * [alsoRefreshStorage] 只在操作会改变存储占用时开启：占用统计要扫全量存储键并逐个解密，
     * 挂在每次点击上都太贵。
     */
    private fun action(alsoRefreshStorage: Boolean = false, block: () -> String) {
        viewModelScope.launch {
            val notice = withContext(Dispatchers.IO) {
                try {
                    block()
                } catch (e: Exception) {
                    e.message ?: "操作失败"
                }
            }
            _state.value = _state.value.copy(notice = notice)
            refresh()
            if (alsoRefreshStorage) refreshStorage()
        }
    }
}
