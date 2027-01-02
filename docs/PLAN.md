# BellLap: product and delivery plan

BellLap is an Android app that records the finishing order of cycling criteriums and other multi-lap races. It uses the phone's camera and microphone:

- It listens for the **bell lap** bell.
- It arms the camera.
- It starts recording when the **chequered flag** is seen.
- It marks each rider **crossing the finish line**.
- It gives the commissaire a frame-accurate **review** tool for setting placings.

| Document | Purpose |
|---|---|
| This file | Requirements, features, MVP, build sequence, CI/CD, AI SDLC, developer workflow |
| [research/technical-architecture.md](research/technical-architecture.md) | Android technical research: proof points, risks, spikes |
| [research/pstack-setup.md](research/pstack-setup.md) | pstack skills review and how they are installed for cloud agents |
| [VERIFICATION.md](VERIFICATION.md) | Verification plan for cloud agents, which applies from the first build |
| [../CLAUDE.md](../CLAUDE.md) | Working rules for every agent session |

Status legend: `[ ]` not started, `[x]` done. Feature IDs (`F00`…) match the GitHub issue titles.

---

## 1. User requirements

These were captured in the requirements interview on 2026-11-26.

### 1.1 Users and context

- [ ] **Primary user:** a commissaire or finish judge. They set the phone up on a tripod beside the finish line, mostly side-on, and leave it running hands-off for an event of 30–90 minutes.
- [ ] **Event shape:** several grades race on the same day and each finishes separately, minutes apart. Each grade has its own bell and flag. **Each finish becomes one acquisition file.**
- [ ] **Devices:** Android 10+ (minSdk 29) on mid-range phones. Features that need more (120/240 fps, locked-screen camera) are switched on per device after a capability probe.
- [ ] **Review happens on the capture phone**, possibly while the app is still ARMED for the next grade.

### 1.2 Operating modes (state machine)

```
SETUP ──(Standby)──► STANDBY ──(bell heard │ "Bell now")──► ARMING (10 s) ──► ARMED
  ▲                                                                   │  ▲
  │                                               (flag seen │ "Record now")│
  │                                                                   ▼  │
REVIEW ◄────────────────(user)─────────────── ACQUISITION ──(flag absent T s │ "Stop")
```

- [ ] **SETUP:** full-screen live camera preview for tripod alignment.
  - The user draws or refines the finish line with touch, or accepts a suggested line from automatic detection of a roughly vertical white line.
  - A settings overlay covers camera selection, resolution and fps, which automations are on, the flag timeout, and alerts.
  - A status overlay always shows the current mode.
- [ ] **STANDBY:** listens for the bell on the microphone.
  - **Default:** screen dimmed to black and kept on, which is reliable and costs little power on OLED.
  - **Advanced option:** "allow screen lock". It is offered only when the device passes the self-test (F25/F33).
  - A large **"Bell now"** button arms the app manually.
- [ ] **ARMING:** when the bell is heard, the app restores screen brightness. After **10 s** it plays a series of loud beeps at maximum volume and enters ARMED.
- [ ] **ARMED:** the camera runs and frames are analysed for a chequered flag. Nothing is recorded.
  - A **"Record now"** button starts ACQUISITION manually.
- [ ] **ACQUISITION:** records video to a new file and detects finish-line crossings, beeping once per finisher.
  - It stops when the flag has not been seen for a **configurable timeout** (default 15 s), or when the user taps **"Stop"**.
  - A chime plays and the app returns to ARMED.
- [ ] **REVIEW:**
  - List of acquisitions, auto-named "<event/date> Finish N" and renameable, e.g. to "A grade".
  - Video player with keyframes for each finisher.
  - Step **±1 frame**, and jump to the **previous or next finisher**.
  - **Pinch zoom and pan**.
  - Add, move or delete finisher marks.
  - A **free-text note** per finisher, e.g. "blue kit, white helmet, #23?", and an ordered finish list.
  - **Share the current frame** (zoomed crop or full) as an image through the Android share sheet.
  - Share the finish list as text.

### 1.3 Audio cues

- [ ] All cues play through the phone speaker at **maximum volume**, overriding the media volume during the cue and restoring it afterwards. The cues are armed beeps, one beep per finisher, and the stand-down chime.

### 1.4 Bell detection

- [ ] Ship a **generic model**: a cheap spectral gate, then YAMNet bell-family classes.
- [ ] The **"Bell now"** manual button is always available.
- [ ] A bug report can include a **recording of the bell** made in the app.
- [ ] **Investigate** retraining or personalising the model on the device from local bell recordings, using few-shot YAMNet embeddings and a small head. If that is feasible, ship local recording and model refinement (F34).

### 1.5 Bug reports

- [ ] A bug report is created in the app.
  - It attaches execution traces (structured event log, rolling log files, device capability dump).
  - The user can optionally record the bell.
  - The user can nominate captured video files, which are trimmed or downscaled before upload.
  - The report becomes a **GitHub issue** (label `field-report`).
- [ ] **Backend:** a Cloudflare Worker that acts as a GitHub App with `issues:write` only. The app never holds a GitHub token.
  - Media uploads go to **private R2** through presigned URLs.
  - Requests are verified with Play Integrity / App Check and rate-limited.

### 1.6 Deferred by decision

These are post-MVP: pre-roll ring buffer, 120/240 fps, locked-screen standby, Wear OS remote ("start acquisition now"), ML flag detector, rider tracking, and on-device bell personalisation.

The following were **not requested**: start-list import, CSV/PDF results export, time gaps.

