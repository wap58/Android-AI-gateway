package dev.aigw.core.gateway

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.core.provider.ChatCall
import dev.aigw.core.provider.ErrorKind
import dev.aigw.core.provider.OpenAiSseAggregator
import dev.aigw.core.provider.SSE_DONE
import dev.aigw.core.usage.CallLogStore
import dev.aigw.core.usage.CallRecord
import dev.aigw.core.usage.CallStatus
import dev.aigw.core.util.CappedStringBuilder
import dev.aigw.core.util.arrayOrNull
import dev.aigw.core.util.asObjectOrNull
import dev.aigw.core.util.longOrNull
import dev.aigw.core.util.newCompletionId
import dev.aigw.core.util.objOrNull
import dev.aigw.core.util.stringOrNull
import fi.iki.elonen.NanoHTTPD
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * 网关的 HTTP 层。
 *
 * 对 provider 无感知：解析模型名的 `provider/` 前缀 → 选号 → 调 `provider.openChat` →
 * 原样透传（流式）或直接返回（非流式）。协议差异全部封在各 provider 内部。
 */
class GatewayHttpServer(
    private val engine: GatewayEngine,
    host: String?,
    port: Int,
) : NanoHTTPD(host, port) {

    /** 有界线程池：在途/排队数供 /metrics 与 /v1/health 读取。 */
    private val asyncRunner = BoundedAsyncRunner(onReject = { engine.logWarn(it) })

    init {
        // 默认的 thread-per-request 无上限也无排队：慢客户端（建连后不发数据）会把线程顶到内存上限，
        // 表现为整机卡死而不是报错。换有界线程池——线程封顶、超出进有界队列、队列也满才拒绝。
        setAsyncRunner(asyncRunner)
    }

    /** 当前「在途 / 排队」请求数。 */
    fun queueSnapshot(): Pair<Int, Int> = asyncRunner.snapshot()

    fun listeningAddress(): String = (hostname ?: "0.0.0.0") + ":" + listeningPort

    /**
     * 每个客户端连接建立后立刻关掉 Nagle 算法。
     *
     * NanoHTTPD 2.3.1 全程没有 `setTcpNoDelay`，Java `Socket` 默认 `TCP_NODELAY=false`：
     * SSE 每帧都是几十字节的小包，开 Nagle 时内核会把小包攒着等 ACK，
     * 客户端看到的就是「一卡一卡」地出字（loopback 上不明显，局域网/跨设备非常明显）。
     * Go 版 `net/http` 的 Dialer 默认是 `SetNoDelay(true)`，这就是两者体感差的主要来源。
     */
    override fun createClientHandler(finalAccept: java.net.Socket, inputStream: java.io.InputStream): NanoHTTPD.ClientHandler {
        runCatching { finalAccept.tcpNoDelay = true }
        return super.createClientHandler(finalAccept, inputStream)
    }

    override fun serve(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val uri = session.uri.trimEnd('/').ifEmpty { "/" }
        val response = try {
            when {
                session.method == NanoHTTPD.Method.OPTIONS -> run { drainBody(session); preflight() }
                session.method == NanoHTTPD.Method.POST && uri == "/v1/chat/completions" -> chatCompletions(session)
                session.method == NanoHTTPD.Method.GET && uri == "/v1/models" -> models(session)
                // 可观测内部 API：均只给本机（凭据信息与账号昵称不外泄到局域网）
                session.method == NanoHTTPD.Method.GET && uri == "/v1/health" -> health(session)
                session.method == NanoHTTPD.Method.GET && uri == "/v1/route" -> routePreview(session)
                session.method == NanoHTTPD.Method.GET && uri == "/v1/usage" -> usageSummary(session)
                session.method == NanoHTTPD.Method.GET && uri == "/v1/usage/requests" -> usageRequests(session)
                // Prometheus 拉取端点：只给本机（与 /v1/health 同权限，不向局域网暴露）
                session.method == NanoHTTPD.Method.GET && uri == "/metrics" -> metrics(session)
                // 临时：手动触发供应商动作（测试成长任务用，发版前删除）
                session.method == NanoHTTPD.Method.POST && uri == "/v1/act" -> dbgAction(session)
                // 临时：看某个账号的成长任务原始清单
                session.method == NanoHTTPD.Method.GET && uri == "/v1/dbg/tasks" -> dbgTasks(session)
                // 临时：查小程序活动任务（portal/activity）
                session.method == NanoHTTPD.Method.GET && uri == "/v1/dbg/campaign" -> dbgCampaign(session)
                // 临时：看连续签到与补签卡状态
                session.method == NanoHTTPD.Method.GET && uri == "/v1/dbg/streak" -> dbgStreak(session)
                session.method == NanoHTTPD.Method.GET && uri == "/v1/dbg/autoclaw-ledger" -> dbgAutoClawLedger(session)
                session.method == NanoHTTPD.Method.GET && uri == "/v1/dbg/logs" -> dbgLogs(session)
                session.method == NanoHTTPD.Method.GET && uri == "/v1/dbg/doubao" -> dbgDoubao(session)
                // 临时诊断：小浣熊新签到机制（阿里云验证码）的 prepare/claim 探测
                session.method == NanoHTTPD.Method.GET && uri == "/v1/dbg/raccoon-claim" -> dbgRaccoonClaim(session)
                session.method == NanoHTTPD.Method.GET && uri == "/v1/credits" || uri == "/credits" || uri == "/v1/v1/credits" -> credits(session)
                session.method == NanoHTTPD.Method.GET && uri == "/healthz" ->
                    NanoHTTPD.newFixedLengthResponse(SimpleStatus(200, "OK"), "text/plain; charset=utf-8", "ok")
                session.method == NanoHTTPD.Method.GET && uri == "/authorize" -> authorize(session)
                else -> run {
                    // 错误响应前先消费掉请求体：残留字节会被 keep-alive 上的下一个请求当成请求行，
                    // 客户端看到的就是 NanoHTTPD 的「BAD REQUEST: Missing URI. Usage: GET /example/file.html」
                    drainBody(session)
                    errorResponse(404, "not_found", "未知路径：$uri")
                }
            }
        } catch (e: Throwable) {
            // 用 Throwable 而不是 Exception：脱敏等路径上可能出现
            // OutOfMemoryError / StackOverflowError，它们是 Error 不是 Exception，
            // 用 Exception 接不住，结果就是整个进程被打崩、连日志都留不下。
            engine.logError("处理 $uri 失败：${e.javaClass.simpleName}: ${e.message}")
            val st = e.stackTrace.take(12).joinToString(" | ") { it.className.substringAfterLast('.') + "." + it.methodName + ":" + it.lineNumber }
            engine.logError("堆栈：$st")
            runCatching { errorResponse(500, "internal_error", e.message ?: "网关内部错误") }
                .getOrElse { NanoHTTPD.newFixedLengthResponse(SimpleStatus(500, "Error"), "text/plain", "internal error") }
        }
        return response.withCors()
    }

    /**
     * 浏览器里跑的客户端（各种 Web UI）会先发 OPTIONS 预检，不答应就会被浏览器拦掉，
     * 界面上看起来就是「连不上」。
     */
    private fun preflight(): NanoHTTPD.Response =
        NanoHTTPD.newFixedLengthResponse(SimpleStatus(204, "No Content"), "text/plain; charset=utf-8", "")

    /** 流式响应自己写头（已含 CORS），这里的 addHeader 对它无效但无害。 */
    private fun NanoHTTPD.Response.withCors(): NanoHTTPD.Response = apply {
        addHeader("Access-Control-Allow-Origin", "*")
        addHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        addHeader("Access-Control-Allow-Headers", "*")
        // 非流式响应一律不复用连接：NanoHTTPD 的 keep-alive 是「处理完再阻塞读下一个请求」，
        // 空闲连接会一直占着工作线程直到 socket 读超时，并发一多线程就被这些空转连接吃光，
        // 真正要转发的请求只能排队。OpenAI 客户端每次请求都新建连接，放弃复用代价极小。
        if (this !is SseResponse) closeConnection(true)
    }

    // ------------------------------------------------------------------ 端点

    private fun models(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        if (!authorized(session)) return unauthorized(session)
        // 只对外暴露开放名单内的模型（未启用过滤时等价于全量）
        val base = OpenAiApi.modelList(engine.exposedModels())
        // 意图路由开启时多列一个虚拟模型 `auto`（裸 id，不带前缀）：客户端只需选它，
        // 网关按意图改派到映射的目标模型
        if (!engine.intentRouterSettings().isActive) return json(200, base)
        val obj = runCatching { JsonParser.parseString(base).asJsonObject }.getOrNull() ?: return json(200, base)
        obj.getAsJsonArray("data")?.add(JsonObject().apply {
            addProperty("id", dev.aigw.core.gateway.IntentRouterSettings.AUTO_MODEL_ID)
            addProperty("name", "自动（按意图选模型）")
            addProperty("display_name", "自动（按意图选模型）")
            addProperty("object", "model")
            addProperty("created", OpenAiApi.CREATED)
            addProperty("owned_by", "auto")
        })
        return json(200, obj.toString())
    }

    /** 聚合额度与配额查询端点：包含各供应商剩余额度及 Antigravity 的四个进度条指标。 */
    private fun dbgLogs(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        // 本机判定不能只看 remoteIp：内网穿透把公网请求经 127.0.0.1 转进来，
        // 暴露出去时一律不认「本机免 Key/免鉴权」。
        if (!isTrustedLoopback(session)) return json(403, "{}")
        val filter = session.parms["grep"].orEmpty()
        val lines = engine.requestLog.lines()
            .asReversed()
            .filter { filter.isEmpty() || it.text.contains(filter, ignoreCase = true) }
            .take(session.parms["take"]?.toIntOrNull() ?: 200)
            .joinToString("\n") { it.text }
        return NanoHTTPD.newFixedLengthResponse(
            SimpleStatus(200, "OK"), "text/plain; charset=utf-8", lines,
        )
    }

    /** 临时诊断：GET /v1/dbg/streak?provider=codebuddy&uid=xxx */
    /**
     * 临时诊断：小浣熊签到新机制探测。
     *
     * 2026-12-10 起上游把每日签到改成两步 + 阿里云无痕验证码：
     *   ① POST /api/web/points/v2/daily-claim/prepare  → claim_token
     *   ② POST /api/web/points/v2/daily-claim {claim_token, captcha_param}
     *
     * 这个端点只做 ①，看纯 API 能不能拿到 token——拿得到说明还有免验证码路径，
     * 拿不到（或回验证码错误）说明必须走 WebView。
     */
    private fun dbgRaccoonClaim(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        if (!authorized(session)) return unauthorized(session)
        val uid = session.parms["uid"].orEmpty()
        val acc = engine.account("raccoon", uid) ?: return json(404, "{\"error\":\"no account\"}")
        val provider = engine.registry.get("raccoon") ?: return json(404, "{\"error\":\"no provider\"}")
        val out = com.google.gson.JsonObject()
        runCatching {
            val token = com.google.gson.JsonParser.parseString(acc.secret).asJsonObject
                .get("accessToken")?.asString.orEmpty()
            // ① prepare
            val conn = (java.net.URL("https://xiaohuanxiong.com/api/web/points/v2/daily-claim/prepare")
                .openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15000
                readTimeout = 20000
                doOutput = true
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("X-Client-Platform", "web")
                setRequestProperty("X-Raccoon-Language", "zh")
                setRequestProperty("Accept", "application/json, text/plain, */*")
            }
            conn.outputStream.use { it.write("{}".toByteArray()) }
            val st = conn.responseCode
            val txt = (if (st in 200..299) conn.inputStream else conn.errorStream)
                ?.readBytes()?.toString(Charsets.UTF_8).orEmpty()
            out.addProperty("prepareStatus", st)
            out.addProperty("prepareBody", txt.take(800))
            conn.disconnect()
        }.onFailure { out.addProperty("error", it.message ?: it.javaClass.simpleName) }
        return json(200, out.toString())
    }

    private fun dbgStreak(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        if (!authorized(session)) return unauthorized(session)
        val provider = session.parms["provider"].orEmpty()
        val uid = session.parms["uid"].orEmpty()
        val acc = engine.account(provider, uid) ?: return json(404, "{\"error\":\"no account\"}")
        val prov = engine.registry.get(provider) ?: return json(404, "{\"error\":\"no provider\"}")
        val out = com.google.gson.JsonObject()
        runCatching {
            val token = acc.secret.let { sec ->
                runCatching {
                    com.google.gson.JsonParser.parseString(sec).asJsonObject
                        .get("accessToken")?.asString.orEmpty()
                }.getOrDefault("")
            }
            for (path in listOf("streak", "heatmap")) {
                val c = (java.net.URL("https://www.codebuddy.cn/v2/activity/growth/$path").openConnection()
                        as java.net.HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 12000
                    readTimeout = 15000
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("X-User-Id", uid)
                }
                val st = c.responseCode
                val txt = (if (st in 200..299) c.inputStream else c.errorStream)
                    ?.readBytes()?.toString(Charsets.UTF_8).orEmpty()
                out.addProperty(path, "HTTP $st ${txt.take(800)}")
            }
        }.onFailure { out.addProperty("error", it.message ?: it.javaClass.simpleName) }
        return json(200, out.toString())
    }

    /** 临时诊断：GET /v1/dbg/autoclaw-ledger?uid=xxx —— 看澳龙今天/近期的积分收入流水（活动福利到底还发不发）。 */
    private fun dbgAutoClawLedger(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        if (!authorized(session)) return unauthorized(session)
        val uid = session.parms["uid"].orEmpty()
        val acc = engine.account("autoclaw", uid) ?: return json(404, "{\"error\":\"no account\"}")
        val out = com.google.gson.JsonObject()
        runCatching {
            val cred = com.google.gson.JsonParser.parseString(acc.secret).asJsonObject
            val token = dev.aigw.core.provider.autoclaw.AutoClawConstants.stripBearer(cred.get("accessToken")?.asString.orEmpty())
            val ts = (System.currentTimeMillis() / 1000).toString()
            val headers = linkedMapOf(
                "Content-Type" to "application/json",
                "Accept" to "*/*",
                "X-Version" to "1.18.5",
                "X-Tm" to "win",
                "X-Product" to "autoclaw",
                "X-Client-Type" to "pc",
                "X-Harness-Type" to "zcode",
                "X-Channel" to "official",
                "X-Auth-Appid" to dev.aigw.core.provider.autoclaw.AutoClawConstants.APP_ID,
                "X-Auth-TimeStamp" to ts,
                "X-Auth-Sign" to dev.aigw.core.provider.autoclaw.AutoClawConstants.sign(ts.toLong()),
                "X-Trace-Id" to java.util.UUID.randomUUID().toString(),
                "X-Lang" to "zh-CN",
                "authorization" to "Bearer $token",
            )
            val url = dev.aigw.core.provider.autoclaw.AutoClawConstants.CN_USER_API +
                dev.aigw.core.provider.autoclaw.AutoClawConstants.PATH_LEDGERS_STD
            val c = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 12000
                readTimeout = 20000
                for ((k, v) in headers) setRequestProperty(k, v)
            }
            val st = c.responseCode
            val txt = (if (st in 200..299) c.inputStream else c.errorStream)
                ?.readBytes()?.toString(Charsets.UTF_8).orEmpty()
            out.addProperty("status", st)
            out.addProperty("body", txt.take(200_000))
        }.onFailure { out.addProperty("error", it.message ?: it.javaClass.simpleName) }
        return json(200, out.toString())
    }

    /**
     * 诊断：GET /v1/dbg/doubao —— 豆包工作账号状态（cookie 是否可解析、deviceId 补齐、额度）。
     * 只返回摘要（cookie 不落地、不打印）。
     */
    private fun dbgDoubao(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        if (!isTrustedLoopback(session)) return json(403, "{}")
        // /v1/dbg/doubao?chat=1|0 → 切「对话反代」开关（等同详情页那个 switch）
        session.parms["chat"]?.let { v ->
            val cur = engine.providerSettings(dev.aigw.core.provider.doubaowork.DoubaoWorkProvider.ID)
            engine.updateProviderSettings(
                dev.aigw.core.provider.doubaowork.DoubaoWorkProvider.ID,
                cur.copy(options = cur.options + ("chatEnabled" to if (v == "1") "1" else "0")),
            )
            return json(200, """{"ok":true,"chatEnabled":"$v"}""")
        }
        // /v1/dbg/doubao?reset=1[&uid=xxx] → 重置豆包主对话（清会话缓存，下一轮新建话题）
        if (session.parms["reset"] == "1") {
            val uid = session.parms["uid"].orEmpty()
            val prov = engine.registry.get(dev.aigw.core.provider.doubaowork.DoubaoWorkProvider.ID)
                as? dev.aigw.core.provider.doubaowork.DoubaoWorkProvider
            if (prov == null) return json(404, """{"ok":false,"error":"provider missing"}""")
            val targets = if (uid.isNotEmpty()) listOf(uid) else
                runCatching { engine.accounts(prov.id).map { it.uid } }.getOrDefault(emptyList())
            var n = 0
            for (u in targets) {
                runCatching { prov.resetNativeSession(u) }
                n++
            }
            return json(200, """{"ok":true,"reset":$n}""")
        }
        val out = com.google.gson.JsonObject()
        val prov = engine.registry.get(dev.aigw.core.provider.doubaowork.DoubaoWorkProvider.ID)
        out.addProperty("providerRegistered", prov != null)

        // 1) 签到表：逐条给出 cookie 是否可用、解析结果（不打印 cookie 值）
        val entries = runCatching { engine.doubaoAccounts.all() }.getOrElse { emptyList() }
        out.addProperty("checkinAccounts", entries.size)
        val ce = com.google.gson.JsonArray()
        for (e in entries) {
            val cred = dev.aigw.core.provider.doubaowork.DoubaoWorkCredential.parse(e.cookie)
            ce.add(com.google.gson.JsonObject().apply {
                addProperty("uid", e.uid)
                addProperty("nickname", e.nickname)
                addProperty("cookieLen", e.cookie.length)
                addProperty("cookieUsable", dev.aigw.core.provider.doubao.DoubaoCheckin.cookieUsable(e.cookie))
                addProperty("hasSessionid", e.cookie.contains("sessionid="))
                addProperty("parsed", cred != null)
                addProperty("accountId", cred?.accountId ?: "")
                addProperty("credHasSession", cred?.hasSession ?: false)
            })
        }
        out.add("checkinEntries", ce)

        // 2) 再跑一次同步（幂等），报告新增数
        val added = runCatching { engine.syncDoubaoWorkAccounts() }.getOrElse { -1 }
        out.addProperty("syncAdded", added)
        out.addProperty("poolAccountsAfterSync",
            runCatching { engine.accounts(dev.aigw.core.provider.doubaowork.DoubaoWorkProvider.ID).size }.getOrDefault(-1))

        // 3) suppressed 表
        out.addProperty("suppressed", runCatching { engine.dbgSuppressedDoubaoWork() }.getOrDefault("(unreadable)"))

        // 4) 并发闸门的在途数（「可能都在途/已试过」的 503 就看这个）
        val gate = engine.concurrencyGate
        out.addProperty("inFlightGlobal", gate.inFlightGlobal())
        val inFlight = com.google.gson.JsonObject()
        for (a in runCatching { engine.accounts(dev.aigw.core.provider.doubaowork.DoubaoWorkProvider.ID) }.getOrDefault(emptyList())) {
            inFlight.addProperty(a.uid, gate.inFlightOf("${dev.aigw.core.provider.doubaowork.DoubaoWorkProvider.ID}/${a.uid}"))
        }
        out.add("inFlight", inFlight)
        return json(200, out.toString())
    }

    /** 临时诊断：GET /v1/dbg/campaign?provider=codebuddy&uid=xxx&code=campaign_starbucks_2026 */
    private fun dbgCampaign(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        if (!authorized(session)) return unauthorized(session)
        val code = session.parms["code"].orEmpty()
        val uid = session.parms["uid"].orEmpty()
        val camp = if (code.isEmpty()) "campaign_starbucks_2026" else code
        val url = "https://www.codebuddy.cn/portal/activity/tasks?activity_code=$camp"
        val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15000
            readTimeout = 20000
            setRequestProperty("X-User-Id", uid)
            setRequestProperty("Accept", "application/json")
        }
        return try {
            val st = conn.responseCode
            val txt = (if (st in 200..299) conn.inputStream else conn.errorStream)
                ?.readBytes()?.toString(Charsets.UTF_8).orEmpty()
            json(200, com.google.gson.JsonObject().apply {
                addProperty("status", st); addProperty("body", txt.take(2000))
            }.toString())
        } catch (e: Exception) {
            json(200, """{"error":"${e.message}"}""")
        }
    }

    /** 临时诊断：GET /v1/dbg/tasks?provider=codebuddy&uid=xxx */
    private fun dbgTasks(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        if (!authorized(session)) return unauthorized(session)
        val provider = session.parms["provider"].orEmpty()
        val uid = session.parms["uid"].orEmpty()
        val acc = engine.account(provider, uid) ?: return json(404, "{\"error\":\"no account\"}")
        val prov = engine.registry.get(provider) ?: return json(404, "{\"error\":\"no provider\"}")
        val view = prov.taskList(acc)
        val obj = com.google.gson.JsonObject()
        obj.addProperty("error", view?.error.orEmpty())
        obj.addProperty("inPeriod", view?.inPeriod?.toString() ?: "null")
        obj.addProperty("count", view?.tasks?.size ?: 0)
        val arr = com.google.gson.JsonArray()
        view?.tasks?.forEach { t ->
            val o = com.google.gson.JsonObject()
            o.addProperty("code", t.code); o.addProperty("title", t.title)
            o.addProperty("current", t.current); o.addProperty("target", t.target)
            o.addProperty("status", t.status); o.addProperty("claimed", t.claimed)
            o.addProperty("locked", t.locked); o.addProperty("reward", t.rewardCredit)
            arr.add(o)
        }
        obj.add("tasks", arr)
        return json(200, obj.toString())
    }

    /** 临时诊断：POST /v1/act?provider=codebuddy&uid=xxx&action=tasks */
    private fun dbgAction(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        if (!authorized(session)) return unauthorized(session)
        drainBody(session)
        val provider = session.parms["provider"].orEmpty()
        val uid = session.parms["uid"].orEmpty()
        val action = session.parms["action"].orEmpty()
        val r = engine.performAction(provider, uid, action)
        val obj = com.google.gson.JsonObject()
        obj.addProperty("ok", r.ok)
        obj.addProperty("message", r.message)
        return json(200, obj.toString())
    }

    private fun credits(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        if (!authorized(session)) return unauthorized(session)
        val refresh = session.parms["refresh"] == "true"
        val providers = engine.registry.all().map { it.id }.distinct()
        val root = JsonObject()
        val providerArray = com.google.gson.JsonArray()

        // 使用并发并行拉取各供应商，避免阻塞 NanoHTTPD 单连接超时；复用引擎的共享线程池
        val executor = engine.ioExecutor()
        val futures = providers.map { pid ->
            executor.submit<JsonObject> {
                val pObj = JsonObject()
                pObj.addProperty("id", pid)
                val pDisplayName = engine.registry.get(pid)?.displayName ?: pid
                pObj.addProperty("displayName", pDisplayName)

                val accounts = engine.accounts(pid)
                val accArray = com.google.gson.JsonArray()
                var totalCredits = 0L
                var creditsKnown = false

                for (acc in accounts) {
                    if (refresh) {
                        try {
                            engine.refreshCredits(pid, acc.uid)
                        } catch (_: Exception) {}
                    }
                    val current = engine.pool.status(pid, acc.uid) ?: acc
                    val aObj = JsonObject()
                    aObj.addProperty("uid", current.uid)
                    aObj.addProperty("nickname", current.nickname)
                    aObj.addProperty("credits", current.credits)
                    aObj.addProperty("creditsKnown", current.creditsKnown)
                    aObj.addProperty("detail", current.detail)
                    aObj.addProperty("enabled", current.enabled)
                    aObj.addProperty("disabled", current.disabled)
                    // 禁用原因也输出：调试掉线时这是唯一能看到上游原话的地方
                    if (current.reason.isNotEmpty()) aObj.addProperty("reason", current.reason)

                    if (current.creditsKnown) {
                        totalCredits += current.credits
                        creditsKnown = true
                    }

                    // 额度包 / QuotaPacks
                    val packs = try {
                        engine.creditPacks(pid, current.uid)
                    } catch (_: Exception) {
                        emptyList()
                    }
                    val packArray = com.google.gson.JsonArray()
                    for (pack in packs) {
                        val pkObj = JsonObject()
                        pkObj.addProperty("name", pack.name)
                        pkObj.addProperty("group", pack.group)
                        pkObj.addProperty("limit", pack.limit)
                        pkObj.addProperty("used", pack.used)
                        pkObj.addProperty("remain", pack.remain)
                        pkObj.addProperty("expireAt", pack.expireAt)
                        packArray.add(pkObj)
                    }
                    aObj.add("packs", packArray)
                    accArray.add(aObj)
                }
                pObj.addProperty("totalCredits", totalCredits)
                pObj.addProperty("creditsKnown", creditsKnown)
                pObj.add("accounts", accArray)
                pObj
            }
        }

        for (future in futures) {
            try {
                // 给每个上游加超时：各家读超时差异极大（Raccoon 300s），
                // 无限等会让一个半挂的上游把本机请求线程拖住几分钟。
                providerArray.add(future.get(CREDITS_FETCH_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            } catch (_: Exception) {
                future.cancel(true)
            }
        }

        root.add("providers", providerArray)
        return json(200, root.toString())
    }

    private fun chatCompletions(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        if (!authorized(session)) return unauthorized(session)

        // 本地预处理计时的起点：到真正发起上游请求（provider.openChat）为止，
        // 这一段全是网关自己算的，与网络无关。
        val preprocessStart = System.currentTimeMillis()
        val (body, readResult) = readBody(session)
        if (readResult == BodyReadResult.OVER_LIMIT) {
            // 把客户端声明的实际大小带出来：只报「超过上限」用户无法判断是限制太小还是请求异常
            val declaredBytes = session.headers["content-length"]?.trim()?.toLongOrNull() ?: 0L
            val actual = if (declaredBytes > 0) {
                String.format(java.util.Locale.US, "%.1f MB", declaredBytes / 1024.0 / 1024.0)
            } else {
                "未知（分块传输）"
            }
            val limitMb = engine.settings().maxRequestBodyMb
            log("请求体超限被拒：声明大小 $actual，上限 ${limitMb}MB")
            return errorResponse(
                413, "payload_too_large",
                "请求体 ${actual}，超过网关 ${limitMb}MB 上限（可在设置里调整）",
            )
        }
        if (body.isEmpty()) {
            logInvalidBody(session, body, "请求体为空")
            return errorResponse(400, "invalid_request", "请求体为空")
        }
        val peek = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
        if (peek == null) {
            if (readResult == BodyReadResult.INCOMPLETE) {
                return errorResponse(400, "invalid_request", "连接中断，请求体未接收完整（已收 ${body.length} 字节）")
            }
            logInvalidBody(session, body, "JSON 解析失败")
            return errorResponse(400, "invalid_request", "请求体不是合法 JSON")
        }

        val settings = engine.settings()
        // ★ JsonNull 陷阱：`peek.get("stream")` 返回 JsonNull 时 `.asBoolean` / `.asString`
        //   会抛 UnsupportedOperationException（R8 混淆后消息是一个字母，实测 500 "q"）。
        //   客户端把可选字段写成 null 很常见（"stream": null / "model": null），一律先判 isJsonPrimitive。
        val streaming = peek.get("stream")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false
        val requestedModel = peek.get("model")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()

        // 请求改写：别名换模型、system 追加、剥离 think 标签。
        // 必须在 resolveRoute 之前——别名改了 model 才能解析到正确供应商。
        val rewritten = run {
            val chain = engine.middleware()
            if (chain.isEmpty) return@run null
            val ctx = MiddlewareContext(
                requestedModel = requestedModel,
                providerId = "",
                upstreamModel = "",
            )
            runCatching { chain.apply(ctx, peek) }.getOrNull()
        }
        val effectiveBody = rewritten?.toString() ?: body
        var effectiveModel = rewritten?.get("model")
            ?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() } ?: requestedModel
        if (rewritten != null && effectiveBody != body) {
            log("请求改写生效：model=$requestedModel → $effectiveModel")
        }

        // 意图路由（按意图自动选模型）：客户端写 `auto` 时，先用一个便宜的分类器判意图，
        // 再把模型名换成该类映射的目标模型。分类失败/超时/不认 一律落到兜底模型。
        // 只认裸 `auto`（或 `models/auto`），显式写了 `provider/model` 的不动。
        val intentCfg = engine.intentRouterSettings()
        if (intentCfg.isActive && isAutoModel(effectiveModel)) {
            val intentStart = System.currentTimeMillis()
            val intent = runCatching { engine.classifyIntent(intentCfg, effectiveBody) }.getOrNull()
            val target = intent?.let { intentCfg.intents[it]?.trim() }?.takeIf { it.isNotEmpty() }
                ?: intentCfg.fallbackModel.ifEmpty { "" }
            if (target.isNotEmpty()) {
                effectiveModel = target
                log(
                    "意图路由：${intentModelLabel(intent)} → $target（分类耗时 ${System.currentTimeMillis() - intentStart}ms，" +
                        "model=${intentCfg.classifierModel.ifEmpty { "未配分类器" }}）",
                )
            } else {
                log("意图路由未命中（分类=${intent ?: "无"}），按原模型 auto 继续")
            }
        }

        val primaryRoute = engine.resolveRoute(effectiveModel) ?: run {
            // ★ 明确区分「没给 model」与「该供应商的对话反代被用户在设置里关掉了」：
            //   后者以前落到「缺少 model 参数」，用户完全看不懂。
            val prefix = effectiveModel.substringBefore('/', "").trim().lowercase()
            val prov = engine.registry.all().firstOrNull {
                it.id == prefix || (prefix.isNotEmpty() && prefix.startsWith(it.id))
            }
            if (prov != null && !prov.chatEnabled()) {
                return errorResponse(
                    400, "chat_disabled",
                    "${prov.displayName} 的对话反代已关闭（供应商详情页 → 对话反代 开关）。" +
                        "签到与额度查询照常可用。",
                )
            }
            return errorResponse(400, "invalid_request", "缺少 model 参数")
        }

        val startedAt = System.currentTimeMillis()
        // 最后一次上游响应的 HTTP 状态：成功/上游失败填 call.status，网络层失败填 0，
        // 供最终 503 的调用记录如实展示（原先 recordCall 硬编码 200，失败永远显示 200）。
        var lastHttpStatus = 0
        // 是否真正向某个上游发起过请求（用于决定 503 要不要记一条调用记录）
        var attemptedUpstream = false
        // 本次请求所有失败尝试的分类：最终按主因决定给客户端的状态码与错误码
        // （从前一律 503 no_healthy_account，额度耗尽/凭证失效也报「没有可用账号」）
        val failureKinds = ArrayList<dev.aigw.core.provider.ErrorKind>()
        val routeErrors = ArrayList<String>()
        val failoverCfg = engine.failoverSettings()
        if (engine.verboseLogging()) {
            log("收到请求 /v1/chat/completions：model=$requestedModel stream=$streaming，已解析路由 ${primaryRoute.providerId}/${primaryRoute.model}")
            engine.logVerbose("请求原文", redactForLog(body))
        }

        // 首选路由优先；失败后做同款模型 Failover
        val triedProviders = LinkedHashSet<String>()
        var currentRoute = primaryRoute

        // 候选路由惰性解析并缓存：仅当首选失败需要换家时才计算，且只算一次。
        // 内部会 flush 各供应商的模型目录（网络调用），放在 failover 循环里反复解析会让每次换家都多打一轮上游。
        var cachedCandidates: List<Route>? = null
        fun candidateRoutes(): List<Route> =
            // 用 effectiveModel（已含请求改写/意图路由改派）而非 requestedModel：
            // 否则 failover 会按客户端的原始名（如别名、auto）去找候选，找不到同款模型的供应商
            cachedCandidates ?: engine.resolveCandidateRoutes(effectiveModel).also { cachedCandidates = it }

        // 循环级许可兜底：异常沿着存盘/日志等调用逃逸出循环时（如加密存储写失败），
        // 各分支的显式 release 来不及执行；Handle.release 幂等，这里重复释放无副作用。
        var pendingGate: dev.aigw.core.failover.ConcurrencyGate.Handle? = null
        try {
        while (true) {
            val providerId = currentRoute.providerId
            triedProviders.add(providerId)
            val provider = engine.registry.get(providerId) ?: break

            // 1. 熔断检查：某供应商连续失败达标后，在静默期内直接跳过，避免拖慢整体响应
            val cb = engine.circuitBreakerOf(providerId)
            if (!cb.allowRequest()) {
                val skipReason = "$providerId(熔断隔离中，直接跳过)"
                log("供应商 [$providerId] 处于熔断隔离状态，跳过此候选...")
                routeErrors.add(skipReason)

                // 寻找下一个候选供应商
                val next = candidateRoutes()
                    .firstOrNull { it.providerId !in triedProviders && engine.pool.pick(it.providerId) != null }
                if (next != null) {
                    log("自动故障转移至下一候选供应商 [${next.providerId}]...")
                    currentRoute = next
                    continue
                }
                break
            }

            val pMetrics = engine.metricsOf(providerId)
            val resolvedModel = provider.resolveModel(currentRoute.model)

            // 1b. 模型级冷却：该 (供应商, 模型) 刚被判为「模型不可用」（如 6004/1005），
            // 换号必然再撞同一道墙，直接转下一候选供应商。
            if (engine.modelCooldownOf().isCooling(providerId, resolvedModel)) {
                val skipReason = "$providerId/$resolvedModel(模型级冷却中，直接跳过)"
                log("模型 [$resolvedModel] 在 [$providerId] 处于模型级冷却中，跳过此候选...")
                routeErrors.add(skipReason)
                val next = candidateRoutes()
                    .firstOrNull { it.providerId !in triedProviders && engine.pool.pick(it.providerId) != null }
                if (next != null) {
                    currentRoute = next
                    continue
                }
                break
            }

            val prepared = withModel(effectiveBody, resolvedModel)
            val secSettings = engine.securitySettings()
            // 反审核脱敏：仅改写 system 消息内的敏感词（注入零宽空格），完全不触碰 user 输入
            val sanitized = engine.sanitizer.sanitizeOpenAiBody(prepared, resolvedModel, secSettings.sanitizeEnabled)
            // 本地隐私脱敏：出网前把 API Key / 邮箱 / 手机号 / 身份证 / 银行卡换成占位符，响应回来后还原
            val (outbound, privacySession) =
                engine.privacyRedactor.redactOpenAiBody(sanitized, secSettings.privacyRedactionEnabled)
            // 到这里的耗时全是本地算的（读 body / JSON 解析 / 改 model / 脱敏）
            val preprocessMs = System.currentTimeMillis() - preprocessStart

            val tried = HashSet<String>()
            var attempt = 0
            var cooldownWaits = 0
            var providerLastError = ""
            val maxAttempts = if (failoverCfg.enabled) failoverCfg.retry.maxAttempts else settings.maxRotate.coerceAtLeast(1)

            while (attempt < maxAttempts) {
                attempt++
                // 会话粘性：同 (供应商, 模型) 优先继续用上一次成功的号，
                // 只有它被排除 / 冷却 / 停用 / 在途满时才会换号（2027-01-01）。
                val preferUid = if (attempt == 1) engine.stickyAccountOf(currentRoute.providerId, resolvedModel) else null
                var picked = engine.pickAccount(currentRoute.providerId, tried, currentRoute.region, preferUid = preferUid)
                if (picked == null) {
                    // 若池中有可用账号（如单账号或全部账号已轮过一轮），清空已试列表允许继续完成剩余重试配额
                    if (engine.pickAccount(currentRoute.providerId, emptySet(), currentRoute.region) != null) {
                        tried.clear()
                        picked = engine.pickAccount(currentRoute.providerId, tried, currentRoute.region)
                    }
                }
                // ★ 可选号都被「在途已满」排除掉 ≠ 没有账号可用：交给并发闸门排队等许可，
                //   不要直接 break 成 503「没有可用账号（总数 2，可用 2）」。
                //   只在非排除、未冷却、可用的号确实存在时才这样做，否则仍应如实报错。
                if (picked == null) {
                    picked = engine.pickAccount(currentRoute.providerId, emptySet(), currentRoute.region, ignoreInFlight = true)
                    if (picked != null) {
                        tried.clear()
                        log("选号：${currentRoute.providerId} 所有账号都在途，进入排队等并发许可（${picked.nickname.ifEmpty { picked.uid }}）")
                    }
                }
                if (picked == null) {
                    // ★ 短限流（小浣熊 200113 停 60 秒这类）时，唯一/全部账号都在冷却里：
                    //   与其立刻把 503 丢给用户，短等一会儿（≤ 65s，最多等 2 次）再试一轮。
                    //   长冷却（4 小时 / Marvis 阶梯）不等，直接如实报错。
                    val pref = "${currentRoute.providerId}/"
                    val paused = (engine.accountCooldownOf().snapshot() + engine.riskPauseOf().snapshot())
                        .filterKeys { it.startsWith(pref) }
                    val shortest = paused.values.minOrNull() ?: 0L
                    if (paused.isNotEmpty() && shortest <= 65_000L && cooldownWaits < 2) {
                        cooldownWaits++
                        val waitMs = shortest.coerceAtMost(65_000L)
                        log("${currentRoute.providerId} 全部账号冷却中，最短等待 ${waitMs / 1000}s 后重试（第 $cooldownWaits 次）")
                        try { Thread.sleep(waitMs + 500L) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
                        tried.clear()
                        continue
                    }
                    break
                }
                tried += picked.uid

                // 上游并发闸门：在发起上游调用前取许可，会话结束后释放；取不到时本次换号重试不再尝试该账号
                val gateHandle = engine.concurrencyGate.tryAcquire("${currentRoute.providerId}/${picked.uid}")
                if (gateHandle != null) pendingGate = gateHandle
                if (gateHandle == null) {
                    val waitedSecs = failoverCfg.concurrency.queueTimeoutMs / 1000.0
                    providerLastError = "所有账号并发已满，排队 ${waitedSecs}s 仍未拿到并发许可（单账号并发=${failoverCfg.concurrency.maxPerAccount}，全局=${failoverCfg.concurrency.maxGlobal}）—— 同时并发发起的请求太多，稍后重试即可"
                    log("并发闸门拒入场（${currentRoute.providerId}/${picked.nickname.ifEmpty { picked.uid }}）：$providerLastError")
                    continue
                }

                // 单供应商内重试退避：非首次尝试时计算指数退避 + Jitter 抖动休眠，避免冲击上游
                if (attempt > 1 && failoverCfg.enabled) {
                    val backoff = failoverCfg.retry.computeBackoffMillis(attempt)
                    if (backoff > 0) {
                        if (engine.verboseLogging()) log("供应商 [$providerId] 执行第 $attempt 次尝试，指数退避休眠 ${backoff}ms...")
                        try { Thread.sleep(backoff) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
                    }
                }

                if (engine.verboseLogging()) {
                    log("第 $attempt 次选号（$providerId）：${picked.nickname.ifEmpty { picked.uid }}，发送模型 $resolvedModel")
                    engine.logVerbose("转发内容", outbound)
                }

                var account = picked
                val refreshStartedAt = System.currentTimeMillis()
                try {
                    val refreshed = provider.refreshAccount(account, settings.refreshSkewSeconds)
                    if (refreshed != null) {
                        engine.pool.saveAccount(refreshed)
                        account = refreshed
                    }
                } catch (e: Exception) {
                    providerLastError = e.message ?: "刷新凭证失败"
                    cb.recordFailure()
                    pMetrics.record(false, System.currentTimeMillis() - startedAt, "token_refresh_failed")
                    if (engine.verboseLogging()) engine.logVerbose("返回原文", "刷新凭证异常：$providerLastError")
                    gateHandle.release()
                    continue
                }

                // 凭证刷新的条件判断若失效（expiresAt 未知），每个请求都会多一次上游往返，
                // 直接体现在首字延迟上；verbose 下单独记出来便于定位
                val refreshMs = System.currentTimeMillis() - refreshStartedAt
                if (refreshMs > 200 && engine.verboseLogging()) {
                    log("凭证刷新耗时（${currentRoute.providerId}/${account.nickname}）：${refreshMs}ms")
                }

                // 账号级限速与节拍抖动：控制同一账号调用频率，规避上游自动化行为特征检测
                val waitedMs = engine.rateLimiter.acquire(
                    currentRoute.providerId,
                    account.uid,
                    secSettings.minIntervalMillis,
                    secSettings.jitterMillis,
                )
                if (waitedMs > 0 && engine.verboseLogging()) {
                    log("账号限速生效（${currentRoute.providerId}/${account.nickname}）：节拍对齐等待 ${waitedMs}ms")
                }

                val attemptStart = System.currentTimeMillis()
                attemptedUpstream = true
                // 风控提示词替换：改写系统轨里会被上游当成反代特征的句子（只改 system/developer）
                val rewrittenOutbound = engine.promptRewriter.rewriteOpenAiBody(
                    outbound,
                    currentRoute.providerId,
                    resolvedModel,
                    secSettings.promptRewriteEnabled,
                )
                if (engine.verboseLogging() && rewrittenOutbound != outbound) {
                    engine.logVerbose("风控替换", rewrittenOutbound)
                }
                val call: ChatCall = try {
                    // 频道分组（ChannelGroupSupport）：channel 非空时走该频道的通路
                    val ch = currentRoute.channel
                    if (ch != null && provider is dev.aigw.core.provider.ChannelGroupSupport) {
                        provider.openChatInChannel(account, rewrittenOutbound, ch)
                    } else {
                        provider.openChat(account, rewrittenOutbound)
                    }
                } catch (e: Exception) {
                    val elapsed = System.currentTimeMillis() - attemptStart
                    providerLastError = e.message ?: "上游连接失败"
                    lastHttpStatus = 0
                    cb.recordFailure()
                    pMetrics.record(false, elapsed, "connect_exception")
                    if (engine.verboseLogging()) engine.logVerbose("返回原文", "openChat 异常：$providerLastError")
                    gateHandle.release()
                    continue
                }

                // “上游已应答”= 拿到响应头（含建连/握手/上游排队），与首字出站之间的差就是模型的思考时间
                if (engine.verboseLogging()) {
                    log("上游已应答（${currentRoute.providerId}）：${System.currentTimeMillis() - attemptStart}ms")
                }

                // 流内业务错误（如 Loomy 的 HTTP 200 + 业务码）
                val failure = call.failure
                if (failure != null) {
                    val elapsed = System.currentTimeMillis() - attemptStart
                    call.close()
                    // 客户端问题（模型名/参数不对）不该连累供应商健康度，
                    // 所以先判定 CLIENT 早返回，再决定是否计入熔断与指标。
                    if (failure.kind == ErrorKind.CLIENT || failure.kind == ErrorKind.ENDPOINT_REJECTED) {
                        // 端点级拒绝（Trae 403 access_rejected）：不是账号问题、不是限流，
                        // 不冷却账号、不计熔断、不换号，直接如实告诉用户。
                        lastHttpStatus = call.status
                        val rejectedLog =
                            if (failure.kind == ErrorKind.ENDPOINT_REJECTED) "请求被上游端点拒绝" else "请求被上游拒绝"
                        log("$rejectedLog（${currentRoute.providerId}/${account.nickname}）：${failure.message}")
                        if (engine.verboseLogging()) engine.logVerbose("返回原文", call.errorBody)
                        recordCall(
                            newCompletionId(), currentRoute.providerId, requestedModel, account.uid, account.nickname,
                            streaming, CallStatus.FAILED, call.status, null, 0L, failure.message, call.errorBody, body, startedAt,
                        )
                        gateHandle.release()
                        // 客户端侧被拒：状态码与错误码按真实分类给（不再统一写成 upstream_rejected）
                        val mapped = GatewayErrorMapping.map(listOf(failure.kind), attemptedUpstream = true)
                        return errorResponse(mapped.status, mapped.code, failure.message)
                    }
                    if (failure.kind == ErrorKind.SESSION_DEAD) {
                        engine.pool.disable(currentRoute.providerId, account.uid, failure.message)
                        log("凭证失效，已禁用账号（${currentRoute.providerId}/${account.nickname}）：${failure.message}")
                        // 凭证失效是账号级问题，不代表供应商故障，不计入熔断
                        failureKinds.add(ErrorKind.SESSION_DEAD)
                        providerLastError = failure.message
                        gateHandle.release()
                        break
                    }
                    // 模型级不可用：只冷却该模型，不换号、不计熔断（换号撞同一道墙，
                    // 且它不代表供应商故障）。直接跳出账号循环转下一候选供应商。
                    if (failure.kind == ErrorKind.MODEL_LIMIT) {
                        val cooldownMs = failoverCfg.modelCooldown.cooldownMs
                        engine.modelCooldownOf().markCooling(currentRoute.providerId, resolvedModel, cooldownMs)
                        log("模型级不可用，冷却 $cooldownMs ms（${currentRoute.providerId}/$resolvedModel）：${failure.message}")
                        failureKinds.add(ErrorKind.MODEL_LIMIT)
                        providerLastError = failure.message
                        lastHttpStatus = call.status
                        gateHandle.release()
                        break
                    }
                    // 账号级冷却：
                    //   • 精确时长（小浣熊 200113 短限流 60s / 200109 账号限制 4h）：按给的毫秒停，不爬阶梯；
                    //   • 其余（Marvis 4100404 等）：走 riskPause 的 10/20/40/80/120 分钟阶梯退避。
                    if (failure.accountCooldownMs > 0) {
                        val pauseKey = "${currentRoute.providerId}/${account.uid}"
                        val pauseMs = if (failure.exactCooldown) {
                            engine.riskPauseOf().recordExact(pauseKey, failure.accountCooldownMs)
                        } else {
                            engine.riskPauseOf().recordHit(pauseKey)
                        }
                        val waitMin = (pauseMs + 59_999) / 60_000
                        log("账号冷却（$pauseKey）：暂停 ${pauseMs / 1000} 秒（约 $waitMin 分钟），本轮换号 —— ${failure.message}")
                        providerLastError = failure.message.ifEmpty { "账号被上游限制，暂停约 $waitMin 分钟" }
                        gateHandle.release()
                        continue
                    }
                    // 到这里才是上游侧错误：计入熔断与健康指标
                    cb.recordFailure()
                    pMetrics.record(false, elapsed, failure.kind.name)
                    failureKinds.add(failure.kind)
                    providerLastError = failure.message
                    if (engine.verboseLogging()) engine.logVerbose("返回原文", call.errorBody)
                    gateHandle.release()
                    continue
                }

                if (call.status == 0) {
                    val elapsed = System.currentTimeMillis() - attemptStart
                    val err = call.errorBody.ifEmpty { "连接上游失败（请检查网络连接或代理设置）" }
                    call.close()
                    lastHttpStatus = 0
                    cb.recordFailure()
                    pMetrics.record(false, elapsed, "network_status_0")
                    failureKinds.add(ErrorKind.NETWORK)
                    providerLastError = err
                    if (engine.verboseLogging()) engine.logVerbose("返回原文", err)
                    gateHandle.release()
                    continue
                }

                if (call.status >= 400) {
                    val elapsed = System.currentTimeMillis() - attemptStart
                    val error = provider.classify(call.status, call.errorBody)

                    if (engine.verboseLogging()) {
                        log("上游返回 HTTP ${call.status}（$providerId/${account.nickname}）：${error.message}")
                        engine.logVerbose("返回原文", call.errorBody)
                    }
                    call.close()

                    // 账号级冷却（精确时长 / 风控阶梯），见流内分支同款说明。
                    if (error.accountCooldownMs > 0) {
                        val pauseKey = "${currentRoute.providerId}/${account.uid}"
                        val pauseMs = if (error.exactCooldown) {
                            engine.riskPauseOf().recordExact(pauseKey, error.accountCooldownMs)
                        } else {
                            engine.riskPauseOf().recordHit(pauseKey)
                        }
                        val waitMin = (pauseMs + 59_999) / 60_000
                        log("账号冷却（$pauseKey）：暂停 ${pauseMs / 1000} 秒（约 $waitMin 分钟），本轮换号 —— ${error.message}")
                        providerLastError = error.message.ifEmpty { "账号被上游限制，暂停约 $waitMin 分钟" }
                        lastHttpStatus = call.status
                        gateHandle.release()
                        continue
                    }

                    // 错误决策：客户端不可重试错误（400/审核）立即中断返回客户端，不重试不换家
                    val decision = dev.aigw.core.failover.ClassifiedError(
                        statusCode = call.status,
                        errorCode = error.kind.name,
                        message = error.message,
                    ).decide()

                    if (error.kind == ErrorKind.CLIENT || decision == dev.aigw.core.failover.FailoverDecision.ABORT_IMMEDIATELY) {
                        // 400/模型名错/内容审核：是客户端问题，健康供应商不应被计入失败计数，
                        // 否则连续几个坏请求就会把正常供应商误判进熔断隔离。
                        lastHttpStatus = call.status
                        log("请求被上游拒绝（${currentRoute.providerId}/${account.nickname}）：${error.message}")
                        recordCall(
                            newCompletionId(), currentRoute.providerId, requestedModel, account.uid, account.nickname,
                            streaming, CallStatus.FAILED, call.status, null, 0L, error.message, call.errorBody, body, startedAt,
                        )
                        gateHandle.release()
                        val mappedAbort = GatewayErrorMapping.map(listOf(error.kind), attemptedUpstream = true)
                        return errorResponse(mappedAbort.status, mappedAbort.code, error.message)
                    }

                    if (error.kind == ErrorKind.SESSION_DEAD || decision == dev.aigw.core.failover.FailoverDecision.SWITCH_NEXT_PROVIDER) {
                        if (error.kind == ErrorKind.SESSION_DEAD) {
                            engine.pool.disable(currentRoute.providerId, account.uid, error.message)
                            log("凭证失效，已禁用账号（${currentRoute.providerId}/${account.nickname}）：${error.message}")
                        }
                        providerLastError = error.message
                        // 不可恢复错误：直接退出当前供应商重试，迅速切换下一家候选
                        gateHandle.release()
                        break
                    }

                    // 模型级不可用（如 CodeBuddy 429/6004、Trae 1005）：只冷却该模型，
                    // 不换号、不计熔断，直接转下一候选供应商。
                    if (error.kind == ErrorKind.MODEL_LIMIT) {
                        val cooldownMs = failoverCfg.modelCooldown.cooldownMs
                        engine.modelCooldownOf().markCooling(currentRoute.providerId, resolvedModel, cooldownMs)
                        log("模型级不可用，冷却 $cooldownMs ms（${currentRoute.providerId}/$resolvedModel）：${error.message}")
                        providerLastError = error.message
                        lastHttpStatus = call.status
                        gateHandle.release()
                        break
                    }

                    // 剩余为上游侧可重试错误（5xx/429/网络/额度/404）：计入熔断与健康指标
                    cb.recordFailure()
                    pMetrics.record(false, elapsed, "http_${call.status}")
                    failureKinds.add(error.kind)
                    providerLastError = error.message
                    lastHttpStatus = call.status
                    gateHandle.release()
                    continue
                }

                // 客户端要流式但上游只回了非流式结果：包成 SSE 再发
                val aggregated = call.aggregated
                if (aggregated != null && OpenAiSseAggregator.isEmptyCompletion(aggregated)) {
                    val elapsed = System.currentTimeMillis() - attemptStart
                    call.close()
                    cb.recordFailure()
                    pMetrics.record(false, elapsed, "empty_completion")
                    log("${currentRoute.providerId} 返回了零内容回复，已尝试其他账号或供应商")
                    if (engine.verboseLogging()) engine.logVerbose("返回原文", aggregated)
                    providerLastError = "上游返回了空回复"
                    gateHandle.release()
                    continue
                }

                // 成功链路：记录熔断器成功与度量指标，模型统一归一化为客户端请求的名称
                cb.recordSuccess()
                // 记会话粘性：该 (供应商, 模型) 下次还选这个号，别因为余额涨跌来回跳
                engine.noteAccountSuccess(currentRoute.providerId, resolvedModel, account.uid)
                engine.modelCooldownOf().clear(currentRoute.providerId, resolvedModel)
                engine.accountCooldownOf().clear(currentRoute.providerId, account.uid)
                engine.riskPauseOf().clear("${currentRoute.providerId}/${account.uid}")
                pMetrics.record(true, System.currentTimeMillis() - attemptStart)
                val transparentModel = requestedModel

                if (streaming && aggregated != null) {
                    val sse = OpenAiSseAggregator.completionAsSse(aggregated).byteInputStream(Charsets.UTF_8)
                    // 非流式包 SSE：上游响应已读入内存，许可在这里释放即可
                    gateHandle.release()
                    return streamResponse(sse, call, currentRoute.providerId, transparentModel, account.uid, account.nickname, startedAt, body, call.status, preprocessMs = preprocessMs, privacySession = privacySession)
                }

                if (streaming) {
                    val stream = call.stream
                    if (stream == null) {
                        val elapsed = System.currentTimeMillis() - attemptStart
                        call.close()
                        cb.recordFailure()
                        pMetrics.record(false, elapsed, "stream_null")
                        providerLastError = "上游未返回流"
                        gateHandle.release()
                        continue
                    }
                    // 流式透传：在途许可要覆盖整个读流转发阶段，所有权交给 onClosed（流结束后释放），
                    // 先清空 pendingGate 以免循环级 finally 在 return 时提前释放。
                    pendingGate = null
                    return streamResponse(stream, call, currentRoute.providerId, transparentModel, account.uid, account.nickname, startedAt, body, call.status, preprocessMs = preprocessMs,
                        onFinished = { gateHandle.release() },
                        onStreamFailure = { cb.recordFailure() },
                        privacySession = privacySession)
                }

                if (aggregated != null) {
                    if (engine.verboseLogging()) {
                        log("上游返回 2xx（$providerId/${account.nickname}，非流式）")
                        engine.logVerbose("返回原文", aggregated)
                    }
                    gateHandle.release()
                    return aggregatedResponse(aggregated, currentRoute.providerId, transparentModel, account.uid, account.nickname, startedAt, body, call.status, privacySession = privacySession)
                }

                call.close()
                providerLastError = "上游返回的内容为空"
                gateHandle.release()
                continue
            }

            val summary = engine.pool.summary(currentRoute.providerId)
            // 走到这里 providerLastError 可能是空的（如并发闸门全部挡下、反复取号失败但池里仍有号）。
            // 原先一律写「无可用账号」，与括号里的「可用 N」自相矛盾，改为如实描述。
            val errDetail = when {
                providerLastError.isNotEmpty() -> providerLastError
                // 有号但全在冷却/暂停里：如实说「约 N 秒后恢复」，不给一句「无可用账号」让人去查凭证。
                // ★ 必须把两处冷却表都算上：旧 accountCooldown（Marvis 用）与新 riskPause（4100404 / 200113 / 200114 用）。
                //   之前只看 accountCooldown，暂停实际记在 riskPause → 快照为空 → 落到下面那句
                //   「所有账号都在处理中（在途: 0）」误导用户（截图实测）。
                summary.usable > 0 && run {
                    val pref = "${currentRoute.providerId}/"
                    (engine.accountCooldownOf().snapshot().keys + engine.riskPauseOf().snapshot().keys)
                        .any { it.startsWith(pref) }
                } -> {
                    val pref = "${currentRoute.providerId}/"
                    val cooling =
                        engine.accountCooldownOf().snapshot().filterKeys { it.startsWith(pref) } +
                            engine.riskPauseOf().snapshot().filterKeys { it.startsWith(pref) }
                    val waitSec = ((cooling.values.maxOrNull() ?: 0L) + 999) / 1000
                    val waitMin = ((waitSec + 59) / 60).coerceAtLeast(1)
                    "账号被上游限流/风控暂停中（${cooling.size} 个，约 ${waitSec} 秒（${waitMin} 分钟）后自动恢复）"
                }
                summary.usable > 0 -> {
                    val busy = engine.pool.accounts(currentRoute.providerId)
                        .count { engine.concurrencyGate.inFlightOf("${currentRoute.providerId}/${it.uid}") > 0 }
                    "所有账号都在处理中（总数: ${summary.total}，可用: ${summary.usable}，在途: $busy）—— 并发请求过多，稍后重试即可"
                }
                else ->
                    "无可用账号（总数: ${summary.total}，可用: 0，停用: ${summary.disabled}）"
            }
            routeErrors.add("${currentRoute.providerId}($errDetail)")

            // 同款模型跨供应商 Failover：按优先级选下一个尚未尝试且有可用账号的供应商
            val next = candidateRoutes()
                .firstOrNull { it.providerId !in triedProviders && engine.pool.pick(it.providerId) != null }
            if (next != null) {
                log("[故障转移] 供应商 [${currentRoute.providerId}] 调用未成功（$errDetail），自动切换至备选供应商 [${next.providerId}]（对应模型: ${next.model}）...")
                currentRoute = next
                continue
            }
            break
        }
        } finally {
            pendingGate?.release()
            // ★ 2026-12-19 诊断：走到这里还有「在途」的黑手排查 —— 若 return 的流式分支
            //   onClosed 没被调到，许可就永远卡在 1，之后所有请求 503「可能都在途」。
            //   这里加一条只在 verbose 下的日志，并且**超时兜底**：记录当前在途数。
            if (engine.verboseLogging()) {
                val inflight = engine.concurrencyGate.inFlightGlobal()
                if (inflight > 0) log("诊断：chatCompletions 退出时全局在途=$inflight")
            }
        }

        val allErrors = routeErrors.joinToString("；")
        val mappedFailure = GatewayErrorMapping.map(
            kinds = failureKinds,
            attemptedUpstream = attemptedUpstream,
            poolSummary = runCatching {
                val summary = engine.pool.summary(primaryRoute.providerId)
                "总数 ${summary.total}，可用 ${summary.usable}，停用 ${summary.disabled}"
            }.getOrDefault(""),
        )
        // 对客消息 = 「真实主因 + 逐家原因」：agent 端能直接看出是额度、凭证还是网络，
        // 而不用去猜一句笼统的「没有可用账号」
        val reason = if (allErrors.isEmpty()) mappedFailure.headline else "${mappedFailure.headline}；$allErrors"
        if (engine.verboseLogging()) {
            log("全部尝试完毕返回 ${mappedFailure.status}（${mappedFailure.code}）：已试供应商 [${triedProviders.joinToString(", ")}]")
            routeErrors.forEachIndexed { index, error -> log("  原因 ${index + 1}：$error") }
        } else {
            log("全部供应商尝试完毕，返回 ${mappedFailure.status}（${mappedFailure.code}）：$reason")
        }
        // 全部候选耗尽：记一条失败记录，httpStatus 取最后一次上游状态（网络层失败为 0）。
        // 未真正发起过上游请求（如无可用账号）就不记，避免污染调用记录。
        if (attemptedUpstream) {
            recordCall(
                newCompletionId(), primaryRoute.providerId, requestedModel, "", "",
                streaming, CallStatus.FAILED, lastHttpStatus, null, 0L, reason, "", body, startedAt,
            )
        }
        return errorResponse(mappedFailure.status, mappedFailure.code, reason)
    }

    // ------------------------------------------------------------------ 响应

    /** 流式文本里会带占位符的字段（按字段各自维护一个还原器：占位符可能被切在两个 chunk 之间）。 */
    private val STREAM_TEXT_FIELDS = listOf("content", "reasoning_content", "reasoning")

    /**
     * 流式隐私还原：只改 `data:` 行里的文本增量，其它行原样透传。
     * 占位符可能被上游切在两个 chunk 之间，所以按字段各维护一个 [PrivacyRedactor.StreamingRestorer]。
     */
    private fun restoreStreamLine(
        line: String,
        session: dev.aigw.core.security.PrivacyRedactor.Session,
        restorers: MutableMap<String, dev.aigw.core.security.PrivacyRedactor.StreamingRestorer>,
    ): String {
        if (!line.startsWith("data:")) return line
        val payload = line.removePrefix("data:").trim()
        if (payload.isEmpty() || payload == "[DONE]") return line
        val obj = runCatching { JsonParser.parseString(payload).asJsonObject }.getOrNull() ?: return line
        var changed = false
        obj.arrayOrNull("choices")?.forEach { element ->
            val delta = element.asObjectOrNull()?.objOrNull("delta") ?: return@forEach
            for (key in STREAM_TEXT_FIELDS) {
                val text = delta.stringOrNull(key) ?: continue
                val restorer = restorers.getOrPut(key) { engine.privacyRedactor.restorerFor(session) }
                val restored = restorer.feed(text)
                if (restored != text) {
                    delta.addProperty(key, restored)
                    changed = true
                }
            }
        }
        return if (changed) "data: " + obj.toString() else line
    }

    /** 把流结束时攒下的还原尾巴包成一帧 OpenAI 增量。 */
    private fun streamTailFrame(field: String, text: String): String = JsonObject().apply {
        add("choices", JsonArray().apply {
            add(JsonObject().apply {
                addProperty("index", 0)
                add("delta", JsonObject().apply { addProperty(field, text) })
                addProperty("finish_reason", null as String?)
            })
        })
    }.toString()

    /** 流式：逐行透传上游已转好的 OpenAI SSE，同时抽取 usage 用于记录；[onFinished] 在流结束后回调一次。 */
    private fun streamResponse(
        stream: InputStream,
        call: ChatCall,
        providerId: String,
        model: String,
        uid: String,
        nickname: String,
        startedAt: Long,
        requestBody: String,
        httpStatus: Int,
        preprocessMs: Long = 0L,
        onFinished: () -> Unit = {},
        onStreamFailure: () -> Unit = {},
        privacySession: dev.aigw.core.security.PrivacyRedactor.Session =
            dev.aigw.core.security.PrivacyRedactor.Session.EMPTY,
    ): NanoHTTPD.Response {
        val id = newCompletionId()
        // 上游计时起点：从这里到流全部结束，尽量贴近「上游自己的耗时」
        val upstreamStart = System.currentTimeMillis()
        // 转发结果快照：由 produce 在结束时写入。header 写出失败时 produce 不执行，
        // onClosed 仍要据此释放并发许可并写一条失败记录（快照为 null 即「没进转发」）。
        var snapshot: RecordedSnapshot? = null
        return SseResponse(
            engine.schedulerExecutor(),
            onClosed = {
                onFinished()
                val result = snapshot
                if (result == null) {
                    recordCall(
                        id, providerId, model, uid, nickname, true,
                        CallStatus.FAILED, httpStatus, null, 0L, "连接在响应开始前中断", "", requestBody, startedAt,
                        preprocessMillis = preprocessMs,
                        upstreamMillis = System.currentTimeMillis() - upstreamStart,
                    )
                } else {
                    recordCall(
                        id, providerId, model, uid, nickname, true,
                        result.status, httpStatus, result.usage, result.pointsConsumed,
                        result.failure, result.response, requestBody, startedAt, result.raw,
                        preprocessMillis = preprocessMs,
                        firstTokenMillis = result.firstTokenMs,
                        upstreamMillis = System.currentTimeMillis() - upstreamStart,
                    )
                }
            },
        ) { writer ->
            // 边收边截：摘要只留前 CallLogStore.MAX_SUMMARY_CHARS 字符（进加密存储）；完整原文由
            // CappedStringBuilder 全量统计后另行溢出存盘（见 recordCall），不留在堆里。
            // 上限设为溢出单字段上限：正文远超它时多出的尾部不再保留。
            val collected = CappedStringBuilder(CallLogStore.MAX_SPILL_CHARS)
            val rawLines = CappedStringBuilder(CallLogStore.MAX_SPILL_CHARS)
            var usage: JsonObject? = null
            var pointsConsumed = 0L
            var status = CallStatus.SUCCESS
            var failure = ""
            var sawData = false
            var firstChunkLogged = false
            // 首字延迟：从发起上游请求算起，到第一个内容 chunk 出站。思考型模型这项会很大。
            var firstTokenMs = 0L
            var sawPayload = false
            // 上游是否已自己给出 [DONE]：正常结束但没给时要补一个，否则客户端只看到截断流
            var sawDone = false
            // 网关自身转发异常（非客户端断开）：需补一个错误帧 + [DONE]，
            // 否则客户端只看到一条没有 [DONE] 的截断流，会误判为网络异常。
            var gatewayError = false
            // 上游在流中回了错误帧（rate limit 等）时的原文；非空表示已给它规范化输出过。
            var upstreamError = ""
            // 每个非空行即时写出（输出仍是「每行补 \n\n」的规范帧）。
            // 曾把同一事件的多行攒到 8KB 再 flush 以减少小包，但那会让不发空行分隔的上游
            // 迟迟不出首字（客户端要等积满 8KB）——首字延迟优先级高于节省小包。
            val batch = StringBuilder(1024)
            // 隐私脱敏会话非空时才启用还原：正常路径零影响
            val privacyRestorers: HashMap<String, dev.aigw.core.security.PrivacyRedactor.StreamingRestorer>? =
                if (privacySession.active) HashMap() else null
            try {
                stream.bufferedReader(Charsets.UTF_8).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        // 先把行原样透传，再看一眼统计：解析绝不能影响转发。
                        // 上游 chunk 里 `"usage": null` 这类字段用 Gson 裸转换是会抛异常的，
                        // 一旦抛在转发循环里，整条流就断了，客户端只看到「连接断开」。
                        // 输出恒为规范帧：跳过上游的空行，每个非空行统一补 \n\n 结尾，
                        // 否则严格解析器会把整条流当成一个没结束的事件，客户端收到空回复。
                        if (line.isBlank()) {
                            flushBatch(batch, writer)
                            continue
                        }
                        // 先解析再看要不要写出：上游可能把错误以「数据帧」的形式塞进流里
                        // （如 {"error":{"message":"...rate limit..."}}）。若先写出再解析，
                        // 错误原文就原样透传给客户端了，客户端只会把它当异常糊在消息里。
                        val chunk = runCatching { parseChunk(line) }.getOrNull()
                        if (chunk?.error != null) {
                            val err = chunk.error
                            // 流已开始，无法换号/重试；但可以给它一个规范、可解析的结束帧。
                            status = CallStatus.FAILED
                            failure = err
                            upstreamError = err
                            rawLines.append(line)
                            rawLines.append("\n")
                            engine.logError("上游在流中回了错误帧（$providerId/$model）：${err.take(200)}")
                            runCatching {
                                writer.write("data: " + OpenAiApi.errorBody("upstream_error", err) + "\n\n")
                                writer.write(SSE_DONE)
                            }
                            runCatching { onStreamFailure() }
                            sawDone = true
                            break
                        }
                        if (line.startsWith("data:")) {
                            sawData = true
                            if (line.removePrefix("data:").trim() == "[DONE]") sawDone = true
                        }
                        rawLines.append(line)
                        rawLines.append("\n")
                        val outgoing = privacyRestorers?.let { restoreStreamLine(line, privacySession, it) } ?: line
                        batch.append(outgoing).append("\n\n")
                        flushBatch(batch, writer)
                        if (!firstChunkLogged && line.startsWith("data:")) {
                            firstChunkLogged = true
                            firstTokenMs = System.currentTimeMillis() - upstreamStart
                            log("首字出站（$providerId/$model）：${System.currentTimeMillis() - startedAt}ms（其中上游 ${firstTokenMs}ms）")
                        }
                        val parsed = chunk ?: continue
                        parsed.usage?.let { usage = it }
                        if (parsed.pointsConsumed > 0) pointsConsumed = parsed.pointsConsumed
                        if (parsed.hasPayload) sawPayload = true
                        collected.append(parsed.content)
                    }
                    // 上游没以空行收尾时的尾批
                    flushBatch(batch, writer)
                }
            } catch (e: IOException) {
                // 客户端中途断开是最常见原因，不算账号故障。
                // 但读上游超时/被上游重置也走这里：若不发终止帧，客户端只能一直等到
                // 它自己的超时（表现为「没有响应」）。所以尽最大努力补一个错误帧 +
                // [DONE]；若其实是客户端已断开，写入会失败并被忽略。
                status = CallStatus.ABORTED
                failure = e.message ?: "连接中断"
                runCatching {
                    writer.write("data: " + OpenAiApi.errorBody("upstream_interrupted", failure) + "\n\n")
                    writer.write(SSE_DONE)
                }
            } catch (e: Exception) {
                // 网关自己处理流出错：不能混进「客户端断开」里，否则线上完全看不到根因
                status = CallStatus.FAILED
                gatewayError = true
                failure = "网关转发流出错：${e.message}"
                engine.logError("转发 $providerId 的流失败：$e")
            } finally {
                // 隐私还原的尾巴（可能含一个被切开的占位符）必须在这里交出，否则内容丢一截
                if (privacyRestorers != null) {
                    for ((key, restorer) in privacyRestorers) {
                        val tail = restorer.flush()
                        if (tail.isNotEmpty()) {
                            val tailLine = "data: " + streamTailFrame(key, tail)
                            runCatching { writer.write(tailLine + "\n\n") }
                        }
                    }
                }
                // 上游一条 data 都没给：不能静默结束，否则客户端只看到「输出完成却空」
                if (status == CallStatus.SUCCESS && !sawData) {
                    status = CallStatus.FAILED
                    failure = "上游流式响应没有任何数据"
                    engine.logError("$providerId 的流式响应没有任何 data 行，已向客户端报错")
                    runCatching {
                        writer.write("data: " + OpenAiApi.errorBody("upstream_empty", failure) + "\n\n")
                        writer.write(SSE_DONE)
                    }
                } else if (status == CallStatus.SUCCESS && sawData && !sawPayload) {
                    // 有 data 行但全是元数据（role/finish/usage），零实际内容：同样不能算成功
                    status = CallStatus.FAILED
                    failure = "上游流式响应没有任何内容"
                    engine.logError("$providerId 的流式响应零内容，已向客户端报错")
                    runCatching {
                        writer.write("data: " + OpenAiApi.errorBody("upstream_empty", failure) + "\n\n")
                        writer.write(SSE_DONE)
                    }
                } else if (gatewayError) {
                    // 网关转发异常：补错误帧 + [DONE]，让客户端看到可解析的结束信号而不是截断流
                    runCatching {
                        writer.write("data: " + OpenAiApi.errorBody("internal_error", failure) + "\n\n")
                        writer.write(SSE_DONE)
                    }
                } else if (status == CallStatus.SUCCESS && !sawDone) {
                    // 上游正常结束（EOF）但没发 [DONE]：原样透传类供应商常见。
                    // 走到这里说明 sawData/sawPayload 均已满足（前两个分支已排除），
                    // 补一个结束标记，避免客户端把截断流误判为网络异常。本链保证最多补一次。
                    runCatching { writer.write(SSE_DONE) }
                }
                call.close()
                runCatching { onFinished() }
                if (status == CallStatus.SUCCESS) {
                    engine.refreshCreditsSoon(providerId, uid)
                }
                if (engine.verboseLogging()) {
                    log("流式转发结束（$providerId/$model）：$status，耗时 ${System.currentTimeMillis() - startedAt}ms" +
                        if (failure.isNotEmpty()) "，失败：$failure" else "")
                    engine.logVerbose("返回原文", rawLines.content())
                }
                // 快照交给 onClosed 统一写记录：send 的 finally 无论 produce 是否执行都会跑。
                snapshot = RecordedSnapshot(status, usage, pointsConsumed, failure, collected.content(), rawLines.content(), firstTokenMs)
            }
        }
    }

    /** 流式转发结束时供 onClosed 写调用记录的结果快照。 */
    private data class RecordedSnapshot(
        val status: CallStatus,
        val usage: JsonObject?,
        val pointsConsumed: Long,
        val failure: String,
        val response: String,
        val raw: String,
        val firstTokenMs: Long = 0L,
    )

    /** 把累积的 SSE 行批量写出；非空则写出并清空缓冲，返回是否有内容。 */
    private fun flushBatch(batch: StringBuilder, writer: ChunkWriter): Boolean {
        if (batch.isEmpty()) return false
        writer.write(batch.toString())
        batch.setLength(0)
        return true
    }

    /** 非流式：provider 已聚合完毕，直接返回其 completion。 */
    private fun aggregatedResponse(
        aggregated: String,
        providerId: String,
        model: String,
        uid: String,
        nickname: String,
        startedAt: Long,
        requestBody: String,
        httpStatus: Int,
        privacySession: dev.aigw.core.security.PrivacyRedactor.Session =
            dev.aigw.core.security.PrivacyRedactor.Session.EMPTY,
    ): NanoHTTPD.Response {
        val payload = runCatching { JsonParser.parseString(aggregated).asJsonObject }.getOrNull()
        // 对调用方透明：将响应中的 model 归一化为客户端请求的逻辑模型
        if (payload != null && model.isNotEmpty()) {
            payload.addProperty("model", model)
        }
        // 把上游看到的占位符换回原文（对客户端透明：它没脱敏，也不该看到占位符）
        val normalized = privacySession.restore(payload?.toString() ?: aggregated)
        val usage = payload?.objOrNull("usage")
        val content = payload?.arrayOrNull("choices")?.firstOrNull()
            ?.takeIf { it.isJsonObject }?.asJsonObject
            ?.objOrNull("message")?.get("content")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        recordCall(
            newCompletionId(), providerId, model, uid, nickname, false,
            CallStatus.SUCCESS, httpStatus, usage, pointsConsumedOf(payload ?: JsonObject(), usage), "", content, requestBody, startedAt, normalized,
        )
        engine.refreshCreditsSoon(providerId, uid)
        return json(200, normalized)
    }

    /**
     * `GET /v1/route?model=...`：查看某个模型会路由到哪、有哪些候选。
     *
     * 只给本机：候选里带供应商与 upstream_model，属于内部拓扑。
     */
    /**
     * 可观测端点（/v1/usage、/metrics 等）的放行判定。
     *
     * - 本机回环且**没开内网穿透** → 免 Key（穿透会把公网请求经 127.0.0.1 转进来，那时不算本机）；
     * - 其它情况（局域网 / 穿透）→ 必须带对 Key，与对话接口一致。
     */
    private fun observabilityAllowed(session: NanoHTTPD.IHTTPSession): Boolean {
        val tunnelOn = engine.i996Status().active
        if (isLocalhost(session) && !tunnelOn) return true
        return authorized(session)
    }

    private fun routePreview(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        if (!observabilityAllowed(session)) return unauthorized(session)
        val model = session.parms["model"].orEmpty().trim()
        if (model.isEmpty()) return errorResponse(400, "invalid_request", "缺少 model 参数")
        val primary = engine.resolveRoute(model)
            ?: return errorResponse(404, "model_not_found", "无法解析模型 $model")
        val candidates = engine.resolveCandidateRoutes(model)
        val data = JsonObject().apply {
            addProperty("requested_model", model)
            addProperty("provider", primary.providerId)
            addProperty("upstream_model", primary.model)
            primary.region?.let { addProperty("region", it) }
            add("candidates", JsonArray().apply {
                candidates.forEach { route ->
                    add(JsonObject().apply {
                        addProperty("provider", route.providerId)
                        addProperty("upstream_model", route.model)
                        route.region?.let { addProperty("region", it) }
                        // 有可用账号才标 true：候选里含「当前无号可用」的供应商，不标出来会让人误以为马上能接
                        addProperty("has_account", engine.pickAccount(route.providerId, region = route.region) != null)
                    })
                }
            })
        }
        return json(200, data.toString())
    }

    /**
     * `GET /v1/usage`：聚合统计（今日 / 累计 / 近 30 天），与 App 用量页同口径。
     * 只给本机。
     */
    private fun usageSummary(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        if (!observabilityAllowed(session)) return unauthorized(session)
        val now = System.currentTimeMillis()
        val today = engine.callLogStore.todayStats(now)
        val total = engine.callLogStore.totalStats()
        fun statsJson(stats: dev.aigw.core.usage.UsageStats): JsonObject = JsonObject().apply {
            addProperty("requests", stats.requests)
            addProperty("success", stats.success)
            addProperty("failed", stats.failed)
            addProperty("aborted", stats.aborted)
            addProperty("prompt_tokens", stats.promptTokens)
            addProperty("completion_tokens", stats.completionTokens)
            addProperty("total_tokens", stats.totalTokens)
            addProperty("cached_tokens", stats.cachedTokens)
            stats.cacheHitPercent?.let { addProperty("cache_hit_percent", it) }
        }
        return json(200, JsonObject().apply {
            addProperty("object", "usage")
            add("today", statsJson(today))
            add("total", statsJson(total))
            add("daily", JsonArray().apply {
                engine.callLogStore.dailyStats(now, 30).forEach { add(statsJson(it)) }
            })
        }.toString())
    }

    /**
     * `GET /v1/usage/requests?limit=50`：逐条调用记录（新→旧），供外部面板脱离 App 展示。
     * 只给本机：含账号昵称与请求摘要。
     */
    private fun usageRequests(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        if (!observabilityAllowed(session)) return unauthorized(session)
        val limit = (session.parms["limit"]?.toIntOrNull() ?: 50).coerceIn(1, 500)
        val records = engine.callLogStore.list().take(limit)
        val data = JsonArray().apply {
            records.forEach { record ->
                add(JsonObject().apply {
                    addProperty("id", record.id)
                    addProperty("started_at", record.startedAtMillis)
                    addProperty("provider", record.providerId)
                    addProperty("model", record.model)
                    addProperty("account", record.accountNickname.ifEmpty { record.accountUid })
                    addProperty("status", record.status.name)
                    addProperty("http_status", record.httpStatus)
                    addProperty("prompt_tokens", record.promptTokens)
                    addProperty("completion_tokens", record.completionTokens)
                    addProperty("total_tokens", record.totalTokens)
                    addProperty("cached_tokens", record.cachedTokens)
                    addProperty("first_token_ms", record.firstTokenMillis)
                    addProperty("duration_ms", record.durationMillis)
                    if (record.error.isNotEmpty()) addProperty("error", record.error)
                })
            }
        }
        return json(200, JsonObject().apply {
            addProperty("object", "list")
            add("data", data)
        }.toString())
    }

    /**
     * `GET /metrics`：Prometheus 文本格式的运行时指标。
     *
     * 只暴露聚合数值（队列、请求量、token），不带账号昵称与凭证；只给本机（局域网暴露时不开放）。
     */
    private fun metrics(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        if (!observabilityAllowed(session)) return unauthorized(session)
        val now = System.currentTimeMillis()
        val today = engine.callLogStore.todayStats(now)
        val total = engine.callLogStore.totalStats()
        val (executing, queued) = queueSnapshot()

        val sb = StringBuilder(2048)
        fun metric(name: String, type: String, help: String, value: Number) {
            sb.append("# HELP ").append(name).append(' ').append(help).append('\n')
            sb.append("# TYPE ").append(name).append(' ').append(type).append('\n')
            sb.append(name).append(' ').append(value).append('\n')
        }

        metric("aigw_http_requests_in_flight", "gauge", "正在处理的 HTTP 请求数", executing)
        metric("aigw_http_requests_queued", "gauge", "已排队等待的 HTTP 请求数", queued)
        metric("aigw_requests_today", "gauge", "今日调用次数", today.requests)
        metric("aigw_requests_success_today", "gauge", "今日成功调用数", today.success)
        metric("aigw_requests_failed_today", "gauge", "今日失败调用数", today.failed)
        metric("aigw_requests_total", "gauge", "累计调用次数", total.requests)
        metric("aigw_tokens_prompt_today", "gauge", "今日输入 token", today.promptTokens)
        metric("aigw_tokens_completion_today", "gauge", "今日输出 token", today.completionTokens)
        metric("aigw_tokens_cached_today", "gauge", "今日命中前缀缓存的 token", today.cachedTokens)

        // 供应商级指标：账号数与熔断状态，排障最常看的两个维度
        sb.append("# HELP aigw_provider_accounts 各供应商的账号总数\n")
        sb.append("# TYPE aigw_provider_accounts gauge\n")
        sb.append("# HELP aigw_provider_usable_accounts 各供应商可用账号数\n")
        sb.append("# TYPE aigw_provider_usable_accounts gauge\n")
        for (provider in engine.registry.all()) {
            val summary = engine.pool.summary(provider.id)
            sb.append("aigw_provider_accounts{provider=\"").append(provider.id).append("\"} ")
                .append(summary.total).append('\n')
            sb.append("aigw_provider_usable_accounts{provider=\"").append(provider.id).append("\"} ")
                .append(summary.usable).append('\n')
        }

        return NanoHTTPD.newFixedLengthResponse(
            SimpleStatus(200, "OK"),
            "text/plain; version=0.0.4; charset=utf-8",
            sb.toString(),
        )
    }

    /**
     * `GET /v1/health`：网关健康快照（并发队列 + 各供应商累计指标）。
     * 与 /v1/credits 同权限：只给未暴露时的本机。
     */
    private fun health(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        if (!observabilityAllowed(session)) return unauthorized(session)
        val (executing, queued) = queueSnapshot()
        val root = JsonObject().apply {
            addProperty("running", engine.isRunning())
            addProperty("port", engine.settings().port)
            addProperty("queue_in_flight", executing)
            addProperty("queue_queued", queued)
            add("providers", JsonObject().apply {
                for (provider in engine.registry.all()) {
                    add(provider.id, JsonObject().apply {
                        engine.metricsOf(provider.id).snapshot().forEach { (k, v) ->
                            when (v) {
                                is Number -> addProperty(k, v)
                                is String -> addProperty(k, v)
                                is Map<*, *> -> add(k, JsonObject().apply {
                                    v.forEach { (ek, ev) -> if (ev is Number) addProperty(ek.toString(), ev) }
                                })
                                else -> addProperty(k, v.toString())
                            }
                        }
                    })
                }
            })
        }
        return json(200, root.toString())
    }

    private fun authorize(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        // 登录回调会写入账号池（带外部给的 token/凭证），公网暴露时不能免鉴权接住
        if (!isTrustedLoopback(session)) return json(403, "{\"error\":\"forbidden\"}")
        val query = session.queryParameterString.orEmpty()
        val callbackUrl = "http://127.0.0.1:${engine.settings().port}/authorize" +
            if (query.isEmpty()) "" else "?$query"
        val result = engine.completeWebLogin(TRAE_PROVIDER_ID, callbackUrl)
        val html = if (result.ok) {
            callbackPage("登录成功", "账号 ${result.nickname.ifEmpty { result.uid }} 已添加，可关闭本页面。")
        } else {
            callbackPage("登录失败", result.error)
        }
        return NanoHTTPD.newFixedLengthResponse(SimpleStatus(200, "OK"), "text/html; charset=utf-8", html)
    }

    // ------------------------------------------------------------------ 工具

    private fun isLocalhost(session: NanoHTTPD.IHTTPSession): Boolean {
        val remoteIp = session.remoteIpAddress ?: ""
        return remoteIp == "127.0.0.1" || remoteIp == "::1" || remoteIp == "localhost"
    }

    /**
     * 「本机」且当前没有对外暴露（未监听局域网、未开内网穿透）。
     *
     * ★ 为什么不能只用 [isLocalhost]：内网穿透（SSH -R / i996）把公网请求从同一台的
     * 127.0.0.1 转发进来，remoteIp 就是 127.0.0.1 —— 只看 IP 会把公网来客当本机，
     * 调试端点（/v1/dbg 系列）、本机免 Key 的 /v1/credits 与 /authorize 全都裸奔。
     */
    private fun isTrustedLoopback(session: NanoHTTPD.IHTTPSession): Boolean =
        isLocalhost(session) && !engine.settings().exposeLan && !engine.i996Status().active

    private fun authorized(session: NanoHTTPD.IHTTPSession): Boolean {
        // 本地回环地址发起额度/探活查询免 Key，方便本地 Dashboard 面板脚本在非对话时也能常驻刷新
        val uri = session.uri.trimEnd('/').ifEmpty { "/" }
        // /healthz 只回 "ok"，没有任何数据；Root 守护脚本每 20 秒用 127.0.0.1 探它，
        // 暴露期间也必须免 Key（否则守护误判网关挂了、反复拉起进程）。
        if (isLocalhost(session) && uri == "/healthz") return true
        // 额度查询仍只给「未对外暴露」的本机（公网穿透进来也是 127.0.0.1，不能算本机）
        if (isTrustedLoopback(session) &&
            (uri == "/v1/credits" || uri == "/credits" || uri == "/v1/v1/credits")
        ) {
            return true
        }
        val settings = engine.settings()
        if (settings.allowNoKey) return true
        val expected = settings.apiKey
        if (expected.isEmpty()) return false

        val authHeader = session.headers["authorization"]
        val googKeyHeader = session.headers["x-goog-api-key"]
        val queryKey = session.parms["key"]

        val token = when {
            authHeader != null && authHeader.startsWith("Bearer ", ignoreCase = true) -> authHeader.substring(7).trim()
            authHeader != null -> authHeader.trim()
            googKeyHeader != null -> googKeyHeader.trim()
            queryKey != null -> queryKey.trim()
            else -> return false
        }
        return MessageDigest.isEqual(
            token.toByteArray(StandardCharsets.UTF_8),
            expected.toByteArray(StandardCharsets.UTF_8),
        )
    }

    private fun unauthorized(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        drainBody(session)
        val settings = engine.settings()
        val message = if (settings.apiKey.isEmpty()) {
            "网关已关闭「无 Key 调用」但尚未设置 API Key，请先在 App 里设置"
        } else {
            "缺少或错误的 API Key"
        }
        return errorResponse(401, "invalid_api_key", message)
    }

    /**
     * 读取请求体。
     *
     * NanoHTTPD 自身不处理 `Transfer-Encoding: chunked` 的请求体，如果按「读到 EOF」去读会一直
     * 阻塞到连接关闭，所以这里自己解分块帧。
     */
    /** 当前生效的请求体上限（字节）。每次读配置，用户改了立刻生效，无需重启网关。 */
    private fun maxBodyBytes(): Int =
        engine.settings().maxRequestBodyMb.coerceIn(MIN_MAX_BODY_MB, MAX_MAX_BODY_MB) * 1024 * 1024

    private fun readBody(session: NanoHTTPD.IHTTPSession): Pair<String, BodyReadResult> {
        val input: InputStream = session.inputStream
        val out = ByteArrayOutputStream()
        val transferEncoding = session.headers["transfer-encoding"].orEmpty()
        val declared = session.headers["content-length"]?.trim()?.toLongOrNull() ?: -1L

        val limit = maxBodyBytes()
        val result = when {
            transferEncoding.contains("chunked", ignoreCase = true) -> readChunked(input, out, limit)
            declared > 0 -> readExactly(input, out, declared, limit)
            else -> BodyReadResult.COMPLETE
        }
        // Gson 不接受 UTF-8 BOM，客户端带上时合法 JSON 会被误判
        return out.toString("UTF-8").removePrefix("\uFEFF") to result
    }

    /** 把请求体读掉但不使用，避免 keep-alive 连接上的残留 body 污染下一个请求。 */
    private fun drainBody(session: NanoHTTPD.IHTTPSession) {
        val input: InputStream = session.inputStream
        val sink = ByteArrayOutputStream()
        val transferEncoding = session.headers["transfer-encoding"].orEmpty()
        val declared = session.headers["content-length"]?.trim()?.toLongOrNull() ?: -1L
        try {
            val limit = maxBodyBytes()
            when {
                transferEncoding.contains("chunked", ignoreCase = true) -> readChunked(input, sink, limit)
                declared > 0 -> readExactly(input, sink, declared, limit)
            }
        } catch (_: IOException) {}
    }

    private fun readExactly(
        input: InputStream,
        out: ByteArrayOutputStream,
        length: Long,
        limit: Int,
    ): BodyReadResult {
        val buffer = ByteArray(8192)
        var remaining = length
        var discarded = false
        while (remaining > 0) {
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read < 0) return if (discarded) BodyReadResult.OVER_LIMIT else BodyReadResult.INCOMPLETE
            // 超限后继续读但丢弃，保证 Content-Length 范围内的字节被消费完，连接上不留残留
            if (out.size() < limit) out.write(buffer, 0, read) else discarded = true
            remaining -= read
        }
        return if (discarded) BodyReadResult.OVER_LIMIT else BodyReadResult.COMPLETE
    }

    /** 解 `大小\r\n数据\r\n` 直到 0 号结束块。 */
    private fun readChunked(
        input: InputStream,
        out: ByteArrayOutputStream,
        limit: Int,
    ): BodyReadResult {
        val buffer = ByteArray(8192)
        var discarded = false
        while (true) {
            val header = readAsciiLine(input) ?: return BodyReadResult.INCOMPLETE
            // 允许 `1a;ext=1` 这种带扩展的块头
            val size = header.substringBefore(';').trim().toIntOrNull(16) ?: return BodyReadResult.INCOMPLETE
            if (size <= 0) return if (discarded) BodyReadResult.OVER_LIMIT else BodyReadResult.COMPLETE
            var remaining = size
            while (remaining > 0) {
                val read = input.read(buffer, 0, minOf(buffer.size, remaining))
                if (read < 0) return BodyReadResult.INCOMPLETE
                if (out.size() < limit) out.write(buffer, 0, read) else discarded = true
                remaining -= read
            }
            readAsciiLine(input)
        }
    }

    private enum class BodyReadResult { COMPLETE, INCOMPLETE, OVER_LIMIT }

    /** 非法请求体的诊断现场：摘要行含关键 header；详细日志开启时另分段记录完整原文。 */
    private fun logInvalidBody(session: NanoHTTPD.IHTTPSession, body: String, reason: String) {
        val headers = listOf("content-length", "transfer-encoding", "content-type", "content-encoding", "connection")
            .mapNotNull { key -> session.headers[key]?.let { "$key=$it" } }
            .joinToString(" ")
        log("请求体异常（$reason）：$headers 已收 ${body.length} 字符，前 256 字节=${body.take(256).escapeControl()}")
        engine.logVerbose("请求原文（$reason）", redactForLog(body))
    }

    /** 落盘前脱敏：详细日志里的请求原文同样不能留下明文密钥。 */
    private fun redactForLog(text: String): String =
        if (engine.securitySettings().privacyRedactionEnabled) engine.privacyRedactor.redactPlainText(text) else text

    private fun String.escapeControl(): String = buildString {
        for (ch in this@escapeControl) {
            when {
                ch.code in 0x20..0x7e -> append(ch)
                ch.code < 0x20 || ch.code == 0x7f -> append("\\x").append(ch.code.toString(16))
                else -> append(ch)
            }
        }
    }

    /** 逐字节读一行（不能预读，否则会把后续块数据吞掉）。 */
    private fun readAsciiLine(input: InputStream): String? {
        val line = StringBuilder(128)
        while (line.length <= 1024) {
            val byte = input.read()
            if (byte < 0) return if (line.isEmpty()) null else line.toString()
            if (byte == '\n'.code) return line.toString().trimEnd('\r')
            line.append(byte.toChar())
        }
        return null
    }

    /** 从一行 SSE 里取统计信息。纯旁路：解析失败返回 null 即可，转发已经先做完了。 */
    private fun parseChunk(line: String): ChunkInfo? {
        if (!line.startsWith("data:")) return null
        val payload = line.removePrefix("data:").trim()
        if (payload.isEmpty() || payload == "[DONE]") return null
        // 快速预检：这一帧若连任何可统计字段的名字都不含，就不必付 JSON 解析的代价。
        // 首帧（role）、finish 帧、心跳帧都走这条路径——长回复里这类帧并不少。
        if (!hasStatableField(payload)) return null
        val obj = JsonParser.parseString(payload).takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val delta = obj.arrayOrNull("choices")?.firstOrNull()?.asObjectOrNull()?.objOrNull("delta")
        val usage = obj.objOrNull("usage")
        val content = delta?.stringOrNull("content").orEmpty()
        // 有实际负载才算「有内容」：纯 role/finish chunk 不算，
        // 否则上游只回元数据时会被当成成功的空回复。
        // images 也算负载：图像型号可能只回图不回文本，漏了它会把纯图响应判成空并报错。
        val hasPayload = content.isNotEmpty() ||
            delta?.has("tool_calls") == true ||
            delta?.has("images") == true ||
            !delta?.stringOrNull("reasoning_content").isNullOrEmpty()
        return ChunkInfo(
            usage = usage,
            // 错误形状不止一种：OpenAI 的 {"error":{"message":".."}}，以及上游原生
            // {"code":4011,"message":".."} / {"code":4011,"msg":".."}（流中也能出现）。
            error = obj.objOrNull("error")?.stringOrNull("message")
                ?: obj.stringOrNull("message")?.takeIf { obj.longOrNull("code") != null && obj.longOrNull("code") != 0L }
                ?: obj.stringOrNull("msg")?.takeIf { obj.longOrNull("code") != null && obj.longOrNull("code") != 0L },
            code = obj.longOrNull("code") ?: obj.objOrNull("error")?.longOrNull("code") ?: 0L,
            content = content,
            hasPayload = hasPayload,
            // 绝大多数 chunk 不带积分字段：字符串预检跳过十几次 JSON 查找
            pointsConsumed = if (payload.contains("points")) pointsConsumedOf(obj, usage) else 0L,
        )
    }

    /** [parseChunk] 的零分配预检：不含这些字段名就不需要解析。 */
    private fun hasStatableField(payload: String): Boolean =
        payload.contains("\"content\"") ||
            payload.contains("\"tool_calls\"") ||
            payload.contains("\"images\"") ||
            payload.contains("\"reasoning") ||
            payload.contains("\"usage\"") ||
            payload.contains("\"points\"") ||
            payload.contains("\"error\"") ||
            // 上游原生错误帧：{"code":4011,"message":".."}（必须能被解析到，否则会被当正常帧透传）
            payload.contains("\"code\"")

    private data class ChunkInfo(
        val usage: JsonObject?,
        val error: String?,
        val content: String,
        val hasPayload: Boolean,
        val pointsConsumed: Long,
        val code: Long = 0L,
    )

    /**
     * 从 usage 里取「命中前缀缓存的输入 token」。
     *
     * 三家口径都认（先 OpenAI，再 DeepSeek/腾讯系的平铺字段，最后 Anthropic 风格）：
     * - OpenAI：`prompt_tokens_details.cached_tokens`（Gemini 路径由 [OpenAiGemini] 映射过来）
     * - DeepSeek / Hunyuan：`prompt_cache_hit_tokens`
     * - Anthropic：`cache_read_input_tokens`
     * 上游没报就是 0（不估算）。
     */
    internal fun cachedTokensOf(usage: JsonObject?): Long {
        val obj = usage ?: return 0L
        for (key in listOf("prompt_cache_hit_tokens", "cache_read_input_tokens")) {
            obj.get(key)?.takeIf { it.isJsonPrimitive }?.asLong?.let { if (it > 0) return it }
        }
        return obj.objOrNull("prompt_tokens_details")?.longOrNull("cached_tokens")?.coerceAtLeast(0L) ?: 0L
    }

    /**
     * 从流 chunk 里取「本次积分消耗」；字段清单照官方 Web 客户端的 turnPoints 解析
     * （顶层与 usage 里的 points_consumed / cost_points / consumed_points / points / total_points，
     * 先字段后来源，取第一个可解析的）。其余供应商无此字段，返回 0。
     */
    internal fun pointsConsumedOf(chunk: JsonObject, usage: JsonObject?): Long {
        for (key in listOf("points_consumed", "cost_points", "consumed_points", "points", "total_points")) {
            for (source in listOfNotNull(chunk, usage)) {
                val v = source.get(key) ?: continue
                if (v.isJsonNull) continue
                val n = runCatching { v.asLong }.getOrNull() ?: continue
                return n
            }
        }
        return 0L
    }

    /**
     * 只替换 body 里的 `model` 字段，**不做整棵 JSON 树重序列化**。
     *
     * 为什么不能 `JsonParser.parse(...) + obj.toString()`：
     * Gson 默认会把非 ASCII 转义成 `\uXXXX`，键序与空白也会变，
     * 于是「用户什么都没改」的请求体也被改了字节。
     * - 对 Qoder 这种**签名覆盖 body** 的上游，字节一变签名立刻失效（401/4001）；
     * - 对普通上游，中文被转义后个别实现也会出问题。
     * 所以这里用字符串级替换，只动 model 这一个值，其余字节原样保留。
     */
    /** `auto` 的几种写法（`models/auto` 前缀已被 resolveRoute 剥掉，这里统一判）。 */
    private fun isAutoModel(model: String): Boolean {
        val m = model.trim().removePrefix("models/").trim().lowercase()
        return m == dev.aigw.core.gateway.IntentRouterSettings.AUTO_MODEL_ID
    }

    private fun intentModelLabel(intent: String?): String = intent ?: "兜底"

    private fun withModel(body: String, model: String): String {
        if (model.isEmpty()) return body
        // 只匹配顶层 "model": "..." 形式；messages 里不会出现这个键
        val regex = Regex("\"model\"\\s*:\\s*\"(?:[^\"\\\\]|\\\\.)*\"")
        val match = regex.find(body) ?: return body
        val escaped = model.replace("\\", "\\\\").replace("\"", "\\\"")
        return body.replaceRange(match.range, "\"model\":\"$escaped\"")
    }

    private fun json(status: Int, body: String): NanoHTTPD.Response =
        NanoHTTPD.newFixedLengthResponse(SimpleStatus(status, statusText(status)), "application/json; charset=utf-8", body)

    private fun errorResponse(status: Int, code: String, message: String): NanoHTTPD.Response =
        json(status, OpenAiApi.errorBody(code, message)).apply {
            // 错误响应一律关闭连接：请求体的消费状态未知时，残留字节会污染 keep-alive 连接
            addHeader("Connection", "close")
            // 并发满 / 限流是「稍后重试会好」，告诉客户端退避多久；否则 OpenAI 系客户端不会自动重试
            if (status == 429) addHeader("Retry-After", "2")
        }

    private fun statusText(status: Int): String = when (status) {
        200 -> "OK"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        404 -> "Not Found"
        413 -> "Payload Too Large"
        429 -> "Too Many Requests"
        500 -> "Internal Server Error"
        503 -> "Service Unavailable"
        else -> "Status"
    }

    private fun recordCall(
        id: String,
        providerId: String,
        model: String,
        uid: String,
        nickname: String,
        streaming: Boolean,
        status: CallStatus,
        httpStatus: Int,
        usage: JsonObject?,
        pointsConsumed: Long,
        error: String,
        responseText: String,
        requestBody: String,
        startedAt: Long,
        rawResponse: String = "",
        preprocessMillis: Long = 0L,
        firstTokenMillis: Long = 0L,
        upstreamMillis: Long = 0L,
    ) {
        // 调用记录开关：关闭时不写任何记录（原文动辄几 KB，是存储的主要来源）；
        // 记录一 failover 链路的语义不变，只是不留痕。
        // 跳天自动清理必须照常执行：它是存量记录（含旧版本积压）的唯一运行期回收点，
        // 放在开关短路之后会让「关归档」变成「永不清理」。
        engine.autoPurgeIfDue()
        if (!engine.settings().callLoggingEnabled) return
        engine.callLogStore.add(
            CallRecord(
                id = id,
                startedAtMillis = startedAt,
                providerId = providerId,
                model = model,
                accountUid = uid,
                accountNickname = nickname,
                streaming = streaming,
                status = status,
                httpStatus = httpStatus,
                promptTokens = usage?.get("prompt_tokens")?.asLong ?: 0L,
                completionTokens = usage?.get("completion_tokens")?.asLong ?: 0L,
                totalTokens = usage?.get("total_tokens")?.asLong ?: 0L,
                cachedTokens = cachedTokensOf(usage),
                pointsConsumed = pointsConsumed,
                durationMillis = System.currentTimeMillis() - startedAt,
                error = error,
                requestBody = requestBody,
                responseBody = responseText,
                rawResponse = rawResponse,
                preprocessMillis = preprocessMillis,
                firstTokenMillis = firstTokenMillis,
                upstreamMillis = upstreamMillis,
            ),
        )
    }

    private fun log(text: String) = engine.log(text)

    companion object {
        /** `/v1/credits` 并行拉取的单家预算；上游半挂时不能让请求线程无限等。 */
        private const val CREDITS_FETCH_TIMEOUT_SECONDS = 20L

        /** `/authorize` 回调固定归 Trae（其它供应商的登录不经过网关端口）。 */
        const val TRAE_PROVIDER_ID = "trae"
    }
}

