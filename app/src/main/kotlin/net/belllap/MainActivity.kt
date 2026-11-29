package net.belllap

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.datastore.preferences.preferencesDataStore
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.belllap.audio.android.AudioInput
import net.belllap.audio.android.AudioRecordPcmRecorder
import net.belllap.bugreport.AndroidTraceBundler
import net.belllap.bugreport.BugReportController
import net.belllap.bugreport.MediaVideoTrimmer
import net.belllap.bugreport.PcmBellClipRecorder
import net.belllap.bugreport.ReportWorker
import net.belllap.bugreport.listCapturedVideos
import net.belllap.capture.CameraUnavailableException
import net.belllap.capture.PreviewSession
import net.belllap.core.model.AcquisitionStore
import net.belllap.core.model.CameraCapabilities
import net.belllap.core.model.CaptureSettings
import net.belllap.core.model.PreviewMapping
import net.belllap.core.model.VolumeKey
import net.belllap.core.service.SessionForegroundService
import net.belllap.core.service.dimmedStandby
import net.belllap.core.statemachine.State
import net.belllap.debug.DebugEntry
import net.belllap.review.ReviewScreen
import net.belllap.session.cameraNeeded
import net.belllap.session.volumeKey
import net.belllap.settings.SettingsRepository
import net.belllap.ui.BugReportHost
import net.belllap.ui.CameraPreview
import net.belllap.ui.OEM_TIPS_URL
import net.belllap.ui.OnboardingScreen
import net.belllap.ui.OnboardingStatus
import net.belllap.ui.REQUIRED_PERMISSIONS
import net.belllap.ui.SetupScreen
import net.belllap.ui.StandbyScreen
import net.belllap.ui.detectMessageFor
import net.belllap.ui.permissionUi
import net.belllap.vision.finishline.WhiteLineDetector
import timber.log.Timber
import java.io.File

internal val android.content.Context.settingsStore by preferencesDataStore("capture_settings")

/**
 * First-run onboarding: shown from SETUP while the camera or microphone permission is missing, until the user
 * continues. The notification and battery steps ride along as optional extras. Once the required permissions are
 * granted the screen no longer gets in the way.
 */
private fun showOnboarding(state: State, onboarded: Boolean, granted: Boolean): Boolean =
    state == State.Setup && !onboarded && !granted

private fun volumeKeyOf(keyCode: Int): VolumeKey? = when (keyCode) {
    KeyEvent.KEYCODE_VOLUME_UP -> VolumeKey.UP
    KeyEvent.KEYCODE_VOLUME_DOWN -> VolumeKey.DOWN
    else -> null
}

