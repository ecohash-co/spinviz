package co.ecohash.sendspin.protocol

/**
 * Canonical Sendspin playback-state derivations (Wave 0 lesson d).
 *
 * On the wire, pause is expressed as playback_state == "playing" AND
 * playback_speed == 0 — NOT a distinct state. These pure predicates are the
 * single source of truth for that mapping; both Kotlin clients delegate here.
 */
object PlaybackFlags {

    /**
     * True when the server considers playback paused: state "playing" with an
     * EXPLICIT speed of exactly 0 (a null/omitted speed is unknown, never a
     * false pause), or a literal "paused" state should a server ever send one
     * (defensive — aiosendspin today does not).
     */
    fun isEffectivelyPaused(playbackState: String?, playbackSpeed: Double?): Boolean =
        playbackState == "paused" ||
            (playbackState == "playing" && playbackSpeed == 0.0)

    /**
     * True only when the server is actively advancing playback: state
     * "playing" with a non-zero speed. Null/omitted speed means "not
     * confidently advancing" ⇒ false.
     */
    fun isActivelyPlaying(playbackState: String?, playbackSpeed: Double?): Boolean =
        playbackState == "playing" && (playbackSpeed ?: 0.0) != 0.0
}
