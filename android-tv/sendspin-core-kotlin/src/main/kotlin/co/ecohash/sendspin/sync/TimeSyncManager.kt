package co.ecohash.sendspin.sync

import co.ecohash.sendspin.CoreLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Time synchronization manager for Sendspin — SHARED CORE (Wave 4).
 *
 * This is the canonical cross-client implementation. Lineage: the companion app
 * SendspinSyncManager (2026-05-17) → SpinViz android-tv TimeSyncManager →
 * Wave 5 flood-hardening (drift clamp + outlier-storm re-seed, 2026-07-18,
 * live-verified grouped 96 kHz) → extracted here. Both Kotlin clients consume
 * THIS class; do not fork it back into an app repo.
 *
 * Implements the 2-D Kalman filter recommended by the Sendspin spec for the
 * time filter. State vector is [offset_µs, drift_ppm] in the local monotonic
 * clock domain (System.nanoTime). Drift is tracked explicitly so the offset
 * can be projected forward between sync samples instead of held static —
 * crucial because two clients with relative crystal drift of 100 ppm
 * accumulate 0.2 ms per 2 s sync interval.
 *
 * State transition (constant-drift model):
 *   offset(t+dt) = offset(t) + drift * dt_sec
 *   drift(t+dt)  = drift(t)
 *
 * Measurement model (we directly observe offset, never drift):
 *   z = offset + v ,   v ~ N(0, R)   with  R = (rtt·MEAS_RTT_FRACTION)² + R_FLOOR
 *
 * High-RTT samples are downweighted automatically because they carry more
 * potential asymmetry bias. Outlier rejection uses normalized innovation
 * (|y|/√S > OUTLIER_SIGMA), which adapts to the filter's current confidence.
 *
 * IMPORTANT: both the client transmit timestamp and the receive stamp read
 * here MUST come from System.nanoTime()/1000 (see [TimeSample]).
 *
 * API surface:
 *   - update(TimeSample) / update(TimeSample, clientReceivedUs)
 *   - offsetUs / rttUs / isSynchronized: StateFlow
 *   - serverToLocalTime(serverTsUs) — drift-corrected conversion at call time.
 *     Prefer it over `serverTs - offsetUs.value` for playback timing.
 *   - syncIntervalMs() — adaptive client/time cadence recommendation.
 */
class TimeSyncManager {

