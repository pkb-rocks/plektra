#!/usr/bin/env bash
set -euo pipefail

VERSION_NAME="${1:-}"
VERSION_CODE="${2:-}"
TAG_NAME="v$VERSION_NAME"
for option in "$@"; do
  if [[ "$option" == --publish ]]; then
    echo "--publish retired. Use scripts/release.py drafts after preparation and signing. See docs/release-preparation.md." >&2
    exit 2
  fi
done
[[ $# -eq 2 && -n "$1" && "$2" =~ ^[1-9][0-9]*$ ]] || {
  echo "Usage: $0 <version-name> <version-code>" >&2
  exit 2
}

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source "$ROOT_DIR/scripts/release-tools.sh"
KEYSTORE_PROPS_FILE="$ROOT_DIR/release/keystore.properties"
APK_PATH="$ROOT_DIR/app/build/outputs/apk/stable/release/app-stable-release.apk"
SHA_PATH="${APK_PATH}.sha256"
GRADLE_ARGS=(-PPLEKTRA_ABI_FILTERS=arm64-v8a -PPLEKTRA_BUNDLED_LM_DIR=
             -Pplektra.typingTrainingUploadUrl= -PPLEKTRA_FDROID_BUILD=false)

resolve_android_sdk_root() {
  local candidate

  for candidate in "${ANDROID_SDK_ROOT:-}" "${ANDROID_HOME:-}" "$HOME/Android/Sdk" "$HOME/Library/Android/sdk" "/opt/android-sdk" "/usr/lib/android-sdk"; do
    if [ -n "$candidate" ] && [ -d "$candidate/build-tools" ]; then
      printf '%s\n' "$candidate"
      return 0
    fi
  done

  return 1
}

resolve_apksigner() {
  if [ -n "${APKSIGNER_PATH:-}" ] && [ -x "${APKSIGNER_PATH}" ]; then
    printf '%s\n' "${APKSIGNER_PATH}"
    return 0
  fi

  if command -v apksigner >/dev/null 2>&1; then
    command -v apksigner
    return 0
  fi

  local sdk_root
  sdk_root="$(resolve_android_sdk_root || true)"
  if [ -n "$sdk_root" ]; then
    local apksigner
    apksigner="$(find "$sdk_root/build-tools" -mindepth 2 -maxdepth 2 -type f -name apksigner | sort -V | tail -n 1)"
    if [ -n "$apksigner" ] && [ -x "$apksigner" ]; then
      printf '%s\n' "$apksigner"
      return 0
    fi
  fi

  return 1
}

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

configure_release_signing_env() {
  if [ ! -f "$KEYSTORE_PROPS_FILE" ]; then
    return
  fi

  if [ -z "${PLEKTRA_KEYSTORE_PATH:-}" ]; then
    local store_file
    store_file="$(first_non_empty_prop "storeFile" "PLEKTRA_KEYSTORE_FILE" || true)"
    if [ -n "$store_file" ]; then
      if [ "${store_file#/}" != "$store_file" ]; then
        export PLEKTRA_KEYSTORE_PATH="$store_file"
      else
        export PLEKTRA_KEYSTORE_PATH="$ROOT_DIR/release/$store_file"
      fi
    fi
  fi

  if [[ -z "${PLEKTRA_KEYSTORE_PASSWORD:-}" ]]; then
    PLEKTRA_KEYSTORE_PASSWORD="$(first_non_empty_prop "storePassword" "PLEKTRA_KEYSTORE_PASSWORD" "PLEKTRA_KEY_PASSWORD" || true)"
    export PLEKTRA_KEYSTORE_PASSWORD
  fi
  if [[ -z "${PLEKTRA_KEY_ALIAS:-}" ]]; then
    PLEKTRA_KEY_ALIAS="$(first_non_empty_prop "keyAlias" "PLEKTRA_KEY_ALIAS" || true)"
    export PLEKTRA_KEY_ALIAS
  fi
  if [[ -z "${PLEKTRA_KEY_PASSWORD:-}" ]]; then
    PLEKTRA_KEY_PASSWORD="$(first_non_empty_prop "keyPassword" "PLEKTRA_KEY_PASSWORD" || true)"
    export PLEKTRA_KEY_PASSWORD
  fi
}

cd "$ROOT_DIR"
commit=$(release_source_commit "$ROOT_DIR")
GRADLE_ARGS+=(-PPLEKTRA_GIT_COMMIT="$commit" -PPLEKTRA_GIT_DIRTY=false)
bash "$ROOT_DIR/scripts/materialize-signing-keystores.sh" "$KEYSTORE_PROPS_FILE" >/dev/null || true
configure_release_signing_env

./gradlew :app:testStableDebugUnitTest \
  "${GRADLE_ARGS[@]}" -PPLEKTRA_VERSION_CODE="$VERSION_CODE" \
  -PPLEKTRA_VERSION_NAME="$VERSION_NAME"

./gradlew :app:assembleStableRelease \
  "${GRADLE_ARGS[@]}" -PPLEKTRA_VERSION_CODE="$VERSION_CODE" \
  -PPLEKTRA_VERSION_NAME="$VERSION_NAME"

python3 "$ROOT_DIR/scripts/check-release-archive.py" --config-only "$commit" stable "$VERSION_NAME" "$VERSION_CODE" false
release_sha256 "$APK_PATH" | tee "$SHA_PATH"

APKSIGNER="$(resolve_apksigner || true)"
if [ -n "$APKSIGNER" ]; then
  "$APKSIGNER" verify --print-certs "$APK_PATH"
else
  echo "Warning: apksigner not found; skipping signing certificate verification." >&2
  echo "Set APKSIGNER_PATH, ANDROID_SDK_ROOT, or ANDROID_HOME to enable it." >&2
fi

printf 'version_name=%s\n' "$VERSION_NAME"
printf 'version_code=%s\n' "$VERSION_CODE"
printf 'tag_name=%s\n' "$TAG_NAME"
printf 'apk=%s\n' "$APK_PATH"
printf 'sha256=%s\n' "$SHA_PATH"
