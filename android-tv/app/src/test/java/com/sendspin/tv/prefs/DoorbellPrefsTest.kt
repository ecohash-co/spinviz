package com.sendspin.tv.prefs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure enum / parse tests for [DoorbellPrefs] (no Android SharedPreferences).
 */
class DoorbellPrefsTest {

    @Test
    fun `duration defaults to medium 15s`() {
        assertEquals(DoorbellPrefs.Duration.MEDIUM, DoorbellPrefs.Duration.fromKey(null))
        assertEquals(DoorbellPrefs.Duration.MEDIUM, DoorbellPrefs.Duration.fromKey("nope"))
        assertEquals(15, DoorbellPrefs.Duration.MEDIUM.seconds)
        assertEquals(15_000L, DoorbellPrefs.Duration.MEDIUM.millis)
    }

    @Test
    fun `duration options cover 10 15 30`() {
        assertEquals(10, DoorbellPrefs.Duration.SHORT.seconds)
        assertEquals(15, DoorbellPrefs.Duration.MEDIUM.seconds)
        assertEquals(30, DoorbellPrefs.Duration.LONG.seconds)
    }

    @Test
    fun `duck levels are local fractions under 1`() {
        for (d in DoorbellPrefs.DuckLevel.entries) {
            assertTrue(d.factor > 0f)
            assertTrue(d.factor < 1f)
        }
        assertEquals(0.25f, DoorbellPrefs.DuckLevel.MEDIUM.factor, 0.001f)
        assertEquals(DoorbellPrefs.DuckLevel.MEDIUM, DoorbellPrefs.DuckLevel.fromKey(null))
        assertEquals(DoorbellPrefs.DuckLevel.HEAVY, DoorbellPrefs.DuckLevel.fromKey("heavy"))
    }

    @Test
    fun `entity parse splits commas newlines and lowercases`() {
        val set = DoorbellPrefs.parseWatchedEntities(
            "binary_sensor.Front_Door_Ding, camera.x\nbinary_sensor.side_door",
        )
        assertEquals(
            setOf(
                "binary_sensor.front_door_ding",
                "camera.x",
                "binary_sensor.side_door",
            ),
            set,
        )
    }

    @Test
    fun `entity parse drops whitespace and empty tokens`() {
        assertEquals(emptySet<String>(), DoorbellPrefs.parseWatchedEntities("  ,  \n ; \t"))
        assertEquals(emptySet<String>(), DoorbellPrefs.parseWatchedEntities(""))
        assertEquals(
            setOf("binary_sensor.x"),
            DoorbellPrefs.parseWatchedEntities("  binary_sensor.X  ;  "),
        )
    }

    @Test
    fun `entity parse accepts semicolon lists`() {
        assertEquals(
            setOf("binary_sensor.a", "binary_sensor.b"),
            DoorbellPrefs.parseWatchedEntities("binary_sensor.A;binary_sensor.B"),
        )
    }

    @Test
    fun `feature armed requires enable ha and entities`() {
        assertFalse(DoorbellPrefs.isFeatureArmed(enabled = false, haReady = true, entitiesRaw = "binary_sensor.x"))
        assertFalse(DoorbellPrefs.isFeatureArmed(enabled = true, haReady = false, entitiesRaw = "binary_sensor.x"))
        assertFalse(DoorbellPrefs.isFeatureArmed(enabled = true, haReady = true, entitiesRaw = "  ,  "))
        assertFalse(DoorbellPrefs.isFeatureArmed(enabled = true, haReady = true, entitiesRaw = ""))
        assertTrue(DoorbellPrefs.isFeatureArmed(enabled = true, haReady = true, entitiesRaw = "binary_sensor.x"))
    }
}
