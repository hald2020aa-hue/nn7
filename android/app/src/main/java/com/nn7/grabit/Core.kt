package com.nn7.grabit

/*
 * منطق خالص (بلا اعتماد على Android) يمكن اختباره بـ JUnit على CI:
 *  - CookieFile : تحليل/تحقق/تسلسل ملفات Netscape وربطها بالنطاق
 *  - Failure    : تصنيف أخطاء yt-dlp وسياسة إعادة المحاولة
 *  - Share      : استخراج الروابط من نصوص المشاركة والتحقق منها
 * لا يوجد هنا أي تسجيل (Log) ولا طباعة: قيم Cookies لا تُكتب في أي سجل.
 */

// ═════════════════════════ Cookies ═════════════════════════

data class Ck(
    val domain: String, val sub: Boolean, val path: String, val secure: Boolean,
    val expires: Long, val name: String, val value: String, val httpOnly: Boolean,
) {
    /** expires=0 يعني كوكي جلسة (لا انتهاء محدد). */
    fun expired(nowSec: Long) = expires in 1..nowSec
}

class CkParse(val cookies: List<Ck>, val skipped: Int, val firstBadLine: Int, val tooBig: Boolean = false)

object CookieFile {
    const val MAX_BYTES = 1_000_000
    const val MAX_COOKIES = 5000
    const val HEADER = "# Netscape HTTP Cookie File"

    private val domainRe = Regex("^\\.?[A-Za-z0-9_-]+(\\.[A-Za-z0-9_-]+)*$")

    /** يحلّل نص ملف Netscape. الأسطر غير الصالحة تُتخطى وتُحصى (دون عرض محتواها). */
    fun parse(text: String): CkParse {
        if (text.length > MAX_BYTES) return CkParse(emptyList(), 0, -1, tooBig = true)
        val out = ArrayList<Ck>()
        var skipped = 0
        var firstBad = -1
        var n = 0
        for (raw in text.lineSequence()) {
            n++
            var line = raw.trimEnd('\r', '\n')
            if (line.isBlank()) continue
            var httpOnly = false
            if (line.startsWith("#HttpOnly_")) { httpOnly = true; line = line.removePrefix("#HttpOnly_") }
            else if (line.startsWith("#")) continue
            val p = line.split('\t')
            val ck = if (p.size >= 7) build(p, httpOnly) else null
            if (ck == null) { skipped++; if (firstBad < 0) firstBad = n; continue }
            out.add(ck)
            if (out.size > MAX_COOKIES) return CkParse(emptyList(), skipped, firstBad, tooBig = true)
        }
        return CkParse(out, skipped, firstBad)
    }

    private fun bool(s: String): Boolean? = when (s.trim().uppercase()) { "TRUE" -> true; "FALSE" -> false; else -> null }

    private fun build(p: List<String>, httpOnly: Boolean): Ck? {
        var domain = p[0].trim()
        if (!domainRe.matches(domain)) return null
        var sub = bool(p[1]) ?: return null
        val path = p[2].trim().ifEmpty { "/" }
        if (!path.startsWith("/")) return null
        val secure = bool(p[3]) ?: return null
        val exp = p[4].trim().toLongOrNull() ?: return null
        if (exp < 0) return null
        val name = p[5]
        if (name.isEmpty() || name.any { it.isISOControl() || it == ';' || it == '=' }) return null
        val value = p.drop(6).joinToString("\t")
        if (value.any { it == '\r' || it == '\n' || it == '\u0000' }) return null
        if (sub && !domain.startsWith(".")) domain = ".$domain"
        if (!sub && domain.startsWith(".")) sub = true
        return Ck(domain.lowercase(), sub, path, secure, exp, name, value, httpOnly)
    }

