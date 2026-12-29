package com.sendspin.tv.doorbell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class MjpegStreamParserTest {

    @Test
    fun `parseBoundary extracts unquoted and quoted`() {
        assertEquals(
            "frame",
            MjpegStreamParser.parseBoundary("multipart/x-mixed-replace; boundary=frame"),
        )
        assertEquals(
            "BoundaryString",
            MjpegStreamParser.parseBoundary("multipart/x-mixed-replace;boundary=\"BoundaryString\""),
        )
        assertNull(MjpegStreamParser.parseBoundary("image/jpeg"))
        assertNull(MjpegStreamParser.parseBoundary(null))
    }

    @Test
    fun `isMultipart and isJpeg`() {
        assertTrue(MjpegStreamParser.isMultipart("multipart/x-mixed-replace; boundary=x"))
        assertFalse(MjpegStreamParser.isMultipart("image/jpeg"))
        assertTrue(MjpegStreamParser.isJpeg("image/jpeg"))
        assertTrue(MjpegStreamParser.isJpeg("image/jpg; charset=binary"))
        assertFalse(MjpegStreamParser.isJpeg("multipart/x-mixed-replace"))
    }

    @Test
    fun `readNextFrame with Content-Length`() {
        // Minimal fake JPEG: SOI + a few bytes + EOI
        val jpeg = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(),
            0x00, 0x01, 0x02,
            0xFF.toByte(), 0xD9.toByte(),
        )
        val stream = buildString {
            append("--frame\r\n")
            append("Content-Type: image/jpeg\r\n")
            append("Content-Length: ${jpeg.size}\r\n")
            append("\r\n")
        }.toByteArray(Charsets.US_ASCII) + jpeg + "\r\n".toByteArray(Charsets.US_ASCII)

        val frame = MjpegStreamParser.readNextFrame(ByteArrayInputStream(stream), "frame")
        assertNotNull(frame)
        assertTrue(frame!!.jpegBytes.contentEquals(jpeg))
    }

    @Test
    fun `readFrames pulls multiple length-prefixed parts`() {
        val j1 = jpegStub(1)
        val j2 = jpegStub(2)
        val bytes = part("bnd", j1) + part("bnd", j2)
        val frames = MjpegStreamParser.readFrames(ByteArrayInputStream(bytes), "bnd", maxFrames = 5)
        assertEquals(2, frames.size)
        assertTrue(frames[0].jpegBytes.contentEquals(j1))
        assertTrue(frames[1].jpegBytes.contentEquals(j2))
    }

    @Test
    fun `closing boundary ends stream`() {
        val j1 = jpegStub(9)
        val bytes = part("x", j1) + "--x--\r\n".toByteArray(Charsets.US_ASCII)
        val frames = MjpegStreamParser.readFrames(ByteArrayInputStream(bytes), "x", maxFrames = 5)
        assertEquals(1, frames.size)
    }

    @Test
    fun `preamble before first boundary is skipped`() {
        val jpeg = jpegStub(3)
        val preamble = "ignore me\r\n".toByteArray(Charsets.US_ASCII)
        val bytes = preamble + part("cam", jpeg)
        val frame = MjpegStreamParser.readNextFrame(ByteArrayInputStream(bytes), "cam")
        assertNotNull(frame)
        assertTrue(frame!!.jpegBytes.contentEquals(jpeg))
    }

    @Test
    fun `empty stream returns null`() {
        assertNull(MjpegStreamParser.readNextFrame(ByteArrayInputStream(ByteArray(0)), "b"))
    }

    @Test
    fun `zero-length part is skipped and does not swallow the next jpeg`() {
        val jpeg = jpegStub(7)
        val empty = buildString {
            append("--bnd\r\n")
            append("Content-Type: image/jpeg\r\n")
            append("Content-Length: 0\r\n")
            append("\r\n")
        }.toByteArray(Charsets.US_ASCII)
        val bytes = empty + part("bnd", jpeg)
        val frames = MjpegStreamParser.readFrames(ByteArrayInputStream(bytes), "bnd", maxFrames = 5)
        assertEquals(1, frames.size)
        assertTrue(frames[0].jpegBytes.contentEquals(jpeg))
    }

    @Test
    fun `lf-only stream without content-length still yields a frame`() {
        val jpeg = jpegStub(4)
        val bytes = buildString {
            append("--cam\n")
            append("Content-Type: image/jpeg\n")
            append("\n")
        }.toByteArray(Charsets.US_ASCII) + jpeg + "\n--cam\n".toByteArray(Charsets.US_ASCII)
        val frame = MjpegStreamParser.readNextFrame(ByteArrayInputStream(bytes), "cam")
        assertNotNull(frame)
        assertTrue(frame!!.jpegBytes.contentEquals(jpeg))
    }

    @Test
    fun `missing content-length uses next crlf boundary`() {
        val jpeg = jpegStub(5)
        val bytes = buildString {
            append("--cam\r\n")
            append("Content-Type: image/jpeg\r\n")
            append("\r\n")
        }.toByteArray(Charsets.US_ASCII) + jpeg + "\r\n--cam\r\n".toByteArray(Charsets.US_ASCII)
        val frame = MjpegStreamParser.readNextFrame(ByteArrayInputStream(bytes), "cam")
        assertNotNull(frame)
        assertTrue(frame!!.jpegBytes.contentEquals(jpeg))
    }

    @Test
    fun `leading extra crlf before jpeg body is trimmed`() {
        val jpeg = jpegStub(6)
        val bytes = buildString {
            append("--cam\r\n")
            append("Content-Type: image/jpeg\r\n")
            append("\r\n")
            append("\r\n")
        }.toByteArray(Charsets.US_ASCII) + jpeg + "\r\n--cam--\r\n".toByteArray(Charsets.US_ASCII)
        val frame = MjpegStreamParser.readNextFrame(ByteArrayInputStream(bytes), "cam")
        assertNotNull(frame)
        assertTrue(
            "expected jpeg after leading CRLF, got ${frame!!.jpegBytes.size} bytes",
            frame.jpegBytes.contentEquals(jpeg),
        )
    }

    @Test
    fun `content-length bigger than memory guard returns null`() {
        val header = buildString {
            append("--cam\r\n")
            append("Content-Length: ${9 * 1024 * 1024}\r\n")
            append("\r\n")
        }.toByteArray(Charsets.US_ASCII)
        // Body is tiny — parser must refuse the declared size, not allocate 9 MiB.
        val frame = MjpegStreamParser.readNextFrame(
            ByteArrayInputStream(header + jpegStub(1)),
            "cam",
        )
        assertNull(frame)
    }

    @Test
    fun `stream ending mid-frame with content-length returns null`() {
        val jpeg = jpegStub(8)
        val header = buildString {
            append("--cam\r\n")
            append("Content-Length: ${jpeg.size}\r\n")
            append("\r\n")
        }.toByteArray(Charsets.US_ASCII)
        val truncated = header + jpeg.copyOf(jpeg.size - 2)
        assertNull(MjpegStreamParser.readNextFrame(ByteArrayInputStream(truncated), "cam"))
    }

    @Test
    fun `boundary split across single-byte reads still parses`() {
        val jpeg = jpegStub(2)
        val bytes = part("frame", jpeg)
        val frame = MjpegStreamParser.readNextFrame(OneByteAtATimeStream(bytes), "frame")
        assertNotNull(frame)
        assertTrue(frame!!.jpegBytes.contentEquals(jpeg))
    }

    @Test(timeout = 2_000)
    fun `header line without newline is bounded and does not hang`() {
        // A never-ending header with no CR/LF used to grow without bound.
        val infinite = object : java.io.InputStream() {
            override fun read(): Int = 'X'.code
        }
        assertNull(MjpegStreamParser.readNextFrame(infinite, "frame"))
    }

    @Test
    fun `closing boundary after headers ends stream`() {
        val bytes = "--x--\r\n".toByteArray(Charsets.US_ASCII)
        assertNull(MjpegStreamParser.readNextFrame(ByteArrayInputStream(bytes), "x"))
    }

    /** Build one multipart part with Content-Length. */
    private fun part(boundary: String, jpeg: ByteArray): ByteArray {
        val header = buildString {
            append("--$boundary\r\n")
            append("Content-Type: image/jpeg\r\n")
            append("Content-Length: ${jpeg.size}\r\n")
            append("\r\n")
        }.toByteArray(Charsets.US_ASCII)
        return header + jpeg + "\r\n".toByteArray(Charsets.US_ASCII)
    }

    private fun jpegStub(tag: Byte): ByteArray =
        byteArrayOf(0xFF.toByte(), 0xD8.toByte(), tag, 0xFF.toByte(), 0xD9.toByte())

    /** Forces the parser to see every boundary/header split across reads. */
    private class OneByteAtATimeStream(private val data: ByteArray) : java.io.InputStream() {
        private var i = 0
        override fun read(): Int = if (i >= data.size) -1 else data[i++].toInt() and 0xFF
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (i >= data.size) return -1
            b[off] = data[i++]
            return 1
        }
    }
}
