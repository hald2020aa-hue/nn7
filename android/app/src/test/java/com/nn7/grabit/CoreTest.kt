package com.nn7.grabit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CookieFileTest {
    private val now = 1_800_000_000L
    private fun line(domain: String, sub: String, exp: Long, name: String, value: String, ho: Boolean = false) =
        (if (ho) "#HttpOnly_" else "") + "$domain\t$sub\t/\tTRUE\t$exp\t$name\t$value"

    @Test fun parsesValidNetscape() {
        val txt = "# Netscape HTTP Cookie File\n" + line(".youtube.com", "TRUE", now + 1000, "SID", "abc") + "\n" +
            line("x.com", "FALSE", 0, "auth_token", "t0k", ho = true) + "\n"
        val r = CookieFile.parse(txt)
        assertEquals(2, r.cookies.size)
        assertEquals(0, r.skipped)
        assertTrue(r.cookies[1].httpOnly)
        assertEquals(0L, r.cookies[1].expires)
    }

    @Test fun rejectsGarbageAndCountsSkipped() {
        val r = CookieFile.parse("hello world\nthis is not a cookie\n" + line(".a.com", "TRUE", 5, "n", "v"))
        assertEquals(1, r.cookies.size)
        assertEquals(2, r.skipped)
        assertEquals(1, r.firstBadLine)
        assertEquals(0, CookieFile.parse("").cookies.size)
        assertEquals(0, CookieFile.parse("# only comments\n# nothing").cookies.size)
    }

    @Test fun rejectsBadFields() {
        assertEquals(0, CookieFile.parse(".a.com\tMAYBE\t/\tTRUE\t5\tn\tv").cookies.size)
        assertEquals(0, CookieFile.parse(".a.com\tTRUE\t/\tTRUE\tabc\tn\tv").cookies.size)
        assertEquals(0, CookieFile.parse("bad domain!\tTRUE\t/\tTRUE\t5\tn\tv").cookies.size)
        assertEquals(0, CookieFile.parse(".a.com\tTRUE\t/\tTRUE\t5\t\tv").cookies.size)
    }

    @Test fun tooBigIsRejected() {
        val r = CookieFile.parse("x".repeat(CookieFile.MAX_BYTES + 1))
        assertTrue(r.tooBig)
    }

    @Test fun expiryDetection() {
        val r = CookieFile.parse(line(".a.com", "TRUE", now - 10, "old", "1") + "\n" + line(".a.com", "TRUE", now + 10, "new", "2") + "\n" + line(".a.com", "TRUE", 0, "sess", "3"))
        val st = CookieFile.stats(r.cookies, now)
        assertEquals(3, st.total); assertEquals(1, st.expired); assertEquals(now + 10, st.nextExpiry)
        assertEquals(2, CookieFile.filterFor(r.cookies, "www.a.com", now).size)
    }

    @Test fun domainMatchingIsStrict() {
        val c = CookieFile.parse(line(".youtube.com", "TRUE", 0, "SID", "x")).cookies[0]
        assertTrue(CookieFile.matches(c, "youtube.com"))
        assertTrue(CookieFile.matches(c, "www.youtube.com"))
        assertTrue(CookieFile.matches(c, "music.youtube.com"))
        assertFalse(CookieFile.matches(c, "notyoutube.com"))
        assertFalse(CookieFile.matches(c, "youtube.com.evil.com"))
        assertFalse(CookieFile.matches(c, "x.com"))
        val host = CookieFile.parse(line("login.site.com", "FALSE", 0, "a", "b")).cookies[0]
        // «FALSE» تُحوَّل إلى نطاق فرعي مسموح في صيغة yt-dlp/curl؛ لكن لا تتسرّب لنطاق شقيق
        assertFalse(CookieFile.matches(host, "other.site.com"))
    }

    @Test fun siteKeyAndCanonical() {
        assertEquals("youtube.com", CookieFile.siteKey("www.youtube.com"))
        assertEquals("bbc.co.uk", CookieFile.siteKey("news.bbc.co.uk"))
        assertEquals("x.com", CookieFile.canonical("twitter.com"))
        assertEquals("x.com", CookieFile.canonical("mobile.twitter.com"))
        assertEquals("youtube.com", CookieFile.canonical("youtu.be"))
        assertNotEquals(CookieFile.canonical("facebook.com"), CookieFile.canonical("instagram.com"))
    }

    @Test fun serializeRoundTrip() {
        val a = CookieFile.parse(line(".a.com", "TRUE", 99, "k", "v w") + "\n" + line("b.org", "FALSE", 0, "z", "1", true)).cookies
        val b = CookieFile.parse(CookieFile.serialize(a)).cookies
        assertEquals(a, b)
    }

    @Test fun headerStringBecomesSiteCookies() {
        val r = CookieFile.fromHeader("www.instagram.com", "Cookie: sessionid=abc; csrftoken=def; broken", 0)
        assertEquals(2, r.cookies.size); assertEquals(1, r.skipped)
        assertEquals(".instagram.com", r.cookies[0].domain)
        assertTrue(CookieFile.matches(r.cookies[0], "www.instagram.com"))
    }

    @Test fun differentSitesNeverShareACookieSet() {
        val all = CookieFile.parse(line(".youtube.com", "TRUE", 0, "a", "1") + "\n" + line(".x.com", "TRUE", 0, "b", "2") + "\n" + line(".twitter.com", "TRUE", 0, "c", "3")).cookies
        val grouped = all.groupBy { CookieFile.canonical(it.domain) }
        assertEquals(setOf("youtube.com", "x.com"), grouped.keys)
        assertEquals(2, grouped["x.com"]!!.size)
        assertTrue(grouped["youtube.com"]!!.none { it.domain.contains("x.com") })
    }
}

