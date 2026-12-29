package co.ecohash.sendspin.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invariant I-3 — the client/hello support objects and client/state role
 * objects must be unconstructable in any shape aiosendspin 12/14 flags.
 */
class HelloSupportTest {

    // ---- construction-time guards ----

    @Test
    fun visualizerSupport_rejectsNonPositiveBufferCapacity() {
        assertTrue(runCatching { VisualizerSupport(bufferCapacity = 0) }.isFailure)
    }

    @Test
    fun visualizerState_rejectsEmptyTypes() {
        val r = runCatching {
            VisualizerState(types = emptyList(), rateMax = 30, spectrum = null)
        }
        assertTrue("empty types must be unconstructable", r.isFailure)
    }

    @Test
    fun visualizerState_rejectsSpectrumTypeWithoutSpectrumConfig() {
        val r = runCatching {
            VisualizerState(types = listOf("spectrum"), rateMax = 30, spectrum = null)
        }
        assertTrue("spectrum type without spectrum config must be unconstructable", r.isFailure)
    }

    @Test
    fun visualizerState_rejectsNonPositiveRateMax() {
        assertTrue(runCatching {
            VisualizerState(types = listOf("beat"), rateMax = 0, spectrum = null)
        }.isFailure)
    }

    @Test
    fun visualizerState_rejectsUnknownTypes() {
        assertTrue(runCatching {
            VisualizerState(types = listOf("vibes"), rateMax = 30, spectrum = null)
        }.isFailure)
    }

    @Test
    fun spectrumConfig_rejectsInvalidShape() {
        assertTrue(runCatching { SpectrumConfig(0, "log", 40, 16_000) }.isFailure)     // bins
        assertTrue(runCatching { SpectrumConfig(48, "cubic", 40, 16_000) }.isFailure)  // scale
        assertTrue(runCatching { SpectrumConfig(48, "log", -1, 16_000) }.isFailure)    // f_min
        assertTrue(runCatching { SpectrumConfig(48, "log", 16_000, 40) }.isFailure)    // f_max <= f_min
    }

    @Test
    fun artworkSupport_rejectsZeroOrOverFourChannels() {
        assertTrue(runCatching { ArtworkSupport(emptyList()) }.isFailure)
        val five = (1..5).map { ArtworkChannel("album", "jpeg", 1, 1) }
        assertTrue(runCatching { ArtworkSupport(five) }.isFailure)
    }

    @Test
    fun artworkChannel_rejectsBadShape() {
        assertTrue(runCatching { ArtworkChannel("album", "bmp", 600, 600) }.isFailure)
        assertTrue(runCatching { ArtworkChannel("album", "jpeg", 0, 600) }.isFailure)
        assertTrue(runCatching { ArtworkChannel("none", "jpeg", 600, 600) }.isFailure)
        // A disabled channel needs no format/dimensions.
        assertTrue(runCatching { ArtworkChannel("none") }.isSuccess)
    }

    // ---- canonical advertised objects (cross-platform parity) ----

    @Test
    fun advertisedVisualizerSupport_onlyBufferCapacity() {
        val v = HelloSupport.ADVERTISED_VISUALIZER_SUPPORT
        assertEquals(1_000_000, v.bufferCapacity)
    }

    @Test
    fun advertisedVisualizerState_exactShape() {
        val v = HelloSupport.ADVERTISED_VISUALIZER_STATE
        // 30, not 60 — Wave 5: 5 types × 60 Hz overflowed aiosendspin's
        // 4096-slot paced visualizer queue at a 13-14 s audio lead (~90 s kick).
        assertEquals(30, v.rateMax)
        assertEquals(listOf("loudness", "spectrum", "beat", "peak", "f_peak"), v.types)
        assertEquals(SpectrumConfig(48, "log", 40, 16_000), v.spectrum)
    }

    @Test
    fun advertisedArtworkState_exactShape() {
        val ch = HelloSupport.ADVERTISED_ARTWORK_STATE.channels.single()
        assertEquals("album", ch.source)
        assertEquals("jpeg", ch.format)
        assertEquals(600, ch.width)
        assertEquals(600, ch.height)
    }

    @Test
    fun advertisedPairMethods_isObjectKeyedByMethodName() {
        val methods = HelloSupport.ADVERTISED_SUPPORTED_PAIR_METHODS
        assertEquals(listOf("pairing_psk"), methods.keys.toList())
        @Suppress("UNCHECKED_CAST")
        val psk = methods["pairing_psk"] as Map<String, Any>
        assertEquals(listOf("operator"), psk["locations"])
    }

    // ---- wire-shaped maps (keys + insertion order) ----

    @Test
    fun visualizerSupportToJsonMap_onlyBufferCapacity() {
        val map = HelloSupport.ADVERTISED_VISUALIZER_SUPPORT.toJsonMap()
        assertEquals(listOf("buffer_capacity"), map.keys.toList())
        assertEquals(1_000_000, map["buffer_capacity"])
    }

    @Test
    fun visualizerStateToJsonMap_wireKeysAndOrder() {
        val map = HelloSupport.ADVERTISED_VISUALIZER_STATE.toJsonMap()
        assertEquals(listOf("types", "rate_max", "spectrum"), map.keys.toList())
        assertEquals(30, map["rate_max"])
        @Suppress("UNCHECKED_CAST")
        val spectrum = map["spectrum"] as Map<String, Any>
        assertEquals(listOf("n_disp_bins", "scale", "f_min", "f_max"), spectrum.keys.toList())
        assertEquals(48, spectrum["n_disp_bins"])
    }

    @Test
    fun visualizerStateToJsonMap_omitsSpectrumWhenAbsent() {
        val map = VisualizerState(listOf("beat"), 30, null).toJsonMap()
        assertEquals(listOf("types", "rate_max"), map.keys.toList())
    }

    @Test
    fun artworkToJsonMap_wireKeysAndOrder() {
        val map = ArtworkSupport(listOf(ArtworkChannel("album", "jpeg", 600, 600))).toJsonMap()
        assertEquals(listOf("channels"), map.keys.toList())
        @Suppress("UNCHECKED_CAST")
        val ch0 = (map["channels"] as List<Map<String, Any>>)[0]
        assertEquals(listOf("source", "format", "width", "height"), ch0.keys.toList())
        assertEquals("album", ch0["source"])
        assertEquals(600, ch0["width"])
        assertEquals(600, ch0["height"])
    }

    @Test
    fun artworkEmptyChannelToJsonMap_omitsFormatAndDimensions() {
        val map = ArtworkSupport(listOf(ArtworkChannel("none"))).toJsonMap()
        @Suppress("UNCHECKED_CAST")
        val ch0 = (map["channels"] as List<Map<String, Any>>)[0]
        assertEquals(listOf("source"), ch0.keys.toList())
    }
}
