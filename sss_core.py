"""منطق مشترك لخادم Python (نسخة مطابقة لـ Core.kt / Cookies.kt في تطبيق أندرويد).

يُستخدم هنا لاختبار المنطق نفسه بسرعة ولتشغيل الواجهة نفسها عبر خادم Flask (PWA/Termux).
في تطبيق أندرويد تُشفَّر الملفات بـ Android Keystore؛ هنا (Termux/سطح المكتب) تُحفظ بصلاحيات 0600 فقط.
لا تُطبع قيم الـCookies في أي سجل.
"""
from __future__ import annotations

import json
import os
import re
import tempfile
import threading
import time
import uuid
from dataclasses import dataclass
from enum import Enum
from pathlib import Path

# ═════════════════════════ Cookies ═════════════════════════
MAX_BYTES = 1_000_000
MAX_COOKIES = 5000
MAX_ENTRIES = 40
HEADER = "# Netscape HTTP Cookie File"
_DOMAIN_RE = re.compile(r"^\.?[A-Za-z0-9_-]+(\.[A-Za-z0-9_-]+)*$")
_SLD = {"co", "com", "org", "net", "gov", "edu", "ac", "or", "ne", "go"}
_ALIASES = {"twitter.com": "x.com", "t.co": "x.com", "youtu.be": "youtube.com", "fb.watch": "facebook.com",
            "fb.com": "facebook.com", "instagr.am": "instagram.com", "vm.tiktok.com": "tiktok.com"}


class CookieError(Exception):
    def __init__(self, msg: str, code: int = 400):
        super().__init__(msg)
        self.code = code


@dataclass(frozen=True)
class Ck:
    domain: str
    sub: bool
    path: str
    secure: bool
    expires: int
    name: str
    value: str
    http_only: bool = False

    def expired(self, now: int) -> bool:
        return 0 < self.expires <= now


@dataclass
class Parsed:
    cookies: list
    skipped: int
    first_bad: int
    too_big: bool = False


def _bool(s: str):
    s = s.strip().upper()
    return True if s == "TRUE" else False if s == "FALSE" else None


def _build(p: list, http_only: bool):
    domain = p[0].strip()
    if not _DOMAIN_RE.match(domain):
        return None
    sub = _bool(p[1])
    if sub is None:
        return None
    path = p[2].strip() or "/"
    if not path.startswith("/"):
        return None
    secure = _bool(p[3])
    if secure is None:
        return None
    try:
        exp = int(p[4].strip())
    except ValueError:
        return None
    if exp < 0:
        return None
    name = p[5]
    if not name or any(ord(c) < 32 or c in ";=" for c in name):
        return None
    value = "\t".join(p[6:])
    if any(c in value for c in "\r\n\x00"):
        return None
    if sub and not domain.startswith("."):
        domain = "." + domain
    if not sub and domain.startswith("."):
        sub = True
    return Ck(domain.lower(), sub, path, secure, exp, name, value, http_only)


def parse(text: str) -> Parsed:
    if len(text) > MAX_BYTES:
        return Parsed([], 0, -1, True)
    out, skipped, first_bad = [], 0, -1
    for n, raw in enumerate(text.splitlines(), 1):
        line = raw.rstrip("\r\n")
        if not line.strip():
            continue
        ho = False
        if line.startswith("#HttpOnly_"):
            ho, line = True, line[len("#HttpOnly_"):]
        elif line.startswith("#"):
            continue
        p = line.split("\t")
        ck = _build(p, ho) if len(p) >= 7 else None
        if ck is None:
            skipped += 1
            first_bad = first_bad if first_bad >= 0 else n
            continue
        out.append(ck)
        if len(out) > MAX_COOKIES:
            return Parsed([], skipped, first_bad, True)
    return Parsed(out, skipped, first_bad)


def serialize(cookies) -> str:
    lines = [HEADER]
    for c in cookies:
        lines.append(("#HttpOnly_" if c.http_only else "") + "\t".join(
            [c.domain, "TRUE" if c.sub else "FALSE", c.path, "TRUE" if c.secure else "FALSE", str(c.expires), c.name, c.value]))
    return "\n".join(lines) + "\n"


def from_header(host: str, header: str, expires_at: int = 0) -> Parsed:
    site = site_key(host)
    out, skipped = [], 0
    h = header.strip()
    if h.lower().startswith("cookie:"):
        h = h[7:]
    for part in h.split(";"):
        s = part.strip()
        if not s:
            continue
        i = s.find("=")
        if i <= 0:
            skipped += 1
            continue
        name, value = s[:i].strip(), s[i + 1:].strip()
        if any(ord(c) < 32 or c == " " for c in name) or any(c in value for c in "\r\n"):
            skipped += 1
            continue
        out.append(Ck("." + site, True, "/", True, expires_at, name, value, False))
    return Parsed(out, skipped, 1 if skipped else -1)


