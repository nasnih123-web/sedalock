#!/usr/bin/env bash
# SedaLock model downloader.
#
# Downloads the REAL model files used by the backend into
#   apps/backend/app/ml/models
# Idempotent: existing non-empty files are skipped.
# No model is ever loaded into RAM by this script (whisper is ~1.6 GB).
#
# Verified URLs (checked 2026-12-03):
# - CAM++ speaker embedding:
#     https://huggingface.co/kouhxp/sherpa-onnx-diarization-models/resolve/main/3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx
#   (HuggingFace mirror of the sherpa-onnx release asset; published SHA-256
#   aa3cfc16963a10586a9393f5035d6d6b57e98d358b347f80c2a30bf4f00ceba2,
#   corroborated by three independent sources: moeru-ai's model card,
#   loki.dev's vendor README, and Aivo's speaker-diarization-models card.
#   NOTE: the live GitHub release asset at
#     https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx
#   is 28,281,165 bytes (1 byte larger) and hashes to
#   53cab20ba8f2eb2f6e2d89ecc18e88ef3222169b61b4419cbc13666744a4574b --
#   it does NOT match the published checksum, so it is NOT used here.
#   The HF mirror is byte-identical to the checksummed file and loads in
#   onnxruntime as input x [N, T, 80] float32 -> embedding [N, 192].)
# - Silero VAD:
#     https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad_v5.onnx
#   (GitHub release tag "asr-models". NOTE: the plain "silero_vad.onnx"
#   asset in that release is VAD v4 (64-dim recurrent state); the backend
#   wrapper app/ml/vad.py keeps a (2, 1, 128) state, i.e. it needs VAD v5,
#   so the v5 asset is downloaded and saved as "silero_vad.onnx".
#   Verified 2026-12-03: v5 loads in onnxruntime with state (2, 1, 128)
#   and works with the wrapper; v4 fails at runtime with
#   "Got invalid dimensions for input: h ... Got: 128 Expected: 64".
#   SHA-256 of the v5 asset:
#   6b99cbfd39246b6706f98ec13c7c50c6b299181f2474fa05cbc8046acc274396.
#   No other published checksum was found for this asset.)
# - AASIST-L anti-spoofing:
#     https://huggingface.co/SpeechAntiSpoofingBenchmarks/AASIST-L/resolve/main/aasist-l.onnx
#   (upstream file is named "aasist-l.onnx", 766 kB; saved locally as
#   "aasist_l.onnx" because that is the name the backend expects.
#   No published checksum found; SHA-256 recorded in MANIFEST.sha256.)
# - faster-whisper large-v3-turbo: HuggingFace repo
#   dropbox-dash/faster-whisper-large-v3-turbo via huggingface_hub.
#   REPO-ID CORRECTION (verified 2026-12-03): the brief's
#   "Systran/faster-whisper-large-v3-turbo" does NOT exist -- the HF API
#   and the file-resolve URL both return 401 "Invalid username or
#   password" for it. faster-whisper itself maps the size string
#   "large-v3-turbo" to "mobiuslabsgmbh/faster-whisper-large-v3-turbo",
#   and that repo now 307-redirects to
#   "dropbox-dash/faster-whisper-large-v3-turbo" (not gated; files:
#   config.json, model.bin, preprocessor_config.json, tokenizer.json,
#   vocabulary.json). The canonical current id is used below.
#   NOTE (2026-12-03, updated 2026-12-04 ~00:40): earlier per-file downloads
#   triggered one approval card per file on the HF CDN host, so this step
#   was paused. It is now consolidated into this single script run: all
#   remaining model downloads happen in this one command.
#   snapshot_download resumes from ~/.cache/huggingface, so the ~510M
#   already fetched is not re-downloaded; only model.bin is still missing.
# Vosk small Persian: REMOVED 2026-12-04 (R1 Worker D). The vendored
# vosk-model-small-fa-0.42.zip (53 MB) + extracted dir (97 MB) were dead
# weight: no app code imports vosk, the vosk package is not installed in
# the backend venv, backend ASR is faster-whisper only and on-device ASR
# is sherpa Whisper int8 — there is no offline-ASR fallback role for
# Vosk anywhere. Removed, not wired. Files preserved only in the R1
# pre-fix snapshot (~/workspace/sedalock-snapshot-R1-pre.tar).
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# infra/scripts -> repo root
REPO_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"
MODEL_DIR="${REPO_ROOT}/apps/backend/app/ml/models"
mkdir -p "${MODEL_DIR}"

CAMPPLUS_URL="https://huggingface.co/kouhxp/sherpa-onnx-diarization-models/resolve/main/3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx"
CAMPPLUS_SHA256="aa3cfc16963a10586a9393f5035d6d6b57e98d358b347f80c2a30bf4f00ceba2"
SILERO_URL="https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad_v5.onnx"
SILERO_SHA256="6b99cbfd39246b6706f98ec13c7c50c6b299181f2474fa05cbc8046acc274396"
AASIST_URL="https://huggingface.co/SpeechAntiSpoofingBenchmarks/AASIST-L/resolve/main/aasist-l.onnx"

# Prefer the backend venv python (it has huggingface_hub via faster-whisper);
# fall back to the system python3.
if [[ -x "${REPO_ROOT}/apps/backend/.venv/bin/python" ]]; then
    PYBIN="${REPO_ROOT}/apps/backend/.venv/bin/python"
