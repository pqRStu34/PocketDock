"""PocketBase v0.23+ (v0.43.x) REST client with auto-created collections and idempotent upserts."""

from __future__ import annotations

import hashlib
import time
from typing import Any, Dict, List, Optional

import requests


def pb_record_id(key: str) -> str:
    """Deterministic 15-char lowercase alphanumeric ID matching PocketBase's default id pattern."""
    return hashlib.sha256(key.encode("utf-8")).hexdigest()[:15]


COLLECTION_SCHEMAS: List[Dict[str, Any]] = [
    {
        "name": "md_tags",
        "type": "base",
        "fields": [
            {"name": "md_id", "type": "text", "required": True},
            {"name": "name", "type": "text"},
            {"name": "group_name", "type": "text"},
            {"name": "raw_json", "type": "json", "maxSize": 1048576},
        ],
        "indexes": [
            "CREATE UNIQUE INDEX idx_md_tags_md_id ON md_tags (md_id)",
        ],
        "listRule": "",
        "viewRule": "",
        "createRule": None,
        "updateRule": None,
        "deleteRule": None,
    },
    {
        "name": "md_manga",
        "type": "base",
        "fields": [
            {"name": "md_id", "type": "text", "required": True},
            {"name": "title", "type": "text"},
            {"name": "mal_id", "type": "number"},
            {"name": "mal_source", "type": "text"},
            {"name": "anilist_id", "type": "text"},
            {"name": "status", "type": "text"},
            {"name": "year", "type": "number"},
            {"name": "content_rating", "type": "text"},
            {"name": "original_language", "type": "text"},
            {"name": "created_at_md", "type": "text"},
            {"name": "updated_at_md", "type": "text"},
            {"name": "stats_json", "type": "json", "maxSize": 1048576},
            {"name": "raw_json", "type": "json", "maxSize": 5242880},
        ],
        "indexes": [
            "CREATE UNIQUE INDEX idx_md_manga_md_id ON md_manga (md_id)",
            "CREATE INDEX idx_md_manga_mal_id ON md_manga (mal_id)",
            "CREATE INDEX idx_md_manga_updated ON md_manga (updated_at_md)",
        ],
        "listRule": "",
        "viewRule": "",
        "createRule": None,
        "updateRule": None,
        "deleteRule": None,
    },
    {
        "name": "md_covers",
        "type": "base",
        "fields": [
            {"name": "cover_id", "type": "text", "required": True},
            {"name": "manga_id", "type": "text", "required": True},
            {"name": "mal_id", "type": "number"},
            {"name": "volume", "type": "text"},
            {"name": "locale", "type": "text"},
            {"name": "description", "type": "text"},
            {"name": "filename", "type": "text"},
            {"name": "tg_channel_id", "type": "number"},
            {"name": "tg_msg_id", "type": "number"},
            {"name": "tg_doc_id", "type": "text"},
        ],
        "indexes": [
            "CREATE UNIQUE INDEX idx_md_covers_cover_id ON md_covers (cover_id)",
            "CREATE INDEX idx_md_covers_manga_id ON md_covers (manga_id)",
            "CREATE INDEX idx_md_covers_tg_doc_id ON md_covers (tg_doc_id)",
        ],
        "listRule": "",
        "viewRule": "",
        "createRule": None,
        "updateRule": None,
        "deleteRule": None,
    },
    {
        "name": "md_chapters",
        "type": "base",
        "fields": [
            {"name": "chapter_id", "type": "text", "required": True},
            {"name": "manga_id", "type": "text", "required": True},
            {"name": "mal_id", "type": "number"},
            {"name": "volume", "type": "text"},
            {"name": "chapter", "type": "text"},
            {"name": "title", "type": "text"},
            {"name": "lang", "type": "text"},
            {"name": "pages_count", "type": "number"},
            {"name": "publish_at", "type": "text"},
            {"name": "updated_at_md", "type": "text"},
            {"name": "raw_json", "type": "json", "maxSize": 2097152},
        ],
        "indexes": [
            "CREATE UNIQUE INDEX idx_md_chapters_chapter_id ON md_chapters (chapter_id)",
            "CREATE INDEX idx_md_chapters_manga_id ON md_chapters (manga_id)",
            "CREATE INDEX idx_md_chapters_lang ON md_chapters (lang)",
        ],
        "listRule": "",
        "viewRule": "",
        "createRule": None,
        "updateRule": None,
        "deleteRule": None,
    },
    {
        "name": "md_pages",
        "type": "base",
        "fields": [
            {"name": "md_page_id", "type": "text", "required": True},
            {"name": "chapter_id", "type": "text", "required": True},
            {"name": "manga_id", "type": "text", "required": True},
            {"name": "mal_id", "type": "number"},
            {"name": "quality", "type": "text"},
            {"name": "page_index", "type": "number"},
            {"name": "filename", "type": "text"},
            {"name": "sha256", "type": "text"},
            {"name": "byte_size", "type": "number"},
            {"name": "tg_channel_id", "type": "number"},
            {"name": "tg_msg_id", "type": "number"},
            {"name": "tg_doc_id", "type": "text"},
        ],
        "indexes": [
            "CREATE UNIQUE INDEX idx_md_pages_md_page_id ON md_pages (md_page_id)",
            "CREATE INDEX idx_md_pages_chapter_id ON md_pages (chapter_id)",
            "CREATE INDEX idx_md_pages_manga_id ON md_pages (manga_id)",
            "CREATE INDEX idx_md_pages_mal_id ON md_pages (mal_id)",
            "CREATE INDEX idx_md_pages_tg_doc_id ON md_pages (tg_doc_id)",
        ],
        "listRule": "",
        "viewRule": "",
        "createRule": None,
        "updateRule": None,
        "deleteRule": None,
    },
]


