package dev.aigw.app.ui.login

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock

/**
 * 页面任务执行器：在**全屏透明悬浮窗**里跑一个 WebView，注入脚本，等结果。
 *
 * 为什么必须是「全屏透明悬浮窗」而不是别的方式（2026-12-11 三次对照实测）：
 *
 *  | 承载方式              | 结果                                      |
 *  |-----------------------|-------------------------------------------|
 *  | 1×1 屏幕外悬浮窗      | 阿里云 captcha_invalid（判为异常环境）     |
 *  | 透明 Activity         | 成功，但**会弹窗**，且后台启动被 BAL_BLOCK |
 *  | **全屏透明悬浮窗**    | **成功且完全无感**                        |
 *
 * 上游的风控 SDK（阿里云 / 字节 argus）会检查窗口尺寸与可见性，
 * 窗口必须是正常全屏尺寸，只是内容全透明（alpha=0.01），用户察觉不到。
 *
 * ## 串行锁
 *
 * CookieManager 是**进程级单例**：两个账号同时跑会互相覆盖 cookie，
 * 后跑的带着前一个的登录态发请求。所以同一时刻只允许一个任务，
 * 其余排队（单任务约 4~15 秒，2~3 个账号十几秒可接受）。
 */
object PageRunner {

    private const val TAG = "PageRunner"

