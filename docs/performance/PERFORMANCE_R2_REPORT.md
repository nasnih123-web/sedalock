# SedaLock — Performance Optimization R2 Report

**Mission:** Increase SedaLock's speed and smoothness noticeably WITHOUT changing even one part of the UI. The current UI is part of the product identity. Speed must come from engineering, NOT from degrading visuals.

**Repo:** `nasnih123-web/sedalock` (public since 2026-12-05 ~18:13), branch `main`
**Basis:** latest HEAD at mission start. Last speed commit `d44db534cee24552d3e5c00b70624f7f3cc6d499`.
**Status:** Implemented in the WORKING TREE ONLY. **No commit, no push, no merge, no release.** No workflow change, no secret touched, no password reset.
**Date:** 2026-12-05 (R2 mission, same day as the d44db534 combined build, run 14 / Release `debug-apk-14`).

**Priority (as ordered by the mission):** Performance Optimization > reducing useless Renders > reducing processing latency > memory management > model optimization.

**Headline result:** The UI was restored to the pre-`d44db534` original Glisse appearance (verified byte-identical for the design files and by headless-Chrome computed styles + screenshots), the initial JS bundle shrank by 23.41 KB (5.86 KB gzip), the audio pipeline is now bounded with per-gate timing logs, and the backend no longer blocks its event loop on ML inference. On-device numbers are NOT_VERIFIED (no Android device in this VM) — the timing logs added in R2 exist precisely so the POCO X5 can now produce them.

---

## 1. Baseline (before R2)

The "before" reference is the `d44db534` working tree (frozen aurora, halved blur, low-power-glass default ON, throttle hole closed). The user reported the app was STILL very slow on the POCO X5 after that build AND rejected its visual degradations — so R2's "before" for UI purposes is the RESTORED original appearance (Section 1), while the "before" for measurable VM numbers is the `d44db534` tree below.

### 1.1 Measurable in this VM (recorded 2026-12-05, before any R2 change)

| Metric | Before (d44db534 tree) |
|---|---|
| Frontend typecheck (`npx tsc --noEmit`) | Clean, exit 0 (~7.1 s) |
| Frontend build (`npm run build`) | Success, vite 1.66 s |
| Initial JS `index-*.js` | 499.63 KB (gzip 149.93 KB) |
| CSS `index-*.css` | 83.94 KB (gzip 16.27 KB) |
| `dist/` total | 684 KB |
| Frontend tests (`npm test`) | 13 files, **49 passed**, 0 failed, 18.65 s |
| Backend tests (`.venv/bin/python -m pytest -q`) | **96 passed, 2 skipped**, 125 warnings, 56.91 s |

### 1.2 User-reported on-device baseline (POCO X5 5G, labelled as user-reported)

- App "very slow" / "terrible": typing in login fields lagged, button taps felt delayed, scrolling was not smooth.
- This was true even with the `d44db534` fixes in the `debug-apk-12` / `debug-apk-14` builds (frozen aurora, halved blur, render throttle). The user explicitly corrected the assumption that the slowness came from the network/login error: the app itself is slow, independent of connectivity.
- The `d44db534` visual changes (static aurora, reduced blur, low-power-glass ON by default) were REJECTED by the user. R2 reverts them (Section 3.1).

### 1.3 On-device metrics that could NOT be baselined here

Cold Start to dashboard, first-page display time, Tab change time, Sheet open time, dropped frames, Frame Time, average CPU, RAM/PSS, audio event response latency, full offline command processing time, per-gate backend time, Remote Lock request time, battery usage — all **NOT_VERIFIED** (no Android device, no profiling tools in this VM). No numbers are fabricated in this report. The per-gate timing logs added in R2 (§4, §5) are the instrument that will produce these numbers on-device.

---

## 2. Bottlenecks identified

### 2.1 The d44db534 diagnosis (visual cost) — and why R2 does NOT use its fix

The aurora animation + frosted-glass blur is genuinely expensive on a mid-range GPU: `AuroraBackdrop` runs a 24 s infinite gradient animation, and every glass card/field recomputes its `backdrop-filter` blur over the moving background every frame. `d44db534` "fixed" this by freezing the animation, halving the blur, and turning low-power glass ON by default. That trades away the product's visual identity. **R2 rejects that trade.** The visuals stay exactly as designed; the speed must come from the engineering below. If a proposed optimization would change the visuals, it was NOT applied and is recorded as rejected (§10).

### 2.2 React (Section 4)

1. The `isSpeech` subscription in `App.tsx` re-rendered the WHOLE app tree on every VAD flip.
2. Bare `useAppStore()` / `useGuardStore()` calls (no Selector) subscribed components to the entire store.
3. `audioLevel` and `isSpeech` were written by two separate `set()` calls per audio event (two subscriber notifications).
4. `shouldForwardAudioLevel` did NOT really queue the deferred speech state — a flip inside the throttle window was dropped, not deferred (and the earlier "fix" let speech-flag changes bypass the time gate entirely, so a noisy room could re-render the app up to 12×/s).
5. All five heavy screens (RemoteLockPortal, SecuritySettings, VoiceEnrollment, AuditLogSheet, SafeTestModal) were in the initial JS bundle.

### 2.3 Kotlin + audio pipeline (Section 5)

1. The verify queue was unbounded (`Executors.newSingleThreadExecutor()` → unbounded `LinkedBlockingQueue`).
2. Two allocations per 100 ms audio chunk (`chunk.copyOf(read)` + `AudioUtils.pcm16ToFloat(...)`).
3. `AntiSpoof.bonafideProb()` allocated a fresh `FloatArray(64,600)` (~258 KB) on EVERY call.
4. Inference could lag behind segment production with no expiry — a burst backlog could run stale audio through the gates.
5. No per-engine timing existed, so on-device gate cost was unmeasurable.
6. `ModelManager.ensureModelsLoaded()` documented "off main thread" but did not enforce it.
7. No observability for ONNX session churn (a session created more than once per process would be silent).

### 2.4 Backend (Section 6)

1. **The main bug:** CPU-intensive inference (VAD, AASIST-L, Whisper, CAM++) ran DIRECTLY inside `async` functions, blocking the event loop for the whole verify (Whisper alone can take seconds).
2. No bound on concurrent verify pipelines or concurrent Whisper executions.
3. Models could be (re)loaded on the request path; no warm-up.
4. Synchronous FCM send (`firebase_admin.messaging.send`) blocked the loop on the lock path.
5. Audio upload size trusted the `Content-Length` / `UploadFile.size` header; a stream with an unknown size was unbounded.
6. Risk (not yet a bug): an `AsyncSession` could be passed into a worker thread, which would break it.

### 2.5 ML / Whisper (Section 7)

