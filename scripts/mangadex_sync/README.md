# MangaDex → Telegram MTProto → Telegram Serverless SQLite

Rate-limited, resumable Python ingestion pipeline designed for PocketDock's **Files** tab, defaulting to **English-only chapters & English-available manga** (`translated_languages: ["en"]`, `only_manga_with_lang: true`).

## Files
- `requirements.txt` — pure-Python (`requests`, `telethon`) for fast Alpine ARM64 install.
- `config.example.json` — copy to `config.json` and fill in your credentials.
- `login_mtproto.py` — one-time interactive OTP / 2FA login (run in **Terminal** tab).
- `sync.py` — main runner (`--mode test`, `--mode metadata`, `--mode manga --id <uuid>`, `--mode status`, `--lang en`).
- `lookup.py` — bidirectional lookup by `--md-page-id`, `--tg-id`, or `--mal-id`.
- `tgcloud/` — Telegram Serverless (`sdk/db`) bot receiving `channel_post` updates from your human MTProto account.

## Quick Start on PocketDock
1. Open **Files** tab → tap **+ Python**.
2. Create folder `mangadex_sync`, import these files into it (and copy `config.example.json` → `config.json` with your `telegram_api_id`, `telegram_api_hash`, and private channel `-100...`).
3. Tap **Run** (▶) on `requirements.txt`.
4. Open **Terminal** tab:
   ```sh
   cd /var/lib/pocketdock/workspace/mangadex_sync
   python3 login_mtproto.py
   ```
5. Deploy `tgcloud/` (see `tgcloud/README.md`), add the Serverless bot as Admin of the private channel, and send `/setchannel -100...` to it.
6. Test with 3 English titles first:
   ```sh
   python3 sync.py --mode test
   ```
7. Run the full English metadata sync in **Files** tab (**BG** 🚀 button on `sync.py`, or Terminal: `python3 sync.py --mode metadata`).
