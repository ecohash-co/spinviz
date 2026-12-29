package com.sendspin.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Spec 1.0.0-rc2 artwork@v1 reassembly (`roles/artwork/v1.md`
 * "Server → Client: Artwork (binary)"): announce `type | 0x02 | ts:8 | size:4`,
 * part `type | 0 | data...`, cancel `type | 0x01`.
 */
class ArtworkAssemblerTest {

    private class ManualScheduler : ArtworkAssembler.TimeoutScheduler {
        val tasks = mutableListOf<Pair<Long, () -> Unit>>()
        override fun schedule(delayUs: Long, action: () -> Unit): ArtworkAssembler.Cancellable {
            val entry = delayUs to action
            tasks.add(entry)
            return ArtworkAssembler.Cancellable { tasks.remove(entry) }
        }
        fun fireAll() {
            val copy = tasks.toList()
            tasks.clear()
            copy.forEach { it.second() }
        }
    }

    private class Harness(maxBytes: Long = 16L * 1024 * 1024) {
        val scheduler = ManualScheduler()
        var nowUs = 1_000_000L
        val events = mutableListOf<Pair<Int, ByteArray>>()
        val logs = mutableListOf<String>()
        val assembler = ArtworkAssembler(
            onArtwork = { ch, data -> events.add(ch to data) },
            log = { logs.add(it) },
            scheduler = scheduler,
            maxImageBytes = maxBytes,
            timeoutMs = 15_000L,
            nowLocalUs = { nowUs },
            serverToLocalUs = { serverTs -> serverTs - 5_000_000L },  // offset = 5 s
        )

        fun onStream(vararg sources: String) {
            assembler.onStreamStart(sources.mapIndexed { i, s ->
                if (s == "none") SendspinProtocol.ArtworkChannelConfig("none")
                else SendspinProtocol.ArtworkChannelConfig(s, "jpeg", 600, 600)
            })
        }
    }

    private val album = "album"

    private fun announce(ch: Int, ts: Long, size: Long) =
        SendspinProtocol.ArtworkMessage.Announce(ch, ts, size)

    private fun part(ch: Int, data: ByteArray) =
        SendspinProtocol.ArtworkMessage.Part(ch, data)

    private fun cancel(ch: Int) = SendspinProtocol.ArtworkMessage.Cancel(ch)

    /** Timestamp in server clock that maps to an already-due local time. */
    private fun dueTs(h: Harness, deltaUs: Long = -1_000L) = h.nowUs + 5_000_000L + deltaUs

    private fun assertProtocolError(name: String, block: () -> Unit) {
        try {
            block()
            fail("$name should throw ArtworkProtocolException")
        } catch (_: SendspinProtocol.ArtworkProtocolException) {
        }
    }

    @Test fun `announce plus parts reassembles and displays immediately when due`() {
        val h = Harness()
        h.onStream(album)
        val image = ByteArray(600) { (it % 251).toByte() }
        h.assembler.onMessage(announce(0, dueTs(h), image.size.toLong()))
        h.assembler.onMessage(part(0, image.copyOfRange(0, 100)))
        assertTrue("not complete before last part", h.events.isEmpty())
        h.assembler.onMessage(part(0, image.copyOfRange(100, image.size)))
        assertEquals(1, h.events.size)
        assertEquals(0, h.events[0].first)
        assertArrayEquals(image, h.events[0].second)
        assertTrue(h.logs.any { it.contains("announce 600 bytes") })
        assertTrue(h.logs.any { it.contains("complete 600 bytes") })
    }

    @Test fun `future timestamp schedules display until local clock reaches it`() {
        val h = Harness()
        h.onStream(album)
        val image = byteArrayOf(1, 2, 3, 4)
        val ts = h.nowUs + 5_000_000L + 2_000L  // 2 ms in the future
        h.assembler.onMessage(announce(0, ts, image.size.toLong()))
        h.assembler.onMessage(part(0, image))
        assertTrue("pending until timestamp", h.events.isEmpty())
        assertEquals(1, h.scheduler.tasks.size)
        h.nowUs += 2_000L
        h.scheduler.fireAll()
        assertEquals(1, h.events.size)
        assertArrayEquals(image, h.events[0].second)
    }

