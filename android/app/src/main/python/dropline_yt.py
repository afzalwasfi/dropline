"""DropLine YouTube bridge (Chaquopy): resolve links / playlists / searches and download audio.

Called from Kotlin (com.dropline.autodj.youtube.YouTube) on a background thread. Pure Python:
no ffmpeg, no JS runtime, no subprocess. Same semantics as server.py resolve()/download().

Public API
    resolve(query) -> [ {id, title, duration, channel}, ... ]          raises YtError
    download(vid, dest_dir, progress_callback=None) -> absolute path    raises YtError
    resolve_json(query) -> str      {"ok":true,"items":[...]} | {"ok":false,"error":..,"kind":..}
    download_json(vid, dest_dir, progress_callback=None) -> str
                                    {"ok":true,"path":..,"ext":..,"acodec":..} | error shape
    cancel(vid)                     abort a running download of vid (it fails with kind "cancelled")
    version() -> str

progress_callback: a Java object with onProgress(float 0..1) or any Python callable(float).
"""
import json
import os
import re
import threading
from urllib.parse import parse_qs, urlparse

import yt_dlp

ID_RE = re.compile(r"^[A-Za-z0-9_-]{11}$")
MAX_SECONDS = 20 * 60  # skip DJ mixes / hour-long videos
AUDIO_EXTS = (".m4a", ".webm", ".opus", ".mp4", ".ogg", ".mp3", ".aac")
PARTIAL_SUFFIXES = (".part", ".ytdl", ".temp", ".tmp")

# m4a/AAC first (MediaCodec everywhere), then webm/opus, then any audio-only, then a progressive
# file (audio track extracted by MediaExtractor) - always a single plain https file, never a merge.
FORMAT = (
    "bestaudio[ext=m4a][protocol^=http]"
    "/bestaudio[ext=webm][protocol^=http]"
    "/bestaudio[protocol^=http]"
    "/best[acodec!=none][protocol^=http]"
    "/bestaudio"
    "/best[acodec!=none]"
)

# player_client fallbacks, tried in order when YouTube refuses ("not a bot", 403, no formats).
# Tested (yt-dlp 2026.12.06) without any JS runtime, as on Android: the default set yields the
# audio-only https formats (140 m4a AAC / 251 opus ...); "android" alone still yields progressive
# 18 (mp4 360p + AAC, audio extracted by MediaExtractor) when the default set is bot-blocked;
# android_vr / tv_simply sometimes pass a bot check the others fail. web/mweb/ios/web_embedded
# need a JS runtime (signature/n challenge) and yield nothing here, so they are not tried.
CLIENT_SETS = (None, ["android"], ["android_vr"], ["tv_simply"])

_locks = {}
_locks_guard = threading.Lock()
_cancelled = set()


class YtError(Exception):
    def __init__(self, message, kind="other"):
        super().__init__(message)
        self.message = message
        self.kind = kind


class _Cancelled(Exception):
    pass


class _QuietLogger:
    def debug(self, msg):
        pass

    def info(self, msg):
        pass

    def warning(self, msg):
        pass

    def error(self, msg):
        pass


def version():
    return getattr(getattr(yt_dlp, "version", None), "__version__", "unknown")


def _opts(extra=None, clients=None):
    opts = {
        "quiet": True,
        "no_warnings": True,
        "noprogress": True,
        "logger": _QuietLogger(),
        "socket_timeout": 20,
        "retries": 3,
        "fragment_retries": 3,
        "extractor_retries": 2,
        "file_access_retries": 2,
        "fixup": "never",          # no ffmpeg: never post-process
        "postprocessors": [],
        "cachedir": False,         # no writes outside dest_dir
        "noplaylist": True,
    }
    if clients:
        opts["extractor_args"] = {"youtube": {"player_client": list(clients)}}
    if extra:
        opts.update(extra)
    return opts


