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
import androidx.compose.material.icons.filled.MusicNote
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
import com.sendspin.core.ha.QueueItem
import com.sendspin.core.ha.QueueSnapshot
import com.sendspin.tv.theme.SpinVizPalette

private val PanelScrim = Color(0xE6000000)

private fun mmss(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    val m = s / 60
    val sec = s % 60
    return String.format("%d:%02d", m, sec)
}

/**
 * 10-ft queue view (from `music_assistant.get_queue`). Shows the active queue
 * with the current track highlighted and the list scrollable. View-only: MA
 * exposes no play-queue-index service over the HA REST API, so tapping a row is
 * a no-op for now (lights up if/when MA adds the service).
 *
 * Row taxonomy (owned by MainActivity): row 0 = tab bar, rows 1..N = queue items.
 */
@Composable
fun QueueOverlay(
    visible: Boolean,
    queue: QueueSnapshot?,
    loading: Boolean,
    focusedRow: Int,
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

            when {
                !configured -> Text(
                    "Connect Home Assistant in Settings to see the queue.",
                    color = SpinVizPalette.Cloud,
                    fontSize = 15.sp,
                )
                loading && queue == null -> Text(
                    "Loading queue…",
                    color = SpinVizPalette.Cloud,
                    fontSize = 16.sp,
                )
                queue == null || queue.items.isEmpty() -> Text(
                    "Queue is empty.",
                    color = SpinVizPalette.Cloud,
                    fontSize = 16.sp,
                )
                else -> {
                    // MA-over-HA-REST exposes only current + next, not the full
                    // list, so this is an "Up Next" preview — label it honestly
                    // and surface the server's total queue length.
                    Text(
                        "Up Next",
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val subtitle = buildString {
                        queue.queueName?.let { append(it) }
                        if (queue.totalItems > 0) {
                            if (isNotEmpty()) append(" · ")
                            append("${queue.totalItems} in queue")
                        }
                    }
                    if (subtitle.isNotBlank()) {
                        Text(
                            subtitle,
                            color = SpinVizPalette.Cloud,
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 2.dp, bottom = 8.dp),
                        )
                    } else {
                        Spacer(Modifier.height(8.dp))
                    }
                    val listState = rememberLazyListState()
                    LaunchedEffect(focusedRow) {
                        if (focusedRow >= 1) {
                            listState.animateScrollToItem((focusedRow - 1).coerceAtLeast(0))
                        }
                    }
                    LaunchedEffect(queue.currentIndex) {
                        if (queue.currentIndex >= 0) {
                            listState.animateScrollToItem(queue.currentIndex)
                        }
                    }
                    LazyColumn(
                        state = listState,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        itemsIndexed(queue.items) { index, item ->
                            QueueRow(
                                item = item,
                                isCurrent = index == queue.currentIndex,
                                focused = focusedRow == index + 1,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QueueRow(item: QueueItem, isCurrent: Boolean, focused: Boolean) {
    val ring = if (focused) SpinVizPalette.Accent else Color.Transparent
    val bg = when {
        focused -> Color.White.copy(alpha = 0.12f)
        isCurrent -> SpinVizPalette.Accent.copy(alpha = 0.12f)
        else -> Color.White.copy(alpha = 0.04f)
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .background(bg, RoundedCornerShape(10.dp))
            .border(2.dp, ring, RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.size(28.dp),
        ) {
            if (isCurrent) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.VolumeUp,
                    contentDescription = "Now playing",
                    tint = SpinVizPalette.Accent,
                    modifier = Modifier.size(20.dp),
                )
            } else {
                Icon(
                    imageVector = Icons.Filled.MusicNote,
                    contentDescription = null,
                    tint = SpinVizPalette.Cloud.copy(alpha = 0.6f),
                    modifier = Modifier.size(16.dp),
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.title,
                color = if (isCurrent) SpinVizPalette.Accent else Color.White,
                fontSize = 16.sp,
                fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            item.artist?.takeIf { it.isNotBlank() }?.let {
                Text(
                    text = it,
                    color = SpinVizPalette.Cloud,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 1.dp),
                )
            }
        }
        if (item.durationMs > 0) {
            Spacer(Modifier.width(8.dp))
            Text(
                text = mmss(item.durationMs),
                color = SpinVizPalette.Cloud,
                fontSize = 12.sp,
            )
        }
    }
}
