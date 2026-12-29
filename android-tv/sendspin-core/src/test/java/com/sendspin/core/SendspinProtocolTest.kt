package com.sendspin.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Parser tests for the Sendspin wire protocol.
 *
 * We intentionally exercise the parser with real payloads (not round-tripped
 * through buildX) — that way if Music Assistant changes a field, we catch it.
 */
class SendspinProtocolTest {

    @Test fun `server hello parsed with roles`() {
        val json = """
            {"type":"server/hello","payload":{"server_id":"ma-foo","active_roles":["player@v1","controller@v1"]}}
        """.trimIndent()
        val msg = SendspinProtocol.parse(json) as SendspinProtocol.Message.ServerHello
        assertEquals("ma-foo", msg.serverId)
        assertEquals(listOf("player@v1", "controller@v1"), msg.activeRoles)
    }

    @Test fun `server hello missing server_id falls back to unknown`() {
        val json = """{"type":"server/hello","payload":{"active_roles":[]}}"""
        val msg = SendspinProtocol.parse(json) as SendspinProtocol.Message.ServerHello
        assertEquals("unknown", msg.serverId)
        assertTrue(msg.activeRoles.isEmpty())
    }

    @Test fun `stream start reads nested player block`() {
        val json = """
            {"type":"stream/start","payload":{"player":{"codec":"flac","sample_rate":96000,"channels":2,"bit_depth":24}}}
        """.trimIndent()
        val msg = SendspinProtocol.parse(json) as SendspinProtocol.Message.StreamStart
        assertEquals("flac", msg.codec)
        assertEquals(96000, msg.sampleRate)
        assertEquals(2, msg.channels)
        assertEquals(24, msg.bitDepth)
        assertNull(msg.codecHeader)
    }

    @Test fun `stream start without player object is ignored`() {
        // A stream/start with no "player" object is a visualizer/artwork/color
        // start we don't handle. It must NOT be parsed as a codec=""/rate=0
        // AudioTrack config — it maps to Unknown so the client ignores it.
        val json = """
            {"type":"stream/start","payload":{"visualizer":{"types":["spectrum"]}}}
        """.trimIndent()
        assertTrue(SendspinProtocol.parse(json) is SendspinProtocol.Message.Unknown)
    }

    @Test fun `stream clear and stream end are singletons`() {
        assertTrue(SendspinProtocol.parse("""{"type":"stream/clear"}""") is SendspinProtocol.Message.StreamClear)
        assertTrue(SendspinProtocol.parse("""{"type":"stream/end"}""") is SendspinProtocol.Message.StreamEnd)
    }

    @Test fun `group update captures playback state and optional group id`() {
        val stopped = SendspinProtocol.parse(
            """{"type":"group/update","payload":{"playback_state":"stopped"}}"""
        ) as SendspinProtocol.Message.GroupUpdate
        assertEquals("stopped", stopped.playbackState)
        assertNull(stopped.groupId)

        val withGroup = SendspinProtocol.parse(
            """{"type":"group/update","payload":{"playback_state":"playing","group_id":"g1"}}"""
        ) as SendspinProtocol.Message.GroupUpdate
        assertEquals("g1", withGroup.groupId)
    }

    @Test fun `server time preserves raw microsecond fields`() {
        val json = """
            {"type":"server/time","payload":{"client_transmitted":100,"server_received":105,"server_transmitted":108}}
        """.trimIndent()
        val msg = SendspinProtocol.parse(json) as SendspinProtocol.Message.ServerTime
        assertEquals(100, msg.clientTransmitted)
        assertEquals(105, msg.serverReceived)
        assertEquals(108, msg.serverTransmitted)
    }

    @Test fun `server state with metadata only`() {
        val json = """
            {"type":"server/state","payload":{"metadata":{"title":"Song","artist":"Artist","album":"Album",
            "progress":{"track_progress":1500,"track_duration":180000,"playback_speed":1000}}}}
        """.trimIndent()
        val msg = SendspinProtocol.parse(json) as SendspinProtocol.Message.ServerState
        val md = msg.metadata!!
        assertEquals(SendspinProtocol.MetaField.Set("Song"), md.title)
        assertEquals(SendspinProtocol.MetaField.Set("Artist"), md.artist)
        assertEquals(SendspinProtocol.MetaField.Set("Album"), md.album)
        assertEquals(SendspinProtocol.MetaField.Absent, md.artworkUrl)
        assertEquals(1500L, md.trackProgressMs)
        assertEquals(180_000L, md.trackDurationMs)
        assertEquals(1000, md.playbackSpeed)
        assertNull(msg.controller)
    }

    @Test fun `server state with both metadata and controller`() {
        val json = """
            {"type":"server/state","payload":{
              "metadata":{"title":"S"},
              "controller":{"supported_commands":["volume","mute"],"volume":80,"muted":true,
                            "repeat":"all","shuffle":true}
            }}
        """.trimIndent()
        val msg = SendspinProtocol.parse(json) as SendspinProtocol.Message.ServerState
        assertEquals(listOf("volume", "mute"), msg.controller!!.supportedCommands)
        assertEquals(80, msg.controller!!.volume)
        assertTrue(msg.controller!!.muted)
        assertEquals("all", msg.controller!!.repeat)
        assertTrue(msg.controller!!.shuffle)
    }

    @Test fun `controller repeat and shuffle default when absent`() {
        val json = """
            {"type":"server/state","payload":{"controller":{"supported_commands":[],"volume":50,"muted":false}}}
        """.trimIndent()
        val msg = SendspinProtocol.parse(json) as SendspinProtocol.Message.ServerState
        assertEquals("off", msg.controller!!.repeat)
        assertTrue(!msg.controller!!.shuffle)
    }

    @Test fun `server command volume parsed`() {
        val json = """
            {"type":"server/command","payload":{"player":{"command":"volume","volume":42}}}
        """.trimIndent()
        val msg = SendspinProtocol.parse(json) as SendspinProtocol.Message.ServerCommand
        assertEquals("volume", msg.command)
        assertEquals(42, msg.volume)
        assertNull(msg.mute)
    }

    @Test fun `server command mute parsed`() {
        val json = """
            {"type":"server/command","payload":{"player":{"command":"mute","mute":true}}}
        """.trimIndent()
        val msg = SendspinProtocol.parse(json) as SendspinProtocol.Message.ServerCommand
        assertEquals("mute", msg.command)
        assertTrue(msg.mute!!)
        assertNull(msg.volume)
    }

    @Test fun `server command without player object is Unknown`() {
        assertTrue(SendspinProtocol.parse("""{"type":"server/command","payload":{}}""") is SendspinProtocol.Message.Unknown)
    }