def site_key(host: str) -> str:
    h = host.strip().strip(".").lower()
    if not h or ":" in h or re.fullmatch(r"[0-9.]+", h):
        return h
    parts = h.split(".")
    if len(parts) <= 2:
        return h
    take = 3 if len(parts[-1]) == 2 and parts[-2] in _SLD else 2
    return ".".join(parts[-take:])


def canonical(host: str) -> str:
    k = site_key(host)
    return _ALIASES.get(k, k)


def matches(c: Ck, host: str) -> bool:
    d = c.domain.lstrip(".").lower()
    h = host.strip().rstrip(".").lower()
    return h == d or (c.sub and h.endswith("." + d))


def stats(cookies, now: int) -> dict:
    exp = sum(1 for c in cookies if c.expired(now))
    nxt = min((c.expires for c in cookies if c.expires > now), default=0)
    return {"total": len(cookies), "expired": exp, "next_expiry": nxt,
            "domains": sorted({c.domain.lstrip(".") for c in cookies})}


# ═════════════════════════ أخطاء التنزيل ═════════════════════════
class Fail(Enum):
    #            ar, transient, restart_clean, advice
    NETWORK = ("انقطع الاتصال بالإنترنت", True, False, "سيُستأنف التنزيل تلقائيًا عند عودة الاتصال")
    TIMEOUT = ("انتهت مهلة الاتصال", True, False, "الشبكة بطيئة؛ ستُعاد المحاولة تلقائيًا")
    SERVER = ("خطأ من خادم الموقع", True, False, "مشكلة مؤقتة عند الموقع؛ ستُعاد المحاولة")
    RATE_LIMIT = ("الموقع يحدّ من الطلبات مؤقتًا", True, False, "ستُعاد المحاولة بعد فترة أطول")
    LINK_EXPIRED = ("انتهت صلاحية رابط الملف المباشر", True, False, "يُعاد تحليل الرابط الأصلي ثم يُكمل التنزيل")
    NO_RESUME = ("الخادم لا يدعم الاستئناف من نفس البايت", False, True, "سيبدأ التنزيل من جديد بأمان")
    CORRUPT = ("الملف المؤقت تالف أو لم يعد مطابقًا", False, True, "سيُحذف الجزء المؤقت ويبدأ التنزيل من جديد")
    FORBIDDEN = ("رفض الموقع الوصول (403)", False, False, "حدّث المحرك، أو أضف ملف Cookies لهذا الموقع")
    COOKIES = ("المحتوى يتطلب تسجيل الدخول أو انتهت جلسة Cookies", False, False, "أضف أو حدّث ملف Cookies لهذا الموقع من الإعدادات")
    STORAGE = ("لا توجد مساحة تخزين كافية", False, False, "حرّر مساحة ثم اضغط استئناف")
    UNSUPPORTED = ("الرابط غير مدعوم أو لا يحتوي وسائط", False, False, "جرّب رابط الصفحة الأصلية للفيديو")
    DRM = ("المحتوى محمي بـ DRM ولا يمكن تنزيله", False, False, "هذا النوع من المحتوى غير مدعوم")
    FORMAT = ("الصيغة المطلوبة غير متاحة", False, False, "اختر جودة أخرى")
    OTHER = ("فشل التنزيل", False, False, "راجع التفاصيل التقنية ثم أعد المحاولة")

    @property
    def ar(self): return self.value[0]
    @property
    def transient(self): return self.value[1]
    @property
    def restart_clean(self): return self.value[2]
    @property
    def advice(self): return self.value[3]


def _has(l: str, *k: str) -> bool:
    return any(x in l for x in k)