    companion object {
        private const val TAG = "TimeSyncManager"

        // ---- Initial uncertainty ----
        // Drift is completely unknown at startup; use a large variance so the
        // first few samples dominate the drift estimate via Kalman gain.
        private const val INITIAL_DRIFT_VAR = 1.0e6  // (1000 ppm)² — very loose

        // ---- Process noise (per second of dt) ----
        private const val Q_OFFSET_PER_SEC = 100.0   // 10 µs/s stddev — sub-µs unmodeled jitter
        private const val Q_DRIFT_PER_SEC = 0.01     // 0.1 ppm/s stddev — slow temperature drift

        // ---- Measurement noise ----
        // R = (rtt × MEAS_RTT_FRACTION)² + R_FLOOR. The fraction reflects that
        // real WiFi paths are rarely perfectly asymmetric — offset error is
        // typically a fraction of RTT/2, not the worst-case bound.
        private const val MEAS_RTT_FRACTION = 0.25
        private const val R_FLOOR = 100.0            // (10 µs)² quantization floor

        // ---- Outlier rejection ----
        private const val MAX_RTT_US = 100_000L      // hard cap — beyond this isn't network jitter
        private const val OUTLIER_SIGMA = 4.0        // reject |innovation| / √S above this many σ

        // ---- Flood robustness (Wave 5 / 96 kHz grouped stall) ----
        // A 96 kHz stream start floods the shared WebSocket (server dumps its
        // full write-ahead at once) and head-of-line-blocks the client/time
        // ping-pong: RTT spikes past MAX_RTT_US and every sample is rejected.
        // Coasting on the last good offset + drift is CORRECT during such a
        // storm — but only if drift is physically sane. Early accepted samples
        // taken while P11 is still loose can yank the drift estimate to
        // thousands of µs/s, which then projects the offset away by SECONDS
        // during the storm. Real crystal drift is <±200 ppm, so clamp hard.
        private const val MAX_DRIFT_US_PER_SEC = 500.0

        // Escape hatch: if the filter has locked onto a bad offset (seeded or
        // updated from flood-biased samples), every subsequent GOOD sample
        // becomes a 5-10σ outlier and is rejected forever — the filter can
        // never self-heal. A run of consecutive σ-rejections whose RTT is
        // clean (below RESEED_RTT_US) means the *measurements* agree with each
        // other and disagree with the state → the state is wrong. Re-seed from
        // the current sample. Cap-rejections (high RTT) never count: those are
        // the expected storm, and coasting through them is the right response.
        private const val RESEED_AFTER_CLEAN_REJECTS = 5
        private const val RESEED_RTT_US = 30_000L

        // ---- Convergence criteria ----
        private const val MIN_ACCEPTED_SAMPLES = 3
        private const val SYNC_OFFSET_STDDEV_US = 2_000.0  // isSynchronized once σ(offset) < 2 ms

        // ---- Snapshot / restore (cold-start convergence) ----
        // A restarted client re-learns the clock from nothing, and on a noisy path
        // that is SLOW: with rtt≈67 ms, R = (rtt·0.25)² = (16.8 ms)², so σ_offset
        // falls as 16.8/√n ms and needs ~70 ACCEPTED samples to reach the 2 ms sync
        // threshold — ~30 s at the 200 ms unsynchronized cadence with half the
        // samples rejected. Measured on the companion app 2026-08-05: an app restart 25 s
        // before playback started left the player unsynchronized, so it began in
        // immediate mode ~1.4 s out and stayed there until the re-anchor fired.
        //
        // Restoring the estimate makes that window disappear. It is sound ONLY
        // while the local monotonic clock is continuous with the one the snapshot
        // was taken against — the caller MUST enforce same-boot-session and pass
        // [monotonicFrozenUs] for any suspend the monotonic clock did not count.
        private const val MAX_SNAPSHOT_AGE_US = 6L * 3600L * 1_000_000L
        // Honest extra uncertainty for everything the snapshot cannot model
        // (suspend accounting slop, server-side NTP steps between runs).
        private const val RESTORE_EXTRA_VAR = 500.0 * 500.0
        // A restored state is a CLAIM until a live sample agrees with it. If this
        // many consecutive samples are rejected while unconfirmed, the claim is
        // wrong — drop it and cold-seed. Guards against a server clock that
        // stepped while we were gone, which no boot check can catch. (The normal
        // RESEED_AFTER_CLEAN_REJECTS path cannot help here: it requires clean-RTT
        // samples, and a path bad enough to need a restore rarely produces them.)
        private const val RESTORE_CONFIRM_REJECT_LIMIT = 10

        // Latency estimate smoothing (EMA on rtt)
        private const val LATENCY_ALPHA = 0.3
    }

    // ---- State estimate ----
    // The projection fields (offset/drift/lastMeasurement/initialized) are
    // @Volatile: update() runs on the transport reader thread while
    // serverToLocalTime() is called per-tick from the audio playback thread
    // (lazy timestamp conversion). A momentarily inconsistent triple read
    // costs sub-ms (drift is clamped), which is acceptable lock-free.
    @Volatile private var offsetEstimate: Double = 0.0
    @Volatile private var driftPpm: Double = 0.0
    // Covariance P (symmetric 2x2):  [[P00, P01], [P01, P11]] — reader thread only.
    private var P00: Double = 0.0
    private var P01: Double = 0.0
    private var P11: Double = INITIAL_DRIFT_VAR
    @Volatile private var lastMeasurementUs: Long = 0L
    @Volatile private var initialized = false

    private val _offsetUs = MutableStateFlow(0L)
    val offsetUs: StateFlow<Long> = _offsetUs

    private val _rttUs = MutableStateFlow(0L)
    val rttUs: StateFlow<Long> = _rttUs

    private val _isSynchronized = MutableStateFlow(false)
    val isSynchronized: StateFlow<Boolean> = _isSynchronized

