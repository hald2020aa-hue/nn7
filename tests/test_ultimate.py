"""اختبارات تكامل: مدير Cookies + محرك الاستئناف + المشاركة (بمحرك وهمي، بلا شبكة)."""
import json, os, sys, tempfile, time, unittest
here = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, here); sys.path.insert(0, os.path.dirname(here))
import fake_yt_dlp
sys.modules["yt_dlp"] = fake_yt_dlp
tmp = tempfile.mkdtemp(prefix="sss-ult-")
os.environ["GRABIT_DATA"] = tmp + "/data"
import server
server.yt_dlp = fake_yt_dlp
server.core.delay_sec = lambda a, k: 0          # لا ننتظر التأخير التصاعدي في الاختبار (منطقه مختبَر في test_core)

NOW = int(time.time())


def L(domain, name, value, exp=None, sub="TRUE", ho=False):
    return ("#HttpOnly_" if ho else "") + f"{domain}\t{sub}\t/\tTRUE\t{NOW + 86400 if exp is None else exp}\t{name}\t{value}"


YT = "# Netscape HTTP Cookie File\n" + L(".youtube.com", "SID", "YT_SECRET_1") + "\n" + L(".youtube.com", "HSID", "YT_SECRET_2", ho=True) + "\n"
XX = L(".x.com", "auth_token", "X_SECRET_1") + "\n" + L(".twitter.com", "ct0", "X_SECRET_2") + "\n"


def job(c, jid):
    return next(j for j in c.get("/api/jobs").json["jobs"] if j["id"] == jid)


def wait(c, jid, want, t=10):
    end = time.time() + t
    j = None
    while time.time() < end:
        j = job(c, jid)
        if j["status"] in want:
            return j
        time.sleep(0.03)
    raise AssertionError(f"timeout waiting {want}, last={j}")


def restart():
    """يحاكي إغلاق الخادم/التطبيق وتشغيله من جديد: كل الحالة تُقرأ من القرص."""
    server.JOBS.clear()
    server.load_state()
    server.SETTINGS["download_dir"] = tmp + "/dl"


