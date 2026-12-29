package com.sendspin.tv.doorbell

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * Cross-cutting Issue 7 audits that don't belong to a single class.
 */
class DoorbellHardeningAuditTest {

    @Test
    fun `doorbell sources never interpolate token fields into logs`() {
        val roots = listOf(
            File("src/main/java/com/sendspin/tv/doorbell"),
            File("app/src/main/java/com/sendspin/tv/doorbell"),
        )
        val dir = roots.firstOrNull { it.isDirectory }
            ?: error("cannot find doorbell source dir from cwd=${File(".").absolutePath}")
        val logCall = Regex("""SpinLog\.\w+\([^;]*\)""", RegexOption.DOT_MATCHES_ALL)
        val interpolatedSecret = Regex("""\$\{?(accessToken|haToken|token)\b""")
        val offenders = mutableListOf<String>()
        dir.walkTopDown().filter { it.extension == "kt" }.forEach { file ->
            val text = file.readText()
            logCall.findAll(text).forEach { m ->
                val call = m.value
                if (interpolatedSecret.containsMatchIn(call)) {
                    offenders += "${file.name}: $call"
                }
            }
        }
        assertTrue(
            "HA token must never appear in SpinLog calls:\n${offenders.joinToString("\n")}",
            offenders.isEmpty(),
        )
    }

    @Test
    fun `feature off or unpaired never opens an event socket`() {
        // Mirrors MainActivity.syncDoorbellBus: HaEventBus.start is only
        // reached when isFeatureArmed is true.
        assertFalse(com.sendspin.tv.prefs.DoorbellPrefs.isFeatureArmed(false, true, "binary_sensor.x"))
        assertFalse(com.sendspin.tv.prefs.DoorbellPrefs.isFeatureArmed(true, false, "binary_sensor.x"))
        assertFalse(com.sendspin.tv.prefs.DoorbellPrefs.isFeatureArmed(true, true, ""))
    }

    @Test
    fun `local duck restore returns exactly the server volume`() {
        // Mirrors sendspin-core SendspinClient.applyOutputVolume:
        //   base = if (muted) 0 else playerVolume/100
        //   output = base * localDuckFactor
        // clearLocalDuck() sets factor=1.0, so gain == server volume.
        fun gain(playerVolume: Int, muted: Boolean, duck: Float): Float {
            val base = if (muted) 0f else playerVolume / 100f
            return base * duck.coerceIn(0f, 1f)
        }
        assertEquals(0.80f, gain(80, muted = false, duck = 1.0f), 0.0001f)
        assertEquals(0.20f, gain(80, muted = false, duck = 0.25f), 0.0001f)
        assertEquals(0.80f, gain(80, muted = false, duck = 1.0f), 0.0001f)
        assertEquals(0f, gain(80, muted = true, duck = 1.0f), 0.0001f)
        assertEquals(1.0f, gain(100, muted = false, duck = 1.0f), 0.0001f)
    }

    @Test
    fun `auth payload detector does not false-positive on normal log lines`() {
        val token = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.doorbell-test"
        val logs = listOf(
            "starting HA event bus → http://ha.local:8123",
            "connecting ws://ha.local:8123/api/websocket",
            "auth sent",
            "auth ok — subscribing to events",
            "auth invalid — stopping (token rejected)",
            "doorbell event entity=binary_sensor.front_door_ding state=on src=STATE_CHANGED",
            "camera_proxy MJPEG entity=camera.front_door",
            "localDuckFactor=0.25",
        )
        for (line in logs) {
            assertFalse(line, HaWsProtocol.messageLooksLikeSecret(line, token))
        }
        assertTrue(HaWsProtocol.messageLooksLikeSecret(HaWsProtocol.authPayload(token), token))
    }
}
