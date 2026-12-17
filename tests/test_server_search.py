"""Network-free tests for server.resolve(search_only=True) and the /api/resolve?mode=search route.

Run from the repo root:  python -I -m unittest discover -s tests -v
"""
import http.client
import json
import os
import sys
import tempfile
import threading
import unittest
from unittest import mock
from urllib.parse import quote

# `python -I` drops the cwd from sys.path and discover only adds tests/, so add the repo root ourselves.
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if ROOT not in sys.path:
    sys.path.insert(0, ROOT)

# server.py creates its cache dir at import time: keep that out of the real repo cache.
_TMP = tempfile.TemporaryDirectory(prefix="dropline-test-")
os.environ["DROPLINE_CACHE"] = os.path.join(_TMP.name, "cache")

import server  # noqa: E402


def tearDownModule():
    _TMP.cleanup()


def vid(n):
    """A valid 11-char YouTube id."""
    return ("id%09d" % n)[:11]


def entry(n=1, **kw):
    e = {"id": vid(n), "title": "Song %d" % n, "duration": 200, "channel": "Chan"}
    e.update(kw)
    return e


class FakeYDL:
    """Stands in for server._ydl(extra): a context manager whose extract_info records calls and returns canned data."""

    def __init__(self, info=None):
        self.info = {"entries": []} if info is None else info
        self.calls = []        # (url, kwargs) for each extract_info
        self.opts = []         # `extra` dict for each _ydl() construction

    def factory(self, extra=None):
        self.opts.append(dict(extra or {}))
        return _Ctx(self)


class _Ctx:
    def __init__(self, owner):
        self.owner = owner

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        return False

    def extract_info(self, url, *args, **kwargs):
        self.owner.calls.append((url, kwargs))
        return self.owner.info


def run_search(text, info=None):
    fake = FakeYDL(info)
    with mock.patch.object(server, "_ydl", fake.factory):
        out = server.resolve(text, search_only=True)
    return out, fake