    @Test fun `new announce replaces pending image and cancel drops it`() {
        val h = Harness()
        h.onStream(album)
        val ts = h.nowUs + 5_000_000L + 5_000L
        h.assembler.onMessage(announce(0, ts, 2))
        h.assembler.onMessage(part(0, byteArrayOf(1, 2)))
        assertEquals(1, h.scheduler.tasks.size)
        // New announce discards the pending image.
        h.assembler.onMessage(announce(0, ts, 3))
        h.assembler.onMessage(part(0, byteArrayOf(4, 5, 6)))
        assertEquals("only the newest pending timer", 1, h.scheduler.tasks.size)
        h.assembler.onMessage(cancel(0))
        assertEquals("cancel removes the pending image", 0, h.scheduler.tasks.size)
        h.scheduler.fireAll()
        assertTrue("cancelled pending must never display", h.events.isEmpty())
    }

    @Test fun `cancel during transfer discards it and leaves current image`() {
        val h = Harness()
        h.onStream(album)
        val first = byteArrayOf(9, 8, 7)
        h.assembler.onMessage(announce(0, dueTs(h), first.size.toLong()))
        h.assembler.onMessage(part(0, first))
        assertEquals(1, h.events.size)
        // Start a second transfer, then cancel mid-flight.
        h.assembler.onMessage(announce(0, dueTs(h), 10))
        h.assembler.onMessage(part(0, byteArrayOf(1, 2)))
        h.assembler.onMessage(cancel(0))
        // A part after cancel is a malformed sequence (no transfer in flight).
        assertProtocolError("part after cancel") { h.assembler.onMessage(part(0, byteArrayOf(3))) }
        // Current image is untouched: only the first display happened.
        assertEquals(1, h.events.size)
    }

    @Test fun `out-of-order channel transfer is rejected`() {
        val h = Harness()
        h.onStream(album, album)
        h.assembler.onMessage(announce(0, dueTs(h), 4))
        h.assembler.onMessage(part(0, byteArrayOf(1, 2)))
        assertProtocolError("part on other channel") {
            h.assembler.onMessage(part(1, byteArrayOf(3, 4)))
        }
    }

    @Test fun `duplicate or overrunning part is a protocol error`() {
        val h = Harness()
        h.onStream(album)
        h.assembler.onMessage(announce(0, dueTs(h), 3))
        h.assembler.onMessage(part(0, byteArrayOf(1, 2)))
        // Parts carry no offset/sequence: a repeated part is just more bytes, so
        // re-sending it pushes received (2 + 2 = 4) past total_size 3.
        assertProtocolError("duplicate part overruns total_size") {
            h.assembler.onMessage(part(0, byteArrayOf(1, 2)))
        }
    }

    @Test fun `truncated transfer times out and later part is a protocol error`() {
        val h = Harness()
        h.onStream(album)
        h.assembler.onMessage(announce(0, dueTs(h), 10))
        h.assembler.onMessage(part(0, byteArrayOf(1, 2, 3)))
        h.scheduler.fireAll()  // transfer timeout
        assertTrue(h.events.isEmpty())
        assertTrue(h.logs.any { it.contains("timed out") })
        assertProtocolError("part after timeout") {
            h.assembler.onMessage(part(0, byteArrayOf(4)))
        }
    }

    @Test fun `part without announce and announce while in flight are protocol errors`() {
        val h = Harness()
        h.onStream(album)
        assertProtocolError("part without transfer") { h.assembler.onMessage(part(0, byteArrayOf(1))) }
        h.assembler.onMessage(announce(0, dueTs(h), 4))
        assertProtocolError("announce while in flight") { h.assembler.onMessage(announce(0, dueTs(h), 4)) }
    }

    @Test fun `total_size 0 announce clears the channel immediately`() {
        val h = Harness()
        h.onStream(album)
        val image = byteArrayOf(1, 2, 3)
        h.assembler.onMessage(announce(0, dueTs(h), image.size.toLong()))
        h.assembler.onMessage(part(0, image))
        assertEquals(1, h.events.size)
        // A 14-byte announce (total_size 0) clears.
        h.assembler.onMessage(announce(0, dueTs(h), 0))
        assertEquals(2, h.events.size)
        assertEquals(0, h.events[1].first)
        assertEquals(0, h.events[1].second.size)
        // No parts follow a clear (it completes immediately).
        assertProtocolError("part after clear") { h.assembler.onMessage(part(0, byteArrayOf(1))) }
    }

    @Test fun `future-timestamped clear is scheduled and an announce after it discards it`() {
        val h = Harness()
        h.onStream(album)
        val image = byteArrayOf(1, 2, 3)
        h.assembler.onMessage(announce(0, dueTs(h), image.size.toLong()))
        h.assembler.onMessage(part(0, image))
        assertEquals(1, h.events.size)
        val future = h.nowUs + 5_000_000L + 3_000L
        h.assembler.onMessage(announce(0, future, 0))
        assertEquals("clear is pending, not applied", 1, h.events.size)
        h.nowUs += 3_000L
        h.scheduler.fireAll()
        assertEquals(2, h.events.size)
        assertEquals(0, h.events[1].second.size)
    }

