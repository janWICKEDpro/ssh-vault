#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
BLOOD_DIR="${BLOOD_DIR:-$(cd "${ROOT_DIR}/.." && pwd)/blood}"
OUT_DIR="${ROOT_DIR}/build/ios"
IOS_DIR="${ROOT_DIR}/platform/ios"
VENDOR_DIR="${IOS_DIR}/VendorBloodUI"
TARGET="ios-arm64"
SKIP_BLOOD=0

usage() {
    cat <<'EOF'
Usage: scripts/build-ios.sh [options]

Builds `libssh_vault_ios.a` from `apps/ssh-vault-ios`, vendors Blood's Metal UI
renderer (`pkg/ui/mac/metal_mac.m` and headers) into `platform/ios/VendorBloodUI/`,
and generates `platform/ios/SshVault.xcodeproj` when `xcodegen` is installed.

Options:
  --sim              Build for Apple Silicon iOS Simulator (`ios-sim-arm64`)
  --device           Build for iOS arm64 devices (`ios-arm64`, default)
  --blood-dir DIR    Path to the `anomalyco/blood` checkout (default: $BLOOD_DIR or ../blood)
  --skip-blood       Skip `blood build` and only sync VendorBloodUI + xcodegen
  -h, --help         Show this help message
EOF
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --sim)
            TARGET="ios-sim-arm64"
            shift
            ;;
        --device)
            TARGET="ios-arm64"
            shift
            ;;
        --blood-dir)
            if [[ $# -lt 2 ]]; then
                echo "error: --blood-dir requires a path argument" >&2
                exit 2
            fi
            BLOOD_DIR="$2"
            shift 2
            ;;
        --skip-blood)
            SKIP_BLOOD=1
            shift
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            echo "error: unknown option: $1" >&2
            usage >&2
            exit 2
            ;;
    esac
done

if [[ "${SKIP_BLOOD}" -eq 0 ]]; then
    if ! command -v blood >/dev/null 2>&1; then
        echo "error: 'blood' CLI not found on PATH. Install Blood 0.0.23 or pass --skip-blood." >&2
        exit 1
    fi
    mkdir -p "${OUT_DIR}"
    echo "==> Building libssh_vault_ios.a (target: ${TARGET})"
    (
        cd "${ROOT_DIR}"
        blood build ssh-vault-ios --emit staticlib --target "${TARGET}" -o "${OUT_DIR}/libssh_vault_ios.a"
    )
fi

if [[ ! -f "${BLOOD_DIR}/pkg/ui/mac/metal_mac.m" ]]; then
    echo "error: could not find ${BLOOD_DIR}/pkg/ui/mac/metal_mac.m" >&2
    echo "       Set BLOOD_DIR=/path/to/blood or pass --blood-dir DIR." >&2
    exit 1
fi

echo "==> Syncing Blood UI Metal renderer & headers from ${BLOOD_DIR}/pkg/ui"
rm -rf "${VENDOR_DIR}"
mkdir -p "${VENDOR_DIR}/mac"

for hdr in ui_clips.h ui_host_abi.h ui_host_abi_gen.h; do
    cp "${BLOOD_DIR}/pkg/ui/${hdr}" "${VENDOR_DIR}/${hdr}"
done

for src in metal_mac.m ui_abi.h ui_types.h shaders_msl.h ui_types.metal.inc shaders.metal.inc; do
    cp "${BLOOD_DIR}/pkg/ui/mac/${src}" "${VENDOR_DIR}/mac/${src}"
done

if command -v xcodegen >/dev/null 2>&1; then
    echo "==> Generating Xcode project via xcodegen"
    (
        cd "${IOS_DIR}"
        xcodegen generate
    )
else
    echo "note: xcodegen not installed; run 'brew install xcodegen && (cd platform/ios && xcodegen generate)' on macOS."
fi

echo "==> iOS build staging complete"
echo "    Staticlib : ${OUT_DIR}/libssh_vault_ios.a (${TARGET})"
echo "    Vendor UI : ${VENDOR_DIR}"
