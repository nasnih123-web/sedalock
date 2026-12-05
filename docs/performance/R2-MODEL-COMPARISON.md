# SedaLock R2 — Model Comparison: Whisper Small int8 vs Vosk Persian (grammar-constrained) vs KWS (Porcupine Farsi)

- Worker: E (ML / Whisper + Persian engine comparison)
- Date: 2026-12-05
- Scope: on-device ASR for the fixed lock-phrase check ONLY. Speaker identity is CAM++ only and is NOT part of this comparison; CAM++ must not be sacrificed for speed.
- Status: RESEARCH ONLY. **NO model change is being made in R2.** A change happens only with this comparison report + the user's decision.
- Every on-device number is **NOT_VERIFIED** until measured on the POCO X5. No measurement in this report was taken on the POCO X5; no number here is a SedaLock measurement.

## 0. What the on-device ASR actually does (grounding in the current code)

Read from the repo (branch `main`, files NOT changed):

- `apps/client/android/app/src/main/java/ir/sedalock/app/ml/ModelManager.kt`
  - Whisper Small int8 from `csukuangfj/sherpa-onnx-whisper-small`, pinned to commit
    `8f3c18b358db4d1f2fc1eae49d75cd20989e4309`:
    - `small-encoder.int8.onnx` — 112,442,483 B, SHA-256 `4cbe7b22…f33a9`
    - `small-decoder.int8.onnx` — 262,226,114 B, SHA-256 `acad50b5…69a8ee`
    - `small-tokens.txt` — 816,730 B, SHA-256 `b34b360d…fa126`
    - Whisper total 375,485,327 B ≈ **375 MB**; full model set 406,845,706 B ≈ **407 MB**.
  - Fail-closed flow: `ensureModelsLoaded()` downloads to `.tmp`, SHA-256-verifies, then
    renames; `isReady()` checks exact file sizes. Any mismatch → `false`, never a
    silent load. Any replacement model must plug into this same URL + size + SHA-256
    spec table (`ALL_SPECS`).
- `apps/client/android/app/src/main/java/ir/sedalock/app/ml/PersianAsr.kt`
  - sherpa-onnx `OfflineRecognizer` (`OfflineWhisperModelConfig`, language `fa`,
    task `transcribe`), `numThreads = 1`, provider `cpu`. Implements `AsrEngine`
    (`transcribe(FloatArray): String`).
  - The transcript is scored by `phraseCheck()` (mirror of backend
    `persian_asr.phrase_check`): F1 word similarity ≥ 0.80 AND word presence ≥ 0.80
    AND token-order (LCS) ≥ 0.50 — all three must pass
    (`VerifyPipeline.PHRASE_MIN_SIMILARITY / PHRASE_MIN_PRESENCE / PHRASE_MIN_ORDER`,
    `VerifyPipeline.kt:370–381`). ASR proves the phrase was SPOKEN, never WHO spoke it.
- `apps/client/android/app/src/main/java/ir/sedalock/app/lock/GuardService.kt:624`
  - The expected phrase is **`config.customPhraseFa` — a per-user custom phrase**
    (e.g. «گوشی قفل شو»), NOT one fixed phrase shared by all users. This matters
    decisively for option (c): any KWS option must cope with an arbitrary
    user-chosen Persian phrase, not a single baked-in keyword.
- `apps/client/android/app/build.gradle:112–113` — sherpa-onnx v2.0.1 via JitPack
  (`com.github.k2-fsa:sherpa-onnx:v2.0.1`); ONNX Runtime comes with it.
- Backend (for contrast only, NOT equivalent): faster-whisper `large-v3-turbo`
  (server, no size constraint). Do NOT assume the on-device Small and the backend
  large-v3-turbo are equivalent in accuracy or output — they are not.

## 1. The three options

