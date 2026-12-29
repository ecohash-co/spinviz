package com.sendspin.tv

import com.sendspin.tv.nav.BrowserSlot
import com.sendspin.tv.nav.FocusTarget
import com.sendspin.tv.nav.VibeBrowserState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Stable-slot taxonomy for the Vibe Browser (Display mode row removed).
 *   0 Vibe, 1 Shuffle, [Duration when shuffle != OFF], Settings, presets.
 */
class VibeBrowserRowTest {

    @Test
    fun `shuffle off omits duration slot`() {
        val state = VibeBrowserState(shuffleModeIndex = VibeBrowserState.SHUFFLE_OFF)
        assertEquals(
            listOf(BrowserSlot.VIBE, BrowserSlot.SHUFFLE, BrowserSlot.SETTINGS),
            state.optionSlots,
        )
        assertEquals(3, state.presetHeaderItemIndex)
        assertEquals(2, state.itemIndexFor(FocusTarget.Slot(BrowserSlot.SETTINGS)))
        assertEquals(state.presetHeaderItemIndex, state.itemIndexFor(FocusTarget.Slot(BrowserSlot.SETTINGS))!! + 1)
    }

    @Test
    fun `shuffle vibe or all includes duration before settings`() {
        for (mode in listOf(1, 2)) {
            val state = VibeBrowserState(shuffleModeIndex = mode)
            assertEquals(
                listOf(
                    BrowserSlot.VIBE,
                    BrowserSlot.SHUFFLE,
                    BrowserSlot.DURATION,
                    BrowserSlot.SETTINGS,
                ),
                state.optionSlots,
            )
            assertEquals(4, state.presetHeaderItemIndex)
            assertEquals(3, state.itemIndexFor(FocusTarget.Slot(BrowserSlot.SETTINGS)))
        }
    }

    @Test
    fun `shuffle off while duration focused moves to shuffle slot`() {
        val focusedDuration = VibeBrowserState(shuffleModeIndex = 2)
            .copy(focused = FocusTarget.Slot(BrowserSlot.DURATION))
        val next = focusedDuration.withShuffleMode(0)
        assertEquals(FocusTarget.Slot(BrowserSlot.SHUFFLE), next.focused)
        assertFalse(BrowserSlot.DURATION in next.optionSlots)
        assertTrue(next.structuralRevision > focusedDuration.structuralRevision)
    }

    @Test
    fun `duration change is not structural`() {
        val state = VibeBrowserState(shuffleModeIndex = 1, shuffleDuration = 45)
        val next = state.withDurationDelta(+1)
        assertEquals(60, next.shuffleDuration)
        assertEquals(state.structuralRevision, next.structuralRevision)
    }
}
