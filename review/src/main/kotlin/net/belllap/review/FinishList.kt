package net.belllap.review

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import net.belllap.core.model.placings
import net.belllap.core.model.placingsText

/** The ordered finish list of one acquisition (F20). Tapping a row opens the player on that finisher's frame. */
@Composable
fun FinishListScreen(
    state: ReviewState,
    onBack: () -> Unit,
    onShare: (String) -> Unit,
    onOpenPlacing: (markIndex: Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val placings = state.sidecar.placings()
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(12.dp)
            .testTag(ReviewTags.FINISH_LIST),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                "Finish list: ${state.sidecar.name}",
                color = Color.White,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
            OutlinedButton(onClick = onBack, modifier = Modifier.testTag(ReviewTags.FINISH_LIST_BACK)) {
                Text("Back", color = Color.White)
            }
        }
        if (placings.isEmpty()) {
            Text(
                "No finishers marked.",
                color = Color.White.copy(alpha = 0.75f),
                modifier = Modifier.testTag(ReviewTags.FINISH_LIST_EMPTY),
            )
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
            items(placings, key = { it.markIndex }) { p ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color.White.copy(alpha = 0.08f))
                        .clickable { onOpenPlacing(p.markIndex) }
                        .padding(12.dp)
                        .testTag(ReviewTags.PLACING_PREFIX + p.markIndex),
                ) {
                    Text("${p.place}", color = Color.White, style = MaterialTheme.typography.headlineSmall)
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            p.note.ifBlank { "Unknown" },
                            color = Color.White.copy(alpha = if (p.note.isBlank()) 0.6f else 1f),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            "Frame ${p.frameIndex + 1}",
                            color = Color.White.copy(alpha = 0.7f),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
        Button(
            onClick = { onShare(state.sidecar.placingsText()) },
            enabled = placings.isNotEmpty(),
            modifier = Modifier.fillMaxWidth().testTag(ReviewTags.FINISH_LIST_SHARE),
        ) { Text("Share list") }
    }
}

@Composable
internal fun NoteDialog(initial: String, title: String, onConfirm: (String) -> Unit, onDismiss: () -> Unit) {
    var note by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                note,
                { note = it },
                label = { Text("Who is this?") },
                singleLine = true,
                modifier = Modifier.testTag(ReviewTags.NOTE_FIELD),
            )
        },
        confirmButton = {
            Button(
                onClick = {
                    onConfirm(note)
                    onDismiss()
                },
                modifier = Modifier.testTag(ReviewTags.NOTE_CONFIRM),
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
