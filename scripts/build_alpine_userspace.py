#!/usr/bin/env python3
"""
Builds PocketDock's bootable Alpine Linux ARM64 VM image bundle WITHOUT root,
chroot, or Docker-in-Docker. Works cleanly inside Hugging Face Docker Spaces (UID 1000).

Outputs (into app/src/main/assets/vm/ by default):
  - vmlinuz
  - initramfs
  - base.qcow2.gz
  - manifest.json
"""

import gzip
import hashlib
import io
import json
import os
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import urllib.request
from pathlib import Path

ALPINE_VER = os.environ.get("ALPINE_VERSION", "3.21")
ALPINE_BASE = f"https://dl-cdn.alpinelinux.org/alpine/v{ALPINE_VER}"
RELEASES_BASE = f"{ALPINE_BASE}/releases/aarch64"
NETBOOT_BASE = f"{RELEASES_BASE}/netboot"
DISK_SIZE_GB = int(os.environ.get("DISK_SIZE_GB", "12"))

# Minimal pre-baked packages so Docker + Compose + pocketdock-agent work offline on first boot.
PREBAKED_PKGS = [
    "openrc",
    "busybox-mdev-openrc",
    "ca-certificates",
    "iproute2",
    "iptables",
    "util-linux",
    "curl",
    "linux-virt",
    "docker-engine",
    "docker-cli",
    "docker-cli-compose",
    "docker-openrc",
    "containerd",
    "containerd-openrc",
    "runc",
]


def download(url: str, dest: Path) -> None:
    req = urllib.request.Request(url, headers={"User-Agent": "PocketDock-Builder/1.0"})
    with urllib.request.urlopen(req, timeout=120) as resp, open(dest, "wb") as out:
        shutil.copyfileobj(resp, out)


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while chunk := f.read(64 * 1024):
            h.update(chunk)
    return h.hexdigest()


def find_minirootfs_file() -> str:
    raw = urllib.request.urlopen(f"{RELEASES_BASE}/latest-releases.yaml", timeout=30).read().decode("utf-8")
    in_mini = False
    for line in raw.splitlines():
        if "flavor: alpine-minirootfs" in line:
            in_mini = True
        elif in_mini and line.strip().startswith("file:"):
            return line.split(":", 1)[1].strip()
    raise RuntimeError("Could not locate alpine-minirootfs in latest-releases.yaml")


def parse_apkindex(repo_name: str) -> tuple[dict[str, dict[str, str]], dict[str, str]]:
    """Returns (pkg_map, provides_map) from Alpine APKINDEX.tar.gz."""
    url = f"{ALPINE_BASE}/{repo_name}/aarch64/APKINDEX.tar.gz"
    print(f"Fetching Alpine {repo_name} APKINDEX...")
    data = urllib.request.urlopen(url, timeout=60).read()
    pkg_map: dict[str, dict[str, str]] = {}
    provides: dict[str, str] = {}
    with tarfile.open(fileobj=io.BytesIO(data), mode="r:gz") as tf:
        idx = tf.extractfile("APKINDEX")
        assert idx is not None
        text = idx.read().decode("utf-8", errors="replace")
    for stanza in text.split("\n\n"):
        rec: dict[str, str] = {}
        for line in stanza.splitlines():
            if len(line) >= 2 and line[1] == ":":
                rec[line[0]] = line[2:]
        name = rec.get("P")
        if not name:
            continue
        rec["_repo"] = repo_name
        pkg_map[name] = rec
        provides[name] = name
        for prov in rec.get("p", "").split():
            p_name = re.split(r"[=<>~]", prov)[0]
            provides.setdefault(p_name, name)
    return pkg_map, provides


def resolve_apk_deps(
    pkg_map: dict[str, dict[str, str]],
    provides: dict[str, str],
    roots: list[str],
) -> list[str]:
    seen: set[str] = set()
    queue = list(roots)
    order: list[str] = []
    while queue:
        req = queue.pop(0)
        if req.startswith("!"):
            continue
        base_req = re.split(r"[=<>~]", req)[0]
        real = provides.get(base_req)
        if not real or real in seen or real not in pkg_map:
            continue
        seen.add(real)
        order.append(real)
        for dep in pkg_map[real].get("D", "").split():
            if not dep.startswith("!"):
                queue.append(dep)
    return order


