package com.sendspin.core

/**
 * Pure playback/sync policy. [AudioPlayer] honors these decisions in its
 * play loop; unit tests pin the contract without constructing an AudioTrack.
 *
 * Head-stall salvage ([AudioPlayer] `forceImmediate`) must not exile a device
 * from grouped sync forever. Mid-stream Kalman lock must not enter Phase 3
 * on a timestamp-blind hardware buffer — re-prime (pause+flush hardware,
 * keep the software queue, A2 skip + shouldHoldPrime) instead.
 */
object PlaybackSyncPolicy {

    /**
     * Once the AudioTrack head has actually moved, lift the immediate-write
     * salvage flag so grouped sync can be re-attempted.
     */
    fun shouldClearForceImmediate(forceImmediate: Boolean, headMoved: Boolean): Boolean =
        forceImmediate && headMoved

    /**
     * Rising edge of Kalman lock while already rendering: the hardware buffer
     * was filled timestamp-blind (immediate mode). Request a re-prime rather
     * than dropping into Phase 3.
     */
    fun shouldRequestReprimeOnSyncLock(
        wasSynchronized: Boolean,
        nowSynchronized: Boolean,
        playbackStarted: Boolean,
    ): Boolean = nowSynchronized && !wasSynchronized && playbackStarted

    /**
     * Clearing forceImmediate while already synchronized and playing also
     * requires a re-prime: the salvage writes were timestamp-blind.
     */
    fun shouldRequestReprimeOnForceImmediateClear(
        clearedForceImmediate: Boolean,
        nowSynchronized: Boolean,
        playbackStarted: Boolean,
    ): Boolean = clearedForceImmediate && nowSynchronized && playbackStarted

    /**
     * The play loop honors [pendingReprime] only when grouped sync is live
     * and salvage is no longer pinning immediate mode. If [forceImmediate]
     * is still set, keep playing immediate until the head moves.
     */
    fun shouldHonorPendingReprime(
        pendingReprime: Boolean,
        nowSynchronized: Boolean,
        playbackStarted: Boolean,
        forceImmediate: Boolean,
    ): Boolean = pendingReprime && nowSynchronized && playbackStarted && !forceImmediate

    /**
     * Output gain: underrun mute zeros the **output** without changing the
     * retained PCM volume (so recovery restores volume × duck).
     */
    fun effectiveOutputVolume(pcmVolume: Float, underrunMuted: Boolean): Float =
        if (underrunMuted) 0f else pcmVolume
}
