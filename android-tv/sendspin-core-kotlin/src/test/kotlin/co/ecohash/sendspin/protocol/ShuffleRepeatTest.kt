package co.ecohash.sendspin.protocol

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Wave 2 C2 shuffle/repeat intent → MediaCommand mapping (the companion app donor).
 */
class ShuffleRepeatTest {

    @Test
    fun shuffleCommand_flipsFromAuthoritativeState() {
        assertEquals("unshuffle", ShuffleRepeat.shuffleCommand(currentlyOn = true))
        assertEquals("shuffle", ShuffleRepeat.shuffleCommand(currentlyOn = false))
    }

    @Test
    fun repeatCycle_offAllOneOff() {
        assertEquals("repeat_all", ShuffleRepeat.repeatCycleCommand("off"))
        assertEquals("repeat_one", ShuffleRepeat.repeatCycleCommand("all"))
        assertEquals("repeat_off", ShuffleRepeat.repeatCycleCommand("one"))
        // Unknown / null advance to "all".
        assertEquals("repeat_all", ShuffleRepeat.repeatCycleCommand(null))
        assertEquals("repeat_all", ShuffleRepeat.repeatCycleCommand("garbage"))
    }

    @Test
    fun everyMappedCommand_isStrictlyGated() {
        // The whole family must pass through the I-4 gate — assert the mapper
        // can only ever emit strictly-gated commands.
        val emitted = setOf(
            ShuffleRepeat.shuffleCommand(true), ShuffleRepeat.shuffleCommand(false),
            ShuffleRepeat.repeatCycleCommand("off"), ShuffleRepeat.repeatCycleCommand("all"),
            ShuffleRepeat.repeatCycleCommand("one"), ShuffleRepeat.repeatCycleCommand(null)
        )
        for (cmd in emitted) {
            assertEquals("$cmd must be in STRICTLY_GATED_COMMANDS", true, cmd in CommandGating.STRICTLY_GATED_COMMANDS)
        }
    }
}
