"""Rate-limited MangaDex API v5.13.1 client with windowed pagination."""

from __future__ import annotations

import time
from typing import Any, Dict, Generator, Iterable, List, Optional, Tuple

import requests

from rate_limiter import RateLimiter


MANGADEX_API = "https://api.mangadex.org"
MANGADEX_UPLOADS = "https://uploads.mangadex.org"
MAX_OFFSET_WINDOW = 9500  # Stay safely below MangaDex's hard offset+limit <= 10,000 cap.


class MangaDexBlockedError(RuntimeError):
    """Raised on HTTP 403 to stop cleanly instead of escalating a temporary IP ban."""


def format_md_timestamp(iso_ts: str) -> str:
    """MangaDex createdAtSince requires YYYY-MM-DDTHH:MM:SS without timezone suffix."""
    return iso_ts.split("+", 1)[0].split("Z", 1)[0][:19]


def extract_primary_title(manga_obj: Dict[str, Any]) -> str:
    titles = (manga_obj.get("attributes") or {}).get("title") or {}
    if titles.get("en"):
        return str(titles["en"])
    for key in ("ja-ro", "ja", "ko", "zh", "zh-hk"):
        if titles.get(key):
            return str(titles[key])
    for val in titles.values():
        if val:
            return str(val)
    return manga_obj.get("id", "unknown")


def extract_alt_titles(manga_obj: Dict[str, Any]) -> List[str]:
    out: List[str] = []
    for entry in (manga_obj.get("attributes") or {}).get("altTitles") or []:
        if isinstance(entry, dict):
            for val in entry.values():
                if val and str(val) not in out:
                    out.append(str(val))
    return out


def extract_links(manga_obj: Dict[str, Any]) -> Dict[str, Any]:
    links = (manga_obj.get("attributes") or {}).get("links")
    return links if isinstance(links, dict) else {}


def extract_cover_info(manga_obj: Dict[str, Any]) -> Optional[Dict[str, str]]:
    for rel in manga_obj.get("relationships") or []:
        if rel.get("type") == "cover_art":
            attrs = rel.get("attributes") or {}
            filename = attrs.get("fileName")
            if filename:
                return {
                    "cover_id": str(rel.get("id", "")),
                    "filename": str(filename),
                    "volume": str(attrs.get("volume") or ""),
                    "locale": str(attrs.get("locale") or ""),
                }
    return None


