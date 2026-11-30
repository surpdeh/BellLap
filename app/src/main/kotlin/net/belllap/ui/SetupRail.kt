package net.belllap.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/** How a rail slot looks. [Shutter] is the round main action. [Highlighted] is the step the user must take next. */
internal enum class RailStyle { Side, Highlighted, Shutter }

/** One button of the Setup rail. The rail lays the slots out in list order, so the shutter keeps its place per mode. */
internal data class RailSlot(
    val label: String,
    val tag: String,
    val onClick: () -> Unit,
    val enabled: Boolean = true,
    val style: RailStyle = RailStyle.Side,
)

/** Thickness of the rail without the system insets: the width in landscape, the height in portrait. */
internal val RAIL_THICKNESS = 96.dp
private const val RAIL_SLOTS = 4
private val RAIL_PADDING = 12.dp
private val SLOT_WIDTH = 72.dp
private val SLOT_HEIGHT = 44.dp
private val SHUTTER_SIZE = 72.dp
private val SLOT_GAP = 12.dp
private val RailBackground = Color.Black.copy(alpha = 0.55f)

/**
 * The rail along the right edge in landscape and the bottom edge in portrait, over the camera image. Every
 * mode fills the same slots, so the main action stays where the thumb expects it.
 */
@Composable
internal fun SetupRail(slots: List<RailSlot>, landscape: Boolean, modifier: Modifier = Modifier) {
    val panel = modifier
        .then(if (landscape) Modifier.fillMaxHeight() else Modifier.fillMaxWidth())
        .background(RailBackground)
        .windowInsetsPadding(WindowInsets.safeDrawing)
        .padding(RAIL_PADDING)
    if (landscape) {
        Column(
            modifier = panel,
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(SLOT_GAP, Alignment.CenterVertically),
        ) { RailSlots(slots) }
    } else {
        Row(
            modifier = panel,
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) { RailSlots(slots) }
    }
}

/** Always lays out [RAIL_SLOTS] cells, so a slot that comes and goes (Clear, Review) moves nothing else. */
@Composable
private fun RailSlots(slots: List<RailSlot>) {
    slots.forEach { RailButton(it) }
    repeat(RAIL_SLOTS - slots.size) { Spacer(Modifier.slotSize()) }
}

@Composable
private fun RailButton(slot: RailSlot) {
    val label: @Composable () -> Unit = {
        Text(slot.label, maxLines = 1, softWrap = false, textAlign = TextAlign.Center)
    }
    when (slot.style) {
        RailStyle.Shutter -> Button(
            onClick = slot.onClick,
            enabled = slot.enabled,
            shape = CircleShape,
            contentPadding = PaddingValues(0.dp),
            colors = ButtonDefaults.buttonColors(
                disabledContainerColor = Color.White.copy(alpha = 0.2f),
                disabledContentColor = Color.White.copy(alpha = 0.7f),
            ),
            border = BorderStroke(4.dp, Color.White.copy(alpha = if (slot.enabled) 1f else 0.4f)),
            modifier = Modifier.size(SHUTTER_SIZE).testTag(slot.tag),
            content = { label() },
        )
        RailStyle.Highlighted -> Button(
            onClick = slot.onClick,
            enabled = slot.enabled,
            shape = RoundedCornerShape(12.dp),
            contentPadding = PaddingValues(horizontal = 4.dp),
            colors = ButtonDefaults.buttonColors(containerColor = BellAmber, contentColor = Color.Black),
            border = BorderStroke(3.dp, Color.White),
            modifier = Modifier.slotSize().testTag(slot.tag),
            content = { label() },
        )
        RailStyle.Side -> Button(
            onClick = slot.onClick,
            enabled = slot.enabled,
            shape = RoundedCornerShape(12.dp),
            contentPadding = PaddingValues(horizontal = 4.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = Color.White.copy(alpha = 0.18f),
                contentColor = Color.White,
                disabledContainerColor = Color.White.copy(alpha = 0.08f),
                disabledContentColor = Color.White.copy(alpha = 0.5f),
            ),
            modifier = Modifier.slotSize().testTag(slot.tag),
            content = { label() },
        )
    }
}

private fun Modifier.slotSize() = width(SLOT_WIDTH).height(SLOT_HEIGHT)

/** The idle slots: Settings, Line, the Standby shutter, then Review when the host wires it. */
internal fun idleSlots(
    hasLine: Boolean,
    settingsOpen: Boolean,
    onSettings: () -> Unit,
    onLine: () -> Unit,
    onStandby: () -> Unit,
    onReview: (() -> Unit)?,
): List<RailSlot> = listOfNotNull(
    RailSlot(if (settingsOpen) "Close" else "Settings", TestTags.SETTINGS_BUTTON, onSettings),
    // Without a line no crossing is ever marked, so Line is the next step and gets the strong highlight.
    RailSlot("Line", TestTags.LINE_BUTTON, onLine, style = if (hasLine) RailStyle.Side else RailStyle.Highlighted),
    RailSlot("Standby", TestTags.STANDBY_BUTTON, onStandby, enabled = hasLine, style = RailStyle.Shutter),
    onReview?.let { RailSlot("Review", TestTags.REVIEW_BUTTON, it) },
)

/** The hint that sits next to the rail while Standby is disabled. */
@Composable
internal fun StandbyHint(modifier: Modifier = Modifier) {
    Text(
        text = "Set the finish line to unlock standby",
        color = Color.White,
        style = MaterialTheme.typography.bodyMedium,
        modifier = modifier
            .background(Color.Black.copy(alpha = 0.6f), MaterialTheme.shapes.small)
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .testTag(TestTags.STANDBY_HINT),
    )
}
