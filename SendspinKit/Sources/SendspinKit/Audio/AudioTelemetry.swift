import Foundation

/// A snapshot of the audio engine's measured playback state.
///
/// The engine already computes all of this every 500 ms to write its debug log.
/// This exposes the same measurement to an app, so a host can chart sync error,
/// show a diagnostics overlay, or ship the figures to a remote log without
/// scraping `os.Logger` output.
///
/// Values are measurements, not estimates: `syncErrorUs` is what the output
/// stage actually observed against the sendspin timeline, and the buffer
/// figures come from the device callback rather than the model.
///
/// - Note: Not every field is populated at every instant. Fields that need a
///   running AudioQueue are `nil` until the device reports, and
///   ``startupOffsetUs`` is `nil` until the startup grace window expires.
public struct AudioTelemetry: Sendable, Equatable {
    /// Milliseconds of audio buffered ahead of the play head.
    public let bufferFillMs: Double
    /// Measured playback error against the sendspin timeline, in microseconds.
    ///
    /// Positive means the local render is **late** relative to where the stream
    /// says it should be. This is the same sign convention as `client/state`
    /// error reporting.
    public let syncErrorUs: Int64
    /// Whether the correction path is currently steering playback rate.
    public let isCorrecting: Bool
    /// Frames dropped per N frames to catch up. Zero when not correcting.
    public let dropEveryNFrames: UInt32
    /// Frames inserted per N frames to slow down. Zero when not correcting.
    public let insertEveryNFrames: UInt32
    /// Cumulative count of ring-buffer underruns since the stream began.
    ///
    /// A climbing value means the pipeline is starving the device — audible
    /// dropouts. This is the single most useful number for diagnosing stutter.
    public let underrunCount: Int64
    /// Cumulative bytes lost to ring-buffer overflow on write.
    ///
    /// A climbing value means the producer is outrunning playback.
    public let pcmBytesDropped: Int64
    /// Frames read out of the ring since the stream started.
    public let framesConsumed: Int64
    /// Frames currently enqueued but not yet played.
    public let framesInFlight: Int64
    /// Frames of silence inserted to land the first real frame on its due instant.
    public let startupPadFrames: Int64
    /// Measured sync error at startup-grace expiry, or `nil` until it expires.
    ///
    /// `syncErrorUs` reads near zero from grace expiry onward regardless of how
    /// far out playback actually started, because the rebaseline adopts the
    /// current position as the equilibrium. This field preserves the original
    /// start error, which is what reveals a bad start.
    public let startupOffsetUs: Int64?
    /// Prime-output peak magnitude, 0...1. The one counter that answers
    /// "is anything actually audible right now".
    public let peakOutputLevel: Float
    /// Local monotonic instant at which this snapshot was taken, in microseconds.
    public let capturedAtUs: Int64

    public init(
        bufferFillMs: Double,
        syncErrorUs: Int64,
        isCorrecting: Bool,
        dropEveryNFrames: UInt32,
        insertEveryNFrames: UInt32,
        underrunCount: Int64,
        pcmBytesDropped: Int64,
        framesConsumed: Int64,
        framesInFlight: Int64,
        startupPadFrames: Int64,
        startupOffsetUs: Int64?,
        peakOutputLevel: Float,
        capturedAtUs: Int64
    ) {
        self.bufferFillMs = bufferFillMs
        self.syncErrorUs = syncErrorUs
        self.isCorrecting = isCorrecting
        self.dropEveryNFrames = dropEveryNFrames
        self.insertEveryNFrames = insertEveryNFrames
        self.underrunCount = underrunCount
        self.pcmBytesDropped = pcmBytesDropped
        self.framesConsumed = framesConsumed
        self.framesInFlight = framesInFlight
        self.startupPadFrames = startupPadFrames
        self.startupOffsetUs = startupOffsetUs
        self.peakOutputLevel = peakOutputLevel
        self.capturedAtUs = capturedAtUs
    }
}

/// A one-line rendering of ``AudioTelemetry`` in the same shape the engine logs.
///
/// Provided so a host does not have to invent its own field order — two hosts
/// formatting independently makes cross-device comparison harder than it needs
/// to be.
extension AudioTelemetry {
    public var logLine: String {
        let correcting = isCorrecting ? "1" : "0"
        let startOffset = startupOffsetUs.map(String.init) ?? "pending"
        return "SYNC depth=\(Int(bufferFillMs))ms"
            + " sync_err_us=\(syncErrorUs)"
            + " correcting=\(correcting) drop=\(dropEveryNFrames) insert=\(insertEveryNFrames)"
            + " underruns=\(underrunCount) pcm_dropped=\(pcmBytesDropped)"
            + " consumed=\(framesConsumed)f in_flight=\(framesInFlight)f"
            + " start_pad=\(startupPadFrames)f start_offset_us=\(startOffset)"
            + " peak=\(String(format: "%.3f", peakOutputLevel))"
    }
}