    @Test fun `server state without metadata or controller becomes Unknown`() {
        val msg = SendspinProtocol.parse("""{"type":"server/state","payload":{}}""")
        assertTrue(msg is SendspinProtocol.Message.Unknown)
    }

    @Test fun `malformed json returns Unknown without throwing`() {
        // Intentionally invalid — parser must NEVER propagate errors to the websocket callback.
        assertTrue(SendspinProtocol.parse("not json at all") is SendspinProtocol.Message.Unknown)
        assertTrue(SendspinProtocol.parse("") is SendspinProtocol.Message.Unknown)
    }

    @Test fun `unknown message types map to Unknown`() {
        assertTrue(SendspinProtocol.parse("""{"type":"server/novel-thing"}""") is SendspinProtocol.Message.Unknown)
    }

    @Test fun `parseAudioBinary rejects wrong type byte`() {
        // Byte 0 must be 4 (audio-binary tag). Anything else => null.
        val data = ByteArray(20) { 0 }
        data[0] = 3
        assertNull(SendspinProtocol.parseAudioBinary(data))
    }

    @Test fun `parseAudioBinary rejects truncated headers`() {
        val data = ByteArray(8) { 0 }
        data[0] = 4
        assertNull(SendspinProtocol.parseAudioBinary(data))
    }

    @Test fun `parseAudioBinary decodes big-endian 8-byte timestamp`() {
        // Timestamp = 0x0001020304050607
        val data = ByteArray(10)
        data[0] = 4
        data[1] = 0x00
        data[2] = 0x01
        data[3] = 0x02
        data[4] = 0x03
        data[5] = 0x04
        data[6] = 0x05
        data[7] = 0x06
        data[8] = 0x07
        data[9] = 0x42 // audio payload
        val frame = SendspinProtocol.parseAudioBinary(data)!!
        assertEquals(0x0001020304050607L, frame.timestampUs)
        assertEquals(1, frame.data.size)
        assertEquals(0x42.toByte(), frame.data[0])
    }

    @Test fun `buildClientHello advertises visualizer role and leads with flac in AUTO`() {
        val hello = JSONObject(
            SendspinProtocol.buildClientHello(
                clientId = "cid-1",
                deviceName = "Kitchen TV",
                qualityPreference = SendspinProtocol.QualityPreference.AUTO,
            )
        )
        assertEquals("client/hello", hello.getString("type"))
        val payload = hello.getJSONObject("payload")
        val roles = payload.getJSONArray("supported_roles")
        // Wave 2: the drop-visualizer workaround (74f031d) is retired — we now
        // advertise visualizer@v1 AND artwork@v1, each with a FULL valid support
        // object (asserted below). The role must be paired with the object.
        var hasViz = false
        var hasArt = false
        for (i in 0 until roles.length()) {
            when (roles.getString(i)) {
                "visualizer@v1" -> hasViz = true
                "artwork@v1" -> hasArt = true
            }
        }
        assertTrue("hello must advertise visualizer@v1 role", hasViz)
        assertTrue("hello must advertise artwork@v1 role", hasArt)
        assertTrue("visualizer@v1 role requires a support object", payload.has("visualizer@v1_support"))
        // aiosendspin 12/14 shape: artwork channels live in client/state, NOT in
        // an artwork@v1_support hello object; player commands live in
        // client/state.player.supported_commands; visualizer@v1_support is only
        // {buffer_capacity}.
        assertTrue("hello must NOT carry artwork@v1_support", !payload.has("artwork@v1_support"))
        assertTrue("hello must NOT carry trust_level", !payload.has("trust_level"))
        val playerSupport = payload.getJSONObject("player@v1_support")
        assertTrue("hello player support must NOT carry supported_commands", !playerSupport.has("supported_commands"))
        assertEquals(setOf("supported_formats", "buffer_capacity"), playerSupport.keySet())

        val formats = playerSupport.getJSONArray("supported_formats")
        // First entry under AUTO should be the highest-quality FLAC.
        val first = formats.getJSONObject(0)
        assertEquals("flac", first.getString("codec"))
        assertEquals(96000, first.getInt("sample_rate"))
    }

    // --- aiosendspin 12/14: visualizer@v1_support is {buffer_capacity} only ---

    @Test fun `visualizer support object is buffer capacity only`() {
        val viz = JSONObject(SendspinProtocol.buildClientHello("c", "dev"))
            .getJSONObject("payload").getJSONObject("visualizer@v1_support")
        assertEquals(setOf("buffer_capacity"), viz.keySet())
        assertTrue("buffer_capacity required + positive", viz.getInt("buffer_capacity") > 0)
        assertTrue("hello visualizer support must NOT carry stream config", !viz.has("rate_max"))
        assertTrue("hello visualizer support must NOT carry stream config", !viz.has("types"))
        assertTrue("hello visualizer support must NOT carry stream config", !viz.has("spectrum"))
    }

    @Test fun `visualizer support exact advertised shape`() {
        val viz = JSONObject(SendspinProtocol.buildClientHello("c", "dev"))
            .getJSONObject("payload").getJSONObject("visualizer@v1_support")
        assertEquals(1_000_000, viz.getInt("buffer_capacity"))
    }

    // --- client/state visualizer + artwork role objects (initial state) ------

    @Test fun `initial client-state visualizer object is complete and valid`() {
        val viz = JSONObject(SendspinProtocol.buildClientState(initial = true))
            .getJSONObject("payload").getJSONObject("visualizer")
        assertEquals(setOf("types", "rate_max", "spectrum"), viz.keySet())
        // 30, not 60 — Wave 5: 5 types × 60 Hz overflowed aiosendspin's
        // 4096-slot paced visualizer queue at a 13-14 s audio lead (~90 s kick).
        assertEquals(30, viz.getInt("rate_max"))
        val types = viz.getJSONArray("types")
        assertTrue("types must be non-empty", types.length() > 0)
        var hasSpectrumType = false
        for (i in 0 until types.length()) {
            assertTrue(
                "type ${types.getString(i)} must be a valid visualizer feature",
                types.getString(i) in SendspinProtocol.VALID_VISUALIZER_TYPES
            )
            if (types.getString(i) == "spectrum") hasSpectrumType = true
        }
        if (hasSpectrumType) {
            assertTrue("spectrum config required when spectrum in types", viz.has("spectrum"))
            val spec = viz.getJSONObject("spectrum")
            assertTrue("n_disp_bins required + positive", spec.getInt("n_disp_bins") > 0)
            assertTrue("scale required", spec.getString("scale") in setOf("lin", "log", "mel"))
            assertTrue("f_min required + >= 0", spec.getInt("f_min") >= 0)
            assertTrue("f_max must be > f_min", spec.getInt("f_max") > spec.getInt("f_min"))
        }
    }

