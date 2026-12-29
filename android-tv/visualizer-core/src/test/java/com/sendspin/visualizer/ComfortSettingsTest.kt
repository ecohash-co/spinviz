package com.sendspin.visualizer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ComfortSettingsTest {

    @Test fun `both off is exact identity`() {
        val c = ComfortSettings(reduceFlashes = false, reduceMotion = false)
        assertEquals(1f, c.beatAmplitudeScale, 0f)
        assertEquals(200L, c.beatCooldownMs)
        assertEquals(1f, c.bloomScale, 0f)
        assertEquals(1f, c.feedbackScale, 0f)
        assertEquals(1f, c.beatDecayScale, 0f)
        assertEquals(1f, c.fluidSpeedScale, 0f)
        assertEquals(1f, c.fluidIntensityScale, 0f)
        assertFalse(c.projectmCalm)
        assertEquals(
            0.35f to 0.6f,
            c.projectMIntensity(0.35f, 0.6f, 0.35f, 0.6f),
        )
        assertEquals(
            1.0f to 1.0f,
            c.projectMIntensity(1.0f, 1.0f, 0.35f, 0.6f),
        )
    }

    @Test fun `reduce flashes only caps beat and bloom and rate`() {
        val c = ComfortSettings(reduceFlashes = true, reduceMotion = false)
        assertEquals(0.6f, c.beatAmplitudeScale, 0f)
        assertEquals(400L, c.beatCooldownMs)
        assertEquals(0.6f, c.bloomScale, 0f)
        assertEquals(1f, c.feedbackScale, 0f)
        assertEquals(1f, c.beatDecayScale, 0f)
        assertEquals(1f, c.fluidSpeedScale, 0f)
        assertEquals(1f, c.fluidIntensityScale, 0f)
        assertFalse(c.projectmCalm)
    }

    @Test fun `reduce motion only calms beat tail, post, fluid and projectM`() {
        val c = ComfortSettings(reduceFlashes = false, reduceMotion = true)
        assertEquals(0.6f, c.beatAmplitudeScale, 0f)
        assertEquals(200L, c.beatCooldownMs)
        assertEquals(0.6f, c.bloomScale, 0f)
        assertEquals(0.5f, c.feedbackScale, 0f)
        assertEquals(1.5f, c.beatDecayScale, 0f)
        assertEquals(0.6f, c.fluidSpeedScale, 0f)
        assertEquals(0.7f, c.fluidIntensityScale, 0f)
        assertTrue(c.projectmCalm)
        assertEquals(0.35f to 0.6f, c.projectMIntensity(1.0f, 1.0f, 0.35f, 0.6f))
    }

    @Test fun `both on combine defensively to the stronger values`() {
        val c = ComfortSettings(reduceFlashes = true, reduceMotion = true)
        assertEquals(0.6f, c.beatAmplitudeScale, 0f)
        assertEquals(400L, c.beatCooldownMs)
        assertEquals(0.6f, c.bloomScale, 0f)
        assertEquals(0.5f, c.feedbackScale, 0f)
        assertEquals(1.5f, c.beatDecayScale, 0f)
        assertEquals(0.6f, c.fluidSpeedScale, 0f)
        assertEquals(0.7f, c.fluidIntensityScale, 0f)
        assertTrue(c.projectmCalm)
    }

    @Test fun `default constructor is both off`() {
        assertEquals(ComfortSettings(false, false), ComfortSettings())
    }
}
