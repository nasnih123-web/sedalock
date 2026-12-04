# Worker D — R1 P0 ML Validation Report

- **Worker:** D (CAM++, AASIST-L, enrollment, offline pipeline, Persian challenge)
- **Date:** 2026-12-04 ~02:30–03:00 Asia/Tehran
- **Scope:** `~/workspace/sedalock` only. No commit/push (no git repo).
  No edits to `apps/client/src`, `android/.../lock/`, `android/.../fcm/`,
  `security.py`, auth/devices APIs, or `app/db`.
- **Note on concurrent work:** sibling R1 workers edited shared files
  during this run (`lock_pipeline.py` gained a model-version pre-check +
  `voiceprint_crypto` + try/finally wipe; `voiceprint.py` gained
  `DELETE /voiceprint` + audit log; `voiceprint_enroll.py` /
  `config.py` gained `speaker_model_version`). My edits were re-based
  onto their current on-disk content; nothing of theirs was reverted.
  Where a sibling already implemented one of my items, it is marked
  ALREADY-DONE-BY-SIBLING below instead of duplicated.

## 0. Real-run evidence (all numbers measured this run, not copied)

Model hashes recomputed (match `INITIAL_STATE.md`):
- CAM++ `3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx`
  28,281,164 B, SHA-256
  `aa3cfc16963a10586a9393f5035d6d6b57e98d358b347f80c2a30bf4f00ceba2`
- AASIST-L `aasist_l.onnx` 766,114 B, SHA-256
  `f43f0a638b52846f5d0e630c0a738d10e9306325945127c6f8662d559585f218`
- Silero VAD `silero_vad.onnx` 2,313,101 B, SHA-256
  `6b99cbfd39246b6706f98ec13c7c50c6b299181f2474fa05cbc8046acc274396`

Fixtures (all 16 kHz mono PCM16 WAV, decoded to float32 mono 16 kHz):

| file | duration | RMS | VAD speech |
|---|---|---|---|
| enroll-1.wav | 2.616 s | 0.0216 | 1.024 s |
| enroll-2.wav | 2.616 s | 0.0219 | 1.120 s |
| enroll-3.wav | 2.928 s | 0.0303 | 1.024 s |
| enroll-4.wav | 3.096 s | 0.0416 | 1.184 s |
| enroll-5.wav | 4.224 s | 0.0348 | 1.184 s |
| challenge-sample.wav ("شتر گل چهل و پنج") | 7.248 s | 0.0354 | 2.592 s |

Whisper (real run this session): model load 23.9 s, transcribe of
challenge-sample.wav 46.5 s → transcript "شطر گل چهل و پنج",
word_similarity vs reference = 0.800 exactly (same as Phase 1).

## 1. CAM++ validation — VERIFIED (with a NOT_VALIDATED threshold)

- 192-dim float32 output, L2 norm exactly 1.0 for all 6 fixtures
  (`speaker_verifier.py: extract_embedding` L2-normalizes; zero-norm
  raises). Input: 16 kHz mono float32 in [-1, 1] via
  `decode_audio_bytes` (soundfile; resample_poly when sr != 16 kHz;
  stereo downmixed by mean). Preprocessing steps as implemented:
  decode → float32 → sherpa-onnx 2.x streaming API
  (`create_stream` → `accept_waveform(16000, …)` → `compute`).
- Pairwise enroll cosines: 1-2 0.7845, 1-3 0.7169, 1-4 0.8331,
  1-5 0.7470, 2-3 0.6980, 2-4 0.7637, 2-5 0.6699, 3-4 0.7567,
  3-5 0.6986, 4-5 0.8225. **Min pairwise 0.6699** (≥ 0.55 enroll floor).
- Centroid (L2-normalized mean): norm 1.0. Enroll-vs-centroid:
  0.9131 / 0.8761 / 0.8658 / 0.9342 / 0.8810.
- **Genuine challenge-vs-centroid cosine: 0.7927** (≥ current 0.65
  default). Challenge-vs-each-enroll: 0.6926 / 0.7014 / 0.6605 /
  0.7352 / 0.7538.
- Tone "impostor" (440 Hz, same construction as
  `test_gate4_rejected_speaker`): challenge-vs-tone 0.0109,
  enroll-1-vs-tone 0.0827.