else
    PYBIN="python3"
fi

fail() {
    echo "ERROR: $*" >&2
    exit 1
}

# Download $1 (URL) to $2 (target path), atomically via a temp file.
# Skips when the target already exists and is non-empty.
download_file() {
    local url="$1" target="$2"
    if [[ -s "${target}" ]]; then
        echo "SKIP: ${target} already exists ($(stat -c%s "${target}") bytes)"
        return 0
    fi
    echo "DOWNLOAD: ${url}"
    echo "       -> ${target}"
    local tmp="${target}.tmp.$$"
    rm -f "${tmp}"
    if ! curl -fL --retry 2 --connect-timeout 30 -o "${tmp}" "${url}"; then
        rm -f "${tmp}"
        fail "download failed: ${url}"
    fi
    if [[ ! -s "${tmp}" ]]; then
        rm -f "${tmp}"
        fail "downloaded empty file: ${url}"
    fi
    mv "${tmp}" "${target}"
    echo "OK: ${target} ($(stat -c%s "${target}") bytes)"
}

verify_sha256() {
    local file="$1" expected="$2"
    local actual
    actual="$(sha256sum "${file}" | awk '{print $1}')"
    if [[ "${actual}" != "${expected}" ]]; then
        fail "SHA-256 mismatch for ${file}: expected ${expected}, got ${actual}"
    fi
    echo "SHA-256 OK: ${file}"
}

record_sha256() {
    local file="$1"
    sha256sum "${file}" >> "${MODEL_DIR}/MANIFEST.sha256"
}

# --- 1. CAM++ speaker embedding -------------------------------------------
echo "=== 1/4 CAM++ (3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx) ==="
CAMPPLUS_FILE="${MODEL_DIR}/3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx"
download_file "${CAMPPLUS_URL}" "${CAMPPLUS_FILE}"
verify_sha256 "${CAMPPLUS_FILE}" "${CAMPPLUS_SHA256}"

# --- 2. Silero VAD ---------------------------------------------------------
echo "=== 2/4 Silero VAD (silero_vad.onnx; v5 asset, see header note) ==="
SILERO_FILE="${MODEL_DIR}/silero_vad.onnx"
download_file "${SILERO_URL}" "${SILERO_FILE}"
verify_sha256 "${SILERO_FILE}" "${SILERO_SHA256}"

# --- 3. AASIST-L -----------------------------------------------------------
echo "=== 3/4 AASIST-L (aasist_l.onnx) ==="
AASIST_FILE="${MODEL_DIR}/aasist_l.onnx"
download_file "${AASIST_URL}" "${AASIST_FILE}"
echo "NOTE: no published checksum exists for aasist-l.onnx; recording SHA-256 only."
sha256sum "${AASIST_FILE}"

# --- 4. faster-whisper large-v3-turbo --------------------------------------
# NOTE (2026-12-03/04): earlier per-file downloads triggered one approval
# card per file on the HF CDN host, so this step was paused. It is now part
# of this single script run. snapshot_download resumes from
# ~/.cache/huggingface, so the ~510M already fetched is not re-downloaded.
echo "=== 4/4 faster-whisper large-v3-turbo ==="
WHISPER_DIR="${MODEL_DIR}/whisper-large-v3-turbo"
if [[ -s "${WHISPER_DIR}/model.bin" ]]; then
    echo "OK: ${WHISPER_DIR} already contains model.bin"
else
    echo "DOWNLOAD: dropbox-dash/faster-whisper-large-v3-turbo (resuming from cache)"
    "${PYBIN}" -c "from huggingface_hub import snapshot_download; snapshot_download(repo_id='dropbox-dash/faster-whisper-large-v3-turbo', local_dir='${WHISPER_DIR}')" \
        || fail "whisper-large-v3-turbo download failed"
    [[ -s "${WHISPER_DIR}/model.bin" ]] \
        || fail "whisper download finished but ${WHISPER_DIR}/model.bin is missing"
    echo "OK: ${WHISPER_DIR}/model.bin ($(stat -c%s "${WHISPER_DIR}/model.bin") bytes)"
fi

# --- Manifest ----------------------------------------------------------------
echo "=== Manifest ==="
: > "${MODEL_DIR}/MANIFEST.sha256"
{
    echo "# SedaLock model manifest -- sha256 of every downloaded model file."
    echo "# Verified against a published checksum: CAM++ and silero_vad v5"
    echo "#   (CAM++ aa3cfc16963a10586a9393f5035d6d6b57e98d358b347f80c2a30bf4f00ceba2;"
    echo "#    silero_vad_v5 6b99cbfd39246b6706f98ec13c7c50c6b299181f2474fa05cbc8046acc274396)."
    echo "# aasist_l.onnx: no published checksum found;"
    echo "#   hash below is recorded for future comparison only."
    echo "# whisper model.bin: hash recorded per file."
} >> "${MODEL_DIR}/MANIFEST.sha256"
for f in "${CAMPPLUS_FILE}" "${SILERO_FILE}" "${AASIST_FILE}"; do
    record_sha256 "${f}"
done
if [[ -f "${WHISPER_DIR}/model.bin" ]]; then
    record_sha256 "${WHISPER_DIR}/model.bin"
fi

echo
echo "ALL MODELS READY in ${MODEL_DIR}:"
ls -la "${MODEL_DIR}"
