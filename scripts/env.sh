#!/usr/bin/env bash
# Source this before building: `. scripts/env.sh`
#
# Portable toolchain env (audit A23): everything is derived from the
# machine's own `go env` / $HOME instead of one developer's paths, and
# anything that cannot be found is left unset (with a warning) rather
# than pointing at a directory that only exists on one machine.
#
# The modules here (shared, bridge) require Go 1.24+.
if command -v go >/dev/null 2>&1; then
  GOPATH_DIR="$(go env GOPATH 2>/dev/null)"
  export GOTOOLCHAIN="${GOTOOLCHAIN:-auto}"
  [ -n "$GOPATH_DIR" ] && export PATH="$GOPATH_DIR/bin:$PATH"
else
  echo "env.sh: no go on PATH" >&2
fi
export GOFLAGS="${GOFLAGS:-}"

# Android SDK: honor an existing ANDROID_HOME, else probe the usual spots.
if [ -z "${ANDROID_HOME:-}" ]; then
  for cand in "$HOME/AppData/Local/Android/Sdk" "$HOME/Android/Sdk" "$HOME/Library/Android/sdk"; do
    if [ -d "$cand" ]; then
      ANDROID_HOME="$cand"
      break
    fi
  done
fi
if [ -n "${ANDROID_HOME:-}" ] && [ -d "$ANDROID_HOME" ]; then
  export ANDROID_HOME
  export ANDROID_SDK_ROOT="$ANDROID_HOME"
  export PATH="$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH"
  if [ -z "${ANDROID_NDK_HOME:-}" ]; then
    for cand in "$ANDROID_HOME"/ndk/*; do
      [ -d "$cand" ] && ANDROID_NDK_HOME="$cand"
    done
    [ -n "${ANDROID_NDK_HOME:-}" ] && export ANDROID_NDK_HOME
  fi
else
  echo "env.sh: ANDROID_HOME not found (set it to your SDK root)" >&2
fi

# agy CLI is only needed for live integration tests, never for builds.
if [ -z "${AGY_EXE:-}" ]; then
  for cand in "$HOME/AppData/Local/agy/bin/agy.exe" "$HOME/.local/bin/agy" "$(command -v agy 2>/dev/null)"; do
    if [ -n "$cand" ] && [ -x "$cand" ]; then
      AGY_EXE="$cand"
      break
    fi
  done
  [ -n "${AGY_EXE:-}" ] && export AGY_EXE
fi
