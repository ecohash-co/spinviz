import Foundation
@testable import SendspinKit
import Testing

/// The hub is the only delivery path for app-facing telemetry, so its contract
/// is worth pinning: a subscriber must receive samples, a slow subscriber must
/// not gain the ability to block the engine, and a cancelled subscriber must be
/// dropped rather than accumulate.
@Suite("Audio telemetry delivery")
struct AudioTelemetryTests {
    private func sample(_ err: Int64) -> AudioTelemetry {
        AudioTelemetry(
            bufferFillMs: 500,
            syncErrorUs: err,
            isCorrecting: false,
            dropEveryNFrames: 0,
            insertEveryNFrames: 0,
            underrunCount: 0,
            pcmBytesDropped: 0,
            framesConsumed: 1_000,
            framesInFlight: 24_000,
            startupPadFrames: 0,
            startupOffsetUs: nil,
            peakOutputLevel: 0.5,
            capturedAtUs: 1_000_000
        )
    }

    @Test("a subscriber receives yielded samples in order")
    func subscriberReceivesSamples() async {
        let hub = AudioTelemetryHub()
        let stream = hub.subscribe()
        hub.yield(sample(100))
        hub.yield(sample(200))

        var iterator = stream.makeAsyncIterator()
        #expect(await iterator.next()?.syncErrorUs == 100)
        #expect(await iterator.next()?.syncErrorUs == 200)
    }

    @Test("multiple subscribers each receive every sample")
    func multipleSubscribers() async {
        let hub = AudioTelemetryHub()
        let a = hub.subscribe()
        let b = hub.subscribe()
        hub.yield(sample(42))

        var ia = a.makeAsyncIterator()
        var ib = b.makeAsyncIterator()
        #expect(await ia.next()?.syncErrorUs == 42)
        #expect(await ib.next()?.syncErrorUs == 42)
    }

    @Test("a slow subscriber keeps the newest samples and drops the oldest")
    func slowSubscriberDropsOldest() async {
        let hub = AudioTelemetryHub()
        let stream = hub.subscribe()
        // Buffering policy is .bufferingNewest(8), so yielding 12 must keep
        // exactly the last 8 and discard 0...3. Yield then finish so the drain
        // terminates — an AsyncStream never ends on its own.
        for i in 0 ..< 12 {
            hub.yield(sample(Int64(i)))
        }
        hub.finish()

        var seen: [Int64] = []
        for await value in stream {
            seen.append(value.syncErrorUs)
        }
        #expect(seen.count == 8, "buffer holds 8, got \(seen.count)")
        #expect(seen.last == 11, "newest sample must survive")
        #expect(seen.first == 4, "oldest four must be discarded, got first=\(seen.first ?? -1)")
    }

    @Test("finish closes every subscriber")
    func finishClosesSubscribers() async {
        let hub = AudioTelemetryHub()
        let stream = hub.subscribe()
        hub.yield(sample(1))
        hub.finish()

        var iterator = stream.makeAsyncIterator()
        #expect(await iterator.next()?.syncErrorUs == 1)
        #expect(await iterator.next() == nil, "stream must end after finish")
    }

    @Test("the log line carries the fields a host would chart")
    func logLineShape() {
        let line = sample(-2_500).logLine
        #expect(line.contains("sync_err_us=-2500"))
        #expect(line.contains("depth=500ms"))
        #expect(line.contains("correcting=0"))
        #expect(line.contains("start_offset_us=pending"))
    }
}
