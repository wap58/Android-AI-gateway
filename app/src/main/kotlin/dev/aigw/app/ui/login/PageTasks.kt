package dev.aigw.app.ui.login

import android.content.Context
import dev.aigw.core.provider.doubao.DoubaoCheckin

/**
 * 各站点「页面任务」的适配层：把站点参数塞进 [PageRunner.Spec]。
 *
 * 站点差异只有四个：页面地址、UA、cookie 域名、注入脚本。
 * 执行机制（全屏透明悬浮窗 + 等 DOM + 注入 + 阻塞等待）完全共用。
 */
object PageTasks {

    // ------------------------------------------------------------------ 小浣熊

    /**
     * 小浣熊每日 300 积分。
     *
     * @param token `xhx_token`（JWT）
     */
    fun raccoonClaim(context: Context, token: String): dev.aigw.core.provider.WebViewClaimResult {
        if (token.isEmpty()) {
            return dev.aigw.core.provider.WebViewClaimResult(false, "缺少签到令牌")
        }
        return PageRunner.run(
            context,
            PageRunner.Spec(
                // ★ 必须是「资源/额度」页，不是首页。
                //   首页（/work/home）只有在弹窗自己出现时才有「领取积分」按钮；
                //   在 WebView 里那个弹窗不会自动弹（诊断日志里 cands 全是
                //   「去邀请 / 快速 / 通用 / 数据分析」这类功能入口，没有签到按钮）。
                //   资源页 /work/settings/resource 会直接渲染额度卡片与签到入口。
                pageUrl = "https://xiaohuanxiong.com/work/settings/resource?returnTo=%2Fhome%3Flang%3Dzh",
                // 手机 UA 是关键：桌面 UA 会让阿里云把验证类型判成 SLIDING（必须拖滑块），
                // 手机 UA 走无痕验证自动通过。2026-12-10 实测。
                userAgent = "Mozilla/5.0 (Linux; Android 16; MEIZU 21 Pro) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/158.0.0.0 Mobile Safari/537.36",
                cookieHost = "https://xiaohuanxiong.com",
                cookies = "xhx_token=$token",
                script = raccoonScript(token),
                tag = "Raccoon",
                // SDK 要现下载（o.alicdn.com）+ 验证，助手留 30 秒，这里给 40
                timeoutSeconds = 40,
            ),
        )
    }

