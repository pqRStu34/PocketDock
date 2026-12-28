"""Unit tests for mangadex_sync (pure local, zero network calls)."""

from __future__ import annotations

import json
import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import MagicMock

import types

sys.path.insert(0, str(Path(__file__).resolve().parent))

try:
    import requests  # noqa: F401
except ModuleNotFoundError:
    fake_req = types.ModuleType("requests")

    class _RequestException(Exception):
        pass

    fake_req.RequestException = _RequestException
    fake_req.Response = object
    fake_req.Session = object
    sys.modules["requests"] = fake_req

from mal_client import MalResolver
from mangadex_client import MangaDexBlockedError, MangaDexClient, extract_primary_title
from pocketbase_sync import PocketBaseClient, pb_record_id
from rate_limiter import RateLimiter
from sync_db import SyncDB, make_md_page_id
from telegram_mtproto import (
    CAPTION_LIMIT,
    build_batch_caption,
    build_cover_caption,
    build_page_caption,
)


class FakeClock:
    def __init__(self, start: float = 1000.0) -> None:
        self.now = start
        self.slept: list[float] = []

    def __call__(self) -> float:
        return self.now

    def sleep(self, sec: float) -> None:
        self.slept.append(sec)
        self.now += sec


class TestRateLimiter(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.db = SyncDB(os.path.join(self.tmp.name, "state.db"))

    def tearDown(self) -> None:
        self.db.close()
        self.tmp.cleanup()

    def test_persistent_interval_and_backoff(self) -> None:
        clock = FakeClock(1000.0)
        lim = RateLimiter(self.db, "telegram", 3.0, clock=clock, sleeper=clock.sleep)
        self.assertEqual(lim.wait(), 0.0)
        # Next call before 3.0s elapsed waits ~3.0s.
        self.assertAlmostEqual(lim.wait(), 3.0, places=3)
        # Persist backoff and simulate process restart with new RateLimiter instance.
        lim.backoff(30.0, jitter_max=1.0)
        lim2 = RateLimiter(self.db, "telegram", 3.0, clock=clock, sleeper=clock.sleep)
        waited = lim2.wait()
        self.assertGreaterEqual(waited, 31.0)

    def test_cooldown_every_n(self) -> None:
        clock = FakeClock(2000.0)
        lim = RateLimiter(
            self.db, "tg_cd", 1.0, cooldown_every=2, cooldown_sec=10.0, clock=clock, sleeper=clock.sleep
        )
        lim.wait()  # 1st sets +1
        lim.wait()  # 2nd sets +10
        waited = lim.wait()  # 3rd waits 10
        self.assertAlmostEqual(waited, 10.0, places=3)


class TestSyncDB(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.db = SyncDB(os.path.join(self.tmp.name, "state.db"))

    def tearDown(self) -> None:
        self.db.close()
        self.tmp.cleanup()

    def test_bidirectional_page_and_mal_lookup(self) -> None:
        md_page_id = make_md_page_id("ch-111", "data", 1, "1-abcdef.png")
        self.assertEqual(md_page_id, "ch-111:data:0001:1-abcdef.png")

        self.db.mark_page(
            {
                "md_page_id": md_page_id,
                "chapter_id": "ch-111",
                "manga_id": "mg-222",
                "mal_id": 12345,
                "quality": "data",
                "page_index": 1,
                "filename": "1-abcdef.png",
                "sha256": "deadbeef",
                "byte_size": 4096,
                "tg_channel_id": -100123456,
                "tg_msg_id": 77,
                "tg_file_unique_id": "AgAD_UNIQUE_123",
            }
        )
        by_md = self.db.get_by_md_page_id(md_page_id)
        by_tg = self.db.get_by_tg_unique_id("AgAD_UNIQUE_123")
        self.assertIsNotNone(by_md)
        self.assertIsNotNone(by_tg)
        self.assertEqual(by_md["tg_msg_id"], 77)
        self.assertEqual(by_tg["md_page_id"], md_page_id)
        self.assertEqual(by_tg["type"], "page")

        self.db.mark_manga_batch(
            [{"id": "mg-222", "mal_id": 12345, "updated_at": "2026-01-01T00:00:00+00:00"}],
            tg_msg_id=10,
            batch_name="batch_manga_00001.json",
        )
        self.assertTrue(self.db.is_manga_synced("mg-222", "2026-01-01T00:00:00+00:00"))
        self.assertEqual(self.db.get_manga_by_mal_id(12345)[0]["manga_id"], "mg-222")


class TestMangaDexClient(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.db = SyncDB(os.path.join(self.tmp.name, "state.db"))
        clock = FakeClock()
        self.lim = RateLimiter(self.db, "md", 0.0, clock=clock, sleeper=clock.sleep)

    def tearDown(self) -> None:
        self.db.close()
        self.tmp.cleanup()

    def test_403_aborts_immediately(self) -> None:
        sess = MagicMock()
        sess.headers = {}
        resp = MagicMock()
        resp.status_code = 403
        sess.get.return_value = resp
        client = MangaDexClient("TestAgent/1.0", self.lim, self.lim, session=sess)
        with self.assertRaises(MangaDexBlockedError):
            client.fetch_tags()
        self.assertEqual(sess.get.call_count, 1)

    def test_iter_manga_passes_english_filter_and_dedups(self) -> None:
        sess = MagicMock()
        sess.headers = {}
        seen_params = []

        def fake_get(url, params=None, timeout=None):
            seen_params.append(params)
            r = MagicMock()
            r.status_code = 200
            r.json.return_value = {
                "data": [
                    {"id": "m1", "attributes": {"title": {"en": "One"}, "createdAt": "2025-01-01T00:00:00+00:00"}},
                    {"id": "m1", "attributes": {"title": {"en": "One Dup"}, "createdAt": "2025-01-01T00:00:01+00:00"}},
                    {"id": "m2", "attributes": {"title": {"ja-ro": "Two"}, "createdAt": "2025-01-01T00:00:02+00:00"}},
                ],
                "total": 3,
            }
            return r

        sess.get.side_effect = fake_get
        client = MangaDexClient("TestAgent/1.0", self.lim, self.lim, session=sess)
        items = list(client.iter_manga(available_translated_languages=["en"]))
        self.assertEqual([i["id"] for i in items], ["m1", "m2"])
        self.assertEqual(extract_primary_title(items[1]), "Two")
        self.assertIn(("availableTranslatedLanguage[]", "en"), seen_params[0])


class TestMalResolver(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.db = SyncDB(os.path.join(self.tmp.name, "state.db"))
        clock = FakeClock()
        self.lim = RateLimiter(self.db, "jikan", 0.0, clock=clock, sleeper=clock.sleep)

    def tearDown(self) -> None:
        self.db.close()
        self.tmp.cleanup()

    def test_native_links_mal_uses_zero_requests(self) -> None:
        sess = MagicMock()
        sess.headers = {}
        r = MalResolver(self.db, mode="jikan", jikan_limiter=self.lim, session=sess)
        mal_id, src = r.resolve({"id": "m1", "attributes": {"links": {"mal": "9988"}}})
        self.assertEqual((mal_id, src), (9988, "mangadex_links"))
        sess.get.assert_not_called()

    def test_jikan_504_skips_gracefully_and_caches_success(self) -> None:
        sess = MagicMock()
        sess.headers = {}
        resp_504 = MagicMock(status_code=504)
        resp_ok = MagicMock(status_code=200)
        resp_ok.json.return_value = {
            "data": [{"mal_id": 42, "title": "Cool Manga", "published": {"prop": {"from": {"year": 2022}}}}]
        }
        sess.get.side_effect = [resp_504, resp_ok]

        r = MalResolver(self.db, mode="jikan", jikan_limiter=self.lim, session=sess)
        manga = {"id": "m2", "attributes": {"title": {"en": "Cool Manga"}, "year": 2022, "links": {}}}

        self.assertEqual(r.resolve(manga), (None, "jikan_error"))
        self.assertEqual(r.resolve(manga), (42, "jikan"))
        # Third lookup hits SQLite negative/positive cache with zero extra HTTP call.
        self.assertEqual(r.resolve(manga), (42, "cache:jikan"))
        self.assertEqual(sess.get.call_count, 2)


class TestCaptions(unittest.TestCase):
    def test_captions_parse_and_respect_limit(self) -> None:
        cap = build_page_caption(
            md_page_id="ch-12345678:data:0001:1-abc.png",
            manga_id="mg-12345678-abcd",
            chapter_id="ch-12345678-efgh",
            mal_id=54321,
            quality="data",
            page_index=1,
            byte_size=123456,
            filename="1-abc.png",
            tg_file_unique_id="AgAD_TEST_999",
        )
        self.assertLessEqual(len(cap), CAPTION_LIMIT)
        header_line, tag_line = cap.split("\n", 1)
        parsed = json.loads(header_line)
        self.assertEqual(parsed["t"], "pg")
        self.assertEqual(parsed["mal"], 54321)
        self.assertIn("#mal_54321", tag_line)

        cov = build_cover_caption(
            cover_id="cv-1", manga_id="mg-1", mal_id=7, filename="cover.jpg", volume="1"
        )
        self.assertLessEqual(len(cov), CAPTION_LIMIT)
        self.assertEqual(json.loads(cov.split("\n", 1)[0])["t"], "cv")

        bat = build_batch_caption("manga", "batch_manga_00001.json", 25)
        self.assertEqual(json.loads(bat.split("\n", 1)[0])["k"], "manga")


class TestPocketBaseClient(unittest.TestCase):
    def test_pb_record_id_is_deterministic_15_hex(self) -> None:
        a = pb_record_id("ch-111:data:0001:1-abc.png")
        b = pb_record_id("ch-111:data:0001:1-abc.png")
        c = pb_record_id("ch-111:data:0002:2-def.png")
        self.assertEqual(a, b)
        self.assertNotEqual(a, c)
        self.assertEqual(len(a), 15)
        self.assertRegex(a, r"^[0-9a-f]{15}$")

    def test_auth_ensure_collections_and_upsert(self) -> None:
        sess = MagicMock()
        auth_resp = MagicMock(status_code=200)
        auth_resp.json.return_value = {"token": "tok_abc"}
        sess.post.return_value = auth_resp

        # GET missing collection -> 404, POST create -> 200 (x5 collections)
        # PATCH missing record -> 404, POST create record -> 200
        # PATCH existing record -> 200
        not_found = MagicMock(status_code=404, text="not found")
        ok = MagicMock(status_code=200, text="{}")
        responses = []
        for _ in range(5):
            responses.extend([not_found, ok])
        responses.extend([not_found, ok, ok])
        sess.request.side_effect = responses

        pb = PocketBaseClient("http://127.0.0.1:8090", "admin@example.com", "pw", session=sess)
        created = pb.ensure_collections()
        self.assertEqual(created, ["md_tags", "md_manga", "md_covers", "md_chapters", "md_pages"])

        rid1 = pb.upsert_manga({"id": "m1", "title": "Test", "mal_id": 123, "raw_json": {"ok": True}})
        rid2 = pb.upsert_manga({"id": "m1", "title": "Test2", "mal_id": 123, "raw_json": {"ok": True}})
        self.assertEqual(rid1, rid2)
        self.assertEqual(rid1, pb_record_id("m1"))


if __name__ == "__main__":
    unittest.main()
