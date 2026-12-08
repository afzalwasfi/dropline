"""Android entry point for the DropLine server (called from DropLineService via Chaquopy).

server.py reads DROPLINE_WEB / DROPLINE_CACHE at import time, so they are set
here before the first `import server`.
"""
import os
import threading

_HERE = os.path.dirname(os.path.abspath(__file__))
_guard = threading.Lock()


def _web_dir():
    # Chaquopy extracts data files next to the modules; web/ is copied in by the
    # Gradle task syncDropLineWeb alongside server.py.
    cand = os.path.join(_HERE, "web")
    if os.path.isfile(os.path.join(cand, "index.html")):
        return cand
    import importlib.util
    spec = importlib.util.find_spec("server")
    if spec and spec.origin:
        alt = os.path.join(os.path.dirname(spec.origin), "web")
        if os.path.isfile(os.path.join(alt, "index.html")):
            return alt
    return cand


def start(cache_dir, port=8765):
    """Start the HTTP server on 127.0.0.1 in a daemon thread; return the bound port."""
    with _guard:
        web = os.path.abspath(_web_dir())
        cache = os.path.abspath(os.path.join(str(cache_dir), "audio"))
        os.environ["DROPLINE_WEB"] = web
        os.environ["DROPLINE_CACHE"] = cache
        import server  # noqa: E402  (must come after the env vars)
        # In case server was imported earlier, force the Android paths anyway.
        server.WEB, server.CACHE = web, cache
        os.makedirs(cache, exist_ok=True)
        return server.start_background(int(port))
