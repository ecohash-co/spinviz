// ABOUTME: MJPEG multipart parser tests — Content-Length frames, split-across-chunks
// ABOUTME: boundaries, malformed multipart, oversized-frame guard.

import XCTest

final class MjpegStreamParserTests: XCTestCase {
    func testParseBoundaryExtractsUnquotedAndQuoted() {
        XCTAssertEqual(
            MjpegStreamParser.parseBoundary("multipart/x-mixed-replace; boundary=frame"),
            "frame"
        )
        XCTAssertEqual(
            MjpegStreamParser.parseBoundary("multipart/x-mixed-replace;boundary=\"BoundaryString\""),
            "BoundaryString"
        )
        XCTAssertNil(MjpegStreamParser.parseBoundary("image/jpeg"))
        XCTAssertNil(MjpegStreamParser.parseBoundary(nil))
        XCTAssertNil(MjpegStreamParser.parseBoundary(""))
    }

    func testIsMultipartAndIsJpeg() {
        XCTAssertTrue(MjpegStreamParser.isMultipart("multipart/x-mixed-replace; boundary=x"))
        XCTAssertFalse(MjpegStreamParser.isMultipart("image/jpeg"))
        XCTAssertTrue(MjpegStreamParser.isJpeg("image/jpeg"))
        XCTAssertTrue(MjpegStreamParser.isJpeg("image/jpg; charset=binary"))
        XCTAssertFalse(MjpegStreamParser.isJpeg("multipart/x-mixed-replace"))
    }

    func testReadNextFrameWithContentLength() {
        let jpeg = Data([0xFF, 0xD8, 0x00, 0x01, 0x02, 0xFF, 0xD9])
        var stream = Data()
        stream.append(contentsOf: Array("--frame\r\n".utf8))
        stream.append(contentsOf: Array("Content-Type: image/jpeg\r\n".utf8))
        stream.append(contentsOf: Array("Content-Length: \(jpeg.count)\r\n".utf8))
        stream.append(contentsOf: Array("\r\n".utf8))
        stream.append(jpeg)
        stream.append(contentsOf: Array("\r\n".utf8))

        let frame = MjpegStreamParser.readNextFrame(from: stream, boundary: "frame")
        XCTAssertNotNil(frame)
        XCTAssertEqual(frame?.jpegBytes, jpeg)
    }

    func testReadFramesPullsMultipleLengthPrefixedParts() {
        let j1 = jpegStub(1)
        let j2 = jpegStub(2)
        var bytes = Data()
        bytes.append(part(boundary: "bnd", jpeg: j1))
        bytes.append(part(boundary: "bnd", jpeg: j2))
        let frames = MjpegStreamParser.readFrames(from: bytes, boundary: "bnd", maxFrames: 5)
        XCTAssertEqual(frames.count, 2)
        XCTAssertEqual(frames[0].jpegBytes, j1)
        XCTAssertEqual(frames[1].jpegBytes, j2)
    }

    func testClosingBoundaryEndsStream() {
        let j1 = jpegStub(9)
        var bytes = part(boundary: "x", jpeg: j1)
        bytes.append(contentsOf: Array("--x--\r\n".utf8))
        let frames = MjpegStreamParser.readFrames(from: bytes, boundary: "x", maxFrames: 5)
        XCTAssertEqual(frames.count, 1)
    }

    func testPreambleBeforeFirstBoundaryIsSkipped() {
        let jpeg = jpegStub(3)
        var bytes = Data(Array("ignore me\r\n".utf8))
        bytes.append(part(boundary: "cam", jpeg: jpeg))
        let frame = MjpegStreamParser.readNextFrame(from: bytes, boundary: "cam")
        XCTAssertNotNil(frame)
        XCTAssertEqual(frame?.jpegBytes, jpeg)
    }

    func testEmptyStreamReturnsNil() {
        XCTAssertNil(MjpegStreamParser.readNextFrame(from: Data(), boundary: "b"))
    }

    func testSplitAcrossChunksAssemblesOneFrame() {
        let jpeg = jpegStub(7)
        let header = Data(Array(
            "--frame\r\nContent-Type: image/jpeg\r\nContent-Length: \(jpeg.count)\r\n\r\n".utf8
        ))
        let splitAt = 2
        let chunk1 = header + jpeg.prefix(splitAt)
        let chunk2 = jpeg.dropFirst(splitAt)

        let parser = MjpegStreamParser.Incremental(boundary: "frame")
        let first = parser.append(chunk1)
        XCTAssertTrue(first.isEmpty, "incomplete frame must stay buffered")
        let second = parser.append(Data(chunk2))
        XCTAssertEqual(second.count, 1)
        XCTAssertEqual(second[0].jpegBytes, jpeg)
    }

    func testSplitHeaderAcrossChunks() {
        let jpeg = jpegStub(4)
        let full = part(boundary: "frame", jpeg: jpeg)
        let mid = full.count / 2
        let parser = MjpegStreamParser.Incremental(boundary: "frame")
        XCTAssertTrue(parser.append(full.prefix(mid)).isEmpty)
        let frames = parser.append(full.suffix(from: mid))
        XCTAssertEqual(frames.count, 1)
        XCTAssertEqual(frames[0].jpegBytes, jpeg)
    }

