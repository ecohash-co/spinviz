package co.ecohash.sendspin.protocol

/**
 * Invariant I-3: the client/hello support objects and client/state role
 * objects must carry the exact wire shape aiosendspin (12.0.0 / 14.0.0)
 * enforces.
 *
 * aiosendspin rejects (or flags as non-compliant) a client that:
 *  - sends `artwork@v1_support` in client/hello — artwork channels now live in
 *    the `client/state` `artwork` object (`{channels:[{source,format?,width,height?}]}`);
 *  - sends pre-rename artwork dimension keys `media_width`/`media_height`
 *    (superseded by `width`/`height`);
 *  - sends `supported_commands` inside `player@v1_support` — player commands
 *    live in `client/state.player.supported_commands`;
 *  - sends stream config (`rate_max`/`types`/`spectrum`) inside
 *    `visualizer@v1_support` — the hello support object is only
 *    `{buffer_capacity}` and the stream config lives in `client/state.visualizer`.
 *
 * JSON-agnostic by design: the shared core exposes only pure data plus
 * [toJsonMap] (an insertion-ordered Map mirroring the wire key order); each
 * consumer serializes with its own JSON stack.
 */
data class VisualizerSupport(
    val bufferCapacity: Int
) {
    init {
        require(bufferCapacity > 0) { "buffer_capacity must be > 0" }
    }

    /** client/hello `visualizer@v1_support`: ONLY `buffer_capacity`. */
    fun toJsonMap(): Map<String, Any> = buildMap {
        put("buffer_capacity", bufferCapacity)
    }
}

/**
 * client/state `visualizer` object: the stream configuration the client
 * requests. `rate_max` caps periodic types; `spectrum` is required when
 * `types` includes "spectrum".
 */
data class VisualizerState(
    val types: List<String>,
    val rateMax: Int,
    val spectrum: SpectrumConfig?
) {
    init {
        require(types.isNotEmpty()) { "visualizer state types must not be empty" }
        require(types.all { it in HelloSupport.VALID_VISUALIZER_TYPES }) {
            "visualizer types must be a subset of ${HelloSupport.VALID_VISUALIZER_TYPES}, got $types"
        }
        require(rateMax > 0) { "rate_max must be > 0" }
        require("spectrum" !in types || spectrum != null) {
            "spectrum config required when 'spectrum' is in types"
        }
    }

    fun toJsonMap(): Map<String, Any> = buildMap {
        put("types", types)
        put("rate_max", rateMax)
        spectrum?.let { put("spectrum", it.toJsonMap()) }
    }
}

/** Spectrum binning config, required when "spectrum" ∈ visualizer types. */
data class SpectrumConfig(
    val nDispBins: Int,
    val scale: String, // "lin" | "log" | "mel"
    val fMin: Int,
    val fMax: Int
) {
    init {
        require(nDispBins > 0) { "n_disp_bins must be > 0" }
        require(scale in HelloSupport.VALID_SPECTRUM_SCALES) {
            "scale must be one of ${HelloSupport.VALID_SPECTRUM_SCALES}"
        }
        require(fMin >= 0) { "f_min must be >= 0" }
        require(fMax > fMin) { "f_max must be > f_min" }
    }

    fun toJsonMap(): Map<String, Any> = buildMap {
        put("n_disp_bins", nDispBins)
        put("scale", scale)
        put("f_min", fMin)
        put("f_max", fMax)
    }
}

/**
 * client/state `artwork` object (1-4 channels required). Note: clients must
 * NOT send an `artwork@v1_support` object in client/hello anymore — this is
 * the shape of the client/state artwork object only.
 */
data class ArtworkSupport(val channels: List<ArtworkChannel>) {
    init {
        require(channels.size in 1..4) { "artwork state must have 1-4 channels, got ${channels.size}" }
    }

    fun toJsonMap(): Map<String, Any> = buildMap {
        put("channels", channels.map { it.toJsonMap() })
    }
}

/**
 * One client/state artwork channel. For `source == "none"` the channel is
 * disabled and format/width/height may be omitted; otherwise all three are
 * required and dimensions must be positive.
 */
data class ArtworkChannel(
    val source: String,  // "album" | "artist" | "none"
    val format: String? = null,  // "jpeg" | "png"
    val width: Int? = null,
    val height: Int? = null
) {
    init {
        require(source in HelloSupport.VALID_ARTWORK_SOURCES) {
            "artwork source must be one of ${HelloSupport.VALID_ARTWORK_SOURCES}, got $source"
        }
        if (source != "none") {
            require(format != null && format in HelloSupport.VALID_ARTWORK_FORMATS) {
                "format must be one of ${HelloSupport.VALID_ARTWORK_FORMATS} for source $source"
            }
            require(width != null && width > 0) { "width must be > 0 for source $source" }
            require(height != null && height > 0) { "height must be > 0 for source $source" }
        } else {
            require(format == null && width == null && height == null) {
                "source 'none' channels must not carry format/width/height"
            }
        }
    }

    fun toJsonMap(): Map<String, Any> = buildMap {
        put("source", source)
        format?.let { put("format", it) }
        width?.let { put("width", it) }
        height?.let { put("height", it) }
    }
}

object HelloSupport {

    /**
     * Valid negotiable visualizer feature types + spectrum scales (the subset
     * the server intersects against). `pitch` is spec-reserved/deprecated and
     * deliberately not offered.
     */
    val VALID_VISUALIZER_TYPES: Set<String> =
        setOf("loudness", "f_peak", "spectrum", "beat", "peak")
    val VALID_SPECTRUM_SCALES: Set<String> = setOf("lin", "log", "mel")
    val VALID_ARTWORK_SOURCES: Set<String> = setOf("album", "artist", "none")
    val VALID_ARTWORK_FORMATS: Set<String> = setOf("jpeg", "png")

    /**
     * The validated visualizer@v1_support sent in client/hello. Only
     * `buffer_capacity`; the stream configuration is
     * [ADVERTISED_VISUALIZER_STATE] in client/state.
     */
    val ADVERTISED_VISUALIZER_SUPPORT = VisualizerSupport(
        bufferCapacity = 1_000_000
    )

    /**
     * The visualizer stream configuration sent in client/state.visualizer.
     * 30 fps, NOT 60 (Wave 5): 5 types x 60 Hz overflowed aiosendspin's
     * 4096-slot paced visualizer queue at a 13-14 s audio lead.
     */
    val ADVERTISED_VISUALIZER_STATE = VisualizerState(
        types = listOf("loudness", "spectrum", "beat", "peak", "f_peak"),
        rateMax = 30,
        spectrum = SpectrumConfig(nDispBins = 48, scale = "log", fMin = 40, fMax = 16_000)
    )

    /** The client/state artwork object (album JPEG, 600x600). */
    val ADVERTISED_ARTWORK_STATE = ArtworkSupport(
        channels = listOf(ArtworkChannel(source = "album", format = "jpeg", width = 600, height = 600))
    )

    /**
     * client/hello `supported_pair_methods`: an object keyed by method name
     * (NOT a list). `pairing_psk` with `locations: ["operator"]` matches the
     * reference SendspinKit client and is required on encrypted connections.
     */
    val ADVERTISED_SUPPORTED_PAIR_METHODS: Map<String, Any> = buildMap {
        put("pairing_psk", mapOf("locations" to listOf("operator")))
    }
}