    // ---- Statistics ----
    private var sampleCount = 0
    private var acceptedCount = 0
    private var rejectedCount = 0
    // Consecutive σ-outlier rejections with clean RTT (see RESEED_* above).
    private var cleanRejectStreak = 0
    // Set by [restore] until a live sample agrees; see RESTORE_CONFIRM_REJECT_LIMIT.
    private var restoredUnconfirmed = false
    private var restoreRejectStreak = 0

    /**
     * Optional per-sample diagnostics tap, invoked after every processed sample
     * (accepted, rejected, seeded or re-seeded). Consumers use it for verbose
     * sync tracing (e.g. the companion app's "Sync #N (acc=/rej=)" log line) without
     * the shared core dictating a log format. Never invoked re-entrantly.
     */
    @Volatile
    var onSample: ((diag: SampleDiag) -> Unit)? = null

    /** Snapshot handed to [onSample] after each processed sample. */
    data class SampleDiag(
        val sampleNo: Int,
        val accepted: Boolean,
        val rawOffsetUs: Long,
        val filteredOffsetUs: Long,
        val driftPpm: Double,
        val rttUs: Long,
        val sigmaOffsetUs: Long,
        val acceptedCount: Int,
        val rejectedCount: Int,
    )

    /**
     * Count a rejection against an unconfirmed restored state. Cap-rejections
     * (high RTT) count here, unlike [cleanRejectStreak] — on a path bad enough
     * to need a restore, clean-RTT samples may never arrive, and a wrong restored
     * offset must not be able to outlive every sample that disagrees with it.
     */
    private fun noteRejectionWhileUnconfirmed() {
        if (!restoredUnconfirmed) return
        if (++restoreRejectStreak >= RESTORE_CONFIRM_REJECT_LIMIT) {
            CoreLog.w(TAG, "Restored clock unconfirmed after $restoreRejectStreak rejected samples " +
                    "— dropping it so the next usable sample seeds cold")
            restoredUnconfirmed = false
            restoreRejectStreak = 0
            initialized = false
            _isSynchronized.value = false
        }
    }

    private fun emitDiag(accepted: Boolean, rawOffset: Long, rtt: Long) {
        onSample?.invoke(
            SampleDiag(
                sampleNo = sampleCount,
                accepted = accepted,
                rawOffsetUs = rawOffset,
                filteredOffsetUs = offsetEstimate.toLong(),
                driftPpm = driftPpm,
                rttUs = rtt,
                sigmaOffsetUs = sqrt(P00).toLong(),
                acceptedCount = acceptedCount,
                rejectedCount = rejectedCount,
            )
        )
    }

    private fun monotonicUs(): Long = System.nanoTime() / 1000L

    /**
     * Predict step: advance state and covariance to nowUs.
     */
    private fun advanceTo(nowUs: Long) {
        if (!initialized) return
        val dtUs = (nowUs - lastMeasurementUs).toDouble()
        if (dtUs <= 0.0) return
        val dtSec = dtUs / 1_000_000.0

        // State: x_pred = F @ x  where F = [[1, dtSec], [0, 1]]
        offsetEstimate += driftPpm * dtSec
        // driftPpm unchanged

        // Covariance: P_pred = F @ P @ F^T + Q
        val newP00 = P00 + 2.0 * dtSec * P01 + dtSec * dtSec * P11 + Q_OFFSET_PER_SEC * dtSec
        val newP01 = P01 + dtSec * P11
        val newP11 = P11 + Q_DRIFT_PER_SEC * dtSec
        P00 = newP00
        P01 = newP01
        P11 = newP11

        lastMeasurementUs = nowUs
    }

    /**
     * Pure projection of offset to a given local-monotonic timestamp.
     */
    private fun projectOffsetTo(timeUs: Long): Double {
        if (!initialized) return offsetEstimate
        val dtUs = (timeUs - lastMeasurementUs).toDouble()
        return offsetEstimate + driftPpm * (dtUs / 1_000_000.0)
    }

    /**
     * Process a server/time response, reading the local monotonic receive stamp
     * internally. Prefer this in production.
     */
    fun update(sample: TimeSample) = update(sample, monotonicUs())