def classify(raw: str, used_cookies: bool = False) -> Fail:
    l = raw.lower()
    if _has(l, "no space left", "enospc", "disk full", "not enough space", "insufficient storage"):
        return Fail.STORAGE
    if _has(l, "drm") and not _has(l, "no drm"):
        return Fail.DRM
    if _has(l, "unsupported url"):
        return Fail.UNSUPPORTED
    if _has(l, "unable to resume", "http error 416", "range not satisfiable", "requested range", "does not support byte range"):
        return Fail.NO_RESUME
    if _has(l, "invalid data found", "moov atom not found", "corrupt", "unexpected end of", "malformed", "checksum mismatch", "file is truncated"):
        return Fail.CORRUPT
    if _has(l, "sign in", "log in", "login required", "private video", "members-only", "members only", "not a bot", "confirm you",
            "requires authentication", "cookies", "age-restricted", "age restricted", "verify your age", "this video is available to"):
        return Fail.COOKIES
    if _has(l, "http error 410", "link has expired", "url has expired", "signature expired", "token expired", "expired") and "cookie" not in l:
        return Fail.LINK_EXPIRED
    if _has(l, "http error 429", "too many requests"):
        return Fail.RATE_LIMIT
    if _has(l, "http error 403", "forbidden"):
        return Fail.COOKIES if used_cookies else Fail.FORBIDDEN
    if re.search(r"http error 5\d\d", l) or _has(l, "bad gateway", "service unavailable", "gateway timeout", "internal server error"):
        return Fail.SERVER
    if _has(l, "timed out", "timeout", "read operation timed out"):
        return Fail.TIMEOUT
    if _has(l, "name resolution", "network is unreachable", "no address associated", "failed to resolve", "connection refused",
            "unable to connect", "remote end closed", "connection reset", "connection aborted", "temporary failure in name",
            "no route to host", "ssl:", "eof occurred", "incomplete read", "software caused connection abort", "unable to download",
            "name or service not known", "urlopen error"):
        return Fail.NETWORK
    if _has(l, "requested format is not available", "no video formats"):
        return Fail.FORMAT
    return Fail.OTHER


_STEPS = [4, 8, 16, 32, 64, 120]


def delay_sec(attempt: int, kind: Fail) -> int:
    if kind is Fail.LINK_EXPIRED:
        return 1 if attempt <= 1 else 5
    base = _STEPS[min(max(attempt, 1) - 1, len(_STEPS) - 1)]
    return min(base * 3, 300) if kind is Fail.RATE_LIMIT else base


def should_retry(kind: Fail, attempt: int, max_retries: int) -> bool:
    return kind.transient and attempt <= max_retries


# ═════════════════════════ المشاركة ═════════════════════════
_URL_RE = re.compile(r"https?://[^\s\"'<>‎‏]+", re.I)
_HOST_RE = re.compile(r"^https?://([^/?#:@]+@)?([^/?#:]+)", re.I)
_VALID_HOST = re.compile(r"^[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)+$")


def clean_link(raw: str) -> str:
    u = raw.strip()
    while u:
        last = u[-1]
        if last in ".,;:!?»”’؟،؛" or last == "}":
            u = u[:-1]
        elif last == ")" and u.count("(") < u.count(")"):
            u = u[:-1]
        elif last == "]" and u.count("[") < u.count("]"):
            u = u[:-1]
        else:
            break
    return u


def host_of(url: str):
    m = _HOST_RE.match(url)
    return m.group(2).lower() if m else None


def valid_link(url: str) -> bool:
    h = host_of(url)
    return bool(h and _VALID_HOST.match(h) and len(url) <= 2048)


def dedupe_key(url: str) -> str:
    k = url.rstrip("/")
    h = host_of(k)
    if not h:
        return k
    i = k.lower().find(h)
    return k[:i].lower() + h + k[i + len(h):]


def extract_urls(texts, limit: int = 20) -> list:
    seen, out = set(), []
    for t in texts:
        if not t:
            continue
        for m in _URL_RE.finditer(str(t)):
            u = clean_link(m.group(0))
            if not valid_link(u):
                continue
            k = dedupe_key(u)
            if k in seen:
                continue
            seen.add(k)
            out.append(u)
            if len(out) >= limit:
                return out
    return out


_NAMES = {"youtube.com": "YouTube", "x.com": "X", "instagram.com": "Instagram", "facebook.com": "Facebook",
          "tiktok.com": "TikTok", "vimeo.com": "Vimeo", "dailymotion.com": "Dailymotion", "soundcloud.com": "SoundCloud",
          "twitch.tv": "Twitch", "reddit.com": "Reddit", "pinterest.com": "Pinterest", "bilibili.com": "Bilibili"}


def site_name(url: str) -> str:
    h = host_of(url)
    if not h:
        return ""
    c = canonical(h)
    return _NAMES.get(c) or (h[4:] if h.startswith("www.") else h)


