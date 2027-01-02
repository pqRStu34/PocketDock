---
title: MangaDex Sync Runner
emoji: 📚
colorFrom: green
colorTo: gray
sdk: docker
app_port: 7860
pinned: false
---

# MangaDex → PocketBase + Telegram 24/7 Runner (HF Docker Space)

Self-contained private Hugging Face Docker Space that runs `mangadex_sync` continuously with:
- Embedded **PocketBase v0.40.6** (or connects to an external `POCKETBASE_URL`)
- Exact cloud NTP clock & datacenter DNS (no Android kills, no QEMU clock drift!)
- Safe **SQLite online backups** (`state.db` + `pb_data/data.db`) auto-synced to a private **Hugging Face Dataset** (`STATE_BACKUP_REPO`) every 15 minutes and on shutdown
- Live status dashboard on port `7860` with **Pause / Resume**, **Backup Now**, **Download Backup (.zip)**, and **Upload Seed Backup (.zip)**

## 1. Export your existing Telegram session on your phone (no OTP needed)
Run this once inside PocketDock's VM Terminal:
```sh
cd /var/lib/pocketdock/workspace/mangadex_sync && python3 -c '
import asyncio, json
from telethon import TelegramClient
from telethon.sessions import StringSession
cfg = json.load(open("config.json"))
async def main():
    async with TelegramClient(cfg["telegram_session_name"], int(cfg["telegram_api_id"]), cfg["telegram_api_hash"]) as c:
        print(StringSession.save(c.session))
asyncio.run(main())
'
```
Copy the printed string into the HF Secret `TELEGRAM_STRING_SESSION`. *(Treat it like a password — never commit it anywhere!)*

## 2. Set Secrets & Variables in HF Space Settings

### Required Secrets
| Name | Value |
|---|---|
| `TELEGRAM_API_ID` | Your Telegram `api_id` integer |
| `TELEGRAM_API_HASH` | Your Telegram `api_hash` |
| `TELEGRAM_CHANNEL_ID` | Your private channel ID (e.g. `-1003660164464`) |
| `TELEGRAM_STRING_SESSION` | Output from Step 1 (or use `TELEGRAM_SESSION_B64` with base64 of `.session`) |
| `POCKETBASE_EMAIL` | Admin email for embedded (or external) PocketBase |
| `POCKETBASE_PASSWORD` | Admin password (min 10 chars for new embedded PocketBase) |

### Recommended Secrets (for persistent progress on free tier)
| Name | Value |
|---|---|
| `HF_TOKEN` | Fine-grained HF token with **Write** access to your private backup Dataset |
| `MAL_CLIENT_ID` | Your official MyAnimeList v2 Client ID |
| `STATE_BACKUP_REPO` | Private HF Dataset repo, e.g. `yourname/mangadex-sync-state` |

### Optional Variables (defaults shown)
| Name | Default | Notes |
|---|---|---|
| `POCKETBASE_URL` | `http://127.0.0.1:8090` | Leave blank for embedded PocketBase, or point to an external PocketBase URL |
| `YEAR_FROM` | `2020` | Start publication year |
| `YEAR_TO` | `2026` | End publication year |
| `STATUSES` | `completed,ongoing` | Comma-separated statuses |
| `TRANSLATED_LANGUAGES` | `en` | Comma-separated languages |
| `CONTENT_RATINGS` | `safe,suggestive,erotica,pornographic` | Comma-separated ratings |
| `UPLOAD_COVERS` | `true` | `true` / `false` |
| `SYNC_ALL_COVERS` | `true` | Fetch all volume covers |
| `ONE_COVER_PER_VOLUME` | `true` | 1 original-language cover per volume |
| `UPLOAD_PAGES` | `false` | Set `true` only when syncing chapter pages |
| `QUALITY` | `data` | `data` (original) or `data-saver` |
| `MANGA_BATCH_SIZE` | `25` | Checkpoint batch size |
| `TELEGRAM_MIN_INTERVAL_SEC` | `3.2` | Safe Telegram spacing |
| `BACKUP_INTERVAL_MIN` | `15` | Auto-backup interval to `STATE_BACKUP_REPO` |
| `AUTO_START` | `true` | Auto-start sync when Space boots |

## 3. Keep your phone's progress (zero re-uploads!)
1. Inside PocketDock's PocketBase UI (`http://127.0.0.1:8090/_/`), go to **Settings → Backups → Create backup** and download the `.zip` (or grab `data.db` + `state.db`).
2. Package `state.db` and `pb_data/data.db` into a single `backup.zip` (either from your phone or directly via the Space dashboard's **Upload Backup (.zip)** button!).
3. Once uploaded, the Space restarts PocketBase & `sync.py` with your exact progress and skips every manga/cover you already uploaded!

## 4. Keep a free HF Space awake 24/7
Free CPU Spaces (`cpu-basic`) sleep after **48 hours without HTTP traffic**.
- If you want zero sleep, ping `https://<your-space>.hf.space/health` every 30 minutes using a free monitor (like `cron-job.org`). For a **private** Space, add header `Authorization: Bearer <HF_READ_TOKEN>`.
- Even if the Space ever restarts or rebuilds, `STATE_BACKUP_REPO` automatically restores `state.db` + `pb_data/data.db` on startup.