    fun serialize(cookies: List<Ck>): String {
        val sb = StringBuilder(HEADER).append('\n')
        for (c in cookies) {
            if (c.httpOnly) sb.append("#HttpOnly_")
            sb.append(c.domain).append('\t').append(if (c.sub) "TRUE" else "FALSE").append('\t').append(c.path).append('\t')
                .append(if (c.secure) "TRUE" else "FALSE").append('\t').append(c.expires).append('\t')
                .append(c.name).append('\t').append(c.value).append('\n')
        }
        return sb.toString()
    }

    /** ترويسة «Cookie: a=1; b=2» (مثل ما يعيده CookieManager) → كوكيات لنطاق الموقع. */
    fun fromHeader(host: String, header: String, expiresAt: Long): CkParse {
        val site = siteKey(host)
        val out = ArrayList<Ck>()
        var skipped = 0
        for (part in header.removePrefix("Cookie:").trim().split(';')) {
            val s = part.trim()
            if (s.isEmpty()) continue
            val i = s.indexOf('=')
            if (i <= 0) { skipped++; continue }
            val name = s.substring(0, i).trim()
            val value = s.substring(i + 1).trim()
            if (name.any { it.isISOControl() || it == ' ' } || value.any { it == '\r' || it == '\n' }) { skipped++; continue }
            out.add(Ck(".$site", true, "/", true, expiresAt, name, value, false))
        }
        return CkParse(out, skipped, if (skipped > 0) 1 else -1)
    }

    private val sld = setOf("co", "com", "org", "net", "gov", "edu", "ac", "or", "ne", "go")

    /** النطاق «الأساسي» (يقرّب Public Suffix List بقائمة صغيرة تكفي المواقع الشائعة). */
    fun siteKey(hostOrDomain: String): String {
        val h = hostOrDomain.trim().trimStart('.').trimEnd('.').lowercase()
        if (h.isEmpty() || h.contains(':') || h.matches(Regex("[0-9.]+"))) return h
        val l = h.split('.')
        if (l.size <= 2) return h
        val take = if (l.last().length == 2 && l[l.size - 2] in sld) 3 else 2
        return l.takeLast(take).joinToString(".")
    }

    private val aliases = mapOf(
        "twitter.com" to "x.com", "t.co" to "x.com", "youtu.be" to "youtube.com", "fb.watch" to "facebook.com",
        "fb.com" to "facebook.com", "instagr.am" to "instagram.com", "vm.tiktok.com" to "tiktok.com",
    )

    /** مفتاح الموقع بعد توحيد البدائل (twitter→x، youtu.be→youtube…). */
    fun canonical(hostOrDomain: String): String = siteKey(hostOrDomain).let { aliases[it] ?: it }

    /** هل يُرسَل كوكي بهذا النطاق إلى هذا المضيف؟ (قاعدة المتصفحات: تطابق تام، أو نطاق فرعي إن سُمح). */
    fun matches(c: Ck, host: String): Boolean {
        val d = c.domain.trimStart('.').lowercase()
        val h = host.trim().trimEnd('.').lowercase()
        return h == d || (c.sub && h.endsWith(".$d"))
    }

    fun filterFor(cookies: List<Ck>, host: String, nowSec: Long): List<Ck> =
        cookies.filter { matches(it, host) && !it.expired(nowSec) }

    class Stats(val total: Int, val expired: Int, val nextExpiry: Long, val domains: List<String>)

    fun stats(cookies: List<Ck>, nowSec: Long): Stats {
        val exp = cookies.count { it.expired(nowSec) }
        val next = cookies.map { it.expires }.filter { it > nowSec }.minOrNull() ?: 0L
        return Stats(cookies.size, exp, next, cookies.map { it.domain.trimStart('.') }.distinct().sorted())
    }
}

// ═════════════════════════ أخطاء التنزيل ═════════════════════════

