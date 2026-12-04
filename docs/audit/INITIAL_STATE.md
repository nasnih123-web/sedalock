# SedaLock — Initial State Audit (Step 0, R1 remediation)

- **Audit date/time:** 2026-12-04 02:22 Asia/Tehran (audit run 02:19–02:35)
- **Auditor:** Step 0 auditor (read-only; no source modified, no commit/push, no test suite run)
- **Repo state:** **NOT a git repository.** `git status` fails (`fatal: not a git repository`); no `.git` directory exists anywhere under `~/workspace/sedalock` (searched to depth 4). No branch, no HEAD, no git history. `.gitignore` exists at repo root.
- **Scope:** `~/workspace/sedalock` only. Reports `PHASE1-REPORT.md`, `PHASE2-REPORT.md`, `PHASE3-REPORT.md`, `FIX-REPORT.md` were read as claims and checked against the files; counts below are the auditor's own.
- **Status key:** IMPLEMENTED = code/files present on disk as described; PARTIALLY_IMPLEMENTED = present but incomplete, unwired, or never executed; NOT_IMPLEMENTED = absent. MOCK/DEMO flags are called out separately. "Uncompiled" = Kotlin code never built (see §3/§8).

## Summary table

| Area | Status | Evidence |
|---|---|---|
| 0. Git / repo state | NOT_IMPLEMENTED (no VCS) | No `.git` anywhere; `git status` fatal |
| 0. Project structure | IMPLEMENTED | `apps/backend`, `apps/client`, `apps/client/android`, `infra`, `secrets`, reports present |
| 1. Backend ONNX models | IMPLEMENTED (on disk, hashes verified) | CAM++/VAD/AASIST/Vosk/Whisper files + SHA-256, §1 |
| 1. Vosk usage | NOT_IMPLEMENTED (dead weight) | No `import vosk` in app code; `vosk` not installed in `.venv` |
| 1. On-device models | NOT_IMPLEMENTED (download specs only) | `ModelManager.kt` specs; zero model files under `apps/client/android` |
| 2. npm versions | IMPLEMENTED | lockfile-resolved: React 19.3.1, TS 5.9.3, Vite 8.4.1, Glisse 1.0.2, Capacitor 8.6.3 |
| 2. Python packages | IMPLEMENTED (venv resolves) | `.venv` Python 3.12.3; FastAPI 0.165.1, onnxruntime 1.32.0, faster-whisper 1.2.1 |
| 3. Gradle deps | PARTIALLY_IMPLEMENTED (declared, never resolved) | AGP 8.13.0 / Gradle 8.14.3 / Kotlin 2.4.21 declared; no `platforms/`, no `~/.gradle`, no `build/` dirs |
| 4. Backend ↔ TS API coverage | IMPLEMENTED | 12 backend routes; TS covers 11, native covers lock-ack; no orphan route either side |
| 5. DB migrations | IMPLEMENTED (code) / never run here | Single Alembic revision `0001`; `env.py` wired to `Base.metadata`; no `.env`, no live DB |
| 6. Tests (inventory only) | IMPLEMENTED (files exist) | Backend 11 files / 49 `def test_`; frontend 5 files / 25 `it/test(`; Android 9 files / 91 `@Test` |
| 7. Firebase | PARTIALLY_IMPLEMENTED | Config + code wired; zero evidence any FCM send ever ran |
| 8. Mic / GuardService | IMPLEMENTED (code, uncompiled) | Foreground mic service, notification, boot receiver; no auto-start on app launch |
| 9. Real lock | IMPLEMENTED (code, uncompiled) | `dpm.lockNow()` + accessibility fallback + overlay; accessibility path reports success on dispatch |
| 10. Ed25519 / signing | IMPLEMENTED (code) | Backend canonical sign/verify + native `CanonicalCrypto`; ephemeral-key fallback if env unset |
| 10. Trust wiring | PARTIALLY_IMPLEMENTED | `ensureDeviceRegistered()` IS called after login/register; never on app start for a persisted session |
| 11. Enrollment / voiceprint | IMPLEMENTED (code) | Backend 5-sample enroll + sync validation; native finalize + centroid sync; 60s-number homophone issue open |
| 12. Privacy / retention | PARTIALLY_IMPLEMENTED | Backend audio in-memory only; native enroll PCM files on disk; transcripts persisted in audit + server events |

## 0. Git / repo state and project structure

