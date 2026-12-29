package com.sendspin.tv.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VibeBrowserStateTest {

    private fun list(n: Int): List<PresetEntry> =
        (0 until n).map { PresetEntry(id = "/presets/a/p$it.milk", name = "p$it") }

    private fun opened(
        presets: List<PresetEntry> = list(30),
        currentId: String? = presets.getOrNull(12)?.id,
        visibleRows: Int = 6,
        shuffle: Int = 1,
    ): VibeBrowserState = VibeBrowserState(shuffleModeIndex = shuffle, visiblePresetRows = visibleRows)
        .open(
            presetEntries = presets,
            currentId = currentId,
            vibeIndex = 1,
            vibeCount = 14,
            shuffleModeIndex = shuffle,
            shuffleDuration = 60,
        )

    // --- open-at-current / absent / empty ---------------------------------

    @Test
    fun `open focuses current preset and centers it once`() {
        val presets = list(30)
        val state = opened(presets, currentId = presets[12].id)
        assertEquals(FocusTarget.Preset(presets[12].id), state.focused)
        val align = state.alignment
        assertNotNull(align)
        assertEquals(AlignmentReason.OPEN, align!!.reason)
        assertEquals(FocusTarget.Preset(presets[12].id), align.target)
    }

    @Test
    fun `open with current at 0 and last`() {
        val presets = list(30)
        assertEquals(FocusTarget.Preset(presets[0].id), opened(presets, presets[0].id).focused)
        assertEquals(FocusTarget.Preset(presets[29].id), opened(presets, presets[29].id).focused)
    }

    @Test
    fun `open at index 9000 of a 9160 list`() {
        val presets = list(9160)
        val state = opened(presets, presets[9000].id)
        assertEquals(FocusTarget.Preset(presets[9000].id), state.focused)
        assertEquals(4 + 1 + 9000, state.itemIndexFor(state.focused))
    }

    @Test
    fun `open with current absent focuses first preset`() {
        val presets = list(10)
        val state = opened(presets, currentId = "/presets/a/missing.milk")
        assertEquals(FocusTarget.Preset(presets[0].id), state.focused)
        assertEquals(AlignmentReason.OPEN, state.alignment?.reason)
    }

    @Test
    fun `open empty list focuses Vibe`() {
        val state = opened(emptyList(), currentId = null)
        assertEquals(FocusTarget.Slot(BrowserSlot.VIBE), state.focused)
        assertNull(state.alignment)
        assertNull(state.entryAnchorId)
    }

    @Test
    fun `duplicate display names keep distinct ids`() {
        val presets = listOf(
            PresetEntry("/a/foo.milk", "Foo"),
            PresetEntry("/b/foo.milk", "Foo"),
            PresetEntry("/c/foo.milk", "Foo"),
        )
        val state = opened(presets, currentId = "/b/foo.milk")
        assertEquals(FocusTarget.Preset("/b/foo.milk"), state.focused)
        assertEquals(1, state.focusedPresetIndex)
        val next = state.moveDown()
        assertEquals(FocusTarget.Preset("/c/foo.milk"), next.focused)
        assertTrue(next.itemKeyFor(next.focused) != state.itemKeyFor(state.focused))
    }

    // --- edges / no wrap --------------------------------------------------

    @Test
    fun `down at last preset stays, up at first preset goes to Settings`() {
        val presets = list(5)
        val atLast = opened(presets, presets[4].id)
        assertEquals(atLast.focused, atLast.moveDown().focused)
        val atFirst = opened(presets, presets[0].id)
        val up = atFirst.moveUp()
        assertEquals(FocusTarget.Slot(BrowserSlot.SETTINGS), up.focused)
        // Entering the list from Settings keeps the cursor/anchor at the first preset.
        val down = up.moveDown()
        assertEquals(FocusTarget.Preset(presets[0].id), down.focused)
    }

    @Test
    fun `entering list from settings preserves anchor instead of resetting to 0`() {
        val presets = list(30)
        val onSettings = opened(presets, presets[17].id)
            .let { it.copy(focused = FocusTarget.Slot(BrowserSlot.SETTINGS)) }
        assertEquals(FocusTarget.Slot(BrowserSlot.SETTINGS), onSettings.focused)
        val entered = onSettings.moveDown()
        assertEquals(FocusTarget.Preset(presets[17].id), entered.focused)
        // Up from the first preset enters Settings with the first preset as anchor.
        val backUp = opened(presets, presets[0].id).moveUp()
        assertEquals(FocusTarget.Slot(BrowserSlot.SETTINGS), backUp.focused)
        assertEquals(FocusTarget.Preset(presets[0].id), backUp.moveDown().focused)
    }

    @Test
    fun `up from Vibe stays, down passes through shuffled slots`() {
        val state = VibeBrowserState(shuffleModeIndex = 1, vibeCount = 14)
        val steps = listOf(
            BrowserSlot.VIBE,
            BrowserSlot.SHUFFLE,
            BrowserSlot.DURATION,
            BrowserSlot.SETTINGS,
        )
        var cur = state
        assertEquals(FocusTarget.Slot(steps[0]), cur.focused)
        cur = cur.moveUp()
        assertEquals(FocusTarget.Slot(steps[0]), cur.focused)
        for (i in 1 until steps.size) {
            cur = cur.moveDown()
            assertEquals(FocusTarget.Slot(steps[i]), cur.focused)
        }
    }

    @Test
    fun `page step keeps one row of context and clamps`() {
        val presets = list(30)
        val state = opened(presets, presets[10].id, visibleRows = 6)
            .consumeAlignment(opened(presets, presets[10].id, visibleRows = 6).alignment!!.generation)
        val page = state.pagePresets(+1)
        assertEquals(FocusTarget.Preset(presets[15].id), page.focused)
        assertEquals(AlignmentReason.PAGE, page.alignment?.reason)
        // Clamp at the last row.
        val nearEnd = opened(presets, presets[28].id)
        assertEquals(FocusTarget.Preset(presets[29].id), nearEnd.pagePresets(+1).focused)
        assertEquals(FocusTarget.Preset(presets[29].id), nearEnd.pagePresets(+1).pagePresets(+1).focused)
        // Clamp at the top.
        val nearStart = opened(presets, presets[1].id)
        assertEquals(FocusTarget.Preset(presets[0].id), nearStart.pagePresets(-1).focused)
    }

    @Test
    fun `list shorter than viewport pages by one`() {
        val presets = list(4)
        val state = opened(presets, presets[1].id, visibleRows = 4)
            .withVisiblePresetRows(4)
        assertEquals(4, state.visiblePresetRows)
        assertEquals(FocusTarget.Preset(presets[2].id), state.pagePresets(+1).focused)
        // A viewport measured larger than the list clamps to the list length.
        assertEquals(4, state.withVisiblePresetRows(99).visiblePresetRows)
    }

    @Test
    fun `left right on option rows does not page`() {
        val state = VibeBrowserState(shuffleModeIndex = 1).copy(
            presets = list(30),
            focused = FocusTarget.Slot(BrowserSlot.VIBE),
        )
        assertEquals(state, state.pagePresets(+1))
        assertEquals(state, state.pagePresets(-1))
    }

    @Test
    fun `channel jump is exactly 20 clamped`() {
        val presets = list(100)
        val state = opened(presets, presets[30].id)
        val down = state.channelJump(+20)
        assertEquals(FocusTarget.Preset(presets[50].id), down.focused)
        assertEquals(AlignmentReason.CHANNEL, down.alignment?.reason)
        val up = state.channelJump(-20)
        assertEquals(FocusTarget.Preset(presets[10].id), up.focused)
        // Clamp at both ends.
        assertEquals(FocusTarget.Preset(presets[99].id), opened(presets, presets[90].id).channelJump(+20).focused)
        assertEquals(FocusTarget.Preset(presets[0].id), opened(presets, presets[5].id).channelJump(-20).focused)
    }

    @Test
    fun `channel jump from an option row enters the list`() {
        val presets = list(100)
        val state = VibeBrowserState(shuffleModeIndex = 1)
            .copy(presets = presets, focused = FocusTarget.Slot(BrowserSlot.VIBE))
        val jumped = state.channelJump(+20)
        assertEquals(FocusTarget.Preset(presets[20].id), jumped.focused)
    }

    // --- structural vs metadata ------------------------------------------

    @Test
    fun `auto-advance metadata updates never move focus, alignment, or structural revision`() {
        val presets = list(30)
        val state = opened(presets, presets[5].id).let { s ->
            s.consumeAlignment(s.alignment!!.generation)
        }
        val moved = state.moveDown().moveDown()
        val updated = moved.withCurrentPreset(presets[22].id)
        assertEquals(moved.focused, updated.focused)
        assertEquals(moved.structuralRevision, updated.structuralRevision)
        assertEquals(moved.alignment, updated.alignment)
        assertTrue(updated.metadataRevision > moved.metadataRevision)
        assertEquals(presets[22].id, updated.currentPresetId)
    }

    @Test
    fun `vibe change keeps focus on Vibe and updates entry anchor`() {
        val state = opened(list(30), list(30)[7].id)
        val changed = state.withVibeChanged(3, 14)
        assertEquals(FocusTarget.Slot(BrowserSlot.VIBE), changed.focused)
        assertNull(changed.entryAnchorId)
        assertTrue(changed.structuralRevision > state.structuralRevision)
    }

    @Test
    fun `stale async completion is ignored`() {
        val first = opened(list(30), list(30)[4].id).withVibeChanged(3, 14)
        val newer = first.withVibeChanged(4, 14)
        val staleResult = newer.applyStructuralList(
            requestRevision = first.structuralRevision,
            newPresets = list(11),
            currentId = "/presets/a/p0.milk",
            oldFocusedPresetIndex = null,
        )
        assertEquals(newer, staleResult)
        val fresh = newer.applyStructuralList(
            requestRevision = newer.structuralRevision,
            newPresets = list(11),
            currentId = "/presets/a/p0.milk",
            oldFocusedPresetIndex = null,
        )
        assertEquals(FocusTarget.Slot(BrowserSlot.VIBE), fresh.focused)
        assertEquals(11, fresh.presets.size)
    }

    @Test
    fun `shuffle change preserves a surviving focused preset id`() {
        val old = list(30)
        val state = opened(old, old[10].id).let { it.consumeAlignment(it.alignment!!.generation) }
        val focused = state.moveDown().moveDown() // p12
        val newList = old.reversed()
        val structural = focused.withShuffleMode(2)
        val applied = structural.applyStructuralList(
            requestRevision = structural.structuralRevision,
            newPresets = newList,
            currentId = old[10].id,
            oldFocusedPresetIndex = focused.focusedPresetIndex,
        )
        assertEquals(FocusTarget.Preset(old[12].id), applied.focused)
    }

    @Test
    fun `shuffle change without surviving focus falls back to current then nearest`() {
        val old = list(30)
        val state = opened(old, old[10].id).let { it.consumeAlignment(it.alignment!!.generation) }
        val focused = state.moveDown().moveDown() // p12
        val withoutFocused = listOf(old[3], old[10], old[20])
        val structural = focused.withShuffleMode(2)
        val applied = structural.applyStructuralList(
            requestRevision = structural.structuralRevision,
            newPresets = withoutFocused,
            currentId = old[10].id,
            oldFocusedPresetIndex = 12,
        )
        assertEquals(FocusTarget.Preset(old[10].id), applied.focused)

        val noneSurviving = listOf(old[3], old[20])
        val nearest = structural.applyStructuralList(
            requestRevision = structural.structuralRevision,
            newPresets = noneSurviving,
            currentId = null,
            oldFocusedPresetIndex = 12,
        )
        // 12 clamps to index 1 (old p20).
        assertEquals(FocusTarget.Preset(old[20].id), nearest.focused)
    }

    // --- favorites removal fallbacks -------------------------------------

    @Test
    fun `removing focused favorite moves to next row`() {
        val old = list(10)
        val state = opened(old, old[4].id)
        val focused = state.moveDown().moveDown().moveDown() // p7
        assertEquals(FocusTarget.Preset(old[7].id), focused.focused)
        val remaining = old.filterNot { it.id == old[7].id } // now p8 occupies index 7
        val next = focused.favoritesChanged(remaining, currentId = old[2].id)
        assertEquals(FocusTarget.Preset(old[8].id), next.focused)
        assertTrue(next.structuralRevision > focused.structuralRevision)
    }

    @Test
    fun `removing last focused favorite moves to previous row`() {
        val old = list(10)
        val state = opened(old, old[9].id)
        val remaining = old.filterNot { it.id == old[9].id }
        val next = state.favoritesChanged(remaining, currentId = old[2].id)
        assertEquals(FocusTarget.Preset(old[8].id), next.focused)
    }

    @Test
    fun `empty favorites after removal focuses Vibe`() {
        val old = list(1)
        val state = opened(old, old[0].id)
        val next = state.favoritesChanged(emptyList(), currentId = "/presets/a/other.milk")
        assertEquals(FocusTarget.Slot(BrowserSlot.VIBE), next.focused)
        assertNull(next.entryAnchorId)
    }

    @Test
    fun `removing focused favorite never jumps to currently playing preset`() {
        val old = list(10)
        val state = opened(old, old[2].id)
        val focused = state.moveDown().moveDown() // p4
        val remaining = old.filterNot { it.id == old[4].id }
        val next = focused.favoritesChanged(remaining, currentId = old[2].id)
        assertEquals(FocusTarget.Preset(old[5].id), next.focused)
        assertTrue(next.focused != FocusTarget.Preset(old[2].id))
    }

    @Test
    fun `surviving focused favorite keeps focus and only reveals`() {
        val old = list(10)
        val state = opened(old, old[2].id).let { it.consumeAlignment(it.alignment!!.generation) }
        val focused = state.moveDown().moveDown() // p4
        val remaining = listOf(old[0], old[4], old[6])
        val next = focused.favoritesChanged(remaining, currentId = old[2].id)
        assertEquals(FocusTarget.Preset(old[4].id), next.focused)
        assertEquals(AlignmentReason.REVEAL, next.alignment?.reason)
    }

    @Test
    fun `favorites metadata outside favorites only bumps metadata revision`() {
        val state = opened(list(10), list(10)[3].id)
        val next = state.withFavoritesMetadata()
        assertEquals(state.structuralRevision, next.structuralRevision)
        assertEquals(state.focused, next.focused)
        assertEquals(state.alignment, next.alignment)
        assertEquals(state.metadataRevision + 1, next.metadataRevision)
    }

    // --- alignment consumption -------------------------------------------

    @Test
    fun `alignment is consumed once by generation`() {
        val state = opened(list(10), list(10)[3].id)
        val gen = state.alignment!!.generation
        val consumed = state.consumeAlignment(gen)
        assertNull(consumed.alignment)
        // A second consume of the same generation is a no-op.
        assertEquals(consumed, consumed.consumeAlignment(gen))
        // Stale generation does not consume a newer alignment.
        val newer = consumed.moveDown()
        assertNotNull(newer.alignment)
        assertEquals(newer, newer.consumeAlignment(gen))
    }

    @Test
    fun `visible preset rows feed page step`() {
        val presets = list(30)
        val state = opened(presets, presets[5].id).withVisiblePresetRows(5)
        val paged = state.pagePresets(+1)
        assertEquals(FocusTarget.Preset(presets[9].id), paged.focused) // step 4
    }

    // --- layout math (regression guard for the zero-height bug) ----------

    @Test
    fun `layout math at 960x540 dp leaves a useful preset viewport`() {
        val viewportDp = BrowserLayout.listViewportDp()
        assertTrue("viewport must be positive, was $viewportDp", viewportDp > 0)
        val rows = viewportDp / BrowserLayout.PresetRowHeightDp
        assertTrue("expected >= 5 visible preset rows, got $rows", rows >= 5)
        // Sanity: the old fixed chrome (~471 dp) would have overflowed 404 dp.
        assertEquals(540, BrowserLayout.TvHeightDp)
        assertTrue(BrowserLayout.FixedChromeDp < 100)
    }

    @Test
    fun `visiblePresetRows and pageStep handle degenerate sizes`() {
        assertEquals(1, BrowserLayout.visiblePresetRows(0, 48f))
        assertEquals(1, BrowserLayout.visiblePresetRows(48, 48f))
        assertEquals(6, BrowserLayout.visiblePresetRows(300, 48f))
        assertEquals(1, BrowserLayout.pageStep(0))
        assertEquals(1, BrowserLayout.pageStep(2))
        assertEquals(5, BrowserLayout.pageStep(6))
    }
}