    /**
     * Process a server/time response with an explicit local-monotonic receive
     * timestamp (µs). Public for deterministic testing with synthetic samples
     * and injectable clocks (both consumers' test suites use it); production
     * code uses the single-argument overload, which feeds System.nanoTime()/1000.
     */
    fun update(sample: TimeSample, clientReceivedUs: Long) {
        sampleCount++
        val rtt = (clientReceivedUs - sample.clientTransmitted) -
                (sample.serverTransmitted - sample.serverReceived)
        val rawOffset = ((sample.serverReceived - sample.clientTransmitted) +
                (sample.serverTransmitted - clientReceivedUs)) / 2

        if (rtt < 0 || rtt > MAX_RTT_US) {
            rejectedCount++
            if (rtt >= 0) CoreLog.w(TAG, "Reject sync: rtt=${rtt}µs (cap=${MAX_RTT_US}µs)")
            noteRejectionWhileUnconfirmed()
            emitDiag(accepted = false, rawOffset = rawOffset, rtt = rtt)
            return
        }

        val nowUs = clientReceivedUs
        val R = (rtt * MEAS_RTT_FRACTION) * (rtt * MEAS_RTT_FRACTION) + R_FLOOR

        if (!initialized) {
            seed(rawOffset, rtt, R, nowUs)
            CoreLog.i(TAG, "Kalman seeded: offset=${rawOffset}µs R=${R.toLong()} " +
                    "σ_offset=${sqrt(R).toLong()}µs σ_drift=${sqrt(INITIAL_DRIFT_VAR).toInt()}ppm")
            emitDiag(accepted = true, rawOffset = rawOffset, rtt = rtt)
            return
        }

        advanceTo(nowUs)

        // Innovation y = rawOffset - offsetEstimate
        val y = rawOffset - offsetEstimate
        // Innovation covariance S = P00 + R
        val S = P00 + R

        // Outlier rejection via normalized innovation
        val normInnov = abs(y) / sqrt(S)
        if (normInnov > OUTLIER_SIGMA) {
            rejectedCount++
            // Self-heal: a run of mutually-consistent CLEAN-RTT samples all
            // rejected as outliers means the filter state is wrong, not the
            // network. Re-seed from this sample instead of rejecting forever.
            if (rtt <= RESEED_RTT_US) {
                cleanRejectStreak++
                if (cleanRejectStreak >= RESEED_AFTER_CLEAN_REJECTS) {
                    CoreLog.w(TAG, "Re-seeding Kalman after $cleanRejectStreak consecutive clean-RTT " +
                            "outlier rejections: state offset=${offsetEstimate.toLong()}µs vs " +
                            "measured=${rawOffset}µs (rtt=${rtt}µs) — filter had locked onto a bad offset")
                    seed(rawOffset, rtt, R, nowUs)
                    emitDiag(accepted = true, rawOffset = rawOffset, rtt = rtt)
                    return
                }
            }
            // A restored estimate that every live sample disagrees with is a wrong
            // claim, not a noisy network — abandon it and cold-seed from this one.
            if (restoredUnconfirmed && ++restoreRejectStreak >= RESTORE_CONFIRM_REJECT_LIMIT) {
                CoreLog.w(TAG, "Restored clock rejected by $restoreRejectStreak consecutive samples " +
                        "(state=${offsetEstimate.toLong()}µs vs measured=${rawOffset}µs) — " +
                        "discarding it and seeding cold")
                restoredUnconfirmed = false
                _isSynchronized.value = false
                seed(rawOffset, rtt, R, nowUs)
                emitDiag(accepted = true, rawOffset = rawOffset, rtt = rtt)
                return
            }
            CoreLog.w(TAG, "Reject sync (outlier): y=${y.toLong()}µs ${"%.1f".format(normInnov)}σ " +
                    "rtt=${rtt}µs (acc=$acceptedCount rej=$rejectedCount streak=$cleanRejectStreak)")
            emitDiag(accepted = false, rawOffset = rawOffset, rtt = rtt)
            return
        }
        cleanRejectStreak = 0
        // A live sample agreed with the restored state — it stands confirmed.
        restoredUnconfirmed = false
        restoreRejectStreak = 0

        // Kalman gain
        val K0 = P00 / S
        val K1 = P01 / S

        // State update
        offsetEstimate += K0 * y
        // Clamp drift to physical crystal reality (±MAX_DRIFT_US_PER_SEC).
        // While P11 is still loose, one biased sample can otherwise yank drift
        // to thousands of µs/s — which projects the offset away by seconds
        // during a sync-storm coast (the 96 kHz grouped stall).
        driftPpm = (driftPpm + K1 * y).coerceIn(-MAX_DRIFT_US_PER_SEC, MAX_DRIFT_US_PER_SEC)

        // Covariance update P = (I - K @ H) @ P
        val newP00 = (1.0 - K0) * P00
        val newP01 = (1.0 - K0) * P01
        val newP11 = P11 - K1 * P01
        P00 = if (newP00 > 0.0) newP00 else 1e-6
        P01 = newP01
        P11 = if (newP11 > 0.0) newP11 else 1e-6

        acceptedCount++
        _offsetUs.value = offsetEstimate.toLong()
        _rttUs.value = (_rttUs.value * (1.0 - LATENCY_ALPHA) + rtt * LATENCY_ALPHA).toLong()

        if (!_isSynchronized.value && acceptedCount >= MIN_ACCEPTED_SAMPLES) {
            val sigmaOffset = sqrt(P00)
            if (sigmaOffset < SYNC_OFFSET_STDDEV_US) {
                _isSynchronized.value = true
                CoreLog.i(TAG, "Time synchronized: offset=${offsetEstimate.toLong()}µs " +
                        "drift=${"%.2f".format(driftPpm)}ppm σ_offset=${sigmaOffset.toLong()}µs " +
                        "(accepted=$acceptedCount rejected=$rejectedCount)")
            }
        }
        emitDiag(accepted = true, rawOffset = rawOffset, rtt = rtt)
    }

