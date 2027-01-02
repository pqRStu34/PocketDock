"""Main resumable MangaDex -> Telegram MTProto -> Serverless SQLite sync runner."""

from __future__ import annotations

import argparse
import asyncio
import datetime
import hashlib
import json
import signal
import sys
import time
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional, Set, Tuple

try:
    import fcntl
except ImportError:  # pragma: no cover - non-POSIX fallback
    fcntl = None  # type: ignore[assignment]

from mal_client import MalResolver
from mangadex_client import (
    MangaDexBlockedError,
    MangaDexClient,
    extract_cover_info,
    extract_links,
    extract_primary_title,
    format_md_timestamp,
)
from pocketbase_sync import PocketBaseClient
from rate_limiter import RateLimiter
from sync_db import SyncDB, make_md_page_id
from telegram_mtproto import (
    TelegramMtprotoUploader,
    build_cover_caption,
    build_page_caption,
    short_tag,
)


def ts() -> str:
    return datetime.datetime.now().strftime("%H:%M:%S")


def load_config(path: str) -> Dict[str, Any]:
    cfg_path = Path(path)
    if not cfg_path.exists():
        raise SystemExit(
            f"Config not found: {cfg_path}. Copy config.example.json to config.json and configure credentials."
        )
    return json.loads(cfg_path.read_text(encoding="utf-8"))


def build_manga_record(manga_obj: Dict[str, Any], stats_obj: Any, mal_id: Optional[int], mal_source: str) -> Dict[str, Any]:
    attrs = manga_obj.get("attributes") or {}
    links = extract_links(manga_obj)
    return {
        "id": manga_obj["id"],
        "title": extract_primary_title(manga_obj),
        "mal_id": mal_id,
        "mal_source": mal_source,
        "anilist_id": str(links["al"]) if links.get("al") is not None else None,
        "status": attrs.get("status"),
        "year": attrs.get("year"),
        "content_rating": attrs.get("contentRating"),
        "original_language": attrs.get("originalLanguage"),
        "created_at": attrs.get("createdAt"),
        "updated_at": attrs.get("updatedAt"),
        "stats": stats_obj,
        "raw_json": manga_obj,
    }


def build_chapter_record(ch_obj: Dict[str, Any], manga_id: str) -> Dict[str, Any]:
    attrs = ch_obj.get("attributes") or {}
    return {
        "id": ch_obj["id"],
        "manga_id": manga_id,
        "volume": attrs.get("volume"),
        "chapter": attrs.get("chapter"),
        "title": attrs.get("title"),
        "lang": attrs.get("translatedLanguage"),
        "pages_count": int(attrs.get("pages") or 0),
        "publish_at": attrs.get("publishAt"),
        "updated_at": attrs.get("updatedAt"),
        "raw_json": ch_obj,
    }


async def upload_tags_batch(
    md: MangaDexClient,
    tg: Optional[TelegramMtprotoUploader],
    db: SyncDB,
    pb: Optional[PocketBaseClient],
    *,
    upload_tg_batches: bool,
) -> None:
    tags = md.fetch_tags()
    items = [
        {
            "id": t["id"],
            "name": ((t.get("attributes") or {}).get("name") or {}).get("en") or t["id"],
            "group_name": (t.get("attributes") or {}).get("group") or "",
            "raw_json": t,
        }
        for t in tags
    ]
    if pb is not None:
        for item in items:
            pb.upsert_tag(item)
        print(f"[pb] synced {len(items)} tags into md_tags")
    if upload_tg_batches and tg is not None:
        seq = db.next_seq("tags_seq")
        name = f"batch_tags_{seq:05d}.json"
        msg_id, _ = await tg.upload_json_batch("tags", name, {"kind": "tags", "items": items})
        print(f"[tg] uploaded {len(items)} tags in {name} (msg_id={msg_id})")


def should_skip_manga(
    manga_obj: Dict[str, Any],
    db: SyncDB,
    pb: Optional[PocketBaseClient],
) -> bool:
    """Skip completed manga unconditionally and unchanged manga across state.db + PocketBase."""
    mid = manga_obj["id"]
    updated = (manga_obj.get("attributes") or {}).get("updatedAt")
    if db.is_manga_synced(mid, updated):
        return True
    if pb is not None:
        pb_state = pb.get_manga_state(mid)
        if pb_state:
            pb_status = (pb_state.get("status") or "").strip().lower()
            pb_updated = pb_state.get("updated_at_md") or ""
            if pb_status == "completed" or (updated and pb_updated == updated):
                db.mark_manga_batch(
                    [
                        {
                            "id": mid,
                            "mal_id": pb_state.get("mal_id"),
                            "status": pb_state.get("status") or "",
                            "updated_at": pb_updated,
                        }
                    ],
                    0,
                    "pocketbase-backfill",
                )
                return True
    return False