class FailureTest {
    @Test fun classifiesCommonErrors() {
        assertEquals(Fail.NETWORK, Failure.classify("ERROR: Unable to download webpage: <urlopen error [Errno -2] Name or service not known> Failed to resolve"))
        assertEquals(Fail.TIMEOUT, Failure.classify("ERROR: read operation timed out"))
        assertEquals(Fail.SERVER, Failure.classify("HTTP Error 503: Service Unavailable"))
        assertEquals(Fail.RATE_LIMIT, Failure.classify("HTTP Error 429: Too Many Requests"))
        assertEquals(Fail.FORBIDDEN, Failure.classify("HTTP Error 403: Forbidden"))
        assertEquals(Fail.COOKIES, Failure.classify("HTTP Error 403: Forbidden", usedCookies = true))
        assertEquals(Fail.COOKIES, Failure.classify("ERROR: Sign in to confirm you're not a bot"))
        assertEquals(Fail.LINK_EXPIRED, Failure.classify("HTTP Error 410: Gone"))
        assertEquals(Fail.NO_RESUME, Failure.classify("HTTP Error 416: Requested range not satisfiable"))
        assertEquals(Fail.CORRUPT, Failure.classify("Invalid data found when processing input"))
        assertEquals(Fail.STORAGE, Failure.classify("OSError: [Errno 28] No space left on device"))
        assertEquals(Fail.DRM, Failure.classify("ERROR: The media is DRM protected"))
        assertEquals(Fail.UNSUPPORTED, Failure.classify("ERROR: Unsupported URL: https://x"))
        assertEquals(Fail.OTHER, Failure.classify("something strange"))
    }

    @Test fun onlyTransientKindsRetry() {
        for (k in listOf(Fail.NETWORK, Fail.TIMEOUT, Fail.SERVER, Fail.RATE_LIMIT, Fail.LINK_EXPIRED)) assertTrue(Failure.shouldRetry(k, 1, 5))
        for (k in listOf(Fail.FORBIDDEN, Fail.COOKIES, Fail.STORAGE, Fail.DRM, Fail.UNSUPPORTED, Fail.OTHER)) assertFalse(Failure.shouldRetry(k, 1, 5))
    }

    @Test fun retriesAreBoundedNoInfiniteLoop() {
        assertTrue(Failure.shouldRetry(Fail.NETWORK, 5, 5))     // خمس إعادات مسموحة
        assertFalse(Failure.shouldRetry(Fail.NETWORK, 6, 5))
        assertFalse(Failure.shouldRetry(Fail.NETWORK, 1, 0))    // 0 = بلا إعادة تلقائية
    }

    @Test fun backoffGrowsAndIsCapped() {
        var prev = 0
        for (a in 1..6) { val d = Failure.delaySec(a, Fail.NETWORK); assertTrue(d >= prev); prev = d }
        assertEquals(120, Failure.delaySec(50, Fail.NETWORK))
        assertTrue(Failure.delaySec(50, Fail.RATE_LIMIT) <= 300)
    }

    @Test fun unsafeResumeKindsRestartClean() {
        assertTrue(Fail.NO_RESUME.restartClean); assertTrue(Fail.CORRUPT.restartClean)
        assertFalse(Fail.NETWORK.restartClean)
    }
}

class ShareTest {
    @Test fun extractsAndDedupes() {
        val u = Share.extractUrls(listOf("شاهد هذا https://youtu.be/abc123?si=1 رائع", "https://youtu.be/abc123?si=1", "https://x.com/a/status/1."))
        assertEquals(listOf("https://youtu.be/abc123?si=1", "https://x.com/a/status/1"), u)
    }

    @Test fun stripsTrailingPunctuationAndBrackets() {
        assertEquals("https://a.com/p", Share.clean("https://a.com/p)."))
        assertEquals("https://a.com/p_(x)", Share.clean("https://a.com/p_(x)"))
        assertEquals(listOf("https://a.com/p"), Share.extractUrls(listOf("(see https://a.com/p)")))
    }

    @Test fun ignoresInvalidHostsAndNulls() {
        assertTrue(Share.extractUrls(listOf(null, "no links here", "http://localhost/x", "https://-bad")).isEmpty())
    }

    @Test fun multipleLinksKeepOrder() {
        val u = Share.extractUrls(listOf("https://a.com/1 https://b.com/2\nhttps://c.com/3"))
        assertEquals(listOf("https://a.com/1", "https://b.com/2", "https://c.com/3"), u)
    }

    @Test fun siteNames() {
        assertEquals("YouTube", Share.siteName("https://youtu.be/x"))
        assertEquals("X", Share.siteName("https://twitter.com/a/status/1"))
        assertEquals("example.org", Share.siteName("https://www.example.org/v"))
    }
}
