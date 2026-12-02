#!/usr/bin/env python3
"""صاروخ SSS (SSS ROCKET) — خادم تنزيل الفيديو والصوت من مواقع كثيرة (يعتمد على yt-dlp + ffmpeg)."""
import argparse
import json
import mimetypes
import os
import re
import secrets
import shutil
import subprocess
import sys
import threading
import time
import uuid
from pathlib import Path
from urllib.parse import urlparse

from flask import Flask, abort, jsonify, make_response, request, send_from_directory
from werkzeug.security import safe_join

try:  # المحرك. يُستورد بحذر ليظهر خطأ واضح إن لم يكن مثبتًا.
    import yt_dlp
except ImportError:  # pragma: no cover
    yt_dlp = None

ROOT = Path(__file__).resolve().parent
STATIC = ROOT / "static"
DATA = Path(os.environ.get("GRABIT_DATA", Path.home() / ".grabit"))
DATA.mkdir(parents=True, exist_ok=True)
SETTINGS_FILE = DATA / "settings.json"
JOBS_FILE = DATA / "jobs.json"

MEDIA_EXT = {
    "video": {".mp4", ".mkv", ".webm", ".mov", ".m4v", ".avi", ".flv", ".3gp"},
    "audio": {".mp3", ".m4a", ".aac", ".opus", ".ogg", ".wav", ".flac", ".weba"},
}
DEFAULTS = {
    "download_dir": str(Path.home() / "Downloads" / "Grabit"),
    "default_kind": "video",      # video | audio
    "video_height": 720,
    "audio_format": "mp3:192",    # m4a | mp3:128 | mp3:192 | mp3:320
    "max_parallel": 2,
    "theme": "neon",              # neon | amoled | classic
}

app = Flask(__name__, static_folder=None)
app.config["JSON_AS_ASCII"] = False
STATE = {"token": None}
LOCK = threading.RLock()
JOBS: dict[str, dict] = {}
INFO_CACHE: dict[str, tuple[float, dict]] = {}
SETTINGS: dict = {}


# ───────────────────────── الإعدادات والمهام (حفظ على القرص) ─────────────────────────
APP_VERSION = "0.3.0"


def load_state():
    global SETTINGS
    SETTINGS = dict(DEFAULTS)
    try:
        SETTINGS.update(json.loads(SETTINGS_FILE.read_text("utf-8")))
    except Exception:
        pass
    try:
        for j in json.loads(JOBS_FILE.read_text("utf-8")):
            if j.get("status") in ("queued", "downloading", "processing"):
                j["status"], j["error"] = "error", "تم إيقاف الخادم قبل اكتمال التنزيل"
            JOBS[j["id"]] = j
    except Exception:
        pass


def save_settings():
    SETTINGS_FILE.write_text(json.dumps(SETTINGS, ensure_ascii=False, indent=2), "utf-8")


def save_jobs():
    with LOCK:
        public = [{k: v for k, v in j.items() if not k.startswith("_")} for j in JOBS.values()]
    JOBS_FILE.write_text(json.dumps(public[-200:], ensure_ascii=False), "utf-8")


def download_dir() -> Path:
    p = Path(SETTINGS["download_dir"]).expanduser()
    p.mkdir(parents=True, exist_ok=True)
    return p


# ───────────────────────── مساعدات ─────────────────────────
def has_ffmpeg() -> bool:
    return shutil.which("ffmpeg") is not None


def need_engine():
    if yt_dlp is None:
        abort(make_response(jsonify(error="yt-dlp غير مثبت. نفّذ: pip install -U yt-dlp"), 500))


def clean_url(raw: str) -> str:
    raw = (raw or "").strip()
    u = urlparse(raw)
    if u.scheme not in ("http", "https") or not u.netloc:
        abort(make_response(jsonify(error="الرابط غير صالح (يجب أن يبدأ بـ http أو https)"), 400))
    return raw


def friendly_error(e: Exception) -> str:
    msg = re.sub(r"\x1b\[[0-9;]*m", "", str(e))
    msg = re.sub(r"^ERROR:\s*", "", msg).strip()
    low = msg.lower()
    if "unsupported url" in low:
        return "هذا الرابط غير مدعوم أو لا يحتوي على وسائط قابلة للتنزيل"
    if "sign in" in low or "login" in low or "private" in low:
        return "المحتوى خاص أو يتطلب تسجيل الدخول"
    if "drm" in low:
        return "المحتوى محمي بتقنية DRM ولا يمكن تنزيله"
    if "unable to download" in low or "urlopen error" in low or "timed out" in low:
        return "تعذّر الاتصال بالموقع، تحقق من الإنترنت ثم أعد المحاولة"
    return msg[:300] or "حدث خطأ غير معروف"