def select_covers(
    covers: List[Dict[str, str]],
    *,
    original_language: str = "",
    one_cover_per_volume: bool = True,
    cover_locales: Optional[List[str]] = None,
    is_already_synced: Any = None,
) -> List[Dict[str, str]]:
    """Deduplicate cover list without losing already-uploaded volumes.

    When one_cover_per_volume is True (default), picks exactly 1 cover per volume:
    already-synced cover first (avoids re-uploading after switching modes),
    then explicit cover_locales order, then manga original_language, then 'en'.
    """
    unique: List[Dict[str, str]] = []
    seen_ids: set[str] = set()
    for cov in covers:
        cid = cov.get("cover_id") or ""
        fn = cov.get("filename") or ""
        if not cid or not fn or cid in seen_ids:
            continue
        seen_ids.add(cid)
        unique.append(cov)

    if not unique:
        return []

    wanted_locales = [loc.strip().lower() for loc in (cover_locales or []) if loc and loc.strip()]
    orig = (original_language or "").strip().lower()

    if not one_cover_per_volume:
        if not wanted_locales:
            return unique
        filtered = [c for c in unique if (c.get("locale") or "").strip().lower() in wanted_locales]
        return filtered or unique

    def rank(cov: Dict[str, str], idx: int) -> Tuple[int, int, int]:
        cid = cov.get("cover_id") or ""
        synced = bool(is_already_synced and is_already_synced(cid))
        loc = (cov.get("locale") or "").strip().lower()
        if synced:
            return (0, 0, idx)
        if loc in wanted_locales:
            return (1, wanted_locales.index(loc), idx)
        if orig and loc == orig:
            return (2, 0, idx)
        if loc == "en":
            return (3, 0, idx)
        return (4, 0, idx)

    groups: Dict[str, List[Tuple[int, Dict[str, str]]]] = {}
    for idx, cov in enumerate(unique):
        vol_key = (cov.get("volume") or "").strip().lower()
        groups.setdefault(vol_key, []).append((idx, cov))

    picked: List[Tuple[int, Dict[str, str]]] = []
    for entries in groups.values():
        best_idx, best_cov = min(entries, key=lambda pair: rank(pair[1], pair[0]))
        picked.append((best_idx, best_cov))
    picked.sort(key=lambda pair: pair[0])
    return [cov for _, cov in picked]