/** 自建状态对象，避免依赖 NanoHTTPD 枚举里是否存在某个状态码。 */
internal class SimpleStatus(private val code: Int, private val text: String) : NanoHTTPD.Response.IStatus {
    override fun getRequestStatus(): Int = code
    override fun getDescription(): String = "$code $text"
}

/** 分块编码写出器，每次写出后立即 flush，保证 SSE 实时到达客户端。 */
internal class ChunkWriter(
    private val out: OutputStream,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {

    private var finished = false

    /** 最近一次真正写出数据的时刻；心跳线程据此判断是否已静默，避免活跃流期间发冗余心跳。 */
    @Volatile
    private var lastWriteAtMillis: Long = nowMillis()

    fun write(text: String) = write(text.toByteArray(StandardCharsets.UTF_8))

    /** 心跳线程与读上游的主线程会并发写，加锁避免分块帧被交错打断。 */
    @Synchronized
    fun write(bytes: ByteArray) {
        if (finished || bytes.isEmpty()) return
        // 整帧一次写出：原先拆成「长度行 / CRLF / 内容 / CRLF」四次 write，
        // 每次都是一次 write 系统调用，叠加小包会把延迟放大。这里合并成一帧。
        val sizeLine = Integer.toHexString(bytes.size).toByteArray(StandardCharsets.US_ASCII)
        val frame = ByteArray(sizeLine.size + 2 + bytes.size + 2)
        System.arraycopy(sizeLine, 0, frame, 0, sizeLine.size)
        frame[sizeLine.size] = CR
        frame[sizeLine.size + 1] = LF
        System.arraycopy(bytes, 0, frame, sizeLine.size + 2, bytes.size)
        frame[frame.size - 2] = CR
        frame[frame.size - 1] = LF
        out.write(frame)
        out.flush()
        lastWriteAtMillis = nowMillis()
    }

    /** 距最近一次写出数据的毫秒数，供心跳判断活跃/静默。 */
    fun idleMillis(): Long = nowMillis() - lastWriteAtMillis

    @Synchronized
    fun finish() {
        if (finished) return
        finished = true
        out.write(ZERO_CHUNK)
        out.flush()
    }

    companion object {
        private const val CR = '\r'.code.toByte()
        private const val LF = '\n'.code.toByte()
        private val ZERO_CHUNK = "0\r\n\r\n".toByteArray(StandardCharsets.US_ASCII)
    }
}

/** 流式响应：自己做分块编码，避免 NanoHTTPD 默认实现不逐块 flush 导致 SSE 卡顿。 */
internal class SseResponse(
    private val scheduler: ScheduledExecutorService,
    private val heartbeatIdleSeconds: Long = HEARTBEAT_IDLE_SECONDS,
    private val heartbeatCheckSeconds: Long = HEARTBEAT_CHECK_SECONDS,
    /** 流生命周期结束（含 header 写出失败等 produce 未执行的场景）后回调，且仅回调一次。 */
    private val onClosed: () -> Unit = {},
    private val produce: (ChunkWriter) -> Unit,
) : NanoHTTPD.Response(SimpleStatus(200, "OK"), "text/event-stream; charset=utf-8", null, -1) {

    init {
        setKeepAlive(false)
        closeConnection(true)
    }

    public override fun send(outputStream: OutputStream) {
        try {
            sendInternal(outputStream)
        } finally {
            // header 写出阶段就可能抛 IOException（客户端已断开）；此时 produce 从未执行，
            // 若不在这里统一回调，流式并发许可会永久泄漏、调用记录也不会写入。
            onClosed()
        }
    }

    /** 实际的发送逻辑；header 写出与 produce 全部完成后才正常返回。 */
    private fun sendInternal(outputStream: OutputStream) {
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: text/event-stream; charset=utf-8\r\n")
            append("Cache-Control: no-cache\r\n")
            append("X-Accel-Buffering: no\r\n")
            append("Transfer-Encoding: chunked\r\n")
            append("Connection: close\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("\r\n")
        }
        outputStream.write(header.toByteArray(StandardCharsets.US_ASCII))
        outputStream.flush()
        val writer = ChunkWriter(outputStream)

        // 上游长思考时可能几十秒不出任何 chunk，客户端会读超时并把连接判成断开；
        // 定时发 SSE 注释行（按规范客户端会忽略）把空闲连接续上。
        // 只在「已静默 ≥ heartbeatIdleSeconds」时才发：活跃流期间不制造冗余心跳，
        // 也不再无条件掩盖客户端自身的读超时。检查周期 heartbeatCheckSeconds，
        // 故最坏 keepalive 间隔 ≈ idle + check，仍远小于常见客户端读超时。
        // 复用引擎的共享定时器，只取消本流的这一个周期任务，不额外创建/销毁线程。
        val idleThresholdMillis = TimeUnit.SECONDS.toMillis(heartbeatIdleSeconds)
        val beat = scheduler.scheduleAtFixedRate(
            {
                if (writer.idleMillis() >= idleThresholdMillis) {
                    runCatching { writer.write(HEARTBEAT) }
                }
            },
            heartbeatCheckSeconds,
            heartbeatCheckSeconds,
            TimeUnit.SECONDS,
        )
        try {
            produce(writer)
        } finally {
            runCatching { beat.cancel(false) }
            runCatching { writer.finish() }
            runCatching { outputStream.flush() }
        }
    }
    private companion object {
        /** 静默多久后开始补心跳。 */
        const val HEARTBEAT_IDLE_SECONDS = 15L
        /** 心跳检查周期：最坏 keepalive 间隔 ≈ IDLE + CHECK = 20s。 */
        const val HEARTBEAT_CHECK_SECONDS = 5L
        val HEARTBEAT = ": keep-alive\n\n".toByteArray(StandardCharsets.US_ASCII)
    }
}

private fun callbackPage(title: String, message: String): String = """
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