enum class Fail(
    val ar: String,
    val transient: Boolean,        // يستحق إعادة محاولة تلقائية
    val restartClean: Boolean,     // الاستئناف غير آمن: ابدأ من جديد (مرة واحدة)
    val advice: String,
) {
    NETWORK("انقطع الاتصال بالإنترنت", true, false, "سيُستأنف التنزيل تلقائيًا عند عودة الاتصال"),
    TIMEOUT("انتهت مهلة الاتصال", true, false, "الشبكة بطيئة؛ ستُعاد المحاولة تلقائيًا"),
    SERVER("خطأ من خادم الموقع", true, false, "مشكلة مؤقتة عند الموقع؛ ستُعاد المحاولة"),
    RATE_LIMIT("الموقع يحدّ من الطلبات مؤقتًا", true, false, "ستُعاد المحاولة بعد فترة أطول"),
    LINK_EXPIRED("انتهت صلاحية رابط الملف المباشر", true, false, "يُعاد تحليل الرابط الأصلي ثم يُكمل التنزيل"),
    NO_RESUME("الخادم لا يدعم الاستئناف من نفس البايت", false, true, "سيبدأ التنزيل من جديد بأمان"),
    CORRUPT("الملف المؤقت تالف أو لم يعد مطابقًا", false, true, "سيُحذف الجزء المؤقت ويبدأ التنزيل من جديد"),
    FORBIDDEN("رفض الموقع الوصول (403)", false, false, "حدّث المحرك، أو أضف ملف Cookies لهذا الموقع"),
    COOKIES("المحتوى يتطلب تسجيل الدخول أو انتهت جلسة Cookies", false, false, "أضف أو حدّث ملف Cookies لهذا الموقع من الإعدادات"),
    STORAGE("لا توجد مساحة تخزين كافية", false, false, "حرّر مساحة ثم اضغط استئناف"),
    UNSUPPORTED("الرابط غير مدعوم أو لا يحتوي وسائط", false, false, "جرّب رابط الصفحة الأصلية للفيديو"),
    DRM("المحتوى محمي بـ DRM ولا يمكن تنزيله", false, false, "هذا النوع من المحتوى غير مدعوم"),
    FORMAT("الصيغة المطلوبة غير متاحة", false, false, "اختر جودة أخرى"),
    OTHER("فشل التنزيل", false, false, "راجع التفاصيل التقنية ثم أعد المحاولة"),
}

object Failure {
    private fun has(l: String, vararg k: String) = k.any { it in l }

    fun classify(raw: String, usedCookies: Boolean = false): Fail {
        val l = raw.lowercase()
        return when {
            has(l, "no space left", "enospc", "disk full", "not enough space", "insufficient storage") -> Fail.STORAGE
            has(l, "drm") && !has(l, "no drm") -> Fail.DRM
            has(l, "unsupported url") -> Fail.UNSUPPORTED
            has(l, "unable to resume", "http error 416", "range not satisfiable", "requested range", "does not support byte range") -> Fail.NO_RESUME
            has(l, "invalid data found", "moov atom not found", "corrupt", "unexpected end of", "malformed", "checksum mismatch", "file is truncated") -> Fail.CORRUPT
            has(l, "sign in", "log in", "login required", "private video", "members-only", "members only", "not a bot", "confirm you",
                "requires authentication", "cookies", "age-restricted", "age restricted", "verify your age", "this video is available to") -> Fail.COOKIES
            has(l, "http error 410", "link has expired", "url has expired", "signature expired", "token expired", "expired") &&
                !has(l, "cookie") -> Fail.LINK_EXPIRED
            has(l, "http error 429", "too many requests") -> Fail.RATE_LIMIT
            has(l, "http error 403", "forbidden") -> if (usedCookies) Fail.COOKIES else Fail.FORBIDDEN
            Regex("http error 5\\d\\d").containsMatchIn(l) || has(l, "bad gateway", "service unavailable", "gateway timeout", "internal server error") -> Fail.SERVER
            has(l, "timed out", "timeout", "read operation timed out") -> Fail.TIMEOUT
            has(l, "name resolution", "network is unreachable", "no address associated", "failed to resolve", "connection refused",
                "unable to connect", "remote end closed", "connection reset", "connection aborted", "temporary failure in name", "no route to host",
                "ssl:", "eof occurred", "incomplete read", "software caused connection abort", "unable to download") -> Fail.NETWORK
            has(l, "requested format is not available", "no video formats") -> Fail.FORMAT
            else -> Fail.OTHER
        }
    }