    /**
     * (Re-)seed the filter from a single sample: offset = raw measurement,
     * drift unknown (loose variance so the next samples re-learn it). Used at
     * first lock and by the outlier-storm escape hatch.
     */
    private fun seed(rawOffset: Long, rtt: Long, R: Double, nowUs: Long) {
        offsetEstimate = rawOffset.toDouble()
        driftPpm = 0.0
        P00 = R
        P01 = 0.0
        P11 = INITIAL_DRIFT_VAR
        lastMeasurementUs = nowUs
        initialized = true
        cleanRejectStreak = 0
        acceptedCount++
        _offsetUs.value = rawOffset
        _rttUs.value = rtt
    }

    /**
     * Convert a server timestamp to local playback time, drift-projected to *now*.
     *
     * Prefer this over `serverTs - offsetUs.value` for playback timing — that
     * pattern uses the offset measured at the last sync sample, which may be
     * up to a sync interval old. Drift accumulated since then is lost.
     */
    fun serverToLocalTime(serverTimestampUs: Long): Long {
        return serverTimestampUs - projectOffsetTo(monotonicUs()).toLong()
    }

    /**
     * Recommended interval (ms) before the next client/time send. Mirrors the
     * reference client's adaptive cadence: 200 ms until synchronized, then wider
     * as the offset estimate tightens. Callers add re-sync bursts on stream/start.
     */
    fun syncIntervalMs(): Long {
        if (!_isSynchronized.value) return 200L
        val err = sqrt(P00)
        return when {
            err < 1_000.0 -> 3_000L
            err < 2_000.0 -> 1_000L
            err < 5_000.0 -> 500L
            else -> 200L
        }
    }

    /**
     * Serializable clock estimate, for carrying convergence across a client
     * restart. [anchorMonotonicUs] is the local monotonic stamp the estimate is
     * valid at — a snapshot is meaningless against a different monotonic epoch,
     * so a consumer MUST discard it across a reboot.
     */
    data class ClockSnapshot(
        val offsetUs: Long,
        val driftPpm: Double,
        val p00: Double,
        val p01: Double,
        val p11: Double,
        val anchorMonotonicUs: Long,
    )

