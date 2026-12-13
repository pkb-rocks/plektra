#!/usr/bin/env bash

set -euo pipefail
set +x
umask 077

usage() {
  printf 'Usage: %s UNSIGNED_APK [SIGNED_APK] [--yes]\n' "$0" >&2
  exit 2
}

fail() {
  printf 'ERROR: %s\n' "$1" >&2
  exit 1
}

[[ $# -ge 1 && $# -le 3 ]] || usage
[[ -t 0 && -t 1 ]] || fail "run this script interactively in your own Terminal"

input_apk=$1
assume_yes=false
if [[ ${3:-} == "--yes" ]]; then
  assume_yes=true
elif [[ $# -eq 3 ]]; then
  usage
fi
if [[ ${2:-} == "--yes" ]]; then
  assume_yes=true
  output_apk=
elif [[ $# -ge 2 ]]; then
  output_apk=$2
elif [[ "$input_apk" == *-unsigned.apk ]]; then
  output_apk=${input_apk%-unsigned.apk}-piv-signed.apk
else
  output_apk=${input_apk%.apk}-piv-signed.apk
fi
if [[ -z "$output_apk" ]]; then
  if [[ "$input_apk" == *-unsigned.apk ]]; then
    output_apk=${input_apk%-unsigned.apk}-piv-signed.apk
  else
    output_apk=${input_apk%.apk}-piv-signed.apk
  fi
fi

root_dir=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
source "$root_dir/scripts/release-tools.sh"
sdk_root=$(release_sdk_root)
apksigner="$sdk_root/build-tools/36.0.0/apksigner"
apkanalyzer="$sdk_root/cmdline-tools/latest/bin/apkanalyzer"
lineage="$root_dir/signing/lineages/plektra-stable-v1.lineage"
provider_library=$(release_piv_library)
ceremony_dir="$root_dir/.local-work/signing/ceremony-2026-09-05"
expected_serial_file="$ceremony_dir/token-a/serial.private.txt"
expected_certificate="$ceremony_dir/token-a/stable-9c-imported-final-certificate.private.pem"
expected_certificate_sha256=b28ac03130088bb27a356e1dd704b35f2701268474a386c348d07ed92f3ef71a
expected_lineage_sha256=12e9535b2897d10a61e5715555876397628d4d4f2acb51ec73005c7d7db22b5b
key_alias='X.509 Certificate for Digital Signature'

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
[[ "$actual_app_id" == "rocks.pkb.plektra" ]] || fail "unexpected application ID: $actual_app_id"
[[ "$actual_min_sdk" == "29" ]] || fail "unexpected minimum SDK: $actual_min_sdk"
[[ "$actual_debuggable" == "false" ]] || fail "input APK is debuggable"

actual_lineage_sha256=$(release_sha256 "$lineage" | awk '{print $1}')
[[ "$actual_lineage_sha256" == "$expected_lineage_sha256" ]] || fail "Plektra stable lineage hash does not match"
actual_certificate_sha256=$(openssl x509 -in "$expected_certificate" -outform DER | release_sha256 | awk '{print $1}')
[[ "$actual_certificate_sha256" == "$expected_certificate_sha256" ]] || fail "Stable A certificate hash does not match"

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

temp_dir=$(mktemp -d "${TMPDIR:-/tmp}/plektra-piv-signing.XXXXXX")
trap 'rm -rf -- "$temp_dir"' EXIT
provider_config="$temp_dir/sunpkcs11-yubikey.cfg"
temporary_output="$temp_dir/plektra-stable-piv-signed.apk"
printf 'name = PlektraStableSigning\nlibrary = %s\nslotListIndex = %s\n' \
  "$provider_library" "$slot_index" >"$provider_config"

printf 'Ready to sign Plektra Stable with YK1 slot 9C.\n'
printf 'application_id=%s\n' "$actual_app_id"
printf 'version_code=%s\n' "$actual_version_code"
printf 'The PIN is read by apksigner and is not stored by this script.\n'
printf 'Touch YK1 when it flashes.\n'
if [[ "$assume_yes" == false ]]; then
  read -r -p 'Sign the APK now? [y/N] ' confirmation
  [[ "$confirmation" == "y" || "$confirmation" == "Y" ]] || fail "signing cancelled"
fi

"$apksigner" -J-add-exports=jdk.crypto.cryptoki/sun.security.pkcs11=ALL-UNNAMED sign \
  --in "$input_apk" \
  --out "$temporary_output" \
  --provider-class sun.security.pkcs11.SunPKCS11 \
  --provider-arg "$provider_config" \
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

"$root_dir/scripts/verify-plektra-stable-rotation-apk.sh" "$temporary_output" "$actual_version_code"
mv -- "$temporary_output" "$output_apk"
printf 'Success: PIV-signed Plektra Stable APK created and verified.\n'
printf 'apk=%s\n' "$output_apk"
