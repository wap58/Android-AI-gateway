package dev.aigw.core.provider.marvis

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.core.util.HttpSupport
import dev.aigw.core.util.objOrNull
import dev.aigw.core.util.str
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID

class MarvisAuthException(
    message: String,
    val code: Int? = null,
    val fatal: Boolean = false,
) : Exception(message)

data class MarvisRefresh(
    val accessToken: String,
    val refreshToken: String,
    val expiresAt: Long,
)

data class MarvisWallet(
    val total: Long = 0,
    val used: Long = 0,
    val available: Long = 0,
    val frozen: Long = 0,
)

/**
 * QQ / 微信 OAuth + 续期 + 额度 + 推理请求头。
 *
 * 协议移植自 `mod1900/marvis-gateway` 的 `MarvisAuth.kt`，其结论对照社区插件 magpie-marvis：
 *  - 授权页用固定 redirect_uri，换取时必须带 `Ual-Access-Guid`
 *  - 换取成功是 **302 + Set-Cookie**（不是 JSON），所以不能跟随重定向
 *  - 续期是 POST `marvis_refresh_token`，body 为 `{userInfo:{...}}`，并且要 md5 签名
 *  - 推理请求的 uskey 必须按本次请求的 bus_info 现签（QIMEI SDK），否则 4100404
 */