    @Test fun `initial client-state artwork object has width and height keys`() {
        val art = JSONObject(SendspinProtocol.buildClientState(initial = true))
            .getJSONObject("payload").getJSONObject("artwork")
        val channels = art.getJSONArray("channels")
        assertTrue("artwork must have 1-4 channels", channels.length() in 1..4)
        val ch0 = channels.getJSONObject(0)
        assertEquals("album", ch0.getString("source"))
        assertEquals("jpeg", ch0.getString("format"))
        assertEquals(600, ch0.getInt("width"))
        assertEquals(600, ch0.getInt("height"))
        assertTrue("pre-rename media_width must not be sent", !ch0.has("media_width"))
        assertTrue("pre-rename media_height must not be sent", !ch0.has("media_height"))
    }

    // NOTE (Wave 4): the VisualizerSupport/VisualizerState/SpectrumConfig/
    // ArtworkSupport/ArtworkChannel constructor-guard tests live in the shared
    // core (co.ecohash.sendspin.protocol.HelloSupportTest).

    // --- hello payload snapshots (aiosendspin 12/14 compliant shape) ---------
    // These pin the legacy cleartext client/hello bytes: the hello was updated
    // to the aiosendspin 12/14 shape (no artwork@v1_support / trust_level /
    // hello supported_commands; visualizer@v1_support is buffer_capacity only)
    // and must stay unchanged unless the wire schema changes deliberately.

    @Test fun `hello payload full snapshot AUTO (legacy hello, compliant shape)`() {
        val expected = """{"payload":{"visualizer@v1_support":{"buffer_capacity":1000000},"device_info":{"software_version":"1.0","product_name":"SpinViz","manufacturer":"SpinViz"},"name":"Kitchen TV","supported_roles":["player@v1","controller@v1","metadata@v1","artwork@v1","visualizer@v1"],"player@v1_support":{"supported_formats":[{"codec":"flac","sample_rate":96000,"channels":2,"bit_depth":16},{"codec":"flac","sample_rate":48000,"channels":2,"bit_depth":16},{"codec":"flac","sample_rate":44100,"channels":2,"bit_depth":16},{"codec":"opus","sample_rate":48000,"channels":2,"bit_depth":16},{"codec":"pcm","sample_rate":48000,"channels":2,"bit_depth":16}],"buffer_capacity":4000000},"version":1,"client_id":"cid-1"},"type":"client/hello"}"""
        assertEquals(expected, SendspinProtocol.buildClientHello("cid-1", "Kitchen TV"))
    }

    @Test fun `hello payload full snapshot NORMAL (legacy hello, compliant shape)`() {
        val expected = """{"payload":{"visualizer@v1_support":{"buffer_capacity":1000000},"device_info":{"software_version":"1.0","product_name":"SpinViz","manufacturer":"SpinViz"},"name":"Kitchen TV","supported_roles":["player@v1","controller@v1","metadata@v1","artwork@v1","visualizer@v1"],"player@v1_support":{"supported_formats":[{"codec":"opus","sample_rate":48000,"channels":2,"bit_depth":16},{"codec":"flac","sample_rate":96000,"channels":2,"bit_depth":16},{"codec":"flac","sample_rate":48000,"channels":2,"bit_depth":16},{"codec":"flac","sample_rate":44100,"channels":2,"bit_depth":16},{"codec":"pcm","sample_rate":48000,"channels":2,"bit_depth":16}],"buffer_capacity":4000000},"version":1,"client_id":"cid-1"},"type":"client/hello"}"""
        assertEquals(
            expected,
            SendspinProtocol.buildClientHello(
                "cid-1", "Kitchen TV",
                qualityPreference = SendspinProtocol.QualityPreference.NORMAL
            )
        )
    }

    // --- client/state snapshots (aiosendspin 12/14 compliant shape) ----------


    // --- client/state wire snapshots (aiosendspin 12/14 shape) ---------------
    // Intentional wire change: top-level `available` replaces `state`;
    // `output_delay_ms` replaces `static_delay_ms`; supported_commands now
    // includes volume/mute/set_output_delay; the player object is complete on
    // every state; initial state carries artwork+visualizer role objects.

    @Test fun `client-state initial full snapshot`() {
        val expected = """{"payload":{"available":true,"artwork":{"channels":[{"format":"jpeg","width":600,"source":"album","height":600}]},"visualizer":{"types":["loudness","spectrum","beat","peak","f_peak"],"rate_max":30,"spectrum":{"f_max":16000,"f_min":40,"n_disp_bins":48,"scale":"log"}},"player":{"volume":63,"required_lead_time_ms":2000,"supported_commands":["volume","mute","set_output_delay"],"muted":false,"min_buffer_ms":500,"output_delay_ms":250}},"type":"client/state"}"""
        assertEquals(
            expected,
            SendspinProtocol.buildClientState(volume = 63, muted = false, initial = true, outputDelayMs = 250)
        )
    }

    @Test fun `client-state underrun keeps available true snapshot`() {
        // Spec 1.0.0-rc2: available:false means "in use by an external system".
        // A buffer underrun is local (mute/rebuffer) and must keep available:true
        // so MA does not stop playback and ungroup the TV.
        val expected = """{"payload":{"available":true,"player":{"volume":63,"required_lead_time_ms":2000,"supported_commands":["volume","mute","set_output_delay"],"muted":true,"min_buffer_ms":500,"output_delay_ms":0}},"type":"client/state"}"""
        assertEquals(
            expected,
            SendspinProtocol.buildClientState(
                volume = 63, muted = true,
                syncState = co.ecohash.sendspin.state.ClientSyncState.ERROR
            )
        )
    }

    @Test fun `client-state explicit yield carries available false`() {
        val payload = JSONObject(
            SendspinProtocol.buildClientState(available = false)
        ).getJSONObject("payload")
        assertEquals(false, payload.getBoolean("available"))
    }

    @Test fun `client-state output-delay echo snapshot`() {
        val expected = """{"payload":{"available":true,"player":{"volume":63,"required_lead_time_ms":2000,"supported_commands":["volume","mute","set_output_delay"],"muted":false,"min_buffer_ms":500,"output_delay_ms":250}},"type":"client/state"}"""
        assertEquals(
            expected,
            SendspinProtocol.buildClientState(volume = 63, muted = false, outputDelayMs = 250)
        )
    }

    // --- client/state operational state (I-5) --------------------------------

