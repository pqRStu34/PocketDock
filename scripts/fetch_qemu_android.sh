#!/usr/bin/env bash
set -euo pipefail

# Stages prebuilt Android ARM64 QEMU binaries and shared libraries into:
#   app/src/main/jniLibs/arm64-v8a/
#
# Expected archive contents:
#   libqemu-system-aarch64.so
#   libglib-2.0.so*, libgthread-2.0.so*, libintl.so*, libz.so*, libffi.so*,
#   libpixman-1.so*, libslirp.so*, libgnutls.so*, etc.
#
# Usage:
#   QEMU_BUNDLE_URL="https://example.com/qemu-android-arm64.tar.gz" \
#   QEMU_BUNDLE_SHA256="<expected-sha256>" \
#   ./scripts/fetch_qemu_android.sh
#
# Or pass a local tarball:
#   ./scripts/fetch_qemu_android.sh /path/to/qemu-android-arm64.tar.gz

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JNI_DIR="${ROOT_DIR}/app/src/main/jniLibs/arm64-v8a"
TMP_DIR="$(mktemp -d)"
trap 'rm -rf "${TMP_DIR}"' EXIT

mkdir -p "${JNI_DIR}"

TARBALL="${1:-}"
if [[ -z "${TARBALL}" ]]; then
  if [[ -z "${QEMU_BUNDLE_URL:-}" ]]; then
    cat >&2 <<'EOF'
No local tarball or QEMU_BUNDLE_URL provided.
Provide either:
  1. ./scripts/fetch_qemu_android.sh /path/to/qemu-android-arm64.tar.gz
  2. QEMU_BUNDLE_URL=... QEMU_BUNDLE_SHA256=... ./scripts/fetch_qemu_android.sh
Or build QEMU from source for Android ARM64 using ./scripts/build_qemu_android.sh
EOF
    exit 1
  fi
  TARBALL="${TMP_DIR}/qemu-android-arm64.tar.gz"
  echo "Downloading ${QEMU_BUNDLE_URL}..."
  curl -fsSL -o "${TARBALL}" "${QEMU_BUNDLE_URL}"
  if [[ -n "${QEMU_BUNDLE_SHA256:-}" ]]; then
    ACTUAL_SHA="$(sha256sum "${TARBALL}" | awk '{print $1}')"
    if [[ "${ACTUAL_SHA}" != "${QEMU_BUNDLE_SHA256}" ]]; then
      echo "ERROR: SHA-256 mismatch! expected=${QEMU_BUNDLE_SHA256} actual=${ACTUAL_SHA}" >&2
      exit 1
    fi
  else
    echo "WARNING: QEMU_BUNDLE_SHA256 not set; skipping checksum verification." >&2
  fi
fi

tar -xzf "${TARBALL}" -C "${JNI_DIR}"
if [[ ! -f "${JNI_DIR}/libqemu-system-aarch64.so" ]]; then
  echo "ERROR: archive did not contain libqemu-system-aarch64.so" >&2
  exit 1
fi
chmod 755 "${JNI_DIR}"/*.so* 2>/dev/null || true
echo "Staged QEMU ARM64 libraries into ${JNI_DIR}:"
ls -lh "${JNI_DIR}"
