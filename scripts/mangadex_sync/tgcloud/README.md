# Telegram Serverless Companion Bot (`tgcloud`)

Receives human-admin `channel_post` updates sent by `sync.py` (via Telethon MTProto `api_id` + `api_hash`) and writes lossless MangaDex metadata, MAL IDs, and bidirectional `md_page_id` ↔ `tg_file_unique_id` / `tg_file_id` / `tg_msg_id` rows into Telegram Serverless SQLite (`sdk/db`).

## Deploy
1. In `@BotFather`, enable **Serverless** for your bot and copy the **CLI Access Token**.
2. On any machine with Node 18+:
   ```bash
   npm create @tgcloud/bot mangadex_bot
   cd mangadex_bot
   # Copy schema.js and handlers/*.js from this folder into ./tgcloud/
   npx tgcloud login
   npx tgcloud push
   npx tgcloud migrate
   ```
3. Add the bot as an **Admin** of your private storage channel (posting/reading permissions).
4. Send `/setchannel -100YOUR_CHANNEL_ID` to your bot in a private chat (locks admin ownership to you and sets the allowed source channel).
5. Run `sync.py` from PocketDock (**Files** tab) — every batch `.json` manifest and image uploaded by your MTProto user account will automatically trigger `channel_post.js` and populate your Serverless SQLite database.

## Verify
- `/stats` — row counts for `manga`, `chapters`, `covers`, `pages`, `tags`
- `/manga <uuid>` — metadata summary + cover
- `/mal <mal_id>` — reverse lookup by MyAnimeList ID
- `/page <md_page_id>` — fetch image & IDs by canonical MangaDex page ID
- `/file <tg_file_unique_id>` — reverse lookup by Telegram global `file_unique_id`

## Important Note
Telegram Serverless is in early access with **unpublished database size quotas** and no built-in SQLite export tool. Keep all `batch_*.json` manifest files in your private channel as your permanent backup so the DB can always be replayed.
