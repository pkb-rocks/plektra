#!/usr/bin/env bash
set -euo pipefail
usage() {
  echo "Usage: $0 nightly|stable YY.MM OUTPUT.aab [UTC-timestamp] [--skip-unit-tests]" >&2
  exit 2
}
skip_unit_tests=false
positional=()
while [[ $# -gt 0 ]]; do
  case "$1" in
    --skip-unit-tests)
      skip_unit_tests=true
      shift
      ;;
    --*)
      usage
      ;;
    *)
      positional+=("$1")
      shift
      ;;
  esac
done
[[ ${#positional[@]} -ge 3 && ${#positional[@]} -le 4 ]] || usage
channel=${positional[0]}
version=${positional[1]}
output=$(python3 -c 'import os,sys; print(os.path.abspath(sys.argv[1]))' "${positional[2]}")
timestamp_arg=${positional[3]:-}
root_dir=$(CDPATH='' cd -- "$(dirname -- "$0")/.." && pwd)
source "$root_dir/scripts/release-tools.sh"
[[ ! -e "$output" ]] || { echo "Output already exists" >&2; exit 1; }
[[ "$version" =~ ^[0-9]{2}\.(0[1-9]|1[0-2])$ ]] || exit 2
args=(-PPLEKTRA_UNSIGNED_RELEASE_BUILD=true -PPLEKTRA_FDROID_BUILD=false -PPLEKTRA_VERSION_NAME="$version"
      -PPLEKTRA_ABI_FILTERS=arm64-v8a -PPLEKTRA_BUNDLED_LM_DIR= -Pplektra.typingTrainingUploadUrl=)
case "$channel" in
 nightly)
  info=$(PLEKTRA_NIGHTLY_TIMESTAMP="${timestamp_arg:-$(date -u +'%Y%m%d.%H%M%S')}" "$root_dir/scripts/nightly-version.sh" "$version")
  code=$(printf '%s\n' "$info" | awk -F= '/^version_code=/{print $2}')
  suffix=$(printf '%s\n' "$info" | awk -F= '/^nightly_suffix=/{print $2}')
  expected_version="$version-nightly.$suffix"
  args+=(-PPLEKTRA_NIGHTLY_VERSION_CODE="$code" -PPLEKTRA_NIGHTLY_VERSION_SUFFIX="-nightly.$suffix")
  flavor=playNightly
  task=PlayNightly
  ;;
 stable)
  [[ ${#positional[@]} -eq 3 ]] || exit 2
  code=$((10#${version:0:2} * 1000000 + 10#${version:3:2} * 10000))
  expected_version=$version
  args+=(-PPLEKTRA_VERSION_CODE="$code")
  flavor=playStable
  task=PlayStable
  ;;
 *) exit 2;;
esac
java=${JAVA_HOME:+"$JAVA_HOME/bin/"}java
bundletool="$HOME/.local/share/agent-tools/android/bundletool.jar"
[[ -f "$bundletool" ]] || { echo "Install Google's bundletool at $bundletool" >&2; exit 1; }
commit=$(release_source_commit "$root_dir")
export ANDROID_HOME="${ANDROID_HOME:-$(release_sdk_root)}"
args+=(-PPLEKTRA_GIT_COMMIT="$commit" -PPLEKTRA_GIT_DIRTY=false)
cd "$root_dir"
if [[ "$skip_unit_tests" == false ]]; then
  ./gradlew ":app:test${task}DebugUnitTest" "${args[@]}"
  ./gradlew ":app:bundle${task}Release" "${args[@]}"
else
  # The pair already ran the shared suite. Exercise the actual Play code paths
  # in the same Gradle invocation that compiles and packages the release.
  ./gradlew ":app:test${task}ReleaseUnitTest" \
    --tests rocks.pkb.plektra.FlavorBuildConfigTest \
    --tests rocks.pkb.plektra.ImeIdentityTest \
    --tests rocks.pkb.plektra.update.UpdateCheckerFlavorLogicTest \
    ":app:bundle${task}Release" "${args[@]}"
fi
bundle="$root_dir/app/build/outputs/bundle/${flavor}Release/app-${flavor}-release.aab"
[[ -f "$bundle" ]] || { echo "Bundle not found: $bundle" >&2; exit 1; }
manifest=$("$java" -jar "$bundletool" dump manifest --bundle="$bundle")
expected_package=rocks.pkb.plektra.unsovereign
[[ "$channel" == nightly ]] && expected_package+=.nightly
printf '%s' "$manifest" | python3 "$root_dir/scripts/check-release-archive.py" "$commit" "$bundle" "$expected_version" "$code" false "$expected_package"
"$java" -jar "$bundletool" validate --bundle="$bundle" > /dev/null
mkdir -p "$(dirname -- "$output")"
cp -n "$bundle" "$output"
release_sha256 "$output" >"$output.sha256"
printf 'package=%s\nversion=%s\ncode=%s\nbundle=%s\n' "$expected_package" "$expected_version" "$code" "$output"