    /**
     * 小浣熊领取脚本。
     *
     * 流程（照抄 com.codearts.xhx 的 claimJs，它实测能跑通）：
     *   ① prepare 拿 claim_token
     *   ② 初始化阿里云验证码 SDK，无痕验证通过后拿 captcha_param
     *   ③ daily-claim 提交
     */
    private fun raccoonScript(token: String): String = """
(function(){
  if (window.__tydRunning) { try{TYD.log('skip');}catch(e){} return; }
  window.__tydRunning = true;
  function log(m) { try { TYD.log(String(m)); } catch(e) {} }
  function done(ok, msg, points) {
    try { TYD.result(ok ? '1' : '0', String(msg), String(points || 0)); } catch(e) {}
    window.__tydRunning = false;
  }

  var token = '$token';
  var H = {
    'Authorization': 'Bearer ' + token,
    'Content-Type': 'application/json',
    'X-Client-Platform': 'web',
    'X-Raccoon-Language': 'zh',
    'Accept': 'application/json, text/plain, */*'
  };
  var BASE = 'https://xiaohuanxiong.com/api/web/points/v2';
  var baseBalance = 0;

  function readBalance() {
    return fetch('https://xiaohuanxiong.com/api/web/points/v1/balance', {headers: H, credentials: 'include'})
      .then(function(r){ return r.json(); })
      .then(function(j){ return (j && j.data && j.data.available_points) || 0; })
      .catch(function(){ return null; });
  }

  // ① prepare
  fetch(BASE + '/daily-claim/prepare', {method:'POST', headers:H, body:'{}', credentials:'include'})
    .then(function(r){ return r.text(); })
    .then(function(t){
      var j = null; try { j = JSON.parse(t); } catch(e) {}
      log('prepare: ' + t.slice(0, 150));
      var ct = j && j.data && j.data.claim_token;
      if (!ct) {
        // 已领取 / 令牌失效
        if (j && j.biz_code === 'POINTS_DAILY_CLAIM_ALREADY_CLAIMED') { done(true, '今日已领取', 0); }
        else { done(false, (j && (j.details || j.message)) || 'prepare 失败', 0); }
        return;
      }
      step2(ct);
    })
    .catch(function(e){ done(false, 'prepare 网络错误：' + e, 0); });

  // ② 初始化阿里云验证码并领取
  //
  // ★★ 照抄 com.codearts.xhx（小浣熊助手）的做法 —— 它实测能过。
  //
  //   关键差异（我前几版都错了）：
  //    1. **自己注入 SDK 脚本**，不等页面懒加载。
  //       页面的 AliyunCaptcha.js 只有用户点「领取积分」才会加载；
  //       WebView 里没人点，等多久都不会出现（日志：等 5 秒仍超时）。
  //    2. 隐藏按钮设 tabIndex 并 focus()。
  //       无痕验证要求目标元素真实可聚焦，否则判为异常环境。
  //    3. captchaVerifyCallback 里同步 return {captchaResult:true, bizResult:true}。
  function step2(claimToken) {
    var got = null;
    // ★ 诊断：阿里云无痕验证要求页面处于"可见"状态。
    //   悬浮窗 alpha=0.01 时这里很可能是 hidden，导致回调永不触发。
    log('vis=' + document.visibilityState
        + ' hidden=' + document.hidden
        + ' w=' + window.innerWidth + ' h=' + window.innerHeight);

    // 容器与按钮都用助手那套 id（它的 SDK 配置里引用这两个选择器）
    var d = document.createElement('div');
    d.id = 'captcha-element';
    d.style.cssText = 'position:fixed;left:0;top:0;width:360px;height:40px;z-index:2147483000;';
    document.body.appendChild(d);

    var b = document.createElement('button');
    b.id = 'sendCodeButton';
    // ★ 必须有足够的可点击面积且真的能被点中：
    //   助手用默认按钮（文字 'v'，实际只有十几像素宽），在复杂页面里
    //   容易点到别处或被遮挡，导致 captchaVerifyCallback 永不触发
    //   （实测：SDK 初始化成功、focus 成功，但 20 秒回调一次都没来）。
    b.style.cssText = 'position:fixed;left:0;top:0;width:120px;height:44px;'
      + 'z-index:2147483647;opacity:0.01;cursor:pointer;';
    b.textContent = 'v';
    document.body.appendChild(b);

    function submit(param) {
      var body = JSON.stringify({claim_token: claimToken, captcha_param: param});
      log('captcha_param len=' + String(param || '').length);
      fetch(BASE + '/daily-claim', {method:'POST', headers:H, body:body, credentials:'include'})
        .then(function(r){ return r.text(); })
        .then(function(t){
          var j = null; try { j = JSON.parse(t); } catch(e) {}
          log('claim: ' + t.slice(0, 200));
          var dd = j && j.data;
          if (dd && dd.status === 'claimed') {
            done(true, '领取成功', dd.granted_points || 0);
          } else if (j && String(j.biz_code || '') === 'POINTS_DAILY_CLAIM_ALREADY_CLAIMED') {
            done(true, '今日已领取', 0);
          } else {
            readBalance().then(function(bal){
              if (bal !== null && baseBalance > 0 && bal > baseBalance) {
                done(true, '领取成功', bal - baseBalance);
              } else {
                done(false, (j && (j.details || j.message)) || '领取失败', 0);
              }
            });
          }
        })
        .catch(function(e){ done(false, 'claim 网络错误：' + e, 0); });
    }

    function run() {
      try {
        window.initAliyunCaptcha({
          SceneId: '1pkmy0x3',
          prefix: 'hk1r5l',
          mode: 'embed',
          element: '#captcha-element',
          button: '#sendCodeButton',
          language: 'cn',
          slideStyle: {width: 360, height: 40},
          getInstance: function(){ return null; },
          onBizResultCallback: function(){ return null; },
          captchaVerifyCallback: function(param){
            try { if (!got) { got = param; submit(param); } } catch(e) {}
            return {captchaResult: true, bizResult: true};
          }
        });
        log('initAliyunCaptcha ok');

        /**
         * 点一次按钮，并检查 3 秒内有没有回调。
         *
         * ★ 实测：同一环境同一账号，回调有时 74ms 就来、有时永远不来。
         *   阿里云无痕验证会在 SDK 初始化瞬间就开始打分，**首次点击可能被丢弃**。
         *   助手只点一次就放弃；这里在一次任务内最多试 3 轮，
         *   每轮重新聚焦 + 点击（不重建 SDK 实例，避免再次触发风控）。
         */
        var tryRound = 0;
        function tapOnce() {
          if (got) return;
          if (tryRound >= 3) { done(false, '验证码未通过（3 轮点击均无回调）', 0); return; }
          tryRound++;
          try {
            b.tabIndex = 0;
            b.focus();
            log('tap round ' + tryRound + ' focused');
            var r = b.getBoundingClientRect();
            var cx = r.left + r.width / 2, cy = r.top + r.height / 2;
            ['pointerdown','mousedown','pointerup','mouseup','click'].forEach(function(n){
              try {
                b.dispatchEvent(new MouseEvent(n, {
                  bubbles: true, cancelable: true, view: window, button: 0,
                  clientX: cx, clientY: cy
                }));
              } catch(e) {}
            });
            try { b.click(); } catch(e) {}
            log('tap round ' + tryRound + ' clicked');
          } catch(e) { log('tap err: ' + e); }
          // 3 秒内没回调 → 换一轮
          setTimeout(function(){
            if (got) return;
            log('round ' + tryRound + ' no callback, retry');
            tapOnce();
          }, 3000);
        }

        setTimeout(tapOnce, 400);
      } catch(e) {
        done(false, '验证码初始化失败：' + e, 0);
      }
    }

    // ★ 自己注入 SDK，不等页面加载
    if (window.initAliyunCaptcha) {
      run();
    } else {
      var sc = document.createElement('script');
      sc.src = 'https://o.alicdn.com/captcha-frontend/aliyunCaptcha/AliyunCaptcha.js';
      sc.onload = function(){ log('sdk script loaded'); run(); };
      sc.onerror = function(){ done(false, '验证码 SDK 下载失败', 0); };
      document.head.appendChild(sc);
    }

    // 兜底：3 轮点击（每轮 3 秒）+ SDK 加载，25 秒足够；超过就是真异常。
    setTimeout(function(){
      if (!got) done(false, '验证码未通过（25 秒兜底）', 0);
    }, 25000);
  }

  readBalance().then(function(b){ baseBalance = b || 0; log('base=' + baseBalance); });
})();
    """.trimIndent()

