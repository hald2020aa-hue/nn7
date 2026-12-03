"""اختبارات المنطق الخالص (نفس متجهات JUnit في CoreTest.kt) — بلا شبكة ولا Flask."""
import os, sys, unittest
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import sss_core as c

NOW = 1_800_000_000


def line(domain, sub, exp, name, value, ho=False):
    return ("#HttpOnly_" if ho else "") + f"{domain}\t{sub}\t/\tTRUE\t{exp}\t{name}\t{value}"


class Cookies(unittest.TestCase):
    def test_valid(self):
        r = c.parse("# Netscape HTTP Cookie File\n" + line(".youtube.com", "TRUE", NOW + 1000, "SID", "abc") + "\n" +
                    line("x.com", "FALSE", 0, "auth_token", "t0k", True) + "\n")
        self.assertEqual(len(r.cookies), 2); self.assertEqual(r.skipped, 0)
        self.assertTrue(r.cookies[1].http_only); self.assertEqual(r.cookies[1].expires, 0)

    def test_garbage(self):
        r = c.parse("hello world\nthis is not a cookie\n" + line(".a.com", "TRUE", 5, "n", "v"))
        self.assertEqual((len(r.cookies), r.skipped, r.first_bad), (1, 2, 1))
        self.assertEqual(c.parse("").cookies, []); self.assertEqual(c.parse("# c\n# d").cookies, [])

    def test_bad_fields(self):
        for bad in (".a.com\tMAYBE\t/\tTRUE\t5\tn\tv", ".a.com\tTRUE\t/\tTRUE\tabc\tn\tv",
                    "bad domain!\tTRUE\t/\tTRUE\t5\tn\tv", ".a.com\tTRUE\t/\tTRUE\t5\t\tv"):
            self.assertEqual(c.parse(bad).cookies, [], bad)

    def test_too_big(self):
        self.assertTrue(c.parse("x" * (c.MAX_BYTES + 1)).too_big)

    def test_expiry(self):
        r = c.parse(line(".a.com", "TRUE", NOW - 10, "old", "1") + "\n" + line(".a.com", "TRUE", NOW + 10, "new", "2") + "\n" +
                    line(".a.com", "TRUE", 0, "sess", "3"))
        st = c.stats(r.cookies, NOW)
        self.assertEqual((st["total"], st["expired"], st["next_expiry"]), (3, 1, NOW + 10))

    def test_matching_is_strict(self):
        k = c.parse(line(".youtube.com", "TRUE", 0, "SID", "x")).cookies[0]
        for h in ("youtube.com", "www.youtube.com", "music.youtube.com"):
            self.assertTrue(c.matches(k, h), h)
        for h in ("notyoutube.com", "youtube.com.evil.com", "x.com"):
            self.assertFalse(c.matches(k, h), h)

    def test_site_key(self):
        self.assertEqual(c.site_key("www.youtube.com"), "youtube.com")
        self.assertEqual(c.site_key("news.bbc.co.uk"), "bbc.co.uk")
        self.assertEqual(c.canonical("twitter.com"), "x.com"); self.assertEqual(c.canonical("youtu.be"), "youtube.com")
        self.assertNotEqual(c.canonical("facebook.com"), c.canonical("instagram.com"))

    def test_roundtrip(self):
        a = c.parse(line(".a.com", "TRUE", 99, "k", "v w") + "\n" + line("b.org", "FALSE", 0, "z", "1", True)).cookies
        self.assertEqual(c.parse(c.serialize(a)).cookies, a)

    def test_header(self):
        r = c.from_header("www.instagram.com", "Cookie: sessionid=abc; csrftoken=def; broken")
        self.assertEqual((len(r.cookies), r.skipped), (2, 1)); self.assertEqual(r.cookies[0].domain, ".instagram.com")