def fsize(f: dict, dur) -> int:
    s = f.get("filesize") or f.get("filesize_approx")
    if s:
        return int(s)
    tbr = f.get("tbr")
    if tbr and dur:
        return int(tbr * 1000 / 8 * dur)
    return 0


def pick_thumb(info: dict) -> str:
    if info.get("thumbnail"):
        return info["thumbnail"]
    th = [t for t in (info.get("thumbnails") or []) if t.get("url")]
    if th:
        return th[-1]["url"]
    if info.get("id") and "youtube" in (info.get("extractor_key") or "").lower():
        return f"https://i.ytimg.com/vi/{info['id']}/mqdefault.jpg"
    return ""


def video_label(h: int) -> str:
    if h <= 360:
        return f"سريع ({h}p)"
    if h <= 480:
        return f"متوسطة ({h}p)"
    if h <= 720:
        return f"جودة عالية ({h}p)"
    if h <= 1080:
        return f"جودة كاملة HD ({h}p)"
    return f"جودة فائقة ({h}p)"


def build_options(info: dict) -> list[dict]:
    fmts = info.get("formats") or []
    dur = info.get("duration") or 0
    audio_only = [f for f in fmts if f.get("vcodec") in (None, "none") and f.get("acodec") not in (None, "none")]
    best_audio = max(audio_only, key=lambda f: f.get("abr") or f.get("tbr") or 0, default=None)
    best_audio_size = fsize(best_audio, dur) if best_audio else 0
    m4a = [f for f in audio_only if f.get("ext") == "m4a"]
    m4a_size = fsize(max(m4a, key=lambda f: f.get("abr") or 0), dur) if m4a else best_audio_size

    opts = [{"id": "a:m4a", "kind": "audio", "label": "سريع (M4A)", "note": "الأفضل للتشغيل على الهاتف",
             "size": m4a_size, "primary": True}]
    for br, label, note, primary in ((128, "MP3 (128K)", "يدعم سماعات Bluetooth والهواتف", False),
                                     (192, "MP3 كلاسيكي (192K)", "جودة ممتازة وحجم معقول", True),
                                     (320, "MP3 (320K)", "أعلى جودة، حجم أكبر", False)):
        opts.append({"id": f"a:mp3:{br}", "kind": "audio", "label": label, "note": note,
                     "size": int(br * 1000 / 8 * dur) if dur else 0, "primary": primary})

    by_h: dict[int, int] = {}
    for f in fmts:
        h = f.get("height")
        if not h or f.get("vcodec") in (None, "none"):
            continue
        size = fsize(f, dur)
        if f.get("acodec") in (None, "none"):
            size += m4a_size  # محدد الصيغة يفضّل صوت M4A مع فيديو mp4
        by_h[h] = max(by_h.get(h, 0), size)
    heights = sorted(by_h)
    if heights:
        pr = {min(heights, key=lambda h: abs(h - t)) for t in (360, 720)}
        for h in heights:
            if h < 144:
                continue
            opts.append({"id": f"v:{h}", "kind": "video", "label": video_label(h), "note": "",
                         "size": by_h[h], "primary": h in pr})
    elif fmts:
        opts.append({"id": "v:best", "kind": "video", "label": "أفضل جودة متاحة", "note": "",
                     "size": 0, "primary": True})
    return opts


def summarize(info: dict) -> dict:
    return {
        "url": info.get("webpage_url") or info.get("original_url"),
        "title": info.get("title") or "بدون عنوان",
        "thumbnail": pick_thumb(info),
        "duration": info.get("duration"),
        "uploader": info.get("uploader") or info.get("channel") or "",
        "site": info.get("extractor_key") or info.get("extractor") or "",
        "options": build_options(info),
    }


def ydl_base() -> dict:
    return {"quiet": True, "no_warnings": True, "noplaylist": True, "socket_timeout": 20, "retries": 3,
            "extractor_retries": 2}


