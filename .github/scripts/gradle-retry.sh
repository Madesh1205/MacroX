#!/usr/bin/env bash
# Runs a Gradle command with bounded exponential backoff retries ONLY for
# transient dependency-download / Maven Central network errors (HTTP 429, 5xx,
# and transient HTTP transport failures).
#
# Deterministic failures (compilation errors, JUnit assertion failures, lint
# errors, signing failures) are NEVER retried and fail immediately with the
# original exit code.
#
# Usage:
#   .github/scripts/gradle-retry.sh ./gradlew :app:testDebugUnitTest --no-configuration-cache --stacktrace
#
# Optional environment overrides (primarily for testing):
#   RETRY_MAX_ATTEMPTS   Default: 3
#   RETRY_BACKOFFS       Space-separated delays in seconds. Default: "15 30 60"

set -euo pipefail

if [ "$#" -eq 0 ]; then
  echo "Usage: $0 <command> [args...]" >&2
  exit 2
fi

MAX_ATTEMPTS="${RETRY_MAX_ATTEMPTS:-3}"
read -r -a BACKOFFS <<< "${RETRY_BACKOFFS:-15 30 60}"

if ! [[ "$MAX_ATTEMPTS" =~ ^[1-9][0-9]*$ ]]; then
  echo "ERROR: RETRY_MAX_ATTEMPTS must be a positive integer (got '$MAX_ATTEMPTS')." >&2
  exit 2
fi

TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/macrox-gradle-retry.XXXXXX")"
cleanup() {
  rm -rf "$TMP_DIR"
}
trap cleanup EXIT

is_transient_dependency_failure() {
  local log_file="$1"
  local marker_file="$2"

  # Never retry deterministic compilation, lint, or signing errors
  if grep -Eq \
    'Execution failed for task .*:compile.*(Kotlin|Java)|^e: file://|Unresolved reference:|Compilation error|Lint found errors in the project|Execution failed for task .*:validateSigning|KeytoolException' \
    "$log_file"; then
    return 1
  fi

  # If Gradle reached test execution and reported failing tests, retry ONLY when
  # the failure is actually caused by Robolectric's Maven artifact fetcher hitting
  # HTTP 429/5xx or a transient network error (never normal JUnit assertions).
  if grep -Eq 'There were failing tests\.' "$log_file"; then
    local combined="${TMP_DIR}/test-diag.log"
    cp "$log_file" "$combined"
    if [ -d "app/build/test-results" ]; then
      while IFS= read -r xml_file; do
        cat "$xml_file" >> "$combined"
      done < <(find app/build/test-results -type f -name 'TEST-*.xml' -newer "$marker_file" 2>/dev/null || true)
    fi
    if grep -Eiq '(MavenArtifactFetcher|MavenDependencyResolver|org\.robolectric\.plugins\.maven|Error fetching .*android-all|Error fetching .*nativeruntime)' "$combined" && \
       grep -Eiq '(received status code (429|5[0-9]{2})|status code[: ]+(429|5[0-9]{2})\b|HTTP/[0-9.]+ (429|5[0-9]{2})\b|HTTP (429|5[0-9]{2})\b|Too Many Requests|502 Bad Gateway|503 Service Unavailable|504 Gateway Timeout|500 Internal Server Error|Read timed out|Connect timed out|Connection reset|SocketTimeoutException|UnknownHostException)' "$combined"; then
      return 0
    fi
    return 1
  fi

  # Check for explicit transient HTTP 429 / 5xx or remote repository transport failures
  if grep -Eiq \
    'received status code (429|5[0-9]{2}) from server|status code[: ]+(429|5[0-9]{2})\b|HTTP/[0-9.]+ (429|5[0-9]{2})\b|HTTP (429|5[0-9]{2})\b|Too Many Requests|502 Bad Gateway|503 Service Unavailable|504 Gateway Timeout|500 Internal Server Error' \
    "$log_file"; then
    return 0
  fi

  if grep -Eiq \
    '(Could not (GET|HEAD|download|resolve) .*https?://|MavenArtifactFetcher|MavenDependencyResolver|Error fetching .*\.(jar|pom|aar))' \
    "$log_file" && \
    grep -Eiq \
      '(Read timed out|Connect timed out|Connection reset|SocketTimeoutException|NoHttpResponseException|UnknownHostException|Premature end of Content-Length|Remote host terminated the handshake|Connection refused|429|5[0-9]{2})' \
      "$log_file"; then
    return 0
  fi

  return 1
}

attempt=1
last_rc=0

while [ "$attempt" -le "$MAX_ATTEMPTS" ]; do
  log_file="${TMP_DIR}/attempt-${attempt}.log"
  marker_file="${TMP_DIR}/attempt-${attempt}.start"
  touch "$marker_file"
  if [ "$attempt" -gt 1 ]; then
    echo "=== [gradle-retry] Starting attempt ${attempt}/${MAX_ATTEMPTS}: $* ==="
  fi

  set +e
  "$@" 2>&1 | tee "$log_file"
  rc="${PIPESTATUS[0]}"
  set -e

  if [ "$rc" -eq 0 ]; then
    exit 0
  fi

  last_rc="$rc"

  if ! is_transient_dependency_failure "$log_file" "$marker_file"; then
    echo "::error::[gradle-retry] Non-transient failure detected on attempt ${attempt}/${MAX_ATTEMPTS} (exit ${rc}); not retrying." >&2
    exit "$rc"
  fi

  if [ "$attempt" -ge "$MAX_ATTEMPTS" ]; then
    echo "::error::[gradle-retry] Transient dependency/network failure persisted after ${MAX_ATTEMPTS}/${MAX_ATTEMPTS} attempts (exit ${rc})." >&2
    exit "$rc"
  fi

  backoff_idx=$(( attempt - 1 ))
  if [ "$backoff_idx" -lt "${#BACKOFFS[@]}" ]; then
    delay="${BACKOFFS[$backoff_idx]}"
  else
    delay="${BACKOFFS[$(( ${#BACKOFFS[@]} - 1 ))]}"
  fi

  echo "::warning::[gradle-retry] Transient HTTP 429/5xx or repository network error detected on attempt ${attempt}/${MAX_ATTEMPTS}. Retrying in ${delay}s..." >&2
  sleep "$delay"
  attempt=$(( attempt + 1 ))
done

exit "$last_rc"
