#!/usr/bin/env python3
"""
Private GitHub Auto-Release Runner for Hugging Face Docker Spaces.
Zero external Python dependencies (stdlib only).

Features:
- Private HF Space <-> Private GitHub repo via authenticated ETag polling
- Account-wide auto-discovery of repos containing app/build.gradle.kts or .release-runner.json
- Optional HMAC-SHA256 webhook endpoint (POST /webhook/github)
- Secure git auth via ephemeral HTTP header (token never written to .git/config or logs)
- Builds Go guest agents + Android Gradle APKs, publishes GitHub Releases with artifacts
- Sharp dark status & live-log dashboard on port 7860
"""

import base64
import collections
import glob
import hashlib
import hmac
import html
import json
import mimetypes
import os
import queue
import re
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Optional

GITHUB_API = "https://api.github.com"
GITHUB_TOKEN = os.environ.get("GITHUB_TOKEN", "").strip()
WATCH_REPOS_ENV = os.environ.get("WATCH_REPOS", "").strip()
DEFAULT_BRANCH_OVERRIDE = os.environ.get("BRANCH", "").strip()
POLL_INTERVAL_SEC = max(30, int(os.environ.get("POLL_INTERVAL_SEC", "120")))
AUTO_DISCOVER = os.environ.get("AUTO_DISCOVER", "true").lower() in ("1", "true", "yes")
WEBHOOK_SECRET = os.environ.get("WEBHOOK_SECRET", "").strip()
KEEP_RELEASES = max(0, int(os.environ.get("KEEP_RELEASES", "5")))
SKIP_TESTS = os.environ.get("SKIP_TESTS", "false").lower() in ("1", "true", "yes")
WORK_DIR = Path(os.environ.get("WORK_DIR", "/home/user/work"))
PORT = int(os.environ.get("PORT", "7860"))
STATE_FILE = WORK_DIR / "state.json"

REPO_RE = re.compile(r"^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$")


def redact(text: str) -> str:
    """Ensure GITHUB_TOKEN never appears in logs or dashboard output."""
    if GITHUB_TOKEN and GITHUB_TOKEN in text:
        return text.replace(GITHUB_TOKEN, "***")
    return text


def verify_webhook_signature(secret: str, body: bytes, header_sig: str) -> bool:
    """Constant-time verification of GitHub's X-Hub-Signature-256 header."""
    if not secret or not header_sig or not header_sig.startswith("sha256="):
        return False
    expected = "sha256=" + hmac.new(secret.encode("utf-8"), body, hashlib.sha256).hexdigest()
    return hmac.compare_digest(expected, header_sig.strip())


def format_release_tag(sha: str, prefix: str = "build-") -> str:
    short = sha[:7] if sha else "unknown"
    safe_prefix = re.sub(r"[^A-Za-z0-9._-]", "", prefix)
    return f"{safe_prefix}{short}"


def parse_watch_repos(raw: str) -> list[str]:
    repos = []
    for part in raw.split(","):
        item = part.strip()
        if item and REPO_RE.match(item) and item not in repos:
            repos.append(item)
    return repos


def git_auth_env() -> dict[str, str]:
    """Return environment injecting GitHub Basic Auth header without writing to disk."""
    env = os.environ.copy()
    env["GIT_TERMINAL_PROMPT"] = "0"
    if GITHUB_TOKEN:
        basic = base64.b64encode(f"x-access-token:{GITHUB_TOKEN}".encode("utf-8")).decode("ascii")
        env["GIT_CONFIG_COUNT"] = "1"
        env["GIT_CONFIG_KEY_0"] = "http.https://github.com/.extraheader"
        env["GIT_CONFIG_VALUE_0"] = f"AUTHORIZATION: basic {basic}"
    return env