# ───────────────────────── المصادقة الاختيارية ─────────────────────────
@app.before_request
def guard():
    tok = STATE["token"]
    if not tok:
        return
    if request.args.get("token") == tok:
        request.environ["grabit.set_cookie"] = True
        return
    if request.path.startswith(("/api/", "/files/")):
        if request.cookies.get("grabit_token") != tok and request.headers.get("X-Token") != tok:
            return jsonify(error="غير مصرّح"), 401


@app.after_request
def set_cookie(resp):
    if request.environ.get("grabit.set_cookie"):
        resp.set_cookie("grabit_token", STATE["token"], httponly=True, samesite="Lax", max_age=86400 * 365)
    resp.headers["X-Content-Type-Options"] = "nosniff"
    return resp


# ───────────────────────── واجهة الويب ─────────────────────────
@app.get("/")
def index():
    # نحقن الثيم المحفوظ في <html> لتفادي وميض ثيم خاطئ قبل تحميل JavaScript
    html = (STATIC / "index.html").read_text("utf-8")
    html = re.sub(r'data-theme="[a-z]+"', f'data-theme="{SETTINGS.get("theme", "neon")}"', html, count=1)
    r = make_response(html)
    r.headers["Content-Type"] = "text/html; charset=utf-8"
    r.headers["Cache-Control"] = "no-store"
    return r


@app.get("/static/<path:name>")
def static_files(name):
    return send_from_directory(STATIC, name, max_age=0)


@app.get("/sw.js")
def sw():
    r = send_from_directory(STATIC, "sw.js", max_age=0)
    r.headers["Service-Worker-Allowed"] = "/"
    return r


@app.get("/manifest.webmanifest")
def manifest():
    return send_from_directory(STATIC, "manifest.webmanifest", mimetype="application/manifest+json", max_age=0)


# ───────────────────────── API: معلومات وبحث ─────────────────────────
@app.get("/api/status")
def status():
    return jsonify(
        engine=yt_dlp.version.__version__ if yt_dlp else None,
        ffmpeg=has_ffmpeg(),
        download_dir=str(download_dir()),
        app="SSS ROCKET", version=APP_VERSION,
    )


@app.get("/api/info")
def info():
    need_engine()
    url = clean_url(request.args.get("url", ""))
    cached = INFO_CACHE.get(url)
    if cached and time.time() - cached[0] < 600:
        return jsonify(cached[1])
    try:
        with yt_dlp.YoutubeDL(ydl_base()) as ydl:
            raw = ydl.extract_info(url, download=False)
    except Exception as e:
        return jsonify(error=friendly_error(e), detail=str(e)[-1500:]), 422
    if raw.get("entries"):  # قائمة تشغيل → خذ أول عنصر
        raw = next((e for e in raw["entries"] if e), raw)
    data = summarize(raw)
    data["url"] = url
    INFO_CACHE[url] = (time.time(), data)
    if len(INFO_CACHE) > 200:
        INFO_CACHE.pop(next(iter(INFO_CACHE)))
    return jsonify(data)


SEARCH_PREFIX = {"youtube": "ytsearch", "soundcloud": "scsearch"}


@app.get("/api/search")
def search():
    need_engine()
    q = (request.args.get("q") or "").strip()
    src = request.args.get("source", "youtube")
    if not q or src not in SEARCH_PREFIX:
        return jsonify(error="طلب بحث غير صالح"), 400
    opts = ydl_base() | {"extract_flat": True}
    try:
        with yt_dlp.YoutubeDL(opts) as ydl:
            raw = ydl.extract_info(f"{SEARCH_PREFIX[src]}12:{q}", download=False)
    except Exception as e:
        return jsonify(error=friendly_error(e), detail=str(e)[-1500:]), 422
    out = []
    for e in raw.get("entries") or []:
        if not e:
            continue
        url = e.get("webpage_url") or e.get("url") or ""
        if not url.startswith("http") and e.get("id") and src == "youtube":
            url = f"https://www.youtube.com/watch?v={e['id']}"
        if not url.startswith("http"):
            continue
        out.append({"url": url, "title": e.get("title") or "", "thumbnail": pick_thumb(e),
                    "duration": e.get("duration"), "uploader": e.get("uploader") or e.get("channel") or ""})
    return jsonify(results=out)


