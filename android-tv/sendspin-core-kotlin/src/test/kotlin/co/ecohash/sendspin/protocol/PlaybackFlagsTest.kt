package co.ecohash.sendspin.protocol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave 0 lesson d: Sendspin pause is playback_state=="playing" AND
 * playback_speed==0, NOT a distinct wire state. Adapted from the companion app
 * TrackMetadataTest donor.
 */
class PlaybackFlagsTest {

    @Test
    fun playingAtNormalSpeed_isActivelyPlaying_notPaused() {
        assertTrue(PlaybackFlags.isActivelyPlaying("playing", 1.0))
        assertFalse(PlaybackFlags.isEffectivelyPaused("playing", 1.0))
    }

    @Test
    fun playingAtZeroSpeed_isPaused_notActivelyPlaying() {
        assertTrue(PlaybackFlags.isEffectivelyPaused("playing", 0.0))
        assertFalse(PlaybackFlags.isActivelyPlaying("playing", 0.0))
    }

    @Test
    fun stoppedState_isNeitherPausedNorPlaying() {
        assertFalse(PlaybackFlags.isEffectivelyPaused("stopped", 0.0))
        assertFalse(PlaybackFlags.isActivelyPlaying("stopped", 0.0))
    }

    @Test
    fun absentPlaybackState_isUnknown_noFalsePause() {
        assertFalse(PlaybackFlags.isEffectivelyPaused(null, null))
        assertFalse(PlaybackFlags.isActivelyPlaying(null, null))
    }

    @Test
    fun nullSpeedWhilePlaying_treatedAsNotAdvancing() {
        // Speed omitted but state playing: not confidently advancing, and not
        // paused (pause requires an explicit speed of 0).
        assertFalse(PlaybackFlags.isActivelyPlaying("playing", null))
        assertFalse(PlaybackFlags.isEffectivelyPaused("playing", null))
    }

    @Test
    fun explicitPausedState_isPaused_defensively() {
        // aiosendspin never sends a literal "paused" today; honour it anyway.
        assertTrue(PlaybackFlags.isEffectivelyPaused("paused", null))
        assertFalse(PlaybackFlags.isActivelyPlaying("paused", 1.0))
    }
}
