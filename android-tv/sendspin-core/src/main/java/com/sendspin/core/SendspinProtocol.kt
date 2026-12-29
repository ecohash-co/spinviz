package com.sendspin.core

import co.ecohash.sendspin.protocol.ArtworkChannel
import co.ecohash.sendspin.state.ClientSyncState
import co.ecohash.sendspin.state.StaticDelay
import co.ecohash.sendspin.protocol.ArtworkSupport
import co.ecohash.sendspin.protocol.HelloSupport
import co.ecohash.sendspin.protocol.ServerCommandParse
import co.ecohash.sendspin.protocol.SpectrumConfig
import co.ecohash.sendspin.protocol.VisualizerState
import co.ecohash.sendspin.protocol.VisualizerSupport
import com.sendspin.logging.SpinLog
import org.json.JSONArray
import org.json.JSONObject

/**
 * Minimal Sendspin protocol helpers for hello/handshake and stream start.
 */
object SendspinProtocol {
    private const val TAG = "SendspinProtocol"

    /**
     * Per-field tri-state for inbound metadata strings.
     * Absent = keep previous at the client; Cleared = JSON null (write empty/null);
     * Set = replace.
     */
    sealed class MetaField {
        data object Absent : MetaField()
        data object Cleared : MetaField()
        data class Set(val value: String) : MetaField()

        fun merge(prev: String?): String? = when (this) {
            Absent -> prev
            Cleared -> null
            is Set -> value
        }
    }

    data class MetadataInfo(
        val title: MetaField = MetaField.Absent,
        val artist: MetaField = MetaField.Absent,
        val album: MetaField = MetaField.Absent,
        val artworkUrl: MetaField = MetaField.Absent,
        val trackProgressMs: Long = 0,
        val trackDurationMs: Long = 0,
        val playbackSpeed: Int = 0,  // 1000=playing, 0=paused
        /** Object-level JSON null: client resets all metadata fields. */
        val clearAll: Boolean = false,
    ) {
        companion object {
            val CLEAR_ALL = MetadataInfo(
                title = MetaField.Cleared,
                artist = MetaField.Cleared,
                album = MetaField.Cleared,
                artworkUrl = MetaField.Cleared,
                clearAll = true,
            )
        }
    }

    data class ControllerInfo(
        val supportedCommands: List<String> = emptyList(),
        val volume: Int = 100,
        val muted: Boolean = false,
        val repeat: String = "off",   // off | one | all
        val shuffle: Boolean = false
    )

    sealed class Message {
        data class ServerHello(val serverId: String, val activeRoles: List<String>) : Message()
        data class StreamStart(
            val codec: String,
            val sampleRate: Int,
            val channels: Int,
            val bitDepth: Int,
            val codecHeader: String? = null,
            // Artwork channel configs carried in the SAME stream/start message,
            // if the server combined role stream starts. Correctly-shaped
            // servers (aiosendspin) send a separate artwork-only stream/start.
            val artworkChannels: List<ArtworkChannelConfig>? = null,
        ) : Message()
        /**
         * `stream/start` that only carries an artwork object (no player
         * object). `channels` is positional from channel 0 (length 0-4); a
         * channel the array does not cover counts as `source: 'none'`.
         */
        data class ArtworkStreamStart(
            val channels: List<ArtworkChannelConfig>
        ) : Message()
        data class ServerTime(
            val clientTransmitted: Long,
            val serverReceived: Long,
            val serverTransmitted: Long
        ) : Message()
        data class ServerState(
            val metadata: MetadataInfo? = null,
            val controller: ControllerInfo? = null
        ) : Message()
        /**
         * Server-initiated player command (server/command). MA sends these in
         * response to our controller volume/mute round-trip, and to push
         * external volume changes. null fields mean "not part of this command".
         */
        data class ServerCommand(
            val command: String,
            val volume: Int? = null,
            val mute: Boolean? = null,
            val staticDelayMs: Int? = null
        ) : Message()
        object StreamClear : Message()
        /** `stream/end`; `roles == null` means every active stream ends. */
        data class StreamEnd(val roles: List<String>? = null) : Message()
        data class GroupUpdate(val playbackState: String, val groupId: String?) : Message()

        object Unknown : Message()
    }

    data class AudioFrame(
        val timestampUs: Long,
        val data: ByteArray
    )

