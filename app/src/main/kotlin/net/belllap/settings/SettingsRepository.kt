package net.belllap.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import net.belllap.core.model.CaptureSettings
import net.belllap.core.model.FinishLine

/** Persists [CaptureSettings] in DataStore. Unknown or invalid stored values fall back to defaults. */
class SettingsRepository(private val store: DataStore<Preferences>) {
    val settings: Flow<CaptureSettings> = store.data.map(::decode)

    suspend fun update(transform: (CaptureSettings) -> CaptureSettings) {
        store.edit { prefs -> encode(transform(decode(prefs)), prefs) }
    }

    private fun decode(p: Preferences): CaptureSettings {
        val d = CaptureSettings()
        val timeout = p[FLAG_TIMEOUT]?.takeIf { it in CaptureSettings.FLAG_TIMEOUT_RANGE_S }
        val volume = p[ALERT_VOLUME]?.takeIf { it in 0..100 }
        return CaptureSettings(
            facing = enumOrDefault(p[FACING], d.facing),
            resolution = enumOrDefault(p[RESOLUTION], d.resolution),
            fps = enumOrDefault(p[FPS], d.fps),
            bellAutomation = p[BELL] ?: d.bellAutomation,
            bellSensitivity = enumOrDefault(p[BELL_SENSITIVITY], d.bellSensitivity),
            flagAutomation = p[FLAG] ?: d.flagAutomation,
            armedBeeps = p[ARMED_BEEPS] ?: d.armedBeeps,
            crossingBeeps = p[BEEPS] ?: d.crossingBeeps,
            standDownChime = p[STAND_DOWN] ?: d.standDownChime,
            flagTimeoutSeconds = timeout ?: d.flagTimeoutSeconds,
            alertVolumePercent = volume,
            volumeUpAction = enumOrDefault(p[VOLUME_UP], d.volumeUpAction),
            volumeDownAction = enumOrDefault(p[VOLUME_DOWN], d.volumeDownAction),
            finishLine = p[FINISH_LINE]?.let(FinishLine::fromSidecarJson),
            allowScreenLock = p[ALLOW_SCREEN_LOCK] ?: d.allowScreenLock,
            screenLockTestedDevice = p[SCREEN_LOCK_TESTED],
        )
    }

    private fun encode(s: CaptureSettings, p: androidx.datastore.preferences.core.MutablePreferences) {
        p[FACING] = s.facing.name
        p[RESOLUTION] = s.resolution.name
        p[FPS] = s.fps.name
        p[BELL] = s.bellAutomation
        p[BELL_SENSITIVITY] = s.bellSensitivity.name
        p[FLAG] = s.flagAutomation
        p[ARMED_BEEPS] = s.armedBeeps
        p[BEEPS] = s.crossingBeeps
        p[STAND_DOWN] = s.standDownChime
        p[FLAG_TIMEOUT] = s.flagTimeoutSeconds
        p[VOLUME_UP] = s.volumeUpAction.name
        p[VOLUME_DOWN] = s.volumeDownAction.name
        val v = s.alertVolumePercent
        if (v == null) p.remove(ALERT_VOLUME) else p[ALERT_VOLUME] = v
        p.remove(OLD_FINISH_LINE)
        val line = s.finishLine
        if (line == null) p.remove(FINISH_LINE) else p[FINISH_LINE] = line.toSidecarJson()
        p[ALLOW_SCREEN_LOCK] = s.allowScreenLock
        val tested = s.screenLockTestedDevice
        if (tested == null) p.remove(SCREEN_LOCK_TESTED) else p[SCREEN_LOCK_TESTED] = tested
    }

    private inline fun <reified E : Enum<E>> enumOrDefault(name: String?, default: E): E =
        enumValues<E>().firstOrNull { it.name == name } ?: default

    private companion object {
        val FACING = stringPreferencesKey("facing")
        val RESOLUTION = stringPreferencesKey("resolution")
        val FPS = stringPreferencesKey("fps")
        val BELL = booleanPreferencesKey("bell_automation")
        val BELL_SENSITIVITY = stringPreferencesKey("bell_sensitivity")
        val FLAG = booleanPreferencesKey("flag_automation")
        val BEEPS = booleanPreferencesKey("crossing_beeps")
        val ARMED_BEEPS = booleanPreferencesKey("armed_beeps")
        val STAND_DOWN = booleanPreferencesKey("stand_down_chime")
        val FLAG_TIMEOUT = intPreferencesKey("flag_timeout_s")
        val ALERT_VOLUME = intPreferencesKey("alert_volume_pct")
        val VOLUME_UP = stringPreferencesKey("volume_up_action")
        val VOLUME_DOWN = stringPreferencesKey("volume_down_action")
        val FINISH_LINE = stringPreferencesKey("finish_line_sensor")

        /** Older lines may lie in the preview's frame, and nothing says which do: forgotten, not guessed. */
        val OLD_FINISH_LINE = stringPreferencesKey("finish_line")
        val ALLOW_SCREEN_LOCK = booleanPreferencesKey("allow_screen_lock")
        val SCREEN_LOCK_TESTED = stringPreferencesKey("screen_lock_tested_device")
    }
}
