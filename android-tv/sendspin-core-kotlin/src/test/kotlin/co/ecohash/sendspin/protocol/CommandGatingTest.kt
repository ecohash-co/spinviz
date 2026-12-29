package co.ecohash.sendspin.protocol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invariant I-4 gate — union of the Android TV CommandGatingTest and the
 * the companion app Wave1/Wave2 gating suites (the two donors this canonical
 * predicate was unified from). A regression here either bricks transport
 * (over-strict) or re-opens the ungated-seek disconnect (over-permissive).
 */
class CommandGatingTest {

    // ---- unknown capability set (null) ----

    @Test
    fun unknownCapabilities_allowBasicTransport() {
        // Server hasn't advertised a set yet — don't block the basics.
        for (cmd in listOf("play", "resume", "pause", "stop", "next", "previous")) {
            assertTrue("$cmd should be allowed when unknown", CommandGating.isAllowed(cmd, null))
        }
    }

    @Test
    fun unknownCapabilities_blockStrictlyGatedCommands() {
        // seek hard-rejects+disconnects on 6.0.5; shuffle/repeat never send blind.
        for (cmd in CommandGating.STRICTLY_GATED_COMMANDS) {
            assertFalse("$cmd must be gated when unknown", CommandGating.isAllowed(cmd, null))
        }
    }

    // ---- known capability set: membership is authoritative ----

    @Test
    fun knownCapabilities_membershipIsAuthoritative() {
        val caps = setOf("play", "pause", "stop")
        assertTrue(CommandGating.isAllowed("play", caps))
        assertTrue(CommandGating.isAllowed("pause", caps))
        // next/previous absent from the advertised set ⇒ blocked (UI also hides them).
        assertFalse(CommandGating.isAllowed("next", caps))
        assertFalse(CommandGating.isAllowed("previous", caps))
    }

    @Test
    fun knownCapabilities_allowsAllAdvertisedCommands() {
        val cmds = listOf("play", "pause", "stop", "next", "previous", "volume", "mute")
        for (c in cmds) assertTrue("$c should be allowed", CommandGating.isAllowed(c, cmds))
    }

    @Test
    fun knownCapabilities_dropsUnadvertisedSeek() {
        // The live case: MA 6.0.5 advertises transport but NOT seek.
        val cmds = listOf("play", "pause", "stop", "next", "previous", "volume", "mute")
        assertFalse("seek must be gated off when unadvertised", CommandGating.isAllowed("seek", cmds))
        assertFalse(CommandGating.isAllowed("seek_relative", cmds))
        assertFalse("shuffle must be gated when unadvertised", CommandGating.isAllowed("shuffle", cmds))
    }

    @Test
    fun knownCapabilities_seekAllowedOnlyWhenAdvertised() {
        assertFalse(CommandGating.isAllowed("seek", setOf("play", "pause")))
        // aiosendspin >= 6.1.0: seek appears in supported_commands → send it.
        assertTrue("seek must light up once advertised", CommandGating.isAllowed("seek", setOf("play", "pause", "seek")))
    }

    // ---- resume normalisation ----

    @Test
    fun resumeNormalisesToPlay() {
        // The UI issues "resume"/"play"; servers advertise "play". Normalise so resume
        // is gated by play's advertisement, not left permanently blocked.
        assertTrue(CommandGating.isAllowed("resume", setOf("play")))
        assertFalse(CommandGating.isAllowed("resume", setOf("pause")))
    }

    // ---- player-role bypass ----

    @Test
    fun playerRoleCommands_bypassTheControllerGate() {
        // volume/mute travel as player server/command echoes; they must send even
        // if a (malformed/empty) controller list wouldn't list them.
        val cmds = listOf("play", "pause")
        assertTrue(CommandGating.isAllowed("volume", cmds))
        assertTrue(CommandGating.isAllowed("mute", cmds))
        assertTrue(CommandGating.isAllowed("volume", null))
        assertTrue(CommandGating.isAllowed("mute", emptySet()))
    }

    // ---- case-insensitivity ----

    @Test
    fun gate_isCaseInsensitive() {
        val cmds = listOf("play", "next")
        assertTrue(CommandGating.isAllowed("PLAY", cmds))
        assertTrue(CommandGating.isAllowed("Next", cmds))
        assertFalse(CommandGating.isAllowed("SEEK", cmds))
    }

    // ---- shuffle/repeat family (Wave 2) ----

    @Test
    fun shuffleRepeatFamilyBlockedWhenUnknown() {
        for (cmd in listOf("shuffle", "unshuffle", "repeat_off", "repeat_one", "repeat_all")) {
            assertFalse("$cmd must be gated when capabilities unknown", CommandGating.isAllowed(cmd, null))
        }
    }

    @Test
    fun shuffleRepeatAllowedOnlyWhenAdvertised() {
        val caps = setOf("play", "pause", "shuffle", "unshuffle", "repeat_off", "repeat_one", "repeat_all")
        for (cmd in listOf("shuffle", "unshuffle", "repeat_off", "repeat_one", "repeat_all")) {
            assertTrue("$cmd advertised ⇒ allowed", CommandGating.isAllowed(cmd, caps))
        }
        // A partial advertisement gates the un-advertised variants.
        val partial = setOf("play", "shuffle")
        assertTrue(CommandGating.isAllowed("shuffle", partial))
        assertFalse(CommandGating.isAllowed("repeat_one", partial))
    }

    // ---- advertised-empty set (the companion app semantics) ----

    @Test
    fun advertisedEmptySet_blocksAllControllerCommands() {
        // A genuinely-advertised empty set is authoritative (consumers whose
        // "unknown" is an empty list must map it to null at the call site).
        for (cmd in listOf("play", "pause", "stop", "next", "seek")) {
            assertFalse("$cmd blocked by advertised empty set", CommandGating.isAllowed(cmd, emptySet()))
        }
    }
}
