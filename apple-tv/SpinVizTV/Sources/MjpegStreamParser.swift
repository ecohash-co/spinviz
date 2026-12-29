// ABOUTME: Pure multipart MJPEG frame extractor (Issue 7 phase 1b). Incremental so
// ABOUTME: frames that split across URLSession chunks still parse. Foundation only.

import Foundation

/// Understands `multipart/x-mixed-replace` streams used by HA camera_proxy / go2rtc.
enum MjpegStreamParser {
    /// 8 MiB safety cap (Android parity).
    static let maxFrameBytes = 8 * 1024 * 1024

    struct Frame: Equatable, Sendable {
        let jpegBytes: Data
    }

    /// Extract `boundary` from a Content-Type such as
    /// `multipart/x-mixed-replace; boundary=frame` or `boundary="frame"`.
    static func parseBoundary(_ contentType: String?) -> String? {
        guard let contentType, !contentType.isEmpty else { return nil }
        let lower = contentType.lowercased()
        if !lower.contains("multipart") { return nil }
        let marker = "boundary="
        guard let range = lower.range(of: marker) else { return nil }
        var raw = String(contentType[range.upperBound...])
            .trimmingCharacters(in: .whitespacesAndNewlines)
        if let semi = raw.firstIndex(of: ";") {
            raw = String(raw[..<semi]).trimmingCharacters(in: .whitespacesAndNewlines)
        }
        if raw.count >= 2, raw.hasPrefix("\""), raw.hasSuffix("\"") {
            raw = String(raw.dropFirst().dropLast())
        }
        return raw.isEmpty ? nil : raw
    }

    static func isMultipart(_ contentType: String?) -> Bool {
        contentType?.lowercased().contains("multipart") == true
    }

    static func isJpeg(_ contentType: String?) -> Bool {
        let c = contentType?.lowercased() ?? ""
        return c.contains("image/jpeg") || c.contains("image/jpg")
    }

    /// Incremental parser: feed chunks as they arrive; completed frames come out.
    final class Incremental: @unchecked Sendable {
        private let delim: Data
        private let closingDelim: Data
        private let maxFrameBytes: Int
        private var buffer = Data()

        init(boundary: String, maxFrameBytes: Int = MjpegStreamParser.maxFrameBytes) {
            let dash = "--\(boundary)"
            self.delim = Data(dash.utf8)
            self.closingDelim = Data("\(dash)--".utf8)
            self.maxFrameBytes = maxFrameBytes
        }

        /// Append a network chunk. Returns every complete JPEG frame discovered.
        func append(_ chunk: Data) -> [Frame] {
            if !chunk.isEmpty { buffer.append(chunk) }
            var frames: [Frame] = []
            while let frame = extractOne() {
                frames.append(frame)
            }
            return frames
        }

        /// Drain up to `maxFrames` from already-buffered data (plus any leftover).
        func drain(maxFrames: Int) -> [Frame] {
            var out: [Frame] = []
            while out.count < maxFrames, let frame = extractOne() {
                out.append(frame)
            }
            return out
        }

        private func extractOne() -> Frame? {
            guard let header = readPartHeaders() else { return nil }
            if header.closed { return nil }

            let body: Data
            if let length = header.contentLength, length > 0 {
                if length > maxFrameBytes {
                    // Oversized: drop what we have so we never accumulate an 8 MiB+ frame.
                    buffer.removeAll(keepingCapacity: false)
                    return nil
                }
                let needed = header.bodyStart + length
                if buffer.count < needed { return nil }
                body = buffer.subdata(in: header.bodyStart..<(header.bodyStart + length))
                let after = header.bodyStart + length
                buffer = after < buffer.count ? buffer.subdata(in: after..<buffer.count) : Data()
            } else if let length = header.contentLength, length <= 0 {
                // Non-positive Content-Length: consume the header only so we
                // resync to the next `--boundary` instead of wedging.
                buffer = header.bodyStart < buffer.count
                    ? buffer.subdata(in: header.bodyStart..<buffer.count)
                    : Data()
                return extractOne()
            } else {
                guard let extracted = readUntilBoundaryOrEoi(from: header.bodyStart) else {
                    if buffer.count - header.bodyStart > maxFrameBytes {
                        buffer.removeAll(keepingCapacity: false)
                    }
                    return nil
                }
                body = extracted.body
                buffer = extracted.remainder
            }

            if body.isEmpty { return nil }
            let trimmed = MjpegStreamParser.trimTrailingNewlines(body)
            if trimmed.isEmpty { return nil }
            return Frame(jpegBytes: trimmed)
        }