- No VCS: `git status` → `fatal: not a git repository`; `find . -maxdepth 4 -name .git` → empty. Nothing to diff, branch, or roll back to.
- Top level: `.agents/`, `.claude/`, `.gitignore`, `FIX-REPORT.md`, `PHASE1-REPORT.md`, `PHASE2-REPORT.md`, `PHASE3-REPORT.md`, `apps/`, `infra/`, `phase2-screenshots/` (8 PNGs), `secrets/`, `skills-lock.json`.
- `apps/backend`: FastAPI app (`app/main.py`, `app/api/`, `app/core/`, `app/db/`, `app/ml/`, `app/services/`), `alembic/`, `tests/`, `pyproject.toml`, `Dockerfile`, `.venv/` (775 MB). No `requirements*.txt` — deps live only in `pyproject.toml`.
- `apps/client`: React app (`src/`, `capacitor.config.ts`, `package.json`, `package-lock.json`, `dist/` build output present), `android/` (Capacitor Android project).
- `apps/client/android`: 22 main Kotlin files (§6/§9), 9 test files, `build.gradle`, `app/build.gradle`, `variables.gradle`, `gradle.properties`, `gradlew`, `google-services.json` in `app/`.
- `infra/`: `docker-compose.yml` (postgres pgvector:pg16, redis:7-alpine, backend, nginx), `nginx.conf`, `.env.example`, `scripts/fetch_models.sh`. No `infra/.env` and no `apps/backend/.env` on disk.
- Android SDK install (other agent, in progress): `~/workspace/android-sdk/cmdline-tools/latest/bin/sdkmanager` exists; **no** `platforms/`, **no** `build-tools/` yet. JDK present: `~/workspace/jdk-17/bin/java` = Temurin 17.0.21.1. No `~/.gradle`, no `apps/client/android/build` or `app/build` — Gradle has never run here.

## 1. Real ONNX model files (hashes computed by this audit, not copied)

All under `apps/backend/app/ml/models/` (backend only):

| File | Bytes | SHA-256 (computed) |
|---|---|---|
| `3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx` | 28,281,164 | `aa3cfc16963a10586a9393f5035d6d6b57e98d358b347f80c2a30bf4f00ceba2` |
| `silero_vad.onnx` | 2,313,101 | `6b99cbfd39246b6706f98ec13c7c50c6b299181f2474fa05cbc8046acc274396` |
| `aasist_l.onnx` | 766,114 | `f43f0a638b52846f5d0e630c0a738d10e9306325945127c6f8662d559585f218` |
| `vosk-model-small-fa-0.42.zip` | 53,431,220 | `977cb5faa538f3a835ccfd35f5f6d8284b5c450b89c700b9bd4736b66536ad46` |
| `vosk-model-small-fa-0.42/` (extracted) | 97 MB total | per-file hashes not in manifest except `am/final.mdl` |
| `whisper-large-v3-turbo/model.bin` | 1,617,884,929 | `e76620f83d5f5b69efd3d87e3dc180c1bd21df9fbebacfd4335e5e1efcc018da` |

- The three ONNX hashes match `MANIFEST.sha256` exactly; the Whisper hash matches the HF download metadata filenames in the vendored `.cache/huggingface/download/` dir. `MANIFEST.sha256` lists only the 3 ONNX files + `vosk/.../am/final.mdl` — no Whisper or Vosk-zip entry.
- `whisper-large-v3-turbo/` also contains `config.json`, `preprocessor_config.json`, `tokenizer.json`, `vocabulary.json` (2.2 GB dir total, incl. stale `.incomplete` HF cache fragments).
- Download scripts exist (`infra/scripts/fetch_models.sh`) but are not the source of the files — the files are already on disk.
- **Vosk: NOT_IMPLEMENTED as used code.** No `import vosk` anywhere in `apps/backend/app/`; the only reference is the vendored `vosk-model-small-fa-0.42/test/test_simple.py`. `vosk` is **not installed** in `.venv` (`ModuleNotFoundError`). The backend ASR path is faster-whisper only (`app/ml/persian_asr.py:45-53`, `WhisperModel(str(settings.model_dir / "whisper-large-v3-turbo"))`).
- **On-device models: NOT_IMPLEMENTED.** `find apps/client/android -iname '*.onnx' -o -iname '*.tflite' -o -iname '*vosk*' -o -iname '*whisper*'` → zero files. `ModelManager.kt:229-326` only declares download specs (URLs, expected sizes, SHA-256) for 6 artifacts to `<filesDir>/models/`: CAM++ (28,281,164 B), silero VAD v5 (2,313,101 B), AASIST-L (766,114 B), Whisper int8 encoder (676,517,811 B), decoder (361,352,573 B), tokens (816,730 B) from `CHOCHICHO/twirly-whisper-large-v3-turbo-int8`. Note: on-device Whisper is the int8 sherpa export, a different artifact from the backend's 1.6 GB `model.bin`. `ModelManager.ensureModelsLoaded()` downloads + SHA-verifies at runtime; it has never run (no device, no build).

## 2. Real npm / Python versions

