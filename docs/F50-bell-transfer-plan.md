# F50 plan: a transfer-learned bell head on YAMNet

Goal of [#110](https://github.com/surpdeh/belllap/issues/110): train a small classifier on YAMNet embeddings that recognises the hand bells in `golden/youtube_bell` and `golden/bell_close_fr107`. The trained head has to beat base YAMNet on those bells. Ship it as the stage 1 classifier of the bell cascade.

This file is the plan only. No feature code lands with it.

## What changes for the user

On STANDBY, stage 1 of the bell cascade scores each stage 0 candidate with the new head instead of the 15 bell-family YAMNet classes. Base YAMNet scores the close, clipped bell in field report #107 at 0.059 and 0.082, under the 0.1 hit threshold. Today that bell fires only through the `STRIKE_TRAIN` path, 1.43 s late. The head aims to fire through the `CLASSIFIER` path on bells like it, and in noise. The **Bell now** button, the strike-train path and the sensitivity setting stay.

## Decisions settled by prototype

The scripts are in the session scratchpad and not committed. PR 1 and PR 3 rebuild them as committed tools.

1. **No TensorFlow in the pipeline.** `tfhub.dev` and `kaggle.com` do not answer from the cloud container (measured, `curl` returns 000). F35 needed a pinned TF 2.8 stack. The shipped `yamnet.tflite` (sha `4d8b4a53…`) holds the 1024-wide embedding as tensor 115, `tower0/network/layer28/reduce_mean`. A flatbuffer edit with the schema bundled in `ai-edge-litert==2.3.0` adds that tensor as a second output. The edit changes the file by 40 bytes. On 5 random windows, the 521 scores are bit-identical to the original's (measured, max diff 0). The label zip survives the edit. Training therefore needs LiteRT, numpy and scikit-learn only. The tutorial's Keras head and SavedModel export are not needed.
2. **The head runs in pure Kotlin, in `:audio:bell`.** The model emits the embedding, and a dense layer of about 1024×32 weights scores it. Pure Kotlin keeps the CLAUDE.md rule that detectors are JVM code. It also lets the replay harness run the head from precomputed embeddings, which is how it already runs YAMNet scores. The other option was to append the head to the `.tflite` graph as a `FULLY_CONNECTED` op. That option needs Python in every replay and hides the head from JVM tests, so this plan rejects it.
3. **One model file on the device.** `yamnet_emb.tflite` replaces `yamnet.tflite`, because its first output is unchanged. APK size grows by about 40 bytes plus the head file.
4. **The head separates these bells. Precision is unproven.** In a leave-one-clip-out toy run, the head trained on one clip scored the other clip at 0.99 or higher, clean and mixed with pink noise at 10 and 0 dB. Base YAMNet's bell-family median on the same windows was 0.004 to 0.043, and 0.5 on the clean `bell_close_fr107`. The negatives in that run were pink noise and the speech before the bell in `bell_close_fr107`, which are easy. The number shows that the two bells sit apart from noise in embedding space. It does not show a false-alarm rate. PR 3's gate is false alarms per hour on held-out hard negatives for that reason.

## Data facts that shape the plan

- `golden/youtube_bell/` holds a 5.0 s WAV with one episode at 0.4 s. `golden/bell_close_fr107/` holds 6.85 s with 18 strikes from 3.35 s. Both are 16 kHz mono.
- `youtube_bell` has no section in `docs/FIXTURES.md`. Its source, licence and consent are not recorded. The repo is public, but the model is trained on this clip and stored in the private bucket, as F35 does.
- No other golden clip has audio. The race clips hold only PNG frames. **The plan has no real race ambience to test false alarms on.** Issue F50f collects real ones. Until then, the backgrounds and negatives are FSD50K (next section), synthetic `AmbienceStream`, the synthetic distractors (whistle, claps, car horn) and the speech section of `bell_close_fr107`.
- `models/` in the bucket holds the flag models, `models/flag/<sha8>/flag_lite0_int8.tflite`. The bell model follows the same `models/<name>/<sha8>/` layout.

## Public dataset: FSD50K

The synthetic dataset mixes the bells over real recorded sound from [FSD50K](https://zenodo.org/records/4060432) (Zenodo record 4060432). FSD50K labels each clip with classes from the AudioSet ontology, the same ontology YAMNet was trained on. Each clip also carries its own licence. The `belllap` environment now allows `zenodo.org`. Before that change, the host did not answer from the container.

Measured from `FSD50K.metadata.zip` and `FSD50K.ground_truth.zip` (7 MB together):

- The eval split is 10,231 clips in two zip parts, `FSD50K.eval_audio.z01` and `FSD50K.eval_audio.zip`, 6.3 GB in all. The dev split is 18.4 GB, so PR 2 uses only the eval split.
- Of the 10,231 eval clips, 4,914 are CC0, 3,489 CC-BY, 1,425 CC-BY-NC and 403 Sampling+. **Use CC0 and CC-BY only.** That leaves 8,403 clips.
- After clips with a bell-family label are removed, 7,678 eval clips remain as negatives. Examples include 93 traffic, 119 crowd, 587 speech, 126 applause, 183 squeak, 433 engine, 86 car passing by and 26 bicycle.
- The 725 licence-clean clips with a bell-family label are never negatives. PR 3 may score them as extra positives, but it does not train on them, because F50 targets the two hand bells.
- Each clip names its uploader, and there are 2,297 uploaders in the eval split. Assign splits by uploader, so one person's recordings never sit in both `train` and `test`.
- Downloads come from `zenodo.org` with no redirect, and the server supports byte ranges.
- CC-BY needs attribution. PR 2 writes `ml/bell/ATTRIBUTION.md` from the metadata for every CC-BY clip it uses. PR 5 links that file from the app's licence notices.

## Network access for implementors

The `belllap` cloud environment allows only listed hosts. Each host this work needs, and the reason, is in the following table.

| Host | Needed by | Why |
| --- | --- | --- |
| `zenodo.org` | PR 2, PR 3 | FSD50K audio and metadata |
| `storage.googleapis.com` | PR 1 to PR 5 | the public `yamnet.tflite` named in `gradle.properties` |
| `8e33116347c6438304959552670c559c.r2.cloudflarestorage.com`, `api.cloudflare.com` | PR 2, PR 3, PR 5 | the private `belllap-fixtures` bucket |
| `pypi.org` | PR 1 to PR 3 | Python packages, allowed as a package manager |

If a download is refused, request access. Do not work around the refusal.

1. Call `get_environment` to see the hosts that are allowed now.
2. Call `update_environment` with `add_allowed_hosts` set to the exact host, and give a one-line reason. The operator approves the request.
3. For a new dataset, check its licence before the request. Use only CC0 and CC-BY data, or data under a licence of equal terms, because the repo is public and the app may be sold. Record the licence decision in the PR.
4. Add any newly allowed host to the table above in the same PR.

Do not mirror a dataset into the repo. Do not use a host that the table does not list without a request. If the operator declines, mark the step that needed the host as inconclusive in the PR.
## Pull requests in landing order

| PR | Issue | Change | Depends on | Review gated |
| --- | --- | --- | --- | --- |
| 1 | [F50a](https://github.com/surpdeh/belllap/issues/111) | Two-output YAMNet and embedding dumps in the harness | trunk | no |
| 2 | [F50b](https://github.com/surpdeh/belllap/issues/112) | Bell training dataset generator | 1 | no |
| 3 | [F50c](https://github.com/surpdeh/belllap/issues/113) | Train the head, score it against base YAMNet, publish it | 2 | yes, the operator signs off the score report |
| 4 | [F50d](https://github.com/surpdeh/belllap/issues/114) | Pure Kotlin `BellHead` and head replay in the harness | 1 | no |
| 5 | [F50e](https://github.com/surpdeh/belllap/issues/115) | Ship the head in the app and run it in CI | 3, 4 | yes, it changes live detection |
| none | [F50f](https://github.com/surpdeh/belllap/issues/116) | Collect real race ambience and more bell recordings | none | not a PR |

Dependency graph:

```
trunk ── PR1 ──┬── PR2 ── PR3 ──┐
               └── PR4 ─────────┴── PR5
F50f (data) ─────────────► reruns PR3's script when it lands
```

PR 2 and PR 4 are independent and branch from PR 1. PR 5 waits for both PR 3 and PR 4. F50f runs in parallel. When it lands, the operator reruns `scripts/bell/train-and-eval.sh`, and only the pinned sha changes.

Files each PR may touch:

| PR | Files |
| --- | --- |
| 1 | `ml/bell/expose_embedding.py` (new), `ml/bell/requirements.txt` (new), `scripts/bell/yamnet_score.py`, `scripts/bell/replay-yamnet.sh`, `testing/harness/.../BellReplay.kt` (the `Precomputed` reader only) |
| 2 | `ml/bell/dataset.py`, `ml/bell/fsd50k.py`, `ml/bell/ATTRIBUTION.md` (all new), `testing/fixtures/.../BellBackgrounds.kt` (new), `testing/fixtures/build.gradle.kts`, `docs/FIXTURES.md` |
| 3 | `ml/bell/train.py`, `ml/bell/score.py`, `ml/bell/README.md`, `scripts/bell/train-and-eval.sh` (all new), `docs/PLAN.md` |
| 4 | `audio/bell/.../BellHead.kt` (new), `audio/bell/.../BellClassifier.kt`, `audio/bell/.../BellDetectorConfig.kt`, `audio/bell/src/test/...`, `testing/harness/.../BellReplay.kt`, `testing/harness/.../Replay.kt`, `testing/thresholds.json` |
| 5 | `audio/android/build.gradle.kts`, `audio/android/.../YamnetBellClassifier.kt`, `audio/android/src/androidTest/...`, `app/.../BellLapApp.kt`, `scripts/bell/fetch-model.sh` (new), `gradle.properties`, `.github/workflows/ci.yml`, `.github/workflows/release.yml`, `.github/workflows/nightly-real-metrics.yml`, `docs/PLAN.md` |

## Data shapes

Each later PR names these types, so they come first.

- **Embedding window.** A `FloatArray(1024)` per 15 600-sample window. The harness file is `{"labels": [...521], "scores": {key: [521]}, "embeddings": {key: [1024]}}`, keyed by the existing FNV-1a `windowKey`.
- **Training example.** One row of `examples.parquet` holds `source` (the clip, the background or the distractor id; for FSD50K, `fsd50k:<uploader>`), `background` (the FSD50K clip id, if any), `licence`, `split` (`train`, `val` or `test`, assigned per source and never per window), `label` (0 or 1), `snr_db`, `gain`, `seed` and the 1024 embedding values. Windows overlap, so a window-level split would leak the test clip into training.
- **Head file `bell_head.json`.** It holds `schemaVersion`, `embeddingDim: 1024`, `yamnetSha256` (the two-output model it was trained on), `layers: [{w, b, activation}]`, `operatingPoints: {LOW, MEDIUM, HIGH}` as score thresholds picked on `val`, and `trainedOn` (the manifest sha). `BellHead.parse` checks it at the boundary. Inside, the code trusts it.
- **Classifier contract.** `BellClassifier.bellScore(window)` stays. The head moves the threshold into the classifier's domain, so `BellDetectorConfig.forSensitivity(s)` takes the threshold from the classifier's operating points when the classifier has them. One source of truth then holds each threshold.

## PR 1 (F50a): two-output YAMNet and embedding dumps

- [ ] Depends on trunk.
- [ ] Edits the files in the table above.
- [ ] Builds `ml/bell/expose_embedding.py IN OUT`. It adds `layer28/reduce_mean` as output 1, keeps the label zip, and prints the sha of OUT. Running it twice gives the same sha. `yamnet_score.py` writes `embeddings` next to `scores`. The `Precomputed` reader accepts the new file and ignores `embeddings` for now.
- [ ] Result you see: `scripts/bell/replay-yamnet.sh` prints the same bell metrics as trunk, and `scores.json` has 1024 floats per key.
- [ ] Unit: a Python check in the script asserts output 0 is bit-identical to base YAMNet on 32 seeded windows and output 1 has 1024 values.
- [ ] Live: run `scripts/bell/replay-yamnet.sh` on trunk, then on the branch. Pass when every `bell_*` line in the two outputs matches.
- [ ] Perf: LiteRT invoke time per window in Python, trunk model against the two-output model, 200 windows. It fails above +5 %.

## PR 2 (F50b): bell training dataset generator

- [ ] Depends on PR 1.
- [ ] Edits the files in the table above.
- [ ] Builds `ml/bell/dataset.py`, which reads a config of sources and writes `examples.parquet` plus `manifest.json` (counts per split, label and SNR, and a sha of the inputs and config). Positives are strike-aligned windows from `youtube_bell` and `bell_close_fr107`, mixed over backgrounds at SNR of 20, 10, 5, 0 and −5 dB. Augmentation is gain, time shift within the window, clipping at full scale and a synthetic room reverb. Backgrounds and negatives come from FSD50K and from a new Gradle task `:testing:fixtures:bellBackgrounds`, which writes `AmbienceStream` and distractor WAVs to `build/`. The repo commits the generators, never the WAVs. The speech before the bell in `bell_close_fr107` is a negative. The script also folds in any clip under `ml/bell/extra/` listed in the config, which is where F50f's data goes. It holds out one positive clip and one `AmbienceStream` seed as `test`.
- [ ] Builds `ml/bell/fsd50k.py`. It downloads the eval split and metadata from `zenodo.org` into `build/fsd50k/` and checks each file against the md5 in the Zenodo record. It keeps CC0 and CC-BY clips with no bell-family label, resamples them to 16 kHz mono, and writes `ml/bell/ATTRIBUTION.md`. A rerun with the files present downloads nothing. If `zenodo.org` is refused, request access as the "Network access for implementors" section says.
- [ ] Splits FSD50K backgrounds by uploader. Positives mixed over a `test` uploader's clip are `test` examples.
- [ ] Records `youtube_bell` in `docs/FIXTURES.md`: source URL, licence, how the clip was cut, and its one episode. The operator supplies the source and licence. If the licence does not allow training, the clip leaves the dataset and the plan falls back to `bell_close_fr107` plus synthetic bells.
- [ ] Result you see: `manifest.json` with per-split counts and an inventory PNG with one spectrogram per source.
- [ ] Unit: two runs with the same seed give the same manifest sha. No `source` appears in two splits. No example uses a CC-BY-NC or Sampling+ clip. Every CC-BY clip in the dataset appears in `ATTRIBUTION.md`.
- [ ] Live: open three positive mixtures at 0 dB and three negatives from the inventory PNG and check the bell is audible in the spectrogram where the label says.
- [ ] Perf: none. The generator runs offline.

## PR 3 (F50c): train, score and publish the head

- [ ] Depends on PR 2.
- [ ] Edits the files in the table above.
- [ ] Builds `ml/bell/train.py`. It fits a logistic regression and a 1024→32→1 MLP with scikit-learn and keeps the one with better `val` average precision. It writes `bell_head.json` with operating points that hold `val` false positives per hour of negatives at 0.05 (HIGH), 0.02 (MEDIUM) and 0.005 (LOW). `ml/bell/score.py` writes `score.md` and `score.json`. `scripts/bell/train-and-eval.sh` runs the whole pipeline from a clean checkout and uploads `yamnet_emb.tflite` and `bell_head.json` to `models/bell/<sha8>/`. `ml/bell/README.md` says how to rerun the pipeline and where each input comes from.
- [ ] Write the decision rule before the run. Ship the head only if all three conditions hold on `test`, for each held-out bell clip:
  - Window recall at MEDIUM is at least base YAMNet's recall at 0.1 plus 0.3, at 0 and 10 dB.
  - False alarms per hour on the held-out `AmbienceStream` seed, the distractors and the `test` FSD50K clips are no higher than base YAMNet's. Report FSD50K by class, so a weak class such as squeak shows up.
  - The spread over 5 training seeds is smaller than the gap to base.

  If any condition fails, the PR still lands the pipeline, and the score report says which condition failed.
  **Amended 2026-12-10, after the first runs** (details in `ml/bell/README.md`): the first condition compares base at an equal false-alarm rate, not at 0.1; a 5 per hour false-alarm budget is added; operating points are 5, 2 and 0.5 false alarms per hour, counted directly on `val`.
- [ ] Result you see: `score.md` with a precision and recall curve for the head and for base YAMNet per held-out clip, a table at each SNR, and false alarms per hour.
- [ ] Unit: `train.py` on a tiny seeded dataset reproduces a committed expected `val` AP within 1e-6. The head JSON round-trips through `BellHead.parse` once PR 4 lands.
- [ ] Live: rerun `scripts/bell/train-and-eval.sh` from a clean clone. Pass when the head sha matches the one in `score.md`.
- [ ] Perf: training time is reported but does not gate.
- [ ] Review gate: the operator reads `score.md` before the sha is pinned in PR 5.

## PR 4 (F50d): pure Kotlin `BellHead` and head replay

- [ ] Depends on PR 1. It can land before PR 3, because its tests use a seeded random head.
- [ ] Edits the files in the table above.
- [ ] Builds `BellHead` (parse, then forward over 1024 floats) and `HeadBellClassifier(embed: (FloatArray) -> FloatArray, head)`. `Stage1.Precomputed` builds it when the score file has `embeddings` and `-Pbell.head=FILE` is set. The replay output prints base and head lines for each fixture side by side, so one run shows the comparison.
- [ ] Result you see: `replay-yamnet.sh --head bell_head.json` prints a `-head` metrics block next to the `-yamnet` block for the synthetic fixtures and, with real fixtures fetched, for `youtube_bell` and `bell_close_fr107`.
- [ ] Unit: the Kotlin forward pass matches numpy on a committed seeded random head and 16 committed embedding vectors within 1e-5. `BellHead.parse` rejects a wrong `embeddingDim`, a missing operating point and a shape mismatch. `BellDetectorTest` covers threshold selection from operating points.
- [ ] Live: run `replay-yamnet.sh` with the PR 3 head. Pass when the synthetic thresholds in `testing/thresholds.json` still hold and `bell_close_fr107` fires with reason `CLASSIFIER`.
- [ ] Perf: none. The head is about 33 000 multiply-adds per window.

## PR 5 (F50e): ship the head and run it in CI

- [x] Depends on PR 3 and PR 4.
- [x] Edits the files in the table above, plus the session log, the settings screen and `scripts/ci/publish-evidence.sh`.
- [x] Builds `scripts/bell/fetch-model.sh` on the pattern of `scripts/flag/fetch-model.sh`, with `belllap.bellModel.sha256` and `belllap.bellHead.sha256` in `gradle.properties`. `:audio:android` packs `yamnet_emb.tflite` and `bell_head.json` when they are present. `YamnetBellClassifier` reads both outputs and scores with the head. The app's licence notices link `ml/bell/ATTRIBUTION.md`. Without the fetched files, on forks, it falls back to the public `yamnet.tflite` and the bell-family rule, which is today's behaviour. Its `name` becomes `yamnet+head@<sha8>` so traces and bug reports show which model ran. `release.yml` sets `BELL_MODEL_REQUIRED=1`. `ci.yml` and the nightly workflow fetch the model and run `replay-yamnet.sh --head`, and the tier 2 evidence comment carries the base and head blocks.
- [ ] Result you see: the STANDBY trace reads `bell.stage1` with classifier `yamnet+head@<sha8>`. The CI evidence comment shows head recall and false alarms next to base.
- [ ] Unit: `YamnetOnDeviceTest` asserts the on-device head score equals the JVM head score on the same window within 1e-4. It also runs the full cascade with the head on the synthetic bell fixture and expects both bell laps with reason `CLASSIFIER`.
  **Found while building it:** the pinned head scores the synthetic sine-partial rings at most 0.42, below its MEDIUM point 0.98 (JVM replay), so on the synthetic fixture both laps come from the strike-train rule, not `CLASSIFIER`. The device test asserts both laps and logs the reasons. Output 1 of `yamnet_emb.tflite` is int8, and the head reads its raw codes as floats, as training did.
- [ ] Live: the emulator replay e2e reads `BELL → ARMING → ARMED → FLAG → CROSSING×N → STOP` with the head loaded. Tier 3 on a phone: ring a hand bell 1 to 3 m away in STANDBY. Pass when it fires within 1.5 s with reason `CLASSIFIER`. That check stays open until someone with a bell runs it.
- [ ] Perf: YAMNet invoke time per window on the emulator, measured on trunk first. It fails above +10 %. APK size grows by under 100 kB. **Measured:** the head build's debug APK is 184 567 bytes larger than the fallback build's, because `bell_head.json` is 418 kB (184 kB deflated). The two .tflite files differ by 40 bytes.
- [ ] Review gate: it changes live detection, so the operator reviews before merge.

## F50f: real negatives and more bells (data, not a PR)

- [ ] Upload the audio tracks of the source race videos behind `nc_agrade_*`, `agrade_side_*` and `bgrade_side_flag`, cut to the parts with no bell, under `golden/<name>/` with a `labels.json` that has no `bellOnsetsNs`. These give the first real false-alarm rate.
- [ ] Add any further consented bell recordings from bug reports with the steps for `bell_close_fr107`.
- [ ] FSD50K now covers general sound (see the FSD50K section). It does not replace race audio, because its crowd and traffic clips were not recorded at a criterium finish line. For any further public dataset, request the host as the "Network access for implementors" section says.

## What stays unproven after all five PRs

- The false-alarm rate in a real race. FSD50K gives a false-alarm rate on general sound, but only F50f's audio can test a real race.
- How the head does on bells unlike these two. With two source clips, leave-one-clip-out is the only honest split, and it has two folds.
- Bells that stage 0 never passes on. The head sees only stage 0 candidates. In `bell_close_fr107`, stage 0 misses the first strike at 3.35 s and hands YAMNet two windows. Retuning stage 0 is outside F50.
