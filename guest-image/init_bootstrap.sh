#!/bin/sh
set -eu

# Runs inside Alpine Linux ARM64 guest on first boot (or idempotently via OpenRC).
mkdir -p /var/lib/pocketdock/stacks /etc/docker /var/lib/docker

if [ -f /etc/pocketdock/resolv.conf.template ]; then
    cp /etc/pocketdock/resolv.conf.template /etc/resolv.conf
fi

# Use overlay2 when the guest kernel supports it; otherwise fall back to vfs so dockerd boots cleanly.
if [ ! -f /etc/docker/daemon.json ]; then
    DRIVER="vfs"
    if grep -q overlay /proc/filesystems 2>/dev/null || modprobe overlay 2>/dev/null; then
        DRIVER="overlay2"
    fi
    cat > /etc/docker/daemon.json <<EOF
{
  "storage-driver": "${DRIVER}",
  "log-driver": "json-file",
  "log-opts": {
    "max-size": "10m",
    "max-file": "3"
  },
  "dns": ["8.8.8.8", "1.1.1.1"]
}
EOF
fi

# Ensure docker group exists for OpenRC /etc/init.d/docker checkpath.
if ! grep -q '^docker:' /etc/group 2>/dev/null; then
    addgroup -S docker 2>/dev/null || echo 'docker:x:101:root' >> /etc/group
fi

# Load overlay filesystem module if available so dockerd picks overlay2.
modprobe overlay 2>/dev/null || true

# Enable persistent dockerd + pocketdock-agent services via OpenRC.
if command -v rc-update >/dev/null 2>&1; then
    rc-update add cgroups sysinit 2>/dev/null || true
    rc-update add docker default 2>/dev/null || true
    rc-update add pocketdock-agent default 2>/dev/null || true
fi

if command -v rc-service >/dev/null 2>&1; then
    rc-service docker status >/dev/null 2>&1 || rc-service docker start || true
    rc-service pocketdock-agent status >/dev/null 2>&1 || rc-service pocketdock-agent start || true
fi

# Ensure a shared bridge network exists for Caddy / Supabase Lite / app templates.
if command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1; then
    docker network inspect pocketdock_net >/dev/null 2>&1 || docker network create pocketdock_net >/dev/null 2>&1 || true
fi
