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
                pageUrl = "https://xiaohuanxiong.com/work/home",
                // 手机 UA 是关键：桌面 UA 会让阿里云把验证类型判成 SLIDING（必须拖滑块），
                // 手机 UA 走无痕验证自动通过。2026-12-10 实测。
                userAgent = "Mozilla/5.0 (Linux; Android 16; MEIZU 21 Pro) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/158.0.0.0 Mobile Safari/537.36",
                cookieHost = "https://xiaohuanxiong.com",
                cookies = "xhx_token=$token",
                script = raccoonScript(token),
                tag = "Raccoon",
                timeoutSeconds = 25,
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

  // ② 初始化阿里云验证码（无痕模式，手机 UA 下自动通过）
  function step2(claimToken) {
    var got = null;
    var box = document.createElement('div');
    box.id = '__tyd_cap';
    box.style.cssText = 'position:fixed;left:-9999px;top:0;width:360px;height:40px;';
    document.body.appendChild(box);
    var btn = document.createElement('button');
    btn.id = '__tyd_cap_btn';
    btn.style.cssText = 'position:fixed;left:-9999px;top:0;';
    document.body.appendChild(btn);

    function submit(param) {
      var body = JSON.stringify({claim_token: claimToken, captcha_param: param});
      fetch(BASE + '/daily-claim', {method:'POST', headers:H, body:body, credentials:'include'})
        .then(function(r){ return r.text(); })
        .then(function(t){
          var j = null; try { j = JSON.parse(t); } catch(e) {}
          log('claim: ' + t.slice(0, 200));
          var d = j && j.data;
          if (d && d.status === 'claimed') {
            done(true, '领取成功', d.granted_points || 0);
          } else if (j && j.biz_code === 'POINTS_DAILY_CLAIM_ALREADY_CLAIMED') {
            done(true, '今日已领取', 0);
          } else {
            // 兜底：比对余额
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

    if (typeof window.initAliyunCaptcha !== 'function') {
      done(false, '页面未加载验证码 SDK', 0);
      return;
    }
    try {
      window.initAliyunCaptcha({
        SceneId: '1pkmy0x3',
        prefix: 'hk1r5l',
        mode: 'embed',
        element: '#__tyd_cap',
        button: '#__tyd_cap_btn',
        language: 'cn',
        slideStyle: {width: 360, height: 40},
        getInstance: function(){ return null; },
        onBizResultCallback: function(){ return null; },
        captchaVerifyCallback: function(param){
          if (!got) { got = param; submit(param); }
          return {captchaResult: true, bizResult: true};
        }
      });
    } catch(e) {
      done(false, '验证码初始化失败：' + e, 0);
    }

    // 触发一次（无痕模式下会直接回调）
    setTimeout(function(){
      ['pointerdown','mousedown','pointerup','mouseup','click'].forEach(function(t){
        try { btn.dispatchEvent(new MouseEvent(t, {bubbles:true, cancelable:true, view:window})); } catch(e){}
      });
      try { btn.click(); } catch(e){}
    }, 800);

    // 兜底：12 秒还没回调就超时
    setTimeout(function(){ if (!got) done(false, '验证码未通过（可能需要人工）', 0); }, 12000);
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
