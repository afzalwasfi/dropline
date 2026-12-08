"""DropLine desktop launcher (entry point for the PyInstaller-built DropLine.exe).

- Points server.py at the bundled web/ dir and a per-user cache dir
  (%LOCALAPPDATA%\\DropLine\\cache) via DROPLINE_WEB / DROPLINE_CACHE.
- yt-dlp self-update: YouTube breaks old yt-dlp releases often, so at startup a
  background thread asks PyPI for the latest yt-dlp and, if it is newer than the
  bundled copy, downloads the pure-Python wheel to %LOCALAPPDATA%\\DropLine\\ytdlp.
  On the next launch the newest downloaded wheel (if newer than the bundled one)
  is put at sys.path[0] and imported straight from the .whl (zipimport).
  Every failure here is silent and falls back to the bundled yt-dlp.
"""
import glob
import hashlib
import json
import os
import re
import sys
import threading
import urllib.request

APP_NAME = "DropLine"
FROZEN = getattr(sys, "frozen", False)
HERE = os.path.dirname(os.path.abspath(__file__))
BUNDLE = getattr(sys, "_MEIPASS", None) or os.path.dirname(HERE)  # repo root when not frozen
DATA = os.path.join(os.environ.get("LOCALAPPDATA") or os.path.expanduser("~"), APP_NAME)
YTDIR = os.path.join(DATA, "ytdlp")
PYPI_URL = "https://pypi.org/pypi/yt-dlp/json"
WHEEL_RE = re.compile(r"^yt_dlp-([0-9][0-9.]*)-py3-none-any\.whl$", re.I)


def _vtuple(v):
    try:
        return tuple(int(x) for x in str(v).strip().split("."))
    except (TypeError, ValueError):
        return ()


def bundled_version():
    """Version of the yt-dlp shipped inside the exe, without importing yt_dlp
    (importing it here would pin the bundled copy in sys.modules)."""
    try:
        with open(os.path.join(BUNDLE, "ytdlp_version.txt"), encoding="utf-8") as f:
            return f.read().strip()
    except OSError:
        pass
    try:
        from importlib.metadata import version
        return version("yt-dlp")
    except Exception:
        return "0"


def _downloaded_wheels():
    out = []
    for p in glob.glob(os.path.join(YTDIR, "yt_dlp-*-py3-none-any.whl")):
        m = WHEEL_RE.match(os.path.basename(p))
        if m and _vtuple(m.group(1)):
            out.append((_vtuple(m.group(1)), p))
    return sorted(out, reverse=True)


def _purge_ytdlp_modules():
    for name in list(sys.modules):
        if name == "yt_dlp" or name.startswith("yt_dlp."):
            del sys.modules[name]


def activate_updated_ytdlp():
    """Import yt_dlp from the newest downloaded wheel if it beats the bundled copy.
    Returns the version activated, or None (bundled copy is used)."""
    try:
        bundled = _vtuple(bundled_version())
        for ver, path in _downloaded_wheels():
            if ver <= bundled:
                _try_remove(path)  # stale: the exe already ships this or newer
                continue
            sys.path.insert(0, path)
            try:
                import yt_dlp  # noqa: F401  (zipimport from the .whl)
                from yt_dlp.version import __version__
                if _vtuple(__version__) != ver or not getattr(yt_dlp, "YoutubeDL", None):
                    raise ImportError("unexpected yt-dlp in " + path)
                return __version__
            except Exception:
                # broken/incompatible wheel: forget it and fall back
                try:
                    sys.path.remove(path)
                except ValueError:
                    pass
                _purge_ytdlp_modules()
                _try_remove(path)
    except Exception:
        _purge_ytdlp_modules()
    return None


def _try_remove(path):
    try:
        os.remove(path)
    except OSError:
        pass


def check_for_update(bundled=None, timeout=8):
    """Download a newer yt-dlp wheel from PyPI for the next launch. Never raises."""
    try:
        bundled = _vtuple(bundled or bundled_version())
        have = _downloaded_wheels()
        best_local = max([bundled] + [v for v, _ in have])
        req = urllib.request.Request(PYPI_URL, headers={"User-Agent": "DropLine-updater"})
        with urllib.request.urlopen(req, timeout=timeout) as r:
            meta = json.load(r)
        latest = meta["info"]["version"]
        if _vtuple(latest) <= best_local:
            return None
        files = meta.get("urls") or meta.get("releases", {}).get(latest) or []
        wheel = next(f for f in files
                     if f.get("packagetype") == "bdist_wheel"
                     and WHEEL_RE.match(f.get("filename", "")) and not f.get("yanked"))
        os.makedirs(YTDIR, exist_ok=True)
        dest = os.path.join(YTDIR, wheel["filename"])
        tmp = dest + ".tmp"
        h = hashlib.sha256()
        req = urllib.request.Request(wheel["url"], headers={"User-Agent": "DropLine-updater"})
        with urllib.request.urlopen(req, timeout=60) as r, open(tmp, "wb") as f:
            while True:
                chunk = r.read(1 << 16)
                if not chunk:
                    break
                h.update(chunk)
                f.write(chunk)
        want = (wheel.get("digests") or {}).get("sha256")
        if want and h.hexdigest() != want:
            _try_remove(tmp)
            return None
        os.replace(tmp, dest)
        # keep only the newest downloaded wheel (+ the one possibly in use right now)
        for v, p in _downloaded_wheels()[2:]:
            _try_remove(p)
        print(f"  yt-dlp {latest} downloaded; it will be used the next time DropLine starts.\n")
        return dest
    except Exception:
        return None


def _set_title(title):
    try:
        import ctypes
        ctypes.windll.kernel32.SetConsoleTitleW(title)
    except Exception:
        pass


def main():
    _set_title("DropLine auto-DJ (close this window to stop)")
    os.environ.setdefault("DROPLINE_WEB", os.path.join(BUNDLE, "web"))
    os.environ.setdefault("DROPLINE_CACHE", os.path.join(DATA, "cache"))
    try:
        os.makedirs(os.environ["DROPLINE_CACHE"], exist_ok=True)
    except OSError:
        pass

    active = activate_updated_ytdlp()
    if active:
        print(f"  using updated yt-dlp {active}")
    if os.environ.get("DROPLINE_NO_UPDATE") != "1":
        threading.Thread(target=check_for_update, name="ytdlp-update", daemon=True).start()

    import server  # imported only now so it picks up the env vars and chosen yt_dlp
    server.main()


if __name__ == "__main__":
    main()
