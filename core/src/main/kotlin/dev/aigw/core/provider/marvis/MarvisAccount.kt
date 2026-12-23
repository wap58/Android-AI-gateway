package dev.aigw.core.provider.marvis

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.core.util.str

/**
 * Marvis 账号凭证（存在 [dev.aigw.core.provider.ProviderAccount.secret] 的 JSON 里）。
 *
 * 登录时产出；`guid` 是每账号独立的客户端实例 ID（上游把登录态绑在 guid 上，
 * 多账号共用同一 guid 会互相顶号）。
 */
data class MarvisAccount(
    val openid: String,
    val accessToken: String,
    val refreshToken: String,
    val expiresAt: Long,
    val loginType: MarvisConstants.LoginType,
    val guid: String,
    val nickname: String = "",
    val avatar: String = "",
    /** 设备代号：被风控后 +1 换一台「设备」（换 MAC → 换 qimei36）。 */
    val epoch: Int = 0,
    /** 每个账号的 qimei36 缓存（申请一次后固定）。 */
    val qimei36: String = "",
    /**
     * 用户从**官方客户端**取得的真设备指纹（36 位十六进制）。
     *
     * 上游 2026-11-18 起只认官方 Beacon SDK 算出的指纹，第三方脚本向 snowflake 申请的
     * 一律 4100404（2026-12-23 对照结论：形状和指纹缺一不可）。非空时优先于 [qimei36]。
     */
    val officialQimei36: String = "",
) {
    fun withOfficialQimei(value: String): MarvisAccount = copy(officialQimei36 = value)
    fun withTokens(access: String, refresh: String, expires: Long): MarvisAccount =
        copy(accessToken = access, refreshToken = refresh, expiresAt = expires)

    fun withQimei(value: String): MarvisAccount = copy(qimei36 = value)

    fun withEpoch(value: Int): MarvisAccount = copy(epoch = value, qimei36 = "")

    fun maskedOpenid(): String =
        if (openid.length <= 10) openid else openid.take(4) + "…" + openid.takeLast(4)

    fun toJson(): String = JsonObject().apply {
        addProperty("openid", openid)
        addProperty("accessToken", accessToken)
        addProperty("refreshToken", refreshToken)
        addProperty("expiresAt", expiresAt)
        addProperty("loginType", loginType.name)
        addProperty("guid", guid)
        addProperty("nickname", nickname)
        addProperty("avatar", avatar)
        addProperty("epoch", epoch)
        addProperty("qimei36", qimei36)
        if (officialQimei36.isNotEmpty()) addProperty("officialQimei36", officialQimei36)
    }.toString()

    companion object {
        fun parse(raw: String): MarvisAccount? {
            val o = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull() ?: return null
            val openid = o.str("openid")
            val access = o.str("accessToken")
            if (openid.isEmpty() || access.isEmpty()) return null
            return MarvisAccount(
                openid = openid,
                accessToken = access,
                refreshToken = o.str("refreshToken"),
                expiresAt = runCatching { o.get("expiresAt").asLong }.getOrDefault(0L),
                loginType = MarvisConstants.LoginType.from(o.str("loginType")),
                guid = o.str("guid"),
                nickname = o.str("nickname"),
                avatar = o.str("avatar"),
                epoch = runCatching { o.get("epoch").asInt }.getOrDefault(0),
                qimei36 = o.str("qimei36"),
                officialQimei36 = o.str("officialQimei36"),
            )
        }

        fun uidOf(openid: String): String = "mv_" + openid.takeLast(12)

        fun normalizeLoginType(raw: String): MarvisConstants.LoginType =
            if (raw.trim().equals("wx", true) || raw.trim().equals("wechat", true)) {
                MarvisConstants.LoginType.WECHAT
            } else {
                MarvisConstants.LoginType.QQ
            }
    }
}
