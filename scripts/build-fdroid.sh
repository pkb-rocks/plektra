#!/usr/bin/env bash
set -euo pipefail
[[ $# -eq 2 ]] || { echo "Usage: $0 <version-name> <version-code>" >&2; exit 2; }
exec "$(dirname "$0")/build-stable-release-unsigned.sh" "$1" "$2" --fdroid
