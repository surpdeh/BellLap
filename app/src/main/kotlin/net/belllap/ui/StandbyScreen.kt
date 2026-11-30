package net.belllap.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.belllap.core.statemachine.State
import net.belllap.session.BellStatus

internal val BellAmber = Color(0xFFFFB300)
private val ChipRed = Color(0xFFB71C1C)
private val ChipNeutral = Color(0xFFE0E0E0)
private val NoticeRed = Color(0xFFFF8A80)

/**
 * STANDBY and the modes after it until the camera screens exist (F13, F16, F17). Black, because the default
 * standby is dimmed and kept on. The big "Bell now" button arms by hand and is always there in STANDBY, and
 * "Record now" starts an acquisition by hand in ARMED (F17). [notice] shows why a recording did not start.
 * [onReview] opens review (F19) beside the running session, in every mode.
 */
@Composable
fun StandbyScreen(
    state: State,
    bell: BellStatus,
    onBellNow: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
    onRecordNow: () -> Unit = {},
    notice: String? = null,
    onReview: (() -> Unit)? = null,
) {
    val inner = if (state is State.Review) state.underlying else state
    // Stop ends the session, so in ARMED and ACQUISITION (a finish may be on the way) it asks first. In
    // STANDBY nothing is recorded yet. ARMING lasts seconds, has recorded nothing and is where a false bell
    // is cancelled, so it acts at once too.
    val confirmStop = inner == State.Armed || inner is State.Acquisition
    var askStop by rememberSaveable { mutableStateOf(false) }
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .testTag(TestTags.STANDBY_SCREEN),
    ) {
        ModeChip(
            mode = modeName(state),
            modifier = Modifier
                .align(Alignment.TopStart)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(16.dp),
        )
        Column(
            modifier = Modifier.align(Alignment.Center).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            if (inner == State.Standby) {
                Button(
                    onClick = onBellNow,
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(containerColor = BellAmber, contentColor = Color.Black),
                    modifier = Modifier.size(BELL_BUTTON_DP.dp).testTag(TestTags.BELL_NOW_BUTTON),
                ) {
                    Text("Bell now", fontSize = 32.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                }
            }
            if (inner == State.Armed) {
                OutlinedButton(onClick = onRecordNow, modifier = Modifier.testTag(TestTags.RECORD_NOW_BUTTON)) {
                    Text("Record now", color = Color.White, fontSize = 24.sp)
                }
            }
            notice?.let {
                Text(
                    text = it,
                    color = NoticeRed,
                    style = MaterialTheme.typography.bodyLarge,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.testTag(TestTags.RECORD_NOTICE),
                )
            }
            Text(
                text = statusLine(inner, bell),
                color = Color.White.copy(alpha = 0.75f),
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center,
                modifier = Modifier.testTag(TestTags.BELL_STATUS),
            )
        }
        if (onReview != null) {
            OutlinedButton(
                onClick = onReview,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(16.dp)
                    .testTag(TestTags.REVIEW_BUTTON),
            ) { Text("Review", color = Color.White) }
        }
        OutlinedButton(
            onClick = { if (confirmStop) askStop = true else onStop() },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(24.dp)
                .testTag(TestTags.STOP_BUTTON),
        ) { Text("Stop", color = Color.White) }
        if (askStop && confirmStop) {
            val copy = stopDialogCopy(inner)
            AlertDialog(
                onDismissRequest = { askStop = false },
                title = { Text(copy.title) },
                text = { Text(copy.body) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            askStop = false
                            onStop()
                        },
                        modifier = Modifier.testTag(TestTags.STOP_CONFIRM_BUTTON),
                    ) { Text(copy.confirm) }
                },
                dismissButton = {
                    TextButton(
                        onClick = { askStop = false },
                        modifier = Modifier.testTag(TestTags.STOP_DISMISS_BUTTON),
                    ) { Text("Keep going") }
                },
                modifier = Modifier.testTag(TestTags.STOP_DIALOG),
            )
        }
    }
}

internal data class StopDialogCopy(val title: String, val body: String, val confirm: String)

/**
 * What Stop does depends on the mode: in ACQUISITION it ends the recording (saved with its sidecar) and returns
 * to ARMED; in ARMED it ends the session.
 */
internal fun stopDialogCopy(state: State): StopDialogCopy = when (state) {
    is State.Acquisition -> StopDialogCopy(
        title = "Stop recording?",
        body = "The finish is being recorded. Stopping ends the recording, saves it and returns to armed.",
        confirm = "Stop recording",
    )
    else -> StopDialogCopy(
        title = "Stop the session?",
        body = "A finish may be on the way. Stopping ends the session.",
        confirm = "Stop session",
    )
}

internal data class ModeChipColors(val container: Color, val content: Color)

/** Chip colours by mode: STANDBY neutral, ARMING and ARMED amber, ACQUISITION red. Text keeps >= 4.5:1. */
internal fun modeChipColors(mode: String): ModeChipColors = when (mode) {
    "ARMING", "ARMED" -> ModeChipColors(BellAmber, Color.Black)
    "ACQUISITION" -> ModeChipColors(ChipRed, Color.White)
    else -> ModeChipColors(ChipNeutral, Color.Black)
}

/** WCAG 2.x contrast ratio of two opaque colours. */
internal fun contrastRatio(a: Color, b: Color): Double {
    val la = a.luminance().toDouble()
    val lb = b.luminance().toDouble()
    return (maxOf(la, lb) + LUMINANCE_OFFSET) / (minOf(la, lb) + LUMINANCE_OFFSET)
}

@Composable
private fun ModeChip(mode: String, modifier: Modifier = Modifier) {
    val colors = modeChipColors(mode)
    Box(
        modifier = modifier
            .background(colors.container, RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .testTag(TestTags.STATUS_OVERLAY),
    ) {
        Text(
            text = mode,
            color = colors.content,
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.testTag(TestTags.STATUS_MODE),
        )
    }
}

private const val BELL_BUTTON_DP = 220
private const val LUMINANCE_OFFSET = 0.05

fun modeName(state: State): String = when (state) {
    State.Setup -> "SETUP"
    State.Standby -> "STANDBY"
    State.Arming -> "ARMING"
    State.Armed -> "ARMED"
    is State.Acquisition -> "ACQUISITION"
    is State.Review -> "REVIEW"
}

internal fun statusLine(state: State, bell: BellStatus): String = when {
    state == State.Arming -> "Bell lap! Arming the camera."
    state == State.Armed -> "Armed. Waiting for the chequered flag."
    state is State.Acquisition -> "Recording the finish."
    state != State.Standby -> ""
    bell.error != null -> "Bell detection stopped: ${bell.error}. Use Bell now."
    !bell.listening -> "Bell detection is off. Use Bell now."
    else -> buildString {
        append("Listening for the bell (${sensitivityLabel(bell.sensitivity)} sensitivity")
        if (bell.classifier == "stage0-only") append(", no model: spectral gate only")
        append(")")
    }
}
