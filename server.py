"""DropLine - local auto-DJ server.

Serves the web app, resolves YouTube links / playlists / searches with yt-dlp,
and downloads + caches audio so the browser engine can analyse and mix it.
Run:  python server.py   (then open http://127.0.0.1:8765)
"""
import json
import mimetypes
import os
import re
import socket
import sys
import threading
import time
import traceback
import webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

try:
    import yt_dlp
except ImportError:  # pragma: no cover
    yt_dlp = None

ROOT = os.path.dirname(os.path.abspath(__file__))
# DROPLINE_WEB / DROPLINE_CACHE override the paths (used by the Android app).
WEB = os.path.abspath(os.environ.get("DROPLINE_WEB") or os.path.join(ROOT, "web"))
WEB_REAL = os.path.normcase(os.path.realpath(WEB))
CACHE = os.path.abspath(os.environ.get("DROPLINE_CACHE") or os.path.join(ROOT, "cache"))
os.makedirs(CACHE, exist_ok=True)

ID_RE = re.compile(r"[A-Za-z0-9_-]{11}")  # always use .fullmatch ($ would let a trailing newline through)
AUDIO_EXTS = (".webm", ".m4a", ".opus", ".mp3", ".ogg", ".mp4")
MAX_SECONDS = 20 * 60  # skip DJ mixes / hour-long videos
REQUEST_MAX_SECONDS = 12 * 60  # a stranger's request: a song, not a mix, and never a live stream (no duration)

_locks = {}
_locks_guard = threading.Lock()
_dl_sema = threading.Semaphore(3)


def _lock_for(key):
    with _locks_guard:
        if key not in _locks:
            _locks[key] = threading.Lock()
        return _locks[key]


def _ydl(extra=None):
    opts = {
        "quiet": True,
        "no_warnings": True,
        "noprogress": True,
        "socket_timeout": 20,
        "retries": 3,
        "logger": _QuietLogger(),
    }
    if extra:
        opts.update(extra)
    return yt_dlp.YoutubeDL(opts)


class _QuietLogger:
    def debug(self, msg):
        pass

    def info(self, msg):
        pass

    def warning(self, msg):
        pass

    def error(self, msg):
        print("[yt-dlp]", msg, file=sys.stderr)


def _entry(e):
    vid = e.get("id")
    if not vid or not ID_RE.fullmatch(str(vid)):
        return None
    title = e.get("title") or vid
    if title in ("[Private video]", "[Deleted video]"):
        return None
    dur = e.get("duration")
    if dur and dur > MAX_SECONDS:
        return None
    return {
        "id": vid,
        "title": title,
        "duration": dur,
        "channel": e.get("channel") or e.get("uploader") or "",
    }


def resolve(query, search_only=False):
    """search_only: treat the text as a song NAME no matter what it looks like (used for Listen Together
    requests from other people: never follow a link or playlist someone else typed)."""
    query = query.strip()
    if not query:
        return []
    if search_only:
        query = re.sub(r"[\x00-\x1f\x7f-\x9f\u2028\u2029]", " ", query)[:120].strip()
        if not query:
            return []
        with _ydl({"extract_flat": "in_playlist", "skip_download": True, "noplaylist": True}) as ydl:
            info = ydl.extract_info("ytsearch1:" + query, download=False)
        out = []
        for e in ((info or {}).get("entries") or []):
            it = _entry(e) if e else None
            # live streams have no duration and would hold a download slot forever
            if it and it["duration"] and it["duration"] <= REQUEST_MAX_SECONDS and e.get("live_status") not in ("is_live", "is_upcoming"):
                out.append(it)
        return out[:1]
    is_url = query.startswith("http://") or query.startswith("https://") or "youtu" in query
    if not is_url:
        query = "ytsearch1:" + query  # plain text -> search YouTube, take best hit
    elif not query.startswith("http"):
        query = "https://" + query
    # watch?v=X&list=Y -> the pasted video first, then the rest of the playlist
    first = []
    try:
        from urllib.parse import urlparse, parse_qs
        qs = parse_qs(urlparse(query).query)
        if qs.get("v") and qs.get("list"):
            with _ydl({"extract_flat": "in_playlist", "skip_download": True, "noplaylist": True}) as ydl:
                one = _entry(ydl.extract_info("https://www.youtube.com/watch?v=" + qs["v"][0], download=False))
            if one:
                first = [one]
            query = "https://www.youtube.com/playlist?list=" + qs["list"][0]
    except Exception:
        pass
    try:
        with _ydl({"extract_flat": "in_playlist", "skip_download": True}) as ydl:
            info = ydl.extract_info(query, download=False)
    except Exception:
        if first:  # e.g. auto-generated "Mix" lists that can't be listed: keep the video
            return first
        raise
    items = list(first)
    if info.get("_type") == "playlist" or "entries" in info:
        for e in info.get("entries") or []:
            if e:
                it = _entry(e)
                if it:
                    items.append(it)
    else:
        it = _entry(info)
        if it:
            items.append(it)
    seen, out = set(), []
    for it in items:
        if it["id"] not in seen:
            seen.add(it["id"]); out.append(it)
    return out


