#!/usr/bin/env python3
"""24/7 Hugging Face Docker Space supervisor + status dashboard for mangadex_sync."""

from __future__ import annotations

import base64
import collections
import datetime
import io
import json
import os
import shutil
import signal
import sqlite3
import subprocess
import tempfile
import threading
import time
import urllib.request
import zipfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple


APP_DIR = Path("/home/user/app")
SYNC_DIR = APP_DIR / "mangadex_sync"
PORT = int(os.environ.get("PORT", "7860"))


def pick_data_dir() -> Path:
    explicit = os.environ.get("DATA_DIR", "").strip()
    persistent = Path("/data")
    if persistent.is_dir() and os.access(persistent, os.W_OK):
        return persistent
    if explicit:
        return Path(explicit)
    return Path("/home/user/data")


DATA_DIR = pick_data_dir()
PB_DIR = DATA_DIR / "pb_data"
CONFIG_PATH = DATA_DIR / "config.json"
STATE_DB_PATH = DATA_DIR / "state.db"
SESSION_PATH = DATA_DIR / "mangadex_uploader.session"
BACKUP_FILENAME = "mangadex_sync_state.zip"
MAX_UPLOAD_BYTES = 500 * 1024 * 1024  # 500 MB cap for seed backup upload


def env_bool(name: str, default: bool) -> bool:
    raw = os.environ.get(name)
    if raw is None or not raw.strip():
        return default
    return raw.strip().lower() in ("1", "true", "yes", "on")


def env_list(name: str, default: List[str]) -> List[str]:
    raw = os.environ.get(name, "").strip()
    if not raw:
        return list(default)
    return [x.strip() for x in raw.split(",") if x.strip()]


def now_utc() -> str:
    return datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%d %H:%M:%S UTC")


class LogRing:
    def __init__(self, max_lines: int = 300) -> None:
        self._lock = threading.Lock()
        self._lines: collections.deque[str] = collections.deque(maxlen=max_lines)

    def add(self, line: str) -> None:
        clean = line.rstrip("\r\n")
        if not clean:
            return
        with self._lock:
            self._lines.append(clean)
        print(clean, flush=True)

    def tail(self, n: int = 160) -> List[str]:
        with self._lock:
            items = list(self._lines)
        return items[-n:]


LOGS = LogRing(350)


