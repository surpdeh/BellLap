package net.belllap.review

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import net.belllap.core.model.Vec2

private const val TICK_INSET = 0.2f
private const val SELECTED_TICK_DP = 4
private const val TICK_DP = 2
private const val PLAYHEAD_DP = 7
private const val DISABLED_ALPHA = 0.4f
private const val LANDSCAPE_CONTROLS_DP = 400

private val TrackColor = Color.White.copy(alpha = 0.25f)
private val TickColor = Color(0xFFFFB300)
private val SelectedColor = Color(0xFF40C4FF)
private val DeleteColor = Color(0xFFFF5252)
private val ButtonPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp)

/**
 * The review player (F19): [video] is the picture (the ExoPlayer surface, or a placeholder in tests), zoomed and
 * panned from [state]; below it (right of it in landscape) the scrubber with finisher ticks, the frame and finisher
 * steps and the mark edits. The top bar has the back arrow, the finish list and the Share menu.
 * While [editable] is false (the refinement pass still rewrites the sidecar) the mark edits are disabled, because an
 * edit would be overwritten. The note button edits the selected finisher's note and the finish list (F20) shows the
 * placings; [onShare] gets the list as text.
 */
@Composable
fun ReviewPlayerScreen(
    state: ReviewState,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    editable: Boolean = true,
    onShare: (cropped: Boolean) -> Unit = {},
    onShareList: (String) -> Unit = {},
    video: @Composable BoxScope.() -> Unit,
) {
    var listOpen by rememberSaveable { mutableStateOf(false) }
    var noting by remember { mutableStateOf(false) }
    // One handler for both levels: back closes the finish list first, then leaves the player.
    BackHandler { if (listOpen) listOpen = false else onClose() }
    if (listOpen) {
        FinishListScreen(
            state = state,
            onBack = { listOpen = false },
            onShare = onShareList,
            onOpenPlacing = {
                state.selectMark(it)
                listOpen = false
            },
            modifier = modifier,
        )
        return
    }
    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .testTag(ReviewTags.PLAYER_SCREEN),
    ) {
        val landscape = maxWidth > maxHeight
        val hasMark = editable && state.selected != null
        val controls: @Composable ColumnScope.() -> Unit = {
            StatusRow(state)
            Scrubber(state)
            TransportRow(state)
            MarkRow(
                state,
                editable,
                hasMark,
                onNote = { noting = true },
            )
            DeleteMarkButton(hasMark, state::deleteSelected)
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxSize()) {
            ReviewTopBar(
                title = state.sidecar.name,
                onBack = onClose,
                backTag = ReviewTags.CLOSE,
            ) {
                TextButton(
                    onClick = { listOpen = true },
                    modifier = Modifier.testTag(ReviewTags.FINISH_LIST_BUTTON),
                ) { Text("Finish list", color = Color.White, maxLines = 1) }
                ShareMenu(state.zoomPan.scale > 1f, onShare)
            }
            if (!editable) {
                Text(
                    "Processing finishers… marks can be edited when it finishes.",
                    color = Color.Yellow,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.testTag(ReviewTags.PROCESSING_PREFIX + state.sidecar.id),
                )
            }
            if (landscape) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.weight(1f)) {
                    ZoomableVideo(state, Modifier.weight(1f).fillMaxHeight(), video)
                    Column(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .width(LANDSCAPE_CONTROLS_DP.dp)
                            .fillMaxHeight()
                            .verticalScroll(rememberScrollState()),
                        content = controls,
                    )
                }
            } else {
                ZoomableVideo(state, Modifier.weight(1f).fillMaxWidth(), video)
                controls()
            }
        }
    }
    val selected = state.selected
    if (noting && editable && selected != null) {
        NoteDialog(
            initial = state.sidecar.crossings[selected].note,
            title = "Finisher ${selected + 1}",
            onConfirm = state::setNoteOfSelected,
            onDismiss = { noting = false },
        )
    }
}

@Composable
private fun MarkButton(label: String, enabled: Boolean, onClick: () -> Unit, tag: String, modifier: Modifier) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        contentPadding = ButtonPadding,
        modifier = modifier.testTag(tag),
    ) {
        Text(label, maxLines = 1, color = Color.White.copy(alpha = if (enabled) 1f else DISABLED_ALPHA))
    }
}

/** The frame and finisher steps; each label says what it steps. */
@Composable
private fun TransportRow(state: ReviewState) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        TransportButton("\u25C0 Finisher", state::previousFinisher, ReviewTags.PREVIOUS_FINISHER, Modifier.weight(1f))
        TransportButton("\u22121 frame", { state.step(-1) }, ReviewTags.STEP_BACK, Modifier.weight(1f))
        TransportButton("+1 frame", { state.step(1) }, ReviewTags.STEP_FORWARD, Modifier.weight(1f))
        TransportButton("Finisher \u25B6", state::nextFinisher, ReviewTags.NEXT_FINISHER, Modifier.weight(1f))
    }
}

@Composable
private fun TransportButton(label: String, onClick: () -> Unit, tag: String, modifier: Modifier) {
    Button(onClick = onClick, contentPadding = ButtonPadding, modifier = modifier.testTag(tag)) {
        Text(label, maxLines = 1)
    }
}

