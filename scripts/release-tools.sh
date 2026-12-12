# shellcheck shell=bash
# Sourced by the local release helpers (including macOS Bash 3.2).
release_sdk_root() {
  local default="$HOME/Android/Sdk"
  if [[ $(uname -s) == Darwin ]]; then default="$HOME/Library/Android/sdk"; fi
  printf '%s\n' "${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$default}}"
}

release_piv_library() {
  local candidate
  if [[ -n ${PLEKTRA_YKCS11_LIBRARY:-} ]]; then
    candidate=$PLEKTRA_YKCS11_LIBRARY
    [[ "$candidate" == /* && -f "$candidate" && "$candidate" != *[[:space:]]* ]] ||
      { echo "Expected an absolute PLEKTRA_YKCS11_LIBRARY file path without whitespace" >&2; return 1; }
    printf '%s\n' "$candidate"
    return
  fi
  for candidate in /usr/lib{,64}/libykcs11.so{,.2} /usr/lib/*-linux-gnu/libykcs11.so{,.2} \
      /usr/local/lib/libykcs11.so{,.2} /{opt/homebrew,usr/local}/opt/yubico-piv-tool/lib/libykcs11.dylib; do
    if [[ -f "$candidate" ]]; then printf '%s\n' "$candidate"; return; fi
  done
  echo "Set PLEKTRA_YKCS11_LIBRARY to the installed YKCS11 library" >&2
  return 1
}

release_sha256() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$@"
  else
    shasum -a 256 "$@"
  fi
}

release_source_commit() {
  local root=$1 commit changes ignored
  if [[ -e "$root/.git" ]]; then
    changes=$(git --no-optional-locks -C "$root" status --porcelain --untracked-files=normal) || return 1
    ignored=$(git --no-optional-locks -C "$root" ls-files --others --ignored --exclude-standard -- app/src app/libs gradle) || return 1
    if [[ -n "$changes" || -n "$ignored" ]]; then
      echo "Release builds require a clean checkout without ignored source inputs" >&2
      return 1
    fi
    commit=$(git -C "$root" rev-parse HEAD) || return 1
  else
    # The central release builder extracts this tree from the pinned Git commit.
    IFS= read -r commit < "$root/.release-source-commit" || return 1
  fi
  [[ "$commit" =~ ^[0-9a-f]{40}$ ]] || { echo "Invalid release commit" >&2; return 1; }
  printf '%s\n' "$commit"
}