def github_request(
    method: str,
    path_or_url: str,
    body: Any = None,
    etag: Optional[str] = None,
    content_type: str = "application/json",
    raw_bytes: Optional[bytes] = None,
    timeout: int = 60,
) -> tuple[int, Any, dict[str, str]]:
    url = path_or_url if path_or_url.startswith("http") else f"{GITHUB_API}{path_or_url}"
    data = raw_bytes
    if data is None and body is not None:
        data = json.dumps(body).encode("utf-8")

    headers = {
        "Accept": "application/vnd.github+json",
        "X-GitHub-Api-Version": "2022-11-28",
        "User-Agent": "PocketDock-HF-Release-Runner/1.0",
    }
    if GITHUB_TOKEN:
        headers["Authorization"] = f"Bearer {GITHUB_TOKEN}"
    if etag:
        headers["If-None-Match"] = etag
    if data is not None:
        headers["Content-Type"] = content_type

    req = urllib.request.Request(url, data=data, method=method, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            resp_headers = {k.lower(): v for k, v in resp.headers.items()}
            payload = resp.read()
            if not payload:
                return resp.status, None, resp_headers
            try:
                return resp.status, json.loads(payload.decode("utf-8")), resp_headers
            except Exception:
                return resp.status, payload.decode("utf-8", errors="replace"), resp_headers
    except urllib.error.HTTPError as e:
        resp_headers = {k.lower(): v for k, v in (e.headers.items() if e.headers else [])}
        if e.code == 304:
            return 304, None, resp_headers
        err_text = e.read().decode("utf-8", errors="replace")
        return e.code, redact(err_text), resp_headers


def repo_has_file(full_name: str, file_path: str) -> bool:
    code, _, _ = github_request("GET", f"/repos/{full_name}/contents/{file_path}")
    return code == 200


class RunnerState:
    def __init__(self) -> None:
        self.lock = threading.Lock()
        self.save_lock = threading.Lock()
        self.logs: collections.deque[str] = collections.deque(maxlen=400)
        self.repos: dict[str, dict[str, Any]] = {}
        self.etags: dict[str, str] = {}
        self.current_build: Optional[str] = None
        self.owner_login: str = ""
        self.last_poll_ts: float = 0.0
        self.load()

    def load(self) -> None:
        WORK_DIR.mkdir(parents=True, exist_ok=True)
        if STATE_FILE.exists():
            try:
                data = json.loads(STATE_FILE.read_text("utf-8"))
                self.repos = data.get("repos", {})
                self.etags = data.get("etags", {})
            except Exception:
                pass

    def save(self) -> None:
        with self.save_lock:
            WORK_DIR.mkdir(parents=True, exist_ok=True)
            with self.lock:
                snapshot = json.dumps({"repos": self.repos, "etags": self.etags}, indent=2)
            tmp_path: Optional[str] = None
            try:
                with tempfile.NamedTemporaryFile(
                    mode="w",
                    encoding="utf-8",
                    dir=str(WORK_DIR),
                    prefix="state.",
                    suffix=".tmp",
                    delete=False,
                ) as tf:
                    tf.write(snapshot)
                    tmp_path = tf.name
                os.replace(tmp_path, STATE_FILE)
            except Exception:
                if tmp_path and os.path.exists(tmp_path):
                    os.unlink(tmp_path)
                raise

    def log(self, msg: str) -> None:
        ts = time.strftime("%H:%M:%S", time.gmtime())
        line = f"[{ts}] {redact(msg)}"
        print(line, flush=True)
        with self.lock:
            self.logs.append(line)


STATE = RunnerState()
BUILD_QUEUE: "queue.Queue[tuple[str, Optional[str], Optional[str]]]" = queue.Queue()
ENQUEUED_LOCK = threading.Lock()
ENQUEUED: set[str] = set()


def enqueue_build(full_name: str, branch: Optional[str] = None, sha: Optional[str] = None) -> bool:
    if not REPO_RE.match(full_name):
        return False
    with ENQUEUED_LOCK:
        if full_name in ENQUEUED:
            return False
        ENQUEUED.add(full_name)
    BUILD_QUEUE.put((full_name, branch, sha))
    STATE.log(f"Queued build for {full_name}" + (f" ({sha[:7]})" if sha else ""))
    return True


def discover_repos() -> list[tuple[str, str]]:
    """Returns list of (owner/repo, branch) to monitor."""
    explicit = parse_watch_repos(WATCH_REPOS_ENV)
    results: list[tuple[str, str]] = []
    if explicit:
        for r in explicit:
            code, info, _ = github_request("GET", f"/repos/{r}")
            branch = DEFAULT_BRANCH_OVERRIDE or (info.get("default_branch", "main") if code == 200 and isinstance(info, dict) else "main")
            results.append((r, branch))
        if not AUTO_DISCOVER:
            return results

    if not GITHUB_TOKEN:
        return results

    if not STATE.owner_login:
        code, me, _ = github_request("GET", "/user")
        if code == 200 and isinstance(me, dict):
            STATE.owner_login = me.get("login", "")

    if AUTO_DISCOVER:
        code, repo_list, _ = github_request("GET", "/user/repos?affiliation=owner&sort=pushed&per_page=30")
        if code == 200 and isinstance(repo_list, list):
            known = {r for r, _ in results}
            for item in repo_list:
                full = item.get("full_name", "")
                if not full or full in known or item.get("archived"):
                    continue
                if repo_has_file(full, ".release-runner.json") or repo_has_file(full, "app/build.gradle.kts"):
                    branch = DEFAULT_BRANCH_OVERRIDE or item.get("default_branch", "main")
                    results.append((full, branch))
                    known.add(full)
    return results


def load_repo_config(repo_dir: Path) -> dict[str, Any]:
    cfg_path = repo_dir / ".release-runner.json"
    default_tasks = ["assembleDebug"] if SKIP_TESTS else ["testDebugUnitTest", "assembleDebug"]
    cfg: dict[str, Any] = {
        "prebuild_commands": [],
        "gradle_tasks": default_tasks,
        "artifacts": [
            "app/build/outputs/apk/debug/app-debug.apk",
            "guest-agent/dist/pocketdock-agent-arm64",
            "guest-agent/dist/pocketdock-agent-amd64",
        ],
        "tag_prefix": "build-",
    }
    if cfg_path.exists():
        try:
            loaded = json.loads(cfg_path.read_text("utf-8"))
            if isinstance(loaded, dict):
                cfg.update(loaded)
        except Exception as e:
            STATE.log(f"[WARN] Invalid .release-runner.json: {e}")
    return cfg


def run_cmd(cmd: list[str] | str, cwd: Path, env: Optional[dict[str, str]] = None, shell: bool = False) -> int:
    proc = subprocess.Popen(
        cmd,
        cwd=str(cwd),
        env=env,
        shell=shell,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
    )
    assert proc.stdout is not None
    for line in proc.stdout:
        line = line.rstrip("\r\n")
        if line:
            STATE.log(f"  {line}")
    return proc.wait()


def clone_or_update(full_name: str, branch: str, repo_dir: Path) -> str:
    url = f"https://github.com/{full_name}.git"
    env = git_auth_env()
    if (repo_dir / ".git").exists():
        rc = run_cmd(["git", "fetch", "--depth", "1", "origin", branch], repo_dir, env=env)
        if rc != 0:
            raise RuntimeError(f"git fetch failed ({rc})")
        rc = run_cmd(["git", "reset", "--hard", "FETCH_HEAD"], repo_dir, env=env)
        if rc != 0:
            raise RuntimeError(f"git reset failed ({rc})")
    else:
        repo_dir.parent.mkdir(parents=True, exist_ok=True)
        rc = run_cmd(
            ["git", "clone", "--depth", "1", "--branch", branch, url, str(repo_dir)],
            repo_dir.parent,
            env=env,
        )
        if rc != 0:
            raise RuntimeError(f"git clone failed ({rc})")
    out = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=str(repo_dir), text=True).strip()
    return out