- On-device Whisper Small int8 has a published Persian FLEURS WER of 55.8% vs 18.7% for large-v3-turbo — but WER is not the phrase-pass rate, and NO fixed-phrase FAR/FRR is published for ANY candidate, so no model change can be justified from published data alone.
- The expected phrase is a per-user CUSTOM phrase (`config.customPhraseFa`), not one fixed phrase — any keyword-spotting option must cope with arbitrary user-chosen Persian phrases.

---

## 3. React changes (Sections 1–3 of the mission)

### 3.1 Section 1 — UI restore: d44db534 visual changes REVERTED

The original Glisse appearance is restored. These files are now **byte-identical to HEAD** (verified with `git diff --quiet HEAD`):

| File | What was removed/restored |
|---|---|
| `apps/client/src/components/backdrop/AuroraBackdrop.css` | Removed the `.aurora-backdrop--static::before { animation: none }` rule. Byte-identical to HEAD. |
| `apps/client/src/main.tsx` | Removed the Capacitor import and the `data-native` attribute setting. Byte-identical to HEAD (nothing else needed `data-native`, so it is gone entirely). |
| `apps/client/src/theme/glisse-tokens.css` | Removed the whole d44db534 appended block: the `[data-native]` blur reductions (8 px / 12 px) AND the `[data-glisse-refraction="off"] .lg-glass { backdrop-filter: none }` rule (also added by d44db534). Byte-identical to HEAD. The toggle's pre-existing effect remains: `App.tsx` still sets `data-glisse-refraction="off"` and Glisse itself skips the refraction lens fitting — the toggle still does something, it just no longer kills the blur. |

Other Section 1 changes:

- `apps/client/src/components/backdrop/AuroraBackdrop.tsx` — removed the Capacitor import and the `aurora-backdrop--static` class; the animation runs on all platforms again.
- `apps/client/src/store/useAppStore.ts` — fresh-install default `lowPowerGlass: false` again; Capacitor import removed.
- `prefers-reduced-motion` untouched (was already respected in the CSS, still is).
- **Restoration confirmed live** (headless Chrome computed styles on the built app): `--lg-blur: 22px`, aurora `animation: aurora-drift 24s`, glass `backdrop-filter: blur(22px) brightness(1.1) saturate(1.7)`, RTL, Vazirmatn font. The Settings screenshot shows the low-power toggle OFF on a fresh install.

#### Controlled migration for saved `lowPowerGlass` (imposed vs chosen)

New persisted field `lowPowerGlassChosen` (default `false`). `setLowPowerGlass` — called ONLY by the Settings toggle — now writes `{ lowPowerGlass, lowPowerGlassChosen: true }` in one write, so calling it IS the explicit-choice record. Persist `version: 1` with `migrate`: if stored version < 1 AND `lowPowerGlass === true` AND `lowPowerGlassChosen !== true`, reset to `false` (the imposed d44db534 default); a stored value WITH the marker is kept exactly.

Known edge, documented in code: a user who explicitly enabled low-power *before* the marker existed also has no marker and is reset once — they re-enable with one tap in Settings and the marker then protects the choice. Covered by 4 tests in `src/test/lowPowerGlassMigration.test.ts` (imposed → false, marked → kept, false untouched, toggle records the marker).

### 3.2 Section 2 — React optimization

- **`AuroraBackdrop.tsx`** now subscribes to the guard store itself (`useGuardStore(s => s.isSpeech)`) and takes no props. `App.tsx` no longer reads `isSpeech` at all, so a VAD flip re-renders only the backdrop — not the whole tree.
- **`App.tsx` and `AppTabBar.tsx`:** bare `useAppStore()` replaced with one selector per field. Grep-verified: **no bare `useAppStore()` / `useGuardStore()` / `useAuthStore()` calls remain anywhere in `src`**.
- **`store/useGuardStore.ts`:** new `setAudio(audioLevel, isSpeech)` — ONE `set()` per audio event instead of two separate writes (two subscriber notifications → one).
- **New `src/lib/audioLevelGate.ts`:** `shouldForwardAudioLevel` moved here unchanged (same 200 ms / 0.02 gate; `GuardDashboard` re-exports it so the existing test still imports from there), plus `createAudioLevelGate` with a **real pending slot**: a speech flip inside the window is stored (latest value wins) and a timer forwards it at `lastMs + 200` even if the stream then goes quiet; a direct forward cancels/supersedes the queued value; `flush()` / `cancel()` / `reset()` for the stop path. `GuardDashboard` feeds every `onAudioLevel` post through one `gate.post(rms, speech)` call and uses `setAudio` for forwards and the stop path; `unsubscribeAll` cancels the pending slot and resets the throttle baseline so a stale flip can never light the glow after stop and a restart forwards immediately.
- **Lock logic untouched** — `isSpeech` still drives only the glow; the native Android engine remains the security decision reference.
- **No `React.memo` added, deliberately:** after subscription isolation each component re-renders only when state it renders changes; `AuroraBackdrop` and `GuardDashboard` take no props, so memo would be a no-op.
- **Tests:** new `src/test/audioLevelGate.test.ts` (8 tests, manual clock + manual timers, deterministic): rapid true/false chatter coalesces to one delayed write carrying the last value; the last value is delivered even when the stream goes quiet; delivery at exactly the first allowed moment (200 ms); direct forward supersedes queued; `cancel()` drops; `flush()` delivers immediately; level-only changes dropped, not queued; `reset()` restores immediate forward. Existing `audioLevelThrottle.test.ts` (7 tests) unchanged and passing. `backdrop.test.tsx` updated to drive the store instead of props; `auroraNative.test.tsx` deleted and replaced by `auroraAnimation.test.tsx` (pins: no static class ever, speech glow still toggles).

### 3.3 Section 3 — Code splitting

Lazy-loaded via `React.lazy` + `Suspense` (all named exports wrapped to default):

| Screen | Where lazy-loaded |
|---|---|
| `RemoteLockPortal` | `App.tsx` |
| `SecuritySettings` | `App.tsx` |
| `VoiceEnrollment` | `App.tsx` |
| `SafeTestModal` | `GuardDashboard.tsx` |
| `AuditLogSheet` | `GuardDashboard.tsx` |

New shared fallback `src/components/LazyFallback.tsx` — centred Glisse `Spinner` on the aurora background (`role="status"`), the app's own loading look, no blank/foreign flash. Overlays use mount-on-first-open (chunk loads on first open, then stays mounted) so close animations and local state survive close/reopen (VoiceEnrollment keeps enrolment progress; AuditLogSheet keeps rows); tab screens were already conditional on tab, so plain `lazy()` suffices.

**Bundle (vite output):** `index-*.js` **476.22 KB, gzip 144.07 KB** vs baseline 499.63 KB / gzip 149.93 KB (**−23.41 KB, −5.86 KB gzip**). Controlled check against a Section-1-only build: 500.33 KB / gzip 150.19 KB → 476.22 / 144.07 (**−24.11 KB, −6.12 KB gzip**). Split chunks: RemoteLockPortal 8.63, VoiceEnrollment 9.23, SecuritySettings 5.16, AuditLogSheet 2.50, SafeTestModal 2.43 KB (27.95 KB total out of the initial bundle). CSS 83.07 KB / gzip 16.15 KB vs baseline 83.94 / 16.27 (−0.87 KB).

