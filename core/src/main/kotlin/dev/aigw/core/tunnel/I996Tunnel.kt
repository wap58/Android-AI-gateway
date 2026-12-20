package dev.aigw.core.tunnel

import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.jcraft.jsch.UserInfo
import dev.aigw.core.util.HttpSupport
import java.util.Properties

/**
 * i996 内网穿透客户端（免费号协议：SSH -R，用户名 = Token，认证 = none）。
 *
 * 流程（2026-12-20 实测）：
 * 1. `POST https 域名 api.i996.me/sys-auth`（`ClothoVersion: v2`，`Authorization: <token>`）
 *    → 返回 `ClothoBroadcast<公网域名>|<内网地址>`；403 表示 Token 无效。
 * 2. `ssh -p 8222 <token>@i996.me`，`PreferredAuthentications=none`；
 *    `setPortForwardingR("0:127.0.0.1:<本地端口>")` → 服务端随机分配端口（返回值）。
 * 3. 公网入口固定走 https 443（公网域名），分配端口不用暴露给用户。
 * 4. 断线自动重连（2s 起步指数退避，120s 封顶）；[stop] 后不再重连。
 */
class I996Tunnel(
    private val log: (String) -> Unit = {},
) {
    enum class Phase { STOPPED, CONNECTING, CONNECTED, FAILED }

    data class Status(
        val phase: Phase = Phase.STOPPED,
        /** 公网访问基址（形如「https 域名 + /v1」）；未连上时为空。 */
        val publicUrl: String = "",
        /** 服务端分配的转发端口（仅诊断用）。 */
        val remotePort: Int = 0,
        val message: String = "",
    ) {
        val connected: Boolean get() = phase == Phase.CONNECTED
        val active: Boolean get() = phase == Phase.CONNECTING || phase == Phase.CONNECTED
    }

    @Volatile
    private var status = Status()

    /** 状态变化回调（在后台线程触发，UI 侧自己切主线程）。 */
    @Volatile
    var onStatus: ((Status) -> Unit)? = null

    @Volatile
    private var worker: Thread? = null

    @Volatile
    private var running = false

    /** 每次 start/stop 都 +1：worker 线程只在自己那一代仍有效时才继续，避免 stop 后立刻 start 出现双连接。 */
    @Volatile
    private var generation = 0L

    @Volatile
    private var session: Session? = null

    fun status(): Status = status

    private fun update(next: Status) {
        status = next
        runCatching { onStatus?.invoke(next) }
    }

    /** 启动（幂等；已在运行则忽略）。 */
    @Synchronized
    fun start(token: String, localPort: Int) {
        if (running) return
        val trimmed = token.trim()
        if (trimmed.isEmpty()) {
            update(Status(Phase.FAILED, message = "请先填写 Token"))
            return
        }
        running = true
        val gen = ++generation
        update(Status(Phase.CONNECTING, message = "正在连接"))
        worker = Thread({ runLoop(trimmed, localPort, gen) }, "i996-tunnel").apply {
            isDaemon = true
            start()
        }
    }

    /** 停止并断开（不等待）。 */
    @Synchronized
    fun stop() {
        running = false
        generation++
        runCatching { session?.disconnect() }
        session = null
        worker?.interrupt()
        worker = null
        update(Status(Phase.STOPPED))
    }

    /** 同步 stop 后等线程收尾（测试/切换配置用）。 */
    fun stopAndJoin(timeoutMs: Long = 2000) {
        val t = worker
        stop()
        runCatching { t?.join(timeoutMs) }
    }

    /** 更换 Token/端口时重启。 */
    fun restart(token: String, localPort: Int) {
        stopAndJoin()
        start(token, localPort)
    }

    private fun runLoop(token: String, localPort: Int, gen: Long) {
        val alive: () -> Boolean = { running && generation == gen }
        var backoff = 2000L
        while (alive()) {
            try {
                val host = queryPublicHost(token, gen)
                if (!alive()) break
                if (host == null) {
                    // 403 已在 queryPublicHost 里置 FAILED 并停掉 running；其它失败走退避重试
                    if (!running) break
                    throw IllegalStateException("i996 sys-auth 未返回公网域名")
                }
                val pair = connect(token, localPort)
                val s = pair.first
                if (!alive()) {
                    runCatching { s.disconnect() }
                    break
                }
                session = s
                backoff = 2000L
                update(
                    Status(
                        phase = Phase.CONNECTED,
                        publicUrl = "https://$host/v1",
                        remotePort = pair.second,
                        message = "已连接",
                    ),
                )
                log("i996 穿透已连接：https://$host/v1 → 127.0.0.1:$localPort（分配端口 ${pair.second}）")
                // 阻塞等断线
                while (alive() && s.isConnected) {
                    Thread.sleep(1000)
                }
                if (!alive()) break
                runCatching { s.disconnect() }
                session = null
                update(Status(Phase.CONNECTING, message = "连接已断开，正在重连"))
            } catch (e: InterruptedException) {
                break
            } catch (e: Throwable) {
                if (!alive()) break
                val msg = e.message ?: e.javaClass.simpleName
                log("i996 穿透连接失败：$msg")
                update(Status(Phase.CONNECTING, message = "连接失败：$msg（${backoff / 1000} 秒后重试）"))
            }
            try {
                Thread.sleep(backoff)
            } catch (e: InterruptedException) {
                break
            }
            backoff = (backoff * 2).coerceAtMost(120_000L)
        }
        // 只有本代仍有效才收尾（已被新 start 接管的线程不得把状态覆写成 STOPPED）
        if (generation == gen && status.phase != Phase.FAILED) update(Status(Phase.STOPPED))
    }

    /** 取账号的公网域名（失败返回 null；403 时置 FAILED 并停 running）。 */
    private fun queryPublicHost(token: String, gen: Long): String? {
        val conn = HttpSupport.open(
            url = "https://api.i996.me/sys-auth",
            method = "POST",
            headers = mapOf(
                "Authorization" to token,
                "ClothoVersion" to "v2",
            ),
            body = "",
            connectTimeoutMs = 10_000,
            readTimeoutMs = 10_000,
        )
        val body = try {
            val code = conn.responseCode
            val text = HttpSupport.readBody(conn)
            if (code == 403) {
                // 只有本代仍是当前代时才停：已被 stop/restart 换掉的旧线程不得关掉新连接
                if (generation == gen) {
                    update(Status(Phase.FAILED, message = "Token 无效（i996 校验 403）"))
                    running = false
                }
                return null
            }
            if (code !in 200..299) return null
            text
        } finally {
            runCatching { conn.disconnect() }
        }
        // 形如 ClothoBroadcastwapu.i996.me|127.0.0.1:8877
        val idx = body.indexOf("ClothoBroadcast")
        if (idx < 0) return null
        val pair = body.substring(idx + "ClothoBroadcast".length)
        val host = pair.substringBefore('|').trim()
        return host.takeIf { it.isNotEmpty() && it.contains('.') }
    }

    /** 建 SSH 会话并设置反向转发；返回（会话, 服务端分配端口）。 */
    private fun connect(token: String, localPort: Int): Pair<Session, Int> {
        val jsch = JSch()
        // 只连 i996.me：不维护 known_hosts，直接信任当前主机密钥
        runCatching { jsch.setHostKeyRepository(TrustAnyHostKey) }
        val s = jsch.getSession(token, I996Settings.HOST, I996Settings.SSH_PORT)
        val cfg = Properties()
        cfg.setProperty("StrictHostKeyChecking", "no")
        cfg.setProperty("PreferredAuthentications", "none")
        s.setConfig(cfg)
        s.connect(15_000)
        if (!s.isConnected) throw IllegalStateException("SSH 未连接")
        // "0" = 让服务端分配端口；返回值就是分配到的端口。
        // 分配失败必须断开这个 Session，否则每轮重试都会挂一条僵尸 SSH 连接。
        val allocated = try {
            s.setPortForwardingR("0:127.0.0.1:$localPort")
        } catch (e: Throwable) {
            runCatching { s.disconnect() }
            throw e
        }
        s.setServerAliveInterval(10_000)
        s.setServerAliveCountMax(3)
        return s to allocated
    }

    /** 不校验主机密钥：这个隧道只连 i996.me，接受其当前密钥。 */
    private object TrustAnyHostKey : HostKeyRepository {
        override fun check(host: String?, key: ByteArray?): Int = HostKeyRepository.OK
        override fun add(hostkey: HostKey?, ui: UserInfo?) {}
        override fun remove(host: String?, type: String?) {}
        override fun remove(host: String?, type: String?, key: ByteArray?) {}
        override fun getKnownHostsRepositoryID(): String = "i996-trust-any"
        override fun getHostKey(): Array<HostKey> = emptyArray()
        override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
    }
}
