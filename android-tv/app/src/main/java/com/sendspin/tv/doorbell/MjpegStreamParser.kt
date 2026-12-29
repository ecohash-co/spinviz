package com.sendspin.tv.doorbell

import androidx.annotation.VisibleForTesting
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Pure multipart MJPEG frame extractor (Issue 7 phase 1b).
 *
 * Understands `multipart/x-mixed-replace` style streams used by HA camera
 * platforms / go2rtc / some Frigate proxies:
 *
 * ```
 * --boundary
 * Content-Type: image/jpeg
 * Content-Length: 1234
 *
 * <jpeg bytes>
 * --boundary
 * ...
 * ```
 *
 * When Content-Length is present, that many body bytes are taken as one frame.
 * Otherwise the next boundary line is scanned (JPEG SOI/EOI as a safety net).
 *
 * No Android Bitmap dependency — returns raw JPEG bytes for the caller to decode.
 */
object MjpegStreamParser {

    data class Frame(val jpegBytes: ByteArray) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Frame) return false
            return jpegBytes.contentEquals(other.jpegBytes)
        }
        override fun hashCode(): Int = jpegBytes.contentHashCode()
    }

    /**
     * Extract [boundary] from a Content-Type header value such as
     * `multipart/x-mixed-replace; boundary=frame` or `boundary="frame"`.
     */
    fun parseBoundary(contentType: String?): String? {
        if (contentType.isNullOrBlank()) return null
        val lower = contentType.lowercase()
        if (!lower.contains("multipart")) return null
        val marker = "boundary="
        val idx = lower.indexOf(marker)
        if (idx < 0) return null
        var raw = contentType.substring(idx + marker.length).trim()
        // Drop parameters after boundary (rare).
        raw = raw.substringBefore(';').trim()
        if (raw.startsWith("\"") && raw.endsWith("\"") && raw.length >= 2) {
            raw = raw.substring(1, raw.length - 1)
        }
        return raw.takeIf { it.isNotEmpty() }
    }

    fun isMultipart(contentType: String?): Boolean =
        contentType?.lowercase()?.contains("multipart") == true

    fun isJpeg(contentType: String?): Boolean {
        val c = contentType?.lowercase().orEmpty()
        return c.contains("image/jpeg") || c.contains("image/jpg")
    }

    /**
     * Read the next JPEG frame from [input], given a multipart [boundary]
     * (without leading `--`). Returns null at EOF or unrecoverable parse.
     */
    fun readNextFrame(input: InputStream, boundary: String): Frame? {
        val delim = "--$boundary"
        // Skip empty / zero-length parts rather than treating length=0 as
        // "no length" (that path would consume the next real frame).
        repeat(MAX_EMPTY_PART_SKIPS + 1) {
            val headers = readPartHeaders(input, delim) ?: return null
            val length = headers.contentLength
            val body = when {
                length != null && length == 0 -> ByteArray(0)
                length != null && length > 0 -> readExact(input, length) ?: return null
                else -> readUntilBoundaryOrEoi(input, delim) ?: return null
            }
            val trimmed = trimSurroundingNewlines(body)
            if (trimmed.isEmpty()) return@repeat
            return Frame(trimmed)
        }
        return null
    }

    /**
     * Drain up to [maxFrames] frames (for tests / short-clip harvest).
     * Stops early on EOF.
     */
    fun readFrames(input: InputStream, boundary: String, maxFrames: Int): List<Frame> {
        val out = ArrayList<Frame>(maxFrames.coerceAtMost(64))
        repeat(maxFrames) {
            val f = readNextFrame(input, boundary) ?: return out
            out.add(f)
        }
        return out
    }

    private data class PartHeaders(val contentLength: Int?)

    /**
     * Consume stream until after a boundary line, then read header block ending
     * at blank line. Returns null on EOF before a complete header.
     */
    private fun readPartHeaders(input: InputStream, delim: String): PartHeaders? {
        // Find boundary.
        while (true) {
            val line = readLine(input) ?: return null
            val trimmed = line.trim()
            if (trimmed == delim || trimmed == "$delim--") {
                if (trimmed.endsWith("--") && trimmed != delim) {
                    // Closing boundary.
                    return null
                }
                break
            }
            // Keep scanning preamble / junk lines.
        }
        var contentLength: Int? = null
        while (true) {
            val line = readLine(input) ?: return null
            if (line.isEmpty() || line == "\r") break // blank line → body
            val clean = line.trimEnd('\r', '\n')
            if (clean.isEmpty()) break
            val lower = clean.lowercase()
            if (lower.startsWith("content-length:")) {
                contentLength = lower.substringAfter(':').trim().toIntOrNull()
            }
        }
        return PartHeaders(contentLength)
    }

    private fun readExact(input: InputStream, n: Int): ByteArray? {
        if (n <= 0 || n > MAX_FRAME_BYTES) return null
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(buf, off, n - off)
            if (r < 0) return null
            off += r
        }
        return buf
    }

    /**
     * Read body until the next `\r\n--boundary` sequence, or JPEG EOI (FFD9)
     * followed by optional whitespace/boundary. Prefer EOI when found so we
     * don't over-read into the next headers when length is missing.
     */
    private fun readUntilBoundaryOrEoi(input: InputStream, delim: String): ByteArray? {
        // Match both CRLF and LF-only separators — go2rtc / some Frigate
        // proxies emit LF-only multipart streams.
        val crlfDelim = "\r\n$delim".toByteArray(Charsets.US_ASCII)
        val lfDelim = "\n$delim".toByteArray(Charsets.US_ASCII)
        val out = ByteArrayOutputStream(64 * 1024)
        val window = ArrayDeque<Int>(crlfDelim.size)

        while (true) {
            val b = input.read()
            if (b < 0) {
                return if (out.size() > 0) out.toByteArray() else null
            }
            out.write(b)
            if (out.size() > MAX_FRAME_BYTES) return null

            window.addLast(b)
            if (window.size > crlfDelim.size) window.removeFirst()
            val matched = when {
                window.size >= crlfDelim.size && suffixMatches(window, crlfDelim) -> crlfDelim.size
                window.size >= lfDelim.size && suffixMatches(window, lfDelim) -> lfDelim.size
                else -> 0
            }
            if (matched > 0) {
                val arr = out.toByteArray()
                val bodyEnd = arr.size - matched
                if (bodyEnd <= 0) return ByteArray(0)
                return arr.copyOf(bodyEnd)
            }
        }
    }

    private fun suffixMatches(window: ArrayDeque<Int>, delim: ByteArray): Boolean {
        if (window.size < delim.size) return false
        val start = window.size - delim.size
        var i = 0
        for (v in window) {
            if (i >= start && v.toByte() != delim[i - start]) return false
            i++
        }
        return true
    }

    private fun trimSurroundingNewlines(body: ByteArray): ByteArray {
        var start = 0
        var end = body.size
        while (start < end && isNewline(body[start])) start++
        while (end > start && isNewline(body[end - 1])) end--
        return when {
            start == 0 && end == body.size -> body
            start >= end -> ByteArray(0)
            else -> body.copyOfRange(start, end)
        }
    }

    private fun isNewline(b: Byte): Boolean =
        b == '\n'.code.toByte() || b == '\r'.code.toByte()

    /** Read a line ending in \n (CR optional). Strips the terminator from the return value. */
    @VisibleForTesting
    internal fun readLine(input: InputStream): String? {
        val bos = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b < 0) {
                return if (bos.size() == 0) null else bos.toString(Charsets.US_ASCII.name())
            }
            if (b == '\n'.code) break
            if (b != '\r'.code) bos.write(b)
            if (bos.size() > MAX_LINE_BYTES) return null
        }
        return bos.toString(Charsets.US_ASCII.name())
    }

    private const val MAX_FRAME_BYTES = 8 * 1024 * 1024 // 8 MiB safety cap
    private const val MAX_LINE_BYTES = 8 * 1024 // header / preamble line cap
    private const val MAX_EMPTY_PART_SKIPS = 8
}
