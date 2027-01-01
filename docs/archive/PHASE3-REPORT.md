# SedaLock — Phase 3 Report: Native Android (Kotlin)

**Date:** 2026-12-04 (completed ~02:45 Tehran)
**Scope:** Phase 3 ONLY — native Android. Phase 4 NOT started.
**Status: CODE COMPLETE, UNCOMPILED.** Every Kotlin file was written, cross-checked and integrated. **Nothing in `apps/client/android` has ever been compiled in this VM**: there is no Android SDK, no Java and no Kotlin compiler here. The first Gradle build is the verification gate for all native code.

## 1. What was built

### Worker A — on-device ML engine (`ir.sedalock.app.ml`, 8 files, 1,680 lines)
- `ModelManager` — downloads models to `<filesDir>/models/` with SHA-256 verification, resume support; `isReady()` / `ensureModelsLoaded()` / per-model file getters.
- `SpeakerVerifier` — CAM++ speaker embedding (192-dim, L2-normalized) via sherpa-onnx.
- `VadGate` — silero VAD v5, RMS energy gate.
- `AntiSpoof` — AASIST-L via raw `onnxruntime-android`, fail-closed (model missing/unavailable → reject, never pass).
- `PersianAsr` — faster-whisper (ONNX export) Persian transcription.
- `VerifyPipeline` — the 4-gate chain (VAD → anti-spoof → ASR phrase → CAM++ cosine), `computeCentroid` / `intraSpeakerStd`.
- `AudioRecorder` — `AudioRecord` MIC, 16 kHz mono PCM16 capture.
- `AudioUtils` — RMS, L2 norm/normalize, cosine similarity, resample, pcm16→float.
- `wordSimilarity` port verified by a Python port: all 13 expected values pass, including 0.222 (the first failed challenge) and 0.800 (the passing re-record).

### Worker B — LockEngine + services (`ir.sedalock.app.lock`, 8 files, 1,806 lines)
- `LockEngine` — `DevicePolicyManager.lockNow` (Device Admin) + accessibility-service fallback (`GLOBAL_ACTION_LOCK_SCREEN`); 30 s guard defined as `[0, 30s)` from a successful lock, backwards clock fails closed; `LockResult`, `canLockNow`, `LockAckDedupe` (claim-once, persisted).
- `SedaLockDeviceAdminReceiver`, `SedaLockAccessibilityService`, `GuardService` (foreground service, microphone type; 3 s audio segments, pipeline verify, lock on MATCH), `SafeModeBootReceiver` (restarts guard only if armed; re-sends FCM token), `LockOverlayActivity` (opaque, keyguard-blocking, never dismissible), `AuditLogStore` (persisted audit events).
- `LockMode` enum with `apiValue` / `fromString` (unknown → `DEVICE_ADMIN`).
- 2 XML resources: `res/xml/device_admin_policies.xml` (force-lock only), `res/xml/accessibility_service_config.xml`. `strings.xml` carries the exact Device Admin disclosure (OnboardingWizard step 3).

