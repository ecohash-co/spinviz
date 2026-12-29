package co.ecohash.sendspin.transport

/**
 * A framed message channel underneath the Sendspin control plane.
 *
 * The point of this seam is the migration in `docs/sendspin-spec-gap-2026-11-26.md`:
 * a current server speaks Noise and a legacy one does not, and we must support
 * both for one release **without ever silently downgrading**. Two rules fall out
 * of that and are encoded in the type rather than in prose:
 *
 *  1. [isEncrypted] describes what this channel actually is. Callers must not
 *     infer it from whether a handshake happened to succeed.
 *  2. A channel that negotiated encryption must not be substituted for a
 *     plaintext one at runtime. [TransportFactory] owns that decision.
 */
interface MessageTransport {
    /** True when every byte is inside the Noise channel. */
    val isEncrypted: Boolean

    /** Send one complete application message. */
    fun send(message: ByteArray)

    /**
     * Receive the next application message, or null when the peer closed.
     *
     * Implementations must not block forever: a stalled read is a wedge, and
     * wedges are the failure this codebase has spent the most time fixing.
     */
    fun receive(): ByteArray?

    fun close()
}

/**
 * Why a connection could not be established.
 *
 * [NoNoiseOffered] and [HandshakeFailed] are deliberately distinct: the first
 * is a legacy server and may be allowed to use plaintext, the second is a
 * security event and must never fall back.
 */
sealed class TransportError(message: String) : Exception(message) {
    /** The peer completed a legacy, unencrypted handshake. Migration only. */
    class NoNoiseOffered : TransportError("peer offered no Noise handshake")

    /** Noise was offered and failed. Never downgrade on this. */
    class HandshakeFailed(cause: Throwable) :
        TransportError("Noise handshake failed: ${cause.message}")

    /** The negotiated channel died after the handshake. */
    class ChannelClosed(cause: Throwable?) :
        TransportError("encrypted channel closed${cause?.let { ": ${it.message}" } ?: ""}")
}

/**
 * Chooses the transport for a connection, once, before any application message
 * flows.
 *
 * The rule this exists to enforce: **an authentication failure is not a reason
 * to speak plaintext.** Sentinel fallback is a PSK-selection rule inside the
 * Noise handshake; it is not permission to skip the handshake.
 */
interface TransportFactory {
    /**
     * @param allowPlaintext only true for an explicitly selected legacy profile.
     *   It must not be set merely because the previous attempt failed.
     */
    fun connect(allowPlaintext: Boolean): MessageTransport
}

/**
 * Marker for an encrypted channel.
 *
 * An adapter, not the session itself: the vector tests drive
 * `NoiseKKpsk2` directly, so the wire framing (a WebSocket here, an
 * in-memory pipe in tests) stays outside the crypto.
 */
interface NoiseMessageTransport : MessageTransport {
    override val isEncrypted: Boolean get() = true
}

/**
 * A plaintext channel.
 *
 * Deliberately its own type so `isEncrypted` can never be forgotten and so a
 * call site that wants one is obvious in review. Exists only for the migration
 * window; see the gap audit for the removal rule.
 */
interface PlaintextMessageTransport : MessageTransport {
    override val isEncrypted: Boolean get() = false
}