- `apps/client/package.json` declares: React 19.3.1, TypeScript 5.9.3, Vite 8.4.1, `glisse` 1.0.2, Tailwind 4.3.5, Capacitor 8.6.3, Zustand 5.1.0. `package-lock.json` (lockfileVersion 3) resolves exactly those versions. Note: the package is `glisse`, not `@glisse/react` (no such entry in the lockfile). `node_modules/` present (235 MB), `dist/` build output present.
- `apps/backend/pyproject.toml` (`requires-python >=3.12,<3.14`): fastapi, uvicorn, pydantic, sqlalchemy[asyncio], asyncpg, aiosqlite, alembic, pgvector, redis[hiredis], firebase-admin, cryptography, argon2-cffi, pyjwt, numpy, scipy, soundfile, onnxruntime, sherpa-onnx, faster-whisper, httpx. No `requirements*.txt`.
- `.venv` resolves (Python 3.12.3): fastapi 0.165.1, uvicorn 0.55.0, SQLAlchemy 2.1.9, alembic 1.20.1, onnxruntime 1.32.0, sherpa-onnx 2.0.3, faster-whisper 1.2.1, firebase-admin 7.8.0, redis 8.2.0, numpy 2.5.5, scipy 1.18.1, soundfile 0.14.0, cryptography 51.0.0, argon2-cffi 25.1.0, PyJWT 2.15.1, pgvector 0.5.1, asyncpg 0.32.0, aiosqlite 0.22.1, pytest 9.2.0, pytest-asyncio 1.5.0. `import faster_whisper` OK; `import vosk` fails (see §1).

## 3. Declared Gradle deps (never resolved)

- Root `apps/client/android/build.gradle`: AGP `com.android.tools.build:gradle:8.13.0`, `google-services:4.4.4`, Kotlin Gradle plugin `2.4.21`.
- `gradle/wrapper/gradle-wrapper.properties`: Gradle **8.14.3** (`gradle-8.14.3-all.zip`).
- `variables.gradle`: `minSdkVersion 24`, `compileSdkVersion 36`, `targetSdkVersion 36`; junit 4.13.2, espresso 3.7.0, cordovaAndroid 14.0.1.
- `app/build.gradle`: namespace/applicationId `ir.sedalock.app`, `jvmTarget = '17'`, Firebase BoM `35.2.0` (`firebase-messaging`, no version), `com.github.k2-fsa:sherpa-onnx:v2.0.1` (JitPack, group-scoped), `com.microsoft.onnxruntime:onnxruntime-android:1.32.0`, `androidx.security:security-crypto:1.1.0`, `org.bouncycastle:bcprov-jdk18on:1.87`, kotlin-stdlib 2.4.21, `pickFirst` for duplicate `libonnxruntime.so` (comment notes the first Gradle build must verify which copy wins).
- **Resolution was never run:** no `platforms/` or `build-tools/` under `~/workspace/android-sdk`, no `~/.gradle`, no `android/build` or `app/build` directories. Every version above is DECLARED only; no dependency has ever resolved in this environment.

## 4. Implemented vs incomplete APIs

Backend routes (`app/main.py:81-86` mounts all under `/api/v1`):

| Route | Handler |
|---|---|
| `POST /api/v1/auth/register` | `app/api/auth.py:93` |
| `POST /api/v1/auth/login` | `app/api/auth.py:116` |
| `POST /api/v1/auth/refresh` | `app/api/auth.py:141` |
| `POST /api/v1/devices/register` | `app/api/devices.py:64` (upsert by `fcm_token`, returns `device_id`, server Ed25519 public key, `server_signing_kid`) |
| `PATCH /api/v1/devices/{device_id}/settings` | `app/api/devices.py:102` (`lock_mode` device_admin/accessibility, `similarity_threshold` 0.50–0.85, `is_armed`) |
| `POST /api/v1/devices/{device_id}/lock-ack` | `app/api/devices.py:122` (Ed25519 device-signature auth, no JWT) |
| `POST /api/v1/voiceprint/sync` | `app/api/voiceprint.py:35` (192-value centroid, norm 0.99–1.01) |
| `POST /api/v1/voiceprint/enroll-audio` | `app/api/voiceprint_enroll.py:32` (exactly 5 WAV files) |
| `POST /api/v1/remote-lock/challenge` | `app/api/remote_lock.py:55` (Redis-backed, TTL 45 s) |
| `POST /api/v1/remote-lock/verify-and-lock` | `app/api/remote_lock.py:85` (multipart audio + challenge_id) |
| `POST /api/v1/remote-lock/emergency-pin` | `app/api/remote_lock.py:118` (password + 6-digit PIN, signed FCM dispatch) |
| `GET /api/v1/events/` | `app/api/events.py:16` (`?device_id&limit`, limit 1–100, default 30) |
| `GET /health` | `app/main.py:79` (`{status, ml_ready}`; lifespan asserts CAM++ dim == 192) |

TS client (`apps/client/src/api/client.ts`, 315 lines) covers 11 of 12: `register`, `login`, `refreshTokens`, `registerDevice`, `patchDeviceSettings`, `syncVoiceprint`, `enrollAudio`, `getChallenge`, `verifyAndLock`, `emergencyPin`, `listEvents`. Default base URL `http://localhost:8000` unless `VITE_API_BASE_URL` is set (`client.ts:52-53`, `useAuthStore.ts:20-24`).
- **No TS route lacks a backend counterpart; no backend route lacks a caller.** The one split: `lock-ack` has no TS caller — it is covered natively by `ServerApi.sendLockAck` (`ServerApi.kt:99-127`). Callers verified: `RemoteLockPortal.tsx` uses challenge/verify-and-lock/emergency-pin/listEvents; `AuditLogSheet.tsx:66` uses listEvents; `SecuritySettings.tsx` uses patchDeviceSettings; `VoiceEnrollment.tsx:81` uses syncVoiceprint.