---
## 4. Kotlin changes (Section 4 of the mission)

**Status: implemented in the working tree only. Compilation NOT_VERIFIED — no Android SDK / Java / Kotlin compiler in this VM; Gradle was not run. The real gate is the GitHub Actions build + the user's on-device test.**

### 4.1 `lock/GuardService.kt` — the main work

- **Bounded queue (was unbounded):** `Executors.newSingleThreadExecutor()` (unbounded `LinkedBlockingQueue`) replaced with `ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue(VERIFY_QUEUE_CAPACITY), dropOldestHandler)` with **capacity = 2** waiting segments (plus the one running). Rationale: 2 covers the normal cadence (one segment per speech burst) while bounding the backlog to ~2 verifies; anything older is audio the user has already moved past.
- **Drop policy:** custom `RejectedExecutionHandler` — on a full queue it `poll()`s the **oldest** queued segment and `offer()`s the new task in its place. It runs on the capture thread and never blocks the recorder; if the executor is shut down the segment is counted as dropped. Every drop increments `droppedQueueSegments` and logs a warning with the running total.
- **Expired segments:** each segment is now a `QueuedSegment(samples, enqueuedAtMs, epoch)`. `verifySegment` drops anything older than **MAX_SEGMENT_AGE_MS = 30_000 ms** before inference (logged with age + total). A burst backlog can no longer run stale audio through the gates.
- **Busy flag / single pipeline:** `verifyBusy: AtomicBoolean` — `compareAndSet(false, true)` at the start of `verifySegment`, cleared in `finally`. The single-thread executor already serializes, but the flag is a defense-in-depth invariant so a second trigger can never start a duplicate pipeline even if the executor is ever reconfigured. Suppressions are counted (`duplicateVerifySuppressed`, expected to stay 0) and logged.
- **Buffer reuse in the record loop (was 2 allocations per 100 ms chunk):** `chunk.copyOf(read)` + `AudioUtils.pcm16ToFloat(...)` replaced with a reused `FloatArray(CHUNK_SAMPLES)` scratch buffer — PCM16→float conversion and RMS run in place over it. Silence chunks now allocate **nothing**; only chunks that actually join a segment are copied (`floatChunk.copyOf(read)` — a stored chunk must own its samples). RMS uses the identical formula to `AudioUtils.rmsEnergy` (sqrt of mean of squares, double precision), so the speech threshold sees identical values. The single contiguous `FloatArray` copy in `submitSegment` is kept — the pipeline takes one `FloatArray` and that copy is unavoidable.
- **Release on stop:** `stopListening()` now bumps a stop epoch (`segmentEpoch`) and clears the executor queue (counted in `droppedOnStopSegments`, logged). `verifySegment` drops anything from an older epoch and anything submitted while `listening == false`. A verify already running is deliberately **not** interrupted mid-run (interrupting native ONNX inference is unsafe); it finishes but `handleVerifyResult` discards its result because `listening` is false — a stale PASS can never lock after a stop. AudioRecord release / thread join / WakeLock behaviour unchanged.
- **Audio-level callback:** unchanged and still cheap — in-place conversion + inline RMS, no allocation, no queue/busy-flag work on that path (still posts every ~80 ms as before).
- **Timing log:** after `VerifyPipeline.create(...)`, sets `pipeline.onTiming` to log one summary line per verify (`outcome / mode / total / rms / vad / spoof / asr / speaker` ms).

### 4.2 `ml/VerifyPipeline.kt` — timing only; gate logic untouched

Public `verify()` signature unchanged. It now wraps the old body (renamed `verifyInternal`, same gate code, same early returns) and measures each engine call with `System.nanoTime()` into a new `VerifyGateTimings` (rms/vad/spoof/asr/speaker/total ms; **-1 = gate never ran**). An optional `var onTiming: ((VerifyResult, VerifyGateTimings) -> Unit)?` (null by default) receives the result + timings; GuardService sets it to log the summary line.

Deliberate design decision: the pipeline itself calls **no** `android.util.Log` and no `SystemClock` — it stays android-free. The build has no `returnDefaultValues` and no Robolectric, so any `android.*` call inside `verify()` would throw `RuntimeException("Stub!")` in the plain-JVM `VerifyPipelineTest`. `System.nanoTime()` is pure JVM, so the existing tests are unaffected (listener null → only ~6 nanoTime reads of overhead).

### 4.3 `ml/AntiSpoof.kt` — biggest per-verify allocation removed

`bonafideProb()` allocated a fresh `FloatArray(expectedLen)` = 64,600 floats (~258 KB) on **every** call. Now it fills a single `inputBuffer` allocated once in `init` (copy head, `fill(0f)` the tail so a previous longer sample cannot leak in). Safe because the method is `@Synchronized` and the tensor is created + run synchronously inside the same call. The singleton was already correct (double-checked locking); added an `AtomicInteger` creation counter that logs a warning if an ORT session is ever created more than once per process (churn via `close()` + re-`get()` becomes visible instead of silent).

### 4.4 `ml/PersianAsr.kt`, `ml/SpeakerVerifier.kt`, `ml/VadGate.kt` — already correct, now observable

All three singletons were already real double-checked-locking singletons with the session created once in `init` — **no fix was needed and none was forced**. What was added to each: the same creation counter + `Log.w` if the session is ever created more than once per process. `transcribe()` / `extractEmbedding()` still create one sherpa stream per call — that is required (streams are single-use inference state) and each is released; the recognizer/extractor/Vad session itself is created once and reused. `VadGate.speechDurationSeconds()` already allocated nothing per call. No thresholds, no `numThreads`, no model config changed.

### 4.5 `ml/ModelManager.kt` — main-thread guard + singleton observability

`ensureModelsLoaded()` now **enforces** its documented off-main-thread rule: a call on the main thread logs an error and returns `false` immediately (fail closed — never blocks the UI on a ~407 MB download + SHA-256 pass). Verified all current callers already run on the plugin background executor (`VoiceLockPlugin` lines ~360, ~501, ~906), so no caller changes behaviour. Singleton was already correct DCL; added the creation counter + warning. Total download size unchanged (406,845,706 B, Whisper small int8) — no model change; runtime RAM of holding all sessions at once remains unmeasured until an on-device run.

### 4.6 `lock/LockEngine.kt` — examined, NO change

No queue, no per-call allocation problem, no model, no audio path. The 30 s guard, `lockNow` preconditions and `LockAckDedupe` are untouched. Nothing in §4 applies to this file.

### 4.7 Gate sequence — before / after (UNCHANGED)