# ---------------------------------------------------------------- error mapping
_ANSI = re.compile(r"\x1b\[[0-9;]*[A-Za-z]")
_BOT = ("not a bot", "sign in to confirm", "confirm you", "http error 403", "403: forbidden",
        "po token", "page needs to be reloaded", "requested format is not available",
        "only images are available", "no video formats found", "http error 429", "too many requests")
_AGE = ("age-restricted", "age restricted", "confirm your age", "inappropriate for some users")
_UNAVAILABLE = ("video unavailable", "is unavailable", "not available in your country", "private video", "this video is private", "has been removed",
                "is not available", "no longer available", "account associated", "terminated",
                "deleted video", "does not exist", "copyright", "members-only", "join this channel",
                "premieres in", "live event will begin", "unable to recognize", "incomplete youtube id",
                "not a valid url", "unsupported url", "bad video id")
_NETWORK = ("getaddrinfo", "name or service not known", "nodename nor servname", "temporary failure in name",
            "network is unreachable", "connection refused", "connection reset", "timed out", "timeout",
            "failed to resolve", "no address associated", "unable to download webpage",
            "remote end closed", "ssl", "connection aborted", "errno 7", "errno 101", "errno 111")

FRIENDLY = {
    "bot": "YouTube is asking to confirm you're not a bot for this video — try again in a few minutes or pick another upload",
    "network": "No internet connection (or YouTube is unreachable)",
    "unavailable": "This video is unavailable",
    "age": "This video is age-restricted and can't be played",
    "cancelled": "Download cancelled",
}


def _clean(msg):
    msg = _ANSI.sub("", str(msg or ""))
    msg = re.sub(r"^\s*ERROR:\s*", "", msg)
    msg = re.sub(r"^\[[^\]]+\]\s*([A-Za-z0-9_-]+:\s*)?", "", msg)
    msg = msg.split("; please report this issue")[0]
    msg = re.sub(r"\s+", " ", msg).strip()
    return (msg[:197] + "...") if len(msg) > 200 else (msg or "Unknown error")


def classify(msg):
    m = _ANSI.sub("", str(msg or "")).lower()
    if any(s in m for s in _AGE):
        return "age"
    if any(s in m for s in _BOT):
        return "bot"
    if any(s in m for s in _UNAVAILABLE):
        return "unavailable"
    if any(s in m for s in _NETWORK):
        return "network"
    return "other"


def _to_error(exc):
    if isinstance(exc, YtError):
        return exc
    if isinstance(exc, _Cancelled):
        return YtError(FRIENDLY["cancelled"], "cancelled")
    kind = classify(exc)
    return YtError(FRIENDLY.get(kind) or _clean(exc), kind)


def _with_clients(fn, client_sets=CLIENT_SETS):
    """Run fn(clients) with each player_client set until one works; re-raise the most telling error."""
    first_err = None
    for clients in client_sets:
        try:
            return fn(clients)
        except _Cancelled:
            raise
        except Exception as e:  # noqa: BLE001 - yt-dlp raises many types
            err = _to_error(e)
            if first_err is None or (first_err.kind in ("other", "bot") and err.kind in ("age", "unavailable")):
                first_err = err
            # only a refusal by YouTube is worth retrying with another client
            if err.kind not in ("bot", "age", "other"):
                break
    raise first_err


# ---------------------------------------------------------------- resolve
def _entry(e):
    if not e:
        return None
    vid = e.get("id")
    if not vid or not ID_RE.match(str(vid)):
        return None
    title = e.get("title") or vid
    if title in ("[Private video]", "[Deleted video]"):
        return None
    dur = e.get("duration")
    if dur and dur > MAX_SECONDS:
        return None
    if dur is not None:
        try:
            dur = float(dur)
        except (TypeError, ValueError):
            dur = None
    return {
        "id": str(vid),
        "title": str(title),
        "duration": dur,
        "channel": e.get("channel") or e.get("uploader") or "",
    }


def _extract(url, clients):
    with yt_dlp.YoutubeDL(_opts({"extract_flat": "in_playlist", "skip_download": True, "noplaylist": False},
                                clients)) as ydl:
        return ydl.extract_info(url, download=False)


