---
name: retrain-flag
description: "Add new bell-lap and finish video recordings to the BellLap chequered-flag detector (F35) and retrain it: evaluate the shipped model on the new clips first, label them as fixtures, retrain with the new race day as its own held-out fold, compare against the shipped model over 3 seeds, and prepare the pin swap for the operator. Use when new footage appears under source/ in the fixture bucket, or when asked to retrain, re-evaluate or compare the flag model."
---

# Retrain the flag detector on new footage

Footage arrives as a **bell lap** clip and a **finish** clip per race. Operator's rule: on a finish clip the flag detector must fire; on a bell lap clip it must not (the flag is held furled). The first run of this process was issue #29 (PR #122, ECC 2026-12-09); a second, GPU run on the same data produced the seed and recipe findings below.

Never commit media, frames, audio or models: the repo is public. Commit only specs (numbers) and code. **Never print, echo or write a token or key, and never put one in a commit.** If the user pastes one into chat, say so once and tell them to rotate it.

**Stop points (the operator decides):** swapping the pinned model (it changes live detection); anything that overwrites an object in the bucket; any use of credentials other than the ones the user exported. Everything else you may do without asking.

## 0. Environment

Pick the machine, then check it before spending hours.

| | Cloud container | Operator's WSL + NVIDIA GPU |
|---|---|---|
| Bucket | `export FIXTURES_CF_ACCOUNT=8e33116347c6438304959552670c559c`; the proxy adds the token | see credentials below |
| Android SDK / JDK | `/opt/android-sdk`, JDK 25 | none by default; see "replayReal on WSL" |
| Training | CPU, about 2 h for 6 models; background jobs die after 2 h, rerun resumes | `. scripts/flag/gpu-env.sh` first; about 1 h for 6 models |

**Credentials, two kinds, not interchangeable.** An R2 API token with "Workers R2 Storage" permission works with `r2api.py` (REST, `FIXTURES_CF_ACCOUNT` + `CLOUDFLARE_API_TOKEN`). An R2 "Manage R2 API Tokens" object token (Object Read & Write) works **only through the S3 API**: key id is the token id, secret is `sha256(token value)`; use `aws s3`/`s3api` with `FIXTURES_S3_BUCKET`, `FIXTURES_S3_ENDPOINT` (`https://<account>.r2.cloudflarestorage.com`) and `AWS_*`, and unset `FIXTURES_CF_ACCOUNT` or `fetch.sh` takes the REST route. A 403 "Authentication error" from the REST listing means the wrong kind of token, not a missing permission. Env vars reach you only if set before the session started or typed with `! export ...`. For an S3 write use `put-object --if-none-match '*'` to keep the no-overwrite rule.

Check before training: `scripts/flag/setup.sh` (idempotent; the transplant gate must pass at max abs error 1e-3, expect about 2e-5), then on a GPU machine `. scripts/flag/gpu-env.sh` prints the GPUs TF sees. TF32 must be off (the script does it) or the gate fails at 2.5e-2.

## 1. Find the footage and any parallel work

```bash
python3 scripts/fixtures/r2api.py get "source/<name>.mp4" "$SCRATCH/src/<name>.mp4"   # names contain spaces
ffprobe -v error -show_entries stream=codec_type,width,height,r_frame_rate,nb_frames,duration -of compact CLIP.mp4
```

List `golden/` and `experiments/` first: another session may already have fixtures or runs for the same footage (the bell audio is a separate pair of fixtures, `golden/ecc_*_bell_lap/`; flag fixtures are frames only). Do not duplicate or overwrite them. Use `fetch.sh` for `golden/` (about 35 s via REST).

## 2. Evaluate the shipped model on the new clips, before training (needs the fixtures: do step 3 first)

New footage is a free held-out test of the pinned model. Do it first; the result stands even if training fails.

```bash
python3 scripts/fixtures/r2api.py get models/flag/<pinned sha8>/flag_lite0_int8.tflite ml/flag/build/shipped/flag_lite0_int8.tflite
ml/flag/build/venv-litert/bin/python ml/flag/detect.py ml/flag/build/shipped/flag_lite0_int8.tflite testing/fixtures/real ml/flag/build/shipped $(python3 ml/flag/clips.py list)
./gradlew :testing:harness:replayReal -Pflag.ml=ml/flag/build/shipped && cp testing/harness/build/reports/real-metrics.json ml/flag/build/replay-shipped.json
```

The pinned sha is `belllap.flagModel.sha256` in `gradle.properties` (first 8 hex chars name the bucket folder). **The harness numbers decide; `score.py` is a sanity check.** The harness adds the app's texture confirmation and onset/offset hold: raw `score.py` false rates of 0.1 to 0.37 on bell laps became 0 ms.

## 3. Make fixtures from the clips

