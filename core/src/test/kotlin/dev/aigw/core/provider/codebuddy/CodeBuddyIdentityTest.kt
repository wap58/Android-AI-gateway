package dev.aigw.core.provider.codebuddy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 国内版「出站身份」三选一（workbuddy / vscode / cli）—— 对齐 workbuddy2api-hub 的
 * `wb_identity.build_identity_headers` 三个分支。
 *
 * 2026-12-31 社区实测：CN 账号被批量 12153 吊销，三种身份里只有 vscode 没被牵连
 * （hub #199 / #301 / #305）。
 */
class CodeBuddyIdentityTest {

    private val credCls = Class.forName("dev.aigw.core.provider.codebuddy.CodeBuddyProvider\$Credential")
    private val ctor = credCls.declaredConstructors.first().apply { isAccessible = true }

    private fun cred(enterprise: String = "") =
        ctor.newInstance("tok", "rt", 0L, "www.codebuddy.cn", "uid-12345678", enterprise, "nick")

    private fun provider(identity: String) = CodeBuddyProvider(
        region = { CodeBuddyProvider.REGION_CN },
        identityProvider = { identity },
    )

    @Suppress("UNCHECKED_CAST")
    private fun chatHeaders(p: CodeBuddyProvider, c: Any, body: String? = null): Map<String, String> {
        val m = CodeBuddyProvider::class.java.getDeclaredMethod(
            "chatHeaders", credCls, String::class.java,
        ).apply { isAccessible = true }
        return m.invoke(p, c, body) as Map<String, String>
    }

    private fun body() = """{"model":"deepseek-v4.1-flash","messages":[{"role":"user","content":"hi"}]}"""

    @Test
    fun `vscode 身份的头族对齐官方扩展`() {
        val h = chatHeaders(provider(CodeBuddyProvider.IDENTITY_VSCODE), cred(), body())
        assertEquals("VSCode/1.151.1 CodeBuddy/5.1.46889733", h["User-Agent"])
        assertEquals("VSCode", h["X-IDE-Type"])
        assertEquals("VSCode", h["X-IDE-Name"])
        assertEquals("1.151.1", h["X-IDE-Version"])
        assertEquals("5.1.46889733", h["X-Product-Version"])
        assertEquals("production", h["X-Env-ID"])
        assertEquals("craft", h["X-Agent-Intent"])
        assertEquals("main", h["X-Agent-Type"])
        assertEquals("www.workbuddy.cn", h["X-Domain"])
        assertEquals("https://www.workbuddy.cn", h["Origin"])
        // 官方 vscode：X-Request-ID == X-Conversation-Request-ID，会话 id 每请求 32hex
        assertEquals(h["X-Conversation-Request-ID"], h["X-Request-ID"])
        assertEquals(32, h.getValue("X-Conversation-ID").length)
        assertTrue(h.getValue("X-Conversation-ID").all { it.isLetterOrDigit() })
        // b3 四段带 parent，无 traceparent
        assertEquals("1", h["X-B3-Sampled"])
        assertTrue(h.getValue("b3").split("-").size == 4, "b3 应为四段：${h["b3"]}")
        assertEquals(h["X-B3-TraceId"], h.getValue("b3").split("-")[0])
        assertEquals(h["X-B3-ParentSpanId"], h.getValue("b3").split("-")[3])
        assertNull(h["traceparent"], "vscode 官方不发 traceparent")
        // chat 请求体 gzip
        assertEquals("gzip", h["Content-Encoding"])
        // 非企业号带 X-Device-Token-Error 占位（token || error 二选一）
        assertEquals("sdk_not_initialized", h["X-Device-Token-Error"])
        // 没有 WorkBuddy 那套指纹
        assertNull(h["x-stainless-os"])
        assertNull(h["X-Agent-Purpose"])
        assertNull(h["X-Root-Request-ID"])
    }

    @Test
    fun `vscode 身份的 X-Model-ID 只在 chat 请求上带`() {
        val withBody = chatHeaders(provider(CodeBuddyProvider.IDENTITY_VSCODE), cred(), body())
        assertEquals("deepseek-v4.1-flash", withBody["X-Model-ID"])
        assertTrue(withBody.containsKey("monitor_promptPrepareStartTime"))
        // 没 body（目录 GET）时不带 gzip / X-Model-ID
        val noBody = chatHeaders(provider(CodeBuddyProvider.IDENTITY_VSCODE), cred(), null)
        assertNull(noBody["Content-Encoding"])
        assertNull(noBody["X-Model-ID"])
    }

    @Test
    fun `cli 身份的头族对齐官方 CLI`() {
        val h = chatHeaders(provider(CodeBuddyProvider.IDENTITY_CLI), cred(), body())
        assertEquals("CLI/2.192.0 CodeBuddy/2.192.0", h["User-Agent"])
        assertEquals("CLI", h["X-IDE-Type"])
        assertEquals("2.192.0", h["X-IDE-Version"])
        assertEquals("agent-cli", h["X-Agent-Core"])
        assertEquals("other", h["X-Agent-Runtime"])
        assertEquals("www.codebuddy.cn", h["X-Domain"])
        assertEquals("7.39.0", h["x-stainless-package-version"])
        assertEquals("v22.21.1", h["x-stainless-runtime-version"])
        assertEquals("false", h["X-Private-Data"], "个人号 false（企业号 true）")
        assertEquals(h["X-Conversation-Request-ID"], h["X-Root-Request-ID"])
        assertEquals("gzip", h["Content-Encoding"])
    }

    @Test
    fun `default 身份（workbuddy）保持不变`() {
        val h = chatHeaders(provider(CodeBuddyProvider.IDENTITY_WORKBUDDY), cred(), body())
        assertEquals("WorkBuddy/5.5.6 WorkBuddy/5.5.6 CLI/2.137.1", h["User-Agent"])
        assertEquals("WorkBuddy", h["X-IDE-Type"])
        assertEquals("www.codebuddy.cn", h["X-Domain"])
        assertNull(h["Content-Encoding"])
        assertNull(h["X-Device-Token-Error"])
    }

    @Test
    fun `身份只影响国内版（国际版仍走原逻辑）`() {
        val globalCred = ctor.newInstance("tok", "rt", 0L, "www.workbuddy.ai", "uid-12345678", "", "nick")
        val h = chatHeaders(provider(CodeBuddyProvider.IDENTITY_VSCODE), globalCred, body())
        assertEquals("CLI/2.63.2 CodeBuddy/2.63.2", h["User-Agent"])
        assertNotEquals("VSCode", h["X-IDE-Type"])
    }

    @Test
    fun `未知身份值回退默认（vscode）`() {
        val h = chatHeaders(provider("bogus"), cred(), body())
        assertEquals("VSCode", h["X-IDE-Type"])
    }

    @Test
    fun `默认身份是 vscode`() {
        val p = CodeBuddyProvider(region = { CodeBuddyProvider.REGION_CN })
        val h = chatHeaders(p, cred(), body())
        assertEquals("VSCode/1.151.1 CodeBuddy/5.1.46889733", h["User-Agent"])
    }
}