def _oembed(vid):
    """Title/channel without the player API (used when YouTube blocks the player with a bot check)."""
    import urllib.request
    ctx = None
    try:
        import ssl
        import certifi
        ctx = ssl.create_default_context(cafile=certifi.where())
    except Exception:  # noqa: BLE001
        pass
    url = "https://www.youtube.com/oembed?format=json&url=https%3A%2F%2Fwww.youtube.com%2Fwatch%3Fv%3D" + vid
    req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
    with urllib.request.urlopen(req, timeout=15, context=ctx) as r:
        j = json.loads(r.read().decode("utf-8"))
    return {"id": vid, "title": j.get("title") or vid, "duration": None, "channel": j.get("author_name") or ""}


def _single_video_id(url):
    """Video id if url points at exactly one video (watch?v= without list, youtu.be/, shorts/)."""
    try:
        u = urlparse(url)
        qs = parse_qs(u.query)
    except ValueError:
        return None
    if qs.get("list"):
        return None
    host = (u.hostname or "").lower()
    cand = None
    if qs.get("v"):
        cand = qs["v"][0]
    elif host.endswith("youtu.be"):
        cand = u.path.strip("/").split("/")[0]
    else:
        m = re.match(r"^/(shorts|live|embed|v)/([A-Za-z0-9_-]{11})", u.path)
        if m:
            cand = m.group(2)
    return cand if cand and ID_RE.match(cand) else None


def _resolve_video(url):
    """One video with the player_client fallbacks; oEmbed metadata if YouTube only blocks the player."""
    try:
        return _with_clients(lambda c: _extract(url, c))
    except YtError as e:
        vid = _single_video_id(url)
        if e.kind == "bot" and vid:
            try:
                return _oembed(vid)
            except Exception:  # noqa: BLE001
                pass
        raise


def resolve(query):
    query = (query or "").strip()
    if not query:
        return []
    is_url = query.startswith("http://") or query.startswith("https://") or "youtu" in query
    if not is_url:
        query = "ytsearch1:" + query  # plain text -> search YouTube, take best hit
    elif not query.startswith("http"):
        query = "https://" + query
    # watch?v=X&list=Y -> the pasted video first, then the rest of the playlist
    first = []
    if is_url:
        try:
            qs = parse_qs(urlparse(query).query)
        except ValueError:
            qs = {}
        if qs.get("v") and qs.get("list"):
            vurl = "https://www.youtube.com/watch?v=" + qs["v"][0]
            try:
                one = _entry(_resolve_video(vurl))
                if one:
                    first = [one]
            except YtError:
                pass
            query = "https://www.youtube.com/playlist?list=" + qs["list"][0]
    try:
        if is_url and _single_video_id(query):
            info = _resolve_video(query)
        else:  # searches / playlists / channels: flat listings don't touch the player API
            info = _with_clients(lambda c: _extract(query, c), CLIENT_SETS[:1])
    except YtError:
        if first:  # e.g. auto-generated "Mix" lists that can't be listed: keep the video
            return first
        raise
    items = list(first)
    if info and (info.get("_type") == "playlist" or "entries" in info):
        for e in info.get("entries") or []:
            it = _entry(e)
            if it:
                items.append(it)
    else:
        it = _entry(info or {})
        if it:
            items.append(it)
    seen, out = set(), []
    for it in items:
        if it["id"] not in seen:
            seen.add(it["id"])
            out.append(it)
    return out


# ---------------------------------------------------------------- download
def _lock_for(key):
    with _locks_guard:
        if key not in _locks:
            _locks[key] = threading.Lock()
        return _locks[key]


def cached_file(vid, dest_dir):
    try:
        names = os.listdir(dest_dir)
    except OSError:
        return None
    for ext in AUDIO_EXTS:
        name = vid + ext
        if name in names:
            p = os.path.join(dest_dir, name)
            if os.path.isfile(p) and os.path.getsize(p) > 0:
                return os.path.abspath(p)
    return None


