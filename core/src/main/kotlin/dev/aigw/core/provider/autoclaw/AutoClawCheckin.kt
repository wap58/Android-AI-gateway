package dev.aigw.core.provider.autoclaw

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * 澳龙（AutoClaw）2026-12 起的**新签到 / 新活动**协议实现。
 *
 * ## 背景（2026-12-18 实测 + GitHub 最新反代核对）
 * 旧的 `autoclaw-task-list` / `autoclaw-task-complete`（`daily_signin`）两个 host 全部 **404**
 * ——官方下线了旧签到接口，现在并存两套新机制（来源：ProvidersPlugin/Agent2Providers
 * `wasm/autoclaw/src/checkin_card.rs` + `promotion.rs`、magpie-community/plugins
 * `packages/autoclaw/index.mjs`、techysy/CreditDaddy `src/autoclawClient.js`）：
 *
 * 1. **连续签到卡片**（2.6 客户端，`identity_gateway`）
 *    - `GET  /asset-operation/api/v1/checkin/card`
 *    - `POST /asset-operation/api/v1/checkin/claim`  `{client_request_id}`
 *    - 头：X-Version 2.6.0 / X-Channel official / X-Tm win / zwork UA
 *    - 拒绝码：650301 不可领、650302 发放中、650303 身份不可用、650304 已领
 *
 * 2. **登录活跃 / Weekly Perks 福利**（活动奖励，无领取接口，到账即算）
 *    - `POST /userapi/v1/user-info`  `{source_id:"autoclaw", device_id}`
 *    - ★ 必须带 2.x 客户端指纹：`X-Version: 2.2.0`、`X-Tm: win-x64`、
 *      `X-Channel: AutoClaw20`、`User-Agent: AutoClaw/2.2.0 (win-x64)`
 *      （旧的 `X-Tm: linux` + `X-Channel: official` 不会触发发放）
 *    - 到账核对：`GET /agent-assetmgr/api/v1/ledgers_std?...&flow_direction=income`
 *      看 `metadata.event_type` 前缀 `autoclaw_user_active*` /
 *      `autoclaw_user_signup_day*` / `autoclaw_weekly_perks*`（或 activity_id 同前缀）
 *      且 `metadata.grant_date == 今天（北京）`
 *
 * 3. **新手任务**（已从 task-list 挪到 identity-tasks）
 *    - `GET  /agent-assetmgr/api/v1/identity-tasks?...`
 *    - `POST /agent-assetmgr/api/v1/identity-tasks/complete` `{biz_app_id, client_version, os, source_id, device_id, task_category}`
 */
