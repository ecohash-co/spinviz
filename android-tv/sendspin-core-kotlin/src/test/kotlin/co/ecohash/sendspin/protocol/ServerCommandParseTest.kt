package co.ecohash.sendspin.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * server/command mute dual-shape parse (Wave 2 item 3, the companion app donor). The
 * aiosendspin key is `mute`, the docs say `muted`; the historical bug was a
 * muted-only read that defaulted every `mute:false` unmute to true.
 */
class ServerCommandParseTest {

    // ---- map-level parse (the companion app shape) ----

    @Test
    fun muteFlag_readsAiosendspinMuteKey() {
        // aiosendspin PlayerCommandPayload sends {"command":"mute","mute":true}
        assertTrue(ServerCommandParse.muteFlag(mapOf("mute" to true)))
        assertFalse(ServerCommandParse.muteFlag(mapOf("mute" to false)))
    }

    @Test
    fun muteFlag_readsDocumentedMutedKey() {
        // SENDSPIN_VOLUME_PROTOCOL.md documents {"command":"mute","muted":true}
        assertTrue(ServerCommandParse.muteFlag(mapOf("muted" to true)))
        assertFalse(ServerCommandParse.muteFlag(mapOf("muted" to false)))
    }

    @Test
    fun muteFlag_muteKeyWinsAndFalseUnmutesCorrectly() {
        // The old muted-only read defaulted every mute command to true; a
        // `mute:false` unmute must be honoured.
        assertFalse(ServerCommandParse.muteFlag(mapOf("mute" to false)))
        assertFalse(ServerCommandParse.muteFlag(mapOf("mute" to false, "muted" to true)))
        // String / numeric shapes tolerated.
        assertTrue(ServerCommandParse.muteFlag(mapOf("mute" to "true")))
        assertFalse(ServerCommandParse.muteFlag(mapOf("muted" to "false")))
        assertTrue(ServerCommandParse.muteFlag(mapOf("mute" to 1)))
        assertFalse(ServerCommandParse.muteFlag(mapOf("mute" to 0)))
    }

    @Test
    fun muteFlag_absentFlagDefaultsToMute() {
        assertTrue("a bare mute command means mute", ServerCommandParse.muteFlag(null))
        assertTrue(ServerCommandParse.muteFlag(emptyMap()))
    }

    // ---- value-level coercion (Android TV shape: absent = leave unchanged) ----

    @Test
    fun coerceMuteValue_typedShapes() {
        assertEquals(true, ServerCommandParse.coerceMuteValue(true))
        assertEquals(false, ServerCommandParse.coerceMuteValue(false))
        assertEquals(true, ServerCommandParse.coerceMuteValue("true"))
        assertEquals(false, ServerCommandParse.coerceMuteValue("false"))
        assertEquals(false, ServerCommandParse.coerceMuteValue("FALSE"))
        assertEquals(true, ServerCommandParse.coerceMuteValue(1))
        assertEquals(false, ServerCommandParse.coerceMuteValue(0))
    }

    @Test
    fun coerceMuteValue_absentOrUnrecognisable_isNull_neverTrue() {
        // Consumers that treat "no flag" as "leave mute state unchanged"
        // (Android TV) must get null, never a default mute=true.
        assertNull(ServerCommandParse.coerceMuteValue(null))
        assertNull(ServerCommandParse.coerceMuteValue(listOf("true")))
    }
}
