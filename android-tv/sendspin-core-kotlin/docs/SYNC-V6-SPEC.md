# Sync v6 — timing is set by due times, never by buffer contents

Status: **spec, 2026-09-24.** Implemented in `co.ecohash.sendspin.playout` (Kotlin, this repo)
and mirrored 1:1 in SendspinKit `Sources/SendspinKit/Audio/` (Swift). Consumers: the companion app
(`SendspinAudioPlayer.kt`), SpinViz Android TV (`AudioPlayer.kt`), SpinViz tvOS (`AudioScheduler.swift`).

## Requirement (the maintainer, 2026-09-24)

> "I want the system to have plenty of buffer to work with. I don't want that buffer to cause
> playback sync issues."

Buffer **depth** (software queue, DAC occupancy) must never set the playout **instant**. Every
write decision is made from the chunk's due time versus the moment its first sample will
actually render (`playTime = now + DAC-buffered`).

## Field evidence this fixes (Loki, 2026-09-24)

| time | kitchen | living_room | office |
|---|---|---|---|
| 09:40–09:55 | −8…+57 ms | +16…+21 ms | −27…+52 ms |
| 10:00 | **+508 ms** after 1 rebuffer | +15 ms | −33 ms |
| 10:05 | +506 ms | +15 ms | **+506 ms** after 1 rebuffer |
| 11:00 | +467 ms | −17 ms | +583 ms |

Kitchen 10:00:59: `SYNC underrun … head=-583ms` → `Resumed after rebuffer #1: primed 6 chunks to
512ms (skipped=0, held=0ms)` → `Sync catch-up: discarded 7 already-due chunk(s)` → `sync_err_us`
parks at ~+510 ms **for the rest of the stream**.

Two defects, present in all three players:

