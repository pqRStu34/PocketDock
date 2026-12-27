# PocketDock

A lean, non-rooted Android application (Kotlin + Jetpack Compose + Material 3) for hosting **Docker and Docker Compose** services persistently in the background on **Android 13+ (API 33+)** ARM64 devices.

## Highlights

- **Android 13+ (`minSdk = 33`, `targetSdk = 35`):** Clean modern targeting (avoids Google Play Protect's `targetSdk <= 28` warning) and supports Android 13's 1-tap **Quick Settings Tile** (`PocketDockTileService`) next to Wi-Fi / Bluetooth.
- **Minimal silent service notification:** Primary toggle lives in the Quick Settings shade; the required foreground-service notification uses `IMPORTANCE_MIN` / silent mode.
- **Sharp slightly-curved-square UI:** `4.dp` / `6.dp` / `8.dp` corners across all cards, badges, buttons, and keycaps, crisp `1.dp` hairline borders, `dynamicColor = false` default, and 4 accent palettes (plus AMOLED Pure Black).
- **Git Bash-style color-coded Terminal:** Real ANSI SGR color parser, `pocketdock@android HOST ~` prompt, aligned key-value `status` and `help` output, command history (`↑`/`↓`), and always usable even when the VM host is stopped (`Host Shell`).
- **Dynamic QMP Port Forwarding:** Exposes container ports on `127.0.0.1` or `0.0.0.0` (with confirmation dialog) live without restarting the VM.

## Runtime Setup

Under Android 10–16 SELinux (`targetSdk = 35`), QEMU's executable binary must be packaged in `app/src/main/jniLibs/arm64-v8a/` at build time, while the Alpine VM image (`vmlinuz`, `initramfs`, `base.qcow2`) can be downloaded or updated independently right inside the built-in **Terminal**:

```text
pocketdock status                  # Show runtime & disk paths
pocketdock download image <url>    # Download Alpine VM image (preserves user.qcow2)
pocketdock download file <url>     # Save file into $HOME
pocketdock extract <archive>       # Unpack tar.gz / tgz / gz
pocketdock verify <file> <sha>     # Check SHA-256 checksum
pocketdock update-check <url>      # Compare remote manifest
pocketdock clean                   # Remove cached archives
pocketdock start | stop | restart  # Control VM host engine
```

## Build & Test

```bash
# Go guest agent
cd guest-agent && go test -v -race ./... && cd ..
./scripts/build_agent.sh

# Android APK
gradle testDebugUnitTest assembleDebug
# Output: app/build/outputs/apk/debug/app-debug.apk
```
