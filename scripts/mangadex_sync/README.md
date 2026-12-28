# MangaDex → PocketBase + Telegram MTProto (`mangavault`)

Rate-limited, resumable Python pipeline for PocketDock's **Files** tab, defaulting to **English-only chapters & English-available manga** (`translated_languages: ["en"]`, `only_manga_with_lang: true`).

- **Database:** Local **PocketBase** (`http://127.0.0.1:8090`) — auto-creates `md_tags`, `md_manga`, `md_covers`, `md_chapters`, and `md_pages` collections with indexes and lossless `raw_json` (easy to migrate to Supabase Postgres later).
- **Storage:** Private Telegram channel (`mangavault`, via your existing `mangadex_uploader.session` MTProto session — no bot or `tgcloud` required!).

## Files Needed in PocketDock (`mangadex_sync/`)
- `requirements.txt`, `config.json` (from `config.example.json`)
- `rate_limiter.py`, `sync_db.py`, `mangadex_client.py`, `mal_client.py`, `telegram_mtproto.py`, `pocketbase_sync.py`
- `login_mtproto.py`, `sync.py`, `lookup.py`
- Keep your existing **`mangadex_uploader.session`** — no need to log in again!

## Config Fields to Add to Existing `config.json`
```json
"telegram_upload_json_batches": false,
"pocketbase_enabled": true,
"pocketbase_url": "http://127.0.0.1:8090",
"pocketbase_email": "thrajsingha11@gmail.com",
"pocketbase_password": "YOUR_POCKETBASE_ADMIN_PASSWORD",
"sync_all_covers": true,
"year_from": 2010,
"year_to": 2020,
"statuses": ["completed", "ongoing"]
```
- `year_from` / `year_to` filter MangaDex's **publication year** (e.g. One Piece is `1997`, `ongoing`), not chapter upload date.
- `sync_all_covers: true` fetches every volume/locale cover from `GET /cover?manga[]=<id>` instead of just the single main cover.
- Widening the range later (e.g. `2010–2020` → `1980–2020`) automatically skips already-synced `completed` manga and already-uploaded covers using **both** `state.db` and PocketBase.

## Reset Test DB & Run
```sh
cd /var/lib/pocketdock/workspace/mangadex_sync
python3 sync.py --mode reset-db --yes    # empties md_* collections + state.db (keeps config.json & .session!)
python3 sync.py --mode test               # test 3 manga with all covers
python3 sync.py --mode metadata           # run configured year_from..year_to batch
```
You can also override yearly settings per run without editing `config.json`:
```sh
python3 sync.py --mode metadata --year-from 2010 --year-to 2020 --status completed,ongoing
```
Then refresh PocketBase (`http://127.0.0.1:8090/_/`) and open `md_tags`, `md_manga`, and `md_covers`!
