package net.belllap

import android.app.Application
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import net.belllap.audio.android.AudioInput
import net.belllap.audio.android.AudioRecordPcmRecorder
import net.belllap.audio.android.YamnetBellClassifier
import net.belllap.audio.bell.BellClassifier
import net.belllap.audio.source.MicAudioSource
import net.belllap.bugreport.AppCheckTokenSource
import net.belllap.bugreport.BugReports
import net.belllap.bugreport.FirebaseAppCheckTokenSource
import net.belllap.bugreport.NoAppCheck
import net.belllap.bugreport.NotConfiguredAppCheck
import net.belllap.bugreport.ReportCredential
import net.belllap.bugreport.ReportWorker
import net.belllap.capture.CameraXAcquisitionSink
import net.belllap.capture.DeviceProbe
import net.belllap.capture.MediaCodecVideoDecoder
import net.belllap.core.log.AndroidInfo
import net.belllap.core.log.EventLog
import net.belllap.core.log.RollingFileTree
import net.belllap.core.model.DeviceCapabilities
import net.belllap.core.model.SavedAcquisition
import net.belllap.core.model.ScreenLockSelfTest
import net.belllap.core.model.SelfTestVerdict
import net.belllap.core.model.SidecarDevice
import net.belllap.core.service.AlarmBeepPlayer
import net.belllap.core.service.SessionHost
import net.belllap.core.service.SessionHostProvider
import net.belllap.session.CrossingRefinement
import net.belllap.session.EventLogSessionLog
import net.belllap.session.HeadlessCamera
import net.belllap.session.LiveFlagDetector
import net.belllap.session.SessionController
import net.belllap.settings.SettingsRepository
import net.belllap.vision.android.LiteRtFlagBoxModel
import net.belllap.vision.flag.ChequeredFlagDetector
import net.belllap.vision.flag.MlFlagDetector
import timber.log.Timber
import java.io.File
import java.time.LocalDate
import java.util.concurrent.Executors

class BellLapApp : Application(), SessionHostProvider {
    lateinit var eventLog: EventLog
        private set

    private val capabilities = MutableStateFlow<DeviceCapabilities?>(null)

    /** What this device can do (F25), or null until the first probe finishes. Settings gate their options on it. */
    val deviceCapabilities: StateFlow<DeviceCapabilities?> = capabilities

    /** Stage 1 of the bell cascade, loaded once (it maps a 4 MB model). Shared by the session and Replay. */
    val bellClassifier: BellClassifier by lazy { YamnetBellClassifier.loadOrFallback(this) }

    /** The F35 flag model, loaded once on the flag thread when the first armed session starts; null without one. */
    private val flagModel: LiteRtFlagBoxModel? by lazy { LiteRtFlagBoxModel.loadOrNull(this) }

    /** The model with its tile-test confirmer when this build has the model, else the F16 texture detector. */
    private fun newFlagDetector(): LiveFlagDetector {
        val model = flagModel ?: return LiveFlagDetector("texture (F16)", ChequeredFlagDetector()::accept)
        val name = "ml (${LiteRtFlagBoxModel.MODEL_ASSET}, ${model.tensors.width}x${model.tensors.height})"
        return LiveFlagDetector(name, MlFlagDetector(model)::accept)
    }

    val bugReports: BugReports by lazy {
        val credential = ReportCredential.of(BuildConfig.FIREBASE_API_KEY, BuildConfig.INVITE_TOKEN)
        BugReports(this, credential, appCheck(credential))
    }

    private fun appCheck(credential: ReportCredential): AppCheckTokenSource = when (credential) {
        is ReportCredential.Invite -> NoAppCheck
        ReportCredential.AppCheck -> FirebaseAppCheckTokenSource(this, BuildConfig.FIREBASE_API_KEY)
        ReportCredential.None -> NotConfiguredAppCheck
    }

    /** Whether MainActivity is started (on screen). The headless camera (F33) takes over while it is not. */
    val activityVisible = MutableStateFlow(false)

    /** Identifies this phone and OS build for the F33 self-test result. */
    val deviceId: String by lazy {
        ScreenLockSelfTest.deviceId(Build.MANUFACTURER, Build.MODEL, Build.VERSION.SDK_INT, Build.FINGERPRINT)
    }

