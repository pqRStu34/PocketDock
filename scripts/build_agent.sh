#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
AGENT_DIR="${ROOT_DIR}/guest-agent"
OUT_DIR="${AGENT_DIR}/dist"
mkdir -p "${OUT_DIR}"

echo "Building pocketdock-agent (linux/arm64 static)..."
(
  cd "${AGENT_DIR}"
  CGO_ENABLED=0 GOOS=linux GOARCH=arm64 go build -trimpath -ldflags="-s -w" \
    -o "${OUT_DIR}/pocketdock-agent-arm64" ./cmd/pocketdock-agent
)

echo "Building pocketdock-agent (linux/amd64 static, for local testing)..."
(
  cd "${AGENT_DIR}"
  CGO_ENABLED=0 GOOS=linux GOARCH=amd64 go build -trimpath -ldflags="-s -w" \
    -o "${OUT_DIR}/pocketdock-agent-amd64" ./cmd/pocketdock-agent
)

ls -lh "${OUT_DIR}"