class Failure(unittest.TestCase):
    def test_classify(self):
        F = c.Fail
        cases = [("ERROR: Unable to download webpage: <urlopen error [Errno -2] Name or service not known> Failed to resolve", F.NETWORK),
                 ("ERROR: read operation timed out", F.TIMEOUT), ("HTTP Error 503: Service Unavailable", F.SERVER),
                 ("HTTP Error 429: Too Many Requests", F.RATE_LIMIT), ("HTTP Error 403: Forbidden", F.FORBIDDEN),
                 ("ERROR: Sign in to confirm you're not a bot", F.COOKIES), ("HTTP Error 410: Gone", F.LINK_EXPIRED),
                 ("HTTP Error 416: Requested range not satisfiable", F.NO_RESUME),
                 ("Invalid data found when processing input", F.CORRUPT), ("OSError: [Errno 28] No space left on device", F.STORAGE),
                 ("ERROR: The media is DRM protected", F.DRM), ("ERROR: Unsupported URL: https://x", F.UNSUPPORTED),
                 ("something strange", F.OTHER)]
        for raw, want in cases:
            self.assertEqual(c.classify(raw), want, raw)
        self.assertEqual(c.classify("HTTP Error 403: Forbidden", True), F.COOKIES)

    def test_retry_policy(self):
        F = c.Fail
        for k in (F.NETWORK, F.TIMEOUT, F.SERVER, F.RATE_LIMIT, F.LINK_EXPIRED):
            self.assertTrue(c.should_retry(k, 1, 5))
        for k in (F.FORBIDDEN, F.COOKIES, F.STORAGE, F.DRM, F.UNSUPPORTED, F.OTHER):
            self.assertFalse(c.should_retry(k, 1, 5))
        self.assertTrue(c.should_retry(F.NETWORK, 5, 5)); self.assertFalse(c.should_retry(F.NETWORK, 6, 5))
        self.assertFalse(c.should_retry(F.NETWORK, 1, 0))

    def test_backoff(self):
        prev = 0
        for a in range(1, 7):
            d = c.delay_sec(a, c.Fail.NETWORK); self.assertGreaterEqual(d, prev); prev = d
        self.assertEqual(c.delay_sec(50, c.Fail.NETWORK), 120)
        self.assertLessEqual(c.delay_sec(50, c.Fail.RATE_LIMIT), 300)
        self.assertTrue(c.Fail.NO_RESUME.restart_clean and c.Fail.CORRUPT.restart_clean and not c.Fail.NETWORK.restart_clean)


class Share(unittest.TestCase):
    def test_extract_dedupe(self):
        self.assertEqual(c.extract_urls(["شاهد هذا https://youtu.be/abc123?si=1 رائع", "https://youtu.be/abc123?si=1", "https://x.com/a/status/1."]),
                         ["https://youtu.be/abc123?si=1", "https://x.com/a/status/1"])

    def test_case_sensitive_path(self):
        self.assertEqual(len(c.extract_urls(["https://youtu.be/AbC https://YOUTU.BE/abc"])), 2)
        self.assertEqual(len(c.extract_urls(["https://youtu.be/AbC https://YOUTU.BE/AbC/"])), 1)

    def test_punctuation(self):
        self.assertEqual(c.clean_link("https://a.com/p)."), "https://a.com/p")
        self.assertEqual(c.clean_link("https://a.com/p_(x)"), "https://a.com/p_(x)")

    def test_invalid(self):
        self.assertEqual(c.extract_urls([None, "no links", "http://localhost/x", "https://-bad"]), [])

    def test_multi_and_names(self):
        self.assertEqual(c.extract_urls(["https://a.com/1 https://b.com/2\nhttps://c.com/3"]),
                         ["https://a.com/1", "https://b.com/2", "https://c.com/3"])
        self.assertEqual((c.site_name("https://youtu.be/x"), c.site_name("https://twitter.com/a/status/1"),
                          c.site_name("https://www.example.org/v")), ("YouTube", "X", "example.org"))


if __name__ == "__main__":
    unittest.main()
