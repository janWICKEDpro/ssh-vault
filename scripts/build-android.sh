#!/usr/bin/env bash
# Stages Blood's Android C23 Vulkan + BloodView host into a clean temporary build workspace,
# cross-compiles `apps/ssh-vault-android` as an `arm64-v8a` cdylib (`libssh_vault_android.so`),
# vendors `org.bloodlang.ui.{BloodView,BloodEditor,BloodAccessibility}.java`, and installs
# `libssh_vault_android.so` into `platform/android/app/src/main/jniLibs/arm64-v8a/`.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
BLOOD_DIR="${BLOOD_DIR:-$(cd "$REPO_ROOT/.." && pwd)/blood}"
ANDROID_APP_DIR="$REPO_ROOT/platform/android/app/src/main"
HOST_SHIM_DIR="$REPO_ROOT/platform/android/host_shim"
BLOOD_JAVA_DST="$ANDROID_APP_DIR/java/org/bloodlang/ui"
JNILIBS_DST="$ANDROID_APP_DIR/jniLibs/arm64-v8a"
OUT_LIB="$JNILIBS_DST/libssh_vault_android.so"
STAGE_DIR="$REPO_ROOT/build/android-stage"

if [[ ! -d "$BLOOD_DIR/pkg/ui/android/host" ]]; then
    echo "error: BLOOD_DIR ($BLOOD_DIR) is missing pkg/ui/android/host" >&2
    echo "       Set BLOOD_DIR=/path/to/anomalyco/blood." >&2
    exit 1
fi