def safe_join_root(base: Path, rel_name: str) -> Path | None:
    """Join a tar member path inside base lexically without following guest symlinks onto the host."""
    cleaned = rel_name.lstrip("/")
    while cleaned.startswith("./"):
        cleaned = cleaned[2:]
    if not cleaned:
        return None
    norm = os.path.normpath(os.path.join(str(base), cleaned))
    base_str = str(base)
    if norm != base_str and not norm.startswith(base_str + os.sep):
        return None
    return Path(norm)


def extract_apk_data(apk_path: Path, dest_dir: Path) -> None:
    """
    Alpine .apk v2 files are concatenated gzip streams: [optional sig], control, data.
    Skip control metadata (.PKGINFO, .SIGN*, .post-install, etc.) and safely extract data entries.
    """
    base = dest_dir.resolve()
    raw = apk_path.read_bytes()
    # Decompress concatenated gzip streams using gzip.GzipFile loop.
    bio = io.BytesIO(raw)
    streams: list[bytes] = []
    while bio.tell() < len(raw):
        start = bio.tell()
        if raw[start : start + 2] != b"\x1f\x8b":
            break
        try:
            with gzip.GzipFile(fileobj=bio, mode="rb") as gz:
                streams.append(gz.read())
        except Exception:
            break
    if not streams:
        return
    # The final gzip stream is always the data tarball.
    data_tar = streams[-1]
    with tarfile.open(fileobj=io.BytesIO(data_tar), mode="r:") as tf:
        for member in tf.getmembers():
            name = member.name.lstrip("/")
            while name.startswith("./"):
                name = name[2:]
            if (
                not name
                or name.startswith(".PKGINFO")
                or name.startswith(".SIGN")
                or name.startswith(".post-")
                or name.startswith(".pre-")
                or name.startswith(".trigger")
            ):
                continue
            target = safe_join_root(base, name)
            if target is None:
                continue
            if member.isdir():
                target.mkdir(parents=True, exist_ok=True)
            elif member.issym():
                target.parent.mkdir(parents=True, exist_ok=True)
                if target.exists() or target.is_symlink():
                    target.unlink()
                os.symlink(member.linkname, target)
            elif member.islnk():
                link_src = safe_join_root(base, member.linkname)
                if link_src is not None and link_src.exists():
                    target.parent.mkdir(parents=True, exist_ok=True)
                    if target.exists() or target.is_symlink():
                        target.unlink()
                    os.link(link_src, target)
            elif member.isfile():
                target.parent.mkdir(parents=True, exist_ok=True)
                if target.is_symlink():
                    target.unlink()
                src = tf.extractfile(member)
                if src is None:
                    continue
                with open(target, "wb") as out:
                    shutil.copyfileobj(src, out)
                try:
                    os.chmod(target, member.mode & 0o7777)
                except OSError:
                    pass


def safe_symlink(target_rel: str, link_path: Path) -> None:
    link_path.parent.mkdir(parents=True, exist_ok=True)
    if link_path.exists() or link_path.is_symlink():
        link_path.unlink()
    os.symlink(target_rel, link_path)


def find_mke2fs() -> str:
    found = shutil.which("mke2fs")
    if found:
        return found
    for cand in ("/sbin/mke2fs", "/usr/sbin/mke2fs", "/opt/android-sdk/platform-tools/mke2fs"):
        if os.path.isfile(cand) and os.access(cand, os.X_OK):
            return cand
    raise SystemExit("ERROR: mke2fs not found (install e2fsprogs).")


def cpio_newc_entry(name: str, mode: int, data: bytes, ino: int) -> bytes:
    """Encode one SVR4 portable newc cpio archive entry."""
    name_bytes = name.encode("utf-8") + b"\x00"
    header = (
        f"070701"
        f"{ino:08x}"
        f"{mode:08x}"
        f"{0:08x}"
        f"{0:08x}"
        f"{1:08x}"
        f"{0:08x}"
        f"{len(data):08x}"
        f"{0:08x}"
        f"{0:08x}"
        f"{0:08x}"
        f"{0:08x}"
        f"{len(name_bytes):08x}"
        f"{0:08x}"
    ).encode("ascii")
    out = header + name_bytes
    pad = (4 - (len(out) % 4)) % 4
    out += b"\x00" * pad
    out += data
    pad_d = (4 - (len(data) % 4)) % 4
    out += b"\x00" * pad_d
    return out