    /**
     * Current estimate, or null if the filter has never locked.
     *
     * Call from the thread that feeds [update] — the covariance fields are not
     * volatile, so a snapshot taken from another thread can tear. Consumers
     * typically capture it from the [onSample] tap, which already runs there.
     */
    fun snapshot(): ClockSnapshot? {
        if (!initialized) return null
        return ClockSnapshot(
            offsetUs = offsetEstimate.toLong(),
            driftPpm = driftPpm,
            p00 = P00,
            p01 = P01,
            p11 = P11,
            anchorMonotonicUs = lastMeasurementUs,
        )
    }

    /**
     * Seed the filter from a previous run so playback does not have to wait out
     * a cold convergence (see MAX_SNAPSHOT_AGE_US for why that is slow).
     *
     * The caller owns validity: only pass a snapshot taken in THIS boot session,
     * against THIS server. [monotonicFrozenUs] is real time that elapsed while
     * the monotonic clock was suspended (on Android: BOOTTIME elapsed minus
     * MONOTONIC elapsed) — the server's clock ran through it and ours did not,
     * so it is added to the offset.
     *
     * The restored state is treated as unconfirmed until a live sample agrees
     * with it, so a server clock that stepped while we were gone self-corrects.
     *
     * @return true if the snapshot was applied; false if it was stale, invalid,
     *   or the filter is already live (a running filter is never clobbered).
     */
    fun restore(
        snapshot: ClockSnapshot,
        monotonicFrozenUs: Long = 0L,
        nowUs: Long = monotonicUs(),
    ): Boolean {
        if (initialized) return false
        if (!snapshot.driftPpm.isFinite() || !snapshot.p00.isFinite() ||
            !snapshot.p01.isFinite() || !snapshot.p11.isFinite()
        ) return false
        if (snapshot.p00 <= 0.0 || snapshot.p11 <= 0.0) return false
        if (monotonicFrozenUs < 0L) return false

        val monoGapUs = nowUs - snapshot.anchorMonotonicUs
        if (monoGapUs < 0L) return false  // different monotonic epoch — caller missed a reboot
        val realElapsedUs = monoGapUs + monotonicFrozenUs
        if (realElapsedUs > MAX_SNAPSHOT_AGE_US) return false

        val dtSec = realElapsedUs / 1_000_000.0
        val drift = snapshot.driftPpm.coerceIn(-MAX_DRIFT_US_PER_SEC, MAX_DRIFT_US_PER_SEC)

        // Project the stored estimate to now over REAL elapsed time (monotonic gap
        // plus any suspend), mirroring advanceTo's predict step. Done inline rather
        // than via advanceTo so the suspend is counted in both the state and the
        // covariance instead of only the offset.
        offsetEstimate = snapshot.offsetUs + monotonicFrozenUs + drift * dtSec
        driftPpm = drift
        P00 = snapshot.p00 + 2.0 * dtSec * snapshot.p01 + dtSec * dtSec * snapshot.p11 +
                Q_OFFSET_PER_SEC * dtSec + RESTORE_EXTRA_VAR
        P01 = snapshot.p01 + dtSec * snapshot.p11
        P11 = snapshot.p11 + Q_DRIFT_PER_SEC * dtSec
        lastMeasurementUs = nowUs
        initialized = true
        cleanRejectStreak = 0
        restoredUnconfirmed = true
        restoreRejectStreak = 0

        _offsetUs.value = offsetEstimate.toLong()
        val sigma = sqrt(P00)
        // A long gap inflates P00 through the dt²·P11 term, so an estimate that is
        // no longer worth trusting fails this test on its own and we start cold.
        if (sigma < SYNC_OFFSET_STDDEV_US) _isSynchronized.value = true

        CoreLog.i(TAG, "Clock restored: offset=${offsetEstimate.toLong()}µs " +
                "drift=${"%.2f".format(driftPpm)}ppm σ_offset=${sigma.toLong()}µs " +
                "age=${realElapsedUs / 1000}ms (frozen=${monotonicFrozenUs / 1000}ms) " +
                "synchronized=${_isSynchronized.value}")
        return true
    }

    /** Current drift estimate (ppm). Server-vs-client clock rate difference. */
    fun driftPpm(): Double = driftPpm

    /** Current 1-σ uncertainty in offset (µs). Lower = filter is more confident. */
    fun offsetStddevUs(): Long = sqrt(P00).toLong()
}