    @Test fun `buildClientState defaults to available true and drops legacy state`() {
        val payload = JSONObject(SendspinProtocol.buildClientState()).getJSONObject("payload")
        assertEquals(true, payload.getBoolean("available"))
        assertTrue("legacy top-level state must not be sent", !payload.has("state"))
    }

    @Test fun `underrun state keeps available true`() {
        // Regression (R1/G1): an audio underrun (syncState ERROR) must NOT flip
        // available to false — the server would stop playback and ungroup.
        val payload = JSONObject(
            SendspinProtocol.buildClientState(syncState = co.ecohash.sendspin.state.ClientSyncState.ERROR)
        ).getJSONObject("payload")
        assertEquals(true, payload.getBoolean("available"))
        assertTrue("legacy top-level state must not be sent", !payload.has("state"))
    }

    @Test fun `incremental underrun state keeps available true`() {
        val payload = JSONObject(
            SendspinClient.incrementalClientState(
                volume = 63,
                muted = true,
                staticDelayMs = 125,
                syncState = co.ecohash.sendspin.state.ClientSyncState.ERROR,
            )
        ).getJSONObject("payload")
        assertEquals(true, payload.getBoolean("available"))
    }

    // --- encrypted client/hello (aiosendspin 12/14 shape) --------------------

    @Test fun `encrypted client hello has compliant shape`() {
        val raw = SendspinProtocol.buildEncryptedClientHello(
            deviceName = "Kitchen TV",
            softwareVersion = "0.2.0"
        )
        val payload = JSONObject(raw).getJSONObject("payload")
        assertTrue("encrypted hello must NOT carry client_id", !payload.has("client_id"))
        assertTrue("encrypted hello must NOT carry version", !payload.has("version"))
        assertTrue("encrypted hello must NOT carry trust_level", !payload.has("trust_level"))
        assertTrue("encrypted hello must NOT carry artwork@v1_support", !payload.has("artwork@v1_support"))
        assertEquals("0.2.0", payload.getJSONObject("device_info").getString("software_version"))
        // unpaired_access must be an object with enabled: true.
        assertEquals(true, payload.getJSONObject("unpaired_access").getBoolean("enabled"))
        // supported_pair_methods is an OBJECT keyed by method name.
        val methods = payload.getJSONObject("supported_pair_methods")
        assertEquals(setOf("pairing_psk"), methods.keySet())
        // Android's org.json stringifies a raw Map passed to put(); pin that
        // pairing_psk/locations are genuine JSONObject/JSONArray values.
        assertTrue(
            "pairing_psk must be a JSONObject, not a raw Map",
            methods.get("pairing_psk") is JSONObject,
        )
        val psk = methods.getJSONObject("pairing_psk")
        assertTrue(
            "locations must be a JSONArray, not a raw List",
            psk.get("locations") is JSONArray,
        )
        assertEquals(listOf("operator"), (0 until psk.getJSONArray("locations").length()).map { psk.getJSONArray("locations").getString(it) })
        // Wire-string guard: no stringified Map ({locations=[operator]}) anywhere.
        assertTrue(
            "supported_pair_methods must serialize as nested JSON objects",
            raw.contains("\"supported_pair_methods\":{\"pairing_psk\":{\"locations\":[\"operator\"]}}"),
        )
        assertTrue(
            "raw Kotlin Map.toString must never reach the wire",
            !raw.contains("{locations="),
        )
        // player support: supported_formats + buffer_capacity only.
        val playerSupport = payload.getJSONObject("player@v1_support")
        assertEquals(setOf("supported_formats", "buffer_capacity"), playerSupport.keySet())
        // visualizer support: buffer_capacity only.
        assertEquals(setOf("buffer_capacity"), payload.getJSONObject("visualizer@v1_support").keySet())
    }

    @Test fun `jsonObjectOf converts nested maps and iterables to JSON types`() {
        val obj = jsonObjectOf(
            mapOf(
                "pairing_psk" to mapOf("locations" to listOf("operator")),
                "nested" to mapOf("list" to listOf(mapOf("k" to 1))),
            )
        )
        val psk = obj.get("pairing_psk")
        assertTrue("nested map must become JSONObject", psk is JSONObject)
        val locations = (psk as JSONObject).get("locations")
        assertTrue("nested list must become JSONArray", locations is JSONArray)
        assertEquals("operator", (locations as JSONArray).getString(0))
        val nestedList = obj.getJSONObject("nested").getJSONArray("list")
        assertTrue(nestedList.get(0) is JSONObject)
        assertEquals(1, nestedList.getJSONObject(0).getInt("k"))
        // org.json object key order is unspecified (HashMap on JVM) — check
        // the serialized values, not full-string order.
        val wire = obj.toString()
        assertTrue(wire.contains("\"pairing_psk\":{\"locations\":[\"operator\"]}"))
        assertTrue(wire.contains("\"nested\":{\"list\":[{\"k\":1}]}"))
        assertTrue(!wire.contains("={") && !wire.contains("{locations="))
    }

    // --- Binary artwork frames (types 8-11) ----------------------------------

    private fun binaryFrame(type: Int, timestamp: Long, body: ByteArray): ByteArray {
        val out = ByteArray(9 + body.size)
        out[0] = type.toByte()
        for (i in 0 until 8) out[1 + i] = ((timestamp shr (8 * (7 - i))) and 0xFF).toByte()
        System.arraycopy(body, 0, out, 9, body.size)
        return out
    }

    /** announce: [type][flags=0x02][timestamp:int64 BE][total_size:uint32 BE]. */
    private fun artworkAnnounce(channel: Int, timestampUs: Long, totalSize: Long): ByteArray {
        val out = ByteArray(14)
        out[0] = (8 + channel).toByte()
        out[1] = 0x02
        for (i in 0 until 8) out[2 + i] = ((timestampUs shr (8 * (7 - i))) and 0xFF).toByte()
        for (i in 0 until 4) out[10 + i] = ((totalSize shr (8 * (3 - i))) and 0xFF).toByte()
        return out
    }

    private fun artworkPart(channel: Int, data: ByteArray): ByteArray {
        val out = ByteArray(2 + data.size)
        out[0] = (8 + channel).toByte()
        out[1] = 0
        System.arraycopy(data, 0, out, 2, data.size)
        return out
    }

    private fun artworkCancel(channel: Int): ByteArray =
        byteArrayOf((8 + channel).toByte(), 0x01)