def read_module_raw(mod_path: Path) -> tuple[str, bytes]:
    """Return (basename_without_compression.ko, uncompressed_bytes)."""
    name = mod_path.name
    raw = mod_path.read_bytes()
    if name.endswith(".ko.gz"):
        return name[:-3], gzip.decompress(raw)
    if name.endswith(".ko.xz"):
        import lzma

        return name[:-3], lzma.decompress(raw)
    return name, raw


def build_initramfs(rootfs: Path, dest: Path) -> tuple[str, int]:
    """Build a minimal gzipped newc initramfs matching rootfs/lib/modules/<kver>."""
    mods_root = rootfs / "lib/modules"
    kvers = sorted(p.name for p in mods_root.iterdir() if p.is_dir()) if mods_root.exists() else []
    if not kvers:
        raise RuntimeError("No kernel modules found in rootfs/lib/modules (is linux-virt installed?)")
    kver = kvers[-1]
    mod_dir = mods_root / kver
    dep_file = mod_dir / "modules.dep"
    deps: dict[str, list[str]] = {}
    if dep_file.exists():
        for line in dep_file.read_text("utf-8").splitlines():
            if ":" in line:
                mod, reqs = line.split(":", 1)
                deps[mod.strip()] = [r.strip() for r in reqs.split() if r.strip()]

    # Load crypto softdeps (crc32c) before ext4; request_module() cannot run inside minimal initramfs.
    wanted_prefixes = (
        "crc32c_generic.",
        "libcrc32c.",
        "virtio_blk.",
        "virtio_pci.",
        "virtio_net.",
        "ext4.",
    )
    wanted: list[str] = []
    for pfx in wanted_prefixes:
        for k in sorted(deps.keys()):
            if Path(k).name.startswith(pfx):
                wanted.append(k)
    closure: list[str] = []
    seen: set[str] = set()

    def visit(m: str) -> None:
        if m in seen:
            return
        seen.add(m)
        for req in deps.get(m, []):
            visit(req)
        closure.append(m)

    for w in wanted:
        visit(w)

    busybox_path = rootfs / "bin/busybox"
    musl_path = rootfs / "lib/ld-musl-aarch64.so.1"
    if not busybox_path.exists() or not musl_path.exists():
        raise RuntimeError("busybox or ld-musl-aarch64.so.1 missing from Alpine rootfs")

    # Assemble cpio entries
    entries: list[bytes] = []
    ino = 1

    def add_dir(p: str, mode: int = 0o040755) -> None:
        nonlocal ino
        entries.append(cpio_newc_entry(p, mode, b"", ino))
        ino += 1

    def add_file(p: str, data: bytes, mode: int = 0o100644) -> None:
        nonlocal ino
        entries.append(cpio_newc_entry(p, mode, data, ino))
        ino += 1

    def add_sym(p: str, target: str) -> None:
        nonlocal ino
        entries.append(cpio_newc_entry(p, 0o120777, target.encode("utf-8"), ino))
        ino += 1

    for d in ("bin", "sbin", "lib", "modules", "proc", "sys", "dev", "newroot", "run"):
        add_dir(d)

    add_file("bin/busybox", busybox_path.read_bytes(), 0o100755)
    add_sym("bin/sh", "busybox")
    add_file("lib/ld-musl-aarch64.so.1", musl_path.read_bytes(), 0o100755)

    insmod_lines: list[str] = []
    loaded_names: set[str] = set()
    for rel_mod in closure:
        mod_file = mod_dir / rel_mod
        if not mod_file.exists():
            continue
        ko_name, ko_bytes = read_module_raw(mod_file)
        add_file(f"modules/{ko_name}", ko_bytes, 0o100644)
        loaded_names.add(ko_name)
        insmod_lines.append(
            f"insmod /modules/{ko_name} || echo '[pocketdock-initramfs] WARN: insmod {ko_name} failed'"
        )
    if "crc32c_generic.ko" not in loaded_names:
        raise RuntimeError("crc32c_generic.ko missing from linux-virt modules (required for ext4 root mount)")

    init_script = (
        "#!/bin/sh\n"
        "export PATH=/bin:/sbin\n"
        "/bin/busybox --install -s /bin\n"
        "mount -t proc proc /proc\n"
        "mount -t sysfs sysfs /sys\n"
        "mount -t devtmpfs devtmpfs /dev\n"
        + "\n".join(insmod_lines)
        + "\n"
        "mdev -s\n"
        "i=0\n"
        "while [ ! -b /dev/vda ] && [ $i -lt 20 ]; do\n"
        "    sleep 0.5\n"
        "    mdev -s\n"
        "    i=$((i+1))\n"
        "done\n"
        "if ! mount -t ext4 -o rw /dev/vda /newroot; then\n"
        "    echo '[pocketdock-initramfs] ERROR: failed to mount /dev/vda; dropping to shell'\n"
        "    exec /bin/sh\n"
        "fi\n"
        "mount --move /dev /newroot/dev\n"
        "mount --move /proc /newroot/proc\n"
        "mount --move /sys /newroot/sys\n"
        "exec switch_root /newroot /sbin/init\n"
    )
    add_file("init", init_script.encode("utf-8"), 0o100755)
    entries.append(cpio_newc_entry("TRAILER!!!", 0, b"", 0))

    raw_cpio = b"".join(entries)
    with gzip.open(dest, "wb", compresslevel=6) as gz:
        gz.write(raw_cpio)
    return kver, len(insmod_lines)