def cached_file(vid):
    for ext in AUDIO_EXTS:
        p = os.path.join(CACHE, vid + ext)
        if os.path.exists(p) and os.path.getsize(p) > 0:
            return p
    return None


def download(vid):
    p = cached_file(vid)
    if p:
        return p
    with _lock_for(vid):
        p = cached_file(vid)
        if p:
            return p
        with _dl_sema:
            opts = {
                # Opus/WebM first: decodes natively in Chrome/Edge/Firefox; no ffmpeg needed.
                "format": "bestaudio[ext=webm]/bestaudio[ext=m4a]/bestaudio",
                "outtmpl": os.path.join(CACHE, "%(id)s.%(ext)s"),
                "noplaylist": True,
                "overwrites": False,
                # never a live stream (it would hold a download slot for ever) and never a mix-length video
                "match_filter": yt_dlp.utils.match_filter_func("!is_live & duration <=? %d" % MAX_SECONDS),
            }
            with _ydl(opts) as ydl:
                ydl.download(["https://www.youtube.com/watch?v=" + vid])
        p = cached_file(vid)
        if not p:
            raise RuntimeError("download produced no audio file")
        return p


LOCAL_HOSTS = ("127.0.0.1", "localhost")


_resolve_sema = threading.BoundedSemaphore(4)  # searches at once: every one is a YouTube round trip


class Server(ThreadingHTTPServer):
    daemon_threads = True
    request_queue_size = 128                      # the default backlog of 5 refused bursts of searches
    allow_reuse_address = (os.name != "nt")       # on Windows SO_REUSEADDR would let another process share the port