async def upload_all_covers(
    md: MangaDexClient,
    tg: TelegramMtprotoUploader,
    db: SyncDB,
    pb: Optional[PocketBaseClient],
    manga_obj: Dict[str, Any],
    mal_id: Optional[int],
    edit_caption: bool,
    channel_id: int,
    *,
    sync_all_covers: bool = True,
    one_cover_per_volume: bool = True,
    cover_locales: Optional[List[str]] = None,
    progress: Optional[Dict[str, int]] = None,
) -> None:
    manga_id = manga_obj["id"]
    orig_lang = str((manga_obj.get("attributes") or {}).get("originalLanguage") or "")
    raw_covers: List[Dict[str, str]] = []
    if sync_all_covers:
        raw_covers = md.fetch_manga_covers(manga_id)
    if not raw_covers:
        main_cov = extract_cover_info(manga_obj)
        if main_cov:
            raw_covers = [main_cov]
    if not raw_covers:
        return

    pb_cache: Dict[str, Optional[Dict[str, Any]]] = {}

    def _already_synced(cov_id: str) -> bool:
        if db.has_cover(cov_id):
            return True
        if pb is not None:
            if cov_id not in pb_cache:
                pb_cache[cov_id] = pb.get_cover(cov_id)
            return pb_cache[cov_id] is not None
        return False

    covers = select_covers(
        raw_covers,
        original_language=orig_lang,
        one_cover_per_volume=one_cover_per_volume,
        cover_locales=cover_locales,
        is_already_synced=_already_synced,
    )
    if not covers:
        return

    total = len(covers)
    for idx, cov in enumerate(covers, start=1):
        cov_id = cov.get("cover_id") or ""
        filename = cov.get("filename") or ""
        if not cov_id or not filename:
            continue

        if db.has_cover(cov_id):
            continue
        if pb is not None:
            existing_pb = pb_cache[cov_id] if cov_id in pb_cache else pb.get_cover(cov_id)
            if existing_pb:
                db.mark_cover(
                    cov_id,
                    manga_id,
                    str(existing_pb.get("filename") or filename),
                    int(existing_pb.get("tg_msg_id") or 0),
                    str(existing_pb.get("tg_doc_id") or ""),
                )
                print(f"[pb] cover {idx}/{total} already stored, skipping upload ({cov_id})")
                continue

        url = md.cover_url(manga_id, filename)
        try:
            img_bytes = md.download_bytes(url)
        except Exception as exc:
            status = getattr(getattr(exc, "response", None), "status_code", None)
            if status in (404, 410):
                print(f"[{ts()}] [warn] cover {idx}/{total} missing on CDN (HTTP {status}), skipping {manga_id}/{filename}")
                continue
            raise
        volume = cov.get("volume") or ""
        locale = cov.get("locale") or ""
        description = cov.get("description") or ""
        cap = build_cover_caption(
            cover_id=cov_id,
            manga_id=manga_id,
            mal_id=mal_id,
            filename=filename,
            volume=volume,
        )
        edit_fn = None
        if edit_caption:
            edit_fn = lambda doc_ref, _cid=cov_id, _fn=filename, _v=volume: build_cover_caption(
                cover_id=_cid,
                manga_id=manga_id,
                mal_id=mal_id,
                filename=_fn,
                volume=_v,
                tg_file_unique_id=doc_ref,
            )
        msg_id, doc_ref = await tg.upload_bytes(
            img_bytes, filename=f"cover_{filename}", caption=cap, edit_caption_fn=edit_fn
        )
        db.mark_cover(cov_id, manga_id, filename, msg_id, doc_ref)
        if pb is not None:
            pb.upsert_cover(
                {
                    "cover_id": cov_id,
                    "manga_id": manga_id,
                    "mal_id": mal_id,
                    "volume": volume,
                    "locale": locale,
                    "description": description,
                    "filename": filename,
                    "tg_channel_id": channel_id,
                    "tg_msg_id": msg_id,
                    "tg_doc_id": doc_ref,
                }
            )
        if progress is not None:
            progress["count"] = progress.get("count", 0) + 1
        print(
            f"[{ts()}] [tg] uploaded cover {idx}/{total} for {manga_id} "
            f"vol={volume or '-'} locale={locale or '-'} (msg_id={msg_id})"
        )


async def upload_chapter_pages(
    md: MangaDexClient,
    tg: TelegramMtprotoUploader,
    db: SyncDB,
    pb: Optional[PocketBaseClient],
    *,
    manga_id: str,
    mal_id: Optional[int],
    chapter_obj: Dict[str, Any],
    quality: str,
    edit_caption: bool,
    channel_id: int,
    upload_tg_batches: bool,
) -> None:
    chapter_id = chapter_obj["id"]
    at_home = md.fetch_at_home_server(chapter_id)
    base_url = at_home["baseUrl"].rstrip("/")
    ch_meta = at_home.get("chapter") or {}
    ch_hash = ch_meta.get("hash") or ""
    files = list(ch_meta.get("dataSaver" if quality == "data-saver" else "data") or [])
    if not ch_hash or not files:
        print(f"[sync] chapter {chapter_id} has no downloadable pages (external or empty)")
        return

    page_records: List[Dict[str, Any]] = []
    for idx, filename in enumerate(files, start=1):
        md_page_id = make_md_page_id(chapter_id, quality, idx, filename)
        existing = db.get_by_md_page_id(md_page_id)
        if existing:
            page_records.append(existing)
            continue

        img_url = f"{base_url}/{quality}/{ch_hash}/{filename}"
        try:
            img_bytes = md.download_bytes(img_url)
        except Exception:
            # Refresh signed at-home baseUrl once if it expired.
            at_home = md.fetch_at_home_server(chapter_id, force_refresh=True)
            base_url = at_home["baseUrl"].rstrip("/")
            img_bytes = md.download_bytes(f"{base_url}/{quality}/{ch_hash}/{filename}")

        sha256 = hashlib.sha256(img_bytes).hexdigest()
        cap = build_page_caption(
            md_page_id=md_page_id,
            manga_id=manga_id,
            chapter_id=chapter_id,
            mal_id=mal_id,
            quality=quality,
            page_index=idx,
            byte_size=len(img_bytes),
            filename=filename,
        )
        edit_fn = None
        if edit_caption:
            edit_fn = lambda doc_ref: build_page_caption(
                md_page_id=md_page_id,
                manga_id=manga_id,
                chapter_id=chapter_id,
                mal_id=mal_id,
                quality=quality,
                page_index=idx,
                byte_size=len(img_bytes),
                filename=filename,
                tg_file_unique_id=doc_ref,
            )
        msg_id, doc_ref = await tg.upload_bytes(
            img_bytes,
            filename=f"{short_tag(chapter_id)}_{idx:04d}_{filename}",
            caption=cap,
            edit_caption_fn=edit_fn,
        )
        rec = {
            "md_page_id": md_page_id,
            "chapter_id": chapter_id,
            "manga_id": manga_id,
            "mal_id": mal_id,
            "quality": quality,
            "page_index": idx,
            "filename": filename,
            "sha256": sha256,
            "byte_size": len(img_bytes),
            "tg_channel_id": channel_id,
            "tg_msg_id": msg_id,
            "tg_file_unique_id": doc_ref,
        }
        db.mark_page(rec)
        if pb is not None:
            pb.upsert_page(rec)
        page_records.append(rec)
        print(f"[tg] uploaded page {idx}/{len(files)} ({md_page_id}) -> msg_id={msg_id}")

    if upload_tg_batches:
        manifest_name = f"batch_pages_{short_tag(chapter_id, 12)}.json"
        await tg.upload_json_batch(
            "pages",
            manifest_name,
            {"kind": "pages", "chapter_id": chapter_id, "manga_id": manga_id, "mal_id": mal_id, "items": page_records},
        )