class SpaceSupervisor:
    def __init__(self) -> None:
        self._lock = threading.Lock()
        self.started_at = time.time()
        self.status = "STARTING"
        self.message = "Initializing..."
        self.paused = not env_bool("AUTO_START", True)
        self.stop_event = threading.Event()
        self.pb_proc: Optional[subprocess.Popen[str]] = None
        self.sync_proc: Optional[subprocess.Popen[str]] = None
        self.use_embedded_pb = True
        self.pb_url = "http://127.0.0.1:8090"
        self.last_backup_at = ""
        self.last_backup_status = "Never"
        self.backup_busy = False
        self.missing_env: List[str] = []
        self.stats: Dict[str, Any] = {
            "manga_done": 0,
            "covers_done": 0,
            "chapters_done": 0,
            "pages_done": 0,
            "db_size_mb": 0.0,
        }
        self._last_stats_ts = 0.0
        self.backup_repo = os.environ.get("STATE_BACKUP_REPO", "").strip()
        self.hf_token = os.environ.get("HF_TOKEN", "").strip()
        self.backup_interval_sec = max(60, int(os.environ.get("BACKUP_INTERVAL_MIN", "15")) * 60)
        self.year_from = int(os.environ.get("YEAR_FROM", "2020"))
        self.year_to = int(os.environ.get("YEAR_TO", "2026"))

    def _check_config(self) -> Tuple[Optional[Dict[str, Any]], List[str]]:
        missing: List[str] = []
        api_id_raw = os.environ.get("TELEGRAM_API_ID", "").strip()
        api_hash = os.environ.get("TELEGRAM_API_HASH", "").strip()
        chan_raw = os.environ.get("TELEGRAM_CHANNEL_ID", "").strip()
        str_sess = os.environ.get("TELEGRAM_STRING_SESSION", "").strip()
        b64_sess = os.environ.get("TELEGRAM_SESSION_B64", "").strip()
        pb_email = os.environ.get("POCKETBASE_EMAIL", "").strip()
        pb_pass = os.environ.get("POCKETBASE_PASSWORD", "").strip()
        pb_url_env = os.environ.get("POCKETBASE_URL", "").strip().rstrip("/")

        if not api_id_raw or not api_id_raw.isdigit():
            missing.append("TELEGRAM_API_ID")
        if not api_hash:
            missing.append("TELEGRAM_API_HASH")
        if not chan_raw:
            missing.append("TELEGRAM_CHANNEL_ID")
        else:
            try:
                int(chan_raw)
            except ValueError:
                missing.append("TELEGRAM_CHANNEL_ID (integer)")
        if not str_sess and not b64_sess and not SESSION_PATH.exists():
            missing.append("TELEGRAM_STRING_SESSION (or TELEGRAM_SESSION_B64)")
        if not pb_email:
            missing.append("POCKETBASE_EMAIL")
        if not pb_pass:
            missing.append("POCKETBASE_PASSWORD")

        if missing:
            return None, missing

        self.pb_url = pb_url_env or "http://127.0.0.1:8090"
        self.use_embedded_pb = (
            not pb_url_env
            or pb_url_env.startswith("http://127.0.0.1:8090")
            or pb_url_env.startswith("http://localhost:8090")
        )

        if not str_sess and b64_sess:
            raw_bytes = base64.b64decode(b64_sess)
            DATA_DIR.mkdir(parents=True, exist_ok=True)
            SESSION_PATH.write_bytes(raw_bytes)
            os.chmod(SESSION_PATH, 0o600)
            LOGS.add("[space] wrote Telegram session file from TELEGRAM_SESSION_B64")

        cfg: Dict[str, Any] = {
            "user_agent": os.environ.get("USER_AGENT", "PocketDock-HFSpaceSync/1.0"),
            "force_ipv4": env_bool("FORCE_IPV4", False),
            "telegram_api_id": int(api_id_raw),
            "telegram_api_hash": api_hash,
            "telegram_session_name": str(DATA_DIR / "mangadex_uploader"),
            "telegram_string_session": str_sess,
            "telegram_channel_id": int(chan_raw),
            "telegram_upload_json_batches": False,
            "pocketbase_enabled": True,
            "pocketbase_url": self.pb_url,
            "pocketbase_email": pb_email,
            "pocketbase_password": pb_pass,
            "upload_covers": env_bool("UPLOAD_COVERS", True),
            "sync_all_covers": env_bool("SYNC_ALL_COVERS", True),
            "one_cover_per_volume": env_bool("ONE_COVER_PER_VOLUME", True),
            "cover_locales": env_list("COVER_LOCALES", []),
            "upload_pages": env_bool("UPLOAD_PAGES", False),
            "edit_page_captions": env_bool("EDIT_PAGE_CAPTIONS", False),
            "quality": os.environ.get("QUALITY", "data").strip() or "data",
            "translated_languages": env_list("TRANSLATED_LANGUAGES", ["en"]),
            "only_manga_with_lang": env_bool("ONLY_MANGA_WITH_LANG", True),
            "year_from": self.year_from,
            "year_to": self.year_to,
            "statuses": env_list("STATUSES", ["completed", "ongoing"]),
            "content_ratings": env_list("CONTENT_RATINGS", ["safe", "suggestive", "erotica", "pornographic"]),
            "mal_fallback": os.environ.get("MAL_FALLBACK", "jikan").strip() or "jikan",
            "mal_client_id": os.environ.get("MAL_CLIENT_ID", "").strip(),
            "db_path": str(STATE_DB_PATH),
            "batch_sizes": {
                "manga": max(1, int(os.environ.get("MANGA_BATCH_SIZE", "25"))),
                "chapters": max(1, int(os.environ.get("CHAPTER_BATCH_SIZE", "50"))),
            },
            "rate_limits": {
                "mangadex_min_interval_sec": float(os.environ.get("MANGADEX_MIN_INTERVAL_SEC", "0.25")),
                "mangadex_athome_min_interval_sec": float(os.environ.get("MANGADEX_ATHOME_MIN_INTERVAL_SEC", "1.65")),
                "jikan_min_interval_sec": float(os.environ.get("JIKAN_MIN_INTERVAL_SEC", "1.1")),
                "mal_v2_min_interval_sec": float(os.environ.get("MAL_V2_MIN_INTERVAL_SEC", "1.0")),
                "telegram_min_interval_sec": float(os.environ.get("TELEGRAM_MIN_INTERVAL_SEC", "3.2")),
                "telegram_cooldown_every": int(os.environ.get("TELEGRAM_COOLDOWN_EVERY", "100")),
                "telegram_cooldown_sec": float(os.environ.get("TELEGRAM_COOLDOWN_SEC", "15.0")),
            },
        }
        return cfg, []

    def _restore_from_hf_dataset(self) -> None:
        if not self.backup_repo or not self.hf_token:
            return
        if STATE_DB_PATH.exists() and (PB_DIR / "data.db").exists():
            LOGS.add("[backup] local DBs already present, skipping cold restore")
            return
        try:
            from huggingface_hub import hf_hub_download

            LOGS.add(f"[backup] checking {self.backup_repo}/{BACKUP_FILENAME} ...")
            local_zip = hf_hub_download(
                repo_id=self.backup_repo,
                repo_type="dataset",
                filename=BACKUP_FILENAME,
                token=self.hf_token,
            )
            restored = self._apply_backup_zip(Path(local_zip).read_bytes())
            LOGS.add(f"[backup] restored from HF Dataset: {', '.join(restored) or 'nothing matched'}")
        except Exception as exc:
            if "404" in str(exc) or "EntryNotFound" in type(exc).__name__ or "NotFound" in type(exc).__name__:
                LOGS.add("[backup] no prior snapshot in HF Dataset yet — starting fresh")
            else:
                LOGS.add(f"[backup] WARN cold restore skipped: {exc}")

    def _apply_backup_zip(self, zip_bytes: bytes) -> List[str]:
        DATA_DIR.mkdir(parents=True, exist_ok=True)
        PB_DIR.mkdir(parents=True, exist_ok=True)
        restored: List[str] = []
        with zipfile.ZipFile(io.BytesIO(zip_bytes), "r") as zf:
            for info in zf.infolist():
                if info.is_dir():
                    continue
                norm = info.filename.replace("\\", "/").lstrip("/")
                if ".." in norm.split("/"):
                    continue
                base = Path(norm).name
                if base == "state.db":
                    tmp = STATE_DB_PATH.with_suffix(".db.tmp")
                    tmp.write_bytes(zf.read(info))
                    os.replace(tmp, STATE_DB_PATH)
                    for ext in ("-wal", "-shm"):
                        p = Path(str(STATE_DB_PATH) + ext)
                        if p.exists():
                            p.unlink()
                    restored.append("state.db")
                elif base == "data.db" and ("pb_data/" in norm or norm == "data.db"):
                    dest = PB_DIR / "data.db"
                    tmp = dest.with_suffix(".db.tmp")
                    tmp.write_bytes(zf.read(info))
                    os.replace(tmp, dest)
                    for ext in ("-wal", "-shm"):
                        p = Path(str(dest) + ext)
                        if p.exists():
                            p.unlink()
                    restored.append("pb_data/data.db")
        return restored

    @staticmethod
    def _snapshot_sqlite(src: Path, dest: Path) -> bool:
        if not src.exists():
            return False
        src_conn = sqlite3.connect(f"file:{src}?mode=ro", uri=True, timeout=30)
        dst_conn = sqlite3.connect(str(dest), timeout=30)
        try:
            src_conn.backup(dst_conn)
        finally:
            dst_conn.close()
            src_conn.close()
        return True

    def build_backup_zip_bytes(self) -> Tuple[bytes, List[str]]:
        included: List[str] = []
        with tempfile.TemporaryDirectory(prefix="pd_bk_") as td:
            tdir = Path(td)
            buf = io.BytesIO()
            with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as zf:
                if STATE_DB_PATH.exists():
                    snap = tdir / "state.db"
                    if self._snapshot_sqlite(STATE_DB_PATH, snap):
                        zf.write(snap, arcname="state.db")
                        included.append("state.db")
                pb_db = PB_DIR / "data.db"
                if pb_db.exists():
                    snap_pb = tdir / "data.db"
                    if self._snapshot_sqlite(pb_db, snap_pb):
                        zf.write(snap_pb, arcname="pb_data/data.db")
                        included.append("pb_data/data.db")
            return buf.getvalue(), included

    def push_backup_to_hf(self, reason: str = "scheduled") -> bool:
        if not self.backup_repo or not self.hf_token:
            self.last_backup_status = "No STATE_BACKUP_REPO / HF_TOKEN set"
            return False
        if self.backup_busy:
            return False
        self.backup_busy = True
        try:
            from huggingface_hub import HfApi

            data, included = self.build_backup_zip_bytes()
            if not included:
                self.last_backup_status = "No DB files yet"
                return False
            api = HfApi(token=self.hf_token)
            api.create_repo(repo_id=self.backup_repo, repo_type="dataset", private=True, exist_ok=True)
            with tempfile.NamedTemporaryFile(suffix=".zip", delete=False) as tf:
                tf.write(data)
                tmp_path = tf.name
            try:
                api.upload_file(
                    path_or_fileobj=tmp_path,
                    path_in_repo=BACKUP_FILENAME,
                    repo_id=self.backup_repo,
                    repo_type="dataset",
                    commit_message=f"Auto-backup ({reason}) {now_utc()}",
                )
            finally:
                try:
                    os.remove(tmp_path)
                except OSError:
                    pass
            mb = len(data) / (1024 * 1024)
            self.last_backup_at = now_utc()
            self.last_backup_status = f"OK ({mb:.1f} MB, {', '.join(included)})"
            LOGS.add(f"[backup] uploaded {BACKUP_FILENAME} ({mb:.1f} MB) to {self.backup_repo} [{reason}]")
            return True
        except Exception as exc:
            self.last_backup_status = f"ERR: {exc}"
            LOGS.add(f"[backup] ERROR uploading snapshot: {exc}")
            return False
        finally:
            self.backup_busy = False

    def _pipe_logs(self, proc: subprocess.Popen[str], prefix: str) -> None:
        assert proc.stdout is not None
        for line in proc.stdout:
            LOGS.add(f"{prefix}{line.rstrip()}")

    def _start_embedded_pb(self, email: str, password: str) -> None:
        PB_DIR.mkdir(parents=True, exist_ok=True)
        LOGS.add("[pb] ensuring superuser on embedded PocketBase...")
        res = subprocess.run(
            ["/usr/local/bin/pocketbase", "superuser", "upsert", email, password, f"--dir={PB_DIR}"],
            capture_output=True,
            text=True,
            timeout=30,
        )
        if res.returncode != 0:
            LOGS.add(f"[pb] WARN superuser upsert returned {res.returncode}: {(res.stderr or res.stdout).strip()[:200]}")

        LOGS.add("[pb] starting embedded PocketBase on 127.0.0.1:8090 ...")
        self.pb_proc = subprocess.Popen(
            ["/usr/local/bin/pocketbase", "serve", "--http=127.0.0.1:8090", f"--dir={PB_DIR}"],
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            bufsize=1,
        )
        threading.Thread(target=self._pipe_logs, args=(self.pb_proc, "[pb-srv] "), daemon=True).start()
        for _ in range(40):
            if self.stop_event.is_set():
                return
            try:
                with urllib.request.urlopen("http://127.0.0.1:8090/api/health", timeout=2) as r:
                    if r.status == 200:
                        LOGS.add("[pb] embedded PocketBase is healthy!")
                        return
            except Exception:
                time.sleep(0.5)
        LOGS.add("[pb] WARN embedded PocketBase health check timed out; continuing anyway")

    def _stop_proc(self, proc: Optional[subprocess.Popen[str]], label: str) -> None:
        if proc is None or proc.poll() is not None:
            return
        LOGS.add(f"[space] stopping {label} (pid={proc.pid})...")
        try:
            proc.terminate()
            proc.wait(timeout=15)
        except Exception:
            try:
                proc.kill()
            except Exception:
                pass

    def _spawn_sync(self) -> None:
        with self._lock:
            if self.sync_proc is not None and self.sync_proc.poll() is None:
                return
            LOGS.add("[space] launching sync.py --mode metadata ...")
            self.sync_proc = subprocess.Popen(
                ["python3", "-u", str(SYNC_DIR / "sync.py"), "--config", str(CONFIG_PATH), "--mode", "metadata"],
                cwd=str(DATA_DIR),
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                text=True,
                bufsize=1,
            )
            self.status = "RUNNING"
            self.message = f"Syncing years {self.year_from}-{self.year_to}"
            proc = self.sync_proc
        threading.Thread(target=self._pipe_logs, args=(proc, ""), daemon=True).start()

    def pause(self) -> None:
        with self._lock:
            self.paused = True
            proc = self.sync_proc
            self.status = "PAUSED"
            self.message = "Paused by user"
        self._stop_proc(proc, "sync.py")
        LOGS.add("[space] paused sync.py")

    def resume(self) -> None:
        with self._lock:
            self.paused = False
        if not self.missing_env:
            self._spawn_sync()

    def restore_from_upload(self, zip_bytes: bytes) -> List[str]:
        LOGS.add("[backup] applying uploaded seed backup...")
        was_running = not self.paused
        self._stop_proc(self.sync_proc, "sync.py")
        if self.use_embedded_pb:
            self._stop_proc(self.pb_proc, "pocketbase")
        restored = self._apply_backup_zip(zip_bytes)
        if not restored:
            raise ValueError("ZIP did not contain state.db or data.db")
        if self.use_embedded_pb:
            self._start_embedded_pb(
                os.environ.get("POCKETBASE_EMAIL", "").strip(),
                os.environ.get("POCKETBASE_PASSWORD", "").strip(),
            )
        if was_running and not self.missing_env:
            self._spawn_sync()
        LOGS.add(f"[backup] uploaded restore complete: {', '.join(restored)}")
        self.refresh_stats(force=True)
        return restored

    def refresh_stats(self, force: bool = False) -> Dict[str, Any]:
        now = time.time()
        if not force and now - self._last_stats_ts < 10.0:
            return dict(self.stats)
        self._last_stats_ts = now
        manga = covers = chapters = pages = 0
        if STATE_DB_PATH.exists():
            try:
                conn = sqlite3.connect(f"file:{STATE_DB_PATH}?mode=ro", uri=True, timeout=3)
                try:
                    for table, key in [
                        ("sent_manga", "manga"),
                        ("sent_covers", "covers"),
                        ("sent_chapters", "chapters"),
                        ("sent_pages", "pages"),
                    ]:
                        try:
                            val = conn.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0]
                            if key == "manga":
                                manga = int(val)
                            elif key == "covers":
                                covers = int(val)
                            elif key == "chapters":
                                chapters = int(val)
                            elif key == "pages":
                                pages = int(val)
                        except sqlite3.Error:
                            pass
                finally:
                    conn.close()
            except Exception:
                pass
        size_bytes = 0
        for p in (STATE_DB_PATH, PB_DIR / "data.db"):
            if p.exists():
                try:
                    size_bytes += p.stat().st_size
                except OSError:
                    pass
        self.stats = {
            "manga_done": manga,
            "covers_done": covers,
            "chapters_done": chapters,
            "pages_done": pages,
            "db_size_mb": round(size_bytes / (1024 * 1024), 2),
        }
        return dict(self.stats)

    def start(self) -> None:
        DATA_DIR.mkdir(parents=True, exist_ok=True)
        LOGS.add(f"[space] data dir: {DATA_DIR} (persistent_mount={'/data' == str(DATA_DIR)})")

        cfg, missing = self._check_config()
        if missing:
            self.missing_env = missing
            self.status = "WAITING_CONFIG"
            self.message = f"Missing secrets: {', '.join(missing)}"
            LOGS.add(f"[space] {self.message}")
            return

        assert cfg is not None
        self._restore_from_hf_dataset()

        CONFIG_PATH.write_text(json.dumps(cfg, indent=2), encoding="utf-8")
        os.chmod(CONFIG_PATH, 0o600)

        if self.use_embedded_pb:
            self._start_embedded_pb(cfg["pocketbase_email"], cfg["pocketbase_password"])

        self.refresh_stats(force=True)
        threading.Thread(target=self._watch_loop, daemon=True).start()
        if self.backup_repo and self.hf_token:
            threading.Thread(target=self._backup_loop, daemon=True).start()

        if self.paused:
            self.status = "PAUSED"
            self.message = "AUTO_START=false (paused)"
        else:
            self._spawn_sync()

    def _watch_loop(self) -> None:
        while not self.stop_event.wait(5.0):
            if self.use_embedded_pb and (self.pb_proc is None or self.pb_proc.poll() is not None):
                LOGS.add("[pb] embedded PocketBase exited — restarting...")
                self._start_embedded_pb(
                    os.environ.get("POCKETBASE_EMAIL", "").strip(),
                    os.environ.get("POCKETBASE_PASSWORD", "").strip(),
                )
            if self.paused or self.missing_env:
                continue
            proc = self.sync_proc
            if proc is not None and proc.poll() is not None:
                rc = proc.returncode
                if rc == 0:
                    self.status = "COMPLETED"
                    self.message = f"All years {self.year_from}-{self.year_to} completed"
                    LOGS.add(f"[space] {self.message}")
                    self.push_backup_to_hf(reason="completed")
                    self.paused = True
                elif rc == 2:
                    self.status = "ERROR"
                    self.message = "MangaDex HTTP 403 — paused to protect IP"
                    LOGS.add(f"[space] {self.message}")
                    self.paused = True
                else:
                    LOGS.add(f"[space] sync.py exited rc={rc}; restarting in 20s...")
                    self.status = "RESTARTING"
                    self.message = f"Recovering after exit code {rc}"
                    if not self.stop_event.wait(20.0) and not self.paused:
                        self._spawn_sync()

    def _backup_loop(self) -> None:
        while not self.stop_event.wait(self.backup_interval_sec):
            self.push_backup_to_hf(reason="interval")

    def shutdown(self) -> None:
        LOGS.add("[space] shutting down gracefully...")
        self.stop_event.set()
        self._stop_proc(self.sync_proc, "sync.py")
        if self.backup_repo and self.hf_token:
            self.push_backup_to_hf(reason="shutdown")
        if self.use_embedded_pb:
            self._stop_proc(self.pb_proc, "pocketbase")

    def snapshot(self) -> Dict[str, Any]:
        stats = self.refresh_stats()
        return {
            "status": self.status,
            "message": self.message,
            "paused": self.paused,
            "uptime_sec": int(time.time() - self.started_at),
            "year_from": self.year_from,
            "year_to": self.year_to,
            "data_dir": str(DATA_DIR),
            "persistent_storage": str(DATA_DIR) == "/data",
            "embedded_pocketbase": self.use_embedded_pb,
            "backup_configured": bool(self.backup_repo and self.hf_token),
            "backup_repo": self.backup_repo,
            "last_backup_at": self.last_backup_at,
            "last_backup_status": self.last_backup_status,
            "missing_env": self.missing_env,
            "stats": stats,
        }