def main() -> None:
    args = [a for a in sys.argv[1:] if a != "--prepare-only"]
    prepare_only = "--prepare-only" in sys.argv[1:]
    repo_root = Path(__file__).resolve().parent.parent
    out_dir = Path(args[0]) if args else repo_root / "app/src/main/assets/vm"
    out_dir.mkdir(parents=True, exist_ok=True)

    agent_bin = repo_root / "guest-agent/dist/pocketdock-agent-arm64"
    if not agent_bin.exists():
        raise SystemExit(f"ERROR: {agent_bin} not found. Run ./scripts/build_agent.sh first.")

    qemu_img = shutil.which("qemu-img")
    if not qemu_img and not prepare_only:
        raise SystemExit("ERROR: qemu-img not found (install qemu-utils).")
    mke2fs = find_mke2fs()

    with tempfile.TemporaryDirectory(prefix="pocketdock-alpine-") as td:
        tmp = Path(td)
        rootfs = tmp / "rootfs"
        rootfs.mkdir()
        apk_cache = tmp / "apks"
        apk_cache.mkdir()

        # 1. Fetch & unpack alpine-minirootfs
        mini_file = find_minirootfs_file()
        mini_tar = tmp / mini_file
        print(f"Downloading {mini_file}...")
        download(f"{RELEASES_BASE}/{mini_file}", mini_tar)
        with tarfile.open(mini_tar, mode="r:gz") as tf:
            for member in tf.getmembers():
                if safe_join_root(rootfs.resolve(), member.name) is None:
                    continue
                try:
                    tf.extract(member, path=rootfs)
                except PermissionError:
                    pass

        # 2. Resolve & unpack Alpine packages (userspace, no chroot)
        main_map, main_prov = parse_apkindex("main")
        comm_map, comm_prov = parse_apkindex("community")
        pkg_map = {**main_map, **comm_map}
        provides = {**main_prov, **comm_prov}
        resolved = resolve_apk_deps(pkg_map, provides, PREBAKED_PKGS)
        print(f"Extracting {len(resolved)} Alpine packages into rootfs...")
        for name in resolved:
            rec = pkg_map[name]
            ver = rec.get("V", "")
            repo = rec.get("_repo", "main")
            apk_name = f"{name}-{ver}.apk"
            apk_url = f"{ALPINE_BASE}/{repo}/aarch64/{apk_name}"
            apk_file = apk_cache / apk_name
            download(apk_url, apk_file)
            extract_apk_data(apk_file, rootfs)

        # 3. Copy matching kernel & build custom matching initramfs
        vmlinuz = out_dir / "vmlinuz"
        initramfs = out_dir / "initramfs"
        pkg_kernel = rootfs / "boot/vmlinuz-virt"
        if not pkg_kernel.exists():
            raise RuntimeError("boot/vmlinuz-virt missing from rootfs (is linux-virt installed?)")
        shutil.copy2(pkg_kernel, vmlinuz)
        kver, mod_count = build_initramfs(rootfs, initramfs)
        print(f"Built matching initramfs for kernel {kver} ({mod_count} modules, {initramfs.stat().st_size // 1024} KB)")

        # 4. Install PocketDock agent, init scripts & SLIRP-safe TCP DNS config
        bin_dst = rootfs / "usr/local/bin/pocketdock-agent"
        bin_dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(agent_bin, bin_dst)
        os.chmod(bin_dst, 0o755)

        init_dst = rootfs / "etc/init.d/pocketdock-agent"
        init_dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(repo_root / "guest-image/pocketdock-agent.initd", init_dst)
        os.chmod(init_dst, 0o755)

        boot_dst = rootfs / "usr/local/bin/pocketdock-bootstrap.sh"
        shutil.copy2(repo_root / "guest-image/init_bootstrap.sh", boot_dst)
        os.chmod(boot_dst, 0o755)

        resolv_tpl = rootfs / "etc/pocketdock/resolv.conf.template"
        resolv_tpl.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(repo_root / "guest-image/etc/resolv.conf.template", resolv_tpl)
        shutil.copy2(resolv_tpl, rootfs / "etc/resolv.conf")

        (rootfs / "var/lib/pocketdock/stacks").mkdir(parents=True, exist_ok=True)
        (rootfs / "var/lib/pocketdock/workspace").mkdir(parents=True, exist_ok=True)
        (rootfs / "var/lib/docker").mkdir(parents=True, exist_ok=True)
        (rootfs / "etc/docker").mkdir(parents=True, exist_ok=True)
        (rootfs / "var/log").mkdir(parents=True, exist_ok=True)

        # Alpine's docker-engine .pre-install creates the docker group; add it here since we extract rootless.
        group_file = rootfs / "etc/group"
        group_text = group_file.read_text("utf-8") if group_file.exists() else ""
        if not any(line.startswith("docker:") for line in group_text.splitlines()):
            used_gids = set()
            for line in group_text.splitlines():
                parts = line.split(":")
                if len(parts) >= 3 and parts[2].isdigit():
                    used_gids.add(int(parts[2]))
            docker_gid = next(g for g in range(101, 900) if g not in used_gids)
            if group_text and not group_text.endswith("\n"):
                group_text += "\n"
            group_text += f"docker:x:{docker_gid}:root\n"
            group_file.write_text(group_text, "utf-8")

        # Pre-seed safe Docker daemon defaults (let dockerd auto-select overlay2/vfs on boot).
        daemon_json = rootfs / "etc/docker/daemon.json"
        if not daemon_json.exists():
            daemon_json.write_text(
                json.dumps(
                    {
                        "log-driver": "json-file",
                        "log-opts": {"max-size": "10m", "max-file": "3"},
                        "dns": ["8.8.8.8", "1.1.1.1"],
                    },
                    indent=2,
                )
                + "\n",
                "utf-8",
            )

        # Pre-create docker.log so OpenRC start_pre checkpath succeeds cleanly.
        (rootfs / "var/log/docker.log").touch(exist_ok=True)

        # Configure DHCP on eth0 for QEMU SLIRP networking
        net_if = rootfs / "etc/network/interfaces"
        net_if.parent.mkdir(parents=True, exist_ok=True)
        net_if.write_text("auto lo\niface lo inet loopback\n\nauto eth0\niface eth0 inet dhcp\n", "utf-8")

        # Configure serial console + hostname
        (rootfs / "etc/hostname").write_text("pocketdock\n", "utf-8")
        inittab = rootfs / "etc/inittab"
        inittab.write_text(
            "::sysinit:/sbin/openrc sysinit\n"
            "::sysinit:/sbin/openrc boot\n"
            "::wait:/sbin/openrc default\n"
            "ttyAMA0::respawn:/sbin/getty -L -n -l /bin/sh 115200 ttyAMA0 vt100\n"
            "::ctrlaltdel:/sbin/reboot\n"
            "::shutdown:/sbin/openrc shutdown\n",
            "utf-8",
        )

        # Run bootstrap script early via /etc/local.d
        local_start = rootfs / "etc/local.d/pocketdock.start"
        local_start.parent.mkdir(parents=True, exist_ok=True)
        local_start.write_text("#!/bin/sh\n/usr/local/bin/pocketdock-bootstrap.sh\n", "utf-8")
        os.chmod(local_start, 0o755)

        # Wire OpenRC runlevel symlinks (replaces chroot rc-update)
        for svc in ("devfs", "dmesg", "mdev", "cgroups"):
            if (rootfs / f"etc/init.d/{svc}").exists():
                safe_symlink(f"/etc/init.d/{svc}", rootfs / f"etc/runlevels/sysinit/{svc}")
        for svc in ("networking", "local", "containerd", "docker", "pocketdock-agent"):
            if (rootfs / f"etc/init.d/{svc}").exists():
                safe_symlink(f"/etc/init.d/{svc}", rootfs / f"etc/runlevels/default/{svc}")

        # Verify critical files before building disk image.
        required = [
            "sbin/openrc",
            "usr/bin/docker",
            "usr/bin/dockerd",
            "usr/bin/containerd",
            "usr/bin/runc",
            "usr/libexec/docker/cli-plugins/docker-compose",
            "etc/init.d/docker",
            "etc/init.d/containerd",
            "etc/init.d/mdev",
            "etc/init.d/pocketdock-agent",
            "usr/local/bin/pocketdock-agent",
            "etc/runlevels/default/docker",
            "etc/runlevels/default/pocketdock-agent",
            "etc/docker/daemon.json",
            "etc/ssl/certs/ca-certificates.crt",
        ]
        missing_req = [r for r in required if not ((rootfs / r).exists() or (rootfs / r).is_symlink())]
        if missing_req:
            raise RuntimeError(f"Rootfs missing required files: {missing_req}")
        if not any(line.startswith("docker:") for line in (rootfs / "etc/group").read_text("utf-8").splitlines()):
            raise RuntimeError("Rootfs /etc/group missing docker group (required by /etc/init.d/docker)")

        # 5. Build ext4 raw image -> compressed qcow2 -> gzip
        raw_img = tmp / "base.ext4"
        with open(raw_img, "wb") as f:
            f.truncate(DISK_SIZE_GB * 1024 * 1024 * 1024)
        print(f"Creating {DISK_SIZE_GB}G sparse ext4 image via {mke2fs}...")
        subprocess.check_call(
            [mke2fs, "-q", "-t", "ext4", "-L", "pocketdock-root", "-d", str(rootfs), str(raw_img)]
        )

        if prepare_only:
            print(f"Prepare-only OK: kernel={kver}, vmlinuz={vmlinuz.stat().st_size//1024}KB, initramfs={initramfs.stat().st_size//1024}KB")
            return

        assert qemu_img is not None
        qcow2_img = tmp / "base.qcow2"
        print("Converting raw ext4 -> compressed qcow2...")
        subprocess.check_call([qemu_img, "convert", "-c", "-f", "raw", "-O", "qcow2", str(raw_img), str(qcow2_img)])

        base_gz = out_dir / "base.qcow2.gz"
        print("Gzipping base.qcow2.gz...")
        with open(qcow2_img, "rb") as src, gzip.open(base_gz, "wb", compresslevel=6) as dst:
            shutil.copyfileobj(src, dst, length=1024 * 1024)

        manifest = {
            "version": "1.0.0",
            "alpineVersion": ALPINE_VER,
            "kernelVersion": kver,
            "arch": "aarch64",
            "virtualSizeGb": DISK_SIZE_GB,
            "files": {
                "base.qcow2.gz": sha256_file(base_gz),
                "vmlinuz": sha256_file(vmlinuz),
                "initramfs": sha256_file(initramfs),
            },
        }
        (out_dir / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n", "utf-8")
        print(f"Done! Alpine VM bundle written to {out_dir}")
        for p in sorted(out_dir.iterdir()):
            if p.is_file():
                print(f"  {p.name:20s} {p.stat().st_size / (1024*1024):6.1f} MB")


if __name__ == "__main__":
    main()