# ───────────────────────── API: التنزيل ─────────────────────────
def build_download_opts(option_id: str, job: dict) -> dict:
    ff = has_ffmpeg()
    opts = ydl_base() | {
        "outtmpl": str(download_dir() / "%(title).100B [%(id).20B].%(ext)s"),
        "windowsfilenames": True,
        "continuedl": True,
        "overwrites": False,
        "concurrent_fragment_downloads": 4,
    }
    parts = option_id.split(":")
    if parts[0] == "a":
        codec = parts[1]
        if ff:
            opts["format"] = "bestaudio[ext=m4a]/bestaudio/best" if codec == "m4a" else "bestaudio/best"
            pp = {"key": "FFmpegExtractAudio", "preferredcodec": codec}
            if codec == "mp3":
                pp["preferredquality"] = parts[2]
            opts["postprocessors"] = [pp, {"key": "FFmpegMetadata"}]
        elif codec == "m4a":
            opts["format"] = "bestaudio[ext=m4a]/bestaudio/best"
        else:
            raise ValueError("تحويل MP3 يتطلب ffmpeg. ثبّته أو اختر صيغة M4A")
    else:
        h = parts[1]
        if ff:
            opts["merge_output_format"] = "mp4"
            opts["format"] = ("bv*+ba/b" if h == "best" else
                              f"bv*[height<={h}][ext=mp4]+ba[ext=m4a]/bv*[height<={h}]+ba/b[height<={h}]/b")
            opts["postprocessors"] = [{"key": "FFmpegMetadata"}]
        else:
            opts["format"] = "b" if h == "best" else f"b[height<={h}]/b"
    return opts


OPTION_RE = re.compile(r"^(a:m4a|a:mp3:(128|192|320)|v:(\d{3,4}|best))$")


@app.post("/api/download")
def start_download():
    need_engine()
    body = request.get_json(silent=True) or {}
    url = clean_url(body.get("url", ""))
    option = body.get("option", "")
    if not OPTION_RE.match(option):
        return jsonify(error="خيار تنزيل غير صالح"), 400
    meta = (INFO_CACHE.get(url) or (0, {}))[1]
    label, estimate = option, 0
    for o in meta.get("options", []):
        if o["id"] == option:
            label, estimate = o["label"], o.get("size") or 0
    job = {
        "id": uuid.uuid4().hex[:12], "url": url, "option": option, "label": label,
        "kind": "audio" if option.startswith("a:") else "video",
        "title": meta.get("title") or url, "thumbnail": meta.get("thumbnail", ""),
        "status": "queued", "progress": 0.0, "speed": 0, "eta": None,
        "filename": None, "size": 0, "error": None, "created": time.time(),
        "total": estimate, "total_exact": False, "downloaded": 0, "duration": meta.get("duration") or 0,
        "_cancel": False, "_pause": False,
    }
    with LOCK:
        JOBS[job["id"]] = job
    pump()
    return jsonify(id=job["id"]), 201


def pump():
    """يبدأ المهام المنتظرة بما لا يتجاوز حد التنزيلات المتوازية."""
    with LOCK:
        running = sum(1 for j in JOBS.values() if j["status"] in ("downloading", "processing"))
        starting = [j for j in JOBS.values() if j["status"] == "queued" and not j.get("_started")]
        starting.sort(key=lambda j: j["created"])
        for j in starting[: max(0, int(SETTINGS["max_parallel"]) - running)]:
            j["_started"] = True
            j["status"] = "downloading"
            threading.Thread(target=run_job, args=(j,), daemon=True).start()


