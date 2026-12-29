package com.sendspin.tv.nav

/**
 * Pure Vibe Browser navigation/state model.
 *
 * The Android TV remote handler still lives in MainActivity (no Compose focus
 * migration), but every cursor, slot, structural-revision, alignment and
 * favorites-removal decision is computed here so edge cases are unit-testable.
 *
 * Identity rules:
 *  - Option rows are stable [BrowserSlot]s (Vibe, Shuffle, Duration, Settings).
 *  - Preset rows are identified by their stable [PresetEntry.id] (canonical
 *    source path / engine id), never by display name or numeric row index.
 *  - Only structural changes (vibe, shuffle/order, favorites membership while
 *    browsing Favorites, list replacement) bump [structuralRevision] and may
 *    reconcile focus. Now-playing / heart / toast changes only bump
 *    [metadataRevision] and never move focus or the viewport.
 */
enum class BrowserSlot {
    VIBE,
    SHUFFLE,
    DURATION,
    SETTINGS,
}

data class PresetEntry(
    val id: String,
    val name: String,
)

sealed interface FocusTarget {
    data class Slot(val slot: BrowserSlot) : FocusTarget
    data class Preset(val id: String) : FocusTarget
}

enum class AlignmentReason {
    OPEN,
    PAGE,
    CHANNEL,
    STRUCTURAL,
    REVEAL,
}

data class AlignmentRequest(
    val generation: Long,
    val reason: AlignmentReason,
    val target: FocusTarget,
)

/**
 * Layout constants shared by the overlay and the pure layout-math tests.
 * At a 540 dp-tall Android TV window: 540 - 2*48 safe inset - 2*20 panel
 * padding = 404 dp panel body; minus 76 dp pinned header/footer chrome leaves
 * a 328 dp list viewport (6 fully visible 48 dp preset rows).
 */
object BrowserLayout {
    const val PanelWidthDp = 440
    const val HeaderHeightDp = 32
    const val FooterHeightDp = 28
    const val HeaderGapDp = 8
    const val FooterGapDp = 8
    const val SettingRowHeightDp = 48
    const val PresetRowHeightDp = 48
    const val PresetsHeaderHeightDp = 32
    const val PanelPaddingDp = 20
    const val SafeInsetDp = 48
    const val TvHeightDp = 540

    const val FixedChromeDp = HeaderHeightDp + HeaderGapDp + FooterHeightDp + FooterGapDp

    fun listViewportDp(screenHeightDp: Int = TvHeightDp): Int =
        screenHeightDp - 2 * SafeInsetDp - 2 * PanelPaddingDp - FixedChromeDp

    fun visiblePresetRows(viewportHeightPx: Int, presetRowPx: Float): Int {
        if (viewportHeightPx <= 0 || presetRowPx <= 0f) return 1
        return (viewportHeightPx / presetRowPx).toInt().coerceAtLeast(1)
    }

    /** Left/Right page step keeps one row of context. */
    fun pageStep(fullyVisibleRows: Int): Int = (fullyVisibleRows - 1).coerceAtLeast(1)

    fun centeredOffset(viewportHeightPx: Int, rowHeightPx: Float): Int =
        ((viewportHeightPx - rowHeightPx) / 2f).toInt().coerceAtLeast(0)
}

