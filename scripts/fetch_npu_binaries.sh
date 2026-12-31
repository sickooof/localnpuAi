#!/usr/bin/env bash
set -euo pipefail

# Fetches and extracts prebuilt Qualcomm Hexagon NPU / QNN / ExecuTorch binaries
# required for the NPU LLM (.pte) and Nightmare SD/DiT (.zip) engines.
#
# Usage:
#   ./scripts/fetch_npu_binaries.sh
#   ./scripts/fetch_npu_binaries.sh /path/to/privatelm-npu-binaries.zip
#
# Optional environment overrides:
#   NPU_BINARIES_REPO  (default: sickooof/localnpuAi)
#   NPU_BINARIES_TAG   (default: npu-binaries-v1)

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

REPO="${NPU_BINARIES_REPO:-sickooof/localnpuAi}"
TAG="${NPU_BINARIES_TAG:-npu-binaries-v1}"
ARCHIVE_NAME="privatelm-npu-binaries.zip"
EXPECTED_SHA256="343beb806815ba8d613467682b485631216ed3c3b0ecaa01fc55370d09af7688"
DOWNLOAD_URL="https://github.com/${REPO}/releases/download/${TAG}/${ARCHIVE_NAME}"

LOCAL_ARCHIVE="${1:-}"
TMP_DIR=""
ARCHIVE_PATH=""

cleanup() {
  if [[ -n "${TMP_DIR}" && -d "${TMP_DIR}" ]]; then
    rm -rf "${TMP_DIR}"
  fi
}
trap cleanup EXIT

require_cmd() {
  if ! command -v "$1" >/dev/null 2>&1; then
    echo "Error: required command '$1' not found in PATH." >&2
    exit 1
  fi
}

compute_sha256() {
  local file="$1"
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$file" | awk '{print tolower($1)}'
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$file" | awk '{print tolower($1)}'
  elif command -v openssl >/dev/null 2>&1; then
    openssl dgst -sha256 "$file" | awk '{print tolower($NF)}'
  else
    echo "Error: no SHA-256 tool found (install sha256sum, shasum, or openssl)." >&2
    exit 1
  fi
}

require_cmd unzip

if [[ -n "${LOCAL_ARCHIVE}" ]]; then
  if [[ ! -f "${LOCAL_ARCHIVE}" ]]; then
    echo "Error: archive not found: ${LOCAL_ARCHIVE}" >&2
    exit 1
  fi
  ARCHIVE_PATH="${LOCAL_ARCHIVE}"
  echo "Using local archive: ${ARCHIVE_PATH}"
else
  require_cmd curl
  TMP_DIR="$(mktemp -d)"
  ARCHIVE_PATH="${TMP_DIR}/${ARCHIVE_NAME}"
  echo "Downloading ${ARCHIVE_NAME} from ${REPO} (${TAG})..."
  echo "  URL: ${DOWNLOAD_URL}"
  curl -fL --retry 3 --retry-delay 2 --progress-bar \
    -o "${ARCHIVE_PATH}" "${DOWNLOAD_URL}"
fi

echo "Verifying SHA-256 checksum..."
ACTUAL_SHA256="$(compute_sha256 "${ARCHIVE_PATH}")"
if [[ "${ACTUAL_SHA256}" != "${EXPECTED_SHA256}" ]]; then
  echo "Error: SHA-256 mismatch!" >&2
  echo "  Expected: ${EXPECTED_SHA256}" >&2
  echo "  Actual:   ${ACTUAL_SHA256}" >&2
  exit 1
fi
echo "Checksum OK: ${ACTUAL_SHA256}"

echo "Extracting into ${REPO_ROOT}..."
unzip -q -o "${ARCHIVE_PATH}" -d "${REPO_ROOT}"

REQUIRED_PATHS=(
  "android/app/libs/foxlet-release.aar"
  "android/app/src/main/assets/npu_llm_qnn.zip"
  "android/app/src/main/assets/ditlibs"
  "android/app/src/main/assets/npu"
  "android/app/src/main/jniLibs/arm64-v8a/libqnn_executorch_backend.so"
  "android/app/src/main/jniLibs/arm64-v8a/libqnn_llama_runner.so"
  "android/app/src/main/jniLibs/arm64-v8a/libstable_diffusion_core.so"
)

for rel in "${REQUIRED_PATHS[@]}"; do
  if [[ ! -e "${REPO_ROOT}/${rel}" ]]; then
    echo "Error: expected extracted path missing: ${rel}" >&2
    exit 1
  fi
done

QNN_ZIP="${REPO_ROOT}/android/app/src/main/assets/npu_llm_qnn.zip"
ENTRY_COUNT="$(unzip -Z1 "${QNN_ZIP}" | wc -l | tr -d ' ')"
echo "Done. Verified all required NPU artifacts (npu_llm_qnn.zip: ${ENTRY_COUNT} entries)."