def publish_release(full_name: str, sha: str, branch: str, tag_prefix: str, artifact_files: list[Path]) -> str:
    tag = format_release_tag(sha, tag_prefix)
    # Remove any prior release with the same tag so retries overwrite cleanly.
    code, existing, _ = github_request("GET", f"/repos/{full_name}/releases/tags/{tag}")
    if code == 200 and isinstance(existing, dict) and existing.get("id"):
        github_request("DELETE", f"/repos/{full_name}/releases/{existing['id']}")

    body = {
        "tag_name": tag,
        "target_commitish": branch,
        "name": f"Auto Build {tag}",
        "body": f"Automatically built by private Hugging Face Docker Space.\n\n- Commit: `{sha}`\n- Branch: `{branch}`\n- Built at: {time.strftime('%Y-%m-%d %H:%M:%S UTC', time.gmtime())}",
        "draft": False,
        "prerelease": True,
    }
    code, release, _ = github_request("POST", f"/repos/{full_name}/releases", body=body)
    if code not in (200, 201) or not isinstance(release, dict):
        raise RuntimeError(f"Failed creating release ({code}): {release}")

    upload_url_tpl = release["upload_url"].split("{", 1)[0]
    for path in artifact_files:
        mime = mimetypes.guess_type(path.name)[0] or "application/octet-stream"
        upload_url = f"{upload_url_tpl}?name={urllib.parse.quote(path.name)}"
        STATE.log(f"Uploading asset {path.name} ({path.stat().st_size // 1024} KB)...")
        ucode, ures, _ = github_request(
            "POST",
            upload_url,
            content_type=mime,
            raw_bytes=path.read_bytes(),
            timeout=300,
        )
        if ucode not in (200, 201):
            raise RuntimeError(f"Failed uploading {path.name} ({ucode}): {ures}")

    if KEEP_RELEASES > 0:
        cleanup_old_releases(full_name, tag_prefix, KEEP_RELEASES, keep_id=release.get("id"))

    return release.get("html_url", f"https://github.com/{full_name}/releases/tag/{tag}")