class U(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        server.load_state()
        server.SETTINGS["download_dir"] = tmp + "/dl"
        server.STATE["token"] = None
        server.has_network = lambda: True
        cls.c = server.app.test_client()

    def setUp(self):
        fake_yt_dlp.reset()
        self.c.delete("/api/cookies")
        self.c.post("/api/settings", json={"cookies_enabled": True, "max_retries": 5, "auto_resume": True})

    def imp(self, text, **kw):
        return self.c.post("/api/cookies", json={"text": text} | kw)

    def dl(self, url, opt="v:720"):
        self.c.get("/api/info", query_string={"url": url})
        return self.c.post("/api/download", json={"url": url, "option": opt})

    # ───────────────────────── Cookies ─────────────────────────
    def test_c01_import_valid_splits_per_site(self):
        r = self.imp(YT + XX)
        self.assertEqual(r.status_code, 201, r.json)
        self.assertEqual(sorted(r.json["sites"]), ["x.com", "youtube.com"])
        items = self.c.get("/api/cookies").json["items"]
        self.assertEqual({i["site"] for i in items}, {"youtube.com", "x.com"})
        self.assertTrue(all(i["state"] == "valid" and i["enabled"] for i in items))
        self.assertEqual(next(i for i in items if i["site"] == "x.com")["count"], 2)   # twitter.com دُمج مع x.com

    def test_c02_reject_invalid_empty_garbage(self):
        for bad in ("", "   \n", "hello this is not cookies", "# Netscape HTTP Cookie File\n# فقط تعليقات", ".a.com\tMAYBE\t/\tTRUE\t5\tn\tv"):
            r = self.imp(bad)
            self.assertEqual(r.status_code, 400, repr(bad))
        self.assertEqual(self.c.get("/api/cookies").json["items"], [])
        self.assertEqual(self.imp("x" * 1_100_000).status_code, 400)

    def test_c03_expired_detected(self):
        r = self.imp(L(".old.com", "s", "v", exp=NOW - 100))
        self.assertEqual(r.status_code, 201)
        it = self.c.get("/api/cookies").json["items"][0]
        self.assertEqual((it["state"], it["expired"]), ("expired", 1))
        fake_yt_dlp.reset()
        info = self.c.get("/api/info", query_string={"url": "https://www.old.com/v"}).json
        self.assertEqual(info["cookies"]["state"], "expired")
        self.assertIsNone(fake_yt_dlp.CALLS[-1]["cookiefile"])          # المنتهية لا تُمرَّر للمحرك

    def test_c04_cookies_only_reach_their_own_site(self):
        self.imp(YT + XX)
        for url, secret, other in (("https://www.youtube.com/watch?v=aaa1", "YT_SECRET", "X_SECRET"),
                                   ("https://x.com/u/status/222", "X_SECRET", "YT_SECRET"),
                                   ("https://twitter.com/u/status/333", "X_SECRET", "YT_SECRET"),
                                   ("https://youtu.be/bbb2", "YT_SECRET", "X_SECRET")):
            fake_yt_dlp.reset()
            self.c.get("/api/info", query_string={"url": url})
            sent = fake_yt_dlp.CALLS[-1]["cookies"]
            self.assertIsNotNone(sent, url)
            self.assertIn(secret, sent, url); self.assertNotIn(other, sent, url)
        fake_yt_dlp.reset()
        self.c.get("/api/info", query_string={"url": "https://vimeo.com/12345"})
        self.assertIsNone(fake_yt_dlp.CALLS[-1]["cookiefile"])           # موقع بلا ملف: لا شيء يُمرَّر
        self.assertFalse(any(os.path.exists(str(p)) for p in [fake_yt_dlp.CALLS[-1]["cookiefile"] or ""]))

    def test_c05_per_site_enable_disable_and_global_switch(self):
        self.imp(YT)
        cid = self.c.get("/api/cookies").json["items"][0]["id"]
        url = "https://www.youtube.com/watch?v=en1"
        self.assertEqual(self.c.post(f"/api/cookies/{cid}/toggle", json={"enabled": False}).json["enabled"], False)
        fake_yt_dlp.reset(); self.c.get("/api/info", query_string={"url": url})
        self.assertIsNone(fake_yt_dlp.CALLS[-1]["cookiefile"])
        self.assertEqual(self.c.get("/api/info", query_string={"url": url}).json["cookies"]["state"], "disabled")
        self.c.post(f"/api/cookies/{cid}/toggle", json={"enabled": True})
        url2 = "https://www.youtube.com/watch?v=en2"
        fake_yt_dlp.reset(); self.c.get("/api/info", query_string={"url": url2})
        self.assertIn("YT_SECRET_1", fake_yt_dlp.CALLS[-1]["cookies"])
        self.c.post("/api/cookies/enabled", json={"enabled": False})        # المفتاح العام
        url3 = "https://www.youtube.com/watch?v=en3"
        fake_yt_dlp.reset(); r = self.c.get("/api/info", query_string={"url": url3})
        self.assertIsNone(fake_yt_dlp.CALLS[-1]["cookiefile"]); self.assertEqual(r.json["cookies"]["state"], "off")

    def test_c06_authenticated_download_needs_cookies(self):
        url = "https://needlogin.example.com/v/1"
        r = self.c.get("/api/info", query_string={"url": url})
        self.assertEqual(r.status_code, 422); self.assertIn("Cookies", r.json["error"])
        self.imp(L(".example.com", "sessionid", "EX_SECRET"), source="manual")
        r = self.c.get("/api/info", query_string={"url": url})
        self.assertEqual(r.status_code, 200, r.json); self.assertEqual(r.json["cookies"]["state"], "used")
        jid = self.c.post("/api/download", json={"url": url, "option": "v:720"}).json["id"]
        j = wait(self.c, jid, {"done", "error"})
        self.assertEqual(j["status"], "done", j); self.assertEqual(j["cookie_state"], "used")
        self.assertIsNotNone(next(x for x in fake_yt_dlp.CALLS if x["download"])["cookiefile"])
        # ملف الكوكيز المؤقت لا يبقى على القرص بعد انتهاء التنزيل
        self.assertEqual(list(server.COOKIES.tmp.glob("*.txt")), [])

    def test_c07_multiple_accounts_same_site_switching(self):
        a = self.imp(L(".youtube.com", "SID", "ACC_A"), label="حساب A").json["added"][0]
        b = self.imp(L(".youtube.com", "SID", "ACC_B"), label="حساب B").json["added"][0]
        items = {i["id"]: i for i in self.c.get("/api/cookies").json["items"]}
        self.assertEqual((items[a]["enabled"], items[b]["enabled"]), (False, True))
        fake_yt_dlp.reset(); self.c.get("/api/info", query_string={"url": "https://www.youtube.com/watch?v=acc1"})
        self.assertIn("ACC_B", fake_yt_dlp.CALLS[-1]["cookies"]); self.assertNotIn("ACC_A", fake_yt_dlp.CALLS[-1]["cookies"])
        self.c.post(f"/api/cookies/{a}/toggle", json={"enabled": True})
        items = {i["id"]: i for i in self.c.get("/api/cookies").json["items"]}
        self.assertEqual((items[a]["enabled"], items[b]["enabled"]), (True, False))
        fake_yt_dlp.reset(); self.c.get("/api/info", query_string={"url": "https://www.youtube.com/watch?v=acc2"})
        self.assertIn("ACC_A", fake_yt_dlp.CALLS[-1]["cookies"]); self.assertNotIn("ACC_B", fake_yt_dlp.CALLS[-1]["cookies"])

    def test_c08_manual_header_and_url(self):
        r = self.c.post("/api/cookies", json={"mode": "manual", "url": "https://www.instagram.com/", "text": "sessionid=IG_SECRET; csrftoken=zzz", "label": "IG"})
        self.assertEqual(r.status_code, 201, r.json)
        self.assertEqual(self.c.post("/api/cookies", json={"mode": "manual", "url": "not a url", "text": "a=1"}).status_code, 400)
        self.assertEqual(self.c.post("/api/cookies", json={"mode": "manual", "url": "https://a.com", "text": ""}).status_code, 400)
        fake_yt_dlp.reset(); self.c.get("/api/info", query_string={"url": "https://www.instagram.com/reel/abc/"})
        self.assertIn("IG_SECRET", fake_yt_dlp.CALLS[-1]["cookies"])

    def test_c09_replace_rejects_other_site(self):
        cid = self.imp(YT).json["added"][0]
        self.assertEqual(self.c.post(f"/api/cookies/{cid}/replace", json={"text": XX}).status_code, 400)
        ok = self.c.post(f"/api/cookies/{cid}/replace", json={"text": L(".youtube.com", "SID", "NEW_SECRET")})
        self.assertEqual(ok.status_code, 200); self.assertEqual(ok.json["count"], 1)
        fake_yt_dlp.reset(); self.c.get("/api/info", query_string={"url": "https://www.youtube.com/watch?v=rep1"})
        self.assertIn("NEW_SECRET", fake_yt_dlp.CALLS[-1]["cookies"])

    def test_c10_values_never_exposed_by_list_or_details(self):
        self.imp(YT + XX)
        items = self.c.get("/api/cookies").json["items"]
        blob = json.dumps(items) + json.dumps([self.c.get(f"/api/cookies/{i['id']}").json for i in items]) + self.c.get("/api/jobs").get_data(as_text=True)
        for s in ("YT_SECRET", "X_SECRET"):
            self.assertNotIn(s, blob)
        d = self.c.get(f"/api/cookies/{items[0]['id']}").json
        self.assertIn("names", d)                                   # الأسماء فقط
        self.assertEqual(self.c.get("/api/cookies/zzzzzzzzzzzz").status_code, 404)

    def test_c11_explicit_export_delete_one_and_all(self):
        ids = self.imp(YT + XX).json["added"]
        r = self.c.post("/api/cookies/export", json={"ids": [ids[0]]})
        self.assertEqual(r.status_code, 200)
        self.assertTrue(r.json["text"].startswith("# Netscape HTTP Cookie File"))
        self.assertEqual(self.c.post("/api/cookies/export", json={"ids": []}).status_code, 400)
        self.c.delete(f"/api/cookies/{ids[0]}")
        self.assertEqual(len(self.c.get("/api/cookies").json["items"]), 1)
        self.assertFalse((server.COOKIES.dir / f"{ids[0]}.txt").exists())
        self.c.delete("/api/cookies")
        self.assertEqual(self.c.get("/api/cookies").json["items"], [])
        self.assertEqual(list(server.COOKIES.dir.glob("*.txt")), [])

    def test_c12_files_are_private(self):
        cid = self.imp(YT).json["added"][0]
        mode = (server.COOKIES.dir / f"{cid}.txt").stat().st_mode & 0o777
        self.assertEqual(mode, 0o600)

    # ───────────────────────── الاستئناف ─────────────────────────
    def test_r01_network_cut_keeps_partial_and_resumes(self):
        url = "https://www.youtube.com/watch?v=flaky2"
        jid = self.dl(url).json["id"]
        seen_wait = None
        end = time.time() + 10
        while time.time() < end:
            j = job(self.c, jid)
            if j["status"] == "waiting" and j["partial"] > 0 and not seen_wait:
                seen_wait = j
            if j["status"] in ("done", "error"):
                break
            time.sleep(0.005)
        j = job(self.c, jid)
        self.assertEqual(j["status"], "done", j)
        self.assertEqual(j["progress"], 100.0)
        dl_calls = [x for x in fake_yt_dlp.CALLS if x["download"]]
        self.assertEqual(len(dl_calls), 3)                                  # فشلان + نجاح
        self.assertTrue(all(x["continuedl"] and x["overwrites"] is False for x in dl_calls))
        self.assertTrue(all(x["skip_unavailable_fragments"] is False for x in dl_calls))
        self.assertTrue(os.path.exists(os.path.join(tmp, "dl", j["filename"])))
        self.assertFalse(os.path.exists(os.path.join(tmp, "data", "tmp", jid)))   # المؤقت يُحذف بعد الاكتمال

    def test_r02_real_partial_is_reported_not_stale_percent(self):
        url = "https://www.youtube.com/watch?v=flaky3"
        server.core.delay_sec = lambda a, k: 0.4                            # نمهل لنلتقط حالة الانتظار
        try:
            jid = self.dl(url).json["id"]
            j = wait(self.c, jid, {"waiting"})
            self.assertGreater(j["partial"], 0); self.assertTrue(j["resumable"])
            self.assertEqual(j["fail_kind"], "NETWORK"); self.assertGreaterEqual(j["attempt"], 1)
            self.assertIn("إعادة المحاولة", j["note"]); self.assertIsNotNone(j["fail_hint"])
            self.assertEqual(j["downloaded"] <= j["partial"] or j["downloaded"] == 0, True)
        finally:
            server.core.delay_sec = lambda a, k: 0
        wait(self.c, jid, {"done"})

    def test_r03_bounded_retries_then_error_keeps_partial(self):
        self.c.post("/api/settings", json={"max_retries": 2})
        jid = self.dl("https://www.youtube.com/watch?v=flaky99").json["id"]
        j = wait(self.c, jid, {"error", "done"})
        self.assertEqual(j["status"], "error", j)
        self.assertEqual(j["fail_kind"], "NETWORK"); self.assertEqual(j["attempt"], 2)
        self.assertLessEqual(len([x for x in fake_yt_dlp.CALLS if x["download"]]), 4)       # لا حلقة لا نهائية
        self.assertGreater(j["partial"], 0)                                                  # الجزئي محفوظ
        self.assertIn("محاولات", j["error"])
        # إعادة يدوية تُكمل من الجزئي (قيمة العدّاد تُصفَّر)
        self.c.post("/api/settings", json={"max_retries": 5})
        server.core.delay_sec = lambda a, k: 0
        fake_yt_dlp.FAILS.clear(); fake_yt_dlp.FAILS["https://www.youtube.com/watch?v=flaky99"] = 0
        self.assertEqual(self.c.post(f"/api/jobs/{jid}/retry").status_code, 200)
        self.assertEqual(wait(self.c, jid, {"done", "error"})["status"], "done")

    def test_r04_auto_resume_off_means_no_auto_retry(self):
        self.c.post("/api/settings", json={"auto_resume": False})
        jid = self.dl("https://www.youtube.com/watch?v=flaky5").json["id"]
        j = wait(self.c, jid, {"error", "done", "waiting"})
        self.assertEqual(j["status"], "error", j); self.assertEqual(j["attempt"], 0)

    def test_r05_offline_waits_without_burning_attempts(self):
        server.has_network = lambda: False
        try:
            jid = self.dl("https://www.youtube.com/watch?v=flaky1").json["id"]
            j = wait(self.c, jid, {"waiting"})
            self.assertEqual(j["next_retry"], 0); self.assertIn("بانتظار عودة الاتصال", j["note"]); self.assertEqual(j["attempt"], 0)
            time.sleep(0.3)
            self.assertEqual(job(self.c, jid)["status"], "waiting")          # لا إعادة محاولة بلا شبكة
        finally:
            server.has_network = lambda: True
        server.network_back()                                                # «عاد الاتصال»
        self.assertEqual(wait(self.c, jid, {"done", "error"})["status"], "done")

    def test_r06_expired_direct_link_is_reanalysed_and_resumed(self):
        url = "https://www.youtube.com/watch?v=linkexp"
        jid = self.dl(url).json["id"]
        j = wait(self.c, jid, {"done", "error"})
        self.assertEqual(j["status"], "done", j)
        self.assertTrue(any(not x["download"] and x["url"] == url for x in fake_yt_dlp.CALLS[1:]))   # إعادة تحليل الأصل

    def test_r07_unsafe_resume_restarts_clean_with_reason(self):
        jid = self.dl("https://www.youtube.com/watch?v=norange").json["id"]
        j = wait(self.c, jid, {"done", "error"})
        self.assertEqual(j["status"], "done", j)
        self.assertGreaterEqual(j["restarts"], 1)
        self.assertIn("بأمان", j["restart_reason"])

    def test_r08_identity_change_does_not_append_to_old_part(self):
        url = "https://www.youtube.com/watch?v=linkexp-changed"
        self.c.get("/api/info", query_string={"url": url})
        orig = fake_yt_dlp.INFO["duration"]
        server.core.delay_sec = lambda a, k: 0.6
        try:
            jid = self.c.post("/api/download", json={"url": url, "option": "v:720"}).json["id"]
            wait(self.c, jid, {"waiting"})
            fake_yt_dlp.INFO["duration"] = orig + 500          # الملف على الخادم صار غير الذي بدأنا به
            j = wait(self.c, jid, {"done", "error"})
        finally:
            fake_yt_dlp.INFO["duration"] = orig
            server.core.delay_sec = lambda a, k: 0
        self.assertEqual(j["status"], "done", j)
        self.assertGreaterEqual(j["restarts"], 1); self.assertIn("تغيّر الملف", j["restart_reason"])

    def test_r09_permanent_errors_are_not_retried(self):
        jid = self.dl("https://www.youtube.com/watch?v=always403").json["id"]
        j = wait(self.c, jid, {"error", "waiting", "done"})
        self.assertEqual((j["status"], j["fail_kind"], j["attempt"]), ("error", "FORBIDDEN", 0))
        self.imp(YT)
        jid = self.dl("https://www.youtube.com/watch?v=always403b").json["id"]   # بملف Cookies لنفس الموقع → سبب الجلسة
        self.assertEqual(wait(self.c, jid, {"error"})["fail_kind"], "FORBIDDEN" if False else "COOKIES")

    def test_r10_dedupe_same_download(self):
        url = "https://www.youtube.com/watch?v=slow-dup"
        self.c.get("/api/info", query_string={"url": url})
        a = self.c.post("/api/download", json={"url": url, "option": "v:720"})
        b = self.c.post("/api/download", json={"url": url + "/", "option": "v:720"})
        c2 = self.c.post("/api/download", json={"url": url, "option": "a:m4a"})
        self.assertEqual((a.json["duplicate"], b.json["duplicate"], c2.json["duplicate"]), (False, True, False))
        self.assertEqual(a.json["id"], b.json["id"]); self.assertNotEqual(a.json["id"], c2.json["id"])
        wait(self.c, a.json["id"], {"done"}); wait(self.c, c2.json["id"], {"done"})
        again = self.c.post("/api/download", json={"url": url, "option": "v:720"})      # بعد الاكتمال يُسمح بتنزيل جديد
        self.assertFalse(again.json["duplicate"])
        wait(self.c, again.json["id"], {"done"})

    def test_r11_parallel_jobs_are_independent(self):
        self.c.post("/api/settings", json={"max_parallel": 3})
        ids = [self.dl(f"https://www.youtube.com/watch?v=par{i}" + ("flaky1" if i == 1 else "")).json["id"] for i in range(4)]
        for i in ids:
            self.assertEqual(wait(self.c, i, {"done", "error"}, 15)["status"], "done")
        self.assertEqual(len({os.path.join(tmp, "data", "tmp", i) for i in ids}), 4)             # مجلد مؤقت لكل مهمة
        self.c.post("/api/settings", json={"max_parallel": 2})

    def test_r12_restart_recovery_resumes_inflight_jobs_and_keeps_history(self):
        done_before = [j for j in self.c.get("/api/jobs").json["jobs"] if j["status"] == "done"]
        self.assertTrue(done_before)
        url = "https://www.youtube.com/watch?v=recover1"
        self.c.get("/api/info", query_string={"url": url})
        jid = self.c.post("/api/download", json={"url": url, "option": "v:720"}).json["id"]
        wait(self.c, jid, {"done"})
        # نحاكي قتل العملية أثناء التنزيل: الحالة المحفوظة downloading + جزئي على القرص
        server.JOBS[jid].update(status="downloading", progress=40.0, filename=None)
        os.makedirs(server.TMP / jid, exist_ok=True)
        (server.TMP / jid / "video.f137.mp4.part").write_bytes(b"\0" * 1000)
        server.save_jobs()
        restart()                                                            # = إعادة تشغيل الخادم/التطبيق
        j = server.JOBS[jid]
        self.assertEqual(j["status"], "queued"); self.assertIn("بعد إعادة تشغيل", j["note"])
        server.pump()
        self.assertEqual(wait(self.c, jid, {"done", "error"})["status"], "done")
        after = {j["id"] for j in self.c.get("/api/jobs").json["jobs"]}
        self.assertTrue({j["id"] for j in done_before} <= after)             # سجل التنزيلات لم يضِع

    def test_r13_recovery_respects_auto_resume_off(self):
        self.c.post("/api/settings", json={"auto_resume": False})
        try:
            server.JOBS["deadbeef0001"] = {"id": "deadbeef0001", "url": "https://a.com/v", "option": "v:720", "label": "x", "kind": "video",
                                           "title": "t", "thumbnail": "", "status": "downloading", "progress": 10.0, "created": time.time()}
            server.save_jobs(); restart()
            self.assertEqual(server.JOBS["deadbeef0001"]["status"], "paused")
        finally:
            self.c.post("/api/settings", json={"auto_resume": True})
            server.JOBS.pop("deadbeef0001", None)

    def test_r14_manual_pause_resume_cancel_waiting(self):
        server.core.delay_sec = lambda a, k: 30
        try:
            jid = self.dl("https://www.youtube.com/watch?v=flaky4").json["id"]
            wait(self.c, jid, {"waiting"})
            self.assertEqual(self.c.post(f"/api/jobs/{jid}/pause").status_code, 200)
            self.assertEqual(job(self.c, jid)["status"], "paused")
            server.core.delay_sec = lambda a, k: 0
            self.assertEqual(self.c.post(f"/api/jobs/{jid}/resume").status_code, 200)
            self.assertEqual(wait(self.c, jid, {"done", "waiting", "error"})["status"] in ("done", "waiting"), True)
            wait(self.c, jid, {"done"})
            # إلغاء مهمة منتظرة يمسح جزئيّها
            server.core.delay_sec = lambda a, k: 30
            fake_yt_dlp.FAILS.clear()
            j2 = self.dl("https://www.youtube.com/watch?v=flaky6").json["id"]
            wait(self.c, j2, {"waiting"})
            self.c.post(f"/api/jobs/{j2}/cancel")
            self.assertEqual(job(self.c, j2)["status"], "canceled")
            self.assertFalse((server.TMP / j2).exists())
        finally:
            server.core.delay_sec = lambda a, k: 0

    def test_r15_resume_all(self):
        self.c.post("/api/settings", json={"auto_resume": False})
        a = self.dl("https://www.youtube.com/watch?v=flaky7").json["id"]
        wait(self.c, a, {"error"})
        self.c.post("/api/settings", json={"auto_resume": True})
        fake_yt_dlp.FAILS.clear(); fake_yt_dlp.FAILS["https://www.youtube.com/watch?v=flaky7"] = 0
        r = self.c.post("/api/jobs/resume-all")
        self.assertGreaterEqual(r.json["count"], 1)
        self.assertEqual(wait(self.c, a, {"done", "error"})["status"], "done")

    # ───────────────────────── المشاركة والإعدادات ─────────────────────────
    def test_s01_links_endpoint_extracts_dedupes_and_names(self):
        r = self.c.post("/api/links", json={"text": "شاهد https://youtu.be/AAA111 و https://x.com/u/status/9. وأيضًا https://youtu.be/AAA111", "subject": "https://vimeo.com/55"})
        self.assertEqual([x["url"] for x in r.json["links"]], ["https://youtu.be/AAA111", "https://x.com/u/status/9", "https://vimeo.com/55"])
        self.assertEqual([x["site"] for x in r.json["links"]], ["YouTube", "X", "Vimeo"])
        self.assertEqual(self.c.post("/api/links", json={"text": "لا روابط هنا"}).json["links"], [])

    def test_s02_settings_new_keys_validated(self):
        r = self.c.post("/api/settings", json={"share_mode": "quick", "max_retries": 7, "auto_resume": False, "cookies_enabled": False}).json
        self.assertEqual((r["share_mode"], r["max_retries"], r["auto_resume"], r["cookies_enabled"]), ("quick", 7, False, False))
        r = self.c.post("/api/settings", json={"share_mode": "evil", "max_retries": 999}).json
        self.assertEqual((r["share_mode"], r["max_retries"]), ("quick", 7))
        self.c.post("/api/settings", json={"share_mode": "sheet", "max_retries": 5, "auto_resume": True, "cookies_enabled": True})

    def test_s03_info_has_site_name_and_cookie_state(self):
        r = self.c.get("/api/info", query_string={"url": "https://youtu.be/info1"}).json
        self.assertEqual(r["site_name"], "YouTube"); self.assertEqual(r["cookies"]["state"], "none")


if __name__ == "__main__":
    unittest.main(verbosity=2)