data class VibeBrowserState(
    val vibeIndex: Int = 0,
    val vibeCount: Int = 0,
    val shuffleModeIndex: Int = 0,
    val shuffleDuration: Int = 60,
    val presets: List<PresetEntry> = emptyList(),
    /** ID → index map built once per structural revision; empty for hand-built test states. */
    val presetIndexById: Map<String, Int> = emptyMap(),
    val currentPresetId: String? = null,
    val focused: FocusTarget = FocusTarget.Slot(BrowserSlot.VIBE),
    /** Preset id Down should enter the list at when focus is on an option slot. */
    val entryAnchorId: String? = null,
    val structuralRevision: Long = 0,
    val metadataRevision: Long = 0,
    val alignment: AlignmentRequest? = null,
    val alignmentGeneration: Long = 0,
    /** Fully visible preset rows, reported by the overlay from measured layout. */
    val visiblePresetRows: Int = 1,
) {
    companion object {
        const val SHUFFLE_MODE_COUNT = 3
        const val SHUFFLE_OFF = 0
        const val SHUFFLE_ALL = 2
        val SHUFFLE_DURATIONS = listOf(30, 45, 60, 90)
        const val CHANNEL_STEP = 20
    }

    val optionSlots: List<BrowserSlot>
        get() = if (shuffleModeIndex > 0) {
            listOf(BrowserSlot.VIBE, BrowserSlot.SHUFFLE, BrowserSlot.DURATION, BrowserSlot.SETTINGS)
        } else {
            listOf(BrowserSlot.VIBE, BrowserSlot.SHUFFLE, BrowserSlot.SETTINGS)
        }

    val focusedSlot: BrowserSlot?
        get() = (focused as? FocusTarget.Slot)?.slot

    /** O(1) lookup via the structural snapshot map; scans only for hand-built states. */
    fun indexOfPreset(id: String?): Int {
        if (id.isNullOrEmpty()) return -1
        presetIndexById[id]?.let { return it }
        if (presetIndexById.isEmpty()) return presets.indexOfFirst { it.id == id }
        return -1
    }

    val focusedPresetIndex: Int?
        get() = (focused as? FocusTarget.Preset)?.let { f ->
            indexOfPreset(f.id).takeIf { it >= 0 }
        }

    private fun withPresets(newPresets: List<PresetEntry>): VibeBrowserState {
        val map = HashMap<String, Int>(newPresets.size * 2)
        newPresets.forEachIndexed { i, entry -> map.putIfAbsent(entry.id, i) }
        return copy(presets = newPresets, presetIndexById = map)
    }

    val focusedPreset: PresetEntry?
        get() = focusedPresetIndex?.let { presets[it] }

    val presetHeaderItemIndex: Int
        get() = optionSlots.size

    /** LazyColumn item index for an option slot or preset target. */
    fun itemIndexFor(target: FocusTarget): Int? = when (target) {
        is FocusTarget.Slot -> optionSlots.indexOf(target.slot).takeIf { it >= 0 }
        is FocusTarget.Preset -> {
            val idx = indexOfPreset(target.id)
            if (idx < 0) null else optionSlots.size + 1 + idx
        }
    }

    fun itemKeyFor(target: FocusTarget): String = when (target) {
        is FocusTarget.Slot -> "slot:${target.slot.name.lowercase()}"
        is FocusTarget.Preset -> "preset:${target.id}"
    }

    fun visibleSlotCount(): Int = optionSlots.size

    fun presetCount(): Int = presets.size

    private fun aligned(reason: AlignmentReason, target: FocusTarget): VibeBrowserState {
        val nextGen = alignmentGeneration + 1
        return copy(
            alignmentGeneration = nextGen,
            alignment = AlignmentRequest(nextGen, reason, target),
        )
    }

    private fun validSlot(slot: BrowserSlot): BrowserSlot =
        if (slot == BrowserSlot.DURATION && shuffleModeIndex == 0) BrowserSlot.SHUFFLE else slot

    /**
     * Measured visible preset rows from the overlay. Page step keeps one row
     * of context, so it must not exceed the number of rows that actually
     * exist; otherwise a short list would page straight to the end.
     */
    fun withVisiblePresetRows(rows: Int): VibeBrowserState {
        val clamped = rows.coerceIn(1, presets.size.coerceAtLeast(1))
        return if (clamped == visiblePresetRows) this else copy(visiblePresetRows = clamped)
    }

    fun consumeAlignment(generation: Long): VibeBrowserState =
        if (alignment?.generation == generation) copy(alignment = null) else this

    /** External playlist/catalog replacement (e.g. cinematic pref flip). */
    fun beginStructuralChange(): VibeBrowserState =
        copy(
            structuralRevision = structuralRevision + 1,
            alignment = null,
            alignmentGeneration = alignmentGeneration + 1,
        )

    /** Fresh open: focus the current preset (centered), else first preset, else Vibe. */
    fun open(
        presetEntries: List<PresetEntry>,
        currentId: String?,
        vibeIndex: Int,
        vibeCount: Int,
        shuffleModeIndex: Int,
        shuffleDuration: Int,
    ): VibeBrowserState {
        var base = copy(
            vibeIndex = vibeIndex.coerceAtLeast(0),
            vibeCount = vibeCount.coerceAtLeast(0),
            shuffleModeIndex = shuffleModeIndex.coerceIn(0, SHUFFLE_MODE_COUNT - 1),
            shuffleDuration = shuffleDuration,
            currentPresetId = currentId,
            structuralRevision = structuralRevision + 1,
            metadataRevision = metadataRevision + 1,
            alignment = null,
        ).withPresets(presetEntries)
        if (presetEntries.isEmpty()) {
            return base.copy(
                focused = FocusTarget.Slot(BrowserSlot.VIBE),
                entryAnchorId = null,
            )
        }
        val idx = base.indexOfPreset(currentId)
        val target = presetEntries[if (idx >= 0) idx else 0]
        return base.copy(
            focused = FocusTarget.Preset(target.id),
            entryAnchorId = target.id,
        ).aligned(AlignmentReason.OPEN, FocusTarget.Preset(target.id))
    }

    fun moveDown(): VibeBrowserState {
        val f = focused
        return when (f) {
            is FocusTarget.Slot -> {
            val slots = optionSlots
            val idx = slots.indexOf(f.slot)
            if (idx in 0 until slots.lastIndex) {
                val next = FocusTarget.Slot(slots[idx + 1])
                copy(focused = next).aligned(AlignmentReason.REVEAL, next)
            } else if (presets.isEmpty()) {
                this
            } else {
                val anchor = entryAnchorId?.takeIf { indexOfPreset(it) >= 0 }
                    ?: currentPresetId?.takeIf { indexOfPreset(it) >= 0 }
                    ?: presets.first().id
                val target = FocusTarget.Preset(anchor)
                copy(focused = target, entryAnchorId = anchor)
                    .aligned(AlignmentReason.REVEAL, target)
            }
        }
            is FocusTarget.Preset -> {
                val idx = focusedPresetIndex ?: return this
                if (idx >= presets.lastIndex) {
                    this
                } else {
                    val next = presets[idx + 1]
                    val target = FocusTarget.Preset(next.id)
                    copy(focused = target, entryAnchorId = next.id)
                        .aligned(AlignmentReason.REVEAL, target)
                }
            }
        }
    }

    fun moveUp(): VibeBrowserState {
        val f = focused
        return when (f) {
            is FocusTarget.Slot -> {
            val slots = optionSlots
            val idx = slots.indexOf(f.slot)
            if (idx > 0) {
                val prev = FocusTarget.Slot(slots[idx - 1])
                copy(focused = prev).aligned(AlignmentReason.REVEAL, prev)
            } else {
                this
            }
        }
            is FocusTarget.Preset -> {
                val idx = focusedPresetIndex ?: return this
                if (idx > 0) {
                    val prev = presets[idx - 1]
                    val target = FocusTarget.Preset(prev.id)
                    copy(focused = target, entryAnchorId = prev.id)
                        .aligned(AlignmentReason.REVEAL, target)
                } else {
                    // Up from first preset -> Settings slot; keep the entry anchor.
                    val target = FocusTarget.Slot(BrowserSlot.SETTINGS)
                    copy(focused = target, entryAnchorId = f.id)
                        .aligned(AlignmentReason.REVEAL, target)
                }
            }
        }
    }

    /** Left/Right on a preset row pages by max(1, fullyVisibleRows - 1). */
    fun pagePresets(delta: Int): VibeBrowserState {
        if (focused !is FocusTarget.Preset || presets.isEmpty()) return this
        val idx = focusedPresetIndex ?: return this
        // When the whole list fits in the viewport there is nothing to page:
        // move one row so the context row is never jumped over.
        val step = if (presets.size <= visiblePresetRows) {
            1
        } else {
            BrowserLayout.pageStep(visiblePresetRows)
        }
        val targetIdx = (idx + delta * step).coerceIn(0, presets.lastIndex)
        if (targetIdx == idx) return this
        val entry = presets[targetIdx]
        val target = FocusTarget.Preset(entry.id)
        return copy(focused = target, entryAnchorId = entry.id)
            .aligned(AlignmentReason.PAGE, target)
    }

    /** CHANNEL Up/Down: jump exactly 20 with end clamping. */
    fun channelJump(delta: Int): VibeBrowserState {
        if (presets.isEmpty()) return this
        val fromIdx = focusedPresetIndex
        val baseIdx = fromIdx
            ?: entryAnchorId?.let { id -> indexOfPreset(id).takeIf { it >= 0 } }
            ?: currentPresetId?.let { id -> indexOfPreset(id).takeIf { it >= 0 } }
            ?: 0
        val targetIdx = (baseIdx + delta).coerceIn(0, presets.lastIndex)
        val entry = presets[targetIdx]
        val target = FocusTarget.Preset(entry.id)
        return copy(focused = target, entryAnchorId = entry.id)
            .aligned(AlignmentReason.CHANNEL, target)
    }

    /** Vibe change: keep focus on the Vibe control; anchor list at current/first. */
    fun withVibeChanged(newVibeIndex: Int, vibeCount: Int): VibeBrowserState {
        val count = vibeCount.coerceAtLeast(0)
        val idx = if (count > 0) ((newVibeIndex % count) + count) % count else 0
        if (idx == vibeIndex && count == this.vibeCount) return this
        return copy(
            vibeIndex = idx,
            vibeCount = count,
            focused = FocusTarget.Slot(BrowserSlot.VIBE),
            entryAnchorId = null,
            structuralRevision = structuralRevision + 1,
            alignment = null,
            alignmentGeneration = alignmentGeneration + 1,
        )
    }

    /**
     * Shuffle mode change. If Duration is focused and Shuffle becomes OFF the
     * Duration slot disappears, so focus explicitly moves to Shuffle.
     */
    fun withShuffleMode(newMode: Int): VibeBrowserState {
        val clamped = newMode.coerceIn(0, SHUFFLE_MODE_COUNT - 1)
        if (clamped == shuffleModeIndex) return this
        var next = copy(
            shuffleModeIndex = clamped,
            structuralRevision = structuralRevision + 1,
            alignment = null,
            alignmentGeneration = alignmentGeneration + 1,
        )
        if (focusedSlot == BrowserSlot.DURATION && clamped == SHUFFLE_OFF) {
            next = next.copy(focused = FocusTarget.Slot(BrowserSlot.SHUFFLE))
        }
        return next
    }

    /** Duration-only change: not structural. */
    fun withDurationDelta(delta: Int): VibeBrowserState {
        val idx = SHUFFLE_DURATIONS.indexOf(shuffleDuration).coerceAtLeast(0)
        val newIdx = (idx + delta).coerceIn(0, SHUFFLE_DURATIONS.lastIndex)
        if (newIdx == idx && shuffleDuration == SHUFFLE_DURATIONS[idx]) return this
        return copy(shuffleDuration = SHUFFLE_DURATIONS[newIdx])
    }

    /**
     * Apply an async-built list for a structural change started by
     * [withVibeChanged] / [withShuffleMode]. Returns this unchanged when the
     * request revision is stale (a newer structural change won the race).
     *
     * @param oldFocusedPresetIndex index of the focused preset in the previous
     *   list, used only as the nearest-surviving fallback.
     */
    fun applyStructuralList(
        requestRevision: Long,
        newPresets: List<PresetEntry>,
        currentId: String?,
        oldFocusedPresetIndex: Int?,
    ): VibeBrowserState {
        if (requestRevision != structuralRevision) return this
        val current = currentId?.takeIf { it.isNotEmpty() }
        val oldFocus = focused
        var next = withPresets(newPresets).copy(
            currentPresetId = current ?: currentPresetId,
            alignment = null,
        )

        return when (oldFocus) {
            is FocusTarget.Slot -> {
                val slot = validSlot(oldFocus.slot)
                val safeSlot = if (slot in optionSlots) slot else BrowserSlot.SETTINGS
                val anchor = current?.takeIf { id -> next.indexOfPreset(id) >= 0 }
                    ?: newPresets.firstOrNull()?.id
                next.copy(focused = FocusTarget.Slot(safeSlot), entryAnchorId = anchor)
            }
            is FocusTarget.Preset -> {
                val id = oldFocus.id
                val target: FocusTarget.Preset
                val reason: AlignmentReason
                when {
                    next.indexOfPreset(id) >= 0 -> {
                        target = FocusTarget.Preset(id)
                        reason = AlignmentReason.STRUCTURAL
                    }
                    current != null && next.indexOfPreset(current) >= 0 -> {
                        target = FocusTarget.Preset(current)
                        reason = AlignmentReason.STRUCTURAL
                    }
                    newPresets.isNotEmpty() -> {
                        val idx = (oldFocusedPresetIndex ?: 0).coerceIn(0, newPresets.lastIndex)
                        target = FocusTarget.Preset(newPresets[idx].id)
                        reason = AlignmentReason.STRUCTURAL
                    }
                    else -> {
                        return next.copy(
                            focused = FocusTarget.Slot(BrowserSlot.VIBE),
                            entryAnchorId = null,
                        )
                    }
                }
                next = next.copy(focused = target, entryAnchorId = target.id)
                next.aligned(reason, target)
            }
        }
    }

    /**
     * Favorites membership changed while browsing Favorites.
     *  - focused preset survives -> preserve it (reveal only if needed)
     *  - focused preset removed  -> old next (same index), else old previous
     *    (last), else Vibe. Never jump to the currently playing preset.
     */
    fun favoritesChanged(
        newPresets: List<PresetEntry>,
        currentId: String?,
    ): VibeBrowserState {
        val current = currentId?.takeIf { it.isNotEmpty() } ?: currentPresetId
        val oldFocus = focused
        val oldIndex = focusedPresetIndex
        var next = withPresets(newPresets).copy(
            currentPresetId = current,
            structuralRevision = structuralRevision + 1,
            alignment = null,
        )
        val target: FocusTarget = when (oldFocus) {
            is FocusTarget.Slot -> FocusTarget.Slot(validSlot(oldFocus.slot).let {
                if (it in optionSlots) it else BrowserSlot.SETTINGS
            })
            is FocusTarget.Preset -> {
                if (next.indexOfPreset(oldFocus.id) >= 0) {
                    next = next.aligned(AlignmentReason.REVEAL, FocusTarget.Preset(oldFocus.id))
                    FocusTarget.Preset(oldFocus.id)
                } else {
                    val fallback = when {
                        oldIndex != null && oldIndex in newPresets.indices -> newPresets[oldIndex]
                        newPresets.isNotEmpty() -> newPresets.last()
                        else -> null
                    }
                    if (fallback == null) {
                        return next.copy(
                            focused = FocusTarget.Slot(BrowserSlot.VIBE),
                            entryAnchorId = null,
                        )
                    }
                    val fallbackTarget = FocusTarget.Preset(fallback.id)
                    next = next.aligned(AlignmentReason.STRUCTURAL, fallbackTarget)
                    fallbackTarget
                }
            }
        }
        val anchor = when (target) {
            is FocusTarget.Preset -> target.id
            is FocusTarget.Slot -> current?.takeIf { id -> next.indexOfPreset(id) >= 0 }
                ?: newPresets.firstOrNull()?.id
        }
        return next.copy(focused = target, entryAnchorId = anchor)
    }

    /**
     * Now-playing changed (selection, next/prev, auto-advance): metadata only.
     * Never changes focus, alignment, structural revision, or the viewport.
     */
    fun withCurrentPreset(id: String?): VibeBrowserState {
        val effective = id?.takeIf { it.isNotEmpty() }
        val anchor = if (focused is FocusTarget.Slot && entryAnchorId == null) {
            effective?.takeIf { c -> indexOfPreset(c) >= 0 } ?: presets.firstOrNull()?.id
        } else {
            entryAnchorId
        }
        if (effective == currentPresetId && anchor == entryAnchorId) return this
        return copy(
            currentPresetId = effective ?: currentPresetId,
            entryAnchorId = anchor,
            metadataRevision = metadataRevision + 1,
        )
    }

    /** Favorite heart toggled outside Favorites: metadata only. */
    fun withFavoritesMetadata(): VibeBrowserState =
        copy(metadataRevision = metadataRevision + 1)
}