def select_releases_to_prune(
    releases: list[dict[str, Any]],
    tag_prefix: str,
    keep: int,
    keep_id: Optional[int] = None,
) -> list[dict[str, Any]]:
    """Select older releases to delete, always preserving keep_id and sorting newest-first."""
    matching = [r for r in releases if str(r.get("tag_name", "")).startswith(tag_prefix)]
    matching.sort(key=lambda r: str(r.get("published_at") or r.get("created_at") or ""), reverse=True)
    to_keep_ids: set[Any] = set()
    if keep_id is not None:
        to_keep_ids.add(keep_id)
    for r in matching:
        if len(to_keep_ids) >= keep:
            break
        rid = r.get("id")
        if rid is not None:
            to_keep_ids.add(rid)
    return [r for r in matching if r.get("id") not in to_keep_ids]


def cleanup_old_releases(
    full_name: str,
    tag_prefix: str,
    keep: int,
    keep_id: Optional[int] = None,
) -> None:
    code, rels, _ = github_request("GET", f"/repos/{full_name}/releases?per_page=30")
    if code != 200 or not isinstance(rels, list):
        return
    for old in select_releases_to_prune(rels, tag_prefix, keep, keep_id=keep_id):
        rid = old.get("id")
        tag = old.get("tag_name")
        if rid:
            github_request("DELETE", f"/repos/{full_name}/releases/{rid}")
            STATE.log(f"Pruned old release {tag}")


