package com.sendspin.tv

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sendspin.tv.nav.AlignmentReason
import com.sendspin.tv.nav.AlignmentRequest
import com.sendspin.tv.nav.BrowserLayout
import com.sendspin.tv.nav.BrowserSlot
import com.sendspin.tv.nav.FocusTarget
import com.sendspin.tv.nav.PresetEntry
import com.sendspin.tv.nav.VibeBrowserState
import com.sendspin.tv.theme.SpinVizPalette
import kotlinx.coroutines.flow.distinctUntilChanged

private val AccentColor = SpinVizPalette.Accent
private val PanelBg = Color(0xCC000000)
private val LabelColor = Color(0xFFB8BDC6)
private val FocusedRowBg = Color(0x334AE2E2)

private val HeaderHeight = BrowserLayout.HeaderHeightDp.dp
private val FooterHeight = BrowserLayout.FooterHeightDp.dp
private val SettingRowHeight = BrowserLayout.SettingRowHeightDp.dp
private val PresetRowHeight = BrowserLayout.PresetRowHeightDp.dp
private val PresetsHeaderHeight = BrowserLayout.PresetsHeaderHeightDp.dp

/**
 * Android TV Vibe Browser panel.
 *
 * Layout: pinned compact header + ONE `LazyColumn(weight(1f))` holding the
 * option slots, presets header and preset rows + pinned constant-height
 * footer. The Display-mode row was intentionally removed (mode switching
 * lives in Settings); it was a major contributor to the zero-height list
 * regression on 960x540 dp TVs.
 *
 * Input state lives in [VibeBrowserState] and is driven by MainActivity's
 * root D-pad handler. This composable only renders state and performs the
 * programmatic alignment/reveal using measured `LazyListState.layoutInfo`.
 */
