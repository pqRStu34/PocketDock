#!/usr/bin/env bash
set -euo pipefail

# Builds PocketDock's Alpine Linux ARM64 guest image bundle:
#   app/src/main/assets/vm/base.qcow2.gz
#   app/src/main/assets/vm/vmlinuz
#   app/src/main/assets/vm/initramfs
#   app/src/main/assets/vm/manifest.json
#
# Requires: docker (with buildx/binfmt for arm64), qemu-img, e2fsprogs (mke2fs), gzip, sha256sum.

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ASSETS_DIR="${ROOT_DIR}/app/src/main/assets/vm"
WORK_DIR="${ROOT_DIR}/build/alpine-image"
ALPINE_VERSION="${ALPINE_VERSION:-3.21}"
DISK_SIZE_GB="${DISK_SIZE_GB:-16}"

mkdir -p "${ASSETS_DIR}" "${WORK_DIR}"

"${ROOT_DIR}/scripts/build_agent.sh"

for tool in docker qemu-img mke2fs gzip sha256sum; do
  if ! command -v "${tool}" >/dev/null 2>&1; then
    echo "ERROR: required tool '${tool}' not found in PATH." >&2
    exit 1
  fi
done

echo "Creating Alpine ${ALPINE_VERSION} ARM64 rootfs with Docker, Compose & pocketdock-agent..."
ROOTFS_TAR="${WORK_DIR}/rootfs.tar"
CONTAINER_ID="$(docker create --platform linux/arm64 "alpine:${ALPINE_VERSION}" sh -c "
  set -eu
  apk update
  apk add --no-cache linux-virt openrc docker docker-cli-compose iproute2 ca-certificates util-linux tzdata curl
  mkdir -p /etc/pocketdock /var/lib/pocketdock/stacks /etc/docker
  sed -i 's/^#ttyAMA0/ttyAMA0/' /etc/inittab || true
  passwd -d root
")"

docker start -a "${CONTAINER_ID}"
docker cp "${ROOT_DIR}/guest-agent/dist/pocketdock-agent-arm64" "${CONTAINER_ID}:/usr/local/bin/pocketdock-agent"
docker cp "${ROOT_DIR}/guest-image/pocketdock-agent.initd" "${CONTAINER_ID}:/etc/init.d/pocketdock-agent"
docker cp "${ROOT_DIR}/guest-image/init_bootstrap.sh" "${CONTAINER_ID}:/usr/local/bin/pocketdock-bootstrap.sh"
docker cp "${ROOT_DIR}/guest-image/etc/resolv.conf.template" "${CONTAINER_ID}:/etc/pocketdock/resolv.conf.template"

docker exec "${CONTAINER_ID}" sh -c "
  chmod +x /usr/local/bin/pocketdock-agent /etc/init.d/pocketdock-agent /usr/local/bin/pocketdock-bootstrap.sh
  /usr/local/bin/pocketdock-bootstrap.sh
  cp /etc/pocketdock/resolv.conf.template /etc/resolv.conf
"

docker export "${CONTAINER_ID}" -o "${ROOTFS_TAR}"
docker rm -f "${CONTAINER_ID}" >/dev/null

echo "Extracting rootfs and building ${DISK_SIZE_GB}G sparse ext4 -> qcow2..."
ROOTFS_DIR="${WORK_DIR}/rootfs"
rm -rf "${ROOTFS_DIR}" && mkdir -p "${ROOTFS_DIR}"
tar -xf "${ROOTFS_TAR}" -C "${ROOTFS_DIR}"

cp "${ROOTFS_DIR}/boot/vmlinuz-virt" "${ASSETS_DIR}/vmlinuz"
cp "${ROOTFS_DIR}/boot/initramfs-virt" "${ASSETS_DIR}/initramfs"

RAW_IMG="${WORK_DIR}/base.ext4"
rm -f "${RAW_IMG}"
truncate -s "${DISK_SIZE_GB}G" "${RAW_IMG}"
mke2fs -t ext4 -L pocketdock-root -d "${ROOTFS_DIR}" "${RAW_IMG}"

qemu-img convert -c -f raw -O qcow2 "${RAW_IMG}" "${WORK_DIR}/base.qcow2"
gzip -9 -c "${WORK_DIR}/base.qcow2" > "${ASSETS_DIR}/base.qcow2.gz"

BASE_SHA="$(sha256sum "${ASSETS_DIR}/base.qcow2.gz" | awk '{print $1}')"
KERNEL_SHA="$(sha256sum "${ASSETS_DIR}/vmlinuz" | awk '{print $1}')"
INITRD_SHA="$(sha256sum "${ASSETS_DIR}/initramfs" | awk '{print $1}')"

cat > "${ASSETS_DIR}/manifest.json" <<EOF
{
  "version": "1.0.0",
  "alpineVersion": "${ALPINE_VERSION}",
  "arch": "aarch64",
  "virtualSizeGb": ${DISK_SIZE_GB},
  "files": {
    "base.qcow2.gz": "${BASE_SHA}",
    "vmlinuz": "${KERNEL_SHA}",
    "initramfs": "${INITRD_SHA}"
  }
}
EOF

echo "Done! VM assets written to ${ASSETS_DIR}"
ls -lh "${ASSETS_DIR}"