    /** تأخير تصاعدي (ثوانٍ) قبل المحاولة رقم attempt (تبدأ من 1). */
    fun delaySec(attempt: Int, kind: Fail): Int {
        if (kind == Fail.LINK_EXPIRED) return if (attempt <= 1) 1 else 5
        val steps = intArrayOf(4, 8, 16, 32, 64, 120)
        val base = steps[minOf(maxOf(attempt, 1) - 1, steps.size - 1)]
        return if (kind == Fail.RATE_LIMIT) minOf(base * 3, 300) else base
    }

    /** قرار نهائي: هل نعيد المحاولة تلقائيًا؟ attempt = رقم إعادة المحاولة القادمة (1 = الأولى). */
    fun shouldRetry(kind: Fail, attempt: Int, maxRetries: Int) = kind.transient && attempt <= maxRetries
}

// ═════════════════════════ المشاركة ═════════════════════════

object Share {
    private val urlRe = Regex("https?://[^\\s\"'<>‎‏]+", RegexOption.IGNORE_CASE)
    private val hostRe = Regex("^https?://([^/?#:@]+@)?([^/?#:]+)", RegexOption.IGNORE_CASE)
    private val validHost = Regex("^[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)+$")

    fun clean(raw: String): String {
        var u = raw.trim()
        while (u.isNotEmpty()) {
            val last = u.last()
            val drop = when {
                last in ".,;:!?»”’؟،؛" -> true
                last == ')' && u.count { it == '(' } < u.count { it == ')' } -> true
                last == ']' && u.count { it == '[' } < u.count { it == ']' } -> true
                last == '}' -> true
                else -> false
            }
            if (!drop) break
            u = u.dropLast(1)
        }
        return u
    }

    fun host(url: String): String? = hostRe.find(url)?.groupValues?.get(2)?.lowercase()

    fun isValid(url: String): Boolean {
        val h = host(url) ?: return false
        return validHost.matches(h) && url.length <= 2048
    }

    /** كل الروابط الصالحة بالترتيب دون تكرار (يتجاهل اختلاف حالة الأحرف في المضيف وشرطة النهاية). */
    fun extractUrls(texts: List<CharSequence?>, max: Int = 20): List<String> {
        val seen = HashSet<String>()
        val out = ArrayList<String>()
        for (t in texts) {
            if (t == null) continue
            for (m in urlRe.findAll(t)) {
                val u = clean(m.value)
                if (!isValid(u)) continue
                val key = dedupeKey(u)
                if (seen.add(key)) { out.add(u); if (out.size >= max) return out }
            }
        }
        return out
    }

    /** المضيف والمخطط غير حسّاسين لحالة الأحرف، أما المسار (مثل معرّف يوتيوب) فحسّاس. */
    fun dedupeKey(url: String): String {
        val k = url.trimEnd('/')
        val h = host(k) ?: return k
        val i = k.indexOf(h, ignoreCase = true)
        return k.substring(0, i).lowercase() + h + k.substring(i + h.length)
    }

    fun siteName(url: String): String {
        val h = host(url) ?: return ""
        return when (CookieFile.canonical(h)) {
            "youtube.com" -> "YouTube"; "x.com" -> "X"; "instagram.com" -> "Instagram"; "facebook.com" -> "Facebook"
            "tiktok.com" -> "TikTok"; "vimeo.com" -> "Vimeo"; "dailymotion.com" -> "Dailymotion"; "soundcloud.com" -> "SoundCloud"
            "twitch.tv" -> "Twitch"; "reddit.com" -> "Reddit"; "pinterest.com" -> "Pinterest"; "bilibili.com" -> "Bilibili"
            else -> h.removePrefix("www.")
        }
    }
}
