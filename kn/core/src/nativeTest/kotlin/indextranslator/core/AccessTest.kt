package indextranslator.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AccessTest {
    @Test
    fun a_port_past_an_int_is_above_65535_not_any_port() {
        val e = assertFailsWith<ConfigException> { HostRule.parse("example.com:99999999999") }
        assertTrue("above 65535" in e.message!!, e.message)
        assertEquals(8080, HostRule.parse("example.com:8080").port)
    }
}