    /**
     * One artwork wire message (spec 1.0.0-rc2 `roles/artwork/v1.md`):
     * announce `type | flags=0x02 | timestamp:8 | total_size:4`,
     * part `type | flags=0 | data...`, cancel `type | flags=0x01`.
     * Complete images are reassembled by [ArtworkAssembler].
     */
    sealed class ArtworkMessage {
        data class Announce(val channel: Int, val timestampUs: Long, val totalSize: Long) : ArtworkMessage()
        data class Part(val channel: Int, val data: ByteArray) : ArtworkMessage()
        data class Cancel(val channel: Int) : ArtworkMessage()
    }

    /** Malformed artwork message (spec: protocol error → close the connection). */
    class ArtworkProtocolException(message: String) : Exception(message)

    /**
     * One channel's configuration from an artwork `stream/start`. `source` is
     * `'album' | 'artist' | 'none'`; any other/missing value is not streamed.
     */
    data class ArtworkChannelConfig(
        val source: String,
        val format: String? = null,
        val width: Int? = null,
        val height: Int? = null,
    ) {
        val isStreaming: Boolean get() = source == "album" || source == "artist"
    }

    /**
     * A decoded visualizer feature frame (binary types 16-21). On the v1 wire
     * each binary message carries exactly one feature, so a given frame
     * populates only the fields for its type. Values are the raw unsigned
     * integers off the wire (u16 unless noted); the app scales them. Mirrors
     * the SendspinKit `VisualizerFrame` (aiosendspin models/visualizer.py).
     */
    data class VisualizerFrame(
        val timestampUs: Long,
        val loudness: Int? = null,      // type 16 (u16)
        val fPeakFreq: Int? = null,     // type 18 (u16, Hz)
        val fPeakAmp: Int? = null,      // type 18 (u16)
        val spectrum: IntArray? = null, // type 19 (n_disp_bins × u16)
        val peakStrength: Int? = null,  // type 20 (u8, 0-255)
        val pitchMidiQ88: Int? = null,  // type 21 (u16, MIDI Q8.8)
        val pitchConfidence: Int? = null, // type 21 (u8, 0-255)
        val isDownbeat: Boolean? = null   // type 17 (flags bit0)
    )

    // NOTE (Wave 4): the client/state operational state machine lives in the
    // shared core. `available` is NOT derived from syncState: per spec 1.0.0-rc2
    // `available: false` means "in use by an external system" (the server stops
    // playback and does not auto-rejoin). A buffer underrun is a local condition
    // (mute / drop-late / rebuffer) and must keep `available: true`; only an
    // explicit yield (e.g. demo mode / external source) flips it false.

    // I-3 support-object invariants live in the shared core (Wave 4):
    // co.ecohash.sendspin.protocol.{VisualizerSupport, VisualizerState,
    // SpectrumConfig, ArtworkSupport, ArtworkChannel} carry the construction-time
    // require() guards. In client/hello ONLY `visualizer@v1_support {buffer_capacity}`
    // goes; the visualizer stream config and artwork channels are client/state
    // role objects (aiosendspin 12/14 shape).
    val VALID_VISUALIZER_TYPES: Set<String> get() = HelloSupport.VALID_VISUALIZER_TYPES

    /** client/hello `visualizer@v1_support` — only `buffer_capacity`. */
    val ADVERTISED_VISUALIZER_SUPPORT: VisualizerSupport
        get() = HelloSupport.ADVERTISED_VISUALIZER_SUPPORT

    /** client/state `visualizer` object (types/rate_max/spectrum). */
    val ADVERTISED_VISUALIZER_STATE: VisualizerState
        get() = HelloSupport.ADVERTISED_VISUALIZER_STATE

    /**
     * client/state `artwork` object THIS client advertises (album JPEG,
     * 600×600). Never sent as an `artwork@v1_support` hello object.
     */
    val ADVERTISED_ARTWORK_STATE: ArtworkSupport
        get() = HelloSupport.ADVERTISED_ARTWORK_STATE

    /** client/hello `supported_pair_methods` object (method name -> descriptor). */
    val ADVERTISED_SUPPORTED_PAIR_METHODS: Map<String, Any>
        get() = HelloSupport.ADVERTISED_SUPPORTED_PAIR_METHODS

    // org.json glue for the shared (JSON-agnostic) objects. Key names and
    // put-order mirror toJsonMap() — the snapshot tests pin the resulting bytes.
    private fun SpectrumConfig.toJson(): JSONObject = JSONObject().apply {
        put("n_disp_bins", nDispBins)
        put("scale", scale)
        put("f_min", fMin)
        put("f_max", fMax)
    }

    private fun VisualizerSupport.toJson(): JSONObject = JSONObject().apply {
        put("buffer_capacity", bufferCapacity)
    }