- **D1 — stale prime.** `primeSkipCount` returns `0` when *every* queued chunk is stale ("don't
  drain the queue"). After a WiFi stall the backlog arrives as a burst of already-late chunks, so
  the re-prime writes ~500 ms of late audio into the DAC and `shouldHoldPrime` is a no-op.
- **D2 — dead zone.** Nothing corrects a standing error inside (−800 ms, +250 ms): catch-up fires
  only below −800 ms and its skip target is `now`, not `playTime`, so it cannot remove lateness
  that is already *in the DAC*. There is also no continuous rate correction, so crystal drift
  accumulates freely (living_room: −37 ms in 80 min).

## Sign convention (unchanged)

`errUs = playTimeUs − (dueLocalUs − staticDelayUs)`; **+ = this device renders late.**
This is the existing `sync_err_us` / `SyncScheduler.syncErrorUs`. `deltaUs = −errUs`.

## Constants (`SyncScheduler`, both languages, same names in lowerCamel for Swift)

| name | value | meaning |
|---|---|---|
| `DEADBAND_ENTER_US` | **5_000** (amended; refs engage at 0.1–2 ms) | start micro-correcting when \|filtered err\| exceeds this |
| `DEADBAND_EXIT_US` | **2_000** (amended) | stop micro-correcting once \|filtered err\| is back under this (hysteresis) |
| `HARD_LATE_US` | 120_000 | filtered err above this → one DAC-aware hard skip |
| `MAX_EARLY_US` | **120_000** (was 250_000) | raw head early by more than this → timeline hold (existing path) |
| `HOLD_RELEASE_US` | **30_000** (was 80_000) | hold releases when head closes to this |
| `MAX_CORRECTION_PPM` | 2_000 | micro-correction rate cap (2 ms per second of audio) |
| `CORRECTION_HORIZON_S` | 10 | proportional gain: ppm = \|err µs\| / 10, clamped to [0, MAX] |
| `ERR_FILTER_WINDOW_US` | 1_000_000 | median window for the error filter |
| `ERR_FILTER_MIN_SAMPLES` | 8 | filter not ready below this… |
| `ERR_FILTER_MIN_SPAN_US` | 300_000 | …or if samples span less than this |
| `ERR_FILTER_MAX_SAMPLES` | 64 | ring capacity |
| `ERR_FILTER_MIN_INTERVAL_US` | 20_000 | **amended:** `observe` ignores a sample < 20 ms after the last accepted one (the loop ticks every 2–5 ms; without decimation 64 samples span <300 ms and the filter is never ready) |

Existing constants not listed keep their values. `MAX_LATE_WRITE_US` / `CATCHUP_MIN_QUEUE_MS` /
`shouldCatchUp` stay compiled but `@Deprecated` (Swift: `@available(*, deprecated)`); no caller
uses them after v6.

## Pure API (new or changed)

### 1. `primeSkipCount(dueUsInQueueOrder, nowLocalUs, toleranceUs = PRIME_SKIP_TOLERANCE_US, allowDrain = false): Int`

Unchanged when `allowDrain = false` (mid-stream callers keep the never-drain guarantee).
With `allowDrain = true` an all-stale queue returns the **full count**. **The prime path MUST pass
`allowDrain = true`.** Caller behaviour at prime:

- if the skip consumed the whole queue → log
  `Prime: all N queued chunk(s) stale (X ms) - dropped, re-accumulating` (WARN), increment
  `primeStaleDrops`, and go back to Phase-1 accumulation **without calling play()**;
- if after the skip the remaining queue is below the prime target, go back to accumulation too
  (never prime short on the remnant of a stale burst);
- fallback: if stale-drains keep recurring for longer than `PRIME_MAX_WAIT_MS` since the underrun,
  prime anyway (old behaviour) and log WARN — the hard skip (§3) then repairs it within one DAC
  depth. This bounds the outage if the clock estimate itself is wrong.

### 2. `SyncErrorFilter` (class / final class)

```
observe(nowUs: Long, rawErrUs: Long)
filteredErrUs: Long?   // median of samples with t >= now − WINDOW; null until MIN_SAMPLES and MIN_SPAN
reset()
```
Ring buffer of at most `ERR_FILTER_MAX_SAMPLES`; evict by age and by capacity. Median of an even
count = lower-middle element (deterministic, integer). Feed it the raw err on **every Phase-3
tick** (it is already computed there as `lastSyncErrUs`). Reset it on flush, underrun,
re-prime, hard skip, `stream/clear`, and `stream/start`.

### 3. Hard skip — `hardSkipPlan(dueUsInQueueOrder, chunkDurUsInQueueOrder, playTimeUs): SkipPlan`

`SkipPlan(wholeChunks: Int, trimUsOfNext: Long)`. Whole chunks are skipped while
`due + dur <= playTimeUs`; then if the next chunk starts before `playTimeUs`, trim
`playTimeUs − due` µs from its front. **Can drain the whole queue** (then the device starves and
the corrected §1 re-prime takes over — correct by construction). Caller trims by
`frames = trimUs × sampleRate / 1e6` (frame-aligned) and advances the chunk's timestamp by the
same number of frames.

`SyncCorrector.plan()` (§4) returns `HARD_SKIP` when `filteredErrUs > HARD_LATE_US`. After
executing it: reset the filter, increment `hardSkips`, log once
`SYNC hard skip: X ms late (filtered) - skipped N chunk(s) + T ms trim to re-join the group timeline` (WARN).

This replaces `shouldCatchUp` at the same site (before the underrun panic).

### 4. `SyncCorrector(sampleRate)` — the continuous loop

```
observe(nowUs, rawErrUs)            // forwards to its SyncErrorFilter
plan(): Correction                  // NONE | MICRO | HARD_SKIP   (early > MAX_EARLY stays with the existing hold path)
correctionPpm: Int                  // signed: + = speeding up (dropping, device late), − = slowing (inserting)
framesToAdjust(framesInChunk): Int  // signed: NEGATIVE = drop that many frames, POSITIVE = insert; fractional remainder accumulates across calls
reset()                             // filter + accumulator + deadband latch
```
- Deadband with hysteresis: engage at `|f| > DEADBAND_ENTER_US`; once engaged stay engaged until
  `|f| < DEADBAND_EXIT_US`. Not ready filter → NONE.
- `ppm = clamp(|f| / CORRECTION_HORIZON_S, 0, MAX_CORRECTION_PPM)`; late ⇒ drop, early ⇒ insert.
- `framesToAdjust(n)`: `acc += n × ppm / 1e6`; emit the integer part, keep the remainder. Never
  more than `n / 100` frames from one chunk (safety clamp).
- Apps call `framesToAdjust` only on a WRITE of real audio (never on silence pad, never while
  holding).

### 5. `SampleAdjust.apply(pcm, bytesPerFrame, deltaFrames): ByteArray` (Swift: `Data` or the player's native buffer type)

Interleaved PCM. `deltaFrames < 0`: remove |d| frames at evenly spaced positions
`p_i = floor((i + 0.5) × frames / |d|)`. `deltaFrames > 0`: insert |d| frames at the same
positions, each inserted frame = per-channel average of its neighbours (duplicate at the edges).
`deltaFrames == 0` returns the input unchanged (same instance is fine). Output length is exactly
`(frames + deltaFrames) × bytesPerFrame`. 16-bit little-endian signed is required; Swift also
supports Float32 if that is what the tvOS player writes. The app MUST count the *adjusted* frames
into `framesWritten`.

## Telemetry (all three clients, identical keys)

Every 2 s in Phase 3, one INFO line tagged the way the client already tags audio lines:

```
SYNC depth=<ms> target=<ms> floor=<ms> sync_err_us=<raw> sync_err_f_us=<filtered|NA> corr_ppm=<signed> adj_frames=<signed cumulative> hard_skips=<n> prime_stale_drops=<n> out_lat_ms=<n|-1> rebuffers=<n> queue=<ms>
```
Existing the companion app fields may stay; the keys above are the cross-fleet contract. SpinViz
Android TV and tvOS MUST ship this line to Loki (they do not today). The acceptance query is
the inter-device spread of `sync_err_f_us`.

## Buffer depth — amended 2026-09-24 after reading aiosendspin 9.1.1 (the version MA 2.10.4 pins)

Research findings (file:line in aiosendspin 9.1.1 / MA 2.10.4): `buffer_capacity` is a **per-client**
byte cap on send-ahead (roles/player/v1.py:867-880, audio.py:190-268); MA produces up to 30 s ahead
(playback_210.py:77); capacity does **not** move the group start (that is `min_buffer_ms` /
`required_lead_time_ms`, maxed across the group, push_stream.py:827-846). Clients currently advertise
`192 × bufferMs` ≈ 0.5–1 s of FLAC 96k — nearly no stall tolerance. The server drops/skips stale audio
on stall and reconnect, **except for a 2 s grace at stream start** (v1.py:180-186) — so stale chunks
can still arrive and §1/§3 must handle them.

**Change (app layer, not core):** advertise a fixed `buffer_capacity = 4_000_000` bytes (~10 s of
worst-case FLAC 96k), independent of the DAC depth setting, and size the software queue cap to hold
that (≥ 12 s decoded at the stream's rate). Keep `min_buffer_ms` / `required_lead_time_ms` unchanged
(they set the whole group's start latency). Acceptance: the `queue=` field in the SYNC line grows to
several seconds in steady state and `sync_err_f_us` is unaffected.


The software queue is jitter reserve only. After v6 no decision reads queue depth except
never-drain guards, so a deeper queue cannot move the playout instant. Do **not** change
`TARGET_DEPTH_MS` / DAC depth in this change. Advertised `buffer_capacity` changes are a
separate, measured step (see the research note), not part of the core change.

## Required tests (Kotlin + Swift, same case names)

1. `primeSkipCount` all-stale: `allowDrain=false` → 0; `allowDrain=true` → n.
2. Filter: not ready below min samples / min span; median of odd and even; age eviction; reset.
3. Corrector deadband hysteresis: 4 ms → NONE; 6 ms → MICRO; then 3 ms → still MICRO; 1.5 ms → NONE.
2b. Filter decimation: 100 observes 2 ms apart → at most 10 accepted; becomes ready once span ≥ 300 ms with ≥ 8 samples.
4. ppm gain and clamp: 50 ms → 2000 (clamped); 10 ms engaged → 1000; sign by direction.
5. `framesToAdjust` accumulates fractions: 1000 ppm × 48 × 1024-frame chunks ≈ −49 frames total late case (±1).
6. `hardSkipPlan`: whole-chunk skip + trim; all-stale drains; nothing late → (0, 0).
7. `SampleAdjust`: length exact for ±d; d=0 identity; dropped positions deterministic; inserted frame is neighbour average.
8. **Simulation (the acceptance test for the requirement):** a deterministic DAC+queue model at
   48 kHz, 85 ms chunks, driving scheduler + corrector: (a) steady state with DAC crystal +50 ppm and **seeded uniform ±10 ms raw-measurement noise** (Android `playbackHeadPosition` granularity)
   converges and keeps the TRUE error |err| < 5 ms for 10 simulated minutes; (b) identical final err (±2 ms)
   for software queue depths of 0.5 s, 2 s and 5 s; (c) a 1.2 s delivery stall followed by a
   burst returns to |err| < 15 ms within 60 s **and never parks** above `HARD_LATE_US` for longer
   than one DAC depth; (d) the kitchen trace — re-prime with an all-stale queue — never writes a
   stale chunk to the DAC.

## v6.1 — start-up guard (2026-09-25)

**Field:** first v6 start on two the companion app 0.1.636 tablets: first readings +80–96 ms late, a
HARD_SKIP fired on each within seconds, overshooting living_room to **−78 ms early** (kitchen
−9 ms); MICRO took ~40 s to walk it back. Cause: right after `play()` the REPORTED playhead lags
the audio the DAC is already rendering, so the error reads as phantom lateness, and the filter is
ready after only `ERR_FILTER_MIN_SPAN_US` (300 ms). The Python reference client skips correction for
its first 750 ms for the same reason.

**Change:** `STARTUP_GUARD_US = 1_000_000`. New `SyncCorrector.onPlaybackStarted(nowUs)` = `reset()`
+ ignore every `observe()` sample for `STARTUP_GUARD_US`. Callers use it **in place of `reset()` at
every `play()`** (initial prime and every re-prime, including the PRIME_MAX_WAIT fallback). `reset()`
alone (flush, underrun, hard skip, stream clear/start) clears the guard.

**Tests:** 9 (guard unit tests), 8e (sim: reported-playhead lag 330/380 ms — the band that reproduces
both field facts, an unguarded phantom skip with ~37 ms overshoot and 0 rebuffers — guarded: 0 skips,
max |true err| 3.0 ms). 8d's fallback park bound grows by `STARTUP_GUARD_US` (0.84 → 1.86 s), accepted:
that path runs only after `PRIME_MAX_WAIT_MS` of recurring all-stale queues.