    @Test fun `artwork announce decodes channel timestamp total_size (big-endian)`() {
        val msg = SendspinProtocol.parseArtworkMessage(
            artworkAnnounce(channel = 2, timestampUs = 0x0001020304050607L, totalSize = 0x00012345L)
        ) as SendspinProtocol.ArtworkMessage.Announce
        assertEquals(2, msg.channel)
        assertEquals(0x0001020304050607L, msg.timestampUs)
        assertEquals(0x00012345L, msg.totalSize)
    }

    @Test fun `artwork total_size 0 announce is the clear signal`() {
        val msg = SendspinProtocol.parseArtworkMessage(artworkAnnounce(0, 1L, 0L))
            as SendspinProtocol.ArtworkMessage.Announce
        assertEquals(0L, msg.totalSize)
    }

    @Test fun `artwork part carries channel and data`() {
        val body = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
        val msg = SendspinProtocol.parseArtworkMessage(artworkPart(3, body))
            as SendspinProtocol.ArtworkMessage.Part
        assertEquals(3, msg.channel)
        assertEquals(3, msg.data.size)
        assertEquals(0xFF, msg.data[0].toInt() and 0xFF)
        // Empty part is well-formed (counts 0 bytes toward total_size).
        val empty = SendspinProtocol.parseArtworkMessage(artworkPart(0, ByteArray(0)))
            as SendspinProtocol.ArtworkMessage.Part
        assertEquals(0, empty.data.size)
    }

    @Test fun `artwork cancel decodes channel`() {
        val msg = SendspinProtocol.parseArtworkMessage(artworkCancel(1))
            as SendspinProtocol.ArtworkMessage.Cancel
        assertEquals(1, msg.channel)
    }

    @Test fun `malformed artwork messages are protocol errors`() {
        fun rejects(name: String, data: ByteArray) {
            try {
                SendspinProtocol.parseArtworkMessage(data)
                throw AssertionError("$name must be rejected")
            } catch (_: SendspinProtocol.ArtworkProtocolException) {
            }
        }
        rejects("empty", ByteArray(0))
        rejects("1 byte", byteArrayOf(8))
        rejects("over 65519 bytes", artworkPart(0, ByteArray(65518)))  // 65520 total
        rejects("announce 13 bytes", artworkAnnounce(0, 1L, 10L).copyOf(13))
        rejects("announce with data", artworkAnnounce(0, 1L, 10L) + byteArrayOf(0))
        rejects("cancel 3 bytes", artworkCancel(0) + byteArrayOf(0))
        rejects("reserved flag bit", byteArrayOf(8, 0x04))
        rejects("both announce and cancel", byteArrayOf(8, 0x03))
        rejects("non-artwork type", byteArrayOf(4, 0, 0, 0))
        // Exactly at the cap is accepted.
        SendspinProtocol.parseArtworkMessage(artworkPart(0, ByteArray(65517)))
    }

    @Test fun `isArtworkBinary and isVisualizerBinary classify by tag`() {
        assertTrue(SendspinProtocol.isArtworkBinary(artworkCancel(0)))
        assertTrue(SendspinProtocol.isArtworkBinary(artworkCancel(3)))
        assertTrue(!SendspinProtocol.isArtworkBinary(binaryFrame(4, 1L, ByteArray(0))))
        assertTrue(SendspinProtocol.isVisualizerBinary(binaryFrame(16, 1L, ByteArray(0))))
        assertTrue(SendspinProtocol.isVisualizerBinary(binaryFrame(21, 1L, ByteArray(0))))
        assertTrue(!SendspinProtocol.isVisualizerBinary(binaryFrame(8, 1L, ByteArray(0))))
    }

    @Test fun `artwork stream start parses positional channels`() {
        val json = """{"type":"stream/start","payload":{"artwork":{"channels":[
            {"source":"album","format":"jpeg","width":600,"height":600},
            {"source":"none"}
        ]}}}"""
        val msg = SendspinProtocol.parse(json) as SendspinProtocol.Message.ArtworkStreamStart
        assertEquals(2, msg.channels.size)
        assertEquals("album", msg.channels[0].source)
        assertEquals("jpeg", msg.channels[0].format)
        assertEquals(600, msg.channels[0].width)
        assertTrue(msg.channels[0].isStreaming)
        assertEquals("none", msg.channels[1].source)
        assertTrue(!msg.channels[1].isStreaming)
        // Omitted channel 2 config is not streamed.
        assertTrue(!(msg.channels.getOrNull(2)?.isStreaming ?: false))
    }

    @Test fun `player stream start carries artwork channels when combined`() {
        val json = """{"type":"stream/start","payload":{
            "player":{"codec":"flac","sample_rate":48000,"channels":2,"bit_depth":16},
            "artwork":{"channels":[{"source":"album","format":"jpeg","width":600,"height":600}]}
        }}"""
        val msg = SendspinProtocol.parse(json) as SendspinProtocol.Message.StreamStart
        assertEquals("flac", msg.codec)
        assertEquals(1, msg.artworkChannels?.size)
        // Player-only start has no artwork channel list.
        val playerOnly = SendspinProtocol.parse(
            """{"type":"stream/start","payload":{"player":{"codec":"flac","sample_rate":48000,"channels":2,"bit_depth":16}}}"""
        ) as SendspinProtocol.Message.StreamStart
        assertNull(playerOnly.artworkChannels)
    }

    @Test fun `stream end captures optional roles list`() {
        val all = SendspinProtocol.parse("""{"type":"stream/end","payload":{}}""") as SendspinProtocol.Message.StreamEnd
        assertNull(all.roles)
        val artworkOnly = SendspinProtocol.parse(
            """{"type":"stream/end","payload":{"roles":["artwork"]}}"""
        ) as SendspinProtocol.Message.StreamEnd
        assertEquals(listOf("artwork"), artworkOnly.roles)
        val playerOnly = SendspinProtocol.parse(
            """{"type":"stream/end","payload":{"roles":["player"]}}"""
        ) as SendspinProtocol.Message.StreamEnd
        assertEquals(listOf("player"), playerOnly.roles)
    }

    // --- Binary visualizer frames (types 16-21) ------------------------------

    @Test fun `parseVisualizerBinary loudness type 16`() {
        val vf = SendspinProtocol.parseVisualizerBinary(binaryFrame(16, 7L, byteArrayOf(0x12, 0x34)))!!
        assertEquals(7L, vf.timestampUs)
        assertEquals(0x1234, vf.loudness)
        assertNull(vf.spectrum)
    }

    @Test fun `parseVisualizerBinary beat type 17 downbeat bit`() {
        assertTrue(SendspinProtocol.parseVisualizerBinary(binaryFrame(17, 1L, byteArrayOf(0x01)))!!.isDownbeat!!)
        assertTrue(!SendspinProtocol.parseVisualizerBinary(binaryFrame(17, 1L, byteArrayOf(0x00)))!!.isDownbeat!!)
    }

