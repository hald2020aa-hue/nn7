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

import sss_core as core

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
    "cookies_enabled": True,      # مفتاح عام لاستخدام ملفات Cookies
    "share_mode": "sheet",        # sheet = نافذة الخيارات | quick = تنزيل سريع بالإعدادات الافتراضية
    "max_retries": 5,             # إعادة المحاولة التلقائية للأعطال المؤقتة
    "auto_resume": True,
}

app = Flask(__name__, static_folder=None)
app.config["JSON_AS_ASCII"] = False
STATE = {"token": None}
LOCK = threading.RLock()
JOBS: dict[str, dict] = {}
INFO_CACHE: dict[str, tuple[float, dict]] = {}
SETTINGS: dict = {}
TMP = DATA / "tmp"
COOKIES = core.CookieStore(DATA, lambda: SETTINGS.get("cookies_enabled", True))


# ───────────────────────── الإعدادات والمهام (حفظ على القرص) ─────────────────────────
APP_VERSION = "0.4.0"


def load_state():
    global SETTINGS
    SETTINGS = dict(DEFAULTS)
    try:
        SETTINGS.update(json.loads(SETTINGS_FILE.read_text("utf-8")))
    except Exception:
        pass
    try:
        for j in json.loads(JOBS_FILE.read_text("utf-8")):
            if j.get("status") in ("queued", "downloading", "processing", "waiting"):
                # استعادة: نُعيد جدولة المهمة لتكمل من الملف الجزئي بدل أن تُعلَّم فاشلة
                if SETTINGS.get("auto_resume", True):
                    j.update(status="queued", note="استُؤنف بعد إعادة تشغيل الخادم", speed=0, _verify=True)
                else:
                    j.update(status="paused", note="أُوقف الخادم قبل الاكتمال — اضغط استئناف", speed=0)
            for k, v in (("_token", 0), ("_cancel", False), ("_pause", False), ("_verify", False), ("note", None),
                         ("attempt", 0), ("restarts", 0)):
                j.setdefault(k, v)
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


def friendly_error(e: Exception, used_cookies: bool = False) -> str:
    msg = re.sub(r"\x1b\[[0-9;]*m", "", str(e))
    msg = re.sub(r"^ERROR:\s*", "", msg).strip()
    k = core.classify(msg, used_cookies)
    return (msg[:300] or "حدث خطأ غير معروف") if k is core.Fail.OTHER else f"{k.ar}. {k.advice}"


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
            "extractor_retries": 3}


def _requires_authentication(error: BaseException) -> bool:
    raw = str(error).lower()
    return any(token in raw for token in (
        "sign in", "log in", "login required", "private video", "members-only", "members only",
        "requires authentication", "not a bot", "confirm you", "cookies", "age-restricted",
        "age restricted", "verify your age", "this video is available to",
    ))


def _generic_fallback_allowed(error: BaseException) -> bool:
    if _requires_authentication(error):
        return False
    raw = str(error).lower()
    return any(token in raw for token in (
        "unsupported url", "no video formats", "no formats", "no suitable extractor",
        "unable to extract", "failed to extract", "no video could be found",
        "no video found", "could not find a video",
    ))


def extract_info_resilient(url: str, options: dict, *, download: bool = False, tmp: Path | None = None):
    """جرّب مستخرج الموقع أولًا ثم مستخرج HTML العام عند فشل الاستخراج فقط.
    لا يحاول تجاوز تسجيل الدخول أو DRM، ولا يلمس ملفات الاستئناف الموجودة.
    """
    def run(opts):
        with yt_dlp.YoutubeDL(opts) as ydl:
            raw = ydl.extract_info(url, download=download)
            if raw and raw.get("entries"):
                raw = next((entry for entry in raw["entries"] if entry), raw)
            if download:
                path = (raw.get("requested_downloads") or [{}])[0].get("filepath") or ydl.prepare_filename(raw)
                return raw, path
            return raw

    try:
        return run(options)
    except Exception as first:
        if not _generic_fallback_allowed(first):
            raise
        if download and tmp and any(tmp.iterdir()):
            raise
        fallback_options = dict(options)
        fallback_options["force_generic_extractor"] = True
        return run(fallback_options)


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
    data = fetch_info(url)
    if isinstance(data, tuple):
        return data
    return jsonify(data | {"cookies": COOKIES.status_for(url), "site_name": core.site_name(url)})