@Suppress("TooManyFunctions")
class MainActivity : ComponentActivity() {
    private fun allGranted() = REQUIRED_PERMISSIONS.all {
        ContextCompat.checkSelfPermission(this, it) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    private fun shouldShowRationale() =
        REQUIRED_PERMISSIONS.any { ActivityCompat.shouldShowRequestPermissionRationale(this, it) }

    private fun notificationsGranted() = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED

    private fun batteryExempt() = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

    /** Dimmed standby: screen kept on and brightness about 0.01; both restored when the session leaves STANDBY. */
    private fun applyDimming(dimmed: Boolean, keepOn: Boolean) {
        val attrs = window.attributes
        attrs.screenBrightness = if (dimmed) DIMMED_BRIGHTNESS else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = attrs
        if (dimmed && keepOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    /** Volume keys act as shortcuts while the session is running (F38); a mapped key never changes the volume. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val key = volumeKeyOf(keyCode) ?: return super.onKeyDown(keyCode, event)
        val session = (application as BellLapApp).session
        return session.volumeKey(key, down = true, repeat = event.repeatCount > 0) || super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        val key = volumeKeyOf(keyCode) ?: return super.onKeyUp(keyCode, event)
        return (application as BellLapApp).session.volumeKey(key, down = false) || super.onKeyUp(keyCode, event)
    }

    /** ARMING, ARMED and ACQUISITION keep the screen on: the camera is bound to this activity's lifecycle. */
    private fun applyKeepOn(keepOn: Boolean) {
        if (keepOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else if (!(dimmedStandby(session().state.value) && !screenLockActive())) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun session() = (application as BellLapApp).session

    private fun screenLockActive() = session().settings.screenLockActive((application as BellLapApp).deviceId)

    /** Lets the activity show over the keyguard and light the screen when it comes to the front (F33, best effort). */
    private fun applyWake(enabled: Boolean) {
        setShowWhenLocked(enabled)
        setTurnScreenOn(enabled)
    }

    override fun onStart() {
        super.onStart()
        (application as BellLapApp).activityVisible.value = true
    }

    override fun onStop() {
        (application as BellLapApp).activityVisible.value = false
        super.onStop()
    }

    @SuppressLint("BatteryLife")
    @Composable
    private fun Onboarding(granted: Boolean, requestCameraMic: () -> Unit, onDone: () -> Unit) {
        var notifications by remember { mutableStateOf(notificationsGranted()) }
        var battery by remember { mutableStateOf(batteryExempt()) }
        val notificationLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            notifications = notificationsGranted()
        }
        val batteryLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            battery = batteryExempt()
        }
        OnboardingScreen(
            status = OnboardingStatus(notifications, granted, battery),
            onRequestNotifications = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            },
            onRequestCameraMic = requestCameraMic,
            onRequestBatteryExemption = {
                val uri = Uri.fromParts("package", packageName, null)
                batteryLauncher.launch(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, uri))
            },
            onOpenOemTips = { startActivity(Intent(Intent.ACTION_VIEW, OEM_TIPS_URL.toUri())) },
            onContinue = onDone,
        )
    }

    @Suppress("LongMethod")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val repo = SettingsRepository(settingsStore)
        val app = application as BellLapApp
        val session = app.session
        setContent {
            MaterialTheme {
                val scope = rememberCoroutineScope()
                val settings by repo.settings.collectAsState(initial = CaptureSettings())
                val state by session.state.collectAsState()
                val bell by session.bell.collectAsState()
                val notice by session.notice.collectAsState()
                LaunchedEffect(settings) { session.updateSettings(settings) }
                val device by (application as BellLapApp).deviceCapabilities.collectAsState()
                val lockActive = settings.screenLockActive(app.deviceId)
                val selfTest by session.selfTest.collectAsState()
                LaunchedEffect(dimmedStandby(state), lockActive) { applyDimming(dimmedStandby(state), !lockActive) }
                LaunchedEffect(lockActive) { applyWake(lockActive) }
                LaunchedEffect(cameraNeeded(state)) { applyKeepOn(cameraNeeded(state)) }
                var onboarded by rememberSaveable { mutableStateOf(false) }
                var capabilities by remember { mutableStateOf<CameraCapabilities?>(null) }
                var mapping by remember { mutableStateOf(PreviewMapping()) }
                var detectMessage by remember { mutableStateOf<String?>(null) }
                var settingsOpen by rememberSaveable { mutableStateOf(false) }
                var reportOpen by rememberSaveable { mutableStateOf(false) }
                var reviewOpen by rememberSaveable { mutableStateOf(false) }
                var asked by rememberSaveable { mutableStateOf(false) }
                var granted by remember { mutableStateOf(allGranted()) }
                var rationale by remember { mutableStateOf(shouldShowRationale()) }
                val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
                    asked = true
                    granted = allGranted()
                    rationale = shouldShowRationale()
                }
                if (showOnboarding(state, onboarded, granted)) {
                    Onboarding(granted, { launcher.launch(REQUIRED_PERMISSIONS) }, { onboarded = true })
                } else if (reportOpen && state == State.Setup) {
                    BugReport(granted) { reportOpen = false }
                } else if (state != State.Setup && granted) {
                    if (cameraNeeded(state)) HiddenCamera(settings, app.activityVisible)
                    // Review runs beside the session; the camera stays bound above while it shows.
                    if (reviewOpen) {
                        Review { reviewOpen = false }
                    } else {
                        StandbyScreen(
                            state,
                            bell,
                            onBellNow = session::bellNow,
                            onStop = session::stop,
                            onRecordNow = session::recordNow,
                            notice = notice,
                            onReview = { reviewOpen = true },
                        )
                    }
                } else if (reviewOpen) {
                    Review { reviewOpen = false }
                } else {
                    Box {
                        SetupScreen(
                            settings = settings,
                            capabilities = device?.forFacing(settings.facing) ?: capabilities,
                            facings = device?.facings(),
                            permission = permissionUi(granted, asked, rationale),
                            settingsOpen = settingsOpen,
                            onSettingsOpenChange = { settingsOpen = it },
                            mapping = mapping,
                            onFinishLineChange = { line ->
                                scope.launch { repo.update { it.copy(finishLine = line) } }
                            },
                            onSettingsChange = { new -> scope.launch { repo.update { new } } },
                            onRequestPermissions = { launcher.launch(REQUIRED_PERMISSIONS) },
                            onStandby = { SessionForegroundService.startStandby(this@MainActivity) },
                            screenLockAvailable = settings.screenLockAvailable(app.deviceId),
                            selfTest = selfTest,
                            onRunSelfTest = {
                                SessionForegroundService.startIdle(this@MainActivity)
                                session.runSelfTest()
                            },
                            detectMessage = detectMessage,
                            onDetectLine = { scope.launch { detectMessage = detectAndStoreLine(repo) } },
                            onOpenSystemSettings = ::openAppSettings,
                            onReportProblem = { reportOpen = true },
                            onReview = { reviewOpen = true },
                            preview = {
                                CameraPreview(settings, onMapping = { mapping = it }) { caps ->
                                    capabilities = caps
                                    val fixed = settings.coerceTo(caps)
                                    if (fixed != settings) scope.launch { repo.update { fixed } }
                                }
                            },
                        )
                        DebugEntry()
                    }
                }
            }
        }
    }

    @Composable
    private fun Review(onClose: () -> Unit) {
        val store = remember { AcquisitionStore(File(filesDir, "acquisitions")) }
        val processing by (application as BellLapApp).refining.collectAsState()
        ReviewScreen(store, onClose, processing = processing)
    }

    @Composable
    private fun BugReport(micGranted: Boolean, onClose: () -> Unit) {
        val app = application as BellLapApp
        val scope = rememberCoroutineScope()
        val controller = remember {
            val acquisitions = File(filesDir, "acquisitions")
            val micSource = AudioInput.choose(AudioInput.unprocessedSupported(app))
            BugReportController(
                scope = scope,
                bell = PcmBellClipRecorder {
                    AudioRecordPcmRecorder(
                        AudioInput.choose(AudioInput.unprocessedSupported(app)),
                    )
                },
                trimmer = MediaVideoTrimmer(),
                bundler = AndroidTraceBundler(File(filesDir, "logs"), acquisitions),
                queue = app.bugReports.queue,
                scratch = File(cacheDir, "bugreport-draft"),
                captured = listCapturedVideos(acquisitions),
                reportContext = app.bugReports::reportContext,
                configured = { app.bugReports.configured },
                schedule = { ReportWorker.schedule(app) },
                bellAvailable = micGranted,
            )
        }
        BugReportHost(
            controller = controller,
            reports = app.bugReports.queue.reports,
            progress = app.bugReports.queue.progress,
            onOpenIssue = { startActivity(Intent(Intent.ACTION_VIEW, it.toUri())) },
            onClose = onClose,
        )
    }

    /** Keeps the camera bound for recording while the black screen shows, so nothing bright appears (F17). */
    @Composable
    private fun HiddenCamera(settings: CaptureSettings, activityVisible: StateFlow<Boolean>) {
        val context = LocalContext.current
        val owner = LocalLifecycleOwner.current
        val session = (application as BellLapApp).session
        DisposableEffect(session) {
            PreviewSession.frameListener = session::onFrame
            onDispose { PreviewSession.frameListener = null }
        }
        val visible by activityVisible.collectAsState()
        LaunchedEffect(settings.facing, settings.resolution, settings.fps, visible) {
            // While the activity is stopped the headless camera (F33) owns the bind; unbinding here would drop it.
            if (!visible) return@LaunchedEffect
            try {
                PreviewSession.bind(context, owner, settings) { PreviewSession.discardSurface(context, it) }
            } catch (e: CameraUnavailableException) {
                Timber.w(e, "Camera unavailable for recording")
            }
        }
    }

    private fun openAppSettings() {
        val uri = Uri.fromParts("package", packageName, null)
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri))
    }

    /** Grabs a frame, runs the F12 detector and stores a found line; returns the message to show. */
    private suspend fun detectAndStoreLine(repo: SettingsRepository): String {
        val frame = PreviewSession.grabFrame()
        val found = frame?.let { withContext(Dispatchers.Default) { WhiteLineDetector.detect(it) } }
        found?.let { s -> repo.update { it.copy(finishLine = s.line) } }
        return detectMessageFor(frame != null, found)
    }

    private companion object {
        const val DIMMED_BRIGHTNESS = 0.01f
    }
}
