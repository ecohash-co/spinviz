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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Speaker
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sendspin.core.ha.MultiroomPlayer
import com.sendspin.tv.theme.SpinVizPalette

/** ~0xE6 black panel scrim so rows read at 10 ft over bright preset frames. */
private val PanelScrim = Color(0xE6000000)

/**
 * 10-ft speaker/group panel. Lists Music-Assistant players (this TV highlighted),
 * lets the user add/remove speakers to/from this TV's sync group and nudge each
 * one's volume. Family-readable, focus-navigable; matches the NowPlaying /
 * ConnectionStatus overlay aesthetic.
 *
 * Row taxonomy (owned by MainActivity): row 0 = tab bar, rows 1..N = players.
 * On a player row: CENTER toggles group membership, LEFT/RIGHT adjust volume.
 */
@Composable
fun SpeakerGroupOverlay(
    visible: Boolean,
    players: List<MultiroomPlayer>,
    focusedRow: Int,
    /** 0 = Speakers tab, 1 = Queue tab (tab bar is row 0). */
    selectedTab: Int,
    configured: Boolean,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn() + slideInHorizontally { -it / 2 },
        exit = fadeOut() + slideOutHorizontally { -it / 2 },
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier
                .fillMaxHeight()
                .width(420.dp)
                .background(PanelScrim, RoundedCornerShape(topEnd = 20.dp, bottomEnd = 20.dp))
                .padding(24.dp),
        ) {
            MultiroomTabBar(selectedTab = selectedTab, focused = focusedRow == 0)
            Spacer(Modifier.height(16.dp))

            if (!configured) {
                MultiroomNotConfigured()
                return@Column
            }

            if (players.isEmpty()) {
                Text(
                    "Looking for speakers…",
                    color = SpinVizPalette.Cloud,
                    fontSize = 16.sp,
                )
                return@Column
            }

            val listState = rememberLazyListState()
            LaunchedEffect(focusedRow) {
                if (focusedRow >= 1) {
                    listState.animateScrollToItem((focusedRow - 1).coerceAtLeast(0))
                }
            }
            LazyColumn(
                state = listState,
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                itemsIndexed(players) { index, player ->
                    SpeakerRow(
                        player = player,
                        focused = focusedRow == index + 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun SpeakerRow(player: MultiroomPlayer, focused: Boolean) {
    val ringColor = if (focused) SpinVizPalette.Accent else Color.Transparent
    val bg = when {
        focused -> Color.White.copy(alpha = 0.12f)
        player.isInGroup -> SpinVizPalette.Accent.copy(alpha = 0.10f)
        else -> Color.White.copy(alpha = 0.04f)
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .background(bg, RoundedCornerShape(12.dp))
            .border(2.dp, ringColor, RoundedCornerShape(12.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(40.dp)
                .background(
                    if (player.isInGroup) SpinVizPalette.Accent.copy(alpha = 0.2f)
                    else Color.White.copy(alpha = 0.08f),
                    CircleShape,
                ),
        ) {
            Icon(
                imageVector = if (player.isInGroup) Icons.Filled.Check else Icons.Filled.Speaker,
                contentDescription = null,
                tint = if (player.isInGroup) SpinVizPalette.Accent else SpinVizPalette.Cloud,
                modifier = Modifier.size(22.dp),
            )
        }
        Spacer(Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = player.displayName,
                    color = Color.White,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (player.isSelf) {
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "THIS TV",
                        color = SpinVizPalette.Night,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .background(SpinVizPalette.Accent, RoundedCornerShape(4.dp))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }
            val status = when {
                player.isInGroup && player.isPlaying -> "In group · playing"
                player.isInGroup -> "In group"
                player.state == "unavailable" -> "Offline"
                player.isPlaying -> "Playing"
                else -> "Available"
            }
            Text(
                text = status,
                color = if (player.isInGroup) SpinVizPalette.Accent.copy(alpha = 0.85f)
                else SpinVizPalette.Cloud,
                fontSize = 13.sp,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        // Volume readout — LEFT/RIGHT on this row adjusts it.
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.VolumeUp,
                contentDescription = null,
                tint = SpinVizPalette.Cloud,
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(4.dp))
            Text(
                text = "${(player.volume * 100).toInt()}%",
                color = SpinVizPalette.Cloud,
                fontSize = 13.sp,
            )
        }
    }
}

@Composable
private fun MultiroomNotConfigured() {
    Column {
        Text(
            "Multiroom isn't set up yet.",
            color = Color.White,
            fontSize = 18.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            "Open Settings → Multiroom to connect this TV to Home Assistant, " +
                "then you can group speakers and view the queue here.",
            color = SpinVizPalette.Cloud,
            fontSize = 14.sp,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}

/** Shared header for the multiroom panel: Speakers | Queue tabs. */
@Composable
fun MultiroomTabBar(selectedTab: Int, focused: Boolean) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MultiroomTab("Speakers", selected = selectedTab == 0, focused = focused && selectedTab == 0)
        MultiroomTab("Queue", selected = selectedTab == 1, focused = focused && selectedTab == 1)
    }
}

@Composable
private fun MultiroomTab(label: String, selected: Boolean, focused: Boolean) {
    val fg = if (selected) SpinVizPalette.Night else SpinVizPalette.Moon
    val bg = when {
        selected -> SpinVizPalette.Accent
        else -> Color.White.copy(alpha = 0.08f)
    }
    Text(
        text = label,
        color = fg,
        fontSize = 16.sp,
        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
        modifier = Modifier
            .background(bg, RoundedCornerShape(10.dp))
            .then(
                if (focused) Modifier.border(2.dp, SpinVizPalette.Moon, RoundedCornerShape(10.dp))
                else Modifier
            )
            .padding(horizontal = 16.dp, vertical = 8.dp),
    )
}
