package net.belllap.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import net.belllap.core.model.BellSensitivity
import net.belllap.core.model.CameraCapabilities
import net.belllap.core.model.CameraFacing
import net.belllap.core.model.CaptureSettings
import net.belllap.core.model.FinishLine
import net.belllap.core.model.Fps
import net.belllap.core.model.PreviewMapping
import net.belllap.core.model.Resolution
import net.belllap.core.model.SelfTestVerdict
import net.belllap.core.model.VolumeKeyAction
import net.belllap.session.SelfTestStatus

@Composable
fun SetupScreen(
    settings: CaptureSettings,
    capabilities: CameraCapabilities?,
    permission: PermissionUi,
    settingsOpen: Boolean,
    onSettingsOpenChange: (Boolean) -> Unit,
    onSettingsChange: (CaptureSettings) -> Unit,
    onFinishLineChange: (FinishLine?) -> Unit,
    onRequestPermissions: () -> Unit,
    onOpenSystemSettings: () -> Unit,
    modifier: Modifier = Modifier,
    onStandby: () -> Unit = {},
    /** Auto: finds a line in the current camera frame. The result goes into the draft, not into the settings. */
    onDetectLine: suspend () -> DetectOutcome = { DetectOutcome(null, detectMessageFor(false, null)) },
    onReportProblem: (() -> Unit)? = null,
    onReview: (() -> Unit)? = null,
    facings: Set<CameraFacing>? = null,
    /** Whether this device passed the locked-screen self-test (F33). */
    screenLockAvailable: Boolean = false,
    selfTest: SelfTestStatus = SelfTestStatus.Idle,
    onRunSelfTest: () -> Unit = {},
    mapping: PreviewMapping = PreviewMapping(),
    preview: @Composable () -> Unit = {},
) {
    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .testTag(TestTags.SETUP_SCREEN),
    ) {
        // The rail runs along the right edge in landscape and along the bottom edge in portrait.
        val landscape = maxWidth > maxHeight
        if (permission == PermissionUi.GRANTED) {
            preview()
        } else {
            PermissionRationale(permission, onRequestPermissions, onOpenSystemSettings)
        }
        var lineEdit by rememberSaveable(stateSaver = LineEditSaver) { mutableStateOf<LineEdit>(LineEdit.Off) }
        val editing = lineEdit as? LineEdit.Editing
        BackHandler(enabled = editing != null) { lineEdit = LineEdit.Off }
        if (permission != PermissionUi.GRANTED) return@BoxWithConstraints
        FinishLineOverlay(
            line = if (editing != null) editing.draft else settings.finishLine,
            mapping = mapping,
            frameAspect = settings.resolution.width.toFloat() / settings.resolution.height,
            editing = editing != null,
            onLineChange = { lineEdit = LineEdit.Editing(it) },
        )
        val hasLine = settings.finishLine != null
        val scope = rememberCoroutineScope()
        // Room the rail takes, so the tip, the hint and the settings panel stay clear of it.
        val railEnd = if (landscape) RAIL_THICKNESS else 0.dp
        val railBottom = if (landscape) 0.dp else RAIL_THICKNESS
        val slots = if (editing != null) {
            LineEditTip(
                edit = editing,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(start = 16.dp, top = 16.dp, end = 16.dp + railEnd),
            )
            lineEditSlots(
                edit = editing,
                onSet = {
                    editing.draft?.let(onFinishLineChange)
                    lineEdit = LineEdit.Off
                },
                onCancel = { lineEdit = LineEdit.Off },
                onClear = { lineEdit = LineEdit.Editing(null) },
                onAuto = {
                    scope.launch {
                        val found = onDetectLine()
                        // Cancel or Set while detecting wins: a late result must not reopen the editor.
                        (lineEdit as? LineEdit.Editing)?.let { now ->
                            lineEdit = LineEdit.Editing(found.line ?: now.draft, found.message)
                        }
                    }
                },
            )
        } else {
            if (!settingsOpen) {
                ReportProblemButton(
                    onReportProblem,
                    Modifier
                        .align(Alignment.TopStart)
                        .windowInsetsPadding(WindowInsets.safeDrawing)
                        .padding(8.dp),
                )
                if (!hasLine) {
                    StandbyHint(
                        Modifier
                            .align(if (landscape) Alignment.CenterEnd else Alignment.BottomCenter)
                            .windowInsetsPadding(WindowInsets.safeDrawing)
                            .padding(end = railEnd + 12.dp, bottom = railBottom + 12.dp)
                            // In landscape the shutter is the third of four slots, 28 dp below the rail's centre.
                            .offset(y = if (landscape) 28.dp else 0.dp),
                    )
                }
            } else {
                SettingsOverlay(
                    settings = settings,
                    capabilities = capabilities,
                    facings = facings,
                    screenLockAvailable = screenLockAvailable,
                    selfTest = selfTest,
                    onRunSelfTest = onRunSelfTest,
                    onChange = onSettingsChange,
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .windowInsetsPadding(WindowInsets.safeDrawing)
                        .padding(top = 16.dp, end = railEnd + 16.dp, bottom = railBottom + 16.dp),
                )
            }
            idleSlots(
                hasLine = hasLine,
                settingsOpen = settingsOpen,
                onSettings = { onSettingsOpenChange(!settingsOpen) },
                onLine = { lineEdit = LineEdit.Editing(settings.finishLine) },
                onStandby = onStandby,
                onReview = onReview,
            )
        }
        SetupRail(slots, landscape, Modifier.align(if (landscape) Alignment.CenterEnd else Alignment.BottomCenter))
    }
}

