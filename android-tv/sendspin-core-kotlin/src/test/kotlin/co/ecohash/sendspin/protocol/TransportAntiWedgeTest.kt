package co.ecohash.sendspin.protocol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invariant I-1 — the never-send-redundant half of the ported tvOS
 * `performTransport` choke point (moved here from the Android TV
 * AntiWedgeTransportTest donor). It decides whether a transport toggle would
 * be a no-op against the authoritative playback state, which is what stops a
 * double-press from sending a duplicate `play` to an already-playing queue
 * and tripping MA's unrecoverable stream-restart wedge (#5259/#5771).
 */
class TransportAntiWedgeTest {

    private fun redundant(command: String, playing: Boolean, hasTrack: Boolean) =
        TransportAntiWedge.isRedundant(command, playing, hasTrack)

    @Test
    fun play_isRedundant_whilePlaying() {
        assertTrue(redundant("play", playing = true, hasTrack = true))
        // resume is the same intent as play (the companion app UI wording).
        assertTrue(redundant("resume", playing = true, hasTrack = true))
    }

    @Test
    fun play_isAllowed_whenPausedOrStopped() {
        assertFalse(redundant("play", playing = false, hasTrack = true))  // paused
        assertFalse(redundant("play", playing = false, hasTrack = false)) // stopped
        assertFalse(redundant("resume", playing = false, hasTrack = true))
    }

    @Test
    fun pause_isRedundant_whenNotPlaying() {
        assertTrue(redundant("pause", playing = false, hasTrack = true))  // already paused
        assertTrue(redundant("pause", playing = false, hasTrack = false)) // already stopped
    }

    @Test
    fun pause_isAllowed_whilePlaying() {
        assertFalse(redundant("pause", playing = true, hasTrack = true))
    }

    @Test
    fun stop_isRedundant_onlyWhenAlreadyStopped() {
        assertTrue(redundant("stop", playing = false, hasTrack = false))  // stopped
        // A stop is a distinct action from pause — it must NOT be dropped while
        // paused (there's still a track/session to stop).
        assertFalse(redundant("stop", playing = false, hasTrack = true))  // paused
        assertFalse(redundant("stop", playing = true, hasTrack = true))   // playing
    }

    @Test
    fun nextAndPrevious_areNeverRedundant() {
        // next/previous bypass the choke point entirely, but the pure helper
        // must still classify them as non-redundant in every state.
        for (playing in listOf(true, false)) {
            for (hasTrack in listOf(true, false)) {
                assertFalse(redundant("next", playing, hasTrack))
                assertFalse(redundant("previous", playing, hasTrack))
                assertFalse(redundant("volume", playing, hasTrack))
            }
        }
    }

    @Test
    fun commandMatching_isCaseInsensitive() {
        assertTrue(redundant("PLAY", playing = true, hasTrack = true))
        assertTrue(redundant("Pause", playing = false, hasTrack = true))
    }
}