class MangaDexClient:
    def __init__(
        self,
        user_agent: str,
        api_limiter: RateLimiter,
        athome_limiter: RateLimiter,
        *,
        session: Optional[requests.Session] = None,
        timeout: float = 30.0,
    ) -> None:
        if not user_agent or not user_agent.strip():
            raise ValueError("MangaDex requires a non-empty User-Agent header")
        self.session = session or requests.Session()
        self._owns_session = session is None
        self.session.headers.update({"User-Agent": user_agent.strip()})
        # MangaDex rejects requests with a Via header.
        self.session.headers.pop("Via", None)
        self.api_limiter = api_limiter
        self.athome_limiter = athome_limiter
        self.timeout = timeout
        self._athome_cache: Dict[str, Tuple[float, Dict[str, Any]]] = {}

    def _reset_connections(self) -> None:
        if self._owns_session:
            try:
                self.session.close()
            except Exception:
                pass

    def _get(
        self,
        url: str,
        *,
        params: Any = None,
        limiter: Optional[RateLimiter] = None,
        max_retries: int = 8,
    ) -> Dict[str, Any]:
        active = limiter or self.api_limiter
        for attempt in range(1, max_retries + 1):
            active.wait()
            try:
                resp = self.session.get(url, params=params, timeout=self.timeout)
            except (requests.ConnectionError, requests.Timeout, requests.exceptions.ChunkedEncodingError) as exc:
                self._reset_connections()
                if attempt == max_retries:
                    raise
                delay = active.backoff(None, attempt=attempt)
                print(f"[mangadex] connection dropped ({exc}); retrying in {delay:.1f}s (attempt {attempt}/{max_retries})")
                continue
            if resp.status_code == 403:
                raise MangaDexBlockedError(
                    f"HTTP 403 from MangaDex at {url}; stopping cleanly to avoid extending IP block."
                )
            if resp.status_code == 429:
                retry_after = self._parse_retry_after(resp)
                delay = active.backoff(retry_after, attempt=attempt, jitter_max=3.0)
                print(f"[mangadex] 429 rate-limited; cooling down {delay:.1f}s (attempt {attempt}/{max_retries})")
                if attempt == max_retries:
                    resp.raise_for_status()
                continue
            if resp.status_code >= 500:
                delay = active.backoff(None, attempt=attempt)
                print(f"[mangadex] HTTP {resp.status_code}; retrying in {delay:.1f}s")
                if attempt == max_retries:
                    resp.raise_for_status()
                continue
            resp.raise_for_status()
            return resp.json()
        raise RuntimeError(f"Exhausted retries for {url}")

    @staticmethod
    def _parse_retry_after(resp: requests.Response) -> Optional[float]:
        # MangaDex sends X-RateLimit-Retry-After as a UNIX timestamp.
        raw_ts = resp.headers.get("X-RateLimit-Retry-After")
        if raw_ts:
            try:
                return max(1.0, float(raw_ts) - time.time())
            except ValueError:
                pass
        raw = resp.headers.get("Retry-After")
        if raw:
            try:
                return max(1.0, float(raw))
            except ValueError:
                pass
        return None

    def fetch_tags(self) -> List[Dict[str, Any]]:
        data = self._get(f"{MANGADEX_API}/manga/tag")
        return list(data.get("data") or [])

    def iter_manga(
        self,
        *,
        content_ratings: Optional[List[str]] = None,
        available_translated_languages: Optional[List[str]] = None,
        year: Optional[int] = None,
        statuses: Optional[List[str]] = None,
        created_at_since: Optional[str] = None,
        limit_total: Optional[int] = None,
        includes: Tuple[str, ...] = ("author", "artist", "cover_art", "manga"),
    ) -> Generator[Dict[str, Any], None, None]:
        """Iterate manga using createdAtSince windowing to bypass offset+limit <= 10,000."""
        seen_ids: set[str] = set()
        cursor = format_md_timestamp(created_at_since) if created_at_since else None
        yielded = 0
        ratings = content_ratings or ["safe", "suggestive", "erotica", "pornographic"]
        langs = available_translated_languages or []
        status_list = [s.strip().lower() for s in (statuses or []) if s and s.strip()]

        while True:
            offset = 0
            window_last_created: Optional[str] = None
            window_had_items = False
            window_hit_cap = False

            while True:
                page_limit = 100
                if limit_total is not None:
                    remaining = limit_total - yielded
                    if remaining <= 0:
                        return
                    page_limit = min(page_limit, remaining)
                if offset + page_limit > 10000:
                    window_hit_cap = True
                    break

                params: List[Tuple[str, Any]] = [
                    ("limit", page_limit),
                    ("offset", offset),
                    ("order[createdAt]", "asc"),
                ]
                for inc in includes:
                    params.append(("includes[]", inc))
                for rating in ratings:
                    params.append(("contentRating[]", rating))
                for lang in langs:
                    params.append(("availableTranslatedLanguage[]", lang))
                if year is not None:
                    params.append(("year", int(year)))
                for st in status_list:
                    params.append(("status[]", st))
                if cursor:
                    params.append(("createdAtSince", cursor))

                payload = self._get(f"{MANGADEX_API}/manga", params=params)
                items = list(payload.get("data") or [])
                if not items:
                    break

                window_had_items = True
                for item in items:
                    mid = item.get("id")
                    created = (item.get("attributes") or {}).get("createdAt")
                    if created:
                        window_last_created = format_md_timestamp(created)
                    if not mid or mid in seen_ids:
                        continue
                    seen_ids.add(mid)
                    yield item
                    yielded += 1
                    if limit_total is not None and yielded >= limit_total:
                        return

                total = int(payload.get("total") or 0)
                offset += len(items)
                if offset >= total or len(items) < page_limit:
                    break
                if offset >= MAX_OFFSET_WINDOW:
                    window_hit_cap = True
                    break

            if not window_hit_cap or not window_had_items or not window_last_created:
                return
            # Advance cursor to last seen timestamp; seen_ids deduplicates exact-second ties.
            if cursor == window_last_created:
                # Safety guard against >9,500 items sharing an identical second.
                return
            cursor = window_last_created
            # Trim seen_ids to keep RAM tiny on 2 GB phone VM (only ties at cursor matter).
            if len(seen_ids) > 5000:
                seen_ids.clear()

    def fetch_manga(self, manga_id: str) -> Dict[str, Any]:
        params = [
            ("includes[]", "author"),
            ("includes[]", "artist"),
            ("includes[]", "cover_art"),
            ("includes[]", "manga"),
        ]
        return self._get(f"{MANGADEX_API}/manga/{manga_id}", params=params)["data"]

    def fetch_manga_covers(self, manga_id: str) -> List[Dict[str, str]]:
        """Fetch ALL cover art entries (every volume / locale) for a manga series."""
        covers: List[Dict[str, str]] = []
        offset = 0
        while True:
            params: List[Tuple[str, Any]] = [
                ("manga[]", manga_id),
                ("limit", 100),
                ("offset", offset),
                ("order[volume]", "asc"),
                ("order[createdAt]", "asc"),
            ]
            payload = self._get(f"{MANGADEX_API}/cover", params=params)
            items = list(payload.get("data") or [])
            if not items:
                break
            for item in items:
                attrs = item.get("attributes") or {}
                filename = attrs.get("fileName")
                if not filename:
                    continue
                covers.append(
                    {
                        "cover_id": str(item.get("id", "")),
                        "filename": str(filename),
                        "volume": str(attrs.get("volume") or ""),
                        "locale": str(attrs.get("locale") or ""),
                        "description": str(attrs.get("description") or ""),
                    }
                )
            total = int(payload.get("total") or 0)
            offset += len(items)
            if offset >= total or len(items) < 100:
                break
        return covers

    def fetch_statistics_batch(self, manga_ids: Iterable[str]) -> Dict[str, Any]:
        ids = [i for i in manga_ids if i]
        out: Dict[str, Any] = {}
        for i in range(0, len(ids), 100):
            chunk = ids[i : i + 100]
            params = [("manga[]", mid) for mid in chunk]
            payload = self._get(f"{MANGADEX_API}/statistics/manga", params=params)
            stats = payload.get("statistics") or {}
            if isinstance(stats, dict):
                out.update(stats)
        return out

    def iter_manga_chapters(
        self,
        manga_id: str,
        *,
        translated_languages: Optional[List[str]] = None,
        content_ratings: Optional[List[str]] = None,
    ) -> Generator[Dict[str, Any], None, None]:
        """Iterate all chapters of a manga (limit=500, windowed beyond 10k)."""
        seen: set[str] = set()
        cursor: Optional[str] = None
        langs = translated_languages or []
        ratings = content_ratings or ["safe", "suggestive", "erotica", "pornographic"]

        while True:
            offset = 0
            last_created: Optional[str] = None
            hit_cap = False
            while True:
                if offset + 500 > 10000:
                    hit_cap = True
                    break
                params: List[Tuple[str, Any]] = [
                    ("limit", 500),
                    ("offset", offset),
                    ("order[createdAt]", "asc"),
                    ("includes[]", "scanlation_group"),
                    ("includes[]", "user"),
                ]
                for lang in langs:
                    params.append(("translatedLanguage[]", lang))
                for rating in ratings:
                    params.append(("contentRating[]", rating))
                if cursor:
                    params.append(("createdAtSince", cursor))

                payload = self._get(f"{MANGADEX_API}/manga/{manga_id}/feed", params=params)
                items = list(payload.get("data") or [])
                if not items:
                    break
                for ch in items:
                    cid = ch.get("id")
                    created = (ch.get("attributes") or {}).get("createdAt")
                    if created:
                        last_created = format_md_timestamp(created)
                    if not cid or cid in seen:
                        continue
                    seen.add(cid)
                    yield ch

                total = int(payload.get("total") or 0)
                offset += len(items)
                if offset >= total or len(items) < 500:
                    break
                if offset >= MAX_OFFSET_WINDOW:
                    hit_cap = True
                    break

            if not hit_cap or not last_created or cursor == last_created:
                return
            cursor = last_created

    def fetch_at_home_server(self, chapter_id: str, *, force_refresh: bool = False) -> Dict[str, Any]:
        cached = self._athome_cache.get(chapter_id)
        if not force_refresh and cached and (time.time() - cached[0]) < 720:
            return cached[1]
        data = self._get(f"{MANGADEX_API}/at-home/server/{chapter_id}", limiter=self.athome_limiter)
        self._athome_cache[chapter_id] = (time.time(), data)
        return data

    def download_bytes(self, url: str, max_retries: int = 8) -> bytes:
        for attempt in range(1, max_retries + 1):
            self.api_limiter.wait()
            try:
                resp = self.session.get(url, timeout=60.0)
            except (requests.ConnectionError, requests.Timeout, requests.exceptions.ChunkedEncodingError) as exc:
                self._reset_connections()
                if attempt == max_retries:
                    raise
                delay = self.api_limiter.backoff(None, attempt=attempt)
                print(f"[mangadex] download dropped ({exc}); retrying in {delay:.1f}s (attempt {attempt}/{max_retries})")
                continue
            if resp.status_code == 403:
                raise MangaDexBlockedError(f"HTTP 403 downloading {url}")
            if resp.status_code == 429:
                retry_after = self._parse_retry_after(resp)
                delay = self.api_limiter.backoff(retry_after, attempt=attempt, jitter_max=3.0)
                print(f"[mangadex] 429 downloading {url}; cooling down {delay:.1f}s (attempt {attempt}/{max_retries})")
                if attempt == max_retries:
                    resp.raise_for_status()
                continue
            if resp.status_code >= 500:
                delay = self.api_limiter.backoff(None, attempt=attempt)
                print(f"[mangadex] HTTP {resp.status_code} downloading {url}; retrying in {delay:.1f}s")
                if attempt == max_retries:
                    resp.raise_for_status()
                continue
            resp.raise_for_status()
            return resp.content
        raise RuntimeError(f"Exhausted download retries for {url}")

    def cover_url(self, manga_id: str, filename: str) -> str:
        return f"{MANGADEX_UPLOADS}/covers/{manga_id}/{filename}"
