"""Unit tests for mangadex_sync (pure local, zero network calls)."""

from __future__ import annotations

import json
import os
import sqlite3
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

    class _ConnectionError(_RequestException):
        pass

    class _Timeout(_RequestException):
        pass

    class _ChunkedEncodingError(_RequestException):
        pass

    fake_req.RequestException = _RequestException
    fake_req.ConnectionError = _ConnectionError
    fake_req.Timeout = _Timeout
    fake_req.exceptions = types.SimpleNamespace(
        ConnectionError=_ConnectionError,
        Timeout=_Timeout,
        ChunkedEncodingError=_ChunkedEncodingError,
    )
    fake_req.Response = object
    fake_req.Session = object
    sys.modules["requests"] = fake_req

from mal_client import MalResolver
from mangadex_client import MangaDexBlockedError, MangaDexClient, extract_primary_title
from pocketbase_sync import PocketBaseClient, pb_record_id
from rate_limiter import RateLimiter
from sync import (
    acquire_instance_lock,
    is_fatal_sync_error,
    resolve_statuses,
    resolve_year_range,
    run_with_supervisor,
    select_covers,
    should_skip_manga,
)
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

    def test_client_id_prefers_mal_v2_over_jikan(self) -> None:
        sess = MagicMock()
        sess.headers = {}
        resp_ok = MagicMock(status_code=200)
        resp_ok.json.return_value = {
            "data": [{"node": {"id": 314, "title": "Green Boy", "alternative_titles": {}}}]
        }
        sess.get.return_value = resp_ok

        r = MalResolver(
            self.db,
            mode="jikan",
            mal_client_id="my_real_client_id",
            jikan_limiter=self.lim,
            mal_v2_limiter=self.lim,
            session=sess,
        )
        self.assertEqual(r.mode, "mal_v2")
        manga = {"id": "m-gb", "attributes": {"title": {"en": "Green Boy"}, "links": {}}}
        self.assertEqual(r.resolve(manga), (314, "mal_v2"))
        called_url = sess.get.call_args[0][0]
        self.assertEqual(called_url, "https://api.myanimelist.net/v2/manga")
        self.assertEqual(sess.get.call_args[1]["headers"]["X-MAL-CLIENT-ID"], "my_real_client_id")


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

    def test_cover_manga_lookup_and_reset_collections(self) -> None:
        sess = MagicMock()
        auth_resp = MagicMock(status_code=200)
        auth_resp.json.return_value = {"token": "tok_abc"}
        sess.post.return_value = auth_resp

        cov_found = MagicMock(status_code=200)
        cov_found.json.return_value = {"id": "abc", "cover_id": "cv-1", "tg_msg_id": 99, "tg_doc_id": "mtproto:1"}
        not_found = MagicMock(status_code=404, text="not found")
        manga_found = MagicMock(status_code=200)
        manga_found.json.return_value = {"status": "completed", "updated_at_md": "2020-01-01T00:00:00", "mal_id": 55}
        deleted = MagicMock(status_code=204, text="")
        created = MagicMock(status_code=200, text="{}")

        sess.request.side_effect = [
            cov_found,
            not_found,
            manga_found,
            deleted, not_found, deleted, deleted, deleted,  # 5 deletes
            created, created, created, created, created,      # 5 recreates
        ]

        pb = PocketBaseClient("http://127.0.0.1:8090", "admin@example.com", "pw", session=sess)
        self.assertTrue(pb.has_cover("cv-1"))
        self.assertFalse(pb.has_cover("cv-missing"))
        state = pb.get_manga_state("m-done")
        self.assertEqual(state, {"status": "completed", "updated_at_md": "2020-01-01T00:00:00", "mal_id": 55})

        recreated = pb.reset_collections()
        self.assertEqual(recreated, ["md_tags", "md_manga", "md_covers", "md_chapters", "md_pages"])


