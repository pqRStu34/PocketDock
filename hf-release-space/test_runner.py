import hashlib
import hmac
import importlib.util
import sys
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location("runner", Path(__file__).with_name("runner.py"))
assert spec and spec.loader
runner = importlib.util.module_from_spec(spec)
sys.modules["runner"] = runner
spec.loader.exec_module(runner)


class RunnerTests(unittest.TestCase):
    def test_verify_webhook_signature(self):
        secret = "top-secret-key"
        body = b'{"ref":"refs/heads/main"}'
        good_sig = "sha256=" + hmac.new(secret.encode(), body, hashlib.sha256).hexdigest()
        self.assertTrue(runner.verify_webhook_signature(secret, body, good_sig))
        self.assertFalse(runner.verify_webhook_signature(secret, body, "sha256=deadbeef"))
        self.assertFalse(runner.verify_webhook_signature(secret, body, ""))
        self.assertFalse(runner.verify_webhook_signature("", body, good_sig))

    def test_format_release_tag(self):
        self.assertEqual(runner.format_release_tag("355447dabcd1234", "build-"), "build-355447d")
        self.assertEqual(runner.format_release_tag("abcdef123", "v1/"), "v1abcdef1")

    def test_parse_watch_repos(self):
        got = runner.parse_watch_repos("pqRStu34/PocketDock, invalid, foo/bar, pqRStu34/PocketDock")
        self.assertEqual(got, ["pqRStu34/PocketDock", "foo/bar"])

    def test_redact_masks_token(self):
        orig = runner.GITHUB_TOKEN
        try:
            runner.GITHUB_TOKEN = "ghp_secret123"
            self.assertEqual(runner.redact("auth ghp_secret123 failed"), "auth *** failed")
        finally:
            runner.GITHUB_TOKEN = orig

    def test_render_dashboard_contains_key_sections(self):
        html_out = runner.render_dashboard()
        self.assertIn("PocketDock Auto-Release Runner", html_out)
        self.assertIn("LIVE LOGS", html_out)
        self.assertIn("border-radius:6px", html_out)

    def test_concurrent_state_save(self):
        import threading
        errors = []

        def writer(idx: int):
            try:
                for i in range(25):
                    with runner.STATE.lock:
                        runner.STATE.repos[f"owner/repo-{idx}"] = {"iter": i}
                    runner.STATE.save()
            except Exception as e:
                errors.append(e)

        threads = [threading.Thread(target=writer, args=(t,)) for t in range(6)]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        self.assertEqual(errors, [])

    def test_select_releases_to_prune_out_of_order(self):
        rels = [
            {"id": 5, "tag_name": "build-5", "published_at": "2026-12-27T12:08:00Z"},
            {"id": 4, "tag_name": "build-4", "published_at": "2026-12-27T11:54:00Z"},
            {"id": 2, "tag_name": "build-2", "published_at": "2026-12-27T11:22:00Z"},
            {"id": 1, "tag_name": "build-1", "published_at": "2026-12-27T10:46:00Z"},
            {"id": 3, "tag_name": "build-3", "published_at": "2026-12-27T11:36:00Z"},
            {"id": 6, "tag_name": "build-6", "published_at": "2026-12-27T12:30:00Z"},
            {"id": 99, "tag_name": "v1.0.0", "published_at": "2025-01-01T00:00:00Z"},
        ]
        pruned = runner.select_releases_to_prune(rels, "build-", keep=5, keep_id=6)
        self.assertEqual([r["tag_name"] for r in pruned], ["build-1"])


if __name__ == "__main__":
    unittest.main()
