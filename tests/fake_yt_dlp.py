"""محرّك yt-dlp وهمي لاختبار الخادم والواجهة دون شبكة. لا يُستخدم في الإنتاج."""
import os, re, time
from types import SimpleNamespace

version = SimpleNamespace(__version__="FAKE-0.0")

class DownloadCancelled(Exception):
    pass

utils = SimpleNamespace(DownloadCancelled=DownloadCancelled)

def _fmt(**k):
    return k

INFO = {
    "id": "abc123", "title": "حارثية للناس الكبار 2026 | جلسة خميس", "uploader": "Test Channel",
    "duration": 2045, "webpage_url": "https://www.youtube.com/watch?v=abc123", "extractor_key": "Youtube",
    "thumbnail": "",
    "formats": [
        _fmt(format_id="140", ext="m4a", vcodec="none", acodec="mp4a", abr=128, filesize=32_600_000),
        _fmt(format_id="251", ext="webm", vcodec="none", acodec="opus", abr=160, filesize=33_000_000),
        _fmt(format_id="18", ext="mp4", vcodec="avc1", acodec="mp4a", height=360, tbr=500, filesize=80_000_000),
        _fmt(format_id="136", ext="mp4", vcodec="avc1", acodec="none", height=720, filesize=330_000_000),
        _fmt(format_id="137", ext="mp4", vcodec="avc1", acodec="none", height=1080, filesize=700_000_000),
        _fmt(format_id="133", ext="mp4", vcodec="avc1", acodec="none", height=240, filesize=20_000_000),
    ],
}

# سجلّ استدعاءات المحرك (للتحقق من الخيارات/الكوكيز التي مُرّرت) + عدّادات حقن الأعطال
CALLS = []
FAILS = {}


def reset():
    CALLS.clear(); FAILS.clear()


class YoutubeDL:
    def __init__(self, opts):
        self.o = opts
    def __enter__(self): return self
    def __exit__(self, *a): return False

    def extract_info(self, url, download=True):
        ck = self.o.get("cookiefile")
        CALLS.append({"url": url, "download": download, "cookiefile": ck,
                      "cookies": open(ck, encoding="utf-8").read() if ck and os.path.exists(ck) else None,
                      "continuedl": self.o.get("continuedl"), "overwrites": self.o.get("overwrites"),
                      "retries": self.o.get("retries"), "force_generic": self.o.get("force_generic_extractor", False),
                      "skip_unavailable_fragments": self.o.get("skip_unavailable_fragments")})
        if "bad.example" in url:
            raise Exception("ERROR: Unsupported URL: " + url)
        if "generic.example" in url and not self.o.get("force_generic_extractor"):
            raise Exception("ERROR: Unsupported URL: " + url)
        if "needlogin" in url and not ck:
            raise Exception("ERROR: [site] Sign in to confirm you're not a bot. Use --cookies for authentication")
        m = re.match(r"(yt|sc)search(\d+):(.*)", url)
        if m:
            return {"entries": [{"id": f"id{i}", "title": f"{m.group(3)} #{i}", "url": f"https://www.youtube.com/watch?v=id{i}",
                                 "duration": 100 + i, "uploader": "Chan"} for i in range(3)]}
        if not download:
            return dict(INFO, webpage_url=url)
        outdir = os.path.dirname(self.o["outtmpl"])
        os.makedirs(outdir, exist_ok=True)

        def part(n):
            with open(os.path.join(outdir, "video.f137.mp4.part"), "wb") as f:
                f.write(b"\0" * n)
        # حقن أعطال: flaky=N مرات انقطاع شبكة، linkexp = رابط منتهٍ مرة، norange = الخادم لا يدعم Range مرة
        m2 = re.search(r"flaky(\d*)", url)
        if m2:
            left = FAILS.setdefault(url, int(m2.group(1) or 2))
            if left > 0:
                FAILS[url] = left - 1
                part(400_000)                      # جزئي حقيقي يبقى على القرص
                raise Exception("ERROR: Unable to download webpage: <urlopen error [Errno -2] Name or service not known>")
        if "linkexp" in url and not FAILS.get(url + "#e"):
            FAILS[url + "#e"] = 1
            part(300_000)
            raise Exception("ERROR: unable to download video data: HTTP Error 410: Gone")
        if "norange" in url and not FAILS.get(url + "#r"):
            FAILS[url + "#r"] = 1
            part(300_000)
            raise Exception("ERROR: unable to resume: HTTP Error 416: Requested Range Not Satisfiable")
        if "always403" in url:
            raise Exception("ERROR: unable to download video data: HTTP Error 403: Forbidden")
        slow = "slow" in url
        hook = self.o["progress_hooks"][0]
        two = "+" in self.o.get("format", "")
        rf = [1, 2] if two else [1]
        for s in range(len(rf)):
            for i in range(1, 11):
                time.sleep(0.15 if slow else 0.01)
                hook({"status": "downloading", "downloaded_bytes": i * 10, "total_bytes": 100, "speed": 1_500_000, "eta": 10 - i,
                      "info_dict": {"requested_formats": rf}})
            hook({"status": "finished", "info_dict": {"requested_formats": rf}})
        ext = "mp4"
        pps = self.o.get("postprocessors") or []
        for pp in pps:
            for h in self.o.get("postprocessor_hooks", []):
                h({"status": "started", "postprocessor": pp["key"]})
            if pp["key"] == "FFmpegExtractAudio":
                ext = pp["preferredcodec"]
        if self.o["format"].startswith("bestaudio") and not pps:
            ext = "m4a"
        title = INFO["title"].replace("|", "｜")
        path = os.path.join(os.path.dirname(self.o["outtmpl"]), f"{title} [abc123].{ext}")
        with open(path, "wb") as f:
            f.write(b"\0" * 2048)
        return dict(INFO, requested_downloads=[{"filepath": path}])

    def prepare_filename(self, info):
        return "x"
