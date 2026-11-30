package net.belllap

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.onNodeWithTag
import kotlinx.coroutines.runBlocking
import net.belllap.core.model.FinishLine
import net.belllap.core.model.NormPoint
import net.belllap.settings.SettingsRepository
import net.belllap.ui.TestTags

/**
 * Standby is disabled until a finish line is saved. Save one through the app's own [SettingsRepository] (the store
 * `MainActivity` reads), then wait for the Setup screen to unlock Standby. Seeding beats driving the editor by touch:
 * it does not depend on where the preview letterboxes the frame.
 */
fun AndroidComposeTestRule<*, MainActivity>.seedFinishLine() {
    val line = FinishLine(NormPoint(0.5f, 0.2f), NormPoint(0.5f, 0.8f))
    runBlocking { SettingsRepository(activity.settingsStore).update { it.copy(finishLine = line) } }
    waitUntil(SEED_TIMEOUT_MS) {
        runCatching { onNodeWithTag(TestTags.STANDBY_BUTTON).assertIsEnabled() }.isSuccess
    }
}

private const val SEED_TIMEOUT_MS = 10_000L
