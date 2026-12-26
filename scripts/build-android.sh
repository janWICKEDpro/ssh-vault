#!/usr/bin/env bash
# Cross-compiles `apps/ssh-vault-android` for `android-arm64`, optionally vendors Blood's
# `org.bloodlang.ui.BloodView` Java sources when `$BLOOD_DIR` is set, and installs
# `libssh_vault_android.so` into `platform/android/app/src/main/jniLibs/arm64-v8a/`.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
ANDROID_APP_DIR="$REPO_ROOT/platform/android/app/src/main"
BLOOD_JAVA_DST="$ANDROID_APP_DIR/java/org/bloodlang/ui"
JNILIBS_DST="$ANDROID_APP_DIR/jniLibs/arm64-v8a"
OUT_LIB="$JNILIBS_DST/libssh_vault_android.so"

# 1. Vendor BloodView Java host sources when BLOOD_DIR is provided.
if [[ -n "${BLOOD_DIR:-}" ]]; then
    BLOOD_JAVA_SRC="$BLOOD_DIR/pkg/ui/android/java/org/bloodlang/ui"
    if [[ ! -d "$BLOOD_JAVA_SRC" ]]; then
        echo "error: BLOOD_DIR is set but missing $BLOOD_JAVA_SRC" >&2
        exit 1
    fi
    mkdir -p "$BLOOD_JAVA_DST"
    cp -f "$BLOOD_JAVA_SRC"/*.java "$BLOOD_JAVA_DST/"
    echo "Copied BloodView Java sources from $BLOOD_JAVA_SRC -> $BLOOD_JAVA_DST"
else
    echo "note: BLOOD_DIR not set; skipping BloodView Java source sync into $BLOOD_JAVA_DST"
fi

# 2. Validate Android NDK configuration required by `blood build --target android-arm64`.
NDK_DIR="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-${NDK_HOME:-}}}"
if [[ -z "$NDK_DIR" || ! -d "$NDK_DIR" ]]; then
    echo "error: Android NDK not found. Set ANDROID_NDK_HOME, ANDROID_NDK_ROOT, or NDK_HOME." >&2
    exit 1
fi
export ANDROID_NDK_HOME="$NDK_DIR"

# 3. Resolve Blood compiler binary and conservative machine defaults.
BLOOD_BIN="${BLOOD:-blood}"
if ! command -v "$BLOOD_BIN" >/dev/null 2>&1; then
    echo "error: Blood compiler '$BLOOD_BIN' not found in PATH (override with BLOOD=/path/to/blood)." >&2
    exit 1
fi

export BLOOD_CPU="${BLOOD_CPU:-generic}"
export BLOOD_JOBS="${BLOOD_JOBS:-2}"

# 4. Cross-compile `apps/ssh-vault-android` as an arm64-v8a cdylib and install into jniLibs.
mkdir -p "$JNILIBS_DST"
echo "Building ssh-vault-android (android-arm64, cdylib) -> $OUT_LIB"
(
    cd "$REPO_ROOT"
    "$BLOOD_BIN" build ssh-vault-android \
        --emit cdylib \
        --target android-arm64 \
        -o "$OUT_LIB"
)

echo "Installed $OUT_LIB"
