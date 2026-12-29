package com.sendspin.core

import com.sendspin.logging.SpinLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Time synchronization manager for Sendspin.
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
 * API surface kept compatible with the prior EMA implementation:
 *   - update(SendspinProtocol.Message.ServerTime)
 *   - offsetUs: StateFlow<Long>
 *   - rttUs: StateFlow<Long>
 *
 * New addition: serverToLocalTime(serverTsUs) does drift-corrected conversion
 * at the moment of call. Prefer it over `frame.timestampUs - offsetUs.value`
 * for playback timing — that pattern misses drift accumulated since the last
 * sync sample.
 *
 * Ported from the companion app's SendspinSyncManager.kt (2026-05-17). See
 * `../../../../ARCHITECTURE.md` § "Time Synchronization" for full algorithm
 * notes including tuning rationale.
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
        // R = (rtt × MEAS_RTT_FRACTION)² + R_FLOOR. The /4 reflects that real
        // WiFi paths are rarely perfectly asymmetric — offset error is
        // typically a fraction of RTT/2, not the worst-case bound.
        private const val MEAS_RTT_FRACTION = 0.25
        private const val R_FLOOR = 100.0            // (10 µs)² quantization floor

        // ---- Outlier rejection ----
        private const val MAX_RTT_US = 100_000L      // hard cap — beyond this isn't network jitter
        private const val OUTLIER_SIGMA = 4.0        // reject |innovation| / √S above this many σ

        // ---- Convergence criteria ----
        private const val MIN_ACCEPTED_SAMPLES = 3
        private const val SYNC_OFFSET_STDDEV_US = 2_000.0  // isSynchronized once σ(offset) < 2 ms

        // Latency estimate smoothing (EMA on rtt/2)
        private const val LATENCY_ALPHA = 0.3
    }

    // ---- State estimate ----
    private var offsetEstimate: Double = 0.0
    private var driftPpm: Double = 0.0
    // Covariance P (symmetric 2x2):  [[P00, P01], [P01, P11]]
    private var P00: Double = 0.0
    private var P01: Double = 0.0
    private var P11: Double = INITIAL_DRIFT_VAR
    private var lastMeasurementUs: Long = 0L
    private var initialized = false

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
     * Process a server/time response from the server.
     */
    fun update(sample: SendspinProtocol.Message.ServerTime) {
        sampleCount++
        val clientReceived = monotonicUs()
        val rtt = (clientReceived - sample.clientTransmitted) -
                (sample.serverTransmitted - sample.serverReceived)
        val rawOffset = ((sample.serverReceived - sample.clientTransmitted) +
                (sample.serverTransmitted - clientReceived)) / 2

        if (rtt < 0 || rtt > MAX_RTT_US) {
            rejectedCount++
            if (rtt >= 0) SpinLog.w(TAG, "Reject sync: rtt=${rtt}µs (cap=${MAX_RTT_US}µs)")
            return
        }

        val nowUs = clientReceived
        val rttHalf = rtt / 2.0
        val R = (rtt * MEAS_RTT_FRACTION) * (rtt * MEAS_RTT_FRACTION) + R_FLOOR

        if (!initialized) {
            offsetEstimate = rawOffset.toDouble()
            driftPpm = 0.0
            P00 = R
            P01 = 0.0
            P11 = INITIAL_DRIFT_VAR
            lastMeasurementUs = nowUs
            initialized = true

            acceptedCount++
            _offsetUs.value = rawOffset
            _rttUs.value = rtt
            SpinLog.i(TAG, "Kalman seeded: offset=${rawOffset}µs R=${R.toLong()} " +
                    "σ_offset=${sqrt(R).toLong()}µs σ_drift=${sqrt(INITIAL_DRIFT_VAR).toInt()}ppm")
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
            SpinLog.w(TAG, "Reject sync (outlier): y=${y.toLong()}µs ${"%.1f".format(normInnov)}σ " +
                    "rtt=${rtt}µs (acc=$acceptedCount rej=$rejectedCount)")
            return
        }

        // Kalman gain
        val K0 = P00 / S
        val K1 = P01 / S

        // State update
        offsetEstimate += K0 * y
        driftPpm += K1 * y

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
                SpinLog.i(TAG, "Time synchronized: offset=${offsetEstimate.toLong()}µs " +
                        "drift=${"%.2f".format(driftPpm)}ppm σ_offset=${sigmaOffset.toLong()}µs " +
                        "(accepted=$acceptedCount rejected=$rejectedCount)")
            }
        }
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

    /** Current drift estimate (ppm). Server-vs-client clock rate difference. */
    fun driftPpm(): Double = driftPpm

    /** Current 1-σ uncertainty in offset (µs). Lower = filter is more confident. */
    fun offsetStddevUs(): Long = sqrt(P00).toLong()
}