### 1.7 Open questions

- [ ] **Repo visibility:** you said "private", but `surpdeh/belllap` is currently **public**.
  - **Decision (F03b): a private S3-compatible bucket (Cloudflare R2)**, fetched by `scripts/fixtures/fetch.sh`; see [FIXTURES.md](FIXTURES.md). LFS only once the repo is private.
  - Until it is made private, real race footage and field-report media must **not** be committed (no LFS). They live only in a private bucket.
  - The plan assumes the repo becomes private, or that footage stays in the bucket either way.
- [ ] **Test footage:** the plan uses a small labelled golden set (LFS once the repo is private, otherwise the bucket) plus an optional larger bucket. Bucket choice and credentials are still to be decided (F03b).
- [ ] **Play Store distribution:** decide before F41. Until then, releases are debug/internal APKs on GitHub Releases.

---

## 2. Technical architecture (summary)

Full proof points are in [research/technical-architecture.md](research/technical-architecture.md).

| Concern | Decision |
|---|---|
| Platform | Kotlin, Jetpack Compose, **minSdk 29**, targetSdk 36 (plan for 37, see §2.3), AGP 9.x (built-in Kotlin), Gradle 9.x, JDK 25 toolchain, Java 21 bytecode |
| Session lifetime | One `SessionForegroundService` with `foregroundServiceType="microphone\|camera"`, **started from the visible UI** when the user taps Standby. A camera or microphone FGS cannot be created from the background on Android 14+. Default standby is dimmed and kept on. |
| Audio | `AudioRecord` at 16 kHz mono, using the `UNPROCESSED` source if supported and `MIC` otherwise. Stage-0 FFT gate on 1.5–8 kHz tonal decaying peaks, then YAMNet (LiteRT) bell classes on candidates, then a persistence rule (N hits in 3 s). |
| Camera (MVP) | CameraX 1.7 `SessionConfig` with Preview, ImageAnalysis (~640×480 luma) and VideoCapture at 30/60 fps. Frame-rate range set explicitly. |
| Camera (later) | `HighSpeedVideoSessionConfig` at 120/240 fps, with a GL preview tap for analysis and a MediaCodec ring buffer for pre-roll |
| Flag | Classical texture detector (X-corner polarity voting, bimodal contrast, motion energy) with hysteresis. Later an EfficientDet-Lite0 LiteRT model (Apache-2.0, not AGPL YOLO). |
| Finish line | Auto suggestion from OpenCV white mask, Canny and HoughLinesP (±20° of vertical). Crossings by **slit-scan virtual photo finish** along the line, with background model and onset detection. Counts are suggestions that the commissaire confirms in review. |
| Persistence | One MP4 per acquisition plus sidecar `acq_<id>.json` (line geometry, fps, crossings by **PTS**, flag intervals, app version). Short GOP (≤1 s) for exact seeks once a custom encoder exists. |
| Review | Media3 ExoPlayer with `SeekParameters.EXACT` and scrubbing mode. ±1 frame by PTS. Finish "loupe" decodes ±30 frames around a keyframe for instant stepping. Compose `graphicsLayer` pinch zoom and pan. |
| Testability | `AudioSource`, `FrameSource`, `Clock` and `BeepSink` interfaces. Detectors are **pure Kotlin/JVM modules**. File-backed sources replay fixtures in JVM tests, on the emulator and in an in-app Replay mode. |
| Bug reports | Timber file tree, JSONL event log, `ApplicationExitInfo`, bundle builder, Worker + R2 |

### 2.1 Module layout

```
:app                 Compose UI, navigation, onboarding, Replay mode (debug)
:core:model          Acquisition, CrossingEvent, LineGeometry, Sidecar (kotlinx.serialization)
:core:statemachine   pure-Kotlin reducer State/Event/Effect, injected Clock
:core:service        SessionForegroundService, brightness/wake, BeepPlayer
:core:log            JSONL event log, Timber file tree
:audio:source        AudioSource + Mic / WavFile impls
:audio:bell          spectral gate, YAMNet runner, (later) personalisation
:vision:core         Frame, FrameSource, luma utils, OpenCV wrappers
:vision:flag         texture flag detector (later LiteRT detector)
:vision:finishline   white-line auto-detect, slit-scan strip, crossing detector
:capture             CameraX session manager, recorder, (later) GL tap + ring buffer
:review              player, loupe, finisher list/notes, share
:bugreport           bundle builder, uploader client
:testing:fixtures    fixture manifest, loaders, synthetic generators
:testing:harness     JVM replay runner + metrics; androidTest replay
backend/worker       Cloudflare Worker (GitHub App issue proxy + R2 presign)
```

### 2.2 Top technical risks (validate early)

1. The process or camera does not survive a locked screen on OEM phones. Mitigation: dimmed-standby default, and the F25 self-test.
2. Bell false positives or negatives in real race acoustics. Mitigation: cascade detector, manual button, metrics on real footage (F14 spike).
3. Bunched riders merge in the slit-scan. Mitigation: review is designed around human confirmation.
4. Chequered flag robustness: small or furled flags, chequered banners. No public dataset exists.
5. Battery, thermal and storage use over long events.
6. Platform drift: Android 17 audio hardening (§2.3), Play wake-lock vitals, 16 KB page alignment.

### 2.3 Moving to targetSdk 37 (Android 17)

