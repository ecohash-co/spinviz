package com.sendspin.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * App-glue tests for the controller capability gate (Invariant I-4).
 *
 * The canonical decision table now lives in the shared core
 * (co.ecohash.sendspin.protocol.CommandGatingTest — union of this file's old
 * suite and the companion app's). What remains app-side is the glue contract:
 * [SendspinClient.isCommandSupported] represents "no server/state yet" as an
 * EMPTY list and must map it to the shared predicate's null/unknown case.
 */
class CommandGatingTest {

    private fun supported(command: String, list: List<String>) =
        SendspinClient.isCommandSupported(command, list)

    @Test
    fun emptyList_mapsToUnknown_permissiveForBasicTransport() {
        // Empty = we haven't received server/state yet. Don't block basic play.
        assertTrue(supported("play", emptyList()))
        assertTrue(supported("pause", emptyList()))
        assertTrue(supported("next", emptyList()))
    }

    @Test
    fun emptyList_stillGatesDangerousCommands() {
        // Unknown ≠ anything goes: seek/shuffle stay dark until advertised
        // (strictly safer than the pre-Wave-4 allow-everything-when-empty).
        assertFalse(supported("seek", emptyList()))
        assertFalse(supported("shuffle", emptyList()))
    }

    @Test
    fun knownList_delegatesToSharedGate() {
        val cmds = listOf("play", "pause", "stop", "next", "previous", "volume", "mute")
        assertTrue(supported("play", cmds))
        assertFalse("seek must be gated off when unadvertised", supported("seek", cmds))
        assertTrue("seek must light up once advertised", supported("seek", cmds + "seek"))
        // Player-role bypass + case-insensitivity survive the delegation.
        assertTrue(supported("volume", listOf("play")))
        assertTrue(supported("PLAY", listOf("play")))
    }
}