    @Test fun `parseVisualizerBinary f_peak type 18 freq and amp`() {
        val vf = SendspinProtocol.parseVisualizerBinary(
            binaryFrame(18, 1L, byteArrayOf(0x01, 0x00, 0x00, 0xFF.toByte()))
        )!!
        assertEquals(256, vf.fPeakFreq)
        assertEquals(255, vf.fPeakAmp)
    }

    @Test fun `parseVisualizerBinary spectrum type 19 sized by n_disp_bins`() {
        // 3 bins × u16 = 6 body bytes.
        val body = byteArrayOf(0x00, 0x01, 0x00, 0x02, 0x00, 0x03)
        val vf = SendspinProtocol.parseVisualizerBinary(binaryFrame(19, 1L, body), spectrumBins = 3)!!
        assertEquals(listOf(1, 2, 3), vf.spectrum!!.toList())
        // Wrong length for the negotiated bin count → reject (defensive).
        assertNull(SendspinProtocol.parseVisualizerBinary(binaryFrame(19, 1L, body), spectrumBins = 4))
    }

    @Test fun `parseVisualizerBinary peak type 20 and pitch type 21`() {
        assertEquals(200, SendspinProtocol.parseVisualizerBinary(binaryFrame(20, 1L, byteArrayOf(200.toByte())))!!.peakStrength)
        val pitch = SendspinProtocol.parseVisualizerBinary(binaryFrame(21, 1L, byteArrayOf(0x2D, 0x00, 0x80.toByte())))!!
        assertEquals(0x2D00, pitch.pitchMidiQ88)
        assertEquals(128, pitch.pitchConfidence)
    }

    @Test fun `parseVisualizerBinary rejects wrong body length`() {
        assertNull(SendspinProtocol.parseVisualizerBinary(binaryFrame(16, 1L, byteArrayOf(0x00))))       // loudness needs 2
        assertNull(SendspinProtocol.parseVisualizerBinary(binaryFrame(18, 1L, byteArrayOf(0x00, 0x00)))) // f_peak needs 4
        assertNull(SendspinProtocol.parseVisualizerBinary(binaryFrame(4, 1L, byteArrayOf(0x00, 0x00))))  // not visualizer
    }

    @Test fun `buildClientHello LOSSLESS omits opus`() {
        val hello = JSONObject(
            SendspinProtocol.buildClientHello(
                "c", "dev",
                qualityPreference = SendspinProtocol.QualityPreference.LOSSLESS
            )
        )
        val formats = hello.getJSONObject("payload")
            .getJSONObject("player@v1_support").getJSONArray("supported_formats")
        for (i in 0 until formats.length()) {
            val codec = formats.getJSONObject(i).getString("codec")
            assertTrue("LOSSLESS must not advertise $codec", codec == "flac" || codec == "pcm")
        }
    }

    @Test fun `buildClientHello NORMAL puts opus first`() {
        val hello = JSONObject(
            SendspinProtocol.buildClientHello(
                "c", "dev",
                qualityPreference = SendspinProtocol.QualityPreference.NORMAL
            )
        )
        val formats = hello.getJSONObject("payload")
            .getJSONObject("player@v1_support").getJSONArray("supported_formats")
        assertEquals("opus", formats.getJSONObject(0).getString("codec"))
    }

    @Test fun `buildClientCommand volume payload is well-formed`() {
        val cmd = JSONObject(SendspinProtocol.buildClientCommand("volume", volume = 55))
        assertEquals("client/command", cmd.getString("type"))
        val controller = cmd.getJSONObject("payload").getJSONObject("controller")
        assertEquals("volume", controller.getString("command"))
        assertEquals(55, controller.getInt("volume"))
    }

    @Test fun `buildClientTime wraps client_transmitted under payload`() {
        val json = JSONObject(SendspinProtocol.buildClientTime(clientTransmittedUs = 1_234L))
        assertEquals("client/time", json.getString("type"))
        assertEquals(1_234L, json.getJSONObject("payload").getLong("client_transmitted"))
    }

    @Test fun `buildClientState carries available and complete player object`() {
        val state = JSONObject(SendspinProtocol.buildClientState())
        val payload = state.getJSONObject("payload")
        assertEquals(true, payload.getBoolean("available"))
        assertTrue("legacy top-level state must not be sent", !payload.has("state"))
        val player = payload.getJSONObject("player")
        // Deprecated player.state must NOT be present.
        assertTrue("player object must not carry deprecated state", !player.has("state"))
        assertEquals(100, player.getInt("volume"))
        // aiosendspin requires the timing/commands fields on EVERY player object.
        assertEquals(0, player.getInt("output_delay_ms"))
        assertEquals(2000, player.getInt("required_lead_time_ms"))
        assertEquals(500, player.getInt("min_buffer_ms"))
        assertTrue("pre-rename static_delay_ms must not be sent", !player.has("static_delay_ms"))
        val cmds = player.getJSONArray("supported_commands")
        val cmdList = (0 until cmds.length()).map { i -> cmds.getString(i) }
        assertEquals(listOf("volume", "mute", "set_output_delay"), cmdList)
        // Incremental state omits the role objects (unchanged).
        assertTrue("incremental state omits artwork", !payload.has("artwork"))
        assertTrue("incremental state omits visualizer", !payload.has("visualizer"))
    }

    @Test fun `initial buildClientState includes lead time and buffer requirements`() {
        val state = JSONObject(SendspinProtocol.buildClientState(initial = true))
        val payload = state.getJSONObject("payload")
        val player = payload.getJSONObject("player")
        assertEquals(0, player.getInt("output_delay_ms"))
        assertEquals(2000, player.getInt("required_lead_time_ms"))
        assertEquals(500, player.getInt("min_buffer_ms"))
        assertTrue("initial state must carry artwork", payload.has("artwork"))
        assertTrue("initial state must carry visualizer", payload.has("visualizer"))
    }

    @Test fun `buildClientState echoes volume and mute`() {
        val player = JSONObject(SendspinProtocol.buildClientState(volume = 33, muted = true))
            .getJSONObject("payload").getJSONObject("player")
        assertEquals(33, player.getInt("volume"))
        assertTrue(player.getBoolean("muted"))
    }

    @Test fun `buildClientHello advertises large buffer capacity`() {
        val support = JSONObject(SendspinProtocol.buildClientHello("c", "dev"))
            .getJSONObject("payload").getJSONObject("player@v1_support")
        // Must be well above the old 96000 that throttled the server send window.
        assertTrue("buffer_capacity should be >= 1MB", support.getInt("buffer_capacity") >= 1_000_000)
    }