ENHANCED (default), both before and after:
`RMS >= 0.01` → `VAD speech 1.2–10.0 s` → `AASIST-L bonafide >= 0.60` → `phrase check (F1 >= 0.80 + presence >= 0.80 + order >= 0.50)` → `speaker cosine >= threshold (default 0.65)` → `PASS`.

CONVENIENCE unchanged: `RMS → VAD → speaker only` (spoof/phrase skipped, fields null = "never ran").

All thresholds (`RMS_MIN`, `MIN/MAX_SPEECH_SECONDS`, `SPOOF_MIN_PROB`, `PHRASE_MIN_*`, `DEFAULT_SPEAKER_THRESHOLD`), all early-return outcomes (`TOO_QUIET`, `DURATION_INVALID`, `REJECTED_SPOOF`, `REJECTED_PHRASE`, `REJECTED_SPEAKER`, `PASS`), the fail-closed exception path (engine throw → segment dropped, never a lock), and `LockEngine`'s 30 s guard are byte-identical in logic — only timing assignments and the wrapper were added around the engine calls. `VerifyPipelineTest` covers each gate boundary with fakes — **none of these tests could be run here (no Android SDK/JVM test runner in this VM), so gate-neutrality is verified by code inspection only and recorded as NOT_VERIFIED. The GitHub Actions unit-test run is the required check.**

### 4.8 What could NOT be verified (Kotlin)

- **Compilation: NOT_VERIFIED.** Kotlin syntax was checked only by careful re-reading + a brace/paren balance script (all 7 files balanced). Real risks the build must confirm: `RejectedExecutionHandler` SAM lambda shape, `ThreadPoolExecutor` constructor overload, `executor.queue.offer(task)` typing, `FloatBuffer.wrap(inputBuffer)` reuse, and `System.nanoTime()` placement.
- **Unit tests: NOT run** (no SDK). `VerifyPipelineTest`, `LockEngineTest`, `PersianAsrTest`, `AudioUtilsTest` must go green in CI.
- **No on-device measurement.** All speed claims are reasoning, not measurements — the timing log exists precisely so the device can now prove or disprove them.

---

## 5. Backend changes (Section 5 of the mission)

### 5.1 `app/services/lock_pipeline.py` (core)

- **Bounded ML executor:** `ThreadPoolExecutor(max_workers=min(4, cpu_count))` — 4 workers on this 4-CPU VM, 2 on the HF free tier (2 vCPU). All blocking work (audio decode incl. the ffmpeg fallback, VAD, AASIST-L, Whisper, CAM++) now runs via `loop.run_in_executor(_ML_EXECUTOR, …)` through small sync worker helpers that resolve their singleton *inside* the worker thread, so even first-load cost never touches the loop. No `asyncio.to_thread` (default executor is effectively unbounded).
- **Pipeline semaphore:** `asyncio.Semaphore(2)` acquired **before** any challenge/DB work; waits max 5 s, then clean `429 SERVER_BUSY` (Persian message, same 429 style as the Redis rate limits). A rejected request never consumes its challenge and requests never pile up.
- **Whisper bound:** its own `asyncio.Semaphore(1)` around the ASR executor call — the wait holds no worker; max 60 s, then 429 `SERVER_BUSY`.
- **DB boundary:** voiceprint row, centroid (`read_voiceprint_centroid`), `device.similarity_threshold` / `lock_mode` / `fcm_token` are all read on the event loop before executor calls; all `_log_event` writes happen after, on the loop. Only plain data (ndarrays, floats, strings) enters worker threads. No `AsyncSession` crosses the boundary.
- **Timing:** one INFO summary line per verify — live example from a real run: `verify timings outcome=REJECTED_SPOOF total_ms=1225.2 decode_ms=1.9 vad_ms=206.5 spoof_ms=1007.3 asr_ms=- speaker_ms=- fcm_ms=-` (gates not reached show `-`).
- **`warm_up_models()` (async):** loads all four models in the executor; a missing model logs a warning and stays lazy (never forces a download), returns `True` only if CAM++ loads with dim 192.

### 5.2 `app/ml/vad.py`, `app/ml/anti_spoof.py`, `app/ml/speaker_verifier.py`, `app/ml/persian_asr.py`

- Thread-safe lazy singletons: double-checked locking with a `threading.Lock` per module; a second construction attempt (two threads racing first load) logs a warning and reuses the loaded instance. Each model logs once on load ("…loaded (once per process)").
- Per-model inference locks (shared mutable state is not thread-safe): VAD serializes `speech_duration` (mutable recurrent `_state`); AASIST-L serializes `bonafide_prob` (defensive; ORT documents `run` as thread-safe); CAM++ serializes `extract_embedding` (shared sherpa extractor).
- `persian_asr.py`: added a `model_dir.is_dir()` pre-check in `get_asr()` — without it, faster-whisper would treat a missing vendored path as a model name and try to download from the Hub at runtime. Plus a module-level `threading.Semaphore(1)` inside `transcribe()` as a hard bound for any direct sync caller.

### 5.3 `app/services/fcm.py`

Bounded FCM executor (`ThreadPoolExecutor(max_workers=2)`); new `async send_lock_command_async()` runs the sync `firebase_admin.messaging.send` there. Delivery semantics unchanged: still awaited before the `LOCK_DISPATCHED` event is logged, and a send failure still raises exactly as before. Sync `send_lock_command()` kept for sync callers/tests.

### 5.4 `app/api/remote_lock.py`

Upload cap enforced on the stream, not the header: `_read_bounded_upload()` reads in 256 KiB chunks and aborts with **413 `AUDIO_TOO_LARGE`** the moment accumulated bytes exceed `settings.max_audio_upload_mb` (10 MB). The existing `audio.size` fast-path check is kept. Emergency-PIN path now uses `send_lock_command_async()`.

### 5.5 `app/main.py` — the one change outside the listed files (flagged explicitly)

Lifespan now calls `await warm_up_models()` from `lock_pipeline` instead of loading only the verifier synchronously; `ml_ready` semantics and the `ImportError` fallback are preserved. No other file outside the list was touched.

### 5.6 Concurrency bounds (reasoning)

| Bound | Value | Why |
|---|---|---|
| ML executor | `min(4, cpu_count)` → 4 here, 2 on HF Space | One worker/CPU, capped at 4; models are shared singletons so workers add activations, not weights |
| Pipeline semaphore | 2, 5 s wait → 429 | Each pipeline can hold a worker for a whole Whisper run; more would only queue behind the Whisper bound |
| Whisper semaphore | 1 (asyncio) + 1 (threading, in `transcribe`), 60 s wait → 429 | Heaviest model (~1.6 GB int8); second run waits without holding a worker |
| FCM executor | 2 workers | Lock dispatches are rare/sequential; second worker covers an in-flight send |
| Upload cap | 10 MB (`max_audio_upload_mb`), 256 KiB chunks | Existing setting; chunked read bounds memory regardless of declared size |

