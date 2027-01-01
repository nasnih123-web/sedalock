# SedaLock (سپر صوتی)

**English** | [فارسی](README.fa.md)

Lock an Android phone with its owner's voice — offline on the phone itself, or remotely from a web portal after three-factor voice verification.

![Platform: Android, minSdk 24](https://img.shields.io/badge/platform-Android%20(minSdk%2024)-3DDC84)
![Backend: Python 3.12 / FastAPI](https://img.shields.io/badge/backend-Python%203.12%20%2F%20FastAPI-009688)
![Client: React 19 / Capacitor 8](https://img.shields.io/badge/client-React%2019%20%2F%20Capacitor%208-61DAFB)
![Status: experimental, no real-device proof yet](https://img.shields.io/badge/status-experimental-orange)

> **Status — read this first.** The code is complete across all three layers (backend, web/Android client, native Android) and debug APKs are published in Releases. However, **there is no documented real-device proof in this repository**: no recorded evidence of installation and Device Admin activation on a physical phone, no real voice enrollment, no offline voice lock, and no live FCM delivery ending in `LOCK_ACKED`. The real-device test plan has not been executed. Treat SedaLock as an experimental, unverified-on-hardware project, not a proven security product. The published APKs are **unsigned debug builds**, and first use downloads **~1 GB of ML models** (see [Limitations](#current-status-and-limitations)).

## Why

A phone left unlocked — on a desk, in a car, in someone else's hand — usually stays unlocked until its screen timeout. SedaLock exists for the two moments when reaching for the phone is not an option:

1. **You are near the phone but cannot touch it.** An always-listening on-device guard hears the owner's spoken Persian lock phrase, verifies it is really the owner (not a recording, not another person), and locks the phone. This works fully offline.
2. **You are far from the phone.** From a web portal you prove your identity with three independent voice checks — anti-spoofing, a one-time Persian challenge phrase, and speaker-voiceprint match — and the server sends a signed lock command to the phone. The portal only reports "locked" after the phone itself confirms (`LOCK_ACKED`); until then it honestly shows "waiting for phone confirmation".

Unlike a generic "voice assistant" lock, every gate here is fail-closed: if a model is missing, a signature does not verify, or a score is below threshold, nothing locks and nothing is reported as success.

## Features

### Offline on-device guard (Android)

- Foreground microphone service with a persistent notification; after a reboot it only restarts if it was armed before.
- On-device verification chain, in order:
  1. RMS energy gate,
  2. Silero VAD (utterances of 1.2–10 seconds),
  3. AASIST-L anti-spoofing (threshold 0.60; if the model is absent, the attempt is rejected),
  4. Persian phrase match with Whisper (similarity ≥ 0.80),
  5. Speaker match with CAM++ (default threshold 0.65, adjustable 0.50–0.85).
- Two lock methods:
  - **Hard lock (default):** Device Admin force-lock only — no wipe, no password change.
  - **Fast lock:** Accessibility service, only with explicit consent; it does not read screen content.
- 30-second suppression of repeated locks, a full-screen lock overlay, and a local event log with Persian labels.
- ML models are **not bundled in the APK**. On first use they are downloaded (about 1.04 GB in total, mostly the Whisper int8 model) and verified by SHA-256. First use therefore needs internet; without its models the guard stops itself instead of running unverified.

### Remote lock (web portal → phone)

- Portal flow: pick the device, receive a one-time Persian challenge (two words from a 200-word list plus a two-digit number spelled out in words, valid 45 seconds), record 16 kHz WAV in the browser, and watch four gates progress until `LOCK_ACKED` (polled every 3 seconds, 60-second deadline). No fake success state.
- Emergency lock with password + 6-digit PIN, available even during a voice-triggered temporary lockout. The PIN path has its own rate limit: 5 attempts in 15 minutes locks the PIN path for 15 minutes.
- The lock command travels as a data-only FCM message, signed with the server's Ed25519 key, valid 90 seconds, with a one-time nonce against replay. The phone checks, in order: action, device, signature, freshness, nonce — any failure means no lock. The acknowledgement is signed by the device itself.
- Server trust material is kept in EncryptedSharedPreferences; without valid trust, every FCM command is rejected.

### Voice enrollment

- 5 samples of up to 6 seconds each; samples shorter than 1.2 seconds or too quiet are rejected.
- Default phrase: «گوشی قفل شو» ("phone, lock yourself").
- A 192-dimension voiceprint centroid is computed and synced with the server; pairwise sample consistency must be at least 0.55 and the vector norm must be within 0.99–1.01.
- Enrollment from the web portal also exists in the backend and does not write audio to disk.
- The local voiceprint can be deleted from Settings. **There is currently no endpoint to delete the server-side voiceprint or the account** (see Limitations).

### Account, devices, and API (`/api/v1`)

- Registration/login with Argon2 password hashing, 15-minute access tokens, and rotating 7-day refresh tokens hashed in Redis, with token-family revocation on reuse; login rate limiting.
- Device registration/update, voiceprint sync, challenge/verify/lock endpoints, emergency PIN, lock acknowledgement, and history with similarity and authenticity scores.
- Voice-lock rate limit: 3 failed attempts within 120 seconds trigger a 300-second temporary lockout.
- 4 tables with 192-dimension vectors and an HNSW index in PostgreSQL/pgvector (tests run on SQLite); one Alembic revision.
- Optional Fernet encryption of stored voiceprints; events retained 90 days, transcripts deleted after 30 days.
- A forgot-password page exists in the frontend; a matching backend endpoint was **not verified** — do not rely on it.

### User interface (Persian, RTL)

- Four tabs: Guard, Remote Lock, Voiceprint, Settings.
- A 4-step setup wizard covering permissions, Device Admin activation with exact disclosure text, and battery-optimization guidance for Samsung, Xiaomi, and Pixel devices.
- Guard dashboard with a glass lens and live Aurora effect (performance-tuned in the December 5, 2026 commits), plus lock/connection status cards.
- Security settings: sensitivity 50–85, lock method, dark/light theme, graphics-performance mode, voiceprint deletion with confirmation.
- A safe dry-run test and a real lock test with a cancellable countdown; merged server + local history.
- A native TypeScript bridge with 14 methods and a real web fallback (real recording; never a fake vector or a fake lock).

## Architecture

Three separate layers with explicit contracts:

```text
┌─────────────────────────────┐        ┌──────────────────────────────┐
│ Web portal / Android shell  │  HTTPS │ Backend (FastAPI)            │
│ React 19 + TypeScript       │ ─────► │ three-factor voice verify    │
│ Capacitor 8 (ir.sedalock.app)│        │ Ed25519 command signing      │
└─────────────────────────────┘        │ PostgreSQL/pgvector + Redis  │
                                       └──────────────┬───────────────┘
                                                      │ FCM data message
                                                      │ (Ed25519-signed,
                                                      │  90 s, one-time nonce)
                                       ┌──────────────▼───────────────┐
                                       │ Native Android (Kotlin)      │
                                       │ offline guard + on-device ML │
                                       │ FCM verification, real lock  │
                                       │ 14-method Capacitor plugin   │
                                       └──────────────────────────────┘
```

- **Backend** owns identity, three-factor voice verification, and command signing.
- **Client** (React/Capacitor) is both the web portal and the Android app shell.
- **Native layer** owns the offline guard, on-device ML, FCM command verification, and the actual lock, exposed to the client through a 14-method plugin.
- The canonical signature string is byte-for-byte identical on both sides and covered by tests.
- Separate security and audit documents live under `docs/` in the repository.

## Tech stack

| Layer | Stack |
|---|---|
| Backend | Python 3.12, FastAPI/Uvicorn, async SQLAlchemy, Alembic, PostgreSQL 16 + pgvector, Redis 7, Argon2, PyJWT, firebase-admin, cryptography |
| ML models | CAM++ (28 MB), Silero VAD v5, AASIST-L, faster-whisper large-v3-turbo (1.6 GB server-side) with ONNX Runtime and sherpa-onnx* |
| Frontend | React 19.3, TypeScript 5.9, Vite 8, Tailwind CSS 4, Glisse 1.0.2, Zustand 5, Vazirmatn font |
| Android shell | Capacitor 8.6.3, app id `ir.sedalock.app`, minSdk 24 |
| Native Android | Kotlin 2.4.21, ~4,956 lines across 22 main files, sherpa-onnx v2.0.1, onnxruntime-android 1.32, Firebase BoM 35.2 (messaging only), security-crypto, BouncyCastle; 6 components and 6 permissions in the manifest |
| Infrastructure | docker-compose, Dockerfile, model-download script; Firebase project `unique-provider-456812-d5` on the Spark plan (as stated in the repository) |

\* The exact model list comes from the project's Phase 1 report; the backend `pyproject.toml` was not directly re-verified for this README.

## Installation and running

### Option A — Install a ready APK

Download the APK matching your phone's CPU from the `debug-apk-16` release (arm64-v8a is about 53 MB; other ABIs are 40–62 MB).

- These are **debug builds, not signed release builds**; there is no AAB/release artifact. Android will warn about installing from an unknown source, and Play Protect may complain — that is expected for an unsigned debug APK, and it is also why you should only install it if you trust this repository.
- On first use the app downloads about **1.04 GB of models** (SHA-256 verified), so first setup needs internet and storage space.
- Remote lock additionally requires a reachable backend and FCM configuration (below); an APK alone does not give you a working remote lock.

### Option B — Run the backend locally

Prerequisites: Python 3.12; PostgreSQL 16 with pgvector and Redis 7 for a production-like setup.

1. Copy the environment template and fill in real values. **All variables use the `SEDALOCK_` prefix**; the authoritative list is `infra/.env.example`. (Unprefixed names mentioned in older docs have no effect.)
2. Download the ML models with `fetch_models.sh`.
3. Run the Alembic migration.
4. Start the API with Uvicorn on port 8000.

Or use Docker: from `infra/`, provide a real `.env` and run `docker compose up`.

> Note: according to the repository README the backend also starts with no variables set (SQLite and a default JWT secret). That is a development convenience only — never expose such an instance. The exact behavior of `config.py` was not directly verified for this README.

### Option C — Run the frontend

Prerequisites: Node 24.

```bash
cd apps/client
npm install
npm run dev     # development server
npm run build   # production build
```

Point the client at your backend with the `VITE_API_BASE_URL` environment variable.

### Option D — Build the APK yourself

- Via GitHub Actions: run the manual **build-apk** workflow (see Testing and CI).
- Locally: JDK and Android SDK platform 36 are required.
- For FCM (remote lock) the `GOOGLE_SERVICES_JSON` secret must be provided; without it, remote lock does not work. `google-services.json` and the service-account key are gitignored and supplied through CI secrets.

## Usage

1. **Install and set up.** Install the APK, open the 4-step wizard, grant the microphone permission, activate Device Admin (force-lock only), and follow the battery-optimization guidance for your phone brand so the guard is not killed in the background.
2. **Enroll your voice.** Record 5 samples of the phrase «گوشی قفل شو» (up to 6 seconds each). Samples that are too short or too quiet are rejected; keep your voice and environment consistent so pairwise consistency passes.
3. **First-use model download.** Let the ~1 GB model download finish (internet required, SHA-256 verified). The guard will not arm without its models.
4. **Test safely first.** Use the dry-run test, then the real lock test with its cancellable countdown, before relying on the guard.
5. **Arm the offline guard.** From the Guard tab, arm the guard and set sensitivity (50–85) and lock method (Device Admin by default; Accessibility only if you accept its consent prompt). Then say the phrase near the phone: VAD, anti-spoofing, phrase match, and speaker match must all pass before it locks.
6. **Lock remotely.** Sign in to the web portal, select the device, read the one-time Persian challenge phrase aloud into the browser microphone, and wait. The portal shows the four verification gates and only reports success on `LOCK_ACKED` from the phone. If voice verification is unavailable, use the emergency password + 6-digit PIN path.
7. **Review history.** The merged history shows server and local events with similarity/authenticity scores. To remove your voiceprint from the phone, delete it in Settings (server-side deletion is not yet available — see Limitations).

## Testing and CI

Real numbers from the repository's own records (not re-run for this README):

| Layer | Tests | Recorded result |
|---|---|---|
| Backend (pytest) | 13 files, 89 collected | 87 passed, 2 skipped, 0 failed (repository record R1, 2026-12-04) |
| Frontend (Vitest) | 8 files, 26 tests | 26/26 passed, typecheck clean (current count unverified; the last commit removed one stale test) |
| Android (Kotlin) | 8 files, 90 tests + 1 sample | **Never executed**, per the repository's own record; CI does not run them either. Successful APK builds prove the native code compiles, nothing more. |

**There is no test CI.** The only workflow is `build-apk.yml`, triggered manually: it builds the web client with a baked-in live-backend address, sets up JDK 21 and Android API 36, runs `assembleDebug` for four ABIs, verifies the four APKs, and publishes a prerelease plus artifacts. The three existing prereleases (`debug-apk-12/14/16`) show it has run successfully at least three times. There is deliberately no CI badge on this README, because a green badge would imply automated testing that does not exist.

## Current status and limitations

Repository state: public, `main` only, 40 commits, created 2026-12-04, last commit 2026-12-05, no recorded activity since; 3 tags and 3 prereleases, all debug APKs.

Honest limitations:

- **No real-device proof.** Nothing in the repository documents installation, Device Admin activation, real enrollment, an offline lock, or a live FCM `LOCK_ACKED` on a physical phone. The real-device test plan has not been executed.
- **Unsigned debug APKs only.** No signed release build, no AAB, no store listing.
- **~1 GB model download on first use** (about 1.04 GB on-device), so first setup needs internet; the "offline" guard is offline only after that download.
- **No account deletion and no server-side voiceprint deletion** endpoints; only the local voiceprint can be deleted.
- **No battery or performance measurements** exist for the always-listening guard.
- **16 KB page-size compatibility is `NOT_VERIFIED`.**
- The Persian challenge has a known homophone issue («شصت» / «شست»); resolving it is an open owner decision.
- The full-screen overlay can be dismissed with "open app" — the real security boundary is the system lock itself, not the overlay.
- The Accessibility lock path reports success when the lock action is dispatched, not when the screen is confirmed locked.
- Some fixed English labels from the Glisse UI library cannot be changed in the Persian interface.
- The Firebase project id is public in the repository README, and the live backend address is baked into the public workflow and the APKs. (`google-services.json` and the service-account key are gitignored and come from CI secrets; their complete absence from the Android tree was not conclusively verified.)
- Phase reports, an agent skill file, and a binary zip are present in the public repository.
- This README supersedes older repository docs where they conflict (for example, claims that the native code was never compiled or that no APK exists are outdated — three debug-APK prereleases are published; the old Phase 1 test table is likewise outdated).

## Roadmap

Only items the current state of the repository actually supports — no dates, no promises:

- Execute the real-device test plan and record evidence: install, Device Admin activation, real enrollment, offline lock, and a live FCM round-trip ending in `LOCK_ACKED`.
- Produce a signed release build instead of debug APKs.
- Add account deletion and server-side voiceprint deletion endpoints.
- Verify 16 KB page-size compatibility.
- Decide and implement a fix for the «شصت»/«شست» challenge homophone.
- Measure battery and performance impact of the always-listening guard.
- Add automated test CI (backend, frontend, and the currently unexecuted Android tests).

## Contributing

There is no `CONTRIBUTING` guide yet. If you want to help, the most valuable contribution right now is real-device testing: install a debug APK on a physical phone, run through setup, enrollment, offline lock, and remote lock, and report exactly what happened (device model, Android version, steps, result) in an issue. Please do not report a lock as working unless the phone actually locked.

## License

No license has been declared for this project and there is no `LICENSE` file. By default, **all rights are reserved** by the author; no permission to use, copy, modify, or redistribute this code is granted until a license is added.