async def flush_manga_batch(
    md: MangaDexClient,
    mal: MalResolver,
    tg: Optional[TelegramMtprotoUploader],
    db: SyncDB,
    pb: Optional[PocketBaseClient],
    batch: List[Dict[str, Any]],
    *,
    upload_covers_flag: bool,
    sync_all_covers: bool,
    one_cover_per_volume: bool = True,
    cover_locales: Optional[List[str]] = None,
    upload_tg_batches: bool,
    edit_caption: bool,
    channel_id: int,
    update_cursor: bool = True,
    progress: Optional[Dict[str, int]] = None,
) -> None:
    if not batch:
        return
    ids = [m["id"] for m in batch]
    stats_map = md.fetch_statistics_batch(ids)
    records: List[Dict[str, Any]] = []
    for m in batch:
        mal_id, mal_source = mal.resolve(m)
        records.append(build_manga_record(m, stats_map.get(m["id"]), mal_id, mal_source))

    msg_id = 0
    name = ""
    if upload_tg_batches and tg is not None:
        seq = db.next_seq("batch_seq")
        name = f"batch_manga_{seq:05d}.json"
        msg_id, _ = await tg.upload_json_batch("manga", name, {"kind": "manga", "items": records})
        print(f"[{ts()}] [tg] uploaded {len(records)} manga records in {name} (msg_id={msg_id})")

    synced_count = 0
    for m, rec in zip(batch, records):
        if upload_covers_flag and tg is not None:
            await upload_all_covers(
                md,
                tg,
                db,
                pb,
                m,
                rec["mal_id"],
                edit_caption,
                channel_id,
                sync_all_covers=sync_all_covers,
                one_cover_per_volume=one_cover_per_volume,
                cover_locales=cover_locales,
                progress=progress,
            )
        if pb is not None:
            pb.upsert_manga(rec)
            synced_count += 1
        db.mark_manga_batch([rec], msg_id, name or "pocketbase")
        if progress is not None:
            progress["count"] = progress.get("count", 0) + 1
        if update_cursor:
            created = (m.get("attributes") or {}).get("createdAt")
            if created:
                db.set_state("manga_cursor_created_at", format_md_timestamp(created))

    if pb is not None and synced_count:
        print(f"[{ts()}] [pb] synced {synced_count} manga records into md_manga")


