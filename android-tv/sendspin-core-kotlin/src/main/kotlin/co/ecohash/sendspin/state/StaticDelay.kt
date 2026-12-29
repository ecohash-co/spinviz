package co.ecohash.sendspin.state

/**
 * Pure logic for the server-calibrated static output-delay trim
 * (`server/command set_static_delay` / client/state `static_delay_ms`, I-6).
 * One canonical implementation for both Kotlin clients (Wave 4); lineage:
 * Android TV `SendspinClient.MAX_STATIC_DELAY_MS` clamp + the companion app
 * `SendspinStaticDelay`, reconciled to the spec range.
 *
 * Range: the spec (and the repo's spec-currency audit) defines
 * `static_delay_ms` as required, **0–5000** — there is no negative wire value.
 * We clamp defensively to that range. (the companion app historically allowed
 * −5000..5000; a negative value can only arrive from an out-of-spec server and
 * is now clamped to 0 — reconciled deliberately to the spec/Android TV range.)
 *
 * How to APPLY the delay (the single cross-client contract):
 * `static_delay_ms` is the client's known extra downstream output latency, so
 * audio must be handed to the output pipeline EARLIER by that amount —
 * **subtract it from the playout target**:
 *
 * ```
 * playoutTargetUs = serverTimestampInLocalUs - StaticDelay.toMicros(staticDelayMs)
 * ```
 *
 * (Both Kotlin clients apply exactly this at their playout scheduler's
 * scheduling delta: Android TV in AudioPlayer, the companion app in
 * SendspinAudioPlayer.playoutDeltaUs — report-only until 2026-07-18.
 * Persistence itself — SharedPreferences / DataStore — stays app-side.)
 */
object StaticDelay {

    /** Spec floor — static_delay_ms is never negative on the wire. */
    const val MIN_MS = 0

    /** Spec ceiling for static_delay_ms. */
    const val MAX_MS = 5_000

    /** Clamp a server-supplied delay to the spec range before persisting/applying. */
    fun clamp(ms: Int): Int = ms.coerceIn(MIN_MS, MAX_MS)

    /**
     * Resolve an incoming `set_static_delay` argument: clamp when present,
     * fall back to [fallbackMs] when the command carried no value. The
     * fallback policy is the app's (Android TV keeps its current value,
     * the companion app resets to 0); the clamp is shared.
     */
    fun resolve(incomingMs: Int?, fallbackMs: Int): Int = clamp(incomingMs ?: fallbackMs)

    /** ms → µs for the playout-target subtraction (see class doc for the contract). */
    fun toMicros(ms: Int): Long = ms.toLong() * 1_000L
}
