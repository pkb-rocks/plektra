#!/usr/bin/env bash

set -euo pipefail
set +x
umask 077

usage() {
  printf 'Usage: %s UNSIGNED_APK [SIGNED_APK] [--yes] [--pin-fd FD]\n' "$0" >&2
  exit 2
}

fail() {
  printf 'ERROR: %s\n' "$1" >&2
  exit 1
}

[[ $# -ge 1 ]] || usage
input_apk=$1
shift
output_apk=
assume_yes=false
pin_fd=
while [[ $# -gt 0 ]]; do
  case "$1" in
    --yes) assume_yes=true; shift ;;
    --pin-fd)
      [[ $# -ge 2 && "$2" =~ ^[0-9]+$ && "$2" -ge 3 ]] || usage
      pin_fd=$2
      shift 2
      ;;
    --*) usage ;;
    *) [[ -z "$output_apk" ]] || usage; output_apk=$1; shift ;;
  esac
done
if [[ -n "$pin_fd" ]]; then
  [[ "$assume_yes" == true && -t 0 ]] || fail "PIN descriptor requires an interactive batch signing run with --yes"
else
  [[ -t 0 && -t 1 ]] || fail "run this script interactively in your own Terminal"
fi
if [[ -z "$output_apk" ]]; then
  output_apk=${input_apk%-unsigned.apk}-nightly-a-signed.apk
fi

root_dir=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
source "$root_dir/scripts/release-tools.sh"
sdk_root=$(release_sdk_root)
apksigner="$sdk_root/build-tools/36.0.0/apksigner"
apkanalyzer="$sdk_root/cmdline-tools/latest/bin/apkanalyzer"
lineage="$root_dir/signing/lineages/plektra-nightly-v1.lineage"
provider_library=$(release_piv_library)
ceremony_dir="$root_dir/.local-work/signing/ceremony-2026-09-05"
expected_serial_file="$ceremony_dir/token-a/serial.private.txt"
expected_certificate="$ceremony_dir/token-a/nightly-82-imported-final-certificate.private.pem"
expected_certificate_sha256=9866536b5a6da5152b0ba30b12b3cffae54990c5200647f352f40edb0f04f51e
expected_lineage_sha256=f73e9266da27e770ef82e8cbb579730fd98e54c72c9aafba555af3eccd5ea945
key_alias='X.509 Certificate for Retired Key 1'

[[ -f "$input_apk" ]] || fail "unsigned APK does not exist: $input_apk"
[[ "$input_apk" != "$output_apk" ]] || fail "input and output APK paths must differ"
[[ ! -e "$output_apk" ]] || fail "output already exists: $output_apk"
[[ -d "$(dirname -- "$output_apk")" ]] || fail "output directory does not exist: $(dirname -- "$output_apk")"
[[ -x "$apksigner" && -x "$apkanalyzer" ]] || fail "required Android SDK tools are unavailable"
[[ -f "$lineage" && -f "$expected_serial_file" && -f "$expected_certificate" ]] || fail "signing ceremony files are incomplete"
[[ -f "$provider_library" ]] || fail "YubiKey PKCS#11 library is unavailable"
command -v ykman >/dev/null 2>&1 || fail "ykman is unavailable"
command -v pkcs11-tool >/dev/null 2>&1 || fail "pkcs11-tool is unavailable"

if "$apksigner" verify "$input_apk" >/dev/null 2>&1; then
  fail "input APK is already signed"
fi
actual_app_id=$("$apkanalyzer" manifest application-id "$input_apk")
actual_version_code=$("$apkanalyzer" manifest version-code "$input_apk")
actual_min_sdk=$("$apkanalyzer" manifest min-sdk "$input_apk")
actual_debuggable=$("$apkanalyzer" manifest debuggable "$input_apk")
[[ "$actual_app_id" == "rocks.pkb.plektra.nightly" ]] || fail "unexpected application ID: $actual_app_id"
[[ "$actual_min_sdk" == "29" ]] || fail "unexpected minimum SDK: $actual_min_sdk"
[[ "$actual_debuggable" == "false" ]] || fail "input APK is debuggable"

actual_lineage_sha256=$(release_sha256 "$lineage" | awk '{print $1}')
[[ "$actual_lineage_sha256" == "$expected_lineage_sha256" ]] || fail "Plektra Nightly lineage hash does not match"
actual_certificate_sha256=$(openssl x509 -in "$expected_certificate" -outform DER | release_sha256 | awk '{print $1}')
[[ "$actual_certificate_sha256" == "$expected_certificate_sha256" ]] || fail "Nightly A certificate hash does not match"

serials=$(ykman list --serials)
serial_count=$(printf '%s\n' "$serials" | awk 'NF { count++ } END { print count+0 }')
[[ "$serial_count" -eq 1 ]] || fail "connect exactly one YubiKey (found $serial_count)"
current_serial=$(printf '%s\n' "$serials" | awk 'NF { print; exit }')
expected_serial=$(tr -d '\r\n' <"$expected_serial_file")
[[ "$current_serial" == "$expected_serial" ]] || fail "connected YubiKey is not YK1"

slots=$(pkcs11-tool --module "$provider_library" --list-slots 2>&1)
slot_index=$(printf '%s\n' "$slots" | awk -v expected="$expected_serial" '
  /^Slot [0-9]+ / { slot_no = $2 }
  /token label[[:space:]]*:/ && slot_no != "" && index($0, expected) { print slot_no; exit }
')
[[ "$slot_index" =~ ^[0-9]+$ ]] || fail "could not resolve the YK1 PKCS#11 slot"

temp_dir=$(mktemp -d "${TMPDIR:-/tmp}/plektra-nightly-piv-signing.XXXXXX")
trap 'rm -rf -- "$temp_dir"' EXIT
provider_config="$temp_dir/sunpkcs11-yubikey.cfg"
temporary_output="$temp_dir/plektra-nightly-a-signed.apk"
printf 'name = PlektraNightlySigning\nlibrary = %s\nslotListIndex = %s\n' \
  "$provider_library" "$slot_index" >"$provider_config"

printf 'Ready to sign Plektra Nightly with YK1 Nightly A, slot 82.\n'
printf 'application_id=%s\n' "$actual_app_id"
printf 'version_code=%s\n' "$actual_version_code"
printf 'The PIN is read by apksigner and is not stored by this script.\n'
printf 'Touch YK1 when it flashes.\n'
if [[ "$assume_yes" == false ]]; then
  read -r -p 'Sign the APK now? [y/N] ' confirmation
  [[ "$confirmation" == "y" || "$confirmation" == "Y" ]] || fail "signing cancelled"
fi

sign_apk() {
"$apksigner" -J-add-exports=jdk.crypto.cryptoki/sun.security.pkcs11=ALL-UNNAMED sign \
  --in "$input_apk" \
  --out "$temporary_output" \
  --provider-class sun.security.pkcs11.SunPKCS11 \
  --provider-arg "$provider_config" \
  ${pin_args[@]+"${pin_args[@]}"} \
  --ks NONE \
  --ks-type PKCS11 \
  --ks-key-alias "$key_alias" \
  --lineage "$lineage" \
  --rotation-min-sdk-version 28 \
  --alignment-preserved true \
  --v1-signing-enabled false \
  --v2-signing-enabled false \
  --v3-signing-enabled true \
  --v4-signing-enabled false
}

pin_args=()
if [[ -n "$pin_fd" ]]; then
  IFS= read -r -u "$pin_fd" signing_pin || fail "could not read PIN from descriptor"
  [[ -n "$signing_pin" ]] || fail "empty PIN"
  pin_args=(--ks-pass stdin)
  printf '%s\n' "$signing_pin" | sign_apk
  unset signing_pin
else
  sign_apk
fi

"$root_dir/scripts/verify-plektra-nightly-rotation-apk.sh" "$temporary_output" "$actual_version_code"
mv -- "$temporary_output" "$output_apk"
printf 'Success: PIV-signed Plektra Nightly A APK created and verified.\n'
printf 'apk=%s\n' "$output_apk"
