import os, sys, time, tempfile, unittest
here = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, here); sys.path.insert(0, os.path.dirname(here))
import fake_yt_dlp
sys.modules["yt_dlp"] = fake_yt_dlp
tmp = tempfile.mkdtemp(prefix="grabit-test-")
os.environ["GRABIT_DATA"] = tmp + "/data"
import server
server.yt_dlp = fake_yt_dlp

def wait(c, jid, want, t=8):
    end = time.time() + t
    while time.time() < end:
        j = next(j for j in c.get("/api/jobs").json["jobs"] if j["id"] == jid)
        if j["status"] in want: return j
        time.sleep(0.05)
    raise AssertionError(f"timeout, last={j}")

class T(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        server.load_state()
        server.SETTINGS["download_dir"] = tmp + "/dl"
        server.STATE["token"] = None
        cls.c = server.app.test_client()

    def test_01_info_options(self):
        r = self.c.get("/api/info", query_string={"url": "https://www.youtube.com/watch?v=abc123"})
        self.assertEqual(r.status_code, 200)
        ids = [o["id"] for o in r.json["options"]]
        self.assertEqual(ids[:4], ["a:m4a", "a:mp3:128", "a:mp3:192", "a:mp3:320"])
        self.assertIn("v:360", ids); self.assertIn("v:1080", ids)
        v720 = next(o for o in r.json["options"] if o["id"] == "v:720")
        self.assertEqual(v720["size"], 330_000_000 + 32_600_000)     # فيديو + أفضل صوت
        v360 = next(o for o in r.json["options"] if o["id"] == "v:360")
        self.assertEqual(v360["size"], 80_000_000)                     # صيغة مدمجة: بلا إضافة
        prim = {o["id"] for o in r.json["options"] if o["primary"]}
        self.assertIn("v:720", prim); self.assertNotIn("v:1080", prim)

    def test_02_validation(self):
        self.assertEqual(self.c.get("/api/info", query_string={"url": "file:///etc/passwd"}).status_code, 400)
        self.assertEqual(self.c.get("/api/info", query_string={"url": "javascript:alert(1)"}).status_code, 400)
        r = self.c.post("/api/download", json={"url": "https://a.com/x", "option": "v:1; rm -rf"})
        self.assertEqual(r.status_code, 400)
        r = self.c.get("/api/info", query_string={"url": "https://bad.example/v"})
        self.assertEqual(r.status_code, 422); self.assertIn("غير مدعوم", r.json["error"])

    def test_generic_extractor_fallback_for_public_embeds(self):
        url = "https://generic.example/embed/clip"
        r = self.c.get("/api/info", query_string={"url": url})
        self.assertEqual(r.status_code, 200, r.json)
        self.assertTrue(fake_yt_dlp.CALLS[-1]["force_generic"])

        jid = self.c.post("/api/download", json={"url": url, "option": "v:720"}).json["id"]
        j = wait(self.c, jid, {"done", "error"})
        self.assertEqual(j["status"], "done", j)
        self.assertTrue(any(call["force_generic"] for call in fake_yt_dlp.CALLS if call["url"] == url))

    def test_03_search(self):
        r = self.c.get("/api/search", query_string={"q": "hello", "source": "youtube"})
        self.assertEqual(len(r.json["results"]), 3)
        self.assertEqual(self.c.get("/api/search", query_string={"q": "x", "source": "evil"}).status_code, 400)

    def test_04_download_video_and_files(self):
        url = "https://www.youtube.com/watch?v=abc123"
        self.c.get("/api/info", query_string={"url": url})
        jid = self.c.post("/api/download", json={"url": url, "option": "v:720"}).json["id"]
        j = wait(self.c, jid, {"done", "error"})
        self.assertEqual(j["status"], "done", j); self.assertEqual(j["progress"], 100.0)
        self.assertTrue(j["filename"].endswith(".mp4")); self.assertEqual(j["kind"], "video")
        self.assertIn("جودة عالية", j["label"])
        files = self.c.get("/api/files").json["files"]
        f = next(f for f in files if f["name"] == j["filename"])
        self.assertEqual(f["kind"], "video")
        r = self.c.get("/files/" + f["name"], headers={"Range": "bytes=0-9"})
        self.assertEqual(r.status_code, 206)
        r = self.c.get("/files/" + f["name"] + "?dl=1")
        self.assertIn("attachment", r.headers["Content-Disposition"])
        self.assertEqual(self.c.delete("/api/files/" + f["name"]).status_code, 200)
        self.assertFalse(any(x["name"] == f["name"] for x in self.c.get("/api/files").json["files"]))

    def test_05_download_mp3(self):
        server.shutil_which = None
        url = "https://www.youtube.com/watch?v=abc123"
        orig = server.has_ffmpeg
        server.has_ffmpeg = lambda: True
        try:
            jid = self.c.post("/api/download", json={"url": url, "option": "a:mp3:192"}).json["id"]
            j = wait(self.c, jid, {"done", "error"})
        finally:
            server.has_ffmpeg = orig
        self.assertEqual(j["status"], "done", j); self.assertTrue(j["filename"].endswith(".mp3"))
        self.assertEqual(j["kind"], "audio")

    def test_06_mp3_without_ffmpeg_errors_clearly(self):
        orig = server.has_ffmpeg
        server.has_ffmpeg = lambda: False
        try:
            jid = self.c.post("/api/download", json={"url": "https://a.com/v", "option": "a:mp3:128"}).json["id"]
            j = wait(self.c, jid, {"done", "error"})
        finally:
            server.has_ffmpeg = orig
        self.assertEqual(j["status"], "error"); self.assertIn("ffmpeg", j["error"])
        self.assertEqual(self.c.post(f"/api/jobs/{jid}/retry").status_code, 200)
        wait(self.c, jid, {"error", "done"})
        self.assertEqual(self.c.delete(f"/api/jobs/{jid}").status_code, 200)

    def test_07_cancel(self):
        url = "https://slow.example/v"
        jid = self.c.post("/api/download", json={"url": url, "option": "v:360"}).json["id"]
        wait(self.c, jid, {"downloading"})
        self.c.post(f"/api/jobs/{jid}/cancel")
        j = wait(self.c, jid, {"canceled", "done", "error"})
        self.assertEqual(j["status"], "canceled", j)

    def test_07b_pause_resume(self):
        url = "https://slow.example/v"
        jid = self.c.post("/api/download", json={"url": url, "option": "v:360"}).json["id"]
        wait(self.c, jid, {"downloading"})
        self.assertEqual(self.c.post(f"/api/jobs/{jid}/pause").status_code, 200)
        j = wait(self.c, jid, {"paused", "done", "error"})
        self.assertEqual(j["status"], "paused", j)
        self.assertEqual(self.c.post(f"/api/jobs/{jid}/pause").status_code, 400)       # لا يُوقَف مرتين
        self.assertEqual(self.c.post(f"/api/jobs/{jid}/resume").status_code, 200)
        j = wait(self.c, jid, {"done", "error"}, t=15)
        self.assertEqual(j["status"], "done", j)
        self.assertGreater(j["size"], 0); self.assertEqual(j["downloaded"], j["size"]); self.assertTrue(j["total_exact"])
        self.assertEqual(self.c.post(f"/api/jobs/{jid}/resume").status_code, 400)      # ليست متوقفة
        # الإلغاء من حالة الإيقاف
        jid2 = self.c.post("/api/download", json={"url": url, "option": "v:360"}).json["id"]
        wait(self.c, jid2, {"downloading"}); self.c.post(f"/api/jobs/{jid2}/pause"); wait(self.c, jid2, {"paused"})
        self.c.post(f"/api/jobs/{jid2}/cancel")
        self.assertEqual(wait(self.c, jid2, {"canceled", "error"})["status"], "canceled")

    def test_07c_job_fields_and_status(self):
        jid = self.c.post("/api/download", json={"url": "https://ok.example/v", "option": "v:360"}).json["id"]
        j = wait(self.c, jid, {"done", "error"})
        for k in ("total", "downloaded", "duration", "total_exact"): self.assertIn(k, j)
        st = self.c.get("/api/status").json
        self.assertEqual(st["app"], "SSS ROCKET"); self.assertTrue(st["version"])

    def test_08_parallel_limit(self):
        server.SETTINGS["max_parallel"] = 1
        ids = [self.c.post("/api/download", json={"url": f"https://slow.example/{i}", "option": "v:360"}).json["id"] for i in range(2)]
        time.sleep(0.4)
        st = {j["id"]: j["status"] for j in self.c.get("/api/jobs").json["jobs"]}
        self.assertEqual(sorted(st[i] for i in ids), ["downloading", "queued"])
        for i in ids: self.c.post(f"/api/jobs/{i}/cancel")
        for i in ids: wait(self.c, i, {"canceled", "done"})
        server.SETTINGS["max_parallel"] = 2

    def test_09_path_traversal(self):
        for p in ("../../etc/passwd", "..%2F..%2Fetc%2Fpasswd", "x.txt"):
            self.assertEqual(self.c.get("/files/" + p).status_code, 404)
            self.assertEqual(self.c.delete("/api/files/" + p).status_code, 404)

    def test_10_settings(self):
        r = self.c.post("/api/settings", json={"max_parallel": 9, "video_height": "abc", "audio_format": "wav", "default_kind": "audio"})
        self.assertEqual(r.json["max_parallel"], 2); self.assertEqual(r.json["default_kind"], "audio")
        self.assertNotEqual(r.json["audio_format"], "wav")
        self.c.post("/api/settings", json={"default_kind": "video"})

    def test_10b_theme(self):
        r = self.c.post("/api/settings", json={"theme": "amoled"}); self.assertEqual(r.json["theme"], "amoled")
        self.assertIn('data-theme="amoled"', self.c.get("/").get_data(as_text=True))
        self.assertEqual(self.c.post("/api/settings", json={"theme": "<script>"}).json["theme"], "amoled")
        self.c.post("/api/settings", json={"theme": "neon"})

    def test_11_token_guard(self):
        server.STATE["token"] = "sekret"
        try:
            c = server.app.test_client()
            self.assertEqual(c.get("/api/jobs").status_code, 401)
            self.assertEqual(c.get("/api/jobs", headers={"X-Token": "sekret"}).status_code, 200)
            r = c.get("/?token=sekret"); self.assertEqual(r.status_code, 200)
            self.assertEqual(c.get("/api/jobs").status_code, 200)   # الكوكي حُفظ
        finally:
            server.STATE["token"] = None

    def test_12_static(self):
        for p in ("/", "/static/app.js", "/static/style.css", "/sw.js", "/manifest.webmanifest", "/static/icon-192.png"):
            self.assertEqual(self.c.get(p).status_code, 200, p)

if __name__ == "__main__":
    unittest.main(verbosity=2)
