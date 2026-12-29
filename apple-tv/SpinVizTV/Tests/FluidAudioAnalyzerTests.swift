// ABOUTME: Rig-faithful fluid audio feature chain — spectral centroid on synthetic
// ABOUTME: spectra, flux self-normalization, beat detector, silence decay.

import XCTest

final class FluidAudioAnalyzerTests: XCTestCase {
    private let binHz: Float = 48_000.0 / 1024.0 // ≈ 46.875

    private func spectrum(peaks: [(hz: Float, mag: Float)]) -> [Float] {
        var mags = [Float](repeating: 0, count: 512)
        for p in peaks {
            let bin = Int((p.hz / binHz).rounded())
            if bin >= 0 && bin < 512 { mags[bin] = p.mag }
        }
        return mags
    }

    // MARK: - Spectral centroid (design §3.1: log-normalized 80 Hz – 8 kHz)

    func testCentroidLowForPureBassTone() {
        let a = FluidAudioAnalyzer()
        let mags = spectrum(peaks: [(100, 0.5)])
        for i in 0..<200 { a.ingest(mags: mags, time: Double(i) * 0.021) }
        // 100 Hz sits just above the 80 Hz log floor → near 0.
        XCTAssertLessThan(a.features.centroid, 0.12)
        XCTAssertGreaterThanOrEqual(a.features.centroid, 0)
    }

    func testCentroidHighForTrebleTone() {
        let a = FluidAudioAnalyzer()
        let mags = spectrum(peaks: [(5000, 0.5)])
        for i in 0..<200 { a.ingest(mags: mags, time: Double(i) * 0.021) }
        XCTAssertGreaterThan(a.features.centroid, 0.8)
        XCTAssertLessThanOrEqual(a.features.centroid, 1)
    }

    func testCentroidHoldsThroughSilence() {
        let a = FluidAudioAnalyzer()
        for i in 0..<100 { a.ingest(mags: spectrum(peaks: [(1000, 0.5)]), time: Double(i) * 0.021) }
        let before = a.features.centroid
        for i in 100..<200 { a.ingest(mags: [Float](repeating: 0, count: 512), time: Double(i) * 0.021) }
        XCTAssertEqual(a.features.centroid, before, accuracy: 1e-5,
                       "silent spectra must not drag the centroid (den ≈ 0 guard)")
    }

    // MARK: - Spectral flux (self-normalized transient detector)

    func testFluxRatioSpikesOnTransient() {
        let a = FluidAudioAnalyzer()
        // A gently varying spectrum establishes a nonzero flux baseline...
        for i in 0..<400 {
            let wobble = 0.2 + 0.02 * Float(i % 7)
            a.ingest(mags: spectrum(peaks: [(500, wobble), (2000, wobble)]), time: Double(i) * 0.021)
        }
        let baseline = a.features.fluxRatio
        XCTAssertGreaterThan(baseline, 0)
        XCTAssertLessThan(baseline, 2.0, "steady texture must not read as a transient")
        // ...then a broadband stab: the ratio must clear the burst gate (2.0).
        var stab = [Float](repeating: 0.6, count: 512)
        stab[0] = 0
        a.ingest(mags: stab, time: 400 * 0.021)
        XCTAssertGreaterThan(a.features.fluxRatio, 2.0)
    }

    // MARK: - Bands, envelopes, magScale

    func testBandsAndMagScale() {
        // The same spectrum through magScale 0.5 must read exactly half.
        let full = FluidAudioAnalyzer(magScale: 1.0)
        let half = FluidAudioAnalyzer(magScale: 0.5)
        let mags = spectrum(peaks: [(100, 0.4), (1000, 0.4), (8000, 0.4)])
        for i in 0..<50 {
            full.ingest(mags: mags, time: Double(i) * 0.021)
            half.ingest(mags: mags, time: Double(i) * 0.021)
        }
        XCTAssertGreaterThan(full.features.bass, 0)
        XCTAssertGreaterThan(full.features.mid, 0)
        XCTAssertGreaterThan(full.features.treble, 0)
        XCTAssertEqual(half.features.energy, full.features.energy * 0.5, accuracy: 1e-6)
        XCTAssertEqual(half.features.bass, full.features.bass * 0.5, accuracy: 1e-6)
        // slowEnergy trails energy with α 0.015 — after 50 frames it's well behind.
        XCTAssertLessThan(full.features.slowEnergy, full.features.energy)
        XCTAssertGreaterThan(full.features.slowEnergy, 0)
    }

    // MARK: - Beat detector (rig BeatDetector: 1.4× adaptive threshold, cooldown)