    @Test fun `buildClientHello drops unplayable 24-bit pcm`() {
        val formats = JSONObject(SendspinProtocol.buildClientHello("c", "dev"))
            .getJSONObject("payload").getJSONObject("player@v1_support").getJSONArray("supported_formats")
        for (i in 0 until formats.length()) {
            val f = formats.getJSONObject(i)
            if (f.getString("codec") == "pcm") {
                assertEquals("pcm must be 16-bit only (AudioTrack is PCM_16BIT)", 16, f.getInt("bit_depth"))
            }
        }
    }

    @Test fun `buildClientHello advertises no FLAC above 16-bit`() {
        // B1 / project decision: AudioTrack output is 16-bit PCM and the 24-bit
        // decode→output path is unverified, so we must never advertise 24-bit
        // FLAC (MA would then send hi-res the AudioTrack can't take).
        for (q in SendspinProtocol.QualityPreference.entries) {
            val formats = JSONObject(SendspinProtocol.buildClientHello("c", "dev", qualityPreference = q))
                .getJSONObject("payload").getJSONObject("player@v1_support").getJSONArray("supported_formats")
            var sawFlac = false
            for (i in 0 until formats.length()) {
                val f = formats.getJSONObject(i)
                if (f.getString("codec") == "flac") {
                    sawFlac = true
                    assertEquals("FLAC must be advertised at 16-bit only ($q)", 16, f.getInt("bit_depth"))
                }
            }
            assertTrue("expected at least one FLAC format for $q", sawFlac)
        }
    }

    @Test fun `initial client state advertises set_output_delay support`() {
        val player = JSONObject(SendspinProtocol.buildClientState(initial = true))
            .getJSONObject("payload").getJSONObject("player")
        val cmds = player.getJSONArray("supported_commands")
        val list = (0 until cmds.length()).map { i -> cmds.getString(i) }
        assertTrue("client/state must advertise set_output_delay", "set_output_delay" in list)
        assertTrue("pre-rename set_static_delay must not be advertised", "set_static_delay" !in list)
    }

    @Test fun `initial client state echoes the persisted output delay`() {
        val player = JSONObject(SendspinProtocol.buildClientState(initial = true, outputDelayMs = 320))
            .getJSONObject("payload").getJSONObject("player")
        assertEquals(320, player.getInt("output_delay_ms"))
        assertTrue("pre-rename static_delay_ms must not be sent", !player.has("static_delay_ms"))
    }

    @Test fun `incremental output-delay echo carries output_delay_ms and a complete player`() {
        val player = JSONObject(
            SendspinProtocol.buildClientState(volume = 70, muted = false, outputDelayMs = 120)
        ).getJSONObject("payload").getJSONObject("player")
        assertEquals(120, player.getInt("output_delay_ms"))
        // aiosendspin checks these on every player object (initial or incremental).
        assertEquals(2000, player.getInt("required_lead_time_ms"))
        assertEquals(500, player.getInt("min_buffer_ms"))
        val cmds = player.getJSONArray("supported_commands")
        assertTrue("must always advertise supported_commands", cmds.length() == 3)
    }

    @Test fun `incremental volume-mute echo from SendspinClient carries the calibrated output delay`() {
        // Regression: the volume/mute echo and emitSyncState paths called the
        // builder without outputDelayMs, resetting server-calibrated delay to 0.
        val echo = JSONObject(
            SendspinClient.incrementalClientState(volume = 55, muted = false, staticDelayMs = 250)
        ).getJSONObject("payload").getJSONObject("player")
        assertEquals(250, echo.getInt("output_delay_ms"))
        assertEquals(55, echo.getInt("volume"))

        val err = JSONObject(
            SendspinClient.incrementalClientState(
                volume = 63,
                muted = true,
                staticDelayMs = 125,
                syncState = co.ecohash.sendspin.state.ClientSyncState.ERROR,
            )
        ).getJSONObject("payload")
        assertEquals(true, err.getBoolean("available"))
        assertEquals(125, err.getJSONObject("player").getInt("output_delay_ms"))
    }

    @Test fun `incremental volume echo carries output_delay_ms`() {
        val player = JSONObject(SendspinProtocol.buildClientState(volume = 50, muted = false, outputDelayMs = 80))
            .getJSONObject("payload").getJSONObject("player")
        assertEquals(80, player.getInt("output_delay_ms"))
        assertEquals(50, player.getInt("volume"))
    }

    @Test fun `server command set_static_delay parsed`() {
        val json = """
            {"type":"server/command","payload":{"player":{"command":"set_static_delay","static_delay_ms":250}}}
        """.trimIndent()
        val msg = SendspinProtocol.parse(json) as SendspinProtocol.Message.ServerCommand
        assertEquals("set_static_delay", msg.command)
        assertEquals(250, msg.staticDelayMs)
        assertNull(msg.volume)
        assertTrue(co.ecohash.sendspin.protocol.DualWire.isSetDelay(msg.command))
    }

    @Test fun `server command set_output_delay parsed with output_delay_ms`() {
        val json = """
            {"type":"server/command","payload":{"player":{"command":"set_output_delay","output_delay_ms":250}}}
        """.trimIndent()
        val msg = SendspinProtocol.parse(json) as SendspinProtocol.Message.ServerCommand
        assertEquals("set_output_delay", msg.command)
        assertEquals(250, msg.staticDelayMs)
        assertTrue(co.ecohash.sendspin.protocol.DualWire.isSetDelay(msg.command))
    }

    @Test fun `server command prefers output_delay_ms over static_delay_ms`() {
        val json = """
            {"type":"server/command","payload":{"player":{"command":"set_static_delay","output_delay_ms":100,"static_delay_ms":250}}}
        """.trimIndent()
        val msg = SendspinProtocol.parse(json) as SendspinProtocol.Message.ServerCommand
        assertEquals(100, msg.staticDelayMs)
    }

    @Test fun `server command output_delay_ms JSON null falls back to static_delay_ms`() {
        val json = """
            {"type":"server/command","payload":{"player":{"command":"set_static_delay","output_delay_ms":null,"static_delay_ms":250}}}
        """.trimIndent()
        val msg = SendspinProtocol.parse(json) as SendspinProtocol.Message.ServerCommand
        assertEquals(250, msg.staticDelayMs)
    }