@Composable
fun CameraPreviewPlaceholder(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .testTag(TestTags.CAMERA_PREVIEW_PLACEHOLDER),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "Camera preview",
            color = Color.White.copy(alpha = 0.6f),
            style = MaterialTheme.typography.titleMedium,
        )
    }
}

@Composable
private fun PermissionRationale(
    permission: PermissionUi,
    onRequest: () -> Unit,
    onOpenSystemSettings: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(32.dp)
            .testTag(TestTags.PERMISSION_RATIONALE),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Camera and microphone access", color = Color.White, style = MaterialTheme.typography.titleLarge)
        Text(
            text = "BellLap uses the camera to see the finish line and the chequered flag, and the " +
                "microphone to hear the bell. Nothing leaves this phone.",
            color = Color.White.copy(alpha = 0.8f),
            modifier = Modifier.padding(vertical = 16.dp).widthIn(max = 480.dp),
        )
        if (permission == PermissionUi.BLOCKED) {
            Text(
                "Access was denied. Turn on Camera and Microphone in system settings.",
                color = Color.White.copy(alpha = 0.8f),
                modifier = Modifier.padding(bottom = 16.dp),
            )
            Button(onClick = onOpenSystemSettings, modifier = Modifier.testTag(TestTags.OPEN_SETTINGS_BUTTON)) {
                Text("Open system settings")
            }
        } else {
            Button(onClick = onRequest, modifier = Modifier.testTag(TestTags.GRANT_BUTTON)) {
                Text("Grant access")
            }
        }
    }
}