- Backend vs on-device: **NOT compared — cannot run here.** The
  on-device side (sherpa-onnx 2.0.1 Java) has never executed; same ONNX
  file but different runtime, resampling path and VAD segmentation.
  Rule implemented as code, not assumption:
  `speaker_verifier.py: BACKEND_DEVICE_SCORE_ALIGNMENT =
  "NOT_VALIDATED"` + `SpeakerVerifier.kt: SCORE_ALIGNMENT_STATUS =
  "NOT_VALIDATED"`, each with a comment forbidding direct score
  comparison until an alignment test runs the SAME audio through BOTH
  stacks and reports the delta. That test does not exist yet.
- **FAR / FRR / EER / ROC: NOT COMPUTABLE from fixture data.** One
  genuine speaker only (5 enroll + 1 challenge); no second human
  speaker exists in `tests/fixtures/`. The 0.65 threshold therefore
  **must NOT stand untested**: `SPEAKER_THRESHOLD_VALIDATION =
  "NOT_VALIDATED"` in `speaker_verifier.py` and asserted by
  `test_speaker_threshold_not_validated_marker`. Missing data: many
  genuine attempts from several speakers + impostor attempts from
  other human speakers + varied noise/rooms.
- Persian test scenarios: (a) genuine re-record pass at 0.800;
  (b) 60s-homophone failure at 0.222; (c) Arabic-Indic digits;
  (d) yeh/kaf; (e) ZWNJ; (f) shuffled order; (g) missing word;
  (h) digit-form hypothesis — all as tests in
  `tests/test_ml_validation_r1.py`.
- Status: **VERIFIED** for the model/pipeline facts;
  **NOT_VALIDATED** for the 0.65 threshold and FAR/FRR/EER.

## 2. AASIST-L validation — VERIFIED, with a KEY FINDING

- Real session: input `wav` shape `(batch, 64600)` float32,
  output `logits` shape `(batch, 2)`. Expected length 64600 samples
  (≈ 4.04 s); shorter inputs zero-padded, longer truncated — same in
  backend and native `AntiSpoof.kt`.
- Calibration: output IS logits `[spoof, bonafide]`; bonafide
  probability = softmax(logits)[1]. Verified against the real model:
  raw logits e.g. enroll-1 `[-1.3393, 1.4406]` → 0.9416;
  voice-like spoof `[13.0538, -11.2337]` → 0.0000. The single-logit
  sigmoid branch exists in code but was not observed (output is (2,)).
- Real bonafide_prob values (measured 2026-12-04):

| input | bonafide_prob | raw logits |
|---|---|---|
| enroll-1.wav (genuine) | 0.9416 | [-1.34, 1.44] |
| enroll-2.wav (genuine) | **0.5068** | [0.09, 0.12] |
| enroll-3.wav (genuine) | **0.4324** | [0.27, -0.00] |
| enroll-4.wav (genuine) | 0.7790 | [-0.54, 0.72] |
| enroll-5.wav (genuine) | 0.9873 | [-1.99, 2.36] |
| challenge-sample.wav (genuine) | 0.8491 | [-0.55, 1.17] |
| voice-like harmonic spoof 4 s | 0.0000 | [13.05, -11.23] |
| white noise 4 s | 0.0021 | [3.15, -3.03] |
| tone 440 Hz 2 s | 0.000001 | [7.20, -7.17] |
| silence 4 s | 0.5041 | [0.24, 0.25] |

- **KEY FINDING: two of five genuine samples score BELOW the 0.60
  gate (enroll-2 0.5068, enroll-3 0.4324).** A genuine verify attempt
  recorded like enroll-2/3 would be rejected at gate 2. The 0.60
  anti-spoof threshold is therefore NOT validated for genuine speech
  either. (Possible contributor: AASIST sees only the first 4.04 s,
  zero-padded for the 2.6–2.9 s samples; not proven — needs a study
  with more genuine recordings.) Pinned as a regression tripwire in
  `test_aasist_genuine_scores_vary_and_two_fall_below_threshold`
  (asserts the measured values ±0.02; deliberately does NOT assert
  all-genuine-pass).