    private fun VisualizerState.toJson(): JSONObject = JSONObject().apply {
        put("types", JSONArray(types))
        put("rate_max", rateMax)
        spectrum?.let { put("spectrum", it.toJson()) }
    }

    private fun ArtworkChannel.toJson(): JSONObject = JSONObject().apply {
        put("source", source)
        format?.let { put("format", it) }
        width?.let { put("width", it) }
        height?.let { put("height", it) }
    }

    private fun ArtworkSupport.toJson(): JSONObject = JSONObject().apply {
        put("channels", JSONArray(channels.map { it.toJson() }))
    }

    /** n_disp_bins we negotiated — needed to size an inbound spectrum frame. */
    val negotiatedSpectrumBins: Int
        get() = ADVERTISED_VISUALIZER_STATE.spectrum?.nDispBins ?: 0

    /**
     * player@v1 `buffer_capacity` advertised in client/hello (bytes).
     *
     * Sync v6 (2026-09-24, sendspin-core-kotlin docs/SYNC-V6-SPEC.md "Buffer
     * depth"): in aiosendspin 9.1.1 (MA 2.10.4) this is a per-client byte cap
     * on compressed send-ahead only — it does not move the group start (that is
     * `min_buffer_ms` / `required_lead_time_ms`, unchanged). 4 MB ≈ 10 s of
     * worst-case FLAC 96 kHz of stall tolerance; the decoded PCM queue
     * ([AudioPlayer] MAX_QUEUE_MS) is sized well above that. After v6 no timing
     * decision reads queue depth, so a deeper queue cannot move the playout
     * instant.
     */
    const val PLAYER_BUFFER_CAPACITY_BYTES = 4_000_000

    /**
     * Audio quality preference — controls codec priority in client/hello.
     * Order matters: Music Assistant picks the first matching format.
     */
    enum class QualityPreference {
        AUTO,      // FLAC preferred, Opus + PCM fallback (default)
        LOSSLESS,  // FLAC only — no lossy codecs advertised
        HIGH,      // Same as AUTO (explicit choice)
        NORMAL     // Opus preferred — lower bandwidth for weak WiFi
    }

    private val ROLES = listOf(
        "player@v1",
        "controller@v1",
        "metadata@v1",
        "artwork@v1",
        "visualizer@v1"
    )

    private fun deviceInfoJson(softwareVersion: String): JSONObject = JSONObject().apply {
        put("product_name", "SpinViz")
        put("manufacturer", "SpinViz")
        put("software_version", softwareVersion)
    }

    /**
     * Player support object shared by both hellos. aiosendspin 12/14 shape:
     * ONLY `supported_formats` + `buffer_capacity` (player commands live in
     * `client/state.player.supported_commands`).
     */
    private fun playerSupportJson(
        bufferCapacityBytes: Int,
        qualityPreference: QualityPreference
    ): JSONObject = JSONObject().apply {
        put("supported_formats", buildSupportedFormats(qualityPreference))
        put("buffer_capacity", bufferCapacityBytes)
    }

    /** Supported roles array shared by both hellos. */
    private fun supportedRolesJson(): JSONArray = JSONArray(ROLES)

    /**
     * Build a LEGACY cleartext client/hello (non-Noise fallback for a server
     * that answers client/init with the old combined server/hello).
     *
     * Carries `client_id`/`version: 1` (required by the unencrypted hello
     * path), no `artwork@v1_support`, no `trust_level`, no player
     * `supported_commands`, and `visualizer@v1_support` is only
     * `{buffer_capacity}` — stream config/artwork channels go in client/state.
     */
    fun buildClientHello(
        clientId: String,
        deviceName: String,
        // Sync v6 (docs/SYNC-V6-SPEC.md "Buffer depth"): a FIXED per-client
        // send-ahead cap, independent of the DAC depth setting. See
        // [PLAYER_BUFFER_CAPACITY_BYTES].
        bufferCapacityBytes: Int = PLAYER_BUFFER_CAPACITY_BYTES,
        qualityPreference: QualityPreference = QualityPreference.AUTO,
        softwareVersion: String = "1.0"
    ): String {
        val payload = JSONObject().apply {
            put("client_id", clientId)
            put("name", deviceName)
            put("version", 1)
            put("supported_roles", supportedRolesJson())
            put("device_info", deviceInfoJson(softwareVersion))
            put("player@v1_support", playerSupportJson(bufferCapacityBytes, qualityPreference))
            put("visualizer@v1_support", ADVERTISED_VISUALIZER_SUPPORT.toJson())
        }
        return JSONObject().apply {
            put("type", "client/hello")
            put("payload", payload)
        }.toString()
    }

