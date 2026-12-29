import Foundation

/// A live stream of ``AudioTelemetry`` snapshots, one every 500 ms while audio runs.
///
/// Acquire it with ``SendspinClient/audioTelemetry()``. The stream is
/// best-effort: a slow consumer loses old snapshots rather than stalling the
/// engine, because telemetry must never become a reason for audio to hiccup.
///
/// Use it like any `AsyncSequence`:
/// ```swift
/// for await sample in client.audioTelemetry() {
///     print(sample.logLine)
/// }
/// ```
public struct AudioTelemetryStream: AsyncSequence, Sendable {
    public typealias Element = AudioTelemetry

    private let stream: AsyncStream<AudioTelemetry>

    init(stream: AsyncStream<AudioTelemetry>) {
        self.stream = stream
    }

    public func makeAsyncIterator() -> AsyncIterator {
        AsyncIterator(iterator: stream.makeAsyncIterator())
    }

    public struct AsyncIterator: AsyncIteratorProtocol {
        private var iterator: AsyncStream<AudioTelemetry>.AsyncIterator

        init(iterator: AsyncStream<AudioTelemetry>.AsyncIterator) {
            self.iterator = iterator
        }

        public mutating func next() async -> AudioTelemetry? {
            await iterator.next()
        }
    }
}

/// Fans telemetry out to subscribers without ever blocking the engine.
///
/// `yield` is nonisolated and non-blocking by construction: `AsyncStream`'s
/// bounded buffer drops the oldest element for a slow consumer, which is the
/// behaviour we want. A subscriber that stops reading must not be able to slow
/// playback down.
final class AudioTelemetryHub: @unchecked Sendable {
    private let lock = NSLock()
    private var continuations: [UUID: AsyncStream<AudioTelemetry>.Continuation] = [:]

    func subscribe() -> AsyncStream<AudioTelemetry> {
        let id = UUID()
        // Buffering a few seconds lets a subscriber wake from a stall without
        // losing the trend; beyond that, old samples are worth less than new.
        let (stream, continuation) = AsyncStream<AudioTelemetry>.makeStream(
            bufferingPolicy: .bufferingNewest(8)
        )
        lock.lock()
        continuations[id] = continuation
        lock.unlock()
        continuation.onTermination = { [weak self] _ in
            self?.remove(id)
        }
        return stream
    }

    func yield(_ telemetry: AudioTelemetry) {
        lock.lock()
        let current = Array(continuations.values)
        lock.unlock()
        for continuation in current {
            continuation.yield(telemetry)
        }
    }

    func finish() {
        lock.lock()
        let current = Array(continuations.values)
        continuations.removeAll()
        lock.unlock()
        for continuation in current {
            continuation.finish()
        }
    }

    private func remove(_ id: UUID) {
        lock.lock()
        continuations.removeValue(forKey: id)
        lock.unlock()
    }
}