# ═════════════════════════ مخزن الـCookies (Python) ═════════════════════════
class CookieStore:
    """نفس سلوك Cookies.kt. الفرق الوحيد: التخزين بصلاحيات 0600 بدل تشفير Keystore."""

    def __init__(self, root: Path, enabled_fn):
        self.dir = Path(root) / "cookies"
        self.dir.mkdir(parents=True, exist_ok=True)
        self.tmp = Path(tempfile.gettempdir()) / "sss-ck"
        self.tmp.mkdir(parents=True, exist_ok=True, mode=0o700)
        for f in self.tmp.glob("*.txt"):
            f.unlink(missing_ok=True)
        self.enabled_fn = enabled_fn
        self.lock = threading.RLock()

    @staticmethod
    def now() -> int:
        return int(time.time())

    def _entries(self) -> list:
        try:
            return json.loads((self.dir / "index.json").read_text("utf-8"))
        except Exception:
            return []

    def _save(self, l: list):
        p = self.dir / "index.json"
        p.write_text(json.dumps(l, ensure_ascii=False), "utf-8")
        os.chmod(p, 0o600)

    def _load(self, cid: str) -> list:
        if not re.fullmatch(r"[0-9a-f]{12}", cid or ""):
            return []
        try:
            return parse((self.dir / f"{cid}.txt").read_text("utf-8")).cookies
        except Exception:
            return []

    def _write(self, cid: str, cookies):
        p = self.dir / f"{cid}.txt"
        p.write_text(serialize(cookies), "utf-8")
        os.chmod(p, 0o600)

    def _json(self, e: dict, cookies: list, detail=False) -> dict:
        st = stats(cookies, self.now())
        state = ("unreadable" if not cookies else "expired" if st["expired"] == st["total"]
                 else "partial" if st["expired"] else "valid")
        o = {"id": e["id"], "label": e["label"], "site": e["site"], "enabled": e["enabled"], "created": e["created"],
             "updated": e["updated"], "source": e["source"], "private": e.get("private", False), "count": st["total"],
             "expired": st["expired"], "next_expiry": st["next_expiry"], "state": state, "domains": st["domains"]}
        if detail:
            o["names"] = sorted({c.name for c in cookies})[:60]      # أسماء فقط، بلا قيم
            o["secure"] = sum(c.secure for c in cookies)
            o["http_only"] = sum(c.http_only for c in cookies)
            o["session"] = sum(1 for c in cookies if c.expires == 0)
        return o

    def list(self) -> list:
        with self.lock:
            es = sorted(self._entries(), key=lambda e: (e["site"], -e["updated"]))
            return [self._json(e, self._load(e["id"])) for e in es]

    def get(self, cid: str) -> dict:
        with self.lock:
            e = next((x for x in self._entries() if x["id"] == cid), None)
            if not e:
                raise CookieError("ملف Cookies غير موجود", 404)
            return self._json(e, self._load(cid), True)

    def _check(self, p: Parsed, ctx: str) -> list:
        if p.too_big:
            raise CookieError("الملف كبير جدًا أو يحتوي عددًا غير معقول من الـCookies")
        if not p.cookies:
            raise CookieError(f"{ctx} فارغ: لا توجد Cookies" if p.skipped == 0 else
                              f"{ctx} غير صالح: لا يوجد سطر بصيغة Netscape صحيحة (السطر {p.first_bad})")
        return p.cookies

    def _add(self, cookies, source, label, private) -> dict:
        by_site: dict = {}
        for c in cookies:
            by_site.setdefault(canonical(c.domain), []).append(c)
        l = self._entries()
        if len(l) + len(by_site) > MAX_ENTRIES:
            raise CookieError(f"وصلت للحد الأقصى ({MAX_ENTRIES} ملفًا). احذف ملفات قديمة أولًا")
        added = []
        for site, lst in by_site.items():
            cid = uuid.uuid4().hex[:12]
            self._write(cid, lst)
            for e in l:
                if e["site"] == site:
                    e["enabled"] = False          # حساب واحد فعّال لكل موقع
            l.append({"id": cid, "label": ((label or "").strip() or site)[:60], "site": site, "enabled": True,
                      "created": self.now(), "updated": self.now(), "source": source, "private": bool(private)})
            added.append(cid)
        self._save(l)
        return {"added": added, "sites": list(by_site)}

    def import_text(self, text: str, source="file", label=None, private=False) -> dict:
        with self.lock:
            if not (text or "").strip():
                raise CookieError("الملف فارغ")
            p = parse(text)
            cookies = self._check(p, "الملف")
            r = self._add(cookies, source, label, private)
            r.update(skipped=p.skipped, count=len(cookies), expired=sum(c.expired(self.now()) for c in cookies))
            return r

    def import_manual(self, url: str, data: str, label=None, source="manual", private=False) -> dict:
        with self.lock:
            if not (data or "").strip():
                raise CookieError("أدخل بيانات الـCookies")
            if "\t" in data and any(len(x.split("\t")) >= 7 for x in data.splitlines()):
                return self.import_text(data, source, label, private)
            u = (extract_urls([url]) or extract_urls(["https://" + (url or "")]) or [None])[0]
            host = host_of(u) if u else None
            if not host:
                raise CookieError("عنوان الموقع غير صالح")
            p = from_header(host, data, 0)
            cookies = self._check(p, "المُدخَل")
            r = self._add(cookies, source, label, private)
            r.update(skipped=p.skipped, count=len(cookies), expired=0)
            return r

    def replace(self, cid: str, text: str) -> dict:
        with self.lock:
            l = self._entries()
            e = next((x for x in l if x["id"] == cid), None)
            if not e:
                raise CookieError("ملف Cookies غير موجود", 404)
            if not (text or "").strip():
                raise CookieError("الملف فارغ")
            p = parse(text)
            cookies = self._check(p, "الملف")
            mine = [c for c in cookies if canonical(c.domain) == e["site"]]
            if not mine:
                raise CookieError(f"الملف لا يخص موقع {e['site']}. لن يُستخدم ملف موقع لموقع آخر")
            self._write(cid, mine)
            e["updated"] = self.now()
            self._save(l)
            return self._json(e, mine) | {"skipped": p.skipped + len(cookies) - len(mine)}

    def set_enabled(self, cid: str, on: bool):
        with self.lock:
            l = self._entries()
            e = next((x for x in l if x["id"] == cid), None)
            if not e:
                raise CookieError("ملف Cookies غير موجود", 404)
            if on:
                for x in l:
                    if x["site"] == e["site"] and x["id"] != cid:
                        x["enabled"] = False
            e["enabled"] = bool(on)
            self._save(l)

    def set_all_enabled(self, on: bool):
        with self.lock:
            l = self._entries()
            if on:
                seen = set()
                for e in sorted(l, key=lambda x: -x["updated"]):
                    e["enabled"] = e["site"] not in seen
                    seen.add(e["site"])
            else:
                for e in l:
                    e["enabled"] = False
            self._save(l)

    def rename(self, cid: str, label: str):
        with self.lock:
            l = self._entries()
            e = next((x for x in l if x["id"] == cid), None)
            if not e:
                raise CookieError("ملف Cookies غير موجود", 404)
            if not (label or "").strip():
                raise CookieError("الاسم فارغ")
            e["label"] = label.strip()[:60]
            self._save(l)

    def delete(self, ids):
        with self.lock:
            l = self._entries()
            for cid in ids:
                if re.fullmatch(r"[0-9a-f]{12}", cid or ""):
                    (self.dir / f"{cid}.txt").unlink(missing_ok=True)
                    l = [e for e in l if e["id"] != cid]
            self._save(l)

    def delete_all(self):
        with self.lock:
            for e in self._entries():
                (self.dir / f"{e['id']}.txt").unlink(missing_ok=True)
            self._save([])

    def all_ids(self) -> list:
        return [e["id"] for e in self._entries()]

    def export(self, ids) -> str:
        with self.lock:
            known = {e["id"] for e in self._entries()}
            allc = [c for cid in ids if cid in known for c in self._load(cid)]
            if not allc:
                raise CookieError("لا توجد Cookies لتصديرها")
            return serialize(allc)

    def prepare(self, url: str, write: bool = True) -> dict:
        """{'state': off|none|disabled|expired|used, 'id', 'label', 'file'} — لا يُرجع أبدًا ملف موقع آخر."""
        with self.lock:
            host = host_of(url or "")
            if not host:
                return {"state": "none", "id": "", "label": "", "file": None}
            if not self.enabled_fn():
                return {"state": "off", "id": "", "label": "", "file": None}
            site = canonical(host)
            mine = [e for e in self._entries() if e["site"] == site]
            if not mine:
                return {"state": "none", "id": "", "label": "", "file": None}
            e = next((x for x in mine if x["enabled"]), None)
            if not e:
                return {"state": "disabled", "id": "", "label": mine[0]["label"], "file": None}
            live = [c for c in self._load(e["id"]) if not c.expired(self.now())]
            if not live:
                return {"state": "expired", "id": e["id"], "label": e["label"], "file": None}
            f = None
            if write:
                f = self.tmp / (uuid.uuid4().hex + ".txt")
                f.write_text(serialize(live), "utf-8")
                os.chmod(f, 0o600)
            return {"state": "used", "id": e["id"], "label": e["label"], "file": f}

    def status_for(self, url: str) -> dict:
        u = self.prepare(url, write=False)
        return {"state": u["state"], "label": u["label"], "id": u["id"]}

    @staticmethod
    def cleanup(use: dict):
        try:
            if use and use.get("file"):
                Path(use["file"]).unlink(missing_ok=True)
        except Exception:
            pass