@Composable
private fun MarkRow(state: ReviewState, editable: Boolean, hasMark: Boolean, onNote: () -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        MarkButton("Add mark", editable, state::addMarkHere, ReviewTags.ADD_MARK, Modifier.weight(1f))
        MarkButton("Move here", hasMark, state::moveSelectedHere, ReviewTags.MOVE_MARK, Modifier.weight(1f))
        MarkButton("Note", hasMark, onNote, ReviewTags.NOTE_BUTTON, Modifier.weight(1f))
    }
}

/** Kept apart from the other mark edits, with a red outline, because it throws a mark away. */
@Composable
private fun DeleteMarkButton(enabled: Boolean, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        border = BorderStroke(1.dp, DeleteColor.copy(alpha = if (enabled) 1f else DISABLED_ALPHA)),
        contentPadding = ButtonPadding,
        modifier = Modifier.fillMaxWidth().testTag(ReviewTags.DELETE_MARK),
    ) {
        Text("Delete mark", maxLines = 1, color = DeleteColor.copy(alpha = if (enabled) 1f else DISABLED_ALPHA))
    }
}

/** The Share action of the top bar: the whole frame, or the zoomed crop once the video is zoomed in. */
@Composable
private fun ShareMenu(canShareZoomed: Boolean, onShare: (cropped: Boolean) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { open = true }, modifier = Modifier.testTag(ReviewTags.SHARE_MENU)) {
            Text("Share", color = Color.White, maxLines = 1)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = { Text("Share frame") },
                onClick = {
                    open = false
                    onShare(false)
                },
                modifier = Modifier.testTag(ReviewTags.SHARE_FRAME),
            )
            DropdownMenuItem(
                text = { Text("Share zoomed") },
                enabled = canShareZoomed,
                onClick = {
                    open = false
                    onShare(true)
                },
                modifier = Modifier.testTag(ReviewTags.SHARE_CROP),
            )
        }
    }
}

/** Pinch zoom and pan. The gesture is read outside the graphicsLayer, so it sees untransformed coordinates. */
@Composable
private fun ZoomableVideo(state: ReviewState, modifier: Modifier, video: @Composable BoxScope.() -> Unit) {
    val zoom = state.zoomPan
    Box(
        modifier = modifier
            .clipToBounds()
            .background(Color.DarkGray.copy(alpha = 0.3f))
            .onSizeChanged { state.viewport = Vec2(it.width.toFloat(), it.height.toFloat()) }
            .pointerInput(state) {
                detectTransformGestures { centroid, pan, zoomFactor, _ ->
                    state.applyGesture(Vec2(centroid.x, centroid.y), Vec2(pan.x, pan.y), zoomFactor, state.viewport)
                }
            }
            .testTag(ReviewTags.ZOOM_AREA),
    ) {
        Box(
            modifier = Modifier.fillMaxSize().graphicsLayer {
                scaleX = zoom.scale
                scaleY = zoom.scale
                translationX = zoom.panX
                translationY = zoom.panY
            },
            content = video,
        )
    }
}

@Composable
private fun StatusRow(state: ReviewState) {
    val marks = state.sidecar.crossings.size
    val mark = state.selected?.let { "Mark ${it + 1} of $marks" } ?: "$marks marks"
    Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
        Text(
            "Frame ${state.frameIndex + 1} / ${state.lastIndex + 1}  $mark",
            color = Color.White,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.testTag(ReviewTags.FRAME_LABEL),
        )
        Text(
            "Zoom %.1fx".format(state.zoomPan.scale),
            color = Color.White.copy(alpha = 0.75f),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.testTag(ReviewTags.ZOOM_LABEL),
        )
    }
}

/** Tap or drag to seek; a tick per finisher mark, the selected one highlighted. */
@Composable
private fun Scrubber(state: ReviewState) {
    var width by remember { mutableStateOf(1f) }

    fun fraction(x: Float) = (x / width).coerceIn(0f, 1f)
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(40.dp)
            .onSizeChanged { width = it.width.toFloat().coerceAtLeast(1f) }
            .pointerInput(state) { detectTapGestures { state.scrubTo(fraction(it.x)) } }
            .pointerInput(state) {
                detectHorizontalDragGestures {
                        change,
                        _,
                    ->
                    state.scrubTo(fraction(change.position.x))
                }
            }
            .testTag(ReviewTags.SCRUBBER),
    ) {
        val mid = size.height / 2

        fun x(frame: Int) = size.width * frame / state.lastIndex
        drawLine(TrackColor, Offset(0f, mid), Offset(size.width, mid), strokeWidth = 4.dp.toPx())
        state.sidecar.crossings.indices.forEach { i ->
            val selected = i == state.selected
            drawLine(
                if (selected) SelectedColor else TickColor,
                Offset(x(state.markFrame(i)), if (selected) 0f else size.height * TICK_INSET),
                Offset(x(state.markFrame(i)), if (selected) size.height else size.height * (1 - TICK_INSET)),
                strokeWidth = (if (selected) SELECTED_TICK_DP else TICK_DP).dp.toPx(),
            )
        }
        drawCircle(Color.White, radius = PLAYHEAD_DP.dp.toPx(), center = Offset(x(state.frameIndex), mid))
    }
}