1. Frames with empty labels: `python3 scripts/fixtures/clip-video.py CLIP.mp4 <fixture>`. Fixture names: `<venue>_<grade>_<finish|bell>_flag|noflag` (e.g. `ecc_agrade_finish_flag`).
2. Look: contact sheet, `ffmpeg -v error -i CLIP.mp4 -vf "select='not(mod(n\,30))',scale=424:-1,tile=4x4" -frames:v 1 sheet.png`.
3. Decide labels (rules from the operator, **recheck that they still hold on the new footage; if a bell-lap flag is unfurled, stop and ask**):
   - Finish clip: `flagFrames` covers the whole clip `[[0, N]]`, even if the flag hangs unwaved (finish footage must fire). Do not cut out frames where riders hide the flag or it turns edge-on: every frame outside `flagFrames` trains the model as "no flag".
   - Flag lying on the ground or in the gutter near the finish line, small in the frame: furled, not active. Label the clip as a negative with `furled_flag`.
   - Bell lap clip: no `flagFrames`, plus `"distractors": [["furled_flag", 0]]`. In ECC footage the finish flag shows a clean chequered panel even hanging, the bell-lap flag is rolled up with scraps of chequer. Check that this still distinguishes them.
4. Box keyframes on finish clips: every 20 frames (10 on a short clip), skipping frames where the flag is hidden (say so in `_notes`). Boxes are `[frame, x, y, w, h]` in source pixels, good to about 5 px. Read them with `scripts/fixtures/label-sheet.py` (grid crops), then draw them back with `--spec` or `BOXES=` and correct; two passes were needed. The labelling and sheet files are scratch: keep them in the scratchpad.
5. Write `testing/fixtures/real-specs/<fixture>.json`: `_source`, `_recipe` (exact rebuild command), `_notes`, **`"day": "YYYY-MM-DD"`**, `flagFrames`, `flagBoxes`, `distractors`. All clips of one race day share the same `day`; this is what groups the fold. A spec with `flagFrames` or a `furled_flag` distractor is picked up automatically as a flag clip (`ml/flag/clips.py`); nothing else needs editing.
6. Rebuild with the spec: `clip-video.py CLIP.mp4 <fixture> --spec testing/fixtures/real-specs/<fixture>.json`.
7. Upload: `python3 scripts/fixtures/r2api.py push testing/fixtures/real/<fixture> golden/<fixture>` for each fixture (resumable; ends by checking names and sizes). Do not upload with 16 parallel puts: 429.
8. Add a section to `docs/FIXTURES.md` per adopted clip set, with first-replay findings.

## 4. Retrain

The clip list and folds come from the specs; do not edit `dataset.py` or `train-and-eval.sh` for new clips. A race day is one fold, so held-out numbers are for an unseen day.

```bash
scripts/flag/setup.sh
. scripts/flag/gpu-env.sh                                  # GPU machines only
scripts/flag/train-and-eval.sh --fresh                     # rebuilds the dataset: required whenever clips were added
FLAG_TAG=s36 FLAG_SEED=36 scripts/flag/train-and-eval.sh   # another seed, into ml/flag/build/s36/, sharing the dataset
FLAG_TAG=s37 FLAG_SEED=37 scripts/flag/train-and-eval.sh
./gradlew :testing:harness:replayReal -Pflag.ml=ml/flag/build/loo     # official held-out; copy real-metrics.json away after each
```

Run long jobs in the background and wait on the output file or process with Monitor or one `until` loop; do not stack wait loops (the earlier session left five behind and reported a finished job as running). Say what is running and when it is expected to finish.

**Seeds are mandatory.** Seed-to-seed spread on a new-day fold is large (B-grade finish recall 0.15 to 0.69 on ECC), CPU and GPU give different models for the same seed (up to 0.23 recall), so compare settings only over at least 3 seeds and name the device. A one-seed difference is not evidence.