    /**
     * Build the ENCRYPTED-path client/hello (aiosendspin 12/14 shape).
     *
     * Sent only after the Noise transport is up. `client_id`/`version` belong
     * to `client/init` and are omitted here. Includes:
     *  - `unpaired_access: {"enabled": true}` (required object on encrypted hellos),
     *  - `supported_pair_methods` as an OBJECT keyed by method name
     *    (`pairing_psk` required on encrypted connections),
     *  - `player@v1_support` (formats + buffer_capacity only),
     *  - `visualizer@v1_support` (`buffer_capacity` only),
     *  - NO `artwork@v1_support`, NO `trust_level`.
     */
    fun buildEncryptedClientHello(
        deviceName: String,
        bufferCapacityBytes: Int = PLAYER_BUFFER_CAPACITY_BYTES,
        qualityPreference: QualityPreference = QualityPreference.AUTO,
        unpairedAccess: Boolean = true,
        softwareVersion: String = "1.0"
    ): String {
        val payload = JSONObject().apply {
            put("name", deviceName)
            put("unpaired_access", JSONObject().put("enabled", unpairedAccess))
            put("supported_pair_methods", jsonObjectOf(ADVERTISED_SUPPORTED_PAIR_METHODS))
            put("supported_roles", supportedRolesJson())
            put("device_info", deviceInfoJson(softwareVersion))
            put("player@v1_support", playerSupportJson(bufferCapacityBytes, qualityPreference))
            put("visualizer@v1_support", ADVERTISED_VISUALIZER_SUPPORT.toJson())
        }
        return JSONObject().apply {
            put("type", "client/hello")
            put("payload", payload)
        }.toString()
    }

    /**
     * Pairing abort for a `server/activate` we cannot satisfy (no pairing UX).
     * Spec: the socket stays up; playback does not resume without trust.
     */
    fun buildPairAbort(reason: String = "method_not_supported"): String =
        JSONObject().apply {
            put("type", "pair/abort")
            put("payload", JSONObject().put("reason", reason))
        }.toString()

    /** `server/activate` payload (activities/active_roles/pairing method). */
    data class ServerActivate(
        val activities: List<String>,
        val activeRoles: List<String>,
        val pairingMethod: String?
    )

    /**
     * Parse `server/activate`. Separate from [parse]'s sealed Message set: the
     * activate event only matters to the handshake state machine, and adding it
     * to the sealed hierarchy would ripple through every consumer's `when`.
     * Returns null when [text] is not a server/activate.
     */
    fun parseServerActivate(text: String): ServerActivate? {
        val json = try {
            JSONObject(text)
        } catch (_: Exception) {
            return null
        }
        if (json.optString("type") != "server/activate") return null
        val payload = json.optJSONObject("payload")
            ?: return ServerActivate(emptyList(), emptyList(), null)
        val activities = mutableListOf<String>()
        payload.optJSONArray("activities")?.let { arr ->
            for (i in 0 until arr.length()) activities.add(arr.getString(i))
        }
        val roles = mutableListOf<String>()
        payload.optJSONArray("active_roles")?.let { arr ->
            for (i in 0 until arr.length()) roles.add(arr.getString(i))
        }
        val pairingMethod = payload.optJSONObject("pairing")
            ?.optString("method")
            ?.takeIf { it.isNotBlank() }
        return ServerActivate(activities, roles, pairingMethod)
    }

    /**
     * Build supported_formats array based on quality preference.
     * Order matters — Music Assistant picks the first matching format.
     */
    private fun buildSupportedFormats(quality: QualityPreference): JSONArray {
        val formats = JSONArray()

        fun addFlacFormats() {
            // 16-bit ONLY (B1 / project decision). AudioTrack output is hardcoded
            // to ENCODING_PCM_16BIT (AudioPlayer.start) and the 24-bit decode →
            // output path is unverified — advertising 24-bit FLAC made MA send
            // hi-res streams the FLAC MediaCodec decodes to 24/32-bit PCM that the
            // 16-bit AudioTrack can't accept (or silently truncates). We still
            // offer hi-res SAMPLE RATES (96k/48k) at 16-bit depth, which the
            // decode → 16-bit-PCM → AudioTrack path handles correctly.
            formats.put(format("flac", 96000, 2, 16))
            formats.put(format("flac", 48000, 2, 16))
            formats.put(format("flac", 44100, 2, 16))
        }

        fun addOpusFormats() {
            formats.put(format("opus", 48000, 2, 16))
        }

        fun addPcmFormats() {
            // Only 16-bit PCM: AudioTrack is hardcoded to ENCODING_PCM_16BIT and
            // PcmDecoder is a passthrough, so pcm/96000/24 would play as static.
            formats.put(format("pcm", 48000, 2, 16))
        }

        when (quality) {
            QualityPreference.LOSSLESS -> {
                addFlacFormats()
                addPcmFormats()
            }
            QualityPreference.NORMAL -> {
                addOpusFormats()
                addFlacFormats()
                addPcmFormats()
            }
            QualityPreference.AUTO, QualityPreference.HIGH -> {
                addFlacFormats()
                addOpusFormats()
                addPcmFormats()
            }
        }

        return formats
    }