async def flush_chapter_batch(
    tg: Optional[TelegramMtprotoUploader],
    db: SyncDB,
    pb: Optional[PocketBaseClient],
    ch_buf: List[Dict[str, Any]],
    mal_id: Optional[int],
    *,
    upload_tg_batches: bool,
) -> None:
    if not ch_buf:
        return
    if pb is not None:
        for rec in ch_buf:
            pb.upsert_chapter(rec, mal_id=mal_id)
        print(f"[pb] synced {len(ch_buf)} chapters into md_chapters")
    msg_id = 0
    name = ""
    if upload_tg_batches and tg is not None:
        seq = db.next_seq("chapter_seq")
        name = f"batch_chapters_{seq:05d}.json"
        msg_id, _ = await tg.upload_json_batch("chapters", name, {"kind": "chapters", "items": ch_buf})
        print(f"[tg] uploaded {len(ch_buf)} chapters in {name} (msg_id={msg_id})")
    db.mark_chapter_batch(ch_buf, msg_id, name or "pocketbase")


def resolve_year_range(args: argparse.Namespace, cfg: Dict[str, Any]) -> Optional[List[int]]:
    y_from = args.year_from if args.year_from is not None else cfg.get("year_from")
    y_to = args.year_to if args.year_to is not None else cfg.get("year_to")
    if y_from is None and y_to is None:
        return None
    if y_from is None:
        y_from = int(y_to)
    if y_to is None:
        y_to = int(y_from)
    y_from, y_to = int(y_from), int(y_to)
    if y_from > y_to:
        raise SystemExit(f"year_from ({y_from}) cannot be greater than year_to ({y_to})")
    return list(range(y_from, y_to + 1))


def resolve_statuses(args: argparse.Namespace, cfg: Dict[str, Any]) -> List[str]:
    if args.status:
        return [s.strip().lower() for s in args.status.split(",") if s.strip()]
    raw = cfg.get("statuses")
    if not raw:
        return []
    return [str(s).strip().lower() for s in raw if str(s).strip()]