# 1. Vendor BloodView Java host sources into the Android Gradle project.
BLOOD_JAVA_SRC="$BLOOD_DIR/pkg/ui/android/java/org/bloodlang/ui"
mkdir -p "$BLOOD_JAVA_DST"
cp -f "$BLOOD_JAVA_SRC"/*.java "$BLOOD_JAVA_DST/"
echo "Synced BloodView Java sources -> $BLOOD_JAVA_DST"

# 2. Validate Android NDK configuration required by `blood build --target android-arm64`.
NDK_DIR="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-${NDK_HOME:-}}}"
if [[ -z "$NDK_DIR" && -d "${ANDROID_HOME:-$HOME/Android/Sdk}/ndk" ]]; then
    NDK_DIR="$(find "${ANDROID_HOME:-$HOME/Android/Sdk}/ndk" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)"
fi
if [[ -z "$NDK_DIR" || ! -d "$NDK_DIR" ]]; then
    echo "error: Android NDK not found. Set ANDROID_NDK_HOME, ANDROID_NDK_ROOT, or NDK_HOME." >&2
    exit 1
fi
export ANDROID_NDK_HOME="$NDK_DIR"

# 3. Resolve Blood compiler binary and conservative build defaults.
BLOOD_BIN="${BLOOD:-blood}"
if ! command -v "$BLOOD_BIN" >/dev/null 2>&1; then
    echo "error: Blood compiler '$BLOOD_BIN' not found in PATH (override with BLOOD=/path/to/blood)." >&2
    exit 1
fi

export BLOOD_CPU="${BLOOD_CPU:-generic}"
export BLOOD_JOBS="${BLOOD_JOBS:-2}"

# 4. Stage a clean workspace copy with Blood's C23 Android host inside `apps/ssh-vault-android/`.
rm -rf "$STAGE_DIR"
mkdir -p "$STAGE_DIR"
cp "$REPO_ROOT/workspace.blood" "$STAGE_DIR/"
if [[ -f "$REPO_ROOT/blood.lock" ]]; then
    cp "$REPO_ROOT/blood.lock" "$STAGE_DIR/"
fi
cp -R "$REPO_ROOT/pkg" "$STAGE_DIR/pkg"
cp -R "$REPO_ROOT/apps" "$STAGE_DIR/apps"

STAGE_ANDROID="$STAGE_DIR/apps/ssh-vault-android"
mkdir -p "$STAGE_ANDROID/mac" "$STAGE_ANDROID/android/host"

for hdr in ui_host_abi.h ui_host_abi_gen.h ui_clips.h ui_icons.h; do
    cp "$BLOOD_DIR/pkg/ui/$hdr" "$STAGE_ANDROID/$hdr"
done
cp "$BLOOD_DIR/pkg/ui/mac/ui_types.h" "$STAGE_ANDROID/mac/ui_types.h"
cp "$BLOOD_DIR/pkg/ui/android/AndroidApp.h" "$STAGE_ANDROID/android/AndroidApp.h"
cp -R "$BLOOD_DIR/pkg/ui/android/host/." "$STAGE_ANDROID/android/host/"
cp "$HOST_SHIM_DIR/vault_android_entry.c" "$STAGE_ANDROID/vault_android_entry.c"
cp "$HOST_SHIM_DIR/android_view_bridge.blood" "$STAGE_ANDROID/android_view_bridge.blood"

cat > "$STAGE_ANDROID/package.blood" <<'EOF'
Package {
    name: "ssh-vault-android"
    caps: [.Clock, .Random]
    test_caps: [.Clock, .Random]
    deps: [
        Dep { name: "vault" },
        Dep { name: "vault.platform" },
        Dep { name: "vault.ui" },
        Dep {
            name: "ui"
            source: .Blood
            allow_ffi: true
            allow_callbacks: ["blood_ui_live_relayout_cb"]
        },
        Dep { name: "ui.android", source: .Blood, allow_ffi: true },
        Dep { name: "ui.tokens", source: .Blood },
    ]
    ffi: Ffi {
        symbols: [
            "JNI_OnLoad",
            "blood_android_*",
            "blood_vault_poll_action",
            "blood_vault_load_envelope",
            "vault_c_view_handle",
        ]
        common: Link {
            c_sources: [
                "vault_android_entry.c",
                "android/host/vulkan_android.c",
                "android/host/vulkan_text_android.c",
                "android/host/text_android.c",
                "android/host/text_atlas_android.c",
            ]
            include_dirs: ["android"]
            c_flags: ["-std=c23", "-DBLOOD_ANDROID_VIEW"]
            libs: ["android", "log", "m", "dl"]
        }
    }
    batches: [
        Batch { name: "ssh-vault-android", include: ["apps/ssh-vault-android/*.blood"], exclude: ["apps/ssh-vault-android/*_tests.blood"] }
        Batch { name: "tests", marks: [.Test, .Leaf], include: ["apps/ssh-vault-android/*.blood"] }
    ]
}
EOF

# 5. Cross-compile `ssh-vault-android` as an arm64-v8a cdylib and verify dynamic exports.
mkdir -p "$JNILIBS_DST"
echo "Building ssh-vault-android (android-arm64, cdylib) -> $OUT_LIB"
(
    cd "$STAGE_DIR"
    "$BLOOD_BIN" pkg lock
    "$BLOOD_BIN" build ssh-vault-android \
        --emit cdylib \
        --target android-arm64 \
        -o "$OUT_LIB"
)

LLVM_NM="$(find "$NDK_DIR/toolchains/llvm/prebuilt" -maxdepth 3 -name llvm-nm -type f 2>/dev/null | head -n 1 || true)"
if [[ -n "$LLVM_NM" ]]; then
    echo "Verifying exported dynamic symbols in $OUT_LIB:"
    EXPORTS="$("$LLVM_NM" -D --defined-only "$OUT_LIB")"
    for sym in \
        JNI_OnLoad \
        blood_android_open \
        blood_android_close \
        blood_android_event \
        blood_android_editor \
        blood_android_reader \
        blood_android_snapshot \
        blood_android_set_system_theme \
        blood_android_is_dark \
        blood_android_view_handle \
        blood_vault_poll_action \
        blood_vault_load_envelope
    do
        if ! grep -Eq "[[:space:]]${sym}$" <<< "$EXPORTS"; then
            echo "error: missing required export '${sym}' in $OUT_LIB" >&2
            exit 1
        fi
    done
    echo "All 12 required JNI / BloodView / Vault symbols verified."
fi

echo "Installed $OUT_LIB"
