package co.ecohash.sendspin.protocol

/**
 * Invariant I-1: never echo a redundant transport toggle at Music Assistant.
 *
 * Pure decision core of the anti-wedge choke point (ported from tvOS
 * `ConnectionModel.performTransport` via the Android TV
 * `SendspinClient.isTransportRedundant` donor): a duplicate `play` sent to an
 * already-playing queue trips MA's unrecoverable stream-restart wedge
 * (music-assistant#5259/#5771). This predicate decides SEND vs SUPPRESS from
 * the authoritative playback state only — the debounce timer, stall watchdog
 * and WebSocket plumbing deliberately stay in the consuming apps.
 *
 * State model: `playing` is the authoritative "audio is advancing" signal
 * (playback_speed > 0, live audio frames, or the app's transport state);
 * `hasTrack` distinguishes paused (track loaded, not playing) from stopped
 * (nothing loaded). Redundancy table:
 *  - play/resume is redundant while playing;
 *  - pause is redundant while not playing (paused OR stopped — a pause with
 *    nothing advancing is exactly the no-op echo that wedges MA);
 *  - stop is redundant only when already stopped (a stop while paused is a
 *    distinct action — there is still a session to tear down);
 *  - everything else (next/previous/volume/...) is never redundant.
 */
object TransportAntiWedge {

    fun isRedundant(command: String, playing: Boolean, hasTrack: Boolean): Boolean {
        val stopped = !playing && !hasTrack
        return when (command.lowercase()) {
            "play", "resume" -> playing
            "pause" -> !playing
            "stop" -> stopped
            else -> false
        }
    }
}