### Worker C — FCM + keys + Capacitor plugin + build wiring (6 files, 1,470 lines)
- `fcm/CanonicalCrypto` — canonical string (sorted keys, `k=v`, `\n`-joined, byte-identical to backend `security.py`), BouncyCastle Ed25519 verify/sign, `isCommandFresh` (window ≤ 90,000 ms, 5 s skew on issued side only). Base64 helper probes `java.util.Base64` first, falls back to `android.util.Base64` on API 24/25, so the unit test stays JVM-runnable while minSdk stays 24.
- `fcm/TrustStore` — `EncryptedSharedPreferences` (MasterKey AES256_GCM): deviceId, server key/kid, auth token, API base URL, device Ed25519 seed (32 B, SecureRandom, generated once), guard config, centroid, `hasLocalVoiceprint`, `lastLockAtMs`, last-100 nonces, pending/last FCM token. Fail-closed: if the encrypted store cannot be created, reads return safe defaults and writes throw a Persian `TrustStoreException`; secrets never go to plaintext storage.
- `fcm/ServerApi` — `HttpURLConnection`-only client: `registerDevice` (JWT → deviceId + server key + kid, saves trust), `sendLockAck` (no JWT, device signature, true only on HTTP 200 + `outcome == "LOCK_ACKED"`), `syncVoiceprint` (JWT, local validation: 192 values, norm 0.99–1.01, count 3–10), `retryPendingRegistration` (never throws). Timeouts 10 s connect / 30 s read.
- `fcm/SedaLockMessagingService` — `FirebaseMessagingService`. Data-only handling; verification order: action → device_id → Ed25519 over the 7 fields → TTL → nonce replay (marked seen **before** locking). On success: `LockEngine.lockNow`, audit, `LockOverlayActivity.start(ctx, lockedAtMs, "remote_fcm")`, ack on a background executor with one retry after 5 s, then `LOCK_ACK_FAILED` (never retries forever). `onNewToken` stores the token pending and re-registers when a JWT exists. Rejections lock nothing, show the user nothing, only audit.
- `VoiceLockPlugin` — `@CapacitorPlugin(name = "VoiceLock")` implementing **every** method of the TypeScript contract (14/14, see §3).
- `MainActivity` — converted from Java to Kotlin; calls `registerPlugin(VoiceLockPlugin::class.java)` **before** `super.onCreate()` (verified against the installed Capacitor 8.6.3 `BridgeActivity.java`; the old `this.init(...)` pattern does not exist in Capacitor 8; there is no auto-discovery for app-local plugins).