SUP = SpaceSupervisor()

DASHBOARD_HTML = """<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>MangaDex Sync Runner</title>
<style>
  :root { color-scheme: dark; }
  * { box-sizing: border-box; }
  body { margin: 0; font-family: ui-sans-serif, system-ui, -apple-system, sans-serif; background: #090c0a; color: #e6edf3; padding: 14px; }
  .wrap { max-width: 980px; margin: 0 auto; display: flex; flex-direction: column; gap: 12px; }
  .card { background: #101613; border: 1px solid #24332b; border-radius: 6px; padding: 12px 14px; }
  .row { display: flex; flex-wrap: wrap; align-items: center; gap: 10px; justify-content: space-between; }
  h1 { margin: 0; font-size: 16px; font-weight: 700; letter-spacing: .2px; }
  .pill { font-family: ui-monospace, monospace; font-size: 11px; font-weight: 700; padding: 3px 8px; border-radius: 4px; border: 1px solid #2d4237; }
  .RUNNING { color: #39d98a; border-color: #1f6f4a; background: #0d2419; }
  .PAUSED, .WAITING_CONFIG, .RESTARTING { color: #f5b942; border-color: #7c5c19; background: #241b08; }
  .ERROR { color: #ff5f56; border-color: #7d2520; background: #260d0c; }
  .COMPLETED { color: #56ccf2; border-color: #215f75; background: #0c1f26; }
  .grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(150px, 1fr)); gap: 10px; }
  .stat-k { font-size: 11px; color: #8b9d93; text-transform: uppercase; }
  .stat-v { font-family: ui-monospace, monospace; font-size: 19px; font-weight: 700; margin-top: 2px; }
  .btns { display: flex; flex-wrap: wrap; gap: 8px; }
  button, a.btn { cursor: pointer; background: #16221c; color: #e6edf3; border: 1px solid #2f473a; border-radius: 4px; padding: 7px 11px; font-size: 12px; font-weight: 600; text-decoration: none; }
  button.primary { background: #155c39; border-color: #2ea066; }
  button:hover, a.btn:hover { filter: brightness(1.12); }
  .muted { font-size: 12px; color: #8b9d93; }
  pre { margin: 0; font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-size: 11.5px; line-height: 1.45; white-space: pre-wrap; word-break: break-word; max-height: 55vh; overflow-y: auto; background: #060807; border: 1px solid #1d2a23; border-radius: 4px; padding: 10px; }
</style>
</head>
<body>
<div class="wrap">
  <div class="card">
    <div class="row">
      <div>
        <h1>MangaDex Sync Runner</h1>
        <div id="msg" class="muted" style="margin-top:3px">Loading...</div>
      </div>
      <span id="pill" class="pill">STARTING</span>
    </div>
  </div>

  <div class="grid">
    <div class="card"><div class="stat-k">Manga Done</div><div id="s_manga" class="stat-v">-</div></div>
    <div class="card"><div class="stat-k">Covers Uploaded</div><div id="s_covers" class="stat-v">-</div></div>
    <div class="card"><div class="stat-k">DB Size</div><div id="s_db" class="stat-v">-</div></div>
    <div class="card"><div class="stat-k">Uptime</div><div id="s_up" class="stat-v">-</div></div>
  </div>

  <div class="card">
    <div class="row">
      <div class="btns">
        <button id="toggleBtn" class="primary" onclick="toggleRun()">Pause</button>
        <button onclick="post('/api/backup')">Backup Now</button>
        <a class="btn" href="/api/download-backup">Download Backup (.zip)</a>
        <label class="btn" style="display:inline-flex;align-items:center;gap:6px">
          Upload Seed Backup (.zip)
          <input type="file" accept=".zip" style="display:none" onchange="uploadBackup(this.files[0])">
        </label>
        <button onclick="refresh()">Refresh</button>
      </div>
      <div id="bk" class="muted">Backup: -</div>
    </div>
  </div>

  <div class="card">
    <div class="row" style="margin-bottom:8px">
      <strong style="font-size:12px">LIVE LOGS (last 160 lines)</strong>
      <span id="meta" class="muted"></span>
    </div>
    <pre id="logs">Loading logs...</pre>
  </div>
</div>

<script>
let isPaused = false;
function fmtUp(s) {
  const h = Math.floor(s / 3600), m = Math.floor((s % 3600) / 60);
  return h > 0 ? `${h}h ${m}m` : `${m}m ${s % 60}s`;
}
async function post(url) {
  const r = await fetch(url, { method: 'POST' });
  const t = await r.text();
  if (!r.ok) alert(t);
  await refresh();
}
async function toggleRun() {
  await post(isPaused ? '/api/resume' : '/api/pause');
}
async function uploadBackup(file) {
  if (!file) return;
  if (!confirm(`Restore ${file.name} and restart PocketBase + sync.py?`)) return;
  const r = await fetch('/api/upload-backup', { method: 'POST', headers: {'Content-Type': 'application/octet-stream'}, body: file });
  const j = await r.json().catch(() => ({}));
  alert(r.ok ? `Restored: ${(j.restored || []).join(', ')}` : (j.error || 'Upload failed'));
  await refresh();
}
async function refresh() {
  try {
    const [sr, lr] = await Promise.all([fetch('/api/status'), fetch('/api/logs')]);
    const st = await sr.json();
    const lg = await lr.json();
    isPaused = !!st.paused;
    const pill = document.getElementById('pill');
    pill.textContent = st.status;
    pill.className = 'pill ' + st.status;
    document.getElementById('msg').textContent = st.message || '';
    document.getElementById('toggleBtn').textContent = isPaused ? 'Resume' : 'Pause';
    document.getElementById('s_manga').textContent = (st.stats.manga_done || 0).toLocaleString();
    document.getElementById('s_covers').textContent = (st.stats.covers_done || 0).toLocaleString();
    document.getElementById('s_db').textContent = `${st.stats.db_size_mb || 0} MB`;
    document.getElementById('s_up').textContent = fmtUp(st.uptime_sec || 0);
    document.getElementById('bk').textContent = `Backup: ${st.last_backup_status}${st.last_backup_at ? ' · ' + st.last_backup_at : ''}`;
    document.getElementById('meta').textContent = `Years ${st.year_from}-${st.year_to} · ${st.embedded_pocketbase ? 'Embedded PB' : 'External PB'} · ${st.persistent_storage ? '/data persistent' : 'ephemeral disk'}`;
    const pre = document.getElementById('logs');
    const atBottom = pre.scrollHeight - pre.scrollTop - pre.clientHeight < 40;
    pre.textContent = (lg.lines || []).join('\\n') || '(no logs yet)';
    if (atBottom) pre.scrollTop = pre.scrollHeight;
  } catch (e) {}
}
refresh();
setInterval(refresh, 5000);
</script>
</body>
</html>
"""