    /**
     * Build a client/state message (aiosendspin 12/14 shape).
     *
     * Payload: `available: Boolean` (top-level `state` is superseded/flagged)
     * plus role objects `player`, and `artwork`/`visualizer` on the initial
     * state. aiosendspin checks the required player fields on EVERY
     * client/state that carries a `player` object, so the player object is
     * always complete: `output_delay_ms`, `required_lead_time_ms`,
     * `min_buffer_ms`, `supported_commands` (volume, mute, set_output_delay),
     * `volume` (required when volume is advertised) and `muted`.
     */
    fun buildClientState(
        volume: Int = 100,
        muted: Boolean = false,
        // Initial state carries all role objects for active roles (player,
        // artwork, visualizer). Incremental updates carry available + player.
        initial: Boolean = false,
        outputDelayMs: Int = 0,
        requiredLeadTimeMs: Int = 2_000,
        minBufferMs: Int = 500,
        // Client operational state (I-5). Tracked locally for player.state
        // diagnostics only — it does NOT drive `available`.
        @Suppress("UNUSED_PARAMETER")
        syncState: ClientSyncState = ClientSyncState.SYNCHRONIZED,
        // Spec rc2: `available: false` means the client is in use by an external
        // system and will not participate. Default true; only an explicit yield
        // (demo mode / external source) sets false. A buffer underrun keeps true.
        available: Boolean = true
    ): String {
        // The advertised output delay is clamped to 0-5000 (aiosendspin
        // validates the range by raising on parse).
        val delayMs = StaticDelay.clamp(outputDelayMs)
        return JSONObject().apply {
            put("type", "client/state")
            put("payload", JSONObject().apply {
                put("available", available)
                put("player", JSONObject().apply {
                    put("volume", volume)
                    put("muted", muted)
                    put("output_delay_ms", delayMs)
                    put("required_lead_time_ms", requiredLeadTimeMs)
                    put("min_buffer_ms", minBufferMs)
                    put("supported_commands", JSONArray().apply {
                        put("volume")
                        put("mute")
                        put("set_output_delay")
                    })
                })
                if (initial) {
                    put("artwork", ADVERTISED_ARTWORK_STATE.toJson())
                    put("visualizer", ADVERTISED_VISUALIZER_STATE.toJson())
                }
            })
        }.toString()
    }

    fun buildClientCommand(command: String, volume: Int? = null, mute: Boolean? = null): String {
        return JSONObject().apply {
            put("type", "client/command")
            put("payload", JSONObject().apply {
                put("controller", JSONObject().apply {
                    put("command", command)
                    if (volume != null) put("volume", volume)
                    if (mute != null) put("mute", mute)
                })
            })
        }.toString()
    }

    /**
     * Build a client/time message. The transmit stamp MUST be in the local
     * monotonic domain (System.nanoTime()/1000) so that TimeSyncManager's RTT
     * math compares like clocks — see TimeSyncManager for why.
     */
    fun buildClientTime(clientTransmittedUs: Long = System.nanoTime() / 1000L): String {
        return JSONObject().apply {
            put("type", "client/time")
            put("payload", JSONObject().apply {
                put("client_transmitted", clientTransmittedUs)
            })
        }.toString()
    }

    /**
     * Build a client/goodbye message. Sent on deliberate shutdown so the server
     * stops retrying / re-dialing a player that intentionally went away.
     */
    fun buildClientGoodbye(reason: String = "shutdown"): String {
        return JSONObject().apply {
            put("type", "client/goodbye")
            put("payload", JSONObject().apply {
                put("reason", reason)
            })
        }.toString()
    }

    private fun format(codec: String, sampleRate: Int, channels: Int, bitDepth: Int): JSONObject =
        JSONObject().apply {
            put("codec", codec)
            put("sample_rate", sampleRate)
            put("channels", channels)
            put("bit_depth", bitDepth)
        }

