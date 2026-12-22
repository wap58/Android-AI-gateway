package dev.aigw.core.provider.loomy

import java.security.MessageDigest

/**
 * Loomy 2.0 客户端身份：每个安装实例固定的设备 id。
 *
 * 官方 2.0 客户端每次模型请求都带 `X-Loomy-Device-ID`（`desktop-<uuid>`，安装时生成一次之后不变）。
 * 网关没有安装实例，这里按账号从 uid 派生一个稳定值：同一账号每次请求看起来都是同一台安装。
 * 派生算法同官方 device-id-store：从 sha256 摘要取 uuid v4（版本位 4、变体位 10b）。
 */
object LoomyIdentity {

    /** 账号 uid → 该账号固定的 `desktop-<uuid>`；uid 为空时返回 null（不发该头）。 */
    fun deviceIdFor(uid: String): String? {
        val who = uid.trim()
        if (who.isEmpty()) return null
        val h = MessageDigest.getInstance("SHA-256")
            .digest(("loomy-device:$who").toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val variant = ((h[16].digitToInt() and 0x3) or 0x8).toString(16)
        return "desktop-${h.substring(0, 8)}-${h.substring(8, 12)}-4${h.substring(13, 16)}" +
            "-$variant${h.substring(17, 20)}-${h.substring(20, 32)}"
    }
}
