package com.sendspin.tv.vibes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VibeLibraryTest {

    private val fixture = """
      {
        "version": 1,
        "generated_at": 1713500000,
        "vibes": [
          {
            "id": "chill",
            "display_name": "Chill",
            "description": "Slow, gentle motion, soft palette",
            "count": 2,
            "presets": [
              {
                "id": "ambient/SpinViz - Desert Sunset",
                "category": "ambient",
                "thumbnail": "thumbs/ambient/SpinViz_Desert_Sunset.webp",
                "tags": ["orb", "warm", "smooth"],
                "energy": 2, "calmness": 4,
                "palette": ["#ffaa00", "#ff5500", "#110500"],
                "description": "A pulsating, glowing orb transitions from golden to deep red.",
                "role": "primary"
              },
              {
                "id": "ambient/SpinViz - Glacier",
                "category": "ambient",
                "thumbnail": "thumbs/ambient/SpinViz_Glacier.webp",
                "tags": ["drift", "cool"],
                "energy": 2, "calmness": 5,
                "palette": ["#cfe6ff", "#607f9e"],
                "description": "Soft, glowing orbs drift slowly across a dark background.",
                "role": "secondary"
              }
            ]
          },
          {
            "id": "neon",
            "display_name": "Neon",
            "description": "Vivid, sharp contrast",
            "count": 1,
            "presets": [
              {
                "id": "particles/Strobe Fire",
                "category": "particles",
                "thumbnail": "thumbs/particles/Strobe_Fire.webp",
                "tags": ["flash", "vivid"],
                "energy": 5, "calmness": 1,
                "palette": ["#ff00ff", "#00ffff"],
                "description": "High-contrast strobing.",
                "role": "primary"
              }
            ]
          }
        ]
      }
    """.trimIndent()

    @Test fun `parses the expected vibes and presets`() {
        val lib = VibeLibrary.parse(fixture)!!
        assertEquals(1, lib.version)
        assertEquals(2, lib.vibes.size)

        val chill = lib.vibe("chill")!!
        assertEquals("Chill", chill.displayName)
        assertEquals(2, chill.presets.size)
        assertEquals(1, chill.primaryPresets.size)  // Glacier is secondary

        val neon = lib.vibe("neon")!!
        assertEquals(1, neon.presets.size)
    }

    @Test fun `all primary presets indexed by id`() {
        val lib = VibeLibrary.parse(fixture)!!
        val desertSunset = lib.byId["ambient/SpinViz - Desert Sunset"]
        assertNotNull("primary preset must be indexed", desertSunset)
        assertEquals("ambient", desertSunset!!.category)
        assertEquals(VibeLibrary.Role.Primary, desertSunset.role)
        assertTrue(desertSunset.tags.contains("warm"))
        assertTrue(desertSunset.palette.contains("#ffaa00"))
    }

    @Test fun `secondary preset not in flat allPresets index`() {
        val lib = VibeLibrary.parse(fixture)!!
        // Glacier is ONLY listed as secondary in Chill — no primary entry
        // anywhere. It should not appear in the flat index.
        assertNull("secondary-only preset must be absent from byId",
            lib.byId["ambient/SpinViz - Glacier"])
    }

    @Test fun `energy and calmness clamp out of range values`() {
        val weird = """
          {"version":1,"vibes":[{"id":"chill","display_name":"Chill","description":"",
           "presets":[{"id":"x/y","category":"x","energy":99,"calmness":-5,"role":"primary"}]}]}
        """.trimIndent()
        val lib = VibeLibrary.parse(weird)!!
        val p = lib.byId["x/y"]!!
        assertEquals(5, p.energy)
        assertEquals(1, p.calmness)
    }

    @Test fun `malformed json returns null safely`() {
        assertNull(VibeLibrary.parse(""))
        assertNull(VibeLibrary.parse("not json at all"))
        assertNull(VibeLibrary.parse("{\"version\":1,"))  // truncated
    }

    @Test fun `missing display_name falls back to capitalized id`() {
        val noName = """
          {"version":1,"vibes":[{"id":"cosmic","description":"","presets":[]}]}
        """.trimIndent()
        val lib = VibeLibrary.parse(noName)!!
        assertEquals("Cosmic", lib.vibe("cosmic")!!.displayName)
    }
}