### Build / manifest wiring
- `app/build.gradle` — Kotlin plugin `2.4.21`, `kotlin-stdlib:2.4.21`, `com.github.k2-fsa:sherpa-onnx:v2.0.1`, `com.microsoft.onnxruntime:onnxruntime-android:1.32.0`, Firebase BoM `35.2.0` + `firebase-messaging` (no `-ktx`, discontinued), `androidx.security:security-crypto:1.1.0`, `org.bouncycastle:bcprov-jdk18on:1.87`, `packagingOptions { pickFirst ... libonnxruntime.so }` for arm64-v8a / armeabi-v7a / x86_64. Root `build.gradle`: Kotlin classpath `2.4.21`, JitPack repo scoped to `com.github.k2-fsa.*`.
- `AndroidManifest.xml` — 6 components declared: `SedaLockMessagingService`, `GuardService` (foregroundServiceType microphone), `SedaLockDeviceAdminReceiver` (`BIND_DEVICE_ADMIN` on the receiver, not a `uses-permission`), `SafeModeBootReceiver`, `SedaLockAccessibilityService`, `LockOverlayActivity`. Permissions: `RECORD_AUDIO`, `POST_NOTIFICATIONS`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MICROPHONE`, `RECEIVE_BOOT_COMPLETED`, `WAKE_LOCK` (INTERNET already existed).

## 2. Coordinator integration — defects found and fixed

The coordinator read all three workers' files on disk and cross-checked every seam. Four real defects were found and fixed in the integration round (all edits are marked "Coordinator fix" in code comments):

1. **Compile error — `GuardService.kt:563` used `config.threshold`, which does not exist.** `GuardConfig` (Worker C's `TrustStore`) names the field `similarityThreshold`. Changed to `config.similarityThreshold`. This would have broken the first Gradle build.
2. **Dead feature — nothing ever called `ModelManager.ensureModelsLoaded()`.** All engines resolve model file paths and throw if a file is missing, but no code path triggered the first-run download — on a fresh install enrollment could never complete. Fixed in two places:
   - `VoiceLockPlugin.recordEnrollmentSample` now kicks the download off in the background while the user records (fire-and-forget; recording itself needs no models).
   - `VoiceLockPlugin.finalizeVoiceprint` now calls `ensureModelsLoaded()` (blocking, resumes, SHA-256-verified) before embedding; on failure it rejects with the Persian message «دانلود مدل‌های صدا کامل نشد؛ اتصال اینترنت را بررسی کنید و دوباره تلاش کنید» — never a fake voiceprint.
3. **Guard would spin forever on missing models.** `GuardService.startListening` only checked mic permission and a stored voiceprint; with models absent, `VerifyPipeline.create()` would throw on every 3 s segment forever while the mic ran. Added an `isReady()` gate: the guard stops itself (with `SERVICE_STOPPED` + audit) when models are not ready. The guard never pulls ~1 GB silently in the background; models arrive via the enrollment flow.
4. **`jvmTarget = '21'` cannot compile on the JDK being installed.** AGP 8.13 runs on JDK 17 and the background SDK install uses Temurin 17; JDK 17 cannot compile JVM target 21. Changed to `jvmTarget = '17'` (works with JDK 17 and 21 alike).

Also fixed during integration: the first version of fix (2) used an out-of-scope `context` variable in `recordEnrollmentSample`; corrected to `getContext()` before final verification.

### Discrepancy resolved — `AudioRecorder.kt`
Worker B reported "AudioRecorder DOES NOT EXIST anywhere in the tree"; Worker C reported it DOES exist. The coordinator checked the disk: **`ml/AudioRecorder.kt` exists** (129 lines, written by Worker A, Dec 3 22:32). Worker B was wrong — most likely it checked before Worker A finished. Worker B's `GuardService` and Worker C's plugin both capture with `AudioRecord` directly instead of using it. That is harmless duplication, not a defect; consolidating onto `AudioRecorder` is optional future cleanup. No code depends on the file either way.

## 3. Verification — exact results

### TypeScript side (ran here, 2026-12-04 ~02:44 Tehran)
| Check | Result |
|---|---|
| `npm run typecheck` (`tsc --noEmit`) in `apps/client` | **0 errors, exit 0** |
| `npm run build` (Vite) | **OK, built in 2.43 s** (`index-BGLhqulS.js` 484.74 kB / gzip 145.90 kB) |
| `npm test` (Vitest) | **4 files passed, 12 tests passed, 0 failed** |

TypeScript changes in Phase 3 (Worker C, the only allowed TS change plus one forced follow-on): `GuardEventType` in `apps/client/src/bridge/voiceLockPlugin.ts` AND `apps/client/src/store/useGuardStore.ts` now includes `'REJECTED_SPOOF'`. The store change was forced: `tsc` failed after the bridge-only change (`GuardDashboard.tsx:172` — bridge event not assignable to the store's narrower union). No screen file was touched. Note: `GuardDashboard.eventLabelFa` takes `type: string` with a `default: return type`, so a `REJECTED_SPOOF` event renders as the raw string until a screen owner adds a Persian label (AuditLogSheet already labels it «جعل رد شد»).

### Native contract match (checked by grep, not by compilation)
- **14/14 `@PluginMethod` names in `VoiceLockPlugin.kt` match the TypeScript contract exactly:** `getGuardStatus`, `requestRequiredPermissions`, `requestDeviceAdmin`, `openAccessibilitySettings`, `openBatteryOptimizationSettings`, `recordEnrollmentSample`, `finalizeVoiceprint`, `deleteLocalVoiceprint`, `updateGuardConfig`, `saveServerTrustConfig`, `startGuardService`, `stopGuardService`, `lockDeviceNow`, `getLocalAuditLogs`.
- **Cross-worker seams verified against the real files on disk (brief assumptions were NOT trusted):** `TrustStore.getGuardConfig` ↔ `GuardService` (fields `lockMode`/`similarityThreshold`/`customPhraseFa`/`centroid`); `SedaLockMessagingService.onBoot` ↔ `SafeModeBootReceiver`; `VerifyPipeline.create(context, phrase)` + `verify(samples, centroid, threshold)` ↔ `GuardService`; `LockEngine.lockNow(ctx, LockMode)` / `canLockNow` / `isDeviceAdminActive` / `isAccessibilityServiceEnabled` ↔ plugin + messaging service; `AuditLogStore.AuditEvent` (nested) + `log`/`getEvents` ↔ plugin + guard; `GuardEventBus` (`postAudioLevel`/`postGuardEvent`, listener interface) ↔ plugin; `LockOverlayActivity.start(ctx, lockTimeMs, source)` ↔ messaging service; `GuardService.start/stop/isRunning/isArmed` ↔ plugin + boot receiver; `SpeakerVerifier.get(ctx).extractEmbedding` + `EMBEDDING_DIM = 192` ↔ plugin; `VerifyPipeline.computeCentroid` (already L2-normalized) + `intraSpeakerStd(embeddings, centroid)` ↔ plugin; `SedaLockAccessibilityService.isEnabled/requestLock` ↔ `LockEngine`; `ServerApi.sendLockAck/retryPendingRegistration` ↔ messaging service.
- **Import resolution (mechanical):** all `ir.sedalock.app.*` imports across the 22 main files resolve to an existing class — **36 classes found, 0 unresolved**.
- **Brace/paren/bracket balance (strings + comments stripped):** **22/22 main files balanced, 0 imbalanced** (a naive count had shown false alarms from parentheses inside string literals/comments in `LockEngine.kt` and `ModelManager.kt`).
- **Manifest:** XML parses clean; **6 components** declared.
- **No TODO / FIXME / XXX / placeholder / mock** in any main-path Kotlin file (grep, 0 hits).
- **Kotlin unit tests:** 8 files, **978 lines, 90 `@Test` annotations** — `ml/AudioUtilsTest`, `ml/VerifyPipelineTest`, `ml/PersianAsrTest`, `lock/LockEngineTest`, `lock/LockAckDedupeTest`, `lock/AuditLogStoreTest`, `fcm/CanonicalCryptoTest`, `fcm/CommandFreshnessTest` (11 TTL boundary cases). **Never executed — no JVM in this VM.**

### Contract facts verified from backend source
- **No HMAC anywhere in the backend** (`grep -rn hmac apps/backend/app/` — zero hits; the only hits in the tree are inside `.venv` third-party packages). The server sends **only** the Ed25519 signature in the FCM message. The native implementation checks Ed25519 + TTL + action + device_id + nonce-freshness only. No HMAC check was invented.

## 4. File list

### Created — Kotlin main (`apps/client/android/app/src/main/java/ir/sedalock/app/`, 4,956 lines total)
| File | Lines | Owner |
|---|---|---|
| `MainActivity.kt` | 27 | C (converted from `MainActivity.java`, deleted) |
| `VoiceLockPlugin.kt` | 814 | C (+ coordinator fixes) |
| `fcm/CanonicalCrypto.kt` | 144 | C |
| `fcm/SedaLockMessagingService.kt` | 248 | C |
| `fcm/ServerApi.kt` | 261 | C |
| `fcm/TrustStore.kt` | 327 | C |
| `lock/AuditLogStore.kt` | 172 | B |
| `lock/GuardService.kt` | 737 | B (+ coordinator fixes) |
| `lock/LockEngine.kt` | 290 | B |
| `lock/LockMode.kt` | 37 | B |
| `lock/LockOverlayActivity.kt` | 149 | B |
| `lock/SafeModeBootReceiver.kt` | 70 | B |
| `lock/SedaLockAccessibilityService.kt` | 120 | B |
| `lock/SedaLockDeviceAdminReceiver.kt` | 51 | B |
| `ml/AntiSpoof.kt` | 205 | A |
| `ml/AudioRecorder.kt` | 129 | A |
| `ml/AudioUtils.kt` | 102 | A |
| `ml/ModelManager.kt` | 348 | A |
| `ml/PersianAsr.kt` | 232 | A |
| `ml/SpeakerVerifier.kt` | 106 | A |
| `ml/VadGate.kt` | 105 | A |
| `ml/VerifyPipeline.kt` | 282 | A |

### Created — Kotlin tests (`apps/client/android/app/src/test/java/ir/sedalock/app/`, 978 lines)
`fcm/CanonicalCryptoTest.kt` (132), `fcm/CommandFreshnessTest.kt` (74), `lock/AuditLogStoreTest.kt` (122), `lock/LockAckDedupeTest.kt` (69), `lock/LockEngineTest.kt` (85), `ml/AudioUtilsTest.kt` (116), `ml/PersianAsrTest.kt` (128), `ml/VerifyPipelineTest.kt` (252).

### Created — resources
`res/xml/device_admin_policies.xml` (force-lock only), `res/xml/accessibility_service_config.xml`; `res/values/strings.xml` appended (device-admin disclosure, guard notification channel/title/text).

### Changed — build / manifest / TypeScript
- `app/build.gradle` — Kotlin plugin + all Phase 3 dependencies + `pickFirst libonnxruntime.so` + `jvmTarget = '17'` (coordinator fix).
- `build.gradle` (android root) — Kotlin classpath `2.4.21`, JitPack repo scoped to `com.github.k2-fsa.*`.
- `AndroidManifest.xml` — 6 components + 6 permissions (see §1).
- `apps/client/src/bridge/voiceLockPlugin.ts` — `GuardEventType` + `'REJECTED_SPOOF'`.
- `apps/client/src/store/useGuardStore.ts` — same union extended (required for `tsc`).

### Not touched
Backend (Phase 1), React screens, Worker A/B files except the two coordinator fixes above. No commit, no push.

## 5. What could NOT be verified here — exact list

1. **No Kotlin compilation.** No Android SDK, no Java, no Kotlin compiler in this VM. The first `./gradlew assembleDebug` on a machine with the SDK is the verification gate for every file in §4.
2. **`npx cap sync android` never ran.** It needs the Android SDK (and it copies the web build into `android/app/src/main/assets/`). The Capacitor plugin registration (`MainActivity.registerPlugin`) was verified only by reading the installed Capacitor 8.6.3 sources.
3. **Kotlin unit tests never executed** (90 `@Test`, 8 files) — no JVM. First run: `./gradlew testDebugUnitTest`.
4. **No Gradle dependency resolution.** JitPack (`com.github.k2-fsa:sherpa-onnx:v2.0.1`) and Maven Central reachability from the build machine are unproven here. Known first-build risks, all flagged in code comments: which copy `pickFirst` picks for `libonnxruntime.so` (sherpa-onnx vs onnxruntime-android) and whether both still load; sherpa-onnx 2.0.1 Java API names (Worker A flagged these too); `security-crypto:1.1.0` deprecation warnings (expected, not errors); Capacitor 8 plugin reflection on the Kotlin `@PermissionCallback` / `@ActivityCallback` methods.
5. **No on-device run.** No install, no Device Admin activation, no real FCM delivery, no real lock/unlock, no ambient-lock test, no enrollment with genuine voice. Mission §7.3 acceptance (5-sample enroll + sync + 3 genuine unlocks, impostor rejected, tampered FCM rejected, offline ambient lock) is **entirely unverified** — it needs the POCO X5.
6. **No live FCM send.** Backend `init_firebase()` was verified in Phase 3 prep, but no message has been sent to a real device token (needs a registered device + token — see §6 blocker).
7. **No model download test.** `ModelManager.ensureModelsLoaded()` has never run; the Whisper ONNX export repo choice (`CHOCHICHO/twirly-whisper-large-v3-turbo-int8` vs `csukuangfj/sherpa-onnx-whisper-turbo`) is still the owner's open decision, and the ~1 GiB on-device footprint is unconfirmed in practice.

Note: an Android SDK install (Temurin 17 JDK + Android cmdline-tools) was started in the background by the parent agent on 2026-12-04 ~22:41 UTC, downloading into `~/workspace`. It is NOT part of Phase 3 and the coordinator did not touch it. If it completes, the Gradle build in §7 can run in this VM as part of Phase 4.

## 6. Blockers / open decisions (for the owner)

1. **Remote lock cannot work until the frontend wires trust.** No React screen calls `registerDevice` (TS) or `saveServerTrustConfig`. Until the frontend does `login → registerDevice → saveServerTrustConfig({deviceId, serverPublicKeyEd25519, authToken, apiBaseUrl})`, `SedaLockMessagingService` has no server key/deviceId and drops every FCM command with `REJECTED_NO_TRUST` (by design — never locks without a verified signature). This is the single most important follow-up for remote lock. (Screen wiring is Phase 4 / frontend work, not Phase 3.)
2. **Whisper model on-device (~1 GiB).** Total on-device footprint ≈ 1.00 GiB (Whisper ~0.97 GiB). Owner decision pending: keep large-v3-turbo (int8) or use a smaller model. Also the export-repo choice above (§5.7).
3. **Lock-ack dedupe not wired in the messaging service.** `LockAckDedupe` (Worker B) exists for at-most-once acking, but `SedaLockMessagingService` does not call it — the ack path is single-shot per delivery plus one retry. A *replayed* command is dropped (nonce consumed), but a *legitimately re-sent* command with a new nonce and the same `command_id` is not deduped at the ack layer. The 30 s guard makes a second lock within the window a no-op.
4. **`packagingOptions pickFirst` for `libonnxruntime.so`.** The first build must verify which copy wins and that both sherpa-onnx and AASIST-L still load.
5. **Audio capture duplication.** `AudioRecorder.kt` exists (Worker A) but `GuardService` and `VoiceLockPlugin` capture with `AudioRecord` directly. Harmless; consolidation is optional cleanup.
6. **Challenge-generator note (from Phase 1, still open):** «شصت» is a spoken homophone of «شست» in Persian, so the challenge generator should exclude the 60s (or add phonetic tolerance). Owner decision, not built.

## 7. Commands to run on the user's Windows PC (or in this VM once the SDK install completes)

Prerequisites: JDK 17, Android SDK with platform 36 + build-tools, `ANDROID_HOME` (or `ANDROID_SDK_ROOT`) set, SDK licenses accepted (`sdkmanager --licenses`). Then, from a terminal:

```powershell
cd <repo>\sedalock\apps\client
npm run typecheck
npm run build
npx cap sync android
cd android
.\gradlew.bat assembleDebug
.\gradlew.bat testDebugUnitTest
```

On Linux/macOS the last two lines are `./gradlew assembleDebug` and `./gradlew testDebugUnitTest`. The APK lands at `apps\client\android\app\build\outputs\apk\debug\app-debug.apk`.

On-device acceptance (needs the POCO X5, after install):
1. Open the app → onboarding → grant mic + notification permissions → activate Device Admin (exact disclosure shown) → enable the accessibility service → disable battery optimization.
2. Enroll 5 voice samples → finalize → voiceprint syncs to the backend (check the server log / `GET /api/v1/voiceprint` state).
3. Three genuine unlocks pass (cosine ≥ 0.65, phrase ≥ 0.80); an impostor voice is rejected; a tampered FCM command is rejected; the phone locks offline by voice command with no network.

## 8. Handoff note

The user authorized completion through Phase 4 + APK delivery on 2026-12-04 ~02:10 Tehran (recorded in `~/MEMORY.md` after this coordinator's task was assigned). **Phase 4 was NOT started by this coordinator** — its task scope was Phase 3 only. Phase 4's work (final integration, end-to-end tests, APK build and delivery) is a separate assignment; the §5–§6 items above are its input, and the background SDK install (§5 note) may let the Gradle build run in this VM.
