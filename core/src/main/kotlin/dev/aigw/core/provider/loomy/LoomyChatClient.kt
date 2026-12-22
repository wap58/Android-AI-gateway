package dev.aigw.core.provider.loomy

/**
 * 对话客户端。
 *
 * 上游 `/api/v1/chat/completions` **本身就是 OpenAI 兼容协议**（官方客户端的
 * `@ai-sdk/openai-compatible` provider 直连它），所以网关这一层只做：
 * 换账号 → 补认证/追踪头 → 转发 → 原样回传 SSE。
 *
 * 认证走裸 `token` 头（session），同时按官方客户端再带一个 `Authorization: Bearer`。
 */
class LoomyChatClient(
    private val apiBase: String = LoomyConstants.API_BASE,
    private val clientVersion: String = LoomyConstants.CLIENT_VERSION,
) {

    /** 发起一次流式对话，返回尚未读取的连接。 */
    fun openStream(account: LoomyAccount, body: String): LoomyStreamCall {
        val msgId = "msg-${LoomyTrace.newUuid()}"
        val headers = buildMap {
            put("Accept", "application/json")
            // 必须带 charset=utf-8：上游对无 charset 的 body 按 GBK 解码 → 中文乱码。
            put("Content-Type", LoomyConstants.JSON_CHARSET_CONTENT_TYPE)
            put("Authorization", "Bearer ${account.session}")
            put(LoomyConstants.TOKEN_HEADER, account.session)
            put(LoomyConstants.TRACEPARENT_HEADER, LoomyTrace.newTraceparent())
            // Loomy 2.0 客户端身份头（2026-12-03 起不带身份头的 chat 请求不再得到回复）
            put(LoomyConstants.CLIENT_ID_HEADER, LoomyConstants.CLIENT_ID_VALUE)
            put(LoomyConstants.KERNEL_HEADER, LoomyConstants.KERNEL_VALUE)
            LoomyIdentity.deviceIdFor(account.uid)?.let { put(LoomyConstants.DEVICE_ID_HEADER, it) }
            // `invokeorigin` 区分用户主动/后台子调用
            put(LoomyConstants.INVOKE_ORIGIN_HEADER, "user")
            // chatid / msgid 每请求唯一（稳定的 chatid 配新 msgid 会被上游当成重放 → 偶发 409）
            put(LoomyConstants.CHAT_ID_HEADER, "chat-${LoomyTrace.newUuid()}")
            put(LoomyConstants.MESSAGE_ID_HEADER, msgId)
            put(LoomyConstants.TURN_ID_HEADER, msgId)
        }
        return openStreamCall("$apiBase${LoomyConstants.PATH_CHAT_COMPLETIONS}", headers, body)
    }
}
