package dev.aigw.app.ui.login

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 小浣熊（商汤 RaccoonWork）每日积分领取。
 *
 * ## 上游机制（2026-12-09 起）
 *
 *   ① POST /api/web/points/v2/daily-claim/prepare → claim_token
 *   ② 阿里云验证码 SDK 采集设备指纹 → captcha_param（含 deviceToken）
 *   ③ POST /api/web/points/v2/daily-claim {claim_token, captcha_param}
 *
 * ## 承载方式的选择（三次实测的结论）
 *
 * | 方式                        | 结果                        | 原因 |
 * |-----------------------------|-----------------------------|------|
 * | 1×1 屏幕外悬浮窗            | captcha_invalid             | SDK 判窗口异常 |
 * | 透明 Activity               | **成功**，但受 BAL 限制     | Android 10+ 后台禁启 Activity |
 * | 正常尺寸悬浮窗（本方案）    | 待验证                      | 兼顾两者 |
 *
 * 结论：窗口必须**正常尺寸**（SDK 要真实渲染上下文），但又不能用 Activity
 * （后台启动被 BAL_BLOCK 拦截）。所以用 TYPE_APPLICATION_OVERLAY 悬浮窗，
 * 全屏尺寸 + 完全透明 —— 用户看不见，但窗口对 SDK 而言是「正常可见」的。
 *
 * ## 流程照抄小浣熊助手（com.codearts.xhx）
 *
 * 它实测能跑通：同样的 SDK 参数、同样的隐藏容器、同样的 tapKeys 时序。
 */
object RaccoonClaim2 {

    private const val TAG = "RaccoonClaim"
    private const val HOST = "https://xiaohuanxiong.com"

    /** 助手加载的是 /work/home（不是 resource 页）。 */
    private const val CLAIM_PAGE = "https://xiaohuanxiong.com/work/home"