class PocketBaseClient:
    def __init__(
        self,
        base_url: str,
        email: str,
        password: str,
        *,
        session: Optional[requests.Session] = None,
        timeout: float = 30.0,
    ) -> None:
        self.base_url = (base_url or "").rstrip("/")
        self.email = (email or "").strip()
        self.password = password or ""
        if not self.base_url or not self.email or not self.password:
            raise ValueError(
                "PocketBase requires pocketbase_url, pocketbase_email, and pocketbase_password in config.json"
            )
        self.session = session or requests.Session()
        self._owns_session = session is None
        self.timeout = timeout
        self.token: str = ""

    def _reset_connections(self) -> None:
        if self._owns_session:
            try:
                self.session.close()
            except Exception:
                pass

    def _headers(self) -> Dict[str, str]:
        hdrs = {"Content-Type": "application/json"}
        if self.token:
            hdrs["Authorization"] = self.token
        return hdrs

    def authenticate(self, max_retries: int = 6) -> None:
        for attempt in range(1, max_retries + 1):
            try:
                resp = self.session.post(
                    f"{self.base_url}/api/collections/_superusers/auth-with-password",
                    json={"identity": self.email, "password": self.password},
                    timeout=self.timeout,
                )
            except (requests.ConnectionError, requests.Timeout, requests.exceptions.ChunkedEncodingError) as exc:
                self._reset_connections()
                if attempt == max_retries:
                    raise
                delay = min(30.0, 2.0 ** attempt)
                print(f"[pb] auth connection error ({exc}); retrying in {delay:.0f}s ({attempt}/{max_retries})")
                time.sleep(delay)
                continue
            if resp.status_code >= 500 and attempt < max_retries:
                delay = min(30.0, 2.0 ** attempt)
                print(f"[pb] auth HTTP {resp.status_code}; retrying in {delay:.0f}s ({attempt}/{max_retries})")
                time.sleep(delay)
                continue
            if resp.status_code >= 400:
                raise RuntimeError(f"PocketBase auth failed (HTTP {resp.status_code}): {resp.text[:300]}")
            self.token = str(resp.json().get("token") or "")
            if not self.token:
                raise RuntimeError("PocketBase auth response missing token")
            return

    def _request(
        self,
        method: str,
        path: str,
        *,
        json_body: Any = None,
        retry_auth: bool = True,
        max_retries: int = 6,
    ) -> requests.Response:
        if not self.token:
            self.authenticate()
        for attempt in range(1, max_retries + 1):
            try:
                resp = self.session.request(
                    method,
                    f"{self.base_url}{path}",
                    headers=self._headers(),
                    json=json_body,
                    timeout=self.timeout,
                )
            except (requests.ConnectionError, requests.Timeout, requests.exceptions.ChunkedEncodingError) as exc:
                self._reset_connections()
                if attempt == max_retries:
                    raise
                delay = min(30.0, 2.0 ** attempt)
                print(f"[pb] {method} {path} connection error ({exc}); retrying in {delay:.0f}s ({attempt}/{max_retries})")
                time.sleep(delay)
                continue
            if resp.status_code == 401 and retry_auth:
                self.authenticate()
                return self._request(method, path, json_body=json_body, retry_auth=False, max_retries=max_retries)
            if resp.status_code >= 500 and attempt < max_retries:
                delay = min(30.0, 2.0 ** attempt)
                print(f"[pb] {method} {path} HTTP {resp.status_code}; retrying in {delay:.0f}s ({attempt}/{max_retries})")
                time.sleep(delay)
                continue
            return resp
        raise RuntimeError(f"PocketBase exhausted retries for {method} {path}")

    def ensure_collections(self) -> List[str]:
        """Auto-create missing md_* collections in PocketBase."""
        created: List[str] = []
        for schema in COLLECTION_SCHEMAS:
            name = schema["name"]
            check = self._request("GET", f"/api/collections/{name}")
            if check.status_code == 200:
                continue
            if check.status_code != 404:
                raise RuntimeError(f"PocketBase check {name} failed ({check.status_code}): {check.text[:300]}")
            resp = self._request("POST", "/api/collections", json_body=schema)
            if resp.status_code >= 400:
                raise RuntimeError(f"PocketBase create {name} failed ({resp.status_code}): {resp.text[:400]}")
            created.append(name)
        return created

    def reset_collections(self) -> List[str]:
        """Delete and recreate all md_* collections cleanly (empties PocketBase test data)."""
        recreated: List[str] = []
        for schema in COLLECTION_SCHEMAS:
            name = schema["name"]
            resp = self._request("DELETE", f"/api/collections/{name}")
            if resp.status_code not in (200, 204, 404):
                raise RuntimeError(f"PocketBase delete {name} failed ({resp.status_code}): {resp.text[:300]}")
        for schema in COLLECTION_SCHEMAS:
            name = schema["name"]
            resp = self._request("POST", "/api/collections", json_body=schema)
            if resp.status_code >= 400:
                raise RuntimeError(f"PocketBase create {name} failed ({resp.status_code}): {resp.text[:400]}")
            recreated.append(name)
        return recreated

    def get_record(self, collection: str, key: str) -> Optional[Dict[str, Any]]:
        rec_id = pb_record_id(key)
        resp = self._request("GET", f"/api/collections/{collection}/records/{rec_id}")
        if resp.status_code == 200:
            return resp.json()
        if resp.status_code == 404:
            return None
        raise RuntimeError(
            f"PocketBase GET {collection}/{rec_id} failed ({resp.status_code}): {resp.text[:300]}"
        )

    def get_cover(self, cover_id: str) -> Optional[Dict[str, Any]]:
        return self.get_record("md_covers", cover_id)

    def has_cover(self, cover_id: str) -> bool:
        return self.get_cover(cover_id) is not None

    def get_manga_state(self, manga_id: str) -> Optional[Dict[str, Any]]:
        rec = self.get_record("md_manga", manga_id)
        if not rec:
            return None
        return {
            "status": str(rec.get("status") or ""),
            "updated_at_md": str(rec.get("updated_at_md") or ""),
            "mal_id": rec.get("mal_id"),
        }

    def upsert(self, collection: str, key: str, data: Dict[str, Any]) -> str:
        """Idempotent PATCH-or-POST using deterministic 15-char PocketBase ID."""
        rec_id = pb_record_id(key)
        patch = self._request("PATCH", f"/api/collections/{collection}/records/{rec_id}", json_body=data)
        if patch.status_code in (200, 201):
            return rec_id
        if patch.status_code != 404:
            raise RuntimeError(
                f"PocketBase PATCH {collection}/{rec_id} failed ({patch.status_code}): {patch.text[:400]}"
            )
        create = self._request(
            "POST",
            f"/api/collections/{collection}/records",
            json_body={"id": rec_id, **data},
        )
        if create.status_code >= 400:
            raise RuntimeError(
                f"PocketBase POST {collection}/{rec_id} failed ({create.status_code}): {create.text[:400]}"
            )
        return rec_id

    def upsert_tag(self, item: Dict[str, Any]) -> str:
        return self.upsert(
            "md_tags",
            item["id"],
            {
                "md_id": item["id"],
                "name": item.get("name") or item["id"],
                "group_name": item.get("group_name") or "",
                "raw_json": item.get("raw_json"),
            },
        )

    def upsert_manga(self, rec: Dict[str, Any]) -> str:
        return self.upsert(
            "md_manga",
            rec["id"],
            {
                "md_id": rec["id"],
                "title": rec.get("title") or rec["id"],
                "mal_id": rec.get("mal_id"),
                "mal_source": rec.get("mal_source") or "",
                "anilist_id": rec.get("anilist_id") or "",
                "status": rec.get("status") or "",
                "year": rec.get("year") if rec.get("year") is not None else 0,
                "content_rating": rec.get("content_rating") or "",
                "original_language": rec.get("original_language") or "",
                "created_at_md": rec.get("created_at") or "",
                "updated_at_md": rec.get("updated_at") or "",
                "stats_json": rec.get("stats"),
                "raw_json": rec.get("raw_json"),
            },
        )

    def upsert_cover(self, cov: Dict[str, Any]) -> str:
        return self.upsert(
            "md_covers",
            cov["cover_id"],
            {
                "cover_id": cov["cover_id"],
                "manga_id": cov["manga_id"],
                "mal_id": cov.get("mal_id"),
                "volume": cov.get("volume") or "",
                "locale": cov.get("locale") or "",
                "description": cov.get("description") or "",
                "filename": cov.get("filename") or "",
                "tg_channel_id": cov.get("tg_channel_id") or 0,
                "tg_msg_id": cov.get("tg_msg_id") or 0,
                "tg_doc_id": cov.get("tg_doc_id") or "",
            },
        )

    def upsert_chapter(self, rec: Dict[str, Any], mal_id: Optional[int] = None) -> str:
        return self.upsert(
            "md_chapters",
            rec["id"],
            {
                "chapter_id": rec["id"],
                "manga_id": rec["manga_id"],
                "mal_id": mal_id,
                "volume": rec.get("volume") or "",
                "chapter": rec.get("chapter") or "",
                "title": rec.get("title") or "",
                "lang": rec.get("lang") or "",
                "pages_count": int(rec.get("pages_count") or 0),
                "publish_at": rec.get("publish_at") or "",
                "updated_at_md": rec.get("updated_at") or "",
                "raw_json": rec.get("raw_json"),
            },
        )

    def upsert_page(self, rec: Dict[str, Any]) -> str:
        return self.upsert(
            "md_pages",
            rec["md_page_id"],
            {
                "md_page_id": rec["md_page_id"],
                "chapter_id": rec["chapter_id"],
                "manga_id": rec["manga_id"],
                "mal_id": rec.get("mal_id"),
                "quality": rec.get("quality") or "data",
                "page_index": int(rec.get("page_index") or 0),
                "filename": rec.get("filename") or "",
                "sha256": rec.get("sha256") or "",
                "byte_size": int(rec.get("byte_size") or 0),
                "tg_channel_id": rec.get("tg_channel_id") or 0,
                "tg_msg_id": rec.get("tg_msg_id") or 0,
                "tg_doc_id": rec.get("tg_file_unique_id") or rec.get("tg_doc_id") or "",
            },
        )