## 5. DB migrations

- Alembic present: `alembic.ini`, `alembic/env.py` (imports `Base` from `app/db/models.py:13`, `target_metadata = Base.metadata`, URL from `settings.database_url`), exactly **one** revision: `alembic/versions/0001_initial.py` (`revision = "0001"`, `down_revision = None`, 142 lines) creating 4 tables: `users`, `devices`, `voiceprints`, `lock_events`.
- Models (`app/db/models.py`): `User` (users), `Device` (devices, incl. `device_public_key_ed25519`, `server_signing_kid`, `lock_mode`, `similarity_threshold`, `is_armed`), `Voiceprint` (voiceprints, `centroid_embedding` via `EmbeddingVector` TypeDecorator — pgvector when available, JSON fallback), `LockEvent` (lock_events, `trigger_source`, `cosine_score`, `spoof_bonafide_prob`, `asr_transcript_fa`, `challenge_matched`, `outcome`).
- Schema is migration-managed in code, but **no evidence any migration ever ran**: no `.env` (default `database_url` is a local SQLite path in `config.py`), no live Postgres here, `docker-compose.yml` Postgres service never started in this audit (read-only scope).

## 6. Existing tests (inventory only — suites NOT run)

- Backend pytest: 11 files in `apps/backend/tests/` (`test_auth`, `test_challenge`, `test_devices`, `test_emergency_pin`, `test_enroll_audio`, `test_events`, `test_fcm_signing`, `test_gates`, `test_lock_ack`, `test_verify_and_lock`, `test_voiceprint_sync`) + `conftest.py`, `fakes.py`, 6 fixture WAVs + `challenge-sample.txt`. **49 `def test_` total** (7/2/4/4/4/2/2/8/3/8/5 per file) — matches the PHASE1-REPORT count claim. **Caveat:** `.pytest_cache/v/cache/lastfailed` lists **12 test nodeids as failed** (incl. `test_login_rate_limit_429_on_6th_attempt`, `test_emergency_pin_dispatches_signed_lock`, `test_enroll_happy_path`, `test_lock_ack_success_flips_event`, `test_camplus_two_tones_dissimilar`); this cache may be from an intermediate run, not the reported final run — unresolved without running the suite, which is another worker's job.
- Frontend Vitest: 5 files in `apps/client/src/test/` (`aria-labels`, `backdrop`, `deviceRegistration`, `no-onchange`, `single-tabbar`) + `setup.ts`. **25 `it(`/`test(` occurrences** (8/3/7/5/2). **Caveat:** FIX-REPORT.md:10 claims "4 files, 12 passed" — stale; `deviceRegistration.test.ts` (7 tests, the Phase-4 trust-wiring tests) postdates it.
- Android Kotlin tests: 9 files (`app/src/test/...`): 8 `.kt` + `ExampleUnitTest.java`. **91 `@Test` annotations** (CanonicalCryptoTest 10, CommandFreshnessTest 11, AuditLogStoreTest 7, LockAckDedupeTest 6, LockEngineTest 11, AudioUtilsTest 13, PersianAsrTest 17, VerifyPipelineTest 15, ExampleUnitTest 1). Never executed here — no Gradle/JDK build has run (see §3).

## 7. Firebase state

- `apps/client/android/app/google-services.json` present (695 B). Read (config, not secret): `project_id` = `unique-provider-456812-d5`; client `package_name` = `ir.sedalock.app` (nested under `client_info.android_client_info`); 1 API key entry; `project_number` 943831909864. `app/build.gradle: try { ... apply plugin: 'com.google.gms.google-services' }` applies the plugin only if the file is non-empty.
- Service-account file `secrets/firebase-service-account.json` exists, permissions **600** (`-rw-------`, 2,419 B). Contents never printed or read (per task).
- Backend: `app/services/fcm.py` — `init_firebase()` (uses `settings.firebase_credentials_path`, env `SEDALOCK_FIREBASE_CREDENTIALS_PATH`, else default credentials; raises `FCMNotConfigured` on failure), `build_lock_command_fields()` / `sign_lock_command()` / `build_fcm_message()` (data-only message, Android high priority, TTL 60 s) / `send_lock_command()` (`messaging.send`). Call sites: `app/services/lock_pipeline.py:212` (verify-and-lock success) and `app/api/remote_lock.py:154` (emergency PIN). `settings.lock_command_valid_ms = 90_000` (`config.py`).
- Native: `SedaLockMessagingService.kt:54` (`onMessageReceived`, `onNewToken`, `onBoot`) — see §9/§10 for the validation chain.
- **No evidence any FCM send has ever run:** no logs, no message IDs, no device token, no live backend/DB in this environment; `init_firebase()` is only called from `send_lock_command()`, which has no recorded invocation. Status PARTIALLY_IMPLEMENTED (wired, never exercised).

## 8. Mic service state

