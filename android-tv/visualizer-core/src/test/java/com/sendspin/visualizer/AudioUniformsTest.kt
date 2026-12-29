package com.sendspin.visualizer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class AudioUniformsTest {

    private fun makeUniforms(): AudioUniforms {
        return AudioUniforms(
            bass = 0.8f,
            mid = 0.5f,
            treble = 0.3f,
            energy = 0.6f,
            beat = 0.9f,
            tempo = 120f,
            slowEnergy = 0.4f,
            phrase = 0.25f,
            fftMagnitudes = FloatArray(512) { it.toFloat() },
            waveform = FloatArray(1024) { (it * 0.1f) },
        )
    }

    // --- Equality with identical content (distinct references) ---

    @Test fun `two instances with identical fields and array contents are equal`() {
        val a = makeUniforms()
        val b = makeUniforms()
        assertEquals("AudioUniforms with identical content should be equal", a, b)
    }

    @Test fun `two instances with identical fields have the same hashCode`() {
        val a = makeUniforms()
        val b = makeUniforms()
        assertEquals("hashCode should match for equal instances", a.hashCode(), b.hashCode())
    }

    // --- Reflexivity and type safety ---

    @Test fun `reflexivity - instance equals itself`() {
        val a = makeUniforms()
        assertTrue("x.equals(x) should be true", a == a)
    }

    @Test fun `equals null returns false`() {
        val a = makeUniforms()
        assertFalse("x.equals(null) should be false", a.equals(null))
    }

    @Test fun `equals other type returns false`() {
        val a = makeUniforms()
        assertFalse("x.equals(String) should be false", a.equals("not an AudioUniforms"))
        assertFalse("x.equals(Int) should be false", a.equals(42))
        assertFalse("x.equals(FloatArray) should be false", a.equals(FloatArray(1)))
    }

    // --- Default-constructed instances ---

    @Test fun `two default-constructed instances are equal`() {
        val a = AudioUniforms()
        val b = AudioUniforms()
        assertEquals("Default AudioUniforms should be equal", a, b)
        assertEquals("Default AudioUniforms should have same hashCode", a.hashCode(), b.hashCode())
    }

    // --- Differing scalar fields ---

    @Test fun `differing bass makes instances not equal`() {
        val a = makeUniforms()
        val b = makeUniforms().copy(bass = 0.1f)
        assertNotEquals("Different bass should make instances unequal", a, b)
    }

    @Test fun `differing mid makes instances not equal`() {
        val a = makeUniforms()
        val b = makeUniforms().copy(mid = 0.1f)
        assertNotEquals("Different mid should make instances unequal", a, b)
    }

    @Test fun `differing treble makes instances not equal`() {
        val a = makeUniforms()
        val b = makeUniforms().copy(treble = 0.1f)
        assertNotEquals("Different treble should make instances unequal", a, b)
    }

    @Test fun `differing energy makes instances not equal`() {
        val a = makeUniforms()
        val b = makeUniforms().copy(energy = 0.1f)
        assertNotEquals("Different energy should make instances unequal", a, b)
    }

    @Test fun `differing beat makes instances not equal`() {
        val a = makeUniforms()
        val b = makeUniforms().copy(beat = 0.1f)
        assertNotEquals("Different beat should make instances unequal", a, b)
    }

    @Test fun `differing tempo makes instances not equal`() {
        val a = makeUniforms()
        val b = makeUniforms().copy(tempo = 1f)
        assertNotEquals("Different tempo should make instances unequal", a, b)
    }

    @Test fun `differing slowEnergy makes instances not equal`() {
        val a = makeUniforms()
        val b = makeUniforms().copy(slowEnergy = 0.1f)
        assertNotEquals("Different slowEnergy should make instances unequal", a, b)
    }

    @Test fun `differing phrase makes instances not equal`() {
        val a = makeUniforms()
        val b = makeUniforms().copy(phrase = 0.1f)
        assertNotEquals("Different phrase should make instances unequal", a, b)
    }

    // --- Differing array contents ---

    @Test fun `differing fftMagnitudes content makes instances not equal`() {
        val a = makeUniforms()
        val b = makeUniforms().copy(fftMagnitudes = FloatArray(512) { 0f })
        assertNotEquals("Different fftMagnitudes content should make instances unequal", a, b)
    }

    @Test fun `differing waveform content makes instances not equal`() {
        val a = makeUniforms()
        val b = makeUniforms().copy(waveform = FloatArray(1024) { 0f })
        assertNotEquals("Different waveform content should make instances unequal", a, b)
    }

    @Test fun `identical fftMagnitudes content via distinct arrays keeps equality`() {
        val mag = FloatArray(512) { (it * 2).toFloat() }
        val a = AudioUniforms(fftMagnitudes = mag.copyOf())
        val b = AudioUniforms(fftMagnitudes = mag.copyOf())
        assertEquals("Distinct-array copies with same content should be equal", a, b)
    }

    @Test fun `identical waveform content via distinct arrays keeps equality`() {
        val wave = FloatArray(1024) { (it * 0.5f) }
        val a = AudioUniforms(waveform = wave.copyOf())
        val b = AudioUniforms(waveform = wave.copyOf())
        assertEquals("Distinct-array copies with same content should be equal", a, b)
    }
}
