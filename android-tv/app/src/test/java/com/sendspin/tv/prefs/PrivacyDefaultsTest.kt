package com.sendspin.tv.prefs

import com.sendspin.tv.display.PhotoLibraryCopy
import com.sendspin.tv.display.RustFrameClient
import com.sendspin.tv.logging.LogConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Play-release privacy defaults: no homelab hosts baked into the binary, and
 * family-facing photo copy never names the internal photo-server implementation.
 */
class PrivacyDefaultsTest {

    @Test
    fun `HA default base URL is empty`() {
        assertEquals("", HaPrefs.DEFAULT_BASE_URL)
    }

    @Test
    fun `Loki default URL is empty`() {
        assertEquals("", LogConfig.DEFAULT_LOKI_URL)
    }

    @Test
    fun `photo server default base URL is empty`() {
        assertEquals("", RustFrameClient.DEFAULT_BASE_URL)
        assertEquals("", RustFrameClient.normalizeBase(""))
        assertEquals("", RustFrameClient.normalizeBase("   "))
    }

    @Test
    fun `photo family copy points at Settings Advanced and never says rustFrame`() {
        assertTrue(PhotoLibraryCopy.NOT_CONFIGURED.contains("Settings → Advanced"))
        assertTrue(PhotoLibraryCopy.NOT_CONFIGURED.contains("photo server"))
        assertEquals("Couldn’t reach the photo server.", PhotoLibraryCopy.UNREACHABLE)
        assertFalse(PhotoLibraryCopy.NOT_CONFIGURED.contains("rustFrame", ignoreCase = true))
        assertFalse(PhotoLibraryCopy.UNREACHABLE.contains("rustFrame", ignoreCase = true))
    }

    @Test
    fun `app main sources ship no hardcoded homelab hosts or IPs`() {
        val roots = listOf(
            File("src/main"),
            File("app/src/main"),
        )
        val root = roots.firstOrNull { it.isDirectory }
            ?: error("cannot find app src/main from cwd=${File(".").absolutePath}")
        val needles = listOf("192.168.1.50", "192.168.1.10", "spinviz-homelab")
        val offenders = mutableListOf<String>()
        root.walkTopDown()
            .filter { it.isFile }
            .forEach { file ->
                val text = file.readText()
                for (needle in needles) {
                    if (text.contains(needle)) {
                        offenders += "${file.relativeTo(root)}: $needle"
                    }
                }
            }
        assertTrue(
            "homelab hosts must not appear in app main sources:\n${offenders.joinToString("\n")}",
            offenders.isEmpty(),
        )
    }
}
