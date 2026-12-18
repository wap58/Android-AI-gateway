package dev.aigw.core.provider.doubaowork

import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * 豆包工作凭证：一份 Cookie + 设备标识。
 *
 * 用户粘贴形态（宽容处理）：
 * - 裸 cookie 串：`sessionid=xxx; sessionid_ss=xxx`
 * - JSON：`{"cookie":"…","deviceId":"…","webId":"…"}`（从 doubaowork2api 导出的账号文件也认）
 *
 * `device_id` / `web_id` 缺省时可以在首次请求时向 `/alice/user/launch` 补齐
 * （官方启动接口会回 `data.config.web_id`）。
 */
internal data class DoubaoWorkCredential(
    /** 完整 Cookie 头。 */
    val cookie: String,
    val deviceId: String = "",
    val webId: String = "",
    val clientVersion: String = "",
    val userAgent: String = "",
    /** 展示名（备注）。 */
    val nickname: String = "",
    /** 稳定标识：sessionid 哈希前 24 位。 */
    val accountId: String = "",
) {

    /** pass token（CSRF 头用）。 */
    val csrfToken: String
        get() = cookieValue("passport_csrf_token").ifEmpty { cookieValue("passport_csrf_token_default") }

    /** 从 Cookie 里取某个键的值（大小写不敏感匹配）。 */
    fun cookieValue(name: String): String {
        for (seg in cookie.split(';')) {
            val i = seg.indexOf('=')
            if (i <= 0) continue
            if (seg.substring(0, i).trim().equals(name, ignoreCase = true)) {
                return seg.substring(i + 1).trim()
            }
        }
        return ""
    }

    /** 有 `sessionid` 或 `sessionid_ss` 才算有登录态。 */
    val hasSession: Boolean
        get() = cookieValue("sessionid").isNotEmpty() || cookieValue("sessionid_ss").isNotEmpty()

    /** 补齐设备标识后的副本（launch 回填）。 */
    fun withDevice(deviceId: String): DoubaoWorkCredential {
        val d = deviceId.trim()
        if (d.isEmpty()) return this
        return copy(
            deviceId = if (this.deviceId.isEmpty()) d else this.deviceId,
            webId = if (this.webId.isEmpty()) d else this.webId,
        )
    }

    companion object {

        fun parse(raw: String): DoubaoWorkCredential? {
            val text = raw.trim()
            if (text.isEmpty()) return null
            // JSON 形态
            if (text.startsWith("{")) {
                val o = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
                if (o != null) return fromJson(o)
            }
            // 裸 cookie 串
            return fromCookie(text)
        }

        private fun fromJson(o: JsonObject): DoubaoWorkCredential? {
            val cookie = o.str("cookie").ifEmpty { o.str("cookieHeader") }
                .ifEmpty { o.str("cookie_string") }
                .ifEmpty {
                    // cookies 可能是对象 {name: value}
                    val c = o.get("cookies")?.takeIf { it.isJsonObject }?.asJsonObject
                    if (c != null) c.entrySet().joinToString("; ") { "${it.key}=${it.value.asString}" } else ""
                }
            if (cookie.isEmpty()) return null
            val cred = fromCookie(cookie) ?: return null
            val deviceId = o.str("deviceId").ifEmpty { o.str("device_id") }
                .ifEmpty { o.str("tea_uuid") }.ifEmpty { o.str("user_unique_id") }
            val webId = o.str("webId").ifEmpty { o.str("web_id") }
            return cred.copy(
                deviceId = deviceId.ifEmpty { cred.deviceId },
                webId = webId.ifEmpty { cred.webId },
                clientVersion = o.str("clientVersion").ifEmpty { o.str("client_version") },
                userAgent = o.str("userAgent").ifEmpty { o.str("user_agent") },
                nickname = o.str("name").ifEmpty { o.str("remark") },
            )
        }

        private fun fromCookie(raw: String): DoubaoWorkCredential? {
            val cookie = raw.trim()
            // 允许只贴 sessionid 的值（无 `=`）
            val withName = if (cookie.contains("=")) cookie else "sessionid=$cookie"
            val cred = DoubaoWorkCredential(cookie = withName)
            if (!cred.hasSession) return null
            val session = cred.cookieValue("sessionid").ifEmpty { cred.cookieValue("sessionid_ss") }
            return cred.copy(
                deviceId = cred.cookieValue("device_id").ifEmpty { cred.cookieValue("tea_uuid") },
                webId = cred.cookieValue("web_id"),
                accountId = "db_" + sha1Hex(session).take(24),
            )
        }

        private fun sha1Hex(s: String): String {
            val d = java.security.MessageDigest.getInstance("SHA-1").digest(s.toByteArray(Charsets.UTF_8))
            return d.joinToString("") { "%02x".format(it) }
        }
    }
}

private fun JsonObject.str(key: String): String = runCatching {
    get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString.orEmpty()
}.getOrDefault("")