class Handler(BaseHTTPRequestHandler):
    def log_message(self, fmt: str, *args: Any) -> None:
        return  # Keep stdout clean for sync logs

    def _send_json(self, code: int, payload: Any) -> None:
        body = json.dumps(payload).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self) -> None:
        path = self.path.split("?", 1)[0]
        if path == "/health":
            self._send_json(200, {"ok": True, "status": SUP.status})
            return
        if path == "/api/status":
            self._send_json(200, SUP.snapshot())
            return
        if path == "/api/logs":
            self._send_json(200, {"lines": LOGS.tail(160)})
            return
        if path == "/api/download-backup":
            try:
                data, _ = SUP.build_backup_zip_bytes()
                self.send_response(200)
                self.send_header("Content-Type", "application/zip")
                self.send_header("Content-Disposition", f'attachment; filename="{BACKUP_FILENAME}"')
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)
            except Exception as exc:
                self._send_json(500, {"error": str(exc)})
            return
        if path == "/":
            body = DASHBOARD_HTML.encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        self._send_json(404, {"error": "not found"})

    def do_POST(self) -> None:
        path = self.path.split("?", 1)[0]
        if path == "/api/pause":
            SUP.pause()
            self._send_json(200, {"ok": True})
            return
        if path == "/api/resume":
            SUP.resume()
            self._send_json(200, {"ok": True})
            return
        if path == "/api/backup":
            ok = SUP.push_backup_to_hf(reason="manual")
            self._send_json(200 if ok else 400, {"ok": ok, "status": SUP.last_backup_status})
            return
        if path == "/api/upload-backup":
            try:
                length = int(self.headers.get("Content-Length", "0"))
                if length <= 0 or length > MAX_UPLOAD_BYTES:
                    self._send_json(400, {"error": f"Invalid upload size: {length}"})
                    return
                body = self.rfile.read(length)
                restored = SUP.restore_from_upload(body)
                self._send_json(200, {"ok": True, "restored": restored})
            except Exception as exc:
                self._send_json(400, {"error": str(exc)})
            return
        self._send_json(404, {"error": "not found"})


def main() -> None:
    def _on_sig(signum: int, _frame: Any) -> None:
        LOGS.add(f"[space] received signal {signum}")
        SUP.shutdown()
        os._exit(0)

    signal.signal(signal.SIGTERM, _on_sig)
    signal.signal(signal.SIGINT, _on_sig)

    threading.Thread(target=SUP.start, daemon=True).start()
    server = ThreadingHTTPServer(("0.0.0.0", PORT), Handler)
    LOGS.add(f"[space] dashboard listening on :{PORT}")
    server.serve_forever()


if __name__ == "__main__":
    main()