    // ------------------------------------------------------------------ 豆包

    /**
     * 豆包每日签到。
     *
     * 只做签到，不做对话反代 —— 豆包对话需要设备指纹 + CSP nonce，
     * 纯 HTTP 拿不到（详见 [DoubaoCheckin] 的说明）。
     *
     * @param cookie 豆包登录 Cookie（需含 sessionid）
     */
    fun doubaoCheckin(context: Context, cookie: String): dev.aigw.core.provider.WebViewClaimResult {
        if (!DoubaoCheckin.cookieUsable(cookie)) {
            return dev.aigw.core.provider.WebViewClaimResult(false, "缺少豆包登录态（sessionid）")
        }
        return PageRunner.run(
            context,
            PageRunner.Spec(
                pageUrl = DoubaoCheckin.CLAIM_PAGE,
                // ★ 必须桌面 UA：手机 UA 会被判「仅限电脑版」，页面空白
                userAgent = DoubaoCheckin.DESKTOP_UA,
                cookieHost = DoubaoCheckin.COOKIE_HOST,
                cookies = cookie,
                script = DoubaoCheckin.claimJs(),
                tag = "Doubao",
                // 页面 1~3 秒就绪、接口 1~2 秒返回；20 秒还没结果就是真出问题了，
                // 设太长只会让用户干等（之前 70 秒）。
                timeoutSeconds = 20,
            ),
        )
    }
}
