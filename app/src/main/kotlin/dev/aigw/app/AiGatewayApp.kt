package dev.aigw.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.content.getSystemService
import dev.aigw.app.data.EncryptedKeyValueStore
import dev.aigw.app.data.LanAddresses
import dev.aigw.core.gateway.GatewayEngine

/**
 * 应用入口。
 *
 * 登录改为「系统浏览器 + 本地回调监听」后，App 里不再有 WebView，
 * 也就没有独立的 `:login` 进程，引擎在主进程构造即可。
 */
class AiGatewayApp : Application() {

    /** 整个进程共享一个网关引擎。 */
    var engine: GatewayEngine? = null
        private set

    /** 全局共享的键值存储（保活开关与引擎共用，避免重复解密）。 */
    lateinit var store: EncryptedKeyValueStore
        private set

    override fun onCreate() {
        super.onCreate()
        // 崩溃现场记录：写到 /sdcard/Download/tyd-crash.txt。
        // 有些设备（USB 调试打不开、Shizuku 激活不了）崩溃后完全拿不到日志，只能靠它。
        CrashRecorder.install(this)
        // 崩溃日志页用：按次落盘（上限 10 份），崩溃后重进自动展开最新一条
        dev.aigw.app.data.CrashReporter.install(this)
        store = EncryptedKeyValueStore(this)
        val created = GatewayEngine(
            store = store,
            lanAddressProvider = { LanAddresses.current(this) },
            // 调用记录预载与过期清理改走后台，冷启动首帧不再等全量解密
            preloadCallLogs = false,
            // 完整原文溢出到缓存目录（系统空间不足时可回收）：加密存储只留 8K 摘要，
            // 详情页打开时按记录 id 回读全文
            spillDir = java.io.File(cacheDir, "call-fulltext"),
            // 记录落盘改走后台队列：加密存储 commit() 是「全量重加密 + fsync」，
            // 一次请求要写 3 个键，同步做会把几百毫秒压在请求收尾上
            asyncCallLogWrites = true,
        )
        engine = created
        // 网页领取实现：小浣熊的每日积分需要阿里云验证码（deviceToken 只能由
        // 真实 WebView 里的 SDK 采集生成），所以把「开页面 + 跑 JS」接到 app 层。
        created.webViewClaimImpl = { providerId, uid, token ->
            when (providerId) {
                // 豆包：token 位置传的是 cookie（没有 JWT 概念）。
                // 豆包工作供应商（doubaowork）的签到也走同一套官方活动页脚本。
                dev.aigw.core.provider.doubao.DoubaoCheckin.ID,
                dev.aigw.core.provider.doubaowork.DoubaoWorkProvider.ID ->
                    dev.aigw.app.ui.login.PageTasks.doubaoCheckin(this, token)
                else -> dev.aigw.app.ui.login.PageTasks.raccoonClaim(this, token)
            }
        }
        // 「隐藏多任务」保活：应用真正退到后台时把自己从最近任务列表移除。
        // 开关实时读取，用户改了立即生效，无需重新注册。
        // 「后台 1 分钟自动开启」：退到后台满 1 分钟且网关没在跑时自动拉起（开关可控）
        dev.aigw.app.service.BackgroundAutoStart.install(this)
        dev.aigw.app.service.HideRecents.install(this) {
            dev.aigw.app.data.KeepAlivePrefs.hideRecentsEnabled(store)
        }
        getSystemService<NotificationManager>()?.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply { description = getString(R.string.channel_desc) },
        )
    }

    companion object {
        const val CHANNEL_ID = "aigw"
    }
}

/**
 * 取得进程内唯一的网关引擎。
 *
 * 早失败比拿到 null 后静默出错更容易定位。
 */
val Context.gatewayEngine: GatewayEngine
    get() {
        val app = applicationContext as AiGatewayApp
        return app.engine ?: error("网关引擎尚未初始化")
    }