def run_job(job: dict):
    def hook(d):
        if job["_cancel"] or job["_pause"]:
            raise yt_dlp.utils.DownloadCancelled("canceled")
        if d["status"] == "downloading":
            total = d.get("total_bytes") or d.get("total_bytes_estimate") or 0
            frac = (d.get("downloaded_bytes", 0) / total) if total else 0
            n = len((d.get("info_dict") or {}).get("requested_formats") or [1])
            if n == 1 and total:
                job["total"], job["total_exact"] = int(total), bool(d.get("total_bytes"))
            if job["total"]:
                job["downloaded"] = int(job["total"] * min(0.99, (job.get("_streams_done", 0) + frac) / n))
            job["_streams_done"] = job.get("_streams_done", 0)
            job["progress"] = round(min(0.99, (job["_streams_done"] + frac) / n) * 100, 1)
            job["speed"], job["eta"] = d.get("speed") or 0, d.get("eta")
        elif d["status"] == "finished":
            job["_streams_done"] = job.get("_streams_done", 0) + 1

    def pp_hook(d):
        if d["status"] == "started":
            job["status"], job["progress"], job["speed"], job["eta"] = "processing", 99.0, 0, None

    try:
        opts = build_download_opts(job["option"], job) | {"progress_hooks": [hook], "postprocessor_hooks": [pp_hook]}
        with yt_dlp.YoutubeDL(opts) as ydl:
            res = ydl.extract_info(job["url"], download=True)
            if res.get("entries"):
                res = next(e for e in res["entries"] if e)
            path = (res.get("requested_downloads") or [{}])[0].get("filepath") or ydl.prepare_filename(res)
        if not os.path.exists(path):
            raise FileNotFoundError("لم يُعثر على الملف الناتج")
        sz = os.path.getsize(path)
        job.update(status="done", progress=100.0, speed=0, eta=None,
                   filename=os.path.basename(path), size=sz, total=sz, downloaded=sz, total_exact=True)
        if not job["title"] or job["title"] == job["url"]:
            job["title"] = res.get("title") or job["title"]
            job["thumbnail"] = pick_thumb(res)
    except Exception as e:
        if job["_pause"] and not job["_cancel"]:
            job.update(status="paused", error=None, speed=0, eta=None)
        elif job["_cancel"] or "DownloadCancelled" in type(e).__name__:
            job.update(status="canceled", error=None, speed=0, eta=None)
        else:
            job.update(status="error", error=friendly_error(e), detail=str(e)[-1500:], speed=0, eta=None)
    finally:
        save_jobs()
        pump()


def public_job(j: dict) -> dict:
    return {k: v for k, v in j.items() if not k.startswith("_")}


@app.get("/api/jobs")
def list_jobs():
    with LOCK:
        jobs = sorted(JOBS.values(), key=lambda j: j["created"], reverse=True)
        return jsonify(jobs=[public_job(j) for j in jobs])


@app.post("/api/jobs/<jid>/cancel")
def cancel_job(jid):
    with LOCK:
        j = JOBS.get(jid) or abort(404)
        if j["status"] in ("queued", "paused"):
            j.update(status="canceled", _started=True, _pause=False)
        else:
            j["_cancel"] = True
    save_jobs()
    return jsonify(ok=True)


@app.post("/api/jobs/<jid>/pause")
def pause_job(jid):
    with LOCK:
        j = JOBS.get(jid) or abort(404)
        if j["status"] == "queued":
            j.update(status="paused", _started=True, speed=0)
        elif j["status"] == "downloading":
            j["_pause"] = True
        else:
            return jsonify(error="لا يمكن إيقاف هذه المهمة مؤقتًا"), 400
    save_jobs()
    return jsonify(ok=True)


@app.post("/api/jobs/<jid>/resume")
def resume_job(jid):
    with LOCK:
        j = JOBS.get(jid) or abort(404)
        if j["status"] != "paused":
            return jsonify(error="لا يمكن استئناف هذه المهمة"), 400
        j.update(status="queued", _pause=False, _cancel=False, _started=False, created=time.time())
    pump()
    return jsonify(ok=True)


@app.post("/api/jobs/<jid>/retry")
def retry_job(jid):
    with LOCK:
        j = JOBS.get(jid) or abort(404)
        if j["status"] not in ("error", "canceled"):
            return jsonify(error="لا يمكن إعادة هذه المهمة"), 400
        j.update(status="queued", progress=0.0, downloaded=0, error=None, _cancel=False, _pause=False, _started=False,
                 _streams_done=0, created=time.time())
    pump()
    return jsonify(ok=True)


@app.delete("/api/jobs/<jid>")
def remove_job(jid):
    with LOCK:
        j = JOBS.get(jid) or abort(404)
        if j["status"] in ("downloading", "processing"):
            return jsonify(error="أوقف التنزيل أولًا"), 400
        del JOBS[jid]
    save_jobs()
    return jsonify(ok=True)


# ───────────────────────── API: الملفات ─────────────────────────
def kind_of(name: str):
    ext = Path(name).suffix.lower()
    return next((k for k, v in MEDIA_EXT.items() if ext in v), None)


@app.get("/api/files")
def list_files():
    d = download_dir()
    with LOCK:
        meta = {j["filename"]: j for j in JOBS.values() if j.get("filename")}
    out = []
    for p in d.iterdir():
        k = kind_of(p.name)
        if not k or not p.is_file() or p.name.endswith(".part"):
            continue
        st = p.stat()
        m = meta.get(p.name, {})
        out.append({"name": p.name, "title": m.get("title") or p.stem, "thumbnail": m.get("thumbnail", ""),
                    "kind": k, "size": st.st_size, "mtime": st.st_mtime})
    out.sort(key=lambda f: f["mtime"], reverse=True)
    return jsonify(files=out)