def _cleanup_partials(vid, dest_dir):
    try:
        for name in os.listdir(dest_dir):
            if name.startswith(vid + ".") and (name.endswith(PARTIAL_SUFFIXES) or ".part-Frag" in name):
                try:
                    os.remove(os.path.join(dest_dir, name))
                except OSError:
                    pass
    except OSError:
        pass


def _make_reporter(cb, vid):
    if cb is None:
        report = None
    elif hasattr(cb, "onProgress"):
        report = cb.onProgress
    elif callable(cb):
        report = cb
    else:
        report = None
    state = {"last": -1.0}

    def hook(d):
        if vid in _cancelled:
            raise _Cancelled()
        if report is None:
            return
        try:
            if d.get("status") == "finished":
                frac = 1.0
            elif d.get("status") == "downloading":
                total = d.get("total_bytes") or d.get("total_bytes_estimate")
                done = d.get("downloaded_bytes") or 0
                if not total:
                    return
                frac = max(0.0, min(1.0, float(done) / float(total)))
            else:
                return
            if frac >= 1.0 or frac - state["last"] >= 0.01:
                state["last"] = frac
                report(float(frac))
        except _Cancelled:
            raise
        except Exception:  # noqa: BLE001 - a broken callback must never break the download
            pass

    return hook


def _download_once(vid, dest_dir, hook, clients, meta):
    opts = _opts({
        "format": FORMAT,
        "outtmpl": os.path.join(dest_dir, "%(id)s.%(ext)s"),
        "overwrites": False,
        "continuedl": True,
        "progress_hooks": [hook],
    }, clients)
    with yt_dlp.YoutubeDL(opts) as ydl:
        info = ydl.extract_info("https://www.youtube.com/watch?v=" + vid, download=True)
    if info:
        meta["ext"] = info.get("ext")
        meta["acodec"] = info.get("acodec")
        meta["format_id"] = info.get("format_id")
    p = cached_file(vid, dest_dir)
    if not p:
        raise YtError("Download produced no audio file", "other")
    return p


def download(vid, dest_dir, progress_callback=None, _meta=None):
    vid = (vid or "").strip()
    if not ID_RE.match(vid):
        raise YtError("Not a valid YouTube video id", "unavailable")
    os.makedirs(dest_dir, exist_ok=True)
    meta = _meta if _meta is not None else {}
    p = cached_file(vid, dest_dir)
    if p:
        return p
    with _lock_for(vid):
        p = cached_file(vid, dest_dir)
        if p:
            return p
        _cancelled.discard(vid)
        hook = _make_reporter(progress_callback, vid)

        def attempt(clients):
            try:
                return _download_once(vid, dest_dir, hook, clients, meta)
            except Exception:
                _cleanup_partials(vid, dest_dir)
                if vid in _cancelled:
                    raise _Cancelled()
                raise

        try:
            return _with_clients(attempt)
        except _Cancelled:
            raise YtError(FRIENDLY["cancelled"], "cancelled")
        finally:
            _cancelled.discard(vid)


def cancel(vid):
    _cancelled.add(str(vid))


# ---------------------------------------------------------------- JSON wrappers for Kotlin
def _err_json(e):
    err = _to_error(e)
    return json.dumps({"ok": False, "error": err.message, "kind": err.kind})


def resolve_json(query):
    try:
        return json.dumps({"ok": True, "items": resolve(query)})
    except BaseException as e:  # noqa: BLE001 - never raise into Java
        return _err_json(e)


def download_json(vid, dest_dir, progress_callback=None):
    try:
        meta = {}
        path = download(vid, dest_dir, progress_callback, _meta=meta)
        ext = meta.get("ext") or os.path.splitext(path)[1].lstrip(".")
        return json.dumps({"ok": True, "path": path, "ext": ext, "acodec": meta.get("acodec")})
    except BaseException as e:  # noqa: BLE001
        return _err_json(e)
