package com.sendspin.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * server/hello deadline for a freshly-opened Sendspin connection.
 *
 * Why: 2026-10-18 kitchen BRAVIA incident. After Music Assistant restarted
 * (2.10.7 / aiosendspin 10.2.0) the TV held a WebSocket that had opened and
 * sent client/hello but never got server/hello (most likely accepted while
 * MA was still starting). Nothing timed it out: OkHttp's 30 s pings kept it
 * "alive" because aiohttp answers pings at the protocol level even when MA's
 * provider never processed the hello. That socket owned the single active
 * slot, so every inbound dial from MA got 503 — "connecting" forever until a
 * force-stop. The fix is to give every connection a bounded window to finish
 * the handshake and drop it otherwise, which frees the slot and lets the
 * normal close → clearConnection() → scheduleReconnect() path run.
 *
 * Kept as a small pure-ish seam so the timing/guard logic is unit-testable
 * with a TestScope; SendspinClient supplies the side effects.
 */
internal object HelloDeadline {
    const val HELLO_TIMEOUT_MS = 10_000L

    /**
     * Grace after a hello-timeout close() before we stop waiting for the
     * peer's close frame and tear the socket down hard. A peer that ignored
     * our hello will likely ignore our close too (OkHttp otherwise waits 60 s
     * for the close echo before cancelling).
     */
    const val CLOSE_GRACE_MS = 2_000L

    /** Close code sent when the deadline drops a connection (4000-4999 = app-private). */
    const val CLOSE_CODE = 4002
    const val CLOSE_REASON = "hello timeout"

    /**
     * Arm a deadline for one connection. After [timeoutMs], [onExpired] runs
     * only if [stillPending] is still true — i.e. the connection it was armed
     * for still owns the active slot AND has not received server/hello. The
     * guard is evaluated at expiry, so a newer connection that replaced the
     * armed one is never touched. Cancel the returned job on server/hello and
     * on connection teardown.
     */
    fun arm(
        scope: CoroutineScope,
        timeoutMs: Long = HELLO_TIMEOUT_MS,
        stillPending: () -> Boolean,
        onExpired: () -> Unit
    ): Job = scope.launch {
        delay(timeoutMs)
        if (stillPending()) onExpired()
    }

    /**
     * True when the deadline armed for [armedFor] should fire: it is still the
     * active socket and its handshake never completed.
     */
    fun shouldDrop(armedFor: Any, active: Any?, helloReceived: Boolean): Boolean =
        active === armedFor && !helloReceived

    /**
     * Human-readable description of whoever holds the active slot, for the
     * inbound-503 log line. Non-sensitive (no ids, no addresses beyond what
     * the caller passes in).
     */
    fun describeHolder(direction: String?, heldMs: Long?, helloReceived: Boolean?): String {
        if (direction == null) return "unknown holder (handshake not yet open)"
        val held = heldMs?.let { "${it}ms" } ?: "?"
        val hello = helloReceived?.toString() ?: "?"
        return "$direction, held $held, server/hello received=$hello"
    }
}
