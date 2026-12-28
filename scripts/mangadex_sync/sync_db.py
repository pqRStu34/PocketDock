"""Local SQLite WAL checkpoint DB for resumable MangaDex -> Telegram sync."""

from __future__ import annotations

import json
import sqlite3
import time
from pathlib import Path
from typing import Any, Dict, List, Optional


SCHEMA_SQL = """
PRAGMA journal_mode=WAL;
PRAGMA synchronous=NORMAL;
PRAGMA foreign_keys=ON;

CREATE TABLE IF NOT EXISTS sync_state (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL,
    updated_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS rate_state (
    name TEXT PRIMARY KEY,
    next_allowed_at REAL NOT NULL DEFAULT 0.0
);

CREATE TABLE IF NOT EXISTS mal_cache (
    manga_id TEXT PRIMARY KEY,
    query TEXT NOT NULL,
    mal_id INTEGER,
    source TEXT NOT NULL,
    raw_json TEXT,
    checked_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS sent_manga (
    manga_id TEXT PRIMARY KEY,
    mal_id INTEGER,
    status TEXT,
    updated_at_md TEXT,
    tg_msg_id INTEGER,
    batch_name TEXT,
    synced_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS sent_chapters (
    chapter_id TEXT PRIMARY KEY,
    manga_id TEXT NOT NULL,
    updated_at_md TEXT,
    tg_msg_id INTEGER,
    batch_name TEXT,
    synced_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS sent_covers (
    cover_id TEXT PRIMARY KEY,
    manga_id TEXT NOT NULL,
    filename TEXT NOT NULL,
    tg_msg_id INTEGER,
    tg_file_unique_id TEXT,
    synced_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS sent_pages (
    md_page_id TEXT PRIMARY KEY,
    chapter_id TEXT NOT NULL,
    manga_id TEXT NOT NULL,
    mal_id INTEGER,
    quality TEXT NOT NULL,
    page_index INTEGER NOT NULL,
    filename TEXT NOT NULL,
    sha256 TEXT,
    byte_size INTEGER NOT NULL DEFAULT 0,
    tg_channel_id INTEGER,
    tg_msg_id INTEGER,
    tg_file_unique_id TEXT,
    uploaded_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_sent_pages_unique_id ON sent_pages(tg_file_unique_id);
CREATE INDEX IF NOT EXISTS idx_sent_pages_chapter ON sent_pages(chapter_id);
CREATE INDEX IF NOT EXISTS idx_sent_pages_mal ON sent_pages(mal_id);
CREATE INDEX IF NOT EXISTS idx_sent_manga_mal ON sent_manga(mal_id);
CREATE INDEX IF NOT EXISTS idx_sent_chapters_manga ON sent_chapters(manga_id);
"""


def make_md_page_id(chapter_id: str, quality: str, page_index: int, filename: str) -> str:
    """Deterministic canonical page identifier (MangaDex pages have no UUID)."""
    return f"{chapter_id}:{quality}:{page_index:04d}:{filename}"