- Spoof test list — tested: voice-like harmonic syllabic signal
  (VAD 3.456 s, passes duration gate, AASIST 0.0000 → rejected);
  white noise (VAD 0.00 s — never reaches the spoof gate via the API,
  model-level 0.0021); pure tone (VAD 0.00 s, model-level ~0.0).
  **Missing — no real spoof/replay samples exist:** no recorded replay
  attack, no TTS/voice-clone sample, no recorded-other-speaker sample,
  no noisy-environment genuine sample. Nothing was fabricated.
- Fail-closed: **VERIFIED + IMPLEMENTED.** `lock_pipeline.py` gate 2
  now maps a missing model to explicit `503 ANTI_SPOOF_UNAVAILABLE`
  (was generic 503 `MODEL_UNAVAILABLE`); test
  `test_anti_spoof_unavailable_is_503` proves it through the API.
  Native: `AntiSpoof` constructor/`bonafideProb` throw
  `IllegalStateException` on missing model / ORT failure; `VerifyPipeline`
  propagates it and `GuardService.verifySegment` catches it, drops the
  segment and never locks. There is deliberately NO new
  `VerifyOutcome` value (it would break GuardService's exhaustive
  `when`); the exception path IS the native ANTI_SPOOF_UNAVAILABLE
  signal — documented in `AntiSpoof.kt` + `VerifyPipeline.kt`.
- No "full deepfake resistance" claim exists anywhere in code/comments
  I own (grep for deepfake: zero hits). Scope note added to
  `anti_spoof.py` + `AntiSpoof.kt`: AASIST-L is a
  presentation-attack detector under this model, not full deepfake
  resistance; no such claim may be added without a spoof-corpus
  evaluation.
- Status: **VERIFIED** (model behaviour + fail-closed);
  **NOT_VALIDATED** for the 0.60 threshold on genuine speech and for
  any real replay/TTS attack (no such samples exist).

## 3. Enrollment re-check — IMPLEMENTED + VERIFIED (backend); PARTIALLY_FIXED (native)

- Backend `enroll-audio`: each of the 5 samples is validated
  INDEPENDENTLY on its own — format WAV, 16 kHz, mono, PCM16,
  duration 1.5–6.0 s (pre-existing) + **RMS ≥ 0.01 (R1 addition,
  `voiceprint_enroll.py: MIN_SAMPLE_RMS`)**. Test:
  5 silent WAVs → 422 `ENROLL_AUDIO_INVALID`. Real fixtures enroll
  200 (RMS 0.021–0.042). Deliberately NO VAD-duration check on
  enroll: genuine fixtures have VAD speech 1.024–1.184 s, i.e. BELOW
  the 1.2 s verify gate — a VAD check would reject genuine samples
  (documented in code).
- Multi-vector vs centroid: the code uses a **single centroid**
  (L2-normalized mean of the 5 embeddings). That is the right choice
  for the current design: the schema stores one 192-dim vector per
  user (`voiceprints.centroid_embedding`, pgvector HNSW) and the
  verify gate is a single cosine. Multi-vector storage would need a
  schema change + per-attempt multi-compare; no mission requirement
  for it was found. Intra-speaker spread is recorded as
  `intra_speaker_std` (std of pairwise cosines) for quality signal.
- Re-auth: **VERIFIED.** `sync`, `enroll-audio` and `delete` all
  require `get_current_user` (valid JWT access token); without a
  token all three return 401 (test
  `test_voiceprint_endpoints_require_auth`). Re-enrollment overwrites
  the existing voiceprint only after that auth (test: two consecutive
  enrolls both 200). No separate password re-auth step exists;
  adding one would break the TS client contract — **owner decision
  pending** whether password re-auth is required for re-enrollment.
- Full delete + re-enroll: **ALREADY-DONE-BY-SIBLING** (backend).
  `DELETE /api/v1/voiceprint` exists in `voiceprint.py` (JWT auth,
  deletes the row, writes `VOICEPRINT_DELETED` audit row, 404 when
  none). Verified by test `test_delete_voiceprint_then_reenroll`:
  enroll → delete 200 → delete again 404 → re-enroll 200.
  Native `deleteLocalVoiceprint` (VoiceLockPlugin, not my file)
  clears the TrustStore centroid + `has_local_voiceprint` flag and
  deletes every file in `<filesDir>/enroll/` (the on-disk PCM).
  Two follow-ups for other owners, NOT done here: the plugin comment
  "There is no DELETE /voiceprint endpoint on the server" is now
  stale (endpoint exists — TS/native should call it on delete), and
  no TS/native caller of DELETE exists yet.