    @Test fun `oversize total_size is discarded but parts still count toward total_size`() {
        val h = Harness(maxBytes = 8)
        h.onStream(album)
        h.assembler.onMessage(announce(0, dueTs(h), 12))
        h.assembler.onMessage(part(0, ByteArray(10)))
        h.assembler.onMessage(part(0, ByteArray(2)))
        assertTrue("oversize image never delivered", h.events.isEmpty())
        assertTrue(h.logs.any { it.contains("over 8-byte limit") })
        // A part past the announced total_size is still malformed.
        h.assembler.onMessage(announce(0, dueTs(h), 12))
        assertProtocolError("part over total_size of discarded transfer") {
            h.assembler.onMessage(part(0, ByteArray(13)))
        }
    }

    @Test fun `artwork image for a non-streamed channel is discarded but counted`() {
        val h = Harness()
        // Stream not started yet.
        h.assembler.onMessage(announce(0, dueTs(h), 3))
        h.assembler.onMessage(part(0, byteArrayOf(1, 2, 3)))
        assertTrue(h.events.isEmpty())
        // Started but channel 0 has source none / not covered.
        h.onStream("none")
        h.assembler.onMessage(announce(0, dueTs(h), 3))
        h.assembler.onMessage(part(0, byteArrayOf(1, 2, 3)))
        assertTrue(h.events.isEmpty())
    }

    @Test fun `stream start that stops streaming a channel clears its current image`() {
        val h = Harness()
        h.onStream(album, album)
        val image = byteArrayOf(1, 2, 3)
        h.assembler.onMessage(announce(1, dueTs(h), image.size.toLong()))
        h.assembler.onMessage(part(1, image))
        assertEquals(1, h.events.size)
        // Channel 1 omitted from the new channels array counts as source none.
        h.onStream(album)
        assertEquals(2, h.events.size)
        assertEquals(1, h.events[1].first)
        assertEquals(0, h.events[1].second.size)
        // Stream/start for a still-streamed channel with same config does not clear.
        h.onStream(album)
        assertEquals(2, h.events.size)
    }

    @Test fun `stream start changing config discards pending and in-flight transfer`() {
        val h = Harness()
        h.onStream(album)
        val future = h.nowUs + 5_000_000L + 5_000L
        h.assembler.onMessage(announce(0, future, 2))
        h.assembler.onMessage(part(0, byteArrayOf(1, 2)))
        assertEquals(1, h.scheduler.tasks.size)
        h.assembler.onStreamStart(listOf(SendspinProtocol.ArtworkChannelConfig("album", "png", 512, 512)))
        assertEquals("pending discarded on config change", 0, h.scheduler.tasks.size)
        h.scheduler.fireAll()
        assertTrue(h.events.isEmpty())
        // In-flight transfer is discarded by a config change.
        h.assembler.onMessage(announce(0, dueTs(h), 4))
        h.assembler.onStreamStart(listOf(SendspinProtocol.ArtworkChannelConfig("album", "jpeg", 600, 600)))
        assertProtocolError("part after config change") {
            h.assembler.onMessage(part(0, byteArrayOf(1, 2, 3, 4)))
        }
    }

    @Test fun `stream end clears current image and discards pending`() {
        val h = Harness()
        h.onStream(album)
        val image = byteArrayOf(1, 2, 3)
        h.assembler.onMessage(announce(0, dueTs(h), image.size.toLong()))
        h.assembler.onMessage(part(0, image))
        assertEquals(1, h.events.size)
        h.assembler.onStreamEnd()
        assertEquals(2, h.events.size)
        assertEquals(0, h.events[1].second.size)
        // Emitting the clear again on a second stream/end is suppressed.
        h.assembler.onStreamEnd()
        assertEquals(2, h.events.size)
        // An in-flight transfer is dropped by stream/end.
        h.onStream(album)
        h.assembler.onMessage(announce(0, dueTs(h), 4))
        h.assembler.onStreamEnd()
        assertProtocolError("part after stream end") {
            h.assembler.onMessage(part(0, byteArrayOf(1, 2, 3, 4)))
        }
    }

    @Test fun `reset drops all state without emitting callbacks`() {
        val h = Harness()
        h.onStream(album)
        h.assembler.onMessage(announce(0, dueTs(h), 4))
        h.assembler.reset()
        assertTrue(h.events.isEmpty())
        assertProtocolError("part after reset") { h.assembler.onMessage(part(0, byteArrayOf(1))) }
    }
}
