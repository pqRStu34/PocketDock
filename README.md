# PocketDock

A lean, non-rooted, sideloadable Android application (Kotlin + Jetpack Compose + Material 3) for hosting **Docker and Docker Compose** services persistently in the background on ARM64 Android devices.

## Independent Runtime Model (Termux-style `targetSdk = 28`)

Like [termux/termux-app](https://github.com/termux/termux-app), PocketDock targets API 28 (sideload-only; still installable on Android 10–16, whose install floor is API 24) so dependencies **do not have to be compiled into the APK** and can be downloaded, verified, extracted, and updated independently inside `filesDir/runtime/`:

- **Terminal works even when the VM host is stopped.** Open the **Terminal** tab → **Host Shell** runs `/system/bin/sh` with `PREFIX=$filesDir/runtime`, `PATH`, and `LD_LIBRARY_PATH`, plus built-in `pocketdock` commands:
  ```text
  pocketdock status                         # Show installed runtime & paths
  pocketdock download qemu <url> [sha256]   # Download & extract QEMU ARM64 bundle
  pocketdock download image <url> [sha256]  # Download & extract Alpine VM bundle
  pocketdock download file <url> <name>     # Download any file into $HOME
  pocketdock extract <archive> [dest]       # Extract .tar.gz / .tgz / .tar / .gz
  pocketdock verify <file> <sha256>         # Verify SHA-256 checksum
  pocketdock update-check <manifest-url>    # Compare remote manifest vs local
  pocketdock clean                          # Free cached archives (keeps user.qcow2)
  pocketdock start | stop | restart         # Control the VM host engine
  ```
- Updating QEMU or the Alpine base image **preserves `filesDir/vm/user.qcow2`** (your pulled images, containers, and volumes stay intact).
- Optional build-time bundling under `app/src/main/jniLibs/arm64-v8a/` and `app/src/main/assets/vm/` is still supported as a fallback.

## Architecture

- **Android App (4 tabs: `Home`, `Containers`, `Stacks`, `Terminal` + `Settings`):** Compact Material 3 dark/AMOLED UI with device diagnostics, persistent `DockerHostService` (`specialUse`), WakeLock/WifiLock policies, thermal guard, and live operation logs.
- **Guest Control Agent (`guest-agent/`):** Zero-dependency Go 1.24 static binary (`6.2 MB` ARM64) communicating over `127.0.0.1:7080` with a per-install Bearer token injected via `/proc/cmdline`.
- **Dynamic Port Forwarding:** QEMU Machine Protocol (`QmpClient`) adds/removes `127.0.0.1` or `0.0.0.0` (with warning confirmation) port rules live without restarting the VM.
- **Arbitrary Docker & Compose:** Pull/run any ARM64 container image or import/edit any `docker-compose.yml` + `.env` stack.

## Build & Test

```bash
# Go guest agent
cd guest-agent && go test -v -race ./... && cd ..
./scripts/build_agent.sh

# Android APK
gradle testDebugUnitTest assembleDebug
# Output: app/build/outputs/apk/debug/app-debug.apk
```
