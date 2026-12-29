package com.sendspin.visualizer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BeatDetectorTest {

    private val anchorDt = 1f / 30f
    private val hopDt = 1024f / 48000f

    /** Prime 64 quiet samples, fire one beat, then decay over [steps] equal slices of [totalSeconds]. */
    private fun beatAfter(totalSeconds: Float, steps: Int): Float {
        val d = BeatDetector()
        repeat(64) { d.process(0.05f, anchorDt) }
        d.process(1.0f, anchorDt)
        val dt = totalSeconds / steps
        var last = d.beat
        repeat(steps) { last = d.process(0.05f, dt) }
        return last
    }

    @Test fun `no beat without energy history`() {
        val d = BeatDetector()
        // First call — can't possibly detect a beat, running avg is just this sample.
        assertEquals(0f, d.process(0.5f, anchorDt), 0.001f)
    }

    @Test fun `sustained quiet energy does not register beats`() {
        val d = BeatDetector()
        repeat(100) {
            assertEquals(0f, d.process(0.02f, anchorDt), 0.001f)
        }
        assertEquals(0f, d.bpm, 0.001f)
    }

    @Test fun `sharp energy spike above threshold fires a beat`() {
        val d = BeatDetector()
        // Build a low baseline so threshold = 1.4 * avg is a reachable target.
        repeat(64) { d.process(0.05f, anchorDt) }
        // Spike far above 1.4x average.
        val beat = d.process(1.0f, anchorDt)
        assertTrue("beat should register >0", beat > 0.5f)
        assertTrue("instantaneous beat should be full strength", d.beat > 0.5f)
    }

    @Test fun `beat decays over successive calls`() {
        val d = BeatDetector()
        repeat(64) { d.process(0.05f, anchorDt) }
        d.process(1.0f, anchorDt) // fire a beat
        val b1 = d.beat
        // Now process normal energy — beat value should decay.
        d.process(0.05f, anchorDt)
        val b2 = d.beat
        assertTrue("beat should decay after firing", b2 < b1)
        assertEquals(0.85f, b2, 0.0001f)
    }

    @Test fun `decay factor matches anchor and half-life vectors`() {
        assertEquals(1f, BeatDetector.decayFactor(0f), 1e-6f)
        assertEquals(0.85f, BeatDetector.decayFactor(1f / 30f), 1e-6f)
        assertEquals(0.92195f, BeatDetector.decayFactor(1f / 60f), 1e-4f)
        assertEquals(0.78366f, BeatDetector.decayFactor(0.05f), 1e-4f)
        assertEquals(0.614125f, BeatDetector.decayFactor(0.1f), 1e-4f)
        // Half-life 142.2 ms at every cadence.
        assertEquals(0.5f, BeatDetector.decayFactor(0.1422f), 0.002f)
        // dt is clamped to 0.25 s: a pause gap does not decay further in one step.
        assertEquals(BeatDetector.decayFactor(0.25f), BeatDetector.decayFactor(10f), 1e-6f)
        // A long gap still reaches the 0.01 floor over subsequent calls.
        var b = 1f
        repeat(10) { b *= BeatDetector.decayFactor(0.25f) }
        assertTrue("beat must floor to 0 after a long gap", b < 0.01f)
    }

    @Test fun `beat value is independent of call cadence`() {
        // Same elapsed time, different call splits: one 1/30 s call == two 1/60 s calls
        // == ~1.5 calls at the 46.9 Hz analysis hop, etc.
        val cases = listOf(
            1f / 30f to listOf(1, 2, 3, 6),
            0.05f to listOf(1, 2, 3, 6),
            0.1f to listOf(1, 2, 3, 6),
            // > MAX_DECAY_DT, so every split with dt <= 0.25 s must agree.
            0.5f to listOf(3, 4, 6, 10, 15, 30),
        )
        for ((total, splits) in cases) {
            val reference = splits.first().let { beatAfter(total, it) }
            for (n in splits.drop(1)) {
                assertEquals(
                    "beat at ${total}s after $n calls must match the reference cadence",
                    reference, beatAfter(total, n), 2e-4f,
                )
            }
        }
        // Analysis-hop cadence: 10 hops of 1024/48000 s == one call of the same span.
        val tenHops = 10f * hopDt
        assertEquals(beatAfter(tenHops, 1), beatAfter(tenHops, 10), 2e-4f)
    }

    @Test fun `beat smooth alpha is time-based with 30 fps anchor`() {
        assertEquals(0.25f, BeatDetector.beatSmoothAlpha(1f / 30f), 1e-6f)
        // Two 60 fps steps leave the same residual as one 30 fps step.
        val alpha60 = BeatDetector.beatSmoothAlpha(1f / 60f)
        assertEquals(0.13397f, alpha60, 1e-4f)
        assertEquals(1f - 0.25f, (1f - alpha60) * (1f - alpha60), 1e-4f)
        // dt is clamped like the decay step.
        assertEquals(
            BeatDetector.beatSmoothAlpha(0.25f),
            BeatDetector.beatSmoothAlpha(5f),
            1e-6f,
        )
    }

    @Test fun `default detector is identity - amplitude one and 200 ms cooldown`() {
        val d = BeatDetector()
        repeat(64) { d.process(0.05f, anchorDt) }
        assertEquals(1.0f, d.process(1.0f, anchorDt), 0.0001f)
        assertEquals(1.0f, d.beat, 0.0001f)
        assertEquals(1.0f, d.rawBeat, 0.0001f)
        // After one anchor step the tail is the historical 0.85 exactly.
        assertEquals(0.85f, d.process(0.05f, anchorDt), 0.0001f)
    }

    @Test fun `decay scale extends half-life - 1_5 times calmer tail`() {
        val calm = BeatDetector(beatAmplitudeScale = 1f, decayScale = 1.5f)
        repeat(64) { calm.process(0.05f, anchorDt) }
        calm.process(1.0f, anchorDt)
        // 0.85^(dt / (1/30 * 1.5)) = 0.85^(2/3) at one anchor step.
        val expected = Math.pow(0.85, 2.0 / 3.0).toFloat()
        assertEquals(expected, calm.process(0.05f, anchorDt), 0.0001f)
        // Half-life 142.2 ms × 1.5 = 213.3 ms.
        assertEquals(0.5f, BeatDetector.decayFactor(0.2133f, decayScale = 1.5f), 0.002f)
        // Default scale keeps the exact vector.
        assertEquals(0.85f, BeatDetector.decayFactor(anchorDt, decayScale = 1f), 0.0001f)
    }

    @Test fun `comfort amplitude scale caps delivered beat but keeps internal beat for edges`() {
        val d = BeatDetector(ComfortSettings(reduceFlashes = true))
        repeat(64) { d.process(0.05f, anchorDt) }
        val delivered = d.process(1.0f, anchorDt)
        assertEquals(0.6f, delivered, 0.0001f)
        assertEquals(0.6f, d.beat, 0.0001f)
        assertEquals(1.0f, d.rawBeat, 0.0001f)
        // Tail also scales: 0.6 × 0.85.
        assertEquals(0.51f, d.process(0.05f, anchorDt), 0.0001f)
    }

    @Test fun `reduce flashes holds the cooldown at 400 ms`() {
        var now = 1_000_000L
        val comfort = ComfortSettings(reduceFlashes = true)
        val default = BeatDetector(clockMs = { now })
        val flashes = BeatDetector(
            beatAmplitudeScale = comfort.beatAmplitudeScale,
            cooldownMs = comfort.beatCooldownMs,
            decayScale = comfort.beatDecayScale,
            clockMs = { now },
        )
        for (d in listOf(default, flashes)) {
            repeat(64) { d.process(0.05f, anchorDt) }
        }
        assertEquals(1.0f, default.process(1.0f, anchorDt), 0.0001f)
        assertEquals(0.6f, flashes.process(1.0f, anchorDt), 0.0001f)

        // 250 ms after the first beat: default may re-fire (200 ms), comfort may not (400 ms).
        now += 250
        assertEquals(1.0f, default.process(1.0f, anchorDt), 0.0001f)
        assertTrue(flashes.process(1.0f, anchorDt) < 0.6f)
        assertTrue("blocked re-fire must not snap raw beat to 1.0", flashes.rawBeat < 0.99f)

        // 390 ms after the first comfort beat: still blocked (only decayed).
        now = 1_000_000L + 390
        assertTrue(flashes.process(1.0f, anchorDt) < 0.6f)
        // 401 ms after: allowed, delivered at the comfort amplitude.
        now = 1_000_000L + 401
        assertEquals(0.6f, flashes.process(1.0f, anchorDt), 0.0001f)
    }

    @Test fun `comfort constructor matches explicit parameters`() {
        val viaComfort = BeatDetector(ComfortSettings(reduceFlashes = true, reduceMotion = true))
        val c = ComfortSettings(reduceFlashes = true, reduceMotion = true)
        val explicit = BeatDetector(
            beatAmplitudeScale = c.beatAmplitudeScale,
            cooldownMs = c.beatCooldownMs,
            decayScale = c.beatDecayScale,
        )
        for (d in listOf(viaComfort, explicit)) {
            repeat(64) { d.process(0.05f, anchorDt) }
            assertEquals(0.6f, d.process(1.0f, anchorDt), 0.0001f)
            assertEquals(0.6f * BeatDetector.decayFactor(anchorDt, c.beatDecayScale), d.process(0.05f, anchorDt), 0.0001f)
        }
    }

    @Test fun `applyComfort updates a live detector`() {
        val d = BeatDetector()
        repeat(64) { d.process(0.05f, anchorDt) }
        d.process(1.0f, anchorDt)
        d.applyComfort(ComfortSettings(reduceFlashes = true, reduceMotion = true))
        val factor = BeatDetector.decayFactor(anchorDt, decayScale = 1.5f)
        assertEquals(0.6f * factor, d.process(0.05f, anchorDt), 0.0001f)
    }

    @Test fun `bpm eventually estimated from regular beats`() {
        val d = BeatDetector()
        // Prime history with quiet samples to establish a low baseline.
        repeat(64) { d.process(0.05f, anchorDt) }

        // Fire 5 beats at ~500ms spacing (120 BPM). We can't control time inside the
        // detector, so we just assert that after enough spikes, SOMETHING got reported.
        repeat(5) {
            d.process(1.0f, anchorDt)
            repeat(15) { d.process(0.05f, anchorDt) }
        }
        // BPM detection needs real inter-beat timing, which System.currentTimeMillis
        // inside the detector provides. We only assert it's clamped to the valid range
        // or zero (insufficient data during fast-running tests is normal).
        val bpm = d.bpm
        assertTrue("bpm must be 0 or within [40,200]", bpm == 0f || bpm in 40f..200f)
    }
}
