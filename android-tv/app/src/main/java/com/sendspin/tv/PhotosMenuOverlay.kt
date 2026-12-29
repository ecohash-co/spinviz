package com.sendspin.tv

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sendspin.tv.display.DisplayMode
import com.sendspin.tv.display.PhotoLibraryCopy
import com.sendspin.tv.nav.RemoteNavModel
import com.sendspin.tv.theme.SpinVizPalette

private val AccentColor = SpinVizPalette.Accent
private val PanelBg = Color(0xCC000000)
private val LabelColor = Color(0xFFAAAAAA)
private val FocusedRowBg = Color(0x33FFFFFF)

/**
 * Photo-library quick menu shown in [DisplayMode.PHOTOS] instead of the
 * vibe/preset browser. Reachable via long-OK / MENU (same as the vibe browser
 * in Live Visualizer mode).
 *
 * Rows (see [RemoteNavModel]):
 *   0 Channel · 1 Display mode · 2 Host URL · 3 Full Settings
 */
@Composable
fun PhotosMenuOverlay(
    visible: Boolean,
    channelName: String,
    channelId: String,
    channelCount: Int,
    channelsLoading: Boolean,
    displayMode: DisplayMode,
    hostUrl: String,
    focusedRow: Int,
    /** Non-null when the channel list failed; UI shows family copy, not the raw error. */
    channelsError: String? = null,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn() + slideInHorizontally { -it },
        exit = fadeOut() + slideOutHorizontally { -it },
        modifier = modifier,
    ) {
        Box(
            modifier = Modifier
                .width(440.dp)
                .fillMaxHeight()
                .background(PanelBg, RoundedCornerShape(topEnd = 12.dp, bottomEnd = 12.dp))
                .padding(20.dp),
        ) {
            Column {
                Text(
                    text = "ART & PHOTOS",
                    color = Color.White,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                )
                Text(
                    text = "Photo library",
                    color = LabelColor,
                    fontSize = 16.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(top = 4.dp, bottom = 20.dp),
                )

                PhotosMenuRow(
                    label = "Channel",
                    focused = focusedRow == RemoteNavModel.PHOTOS_ROW_CHANNEL,
                ) {
                    val value = when {
                        hostUrl.isBlank() -> "—"
                        channelsLoading -> "Loading…"
                        !channelsError.isNullOrBlank() -> "Couldn't load channels"
                        channelCount <= 0 -> channelId.ifBlank { "—" }
                        else -> {
                            val label = channelName.ifBlank { channelId }
                            if (channelCount > 1) "$label  (${/* index unknown here */channelCount} ch)"
                            else label
                        }
                    }
                    SelectorValue(value = value, showArrows = channelCount > 1 && !channelsLoading)
                    val channelHint = when {
                        hostUrl.isBlank() -> PhotoLibraryCopy.NOT_CONFIGURED
                        !channelsError.isNullOrBlank() -> PhotoLibraryCopy.UNREACHABLE
                        else -> null
                    }
                    if (channelHint != null) {
                        Text(
                            text = channelHint,
                            color = LabelColor,
                            fontSize = 16.sp,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                PhotosMenuRow(
                    label = "Display mode",
                    focused = focusedRow == RemoteNavModel.PHOTOS_ROW_MODE,
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DisplayMode.entries.forEach { mode ->
                            OptionChip(
                                text = mode.label,
                                selected = mode == displayMode,
                                focused = focusedRow == RemoteNavModel.PHOTOS_ROW_MODE,
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                PhotosMenuRow(
                    label = "Photo server",
                    focused = focusedRow == RemoteNavModel.PHOTOS_ROW_URL,
                ) {
                    Text(
                        text = hostUrl.ifBlank { "Not set — Settings → Advanced" },
                        color = Color.White,
                        fontSize = 16.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 2,
                    )
                    Text(
                        text = "Edit in Settings → Advanced",
                        color = LabelColor,
                        fontSize = 16.sp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                val settingsFocused = focusedRow == RemoteNavModel.PHOTOS_ROW_SETTINGS
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            if (settingsFocused) Color(0x334AE2E2) else Color.Transparent,
                            RoundedCornerShape(6.dp),
                        )
                        .border(
                            2.dp,
                            if (settingsFocused) AccentColor else Color.Transparent,
                            RoundedCornerShape(6.dp),
                        )
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    Text(
                        text = "⚙  Full Settings",
                        color = if (settingsFocused) Color.White else Color(0xFFB0B4BA),
                        fontSize = 16.sp,
                        fontWeight = if (settingsFocused) FontWeight.Bold else FontWeight.Normal,
                        fontFamily = FontFamily.Monospace,
                    )
                }

                Spacer(modifier = Modifier.weight(1f))

                Text(
                    text = "◀▶ change  |  ▲▼ move  |  OK select  |  BACK close",
                    color = Color(0xFF8A8F97),
                    fontSize = 16.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
    }
}

@Composable
private fun PhotosMenuRow(
    label: String,
    focused: Boolean,
    content: @Composable () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (focused) Modifier.background(FocusedRowBg, RoundedCornerShape(8.dp))
                else Modifier,
            )
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Text(
            text = label,
            color = if (focused) AccentColor else LabelColor,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.padding(bottom = 4.dp),
        )
        content()
    }
}

@Composable
private fun SelectorValue(value: String, showArrows: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (showArrows) {
            Text(text = "◀ ", color = AccentColor, fontSize = 16.sp, fontFamily = FontFamily.Monospace)
        }
        Text(
            text = value,
            color = Color.White,
            fontSize = 16.sp,
            fontWeight = FontWeight.Medium,
            fontFamily = FontFamily.Monospace,
        )
        if (showArrows) {
            Text(text = " ▶", color = AccentColor, fontSize = 16.sp, fontFamily = FontFamily.Monospace)
        }
    }
}

@Composable
private fun OptionChip(text: String, selected: Boolean, focused: Boolean) {
    val bg = when {
        selected -> AccentColor.copy(alpha = 0.25f)
        else -> Color.Transparent
    }
    val borderColor = when {
        selected && focused -> AccentColor
        selected -> AccentColor.copy(alpha = 0.5f)
        else -> Color(0xFF444444)
    }
    val textColor = if (selected) Color.White else LabelColor
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .background(bg, RoundedCornerShape(6.dp))
            .border(1.dp, borderColor, RoundedCornerShape(6.dp))
            .padding(horizontal = 10.dp, vertical = 4.dp),
    ) {
        Text(
            text = text,
            color = textColor,
            fontSize = 16.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            fontFamily = FontFamily.Monospace,
        )
    }
}