    func testBeatFiresOnBassJumpAndDecays() {
        let a = FluidAudioAnalyzer()
        let quiet = spectrum(peaks: [(100, 0.05)])
        let kick = spectrum(peaks: [(100, 0.9)])
        for i in 0..<100 { a.ingest(mags: quiet, time: Double(i) * 0.021) }
        XCTAssertEqual(a.features.beat, 0)
        a.ingest(mags: kick, time: 100 * 0.021)
        XCTAssertEqual(a.features.beat, 1.0)
        // Time-based decay: 0.85^(0.021 s / (1/30 s)) while the cooldown holds.
        a.ingest(mags: kick, time: 101 * 0.021)
        XCTAssertEqual(a.features.beat, 0.9027, accuracy: 1e-3)
        // Same elapsed time in two smaller steps gives the same value.
        a.ingest(mags: kick, time: 101 * 0.021 + 0.0105)
        a.ingest(mags: kick, time: 102 * 0.021)
        XCTAssertEqual(a.features.beat, 0.8148, accuracy: 1e-3)
        // After half-life (142.2 ms) from the fire, beat is half.
        let b = FluidAudioAnalyzer()
        for i in 0..<100 { b.ingest(mags: quiet, time: Double(i) * 0.021) }
        b.ingest(mags: kick, time: 100 * 0.021)
        b.ingest(mags: kick, time: 100 * 0.021 + 0.1422)
        XCTAssertEqual(b.features.beat, 0.5, accuracy: 0.002)
    }

    // MARK: - Comfort controls (defaults identity + reduce flags)

    func testDefaultAnalyzerBeatIsUnchangedAtFullStrength() {
        let a = FluidAudioAnalyzer()
        let quiet = spectrum(peaks: [(100, 0.05)])
        let kick = spectrum(peaks: [(100, 0.9)])
        for i in 0..<100 { a.ingest(mags: quiet, time: Double(i) * 0.021) }
        a.ingest(mags: kick, time: 2.1)
        XCTAssertEqual(a.features.beat, 1.0, accuracy: 1e-6)
    }

    func testReduceFlashesCapsBeatAmplitudeAndExtendsCooldown() {
        let a = FluidAudioAnalyzer()
        a.setComfort(ComfortSettings(reduceFlashes: true, reduceMotion: false))
        let quiet = spectrum(peaks: [(100, 0.05)])
        let kick = spectrum(peaks: [(100, 0.9)])
        for i in 0..<100 { a.ingest(mags: quiet, time: Double(i) * 0.021) }
        // Fire at t=2.1 → delivered beat is capped to 0.6.
        a.ingest(mags: kick, time: 2.1)
        XCTAssertEqual(a.features.beat, 0.6, accuracy: 1e-5)
        // 200 ms later: default cooldown (200 ms) would re-fire; comfort (400 ms) may not.
        a.ingest(mags: kick, time: 2.3)
        // Decayed tail is 0.6 × 0.85^(0.2 s / (1/30 s)), well below the capped peak.
        let expected = Float(0.6 * pow(0.85, 0.2 * 30.0))
        XCTAssertEqual(a.features.beat, expected, accuracy: 0.002)
        XCTAssertLessThan(a.features.beat, 0.6)
        // Past 400 ms after the fire: re-fires at the capped amplitude.
        a.ingest(mags: kick, time: 2.52)
        XCTAssertEqual(a.features.beat, 0.6, accuracy: 1e-5)
    }

    func testReduceMotionExtendsDecayTail() {
        let a = FluidAudioAnalyzer()
        a.setComfort(ComfortSettings(reduceFlashes: false, reduceMotion: true))
        let quiet = spectrum(peaks: [(100, 0.05)])
        let kick = spectrum(peaks: [(100, 0.9)])
        for i in 0..<100 { a.ingest(mags: quiet, time: Double(i) * 0.021) }
        a.ingest(mags: kick, time: 2.1)
        XCTAssertEqual(a.features.beat, 0.6, accuracy: 1e-5, "reduceMotion also caps beat amplitude")
        // 142.2 ms after the fire the default tail factor is 0.5; the ×1.5 half-life
        // factor is 0.85^(0.1422 / 0.05) ≈ 0.63 (delivered beat = 0.6 × that).
        a.ingest(mags: kick, time: 2.1 + 0.1422)
        let tailFactor = pow(0.85, 0.1422 * 30.0 / 1.5)
        XCTAssertEqual(a.features.beat, Float(0.6 * tailFactor), accuracy: 0.002)
        XCTAssertGreaterThan(Double(a.features.beat / 0.6), 0.5,
                             "calmer tail must hold above the default half-life")
    }

    // MARK: - Silence decay (pause path)

    func testDecayTowardSilence() {
        let a = FluidAudioAnalyzer()
        let mags = spectrum(peaks: [(200, 0.6), (3000, 0.6)])
        for i in 0..<100 { a.ingest(mags: mags, time: Double(i) * 0.021) }
        XCTAssertGreaterThan(a.features.energy, 0)
        for _ in 0..<400 { a.decayTowardSilence(dt: 1024.0 / 48000.0) }
        XCTAssertLessThan(a.features.energy, 1e-3)
        XCTAssertLessThan(a.features.slowEnergy, 0.05, "conductor silence gate must engage")
        XCTAssertEqual(a.features.beat, 0)
        XCTAssertLessThan(a.features.fluxRatio, 0.5)
    }
}
