#!/usr/bin/env python3
"""
Downloads official Termux (Bionic /system/bin/linker64) qemu-system-aarch64-headless
and its exact runtime DT_NEEDED shared library closure into app/src/main/jniLibs/arm64-v8a/.

Zero root required. Works on x86_64 Linux (e.g., Hugging Face Docker Space or dev machine).
"""

import gzip
import os
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.request
from pathlib import Path

TERMUX_BASE = "https://packages.termux.dev/apt/termux-main"
PACKAGES_URL = f"{TERMUX_BASE}/dists/stable/main/binary-aarch64/Packages.gz"
ROOT_PKG = "qemu-system-aarch64-headless"

# Libraries always provided by Android OS (never bundle these).
ANDROID_SYSTEM_LIBS = {
    "libc.so",
    "libm.so",
    "libdl.so",
    "liblog.so",
    "libandroid.so",
    "libEGL.so",
    "libGLESv1_CM.so",
    "libGLESv2.so",
    "libGLESv3.so",
    "libvulkan.so",
    "libOpenSLES.so",
    "libmediandk.so",
    "libaaudio.so",
    "libcamera2ndk.so",
    "libjnigraphics.so",
    "libnativewindow.so",
    "libsync.so",
    "ld-android.so",
}

SKIP_PKGS = {
    "python",
    "qemu-common",
    "ca-certificates",
    "resolv-conf",
    "xorgproto",
    "xorg-util-macros",
    "libspice-protocol",
}


def download(url: str, dest: Path) -> None:
    req = urllib.request.Request(url, headers={"User-Agent": "PocketDock-Builder/1.0"})
    with urllib.request.urlopen(req, timeout=60) as resp, open(dest, "wb") as out:
        shutil.copyfileobj(resp, out)


def parse_packages_index() -> dict[str, dict[str, str]]:
    print(f"Fetching Termux Packages.gz...")
    raw = urllib.request.urlopen(
        urllib.request.Request(PACKAGES_URL, headers={"User-Agent": "PocketDock-Builder/1.0"}),
        timeout=60,
    ).read()
    text = gzip.decompress(raw).decode("utf-8", errors="replace")
    pkgs: dict[str, dict[str, str]] = {}
    for stanza in text.split("\n\n"):
        info: dict[str, str] = {}
        for line in stanza.splitlines():
            if ": " in line:
                k, v = line.split(": ", 1)
                info[k] = v
        if "Package" in info:
            pkgs[info["Package"]] = info
    return pkgs


def resolve_deps(pkgs: dict[str, dict[str, str]], root: str) -> list[str]:
    seen: set[str] = set()
    queue = [root]
    order: list[str] = []
    while queue:
        p = queue.pop(0)
        if p in seen or p not in pkgs or p in SKIP_PKGS:
            continue
        seen.add(p)
        order.append(p)
        for dep in pkgs[p].get("Depends", "").split(","):
            dep = dep.strip().split("|")[0].strip()
            dep = re.split(r"[\s(]", dep)[0].strip()
            if dep and dep not in seen and dep not in SKIP_PKGS:
                queue.append(dep)
    return order


def read_needed(elf_path: Path) -> list[str]:
    out = subprocess.check_output(["readelf", "-d", str(elf_path)], text=True, stderr=subprocess.DEVNULL)
    return re.findall(r"\(NEEDED\)\s+Shared library: \[([^\]]+)\]", out)


def read_interp(elf_path: Path) -> str:
    try:
        out = subprocess.check_output(["readelf", "-l", str(elf_path)], text=True, stderr=subprocess.DEVNULL)
        m = re.search(r"Requesting program interpreter: ([^\]]+)\]", out)
        return m.group(1) if m else ""
    except Exception:
        return ""