internal class AutoClawCheckin(
    private val hooks: (String) -> Unit = {},
    private val deviceIdOf: (AutoClawCredential) -> String = { "" },
) {

    /** 一次签到尝试的结果（卡片 + 活跃福利汇总后给上层）。 */
    data class Result(
        val ok: Boolean,
        /** "claimed" 新领到 / "already" 今日已领 / "failed" 失败。 */
        val kind: String,
        val message: String,
        val amount: Long = 0,
        val streak: Int = 0,
    )

    // ------------------------------------------------------------------ 连续签到卡片

    /**
     * 2.6 连续签到卡片：读卡片 → 未领则 claim → 回读确认。
     *
     * 返回 `Result`（ok 与 kind 口径同上）；卡片对账号隐藏（`card_visible != true`）
     * 视为「没开放」→ ok=true + kind=already + 说明。
     */
    fun checkinCard(credential: AutoClawCredential): Result {
        val today = todayKey()
        val (s, text) = cardRequest(credential, "GET", AutoClawConstants.PATH_CHECKIN_CARD, null)
        if (isAuthDead(s, text)) return Result(false, "failed", "登录已失效，请重新登录")
        val root = parseObj(text) ?: return Result(false, "failed", "连续签到卡片无法解析（HTTP $s）")
        val code = codeOf(root)
        if (code != null && code != 0L) {
            return when (code) {
                AutoClawConstants.CODE_CHECKIN_NOT_ELIGIBLE -> Result(true, "already", "连续签到不可领（$code）")
                AutoClawConstants.CODE_CHECKIN_PROCESSING -> Result(false, "failed", "连续签到奖励发放中，稍后再查")
                AutoClawConstants.CODE_CHECKIN_IDENTITY_UNAVAILABLE -> Result(false, "failed", "连续签到身份暂不可用（$code）")
                AutoClawConstants.CODE_CHECKIN_ALREADY_CLAIMED -> Result(true, "already", "今日连续签到已领")
                else -> Result(false, "failed", "连续签到卡片读取失败（$code）")
            }
        }
        val data = root.obj("data") ?: return Result(false, "failed", "连续签到卡片缺少 data")
        val bizDate = data.str("biz_date")
        if (bizDate.isNotEmpty() && bizDate < today) {
            // 服务端还没跨日（北京 0 点前/延迟）：不能报「今日已领」把当天锁死 → 判可重试
            return Result(false, "failed", "连续签到尚未跨日（服务端日期 $bizDate），稍后再试")
        }
        if (data.get("card_visible")?.takeIf { it.isJsonPrimitive }?.asBoolean != true) {
            return Result(true, "already", "当前账号未开放连续签到卡片")
        }
        val status = data.str("claim_status").lowercase()
        val streak0 = streakOf(data)
        if (status == "claimed") {
            val credit = longOf(data, "claimed_amount")
            return Result(true, "already", if (credit > 0) "今日连续签到已领（+$credit）" else "今日连续签到已领", credit, streak0)
        }
        if (status == "processing") return Result(false, "failed", "连续签到奖励发放中，稍后再查")

        // 未领 → 领取
        val body = JsonObject().apply { addProperty("client_request_id", UUID.randomUUID().toString()) }.toString()
        val (cs, ctext) = cardRequest(credential, "POST", AutoClawConstants.PATH_CHECKIN_CLAIM, body)
        if (isAuthDead(cs, ctext)) return Result(false, "failed", "登录已失效，请重新登录")
        val croot = parseObj(ctext) ?: return Result(false, "failed", "连续签到领取无法解析（HTTP $cs）")
        val ccode = codeOf(croot)
        if (ccode != null && ccode != 0L) {
            return when (ccode) {
                AutoClawConstants.CODE_CHECKIN_ALREADY_CLAIMED -> Result(true, "already", "今日连续签到已领", 0, streak0)
                AutoClawConstants.CODE_CHECKIN_NOT_ELIGIBLE -> Result(true, "already", "连续签到不可领")
                AutoClawConstants.CODE_CHECKIN_PROCESSING -> Result(false, "failed", "连续签到奖励发放中，稍后再查")
                AutoClawConstants.CODE_CHECKIN_IDENTITY_UNAVAILABLE -> Result(false, "failed", "连续签到身份暂不可用")
                else -> Result(false, "failed", "连续签到领取失败（$ccode）")
            }
        }
        val d = croot.obj("data") ?: return Result(false, "failed", "连续签到领取缺少 data")
        val result = d.str("result").lowercase()
        val credit = longOf(d, "claimed_amount")
        val streak = streakOf(d).let { if (it > 0) it else streak0 }
        val items = d.get("items")?.takeIf { it.isJsonArray }?.asJsonArray
        val allReplayed = items != null && items.size() > 0 && items.all {
            it.takeIf { e -> e.isJsonObject }?.asJsonObject?.get("replayed")?.takeIf { r -> r.isJsonPrimitive }?.asBoolean == true
        }
        // ★ partial_success 不能当成功：官方/参照实现都判失败并「稍后重试」，
        //   否则当天被标成已领（done），剩下没发的那部分就再也不补领了。
        if (result == "partial_success") {
            return Result(false, "failed",
                if (credit > 0) "连续签到部分到账 +$credit，其余稍后重试" else "连续签到部分到账，其余稍后重试",
                credit, streak)
        }
        if (result != "success") {
            return Result(false, "failed", "连续签到领取未成功（${result.ifEmpty { "无结果" }}）")
        }
        if (allReplayed) {
            return Result(true, "already", "今日连续签到已领", credit, streak)
        }
        // ★ 领取后回读卡片确认（参照实现 verify_after_claim）：接口说 success 但卡片仍 unclaimed
        //   → 不冒报成功，让人能再试。最多再读一次（给服务端 800ms 落账）。
        var verify = readCardStatus(credential)
        if (verify.first == "unclaimed") {
            Thread.sleep(800)
            verify = readCardStatus(credential)
        }
        if (verify.first == "unclaimed") {
            return Result(false, "failed", "连续签到提交后复核卡片仍为未领取，请稍后重试")
        }
        val serverCredit = if (verify.first == "claimed" && verify.second > 0) verify.second else credit
        return Result(true, "claimed",
            "连续签到" + (if (serverCredit > 0) " +$serverCredit" else "") + (if (streak > 0) " · 连签 $streak 天" else ""),
            if (serverCredit > 0) serverCredit else credit, streak)
    }

    /**
     * 回读卡片状态：`(status, claimedAmount)`，status ∈ claimed / processing / unclaimed / unknown。
     * 只读，不存状态（多账号并发安全）。
     */
    private fun readCardStatus(credential: AutoClawCredential): Pair<String, Long> {
        val (s, text) = cardRequest(credential, "GET", AutoClawConstants.PATH_CHECKIN_CARD, null)
        if (s !in 200..299) return "unknown" to 0L
        val root = parseObj(text) ?: return "unknown" to 0L
        val code = codeOf(root)
        if (code != null && code != 0L) return "unknown" to 0L
        val data = root.obj("data") ?: return "unknown" to 0L
        if (data.get("card_visible")?.takeIf { it.isJsonPrimitive }?.asBoolean != true) return "unknown" to 0L
        val st = data.str("claim_status").lowercase()
        val amount = longOf(data, "claimed_amount")
        val status = when (st) {
            "claimed" -> "claimed"
            "processing" -> "processing"
            else -> "unclaimed"
        }
        return status to amount
    }

    // ------------------------------------------------------------------ 登录活跃 / Weekly Perks

    /**
     * 触发登录活跃（2.x 客户端指纹）并核对今日活动福利到账。
     *
     * 返回 `today`：今日活动入账合计（0 = 未到账 / 不在活动期）。
     * 调用方拿到 >0 时应在文案里如实报出。
     */
    fun triggerLoginActive(credential: AutoClawCredential): Long {
        val body = JsonObject().apply {
            addProperty("source_id", AutoClawConstants.SOURCE_ID)
            addProperty("device_id", deviceIdOf(credential))
        }.toString()
        val (s, text) = activeRequest(credential, AutoClawConstants.CN_USER_API + "/userapi/v1/user-info", body)
        val ok = s in 200..299 && (codeOf(parseObj(text) ?: JsonObject()) ?: 0L) == 0L
        hooks("AutoClaw 登录活跃 user-info HTTP $s${if (ok) "" else "：" + text.take(160)}")
        if (!ok) return 0L
        Thread.sleep(SETTLE_MS)
        return todayRewardPoints(credential)
    }

    /** 读积分收入流水，合计「今天（北京）到账的活动福利」。 */
    fun todayRewardPoints(credential: AutoClawCredential): Long {
        val today = todayKey()
        val (s, text) = signedRequest(credential, "GET", AutoClawConstants.PATH_LEDGERS_STD, null)
        if (s !in 200..299) {
            hooks("AutoClaw 积分流水 HTTP $s：${text.take(160)}")
            return 0L
        }
        val root = parseObj(text) ?: return 0L
        val arr = root.obj("data")?.get("entries")?.takeIf { it.isJsonArray }?.asJsonArray ?: return 0L
        var sum = 0L
        for (el in arr) {
            val e = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            if (!isRewardEntry(e)) continue
            val meta = e.obj("metadata") ?: continue
            val grantDate = meta.str("grant_date")
            // grant_date 缺省时退回 occurred_at 的日期前半段（不同版本字段名不一）
            val day = if (grantDate.isNotEmpty()) grantDate else e.str("occurred_at").take(10)
            if (day != today) continue
            if (e.str("mutation_type").lowercase() in setOf("debit", "expire")) continue
            val amt = longOf(e, "amount")
            if (amt > 0) sum += amt
        }
        return sum
    }

    /** `metadata.event_type` / `activity_id` 是否为活动福利（对齐 Agent2Providers promotion.rs）。 */
    private fun isRewardEntry(e: JsonObject): Boolean {
        val meta = e.obj("metadata") ?: return false
        val event = meta.str("event_type")
        val activity = meta.str("activity_id")
        if (event.startsWith("autoclaw_user_active") ||
            event.startsWith("autoclaw_user_signup_day") ||
            event.startsWith("autoclaw_weekly_perks") ||
            event.contains("weekly_perks")
        ) return true
        return activity.startsWith("autoclaw_user_active_reward") ||
            activity.startsWith("autoclaw_user_active_bonus") ||
            activity.startsWith("autoclaw_new_user_day_1_to_7_bonus") ||
            activity.startsWith("autoclaw_weekly_perks") ||
            activity.contains("weekly_perks")
    }

    // ------------------------------------------------------------------ 新手任务（identity-tasks）

    data class NewbieTask(val category: String, val title: String, val reward: Long, val status: String)

    /** 拉新手任务列表（identity-tasks）。 */
    fun listNewbieTasks(credential: AutoClawCredential): List<NewbieTask> {
        val (s, text) = signedRequest(credential, "GET", AutoClawConstants.PATH_IDENTITY_TASKS, null)
        if (s !in 200..299) {
            hooks("AutoClaw 新手任务列表 HTTP $s：${text.take(160)}")
            return emptyList()
        }
        val root = parseObj(text) ?: return emptyList()
        val arr = root.obj("data")?.get("tasks")?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()
        return arr.mapNotNull { el ->
            val o = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val cat = o.str("task_category").ifEmpty { o.str("category") }.ifEmpty { o.str("id") }
            if (cat.isEmpty()) return@mapNotNull null
            NewbieTask(
                category = cat,
                title = o.str("title").ifEmpty { o.str("task_name") }.ifEmpty { o.str("name") }.ifEmpty { cat },
                reward = longOf(o, "reward_points"),
                status = o.str("status").lowercase(),
            )
        }
    }

    /** 领取一个新手任务（仅当 status == "claim"）。 */
    fun claimNewbieTask(credential: AutoClawCredential, category: String): Boolean {
        val body = JsonObject().apply {
            addProperty("biz_app_id", "autoclaw")
            addProperty("client_version", AutoClawConstants.ACTIVE_VERSION)
            addProperty("os", "win")
            addProperty("source_id", AutoClawConstants.SOURCE_ID)
            addProperty("device_id", deviceIdOf(credential))
            addProperty("task_category", category)
        }.toString()
        val (s, text) = signedRequest(credential, "POST", AutoClawConstants.PATH_IDENTITY_COMPLETE, body)
        val root = parseObj(text)
        val code = root?.let { codeOf(it) }
        val ok = s in 200..299 && (code == null || code == 0L) && !text.contains("\"error\"")
        hooks("AutoClaw 新手任务领取 $category → HTTP $s ${text.take(160)}")
        return ok
    }

    // ------------------------------------------------------------------ HTTP

    /** 2.6 连续签到卡片请求头（对齐 Agent2Providers `checkin_card` 与 magpie `checkinHeaders`）。 */
    private fun cardRequest(credential: AutoClawCredential, method: String, path: String, body: String?): Pair<Int, String> {
        val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "zwork/${AutoClawConstants.CARD_VERSION} Chrome/${AutoClawConstants.CARD_UA_CHROME} " +
            "Electron/${AutoClawConstants.CARD_UA_ELECTRON} Safari/537.36"
        val ts = (System.currentTimeMillis() / 1000).toString()
        val headers = linkedMapOf(
            "Content-Type" to "application/json",
            "Accept" to "application/json",
            "User-Agent" to ua,
            "X-Version" to AutoClawConstants.CARD_VERSION,
            "X-Tm" to "win",
            "X-Product" to "autoclaw",
            "X-Auth-Appid" to AutoClawConstants.APP_ID,
            "X-Auth-TimeStamp" to ts,
            "X-Auth-Sign" to AutoClawConstants.sign(ts.toLong()),
            "X-Lang" to "zh-CN",
            "X-Channel" to "official",
            "X-Request-ID" to UUID.randomUUID().toString(),
            "x-trace-id" to UUID.randomUUID().toString(),
        )
        val token = AutoClawConstants.stripBearer(credential.accessToken)
        if (token.isNotEmpty()) headers["Authorization"] = "Bearer $token"
        return http(AutoClawConstants.CN_USER_API + path, method, headers, body)
    }

    /** 登录活跃 / user-info 的 2.x 指纹头（Agent2Providers `headers::active`）。 */
    private fun activeRequest(credential: AutoClawCredential, url: String, body: String): Pair<Int, String> {
        val ts = (System.currentTimeMillis() / 1000).toString()
        val headers = linkedMapOf(
            "Content-Type" to "application/json",
            "Accept" to "*/*",
            "User-Agent" to "AutoClaw/${AutoClawConstants.ACTIVE_VERSION} (win-x64)",
            "X-Version" to AutoClawConstants.ACTIVE_VERSION,
            "X-Tm" to "win-x64",
            "X-Product" to "autoclaw",
            "X-Auth-Appid" to AutoClawConstants.APP_ID,
            "X-Auth-TimeStamp" to ts,
            "X-Auth-Sign" to AutoClawConstants.sign(ts.toLong()),
            "X-Trace-Id" to randomHex(16),
            "X-Lang" to "zh-CN",
            "X-Channel" to "AutoClaw20",
            "Authorization" to "Bearer " + AutoClawConstants.stripBearer(credential.accessToken),
        )
        return http(url, "POST", headers, body)
    }

    /** 通用签名请求（identity-tasks / ledgers_std）。头集合：userApiHeaders + authorization。 */
    private fun signedRequest(credential: AutoClawCredential, method: String, path: String, body: String?): Pair<Int, String> {
        val headers = AutoClawConstants.userApiHeaders(credential.accessToken).toMutableMap()
        // userApiHeaders 里 X-Tm 是 linux —— LLM 域才不能发 linux，这里保持与参考实现一致（win）
        headers["X-Tm"] = "win"
        headers["X-Version"] = "1.18.5"
        return http(AutoClawConstants.CN_USER_API + path, method, headers, body)
    }

    private fun http(url: String, method: String, headers: Map<String, String>, body: String?): Pair<Int, String> = try {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            for ((k, v) in headers) setRequestProperty(k, v)
            if (body != null) {
                doOutput = true
                val bytes = body.toByteArray(Charsets.UTF_8)
                setFixedLengthStreamingMode(bytes.size)
                outputStream.use { it.write(bytes) }
            }
        }
        val status = conn.responseCode
        val text = runCatching {
            (if (status in 200..299) conn.inputStream else conn.errorStream)
                ?.readBytes()?.toString(Charsets.UTF_8).orEmpty()
        }.getOrDefault("")
        runCatching { conn.disconnect() }
        status to text
    } catch (e: Exception) {
        hooks("AutoClaw 签到请求异常 ${e.javaClass.simpleName}：${e.message}")
        0 to ""
    }

    // ------------------------------------------------------------------ 小工具

    private fun isAuthDead(status: Int, text: String): Boolean {
        if (status == 401 || status == 403) return true
        val code = parseObj(text)?.let { codeOf(it) } ?: return false
        return code == 410000L || code == 400000L
    }

    private fun parseObj(text: String): JsonObject? =
        runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()

    private fun codeOf(o: JsonObject): Long? =
        o.get("code")?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asLong }.getOrNull() }

    private fun longOf(o: JsonObject, key: String): Long =
        o.get(key)?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asLong }.getOrNull() } ?: 0L

    private fun streakOf(data: JsonObject): Int {
        val s = data.obj("daily")?.obj("streak") ?: data.obj("streak") ?: return 0
        return (longOf(s, "current_streak_days").let { if (it > 0) it else longOf(s, "projected_current_streak_days") }).toInt()
    }

    private fun randomHex(len: Int): String {
        val bytes = ByteArray((len + 1) / 2)
        java.security.SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }.take(len)
    }

    /** 北京日期（与上游 grant_date / biz_date 同口径）。 */
    private fun todayKey(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("Asia/Shanghai")
        return fmt.format(Date())
    }

    private fun JsonObject.obj(key: String): JsonObject? =
        get(key)?.takeIf { it.isJsonObject }?.asJsonObject

    private fun JsonObject.str(key: String): String =
        get(key)?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asString }.getOrNull() }.orEmpty()

    companion object {
        private const val SETTLE_MS = 1500L
    }
}