@app.get("/files/<path:name>")
def serve_file(name):
    d = str(download_dir())
    if not safe_join(d, name) or not kind_of(name):
        abort(404)
    return send_from_directory(d, name, as_attachment=request.args.get("dl") == "1", conditional=True)


@app.delete("/api/files/<path:name>")
def delete_file(name):
    d = str(download_dir())
    p = safe_join(d, name)
    if not p or not kind_of(name) or not os.path.isfile(p):
        abort(404)
    os.remove(p)
    return jsonify(ok=True)


# ───────────────────────── API: الإعدادات والتحديث ─────────────────────────
@app.get("/api/settings")
def get_settings():
    return jsonify(SETTINGS)


@app.post("/api/settings")
def set_settings():
    b = request.get_json(silent=True) or {}
    new = dict(SETTINGS)
    if "download_dir" in b:
        p = Path(str(b["download_dir"]).strip()).expanduser()
        try:
            p.mkdir(parents=True, exist_ok=True)
        except OSError:
            return jsonify(error="تعذّر إنشاء هذا المجلد"), 400
        new["download_dir"] = str(p)
    if b.get("default_kind") in ("video", "audio"):
        new["default_kind"] = b["default_kind"]
    if str(b.get("video_height", "")).isdigit() and 144 <= int(b["video_height"]) <= 4320:
        new["video_height"] = int(b["video_height"])
    if b.get("audio_format") in ("m4a", "mp3:128", "mp3:192", "mp3:320"):
        new["audio_format"] = b["audio_format"]
    if b.get("theme") in ("neon", "amoled", "classic"):
        new["theme"] = b["theme"]
    if str(b.get("max_parallel", "")).isdigit() and 1 <= int(b["max_parallel"]) <= 5:
        new["max_parallel"] = int(b["max_parallel"])
    SETTINGS.update(new)
    save_settings()
    pump()
    return jsonify(SETTINGS)


@app.post("/api/update-engine")
def update_engine():
    """تحديث yt-dlp — المواقع تتغير باستمرار والتحديث يصلح معظم أعطال الاستخراج."""
    try:
        r = subprocess.run([sys.executable, "-m", "pip", "install", "-U", "yt-dlp"],
                           capture_output=True, text=True, timeout=300)
    except Exception as e:
        return jsonify(error=str(e)), 500
    tail = (r.stdout + r.stderr).strip().splitlines()[-1:] or [""]
    if r.returncode:
        return jsonify(error="فشل التحديث: " + tail[0]), 500
    return jsonify(message="تم التحديث. أعد تشغيل الخادم لتفعيل النسخة الجديدة.", detail=tail[0])


# ───────────────────────── التشغيل ─────────────────────────
def main():
    ap = argparse.ArgumentParser(description="SSS ROCKET server")
    ap.add_argument("--host", default="127.0.0.1", help="استخدم 0.0.0.0 للوصول من أجهزة الشبكة المحلية")
    ap.add_argument("--port", type=int, default=8787)
    ap.add_argument("--token", default=os.environ.get("GRABIT_TOKEN"),
                    help="رمز وصول اختياري (مهم عند استخدام 0.0.0.0). افتح /?token=الرمز مرة واحدة")
    a = ap.parse_args()
    if a.host != "127.0.0.1" and not a.token:
        a.token = secrets.token_urlsafe(8)
        print(f"⚠ الخادم مكشوف على الشبكة؛ تم توليد رمز وصول: {a.token}")
    STATE["token"] = a.token
    load_state()
    mimetypes.add_type("application/manifest+json", ".webmanifest")
    if yt_dlp is None:
        print("⚠ yt-dlp غير مثبت — نفّذ: pip install -U yt-dlp")
    if not has_ffmpeg():
        print("⚠ ffmpeg غير موجود — لن يعمل دمج الجودات العالية ولا التحويل إلى MP3")
    suffix = f"/?token={a.token}" if a.token else ""
    print(f"▶ افتح: http://{'localhost' if a.host in ('127.0.0.1', '0.0.0.0') else a.host}:{a.port}{suffix}")
    app.run(host=a.host, port=a.port, threaded=True)


if __name__ == "__main__":
    main()
