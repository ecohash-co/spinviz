package com.sendspin.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackSyncPolicyTest {

    @Test
    fun `forceImmediate clears only after the head has moved`() {
        assertFalse(PlaybackSyncPolicy.shouldClearForceImmediate(forceImmediate = true, headMoved = false))
        assertFalse(PlaybackSyncPolicy.shouldClearForceImmediate(forceImmediate = false, headMoved = true))
        assertTrue(PlaybackSyncPolicy.shouldClearForceImmediate(forceImmediate = true, headMoved = true))
    }

    @Test
    fun `Kalman lock while already playing requests a re-prime`() {
        assertTrue(
            PlaybackSyncPolicy.shouldRequestReprimeOnSyncLock(
                wasSynchronized = false,
                nowSynchronized = true,
                playbackStarted = true,
            ),
        )
    }

    @Test
    fun `Kalman lock before play does not request re-prime`() {
        assertFalse(
            PlaybackSyncPolicy.shouldRequestReprimeOnSyncLock(
                wasSynchronized = false,
                nowSynchronized = true,
                playbackStarted = false,
            ),
        )
    }

    @Test
    fun `already-synchronized update is not a re-prime`() {
        assertFalse(
            PlaybackSyncPolicy.shouldRequestReprimeOnSyncLock(
                wasSynchronized = true,
                nowSynchronized = true,
                playbackStarted = true,
            ),
        )
        assertFalse(
            PlaybackSyncPolicy.shouldRequestReprimeOnSyncLock(
                wasSynchronized = true,
                nowSynchronized = false,
                playbackStarted = true,
            ),
        )
    }

    @Test
    fun `clearing forceImmediate while sync-playing requests a re-prime`() {
        assertTrue(
            PlaybackSyncPolicy.shouldRequestReprimeOnForceImmediateClear(
                clearedForceImmediate = true,
                nowSynchronized = true,
                playbackStarted = true,
            ),
        )
        assertFalse(
            PlaybackSyncPolicy.shouldRequestReprimeOnForceImmediateClear(
                clearedForceImmediate = true,
                nowSynchronized = false,
                playbackStarted = true,
            ),
        )
        assertFalse(
            PlaybackSyncPolicy.shouldRequestReprimeOnForceImmediateClear(
                clearedForceImmediate = false,
                nowSynchronized = true,
                playbackStarted = true,
            ),
        )
    }

    @Test
    fun `loop honors pendingReprime only when sync and not still salvage`() {
        assertTrue(
            PlaybackSyncPolicy.shouldHonorPendingReprime(
                pendingReprime = true,
                nowSynchronized = true,
                playbackStarted = true,
                forceImmediate = false,
            ),
        )
        // Head still stalled — keep immediate until it moves.
        assertFalse(
            PlaybackSyncPolicy.shouldHonorPendingReprime(
                pendingReprime = true,
                nowSynchronized = true,
                playbackStarted = true,
                forceImmediate = true,
            ),
        )
        assertFalse(
            PlaybackSyncPolicy.shouldHonorPendingReprime(
                pendingReprime = true,
                nowSynchronized = false,
                playbackStarted = true,
                forceImmediate = false,
            ),
        )
        assertFalse(
            PlaybackSyncPolicy.shouldHonorPendingReprime(
                pendingReprime = false,
                nowSynchronized = true,
                playbackStarted = true,
                forceImmediate = false,
            ),
        )
        assertFalse(
            PlaybackSyncPolicy.shouldHonorPendingReprime(
                pendingReprime = true,
                nowSynchronized = true,
                playbackStarted = false,
                forceImmediate = false,
            ),
        )
    }

    @Test
    fun `underrun mute zeros output without changing retained volume`() {
        assertEquals(0f, PlaybackSyncPolicy.effectiveOutputVolume(0.8f, underrunMuted = true), 0f)
        assertEquals(0.8f, PlaybackSyncPolicy.effectiveOutputVolume(0.8f, underrunMuted = false), 0f)
        assertEquals(0f, PlaybackSyncPolicy.effectiveOutputVolume(0f, underrunMuted = false), 0f)
    }
}