@Composable
fun SettingsOverlay(
    settings: CaptureSettings,
    capabilities: CameraCapabilities?,
    onChange: (CaptureSettings) -> Unit,
    modifier: Modifier = Modifier,
    /** Cameras the device has (F25), or null while the probe is pending. */
    facings: Set<CameraFacing>? = null,
    screenLockAvailable: Boolean = false,
    selfTest: SelfTestStatus = SelfTestStatus.Idle,
    onRunSelfTest: () -> Unit = {},
) {
    val resolutions = capabilities?.supportedResolutions()?.takeIf { it.isNotEmpty() }
    val timeoutRange = CaptureSettings.FLAG_TIMEOUT_RANGE_S
    val fpsOptions = capabilities?.supportedFps()?.takeIf { it.isNotEmpty() }
    Surface(
        modifier = modifier.widthIn(max = 360.dp).testTag(TestTags.SETTINGS_OVERLAY),
        shape = RoundedCornerShape(16.dp),
        color = Color.White.copy(alpha = 0.95f),
    ) {
        Column(
            modifier = Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SettingsSection("Camera", first = true) {
                Label("Facing")
                Chips(
                    options = CameraFacing.entries,
                    selected = settings.facing,
                    label = { if (it == CameraFacing.BACK) "Back" else "Front" },
                    enabled = { facings == null || it in facings },
                ) { onChange(settings.copy(facing = it)) }
                Label("Resolution")
                Chips(
                    options = Resolution.entries,
                    selected = settings.resolution,
                    label = { "${it.height}p" },
                    enabled = { resolutions == null || it in resolutions },
                ) { onChange(settings.copy(resolution = it)) }
                Label("Frame rate")
                Chips(Fps.entries, settings.fps, { "${it.value} fps" }, { fpsOptions == null || it in fpsOptions }) {
                    onChange(settings.copy(fps = it))
                }
            }
            SettingsSection("Detection") {
                ToggleRow("Bell detection", settings.bellAutomation, TestTags.TOGGLE_BELL) {
                    onChange(settings.copy(bellAutomation = it))
                }
                Label("Bell sensitivity")
                Chips(
                    options = BellSensitivity.entries,
                    selected = settings.bellSensitivity,
                    label = ::sensitivityLabel,
                    enabled = { settings.bellAutomation },
                ) { onChange(settings.copy(bellSensitivity = it)) }
                ToggleRow("Flag detection", settings.flagAutomation, TestTags.TOGGLE_FLAG) {
                    onChange(settings.copy(flagAutomation = it))
                }
                Label("Flag timeout: ${settings.flagTimeoutSeconds} s")
                Slider(
                    value = settings.flagTimeoutSeconds.toFloat(),
                    onValueChange = { onChange(settings.copy(flagTimeoutSeconds = it.toInt())) },
                    valueRange = timeoutRange.first.toFloat()..timeoutRange.last.toFloat(),
                    modifier = Modifier.testTag(TestTags.FLAG_TIMEOUT_SLIDER),
                )
            }
            SettingsSection("Alerts") {
                ToggleRow("Armed beeps", settings.armedBeeps, TestTags.TOGGLE_ARMED_BEEPS) {
                    onChange(settings.copy(armedBeeps = it))
                }
                ToggleRow("Crossing beeps", settings.crossingBeeps, TestTags.TOGGLE_BEEPS) {
                    onChange(settings.copy(crossingBeeps = it))
                }
                ToggleRow("Stand-down chime", settings.standDownChime, TestTags.TOGGLE_STAND_DOWN_CHIME) {
                    onChange(settings.copy(standDownChime = it))
                }
                val volume = settings.alertVolumePercent
                ToggleRow("Custom alert volume (default: maximum)", volume != null, TestTags.TOGGLE_VOLUME) {
                    onChange(settings.copy(alertVolumePercent = if (it) DEFAULT_OVERRIDE_VOLUME else null))
                }
                if (volume != null) {
                    Label("Alert volume: $volume%")
                    Slider(
                        value = volume.toFloat(),
                        onValueChange = { onChange(settings.copy(alertVolumePercent = it.toInt())) },
                        valueRange = 0f..100f,
                        modifier = Modifier.testTag(TestTags.VOLUME_SLIDER),
                    )
                }
            }
            SettingsSection("Volume keys") {
                Label("While running")
                Chips(VolumeKeyAction.entries, settings.volumeUpAction, { "Up: ${volumeActionLabel(it)}" }, { true }) {
                    onChange(settings.copy(volumeUpAction = it))
                }
                Chips(
                    VolumeKeyAction.entries,
                    settings.volumeDownAction,
                    { "Down: ${volumeActionLabel(it)}" },
                    { true },
                ) { onChange(settings.copy(volumeDownAction = it)) }
            }
            SettingsSection("Advanced") {
                ToggleRow(
                    "Allow screen lock",
                    settings.allowScreenLock && screenLockAvailable,
                    TestTags.TOGGLE_SCREEN_LOCK,
                    enabled = screenLockAvailable,
                ) { onChange(settings.copy(allowScreenLock = it)) }
                Text(selfTestMessage(selfTest, screenLockAvailable), color = Color.Black, fontSize = 12.sp)
                Button(
                    onClick = onRunSelfTest,
                    enabled = selfTest !is SelfTestStatus.Countdown && selfTest != SelfTestStatus.Running,
                    modifier = Modifier.testTag(TestTags.SELF_TEST_BUTTON),
                ) { Text("Run self-test") }
            }
            SettingsSection("About") { AboutNotices() }
        }
    }
}