- `GuardService.kt:148` (`class GuardService : Service()`), declared in `AndroidManifest.xml` as `android:foregroundServiceType="microphone"`, `exported=false`. Permissions declared: `RECORD_AUDIO`, `POST_NOTIFICATIONS`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MICROPHONE`, `RECEIVE_BOOT_COMPLETED`, `WAKE_LOCK`.
- Foreground: `startForegroundIfNeeded()` (`GuardService.kt:320-336`) posts notification id 1001 via `FOREGROUND_SERVICE_TYPE_MICROPHONE` (API 29+), channel created in `createNotificationChannel()` (`:360-370`, IMPORTANCE_LOW, ongoing, low priority). `startForeground` refusal (e.g. missing notification permission) returns false and the service stops itself — fail-closed.
- Start/stop triggers: `onStartCommand` handles `ACTION_START` / `ACTION_STOP` (`GuardService.kt:168-220`); companion `start(context)` / `stop(context)` (`:713-725`) use `ContextCompat.startForegroundService`. Armed flag persisted in SharedPreferences (`KEY_GUARD_ARMED = "guard_armed"`, `:674-676,689-732`); the flag is cleared only by an explicit stop. `onStartCommand` re-arms only if armed (START_STICKY path, `:201-203`).
- Capture: direct `AudioRecord` 16 kHz mono PCM16 (`GuardService.kt:402-429`) — **not** via `AudioRecorder` (see §9 note). WakeLock held while listening (`:375+`).
- `SafeModeBootReceiver.kt`: handles `BOOT_COMPLETED` + `MY_PACKAGE_REPLACED` (declared in manifest, `exported=false`); restarts the guard **only if `GuardService.isArmed(context)`**, otherwise stays stopped; then calls `SedaLockMessagingService.onBoot(context)` for the FCM token re-check. Not `directBootAware` (TrustStore is credential-encrypted).
- **No auto-start on app launch:** `VoiceLockPlugin.load()` only calls `ServerApi.retryPendingRegistration()`; the guard starts only from `startGuardService()` (TS `GuardDashboard.tsx:145`) or the boot receiver. Guard events posted on `GuardEventBus`: `MATCH_LOCKED | REJECTED_SPEAKER | REJECTED_PHRASE | REJECTED_SPOOF | SERVICE_STOPPED` (`GuardService.kt:105-150`, `voiceLockPlugin.ts:36`).

## 9. Real-lock implementation state

- `LockMode.kt`: enum `DEVICE_ADMIN("device_admin")` / `ACCESSIBILITY("accessibility")`; `fromString` fails closed to `DEVICE_ADMIN` for unknown values.
- `LockEngine.kt:145` `lockNow(context, mode)`: 30 s suppression window first (`GUARD_WINDOW_MS = 30_000`, `:59`; `isWithinWindow`, `canLockNow`); inside the window returns `LockResult(locked=false, methodUsed="guard_active")` without touching the platform. `LockResult(locked: Boolean, methodUsed: String)` (`:64-65`).
- Device-admin path (`:157-169`): checks `isDeviceAdminActive()` (throws `SecurityException` with Persian message if not active), calls `dpm.lockNow()`, records lock time, returns `locked=true, methodUsed="device_admin"`. `SedaLockDeviceAdminReceiver.kt:24` extends `DeviceAdminReceiver`; policies file `res/xml/device_admin_policies.xml` requests **force-lock only** (no wipe/reset-password).
- Accessibility path (`:171-181`): checks `SedaLockAccessibilityService.isEnabled()`, dispatches `requestLock()` (broadcast → `performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)`, `SedaLockAccessibilityService.kt:52-53`), records lock time, returns `locked=true, methodUsed="accessibility"`. **Flag:** success is reported on dispatch, before the `performGlobalAction` result is known; the service audits the result separately (`LOCK_ACKED` / `LOCK_FAILED`).
- `LockOverlayActivity.kt:43`: opaque `#121212` overlay, `FLAG_SHOW_WHEN_LOCKED | FLAG_TURN_SCREEN_ON`, shows lock timestamp, `onResume()` finishes when the keyguard is unlocked. **Flag:** it has an "open app" button (`overlay_unlock_button`) that launches `MainActivity` — the overlay is dismissible by tapping it, despite the manifest comment calling it "never dismissible".
- Lock states as actually implemented (no R1 target states invented): `LockResult.methodUsed` strings `"device_admin" | "accessibility" | "guard_active"`; `VerifyOutcome` enum (`VerifyPipeline.kt:50-56`): `PASS, TOO_QUIET, DURATION_INVALID, REJECTED_SPOOF, REJECTED_PHRASE, REJECTED_SPEAKER`; FCM audit outcomes (`SedaLockMessagingService.kt:69-200`): `REJECTED_BAD_ACTION, REJECTED_NO_TRUST, REJECTED_DEVICE_MISMATCH, REJECTED_BAD_MODE, REJECTED_MISSING_FIELD, REJECTED_BAD_SIGNATURE, REJECTED_BAD_TIMESTAMP, REJECTED_NOT_YET_VALID, REJECTED_EXPIRED, REJECTED_NONCE_REPLAY, REJECTED_NONCE_STORE, LOCK_FAILED, LOCK_ACK_FAILED`; `LockAckDedupe` (`LockEngine.kt:212-288`) claims/has-acked per `command_id`, persisted in SharedPreferences.
- **Stale-comment / dead-code flag:** `GuardService.kt:41-51` and `VoiceLockPlugin.kt:18,310` claim `AudioRecorder` "does NOT exist". It **does** exist — `ml/AudioRecorder.kt:33` (`class AudioRecorder`, `recordSample()`) — but **no production caller references it** (grep finds only comments); both `GuardService` and `VoiceLockPlugin.recordSampleDirect` use raw `AudioRecord`. Dead class + stale comments.
- All native lock code is **uncompiled** (see §3): no runtime proof `lockNow()` works on a device.

