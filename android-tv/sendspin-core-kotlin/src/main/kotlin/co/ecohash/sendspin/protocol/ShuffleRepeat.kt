package co.ecohash.sendspin.protocol

/**
 * Canonical mapping from shuffle/repeat toggle intent + current authoritative
 * server state to the Sendspin MediaCommand to send (Wave 2, C2).
 *
 * The actual send must still pass through the I-4 capability gate
 * ([CommandGating]) — these commands are strictly gated until advertised.
 */
object ShuffleRepeat {

    /** Command to flip shuffle given its current authoritative state. */
    fun shuffleCommand(currentlyOn: Boolean): String =
        if (currentlyOn) "unshuffle" else "shuffle"

    /**
     * Cycle repeat off → all → one → off (matching common media UIs),
     * returning the command for the next mode. [current] is the Sendspin
     * RepeatMode wire value ("off" | "one" | "all"); unknown/null advances to
     * "repeat_all".
     */
    fun repeatCycleCommand(current: String?): String = when (current) {
        "all" -> "repeat_one"
        "one" -> "repeat_off"
        else -> "repeat_all"   // "off", null, or unknown
    }
}