### 5.7 Backend verification (exact counts)

- Baseline (before): **96 passed, 2 skipped, 125 warnings, 57.09 s**
- After changes: **96 passed, 2 skipped, 125 warnings, 55.92 s** — exit 0, suite fully green (when run alone)
- Import check: `from app.main import app` → OK; bounds print as `ml_workers=4 pipeline=2 whisper=1`
- Warm-up smoke: all 4 models loaded once, `ml_ready=True`, all singletons identical (`is` checks True)
- Startup smoke via `TestClient` (runs lifespan): `/health` → **200 `{"status": "ok", "ml_ready": true}`**
- Semaphore-full check: with both pipeline permits held, `run_verify_and_lock` → **429 `SERVER_BUSY`** before touching DB/Redis
- Upload-cap check: 11 MB stream with 10 MB cap → **413 `AUDIO_TOO_LARGE`**; 1,000-byte stream passes
- Live timing log confirmed on a real spoof rejection (see §5.1)
- **Gate sequence unchanged** — verified by the green suite plus a live pipeline run: challenge validity → signal quality (RMS/VAD) → anti-spoof → phrase (ASR) → speaker (CAM++) → signed FCM dispatch. No threshold, fail-closed behavior, or response shape changed, except one documented addition: **429 `SERVER_BUSY`**.
- **NOT_VERIFIED:** real load-test numbers (no concurrent-load test under real traffic; bounds are reasoned from CPU/memory, only the semaphore-full rejection path was unit-checked). HF Space boot behavior not redeployed (per instructions); warm-up's missing-model tolerance is verified only by code path + the `is_dir()` guard, not against a live Space boot while models are still downloading.
- **Remaining blocking call outside R2 scope:** `app/api/voiceprint_enroll.py` still calls `get_verifier().extract_embedding()` synchronously on the event loop (enrollment path, not a listed file) — left untouched, flagged for a follow-up.
- No new dependencies added; no React/TypeScript/Kotlin, workflow, secret, or password touched; nothing committed, pushed, merged, or released.

---
## 6. ML changes (Section 6 of the mission)

**NO model change in R2.** A model change happens only with a comparison report + the user's decision. The full comparison is saved separately at `docs/performance/R2-MODEL-COMPARISON.md` (363 lines). This section summarizes it.

### 6.1 Grounding in the current code

- On-device Whisper Small int8 = 375,485,327 B (encoder 112,442,483 + decoder 262,226,114 + tokens 816,730), repo `csukuangfj/sherpa-onnx-whisper-small` @ `8f3c18b`, verified against the live Hugging Face file listing.
- `PersianAsr.kt` runs sherpa-onnx `OfflineRecognizer`, `numThreads=1`, CPU; the gate is `phraseCheck()` with floors 0.80 / 0.80 / 0.50 (`VerifyPipeline.kt:370–381`).
- **Critical find:** the expected phrase is **`config.customPhraseFa` — a per-user CUSTOM phrase** (`GuardService.kt:624`), not one fixed phrase. Any KWS option must cope with arbitrary user-chosen Persian phrases.

### 6.2 Comparison table (six metrics)