## 10. Ed25519 / signing state

- Backend `app/core/security.py:91-116`: `canonical_string(fields)` = `"\n".join(f"{k}={v}" for k,v in sorted(fields.items()))`; `sign_canonical_fields()` (Ed25519, base64 signature); `verify_canonical_signature()` (fail-closed `False` on any exception). `get_server_private_key()` (`:67-83`): reads 32-byte seed from `settings.server_ed25519_private_key_b64` (env `SEDALOCK_SERVER_ED25519_PRIVATE_KEY_B64`); **if unset, generates an ephemeral in-process key and logs a warning** — the server identity (and therefore every previously issued server public key / trust record) changes on each process restart. Default `server_signing_kid = "sedalock-server-1"` (`config.py`).
- Native `CanonicalCrypto.kt:70-137`: BouncyCastle Ed25519 (`bcprov-jdk18on:1.87`, minSdk 24 — `java.security` Ed25519 needs API 33); `canonicalString` (same sorted `k=v` newline format), `verifyEd25519` (fail-closed, 32-byte key / 64-byte signature length checks), `signEd25519` (requires exactly 32-byte seed), `publicKeyFromSeed`, `isValidPublicKeyB64`, `isCommandFresh(issuedAtMs, expiresAtMs, nowMs)`.
- `TrustStore.kt` (EncryptedSharedPreferences, file `sedalock_trust`; field names only): `device_id`, `server_public_key_ed25519`, `server_signing_kid`, `auth_token`, `api_base_url`, `device_key_seed_b64`, `lock_mode`, `similarity_threshold`, `custom_phrase_fa`, `centroid_b64`, `has_local_voiceprint`, `last_lock_at_ms`, `seen_nonces` (cap 100), `pending_fcm_token`, `last_fcm_token`; defaults lock mode `device_admin`, threshold 0.65, phrase `گوشی قفل شو`. `GuardConfig` / `ServerTrust` dataclasses (`:44-58`).
- `ServerApi.kt`: `registerDevice(context, fcmToken)` (`:63-98`, re-registration only — requires stored `ServerTrust`, throws otherwise), `sendLockAck` (`:99-127`, signs canonical `{command_id, device_id, locked_at_epoch_ms, lock_method_used}` with the device seed, POSTs `/devices/{id}/lock-ack` with no JWT, returns true only on `outcome == "LOCK_ACKED"`), `syncVoiceprint` (`:132-175`, validates 192 values, norm 0.99–1.01, sample count 3–10), `retryPendingRegistration` (`:177-192`, best-effort, never throws).
- **Trust-wiring gap — status changed vs the brief:** the gap is **closed in code for the login/register flow**. `OnboardingWizard.tsx:107` calls `ensureDeviceRegistered()` after both login and register; `src/lib/deviceRegistration.ts:65-135` does `getDeviceIdentity()` → TS `registerDevice()` (`api/client.ts:202`) → `saveServerTrustConfig()` (exactly-once per access token, in-flight dedup). **Remaining gap:** nothing calls it on app start for an already-logged-in session — `App.tsx` / `main.tsx` contain no `ensureDeviceRegistered` reference, so a returning user whose trust was never saved (or was wiped) gets remote lock only after their next login. Native `ServerApi.registerDevice` / `retryPendingRegistration` remain re-registration-only paths.

## 11. Enrollment / voiceprint state

