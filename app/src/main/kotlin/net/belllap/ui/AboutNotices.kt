package net.belllap.ui

import androidx.compose.foundation.clickable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.sp

/** Where the CC BY attribution for the bell head's FSD50K training clips lives (F50e). */
const val BELL_ATTRIBUTION_URL = "https://github.com/surpdeh/BellLap/blob/main/ml/bell/ATTRIBUTION.md"

/** Licence notices for the bundled models. The FSD50K clips are CC BY 3.0, which needs the attribution list linked. */
@Composable
fun AboutNotices() {
    val uriHandler = LocalUriHandler.current
    Text("Bell model: YAMNet (Apache-2.0).", color = Color.Black, fontSize = 12.sp)
    Text(
        "Bell training sounds: FSD50K clips, CC BY 3.0 (attribution list)",
        color = MaterialTheme.colorScheme.primary,
        fontSize = 12.sp,
        textDecoration = TextDecoration.Underline,
        modifier = Modifier
            .clickable { uriHandler.openUri(BELL_ATTRIBUTION_URL) }
            .testTag(TestTags.BELL_ATTRIBUTION_LINK),
    )
}