    fun parse(text: String): Message {
        return try {
            val json = JSONObject(text)
            val type = json.optString("type")
            val payload = json.optJSONObject("payload") ?: JSONObject()
            when (type) {
                "server/hello" -> {
                    val roles = mutableListOf<String>()
                    payload.optJSONArray("active_roles")?.let { arr ->
                        for (i in 0 until arr.length()) roles.add(arr.getString(i))
                    }
                    Message.ServerHello(
                        serverId = payload.optString("server_id", "unknown"),
                        activeRoles = roles
                    )
                }

                "stream/start" -> {
                    // stream/start nests per-role objects: `player`, `artwork`,
                    // `visualizer`. A start with only `visualizer` is ignored; an
                    // artwork-only start is handled so the artwork channel config
                    // and clears arrive even when no player stream starts.
                    val player = payload.optJSONObject("player")
                    val artwork = payload.optJSONObject("artwork")?.let { parseArtworkChannels(it) }
                    when {
                        player != null -> Message.StreamStart(
                            codec = player.optString("codec"),
                            sampleRate = player.optInt("sample_rate"),
                            channels = player.optInt("channels"),
                            bitDepth = player.optInt("bit_depth"),
                            codecHeader = if (player.has("codec_header")) player.getString("codec_header") else null,
                            artworkChannels = artwork,
                        )
                        artwork != null -> Message.ArtworkStreamStart(artwork)
                        else -> Message.Unknown
                    }
                }
                "stream/clear" -> Message.StreamClear
                "stream/end" -> {
                    // roles omitted = every active stream ends.
                    val arr = payload.optJSONArray("roles")
                    val roles = if (arr == null) null else List(arr.length()) { i -> arr.optString(i) }
                    Message.StreamEnd(roles)
                }

                "group/update" -> {
                    Message.GroupUpdate(
                        playbackState = payload.optString("playback_state", ""),
                        groupId = if (payload.has("group_id")) payload.getString("group_id") else null
                    )
                }

                "server/time" -> {
                    Message.ServerTime(
                        clientTransmitted = payload.optLong("client_transmitted"),
                        serverReceived = payload.optLong("server_received"),
                        serverTransmitted = payload.optLong("server_transmitted")
                    )
                }

                "server/command" -> {
                    // server/command nests the player command under "player".
                    val player = payload.optJSONObject("player")
                    if (player == null) {
                        Message.Unknown
                    } else {
                        Message.ServerCommand(
                            command = player.optString("command"),
                            volume = if (player.has("volume") && !player.isNull("volume")) player.getInt("volume") else null,
                            // Shared dual-shape mute parse (aiosendspin sends
                            // `mute`; docs say `muted`). Absent/JSON-null stays
                            // null here — this client treats "no flag" as
                            // "leave mute unchanged", NEVER default-true.
                            mute = ServerCommandParse.coerceMuteValue(
                                player.opt("mute") ?: player.opt("muted")
                            ),
                            // Decode the spec name (and tolerate legacy set_static_delay).
                            staticDelayMs = player.intPref("output_delay_ms", "static_delay_ms")
                        )
                    }
                }

                "server/state" -> {
                    // optJSONObject returns null for both absent and JSON null.
                    // Object-null must be CLEAR_ALL (not Unknown); absent keeps
                    // previous at the client (metadata=null on ServerState).
                    val md = when {
                        !payload.has("metadata") -> null
                        payload.isNull("metadata") -> MetadataInfo.CLEAR_ALL
                        else -> parseMetadataFields(payload.getJSONObject("metadata"))
                    }
                    val ctl = payload.optJSONObject("controller")?.let { c ->
                        val cmds = mutableListOf<String>()
                        c.optJSONArray("supported_commands")?.let { arr ->
                            for (i in 0 until arr.length()) cmds.add(arr.getString(i))
                        }
                        ControllerInfo(
                            supportedCommands = cmds,
                            volume = c.optInt("volume", 100),
                            muted = c.optBoolean("muted", false),
                            repeat = c.optString("repeat", "off"),
                            shuffle = c.optBoolean("shuffle", false)
                        )
                    }
                    if (md != null || ctl != null || payload.has("metadata")) {
                        Message.ServerState(metadata = md, controller = ctl)
                    } else {
                        Message.Unknown
                    }
                }

                else -> Message.Unknown
            }
        } catch (e: Exception) {
            SpinLog.w(TAG, "Failed to parse message: ${e.message}")
            Message.Unknown
        }
    }