def build_repo(full_name: str, branch: str, expected_sha: Optional[str]) -> None:
    STATE.current_build = full_name
    safe_dir = full_name.replace("/", "__")
    repo_dir = WORK_DIR / "repos" / safe_dir
    started = time.time()
    status_rec = STATE.repos.get(full_name, {})
    status_rec.update({"branch": branch, "status": "building", "startedAt": time.strftime("%Y-%m-%d %H:%M UTC", time.gmtime())})
    STATE.repos[full_name] = status_rec
    STATE.save()

    try:
        STATE.log(f"=== Building {full_name} ({branch}) ===")
        sha = clone_or_update(full_name, branch, repo_dir)
        cfg = load_repo_config(repo_dir)

        # Optional prebuild commands from .release-runner.json
        prebuild = cfg.get("prebuild_commands", [])
        if prebuild:
            for cmd in prebuild:
                STATE.log(f"Prebuild: {cmd}")
                if run_cmd(cmd, repo_dir, shell=True) != 0:
                    raise RuntimeError(f"Prebuild failed: {cmd}")
        elif (repo_dir / "guest-agent" / "go.mod").exists():
            STATE.log("Running Go guest-agent tests & build...")
            if run_cmd(["go", "test", "./..."], repo_dir / "guest-agent") != 0:
                raise RuntimeError("Go unit tests failed")
            if (repo_dir / "scripts" / "build_agent.sh").exists():
                if run_cmd(["bash", "scripts/build_agent.sh"], repo_dir) != 0:
                    raise RuntimeError("build_agent.sh failed")

        # Android Gradle build
        if (repo_dir / "settings.gradle.kts").exists() or (repo_dir / "settings.gradle").exists():
            tasks = [str(t) for t in cfg.get("gradle_tasks", ["assembleDebug"])]
            gradle_cmd = ["./gradlew"] if (repo_dir / "gradlew").exists() else ["gradle"]
            cmd = gradle_cmd + ["--no-daemon"] + tasks
            STATE.log(f"Running {' '.join(cmd)}...")
            if run_cmd(cmd, repo_dir) != 0:
                raise RuntimeError(f"Gradle build failed ({' '.join(tasks)})")

        # Collect artifacts matching configured paths/globs
        artifacts: list[Path] = []
        for pattern in cfg.get("artifacts", []):
            for match in glob.glob(str(repo_dir / pattern)):
                p = Path(match)
                if p.is_file() and p not in artifacts:
                    artifacts.append(p)

        if not artifacts:
            raise RuntimeError("Build finished but no release artifacts were found.")

        release_url = publish_release(full_name, sha, branch, str(cfg.get("tag_prefix", "build-")), artifacts)
        dur = int(time.time() - started)
        STATE.log(f"[OK] {full_name} {sha[:7]} released in {dur}s -> {release_url}")
        status_rec.update({
            "status": "success",
            "lastSha": sha,
            "lastReleaseUrl": release_url,
            "durationSec": dur,
            "error": "",
        })
    except Exception as e:
        dur = int(time.time() - started)
        STATE.log(f"[ERR] {full_name} failed in {dur}s: {e}")
        status_rec.update({
            "status": "failed",
            "lastSha": expected_sha or status_rec.get("lastSha", ""),
            "durationSec": dur,
            "error": redact(str(e)),
        })
    finally:
        STATE.current_build = None
        STATE.repos[full_name] = status_rec
        STATE.save()


def builder_worker() -> None:
    while True:
        full_name, branch, sha = BUILD_QUEUE.get()
        try:
            b = branch or STATE.repos.get(full_name, {}).get("branch") or DEFAULT_BRANCH_OVERRIDE or "main"
            build_repo(full_name, b, sha)
        except Exception as e:
            STATE.log(f"[ERR] Unhandled worker error for {full_name}: {e}")
        finally:
            with ENQUEUED_LOCK:
                ENQUEUED.discard(full_name)
            BUILD_QUEUE.task_done()


def poller_loop() -> None:
    if not GITHUB_TOKEN:
        STATE.log("[WARN] GITHUB_TOKEN is not set! Add it in Space Settings -> Secrets.")
        return
    while True:
        try:
            STATE.last_poll_ts = time.time()
            targets = discover_repos()
            for full_name, branch in targets:
                etag_key = f"{full_name}:{branch}"
                code, commit, headers = github_request(
                    "GET",
                    f"/repos/{full_name}/commits/{urllib.parse.quote(branch, safe='')}",
                    etag=STATE.etags.get(etag_key),
                )
                if code == 304:
                    continue
                if code != 200 or not isinstance(commit, dict):
                    STATE.log(f"[WARN] Could not poll {full_name}@{branch} (HTTP {code})")
                    continue
                if headers.get("etag"):
                    STATE.etags[etag_key] = headers["etag"]
                sha = commit.get("sha", "")
                rec = STATE.repos.setdefault(full_name, {"branch": branch, "status": "idle"})
                rec["branch"] = branch
                rec["latestSha"] = sha
                if sha and rec.get("lastSha") != sha:
                    enqueue_build(full_name, branch, sha)
            STATE.save()
        except Exception as e:
            STATE.log(f"[WARN] Poll error: {e}")
        time.sleep(POLL_INTERVAL_SEC)