async def run_sync(
    args: argparse.Namespace,
    cfg: Dict[str, Any],
    *,
    completed_years: Optional[Set[Optional[int]]] = None,
    progress: Optional[Dict[str, int]] = None,
) -> None:
    db = SyncDB(cfg.get("db_path", "state.db"))
    try:
        if args.mode == "status":
            print(json.dumps(db.summary(), indent=2))
            return

        if args.mode == "reset-db":
            if not args.yes:
                raise SystemExit(
                    "Refusing to wipe PocketBase md_* collections and state.db without --yes. "
                    "Run: python3 sync.py --mode reset-db --yes"
                )
            if cfg.get("pocketbase_enabled", True):
                pb_reset = PocketBaseClient(
                    base_url=str(cfg.get("pocketbase_url", "http://127.0.0.1:8090")),
                    email=str(cfg.get("pocketbase_email", "")),
                    password=str(cfg.get("pocketbase_password", "")),
                )
                pb_reset.authenticate()
                recreated = pb_reset.reset_collections()
                print(f"[pb] reset & recreated collections: {', '.join(recreated)}")
            db.reset_all()
            session_name = str(cfg.get("telegram_session_name", "mangadex_uploader"))
            print(
                f"[db] cleared local checkpoint tables in {db.path} "
                f"(kept config.json and {session_name}.session untouched)"
            )
            return

        rl = cfg.get("rate_limits") or {}
        md_lim = RateLimiter(db, "mangadex", rl.get("mangadex_min_interval_sec", 0.25))
        ah_lim = RateLimiter(db, "mangadex_athome", rl.get("mangadex_athome_min_interval_sec", 1.65))
        jikan_lim = RateLimiter(db, "jikan", rl.get("jikan_min_interval_sec", 1.1))
        mal_lim = RateLimiter(db, "mal_v2", rl.get("mal_v2_min_interval_sec", 1.0))
        tg_lim = RateLimiter(
            db,
            "telegram",
            rl.get("telegram_min_interval_sec", 3.2),
            cooldown_every=int(rl.get("telegram_cooldown_every", 100)),
            cooldown_sec=float(rl.get("telegram_cooldown_sec", 15.0)),
        )

        ua = cfg.get("user_agent", "PocketDock-MangaDexSync/1.0 (personal-test)")
        md = MangaDexClient(ua, md_lim, ah_lim)
        mal = MalResolver(
            db,
            mode=cfg.get("mal_fallback", "none"),
            mal_client_id=cfg.get("mal_client_id", ""),
            jikan_limiter=jikan_lim,
            mal_v2_limiter=mal_lim,
            user_agent=ua,
        )

        pb: Optional[PocketBaseClient] = None
        if cfg.get("pocketbase_enabled", True):
            pb = PocketBaseClient(
                base_url=str(cfg.get("pocketbase_url", "http://127.0.0.1:8090")),
                email=str(cfg.get("pocketbase_email", "")),
                password=str(cfg.get("pocketbase_password", "")),
            )
            pb.authenticate()
            created = pb.ensure_collections()
            if created:
                print(f"[pb] created collections: {', '.join(created)}")
            else:
                print("[pb] connected (all md_* collections ready)")

        upload_covers_flag = bool(cfg.get("upload_covers", True))
        sync_all_covers = bool(cfg.get("sync_all_covers", True))
        one_cover_per_volume = bool(cfg.get("one_cover_per_volume", True))
        cover_locales = list(cfg.get("cover_locales") or [])
        upload_pages_flag = bool(cfg.get("upload_pages", False))
        upload_tg_batches = bool(cfg.get("telegram_upload_json_batches", False))
        need_tg = upload_covers_flag or upload_pages_flag or upload_tg_batches
        channel_id = int(cfg.get("telegram_channel_id", 0))

        tg: Optional[TelegramMtprotoUploader] = None
        if need_tg:
            tg = TelegramMtprotoUploader(
                api_id=int(cfg["telegram_api_id"]),
                api_hash=str(cfg["telegram_api_hash"]),
                session_name=str(cfg.get("telegram_session_name", "mangadex_uploader")),
                session_string=str(cfg.get("telegram_string_session") or ""),
                channel_id=channel_id,
                limiter=tg_lim,
            )
            await tg.connect()

        try:
            batch_cfg = cfg.get("batch_sizes") or {}
            manga_batch_size = max(1, int(batch_cfg.get("manga", 25)))
            ch_batch_size = max(1, int(batch_cfg.get("chapters", 50)))
            edit_caption = bool(cfg.get("edit_page_captions", False))
            quality = str(cfg.get("quality", "data"))
            langs = [args.lang] if args.lang else list(cfg.get("translated_languages") or ["en"])
            ratings = list(cfg.get("content_ratings") or ["safe", "suggestive", "erotica", "pornographic"])
            statuses = resolve_statuses(args, cfg)
            years = resolve_year_range(args, cfg)

            if args.mode in ("test", "metadata"):
                if not db.get_state("tags_synced"):
                    await upload_tags_batch(md, tg, db, pb, upload_tg_batches=upload_tg_batches)
                    db.set_state("tags_synced", "1")

                limit_total = args.limit if args.limit is not None else (3 if args.mode == "test" else None)
                only_lang = langs if cfg.get("only_manga_with_lang", True) else None
                year_slices: List[Optional[int]] = years if years is not None else [None]
                using_years = years is not None

                processed = 0
                skipped = 0
                buf: List[Dict[str, Any]] = []

                for yr in year_slices:
                    if limit_total is not None and processed >= limit_total:
                        break
                    if completed_years is not None and yr in completed_years:
                        print(f"[{ts()}] [sync] year={yr} already finished in this session, skipping")
                        continue
                    cursor = None if (args.mode == "test" or using_years) else db.get_state("manga_cursor_created_at")
                    label = str(yr) if yr is not None else "all"
                    print(
                        f"[{ts()}] [sync] querying publication year={label} "
                        f"statuses={statuses or ['all']} langs={langs}"
                    )
                    for m in md.iter_manga(
                        content_ratings=ratings,
                        available_translated_languages=only_lang,
                        year=yr,
                        statuses=statuses or None,
                        created_at_since=cursor,
                    ):
                        if should_skip_manga(m, db, pb):
                            skipped += 1
                            continue
                        buf.append(m)
                        processed += 1
                        if len(buf) >= manga_batch_size:
                            await flush_manga_batch(
                                md, mal, tg, db, pb, buf,
                                upload_covers_flag=upload_covers_flag,
                                sync_all_covers=sync_all_covers,
                                one_cover_per_volume=one_cover_per_volume,
                                cover_locales=cover_locales,
                                upload_tg_batches=upload_tg_batches,
                                edit_caption=edit_caption,
                                channel_id=channel_id,
                                update_cursor=(not using_years),
                                progress=progress,
                            )
                            buf.clear()
                        if limit_total is not None and processed >= limit_total:
                            break
                    if buf:
                        await flush_manga_batch(
                            md, mal, tg, db, pb, buf,
                            upload_covers_flag=upload_covers_flag,
                            sync_all_covers=sync_all_covers,
                            one_cover_per_volume=one_cover_per_volume,
                            cover_locales=cover_locales,
                            upload_tg_batches=upload_tg_batches,
                            edit_caption=edit_caption,
                            channel_id=channel_id,
                            update_cursor=(not using_years),
                            progress=progress,
                        )
                        buf.clear()
                    if using_years:
                        print(f"[{ts()}] [sync] finished year={label} (synced={processed}, skipped={skipped})")
                        if completed_years is not None and (limit_total is None or processed < limit_total):
                            completed_years.add(yr)

                print(f"[{ts()}] [sync] done (synced={processed}, skipped_already_done={skipped})")

            elif args.mode == "manga":
                if not args.id:
                    raise SystemExit("--id <manga_uuid> is required for --mode manga")
                m = md.fetch_manga(args.id)
                await flush_manga_batch(
                    md, mal, tg, db, pb, [m],
                    upload_covers_flag=upload_covers_flag,
                    sync_all_covers=sync_all_covers,
                    one_cover_per_volume=one_cover_per_volume,
                    cover_locales=cover_locales,
                    upload_tg_batches=upload_tg_batches,
                    edit_caption=edit_caption,
                    channel_id=channel_id,
                    update_cursor=False,
                    progress=progress,
                )
                mal_id, _ = mal.resolve(m)
                ch_buf: List[Dict[str, Any]] = []
                for ch in md.iter_manga_chapters(
                    args.id,
                    translated_languages=langs,
                    content_ratings=ratings,
                ):
                    ch_buf.append(build_chapter_record(ch, args.id))
                    if len(ch_buf) >= ch_batch_size:
                        await flush_chapter_batch(
                            tg, db, pb, ch_buf, mal_id, upload_tg_batches=upload_tg_batches
                        )
                        ch_buf.clear()
                    if upload_pages_flag and tg is not None:
                        await upload_chapter_pages(
                            md, tg, db, pb,
                            manga_id=args.id,
                            mal_id=mal_id,
                            chapter_obj=ch,
                            quality=quality,
                            edit_caption=edit_caption,
                            channel_id=channel_id,
                            upload_tg_batches=upload_tg_batches,
                        )
                if ch_buf:
                    await flush_chapter_batch(
                        tg, db, pb, ch_buf, mal_id, upload_tg_batches=upload_tg_batches
                    )
        except MangaDexBlockedError as exc:
            print(f"[{ts()}] [ABORT] {exc}", file=sys.stderr)
            raise SystemExit(2)
        finally:
            if tg is not None:
                await tg.close()
    finally:
        db.close()