- Native finalize gaps (found, helper added, wiring NOT mine):
  `recordEnrollmentSample` gates each sample at record time
  (duration ≥ 1200 ms, RMS ≥ 0.01 — verified in code), but
  `finalizeVoiceprint` does NOT re-validate the samples read back
  from disk and does NOT check pairwise coherence, while backend
  enroll rejects coherence < 0.55. Added
  `VerifyPipeline.checkEnrollmentCoherence()` (min pairwise cosine,
  throws below 0.55) with a WIRING GAP comment: the plugin owner
  must call it before `computeCentroid()`. Until then, native
  enrollment coherence is UNENFORCED.
- Status: backend **VERIFIED**; native coherence **PARTIALLY_FIXED**
  (helper exists, unwired).

## 4. Offline pipeline — IMPLEMENTED (native ml/), NOT_VERIFIED on device

- Mode distinction implemented in `VerifyPipeline.kt`:
  `VerifyMode.ENHANCED` (default) = full 4-gate chain
  (RMS → VAD → anti-spoof → phrase → speaker);
  `VerifyMode.CONVENIENCE` = local-only quick check
  (RMS → VAD → speaker only; anti-spoof and phrase gates are SKIPPED
  and stay null — null means "never ran", never "passed").
  Convenience proves neither liveness nor the phrase and must never
  drive a remote-lock decision (documented in code). `GuardService`
  calls `verify(samples, centroid, threshold)` with no mode → default
  ENHANCED, so current guard behaviour is unchanged; mode selection
  wiring in the guard belongs to the guard owner.
- Full decision fields added to `VerifyResult` (all with defaults, so
  existing tests/callers keep compiling): `speechDetected`,
  `phraseMatched`, `speakerScore` (= `cosineScore`),
  `antiSpoofScore` (= `bonafideProb`), `audioQuality` (= RMS),
  `modelHealth` (`"ok"` whenever a result exists — construction
  itself fails closed on missing models), `voiceprintAvailable`,
  `guardActive` / `deviceLockReady` (null here — VerifyPipeline
  cannot know them; the caller fills them when copying into its
  audit record), `verifyMode`. NOTE: the native audit record
  (`AuditLogStore`, lock/ — not my file) still carries only
  `cosineScore`/`phraseMatched`/`outcome`; wiring the new fields
  into it is the guard owner's job.
- Resources (no runtime measurement possible here): on-device
  download total **1,070,047,493 B ≈ 1.07 GB (≈ 0.997 GiB)** —
  CAM++ 28,281,164 + VAD 2,313,101 + AASIST-L 766,114 + Whisper int8
  encoder 676,517,811 + decoder 361,352,573 + tokens 816,730.
  Pinned as `ModelManager.TOTAL_DOWNLOAD_BYTES`. Runtime RAM was NOT
  measured on any device (no device, no build here); the RAM cost of
  holding Whisper encoder+decoder plus the other sessions at once is
  unmeasured until an on-device run.
- Status: **IMPLEMENTED_NOT_VERIFIED** (Kotlin uncompiled — Gradle
  build still blocked in this VM: SDK installed 2026-12-04 ~02:30,
  but JVM networking denied by the runtime other_tcp gate).

## 5. Persian online challenge — IMPLEMENTED (backend + native mirror)

- Normalization: pre-existing (yeh/kaf `ي→ی`, `ك→ک`, `ة→ه`; ZWNJ
  removal; punctuation strip incl. `_`; whitespace collapse;
  Persian + ASCII digits → words). **R1 addition: Arabic-Indic
  digits ٠-٩ now convert too** (backend `persian_asr.py` +
  native `PersianAsr.kt`); previously an ASR transcript containing
  `٦٥` could never match "شصت و پنج". Tests added for both.
- Atomic consumption: **VERIFIED (pre-existing).** `redis.getdel`
  consumes the challenge on first use; replay → 410
  `CHALLENGE_EXPIRED` (existing test
  `test_challenge_replay_after_quiet_audio`; FakeRedis `getdel` is
  atomic under its lock, real Redis GETDEL is atomic).
