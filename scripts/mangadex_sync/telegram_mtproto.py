"""Rate-limited Telethon MTProto uploader for private channel + Serverless bridge."""

from __future__ import annotations

import asyncio
import json
import os
import re
import tempfile
from pathlib import Path
from typing import Any, Dict, Optional, Tuple

from rate_limiter import RateLimiter

CAPTION_LIMIT = 1024


def short_tag(value: str, length: int = 8) -> str:
    cleaned = re.sub(r"[^a-zA-Z0-9]", "", value or "")
    return cleaned[:length].lower()


def build_page_caption(
    *,
    md_page_id: str,
    manga_id: str,
    chapter_id: str,
    mal_id: Optional[int],
    quality: str,
    page_index: int,
    byte_size: int,
    filename: str = "",
    tg_file_unique_id: Optional[str] = None,
) -> str:
    """Compact JSON caption (<=1024 chars) parsed by Serverless channel_post.js."""
    header: Dict[str, Any] = {
        "t": "pg",
        "p": md_page_id,
        "m": manga_id,
        "c": chapter_id,
        "mal": mal_id,
        "q": quality,
        "i": page_index,
        "sz": byte_size,
    }
    if filename:
        header["fn"] = filename[:64]
    tags = [f"#m_{short_tag(manga_id)}", f"#ch_{short_tag(chapter_id)}"]
    if mal_id is not None:
        tags.append(f"#mal_{mal_id}")
    if tg_file_unique_id:
        header["u"] = tg_file_unique_id
        tags.append(f"#u_{short_tag(tg_file_unique_id, 16)}")
    caption = json.dumps(header, separators=(",", ":"), ensure_ascii=False) + "\n" + " ".join(tags)
    return caption[:CAPTION_LIMIT]


def build_cover_caption(
    *,
    cover_id: str,
    manga_id: str,
    mal_id: Optional[int],
    filename: str,
    volume: str = "",
    tg_file_unique_id: Optional[str] = None,
) -> str:
    header: Dict[str, Any] = {
        "t": "cv",
        "cv": cover_id,
        "m": manga_id,
        "mal": mal_id,
        "fn": filename[:64],
        "v": volume[:16],
    }
    tags = [f"#m_{short_tag(manga_id)}", "#cover"]
    if mal_id is not None:
        tags.append(f"#mal_{mal_id}")
    if tg_file_unique_id:
        header["u"] = tg_file_unique_id
        tags.append(f"#u_{short_tag(tg_file_unique_id, 16)}")
    caption = json.dumps(header, separators=(",", ":"), ensure_ascii=False) + "\n" + " ".join(tags)
    return caption[:CAPTION_LIMIT]


def build_batch_caption(kind: str, batch_name: str, count: int) -> str:
    header = {"t": "batch", "k": kind, "name": batch_name, "n": count}
    caption = json.dumps(header, separators=(",", ":"), ensure_ascii=False) + f"\n#batch_{kind}"
    return caption[:CAPTION_LIMIT]


class TelegramMtprotoUploader:
    """Async Telethon client posting as a human admin so Serverless receives channel_post."""

    def __init__(
        self,
        *,
        api_id: int,
        api_hash: str,
        session_name: str,
        channel_id: int,
        limiter: RateLimiter,
    ) -> None:
        self.api_id = int(api_id)
        self.api_hash = str(api_hash)
        self.session_name = session_name
        self.channel_id = int(channel_id)
        self.limiter = limiter
        self._client = None
        self._entity = None

    async def connect(self) -> None:
        from telethon import TelegramClient

        self._client = TelegramClient(self.session_name, self.api_id, self.api_hash)
        await self._client.connect()
        if not await self._client.is_user_authorized():
            raise RuntimeError(
                "MTProto session not authorized yet. Run `python3 login_mtproto.py` once in the Terminal tab."
            )
        self._entity = await self._client.get_entity(self.channel_id)

    async def close(self) -> None:
        if self._client is not None:
            await self._client.disconnect()
            self._client = None

    async def _reconnect(self) -> None:
        if self._client is None:
            return
        try:
            await self._client.disconnect()
        except Exception:
            pass
        await self._client.connect()
        self._entity = await self._client.get_entity(self.channel_id)

    async def upload_bytes(
        self,
        data: bytes,
        *,
        filename: str,
        caption: str,
        edit_caption_fn=None,
    ) -> Tuple[int, str]:
        """Upload raw bytes as a document (lossless), delete temp file immediately.

        Returns (message_id, file_unique_id_or_doc_id).
        """
        from telethon import errors
        from telethon.tl import types

        if self._client is None or self._entity is None:
            raise RuntimeError("TelegramMtprotoUploader not connected")

        suffix = Path(filename).suffix or ".bin"
        tmp_path = None
        max_attempts = 8
        try:
            with tempfile.NamedTemporaryFile(prefix="md_", suffix=suffix, delete=False) as tf:
                tf.write(data)
                tmp_path = tf.name

            msg = None
            for attempt in range(1, max_attempts + 1):
                self.limiter.wait()
                try:
                    msg = await self._client.send_file(
                        self._entity,
                        tmp_path,
                        caption=caption[:CAPTION_LIMIT],
                        force_document=True,
                        attributes=[types.DocumentAttributeFilename(file_name=filename)],
                    )
                    break
                except errors.FloodWaitError as e:
                    delay = self.limiter.backoff(float(e.seconds), attempt=attempt, jitter_max=8.0)
                    print(f"[telegram] FloodWait {e.seconds}s; sleeping {delay:.1f}s")
                    await asyncio.sleep(delay)
                except Exception as exc:
                    if attempt == max_attempts:
                        raise
                    delay = self.limiter.backoff(None, attempt=attempt)
                    print(f"[telegram] upload error ({exc}); reconnecting & retrying in {delay:.1f}s ({attempt}/{max_attempts})")
                    await asyncio.sleep(delay)
                    try:
                        await self._reconnect()
                    except Exception as rec_exc:
                        print(f"[telegram] reconnect error ({rec_exc}); will retry")

            if msg is None:
                raise RuntimeError("Failed to upload file to Telegram")

            # Note: Bot API file_unique_id is generated server-side and delivered to the
            # Serverless bot in channel_post.document.file_unique_id. Locally in MTProto
            # we record document.id as a deterministic reference and msg.id for copying.
            doc_ref = ""
            try:
                if msg.document is not None:
                    doc_ref = f"mtproto:{msg.document.id}"
            except Exception:
                doc_ref = ""
            if edit_caption_fn and doc_ref:
                try:
                    self.limiter.wait()
                    new_cap = edit_caption_fn(doc_ref)[:CAPTION_LIMIT]
                    await self._client.edit_message(self._entity, msg.id, new_cap)
                except Exception as edit_exc:
                    print(f"[telegram] WARN: uploaded msg_id={msg.id} but caption edit failed ({edit_exc})")
            return int(msg.id), doc_ref
        finally:
            if tmp_path and os.path.exists(tmp_path):
                try:
                    os.remove(tmp_path)
                except OSError:
                    pass
        raise RuntimeError("Failed to upload file to Telegram")

    async def upload_json_batch(self, kind: str, batch_name: str, payload: Dict[str, Any]) -> Tuple[int, str]:
        raw = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        if len(raw) > 15 * 1024 * 1024:
            raise ValueError(f"Batch {batch_name} is {len(raw)} bytes (>15 MB safe limit for Serverless getFileContent)")
        count = len(payload.get("items") or [])
        caption = build_batch_caption(kind, batch_name, count)
        return await self.upload_bytes(raw, filename=batch_name, caption=caption)
