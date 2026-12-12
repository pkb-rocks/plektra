#!/usr/bin/env bash
set -euo pipefail

BASE_VERSION="${1:-}"
for option in "$@"; do
  if [[ "$option" == --publish ]]; then
    echo "--publish retired. Use scripts/release.py drafts after preparation and signing. See docs/release-preparation.md." >&2
    exit 2
  fi
done
[[ $# -ge 1 && $# -le 2 && -n "$1" && ( $# -eq 1 || "$2" == --fdroid ) ]] || {
  echo "Usage: $0 <base-version> [--fdroid]" >&2
  exit 2
}

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
NIGHTLY_SECRETS_FILE="${NIGHTLY_SECRETS_FILE:-$ROOT_DIR/release/nightly-secrets.env}"
source "$ROOT_DIR/scripts/release-tools.sh"
KEYSTORE_PROPS_FILE="$ROOT_DIR/release/keystore.properties"
VERSION_INFO="$("$ROOT_DIR/scripts/nightly-version.sh" "$BASE_VERSION")"
NIGHTLY_SUFFIX="$(printf '%s\n' "$VERSION_INFO" | awk -F= '/^nightly_suffix=/{print $2}')"
FULL_VERSION="$(printf '%s\n' "$VERSION_INFO" | awk -F= '/^full_version=/{print $2}')"
TAG_NAME="$(printf '%s\n' "$VERSION_INFO" | awk -F= '/^tag_name=/{print $2}')"
VERSION_CODE="$(printf '%s\n' "$VERSION_INFO" | awk -F= '/^version_code=/{print $2}')"
APK_PATH="$ROOT_DIR/app/build/outputs/apk/nightly/release/app-nightly-release.apk"
SHA_PATH="${APK_PATH}.sha256"
EXPECTED_NIGHTLY_CERT_SHA256="${EXPECTED_NIGHTLY_CERT_SHA256:-9866536b5a6da5152b0ba30b12b3cffae54990c5200647f352f40edb0f04f51e}"
GRADLE_ARGS=(
  -PPLEKTRA_ABI_FILTERS=arm64-v8a
  -PPLEKTRA_BUNDLED_LM_DIR=
  -Pplektra.typingTrainingUploadUrl=https://plektra.pkb.rocks
  -PPLEKTRA_VERSION_NAME="$BASE_VERSION"
  -PPLEKTRA_NIGHTLY_VERSION_CODE="$VERSION_CODE"
  -PPLEKTRA_NIGHTLY_VERSION_SUFFIX="-nightly.${NIGHTLY_SUFFIX}"
)

fdroid=false
if [[ ${2:-} == --fdroid ]]; then fdroid=true; fi
GRADLE_ARGS+=(-PPLEKTRA_FDROID_BUILD="$fdroid")

read_prop() {
  local key="$1"
  local file="$2"
  awk -v target="$key" '
    $0 ~ "^[[:space:]]*"target"=" {
      line = $0
      sub(/^[[:space:]]*/, "", line)
      sub("^[^=]*=", "", line)
      print line
      exit
    }
  ' "$file"
}

first_non_empty_prop() {
  local key
  local value=""
  for key in "$@"; do
    value="$(read_prop "$key" "$KEYSTORE_PROPS_FILE")"
    if [ -n "$value" ]; then
      printf '%s\n' "$value"
      return 0
    fi
  done
  return 1
}

configure_nightly_signing_env() {
  if [ -n "${PLEKTRA_NIGHTLY_KEYSTORE_PATH:-}" ] &&
    [ -n "${PLEKTRA_NIGHTLY_KEYSTORE_PASSWORD:-}" ] &&
    [ -n "${PLEKTRA_NIGHTLY_KEY_ALIAS:-}" ] &&
    [ -n "${PLEKTRA_NIGHTLY_KEY_PASSWORD:-}" ]; then
    return
  fi

  if [ -f "$NIGHTLY_SECRETS_FILE" ]; then
    set -a
    # shellcheck disable=SC1090
    source "$NIGHTLY_SECRETS_FILE"
    set +a
  fi

  bash "$ROOT_DIR/scripts/materialize-signing-keystores.sh" "$KEYSTORE_PROPS_FILE" >/dev/null || true

  if [ -f "$KEYSTORE_PROPS_FILE" ]; then
    if [ -z "${PLEKTRA_NIGHTLY_KEYSTORE_PATH:-}" ]; then
      local nightly_store_file
      nightly_store_file="$(first_non_empty_prop "nightlyStoreFile" "NIGHTLY_KEYSTORE_FILE" || true)"
      if [ -n "$nightly_store_file" ]; then
        if [ "${nightly_store_file#/}" != "$nightly_store_file" ]; then
          export PLEKTRA_NIGHTLY_KEYSTORE_PATH="$nightly_store_file"
        else
          export PLEKTRA_NIGHTLY_KEYSTORE_PATH="$ROOT_DIR/release/$nightly_store_file"
        fi
      fi
    fi
    if [[ -z "${PLEKTRA_NIGHTLY_KEYSTORE_PASSWORD:-}" ]]; then
      PLEKTRA_NIGHTLY_KEYSTORE_PASSWORD="$(first_non_empty_prop "nightlyStorePassword" "PLEKTRA_NIGHTLY_KEYSTORE_PASSWORD" || true)"
      export PLEKTRA_NIGHTLY_KEYSTORE_PASSWORD
    fi
    if [[ -z "${PLEKTRA_NIGHTLY_KEY_ALIAS:-}" ]]; then
      PLEKTRA_NIGHTLY_KEY_ALIAS="$(first_non_empty_prop "nightlyKeyAlias" "PLEKTRA_NIGHTLY_KEY_ALIAS" || true)"
      export PLEKTRA_NIGHTLY_KEY_ALIAS
    fi
    if [[ -z "${PLEKTRA_NIGHTLY_KEY_PASSWORD:-}" ]]; then
      PLEKTRA_NIGHTLY_KEY_PASSWORD="$(first_non_empty_prop "nightlyKeyPassword" "PLEKTRA_NIGHTLY_KEY_PASSWORD" || true)"
      export PLEKTRA_NIGHTLY_KEY_PASSWORD
    fi
  fi
}

cd "$ROOT_DIR"
commit=$(release_source_commit "$ROOT_DIR")
GRADLE_ARGS+=(-PPLEKTRA_GIT_COMMIT="$commit" -PPLEKTRA_GIT_DIRTY=false)
configure_nightly_signing_env

./gradlew :app:testNightlyReleaseUnitTest "${GRADLE_ARGS[@]}"

./gradlew :app:assembleNightlyRelease "${GRADLE_ARGS[@]}"

python3 "$ROOT_DIR/scripts/check-release-archive.py" --config-only "$commit" nightly "$FULL_VERSION" "$VERSION_CODE" "$fdroid"
python3 "$ROOT_DIR/scripts/ci-onnx-jni.py" "$APK_PATH"
release_sha256 "$APK_PATH" | tee "$SHA_PATH"


verify_nightly_signing_cert() {
  local apksigner_bin="${APKSIGNER_BIN:-apksigner}"
  if ! command -v "$apksigner_bin" >/dev/null 2>&1; then
    local sdk_root
    sdk_root=$(release_sdk_root)
    local latest_build_tools
    latest_build_tools="$(find "$sdk_root/build-tools" -mindepth 1 -maxdepth 1 -type d 2>/dev/null | sort -V | tail -n 1 || true)"
    if [ -n "$latest_build_tools" ] && [ -x "$latest_build_tools/apksigner" ]; then
      apksigner_bin="$latest_build_tools/apksigner"
    else
      echo "apksigner not found. Install Android build-tools or set APKSIGNER_BIN." >&2
      exit 1
    fi
  fi

  local actual_sha
  actual_sha="$(
    "$apksigner_bin" verify --print-certs "$APK_PATH" |
      awk -F': ' '/certificate SHA-256 digest/ { print tolower($2); exit }'
  )"

  if [ -z "$actual_sha" ]; then
    echo "Could not read signing certificate digest from APK." >&2
    exit 1
  fi

  if [ "$actual_sha" != "$EXPECTED_NIGHTLY_CERT_SHA256" ]; then
    echo "Nightly signing certificate mismatch." >&2
    echo "Expected: $EXPECTED_NIGHTLY_CERT_SHA256" >&2
    echo "Actual:   $actual_sha" >&2
    exit 1
  fi
}

verify_nightly_signing_cert

printf 'full_version=%s\n' "$FULL_VERSION"
printf 'tag_name=%s\n' "$TAG_NAME"
printf 'version_code=%s\n' "$VERSION_CODE"
printf 'apk=%s\n' "$APK_PATH"
printf 'sha256=%s\n' "$SHA_PATH"
