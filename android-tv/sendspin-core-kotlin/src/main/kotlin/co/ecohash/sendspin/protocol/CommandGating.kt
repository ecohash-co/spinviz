package co.ecohash.sendspin.protocol

/**
 * Invariant I-4: never put an un-advertised command on the wire.
 *
 * Canonical capability-gate predicate, unified from the Android TV
 * `SendspinClient.isCommandSupported` and the companion app
 * `SendspinTransportGating.isAllowed` donors (Wave 4). The live failure this
 * guards against: aiosendspin < 6.1.0 hard-rejects AND disconnects the client
 * on an un-advertised `seek`, and the shuffle/repeat family must stay dark
 * until the controller advertises it. It is also the forward-compat switch
 * that lights seek up automatically once MA advertises it.
 *
 * Unified semantics (union of both donors' test suites):
 *  - player-role commands (volume/mute) ALWAYS pass — they travel as player
 *    server/command echoes, not controller commands, so the controller gate
 *    does not apply (Android TV donor semantics);
 *  - `supported == null` means the controller has not advertised a set yet:
 *    stay permissive for basic transport (play/pause/stop/next/previous work
 *    before the first server/state) but block the strictly-gated dangerous
 *    commands (the companion app donor semantics — strictly safer than the old
 *    Android TV allow-everything-when-unknown);
 *  - a known set is authoritative: case-insensitive membership, with `resume`
 *    normalising to `play` (UIs say resume, servers advertise play).
 *
 * Consumers that represent "unknown" as an empty list (Android TV) must map
 * it to null at the call site: `isAllowed(cmd, list.ifEmpty { null })`.
 * Consumers that can receive a genuinely-advertised empty set (the companion app)
 * pass it through — an advertised empty set blocks all controller commands.
 */
object CommandGating {

    /**
     * Player-role commands the server always accepts; they bypass the
     * controller capability gate entirely.
     */
    val PLAYER_ROLE_COMMANDS: Set<String> = setOf("volume", "mute")

    /**
     * Commands that must NOT be sent unless explicitly advertised, even while
     * the capability set is still unknown. `seek` hard-rejects+disconnects on
     * aiosendspin 6.0.5; the shuffle/repeat family maps 1:1 to Sendspin
     * MediaCommand wire values and must never be sent blind. Bare "repeat" is
     * never a wire command but stays gated defensively.
     */
    val STRICTLY_GATED_COMMANDS: Set<String> = setOf(
        "seek",
        "shuffle", "unshuffle",
        "repeat_off", "repeat_one", "repeat_all",
        "repeat"
    )

    /**
     * @param command the command a caller wants to send (any case).
     * @param supported the controller's advertised `supported_commands`, or
     *        null when no set has been advertised yet (unknown).
     * @return true when [command] may go on the wire.
     */
    fun isAllowed(command: String, supported: Collection<String>?): Boolean {
        val cmd = command.lowercase()
        if (cmd in PLAYER_ROLE_COMMANDS) return true
        if (supported == null) return cmd !in STRICTLY_GATED_COMMANDS
        val probe = if (cmd == "resume") "play" else cmd
        return supported.any { it.equals(cmd, ignoreCase = true) || it.equals(probe, ignoreCase = true) }
    }
}