        private struct PartHeaders {
            var contentLength: Int?
            var bodyStart: Int
            var closed: Bool
        }

        /// Find the next `--boundary` line, then read headers ending at a blank line.
        /// Returns nil when the buffer does not yet contain a complete header block.
        private func readPartHeaders() -> PartHeaders? {
            var idx = 0
            var foundBoundary = false
            while idx < buffer.count {
                guard let (line, next) = readLine(at: idx) else { return nil }
                let trimmed = line.trimmingCharacters(in: .whitespacesAndNewlines)
                let lineData = Data(trimmed.utf8)
                if lineData == delim || lineData == closingDelim {
                    if lineData == closingDelim {
                        buffer.removeAll(keepingCapacity: false)
                        return PartHeaders(contentLength: nil, bodyStart: 0, closed: true)
                    }
                    foundBoundary = true
                    idx = next
                    break
                }
                idx = next
            }
            if !foundBoundary { return nil }

            var contentLength: Int?
            while idx < buffer.count {
                guard let (line, next) = readLine(at: idx) else { return nil }
                idx = next
                let clean = line.trimmingCharacters(in: CharacterSet(charactersIn: "\r\n"))
                if clean.isEmpty { break }
                let lower = clean.lowercased()
                if lower.hasPrefix("content-length:") {
                    let raw = lower.dropFirst("content-length:".count)
                        .trimmingCharacters(in: .whitespaces)
                    contentLength = Int(raw)
                }
            }
            return PartHeaders(contentLength: contentLength, bodyStart: idx, closed: false)
        }

        private struct BodyExtract {
            var body: Data
            var remainder: Data
        }

        private func readUntilBoundaryOrEoi(from start: Int) -> BodyExtract? {
            let prefix = Data("\r\n".utf8) + delim
            let slice = buffer.subdata(in: start..<buffer.count)
            if slice.count > maxFrameBytes { return nil }

            // Prefer the next `\r\n--boundary` (Android InputStream scan).
            if let range = slice.range(of: prefix) {
                let body = slice.subdata(in: 0..<range.lowerBound)
                let restStart = start + range.lowerBound
                let remainder = restStart < buffer.count
                    ? buffer.subdata(in: restStart..<buffer.count)
                    : Data()
                return BodyExtract(body: body, remainder: remainder)
            }

            // JPEG EOI (FF D9) fallback when Content-Length is missing and the
            // next boundary has not arrived yet (Android readUntilBoundaryOrEoi).
            if let eoi = MjpegStreamParser.indexOfJpegEoi(in: slice) {
                let end = eoi + 2
                let body = slice.subdata(in: 0..<end)
                let remainder = end < slice.count
                    ? slice.subdata(in: end..<slice.count)
                    : Data()
                return BodyExtract(body: body, remainder: remainder)
            }

            return nil
        }

        /// Read a line ending in `\n` (CR optional). Returns (line without terminator, next index).
        private func readLine(at start: Int) -> (String, Int)? {
            var i = start
            while i < buffer.count {
                if buffer[i] == 0x0A { // \n
                    var end = i
                    if end > start && buffer[end - 1] == 0x0D { end -= 1 }
                    let data = buffer.subdata(in: start..<end)
                    let text = String(data: data, encoding: .ascii) ?? ""
                    return (text, i + 1)
                }
                i += 1
            }
            return nil
        }
    }

    /// Parse a complete in-memory multipart blob (tests + one-shot harvest).
    static func readFrames(from data: Data, boundary: String, maxFrames: Int) -> [Frame] {
        let parser = Incremental(boundary: boundary)
        var frames = parser.append(data)
        if frames.count > maxFrames {
            frames = Array(frames.prefix(maxFrames))
        }
        return frames
    }

    static func readNextFrame(from data: Data, boundary: String) -> Frame? {
        readFrames(from: data, boundary: boundary, maxFrames: 1).first
    }

    /// Index of the first JPEG EOI marker (`FF D9`), or nil.
    static func indexOfJpegEoi(in data: Data) -> Int? {
        guard data.count >= 2 else { return nil }
        var i = 0
        let last = data.count - 1
        while i < last {
            if data[i] == 0xFF && data[i + 1] == 0xD9 { return i }
            i += 1
        }
        return nil
    }

    static func trimTrailingNewlines(_ body: Data) -> Data {
        var end = body.count
        while end > 0 {
            let b = body[end - 1]
            if b == 0x0A || b == 0x0D { end -= 1 } else { break }
        }
        return end == body.count ? body : body.subdata(in: 0..<end)
    }
}

