package com.sendspin.tv.ha

import java.security.SecureRandom

/**
 * Pure pairing-session state for the HA long-lived-token local server (Issue 6).
 * Unit-tested without sockets so the security rules stay honest.
 *
 * Security model:
 *  - One-time short code (default 6 digits)
 *  - Expires after [ttlMs]
 *  - Rejected after first successful accept
 *  - Bounded failed-code attempts ([maxFailedAttempts]); lockout invalidates the session
 *  - Constant-time-ish compare for the code (length mismatch still fails closed)
 */
data class HaPairingSession(
    val code: String,
    val port: Int,
    val createdAtMs: Long,
    val ttlMs: Long = DEFAULT_TTL_MS,
    val used: Boolean = false,
    val failedAttempts: Int = 0,
    val maxFailedAttempts: Int = DEFAULT_MAX_FAILED_ATTEMPTS,
) {
    val isLockedOut: Boolean get() = failedAttempts >= maxFailedAttempts

    fun isExpired(nowMs: Long = System.currentTimeMillis()): Boolean =
        nowMs >= createdAtMs + ttlMs

    fun isAcceptable(nowMs: Long = System.currentTimeMillis()): Boolean =
        !used && !isLockedOut && !isExpired(nowMs)

    fun remainingSeconds(nowMs: Long = System.currentTimeMillis()): Long =
        ((createdAtMs + ttlMs - nowMs) / 1000L).coerceAtLeast(0L)

    /**
     * Validate a submitted code. Always returns a [PairingAttempt] carrying the
     * next session snapshot so the server can persist attempt counts.
     */
    fun accept(submittedCode: String, nowMs: Long = System.currentTimeMillis()): PairingAttempt {
        if (isLockedOut) return PairingAttempt.LockedOut(this)
        if (used || isExpired(nowMs)) return PairingAttempt.Rejected(this)
        val want = code.trim()
        val got = submittedCode.trim()
        if (constantTimeEquals(want, got)) {
            return PairingAttempt.Accepted(copy(used = true))
        }
        val next = copy(failedAttempts = failedAttempts + 1)
        return if (next.isLockedOut) PairingAttempt.LockedOut(next)
        else PairingAttempt.Rejected(next)
    }

    companion object {
        const val DEFAULT_TTL_MS = 5 * 60 * 1000L // 5 minutes
        const val CODE_DIGITS = 6
        const val DEFAULT_MAX_FAILED_ATTEMPTS = 5

        private val rng = SecureRandom()

        fun generateCode(digits: Int = CODE_DIGITS): String {
            val bound = Math.pow(10.0, digits.toDouble()).toInt()
            val n = rng.nextInt(bound)
            return n.toString().padStart(digits, '0')
        }

        fun mint(
            port: Int,
            nowMs: Long = System.currentTimeMillis(),
            ttlMs: Long = DEFAULT_TTL_MS,
        ): HaPairingSession =
            HaPairingSession(
                code = generateCode(),
                port = port,
                createdAtMs = nowMs,
                ttlMs = ttlMs,
            )

        internal fun constantTimeEquals(want: String, got: String): Boolean {
            if (want.length != got.length) return false
            var diff = 0
            for (i in want.indices) diff = diff or (want[i].code xor got[i].code)
            return diff == 0
        }

        /**
         * Pairing URL shown in the QR / Settings hint.
         * Uses the TV's LAN IP so a phone on the same network can reach the server.
         * (Bind is 0.0.0.0; the one-time code is the auth gate — not loopback-only,
         * which would make phone pairing impossible.)
         */
        fun pairUrl(lanHost: String, port: Int, code: String): String =
            "http://$lanHost:$port/pair?code=$code"
    }
}

/** Outcome of [HaPairingSession.accept]. [session] is always the snapshot to persist. */
sealed class PairingAttempt {
    abstract val session: HaPairingSession

    data class Accepted(override val session: HaPairingSession) : PairingAttempt()
    data class Rejected(override val session: HaPairingSession) : PairingAttempt()
    data class LockedOut(override val session: HaPairingSession) : PairingAttempt()
}