    /**
     * 落盘日志。
     *
     * logcat 会被同进程的其它输出冲掉（环形缓冲 + Minis 自身日志量大），
     * 排查「页面明明渲染了但脚本没结果」这类问题时需要可回溯的记录。
     */
    private fun fileLog(msg: String) {
        runCatching {
            val f = java.io.File("/storage/emulated/0/Download/Mt/tyd-pagerunner.log")
            if (f.length() > 512 * 1024) f.delete()
            val ts = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)
                .format(java.util.Date())
            f.appendText("$ts $msg\n")
        }
    }

    /** 串行锁：见类注释。 */
    private val lock = ReentrantLock()

    /**
     * 当前挂着的悬浮窗引用。
     *
     * ★ 兜底用：万一流程异常退出（进程被回收、Activity 被系统杀、主线程卡死），
     *   `cleanup()` 可能没跑到，窗口会永久留在屏幕上 —— 用户退到桌面还能看见
     *   半透明的豆包页面。`purgeAll()` 供页面切换 / 应用退到后台时强制摘除。
     */
    @Volatile
    private var liveView: android.view.View? = null

    @Volatile
    private var liveWm: android.view.WindowManager? = null

    /**
     * 强制摘掉所有残留窗口。
     *
     * ★ 只在**没有任务正在执行**时调用才安全。
     *   上一版把它挂在 MainActivity.onStop 上，结果签到本身就在后台跑，
     *   浮窗刚建好就被自己的清理掐掉（日志里 purgeAll: MainActivity onStop 紧跟着
     *   overlay added）。所以这里加锁判断：有任务在跑就跳过。
     */
    fun purgeAll(reason: String = "purge") {
        if (lock.isLocked) {
            fileLog("purgeAll skipped (task running): $reason")
            return
        }
        val v = liveView ?: return
        val wm = liveWm
        liveView = null
        liveWm = null
        runCatching {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                runCatching { wm?.removeView(v) }
            }
        }
        fileLog("purgeAll: $reason")
    }

    /**
     * 一次页面任务的全部参数。
     *
     * @param pageUrl    要加载的页面
     * @param userAgent  必须与上游期望的客户端一致（UA 决定风控判定）
     * @param cookieHost cookie 写入的域名（如 `https://www.doubao.com`）
     * @param cookies    要注入的 cookie（`k=v; k2=v2` 形式，只取登录相关的）
     * @param script     页面加载完成后注入的 JS；通过 `TYD.result(ok, msg, points)` 回报
     * @param clearOthers 开始前是否清掉同域上一个任务的 cookie（多账号串行时必须开）
     * @param tag        日志标签，便于区分任务来源
     */
    data class Spec(
        val pageUrl: String,
        val userAgent: String,
        val cookieHost: String,
        val cookies: String,
        val script: String,
        val clearOthers: Boolean = true,
        val tag: String = "PageRunner",
        /** 等待上限（秒）。页面慢时给足；Android WebView 首次加载要起进程，偏慢。 */
        val timeoutSeconds: Long = 70,
    )

    /**
     * 阻塞执行一次页面任务。调用方通常是后台线程。
     */
    fun run(context: Context, spec: Spec): dev.aigw.core.provider.WebViewClaimResult {
        // ★ 悬浮窗权限是硬前提：没有它 addView 会抛 BadTokenException，
        //   报错信息对用户毫无意义（"Unable to add window ... permission denied"）。
        //   提前查一次，给出可操作的提示。
        if (!android.provider.Settings.canDrawOverlays(context)) {
            return dev.aigw.core.provider.WebViewClaimResult(
                false,
                "缺少悬浮窗权限，无法在后台领取。请到系统设置里给天元鼎开启「显示在其他应用上层」",
            )
        }
        if (!lock.tryLock(spec.timeoutSeconds + 30, TimeUnit.SECONDS)) {
            return dev.aigw.core.provider.WebViewClaimResult(false, "已有其它任务在运行，等待超时")
        }
        try {
            return runLocked(context.applicationContext, spec)
        } finally {
            lock.unlock()
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private fun runLocked(app: Context, spec: Spec): dev.aigw.core.provider.WebViewClaimResult {
        val latch = CountDownLatch(1)
        val out = AtomicReference(dev.aigw.core.provider.WebViewClaimResult(false, "未开始"))
        val main = Handler(Looper.getMainLooper())

        main.post {
            lateinit var wm: android.view.WindowManager
            var web: WebView? = null
            var root: FrameLayout? = null

            var detached = false

            /**
             * 摘掉悬浮窗与 WebView。
             *
             * ★ 必须**同步**在主线程完成，不能只 post 一个延迟任务：
             *   之前 finish() 先 post 清理再立即 countDown()，调用方返回后
             *   主线程若正忙，窗口会继续留在屏幕上 —— 退到桌面还能看见
             *   那个半透明的豆包页面，就是这里漏掉的。
             *
             * 双重保障：先同步尝试（若已在主线程直接做），再补一个 post 兜底。
             */
            fun cleanup() {
                if (detached) return
                detached = true

                fun doDetach() {
                    runCatching {
                        web?.stopLoading()
                        web?.loadUrl("about:blank")
                        web?.destroy()
                    }
                    runCatching { root?.let { r -> runCatching { wm.removeView(r) } } }
                    if (liveView === root) { liveView = null; liveWm = null }
                    web = null
                    root = null
                    fileLog("[${spec.tag}] overlay removed")
                }

                if (Looper.myLooper() == Looper.getMainLooper()) doDetach()
                else main.post { doDetach() }
                // 兜底：即使上面那个 post 被插入到长任务之后，也保证再走一次
                main.post { doDetach() }
            }

            fun finish(ok: Boolean, msg: String, points: Long) {
                val prev = out.getAndSet(
                    dev.aigw.core.provider.WebViewClaimResult(ok, msg, points),
                )
                // 只有第一次 finish 生效；之后重复调用直接忽略
                if (prev.message != "未开始") return
                fileLog("[${spec.tag}] RESULT ok=$ok msg=$msg points=$points")
                Log.d(TAG, "[${spec.tag}] result: ok=$ok msg=$msg points=$points")
                // ★ 先摘窗，再放行调用方 —— 顺序反了会在主线程忙时留下残影
                cleanup()
                latch.countDown()
            }

            try {
                val wv = WebView(app)
                web = wv

                val wmg = app.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
                wm = wmg

                wv.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    loadsImagesAutomatically = true
                    // ★ 视口要按桌面渲染。
                    //   只用桌面 UA 而不用 useWideViewPort 时，页面仍按移动端 360dp
                    //   布局（日志里 window.innerWidth=360）。阿里云验证码 SDK 会读
                    //   视口尺寸判断环境，过窄可能被当成异常终端，导致
                    //   captchaVerifyCallback 永不触发（实测：SDK 起来了、按钮点了，
                    //   回调一次都没来）。
                    useWideViewPort = true
                    loadWithOverviewMode = true
                    userAgentString = spec.userAgent
                    cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
                    mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    javaScriptCanOpenWindowsAutomatically = true
                    setSupportMultipleWindows(true)
                }

                // ── Cookie 注入 ────────────────────────────────
                // ★ 必须 flush()：setCookie 是异步的，不 flush 就 loadUrl，
                //   页面发请求时 cookie 还没写进 CookieStore，会表现成 Network Error。
                runCatching {
                    val cm = CookieManager.getInstance()
                    cm.setAcceptCookie(true)
                    cm.setAcceptThirdPartyCookies(wv, true)

                    if (spec.clearOthers) {
                        // ★ 只清**账号态** cookie，保留设备指纹相关的那些。
                        //
                        //   之前用 removeAllCookies + clearCache(true)，等于每次都伪造一台
                        //   「全新设备」访问 —— 阿里云无痕验证按设备/环境风险打分，
                        //   陌生设备频繁初始化验证码会被判高风险，captchaVerifyCallback
                        //   永远不回调（日志表现：clicked 之后 20 秒无 captcha_param）。
                        //
                        //   实测规律：同一台设备隔几分钟再试能过，说明是「环境太新」。
                        //   所以保留设备类 cookie（ttwid / s_v_web_id / 各类 _did / _session），
                        //   只删登录态，让阿里云认得出这是同一台设备。
                        val hostUrl = spec.cookieHost.trimEnd('/')
                        val keepPattern = Regex(
                            "(ttwid|s_v_web_id|_did|msToken|odin_tt|passport_csrf|" +
                                "qhclickid|__ac_|_ga|_gid|tt_scid|bytedance)",
                            RegexOption.IGNORE_CASE,
                        )
                        val ro = cm.getCookie(hostUrl) ?: ""
                        ro.split(";").map { it.trim() }.filter { it.contains("=") }.forEach { kv ->
                            val name = kv.substringBefore("=")
                            if (!keepPattern.containsMatchIn(name)) {
                                cm.setCookie(hostUrl, "$name=; Max-Age=0; Path=/")
                            }
                        }
                        cm.flush()
                        // 不清 clearCache：页面资源缓存留着，页面加载更快、环境更连续。
                        // （WebStorage 更不能清 —— 验证码 SDK 的初始化数据在里面。）
                        fileLog("[${spec.tag}] account cookies cleared (device kept)")
                    }

                    spec.cookies.split(";").forEach { part ->
                        val kv = part.trim()
                        if (kv.isNotEmpty() && kv.contains("=")) {
                            val host = spec.cookieHost.removePrefix("https://").removePrefix("http://")
                                .removePrefix("www.")
                            cm.setCookie(spec.cookieHost, "$kv; path=/; domain=.$host")
                        }
                    }
                    cm.flush()
                    val verify = cm.getCookie(spec.cookieHost).orEmpty()
                    Log.d(TAG, "[${spec.tag}] cookie set, len=${verify.length}")
                }

                // ── JS 桥 ─────────────────────────────────────
                wv.addJavascriptInterface(
                    object {
                        @JavascriptInterface
                        fun result(ok: String, msg: String, points: String) {
                            finish(ok == "1", msg, points.toLongOrNull() ?: 0L)
                        }

                        @JavascriptInterface
                        fun log(text: String) {
                            fileLog("[${spec.tag}] $text"); Log.d(TAG, "[${spec.tag}] $text")
                        }
                    },
                    "TYD",
                )

                wv.webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(msg: ConsoleMessage?): Boolean {
                        val text = msg?.message() ?: return true
                        if (text.contains("TYD") || text.contains("Error")) {
                            Log.d(TAG, "[${spec.tag}] console: $text")
                        }
                        return true
                    }
                }

                wv.webViewClient = object : WebViewClient() {
                    private var injected = false

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        Log.d(TAG, "[${spec.tag}] onPageFinished: $url")
                        if (view == null || injected) return
                        injected = true
                        // 等 DOM 有内容再注入：SPA 的 onPageFinished 可能早于 React 挂载，
                        // 此时发请求会因上下文未就绪而失败（Network Error）。
                        main.postDelayed({ injectWhenReady(view, spec, 0) }, 1500L)
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: android.webkit.WebResourceRequest?,
                        error: android.webkit.WebResourceError?,
                    ) {
                        super.onReceivedError(view, request, error)
                        if (request?.isForMainFrame == true) {
                            Log.d(TAG, "[${spec.tag}] loadError: ${error?.description}")
                        }
                    }
                }

                // ── 透明全屏浮窗 ──────────────────────────────
                val wrapper = FrameLayout(app)
                wrapper.setBackgroundColor(Color.TRANSPARENT)
                wrapper.addView(
                    wv,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    ),
                )
                root = wrapper

                val params = android.view.WindowManager.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    android.graphics.PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = 0
                    y = 0
                    // 完全透明：用户看不见，但窗口尺寸/可见性对风控 SDK 是「正常」的
                    alpha = 0.01f
                }
                wmg.addView(wrapper, params)
                liveView = wrapper
                liveWm = wmg
                fileLog("[${spec.tag}] overlay added")

                wv.loadUrl(spec.pageUrl)

                // 兜底超时
                main.postDelayed({
                    finish(false, "等待超时（${spec.timeoutSeconds} 秒）", 0)
                }, spec.timeoutSeconds * 1000)
            } catch (e: Throwable) {
                Log.d(TAG, "[${spec.tag}] setup failed: ${e.message}")
                finish(false, "无法创建页面环境：" + (e.message ?: e.javaClass.simpleName), 0)
            }
        }

        val done = latch.await(spec.timeoutSeconds + 8, TimeUnit.SECONDS)
        return if (done) out.get() else dev.aigw.core.provider.WebViewClaimResult(false, "等待任务超时")
    }

    /**
     * 轮询直到 DOM 有内容，再注入脚本。
     *
     * 直接注入会落在空壳上：SPA 首屏的 #root 还没挂载，脚本里的事件绑定与
     * fetch 都会失败，日志表现为 `Uncaught (in promise) Network Error`。
     */
    private fun injectWhenReady(view: WebView, spec: Spec, attempt: Int) {
        if (attempt > 15) {
            Log.d(TAG, "[${spec.tag}] DOM 等待超时，强行注入")
            view.evaluateJavascript(spec.script, null)
            return
        }
        view.evaluateJavascript(
            "(function(){var t=(document.body&&document.body.innerText)||'';" +
                "return t.length>150?'ready':'wait';})()",
        ) { r ->
            if (r?.contains("ready") == true) {
                fileLog("[${spec.tag}] DOM ready @$attempt"); Log.d(TAG, "[${spec.tag}] DOM ready @$attempt, injecting")
                // 先打一条页面快照：CSP nonce 没下发时页面是空壳，
                // 注入的脚本能跑但没有可点的东西，必须看到内容才能判因。
                view.evaluateJavascript(
                    "(function(){var t=(document.body&&document.body.innerText)||'';" +
                        "return t.replace(/\\s+/g,' ').slice(0,200);})()",
                ) { snap -> fileLog("[${spec.tag}] body=$snap"); Log.d(TAG, "[${spec.tag}] body=$snap") }
                view.evaluateJavascript(spec.script, null)
            } else {
                Handler(Looper.getMainLooper()).postDelayed(
                    { injectWhenReady(view, spec, attempt + 1) },
                    1200L,
                )
            }
        }
    }
}