def render_dashboard() -> str:
    rows_html = []
    with STATE.lock:
        repos_snapshot = dict(STATE.repos)
        logs_snapshot = list(STATE.logs)[-120:]
        current = STATE.current_build
        owner = STATE.owner_login or "not connected"

    for name, rec in sorted(repos_snapshot.items()):
        st = rec.get("status", "idle")
        color = {"success": "#3fb950", "failed": "#f85149", "building": "#d29922"}.get(st, "#8b949e")
        sha = (rec.get("lastSha") or rec.get("latestSha") or "-")[:7]
        rel = rec.get("lastReleaseUrl")
        rel_link = f'<a href="{html.escape(rel)}" target="_blank">Release</a>' if rel else "-"
        err = f'<div class="err">{html.escape(rec["error"])}</div>' if rec.get("error") else ""
        rows_html.append(
            f"<tr>"
            f"<td><b>{html.escape(name)}</b>{err}</td>"
            f"<td><code>{html.escape(rec.get('branch','main'))}</code></td>"
            f"<td><span class='badge' style='color:{color};border-color:{color}'>{html.escape(st.upper())}</span></td>"
            f"<td><code>{html.escape(sha)}</code></td>"
            f"<td>{rel_link}</td>"
            f"<td><form method='post' action='/trigger'><input type='hidden' name='repo' value='{html.escape(name)}'>"
            f"<button type='submit'>Build</button></form></td>"
            f"</tr>"
        )

    table_body = "\n".join(rows_html) if rows_html else "<tr><td colspan='6' class='muted'>No matching repos discovered yet.</td></tr>"
    log_text = html.escape("\n".join(logs_snapshot)) if logs_snapshot else "Waiting for events..."
    tok_status = "CONFIGURED" if GITHUB_TOKEN else "MISSING"
    tok_color = "#3fb950" if GITHUB_TOKEN else "#f85149"

    return f"""<!doctype html>
<html>
<head>
  <meta charset="utf-8">
  <meta http-equiv="refresh" content="15">
  <title>PocketDock Auto-Release Runner</title>
  <style>
    body {{ font-family: ui-monospace, SFMono-Regular, Menlo, monospace; background:#0d1117; color:#e6edf3; margin:0; padding:16px; font-size:13px; }}
    h1 {{ font-size:16px; margin:0 0 12px 0; display:flex; align-items:center; gap:10px; }}
    .card {{ background:#161b22; border:1px solid #30363d; border-radius:6px; padding:12px; margin-bottom:12px; }}
    .badge {{ border:1px solid #30363d; border-radius:4px; padding:2px 6px; font-size:10px; font-weight:bold; }}
    .muted {{ color:#8b949e; }}
    .err {{ color:#f85149; font-size:11px; margin-top:4px; }}
    table {{ width:100%; border-collapse:collapse; }}
    th, td {{ text-align:left; padding:8px; border-bottom:1px solid #21262d; vertical-align:top; }}
    th {{ color:#8b949e; font-size:11px; text-transform:uppercase; }}
    a {{ color:#58a6ff; text-decoration:none; }}
    button {{ background:#21262d; color:#e6edf3; border:1px solid #30363d; border-radius:4px; padding:4px 10px; cursor:pointer; font-family:inherit; font-size:11px; }}
    button:hover {{ border-color:#58a6ff; }}
    pre {{ background:#06090e; border:1px solid #30363d; border-radius:4px; padding:10px; overflow:auto; max-height:420px; font-size:11px; line-height:1.45; margin:0; }}
  </style>
</head>
<body>
  <h1>PocketDock Auto-Release Runner
    <span class="badge" style="color:{tok_color};border-color:{tok_color}">TOKEN {tok_status}</span>
    <span class="badge">ACCOUNT: {html.escape(owner)}</span>
  </h1>
  <div class="card">
    <div class="muted" style="margin-bottom:8px;">
      POLL {POLL_INTERVAL_SEC}s &nbsp;|&nbsp; AUTO_DISCOVER {str(AUTO_DISCOVER).lower()} &nbsp;|&nbsp; ACTIVE BUILD: {html.escape(current or 'idle')}
    </div>
    <table>
      <thead><tr><th>Repository</th><th>Branch</th><th>Status</th><th>SHA</th><th>Release</th><th>Action</th></tr></thead>
      <tbody>{table_body}</tbody>
    </table>
  </div>
  <div class="card">
    <div class="muted" style="margin-bottom:6px;">LIVE LOGS (last 120 lines)</div>
    <pre>{log_text}</pre>
  </div>
</body>
</html>"""