class SyncDB:
    def __init__(self, path: str | Path = "state.db") -> None:
        self.path = str(path)
        self.conn = sqlite3.connect(self.path, timeout=30.0)
        self.conn.row_factory = sqlite3.Row
        self.conn.executescript(SCHEMA_SQL)
        self._migrate_schema()
        self.conn.commit()

    def _migrate_schema(self) -> None:
        cols = {
            row["name"]
            for row in self.conn.execute("PRAGMA table_info(sent_manga)").fetchall()
        }
        if "status" not in cols:
            self.conn.execute("ALTER TABLE sent_manga ADD COLUMN status TEXT")

    def reset_all(self) -> None:
        """Clear sync/dedup checkpoint tables while keeping rate_state cooldowns intact."""
        for tbl in ("sync_state", "mal_cache", "sent_manga", "sent_chapters", "sent_covers", "sent_pages"):
            self.conn.execute(f"DELETE FROM {tbl}")
        self.conn.commit()

    def close(self) -> None:
        self.conn.close()

    def get_state(self, key: str, default: Optional[str] = None) -> Optional[str]:
        row = self.conn.execute("SELECT value FROM sync_state WHERE key = ?", (key,)).fetchone()
        return row["value"] if row else default

    def set_state(self, key: str, value: str) -> None:
        self.conn.execute(
            """
            INSERT INTO sync_state(key, value, updated_at) VALUES (?, ?, ?)
            ON CONFLICT(key) DO UPDATE SET value=excluded.value, updated_at=excluded.updated_at
            """,
            (key, value, int(time.time())),
        )
        self.conn.commit()

    def next_seq(self, key: str) -> int:
        cur = int(self.get_state(key, "0") or "0") + 1
        self.set_state(key, str(cur))
        return cur

    def get_next_allowed_at(self, name: str) -> float:
        row = self.conn.execute("SELECT next_allowed_at FROM rate_state WHERE name = ?", (name,)).fetchone()
        return float(row["next_allowed_at"]) if row else 0.0

    def set_next_allowed_at(self, name: str, ts: float) -> None:
        self.conn.execute(
            """
            INSERT INTO rate_state(name, next_allowed_at) VALUES (?, ?)
            ON CONFLICT(name) DO UPDATE SET next_allowed_at=excluded.next_allowed_at
            """,
            (name, float(ts)),
        )
        self.conn.commit()

    def get_mal_cache(self, manga_id: str) -> Optional[Dict[str, Any]]:
        row = self.conn.execute("SELECT * FROM mal_cache WHERE manga_id = ?", (manga_id,)).fetchone()
        return dict(row) if row else None

    def put_mal_cache(
        self,
        manga_id: str,
        query: str,
        mal_id: Optional[int],
        source: str,
        raw_obj: Any = None,
    ) -> None:
        raw_json = json.dumps(raw_obj, ensure_ascii=False) if raw_obj is not None else None
        self.conn.execute(
            """
            INSERT INTO mal_cache(manga_id, query, mal_id, source, raw_json, checked_at)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT(manga_id) DO UPDATE SET
                query=excluded.query,
                mal_id=excluded.mal_id,
                source=excluded.source,
                raw_json=excluded.raw_json,
                checked_at=excluded.checked_at
            """,
            (manga_id, query, mal_id, source, raw_json, int(time.time())),
        )
        self.conn.commit()

    def is_manga_synced(self, manga_id: str, updated_at_md: Optional[str]) -> bool:
        row = self.conn.execute(
            "SELECT status, updated_at_md FROM sent_manga WHERE manga_id = ?",
            (manga_id,),
        ).fetchone()
        if not row:
            return False
        if (row["status"] or "").strip().lower() == "completed":
            return True
        return bool(updated_at_md and row["updated_at_md"] == updated_at_md)

    def mark_manga_batch(self, items: List[Dict[str, Any]], tg_msg_id: int, batch_name: str) -> None:
        now = int(time.time())
        self.conn.executemany(
            """
            INSERT INTO sent_manga(manga_id, mal_id, status, updated_at_md, tg_msg_id, batch_name, synced_at)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(manga_id) DO UPDATE SET
                mal_id=excluded.mal_id,
                status=COALESCE(NULLIF(excluded.status, ''), sent_manga.status),
                updated_at_md=excluded.updated_at_md,
                tg_msg_id=excluded.tg_msg_id,
                batch_name=excluded.batch_name,
                synced_at=excluded.synced_at
            """,
            [
                (
                    it["id"],
                    it.get("mal_id"),
                    it.get("status") or "",
                    it.get("updated_at"),
                    tg_msg_id,
                    batch_name,
                    now,
                )
                for it in items
            ],
        )
        self.conn.commit()

    def is_chapter_synced(self, chapter_id: str, updated_at_md: Optional[str]) -> bool:
        row = self.conn.execute(
            "SELECT updated_at_md FROM sent_chapters WHERE chapter_id = ?",
            (chapter_id,),
        ).fetchone()
        return bool(row and updated_at_md and row["updated_at_md"] == updated_at_md)

    def mark_chapter_batch(self, items: List[Dict[str, Any]], tg_msg_id: int, batch_name: str) -> None:
        now = int(time.time())
        self.conn.executemany(
            """
            INSERT INTO sent_chapters(chapter_id, manga_id, updated_at_md, tg_msg_id, batch_name, synced_at)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT(chapter_id) DO UPDATE SET
                manga_id=excluded.manga_id,
                updated_at_md=excluded.updated_at_md,
                tg_msg_id=excluded.tg_msg_id,
                batch_name=excluded.batch_name,
                synced_at=excluded.synced_at
            """,
            [
                (it["id"], it["manga_id"], it.get("updated_at"), tg_msg_id, batch_name, now)
                for it in items
            ],
        )
        self.conn.commit()

    def has_cover(self, cover_id: str) -> bool:
        row = self.conn.execute("SELECT 1 FROM sent_covers WHERE cover_id = ?", (cover_id,)).fetchone()
        return row is not None

    def mark_cover(self, cover_id: str, manga_id: str, filename: str, tg_msg_id: int, tg_file_unique_id: str) -> None:
        self.conn.execute(
            """
            INSERT INTO sent_covers(cover_id, manga_id, filename, tg_msg_id, tg_file_unique_id, synced_at)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT(cover_id) DO UPDATE SET
                tg_msg_id=excluded.tg_msg_id,
                tg_file_unique_id=excluded.tg_file_unique_id,
                synced_at=excluded.synced_at
            """,
            (cover_id, manga_id, filename, tg_msg_id, tg_file_unique_id, int(time.time())),
        )
        self.conn.commit()

    def has_page(self, md_page_id: str) -> bool:
        row = self.conn.execute("SELECT 1 FROM sent_pages WHERE md_page_id = ?", (md_page_id,)).fetchone()
        return row is not None

    def mark_page(self, record: Dict[str, Any]) -> None:
        self.conn.execute(
            """
            INSERT INTO sent_pages(
                md_page_id, chapter_id, manga_id, mal_id, quality, page_index,
                filename, sha256, byte_size, tg_channel_id, tg_msg_id,
                tg_file_unique_id, uploaded_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(md_page_id) DO UPDATE SET
                sha256=excluded.sha256,
                byte_size=excluded.byte_size,
                tg_channel_id=excluded.tg_channel_id,
                tg_msg_id=excluded.tg_msg_id,
                tg_file_unique_id=excluded.tg_file_unique_id,
                uploaded_at=excluded.uploaded_at
            """,
            (
                record["md_page_id"],
                record["chapter_id"],
                record["manga_id"],
                record.get("mal_id"),
                record["quality"],
                int(record["page_index"]),
                record["filename"],
                record.get("sha256"),
                int(record.get("byte_size", 0)),
                record.get("tg_channel_id"),
                record.get("tg_msg_id"),
                record.get("tg_file_unique_id"),
                int(time.time()),
            ),
        )
        self.conn.commit()

    def get_by_md_page_id(self, md_page_id: str) -> Optional[Dict[str, Any]]:
        row = self.conn.execute("SELECT * FROM sent_pages WHERE md_page_id = ?", (md_page_id,)).fetchone()
        return dict(row) if row else None

    def get_by_tg_unique_id(self, tg_file_unique_id: str) -> Optional[Dict[str, Any]]:
        row = self.conn.execute(
            "SELECT * FROM sent_pages WHERE tg_file_unique_id = ?",
            (tg_file_unique_id,),
        ).fetchone()
        if row:
            return {"type": "page", **dict(row)}
        cov = self.conn.execute(
            "SELECT * FROM sent_covers WHERE tg_file_unique_id = ?",
            (tg_file_unique_id,),
        ).fetchone()
        return {"type": "cover", **dict(cov)} if cov else None

    def get_manga_by_mal_id(self, mal_id: int) -> List[Dict[str, Any]]:
        rows = self.conn.execute("SELECT * FROM sent_manga WHERE mal_id = ?", (int(mal_id),)).fetchall()
        return [dict(r) for r in rows]

    def summary(self) -> Dict[str, Any]:
        counts = {}
        for tbl in ("sent_manga", "sent_chapters", "sent_covers", "sent_pages", "mal_cache"):
            counts[tbl] = self.conn.execute(f"SELECT COUNT(*) FROM {tbl}").fetchone()[0]
        return {
            "counts": counts,
            "manga_cursor_created_at": self.get_state("manga_cursor_created_at"),
            "batch_seq": self.get_state("batch_seq", "0"),
        }