    private val acquisitionSink by lazy {
        CameraXAcquisitionSink(this, File(filesDir, "acquisitions")).also { sink ->
            // The recorder finalizes the MP4 after stop() returns; the refinement pass (F18) starts from there.
            sink.onSaved = { saved ->
                refining.update { it + saved.id }
                MainScope().launch(Dispatchers.Default) { refine(saved) }
            }
        }
    }

    /** Ids whose refinement is running, so Review can show them as processing and reload when one ends. */
    val refining = MutableStateFlow<Set<String>>(emptySet())

    private fun refine(saved: SavedAcquisition) {
        try {
            val result = CrossingRefinement(MediaCodecVideoDecoder()).refine(saved)
            Timber.i("Crossing refinement of %s: %s", saved.id, result?.crossings?.size ?: "skipped")
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            Timber.w(e, "Crossing refinement of %s failed; the live crossings stay", saved.id)
        } finally {
            refining.update { it - saved.id }
        }
    }

    /** The session lives as long as the process; the foreground service keeps the process alive. */
    val session: SessionController by lazy {
        SessionController(
            scope = MainScope(),
            nowMs = SystemClock::elapsedRealtime,
            openAudio = {
                val source = AudioInput.choose(AudioInput.unprocessedSupported(this))
                MicAudioSource(AudioRecordPcmRecorder(source))
            },
            classifier = { bellClassifier },
            log = EventLogSessionLog(eventLog),
            beeps = AlarmBeepPlayer(this) { session.alertVolumePercent },
            sink = acquisitionSink,
            device = SidecarDevice(Build.MANUFACTURER, Build.MODEL, Build.VERSION.SDK_INT),
            appVersion = BuildConfig.VERSION_NAME,
            eventLabel = { LocalDate.now().toString() },
            flagDetector = ::newFlagDetector,
            flagExecutor = Executors.newSingleThreadExecutor { Thread(it, "flag-detector") },
            audioDispatcher = Dispatchers.IO,
            screenOn = { getSystemService(PowerManager::class.java).isInteractive },
            onSelfTestVerdict = ::saveSelfTestVerdict,
        )
    }

    /** A pass unlocks the screen-lock option for this device only; a failure switches it off. */
    private fun saveSelfTestVerdict(verdict: SelfTestVerdict) {
        Timber.i("Screen-lock self-test: %s", verdict)
        val passed = verdict == SelfTestVerdict.Passed
        MainScope().launch {
            SettingsRepository(settingsStore).update {
                it.copy(
                    screenLockTestedDevice = if (passed) deviceId else null,
                    allowScreenLock = it.allowScreenLock && passed,
                )
            }
        }
    }

    override val sessionHost: SessionHost get() = session

    override fun onCreate() {
        super.onCreate()
        val logsDir = File(filesDir, "logs")
        Timber.plant(RollingFileTree(logsDir))
        eventLog = EventLog(logsDir)
        HeadlessCamera(this, MainScope(), session, activityVisible, deviceId).start()
        eventLog.log(AndroidInfo.device(BuildConfig.VERSION_NAME))
        AndroidInfo.battery(this)?.let(eventLog::log)
        val prefs = getSharedPreferences("eventlog", MODE_PRIVATE)
        val newest = AndroidInfo.recordExitInfo(this, eventLog, prefs.getLong(KEY_LAST_EXIT, 0L))
        prefs.edit { putLong(KEY_LAST_EXIT, newest) }
        MainScope().launch(Dispatchers.IO) {
            if (bugReports.configured && bugReports.queue.hasWork) ReportWorker.schedule(this@BellLapApp)
        }
        // The JSON sits beside the event logs, so a bug report bundling the logs directory includes it.
        MainScope().launch(Dispatchers.IO) {
            runCatching { DeviceProbe.writeJson(this@BellLapApp, logsDir) }
                .onSuccess { capabilities.value = it }
                .onFailure { Timber.w(it, "Device capability probe failed") }
        }
    }

    private companion object {
        const val KEY_LAST_EXIT = "lastExitMs"
    }
}