We stay on targetSdk 36 for now. Google Play accepts it until about August 2027. CI lint has `OldTargetApi` disabled for this reason. Targeting 37 changes behaviour **only on Android 17 devices**. Phones on API 29–36 are not affected. Source: [behaviour changes for apps targeting 17](https://developer.android.com/about/versions/17/behavior-changes-17) and [for all apps](https://developer.android.com/about/versions/17/behavior-changes-all).

**Changes that affect BellLap at target 37:**

- **Background audio hardening.** Audio playback, audio focus and volume changes from the background need a foreground service with while-in-use capability. The beeps (`BeepSink`/`BeepPlayer`) must come from `SessionForegroundService` started from the visible UI (already an architecture rule). Otherwise they fail silently.
- **Large screens (sw ≥ 600dp).** Orientation locks, resizability limits and aspect-ratio limits are always ignored. The Android 16 opt-out is gone. Capture and review UIs must cope with rotation and freeform windows on tablets and unfolded foldables. Phones are not affected.
- **Lock-free `MessageQueue`.** Code or test tooling that reflects on its private internals can break. Keep Espresso, androidx.test and Robolectric current.
- **`static final` fields cannot be changed by reflection or JNI.** Changing one throws `IllegalAccessException` or crashes. This mostly affects old libraries or mocking tricks.
- **Native libraries loaded with `System.load()` must be read-only files.** Libraries in the APK (`System.loadLibrary`, e.g. LiteRT) are fine.

**Changes that probably do not affect BellLap:**

- `ACCESS_LOCAL_NETWORK` permission for LAN access
- certificate transparency on by default (the Worker/R2 endpoints have valid public certificates)
- Encrypted Client Hello
- widget bitmap memory limit
- three-hour hold on SMS one-time codes
- background activity launch limits extended to `IntentSender`
- contacts-provider column removals
- Bluetooth RFCOMM `read()` returning −1
- a 50k key limit in Keystore

**Changes on Android 17 at any targetSdk (we already get these):**

- **Memory limits based on device RAM.** Affected processes exit with `REASON_OTHER` / `MemoryLimiter:AnonSwap`. This is relevant to long recordings. F22's `ApplicationExitInfo` capture should record it.
- **Audio calls outside a valid lifecycle fail silently.** Playback, focus and volume calls return `AUDIOFOCUS_REQUEST_FAILED`.
- **The keyboard is not restored after rotation** for activities that do not handle the configuration change.
- **Cross-profile loopback traffic is blocked.**
- **Planned for later releases:** the `usesCleartextTraffic` deprecation, and the end of implicit URI grants for `ACTION_IMAGE_CAPTURE`/`SEND` in Android 18. Set grant flags explicitly.

**When to switch:** once `SessionForegroundService`, the beeps and the capture screen exist. Then add an Android 17 (API 37) emulator run to `emulator-e2e`. Before bumping, check that beeps work with the screen off, that capture works in portrait and freeform on a tablet profile, and that instrumented tests pass. Then set targetSdk 37 (and compileSdk 37) and re-enable `OldTargetApi`.

---

## 3. Feature plan

Each feature becomes one GitHub issue, `[Fxx] Title`, with acceptance criteria and **required verification evidence**. Milestones:

- **M0 Foundations:** a walking skeleton that agents can verify.
- **M1 MVP.**
- **M2 Post-MVP.**

### M0: Foundations (walking skeleton and verification first)

- [x] **F00 Project skeleton:** ([#1](https://github.com/surpdeh/belllap/issues/1))
  - Gradle multi-module layout (§2.1) with a version catalog.
  - Compose app that launches to a placeholder SETUP screen.
  - ktlint/detekt and Android lint.
  - `./gradlew build` passes in the cloud container.
- [x] **F01 CI pipeline:** ([#2](https://github.com/surpdeh/belllap/issues/2)) build, unit tests, lint, debug APK artifact, emulator smoke test with screenshot and screen-recording evidence, and a PR evidence comment (§4).
- [x] **F02 Verification skill:** ([#3](https://github.com/surpdeh/belllap/issues/3)) `verify-belllap` covering launch, doctor, drive, evidence and cleanup.
  - Proven end to end, both in the cloud container (JVM tests and Robolectric/Roborazzi screenshots) and in CI (emulator).
  - Includes a feature map ([VERIFICATION.md](VERIFICATION.md)).
- [x] **F03 Fixture framework:** ([#4](https://github.com/surpdeh/belllap/issues/4))
  - `FrameSource` and `AudioSource` interfaces with file-backed implementations.
  - **Synthetic fixture generators**: a bell-tone WAV with crowd or pink noise, a chequered-flag video, and riders crossing a line. These work with no real footage.
  - A fixture manifest with labels.
- [x] **F03b Real footage pipeline:** ([#5](https://github.com/surpdeh/belllap/issues/5)) a private bucket (or LFS once the repo is private), a downloader script with a CI secret, a labelling format (`labels.json`: bell times, flag intervals, crossing frames), and contribution docs ([FIXTURES.md](FIXTURES.md)).
- [x] **F04 Session state machine:** ([#6](https://github.com/surpdeh/belllap/issues/6))
  - Pure-Kotlin reducer for SETUP, STANDBY, ARMING, ARMED, ACQUISITION and REVIEW, with manual overrides and timeouts.
  - Exhaustive unit tests using virtual time.
  - Optional TLA+ check of the core properties (pstack `/create-formal-verification-skill`).
- [x] **F05 Event log and tracing:** ([#7](https://github.com/surpdeh/belllap/issues/7))
  - A JSONL structured event log of state transitions, detector scores and device info.
  - A Timber rolling file tree.
  - `ApplicationExitInfo` capture.
- [x] **F24 Replay mode (debug builds):** ([#8](https://github.com/surpdeh/belllap/issues/8))
  - Runs the whole pipeline (state machine and detectors) on a chosen MP4 and WAV, instead of the camera and mic.
  - This is the main way to verify on the emulator and in the field.
  - `:core:replay` holds the pure-Kotlin `ReplaySession` (PTS-merged audio and video, fast or real time). The debug-only `DebugEntry` (`app/src/debug`) picks the generated `race_synth` fixture or an MP4 and WAV through SAF. Bell, flag and crossings use the real detectors (F14, F16, F18) on `race_synth`; picked files run with no detectors.

### M1: MVP

Setup and capture:

- [x] **F10 Camera setup screen:** ([#9](https://github.com/surpdeh/belllap/issues/9)) live preview; settings overlay with camera, resolution, 30/60 fps, automations, flag timeout and alerts; settings persisted with DataStore; mode status overlay.
- [ ] **F11 Finish-line drawing:** ([#10](https://github.com/surpdeh/belllap/issues/10)) draw a line with touch, then drag its endpoints to refine it. Stored in normalised coordinates and persisted.
- [ ] **F12 Automatic white-line detection:** ([#11](https://github.com/surpdeh/belllap/issues/11)) a suggested line with a confidence score. The user can accept or edit it. JVM tests run on fixture stills.
- [ ] **F13 Session foreground service and standby:** ([#12](https://github.com/surpdeh/belllap/issues/12))
  - The microphone and camera FGS starts from the UI.
  - Dimmed-standby screen; brightness restored when the bell is heard.
  - Notification actions: Bell now, Record now, Stop, Exit.
  - Onboarding for permissions, the battery-optimisation exemption and OEM tips.
- [x] **F14 Bell detection v1:** ([#13](https://github.com/surpdeh/belllap/issues/13))
  - Spectral gate, then YAMNet (LiteRT) bell classes, then a persistence rule.
  - Sensitivity setting and a "Bell now" button.
  - Metrics on fixtures: target recall ≥ 0.9 and < 0.2 false alarms per hour.
  - Done: `:audio:bell` cascade, `:audio:android` (AudioRecord + LiteRT YAMNet), STANDBY screen. A train of ≥ 4 clean strikes in 3 s fires without YAMNet, because YAMNet misses a bell in loud noise. Tier 3 (a real bell on a phone) is still open.
- [x] **F15 Alert player:** ([#14](https://github.com/surpdeh/belllap/issues/14)) armed beep series at +10 s, beep per finisher and stand-down chime, all at maximum volume through the alarm stream. Volume is restored afterwards.
  - Done: `BeepSink`, `VolumeGuard` and `ToneSynth` (`:core:statemachine`, pure); `AlarmBeepPlayer` (`:core:service`, AudioTrack on USAGE_ALARM); `SessionController` plays each effect's cue when its toggle (armed beeps, crossing beeps, stand-down chime) is on. The alarm level is restored after each cue. `alertVolumePercent` null now means maximum. Tier 3 (audible at 10 m on a real phone, volume restored, Do Not Disturb behaviour) is still open: the cloud container has no audio hardware.
- [x] **F25 Device capability probe:** ([#15](https://github.com/surpdeh/belllap/issues/15)) dumps camera hardware level, fps ranges, supported session configurations and audio sources. Included in bug reports.
  - Done: `DeviceProbe` (`:capture`) reads Camera2 (hardware level, AE fps ranges, per-use-case sizes with max fps, high-speed sizes), audio sources and AVC/HEVC/AAC encoders into the pure `DeviceCapabilities` (`:core:model`). The app writes `logs/device-capabilities.json` beside the event logs at start, so a bug report that bundles the logs includes it. The debug build has a **Device (debug)** screen. Settings gate the camera, resolution and fps chips on the probe. Use-case sets are PREVIEW+ANALYSIS (gating), and the VIDEO sizes for F17. Tier 3 (real phones) is still open.

Detection and recording:

- [x] **F16 Flag detection v1:** ([#16](https://github.com/surpdeh/belllap/issues/16))
  - Texture detector running on ARMED analysis frames.
  - Hysteresis, and a configurable absence timeout (default 15 s).
  - Metrics on fixtures.
  - Debug overlay showing the detection box.
  - Done: `:vision:flag` `ChequeredFlagDetector` (X-corner polarity, bimodal tiles, per-tile motion, 0.5 s onset and hold). The 15 s absence timeout stays in the state machine (`flagAbsentTimeoutMs`). The overlay is drawn by the harness (`flag-hit.png`, `flag-banner-rejected.png`); a live Compose overlay waits for the ARMED camera pipeline (F17). Tier 3 (a real flag on a phone) is still open.
  - Real footage ([#72](https://github.com/surpdeh/belllap/issues/72)): `nc_agrade_flag` (handheld, panning, small backlit flag) is missed at the defaults and only false hits appear at lower corner contrast (box recall ≤ 0.11). Needs ego-motion-compensated motion and per-group scoring; see [FIXTURES.md](FIXTURES.md#adopted-clips).
- [x] **F17 Acquisition recording:** ([#17](https://github.com/surpdeh/belllap/issues/17))
  - CameraX Recorder at 30/60 fps, one MP4 per acquisition, plus a sidecar JSON.
  - Auto-naming, and "Record now" / "Stop".
  - Free-storage guard.
  - Done: `SessionController` now routes the machine's `StartRecording` and `StopRecording` effects (and flag visibility, as PTS intervals) to the `AcquisitionSink` interface (`:core:model`); `CameraXAcquisitionSink` (`:capture`) is the Android implementation and the unit tests use a fake. One CameraX `SessionConfig` of Preview, ImageAnalysis and VideoCapture is bound at the chosen fps. ARMING, ARMED and ACQUISITION bind it on a discarded surface (the screen stays black) and keep the screen on. Each acquisition writes `acq_<id>.mp4` and `acq_<id>.json` under `filesDir/acquisitions`, named "<date> Finish N" (`AcquisitionNaming`). The sidecar is the `@Serializable` `Sidecar` with a strict `decode` and `docs/sidecar.schema.json`, which `SidecarTest` validates against. `StorageGuard` refuses a start below five minutes of the estimated bitrate and the reason shows on the screen. ARMED has a "Record now" button. Crossings are filled by F18, the MP4 has no audio, and `firstFramePtsUs` is the newest analysis-frame PTS when the recorder starts. `AcquisitionRecordingTest` runs on the CI emulator. Tier 3 (real 30/60 fps on a phone, bitrate estimates, `firstFramePtsUs` against the MP4) is still open.
- [x] **F18 Finish-crossing detection v1:** ([#18](https://github.com/surpdeh/belllap/issues/18))
  - Slit-scan along the line, with onset detection.
  - Live beep for each crossing.
  - Crossings saved to the sidecar.
  - A post-process refinement pass over the saved file.
  - Metrics on fixtures: count error and frame error.
  - Done: `:vision:finishline` has `StripSampler` (luma along the line, 3 px across), a running-median background (31 frames, causal) and a centred one for the refiner, and `OnsetTracker`. The tracker takes the difference from the background inside the wheel-height `band` (default: the whole line), bridges 2-sample gaps, and counts a run as a new rider only if it does not overlap a run seen in the last 80 ms. The first 16 frames report nothing, so a rider already in view leaves no ghost. `SlitScanCrossingDetector` is the live pass; `CrossingRefiner` is the pass over the saved file (no warm-up, threshold 24 instead of 30). `SessionController.onFrame` feeds the detector from the analysis stream while the camera is needed; in ACQUISITION each crossing dispatches `CrossingDetected` (beep) and is saved as a LIVE sidecar entry. When CameraX finalizes the MP4, `CrossingRefinement` decodes it with `MediaCodecVideoDecoder` (now in `:capture`) and rewrites the sidecar: REFINED entries replace LIVE ones, MANUAL ones stay (`Sidecar.withRefinedCrossings`). The debug replay uses the real detector. Harness metrics are `*.crossings.*` (live) and `*.crossings_refined.*`, gated in `testing/thresholds.json`: count error per bunch <= 1, max timing error <= 2 frames, recall and precision >= 0.9. The synthetic fixtures score 0 count error and 0 frames. `crossings-strip.png` shows the strip with onsets marked. Open: Tier 3 (real footage on a phone: thresholds, the wheel-height band default, riders side by side in one bunch merge into one run), and the on-device refinement (MP4 orientation and decoded PTS against `firstFramePtsUs`) is not verified yet; no emulator in the cloud container.
  - Real footage ([#72](https://github.com/surpdeh/belllap/issues/72)): `nc_agrade_cross1` (head-on, line-stabilised, 8 riders) gives refined recall 0.875 within 1 frame but precision about 0.3: front wheel, rear wheel and legs each look like an onset. See [FIXTURES.md](FIXTURES.md#adopted-clips).

Review and output:

- [x] **F19 Review player:** ([#19](https://github.com/surpdeh/belllap/issues/19))
  - Acquisition list with rename and delete.
  - Exact seek, ±1 frame steps, previous/next finisher, pinch zoom and pan.
  - Add, move or delete finisher marks.
  - Done: `:review` (Compose and Media3 ExoPlayer with `SeekParameters.EXACT`, opened paused) has `ReviewScreen`, the acquisition list (open, rename, delete) and the player. Logic is pure and unit tested: `FrameClock`, the mark edits `withCrossingAdded/Moved/Removed` (MANUAL, confidence 1, sorted by PTS) and `ZoomPan` in `:core:model`, the file-backed `AcquisitionStore` (atomic sidecar save) beside them, and `ReviewState` (current frame, selected mark, zoom) in `:review`. A seek goes to the middle of a frame's interval, so PTS jitter cannot land on the previous frame; the frame buttons, the previous/next finisher jump and the scrubber with finisher ticks all seek by PTS, and the zoom lives in `ReviewState`, so it survives stepping. A Review button on SETUP and on the STANDBY/ARMING/ARMED/ACQUISITION screen opens review beside the session; review touches no session state, camera or service, and the player pauses on stop and is released when closed. Edits save the sidecar at once; a refinement pass that finishes while a mark is being edited can still overwrite it (open). `ReviewPlayerTest` (androidTest, CI only) opens the replay fixture, nudges, zooms and edits. Tier 3 (real recordings on a phone, exact-seek frame accuracy against `firstFramePtsUs`) is still open.
- [x] **F20 Placings and notes:** ([#20](https://github.com/surpdeh/belllap/issues/20))
  - A free-text note per finisher, an ordered finish list per acquisition, and sharing the list as text.
  - Done: `SidecarCrossing.note` (default empty, so older sidecars still decode; schema v1 unchanged, `docs/sidecar.schema.json` has the optional `note`). `Placings.kt` in `:core:model` has `withCrossingNote`, `placings()` and `placingsText()`; a moved mark keeps its note. The player has a Note button (dialog) for the selected mark and a Finish list screen (`FinishListScreen`): ordered by crossing time, a tap selects that finisher and returns to the player on its frame. Share list sends the text through `ACTION_SEND`. Note and mark edits are disabled while the refinement pass runs (`editable`). Open: the note dialog and share intent are not covered by the Robolectric tests (text-field blink, no share sheet), and Tier 3 on a device is still open.
- [ ] **F21 Share frame:** ([#21](https://github.com/surpdeh/belllap/issues/21)) share the current frame, full or zoomed crop, as a PNG/JPEG through the share sheet using FileProvider.

Bug reports:

- [x] **F22 In-app bug report:** ([#22](https://github.com/surpdeh/belllap/issues/22))
  - Description field.
  - Trace bundle and capability dump attached automatically.
  - Optional bell recording.
  - Optional video selection, trimmed to a window around a chosen point.
  - Consent screen before upload.
  - Upload progress and retry.
  - `:bugreport` is pure Kotlin/JVM: the `Caps` table (checked against the Worker's `caps.ts` by `CapsDriftTest`), `ReportDraft.validate()`, the persisted `QueuedReport` state machine (`report.json`, resumable and idempotent), `HttpReportApi` (F23 client over `HttpURLConnection`) and `ReportQueue`. `:testing:fakebackend` is a socket-based fake Worker (`com.sun.net.httpserver` is not on Android) shared by JVM tests and the emulator test. The app holds the screens (`BugReportScreen`, `BugReportConsentScreen`, `BugReportStatusScreen`, entry on SETUP only), the trace bundler, the MediaExtractor/MediaMuxer trimmer (cuts at the keyframe at or before the start, drops audio), WorkManager and the Firebase App Check (Play Integrity) token source.
  - Send is disabled ("Bug reports are not configured in this build") until the Gradle properties `belllap.reportsUrl` and `belllap.firebaseApiKey` are set (both are set in `gradle.properties`). Sideloaded builds that cannot pass Play Integrity set `belllap.inviteToken` instead; the client then sends `X-BellLap-Invite` and never contacts Firebase.
- [ ] **F23 Bug report backend:** ([#23](https://github.com/surpdeh/belllap/issues/23))
  - Cloudflare Worker acting as a GitHub App, creating issues labelled `field-report`.
  - R2 presigned uploads.
  - Integrity check, rate limit and size caps.
  - Worker unit tests and a CI deploy.

**MVP exit criteria:**

- [ ] A fixture race (synthetic, then real) replayed through Replay mode on the emulator produces BELL, ARMED, FLAG, the expected crossings ±1, and STOP, with a playable file and sidecar.
- [ ] A field test on two physical phones (one Pixel, one Samsung) through a full club race, with a bug report submitted from the field.

### M2: Post-MVP (rough priority order)

- [ ] **F30 Pre-roll ring buffer:** ([#24](https://github.com/surpdeh/belllap/issues/24)) custom MediaCodec encoder, keeping the last N seconds encoded in RAM and flushing them on flag detection. Short GOP.
  - Done so far: `PreRollBuffer` (pure, tested) and `PreRollEncoder` (surface-input H.264, 1 s GOP, MP4 splice) with an emulator splice test. Not yet done: feeding it camera frames in the armed session (needs the F31 GL tap or a Surface tee) and the tier 3 device recording.
- [ ] **F31 High-fps capture:** ([#25](https://github.com/surpdeh/belllap/issues/25)) 120/240 fps through `HighSpeedVideoSessionConfig`, with a GL preview tap for flag and slit-scan analysis. Only on capable devices.
- [ ] **F32 Photo-finish strip view in review:** ([#26](https://github.com/surpdeh/belllap/issues/26)) tapping a column seeks to that frame.
- [x] **F33 Locked-screen standby:** ([#27](https://github.com/surpdeh/belllap/issues/27)) a per-device self-test, wake on bell with `setShowWhenLocked`/`setTurnScreenOn`, and a headless camera fallback.
  - Done: `ScreenLockSelfTest` (`:core:model`, pure) judges a run: screen off at the bell, ARMED, a new camera frame, recording started, at least 4.5 s of PTS recorded. `ScreenLockSelfTestRunner` drives it through the real session (STANDBY, 30 s lock countdown, simulated bell, Record now, 5 s, Stop). A pass is stored as the device id (manufacturer, model, SDK and build fingerprint) in `CaptureSettings.screenLockTestedDevice`, so an OS update or another phone must retest. The "Allow screen lock" switch in Settings stays disabled until then, and a failed run clears it. With the option active, standby no longer holds `FLAG_KEEP_SCREEN_ON` and the activity sets `setShowWhenLocked`/`setTurnScreenOn`. `HeadlessCamera` binds the camera to an app-owned lifecycle on a discarded surface when the session needs it and the activity is stopped; the activity rebinds when it returns. Wake is flags only: the app does not launch the activity from the background (Android 14+ blocks it).
  - Tier 3 is still open: run the self-test on a Pixel and a Samsung, with `adb shell dumpsys deviceidle force-idle` during the countdown, and attach the result.
- [ ] **F34 Bell personalisation:** ([#28](https://github.com/surpdeh/belllap/issues/28))
  - Feasibility study of a few-shot YAMNet-embedding prototype against an on-device trained head.
  - If feasible, local recording, refinement and A/B metrics.
- [ ] **F35 ML flag detector:** ([#29](https://github.com/surpdeh/belllap/issues/29)) EfficientDet-Lite0 single-class model, with a training pipeline and dataset from consented field footage.
  - Done so far: `scripts/flag/train-and-eval.sh` (Model Maker 0.4.3, Python 3.9 venv under `ml/flag/build/`) builds the dataset from the four real flag clips' keyframes, their flag-free frames and seeded synthetic waving and furled flags on those clips' backgrounds. It trains one model per held-out clip and a final one, exports int8, and dumps per-frame detections. tfhub.dev is unreachable, so the model starts from the sha256-pinned AutoML Lite0 COCO checkpoint, and `train.py` fails unless every backbone variable restores. `MlFlagDetector` (`:vision:flag`) runs a `FlagBoxModel` at about 8 Hz of PTS; a box below `acceptScore` needs the F16 tile test on its full-resolution crop. `replayReal -Pflag.ml=ml/flag/build/loo` scores it as `*.flag_ml.*` beside F16.
  - Held-out box recall (each clip scored by the model trained without it; precision 1.0 everywhere): `agrade_side_flag` 0.059 (F16) → 0.118 (ML + confirm) / 0.176 (ML alone); `nc_agrade_flag` 0 → 0.407 / 0.519; `bgrade_side_flag` 0.917 → 1.0; `staged_flag` 0.769 → 1.0. One keyframe is 0.04 to 0.08, so the `agrade_side_flag` gain is within noise. Thresholds are untuned defaults. Int8 model 4.85 MB, median 38 ms per frame on one x86 thread (ai-edge-litert).
  - The first final model (sha256 `fc6d1db1…`) is in the private bucket at `models/flag/fc6d1db1/`, not in git: it is trained on consented footage and the repo is public.
  - On the device: `:vision:android` packs the model (fetched by `scripts/flag/fetch-model.sh` in CI and release; the release fails without it) and `LiteRtFlagBoxModel` runs it. `FlagModelTensors` reproduces `detect.py`'s input bytes exactly (same sha256 on two synthetic frames). `SessionController` now runs a flag detector live in ARMED and ACQUISITION on its own thread, newest frame only: the model when it loads, else F16. A new sighting in ARMED starts the acquisition. Camera frames reach it unrotated: on keyframes of the real clips, upright input gives a score ≥ 0.3 on 79 of 81, 180° on 70, 90°/270° on 57/55, so portrait holds are weaker until frames are rotated (open). Tier 3 (a real flag, phone latency) is open.
  - Same-venue footage from 2026-12-09 (issue #29 comment): two finishes that must fire and two bell laps, with the flag furled, that must not (`ecc_*`, docs/FIXTURES.md). Held out from the shipped model: it fires on both finishes (`box_recall` 0.89 and 0.46) and never on the bell laps, where F16 reports a flag for 2.1 s and 9.9 s.
  - Retrained with them. Google no longer serves the AutoML Lite0 checkpoint (403), so `ml/flag/transplant.py` rebuilds the starting checkpoint from MediaPipe's float32 COCO Lite0 (outputs match to 2.2e-5; a separate COCO run, not the old weights), and batch norm runs in inference mode. The four ECC clips are one held-out fold. Held-out `box_recall` (ML + confirm), old pipeline → new: `agrade_side_flag` 0.12 → 0.65, `nc_agrade_flag` 0.41 → 0.52, `staged_flag` 1.0 → 1.0, `bgrade_side_flag` 1.0 → 0.92. On the ECC fold, where only the starting weights differ from the shipped model, the new one is weaker on the A-grade finish (0.74 against 0.89), equal on the B-grade (0.46), and silent on both bell laps. The final model (`d7da8d2b…`, in the bucket at `models/flag/d7da8d2b/`) replaces `fc6d1db1` in `belllap.flagModel.sha256`, so the app ships it.
  - Field reports #133 and #134 (no flag shown, recording triggered) are flag-negative fixtures `fr133_*` and `fr134_noflag`. The shipped model fires on a tree against the sky for 3.6 s of a 5 s clip. Retraining with them (3 seeds, CPU) is **not a proven fix**: the held-out false flag falls on the #133 venue (3.7 s to 0.9 s on average) but rises on the #134 venue (0.7 s to 1.8 s), and mean `box_recall` drops by about 0.07 on each held-out finish clip. The candidate `226b0cee…`, silent on all three clips but trained on them, is in the bucket at `models/flag/226b0cee/`; the pin is unchanged. `MlFlagConfig.confirmMinShare` (off) is the texture alternative: at 0.06 it silences the tree but loses the small backlit flag. Next: more flag-free footage from different venues.
  - Open: more consented small-flag footage (the gain on small far flags is not proven); Roboflow CC-BY data (host blocked from the cloud container); frame rotation; on-device latency (tier 3).
- [ ] **F36 Rider detection and tracking:** ([#30](https://github.com/surpdeh/belllap/issues/30)) splits bunches and refines front-wheel crossing time in post-process.
- [ ] **F37 Wear OS remote:** ([#31](https://github.com/surpdeh/belllap/issues/31)) watch tile and app with "Record now", "Bell now", "Stop" and a status view.
- [x] **F38 Volume-key shortcut:** ([#32](https://github.com/surpdeh/belllap/issues/32)) a hardware key arms or starts recording while the app is in the foreground.
- [ ] **F40 Real-device CI:** ([#33](https://github.com/surpdeh/belllap/issues/33)) nightly Firebase Test Lab matrix of capability probes and camera smoke tests.
- [x] **F41 Release pipeline:** ([#34](https://github.com/surpdeh/belllap/issues/34)) signed AAB/APK on tag, GitHub Release, Play internal track (pending decision §1.7).

---

## 4. CI/CD (GitHub Actions)

| Workflow | Trigger | Jobs |
|---|---|---|
| `ci.yml` | PR, push to `main` | **build-test:** JDK 25 and Gradle cache; `./gradlew lintDebug detekt testDebugUnitTest verifyRoborazziDebug assembleDebug`. Uploads the APK, JUnit and lint reports and Roborazzi screenshots, and writes a job summary. **emulator-e2e** (needs build-test): KVM plus `reactivecircus/android-emulator-runner` (API 34, ATD x86_64); `connectedDebugAndroidTest`, including the Replay e2e on fixtures; `adb screenrecord`; screenshots; logcat. Uploads all of these. **evidence-comment:** pushes PNG/GIF evidence to the `ci-evidence` branch under `pr-<n>/<sha>/` and upserts one PR comment that embeds them, with test totals and detector metrics. |
| `detector-metrics.yml` | PR touching `audio/`, `vision/`, `testing/`; nightly | Runs the JVM replay harness on the synthetic and golden fixtures (and the full bucket set nightly, using a secret). Fails if a metric falls below its threshold in `testing/thresholds.json`. Posts a metrics table. |
| `claude.yml` | `@claude` in an issue or PR comment, or issue labelled `agent:go` | `anthropics/claude-code-action` runs an agent that implements the issue, pushes a branch and opens a PR. Needs the `CLAUDE_CODE_OAUTH_TOKEN` (or `ANTHROPIC_API_KEY`) secret. |
| `worker.yml` (F23) | PR touching `backend/` | `npm test` (vitest + miniflare). Runs `wrangler deploy` on main using the `CLOUDFLARE_API_TOKEN` secret. |
| `release.yml` (F41) | Tag `v*` | Signed release APK/AAB using a keystore from secrets, then a GitHub Release. |
| `nightly-devices.yml` (F40) | Cron | Firebase Test Lab on physical devices. |

- [ ] Branch protection on `main` (Settings → Branches → rule for `main`; a repo admin applies this once):
  - Require a pull request before merging, with **1 approving review** (the developer).
  - Require status checks to pass, **strict** (branch up to date): `build-test` and `emulator-e2e`. Do not require `evidence-comment`; it only reports.
  - Allow **squash merging** only (Settings → General → Pull Requests), and disable merge commits and rebase merging.
  - Restrict force pushes and deletions on `main`.
  - Leave the `ci-evidence` branch unprotected: the `evidence-comment` job pushes to it with `GITHUB_TOKEN`.
- [ ] Dependabot for Gradle and GitHub Actions.
- [ ] The workflows already in the repo skip the Gradle jobs cleanly until F00 adds `gradlew`.

---

## 5. AI SDLC

- [x] **pstack** (MIT, Lauren Tan) is vendored into `.claude/skills` (59 skills) and `.claude/agents` (2 agents). Every cloud session that clones the repo gets it. Details are in [research/pstack-setup.md](research/pstack-setup.md).
- [x] The **cloud environment "belllap"** allows `dl.google.com` and installs the Android SDK (platform 36, build-tools 36) in its setup script, with `ANDROID_HOME=/opt/android-sdk`.
  - Not yet proven: a fresh session on that environment.
  - No KVM in cloud containers, so **no emulator there**. Emulator evidence comes from CI.
- [ ] Run `/setup-pstack` once and commit `.claude/rules/pstack-models.md`.
- [ ] F02: build `verify-belllap` with `/create-verification-skill` once F00 builds, and prove it end to end. A draft is committed now.
- [ ] F04: `/create-formal-verification-skill` for the session state machine.
- [ ] Keep `/maintain-verification-skill` current. Agents run it whenever they change a flow.

The **verification plan from the first build** is in [VERIFICATION.md](VERIFICATION.md). It works in three tiers:

1. **Cloud container:** JVM unit tests, detector metrics on synthetic fixtures, Robolectric/Roborazzi Compose screenshots, and `assembleDebug`.
2. **CI emulator:** an instrumented replay e2e, screen recording and screenshots.
3. **Physical devices:** a manual or Firebase Test Lab checklist for camera, mic, FGS and lock.

Every PR states which tier proved what. A check that could not run is reported as *inconclusive*, never as a pass.

---

## 6. Developer workflow

1. **Backlog:** each feature is a GitHub issue `[Fxx] …` in milestone M0, M1 or M2, with labels `feature` and `area:*`. Each issue holds:
   - goal;
   - acceptance criteria;
   - **verification evidence required**;
   - dependencies.
2. **Pick an issue:** take the lowest open Fxx whose dependencies are met.
3. **Launch an agent:** two options.
   - **Claude Code on the web or in the app (interactive):** start a session on `surpdeh/belllap` in the **belllap** environment with the prompt `Implement issue #<n>. Follow CLAUDE.md.` Steer it live in the session.
   - **GitHub (async):** comment `@claude implement this issue` on the issue. Steer it with further `@claude` comments on the issue or PR.
4. **The agent delivers a PR** that `Closes #<n>`, using the PR template.
   - The **Verification** section lists exact commands with their output.
   - Screenshots come from Roborazzi in the cloud container, and from the emulator in CI.
   - Screen recordings come from CI.
   - Test and metric reports come from CI.
   - CI adds the evidence comment.
5. **Review:** you review the evidence. Request changes with `@claude` on the PR or in the session, then merge.
6. **Field reports** arrive as `field-report` issues. Triage them into bugs and attach the media to fixtures, with consent.
