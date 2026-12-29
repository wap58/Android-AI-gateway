package dev.aigw.core.failover

/**
 * 账号级风控暂停（Marvis `4100404`）—— **按账号键**，不是全局。
 *
 * 2026-12-24 的新规则：一枚 qimei36 只能给一个账号用（一码一号）。同一个码给多个账号用
 * 立马被上游封；被封的码只影响用它那个账号，所以暂停必须按「账号」记，不能连坐别的号。
 *
 * 对照 magpie-marvis 0.2.71 的实测（`src/marvis/cooldown.mjs`）：
 * 4100404 是**按设备指纹/出口 IP** 判的；命中后停手不试（越试越坐实），退避梯子
 * 10 → 20 → 40 → 80 → 120 分钟封顶；一次成功（200）即清零轮次；重启后保留（写进 store）。
 */
class RiskPauseTracker(
    private val store: dev.aigw.core.store.KeyValueStore,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private val prefix = "failover/riskpause/"

    /** 退避表（毫秒）。 */
    private val backoffMs = longArrayOf(10, 20, 40, 80, 120).map { it * 60_000L }

    private fun keyUntil(key: String) = "$prefix${encode(key)}/until"
    private fun keyRound(key: String) = "$prefix${encode(key)}/round"

    /**
     * 键里的 `/` 会破坏 FileKeyValueStore 的「按前缀列目录」语义（它把 `/` 映射成子目录），
     * 所以把账号键转义成单一目录名（%xx）。
     */
    private fun encode(key: String): String = buildString {
        for (ch in key) {
            if (ch.isLetterOrDigit() || ch == '-' || ch == '_' || ch == '.' || ch == '@') append(ch)
            else append('%').append(Integer.toHexString(ch.code).padStart(2, '0'))
        }
    }

    /** 剩余暂停毫秒（0 = 未暂停）。 */
    fun remainingMs(key: String): Long {
        val until = store.read(keyUntil(key))?.toLongOrNull() ?: 0L
        if (until == 0L) return 0L
        val left = until - nowMillis()
        if (left <= 0L) {
            // 到期：清掉到期时刻，但保留轮次（下次再命中继续退避）
            store.delete(keyUntil(key))
            return 0L
        }
        return left
    }

    fun isPaused(key: String): Boolean = remainingMs(key) > 0L

    /** 当前轮次（第几次退避，0 起）。 */
    fun currentRound(key: String): Int =
        store.read(keyRound(key))?.toIntOrNull()?.coerceIn(0, backoffMs.size - 1) ?: 0

    /**
     * 记录一次风控命中：按当前轮次取退避时长，并把轮次 +1。
     * 返回本次暂停总毫秒。
     */
    fun recordHit(key: String): Long {
        val now = nowMillis()
        val round = currentRound(key)
        val duration = backoffMs[round]
        val prevUntil = store.read(keyUntil(key))?.toLongOrNull() ?: 0L
        val until = maxOf(prevUntil, now + duration)
        store.write(keyUntil(key), until.toString())
        store.write(keyRound(key), (round + 1).coerceAtMost(backoffMs.size - 1).toString())
        return until - now
    }

    /**
     * 精确时长暂停（不走阶梯）：小浣熊 200113 短限流 60 秒、200109 账号限制 4 小时这类，
     * 上游直接告诉了要等多久，就别套 10/20/40/80/120 的阶梯。
     * 返回剩余毫秒（= 本次设置的时长；取较大值不覆盖更长的暂停）。
     */
    fun recordExact(key: String, durationMs: Long): Long {
        if (durationMs <= 0L) return 0L
        val now = nowMillis()
        val prev = store.read(keyUntil(key))?.toLongOrNull() ?: 0L
        val until = maxOf(prev, now + durationMs)
        store.write(keyUntil(key), until.toString())
        return until - now
    }

    /** 一次成功即清零（该账号的风控过去了）。 */
    fun clear(key: String) {
        store.delete(keyUntil(key))
        store.delete(keyRound(key))
    }

    /** 当前仍在暂停中的条目：原始账号键 → 剩余毫秒。 */
    fun snapshot(): Map<String, Long> {
        val now = nowMillis()
        val out = LinkedHashMap<String, Long>()
        // 遍历需要解码目录名；store.keys 返回完整键，这里按后缀过滤后再反解目录名。
        for (k in store.keys(prefix)) {
            if (!k.endsWith("/until")) continue
            val left = (store.read(k)?.toLongOrNull() ?: 0L) - now
            if (left <= 0L) continue
            val dirName = k.removePrefix(prefix).substringBeforeLast('/')
            out[decode(dirName)] = left
        }
        return out
    }

    private fun decode(name: String): String = buildString {
        var i = 0
        while (i < name.length) {
            val ch = name[i]
            if (ch == '%' && i + 2 < name.length) {
                append(name.substring(i + 1, i + 3).toInt(16).toChar())
                i += 3
            } else {
                append(ch)
                i++
            }
        }
    }
}
