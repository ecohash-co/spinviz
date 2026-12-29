package com.sendspin.logging

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LokiSinkTest {

    private fun sink() = LokiSink(
        url = "",   // disabled: nothing is pushed from a unit test
        clientId = "AB:CD:EF:01:23:45",
        device = "BRAVIA 4K VH2",
        build = "0.2.0(330)",
    )

    @Test fun `push payload uses the tvOS label scheme`() {
        val s = sink()
        try {
            val payload = JSONObject(
                s.buildPushPayload(
                    listOf(
                        LokiSink.LogEntry(1L, SpinLog.Level.INFO, "AudioPlayer", "SYNC depth=498 target=500"),
                        LokiSink.LogEntry(2L, SpinLog.Level.WARN, "SendspinClient", "reconnect"),
                    )
                )
            )
            val streams = payload.getJSONArray("streams")
            assertEquals(2, streams.length())
            val audio = (0 until streams.length()).map { streams.getJSONObject(it) }
                .first { it.getJSONObject("stream").getString("category") == "audio" }
            val labels = audio.getJSONObject("stream")
            assertEquals("spinviz-tv", labels.getString("service_name"))
            assertEquals("spinviz-android", labels.getString("app"))
            assertEquals("AB:CD:EF:01:23:45", labels.getString("client"))
            assertEquals("BRAVIA 4K VH2", labels.getString("device"))
            assertEquals("0.2.0(330)", labels.getString("build"))
            assertEquals("info", labels.getString("level"))
            assertEquals(7, labels.length())
            val row = audio.getJSONArray("values").getJSONArray(0)
            assertEquals("1", row.getString(0))
            assertEquals("[AudioPlayer] SYNC depth=498 target=500", row.getString(1))
        } finally {
            s.close()
        }
    }

    @Test fun `SYNC telemetry bypasses the repeat throttle`() {
        assertTrue(LokiSink.isSyncTelemetry("SYNC depth=500 target=500 floor=150 sync_err_us=0"))
        assertFalse(LokiSink.isSyncTelemetry("SYNC underrun: 12ms < floor"))
        assertFalse(LokiSink.isSyncTelemetry("Dropped chunk (late by 12ms)"))
    }

    @Test fun `category and level mapping`() {
        assertEquals("audio", LokiSink.categoryFor("AudioPlayer"))
        assertEquals("audio", LokiSink.categoryFor("FlacDecoder"))
        assertEquals("connection", LokiSink.categoryFor("SendspinClient"))
        assertEquals("visuals", LokiSink.categoryFor("ProjectMRenderer"))
        assertEquals("app", LokiSink.categoryFor("HaClient"))
        assertEquals("warn", LokiSink.lokiLevel(SpinLog.Level.WARN))
        assertEquals("error", LokiSink.lokiLevel(SpinLog.Level.ASSERT))
    }
}
