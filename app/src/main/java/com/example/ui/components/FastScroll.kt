package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private const val MIN_ROWS = 50
private val THUMB_HEIGHT = 52.dp

/**
 * A long list with a handle on the right edge: drag it to move through thousands of rows, with a bubble
 * saying where you are. A button appears to go back to the [backKey] row when it is out of sight.
 */
@Composable
internal fun FastScrollBox(
    listState: LazyListState,
    label: (key: Any) -> String?,
    backLabel: String?,
    backKey: Any,
    onBack: () -> Unit,
    list: @Composable () -> Unit
) {
    val scope = rememberCoroutineScope()
    var height by remember { mutableIntStateOf(0) }
    var dragging by remember { mutableStateOf(false) }
    var dragTop by remember { mutableFloatStateOf(0f) }
    val thumbPx = with(LocalDensity.current) { THUMB_HEIGHT.toPx() }
    val track = (height - thumbPx).coerceAtLeast(1f)
    val long by remember(listState) { derivedStateOf { listState.layoutInfo.totalItemsCount > MIN_ROWS } }
    val backVisible by remember(listState, backKey) {
        derivedStateOf { listState.layoutInfo.visibleItemsInfo.let { rows -> rows.isNotEmpty() && rows.none { it.key == backKey } } }
    }

    Box(Modifier.fillMaxSize().onSizeChanged { height = it.height }) {
        list()
        if (long) {
            val top by remember(track) {
                derivedStateOf {
                    val rows = listState.layoutInfo.totalItemsCount - listState.layoutInfo.visibleItemsInfo.size
                    if (dragging) dragTop else (listState.firstVisibleItemIndex.toFloat() / rows.coerceAtLeast(1)).coerceIn(0f, 1f) * track
                }
            }
            Row(
                modifier = Modifier.align(Alignment.TopEnd).offset { IntOffset(0, top.roundToInt()) },
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (dragging) {
                    val here = listState.layoutInfo.visibleItemsInfo.firstNotNullOfOrNull { label(it.key) }
                    if (here != null) Surface(color = MaterialTheme.colorScheme.primary, shape = CircleShape, shadowElevation = 4.dp) {
                        Text(here, Modifier.padding(horizontal = 16.dp, vertical = 10.dp), fontWeight = FontWeight.Bold)
                    }
                }
                Box(
                    modifier = Modifier
                        .size(width = 28.dp, height = THUMB_HEIGHT)
                        .testTag("fast_scroll")
                        .pointerInput(track) {
                            detectVerticalDragGestures(
                                onDragStart = { dragTop = top; dragging = true },
                                onDragEnd = { dragging = false },
                                onDragCancel = { dragging = false }
                            ) { change, by ->
                                change.consume()
                                dragTop = (dragTop + by).coerceIn(0f, track)
                                val rows = listState.layoutInfo.totalItemsCount - listState.layoutInfo.visibleItemsInfo.size
                                val row = (dragTop / track * rows).roundToInt().coerceAtLeast(0)
                                scope.launch { listState.scrollToItem(row) }
                            }
                        },
                    contentAlignment = Alignment.CenterEnd
                ) {
                    Box(
                        Modifier.padding(end = 4.dp).width(6.dp).fillMaxHeight()
                            .background(
                                if (dragging) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline.copy(alpha = 0.6f),
                                CircleShape
                            )
                    )
                }
            }
        }
        AnimatedVisibility(
            visible = long && backVisible && backLabel != null && !dragging,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp)
        ) {
            FilledTonalButton(onClick = onBack, elevation = ButtonDefaults.filledTonalButtonElevation(defaultElevation = 4.dp)) {
                Text(backLabel.orEmpty())
            }
        }
    }
}