class Handler(BaseHTTPRequestHandler):
    server_version = "DropLine/1.0"

    def log_message(self, fmt, *args):  # keep console clean
        pass

    def _allowed(self, api):
        """Only DropLine's own page on this PC may use the server. The socket is bound to 127.0.0.1 (no other
        device can connect); the Host check stops DNS-rebinding pages, and for /api/ the Origin / Sec-Fetch-Site
        checks stop other websites open in the browser from making DropLine search or download anything."""
        host = (self.headers.get("Host") or "").rsplit(":", 1)[0].lower()
        if host not in LOCAL_HOSTS:
            return False
        if api:
            origin = self.headers.get("Origin")
            if origin and (urlparse(origin).hostname or "").lower() not in LOCAL_HOSTS:
                return False
            if (self.headers.get("Sec-Fetch-Site") or "same-origin") not in ("same-origin", "none"):
                return False
        return True

    def _json(self, obj, code=200):
        body = json.dumps(obj).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def _file(self, path, ctype=None):
        size = os.path.getsize(path)
        ctype = ctype or mimetypes.guess_type(path)[0] or "application/octet-stream"
        self.send_response(200)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(size))
        if os.path.normcase(os.path.realpath(path)).startswith(WEB_REAL + os.sep):
            self.send_header("Cache-Control", "no-cache")
        self.end_headers()
        with open(path, "rb") as f:
            while True:
                chunk = f.read(1 << 16)
                if not chunk:
                    break
                self.wfile.write(chunk)

    def do_POST(self):
        u = urlparse(self.path)
        if not self._allowed(True):
            return self._json({"error": "forbidden"}, 403)
        if u.path == "/api/testlog" and os.environ.get("DROPLINE_DEV"):  # dev only: test harness results
            n = int(self.headers.get("Content-Length") or 0)
            data = self.rfile.read(n)
            with open(os.path.join(ROOT, "testlog.json"), "wb") as f:
                f.write(data)
            return self._json({"ok": True})
        if u.path == "/api/fixture" and os.environ.get("DROPLINE_DEV"):
            # dev only: reference fixtures for the native (Kotlin) port's unit tests
            name = re.sub(r"[^A-Za-z0-9_.-]", "_", (parse_qs(u.query).get("name") or ["x"])[0])
            d = os.path.join(ROOT, "android", "core", "fixtures")
            os.makedirs(d, exist_ok=True)
            n = int(self.headers.get("Content-Length") or 0)
            with open(os.path.join(d, name), "wb") as f:
                remaining = n
                while remaining > 0:
                    chunk = self.rfile.read(min(remaining, 1 << 20))
                    if not chunk:
                        break
                    f.write(chunk)
                    remaining -= len(chunk)
            return self._json({"ok": True})
        self._json({"error": "not found"}, 404)

    def do_GET(self):
        u = urlparse(self.path)
        q = parse_qs(u.query)
        if not self._allowed(u.path.startswith("/api/")):
            return self._json({"error": "forbidden"}, 403)
        try:
            if u.path == "/api/health":
                return self._json({"ok": True, "ytdlp": bool(yt_dlp),
                                   "version": getattr(getattr(yt_dlp, "version", None), "__version__", None)})
            if u.path == "/api/resolve":
                if not yt_dlp:
                    return self._json({"error": "yt-dlp is not installed (pip install yt-dlp)"}, 500)
                if not _resolve_sema.acquire(timeout=30):
                    return self._json({"error": "busy, try again"}, 429)
                try:
                    items = resolve((q.get("q") or [""])[0], search_only=(q.get("mode") or [""])[0] == "search")
                finally:
                    _resolve_sema.release()
                return self._json({"items": items})
            if u.path == "/api/audio":
                vid = (q.get("id") or [""])[0]
                if not ID_RE.fullmatch(vid):
                    return self._json({"error": "bad id"}, 400)
                if not yt_dlp and not cached_file(vid):
                    return self._json({"error": "yt-dlp is not installed"}, 500)
                p = download(vid)
                ext = os.path.splitext(p)[1].lower()
                ctype = {".webm": "audio/webm", ".m4a": "audio/mp4", ".mp4": "audio/mp4",
                         ".opus": "audio/ogg", ".ogg": "audio/ogg", ".mp3": "audio/mpeg"}.get(ext)
                return self._file(p, ctype)
            # static files
            rel = u.path.lstrip("/") or "index.html"
            if any(c in rel for c in ':\\\x00'):  # alternate data streams, backslash traversal, drive letters, UNC
                return self._json({"error": "not found"}, 404)
            path = os.path.realpath(os.path.join(WEB, rel))
            if not os.path.normcase(path).startswith(WEB_REAL + os.sep) or not os.path.isfile(path):
                return self._json({"error": "not found"}, 404)
            ctype = None
            if path.endswith(".js"):
                ctype = "text/javascript; charset=utf-8"
            elif path.endswith(".css"):
                ctype = "text/css; charset=utf-8"
            elif path.endswith(".html"):
                ctype = "text/html; charset=utf-8"
            return self._file(path, ctype)
        except (ConnectionAbortedError, ConnectionResetError, BrokenPipeError):
            pass
        except Exception as ex:  # report errors to the UI
            msg = str(ex)
            msg = re.sub(r"\x1b\[[0-9;]*m", "", msg)
            traceback.print_exc()
            try:
                self._json({"error": msg[:400]}, 502)
            except Exception:
                pass


def prune_cache(limit_bytes=3 * 1024 ** 3):
    """Keep the YouTube audio cache under ~3 GB (oldest files go first)."""
    try:
        files = [os.path.join(CACHE, f) for f in os.listdir(CACHE)]
        files = [(os.path.getmtime(f), os.path.getsize(f), f) for f in files if os.path.isfile(f)]
        total = sum(sz for _, sz, _ in files)
        for _, sz, f in sorted(files):
            if total <= limit_bytes:
                break
            try:
                os.remove(f)
                total -= sz
            except OSError:
                pass
    except OSError:
        pass


def free_port(start):
    for port in range(start, start + 30):
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
            try:
                s.bind(("127.0.0.1", port))
                return port
            except OSError:
                continue
    raise RuntimeError("no free port")


def main():
    prune_cache()
    port = free_port(int(os.environ.get("DROPLINE_PORT", "8765")))
    httpd = Server(("127.0.0.1", port), Handler)
    httpd.daemon_threads = True
    url = f"http://127.0.0.1:{port}/"
    print(f"\n  DropLine auto-DJ running at {url}\n  (close this window to stop)\n")
    if "--no-browser" not in sys.argv:
        threading.Timer(0.8, lambda: webbrowser.open(url)).start()
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        pass


_bg_port = None
_bg_guard = threading.Lock()


def start_background(port=8765):
    """Serve in a daemon thread (no browser) and return the bound port. Idempotent."""
    global _bg_port
    with _bg_guard:
        if _bg_port:
            return _bg_port
        prune_cache()
        p = free_port(int(port))
        httpd = Server(("127.0.0.1", p), Handler)
        httpd.daemon_threads = True
        threading.Thread(target=httpd.serve_forever, name="dropline-http", daemon=True).start()
        _bg_port = p
        return p


if __name__ == "__main__":
    main()
