package co.ecohash.sendspin.playout

/**
 * Frame drop/insert for [SyncCorrector] micro-correction (Sync v6 §5).
 *
 * At ≤ [SyncScheduler.MAX_CORRECTION_PPM] (0.2 %) the correction is at most one
 * frame in 500, and spreading those evenly across the chunk keeps each edit an
 * isolated single-sample discontinuity far below audibility on music — without
 * the filter state (and cross-chunk continuity bugs) a fractional resampler
 * would need. Inserted frames are the per-channel average of their neighbours,
 * so an insert never adds a step, only a tiny flat.
 *
 * Positions are deterministic, `p_i = floor((i + 0.5) × frames / |d|)`, so
 * Kotlin and Swift produce byte-identical output for identical input.
 *
 * Format: interleaved 16-bit little-endian signed PCM; `bytesPerFrame` =
 * `channels × 2`. Pure; the caller counts the ADJUSTED frames into
 * `framesWritten`.
 */
object SampleAdjust {

    /**
     * @param pcm interleaved 16-bit LE PCM, a whole number of frames.
     * @param bytesPerFrame `channels × 2`.
     * @param deltaFrames < 0 remove |d| frames; > 0 insert |d| frames; 0 returns [pcm] itself.
     * @return a new array of exactly `(frames + deltaFrames) × bytesPerFrame` bytes (or [pcm] when d = 0).
     */
    fun apply(pcm: ByteArray, bytesPerFrame: Int, deltaFrames: Int): ByteArray {
        if (deltaFrames == 0) return pcm
        require(bytesPerFrame > 0 && bytesPerFrame % 2 == 0) {
            "16-bit PCM needs an even, positive bytesPerFrame, was $bytesPerFrame"
        }
        require(pcm.size % bytesPerFrame == 0) { "pcm is not a whole number of frames" }
        val frames = pcm.size / bytesPerFrame
        val count = if (deltaFrames < 0) -deltaFrames else deltaFrames
        require(frames > 0) { "cannot adjust an empty chunk" }
        if (deltaFrames < 0) require(count <= frames) { "cannot drop $count of $frames frames" }

        val out = ByteArray((frames + deltaFrames) * bytesPerFrame)
        var o = 0
        var next = 0                              // index of the next edit position
        var pos = position(0, frames, count)
        for (f in 0 until frames) {
            if (deltaFrames > 0) {
                // Insert before frame f every edit whose position is f.
                while (next < count && pos == f) {
                    writeAverage(pcm, bytesPerFrame, f, out, o)
                    o += bytesPerFrame
                    next++
                    if (next < count) pos = position(next, frames, count)
                }
            } else if (next < count && pos == f) {
                next++                            // drop frame f
                if (next < count) pos = position(next, frames, count)
                continue
            }
            System.arraycopy(pcm, f * bytesPerFrame, out, o, bytesPerFrame)
            o += bytesPerFrame
        }
        return out
    }

    /** Edit position `floor((i + 0.5) × frames / count)`, in exact integer arithmetic. */
    internal fun position(i: Int, frames: Int, count: Int): Int =
        ((2L * i + 1) * frames / (2L * count)).toInt()

    /** Per-channel average of frames f−1 and f (frame f duplicated at the start edge). */
    private fun writeAverage(pcm: ByteArray, bpf: Int, f: Int, out: ByteArray, o: Int) {
        val prev = if (f > 0) f - 1 else f
        for (c in 0 until bpf / 2) {
            val a = sample(pcm, prev * bpf + c * 2)
            val b = sample(pcm, f * bpf + c * 2)
            val avg = Math.floorDiv(a + b, 2)
            out[o + c * 2] = (avg and 0xFF).toByte()
            out[o + c * 2 + 1] = ((avg shr 8) and 0xFF).toByte()
        }
    }

    private fun sample(pcm: ByteArray, at: Int): Int =
        (pcm[at].toInt() and 0xFF) or (pcm[at + 1].toInt() shl 8)
}