- Native `VoiceLockPlugin.kt:316-455` `recordEnrollmentSample` (AudioRecord direct capture, RMS/duration gates, `persistEnrollSample` to `<filesDir>/enroll/sample-N.pcm`, see §12); `:456-535` `finalizeVoiceprint`: requires ≥3 samples, `ModelManager.ensureModelsLoaded()` (download + SHA-verify, fails with Persian message — never a fake voiceprint), `SpeakerVerifier` embeddings → `VerifyPipeline.computeCentroid` (L2-normalized), `TrustStore.saveCentroid`, best-effort `ServerApi.syncVoiceprint` (failure audits `VOICEPRINT_SYNC_FAILED`, does not fail finalization).
- TS `VoiceEnrollment.tsx:76-102`: after native finalize, calls TS `syncVoiceprint()` with the returned centroid when logged in (sample count `SAMPLE_COUNT = 5`, `:9`); when logged out, marks local-only with a Persian note.
- Backend `voiceprint_enroll.py:32-110`: exactly `REQUIRED_SAMPLES = 5` files; each must be WAV, 16 kHz, mono, PCM16, 1.5–6.0 s; pairwise cosine `MIN_PAIRWISE_COSINE = 0.55` else `INCOHERENT_SAMPLES`; centroid L2-normalized, stored with `model_version`, `sample_count`, `intra_speaker_std`.
- Backend `voiceprint.py:35`: sync validates centroid length exactly 192 and norm 0.99–1.01, upserts one voiceprint per user.
- Challenge generator (`app/ml/challenge.py`): `generate_challenge_text()` = 2 distinct words sampled from a 200-word list (`CHALLENGE_WORDS`) + a two-digit number 10–99 rendered via `persian_number_words()` (`app/ml/persian_asr.py:93-105`: tens map, 60 → `شصت`, compounds as `X و Y`). `generate_challenge()` returns `{challenge_id (uuid hex), nonce (32-byte hex), challenge_text_fa}`; TTL 45 s (`config.py: challenge_ttl_seconds = 45`), Redis key `challenge:{id}`.
- **60s-number issue (found in code):** numbers 60–69 all contain `شصت`, which ASR mishears as `شست` — the Phase-1 live failure (`«زیتونی یوز شستو پانچ»` vs `«زیتون یوز شصت و پنج»`, similarity 0.222) is exactly this. Nothing in `challenge.py` or `persian_asr.py` avoids, disambiguates, or special-cases the 60s; `word_similarity` is plain counter-intersection F1 with a 0.80 gate (`lock_pipeline.py:77`, `VerifyPipeline.kt: PHRASE_MIN_SIMILARITY = 0.80`). Kotlin `persianNumberWords` (`PersianAsr.kt:146-157`) mirrors the backend, including the same `شصت` mapping.
- Server gate order (`lock_pipeline.py:76-210`): RMS ≥ 0.01 → VAD speech 1.2–10.0 s → AASIST bonafide ≥ `anti_spoof_threshold` (0.60) → ASR word similarity ≥ 0.80 → speaker cosine ≥ device threshold. TOO_QUIET / DURATION_INVALID write **no** event row (by design, `:117-122`); rejections log `REJECTED_SPOOF` / `REJECTED_PHRASE` / `REJECTED_SPEAKER`; success logs `LOCK_DISPATCHED` only after `send_lock_command` succeeds. Native `VerifyPipeline.kt:99-184` mirrors the same order/thresholds (RMS 0.01, VAD 1.2–10 s, spoof 0.60, phrase 0.80, speaker default 0.65). Rate limit: `core/rate_limit.py` — 3 failed lock attempts per device in 120 s → 300 s lockout (`config.py`).

## 12. Privacy / retention state

- Backend audio: `voiceprint_enroll.py:47` and `remote_lock.py:98` do `await upload.read()` into memory (`io.BytesIO` → `decode_audio_bytes`); **no disk write of audio found** in `app/` (no `tempfile`, no `open(...,'wb')`, no `/tmp` path). Audio bytes are discarded after embedding/transcription; only embeddings, transcripts, and scores are stored (`lock_events.asr_transcript_fa`, `voiceprints.centroid_embedding`).
- Native audio: enrollment samples **are written to disk** as raw PCM — `VoiceLockPlugin.kt:832-843` (`<filesDir>/enroll/sample-{index}.pcm`, `persistEnrollSample`); deleted after finalize (`:541`, `enrollDir(...).listFiles()?.forEach { it.delete() }`). Guard listening uses in-memory `AudioRecord` segments; no guard audio file write found. Model downloads go to `<filesDir>/models/` (`ModelManager.kt:72-73`).
- Logs: grep for `Log.*(token|audio|password|seed|signature|centroid)` across native code finds **no log line carrying a value** — the only token-adjacent line is `SafeModeBootReceiver.kt:63` ("FCM token re-check after boot failed", no value). Backend `logger.*` lines carry no token/audio/password/centroid values. `ServerApi.kt:251` `persianMessageForStatus` is documented token-free; `postJson` rejects non-http(s) base URLs.
- Token storage: TS auth store (`useAuthStore.ts`) persists `accessToken` + `refreshToken` (+ `deviceId`, `apiBaseUrl`) via zustand `persist` middleware (localStorage-backed in the web view); native tokens/keys live in EncryptedSharedPreferences (`TrustStore.kt`, field names in §10) — device Ed25519 seed stored as `device_key_seed_b64`, never the public key alone. No token value was observed in any file this audit read.
- Retention: native audit log `AuditLogStore.kt` — JSONL at `filesDir/audit/events.jsonl`, capped at `MAX_EVENTS = 200` (`:48,128-134`, oldest trimmed); entries carry `cosineScore`, `phraseMatched`, `outcome`, timestamp, source — **transcripts are not in the native audit rows** (only `transcript` passed through the in-memory bus), but transcripts **are** persisted server-side in `lock_events.asr_transcript_fa`. No retention/expiry policy found for server events, voiceprints, or enroll PCM beyond the finalize delete.

