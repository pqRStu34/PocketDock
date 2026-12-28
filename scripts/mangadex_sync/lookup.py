"""Bidirectional lookup CLI against local state.db."""

from __future__ import annotations

import argparse
import json

from sync_db import SyncDB


def main() -> None:
    parser = argparse.ArgumentParser(description="Lookup synced MangaDex / Telegram / MAL mappings")
    parser.add_argument("--db", default="state.db")
    parser.add_argument("--md-page-id", help="Lookup by canonical md_page_id")
    parser.add_argument("--tg-id", help="Lookup by tg_file_unique_id / mtproto doc ref")
    parser.add_argument("--mal-id", type=int, help="Lookup manga by MyAnimeList ID")
    args = parser.parse_args()

    db = SyncDB(args.db)
    try:
        if args.md_page_id:
            res = db.get_by_md_page_id(args.md_page_id)
        elif args.tg_id:
            res = db.get_by_tg_unique_id(args.tg_id)
        elif args.mal_id is not None:
            res = db.get_manga_by_mal_id(args.mal_id)
        else:
            res = db.summary()
        print(json.dumps(res, indent=2))
    finally:
        db.close()


if __name__ == "__main__":
    main()