**Generated flags are off by default** (tried at the operator's request, 2 January 2027). Compared on CPU over seeds 35, 36 and 37, held out, through `replayReal`: real footage only with 9 epochs, against 3,200 generated images with 3 epochs (about the same number of steps). Mean (min to max):

| Clip | Metric | With generated | Real only |
|---|---|---|---|
| `ecc_agrade_finish_flag` | box recall | 0.75 (0.74-0.79) | 0.91 (0.89-0.95) |
| `ecc_bgrade_finish_flag` | box recall | 0.54 (0.46-0.62) | 0.64 (0.54-0.69) |
| `fr147_a_flag` | box recall | 0.58 (0.55-0.64) | 0.94 (0.91-1.00) |
| `fr147_b_flag` | box recall | 0.96 (0.89-1.00) | 1.00 (1.00-1.00) |
| `nc_agrade_flag` | box recall | 0.36 (0.22-0.52) | **0.00 (0.00-0.00)** |
| `fr133_a_noflag` | false ms | 1511 (0-4533) | 1722 (0-4400) |
| `fr133_b_noflag` | false ms | 222 (0-667) | 0 (0-0) |
| `fr134_noflag` | false ms | 1144 (0-2800) | **3100 (2667-3567)** |
| both ECC bell laps, `fr146_noflag` | false ms | 0 | 0 |

The cost: a small backlit flag at an unseen venue is missed every time, and a parked white bike in `fr134_noflag` fires on every seed. Neither weakness says how a model trained on those clips behaves. Check both before any pin swap. The epochs differ between the two recipes, so part of the gain may come from more passes over the real images. The `fr146_*` and `fr147_*` clips were scored with the models that left `fr134` out and were in neither training set.

Settings already tried (ECC fold, GPU, 3 epochs with generated flags unless stated; do not repeat without a reason):
- 10 epochs: best recall on most folds (A-grade finish 0.95 against a 3-seed mean 0.68) for about 9 times the training time; B-grade finish and bell-lap false rates no better. Single seed, so unconfirmed.
- Unfrozen backbone (`FLAG_FREEZE=`): collapsed (recall 0, B bell lap fires on 93% of frames). One setting tried.
- Input normalisation 127.5/127.5: within seed noise, and would need a matching on-device `FlagModelTensors` change. Not adopted.

## 5. Compare and report

Evaluate the shipped model and each candidate seed on the **new-day fold only** (neither has trained on it; old-clip folds mix new data with the new recipe), through `replayReal`. Then:

```bash
python3 scripts/flag/compare.py --clips <new clips> shipped=replay-shipped.json new=replay-s35.json,replay-s36.json,replay-s37.json
```

Paste the table in the PR (F16 is shown automatically). Report each number as measured: say which device, seeds and `-Pflag.ml` dir produced it. A check that could not run is inconclusive, not a pass. State plainly if the new model is worse on any clip, and do not pick a winner: recommend, and leave the decision to the operator.

Publish the candidate for review without changing the pin: `python3 scripts/fixtures/r2api.py put ml/flag/build/final/flag_lite0_int8.tflite models/flag/<sha8>/flag_lite0_int8.tflite`, then `get` it back and compare sha256. Experiment runs and reports go under `experiments/<machine>/<date>-<id>/` (no models there), written once, never overwritten.

## 6. The swap (only when the operator says so)

1. First run `ml/flag/build/venv-litert/bin/python ml/flag/parity.py <old model>` and check it reproduces the constants now in `vision/android/src/androidTest/kotlin/net/belllap/vision/android/LiteRtFlagModelOnDeviceTest.kt`. That proves only the model changed.
2. `scripts/flag/swap-pin.sh <new model>`: verifies the bucket object, sets `belllap.flagModel.sha256`, builds `:vision:android:assembleDebug`, prints parity values for the new model.
3. Update the three constants by hand: best score and box on the flag frame, and the best-score comment on the pattern frame. The input hashes stay.
4. Update the F35 notes in `docs/PLAN.md`.
5. Follow CLAUDE.md for the PR: `scripts/precheck.sh`, tier 1 of `verify-belllap`, `Closes #<issue>`. CI `emulator-e2e` runs the parity test. A PR that conflicts with `main` gets no CI at all; merge `main` in when checks stay empty.

## replayReal on WSL (no cloud SDK)

Windows Android Studio cannot be reused (Windows binaries). Install the Linux command-line tools into `~/android-sdk-linux` (`sdkmanager` with the licences, platform and build-tools the build asks for), then:

```bash
export ANDROID_HOME=$HOME/android-sdk-linux GRADLE_USER_HOME=$PWD/ml/flag/build/gradle-home; unset JAVA_TOOL_OPTIONS
./gradlew --no-daemon -q :testing:harness:replayReal -Pflag.ml=<dumps dir>
```

Gradle downloads the JDK 25 toolchain itself. The first run is slow; give it a long timeout or run it in the background.

## Network

On a refused host, request access once with a one-line reason; do not look for the same thing on another host, and remove access that turns out useless. Needed: PyPI, `releases.astral.sh` (uv fetches Python 3.9), `storage.googleapis.com` (the sha-pinned MediaPipe starting weights). The old AutoML checkpoint and tfhub return 403: do not look for mirrors.

## Principles

- Temporary tools (contact sheets, upload lists) live in the scratchpad; a tool a later run needs is committed.
- Keep every list a tool works on as a file, so a partial run resumes and can be checked.
- Verify every transfer by names and sizes, or sha256 after a round trip.
- Prove a tool before trusting it: numeric gate on the transplant, old-model parity check, boxes drawn back onto frames.
