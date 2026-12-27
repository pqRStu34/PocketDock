#!/usr/bin/env bash
set -euo pipefail

# Documents and automates building QEMU (GPLv2) for Android ARM64 (API 29+)
# using the Android NDK toolchain so PocketDock ships with full source compliance.
#
# Requirements:
#   - ANDROID_NDK_HOME pointing to NDK r26+ (linux-x86_64)
#   - Cross-built dependencies in PREFIX (glib, libffi, pixman, zlib, libslirp, gnutls/optional)
#   - meson, ninja, python3, pkg-config, git

QEMU_VERSION="${QEMU_VERSION:-v9.2.0}"
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
BUILD_DIR="${ROOT_DIR}/build/qemu-android"
PREFIX="${PREFIX:-${BUILD_DIR}/sysroot}"
API_LEVEL="${API_LEVEL:-29}"

if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
  echo "ERROR: set ANDROID_NDK_HOME (e.g. /opt/android-sdk/ndk/27.0.12077973)" >&2
  exit 1
fi

TOOLCHAIN="${ANDROID_NDK_HOME}/toolchains/llvm/prebuilt/linux-x86_64"
CC="${TOOLCHAIN}/bin/aarch64-linux-android${API_LEVEL}-clang"
CXX="${TOOLCHAIN}/bin/aarch64-linux-android${API_LEVEL}-clang++"

mkdir -p "${BUILD_DIR}" "${PREFIX}"

if [[ ! -d "${BUILD_DIR}/qemu" ]]; then
  git clone --depth 1 --branch "${QEMU_VERSION}" https://gitlab.com/qemu-project/qemu.git "${BUILD_DIR}/qemu"
fi

cat > "${BUILD_DIR}/cross-arm64.ini" <<EOF
[binaries]
c = '${CC}'
cpp = '${CXX}'
ar = '${TOOLCHAIN}/bin/llvm-ar'
strip = '${TOOLCHAIN}/bin/llvm-strip'
pkg-config = 'pkg-config'

[host_machine]
system = 'android'
cpu_family = 'aarch64'
cpu = 'aarch64'
endian = 'little'
EOF

echo "NOTE: Ensure glib, libffi, pixman, zlib, and libslirp are cross-compiled into ${PREFIX}"
echo "before running configure below."

(
  cd "${BUILD_DIR}/qemu"
  mkdir -p build && cd build
  PKG_CONFIG_LIBDIR="${PREFIX}/lib/pkgconfig" \
  ../configure \
    --target-list=aarch64-softmmu \
    --cross-prefix="${TOOLCHAIN}/bin/llvm-" \
    --cc="${CC}" \
    --cxx="${CXX}" \
    --enable-slirp \
    --enable-tcg \
    --disable-kvm \
    --disable-gtk \
    --disable-sdl \
    --disable-vnc \
    --disable-spice \
    --disable-audio \
    --disable-tools \
    --disable-docs \
    --extra-cflags="-I${PREFIX}/include -fPIC" \
    --extra-ldflags="-L${PREFIX}/lib -Wl,-rpath,'\$\$ORIGIN'"
  ninja qemu-system-aarch64
  cp qemu-system-aarch64 "${ROOT_DIR}/app/src/main/jniLibs/arm64-v8a/libqemu-system-aarch64.so"
)

echo "Built libqemu-system-aarch64.so successfully."
echo "Remember to copy runtime .so dependencies from ${PREFIX}/lib into app/src/main/jniLibs/arm64-v8a/."
