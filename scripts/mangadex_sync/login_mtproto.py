"""One-time interactive MTProto login helper (run in PocketDock Terminal tab)."""

from __future__ import annotations

import asyncio
import json
from pathlib import Path


async def main() -> None:
    cfg_path = Path("config.json")
    if not cfg_path.exists():
        raise SystemExit("config.json not found. Copy config.example.json -> config.json and fill in api_id, api_hash, channel_id.")
    cfg = json.loads(cfg_path.read_text(encoding="utf-8"))
    api_id = int(cfg["telegram_api_id"])
    api_hash = str(cfg["telegram_api_hash"]).strip()
    session_name = str(cfg.get("telegram_session_name", "mangadex_uploader"))
    channel_id = int(cfg["telegram_channel_id"])

    if not api_id or not api_hash:
        raise SystemExit("Set telegram_api_id and telegram_api_hash in config.json (from https://my.telegram.org).")

    from telethon import TelegramClient

    client = TelegramClient(session_name, api_id, api_hash)
    await client.start()
    me = await client.get_me()
    print(f"Logged in as: {me.first_name} (id={me.id}, username=@{me.username or 'none'})")
    entity = await client.get_entity(channel_id)
    title = getattr(entity, "title", str(channel_id))
    print(f"Verified private channel access: {title} (id={channel_id})")
    print(f"Saved session file: {session_name}.session")
    await client.disconnect()


if __name__ == "__main__":
    asyncio.run(main())
