#!/usr/bin/env bash
# Ensures a valid temporary Android debug keystore exists at the repository root
# (`debug.keystore`) matching `signingConfigs.debugConfig` in app/build.gradle.kts.
#
# - Never overwrites an existing valid debug keystore.
# - Never prints passwords, CSR data, or private key material.
# - Fails with a clear error if generation or verification fails.

set -euo pipefail
set +x

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd -- "${SCRIPT_DIR}/../.." && pwd)"
KEYSTORE_PATH="${1:-${DEBUG_KEYSTORE_PATH:-${REPO_ROOT}/debug.keystore}}"

readonly KEY_ALIAS="androiddebugkey"
readonly KEY_DNAME="CN=Android Debug,O=Android,C=US"
readonly KEY_ALG="RSA"
readonly KEY_SIZE="2048"
readonly KEY_VALIDITY_DAYS="10000"

# Credentials expected by app/build.gradle.kts -> signingConfigs.debugConfig.
# Exported only to child keytool processes via -storepass:env / -keypass:env and never logged.
export DEBUG_KS_STORE_PASS="android"
export DEBUG_KS_KEY_PASS="android"

emit_output() {
  local key="$1"
  local value="$2"
  if [ -n "${GITHUB_OUTPUT:-}" ]; then
    printf '%s=%s\n' "$key" "$value" >> "$GITHUB_OUTPUT"
  fi
}

cleanup() {
  unset DEBUG_KS_STORE_PASS DEBUG_KS_KEY_PASS
  if [ -n "${TMP_DIR:-}" ] && [ -d "${TMP_DIR}" ]; then
    rm -rf "${TMP_DIR}"
  fi
}
trap cleanup EXIT

if ! command -v keytool >/dev/null 2>&1; then
  echo "ERROR: 'keytool' was not found on PATH. Configure JDK before running ensure-debug-keystore.sh." >&2
  exit 1
fi

verify_keystore() {
  local ks_path="$1"

  if [ ! -f "$ks_path" ] || [ ! -s "$ks_path" ]; then
    return 1
  fi

  local list_out
  if ! list_out="$(keytool -list \
    -keystore "$ks_path" \
    -storepass:env DEBUG_KS_STORE_PASS \
    -alias "$KEY_ALIAS" 2>/dev/null)"; then
    return 1
  fi

  if ! printf '%s\n' "$list_out" | grep -q "PrivateKeyEntry"; then
    return 1
  fi

  # Verify the private key can be unlocked with the expected key password
  if ! keytool -certreq \
    -keystore "$ks_path" \
    -storepass:env DEBUG_KS_STORE_PASS \
    -alias "$KEY_ALIAS" \
    -keypass:env DEBUG_KS_KEY_PASS >/dev/null 2>&1; then
    return 1
  fi

  return 0
}

if [ -d "$KEYSTORE_PATH" ]; then
  echo "ERROR: Debug keystore path '${KEYSTORE_PATH}' is a directory, not a file." >&2
  exit 1
fi

if [ -e "$KEYSTORE_PATH" ]; then
  if verify_keystore "$KEYSTORE_PATH"; then
    echo "Existing debug keystore at '${KEYSTORE_PATH}' is valid (alias '${KEY_ALIAS}'); leaving it unchanged."
    emit_output "keystore_path" "$KEYSTORE_PATH"
    emit_output "created" "false"
    exit 0
  else
    echo "ERROR: Existing file at '${KEYSTORE_PATH}' failed debug keystore verification for alias '${KEY_ALIAS}'. Refusing to overwrite it." >&2
    exit 1
  fi
fi

mkdir -p "$(dirname -- "$KEYSTORE_PATH")"
umask 077
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/macrox-debug-ks.XXXXXX")"
TMP_KEYSTORE="${TMP_DIR}/debug.keystore"

if ! keytool -genkeypair -noprompt \
  -keystore "$TMP_KEYSTORE" \
  -storetype PKCS12 \
  -storepass:env DEBUG_KS_STORE_PASS \
  -alias "$KEY_ALIAS" \
  -keypass:env DEBUG_KS_KEY_PASS \
  -keyalg "$KEY_ALG" \
  -keysize "$KEY_SIZE" \
  -validity "$KEY_VALIDITY_DAYS" \
  -dname "$KEY_DNAME" >/dev/null 2>&1; then
  echo "ERROR: Failed to generate temporary debug keystore with keytool." >&2
  exit 1
fi

if ! verify_keystore "$TMP_KEYSTORE"; then
  echo "ERROR: Newly generated temporary debug keystore failed verification for alias '${KEY_ALIAS}'." >&2
  exit 1
fi

if [ -e "$KEYSTORE_PATH" ]; then
  echo "ERROR: File appeared at '${KEYSTORE_PATH}' concurrently; refusing to overwrite." >&2
  exit 1
fi

mv -n "$TMP_KEYSTORE" "$KEYSTORE_PATH"
chmod 600 "$KEYSTORE_PATH"

if ! verify_keystore "$KEYSTORE_PATH"; then
  rm -f "$KEYSTORE_PATH"
  echo "ERROR: Verification failed after placing temporary debug keystore at '${KEYSTORE_PATH}'." >&2
  exit 1
fi

echo "Generated and verified temporary debug keystore at '${KEYSTORE_PATH}' (alias '${KEY_ALIAS}', ${KEY_ALG}-${KEY_SIZE}, validity ${KEY_VALIDITY_DAYS} days)."
emit_output "keystore_path" "$KEYSTORE_PATH"
emit_output "created" "true"