def fetch_info(url: str, fresh: bool = False):
    """معلومات الرابط مع ملف Cookies الخاص بموقعه فقط (إن وُجد وكان فعّالًا وصالحًا)."""
    cached = INFO_CACHE.get(url)
    if cached and not fresh and time.time() - cached[0] < 600:
        return cached[1]
    use = COOKIES.prepare(url)
    opts = ydl_base()
    if use["file"]:
        opts["cookiefile"] = str(use["file"])
    try:
        raw = extract_info_resilient(url, opts, download=False)
    except Exception as e:
        return jsonify(error=friendly_error(e, bool(use["file"])), detail=str(e)[-1500:]), 422
    finally:
        COOKIES.cleanup(use)
    if raw.get("entries"):  # قائمة تشغيل → خذ أول عنصر
        raw = next((e for e in raw["entries"] if e), raw)
    data = summarize(raw)
    data["url"] = url
    data["id"] = raw.get("id") or data.get("id") or ""
    INFO_CACHE[url] = (time.time(), data)
    if len(INFO_CACHE) > 200:
        INFO_CACHE.pop(next(iter(INFO_CACHE)))
    return data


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
def build_download_opts(option_id: str, job: dict, tmp: Path | None = None) -> dict:
    ff = has_ffmpeg()
    tmp = tmp or (TMP / job["id"])
    tmp.mkdir(parents=True, exist_ok=True)
    opts = ydl_base() | {
        "outtmpl": str(tmp / "%(title).100B [%(id).20B].%(ext)s"),
        "windowsfilenames": True,
        "continuedl": True,                      # استئناف الملفات الجزئية (.part)
        "overwrites": False,
        "retries": 6, "fragment_retries": 6, "file_access_retries": 3,
        "skip_unavailable_fragments": False,     # لا ملف ناقص بصمت: يفشل ثم يُستأنف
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
LIVE = ("queued", "downloading", "processing", "waiting", "paused")


def find_active(url: str, option: str):
    k = core.dedupe_key(url.strip())
    with LOCK:
        return next((j for j in JOBS.values() if j["option"] == option and j["status"] in LIVE
                     and core.dedupe_key(j["url"].strip()) == k), None)


@app.post("/api/download")
def start_download():
    need_engine()
    body = request.get_json(silent=True) or {}
    url = clean_url(body.get("url", ""))
    option = body.get("option", "")
    if not OPTION_RE.match(option):
        return jsonify(error="خيار تنزيل غير صالح"), 400
    dup = find_active(url, option)
    if dup:                                  # لا تنزيل مكرر لنفس الملف
        return jsonify(id=dup["id"], duplicate=True)
    meta = (INFO_CACHE.get(url) or (0, {}))[1]
    label, estimate = option, 0
    for o in meta.get("options", []):
        if o["id"] == option:
            label, estimate = o["label"], o.get("size") or 0
    job = new_job(url, option, label, estimate, meta)
    with LOCK:
        JOBS[job["id"]] = job
    save_jobs()
    pump()
    return jsonify(id=job["id"], duplicate=False), 201


def new_job(url, option, label, estimate, meta) -> dict:
    return {
        "id": uuid.uuid4().hex[:12], "url": url, "option": option, "label": label,
        "kind": "audio" if option.startswith("a:") else "video",
        "title": meta.get("title") or url, "thumbnail": meta.get("thumbnail", ""),
        "status": "queued", "progress": 0.0, "speed": 0, "eta": None,
        "filename": None, "size": 0, "error": None, "created": time.time(),
        "total": estimate, "total_exact": False, "downloaded": 0, "duration": meta.get("duration") or 0,
        "note": None, "detail": None, "attempt": 0, "fail_kind": None, "next_retry": 0,
        "site": core.site_name(url), "cookie_label": None, "cookie_state": None,
        "src_id": meta.get("id") or None, "src_duration": meta.get("duration") or 0,
        "restarts": 0, "restart_reason": None,
        "_cancel": False, "_pause": False, "_token": 0, "_verify": False,
    }


NET = {"up": True, "t": 0.0}


def has_network() -> bool:
    """فحص خفيف للاتصال (يُخزَّن 3 ثوانٍ). في الاختبارات يمكن استبداله."""
    if time.time() - NET["t"] < 3:
        return NET["up"]
    import socket
    try:
        socket.create_connection(("1.1.1.1", 53), 2).close()
        NET["up"] = True
    except OSError:
        NET["up"] = False
    NET["t"] = time.time()
    return NET["up"]


def pump():
    """يبدأ المهام المنتظرة بما لا يتجاوز حد التنزيلات المتوازية."""
    with LOCK:
        running = sum(1 for j in JOBS.values() if j["status"] in ("downloading", "processing"))
        starting = [j for j in JOBS.values() if j["status"] == "queued" and not j.get("_started")]
        starting.sort(key=lambda j: j["created"])
        for j in starting[: max(0, int(SETTINGS["max_parallel"]) - running)]:
            j["_started"] = True
            j["status"] = "downloading"
            j["_cancel"] = False
            threading.Thread(target=run_job, args=(j,), daemon=True).start()


def part_bytes(jid: str) -> int:
    d = TMP / jid
    return sum(f.stat().st_size for f in d.iterdir() if f.is_file()) if d.is_dir() else 0


def wake(j: dict):
    if j["status"] != "waiting":
        return
    j["_token"] += 1
    j.update(status="queued", _started=False, next_retry=0, note=None)


def schedule(j: dict, kind: core.Fail):
    tok = j["_token"] = j["_token"] + 1
    j.update(status="waiting", _started=True)
    if not has_network():
        j.update(next_retry=0, note="بانتظار عودة الاتصال بالإنترنت — سيُستأنف تلقائيًا")
        return
    d = core.delay_sec(j["attempt"], kind)
    j["next_retry"] = int((time.time() + d) * 1000)
    j["note"] = f"إعادة المحاولة بعد {d}ث ({j['attempt']}/{SETTINGS['max_retries']}) — {kind.ar}"

    def fire():
        with LOCK:
            if j["status"] == "waiting" and j["_token"] == tok:
                wake(j)
        pump()
    threading.Timer(d, fire).start()


def network_back():
    """عند عودة الاتصال: أيقظ المهام التي تنتظر الشبكة فورًا."""
    if not has_network():
        return
    with LOCK:
        for j in JOBS.values():
            if j["status"] == "waiting" and (j["next_retry"] == 0 or j["next_retry"] / 1000 - time.time() > 15):
                wake(j)
    pump()


def _net_watch():
    while True:
        time.sleep(5)
        try:
            if any(j["status"] == "waiting" for j in list(JOBS.values())):
                network_back()
        except Exception:
            pass


def check_storage(job: dict, have: int):
    free = shutil.disk_usage(download_dir()).free
    need = max(0, job["total"] - have) * 22 // 10 + 20_000_000 if job["total"] else 100_000_000
    if free < need:
        raise OSError(28, f"No space left on device: المتاح {free // 1_000_000}MB والمطلوب ≈ {need // 1_000_000}MB")


def wipe(job: dict, tmp: Path, reason: str):
    shutil.rmtree(tmp, ignore_errors=True)
    job["restarts"] += 1
    job.update(restart_reason=reason, downloaded=0, progress=0.0, _resume_bytes=0)


def verify_identity(job: dict, tmp: Path):
    """بعد انتهاء رابط/جلسة: نُعيد تحليل الرابط الأصلي ونتأكد أنه الملف نفسه قبل الاستئناف."""
    fresh = fetch_info(job["url"], fresh=True)
    if isinstance(fresh, tuple):
        raise RuntimeError(fresh[0].json.get("detail") or "re-analysis failed")
    fid, dur = fresh.get("id") or None, fresh.get("duration") or 0
    changed = (job.get("src_id") and fid and fid != job["src_id"]) or \
              (job.get("src_duration") and dur and abs(dur - job["src_duration"]) > 2)
    if changed:
        wipe(job, tmp, "تغيّر الملف الأصلي (المعرّف أو المدة) فلم يُلحَق بالجزء القديم وبدأ من جديد")
    job["src_id"] = job.get("src_id") or fid
    job["src_duration"] = job.get("src_duration") or dur


def unique_target(name: str) -> Path:
    d = download_dir()
    p = d / name
    n = 1
    while p.exists():
        p = d / f"{Path(name).stem} ({n}){Path(name).suffix}"
        n += 1
    return p


def run_job(job: dict):
    tmp = TMP / job["id"]
    use = None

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
            job["progress"] = round(min(0.99, (job.get("_streams_done", 0) + frac) / n) * 100, 1)
            job["speed"], job["eta"] = d.get("speed") or 0, d.get("eta")
            if job.get("_first_cb", True):
                job["_first_cb"] = False
                rb = job.get("_resume_bytes", 0)
                if rb and job["total"] and job["progress"] / 100 * job["total"] < rb * 0.8:
                    job["restarts"] += 1
                    job["restart_reason"] = job["note"] = "لم يقبل الخادم الاستئناف من نفس البايت فبدأ التنزيل من جديد"
            if job.get("note") != job.get("restart_reason"):
                job["note"] = None
        elif d["status"] == "finished":
            job["_streams_done"] = job.get("_streams_done", 0) + 1

    def pp_hook(d):
        if d["status"] == "started":
            job["status"], job["progress"], job["speed"], job["eta"] = "processing", 99.0, 0, None

    try:
        job.update(error=None, detail=None, site=core.site_name(job["url"]), _streams_done=0, _first_cb=True)
        have = part_bytes(job["id"])
        job["_resume_bytes"] = job["downloaded"] = have
        # نسبة حقيقية من البايتات الموجودة على القرص، لا النسبة القديمة
        job["progress"] = min(99.0, round(have * 100 / job["total"], 1)) if have and job["total"] else 0.0
        if have:
            job["note"] = f"استئناف من {have // 1_000_000} MB المحفوظة"
        check_storage(job, have)
        retry_kinds = {core.Fail.LINK_EXPIRED.name, core.Fail.FORBIDDEN.name, core.Fail.COOKIES.name,
                       core.Fail.NO_RESUME.name, core.Fail.CORRUPT.name}
        if have and (job.get("_verify") or job.get("fail_kind") in retry_kinds):
            verify_identity(job, tmp)
        job["_verify"] = False
        use = COOKIES.prepare(job["url"])
        job["cookie_label"], job["cookie_state"] = use["label"] or None, use["state"]
        opts = build_download_opts(job["option"], job, tmp) | {"progress_hooks": [hook], "postprocessor_hooks": [pp_hook]}
        if use["file"]:
            opts["cookiefile"] = str(use["file"])
        save_jobs()
        res, path = extract_info_resilient(job["url"], opts, download=True, tmp=tmp)
        if not os.path.exists(path):
            raise FileNotFoundError("لم يُعثر على الملف الناتج")
        job["status"] = "processing"
        target = unique_target(os.path.basename(path))
        shutil.move(path, target)
        sz = target.stat().st_size
        job.update(status="done", progress=100.0, speed=0, eta=None, filename=target.name, size=sz, total=sz,
                   downloaded=sz, total_exact=True, fail_kind=None, attempt=0, next_retry=0, note=None)
        if not job["title"] or job["title"] == job["url"]:
            job["title"] = res.get("title") or job["title"]
            job["thumbnail"] = pick_thumb(res)
        shutil.rmtree(tmp, ignore_errors=True)
    except Exception as e:
        if job["_pause"] and not job["_cancel"]:
            job.update(status="paused", error=None, speed=0, eta=None)
        elif job["_cancel"] or "DownloadCancelled" in type(e).__name__:
            job.update(status="canceled", error=None, speed=0, eta=None)
            shutil.rmtree(tmp, ignore_errors=True)
        else:
            job.update(speed=0, eta=None)
            failed(job, tmp, str(e)[-1500:])
    finally:
        COOKIES.cleanup(use)
        save_jobs()
        pump()


def failed(job: dict, tmp: Path, raw: str):
    """يصنّف الفشل ثم يقرّر: إعادة تلقائية بتأخير تصاعدي، أو بدء نظيف، أو خطأ نهائي مع السبب."""
    raw = re.sub(r"\x1b\[[0-9;]*m", "", raw)
    kind = core.classify(raw, job.get("cookie_state") == "used")
    job.update(fail_kind=kind.name, detail=raw[-1500:])
    if part_bytes(job["id"]) - job.get("_resume_bytes", 0) > 262_144:
        job["attempt"] = 0                       # تقدّم فعلي: لا تُحسب المحاولات السابقة
    if kind.restart_clean and job["restarts"] < 3:
        wipe(job, tmp, f"{kind.ar} — بدأ التنزيل من جديد بأمان")
        job["attempt"] += 1
        if job["attempt"] <= max(int(SETTINGS["max_retries"]), 1):
            return schedule(job, core.Fail.LINK_EXPIRED)
    if SETTINGS.get("auto_resume", True) and kind.transient:
        offline = kind in (core.Fail.NETWORK, core.Fail.TIMEOUT) and not has_network()
        if offline:
            return schedule(job, kind)
        if core.should_retry(kind, job["attempt"] + 1, int(SETTINGS["max_retries"])):
            job["attempt"] += 1
            return schedule(job, kind)
    msg = friendly_error(Exception(raw), job.get("cookie_state") == "used")
    job.update(status="error", note=None, error=msg if kind is core.Fail.OTHER else f"{kind.ar}. {kind.advice}")
    if job["attempt"] and kind.transient:
        job["error"] += f" (بعد {job['attempt']} محاولات)"


def public_job(j: dict) -> dict:
    o = {k: v for k, v in j.items() if not k.startswith("_")}
    pb = 0 if j["status"] in ("done", "canceled") else part_bytes(j["id"])
    fk = core.Fail[j["fail_kind"]] if j.get("fail_kind") in core.Fail.__members__ else None
    o.update(partial=pb, resumable=pb > 0 and j["status"] not in ("done", "canceled"),
             max_retries=SETTINGS["max_retries"], fail_hint=fk.advice if fk else None)
    for k, v in (("note", None), ("detail", None), ("attempt", 0), ("fail_kind", None), ("next_retry", 0), ("site", ""),
                 ("cookie_label", None), ("cookie_state", None), ("restarts", 0), ("restart_reason", None)):
        o.setdefault(k, v)
    return o


@app.get("/api/jobs")
def list_jobs():
    with LOCK:
        jobs = sorted(JOBS.values(), key=lambda j: j["created"], reverse=True)
        return jsonify(jobs=[public_job(j) for j in jobs])


@app.post("/api/jobs/<jid>/cancel")
def cancel_job(jid):
    with LOCK:
        j = JOBS.get(jid) or abort(404)
        if j["status"] in ("queued", "paused", "waiting"):
            j.update(status="canceled", _started=True, _pause=False, note=None, next_retry=0, _token=j["_token"] + 1)
            shutil.rmtree(TMP / jid, ignore_errors=True)
        else:
            j["_cancel"] = True
    save_jobs()
    return jsonify(ok=True)


@app.post("/api/jobs/<jid>/pause")
def pause_job(jid):
    with LOCK:
        j = JOBS.get(jid) or abort(404)
        if j["status"] in ("queued", "waiting"):
            j.update(status="paused", _started=True, speed=0, note=None, next_retry=0, _token=j["_token"] + 1)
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
        if j["status"] == "waiting":
            wake(j)                              # «أعد المحاولة الآن»
        elif j["status"] == "paused":
            j.update(status="queued", _pause=False, _cancel=False, _started=False, note=None, attempt=0, created=time.time())
        else:
            return jsonify(error="لا يمكن استئناف هذه المهمة"), 400
    save_jobs()
    pump()
    return jsonify(ok=True)


def _retry(j: dict):
    # الجزئي يبقى؛ يُمسح وحده إن كان سبب الفشل يستلزم البدء من جديد
    j.update(status="queued", error=None, detail=None, note=None, _cancel=False, _pause=False, _started=False,
             attempt=0, _verify=True, created=time.time())


@app.post("/api/jobs/<jid>/retry")
def retry_job(jid):
    with LOCK:
        j = JOBS.get(jid) or abort(404)
        if j["status"] not in ("error", "canceled"):
            return jsonify(error="لا يمكن إعادة هذه المهمة"), 400
        _retry(j)
    save_jobs()
    pump()
    return jsonify(ok=True)


@app.post("/api/jobs/resume-all")
def resume_all():
    n = 0
    with LOCK:
        for j in list(JOBS.values()):
            if j["status"] == "paused":
                j.update(status="queued", _pause=False, _cancel=False, _started=False, note=None, attempt=0, created=time.time())
                n += 1
            elif j["status"] == "error":
                _retry(j)
                n += 1
    save_jobs()
    pump()
    return jsonify(count=n)


@app.delete("/api/jobs/<jid>")
def remove_job(jid):
    with LOCK:
        j = JOBS.get(jid) or abort(404)
        if j["status"] in ("downloading", "processing"):
            return jsonify(error="أوقف التنزيل أولًا"), 400
        j["_token"] += 1
        del JOBS[jid]
    shutil.rmtree(TMP / jid, ignore_errors=True)
    save_jobs()
    return jsonify(ok=True)


@app.post("/api/links")
def links():
    """يستخرج الروابط الصالحة من نص مشاركة (مع إزالة التكرار) ويُرجع اسم الموقع لكل رابط."""
    b = request.get_json(silent=True) or {}
    urls = core.extract_urls([b.get("text"), b.get("subject")])
    return jsonify(links=[{"url": u, "site": core.site_name(u)} for u in urls])


# ───────────────────────── API: Cookies ─────────────────────────
def _ck(fn):
    try:
        return fn()
    except core.CookieError as e:
        return jsonify(error=str(e)), e.code


@app.get("/api/cookies")
def cookies_list():
    return jsonify(enabled=bool(SETTINGS.get("cookies_enabled", True)), items=COOKIES.list())


@app.get("/api/cookies/status")
def cookies_status():
    return jsonify(COOKIES.status_for(clean_url(request.args.get("url", ""))))


@app.post("/api/cookies")
def cookies_import():
    b = request.get_json(silent=True) or {}
    if b.get("mode") == "manual":
        return _ck(lambda: (jsonify(COOKIES.import_manual(b.get("url", ""), b.get("text", ""), b.get("label") or None,
                                                          "manual", bool(b.get("private")))), 201))
    return _ck(lambda: (jsonify(COOKIES.import_text(b.get("text", ""), b.get("source") or "file", b.get("label") or None,
                                                    bool(b.get("private")))), 201))


@app.post("/api/cookies/enabled")
def cookies_enabled():
    SETTINGS["cookies_enabled"] = bool((request.get_json(silent=True) or {}).get("enabled", True))
    save_settings()
    return jsonify(enabled=SETTINGS["cookies_enabled"])


@app.post("/api/cookies/all-enabled")
def cookies_all_enabled():
    COOKIES.set_all_enabled(bool((request.get_json(silent=True) or {}).get("enabled", True)))
    return jsonify(items=COOKIES.list())


@app.post("/api/cookies/delete")
def cookies_delete():
    COOKIES.delete((request.get_json(silent=True) or {}).get("ids") or [])
    return jsonify(ok=True)


@app.delete("/api/cookies")
def cookies_delete_all():
    COOKIES.delete_all()
    return jsonify(ok=True)


@app.post("/api/cookies/export")
def cookies_export():
    ids = (request.get_json(silent=True) or {}).get("ids")
    return _ck(lambda: jsonify(text=COOKIES.export(COOKIES.all_ids() if ids is None else ids), filename="sss-cookies.txt"))


@app.get("/api/cookies/<cid>")
def cookies_get(cid):
    return _ck(lambda: jsonify(COOKIES.get(cid)))


@app.delete("/api/cookies/<cid>")
def cookies_delete_one(cid):
    COOKIES.delete([cid])
    return jsonify(ok=True)


@app.post("/api/cookies/<cid>/toggle")
def cookies_toggle(cid):
    def f():
        COOKIES.set_enabled(cid, bool((request.get_json(silent=True) or {}).get("enabled", True)))
        return jsonify(COOKIES.get(cid))
    return _ck(f)


@app.post("/api/cookies/<cid>/replace")
def cookies_replace(cid):
    return _ck(lambda: jsonify(COOKIES.replace(cid, (request.get_json(silent=True) or {}).get("text", ""))))


@app.post("/api/cookies/<cid>/rename")
def cookies_rename(cid):
    def f():
        COOKIES.rename(cid, (request.get_json(silent=True) or {}).get("label", ""))
        return jsonify(COOKIES.get(cid))
    return _ck(f)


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
    if "cookies_enabled" in b:
        new["cookies_enabled"] = bool(b["cookies_enabled"])
    if "auto_resume" in b:
        new["auto_resume"] = bool(b["auto_resume"])
    if b.get("share_mode") in ("sheet", "quick"):
        new["share_mode"] = b["share_mode"]
    if str(b.get("max_retries", "")).isdigit() and 0 <= int(b["max_retries"]) <= 20:
        new["max_retries"] = int(b["max_retries"])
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
    threading.Thread(target=_net_watch, daemon=True).start()
    pump()                                 # استئناف المهام المستعادة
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