| Metric | (a) Whisper Small int8 (current) | (b) Vosk small-fa-0.42, grammar-constrained | (c) Porcupine Farsi custom keyword |
|---|---|---|---|
| Download size | **375 MB** — [HF listing](https://huggingface.co/csukuangfj/sherpa-onnx-whisper-small/tree/main) | **53 MB** zip — [Vosk models](https://alphacephei.com/vosk/models.html) (+ AAR/JNA size NOT_VERIFIED) | **<25 KB** `.ppn` + runtime **<1 MB** (vendor) |
| Inference time | **12,329 ms / 30 s clip, RTF 0.41**, sherpa-onnx, Galaxy S10 — [VoicePing](https://voiceping.net/en/blog/research-offline-speech-transcription-benchmark/). POCO X5: NOT_VERIFIED | **NOT_PUBLISHED** as ms on Android. Vendor: streaming, "runs on smartphones/RPi" | **NOT_PUBLISHED** for Android/Farsi |
| Persian command accuracy | **FLEURS WER 55.8%** (Tiny 101.8%, Base 86.1%) — Whisper paper Table 13, via [MurmurScribe](https://murmurscribe.com/languages/persian/) | Open-vocab **WER 23.4% CV17 / 14.0% FLEURS** — [Vosk models](https://alphacephei.com/vosk/models.html). Grammar-constrained gain: NOT_PUBLISHED | **NOT_PUBLISHED** for Farsi. Vendor (English, own benchmark): 97.3% acceptance — [Picovoice](https://picovoice.ai/improve-wake-word-accuracy/) |
| FAR / FRR (fixed phrase) | **NOT_PUBLISHED** for all ASR+gate options — no published fixed-phrase rate exists for any of them | **NOT_PUBLISHED** | Vendor (English): **<1 false alarm / 10 h** @ 10 dB SNR, **FRR 2.7%**. Farsi: NOT_PUBLISHED |
| RAM | **NOT_PUBLISHED** for this int8 build on Android | **~300 MB** (vendor); secondary ~100 MB for small-ko on Galaxy A35. POCO X5: NOT_VERIFIED | **<1 MB** (vendor). POCO X5: NOT_VERIFIED |
| CPU | **NOT_PUBLISHED** as % (RTF 0.41 ⇒ ~1 core busy 41% of audio time, derived, not measured) | **NOT_PUBLISHED** as % | Vendor: **0.6% on Pi 5** / <4% of one Pi 3 core (two vendor figures differ; neither is Android) |

### 6.3 Key findings

- **Vosk's published Persian WER crushes Whisper Small** (FLEURS 14.0% vs 55.8%) — but WER ≠ phrase-pass rate; no fixed-phrase pass rate is published for ANY option, so nothing here decides the winner. Do NOT pick `vosk-model-small-fa-0.5` (60 MB, worse: 31.2%/26.2%).
- **sherpa-onnx KWS is REJECTED:** pretrained KWS models are Chinese / English / zh-en only (newest zh-en-3M int8 ≈ 5.2 MB, chunk latency 160/320 ms — [KWS docs](https://k2-fsa.github.io/sherpa/onnx/kws/index.html)). No Persian acoustic model exists; training one is out of R2 scope.
- **Porcupine Farsi is UNVERIFIED — sources disagree:** the Porcupine README lists Farsi (17 languages) and a `Porcupine_FA` package exists, but the current PyPI demo lists only 9 languages and the Picovoice platform README only 8 — neither includes Farsi. Whether Console will train a custom Farsi Android keyword today needs a live Console check (browser task). It also needs a runtime AccessKey (secret custody problem) and per-phrase cloud training (hours) — a user changing `customPhraseFa` can't get a new keyword on-device.
- **Backend ≠ on-device:** stock large-v3-turbo FLEURS is 18.7% per the givia comparison table, but an independent run measured 30.9% — sources disagree (different subsets/normalizers); neither transfers to on-device Small. Fine-tuned Persian turbo reaches 6.4% (backend only).
- **Integration:** (b) needs a second native runtime (`com.alphacephei:vosk-android:0.3.75@aar` + JNA 5.18.1), a zip-download+unpack path in `ModelManager` (Alpha Cephei publishes no SHA-256 — hash must be computed from a downloaded copy first), and a `VoskAsr` implementing the existing `AsrEngine` with the SAME `phraseCheck()` gate. CAM++/VAD/AASIST untouched in all options. (a)→turbo revert is a one-place constants change in `ModelManager.kt`.

### 6.4 Recommendation

**A/B test (b) Vosk grammar-constrained vs (a) Whisper Small on-device next. Do NOT A/B (c) yet. NO model change in R2.**

- (b) first: only challenger with a published Persian model beating Small, handles any custom phrase with no per-phrase training, no cloud account/key/closed binary, and plugs into the existing `AsrEngine` + gate for a clean paired comparison.
- (c) next step is verification, not a build: Console check for Farsi custom keywords + free-tier/AccessKey terms. If it fails, (c) is dead; if it passes, it becomes the second A/B candidate.
- (b) wins only if it beats (a) on measured phrase-pass rate at non-worse FAR with no-worse latency/RAM on the same audio.

**A/B protocol for the POCO X5** (full protocol in `R2-MODEL-COMPARISON.md` §6): Record once, score both engines on the same WAVs. Phrase list: owner's real `customPhraseFa` ×50 true trials (quiet/noise/distance/speed varied) + ≥50 false trials (near-misses: reordered, one word changed, prefix, phrase-in-sentence, plus 10 min background TV/radio speech for false-accepts/hour). Log per trial: transcript, phraseCheck similarity/presence/order/pass, latency, cold load time, peak RSS, CPU. Pre-registered rule: adopt (b) only if phrase-pass rate beats (a) beyond CI overlap at non-worse FAR and no-worse p50 latency/RSS. Gate thresholds (0.80/0.80/0.50) stay frozen during the comparison; no CAM++/VAD/gate/backend changes.

**Open verifications:** (1) Picovoice Console Farsi custom-keyword check (browser task). (2) Confirm `small-fa-0.42` ships grammar-capable graphs (load on-device). (3) Vosk zip SHA-256 must be computed from a download before any `ModelManager` change. (4) Porcupine Android Maven coordinate + AAR size — not guessed, to be looked up if (c) proceeds.

---

## 7. Before / after speed comparison (Section 7 of the mission)

### 7.1 Measurable in this VM

| Metric | Before (d44db534 tree) | After (R2 tree) | Change |
|---|---|---|---|
| Frontend typecheck | Clean, exit 0 | Clean, exit 0 | — |
| Frontend build | Success (vite 1.66 s) | Success (vite 3.09 s) | build time is not a user metric; the extra time is more modules/chunks |
| Initial JS `index-*.js` | 499.63 KB (gzip 149.93 KB) | **476.22 KB (gzip 144.07 KB)** | **−23.41 KB (−5.86 KB gzip)** |
| CSS `index-*.css` | 83.94 KB (gzip 16.27 KB) | 83.07 KB (gzip 16.15 KB) | −0.87 KB (−0.12 KB gzip) |
| Split chunks (lazy, NOT in initial bundle) | — (all in initial bundle) | 27.95 KB total (RemoteLockPortal 8.63, VoiceEnrollment 9.23, SecuritySettings 5.16, AuditLogSheet 2.50, SafeTestModal 2.43 KB) | 5 screens out of the initial bundle |
| Frontend tests | 13 files, 49 passed | **15 files, 61 passed** | +2 files, +12 tests, 0 failed |
| Backend tests | 96 passed, 2 skipped, 125 warnings, 57.09 s | **96 passed, 2 skipped, 125 warnings**, 55.92 s (run alone) | Same counts; time essentially unchanged |

Note on the backend wall time: the coordinator's final backend run took 147.21 s, but it ran CONCURRENTLY with the frontend test suite (CPU contention) — it is not a regression. When run alone (Worker D), the suite took 55.92 s vs the 57.09 s baseline. The counts (96 passed / 2 skipped / 125 warnings) are identical in all runs.

### 7.2 On-device metrics — NOT_VERIFIED

Cold Start to dashboard, first-page display time, Tab change time, Sheet open time, dropped frames, Frame Time, average CPU, RAM/PSS, audio event response latency, full offline command processing time, per-gate backend time, Remote Lock request time, battery usage — all **NOT_VERIFIED**. No Android device and no profiling tools exist in this VM, and no numbers are fabricated here.

What R2 changed about measurability: the per-gate timing logs now exist on both sides, so the POCO X5 CAN produce these numbers:
- **On-device (Kotlin):** one logcat line per verify — `verify outcome=… total=…ms rms=…ms vad=…ms spoof=…ms asr=…ms speaker=…ms` (`adb logcat -s SedaLockGuard`).
- **Backend:** one INFO line per verify — `verify timings outcome=… total_ms=… decode_ms=… vad_ms=… spoof_ms=… asr_ms=… speaker_ms=… fcm_ms=…`.

The expected on-device wins (reasoning, not measurements — to be confirmed by the user):
- The whole-tree re-render on every VAD flip is gone (only the aurora backdrop re-renders).
- Audio events now produce ONE store write instead of two, with the deferred speech state genuinely queued (no lost flips, no render storm in noisy rooms).
- The initial JS is ~23 KB smaller and 5 screens load on demand (faster cold start).
- The audio queue is bounded (max 2 waiting segments, oldest dropped) — a burst can no longer grow lag.
- The ~258 KB per-verify AntiSpoof allocation is gone; silence chunks allocate nothing.
- The backend event loop is no longer blocked by ML inference (bounded executor + semaphores).

---

## 8. UI image comparison (Section 8 of the mission)

**Method:** Headless Chrome (`chrome-devtools-mcp`, 393×852 @2x, POCO X5 viewport) against `vite preview` builds. "Before" = a Section-1-only build (scratch copy at `~/workspace/sedalock-r2-before/`, built by a script that undoes only the §2–3 rendering-path edits; its `index.js` is a single 500.33 KB chunk, confirming the split). "After" = the real R2 tree. Same viewport, same seeded login state, same click sequence for all 7 pages.

**Screenshots:** `docs/performance/r2-screenshots/before/` (7 PNGs) and `docs/performance/r2-screenshots/after/` (7 PNGs):
01-onboarding, 02-dashboard, 03-voice-enrollment, 04-remote-lock, 05-security-settings, 06-audit-log, 07-safe-test-modal.

**Result: PASS.**

- Structural fingerprint (bounding rects of all `.lg-glass` / `.lg-tab` / buttons / lens / TabBar + text) identical in the final settled run (**14/14 entries**); the only remaining diff is two zero-size closed `dialog` elements present in before and intentionally unmounted in after (lazy mount-on-first-open — invisible by design).
- Blurred/downscaled pixel comparison over all 7 pairs: mean abs diff **0.2–1.9 / 255**, **0.0% of pixels differ by >25/255**.
- All 7 pages render with original sizes, positions, colors, blur, RTL, Vazirmatn, TabBar order.
- Two transient measurement wobbles seen mid-run (menu button 1–2 px, emergency button 8 px) converged to identical on re-measurement — font-load timing / Glisse's invisible "understudy" clone, not a code difference.

**Caveats:**
- The first after-batch was shot at desktop width (1905 px — the reload dropped the mobile emulation); all 7 after-shots were retaken at 393×852 and re-verified.
- The aurora is animated, so pixel identity is modulo animation phase — the fingerprint + computed-style checks are the rigorous part, not raw pixels.
- **This is desktop Chrome, not the Android WebView.** On-device confirmation is still owed (see §12).

---

## 9. Tests run (Section 9 of the mission)

| Suite | Command | Result |
|---|---|---|
| Frontend typecheck | `cd apps/client && npx tsc --noEmit` | **Clean, exit 0** |
| Frontend build | `cd apps/client && npm run build` | **Success** (vite 3.09 s; sizes in §7.1) |
| Frontend tests | `cd apps/client && npm test` | **15 files, 61 passed, 0 failed** (39.79 s) |
| Backend tests | `cd apps/backend && .venv/bin/python -m pytest -q` | **96 passed, 2 skipped, 125 warnings, exit 0** (147.21 s when run concurrently with frontend tests; 55.92 s when run alone — see §7.1 note) |
| Android unit tests | `cd apps/client/android && ./gradlew testDebugUnitTest` | **NOT_VERIFIED** — no Java / Android SDK in this VM (no `java`/`javac`/`gradle` on PATH; `gradlew` exists but cannot run). Must run in GitHub Actions. |
| Android assemble | `cd apps/client/android && ./gradlew assembleDebug` | **NOT_VERIFIED** — same reason as above. Must run in GitHub Actions. |

**Migrations, real models, anti-spoof tests (reviewed separately):**
- Backend warm-up smoke (Worker D): all 4 models loaded once, `ml_ready=True`, singletons identical (`is` checks True); `/health` 200 `{"status": "ok", "ml_ready": true}` via TestClient.
- Backend semaphore-full check: with both pipeline permits held, `run_verify_and_lock` → 429 `SERVER_BUSY` before touching DB/Redis.
- Backend upload-cap check: 11 MB stream with 10 MB cap → 413 `AUDIO_TOO_LARGE`; 1,000-byte stream passes.
- Kotlin gate sequence: verified by code inspection only (NOT_VERIFIED for execution); `VerifyPipelineTest` / `LockEngineTest` / `PersianAsrTest` / `AudioUtilsTest` must go green in CI.
- No migration files were changed in R2 (no DB schema change).

---

## 10. Remaining problems

1. **Kotlin compilation NOT_VERIFIED.** No Android SDK / Java in this VM. The GitHub Actions build is the required gate for all 7 changed Kotlin files. Risks the build must confirm: `RejectedExecutionHandler` SAM lambda shape, `ThreadPoolExecutor` constructor overload, `executor.queue.offer(task)` typing, `FloatBuffer.wrap(inputBuffer)` reuse, `System.nanoTime()` placement.
2. **Kotlin unit tests NOT run here.** `VerifyPipelineTest`, `LockEngineTest`, `PersianAsrTest`, `AudioUtilsTest` must go green in CI (gate-neutrality is code-inspection-only until then).
3. **On-device performance numbers NOT_VERIFIED.** No Android device in this VM. The timing logs added in R2 exist to produce them; the user must measure on the POCO X5 (§12).
4. **On-device UI check still owed.** The screenshots in §8 are desktop Chrome, not the Android WebView.
5. **Backend enrollment path still blocks the loop.** `app/api/voiceprint_enroll.py` still calls `get_verifier().extract_embedding()` synchronously on the event loop (enrollment path, not a listed R2 file) — left untouched, flagged for a follow-up.
6. **Backend real load-test numbers NOT_VERIFIED.** Bounds are reasoned from CPU/memory; only the semaphore-full rejection path was unit-checked. Under-load latency/throughput gains are not measured.
7. **HF Space boot behavior with warm-up NOT_VERIFIED** against a live Space boot while models are still downloading (not redeployed per instructions).
8. **Model decision open.** Vosk A/B test recommended (§6.4), but NO model change in R2. Still needed: Picovoice Console Farsi custom-keyword check (browser task); confirm `small-fa-0.42` ships grammar-capable graphs; Vosk zip SHA-256 must be computed from a download before any `ModelManager` change.
9. **Forgot-password Resend secrets still not set on the HF Space** (pre-existing, not R2 scope) — email still cannot send until `SEDALOCK_RESEND_API_KEY` + `SEDALOCK_EMAIL_FROM` are set.
10. **Low-power migration edge case.** A user who explicitly enabled low-power before the `lowPowerGlassChosen` marker existed is reset once (to `false`) and must re-enable with one tap in Settings; the marker then protects the choice.
11. **Rejected optimizations (recorded, not applied):** any optimization that would change the visuals was rejected — specifically the d44db534 approach (freezing the aurora animation, halving the blur, low-power-glass ON by default). These are NOT re-applied in R2.
12. **No `React.memo` was added** (deliberate — after subscription isolation it would be a no-op; see §3.2).

---

## 11. SHA-256 of the APK file

**There is NO new APK in R2.** No build or release was authorized in this mission, so no R2 APK exists and no SHA-256 is reported here. Do NOT treat any other SHA in this section as an R2 artifact.

- The last built APK is **Release `debug-apk-14`** (run 14, commit `d44db53`, published 2026-12-05 ~17:59 Tehran): https://github.com/nasnih123-web/sedalock/releases/tag/debug-apk-14 — arm64-v8a 52.9 MB (POCO X5), armeabi-v7a 40.5 MB, x86 60.8 MB, x86_64 62 MB. That release contains the d44db534 fixes (including the visual degradations R2 reverts) — it is NOT the R2 build.
- The local file `app-debug.apk` (233,497,071 B) is the OLD `debug-apk-12` artifact, not an R2 build. Its SHA is deliberately NOT reported here.
- The next APK (containing R2) requires the user's separate permission to push + build (per the mission's final rule).

---

## 12. POCO X5 test status

**On-device testing is the user's job.** Nothing in this report was measured on a real device. After the R2 code is pushed and built (separate permission required), install the new APK from the Release and check the following on the POCO X5 5G:

### 12.1 Speed / responsiveness
- [ ] Cold start to dashboard — time it and compare with `debug-apk-14`.
- [ ] Typing in the login email/password fields is instant, no lag.
- [ ] Button taps respond immediately; tab changes are instant; sheets open without delay.
- [ ] Guard listening in a noisy room: the app must not lag or stutter (the throttle + gate should coalesce VAD chatter).
- [ ] Scrolling is smooth on the dashboard and in sheets.

### 12.2 UI (must be IDENTICAL to before R2 — the original Glisse look)
- [ ] Onboarding, Dashboard, Voice Enrollment Sheet, Remote Lock, Security Settings, Audit Log, Safe Test Modal — element sizes, positions, colors, blur intensity, aurora animation running, Vazirmatn font, RTL, TabBar order.
- [ ] No page removed or simplified.
- [ ] Low-power glass toggle is OFF by default on a fresh install; turning it ON removes the blur (user choice only).
- [ ] First open of each lazy screen (Remote Lock, Security Settings, Voice Enrollment, Audit Log, Safe Test) shows a spinner briefly, never a blank screen.

### 12.3 Function (regression — the fixes from the earlier round)
- [ ] Login works (no "Failed to fetch").
- [ ] Post-unlock overlay: dark, readable, disappears on unlock, lands on the dashboard with the voiceprint card.
- [ ] Enrollment download section shows all 6 models with real sizes/progress; resume continues from a partial `.tmp` after killing the app mid-download; diagnostics box with VPN off/on advice.
- [ ] After the new models complete, the old `whisper-large-v3-turbo-int8` dir (~1 GB) is deleted.
- [ ] **Gate-4 re-validation of the phrase gate with Whisper small** — enroll and lock/unlock with the real voice several times; if false rejections are frequent, report it (revert to turbo is a one-constant change).
- [ ] Logout → login keeps the voiceprint shown as "registered" with no re-enrollment and no permission prompts.
- [ ] Forgot-password is still NOT live until the Resend secrets are set (see §10.9) — do not test it until then.

### 12.4 Logcat checks (Kotlin timing + queue — the R2 instrumentation)
Run `adb logcat -s SedaLockGuard` while testing and report:
- [ ] After each spoken phrase, one line: `verify outcome=… total=…ms rms=…ms vad=…ms spoof=…ms asr=…ms speaker=…ms`. Report these numbers — they identify which gate dominates on-device cost (expect ASR/Whisper to dominate). Any gate showing `-1` means it never ran for that segment (correct for early rejects).
- [ ] Speak the lock phrase 4–5 times in rapid succession while a verify is running: at most an occasional `Verify queue full … dropped oldest queued segment` — and the guard must still lock on a correct phrase (freshest segment wins, no lock-up, no growing lag).
- [ ] No `Dropping expired segment` in normal use (if it appears, note the age — it means verifies are taking >30 s).
- [ ] `Duplicate verify suppressed` must never appear (count should stay 0).
- [ ] Start guard, speak, then stop the guard from the notification while a verify is running — no lock must happen after the stop; logcat should show `Guard stopped — cleared N queued segment(s)` if any were pending.
- [ ] NO `… session created 2 times in this process` warnings for AntiSpoof / PersianAsr / SpeakerVerifier / VadGate / ModelManager — each must be created exactly once per process.
- [ ] NO `ensureModelsLoaded called on the main thread` in logcat (if it appears, report it immediately).
- [ ] Correct phrase + owner voice still locks; wrong speaker / wrong phrase / replay still rejected exactly as before; audio-level meter still updates smoothly (~80 ms) with no stutter.

### 12.5 Backend gate timings (from the server log)
- [ ] Each verify logs one line: `verify timings outcome=… total_ms=… decode_ms=… vad_ms=… spoof_ms=… asr_ms=… speaker_ms=… fcm_ms=…`. Report the per-gate times for a real lock and a real rejection.

---

## Appendix — Files changed in R2 (working tree only, NOT committed)

### Frontend (Worker B)
Modified: `apps/client/src/App.tsx`, `apps/client/src/components/AppTabBar.tsx`, `apps/client/src/components/backdrop/AuroraBackdrop.tsx`, `apps/client/src/screens/GuardDashboard.tsx`, `apps/client/src/store/useAppStore.ts`, `apps/client/src/store/useGuardStore.ts`, `apps/client/src/test/backdrop.test.tsx`.
Restored to HEAD-identical (no longer modified): `apps/client/src/components/backdrop/AuroraBackdrop.css`, `apps/client/src/main.tsx`, `apps/client/src/theme/glisse-tokens.css`.
New: `apps/client/src/lib/audioLevelGate.ts`, `apps/client/src/components/LazyFallback.tsx`, `apps/client/src/test/audioLevelGate.test.ts`, `apps/client/src/test/lowPowerGlassMigration.test.ts`, `apps/client/src/test/auroraAnimation.test.tsx` (replaces deleted `auroraNative.test.tsx`).
Screenshots: `docs/performance/r2-screenshots/before/` + `after/` (7 PNGs each).

### Kotlin (Worker C)
Modified: `apps/client/android/app/src/main/java/ir/sedalock/app/lock/GuardService.kt`, `apps/client/android/app/src/main/java/ir/sedalock/app/ml/VerifyPipeline.kt`, `apps/client/android/app/src/main/java/ir/sedalock/app/ml/AntiSpoof.kt`, `apps/client/android/app/src/main/java/ir/sedalock/app/ml/PersianAsr.kt`, `apps/client/android/app/src/main/java/ir/sedalock/app/ml/SpeakerVerifier.kt`, `apps/client/android/app/src/main/java/ir/sedalock/app/ml/VadGate.kt`, `apps/client/android/app/src/main/java/ir/sedalock/app/ml/ModelManager.kt`.
Examined, no change: `apps/client/android/app/src/main/java/ir/sedalock/app/lock/LockEngine.kt`.

### Backend (Worker D)
Modified: `apps/backend/app/services/lock_pipeline.py`, `apps/backend/app/services/fcm.py`, `apps/backend/app/api/remote_lock.py`, `apps/backend/app/ml/persian_asr.py`, `apps/backend/app/ml/speaker_verifier.py`, `apps/backend/app/ml/anti_spoof.py`, `apps/backend/app/ml/vad.py`, `apps/backend/app/main.py` (lifespan warm-up only).

### ML (Worker E)
No code changed. Report only: `docs/performance/R2-MODEL-COMPARISON.md`.

### This report
`docs/performance/PERFORMANCE_R2_REPORT.md` (this file).

**Explicit confirmations:** No commit, no push, no merge, no release, no workflow change, no secret touched, no password reset. The working tree contains the R2 changes plus the earlier (already pushed) on-device fixes; the local git HEAD is still `5ff94df` because App snapshot pushes do not update local git — the remote main head is `d44db534` (speed fixes) and the R2 changes are uncommitted on top of the working tree.