/** Where the CC BY attribution for the bell head's FSD50K training clips lives (F50e). */
const val BELL_ATTRIBUTION_URL = "https://github.com/surpdeh/BellLap/blob/main/ml/bell/ATTRIBUTION.md"

/** Licence notices for the bundled models. The FSD50K clips are CC BY 3.0, which needs the attribution list linked. */
@Composable
private fun AboutNotices() {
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

private const val DEFAULT_OVERRIDE_VOLUME = 80

/** What the self-test section tells the user. */
fun selfTestMessage(status: SelfTestStatus, passed: Boolean): String = when (status) {
    SelfTestStatus.Idle ->
        if (passed) {
            "This phone passed the self-test."
        } else {
            "Run the self-test to unlock this option. It locks the phone, rings a simulated bell and records 5 s."
        }
    is SelfTestStatus.Countdown -> "Lock the phone now. The simulated bell fires in ${status.secondsLeft} s."
    SelfTestStatus.Running -> "Testing with the screen locked. Unlock when the chime sounds or after about a minute."
    is SelfTestStatus.Done -> when (val v = status.verdict) {
        SelfTestVerdict.Passed -> "Passed. You can allow screen lock on this phone."
        is SelfTestVerdict.Failed -> "Failed: ${v.reason.hint}"
    }
}

fun volumeActionLabel(a: VolumeKeyAction): String = when (a) {
    VolumeKeyAction.OFF -> "Off"
    VolumeKeyAction.ARM -> "Arm"
    VolumeKeyAction.RECORD -> "Record"
}

fun sensitivityLabel(s: BellSensitivity): String = when (s) {
    BellSensitivity.LOW -> "Low"
    BellSensitivity.MEDIUM -> "Medium"
    BellSensitivity.HIGH -> "High"
}

/** A headed group of settings. The heading is stronger than a [Label]: primary colour, bold, with a rule above. */
@Composable
private fun SettingsSection(title: String, first: Boolean = false, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!first) HorizontalDivider(modifier = Modifier.padding(top = 8.dp), color = Color.Black.copy(alpha = 0.2f))
        Text(
            text = title,
            color = MaterialTheme.colorScheme.primary,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.testTag(TestTags.SETTINGS_SECTION_PREFIX + title),
        )
        content()
    }
}

@Composable
private fun Label(text: String) =
    Text(text, color = Color.Black, style = MaterialTheme.typography.labelLarge)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> Chips(
    options: List<T>,
    selected: T,
    label: (T) -> String,
    enabled: (T) -> Boolean,
    onSelect: (T) -> Unit,
) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { option ->
            FilterChip(
                selected = option == selected,
                onClick = { onSelect(option) },
                enabled = enabled(option),
                label = { Text(label(option)) },
                modifier = Modifier.testTag("chip_${label(option)}"),
            )
        }
    }
}

@Composable
private fun ToggleRow(
    text: String,
    checked: Boolean,
    tag: String,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, color = Color.Black)
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled, modifier = Modifier.testTag(tag))
    }
}
