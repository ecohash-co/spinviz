package co.ecohash.sendspin.state

/**
 * Pure buffer-health state machine for the underrun → `client/state{state:error}`
 * contract (I-5 / spec §1.5). One canonical implementation for both Kotlin
 * clients (Wave 4); lineage: tvOS `SchedulerBufferState` → the companion app
 * `SendspinUnderrunMachine` + Android TV `ClientSyncStateMachine`, reconciled
 * here as the union of both machines' semantics.
 *
 * The audio player owns the water-mark thresholds / detection points and any
 * timing layer (Android TV's recovery hysteresis delay, the companion app's
 * full-rebuffer recovery gate stay app-side, exactly like the anti-wedge
 * debounce); this machine owns the transition RULES + dedup + the startup
 * guard, so a momentarily thin buffer can't flap the client/state we report.
 *
 * Contract:
 *  - [onStarved] enters ERROR (returns the transition → caller emits
 *    client/state{error} + mutes) only when armed and not already in error.
 *    Repeated starves while in error are no-ops (anti-spam dedup).
 *  - [onRecovered] returns to SYNCHRONIZED (returns the transition → caller
 *    emits client/state{synchronized} + unmutes) only when currently in error.
 *    A recovery signal while already synchronized (e.g. an ordinary first
 *    start, or a stale hysteresis window) is a no-op.
 *  - [onPlaybackStarted] arms detection once real playout has begun, so
 *    initial pre-first-chunk buffering is NEVER mistaken for an underrun.
 *  - [reset] clears back to SYNCHRONIZED and restores the construction-time
 *    arming (per-connection / per-stream state).
 *
 * Arming models (both donors preserved):
 *  - the companion app: constructs with the default `armedOnReset = false` and calls
 *    [onPlaybackStarted] when playout actually begins — a starve before the
 *    first chunk plays is swallowed here.
 *  - Android TV: constructs with `armedOnReset = true` (always armed) because
 *    its AudioPlayer only raises the underrun callback during active playout —
 *    the startup guard lives upstream of this machine.
 *
 * Emits only [ClientSyncState.SYNCHRONIZED] / [ClientSyncState.ERROR] — never
 * BUFFERING (see [ClientSyncState] for why the vocabulary is wider than what
 * we send).
 *
 * Not thread-safe — callers guard it with their own lock/single-thread player
 * loop.
 */
class UnderrunStateMachine(private val armedOnReset: Boolean = false) {

    var state: ClientSyncState = ClientSyncState.SYNCHRONIZED
        private set

    private var armed = armedOnReset

    val isError: Boolean get() = state == ClientSyncState.ERROR

    /** Playout has begun (or resumed after a rebuffer) — arm underrun detection. */
    fun onPlaybackStarted() {
        armed = true
    }

    /**
     * The active-playout jitter buffer starved. Returns [ClientSyncState.ERROR]
     * on a real transition (armed && not already in error) — the caller emits
     * client/state{error} + mutes — else null (not armed, or already in error
     * ⇒ dedup, no client/state spam).
     */
    fun onStarved(): ClientSyncState? {
        if (!armed || state == ClientSyncState.ERROR) return null
        state = ClientSyncState.ERROR
        return ClientSyncState.ERROR
    }

    /**
     * The buffer refilled and playout resumed (after any app-side hysteresis).
     * Returns [ClientSyncState.SYNCHRONIZED] on a real transition (was in
     * error) — the caller emits client/state{synchronized} + unmutes — else
     * null (already synchronized ⇒ dedup, e.g. an ordinary first start).
     */
    fun onRecovered(): ClientSyncState? {
        if (state != ClientSyncState.ERROR) return null
        state = ClientSyncState.SYNCHRONIZED
        return ClientSyncState.SYNCHRONIZED
    }

    /**
     * New stream / stop / connection clear: back to SYNCHRONIZED with the
     * construction-time arming restored.
     */
    fun reset() {
        state = ClientSyncState.SYNCHRONIZED
        armed = armedOnReset
    }
}