    func testMalformedMultipartYieldsNoFrame() {
        let garbage = Data(Array("this is not multipart at all\r\njust noise".utf8))
        XCTAssertTrue(MjpegStreamParser.readFrames(from: garbage, boundary: "frame", maxFrames: 3).isEmpty)

        let noBody = Data(Array("--frame\r\nContent-Type: image/jpeg\r\n\r\n".utf8))
        XCTAssertTrue(MjpegStreamParser.readFrames(from: noBody, boundary: "frame", maxFrames: 3).isEmpty)
    }

    func testOversizedFrameGuardDropsAndDoesNotEmit() {
        // Content-Length claims more than the injected cap; parser must not emit.
        let parser = MjpegStreamParser.Incremental(boundary: "frame", maxFrameBytes: 16)
        var stream = Data()
        stream.append(contentsOf: Array("--frame\r\n".utf8))
        stream.append(contentsOf: Array("Content-Type: image/jpeg\r\n".utf8))
        stream.append(contentsOf: Array("Content-Length: 64\r\n".utf8))
        stream.append(contentsOf: Array("\r\n".utf8))
        stream.append(Data(repeating: 0xAB, count: 64))
        let frames = parser.append(stream)
        XCTAssertTrue(frames.isEmpty)
    }

    func testMissingContentLengthReadsUntilBoundary() {
        let jpeg = jpegStub(5)
        var stream = Data()
        stream.append(contentsOf: Array("--frame\r\nContent-Type: image/jpeg\r\n\r\n".utf8))
        stream.append(jpeg)
        stream.append(contentsOf: Array("\r\n--frame\r\n".utf8))
        let frame = MjpegStreamParser.readNextFrame(from: stream, boundary: "frame")
        XCTAssertEqual(frame?.jpegBytes, jpeg)
    }

    func testMissingContentLengthReadsUntilJpegEoi() {
        let jpeg = jpegStub(6)
        var stream = Data()
        stream.append(contentsOf: Array("--frame\r\nContent-Type: image/jpeg\r\n\r\n".utf8))
        stream.append(jpeg) // ends with FFD9; no following boundary
        let frame = MjpegStreamParser.readNextFrame(from: stream, boundary: "frame")
        XCTAssertEqual(frame?.jpegBytes, jpeg)
    }

    func testBoundarySplitAcrossChunksWithoutContentLength() {
        let jpeg = jpegStub(8)
        let header = Data(Array("--frame\r\nContent-Type: image/jpeg\r\n\r\n".utf8))
        let tail = Data(Array("\r\n--frame\r\n".utf8))
        let parser = MjpegStreamParser.Incremental(boundary: "frame")
        XCTAssertTrue(parser.append(header + jpeg.prefix(2)).isEmpty, "partial body stays buffered")
        let frames = parser.append(Data(jpeg.dropFirst(2)) + tail)
        XCTAssertEqual(frames.count, 1)
        XCTAssertEqual(frames[0].jpegBytes, jpeg)
    }

    func testZeroContentLengthDoesNotWedge() {
        let jpeg = jpegStub(1)
        var stream = Data()
        stream.append(contentsOf: Array("--frame\r\nContent-Length: 0\r\n\r\n".utf8))
        stream.append(part(boundary: "frame", jpeg: jpeg))
        let frames = MjpegStreamParser.readFrames(from: stream, boundary: "frame", maxFrames: 3)
        XCTAssertEqual(frames.count, 1)
        XCTAssertEqual(frames[0].jpegBytes, jpeg)
    }

    func testOversizedGuardDoesNotKeepGrowingBuffer() {
        let parser = MjpegStreamParser.Incremental(boundary: "frame", maxFrameBytes: 8)
        var stream = Data()
        stream.append(contentsOf: Array("--frame\r\nContent-Length: 999999\r\n\r\n".utf8))
        stream.append(Data(repeating: 0xFF, count: 32))
        _ = parser.append(stream)
        // A later well-formed part should still be recoverable after the drop.
        let jpeg = jpegStub(1)
        let later = parser.append(part(boundary: "frame", jpeg: jpeg))
        XCTAssertEqual(later.count, 1)
        XCTAssertEqual(later[0].jpegBytes, jpeg)
    }

    // MARK: - Helpers

    private func part(boundary: String, jpeg: Data) -> Data {
        var header = Data()
        header.append(contentsOf: Array("--\(boundary)\r\n".utf8))
        header.append(contentsOf: Array("Content-Type: image/jpeg\r\n".utf8))
        header.append(contentsOf: Array("Content-Length: \(jpeg.count)\r\n".utf8))
        header.append(contentsOf: Array("\r\n".utf8))
        return header + jpeg + Data(Array("\r\n".utf8))
    }

    private func jpegStub(_ tag: UInt8) -> Data {
        Data([0xFF, 0xD8, tag, 0xFF, 0xD9])
    }
}