def main() -> None:
    repo_root = Path(__file__).resolve().parent.parent
    out_dir = Path(sys.argv[1]) if len(sys.argv) > 1 else repo_root / "app/src/main/jniLibs/arm64-v8a"
    out_dir.mkdir(parents=True, exist_ok=True)
    has_patchelf = shutil.which("patchelf") is not None

    pkgs = parse_packages_index()
    if ROOT_PKG not in pkgs:
        raise SystemExit(f"ERROR: {ROOT_PKG} not found in Termux index")

    dep_list = resolve_deps(pkgs, ROOT_PKG)
    print(f"Downloading & extracting {len(dep_list)} Termux aarch64 packages...")

    with tempfile.TemporaryDirectory(prefix="pocketdock-qemu-") as td:
        tmp = Path(td)
        extract_root = tmp / "root"
        extract_root.mkdir()
        deb_dir = tmp / "debs"
        deb_dir.mkdir()

        for pkg in dep_list:
            filename = pkgs[pkg].get("Filename", "")
            if not filename:
                continue
            deb_path = deb_dir / Path(filename).name
            download(f"{TERMUX_BASE}/{filename}", deb_path)
            subprocess.check_call(["dpkg-deb", "-x", str(deb_path), str(extract_root)])

        usr_prefix = extract_root / "data/data/com.termux/files/usr"
        qemu_bin = usr_prefix / "bin/qemu-system-aarch64"
        lib_dir = usr_prefix / "lib"

        if not qemu_bin.exists():
            raise SystemExit(f"ERROR: {qemu_bin} not found after extraction")

        interp = read_interp(qemu_bin)
        print(f"qemu-system-aarch64 ELF interpreter: {interp}")
        if interp != "/system/bin/linker64":
            raise SystemExit(f"ERROR: expected Android Bionic linker64, got {interp!r}")

        # Build index of available .so files in Termux lib dir (including symlinks).
        available_libs: dict[str, Path] = {}
        for entry in lib_dir.iterdir():
            if ".so" in entry.name:
                available_libs[entry.name] = entry
        # Also include subdirectories if any (e.g. pulseaudio/)
        for sub in lib_dir.glob("*/*.so*"):
            available_libs.setdefault(sub.name, sub)

        # Walk exact DT_NEEDED closure starting from qemu-system-aarch64
        needed_queue = read_needed(qemu_bin)
        copied: dict[str, Path] = {}
        missing: set[str] = set()

        while needed_queue:
            soname = needed_queue.pop(0)
            if soname in copied or soname in ANDROID_SYSTEM_LIBS:
                continue
            src = available_libs.get(soname)
            if src is None:
                missing.add(soname)
                continue
            # Follow symlink to real file, store under the exact soname requested by DT_NEEDED.
            real = src.resolve() if src.is_symlink() else src
            if not real.exists():
                missing.add(soname)
                continue
            copied[soname] = real
            for child in read_needed(real):
                if child not in copied and child not in ANDROID_SYSTEM_LIBS:
                    needed_queue.append(child)

        def android_so_name(soname: str) -> str:
            if soname.startswith("lib") and soname.endswith(".so"):
                return soname
            if ".so." in soname:
                stem, ver = soname.split(".so.", 1)
                return f"{stem}.{ver}.so"
            return f"{soname}.so"

        rename_map: dict[str, str] = {}
        used_names: set[str] = {"libqemu-system-aarch64.so"}
        for soname in sorted(copied.keys()):
            target_name = android_so_name(soname)
            if target_name in used_names:
                raise SystemExit(f"ERROR: filename collision after Android rename: {soname} -> {target_name}")
            used_names.add(target_name)
            if target_name != soname:
                rename_map[soname] = target_name

        if rename_map and not has_patchelf:
            raise SystemExit(
                f"ERROR: patchelf is required to rewrite {len(rename_map)} versioned sonames for Android jniLibs/: "
                f"{sorted(rename_map.keys())}"
            )

        # Clear any stale staged libs in output dir before writing fresh closure.
        for old in out_dir.iterdir():
            if old.is_file() and ".so" in old.name:
                old.unlink()

        # Copy qemu binary as libqemu-system-aarch64.so (Android PackageManager requires lib*.so)
        dst_qemu = out_dir / "libqemu-system-aarch64.so"
        shutil.copy2(qemu_bin, dst_qemu)
        dst_qemu.chmod(0o755)
        staged_files: list[Path] = [dst_qemu]

        for soname, real_path in sorted(copied.items()):
            dst_name = rename_map.get(soname, soname)
            dst = out_dir / dst_name
            shutil.copy2(real_path, dst)
            dst.chmod(0o755)
            staged_files.append(dst)

        if has_patchelf:
            # Strip Termux RUNPATH and rewrite versioned SONAME / DT_NEEDED entries.
            for elf in staged_files:
                subprocess.call(["patchelf", "--remove-rpath", str(elf)], stderr=subprocess.DEVNULL)
                # Update own SONAME if this file was renamed.
                for orig, new in rename_map.items():
                    if elf.name == new:
                        subprocess.check_call(["patchelf", "--set-soname", new, str(elf)])
                        break
                needed_now = read_needed(elf)
                replace_args: list[str] = []
                for dep in needed_now:
                    if dep in rename_map:
                        replace_args.extend(["--replace-needed", dep, rename_map[dep]])
                if replace_args:
                    subprocess.check_call(["patchelf", *replace_args, str(elf)])

        # Strict post-stage verification: every file must match lib*.so and every DT_NEEDED must resolve.
        staged_names = {p.name for p in staged_files}
        bad_names = sorted(n for n in staged_names if not (n.startswith("lib") and n.endswith(".so")))
        unresolved: list[tuple[str, str]] = []
        total_bytes = 0
        for elf in staged_files:
            total_bytes += elf.stat().st_size
            for dep in read_needed(elf):
                if dep not in staged_names and dep not in ANDROID_SYSTEM_LIBS:
                    unresolved.append((elf.name, dep))

        print(
            f"Staged libqemu-system-aarch64.so + {len(copied)} shared libs "
            f"({total_bytes / (1024*1024):.1f} MB total, {len(rename_map)} versioned sonames rewritten) -> {out_dir}"
        )
        if bad_names:
            raise SystemExit(f"ERROR: non-Android lib*.so filenames remain: {bad_names}")
        if missing or unresolved:
            raise SystemExit(f"ERROR: unresolved DT_NEEDED libs: initial={sorted(missing)} final={sorted(unresolved)}")


if __name__ == "__main__":
    main()
