package com.sendspin.tv.ha

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.StringReader

class HaPairingHttpTest {

    @Test
    fun `pairHtml does not disclose a session code`() {
        val sessionCode = "123456"
        val html = HaPairingHttp.pairHtml(prefillCode = "", remainingSeconds = 99)
        assertFalse(html.contains(sessionCode))
        assertFalse(html.contains("TV shows code"))
        assertFalse(html.contains("<strong>"))
        assertTrue(html.contains("value=\"\""))
    }

    @Test
    fun `pairHtml prefills only a caller-supplied code`() {
        val html = HaPairingHttp.pairHtml(prefillCode = "654321", remainingSeconds = 40)
        assertTrue(html.contains("value=\"654321\""))
        assertFalse(html.contains("TV shows code"))
        assertFalse(html.contains("<strong>654321</strong>"))
    }

    @Test
    fun `readLine accepts a line at the cap`() {
        val exact = "A".repeat(HaPairingHttp.MAX_LINE_LENGTH) + "\r\n"
        val result = HaPairingHttp.readLine(StringReader(exact))
        assertTrue(result is HaPairingHttp.ReadLine.Ok)
        assertEquals(HaPairingHttp.MAX_LINE_LENGTH, (result as HaPairingHttp.ReadLine.Ok).line.length)
    }

    @Test
    fun `readLine rejects a line over the cap`() {
        val over = "B".repeat(HaPairingHttp.MAX_LINE_LENGTH + 1) + "\r\n"
        assertEquals(HaPairingHttp.ReadLine.TooLong, HaPairingHttp.readLine(StringReader(over)))
    }

    @Test
    fun `drainHeaders captures content-length and stops at blank`() {
        val raw = "Host: tv\r\nContent-Length: 42\r\n\r\nbody"
        val parsed = HaPairingHttp.drainHeaders(StringReader(raw))
        assertFalse(parsed.tooLarge)
        assertEquals(42, parsed.contentLength)
    }

    @Test
    fun `drainHeaders rejects a too-long header line`() {
        val raw = "X-Pad: " + "C".repeat(HaPairingHttp.MAX_LINE_LENGTH) + "\r\n\r\n"
        val parsed = HaPairingHttp.drainHeaders(StringReader(raw))
        assertTrue(parsed.tooLarge)
    }

    @Test
    fun `drainHeaders rejects more than max header count`() {
        val raw = buildString {
            repeat(HaPairingHttp.MAX_HEADER_COUNT + 1) { i ->
                append("X-H$i: 1\r\n")
            }
            append("\r\n")
        }
        val parsed = HaPairingHttp.drainHeaders(StringReader(raw))
        assertTrue(parsed.tooLarge)
    }

    @Test
    fun `drainHeaders accepts exactly max header count`() {
        val raw = buildString {
            repeat(HaPairingHttp.MAX_HEADER_COUNT) { i ->
                append("X-H$i: 1\r\n")
            }
            append("\r\n")
        }
        val parsed = HaPairingHttp.drainHeaders(StringReader(raw))
        assertFalse(parsed.tooLarge)
    }
}