@Composable
fun VibeBrowserOverlay(
    visible: Boolean,
    vibes: List<String>,
    currentVibeIndex: Int,
    shuffleModeIndex: Int,
    shuffleDuration: Int,
    presets: List<PresetEntry>,
    currentPresetId: String,
    focused: FocusTarget,
    alignment: AlignmentRequest?,
    favorites: Set<String>,
    notice: String,
    holdPresetId: String?,
    holdCommitted: Boolean,
    onAlignmentConsumed: (Long) -> Unit,
    onVisiblePresetRows: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val shuffled = shuffleModeIndex > 0
    val optionSlots = remember(shuffled) {
        if (shuffled) {
            listOf(BrowserSlot.VIBE, BrowserSlot.SHUFFLE, BrowserSlot.DURATION, BrowserSlot.SETTINGS)
        } else {
            listOf(BrowserSlot.VIBE, BrowserSlot.SHUFFLE, BrowserSlot.SETTINGS)
        }
    }
    val presetStartIndex = optionSlots.size + 1
    val focusedSlot = (focused as? FocusTarget.Slot)?.slot
    val focusedPresetId = (focused as? FocusTarget.Preset)?.id

    val density = LocalDensity.current
    val presetRowPx = with(density) { PresetRowHeight.toPx() }
    val settingRowPx = with(density) { SettingRowHeight.toPx() }
    val presetsHeaderPx = with(density) { PresetsHeaderHeight.toPx() }

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn() + slideInHorizontally { -it },
        exit = fadeOut() + slideOutHorizontally { -it },
        modifier = modifier,
    ) {
        Box(
            modifier = Modifier
                .width(430.dp)
                .fillMaxHeight()
                .background(PanelBg, RoundedCornerShape(topEnd = 12.dp, bottomEnd = 12.dp))
                .padding(20.dp),
        ) {
            Column(modifier = Modifier.fillMaxHeight()) {
                val vibeLabel = vibes.getOrElse(currentVibeIndex) { "Chill" }
                Text(
                    text = "VIBES \u00B7 $vibeLabel (${presets.size})",
                    color = Color.White,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.height(HeaderHeight),
                )
                Spacer(modifier = Modifier.height(BrowserLayout.HeaderGapDp.dp))

                val listState = rememberLazyListState()
                var viewportHeightPx by remember { mutableIntStateOf(0) }

                LaunchedEffect(
                    alignment?.generation,
                    viewportHeightPx,
                    optionSlots.size,
                    presets.size,
                ) {
                    val request = alignment ?: return@LaunchedEffect
                    if (viewportHeightPx <= 0) return@LaunchedEffect
                    val targetIndex = itemIndexFor(
                        target = request.target,
                        optionSlots = optionSlots,
                        presets = presets,
                    ) ?: run {
                        onAlignmentConsumed(request.generation)
                        return@LaunchedEffect
                    }
                    val info = listState.layoutInfo
                    if (info.totalItemsCount == 0) return@LaunchedEffect
                    val rowPx = rowHeightPxFor(
                        index = targetIndex,
                        presetStartIndex = presetStartIndex,
                        presetRowPx = presetRowPx,
                        settingRowPx = settingRowPx,
                        presetsHeaderPx = presetsHeaderPx,
                    )
                    when (request.reason) {
                        AlignmentReason.REVEAL -> {
                            val band = presetRowPx
                            val bandTop = info.viewportStartOffset + band
                            val bandBottom = info.viewportEndOffset - band
                            val focusedItem = info.visibleItemsInfo.firstOrNull { it.index == targetIndex }
                            if (focusedItem != null) {
                                val top = focusedItem.offset
                                val bottom = focusedItem.offset + focusedItem.size
                                if (top >= bandTop && bottom <= bandBottom) {
                                    // Comfortably inside the safe band — no scroll.
                                } else if (top < bandTop) {
                                    listState.scrollBy((top - bandTop).toFloat())
                                } else {
                                    listState.scrollBy((bottom - bandBottom).toFloat())
                                }
                            } else {
                                // Bring the unrealized destination into view, then
                                // place it inside the safe band using measured offsets.
                                listState.scrollToItem(targetIndex)
                                val now = listState.layoutInfo.visibleItemsInfo
                                    .firstOrNull { it.index == targetIndex }
                                if (now != null) {
                                    val top = now.offset
                                    val bottom = top + now.size
                                    if (top < bandTop) {
                                        listState.scrollBy((top - bandTop).toFloat())
                                    } else if (bottom > bandBottom) {
                                        listState.scrollBy((bottom - bandBottom).toFloat())
                                    }
                                }
                            }
                        }
                        AlignmentReason.OPEN,
                        AlignmentReason.PAGE,
                        AlignmentReason.CHANNEL,
                        AlignmentReason.STRUCTURAL -> {
                            // Positive scrollOffset shifts the item upward
                            // (partly off the top), so centering needs a
                            // negative offset of about half the spare room.
                            val centered = ((viewportHeightPx - rowPx) / 2f).toInt().coerceAtLeast(0)
                            listState.scrollToItem(targetIndex, scrollOffset = -centered)
                        }
                    }
                    onAlignmentConsumed(request.generation)
                }

                // Report how many preset rows are fully visible (for page step,
                // measured from real layout, not uniform-row math).
                LaunchedEffect(listState, presetStartIndex, presets.size, viewportHeightPx) {
                    snapshotFlow {
                        val info = listState.layoutInfo
                        info.visibleItemsInfo.count { item ->
                            item.index >= presetStartIndex &&
                                item.offset >= info.viewportStartOffset &&
                                item.offset + item.size <= info.viewportEndOffset
                        }
                    }.distinctUntilChanged().collect { fully ->
                        if (fully > 0) onVisiblePresetRows(fully)
                    }
                }

                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .then(
                            if (focusedSlot == null)
                                Modifier.border(1.dp, AccentColor.copy(alpha = 0.3f), RoundedCornerShape(6.dp))
                            else Modifier
                        )
                        .onSizeChanged { viewportHeightPx = it.height }
                        .padding(vertical = 2.dp),
                ) {
                    items(items = optionSlots, key = { "slot:${it.name.lowercase()}" }) { slot ->
                        when (slot) {
                            BrowserSlot.VIBE -> VibeSlotRow(
                                focused = focusedSlot == BrowserSlot.VIBE,
                                label = vibes.getOrElse(currentVibeIndex) { "Chill" },
                                count = presets.size,
                            )
                            BrowserSlot.SHUFFLE -> ChipsSlotRow(
                                focused = focusedSlot == BrowserSlot.SHUFFLE,
                                label = "Shuffle",
                                options = SHUFFLE_LABELS,
                                selectedIndex = shuffleModeIndex,
                            )
                            BrowserSlot.DURATION -> ChipsSlotRow(
                                focused = focusedSlot == BrowserSlot.DURATION,
                                label = "Duration",
                                options = DURATION_LABELS,
                                selectedIndex = VibeBrowserState.SHUFFLE_DURATIONS
                                    .indexOf(shuffleDuration).coerceAtLeast(0),
                            )
                            BrowserSlot.SETTINGS -> SettingsSlotRow(
                                focused = focusedSlot == BrowserSlot.SETTINGS,
                            )
                        }
                    }

                    item(key = "presets-header", contentType = "header") {
                        Text(
                            text = "PRESETS (${presets.size})",
                            color = LabelColor,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier
                                .height(PresetsHeaderHeight)
                                .padding(start = 12.dp),
                        )
                    }

                    items(
                        items = presets,
                        key = { "preset:${it.id}" },
                        contentType = { "preset" },
                    ) { preset ->
                        PresetListItem(
                            name = preset.name,
                            isCurrent = preset.id == currentPresetId,
                            isFocused = preset.id == focusedPresetId,
                            isFavorite = preset.id in favorites || preset.name in favorites,
                            holdActive = holdPresetId == preset.id,
                            holdCommitted = holdCommitted && holdPresetId == preset.id,
                        )
                    }
                }

                Spacer(modifier = Modifier.height(BrowserLayout.FooterGapDp.dp))

                // Constant-height footer: a notice REPLACES the hint; never adds a line.
                val footerText = if (notice.isNotEmpty()) {
                    notice
                } else if (focusedSlot == null) {
                    "OK Play \u00B7 Hold OK \u2665 \u00B7 BACK"
                } else {
                    "\u25B2\u25BC Move \u00B7 \u25C0\u25B6 Change \u00B7 OK Select"
                }
                Text(
                    text = footerText,
                    color = if (notice.isNotEmpty()) AccentColor else Color(0xFF9AA0A8),
                    fontSize = 16.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.height(FooterHeight),
                )
            }
        }
    }
}

