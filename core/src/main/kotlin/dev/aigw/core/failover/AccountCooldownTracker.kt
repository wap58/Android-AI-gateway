package dev.aigw.core.failover

import java.util.concurrent.ConcurrentHashMap

/**
 * 账号级风控冷却表。
 *
 * 有些上游错误是**账号级**的：Marvis `4100404`「请求被风控拦截」就是。
 * 上游按「账号 + 设备指纹 + 出口 IP」做判定，同一账号换 uskey、重发同一请求都不会解除，
 * 还会因为连续请求把风控坐实（参考实现 `mod1900/marvis-gateway` 的实测结论：
 * 刚恢复时连续压测容易再次触发风控）。
 *
 * 所以按 `providerId/uid` 记一段冷却：冷却期内**选号跳过该账号**（有别的号就自动用它），
 * 到期自然恢复；冷却结束后第一次成功会提前清除。
 *
 * 仅内存：冷却本就是瞬态状态，重启即清空（参考实现相同）。
 */
class AccountCooldownTracker(
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    /** 键：`providerId/uid`；值：冷却截止毫秒。 */
    private val until = ConcurrentHashMap<String, Long>()

    private fun key(providerId: String, uid: String) = "$providerId/$uid"

    /** 该账号是否在冷却中；到期项顺手清掉。 */
    fun isCooling(providerId: String, uid: String): Boolean = remainingMs(providerId, uid) > 0L

    /** 剩余冷却毫秒数；不在冷却返回 0。 */
    fun remainingMs(providerId: String, uid: String): Long {
        val k = key(providerId, uid)
        val deadline = until[k] ?: return 0L
        val left = deadline - nowMillis()
        if (left <= 0L) {
            until.remove(k, deadline)
            return 0L
        }
        return left
    }

    /** 标记冷却 [durationMs] 毫秒（<=0 不记，由调用方给配置值）。 */
    fun markCooling(providerId: String, uid: String, durationMs: Long) {
        if (durationMs <= 0) return
        val k = key(providerId, uid)
        val deadline = nowMillis() + durationMs
        // 取较大值：不要用一次较短的新冷却覆盖掉剩余的较长冷却
        until.merge(k, deadline) { old, new -> if (new > old) new else old }
    }

    /** 成功一次即解除该账号的冷却（上游已放行）。 */
    fun clear(providerId: String, uid: String) {
        until.remove(key(providerId, uid))
    }

    /** 当前仍在冷却中的条目：`providerId/uid` → 剩余毫秒。供界面/日志展示。 */
    fun snapshot(): Map<String, Long> {
        val now = nowMillis()
        val out = LinkedHashMap<String, Long>()
        for ((k, deadline) in until) {
            val left = deadline - now
            if (left > 0L) out[k] = left else until.remove(k, deadline)
        }
        return out
    }
}