    @Test fun `metadata JSON null is ServerState CLEAR_ALL not Unknown`() {
        val msg = SendspinProtocol.parse(
            """{"type":"server/state","payload":{"metadata":null}}"""
        )
        assertTrue(msg is SendspinProtocol.Message.ServerState)
        val state = msg as SendspinProtocol.Message.ServerState
        assertEquals(SendspinProtocol.MetadataInfo.CLEAR_ALL, state.metadata)
        assertTrue(state.metadata!!.clearAll)
        assertNull(state.controller)
    }

    @Test fun `metadata absent with controller is ServerState with null metadata`() {
        val json = """
            {"type":"server/state","payload":{"controller":{"supported_commands":[],"volume":50,"muted":false}}}
        """.trimIndent()
        val msg = SendspinProtocol.parse(json) as SendspinProtocol.Message.ServerState
        assertNull(msg.metadata)
        assertNotNull(msg.controller)
    }

    @Test fun `metadata field JSON null is Cleared and absent is Absent`() {
        val json = """
            {"type":"server/state","payload":{"metadata":{"title":null,"artist":"Kept"}}}
        """.trimIndent()
        val md = (SendspinProtocol.parse(json) as SendspinProtocol.Message.ServerState).metadata!!
        assertEquals(SendspinProtocol.MetaField.Cleared, md.title)
        assertEquals(SendspinProtocol.MetaField.Set("Kept"), md.artist)
        assertEquals(SendspinProtocol.MetaField.Absent, md.album)
        assertEquals(SendspinProtocol.MetaField.Absent, md.artworkUrl)
        assertTrue(!md.clearAll)
    }

    @Test fun `buildClientGoodbye carries reason`() {
        val json = JSONObject(SendspinProtocol.buildClientGoodbye())
        assertEquals("client/goodbye", json.getString("type"))
        assertEquals("shutdown", json.getJSONObject("payload").getString("reason"))
    }

    // ---- spec-currency 2026-09-01 (spec HEAD vs aiosendspin 9.1.1) ----

    @Test fun `client-state clamps out-of-range output_delay_ms (spec 176)`() {
        // Spec #176 makes the 0-5000 clamp normative for clients. aiosendspin
        // validates the same range by RAISING on parse, so an unclamped value
        // is a rejected client/state.
        val hi = JSONObject(SendspinProtocol.buildClientState(initial = true, outputDelayMs = 9_999))
            .getJSONObject("payload").getJSONObject("player").getInt("output_delay_ms")
        assertEquals(5_000, hi)

        val lo = JSONObject(SendspinProtocol.buildClientState(initial = true, outputDelayMs = -1))
            .getJSONObject("payload").getJSONObject("player").getInt("output_delay_ms")
        assertEquals(0, lo)

        // Incremental state clamps too.
        val echo = JSONObject(
            SendspinProtocol.buildClientState(outputDelayMs = 9_999)
        ).getJSONObject("payload").getJSONObject("player").getInt("output_delay_ms")
        assertEquals(5_000, echo)
    }

    @Test fun `audio binary header is 9 bytes — send_ahead is NOT on the wire (spec 167)`() {
        // Spec HEAD #167 inserts a uint32 `send_ahead` at bytes 9-12 of the
        // type-4 audio chunk, moving the payload to byte 13. aiosendspin 9.1.1
        // does NOT implement it: BINARY_HEADER_FORMAT is ">Bq" (9 bytes,
        // models/__init__.py:70), so the live wire still starts the payload at
        // byte 9. This test pins the CURRENT wire deliberately.
        //
        // If this test starts failing against a real server, #167 has shipped:
        // do NOT just move the offset — the two layouts are not
        // self-distinguishing, so the change must be gated on a server version
        // signal. See docs/sendspin-spec-currency-audit-2026-09-01.md.
        val payload = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte())
        val frame = ByteArray(9 + payload.size)
        frame[0] = 4
        // timestamp = 1 (big-endian int64) in bytes 1..8
        frame[8] = 1
        payload.copyInto(frame, 9)

        val chunk = SendspinProtocol.parseAudioBinary(frame)
        assertNotNull(chunk)
        assertEquals(1L, chunk!!.timestampUs)
        assertEquals(payload.size, chunk.data.size)
        assertEquals(0xAA.toByte(), chunk.data[0])
    }

    @Test fun `buildClientTime uses monotonic-domain default`() {
        // Default stamp should come from System.nanoTime()/1000 — a value in the
        // nanoTime domain is far smaller than wall-clock micros (year-2020+ epoch
        // is ~1.6e15 µs; nanoTime since boot is typically < 1e13 µs).
        val ts = JSONObject(SendspinProtocol.buildClientTime()).getJSONObject("payload").getLong("client_transmitted")
        val wallClockUs = System.currentTimeMillis() * 1000L
        assertTrue("client_transmitted should be monotonic, not wall-clock", ts < wallClockUs)
    }

    // --- inbound WebSocket origin rejection (R2/G2, spec connection.md:19) ----

    private val validUpgradeLine = "GET /sendspin HTTP/1.1"
    private fun validHeaders() = mapOf(
        "Upgrade" to "websocket",
        "Sec-WebSocket-Key" to "dGhlIHNhbXBsZSBub25jZQ==",
    )

    @Test fun `inbound upgrade without Origin is accepted`() {
        assertNull(SendspinClient.incomingRequestRejection(validUpgradeLine, validHeaders()))
    }

    @Test fun `inbound upgrade with Origin is rejected with 403`() {
        val headers = validHeaders() + ("Origin" to "http://192.168.1.10")
        val rejection = SendspinClient.incomingRequestRejection(validUpgradeLine, headers)
        assertNotNull(rejection)
        assertEquals("403 Forbidden", rejection!!.first)
        // Header names are matched case-insensitively.
        val lower = mapOf(
            "upgrade" to "websocket",
            "sec-websocket-key" to "dGhlIHNhbXBsZSBub25jZQ==",
            "origin" to "http://x"
        )
        assertEquals("403 Forbidden", SendspinClient.incomingRequestRejection(validUpgradeLine, lower)?.first)
    }

    @Test fun `non-upgrade or non-sendspin path is rejected with 400`() {
        assertEquals(
            "400 Bad Request",
            SendspinClient.incomingRequestRejection("GET /wrong HTTP/1.1", validHeaders())?.first
        )
        assertEquals(
            "400 Bad Request",
            SendspinClient.incomingRequestRejection(validUpgradeLine, mapOf("Upgrade" to "websocket"))?.first
        )
    }

    @Test fun `client listener port defaults to 8928 with 8927 fallback`() {
        assertEquals(8928, SendspinClient.DEFAULT_PORT)
        assertEquals(8927, SendspinClient.FALLBACK_PORT)
    }

}
