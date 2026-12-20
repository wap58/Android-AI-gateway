package dev.aigw.core.gateway

import java.security.SecureRandom

/**
 * 网关 API Key 生成器（2026-12-20 用户要求）。
 *
 * 格式：固定前缀 `tyd-` + 28 位随机字母数字 = 总长 32 位。
 * 用 SecureRandom，避免可预测的 Key 被撞出来。
 */
object ApiKeys {
    const val PREFIX = "tyd-"
    const val TOTAL_LENGTH = 32
    private const val ALPHABET = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
    private val random = SecureRandom()

    fun random(): String {
        val bodyLen = TOTAL_LENGTH - PREFIX.length
        val sb = StringBuilder(TOTAL_LENGTH)
        sb.append(PREFIX)
        repeat(bodyLen) { sb.append(ALPHABET[random.nextInt(ALPHABET.length)]) }
        return sb.toString()
    }
}
