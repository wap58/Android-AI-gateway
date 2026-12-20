package dev.aigw.core.gateway

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** tyd- 前缀 32 位随机 Key：长度、字符集、唯一性。 */
class ApiKeysTest {

    @Test
    fun `固定 tyd- 前缀且总长 32`() {
        val key = ApiKeys.random()
        assertTrue(key.startsWith("tyd-"), key)
        assertEquals(32, key.length, key)
    }

    @Test
    fun `只含字母数字`() {
        val body = ApiKeys.random().removePrefix("tyd-")
        assertTrue(body.all { it.isLetterOrDigit() && it.code < 128 }, body)
    }

    @Test
    fun `多次生成不重复`() {
        val keys = (1..200).map { ApiKeys.random() }
        assertEquals(keys.size, keys.toSet().size)
    }
}