class Handler(BaseHTTPRequestHandler):
    def log_message(self, fmt: str, *args: Any) -> None:
        return  # Keep logs clean

    def _send(self, code: int, body: bytes, content_type: str = "text/plain; charset=utf-8") -> None:
        self.send_response(code)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self) -> None:
        if self.path == "/health":
            payload = {"ok": True, "tokenConfigured": bool(GITHUB_TOKEN), "building": STATE.current_build}
            self._send(200, json.dumps(payload).encode("utf-8"), "application/json")
            return
        if self.path == "/status":
            with STATE.lock:
                payload = {"owner": STATE.owner_login, "building": STATE.current_build, "repos": STATE.repos}
            self._send(200, json.dumps(payload, indent=2).encode("utf-8"), "application/json")
            return
        self._send(200, render_dashboard().encode("utf-8"), "text/html; charset=utf-8")

    def do_POST(self) -> None:
        length = int(self.headers.get("Content-Length", "0"))
        raw = self.rfile.read(min(length, 2 * 1024 * 1024))

        if self.path == "/trigger":
            params = urllib.parse.parse_qs(raw.decode("utf-8", errors="replace"))
            repo = (params.get("repo") or [""])[0].strip()
            if enqueue_build(repo):
                self.send_response(303)
                self.send_header("Location", "/")
                self.end_headers()
            else:
                self._send(400, b"Invalid or already-queued repository")
            return

        if self.path == "/webhook/github":
            if WEBHOOK_SECRET:
                sig = self.headers.get("X-Hub-Signature-256", "")
                if not verify_webhook_signature(WEBHOOK_SECRET, raw, sig):
                    self._send(401, b"Invalid signature")
                    return
            event = self.headers.get("X-GitHub-Event", "")
            if event == "ping":
                self._send(200, b'{"ok":true,"event":"ping"}', "application/json")
                return
            if event != "push":
                self._send(200, b'{"ok":true,"ignored":true}', "application/json")
                return
            try:
                payload = json.loads(raw.decode("utf-8"))
                full_name = payload["repository"]["full_name"]
                branch = payload.get("ref", "").removeprefix("refs/heads/")
                sha = payload.get("after", "")
                enqueue_build(full_name, branch, sha)
                self._send(202, b'{"ok":true,"queued":true}', "application/json")
            except Exception as e:
                self._send(400, json.dumps({"error": str(e)}).encode("utf-8"), "application/json")
            return

        self._send(404, b"Not found")


def main() -> None:
    WORK_DIR.mkdir(parents=True, exist_ok=True)
    STATE.log(f"Starting PocketDock HF Auto-Release Runner on :{PORT}")
    threading.Thread(target=builder_worker, daemon=True).start()
    threading.Thread(target=poller_loop, daemon=True).start()
    server = ThreadingHTTPServer(("0.0.0.0", PORT), Handler)
    server.serve_forever()


if __name__ == "__main__":
    main()