class TestYearlyBatchAndAllCovers(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.db_path = os.path.join(self.tmp.name, "state.db")
        self.db = SyncDB(self.db_path)
        clock = FakeClock()
        self.lim = RateLimiter(self.db, "md", 0.0, clock=clock, sleeper=clock.sleep)

    def tearDown(self) -> None:
        self.db.close()
        self.tmp.cleanup()

    def test_completed_manga_never_resends_and_reset_preserves_rate_state(self) -> None:
        self.db.set_next_allowed_at("telegram", 9999.0)
        self.db.mark_manga_batch(
            [{"id": "m-done", "mal_id": 1, "status": "completed", "updated_at": "2020-01-01T00:00:00+00:00"}],
            tg_msg_id=10,
            batch_name="pb",
        )
        self.db.mark_manga_batch(
            [{"id": "m-ong", "mal_id": 2, "status": "ongoing", "updated_at": "2020-01-01T00:00:00+00:00"}],
            tg_msg_id=11,
            batch_name="pb",
        )
        # Completed skips even if updatedAt changed; ongoing re-syncs when updatedAt changes.
        self.assertTrue(self.db.is_manga_synced("m-done", "2026-12-01T00:00:00+00:00"))
        self.assertFalse(self.db.is_manga_synced("m-ong", "2026-12-01T00:00:00+00:00"))
        self.assertTrue(self.db.is_manga_synced("m-ong", "2020-01-01T00:00:00+00:00"))

        self.db.reset_all()
        self.assertEqual(self.db.summary()["counts"]["sent_manga"], 0)
        self.assertEqual(self.db.get_next_allowed_at("telegram"), 9999.0)

    def test_legacy_db_migration_adds_status_column(self) -> None:
        legacy_path = os.path.join(self.tmp.name, "legacy.db")
        conn = sqlite3.connect(legacy_path)
        conn.execute(
            """
            CREATE TABLE sent_manga (
                manga_id TEXT PRIMARY KEY,
                mal_id INTEGER,
                updated_at_md TEXT,
                tg_msg_id INTEGER,
                batch_name TEXT,
                synced_at INTEGER NOT NULL
            )
            """
        )
        conn.commit()
        conn.close()

        migrated = SyncDB(legacy_path)
        try:
            cols = [r["name"] for r in migrated.conn.execute("PRAGMA table_info(sent_manga)").fetchall()]
            self.assertIn("status", cols)
        finally:
            migrated.close()

    def test_fetch_manga_covers_paginates_all_covers(self) -> None:
        sess = MagicMock()
        sess.headers = {}
        page1_items = [
            {"id": f"c{i}", "attributes": {"fileName": f"f{i}.jpg", "volume": str(i), "locale": "ja", "description": f"d{i}"}}
            for i in range(100)
        ]
        page2_items = [
            {"id": "c100", "attributes": {"fileName": "f100.jpg", "volume": "100", "locale": "en", "description": "alt"}}
        ]
        r1 = MagicMock(status_code=200)
        r1.json.return_value = {"data": page1_items, "total": 101}
        r2 = MagicMock(status_code=200)
        r2.json.return_value = {"data": page2_items, "total": 101}
        sess.get.side_effect = [r1, r2]

        client = MangaDexClient("TestAgent/1.0", self.lim, self.lim, session=sess)
        covers = client.fetch_manga_covers("manga-xyz")
        self.assertEqual(len(covers), 101)
        self.assertEqual(covers[100]["cover_id"], "c100")
        self.assertEqual(covers[100]["locale"], "en")
        self.assertEqual(covers[100]["description"], "alt")

    def test_iter_manga_passes_year_and_statuses(self) -> None:
        sess = MagicMock()
        sess.headers = {}
        captured = []

        def fake_get(url, params=None, timeout=None):
            captured.append(params)
            r = MagicMock(status_code=200)
            r.json.return_value = {"data": [], "total": 0}
            return r

        sess.get.side_effect = fake_get
        client = MangaDexClient("TestAgent/1.0", self.lim, self.lim, session=sess)
        list(client.iter_manga(year=1997, statuses=["completed", "ongoing"], available_translated_languages=["en"]))
        self.assertIn(("year", 1997), captured[0])
        self.assertIn(("status[]", "completed"), captured[0])
        self.assertIn(("status[]", "ongoing"), captured[0])

    def test_should_skip_manga_backfills_completed_from_pocketbase(self) -> None:
        pb = MagicMock()
        pb.get_manga_state.return_value = {
            "status": "completed",
            "updated_at_md": "2018-05-01T00:00:00",
            "mal_id": 777,
        }
        m_obj = {"id": "m-pb", "attributes": {"updatedAt": "2026-12-01T00:00:00"}}
        self.assertTrue(should_skip_manga(m_obj, self.db, pb))
        # Now cached locally so a second check does not hit PocketBase.
        pb.get_manga_state.reset_mock()
        self.assertTrue(should_skip_manga(m_obj, self.db, pb))
        pb.get_manga_state.assert_not_called()

    def test_resolve_year_range_and_statuses(self) -> None:
        ns = types.SimpleNamespace(year_from=None, year_to=None, status=None)
        cfg = {"year_from": 2010, "year_to": 2012, "statuses": ["Completed", "ongoing"]}
        self.assertEqual(resolve_year_range(ns, cfg), [2010, 2011, 2012])
        self.assertEqual(resolve_statuses(ns, cfg), ["completed", "ongoing"])

        ns_override = types.SimpleNamespace(year_from=1997, year_to=1997, status="ongoing")
        self.assertEqual(resolve_year_range(ns_override, cfg), [1997])
        self.assertEqual(resolve_statuses(ns_override, cfg), ["ongoing"])

    def test_retries_connection_error_on_get_and_download(self) -> None:
        import requests

        clock = FakeClock()
        lim = RateLimiter(self.db, "md_retry", 0.0, clock=clock, sleeper=clock.sleep)
        sess = MagicMock()
        sess.headers = {}
        ok_json = MagicMock(status_code=200)
        ok_json.json.return_value = {"data": [{"id": "t1"}]}
        ok_bytes = MagicMock(status_code=200, content=b"jpeg-bytes")
        sess.get.side_effect = [
            requests.ConnectionError("Remote end closed connection without response"),
            ok_json,
            requests.Timeout("read timed out"),
            ok_bytes,
        ]
        client = MangaDexClient("TestAgent/1.0", lim, lim, session=sess)
        self.assertEqual(client.fetch_tags(), [{"id": "t1"}])
        slept_after_get = len(clock.slept)
        self.assertGreaterEqual(slept_after_get, 1)
        self.assertEqual(client.download_bytes("https://uploads.mangadex.org/covers/x/y.jpg"), b"jpeg-bytes")
        self.assertGreater(len(clock.slept), slept_after_get)
        self.assertEqual(sess.get.call_count, 4)

    def test_select_covers_one_per_volume_and_preserves_synced(self) -> None:
        raw = [
            {"cover_id": "v1-es", "filename": "a.jpg", "volume": "1", "locale": "es"},
            {"cover_id": "v1-ja", "filename": "b.jpg", "volume": "1", "locale": "ja"},
            {"cover_id": "v1-en", "filename": "c.jpg", "volume": "1", "locale": "en"},
            {"cover_id": "v2-es", "filename": "d.jpg", "volume": "2", "locale": "es"},
            {"cover_id": "v2-ja", "filename": "e.jpg", "volume": "2", "locale": "ja"},
            {"cover_id": "v3-en", "filename": "f.jpg", "volume": "3", "locale": "en"},
            {"cover_id": "v3-ko", "filename": "g.jpg", "volume": "3", "locale": "ko"},
        ]
        # Default: 1 per volume preferring original_language='ja', then 'en'.
        picked = select_covers(raw, original_language="ja", one_cover_per_volume=True)
        self.assertEqual([c["cover_id"] for c in picked], ["v1-ja", "v2-ja", "v3-en"])

        # Preserves already-uploaded non-ja cover so switching modes does not re-upload vol 1.
        kept = select_covers(
            raw,
            original_language="ja",
            one_cover_per_volume=True,
            is_already_synced=lambda cid: cid == "v1-es",
        )
        self.assertEqual([c["cover_id"] for c in kept], ["v1-es", "v2-ja", "v3-en"])

        # Explicit cover_locales with one_cover_per_volume=False filters cleanly.
        filtered = select_covers(
            raw,
            original_language="ja",
            one_cover_per_volume=False,
            cover_locales=["en"],
        )
        self.assertEqual([c["cover_id"] for c in filtered], ["v1-en", "v3-en"])

    def test_supervisor_recovers_until_done_and_stops_on_fatal(self) -> None:
        import requests

        attempts = {"n": 0}
        slept = []

        def flaky_runner(done_years, progress):
            attempts["n"] += 1
            if attempts["n"] == 1:
                progress["count"] += 3
                done_years.add(2020)
                raise requests.ConnectionError("DNS flap")
            if attempts["n"] == 2:
                raise ValueError("Request was unsuccessful 6 time(s)")
            self.assertIn(2020, done_years)
            progress["count"] += 2

        run_with_supervisor(
            flaky_runner,
            sleeper=slept.append,
            base_delay_sec=2.0,
            max_delay_sec=10.0,
        )
        self.assertEqual(attempts["n"], 3)
        self.assertEqual(sum(slept), 6.0)  # 2s after #1 (progress reset), then 4s after #2

        self.assertFalse(is_fatal_sync_error(ValueError("Request was unsuccessful 6 time(s)")))
        self.assertTrue(is_fatal_sync_error(ValueError("PocketBase requires pocketbase_url")))
        self.assertTrue(is_fatal_sync_error(RuntimeError("PocketBase auth failed (HTTP 400): bad")))

        with self.assertRaises(MangaDexBlockedError):
            run_with_supervisor(
                lambda _y, _p: (_ for _ in ()).throw(MangaDexBlockedError("403")),
                sleeper=slept.append,
                base_delay_sec=1.0,
            )

    def test_instance_lock_blocks_second_process(self) -> None:
        lock_path = Path(self.tmp.name) / "state.lock"
        f1 = acquire_instance_lock(lock_path)
        try:
            with self.assertRaises(SystemExit):
                acquire_instance_lock(lock_path)
        finally:
            f1.close()
        # Once released, acquiring again succeeds.
        f2 = acquire_instance_lock(lock_path)
        f2.close()

    def test_pocketbase_retries_transient_errors(self) -> None:
        import requests
        from unittest.mock import patch

        sess = MagicMock()
        r_502 = MagicMock(status_code=502, text="bad gateway")
        r_ok = MagicMock(status_code=200)
        r_ok.json.return_value = {"id": "abc"}
        sess.request.side_effect = [
            requests.ConnectionError("pb restarted"),
            r_502,
            r_ok,
        ]
        pb = PocketBaseClient("http://127.0.0.1:8090", "a@b.c", "pw", session=sess)
        pb.token = "tok"
        with patch("pocketbase_sync.time.sleep"):
            rec = pb.get_record("md_manga", "m1")
        self.assertEqual(rec, {"id": "abc"})
        self.assertEqual(sess.request.call_count, 3)


if __name__ == "__main__":
    unittest.main()
