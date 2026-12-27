# PocketDock

A non-rooted, sideloadable Android application (Kotlin + Jetpack Compose + Material 3) for hosting **Docker and Docker Compose** services (PocketBase, Node.js, Redis, PostgreSQL, Supabase Lite, Caddy, Cloudflare Tunnel, Tailscale, and arbitrary `docker-compose.yml` stacks) persistently in the background on ARM64 Android 10+ devices.

## Architecture

Stock Android GKI kernels disable `CONFIG_USER_NS` and restrict cgroups/overlayfs, so PocketDock embeds a lightweight **QEMU `aarch64` VM running Alpine Linux** with a real Linux kernel, `dockerd`, `docker compose v2`, and a **6.2 MB zero-dependency Go control agent** (`pocketdock-agent`).

- **No root required, no Termux required.**
- **Always active in background:** `DockerHostService` (`foregroundServiceType="specialUse"`), WakeLock/WifiLock policies, thermal monitoring, crash recovery with exponential backoff, and graceful Android 15+ `BOOT_COMPLETED` handling.
- **Live port forwarding without VM restart:** Uses QEMU Machine Protocol (`QmpClient`) over a Unix socket for dynamic `hostfwd_add`/`hostfwd_remove`, defaulting to `127.0.0.1` with explicit warning confirmation before binding to LAN (`0.0.0.0`).
- **Secure by default:** Internal control API (`127.0.0.1:7080`) is never exposed to LAN and requires a per-install CSPRNG UUID Bearer token injected via kernel cmdline (`pocketdock_token=...`). Ingress/DB secrets are stored in Android Keystore (`EncryptedSharedPreferences`).
- **UI inspired by [Droidspaces-OSS](https://github.com/ravindu644/Droidspaces-OSS):** Status card with mode pills, Device Diagnostics, live operation output modals, AMOLED Black + accent palettes, and auto-boot priority ordering for stacks.

## Build & Package

### 1. Build & test the Go guest agent
```bash
cd guest-agent
go test -v -race ./...
cd ..
./scripts/build_agent.sh
```

### 2. Populate guest VM assets & QEMU ARM64 binaries
To run the live VM on a physical ARM64 Android device, stage the Alpine base image and QEMU binaries before assembling the APK:
```bash
# Builds app/src/main/assets/vm/{base.qcow2.gz,vmlinuz,initramfs,manifest.json}
./scripts/build_alpine_base.sh

# Stages app/src/main/jniLibs/arm64-v8a/libqemu-system-aarch64.so + runtime libs
./scripts/fetch_qemu_android.sh /path/to/qemu-android-arm64.tar.gz
# (or build from source with NDK for GPLv2 compliance: ./scripts/build_qemu_android.sh)
```

### 3. Test & build the Android APK
```bash
gradle testDebugUnitTest assembleDebug
# Output: app/build/outputs/apk/debug/app-debug.apk
```

## Licensing Note
QEMU is licensed under GPLv2 and executed as an isolated OS process (`libqemu-system-aarch64.so` in `nativeLibraryDir`). Include the QEMU license text and source offer when redistributing bundled binaries.