class MarvisAuth(
    private val ticketMinter: MarvisTicketMinter = MarvisBeaconTicket,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {

    fun newGuid(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun newState(): String =
        String.format(java.util.Locale.US, "%.6f", 1.0 + Math.random() * 99.0)

    /** 授权页地址。微信用 appid/state=guid；QQ 用 client_id/state=随机数。 */
    fun authorizeUrl(type: MarvisConstants.LoginType, guid: String, state: String): String {
        val callback = MarvisConstants.BASE + MarvisConstants.LOGIN_PATH + "?login_type=${type.oauth}"
        return if (type == MarvisConstants.LoginType.WECHAT) {
            val query = listOf(
                "appid" to MarvisConstants.WX_APP_ID,
                "redirect_uri" to callback,
                "response_type" to "code",
                "scope" to "snsapi_login",
                "state" to guid,
            ).joinToString("&") { (key, value) -> "$key=${encode(value)}" }
            "${MarvisConstants.WX_AUTHORIZE}?$query"
        } else {
            val query = listOf(
                "which" to "Login",
                "display" to "pc",
                "response_type" to "code",
                "client_id" to MarvisConstants.QQ_APP_ID,
                "redirect_uri" to callback,
                "state" to state,
            ).joinToString("&") { (key, value) -> "$key=${encode(value)}" }
            "${MarvisConstants.QQ_AUTHORIZE}?$query"
        }
    }

    /** 用授权码换 token。成功是 302 + Set-Cookie：openid / accesstoken / refreshtoken。 */
    fun exchange(code: String, state: String?, type: MarvisConstants.LoginType, guid: String): MarvisAccount {
        require(code.isNotBlank()) { "没有授权码，请重新登录" }
        require(guid.isNotBlank()) { "缺少设备标识，请重新登录" }
        val params = buildList {
            add("login_type=${type.oauth}")
            add("code=${encode(code)}")
            if (!state.isNullOrBlank()) add("state=${encode(state)}")
        }.joinToString("&")
        val ext = JsonObject().apply {
            addProperty("osVersion", MarvisConstants.CLIENT_OS_VERSION)
            addProperty("guid", guid)
            addProperty("uskey", randomLoginUskey())
            addProperty("nonce", UUID.randomUUID().toString())
            addProperty("reqScene", 1)
            addProperty("taskType", "user")
            addProperty("clientVersion", MarvisConstants.CLIENT_AGENT_VERSION)
            addProperty("isIoa", false)
        }.toString()
        val headers = mapOf(
            "Accept" to "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8",
            "User-Agent" to MarvisConstants.BROWSER_UA,
            "Ual-Access-Guid" to guid,
            "X-Device-GUID" to guid,
            "Ual-Access-Login-Type" to MarvisConstants.CHAT_LOGIN_TYPE,
            "Marvis-Protocol-Version" to "1000",
            "Ual-Access-Requestid" to UUID.randomUUID().toString(),
            "Ual-Access-MarvisExt" to ext,
        )
        val conn = HttpSupport.open(
            url = "${MarvisConstants.BASE}${MarvisConstants.LOGIN_PATH}?$params",
            method = "GET",
            headers = headers,
            body = null,
            connectTimeoutMs = MarvisConstants.CONNECT_TIMEOUT_MS,
            readTimeoutMs = MarvisConstants.CONNECT_TIMEOUT_MS,
        )
        val status = conn.responseCode
        val (text, fullyRead) = HttpSupport.readLimitedTracked(
            try { conn.inputStream } catch (_: Exception) { conn.errorStream }
        )
        // 302 的 Set-Cookie 是登录态来源：HttpURLConnection 在 instanceFollowRedirects=false 时
        // 仍可读 getHeaderField("Set-Cookie") 多值（getHeaderFields 里同名多行）
        val cookieLines = LinkedHashSet<String>()
        conn.headerFields?.forEach { (name, values) ->
            if (name != null && name.equals("set-cookie", ignoreCase = true)) cookieLines += values
        }
        HttpSupport.release(conn, true)

        val cookies = parseSetCookies(cookieLines.toList())
        val openid = cookies["openid"]
        val access = cookies["accesstoken"] ?: cookies["access_token"]
        if (!openid.isNullOrBlank() && !access.isNullOrBlank()) {
            return tokensFrom(
                openid = openid,
                access = access,
                refresh = cookies["refreshtoken"].orEmpty(),
                info = cookies,
                type = type,
                guid = guid,
            )
        }
        val root = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
        val info = root?.objOrNull("user_info") ?: root?.objOrNull("data") ?: root
        val jsonAccess = info?.str("access_token") ?: info?.str("accessToken")
        val jsonOpenid = info?.str("openid") ?: info?.str("openId") ?: info?.str("open_id")
        val biz = root?.str("code")?.toIntOrNull() ?: 0
        if (!jsonAccess.isNullOrBlank() && !jsonOpenid.isNullOrBlank() && biz == 0) {
            return tokensFrom(
                openid = jsonOpenid,
                access = jsonAccess,
                refresh = info?.str("refresh_token").orEmpty(),
                info = info ?: JsonObject(),
                type = type,
                guid = guid,
            )
        }
        throw MarvisAuthException(
            loginError(biz, root?.str("msg") ?: text.take(200)),
            code = biz,
        )
    }

    fun refresh(account: MarvisAccount): MarvisRefresh {
        if (account.refreshToken.isBlank()) throw MarvisAuthException("登录已失效，请重新登录", fatal = true)
        val payload = JsonObject().apply {
            add("userInfo", JsonObject().apply {
                addProperty("openId", account.openid)
                addProperty("refreshToken", account.refreshToken)
                addProperty("accessToken", account.accessToken)
                addProperty("loginType", "Marvis")
            })
        }.toString()
        val conn = HttpSupport.open(
            url = "${MarvisConstants.BASE}${MarvisConstants.REFRESH_PATH}",
            method = "POST",
            headers = businessHeaders(account, account.accessToken, payload),
            body = payload,
            connectTimeoutMs = MarvisConstants.CONNECT_TIMEOUT_MS,
            readTimeoutMs = MarvisConstants.CONNECT_TIMEOUT_MS,
        )
        val status = conn.responseCode
        val (text, fullyRead) = HttpSupport.readLimitedTracked(
            try { conn.inputStream } catch (_: Exception) { conn.errorStream }
        )
        HttpSupport.release(conn, fullyRead)
        val root = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            ?: throw MarvisAuthException("续期接口返回异常（HTTP $status）")
        val biz = root.str("code").toIntOrNull() ?: status
        val info = root.objOrNull("user_info") ?: root.objOrNull("data")
        val newAccess = info?.str("access_token")?.ifEmpty { null } ?: info?.str("accessToken")
        if (biz != 0 || newAccess.isNullOrBlank()) {
            throw MarvisAuthException(
                "续期失败（code=$biz）：${root.str("msg").ifEmpty { text.take(200) }}",
                code = biz,
                fatal = biz == -107 || biz == -101,
            )
        }
        val nextRefresh = info?.str("refresh_token")?.takeIf { it.isNotBlank() } ?: account.refreshToken
        return MarvisRefresh(
            accessToken = newAccess,
            refreshToken = nextRefresh,
            expiresAt = expiresAtOfJson(info, account.loginType, nowMillis()),
        )
    }

    fun fetchProfile(account: MarvisAccount, accessToken: String): Pair<String, String>? {
        val payload = JsonObject().apply {
            add("userInfo", JsonObject().apply {
                addProperty("openId", account.openid)
                addProperty("accessToken", accessToken)
                addProperty("refreshToken", account.refreshToken)
                addProperty("loginType", if (account.loginType == MarvisConstants.LoginType.WECHAT) "WX" else "QC")
                addProperty("guid", account.guid)
            })
        }.toString()
        val timestamp = nowMillis().toString()
        val nonce = (1000 + (Math.random() * 9000).toInt()).toString()
        val headers = mapOf(
            "Content-Type" to "application/json",
            "Accept" to "application/json",
            "Ual-Access-Businessid" to MarvisConstants.BUSINESS_ID,
            "Ual-Access-Timestamp" to timestamp,
            "Ual-Access-Nonce" to nonce,
            "Ual-Access-Signature" to signature(payload, timestamp, nonce),
        )
        return runCatching {
            val conn = HttpSupport.open(
                url = "${MarvisConstants.BASE}${MarvisConstants.USER_INFO_PATH}",
                method = "POST",
                headers = headers,
                body = payload,
                connectTimeoutMs = MarvisConstants.CONNECT_TIMEOUT_MS,
                readTimeoutMs = MarvisConstants.CONNECT_TIMEOUT_MS,
            )
            val (text, fullyRead) = HttpSupport.readLimitedTracked(
                try { conn.inputStream } catch (_: Exception) { conn.errorStream }
            )
            HttpSupport.release(conn, fullyRead)
            val root = JsonParser.parseString(text).asJsonObject
            if (root.str("ret").toIntOrNull() != 0) return@runCatching null
            val nickname = percentDecode(root.str("nick_name")).trim()
            if (nickname.isEmpty()) return@runCatching null
            nickname to percentDecode(root.str("head_img_url"))
        }.getOrNull()
    }

    fun wallet(account: MarvisAccount, accessToken: String): MarvisWallet {
        val payload = "{}"
        val conn = HttpSupport.open(
            url = "${MarvisConstants.BASE}${MarvisConstants.WALLET_PATH}",
            method = "POST",
            headers = businessHeaders(account, accessToken, payload),
            body = payload,
            connectTimeoutMs = MarvisConstants.CONNECT_TIMEOUT_MS,
            readTimeoutMs = MarvisConstants.CONNECT_TIMEOUT_MS,
        )
        val status = conn.responseCode
        val (text, fullyRead) = HttpSupport.readLimitedTracked(
            try { conn.inputStream } catch (_: Exception) { conn.errorStream }
        )
        HttpSupport.release(conn, fullyRead)
        if (status !in 200..299) throw MarvisAuthException("额度查询失败（HTTP $status）")
        val root = JsonParser.parseString(text).asJsonObject
        val biz = root.str("code").toIntOrNull() ?: 0
        if (biz != 0) {
            throw MarvisAuthException(
                "额度查询失败（code=$biz）：${root.str("msg").ifEmpty { text.take(200) }}",
                code = biz,
                fatal = biz == -107 || biz == -101,
            )
        }
        val data = root.objOrNull("data")
        val total = data?.str("total_tokens")?.toLongOrNull() ?: 0
        return MarvisWallet(
            total = total,
            used = data?.str("used_tokens")?.toLongOrNull() ?: 0,
            available = data?.str("avail_tokens")?.toLongOrNull() ?: 0,
            frozen = data?.str("frozen_tokens")?.toLongOrNull() ?: 0,
        )
    }

    /**
     * 模型网关请求头：`Ual-Access-*` + **SDK 按本次请求现签的 uskey 票据**。
     *
     * `model` 必须与请求体里的 `model` 一字不差，否则同样 4100404。
     */
    fun llmHeaders(account: MarvisAccount, accessToken: String, model: String, qimei36: String): Map<String, String> {
        val identity = MarvisConstants.RequestIdentity.fresh(model)
        val busInfo = identity.busInfo(account.openid)
        val ticket = ticketMinter.mint(qimei36, account.guid, busInfo)
        val ext = JsonObject().apply {
            addProperty("qimei36", qimei36)
            addProperty("osVersion", MarvisConstants.CLIENT_OS_VERSION)
            addProperty("guid", account.guid)
            addProperty("uskey", ticket)
            addProperty("nonce", identity.nonce)
            // ★ 新形状 agent_chat：reqScene 必须是 0，并带 clientPlatform / clientPlatformVersion（2026-12-23 对齐官方观测值）
            addProperty("reqScene", MarvisConstants.CHAT_REQ_SCENE)
            addProperty("taskType", "user")
            addProperty("clientVersion", MarvisConstants.CLIENT_AGENT_VERSION)
            addProperty("clientPlatform", MarvisConstants.CLIENT_PLATFORM)
            addProperty("clientPlatformVersion", MarvisConstants.CLIENT_PLATFORM_VERSION)
            addProperty("isIoa", false)
        }.toString()
        return mapOf(
            "Accept" to "application/json",
            "Content-Type" to "application/json",
            "User-Agent" to MarvisConstants.CLIENT_UA,
            "X-Stainless-Lang" to "python",
            "X-Stainless-Package-Version" to "2.32.0",
            "X-Stainless-OS" to "Windows",
            "X-Stainless-Arch" to "other:amd64",
            "X-Stainless-Runtime" to "CPython",
            "X-Stainless-Runtime-Version" to "3.11.9",
            "X-Stainless-Async" to "async:asyncio",
            "X-Stainless-Raw-Response" to "true",
            "Authorization" to "Bearer placeholder",
            "Ual-Access-Openid" to account.openid,
            "Ual-Access-Access-Token" to accessToken,
            "Ual-Access-Login-Type" to MarvisConstants.CHAT_LOGIN_TYPE,
            "Ual-Access-Guid" to account.guid,
            "Marvis-AgentTag" to identity.agentTag,
            "Marvis-Conversation-ID" to identity.conversationId,
            "Marvis-Response-ID" to identity.responseId,
            "Marvis-Scene" to identity.scene,
            "Marvis-Protocol-Version" to "1000",
            "Marvis-Nonce" to identity.nonce,
            "X-Device-GUID" to account.guid,
            // 新形状：Requestid 与 marvisResponseID 用同一个（参考实现：Ual-Access-Requestid = responseId）
            "Ual-Access-Requestid" to identity.responseId,
            "Ual-Access-MarvisExt" to ext,
        )
    }

    fun businessHeaders(account: MarvisAccount, accessToken: String, body: String): Map<String, String> {
        val timestamp = nowMillis().toString()
        val nonce = (1000 + (Math.random() * 9000).toInt()).toString()
        return mapOf(
            "Accept" to "*/*",
            "Content-Type" to "application/json; charset=utf-8",
            "User-Agent" to MarvisConstants.BROWSER_UA,
            "Ual-Access-Businessid" to MarvisConstants.BUSINESS_ID,
            "Ual-Access-Timestamp" to timestamp,
            "Ual-Access-Nonce" to nonce,
            "Ual-Access-Signature" to signature(body, timestamp, nonce),
            "Ual-Access-Guid" to account.guid,
            "Ual-Access-Access-Token" to accessToken,
            "Ual-Access-Login-Type" to account.loginType.code,
            "Ual-Access-Openid" to account.openid,
        )
    }

    private fun tokensFrom(
        openid: String,
        access: String,
        refresh: String,
        info: Map<String, String>,
        type: MarvisConstants.LoginType,
        guid: String,
    ): MarvisAccount {
        val nickname = info["nickname"]?.let(::percentDecode)?.takeIf { it.isNotBlank() }
            ?: info["nick_name"]?.let(::percentDecode)?.takeIf { it.isNotBlank() }.orEmpty()
        val avatar = info["head_img_url"]?.let(::percentDecode).orEmpty()
        return MarvisAccount(
            openid = openid,
            accessToken = access,
            refreshToken = refresh,
            expiresAt = expiresAtOf(info, type),
            loginType = MarvisConstants.LoginType.from(info["logintype"] ?: type.oauth),
            guid = guid,
            nickname = nickname,
            avatar = avatar,
        )
    }

    private fun tokensFrom(
        openid: String,
        access: String,
        refresh: String,
        info: JsonObject,
        type: MarvisConstants.LoginType,
        guid: String,
    ): MarvisAccount {
        val nickname = info.str("nick_name").ifEmpty { info.str("nickname") }
        val avatar = info.str("head_img_url").ifEmpty { info.str("avatar") }
        return MarvisAccount(
            openid = openid,
            accessToken = access,
            refreshToken = refresh,
            expiresAt = expiresAtOfJson(info, type, nowMillis()),
            loginType = type,
            guid = guid,
            nickname = nickname,
            avatar = avatar,
        )
    }

    companion object {
        private val RANDOM = SecureRandom()
        private const val LOGIN_USKEY_BYTES = 393

        private fun randomLoginUskey(): String {
            val bytes = ByteArray(LOGIN_USKEY_BYTES)
            RANDOM.nextBytes(bytes)
            return java.util.Base64.getEncoder().encodeToString(bytes)
        }

        fun encode(value: String): String =
            URLEncoder.encode(value, "UTF-8").replace("+", "%20")

        /** Cookie 里的值是百分号编码；只解 %XX，不把 `+` 当空格。 */
        fun percentDecode(value: String): String = runCatching {
            URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
        }.getOrDefault(value)

        fun parseSetCookies(lines: List<String>): Map<String, String> {
            val jar = LinkedHashMap<String, String>()
            for (line in lines) {
                val parts = line.split(Regex(",(?=\\s*[^;=]+=)"))
                for (part in parts) {
                    val pair = part.substringBefore(';').trim()
                    val index = pair.indexOf('=')
                    if (index <= 0) continue
                    val name = pair.substring(0, index).trim()
                    val value = pair.substring(index + 1).trim()
                    if (name.isNotEmpty() && !jar.containsKey(name)) jar[name] = value
                }
            }
            return jar
        }

        fun signature(query: String, timestamp: String, nonce: String): String {
            val raw = query + timestamp + MarvisConstants.ACCESS_KEY + nonce
            return MessageDigest.getInstance("MD5")
                .digest(raw.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }

        fun expiresAtOf(info: Map<String, String>, type: MarvisConstants.LoginType, now: Long = System.currentTimeMillis()): Long {
            val abs = info["access_token_expire_time"]?.toLongOrNull() ?: 0L
            if (abs > 0) return if (abs > 1_000_000_000_000L) abs else abs * 1000
            val relative = info["expires_in"]?.toLongOrNull() ?: 0L
            if (relative > 0) return now + relative * 1000
            return now + fallbackTtl(type)
        }

        fun expiresAtOfJson(info: JsonObject?, type: MarvisConstants.LoginType, now: Long = System.currentTimeMillis()): Long {
            val abs = info?.str("access_token_expire_time")?.toLongOrNull() ?: 0L
            if (abs > 0) return if (abs > 1_000_000_000_000L) abs else abs * 1000
            val relative = info?.str("expires_in")?.toLongOrNull() ?: 0L
            if (relative > 0) return now + relative * 1000
            return now + fallbackTtl(type)
        }

        fun fallbackTtl(type: MarvisConstants.LoginType): Long =
            if (type == MarvisConstants.LoginType.WECHAT) 2 * 60 * 60 * 1000L else 30L * 24 * 60 * 60 * 1000

        /** 从回调链接/粘贴内容里抠授权码：完整回调地址 / `code=xxx` / 裸 code / JSON。 */
        fun extractCode(input: String?): String? {
            val text = input?.trim().orEmpty()
            if (text.isEmpty()) return null
            Regex("(?:^|[?&])code=([^&\\s#]+)").find(text)?.let { return percentDecode(it.groupValues[1]) }
            if (text.startsWith("{")) {
                runCatching {
                    val root = JsonParser.parseString(text).asJsonObject
                    val code = root.str("code").ifEmpty { root.objOrNull("user_info")?.str("code").orEmpty() }
                    if (code.isNotBlank() && code.length > 4) return code
                }
            }
            if (Regex("^[A-Za-z0-9_-]{8,}$").matches(text)) return text
            return null
        }

        fun stateOf(url: String?): String? {
            val text = url.orEmpty()
            Regex("[?&]state=([^&\\s#]+)").find(text)?.let { return percentDecode(it.groupValues[1]) }
            return null
        }

        private fun loginError(code: Int, msg: String): String = when (code) {
            -109 -> "登录失败（-109）：请求参数未通过校验，通常是设备标识缺失。请重试。"
            -107 -> "登录失败（-107）：授权码无效、已过期或已被使用。请重新登录。"
            else -> "登录失败（code=$code）：$msg"
        }
    }
}