    /** Positional artwork channels from a `stream/start` artwork object. */
    private fun parseArtworkChannels(obj: JSONObject): List<ArtworkChannelConfig> {
        val arr = obj.optJSONArray("channels") ?: return emptyList()
        return List(arr.length()) { i ->
            val ch = arr.optJSONObject(i)
            if (ch == null) {
                ArtworkChannelConfig(source = "none")
            } else {
                ArtworkChannelConfig(
                    source = if (ch.has("source") && !ch.isNull("source")) ch.optString("source") else "none",
                    format = if (ch.has("format") && !ch.isNull("format")) ch.optString("format") else null,
                    width = if (ch.has("width") && !ch.isNull("width")) ch.optInt("width") else null,
                    height = if (ch.has("height") && !ch.isNull("height")) ch.optInt("height") else null,
                )
            }
        }
    }

    private fun parseMetadataFields(m: JSONObject): MetadataInfo {
        val progress = m.optJSONObject("progress")
        return MetadataInfo(
            title = m.metaField("title"),
            artist = m.metaField("artist"),
            album = m.metaField("album"),
            artworkUrl = m.metaField("artwork_url"),
            trackProgressMs = progress?.optLong("track_progress") ?: 0,
            trackDurationMs = progress?.optLong("track_duration") ?: 0,
            playbackSpeed = progress?.optInt("playback_speed") ?: 0,
        )
    }

    /** Absent vs JSON-null vs value. Do not collapse null and missing. */
    private fun JSONObject.metaField(key: String): MetaField {
        if (!has(key)) return MetaField.Absent
        if (isNull(key)) return MetaField.Cleared
        return MetaField.Set(getString(key))
    }

    /**
     * Parse binary audio frame: byte0 = type (expect 4), bytes1-8 timestamp (big endian), rest audio data.
     */
    fun parseAudioBinary(data: ByteArray): AudioFrame? {
        if (data.isEmpty() || data[0] != 4.toByte()) return null
        if (data.size < 9) return null
        val ts = (1..8).fold(0L) { acc, idx ->
            (acc shl 8) or (data[idx].toLong() and 0xFF)
        }
        return AudioFrame(timestampUs = ts, data = data.copyOfRange(9, data.size))
    }

    /** Read the big-endian int64 timestamp from a `>Bq...` binary header. */
    private fun readTimestampBE(data: ByteArray): Long =
        (1..8).fold(0L) { acc, idx -> (acc shl 8) or (data[idx].toLong() and 0xFF) }

    private fun readU16BE(data: ByteArray, at: Int): Int =
        ((data[at].toInt() and 0xFF) shl 8) or (data[at + 1].toInt() and 0xFF)

    /**
     * Binary message type classifier. Header is `>Bq`: type byte + big-endian
     * int64 timestamp. Roles: 4 = audio, 8-11 = artwork channels 0-3,
     * 16-21 = visualizer features.
     */
    fun binaryType(data: ByteArray): Int =
        if (data.isEmpty()) -1 else (data[0].toInt() and 0xFF)

    fun isArtworkBinary(data: ByteArray): Boolean = binaryType(data) in 8..11
    fun isVisualizerBinary(data: ByteArray): Boolean = binaryType(data) in 16..21

    /** Largest artwork wire message: one Noise transport message (no fragmentation). */
    const val ARTWORK_MAX_MESSAGE_SIZE = 65519
    /** announce = type(1) + flags(1) + timestamp(8) + total_size(4). */
    const val ARTWORK_ANNOUNCE_SIZE = 14
    const val ARTWORK_FLAG_CANCEL = 0x01
    const val ARTWORK_FLAG_ANNOUNCE = 0x02
    private const val ARTWORK_RESERVED_FLAGS = 0xFC
    const val ARTWORK_TYPE_MIN = 8
    const val ARTWORK_TYPE_MAX = 11

    private fun readInt64BE(data: ByteArray, offset: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (data[offset + i].toLong() and 0xFF)
        return v
    }

    private fun readU32BE(data: ByteArray, offset: Int): Long {
        var v = 0L
        for (i in 0 until 4) v = (v shl 8) or (data[offset + i].toLong() and 0xFF)
        return v
    }

