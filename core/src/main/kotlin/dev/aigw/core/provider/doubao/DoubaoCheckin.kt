package dev.aigw.core.provider.doubao

/**
 * 豆包签到脚本：**直接在活动页上下文里调接口**，不靠抓页面文案。
 *
 * ## 为什么必须带一整套查询参数
 *
 * 第一版只发了 body `{"campaign_group_code":...}`，上游回：
 * `code=1 msg=invalid param`。
 *
 * 真实活动页的请求带 20+ 个查询参数（aid / device_id / web_id / tea_uuid /
 * pc_version / runtime_version …），缺任何一个都判 `invalid param`。
 * 参数清单来自 LAVARONG/DoubaoWork2API 的 checkin.py（2026-12-09 在线验证）。
 *
 * ## 关键常量
 *
 * - `aid=497858`：**网页版**的 app id（不是客户端的 1044603/582478）
 * - `web_id`：活动页身份，没有时向 `mcs.doubao.com/webid` 注册一个
 * - `tea_uuid` 与 `web_id` 同值
 * - UA 要加 ` SamanExplorer` 后缀（活动页在客户端里的标识）
 *
 * ## 流程
 *
 * 查状态 → 未签则领 → 再查一次确认。只有复查通过才算成功。
 */
object DoubaoCheckin {

    /** 标识。用独立的 id，**不注册进 provider 列表**。 */
    const val ID = "doubao"

    /** 活动页。 */
    const val CLAIM_PAGE = "https://www.doubao.com/pc/agent-explore?enter_method=fixed_entry"

    /**
     * 桌面 UA —— 关键。
     *
     * 这是豆包网关 1.5.5 `CheckInActivity.buildWebView()` 里的原文。
     * 手机 UA 会被判为「该活动仅支持在豆包电脑版参与」，页面直接空白。
     */
    const val DESKTOP_UA =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/147.0.0.0 Safari/537.36 SamanthaDoubao/2.33.3"

    /** 登录态需要的 Cookie 域名。 */
    const val COOKIE_HOST = "https://www.doubao.com"