- Session binding: **VERIFIED (pre-existing).** Challenge record
  stores `user_id` + `device_id`; `run_verify_and_lock` rejects
  mismatches with 410.
- Attempt limits: **VERIFIED (pre-existing).** 3 failed lock attempts
  per device in 120 s → 300 s lockout (`rate_limit.py`, 429
  `LOCKOUT_ACTIVE`); emergency PIN stays usable during lockout by
  design.
- Combined phrase check: **IMPLEMENTED.** `phrase_check()` (backend)
  + `phraseCheck()` (native, exact mirror) evaluate F1 similarity +
  word presence + token-order (LCS) together; the phrase passes only
  when ALL THREE clear their floors (0.80 / 0.80 / 0.50). The 0.80
  similarity is no longer a hard truth alone: gate 3 in
  `lock_pipeline.py` uses `phrase_check` and returns the three
  scores + missing words in the 403 `REJECTED_PHRASE` details.
  Both real cases discriminate correctly: FAIL "زیتونی یوز شستو
  پانچ" → sim 0.222 / presence 0.20 / order 0.20; PASS "شطر گل چهل
  و پنج" → sim 0.800 / presence 0.80 / order 0.80. A shuffled
  reading scores F1 1.0 but fails the order floor (test added).
  **Thresholds NOT_VALIDATED on broad data** (documented in code +
  report): the 0.50 order floor is an R1 judgment call; a real study
  needs many genuine + adversarial reordered readings.
- ASR ≠ speaker auth: **VERIFIED + documented.** Module docstring in
  `persian_asr.py` and comments in gate 3 (both stacks) state that
  an ASR match proves the phrase was spoken, never WHO spoke it;
  speaker identity is gate 4 only. No code treated an ASR match as
  speaker authentication (grep found none).
- 60s exclusion: **NOT implemented — flagged OWNER DECISION, pending.**
  `challenge.py` still generates numbers 10–99 including 60–69
  (`شصت` vs ASR `شست`). The fix (exclude the 60s) is NOT applied by
  this worker per the task.
- Status: **IMPLEMENTED** (backend verified by tests; native mirror
  **IMPLEMENTED_NOT_VERIFIED** — Kotlin uncompiled).

## 6. Vosk — REMOVED (decision with evidence)

- Evidence it is not needed anywhere: no `import vosk` in any app
  code; `vosk` not installed in the backend venv; backend ASR is
  faster-whisper only; on-device ASR is sherpa Whisper int8; no
  offline-ASR fallback role exists for Vosk in either stack.
- Removed: `vosk-model-small-fa-0.42.zip` (53,431,220 B) + extracted
  dir (97 MB) — **~148 MB freed**. Files preserved only in the R1
  pre-fix snapshot `~/workspace/sedalock-snapshot-R1-pre.tar`
  (verified present in the tar before deletion).
- References removed: `infra/scripts/fetch_models.sh` §5 + URL +
  manifest vosk lines (steps renumbered 1/4–4/4);
  `MANIFEST.sha256` vosk line; `infra/.env.example`
  `SEDALOCK_VOSK_MODEL`. Remaining "vosk" hits in the tree are only
  the removal notes themselves (plus the historical PHASE1-REPORT.md,
  intentionally untouched as a record). `bash -n` on the edited
  fetch script: OK.
- Status: **IMPLEMENTED + VERIFIED** (no remaining live references;
  full-suite run below covers the removal).

## 7. Test results

- New file `tests/test_ml_validation_r1.py`: **21 passed**
  (46.38 s; run 2026-12-04 ~03:00 Tehran).
- Full backend suite: **87 passed, 2 skipped, 0 failed in 195.08 s**
  (`.venv/bin/python -m pytest -q -p no:cacheprovider`, run
  2026-12-04 ~03:05 Tehran). The 2 skips are the Gate-4 tests
  (`test_gate4_full_pass_genuine_recording`,
  `test_gate4_rejected_speaker`): RAM guard — 1.63 GiB MemAvailable
  vs 2.5 GiB required. Not forced. (Suite grew from 49 to 89 tests
  during R1 as sibling workers added their own test files; all green.)