    /**
     * 手机 UA —— 关键。
     *
     * 桌面 UA → 阿里云判 SLIDING（必须拖滑块）；
     * 手机 UA → 无痕验证自动通过。2026-12-10 实测。
     */
    private const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 16; MEIZU 21 Pro) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/158.0.0.0 Mobile Safari/537.36"

    private val main = Handler(Looper.getMainLooper())

    /**
     * 串行锁 —— **多账号必须串行**。
     *
     * CookieManager 是进程级单例：两个账号同时领取时，后者会覆盖前者的
     * xhx_token cookie，前者的页面请求就会带着别人的登录态打上游，
     * 表现为「另一个账号超时 / 鉴权失败」。
     *
     * 所以同一时刻只允许一个账号跑领取流程，其余排队等。
     * 单账号一次约 4 秒，排 2~3 个账号也就十几秒，可以接受。
     */
    private val lock = java.util.concurrent.locks.ReentrantLock()

    /**
     * 领取入口：阻塞后台线程，内部用悬浮窗跑 WebView。
     */
    fun claim(context: Context, token: String): dev.aigw.core.provider.WebViewClaimResult {
        if (token.isEmpty()) {
            return dev.aigw.core.provider.WebViewClaimResult(false, "缺少签到令牌")
        }
        val app = context.applicationContext

        // 多账号串行：等前一个账号跑完再开始（见 lock 的说明）
        if (!lock.tryLock(90, TimeUnit.SECONDS)) {
            return dev.aigw.core.provider.WebViewClaimResult(false, "已有其它账号在领取，等待超时")
        }
        try {
            return claimLocked(app, token)
        } finally {
            lock.unlock()
        }
    }

    private fun claimLocked(app: Context, token: String): dev.aigw.core.provider.WebViewClaimResult {
        val latch = CountDownLatch(1)
        val out = AtomicReference(dev.aigw.core.provider.WebViewClaimResult(false, "未开始"))

        main.post {
            var wm: WindowManager? = null
            var web: WebView? = null
            var root: FrameLayout? = null
            var finished = false
            var injected = false

            fun finish(ok: Boolean, msg: String, points: Long) {
                if (finished) return
                finished = true
                out.set(dev.aigw.core.provider.WebViewClaimResult(ok, msg, points))
                main.post {
                    runCatching { web?.stopLoading(); web?.loadUrl("about:blank"); web?.destroy() }
                    runCatching { root?.let { wm?.removeView(it) } }
                    web = null; root = null; wm = null
                    latch.countDown()
                }
            }

            try {
                val windowManager = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                wm = windowManager
                val wv = WebView(app).apply {
                    setBackgroundColor(Color.TRANSPARENT)
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.databaseEnabled = true
                    settings.loadsImagesAutomatically = true
                    settings.userAgentString = MOBILE_UA
                    settings.cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
                    settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                }

                web = wv
                val cm = CookieManager.getInstance()
                cm.setAcceptCookie(true)
                // ★ 先清掉上一个账号留下的 cookie 与缓存。
                //   多账号串行时，如果不清，新账号的页面可能带着别人的会话打开，
                //   或命中旧账号的本地缓存，导致领错账号/鉴权失败。
                runCatching {
                    val prev = cm.getCookie(HOST).orEmpty()
                    if (prev.contains("xhx_token")) {
                        cm.setCookie(HOST, "xhx_token=; path=/; domain=.xiaohuanxiong.com; Max-Age=0")
                        cm.setCookie("https://www.xiaohuanxiong.com", "xhx_token=; path=/; domain=.xiaohuanxiong.com; Max-Age=0")
                        cm.flush()
                        Log.d(TAG, "cleared previous cookie")
                    }
                }
                wv.clearCache(true)
                cm.setAcceptThirdPartyCookies(wv, true)
                cm.setCookie(HOST, "xhx_token=$token; path=/; domain=.xiaohuanxiong.com")
                cm.setCookie("https://www.xiaohuanxiong.com", "xhx_token=$token; path=/; domain=.xiaohuanxiong.com")
                cm.flush()
                Log.d(TAG, "cookie flushed, len=${token.length}")

                wv.addJavascriptInterface(object {
                    @JavascriptInterface
                    fun result(ok: String, msg: String, points: String) {
                        finish(ok == "1", msg, points.toLongOrNull() ?: 0L)
                    }

                    @JavascriptInterface
                    fun log(t: String) {
                        Log.d(TAG, t)
                    }
                }, "TYD")

                wv.webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(m: android.webkit.ConsoleMessage?): Boolean {
                        Log.d(TAG, "console: ${m?.message()}")
                        return true
                    }
                }

                wv.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(v: WebView?, url: String?) {
                        super.onPageFinished(v, url)
                        Log.d(TAG, "onPageFinished: $url")
                        if (v != null && !injected && (url ?: "").contains("xiaohuanxiong.com")) {
                            // 等 DOM 有内容再注入
                            waitThenInject(v, token, 0) { injected = true }
                        }
                    }
                }

                root = FrameLayout(app).apply {
                    setBackgroundColor(Color.TRANSPARENT)
                    addView(wv, FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    ))
                }

                // ★ 全屏尺寸 + 完全透明：窗口对 SDK 是「正常可见」，用户看不见任何东西
                val params = WindowManager.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    alpha = 0.01f
                }
                windowManager.addView(root, params)
                Log.d(TAG, "overlay added")

                wv.loadUrl(CLAIM_PAGE)

                main.postDelayed({
                    if (!finished) finish(false, "超时：55 秒内未完成领取", 0)
                }, 55_000)
            } catch (e: Throwable) {
                Log.d(TAG, "setup error: ${e.message}")
                finish(false, "无法创建领取环境：" + (e.message ?: e.javaClass.simpleName), 0)
            }
        }

        val ok = latch.await(65, TimeUnit.SECONDS)
        return if (ok) out.get() else dev.aigw.core.provider.WebViewClaimResult(false, "等待领取超时")
    }

    /** 等 DOM 有内容再注入，避免 SPA 未挂载导致 fetch 失败。 */
    private fun waitThenInject(view: WebView, token: String, attempt: Int, onInject: () -> Unit) {
        if (attempt > 16) {
            Log.d(TAG, "DOM 等待超时，强行注入")
            onInject(); inject(view, token); return
        }
        view.evaluateJavascript(
            "(function(){var t=(document.body&&document.body.innerText)||'';" +
                "return t.length > 200 ? 'ready' : 'wait';})()",
        ) { r ->
            val ready = r?.contains("ready") == true
            if (ready) {
                Log.d(TAG, "DOM ready @$attempt")
                onInject(); inject(view, token)
                main.postDelayed({ tapKeys(view) }, 1800L)
                main.postDelayed({ tapKeys(view) }, 6500L)
                main.postDelayed({ tapKeys(view) }, 13000L)
            } else {
                main.postDelayed({ waitThenInject(view, token, attempt + 1, onInject) }, 1000L)
            }
        }
    }

    /** 注入领取脚本 —— 照抄小浣熊助手 claimJs。 */
    private fun inject(view: WebView?, token: String) {
        val js = """
(function(){
  if (window._cs) return;
  window._cs = true;
  function r2(k,s,b) { try { TYD.log(k + ' ' + s + ' ' + b); } catch(e) {} }
  var H = {'Authorization': 'Bearer $token', 'Content-Type': 'application/json', 'X-Client-Platform': 'web', 'X-Raccoon-Language': 'zh', 'Accept': 'application/json, text/plain, */*'};

  fetch('https://xiaohuanxiong.com/api/web/points/v2/daily-claim/prepare', {method:'POST', headers:H, body:'{}', credentials:'include'})
    .then(function(r){ return r.text().then(function(t){
      r2('prepare', r.status, t.slice(0,200));
      var j = null; try { j = JSON.parse(t); } catch(e) {}
      var ct = j && j.data && j.data.claim_token;
      if (!ct) { r2('nocap',0,'no token'); try{TYD.result('1','今日已领取','0');}catch(e){} return; }
      start(ct);
    }); })
    .catch(function(e){ r2('prepareErr',0,String(e)); try{TYD.result('0','prepare失败','0');}catch(e){} });

  function start(ct) {
    var d = document.createElement('div');
    d.id = 'captcha-element';
    d.style.cssText = 'position:fixed;left:0;top:0;width:360px;height:40px;z-index:2147483000;';
    document.body.appendChild(d);
    var b = document.createElement('button');
    b.id = 'sendCodeButton';
    b.style.cssText = 'position:fixed;left:0;top:60px;z-index:2147483000;';
    b.textContent = 'v';
    document.body.appendChild(b);

    function claim(param) {
      if (window._pd) return;
      window._pd = true;
      fetch('https://xiaohuanxiong.com/api/web/points/v2/daily-claim', {
        method:'POST', headers:H,
        body: JSON.stringify({claim_token: ct, captcha_param: param}),
        credentials:'include'
      }).then(function(r){ return r.text().then(function(t){
        r2('claim', r.status, t.slice(0,300));
        var j = null; try { j = JSON.parse(t); } catch(e) {}
        var dd = j && j.data;
        var bc = (j && j.biz_code) || '';
        if (dd && dd.status === 'claimed') {
          try { TYD.result('1','领取成功', String(dd.granted_points||0)); } catch(e){}
        } else if (bc === 'POINTS_DAILY_CLAIM_ALREADY_CLAIMED') {
          try { TYD.result('1','今日已领取','0'); } catch(e){}
        } else {
          try { TYD.result('0', (j && (j.details||j.message)) || '领取失败', '0'); } catch(e){}
        }
      }); }).catch(function(e){ r2('claimErr',0,String(e)); try{TYD.result('0','claim异常','0');}catch(e){} });
    }

    function run() {
      window.initAliyunCaptcha({
        SceneId: '1pkmy0x3',
        prefix: 'hk1r5l',
        mode: 'embed',
        element: '#captcha-element',
        button: '#sendCodeButton',
        language: 'cn',
        slideStyle: {width:360, height:40},
        getInstance: function(){ return null; },
        onBizResultCallback: function(){ return null; },
        captchaVerifyCallback: function(param){ try { claim(param); } catch(e){} return {captchaResult:true, bizResult:true}; }
      });
      setTimeout(function(){ try { b.tabIndex = 0; b.focus(); } catch(e){} }, 400);
    }

    if (window.initAliyunCaptcha) { run(); }
    else {
      var s = document.createElement('script');
      s.src = 'https://o.alicdn.com/captcha-frontend/aliyunCaptcha/AliyunCaptcha.js';
      s.onload = run;
      s.onerror = function(){ r2('sdkErr',0,'loadfail'); try{TYD.result('0','验证码SDK加载失败','0');}catch(e){} };
      document.head.appendChild(s);
    }
  }
})();
        """.trimIndent()
        view?.evaluateJavascript(js, null)
    }

    /** 照抄助手的 tapCaptcha：按键事件触发无痕校验。 */
    private fun tapKeys(view: WebView) {
        try {
            view.requestFocus()
            val t = android.os.SystemClock.uptimeMillis()
            view.dispatchKeyEvent(android.view.KeyEvent(t, t, 0, 23, 0))
            view.dispatchKeyEvent(android.view.KeyEvent(t, t + 60, 1, 23, 0))
            val t2 = t + 120
            view.dispatchKeyEvent(android.view.KeyEvent(t2, t2, 0, 66, 0))
            view.dispatchKeyEvent(android.view.KeyEvent(t2, t + 180, 1, 66, 0))
            Log.d(TAG, "tapKeys")
        } catch (_: Throwable) {
        }
    }
}
