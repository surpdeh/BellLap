package net.belllap.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import net.belllap.core.model.CaptureSettings
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AboutNoticesTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun tappingTheFsd50kNoticeOpensTheAttributionList() {
        val opened = mutableListOf<String>()
        val uriHandler = object : UriHandler {
            override fun openUri(uri: String) {
                opened += uri
            }
        }
        composeRule.setContent {
            CompositionLocalProvider(LocalUriHandler provides uriHandler) {
                SettingsOverlay(CaptureSettings(), capabilities = null, onChange = {})
            }
        }
        composeRule.onNodeWithTag(TestTags.BELL_ATTRIBUTION_LINK).performScrollTo().performClick()
        assertEquals(listOf("https://github.com/surpdeh/BellLap/blob/main/ml/bell/ATTRIBUTION.md"), opened)
    }
}