## 8. Files changed (Worker D)

Backend:
- `apps/backend/app/ml/persian_asr.py` — Arabic-Indic digits;
  `phrase_check()` + floors + NOT_VALIDATED note; ASR-not-auth note.
- `apps/backend/app/ml/speaker_verifier.py` —
  `SPEAKER_THRESHOLD_VALIDATION` / `BACKEND_DEVICE_SCORE_ALIGNMENT`
  = `"NOT_VALIDATED"` with docstring.
- `apps/backend/app/ml/anti_spoof.py` — scope/calibration docstring
  (no deepfake-resistance claim).
- `apps/backend/app/services/lock_pipeline.py` — gate 2
  `ANTI_SPOOF_UNAVAILABLE` (503); gate 3 combined `phrase_check`
  with details in the 403.
- `apps/backend/app/api/voiceprint_enroll.py` — per-sample RMS
  ≥ 0.01 (`MIN_SAMPLE_RMS`); no-VAD-check rationale in comment.
- `apps/backend/tests/test_ml_validation_r1.py` — NEW, 21 tests.

Native (ml/ only — UNCOMPILED):
- `.../ml/VerifyPipeline.kt` — `VerifyMode` (ENHANCED/CONVENIENCE),
  full decision fields on `VerifyResult`, combined gate 3,
  `checkEnrollmentCoherence()` + wiring-gap note.
- `.../ml/PersianAsr.kt` — Arabic-Indic digits, `phraseCheck()` +
  `PhraseCheckResult` (mirror of backend).
- `.../ml/SpeakerVerifier.kt` — `SCORE_ALIGNMENT_STATUS`.
- `.../ml/ModelManager.kt` — `TOTAL_DOWNLOAD_BYTES` + RAM note.
- `.../ml/AntiSpoof.kt` — ANTI_SPOOF_UNAVAILABLE mapping + scope note.

Vosk removal:
- Deleted `app/ml/models/vosk-model-small-fa-0.42{,.zip}` (~148 MB);
  edited `infra/scripts/fetch_models.sh`,
  `app/ml/models/MANIFEST.sha256`, `infra/.env.example`.

NOT touched (other workers / out of scope): `VoiceLockPlugin.kt`
(finalize coherence wiring + stale DELETE comment),
`GuardService.kt` / `AuditLogStore.kt` (mode wiring + audit fields),
`ServerApi.kt` / TS client (DELETE caller), `challenge.py` (60s
exclusion = owner decision), `security.py`, auth/devices APIs,
`app/db`, existing test files.

## 9. Open items for the coordinator / owner

1. **0.65 speaker threshold NOT_VALIDATED** — needs a threshold
   study: several speakers, genuine + impostor attempts, varied
   rooms/noise. FAR/FRR/EER/ROC uncomputable until then.
2. **0.60 AASIST threshold NOT_VALIDATED on genuine speech** — 2/5
   genuine fixtures score below it. Needs genuine-speech score
   distribution study; consider whether the 4.04 s truncation /
   zero-padding depresses short samples.
3. **No real spoof samples exist** (no replay, TTS, voice-clone).
   Anti-spoof claims rest on synthetic signals only.
4. **60s homophone exclusion — OWNER DECISION pending** (not
   implemented here).
5. **Password re-auth for re-enrollment — OWNER DECISION pending**
   (JWT auth verified; no password step exists).
6. **Native finalize coherence unwired** — plugin owner must call
   `checkEnrollmentCoherence()`; stale "no DELETE endpoint" comment
   + missing DELETE caller for TS/native.
7. **Native audit record** still lacks the new decision fields —
   guard owner to wire `VerifyResult` fields into `AuditLogStore`.
8. **Kotlin uncompiled** — Gradle build blocked by JVM networking
   (other_tcp gate); all native changes are
   IMPLEMENTED_NOT_VERIFIED (brace-balanced, existing unit-test
   call signatures preserved).
9. Cross-worker observation (not mine to fix): `infra/.env.example`
   has `SEDALOCK_MODEL_VERSION=campplus-v1` while
   `settings.speaker_model_version` is
   `3dspeaker_campplus_zh_en_16k_v1` — config drift worth a look.
