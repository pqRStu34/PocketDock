"""MyAnimeList ID resolver: native MangaDex links.mal first, optional MAL v2 / Jikan fallback."""

from __future__ import annotations

import re
from typing import Any, Dict, List, Optional, Tuple

import requests

from mangadex_client import extract_alt_titles, extract_links, extract_primary_title
from rate_limiter import RateLimiter
from sync_db import SyncDB


def _norm(text: str) -> str:
    return re.sub(r"[^a-z0-9]+", " ", text.lower()).strip()


def _parse_int(val: Any) -> Optional[int]:
    if val is None:
        return None
    s = str(val).strip()
    return int(s) if s.isdigit() else None


class MalResolver:
    def __init__(
        self,
        db: SyncDB,
        *,
        mode: str = "none",
        mal_client_id: str = "",
        jikan_limiter: Optional[RateLimiter] = None,
        mal_v2_limiter: Optional[RateLimiter] = None,
        session: Optional[requests.Session] = None,
        user_agent: str = "PocketDock-MangaDexSync/1.0",
    ) -> None:
        self.db = db
        self.mal_client_id = (mal_client_id or "").strip()
        raw_mode = (mode or "none").strip().lower()
        if raw_mode == "jikan" and self.mal_client_id:
            # Prefer the official MAL v2 API whenever a client ID is configured.
            self.mode = "mal_v2"
        else:
            self.mode = raw_mode
        self.jikan_limiter = jikan_limiter
        self.mal_v2_limiter = mal_v2_limiter
        self.session = session or requests.Session()
        self.session.headers.update({"User-Agent": user_agent})

    def resolve(self, manga_obj: Dict[str, Any]) -> Tuple[Optional[int], str]:
        """Return (mal_id, source) where source is mangadex_links|cache|jikan|mal_v2|none."""
        manga_id = str(manga_obj.get("id", ""))
        links = extract_links(manga_obj)
        native_mal = _parse_int(links.get("mal"))
        if native_mal is not None:
            return native_mal, "mangadex_links"

        if not manga_id or self.mode == "none":
            return None, "none"

        cached = self.db.get_mal_cache(manga_id)
        if cached is not None:
            return cached["mal_id"], f"cache:{cached['source']}"

        title = extract_primary_title(manga_obj)
        alt_titles = extract_alt_titles(manga_obj)
        year = (manga_obj.get("attributes") or {}).get("year")
        candidates = {_norm(t) for t in [title, *alt_titles] if t}

        if self.mode == "mal_v2" and self.mal_client_id and self.mal_v2_limiter:
            mal_id, raw = self._lookup_mal_v2(title, candidates)
            if raw is not None:
                self.db.put_mal_cache(manga_id, title, mal_id, "mal_v2", raw)
                return mal_id, "mal_v2"
            return None, "mal_v2_error"

        if self.mode == "jikan" and self.jikan_limiter:
            mal_id, raw = self._lookup_jikan(title, candidates, year)
            if raw is not None:
                self.db.put_mal_cache(manga_id, title, mal_id, "jikan", raw)
                return mal_id, "jikan"
            return None, "jikan_error"

        return None, "none"

    def _lookup_jikan(
        self, query: str, candidate_norms: set[str], year: Optional[int]
    ) -> Tuple[Optional[int], Any]:
        assert self.jikan_limiter is not None
        try:
            self.jikan_limiter.wait()
            resp = self.session.get(
                "https://api.jikan.moe/v4/manga",
                params={"q": query[:100], "limit": 5},
                timeout=20.0,
            )
            if resp.status_code == 429:
                self.jikan_limiter.backoff(None, attempt=2)
                return None, None
            if resp.status_code >= 500:
                # Jikan occasionally returns 504; skip cleanly and retry on next run.
                return None, None
            resp.raise_for_status()
            data = resp.json()
            items = list(data.get("data") or [])
            matched = self._pick_best_jikan(items, candidate_norms, year)
            return matched, {"matched_id": matched, "count": len(items)}
        except requests.RequestException as exc:
            print(f"[mal/jikan] lookup skipped for {query!r}: {exc}")
            return None, None

    @staticmethod
    def _pick_best_jikan(
        items: List[Dict[str, Any]], candidate_norms: set[str], year: Optional[int]
    ) -> Optional[int]:
        for item in items:
            names = [item.get("title"), item.get("title_english"), item.get("title_japanese")]
            names.extend(item.get("title_synonyms") or [])
            title_norms = {_norm(str(n)) for n in names if n}
            if title_norms & candidate_norms:
                item_year = None
                prop = ((item.get("published") or {}).get("prop") or {}).get("from") or {}
                if prop.get("year"):
                    item_year = int(prop["year"])
                if year is None or item_year is None or abs(year - item_year) <= 1:
                    return _parse_int(item.get("mal_id"))
        return None

    def _lookup_mal_v2(self, query: str, candidate_norms: set[str]) -> Tuple[Optional[int], Any]:
        assert self.mal_v2_limiter is not None
        try:
            self.mal_v2_limiter.wait()
            resp = self.session.get(
                "https://api.myanimelist.net/v2/manga",
                params={"q": query[:64], "limit": 5, "fields": "id,title,alternative_titles,start_date"},
                headers={"X-MAL-CLIENT-ID": self.mal_client_id},
                timeout=20.0,
            )
            if resp.status_code == 429:
                self.mal_v2_limiter.backoff(None, attempt=2)
                return None, None
            if resp.status_code >= 500:
                return None, None
            resp.raise_for_status()
            data = resp.json()
            matched: Optional[int] = None
            for edge in data.get("data") or []:
                node = edge.get("node") or {}
                alt = node.get("alternative_titles") or {}
                names = [node.get("title"), alt.get("en"), alt.get("ja")]
                names.extend(alt.get("synonyms") or [])
                if {_norm(str(n)) for n in names if n} & candidate_norms:
                    matched = _parse_int(node.get("id"))
                    break
            return matched, {"matched_id": matched, "count": len(data.get("data") or [])}
        except requests.RequestException as exc:
            print(f"[mal/v2] lookup skipped for {query!r}: {exc}")
            return None, None
