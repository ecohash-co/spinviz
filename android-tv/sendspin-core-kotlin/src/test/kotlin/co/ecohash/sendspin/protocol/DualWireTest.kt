package co.ecohash.sendspin.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Dual-wire decode: prefer the spec-renamed key, fall back to the 9.1.1 name.
 * JSON-null and non-int values are skipped so the other key can win.
 */
class DualWireTest {

    private val newKey = "output_delay_ms"
    private val oldKey = "static_delay_ms"

    @Test
    fun intPref_onlyOldKey() {
        assertEquals(250, DualWire.intPref(mapOf(oldKey to 250), newKey, oldKey))
    }

    @Test
    fun intPref_onlyNewKey() {
        assertEquals(400, DualWire.intPref(mapOf(newKey to 400), newKey, oldKey))
    }

    @Test
    fun intPref_bothPresent_newWins() {
        assertEquals(
            100,
            DualWire.intPref(mapOf(newKey to 100, oldKey to 250), newKey, oldKey),
        )
    }

    @Test
    fun intPref_neither_isNull() {
        assertNull(DualWire.intPref(emptyMap(), newKey, oldKey))
        assertNull(DualWire.intPref(mapOf("unrelated" to 1), newKey, oldKey))
    }

    @Test
    fun intPref_newKeyNull_fallsBackToOld() {
        // JSON-null is a present Map value of null → skip that key.
        assertEquals(
            250,
            DualWire.intPref(mapOf(newKey to null, oldKey to 250), newKey, oldKey),
        )
    }

    @Test
    fun intPref_nonIntNewKey_fallsBackToOld() {
        assertEquals(
            250,
            DualWire.intPref(mapOf(newKey to "not-an-int", oldKey to 250), newKey, oldKey),
        )
        assertEquals(
            250,
            DualWire.intPref(mapOf(newKey to true, oldKey to 250), newKey, oldKey),
        )
    }

    @Test
    fun isSetDelay_trueForBothCommandStrings() {
        assertTrue(DualWire.isSetDelay("set_output_delay"))
        assertTrue(DualWire.isSetDelay("set_static_delay"))
    }

    @Test
    fun isSetDelay_falseForVolume() {
        assertFalse(DualWire.isSetDelay("volume"))
    }
}