def is_fatal_sync_error(exc: BaseException) -> bool:
    """Return True for config/auth/block errors that retrying cannot fix."""
    if isinstance(exc, (KeyboardInterrupt, SystemExit, MangaDexBlockedError)):
        return True
    if isinstance(exc, (FileNotFoundError, json.JSONDecodeError)):
        return True
    if isinstance(exc, ValueError):
        msg = str(exc).lower()
        # Telethon raises ValueError("Request was unsuccessful N time(s)") on network drops — retry that!
        if "request was unsuccessful" in msg:
            return False
        if any(k in msg for k in ("requires ", "non-empty", "invalid literal", "missing")):
            return True
    msg = str(exc).lower()
    if any(
        needle in msg
        for needle in (
            "pocketbase auth failed (http 40",
            "pocketbase auth response missing token",
            "mtproto session not authorized",
            "authkeyunregistered",
            "sessionrevoked",
        )
    ):
        return True
    return False


def acquire_instance_lock(lock_path: Path):
    """Prevent two sync.py processes from colliding on state.db / .session."""
    lock_file = open(lock_path, "a+", encoding="utf-8")
    if fcntl is not None:
        try:
            fcntl.flock(lock_file.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            lock_file.close()
            raise SystemExit(
                f"[{ts()}] [lock] Another sync.py instance is already running ({lock_path}). Exiting."
            )
    lock_file.seek(0)
    lock_file.truncate()
    lock_file.write(f"{time.time():.0f}\n")
    lock_file.flush()
    return lock_file


def _interruptible_sleep(seconds: float, stop_flag: Dict[str, bool], sleeper: Callable[[float], None] = time.sleep) -> bool:
    """Sleep in 1s slices so SIGTERM/SIGINT exits immediately. Returns True if interrupted."""
    remaining = max(0.0, float(seconds))
    while remaining > 0:
        if stop_flag.get("stop"):
            return True
        step = min(1.0, remaining)
        sleeper(step)
        remaining -= step
    return bool(stop_flag.get("stop"))


def run_with_supervisor(
    runner: Callable[[Set[Optional[int]], Dict[str, int]], None],
    *,
    stop_flag: Optional[Dict[str, bool]] = None,
    sleeper: Callable[[float], None] = time.sleep,
    base_delay_sec: float = 15.0,
    max_delay_sec: float = 120.0,
) -> None:
    """Keep re-running a resumable sync pass after transient errors until it completes."""
    flag = stop_flag if stop_flag is not None else {"stop": False}
    completed_years: Set[Optional[int]] = set()
    progress: Dict[str, int] = {"count": 0}
    consecutive_failures = 0

    while not flag.get("stop"):
        before = progress["count"]
        try:
            runner(completed_years, progress)
            print(f"[{ts()}] [supervisor] Sync completed cleanly (total actions this run: {progress['count']}).")
            return
        except (KeyboardInterrupt, SystemExit):
            raise
        except Exception as exc:
            if is_fatal_sync_error(exc):
                print(f"[{ts()}] [supervisor] Fatal error, stopping: {exc}", file=sys.stderr)
                raise
            if progress["count"] > before:
                consecutive_failures = 1
            else:
                consecutive_failures += 1
            delay = min(max_delay_sec, base_delay_sec * (2 ** min(consecutive_failures - 1, 6)))
            print(
                f"[{ts()}] [supervisor] Transient error #{consecutive_failures}: {type(exc).__name__}: {exc}. "
                f"Auto-resuming in {delay:.0f}s..."
            )
            if _interruptible_sleep(delay, flag, sleeper=sleeper):
                print(f"[{ts()}] [supervisor] Stop requested, exiting cleanly.")
                return


def enable_ipv4_only() -> None:
    """Force urllib3/requests to use IPv4 (avoids 30s IPv6 timeouts in QEMU slirp)."""
    try:
        import socket
        import urllib3.util.connection as urllib3_cn

        urllib3_cn.allowed_gai_family = lambda: socket.AF_INET
    except Exception:
        pass


def main() -> None:
    parser = argparse.ArgumentParser(description="MangaDex -> PocketBase + Telegram MTProto sync")
    parser.add_argument("--config", default="config.json", help="Path to config.json")
    parser.add_argument(
        "--mode",
        choices=["test", "metadata", "manga", "status", "reset-db"],
        default="test",
    )
    parser.add_argument("--id", help="MangaDex manga UUID for --mode manga")
    parser.add_argument("--limit", type=int, default=None, help="Optional cap on number of manga synced")
    parser.add_argument("--lang", default=None, help="Override translated language (default from config.json, e.g. en)")
    parser.add_argument("--year-from", type=int, default=None, help="Start publication year (overrides config.json)")
    parser.add_argument("--year-to", type=int, default=None, help="End publication year (overrides config.json)")
    parser.add_argument("--status", default=None, help="Comma-separated statuses e.g. completed,ongoing")
    parser.add_argument("--yes", action="store_true", help="Confirm destructive action for --mode reset-db")
    parser.add_argument("--once", action="store_true", help="Disable auto-restart supervisor and run a single pass")
    args = parser.parse_args()
    cfg = load_config(args.config)
    if cfg.get("force_ipv4", True):
        enable_ipv4_only()

    # Quick read-only / destructive commands skip the lock & supervisor loop.
    if args.mode in ("status", "reset-db"):
        asyncio.run(run_sync(args, cfg))
        return

    lock_path = Path(str(cfg.get("db_path", "state.db"))).with_suffix(".lock")
    lock_file = acquire_instance_lock(lock_path)
    stop_flag: Dict[str, bool] = {"stop": False}

    def _handle_stop(signum, _frame):
        print(f"[{ts()}] [supervisor] Received signal {signum}, stopping cleanly...")
        stop_flag["stop"] = True
        raise KeyboardInterrupt

    for sig in (signal.SIGTERM, signal.SIGINT):
        try:
            signal.signal(sig, _handle_stop)
        except Exception:
            pass

    try:
        if args.once or args.mode == "test":
            asyncio.run(run_sync(args, cfg))
        else:
            run_with_supervisor(
                lambda done_years, prog: asyncio.run(
                    run_sync(args, cfg, completed_years=done_years, progress=prog)
                ),
                stop_flag=stop_flag,
            )
    except KeyboardInterrupt:
        print(f"[{ts()}] [supervisor] Stopped cleanly.")
    finally:
        try:
            lock_file.close()
        except Exception:
            pass


if __name__ == "__main__":
    main()