class SearchOnlyQueryTests(unittest.TestCase):
    def assert_single_search(self, text, expected_query):
        out, fake = run_search(text, {"entries": [entry(1)]})
        self.assertEqual(len(fake.calls), 1, "exactly one extract_info call expected")
        self.assertEqual(fake.calls[0][0], expected_query)
        self.assertEqual(len(fake.opts), 1)
        self.assertEqual(len(out), 1)

    def test_plain_text(self):
        self.assert_single_search("daft punk one more time", "ytsearch1:daft punk one more time")

    def test_surrounding_whitespace_stripped(self):
        self.assert_single_search("   hello world \t ", "ytsearch1:hello world")

    def test_url_is_not_followed(self):
        self.assert_single_search("https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                                  "ytsearch1:https://www.youtube.com/watch?v=dQw4w9WgXcQ")

    def test_playlist_url_is_not_followed(self):
        self.assert_single_search("https://youtube.com/playlist?list=PLx",
                                  "ytsearch1:https://youtube.com/playlist?list=PLx")

    def test_video_plus_list_is_not_expanded(self):
        # the non-search path would turn this into two lookups (the video, then the playlist)
        self.assert_single_search("watch?v=x&list=y", "ytsearch1:watch?v=x&list=y")

    def test_youtu_be_text_is_not_treated_as_url(self):
        self.assert_single_search("youtu.be/abc", "ytsearch1:youtu.be/abc")

    def test_extractor_syntax_is_inert(self):
        # yt-dlp only honours the first ytsearchN: prefix, so the stranger's text stays part of the query.
        for text in ("ytsearch5:foo", "ytsearchall:foo", "ytsearch1:foo", "ytsearchdate10:foo"):
            with self.subTest(text=text):
                self.assert_single_search(text, "ytsearch1:" + text)

    def test_control_chars_and_newlines_replaced(self):
        out, fake = run_search("a\r\nb\tc\x00d\x1be", {"entries": [entry(1)]})
        q = fake.calls[0][0]
        self.assertEqual(q, "ytsearch1:a  b c d e")
        self.assertTrue(q.startswith("ytsearch1:"))
        body = q[len("ytsearch1:"):]
        self.assertFalse([c for c in body if ord(c) < 0x20], "no control characters may survive")
        self.assertNotIn("\n", q)
        self.assertNotIn("\r", q)

    def test_newline_cannot_smuggle_second_query(self):
        out, fake = run_search("foo\nhttps://evil.example/x", {"entries": [entry(1)]})
        self.assertEqual(fake.calls[0][0], "ytsearch1:foo https://evil.example/x")
        self.assertEqual(len(fake.calls), 1)

    def test_length_capped_at_120(self):
        out, fake = run_search("x" * 500, {"entries": [entry(1)]})
        self.assertEqual(fake.calls[0][0], "ytsearch1:" + "x" * 120)

    def test_length_cap_applies_after_control_char_replacement_and_restrip(self):
        # 119 chars, then a newline at index 119 (becomes a space, then stripped), then more text
        text = "y" * 119 + "\n" + "z" * 50
        out, fake = run_search(text, {"entries": [entry(1)]})
        self.assertEqual(fake.calls[0][0], "ytsearch1:" + "y" * 119)

    def test_exactly_120_kept(self):
        out, fake = run_search("w" * 120, {"entries": [entry(1)]})
        self.assertEqual(fake.calls[0][0], "ytsearch1:" + "w" * 120)

    def test_empty_and_whitespace_return_empty_without_lookup(self):
        for text in ("", "   ", "\n\t \r\n", "\x00\x01\x02", " \x00 "):
            with self.subTest(text=repr(text)):
                out, fake = run_search(text, {"entries": [entry(1)]})
                self.assertEqual(out, [])
                self.assertEqual(fake.calls, [])
                self.assertEqual(fake.opts, [])

    def test_options_noplaylist_and_extract_flat(self):
        out, fake = run_search("anything", {"entries": [entry(1)]})
        opts = fake.opts[0]
        self.assertIs(opts.get("noplaylist"), True)
        self.assertEqual(opts.get("extract_flat"), "in_playlist")
        self.assertIs(opts.get("skip_download"), True)
        self.assertIs(fake.calls[0][1].get("download"), False)


class SearchOnlyResultTests(unittest.TestCase):
    def test_at_most_one_item(self):
        out, _ = run_search("q", {"entries": [entry(1), entry(2), entry(3)]})
        self.assertEqual(len(out), 1)
        self.assertEqual(out[0]["id"], vid(1))

    def test_item_shape(self):
        out, _ = run_search("q", {"entries": [entry(1, uploader="U", channel=None)]})
        self.assertEqual(out, [{"id": vid(1), "title": "Song 1", "duration": 200, "channel": "U"}])

    def test_bad_ids_filtered(self):
        bad = [entry(1, id="short"), entry(2, id="x" * 12), entry(3, id="bad id/../x"), entry(4, id=""),
               entry(5, id=None), entry(6, id="abc$efghijk")]
        out, _ = run_search("q", {"entries": bad})
        self.assertEqual(out, [])

    def test_private_and_deleted_filtered(self):
        entries = [entry(1, title="[Private video]"), entry(2, title="[Deleted video]")]
        out, _ = run_search("q", {"entries": entries})
        self.assertEqual(out, [])

    def test_too_long_for_a_request_filtered(self):
        # a stranger's request must be a song: longer than REQUEST_MAX_SECONDS (even if under MAX_SECONDS) is refused
        out, _ = run_search("q", {"entries": [entry(1, duration=server.REQUEST_MAX_SECONDS + 1)]})
        self.assertEqual(out, [])
        out, _ = run_search("q", {"entries": [entry(1, duration=server.MAX_SECONDS + 1)]})
        self.assertEqual(out, [])

    def test_duration_at_limit_kept_unknown_or_live_refused(self):
        out, _ = run_search("q", {"entries": [entry(1, duration=server.REQUEST_MAX_SECONDS)]})
        self.assertEqual(len(out), 1)
        # live streams have no duration and would hold a download slot forever
        out, _ = run_search("q", {"entries": [entry(1, duration=None)]})
        self.assertEqual(out, [])
        e = entry(1); e["live_status"] = "is_live"
        out, _ = run_search("q", {"entries": [e]})
        self.assertEqual(out, [])

    def test_first_rejected_falls_through_to_next_valid(self):
        entries = [entry(1, id="bad"), entry(2, duration=99999), entry(3), entry(4)]
        out, _ = run_search("q", {"entries": entries})
        self.assertEqual([i["id"] for i in out], [vid(3)])

    def test_none_entries_and_missing_entries(self):
        out, _ = run_search("q", {"entries": [None, entry(1)]})
        self.assertEqual([i["id"] for i in out], [vid(1)])
        out, _ = run_search("q", {})
        self.assertEqual(out, [])
        out, _ = run_search("q", {"entries": None})
        self.assertEqual(out, [])

    def test_non_search_path_unchanged_for_contrast(self):
        # sanity check that search_only is what changes behaviour: a plain URL is passed through verbatim
        fake = FakeYDL({"id": vid(1), "title": "T", "duration": 10})
        with mock.patch.object(server, "_ydl", fake.factory):
            out = server.resolve("https://youtube.com/watch?v=" + vid(1))
        self.assertEqual(fake.calls[0][0], "https://youtube.com/watch?v=" + vid(1))
        self.assertEqual(len(out), 1)


class HttpRouteTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.httpd = server.ThreadingHTTPServer(("127.0.0.1", 0), server.Handler)
        cls.httpd.daemon_threads = True
        cls.port = cls.httpd.server_address[1]
        cls.thread = threading.Thread(target=cls.httpd.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True)
        cls.thread.start()

    @classmethod
    def tearDownClass(cls):
        cls.httpd.shutdown()
        cls.httpd.server_close()
        cls.thread.join(timeout=5)

    def setUp(self):
        # /api/resolve answers 500 when yt-dlp is missing; make the route reachable regardless of the install
        p = mock.patch.object(server, "yt_dlp", object())
        p.start()
        self.addCleanup(p.stop)
        r = mock.patch.object(server, "resolve", return_value=[entry(1)])
        self.resolve = r.start()
        self.addCleanup(r.stop)

    def get(self, path, host=None, headers=None):
        h = {"Host": "127.0.0.1:%d" % self.port if host is None else host}
        h.update(headers or {})
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        try:
            conn.request("GET", path, headers=h)
            resp = conn.getresponse()
            raw = resp.read()
            return resp.status, resp.getheader("Content-Type"), raw
        finally:
            conn.close()

    def test_search_mode_ok(self):
        status, ctype, raw = self.get("/api/resolve?mode=search&q=" + quote("some song"))
        self.assertEqual(status, 200)
        self.assertEqual(ctype, "application/json")
        self.assertEqual(json.loads(raw), {"items": [entry(1)]})
        self.resolve.assert_called_once_with("some song", search_only=True)

    def test_default_mode_is_not_search_only(self):
        status, _, raw = self.get("/api/resolve?q=" + quote("https://youtube.com/playlist?list=PLx"))
        self.assertEqual(status, 200)
        self.assertEqual(json.loads(raw), {"items": [entry(1)]})
        self.resolve.assert_called_once_with("https://youtube.com/playlist?list=PLx", search_only=False)

    def test_only_exact_search_mode_enables_search_only(self):
        for mode in ("", "Search", "searchx", "other"):
            with self.subTest(mode=mode):
                self.resolve.reset_mock()
                self.get("/api/resolve?mode=%s&q=a" % mode)
                self.resolve.assert_called_once_with("a", search_only=False)

    def test_missing_q_passes_empty_string(self):
        status, _, raw = self.get("/api/resolve?mode=search")
        self.assertEqual(status, 200)
        self.resolve.assert_called_once_with("", search_only=True)

    def test_encoded_hostile_q_reaches_resolve_verbatim(self):
        q = "ytsearch5:foo\nbar"
        self.get("/api/resolve?mode=search&q=" + quote(q))
        self.resolve.assert_called_once_with(q, search_only=True)

    def test_localhost_host_and_same_origin_allowed(self):
        origin = "http://127.0.0.1:%d" % self.port
        status, _, _ = self.get("/api/resolve?mode=search&q=a", headers={"Origin": origin,
                                                                          "Sec-Fetch-Site": "same-origin"})
        self.assertEqual(status, 200)
        status, _, _ = self.get("/api/resolve?mode=search&q=a", host="localhost:%d" % self.port,
                                headers={"Origin": "http://localhost:%d" % self.port})
        self.assertEqual(status, 200)

    def test_foreign_origin_forbidden(self):
        status, ctype, raw = self.get("/api/resolve?mode=search&q=a", headers={"Origin": "https://evil.example"})
        self.assertEqual(status, 403)
        self.assertEqual(json.loads(raw), {"error": "forbidden"})
        self.resolve.assert_not_called()

    def test_tricky_origins_forbidden(self):
        for origin in ("null", "https://127.0.0.1.evil.example", "https://evil.example/127.0.0.1",
                       "https://localhost.evil.example"):
            with self.subTest(origin=origin):
                status, _, _ = self.get("/api/resolve?mode=search&q=a", headers={"Origin": origin})
                self.assertEqual(status, 403)
        self.resolve.assert_not_called()

    def test_cross_site_fetch_metadata_forbidden(self):
        for site in ("cross-site", "same-site"):
            with self.subTest(site=site):
                status, _, _ = self.get("/api/resolve?mode=search&q=a", headers={"Sec-Fetch-Site": site})
                self.assertEqual(status, 403)
        self.resolve.assert_not_called()

    def test_foreign_host_forbidden(self):
        for host in ("evil.example", "evil.example:%d" % self.port, "127.0.0.1.evil.example:80", ""):
            with self.subTest(host=host):
                status, _, raw = self.get("/api/resolve?mode=search&q=a", host=host)
                self.assertEqual(status, 403)
                self.assertEqual(json.loads(raw), {"error": "forbidden"})
        self.resolve.assert_not_called()

    def test_resolve_error_reported_as_502_json(self):
        self.resolve.side_effect = RuntimeError("boom")
        with mock.patch("traceback.print_exc"):
            status, ctype, raw = self.get("/api/resolve?mode=search&q=a")
        self.assertEqual(status, 502)
        self.assertEqual(json.loads(raw), {"error": "boom"})

    def test_no_ytdlp_gives_500_without_calling_resolve(self):
        with mock.patch.object(server, "yt_dlp", None):
            status, _, raw = self.get("/api/resolve?mode=search&q=a")
        self.assertEqual(status, 500)
        self.resolve.assert_not_called()


if __name__ == "__main__":
    unittest.main()