private val SHUFFLE_LABELS = listOf("Off", "Vibe", "All")
private val DURATION_LABELS = VibeBrowserState.SHUFFLE_DURATIONS.map { "${it}s" }

private fun itemIndexFor(
    target: FocusTarget,
    optionSlots: List<BrowserSlot>,
    presets: List<PresetEntry>,
): Int? = when (target) {
    is FocusTarget.Slot -> optionSlots.indexOf(target.slot).takeIf { it >= 0 }
    is FocusTarget.Preset -> {
        val idx = presets.indexOfFirst { it.id == target.id }
        if (idx < 0) null else optionSlots.size + 1 + idx
    }
}

private fun rowHeightPxFor(
    index: Int,
    presetStartIndex: Int,
    presetRowPx: Float,
    settingRowPx: Float,
    presetsHeaderPx: Float,
): Float = when {
    index < presetStartIndex - 1 -> settingRowPx
    index == presetStartIndex - 1 -> presetsHeaderPx
    else -> presetRowPx
}

@Composable
private fun VibeSlotRow(focused: Boolean, label: String, count: Int) {
    SlotRow(focused = focused, label = "Vibe") {
        Text(
            text = "\u25C0 $label (${count.coerceAtLeast(0)}) \u25B6",
            color = Color.White,
            fontSize = 16.sp,
            fontWeight = FontWeight.Medium,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ChipsSlotRow(focused: Boolean, label: String, options: List<String>, selectedIndex: Int) {
    SlotRow(focused = focused, label = label) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            options.forEachIndexed { index, text ->
                OptionChip(text = text, selected = index == selectedIndex, focused = focused)
            }
        }
    }
}

@Composable
private fun SettingsSlotRow(focused: Boolean) {
    SlotRow(focused = focused, label = "\u2699 Settings") {
        Text(
            text = "Open \u25B6",
            color = if (focused) Color.White else LabelColor,
            fontSize = 16.sp,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun SlotRow(
    focused: Boolean,
    label: String,
    control: @Composable () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .height(SettingRowHeight)
            .background(
                if (focused) FocusedRowBg else Color.Transparent,
                RoundedCornerShape(6.dp),
            )
            .then(
                if (focused) Modifier.border(2.dp, AccentColor, RoundedCornerShape(6.dp))
                else Modifier
            )
            .padding(horizontal = 10.dp),
    ) {
        Text(
            text = label,
            color = if (focused) AccentColor else LabelColor,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.width(112.dp),
        )
        Box(modifier = Modifier.weight(1f)) { control() }
    }
}

@Composable
private fun OptionChip(text: String, selected: Boolean, focused: Boolean) {
    val bg = if (selected) AccentColor.copy(alpha = 0.25f) else Color.Transparent
    val borderColor = when {
        selected && focused -> AccentColor
        selected -> AccentColor.copy(alpha = 0.5f)
        else -> Color(0xFF444444)
    }
    val textColor = when {
        selected -> Color.White
        else -> LabelColor
    }
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .background(bg, RoundedCornerShape(6.dp))
            .border(1.dp, borderColor, RoundedCornerShape(6.dp))
            .padding(horizontal = 9.dp, vertical = 4.dp),
    ) {
        Text(
            text = text,
            color = textColor,
            fontSize = 16.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun PresetListItem(
    name: String,
    isCurrent: Boolean,
    isFocused: Boolean,
    isFavorite: Boolean,
    holdActive: Boolean,
    holdCommitted: Boolean,
) {
    val textColor = when {
        isFocused -> Color.White
        isCurrent -> AccentColor
        else -> Color(0xFFDDDDDD)
    }
    val bg = when {
        isFocused -> FocusedRowBg
        isCurrent -> Color(0x1A4AE2E2)
        else -> Color.Transparent
    }
    val borderColor = if (isFocused) AccentColor else Color.Transparent
    val indicator = when {
        isCurrent -> "\u25B6 " // ▶ now playing
        isFocused -> "\u25C6 " // ◆ cursor
        else -> "  "
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .height(PresetRowHeight)
            .background(bg, RoundedCornerShape(6.dp))
            .border(2.dp, borderColor, RoundedCornerShape(6.dp))
            .padding(horizontal = 10.dp),
    ) {
        Text(
            text = indicator,
            color = AccentColor,
            fontSize = 16.sp,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            softWrap = false,
        )
        Text(
            text = name,
            color = textColor,
            fontSize = 16.sp,
            fontWeight = if (isFocused) FontWeight.Bold else FontWeight.Normal,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (holdActive) {
            HoldRing(committed = holdCommitted)
            Spacer(modifier = Modifier.width(8.dp))
        }
        if (isFavorite) {
            Text(
                text = "\u2665",
                color = SpinVizPalette.Heart,
                fontSize = 16.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

/**
 * Filling ring for long-press favorite; completes at the 750 ms threshold.
 * The ring is only composed while a hold is active, so it starts at 0 and
 * fills linearly; once the favorite commits it snaps to a full ring.
 */
@Composable
private fun HoldRing(committed: Boolean) {
    val progress = remember { Animatable(0f) }
    LaunchedEffect(committed) {
        if (committed) {
            progress.snapTo(1f)
        } else {
            progress.snapTo(0f)
            progress.animateTo(
                targetValue = 1f,
                animationSpec = tween(
                    durationMillis = com.sendspin.tv.nav.RemoteNavModel.LONG_PRESS_MS.toInt(),
                    easing = LinearEasing,
                ),
            )
        }
    }
    Canvas(modifier = Modifier.size(22.dp)) {
        val stroke = 3.dp.toPx()
        drawArc(
            color = Color(0x44FFFFFF),
            startAngle = -90f,
            sweepAngle = 360f,
            useCenter = false,
            style = Stroke(width = stroke),
        )
        drawArc(
            color = SpinVizPalette.Heart,
            startAngle = -90f,
            sweepAngle = 360f * progress.value,
            useCenter = false,
            style = Stroke(width = stroke),
        )
    }
}