| # | Option | Precise identity |
|---|--------|------------------|
| (a) | **Whisper Small int8** (current) | Stock OpenAI Whisper Small (244M params), sherpa-onnx int8 export, `csukuangfj/sherpa-onnx-whisper-small` |
| (b) | **Vosk Persian, grammar-constrained** | `vosk-model-small-fa-0.42` (53 MB) with a JSON grammar limited to the lock phrase(s) + `[unk]`, via `com.alphacephei:vosk-android` |
| (c) | **KWS: Picovoice Porcupine, Farsi custom keyword** | Porcupine wake-word engine + a per-phrase custom `.ppn` keyword file trained in Picovoice Console. (sherpa-onnx KWS Zipformer was evaluated as the alternative KWS and is REJECTED — see §4.3.) |

## 2. Comparison table (six metrics)

"NOT_PUBLISHED" = no published number exists for this metric/option.
"NOT_VERIFIED" = a published number exists but was NOT measured on the POCO X5 / in SedaLock, so it must not be treated as a SedaLock result.
All WER figures are open-vocabulary transcription on read speech (FLEURS / Common Voice), NOT fixed-phrase pass rates — see §3.

| Metric | (a) Whisper Small int8 (current) | (b) Vosk small-fa-0.42, grammar-constrained | (c) Porcupine Farsi custom keyword |
|---|---|---|---|
| **Download size** | **375 MB** (encoder 112 MB + decoder 262 MB + tokens 0.8 MB) — [HF file listing](https://huggingface.co/csukuangfj/sherpa-onnx-whisper-small/tree/main), matches `ModelManager.kt` byte counts exactly | **53 MB** zip (`vosk-model-small-fa-0.42.zip`, 53.4 MB in HF mirrors) — [Vosk models page](https://alphacephei.com/vosk/models.html). Plus Vosk Android AAR + JNA (sizes NOT_VERIFIED) | **< 25 KB per keyword file** (`.ppn`, vendor claim via secondary summary) + Porcupine runtime **< 1 MB** (vendor) — [Porcupine benchmark page](https://picovoice.ai/improve-wake-word-accuracy/). SDK AAR size NOT_VERIFIED |
| **Inference time / latency** | **12,329 ms for a 30 s clip, RTF 0.41**, sherpa-onnx on Samsung Galaxy S10 (Exynos 9820, Android 12) — [VoicePing benchmark](https://voiceping.net/en/blog/research-offline-speech-transcription-benchmark/). NOT the POCO X5, NOT SedaLock's `numThreads=1` config. POCO X5: **NOT_VERIFIED**. Rough scaling only (NOT a measurement): RTF 0.41 × a 3 s phrase ≈ 1.2 s, before fixed encoder/decoder overhead, which is worse for short clips | **NOT_PUBLISHED** as ms on Android for fa-0.42. Vendor: streaming API, "zero-latency response" (marketing, not a number) — [Vosk PyPI](https://pypi.org/project/vosk/0.3.32/); "runs on smartphones / Raspberry Pi" — [Vosk models page](https://alphacephei.com/vosk/models.html). Weak secondary datapoint: Vosk small-ko RTF 0.25 on Galaxy A35 (different language/model, Termux) — [termux-stt](https://pypi.org/project/termux-stt/1.2.2/). POCO X5: **NOT_VERIFIED** | **NOT_PUBLISHED** for Android/Farsi end-to-end trigger latency. Streaming/chunk-based by design; vendor publishes no ms figure. (For reference only: sherpa-KWS chunk latency 160 ms / 320 ms is for zh/en models, NOT applicable — §4.3.) POCO X5: **NOT_VERIFIED** |
| **Persian command accuracy** | **FLEURS WER 55.8%** (Tiny 101.8%, Base 86.1%) — Whisper paper Table 13 (Radford et al., arXiv:2212.04356), via [MurmurScribe Persian page](https://murmurscribe.com/languages/persian/) / [benchmark table](https://murmurscribe.com/data/whisper-benchmarks/). Int8-quantization effect on WER: **NOT_PUBLISHED** for this export. Fixed-phrase pass rate with the 0.80/0.80/0.50 gate: **NOT_PUBLISHED** | Open-vocab **WER 23.4% (Common Voice 17) / 14.0% (FLEURS)** — [Vosk models page](https://alphacephei.com/vosk/models.html). Grammar-constrained accuracy on a closed phrase set: **NOT_PUBLISHED** (expected better than open-vocab — the constraint makes out-of-grammar hallucination impossible — but unquantified; must be measured as phrase-pass rate, not WER) | **NOT_PUBLISHED** for Farsi. Vendor benchmark (English built-ins, vendor's own benchmark, NOT independent): **97.3% acceptance** — [Picovoice](https://picovoice.ai/improve-wake-word-accuracy/). NOT Farsi, NOT the user's custom phrase, NOT POCO X5 |
| **FAR / FRR (fixed-phrase verification)** | **NOT_PUBLISHED.** No published fixed-phrase FAR/FRR exists for Whisper + a text-similarity gate. (The gate tolerates ~1 wrong word in a 3-word phrase — F1 0.80 at 2/3 words correct with no extras — but no measured pass/fail rate exists.) Must be measured on-device (§6) | **NOT_PUBLISHED.** Same situation as (a); grammar constraint should cut false accepts from out-of-grammar speech, but no number exists. Must be measured on-device (§6) | Vendor claim (English, vendor benchmark): **< 1 false alarm per 10 h** at 10 dB SNR, **FRR 2.7%** (97.3% acceptance) — [Picovoice](https://picovoice.ai/improve-wake-word-accuracy/), [On-device voice agents](https://picovoice.ai/guide/voice-agents/on-device-voice-agents/). Farsi FAR/FRR: **NOT_PUBLISHED**. POCO X5: **NOT_VERIFIED** |
| **RAM usage** | **NOT_PUBLISHED** for this int8 sherpa build on Android. (Do NOT use desktop GPU VRAM figures — e.g. OpenAI README ~2 GB — as mobile RAM.) POCO X5: **NOT_VERIFIED** | **~300 MB** runtime for small models (vendor) — [Vosk models page](https://alphacephei.com/vosk/models.html). Secondary: ~100 MB peak for Vosk small-ko on Galaxy A35 — [termux-stt](https://pypi.org/project/termux-stt/1.2.2/) (different model/language). Working range 100–300 MB; POCO X5: **NOT_VERIFIED** | **< 1 MB** runtime (vendor) — [Picovoice](https://picovoice.ai/guide/voice-agents/on-device-voice-agents/). POCO X5: **NOT_VERIFIED** |
| **CPU usage** | **NOT_PUBLISHED** as %. Derived only: RTF 0.41 on Galaxy S10 implies decode occupies ~1 core for ~41% of the audio duration during decoding (SedaLock runs `numThreads=1`). This is arithmetic on a foreign device, NOT a measurement | **NOT_PUBLISHED** as %. Vendor: runs on Raspberry Pi / smartphones — [Vosk models page](https://alphacephei.com/vosk/models.html). POCO X5: **NOT_VERIFIED** | Vendor: **0.6% CPU on Raspberry Pi 5** (newer benchmark page) / **< 4% of one Pi 3 core** (older vendor figure) — the two vendor figures differ (different Pi generations/benchmark versions); neither is Android — [Picovoice](https://picovoice.ai/improve-wake-word-accuracy/), [signal trace summary](https://www.signaltrace.wiki/voice-activated-help/OpenSourceProjects/Picovoice-Porcupine). POCO X5: **NOT_VERIFIED** |

## 3. Reading the accuracy numbers correctly (do not mis-rank on WER alone)

1. **WER ≠ phrase-pass rate.** All WER figures above are open-vocabulary transcription
   of read speech. SedaLock does not need a transcript of arbitrary speech; it needs a
   yes/no on ONE known phrase through a gate that tolerates ~1 wrong word in 3
   (F1 ≥ 0.80). A model with 55.8% WER can still pass short fixed phrases sometimes,
   and a model with 14% WER can still fail a phrase if the missed word is load-bearing.
   The only number that decides is the **measured phrase-pass rate on the owner's
   voice** (§6). No such number is published for ANY option.
2. **Vosk's published Persian WER is far better than Whisper Small's** (FLEURS 14.0%
   vs 55.8%; CV17 23.4% vs no published Small CV figure). On open-vocab Persian alone,
   (b) beats (a) by a wide margin. But (b)'s *grammar-constrained* gain over its own
   open-vocab figure is unquantified — the grammar helps, nobody published by how much
   for Persian.
3. **Do not pick `vosk-model-small-fa-0.5`.** It is newer/bigger (60 MB) but WORSE on
   both published sets (31.2% CV17 / 26.2% FLEURS vs 23.4% / 14.0% for 0.42).
   The big `vosk-model-fa-0.42` (1.6 GB, 16.7% CV17 / 11.1% FLEURS) is a server model,
   not a phone model.
4. **Backend is not a reference for on-device accuracy.** Stock `large-v3-turbo`
   FLEURS is 18.7% on the same 300-clip subset used by the comparison table at
   [givia/whisper-large-v3-turbo-persian](https://huggingface.co/givia/whisper-large-v3-turbo-persian/blob/main/README.md)
   — but an independent run (150 FLEURS clips, different normalization) measured
   turbo Persian at **30.9%** — [WhisperNotes](https://whispernotes.app/blog/qwen3-asr-vs-whisper).
   **Sources disagree (18.7% vs ~30.9%)** because the subsets and normalizers differ;
   neither figure transfers to on-device Small. Fine-tuned Persian turbo models reach
   6.4% FLEURS (givia, same table) — relevant only to the backend, not to this R2 decision.
   A fine-tuned Persian *Small* also exists (`AmirMohseni/whisper-small-persian`,
   25.8% WER on FLEURS-fa) — noted for completeness; no sherpa-onnx int8 export of it
   is known, and evaluating it is out of this R2 task.

## 4. Per-option detail

### 4.1 (a) Whisper Small int8 — current, zero change

- **What it is:** stock OpenAI Small, 244M params, int8 encoder/decoder split for
  sherpa-onnx. 375 MB download (407 MB with CAM++/VAD/AASIST).
- **Strengths:** already integrated, tested path; free-form ASR handles ANY user
  custom phrase with no per-phrase work; multilingual fallback; same sherpa-onnx /
  ONNX Runtime stack as CAM++ and VAD (one runtime).
- **Weaknesses:** worst published Persian WER of the three (55.8% FLEURS); slowest
  published Android inference (RTF 0.41 on Galaxy S10 — ~6× slower than Whisper Tiny
  on the same device in the same benchmark); largest download by ~7× vs Vosk,
  ~15,000× vs a `.ppn` file; RAM unmeasured.
- **Integration effort to keep:** none. **To revert to large-v3-turbo int8** (the
  pre-R2 model, ~1,039 MB Whisper / ~1.07 GB total): change ONLY the `WHISPER_*`
  constants in `ModelManager.kt` (repo, commit, 3× SHA-256, 3× sizes, dir name) —
  the file's own header documents this as a one-place edit.

### 4.2 (b) Vosk Persian, grammar-constrained — the credible challenger

- **What it is:** Kaldi-based offline recognizer. `vosk-model-small-fa-0.42`
  (53 MB zip), Apache-2.0. Grammar = JSON array of strings passed to the
  recognizer, e.g. `["گوشی قفل شو", "[unk]"]` — the decoder can then only output
  the listed phrases or unknown. Grammar support is a documented Vosk feature
  (`KaldiRecognizer(model, 16000, grammar)` / `vosk_recognizer_set_grm`); the
  official models page states "Most small model allow dynamic vocabulary
  reconfiguration. Big models are static" — [Vosk models page](https://alphacephei.com/vosk/models.html).
  (Whether `small-fa-0.42` specifically ships the lookahead graphs grammar needs
  is NOT independently verified here — it must be confirmed by loading it on-device;
  small models are the class the vendor says supports it.)
- **Why it could win:** ~7× smaller download (53 MB vs 375 MB); published Persian
  WER far better than Whisper Small (14.0% vs 55.8% FLEURS); streaming decode with
  partial results (could answer before end-of-speech); ~300 MB vendor RAM figure;
  grammar constraint directly attacks the exact failure mode that matters
  (out-of-grammar hallucinations accepted as the phrase).
- **Risks / costs:**
  - **A second native runtime.** Vosk is Kaldi C++ via JNA, NOT ONNX Runtime.
    New Gradle dependency `com.alphacephei:vosk-android:0.3.75@aar` (+
    `net.java.dev.jna:jna:5.18.1@aar`) from Maven Central —
    [install docs](https://github.com/alphacep/vosk-space/blob/HEAD/install.md),
    [Maven Central](https://central.sonatype.com/artifact/com.alphacephei/vosk-android).
    The `@aar` notation matters (plain coordinate resolves to a jar without natives).
    This adds native `.so` weight to every split APK and a second native crash surface
    next to sherpa-onnx/ORT. Note the app already excludes `sherpa-onnx/native/**`
    from APKs (`build.gradle:72`) — Vosk natives need the opposite treatment (kept,
    per-ABI split).
  - **New model-download shape.** `ModelManager` currently downloads single files
    with per-file SHA-256. A Vosk model is a **zip** that must be downloaded,
    hash-verified as a zip, and unzipped into a model directory under
    `<filesDir>/models/`. Alpha Cephei publishes **no SHA-256 on the models page** —
    the zip hash would have to be computed from a downloaded copy first (exactly as
    was done for Whisper Small on 2026-12-05) and pinned. New `ModelSpec` kind
    (zip + unpack) or a separate downloader; `isReady()` (size check) needs a
    directory-contents check instead.
  - **New Kotlin wrapper.** A `VoskAsr` class implementing the existing `AsrEngine`
    interface (`transcribe(FloatArray): String`), parsing Vosk's JSON result
    (`{"text": "…"}`), reusing the SAME `phraseCheck()` gate in `VerifyPipeline`
    (no gate change — the comparison stays apples-to-apples). Grammar built from
    `customPhraseFa` at pipeline creation; if the phrase contains a word outside the
    model lexicon, grammar construction can fail — needs a fail-closed fallback to
    open-vocab Vosk (or back to Whisper) for that phrase. Lexicon coverage of
    arbitrary user phrases is UNVERIFIED.
  - **Streaming vs offline mismatch.** Vosk is streaming-first; SedaLock feeds a
    fixed recorded segment. Feeding a whole segment and taking the final result is
    supported (file mode in the Vosk Android demo), but partial-result handling and
    end-of-speech behaviour differ from sherpa `OfflineRecognizer` and need a small
    adapter, not a pipeline rewrite.
  - CAM++, Silero VAD, AASIST-L are untouched by this change.

### 4.3 (c) KWS — Porcupine (Farsi) chosen; sherpa-onnx KWS REJECTED

**Chosen KWS: Picovoice Porcupine, Farsi custom keyword.**

- **What it is:** a dedicated wake-word engine (not a transcriber). It returns a
  detection event for a trained keyword, not text — so the `phraseCheck()` text gate
  is replaced by a detection callback + a sensitivity threshold (0–1) for that keyword.
  Custom keywords are trained in Picovoice Console (cloud) and exported as a `.ppn`
  file (+ a `.pv` parameter file); the Android SDK loads them with
  `PorcupineManager.fromKeywordPaths(accessKey, keywordPaths, …)`.
- **Why it could win:** by far the smallest and lightest option (keyword file < 25 KB,
  runtime < 1 MB, vendor CPU 0.6% on Pi 5); streaming always-on design; vendor
  benchmark 97.3% acceptance at < 1 false alarm / 10 h (English, vendor's own);
  a 3-word lock phrase is within Porcupine's custom-keyword scope.
- **Blockers — any one of these can kill it, and all are UNVERIFIED:**
  1. **Farsi custom-keyword training is UNVERIFIED — sources disagree.** The
     Porcupine README language list includes Farsi (17 languages: Arabic, Dutch,
     English, Farsi, French, German, Hindi, Italian, Japanese, Korean, Mandarin,
     Polish, Portuguese, Russian, Spanish, Swedish, Vietnamese) — via
     [ecosyste.ms/Porcupine](https://awesome.ecosyste.ms/projects/github.com%2FPicovoice%2FPorcupine)
     — and a `Porcupine_FA` Arduino package (v3.0.1, ~518 KiB zip) exists —
     [PlatformIO](https://registry.platformio.org/libraries/picovoice/Porcupine_FA).
     BUT the current Porcupine PyPI demo language list is only 9 languages
     (EN, ZH, FR, DE, IT, JA, KO, PT, ES — no Farsi) and the Picovoice platform
     README lists 8 (EN, DE, FR, ES, IT, JA, KO, PT — no Farsi). Whether Picovoice
     Console will train a **custom Farsi keyword for Android today** needs a live
     Console check (browser task for the parent agent) — this report cannot settle it.
  2. **AccessKey required at runtime.** Porcupine init takes a Picovoice AccessKey
     (free from Console, but a secret that must be shipped in / fetched by the app
     and kept secret — it is extractable from an APK). Free-tier limits, production
     terms, and whether the key survives offline use are UNVERIFIED.
  3. **Closed-source binaries + Console dependency.** Custom `.ppn` training is a
     cloud step ("within a few hours" per Arduino docs) — a user who changes
     `customPhraseFa` cannot get a new keyword on-device; the app (or backend)
     must drive Console training per phrase change, or the phrase becomes
     unchangeable after enrollment. A phrase Console refuses (too short, unusual
     phonemes) needs a Whisper/Vosk fallback anyway.
  4. **No Farsi accuracy exists.** The 97.3% / <1-per-10h figures are English
     built-ins on the vendor's benchmark; Farsi FAR/FRR is NOT_PUBLISHED.
- **Integration effort if it clears the blockers:** new SDK dependency (Maven
  coordinate NOT verified in this task — do NOT guess it); new `KwsEngine` wrapper
  (detection callback, NOT `AsrEngine` — no transcript, so `phraseCheck()` is
  bypassed for this path and the sensitivity threshold becomes the gate);
  `ModelManager` extended with tiny `.ppn` (+ `.pv`) file specs + SHA-256;
  per-phrase `.ppn` provisioning flow (Console training → download → verify);
  fallback to Whisper/Vosk when no `.ppn` exists for the current phrase.
  CAM++/VAD/AASIST untouched. Effort is SMALL in code, LARGE in external
  dependencies (Console account, AccessKey custody, per-phrase training pipeline).

**Rejected KWS: sherpa-onnx open-vocabulary KWS (Zipformer transducer).**

- The engine is the best *fit* on paper: same sherpa-onnx/ORT stack already in the
  app, streaming, open-vocabulary keywords without retraining
  (`text2token` → `keywords.txt` with per-keyword boosting score + trigger
  threshold), tiny int8 models. The newest model,
  `sherpa-onnx-kws-zipformer-zh-en-3M-2025-12-20`, is ~5.2 MB int8
  (encoder int8 4.4 MB + joiner int8 85 KB + decoder fp32 743 KB) with chunk
  latency 160 ms (chunk-8) / 320 ms (chunk-16) — [pretrained models page](https://k2-fsa.github.io/sherpa/onnx/kws/pretrained_models/index.html#id5).
- **Rejected because no Persian acoustic model exists.** The only pretrained KWS
  models are Chinese (`wenetspeech-3.3M`), English (`gigaspeech-3.3M`), and
  Chinese+English (`zh-en-3M`) — [KWS docs](https://k2-fsa.github.io/sherpa/onnx/kws/index.html),
  [KWS APK list](https://k2-fsa.github.io/sherpa/onnx/kws/apk.html) ("It supports
  only Chinese" / "It supports only English"). A Zipformer KWS model cannot decode
  Persian words it was never trained on, and open-vocabulary keywording does not
  conjure a new language. Training a Persian transducer is a thousands-of-hours
  data + training project — out of R2 scope. No published FAR/FRR exists for
  sherpa-KWS either (only the tuning knobs are documented). Revisit only if a
  Persian KWS Zipformer is published.

## 5. Recommendation

**A/B test (b) Vosk grammar-constrained against (a) Whisper Small on-device next.
Do NOT A/B (c) yet. Do NOT change any model in R2.**

- **Why (b) first:** it is the only challenger that (i) has a published Persian model
  that demonstrably beats Whisper Small on Persian (FLEURS 14.0% vs 55.8%),
  (ii) handles ANY user custom phrase with no per-phrase training, (iii) needs no
  cloud account, key, or closed binary, and (iv) plugs into the existing
  `AsrEngine` + `phraseCheck()` gate, so the A/B is a clean paired comparison on
  identical audio and identical scoring.
- **Why not (c) yet:** Porcupine's numbers are the best on paper, but its Farsi
  custom-keyword path is UNVERIFIED (language-list contradiction) and it carries an
  AccessKey + Console-training dependency per phrase change. The next step for (c)
  is a 30-minute verification, not a build: check in Picovoice Console (browser
  task) whether a custom Farsi keyword for Android can be trained, what the free
  tier allows, and what happens to the AccessKey offline. If that check FAILS,
  (c) is dead for SedaLock. If it PASSES, Porcupine becomes the second A/B
  candidate (its size/latency advantage is large enough to justify the integration).
- **Why not stay on (a) by default:** Whisper Small is the weakest published
  Persian performer and the slowest/heaviest option; keeping it without testing (b)
  would be choosing the worst measured accuracy on the basis of inertia. But (a)
  stays the control and the fallback — the A/B must beat it on the measured
  phrase-pass rate, not on WER alone.
- **(b) wins only if** it beats (a) on measured phrase-pass rate (lower FRR) at
  non-worse FAR, with latency/RAM no worse, on the SAME audio (§6). If the A/B is
  a tie or (b) loses, stay on (a) and re-examine (c) or a return to turbo.

## 6. What must be measured on the POCO X5 to decide (A/B protocol)

Record ONCE, score with BOTH engines (paired comparison — same WAVs, same gate).
All of this is on-device work; none of it exists yet.

**Phrase list (minimum):**
- True phrase: the owner's actual `customPhraseFa` (e.g. «گوشی قفل شو») — 50 trials.
- Confusable near-misses (FAR probes): same words reordered («قفل شو گوشی»),
  one word changed («گوشی باز شو», «گوشی قفل شد»), a shorter prefix («گوشی قفل»),
  and the phrase embedded in a longer sentence — 10 trials each (40 total).
- Background-speech FAR probes: 10 min of TV/radio Persian speech playing while
  the guard listens (count false accepts per hour).
- Conditions for the 50 true trials (vary, log each): quiet room × 20; street /
  café noise × 15; 0.5 m / 1 m / 2 m mic distance; normal / fast / slow speaking.
  Same speaker (owner) for all true trials; speaker identity is NOT being tested
  here (CAM++ owns that — run it unchanged alongside, log its score, do not tune it).

**Trials:** ≥ 50 true + ≥ 50 false per engine (100 + 100 preferred). With n = 50,
  a 0/50 result still leaves a 95% upper bound of ~6% (rule of three) — report
  Wilson/confidence intervals, not point estimates alone.

**Per-trial log (both engines, same WAV):** transcript (Whisper/Vosk), `phraseCheck`
  scores (similarity / presence / order / pass), end-to-end latency (audio-end →
  result, ms), model-load time (cold, ms), peak RSS (MB) and CPU time during decode,
  APK size delta. For (c), if it ever reaches A/B: detection (yes/no), sensitivity
  used, trigger latency (audio-start → callback, ms).

**Decision rule (pre-registered before running):** adopt (b) only if, on the same
  audio, its phrase-pass rate (1 − FRR) is higher than (a)'s by more than the
  confidence-interval overlap, its FAR (false accepts on near-misses + background
  speech) is not worse, and its p50 latency and peak RSS are no worse. Otherwise
  stay on (a). Any model change then needs the user's explicit decision.

**Explicit non-goals for the A/B:** no CAM++ change, no VAD change, no gate
  threshold change (0.80/0.80/0.50 stays fixed during the comparison — tuning the
  gate and the engine at the same time would confound the result), no backend change.

## 7. Sources

- Whisper paper (Radford et al., 2022), arXiv:2212.04356, Table 13 (FLEURS Persian
  WER: Tiny 101.8 / Base 86.1 / Small 55.8) — via
  https://murmurscribe.com/languages/persian/ and
  https://murmurscribe.com/data/whisper-benchmarks/
- `csukuangfj/sherpa-onnx-whisper-small` file listing (encoder int8 112 MB,
  decoder int8 262 MB, tokens 817 kB) —
  https://huggingface.co/csukuangfj/sherpa-onnx-whisper-small/tree/main
  (byte counts cross-checked against `ModelManager.kt` constants)
- VoicePing offline STT benchmark (Galaxy S10, sherpa-onnx; Whisper Small 12,329 ms /
  30 s, RTF 0.41; Whisper Tiny 2,068 ms; Turbo 17,930 ms, RTF 0.60) —
  https://voiceping.net/en/blog/research-offline-speech-transcription-benchmark/
- Vosk models page (small-fa-0.42: 53 MB, 23.4% CV17 / 14.0% FLEURS; small-fa-0.5:
  60 MB, 31.2% / 26.2%; fa-0.42 big: 1.6 GB, 16.7% / 11.1%; "small model …
  requires about 300Mb of memory in runtime"; "Most small model allow dynamic
  vocabulary reconfiguration") — https://alphacephei.com/vosk/models.html
- Vosk Android install (Maven Central `com.alphacephei:vosk-android:0.3.75@aar` +
  JNA 5.18.1) — https://github.com/alphacep/vosk-space/blob/HEAD/install.md,
  https://central.sonatype.com/artifact/com.alphacephei/vosk-android
- Vosk grammar API (`KaldiRecognizer(model, rate, json_grammar)`,
  `vosk_recognizer_set_grm`, lookahead-graph requirement) — via
  https://deepwiki.com/alphacep/vosk-api/6.3-customization and
  https://github.com/ilyaskhallouki/hyprsay/blob/HEAD/docs/research/stt.md
- Vosk PyPI ("small (50 Mb) … zero-latency response with streaming API") —
  https://pypi.org/project/vosk/0.3.32/
- sherpa-onnx KWS docs (open-vocabulary KWS, boosting score / trigger threshold;
  pretrained models zh/en only) —
  https://k2-fsa.github.io/sherpa/onnx/kws/index.html,
  https://k2-fsa.github.io/sherpa/onnx/kws/apk.html
- sherpa-onnx KWS pretrained models (zh-en-3M int8 file sizes, chunk latency
  160/320 ms) —
  https://k2-fsa.github.io/sherpa/onnx/kws/pretrained_models/index.html
- Picovoice Porcupine benchmark (97.3% acceptance, 1 false alarm / 10 h, 10 dB SNR,
  0.6% CPU on Pi 5) — https://picovoice.ai/improve-wake-word-accuracy/,
  https://picovoice.ai/guide/voice-agents/on-device-voice-agents/
- Porcupine language support (Farsi listed in README; absent from current PyPI demo
  9-language list and Picovoice platform 8-language list) —
  https://awesome.ecosyste.ms/projects/github.com%2FPicovoice%2FPorcupine,
  https://registry.platformio.org/libraries/picovoice/Porcupine_FA,
  https://github.com/Picovoice/picovoice
- Whisper large-v3-turbo Persian comparison (stock 18.7% FLEURS on 300 clips;
  fine-tuned 6.4%) —
  https://huggingface.co/givia/whisper-large-v3-turbo-persian/blob/main/README.md
- Independent turbo Persian run (30.9%, 150 clips — disagrees with 18.7%) —
  https://whispernotes.app/blog/qwen3-asr-vs-whisper
- Termux-stt secondary Android figures (Vosk small-ko ~100 MB, RTF 0.25, Galaxy A35) —
  https://pypi.org/project/termux-stt/1.2.2/ (weak evidence: different language/model)

## 8. Open verifications (for the parent agent / user decision)

1. Picovoice Console check (browser task): can a custom **Farsi** keyword for
   Android be trained today? Free-tier limits? AccessKey offline behaviour?
2. Vosk `small-fa-0.42` grammar support: confirm the shipped model allows dynamic
   grammar (load it on-device; the vendor says most small models do).
3. Vosk zip SHA-256: compute from a downloaded copy before any `ModelManager`
   change (Alpha Cephei publishes no hash).
4. Porcupine Android Maven coordinate + AAR size (do NOT guess — look it up if (c)
   proceeds).
5. All POCO X5 numbers in §6 — nothing in this report substitutes for them.

---
*No code was changed, no model was changed, nothing was committed, pushed, merged,
or released for this report. `ModelManager.kt` and `PersianAsr.kt` were read only.*