    /**
     * 注入脚本。
     *
     * 在**页面上下文**里发请求，所以 Cookie 自动带上，不需要手动拼。
     * 查询参数按官方活动页的实际顺序与取值拼装。
     */
    fun claimJs(): String = """
(function(){
  if (window.__tydDbRunning) { try{TYD.log('skip');}catch(e){} return; }
  window.__tydDbRunning = true;
  function log(m) { try { TYD.log(String(m)); } catch(e) {} }
  function done(ok, msg, points) {
    try { TYD.result(ok ? '1' : '0', String(msg), String(points || 0)); } catch(e) {}
    window.__tydDbRunning = false;
  }

  var GROUP = 'pc_incentive_task_mvp_v3';
  var WEB_AID = '497858';        // 网页版 app id（不是客户端的）
  var TEA_APP_ID = 582478;       // 注册 web_id 用
  var WEB_VERSION = '5.76.40';
  var ACTIVITY_URL = 'https://www.doubao.com/pc/agent-explore?enter_method=fixed_entry';

  // 活动页 UA 要带 SamanExplorer 后缀
  var UA = navigator.userAgent;
  if (UA.indexOf('SamanExplorer') < 0) UA = UA + ' SamanExplorer';

  function enc(v) { return encodeURIComponent(v); }

  // ── ① 拿 web_id（页面上没有就注册一个）────────────────
  function getWebId() {
    // 页面自己的埋点可能已注册过，先从 localStorage 找
    try {
      var keys = ['web_id', 'WEB_ID', 'tea_web_id'];
      for (var i = 0; i < keys.length; i++) {
        var v = localStorage.getItem(keys[i]);
        if (v && String(v).length > 5) { log('web_id from ls: ' + v); return Promise.resolve(String(v)); }
      }
    } catch(e) {}
    return fetch('https://mcs.doubao.com/webid', {
      method: 'POST',
      headers: {'Content-Type': 'application/json'},
      body: JSON.stringify({app_id: TEA_APP_ID, url: ACTIVITY_URL, user_agent: UA, referer: '', user_unique_id: ''}),
      credentials: 'include'
    }).then(function(r){ return r.json(); }).then(function(j){
      var id = j && j.web_id ? String(j.web_id) : '';
      if (!id) throw new Error('注册 web_id 失败');
      log('web_id registered: ' + id);
      return id;
    }).catch(function(e){
      // 兜底：mcs 不可达时用「毫秒时间戳 + 随机」拼一个 19 位数字。
      // 上游只校验它是纯数字长串（成功那次的 web_id 也是同一形态）。
      // 宁可带一个可能不被采信的 id 往下走，也不要整轮卡死在 Failed to fetch ——
      // 那样连「今天已签到」都读不出来，界面就成"查询失败"了。
      var fb = String(Date.now()) + String(Math.floor(Math.random() * 900000 + 100000));
      log('web_id 注册失败(' + (e && e.message ? e.message : e) + ')，用本地兜底 ' + fb);
      return fb;
    });
  }

  // ── ② 拼查询串（顺序与官方活动页一致）────────────────
  function queryOf(webId) {
    var p = [
      ['version_code', '20800'], ['language', 'zh'], ['device_platform', 'web'],
      ['doubao_device_platform', 'web'], ['aid', WEB_AID], ['os', ''], ['real_aid', WEB_AID],
      ['pkg_type', 'release_version'], ['device_id', ''], ['pc_version', WEB_VERSION],
      ['doubao_pc_version', WEB_VERSION], ['web_id', webId], ['tea_uuid', webId],
      ['region', ''], ['sys_region', ''], ['samantha_web', '1'], ['web_platform', 'desktop'],
      ['use-olympus-account', '1'], ['web_tab_id', 'f' + Math.random().toString(16).slice(2, 34)],
      ['runtime_version', WEB_VERSION], ['runtime', 'web']
    ];
    return p.map(function(kv){ return kv[0] + '=' + enc(kv[1]); }).join('&');
  }

  function post(path, q, body) {
    return fetch(path + '?' + q, {
      method: 'POST',
      headers: {'Content-Type': 'application/json', 'agw-js-conv': 'str'},
      body: JSON.stringify(body),
      credentials: 'include'
    }).then(function(r){ return r.text(); }).then(function(t){
      log(path + ' -> ' + t.slice(0, 250));
      return t;
    });
  }

  // ── ③ 查状态 ──────────────────────────────────────
  function queryState(q) {
    return post('/alice/ug/campaign/v3/detail/', q, {campaign_group_code: GROUP})
      .then(function(t){
        var j = null; try { j = JSON.parse(t); } catch(e) { throw new Error('detail 非 JSON'); }
        if (String(j.code) !== '0' && String(j.code) !== '200') {
          throw new Error('detail code=' + j.code + ' msg=' + (j.msg || j.message || ''));
        }
        var data = j.data || {};
        var total = ((data.progress || {}).total_amount) || 0;
        var sign = null;
        (data.tasks || []).forEach(function(x){
          if (x.campaign_code === 'daily_signin') sign = x.daily_checkin || {};
        });
        if (!sign) throw new Error('活动里没有每日签到任务');
        return {checkedToday: !!sign.checked_in_today, total: total, sign: sign};
      });
  }

  // ── 主流程 ────────────────────────────────────────
  getWebId().then(function(webId){
    var q = queryOf(webId);
    return queryState(q).then(function(st){
      if (st.checkedToday) { done(true, '今日已签到', st.total); return; }
      log('未签到，开始领取');
      return post('/alice/ug/campaign/landing/checkin', q, {scene: GROUP})
        .then(function(raw){
          // 不管领取接口回什么，都复查：只有复查通过才算数
          return queryState(q).then(function(after){
            if (after.checkedToday) {
              var amt = ((after.sign.reward || {}).reward_amount) || 0;
              done(true, '签到成功 +' + amt, after.total);
            } else {
              var j = null; try { j = JSON.parse(raw); } catch(e) {}
              done(false, (j && (j.msg || j.message || j.details)) || '领取后仍未签到', after.total);
            }
          });
        })
        .catch(function(e){
          return queryState(q).then(function(after){
            if (after.checkedToday) done(true, '已签到', after.total);
            else done(false, '领取失败：' + e, 0);
          }).catch(function(){ done(false, '领取失败：' + e, 0); });
        });
    });
  }).catch(function(e){
    done(false, '查询失败：' + (e && e.message ? e.message : e), 0);
  });

  setTimeout(function(){
    if (window.__tydDbRunning) done(false, '接口超时', 0);
  }, 15000);
})();
    """.trimIndent()

    // ------------------------------------------------------------------ 凭证

    /**
     * 从 Cookie 串里挑出豆包登录态。
     *
     * 豆包靠 `sessionid` / `sessionid_ss` 鉴权，`ttwid` 是设备标识。
     * 缺 sessionid 一定没登录，直接判失败而不是打页面白跑一趟。
     */
    fun hasLoginCookie(cookie: String): Boolean =
        cookie.contains("sessionid=") || cookie.contains("sessionid_ss=")

    /** 只要 Cookie 里确实有登录态，页面自己就能完成签到。 */
    fun cookieUsable(cookie: String): Boolean = hasLoginCookie(cookie)
}