## MOCK / DEMO flags (consolidated)

1. **Web fallback is demo-limited, honestly so** (`voiceLockPlugin.ts:142+`): `lockDeviceNow` always returns `{locked:false, methodUsed:'unavailable-web'}`; `getLocalAuditLogs` returns `{events:[]}`; `finalizeVoiceprint` and `getDeviceIdentity` throw; `startGuardService` only computes mic RMS / audio-level events — it never verifies a phrase or locks. No fake success anywhere in the web path.
2. **Vosk model is dead weight** (§1): files present, zero code use, package not installed.
3. **`AudioRecorder.kt` is dead code** with stale comments claiming it does not exist (§9).
4. **Accessibility lock reports success on dispatch** (§9) — `locked=true` before `performGlobalAction` completes.
5. **Lock overlay is dismissible** via its own button (§9), contrary to its "never dismissible" comment.
6. **Ephemeral server Ed25519 key** when `SEDALOCK_SERVER_ED25519_PRIVATE_KEY_B64` is unset (§10) — server identity is per-process.
7. **Report-count drift:** `.pytest_cache/lastfailed` lists 12 failed backend tests vs the PHASE1 "47 passed, 2 skipped" final-run claim; FIX-REPORT "4 files, 12 passed" vs 5 frontend test files / 25 `it/test(` occurrences now on disk. Neither was re-run in this audit.
8. **No live proof anywhere for the native side:** uncompiled Kotlin, never-resolved Gradle deps, no FCM send evidence, no migration ever run, no device run.

## Top gaps for R1

1. No git repository — no history, branching, or rollback for any R1 fix (`git status` fatal; no `.git` under the project).
2. Gradle never resolved — no `platforms/`/`build-tools/`, no `~/.gradle`, no `build/` dirs; AGP 8.13.0 / Gradle 8.14.3 / sherpa-onnx v2.0.1 / BoM 35.2.0 are declared-only (`apps/client/android/build.gradle`, `app/build.gradle`).
3. Native code never compiled — 22 main Kotlin files unbuilt; `AudioRecorder` dead code vs stale "does not exist" comments (`GuardService.kt:41-51`, `VoiceLockPlugin.kt:18,310`).
4. No on-device model files — `ModelManager.kt:229-326` specs only; first finalize/guard run must download ~1.04 GB (Whisper int8) over the network.
5. Trust wiring missing on app start — `ensureDeviceRegistered()` runs only in `OnboardingWizard.tsx:107`; `App.tsx`/`main.tsx` never call it, so a persisted session stays untrusted until next login (`src/lib/deviceRegistration.ts:65`).
6. Server Ed25519 key is ephemeral unless env-set — `security.py:67-83` generates a per-process key, invalidating prior trust records on restart.
7. 60s challenge homophone unhandled — `شصت` (60–69) vs ASR `شست`; no avoidance in `challenge.py` / `persian_asr.py:93-105`; Phase-1 live case scored 0.222.
8. Vosk shipped but unused — 53 MB zip + 97 MB extracted, no import, package not installed (`apps/backend/app/ml/models/vosk-model-small-fa-0.42/`).
9. Accessibility lock claims success on dispatch — `LockEngine.kt:171-181` returns `locked=true` before `performGlobalAction` result; only the service audits the real outcome.
10. Lock overlay dismissible — `LockOverlayActivity.kt` "open app" button exits the overlay despite the "never dismissible" comment.
11. Enrollment PCM retained on disk until finalize — `VoiceLockPlugin.kt:832-843` writes `<filesDir>/enroll/sample-N.pcm`; no encryption, deleted only on the finalize path.
12. Transcripts persisted without retention policy — server `lock_events.asr_transcript_fa` (`app/db/models.py:106-118`) and no expiry for events/voiceprints.
13. Test-count drift vs reports — `.pytest_cache/v/cache/lastfailed` lists 12 failed backend tests; frontend is 5 files / 25 tests vs FIX-REPORT's "4 files, 12 passed".
14. No `.env` anywhere — backend defaults apply (`database_url` SQLite, empty `firebase_credentials_path`, default JWT-secret warning in `config.py`); FCM init falls back to default credentials.
15. No evidence of a live FCM send — `send_lock_command` (`app/services/fcm.py:72-84`) has call sites but no recorded invocation, message ID, or device token anywhere.

## Could not inspect (and why)

- Test-suite outcomes (backend pytest, frontend Vitest, Android unit tests): execution belongs to another worker; this audit inventoried files/counts only.
- Gradle dependency resolution, Kotlin compilation, APK build, on-device behavior: Android SDK install still in progress (only `cmdline-tools` present at audit time); no build has ever run here.
- Live FCM delivery, live Postgres/Redis, migration execution: no `.env`, no live backend, no device token, no database in this environment.
- Service-account file contents: deliberately not read (existence + mode 600 only, per task).
- Runtime behavior of `GuardService`, `LockEngine`, `SedaLockMessagingService`, and the verify pipeline: code-read only; all fail-closed claims are as-written, unverified at runtime.
