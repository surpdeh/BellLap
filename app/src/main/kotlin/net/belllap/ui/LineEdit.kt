package net.belllap.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import net.belllap.core.model.FinishLine
import net.belllap.core.model.NormPoint

/** What one Auto detection found: the [line] (null when none) and the [message] shown as the edit-mode tip. */
data class DetectOutcome(val line: FinishLine?, val message: String)

/**
 * The finish-line edit mode of the Setup screen. [Editing] holds a [draft] that the overlay changes; nothing
 * reaches the stored line until Set. [tip] is the message from the last Auto detection, or null for the default.
 */
sealed interface LineEdit {
    data object Off : LineEdit

    data class Editing(val draft: FinishLine?, val tip: String? = null) : LineEdit
}

private const val DEFAULT_TIP = "Touch and drag to set the finish line"

/** Survives rotation and process death: `[editing, tip, startX, startY, endX, endY]`, with null parts absent. */
internal val LineEditSaver: Saver<LineEdit, Any> = listSaver(
    save = { edit ->
        when (edit) {
            LineEdit.Off -> listOf(false)
            is LineEdit.Editing -> {
                val d = edit.draft
                listOf(true, edit.tip, d?.start?.x, d?.start?.y, d?.end?.x, d?.end?.y)
            }
        }
    },
    restore = { saved ->
        if (saved[0] != true) {
            LineEdit.Off
        } else {
            val x0 = saved[2] as Float?
            val draft = if (x0 == null) {
                null
            } else {
                FinishLine(NormPoint(x0, saved[3] as Float), NormPoint(saved[4] as Float, saved[5] as Float))
            }
            LineEdit.Editing(draft, saved[1] as String?)
        }
    },
)

/** The only controls on screen while editing the line: the tip, Cancel, Auto, Clear and Set. */
@Composable
internal fun BoxScope.LineEditControls(
    edit: LineEdit.Editing,
    onSet: () -> Unit,
    onCancel: () -> Unit,
    onClear: () -> Unit,
    onAuto: () -> Unit,
) {
    Text(
        edit.tip ?: DEFAULT_TIP,
        color = Color.White,
        style = MaterialTheme.typography.labelLarge,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .align(Alignment.TopCenter)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(top = 16.dp, start = 96.dp, end = 96.dp)
            .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp)
            .testTag(TestTags.LINE_TIP),
    )
    Column(
        modifier = Modifier
            .align(Alignment.TopStart)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(start = 16.dp, top = 64.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Button(onClick = onCancel, modifier = Modifier.testTag(TestTags.LINE_CANCEL_BUTTON)) { Text("Cancel") }
        Button(onClick = onAuto, modifier = Modifier.testTag(TestTags.DETECT_BUTTON)) { Text("Auto") }
        if (edit.draft != null) {
            Button(onClick = onClear, modifier = Modifier.testTag(TestTags.LINE_CLEAR_BUTTON)) { Text("Clear") }
        }
    }
    Button(
        onClick = onSet,
        enabled = edit.draft != null,
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(24.dp)
            .testTag(TestTags.LINE_SET_BUTTON),
    ) { Text("Set") }
}