    /**
     * Strictly parse one artwork wire message (types 8-11 = channels 0-3).
     *
     * Format (spec 1.0.0-rc2 roles/artwork/v1.md "Server → Client: Artwork (binary)"):
     *  - Announce: `type | flags=0x02 | timestamp_us:int64 BE | total_size:uint32 BE`, exactly 14 bytes
     *  - Part:     `type | flags=0 | data...`, 2-byte prefix
     *  - Cancel:   `type | flags=0x01`, exactly 2 bytes
     *
     * Throws [ArtworkProtocolException] on any malformed message (spec: the
     * client MUST close the connection): shorter than 2 bytes, longer than
     * [ARTWORK_MAX_MESSAGE_SIZE], reserved flag bits or both flags set,
     * announce length != 14, cancel length != 2.
     */
    fun parseArtworkMessage(data: ByteArray): ArtworkMessage {
        if (data.size < 2) {
            throw ArtworkProtocolException("artwork message shorter than 2 bytes (${data.size})")
        }
        if (data.size > ARTWORK_MAX_MESSAGE_SIZE) {
            throw ArtworkProtocolException(
                "artwork message ${data.size} bytes exceeds $ARTWORK_MAX_MESSAGE_SIZE"
            )
        }
        val type = data[0].toInt() and 0xFF
        if (type !in ARTWORK_TYPE_MIN..ARTWORK_TYPE_MAX) {
            throw ArtworkProtocolException("not an artwork message type: $type")
        }
        val channel = type - ARTWORK_TYPE_MIN
        val flags = data[1].toInt() and 0xFF
        if (flags and ARTWORK_RESERVED_FLAGS != 0) {
            throw ArtworkProtocolException("artwork flags 0x%02x set reserved bits".format(flags))
        }
        val announce = flags and ARTWORK_FLAG_ANNOUNCE != 0
        val cancel = flags and ARTWORK_FLAG_CANCEL != 0
        if (announce && cancel) {
            throw ArtworkProtocolException("artwork message sets both announce and cancel flags")
        }
        return when {
            announce -> {
                if (data.size != ARTWORK_ANNOUNCE_SIZE) {
                    throw ArtworkProtocolException(
                        "artwork announce must be $ARTWORK_ANNOUNCE_SIZE bytes (${data.size})"
                    )
                }
                ArtworkMessage.Announce(
                    channel = channel,
                    timestampUs = readInt64BE(data, 2),
                    totalSize = readU32BE(data, 10),
                )
            }
            cancel -> {
                if (data.size != 2) {
                    throw ArtworkProtocolException("artwork cancel must be 2 bytes (${data.size})")
                }
                ArtworkMessage.Cancel(channel)
            }
            else -> ArtworkMessage.Part(
                channel = channel,
                data = data.copyOfRange(2, data.size),
            )
        }
    }

    /**
     * Parse an inbound visualizer feature frame (types 16-21). Returns null when
     * the payload length is wrong for the type (defensive — a malformed frame
     * must never corrupt the uniforms). [spectrumBins] is the negotiated
     * n_disp_bins, required to size a type-19 spectrum frame.
     */
    fun parseVisualizerBinary(data: ByteArray, spectrumBins: Int = negotiatedSpectrumBins): VisualizerFrame? {
        val type = binaryType(data)
        if (type !in 16..21) return null
        if (data.size < 9) return null
        val ts = readTimestampBE(data)
        val body = data.copyOfRange(9, data.size)
        return when (type) {
            16 -> { // loudness (u16)
                if (body.size != 2) return null
                VisualizerFrame(timestampUs = ts, loudness = readU16BE(body, 0))
            }
            17 -> { // beat — single flags byte, bit0 = downbeat
                if (body.size != 1) return null
                VisualizerFrame(timestampUs = ts, isDownbeat = (body[0].toInt() and 0x01) != 0)
            }
            18 -> { // f_peak — freq u16 + amp u16
                if (body.size != 4) return null
                VisualizerFrame(timestampUs = ts, fPeakFreq = readU16BE(body, 0), fPeakAmp = readU16BE(body, 2))
            }
            19 -> { // spectrum — n_disp_bins × u16
                if (spectrumBins <= 0 || body.size != spectrumBins * 2) return null
                val bins = IntArray(spectrumBins) { i -> readU16BE(body, i * 2) }
                VisualizerFrame(timestampUs = ts, spectrum = bins)
            }
            20 -> { // peak — onset strength u8
                if (body.size != 1) return null
                VisualizerFrame(timestampUs = ts, peakStrength = body[0].toInt() and 0xFF)
            }
            21 -> { // pitch — MIDI Q8.8 u16 + confidence u8
                if (body.size != 3) return null
                VisualizerFrame(
                    timestampUs = ts,
                    pitchMidiQ88 = readU16BE(body, 0),
                    pitchConfidence = body[2].toInt() and 0xFF
                )
            }
            else -> null
        }
    }
}
