package dev.aigw.core.tunnel

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.core.store.KeyValueStore
import dev.aigw.core.util.stringOrNull

/**
 * 内网穿透（i996.me）配置。
 *
 * 协议（2026-12-20 实测）：
 * - 免费号走 SSH 反向转发：`ssh -p 8222 <token>@i996.me -R 0:127.0.0.1:<网关端口>`，
 *   用户名就是 token，认证方式 `none`；服务端每次分配一个随机端口，
 *   公网入口固定走 `https 域名 <账号域名>.i996.me`（443），不用管分配端口。
 * - VIP 才支持 mux（8225）/ 客户端方式，免费号连上会被拒（`not vip`）。
 */
data class I996Settings(
    /** 是否开启内网穿透（开关状态；App 重启后不自动重连，用户点开关才连）。 */
    val enabled: Boolean = false,
    /** 公众号拿到的 Token（同时是 SSH 用户名）。 */
    val token: String = "",
    /** 要暴露的本机端口；0 表示用网关当前监听端口。 */
    val localPort: Int = 0,
) {
    fun toJson(): JsonObject = JsonObject().apply {
        addProperty("enabled", enabled)
        addProperty("token", token)
        addProperty("localPort", localPort)
    }

    companion object {
        const val STORE_KEY = "settings/i996.json"
        const val HOST = "i996.me"
        const val SSH_PORT = 8222

        fun fromJson(raw: String?): I996Settings {
            if (raw.isNullOrBlank()) return I996Settings()
            val obj = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull()
                ?: return I996Settings()
            return I996Settings(
                enabled = obj.get("enabled")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false,
                token = obj.stringOrNull("token").orEmpty(),
                localPort = (obj.get("localPort")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0)
                    .coerceIn(0, 65535),
            )
        }

        fun load(store: KeyValueStore): I996Settings = fromJson(store.read(STORE_KEY))
    }
}
