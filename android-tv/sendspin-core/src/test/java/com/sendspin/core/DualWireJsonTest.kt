package com.sendspin.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * JSONObject.intPref skips JSON-null keys so the old delay name can win.
 * optInt without isNull would return 0 for a null new key and block fallback.
 */
class DualWireJsonTest {

    @Test fun `only old key`() {
        val o = JSONObject("""{"static_delay_ms":250}""")
        assertEquals(250, o.intPref("output_delay_ms", "static_delay_ms"))
    }

    @Test fun `only new key`() {
        val o = JSONObject("""{"output_delay_ms":400}""")
        assertEquals(400, o.intPref("output_delay_ms", "static_delay_ms"))
    }

    @Test fun `both keys new wins`() {
        val o = JSONObject("""{"output_delay_ms":100,"static_delay_ms":250}""")
        assertEquals(100, o.intPref("output_delay_ms", "static_delay_ms"))
    }

    @Test fun `neither key is null`() {
        assertNull(JSONObject("{}").intPref("output_delay_ms", "static_delay_ms"))
        assertNull(JSONObject("""{"unrelated":1}""").intPref("output_delay_ms", "static_delay_ms"))
    }

    @Test fun `JSON-null new key falls back to old`() {
        val o = JSONObject("""{"output_delay_ms":null,"static_delay_ms":250}""")
        assertEquals(250, o.intPref("output_delay_ms", "static_delay_ms"))
    }

    @Test fun `zero is a real value not a fallback trigger`() {
        val o = JSONObject("""{"output_delay_ms":0,"static_delay_ms":250}""")
        assertEquals(0, o.intPref("output_delay_ms", "static_delay_ms"))
    }
}
