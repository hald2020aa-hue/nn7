package com.nn7.grabit

import android.content.Context
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.thread
import kotlin.math.abs

/** خطأ يُعرض للمستخدم كما هو. */
class UserError(message: String, val code: Int = 422, val detail: String? = null) : Exception(message)

/**
 * غلاف yt-dlp/ffmpeg. نتعمّد استخدام الواجهة الأضيق (execute + JSON الخام) ونحلّل
 * مخرجات yt-dlp بأنفسنا، كي لا نرتبط بنماذج المكتبة الداخلية.
 */
object Engine {
    private val ready = CountDownLatch(1)
    @Volatile private var initError: String? = null
    private val infoCache = HashMap<String, Pair<Long, JSONObject>>()
    // تسمح العمليات العادية بالتوازي، لكنها تمنع تحديث المحرك من التداخل معها.
    private val operationLock = ReentrantReadWriteLock(true)
    private val metadataExecutionLock = Any() // يمنع تداخل طلبات yt-dlp التي تستخدم معرّف العملية الافتراضي.

    fun start(ctx: Context) {
        thread(name = "engine-init", isDaemon = true) {
            try {
                YoutubeDL.getInstance().init(ctx)
                FFmpeg.getInstance().init(ctx)
            } catch (e: Exception) {
                initError = e.message ?: e.toString()
            } finally {
                ready.countDown()
            }
            // لا نحدّث yt-dlp عند بدء التطبيق؛ تحديث المحرك هنا كان يؤخر أول رابط تتم مشاركته.
        }
    }

    val isReady: Boolean get() = ready.count == 0L && initError == null
    val error: String? get() = initError

    @Volatile var updating = false
    @Volatile private var versionCache: String? = null

    fun await() {
        if (!ready.await(180, TimeUnit.SECONDS))
            throw UserError("محرك التحميل ما زال قيد التهيئة، أعد المحاولة بعد لحظات", 503)
        initError?.let { throw UserError("تعذّرت تهيئة المحرك: $it", 500) }
    }

    private fun readLockOrThrow(): java.util.concurrent.locks.Lock {
        val lock = operationLock.readLock()
        if (!lock.tryLock())
            throw UserError("محرك التحميل قيد التحديث الآن. أعد المحاولة بعد انتهاء التحديث.", 503)
        return lock
    }

    // ───────── مساعدات JSON ─────────
    private fun JSONObject.str(k: String): String? = if (isNull(k)) null else optString(k).takeIf { it.isNotEmpty() }
    private fun JSONObject.num(k: String): Double? = if (isNull(k)) null else optDouble(k).takeIf { !it.isNaN() }
    private fun JSONObject.hasCodec(k: String): Boolean = str(k).let { it != null && it != "none" }

    private fun fsize(f: JSONObject, dur: Double): Long {
        (f.num("filesize") ?: f.num("filesize_approx"))?.let { if (it > 0) return it.toLong() }
        val tbr = f.num("tbr")
        return if (tbr != null && dur > 0) (tbr * 1000 / 8 * dur).toLong() else 0L
    }

    private val ansi = Regex("\u001B\\[[0-9;]*m")

    /** النص الخام للخطأ (يُعرض في «التفاصيل» ليسهل تشخيص المشكلة). */
    fun rawError(e: Throwable): String =
        (e.message ?: e.toString()).replace(ansi, "").trim().takeLast(1500)

    fun friendlyError(e: Throwable, usedCookies: Boolean = false): String {
        val msg = rawError(e).replace(Regex("^ERROR:\\s*"), "")
        val k = Failure.classify(msg, usedCookies)
        return if (k == Fail.OTHER) msg.take(240).ifEmpty { "حدث خطأ غير معروف" } else "${k.ar}. ${k.advice}"
    }

    private fun userError(e: Throwable, usedCookies: Boolean = false) = UserError(friendlyError(e, usedCookies), 422, rawError(e))

    private data class ExtractorAttempt(val client: String? = null, val generic: Boolean = false)

    private val youtubeClients = listOf(
        null,
        "youtube:player_client=android_vr",
        "youtube:player_client=tv",
        "youtube:player_client=web_safari,mweb",
    )

    private fun isYouTubeUrl(url: String): Boolean {
        val host = Share.host(url)?.removePrefix("www.") ?: return false
        return CookieFile.canonical(host) == "youtube.com" ||
            host == "youtube-nocookie.com" || host.endsWith(".youtube-nocookie.com")
    }

    private fun requiresAuthentication(e: Throwable): Boolean {
        val l = rawError(e).lowercase()
        return listOf(
            "sign in", "log in", "login required", "private video", "members-only", "members only",
            "requires authentication", "not a bot", "confirm you", "cookies", "age-restricted",
            "age restricted", "verify your age", "this video is available to",
        ).any { it in l }
    }

    /** بديل آمن للصفحات غير المعروفة: جرّب مستخرج HTML العام فقط عندما يفشل مستخرج الموقع. */
    private fun genericFallbackAllowed(e: Throwable): Boolean {
        if (requiresAuthentication(e)) return false
        val l = rawError(e).lowercase()
        return listOf(
            "unsupported url", "no video formats", "no formats", "no suitable extractor",
            "unable to extract", "failed to extract", "no video could be found",
            "no video found", "could not find a video",
        ).any { it in l }
    }

    /** بدائل YouTube خاصة به؛ المواقع الأخرى لا تُرسل لها إعدادات عملاء YouTube. */
    private fun attemptsFor(url: String): List<ExtractorAttempt> =
        if (isYouTubeUrl(url)) youtubeClients.map { ExtractorAttempt(client = it) }
        else listOf(ExtractorAttempt(), ExtractorAttempt(generic = true))

    private fun shouldTryNext(url: String, e: Throwable, attempt: Int): Boolean {
        if (requiresAuthentication(e)) return false
        if (isYouTubeUrl(url)) {
            val l = rawError(e).lowercase()
            val retryable = listOf(
                "403", "forbidden", "unable to download", "nsig", "n challenge",
                "requested format", "timed out", "no video formats",
            ).any { it in l }
            return retryable && attempt < youtubeClients.lastIndex
        }
        return attempt == 0 && genericFallbackAllowed(e)
    }

    private fun applyAttempt(req: YoutubeDLRequest, attempt: ExtractorAttempt) {
        attempt.client?.let { req.addOption("--extractor-args", it) }
        if (attempt.generic) req.addOption("--force-generic-extractor")
    }

    private fun runJson(url: String, vararg extra: String): JSONObject {
        val operation = readLockOrThrow()
        try {
            await()
            var last: Throwable? = null
            val ck = Cookies.prepare(url)      // ملف مؤقت لنفس موقع الرابط فقط، أو لا شيء
            try {
                for ((index, attempt) in attemptsFor(url).withIndex()) {
                    val req = YoutubeDLRequest(url)
                    req.addOption("--dump-single-json")
                    req.addOption("--no-warnings")
                    req.addOption("--no-playlist")
                    req.addOption("--socket-timeout", "20")
                    req.addOption("--retries", "3")
                    req.addOption("--extractor-retries", "3")
                    req.addOption("--retry-sleep", "extractor:exp=1:5")
                    ck.file?.let { req.addOption("--cookies", it.absolutePath) }
                    applyAttempt(req, attempt)
                    for (x in extra) req.addOption(x)
                    try {
                        val out = synchronized(metadataExecutionLock) { YoutubeDL.getInstance().execute(req).out }
                        val i = out.indexOf('{')
                        if (i < 0) throw UserError("لم يُرجع الموقع أي معلومات عن هذا الرابط")
                        return JSONObject(out.substring(i))
                    } catch (e: UserError) {
                        throw e
                    } catch (e: Exception) {
                        last = e
                        if (!shouldTryNext(url, e, index)) break
                    }
                }
            } finally {
                Cookies.cleanup(ck)
            }
            throw userError(last ?: RuntimeException("unknown"), ck.file != null)
        } finally {
            operation.unlock()
        }
    }

    // ───────── معلومات الرابط ─────────
    fun thumb(info: JSONObject): String {
        info.str("thumbnail")?.let { return it }
        info.optJSONArray("thumbnails")?.let { a ->
            for (i in a.length() - 1 downTo 0) a.optJSONObject(i)?.str("url")?.let { return it }
        }
        val id = info.str("id")
        if (id != null && (info.str("extractor_key") ?: "").lowercase().contains("youtube")) return "https://i.ytimg.com/vi/$id/mqdefault.jpg"
        return ""
    }

    private fun videoLabel(h: Int) = when {
        h <= 360 -> "سريع (${h}p)"
        h <= 480 -> "متوسطة (${h}p)"
        h <= 720 -> "جودة عالية (${h}p)"
        h <= 1080 -> "جودة كاملة HD (${h}p)"
        else -> "جودة فائقة (${h}p)"
    }

    private fun opt(id: String, kind: String, label: String, note: String, size: Long, primary: Boolean, merge: Boolean = false) =
        JSONObject().put("id", id).put("kind", kind).put("label", label).put("note", note)
            .put("size", size).put("primary", primary).put("merge", merge)

    fun buildOptions(info: JSONObject): JSONArray {
        val fmts = info.optJSONArray("formats") ?: JSONArray()
        val dur = info.num("duration") ?: 0.0
        val list = (0 until fmts.length()).mapNotNull { fmts.optJSONObject(it) }

        val audioOnly = list.filter { !it.hasCodec("vcodec") && it.hasCodec("acodec") }
        val bestAudio = audioOnly.maxByOrNull { it.num("abr") ?: it.num("tbr") ?: 0.0 }
        val bestAudioSize = bestAudio?.let { fsize(it, dur) } ?: 0L
        val m4a = audioOnly.filter { it.str("ext") == "m4a" }
        val m4aSize = m4a.maxByOrNull { it.num("abr") ?: 0.0 }?.let { fsize(it, dur) } ?: bestAudioSize

        val out = JSONArray()
        out.put(opt("a:m4a", "audio", "سريع (M4A)", "الأفضل للتشغيل على الهاتف", m4aSize, true))
        for ((br, label, note, primary) in listOf(
            Quad(128, "MP3 (128K)", "يدعم سماعات Bluetooth والهواتف", false),
            Quad(192, "MP3 كلاسيكي (192K)", "جودة ممتازة وحجم معقول", true),
            Quad(320, "MP3 (320K)", "أعلى جودة، حجم أكبر", false),
        )) {
            out.put(opt("a:mp3:$br", "audio", label, note, if (dur > 0) (br * 1000L / 8 * dur).toLong() else 0L, primary))
        }

        // الحجم والدمج لكل ارتفاع: نأخذ أكبر صيغة، وتُضاف حصة الصوت إن كانت الصيغة بلا صوت
        val sizeByH = HashMap<Int, Long>()
        val needsMerge = HashMap<Int, Boolean>()
        for (f in list) {
            val h = f.num("height")?.toInt() ?: continue
            if (!f.hasCodec("vcodec")) continue
            var size = fsize(f, dur)
            val videoOnly = !f.hasCodec("acodec")
            if (videoOnly) size += m4aSize
            if (size >= (sizeByH[h] ?: -1L)) {
                sizeByH[h] = size
                needsMerge[h] = videoOnly
            }
        }
        val heights = sizeByH.keys.filter { it >= 144 }.sorted()
        if (heights.isNotEmpty()) {
            val primary = setOf(360, 720).map { t -> heights.minByOrNull { abs(it - t) }!! }.toSet()
            for (h in heights) out.put(opt("v:$h", "video", videoLabel(h), "", sizeByH[h] ?: 0L, h in primary, needsMerge[h] ?: true))
        } else if (list.isNotEmpty()) {
            out.put(opt("v:best", "video", "أفضل جودة متاحة", "", 0L, true, true))
        }
        return out
    }

    private data class Quad(val a: Int, val b: String, val c: String, val d: Boolean)

    fun summarize(info: JSONObject, url: String): JSONObject {
        val o = JSONObject()
        o.put("url", url)
        o.put("title", info.str("title") ?: "بدون عنوان")
        o.put("thumbnail", thumb(info))
        o.put("duration", info.num("duration") ?: JSONObject.NULL)
        o.put("uploader", info.str("uploader") ?: info.str("channel") ?: "")
        o.put("site", info.str("extractor_key") ?: info.str("extractor") ?: "")
        o.put("id", info.str("id") ?: "")
        o.put("options", buildOptions(info))
        return o
    }

    fun info(url: String, fresh: Boolean = false): JSONObject {
        if (!fresh) synchronized(infoCache) {
            infoCache[url]?.let { if (System.currentTimeMillis() - it.first < 600_000) return it.second }
        }
        var raw = runJson(url, "--playlist-items", "1")
        raw.optJSONArray("entries")?.let { e ->
            raw = (0 until e.length()).mapNotNull { e.optJSONObject(it) }.firstOrNull() ?: raw
        }
        val data = summarize(raw, url)
        synchronized(infoCache) {
            infoCache[url] = System.currentTimeMillis() to data
            if (infoCache.size > 200) infoCache.remove(infoCache.keys.first())
        }
        return data
    }

    fun cachedInfo(url: String): JSONObject? = synchronized(infoCache) { infoCache[url]?.second }

    // ───────── البحث ─────────
    fun search(q: String, source: String): JSONArray {
        val prefix = when (source) { "youtube" -> "ytsearch"; "soundcloud" -> "scsearch"; else -> throw UserError("مصدر بحث غير مدعوم", 400) }
        val raw = runJson("${prefix}12:$q", "--flat-playlist")
        val entries = raw.optJSONArray("entries") ?: JSONArray()
        val out = JSONArray()
        for (i in 0 until entries.length()) {
            val e = entries.optJSONObject(i) ?: continue
            var url = e.str("webpage_url") ?: e.str("url") ?: ""
            if (!url.startsWith("http") && e.str("id") != null && source == "youtube") url = "https://www.youtube.com/watch?v=${e.str("id")}"
            if (!url.startsWith("http")) continue
            out.put(JSONObject().put("url", url).put("title", e.str("title") ?: "").put("thumbnail", thumb(e))
                .put("duration", e.num("duration") ?: JSONObject.NULL).put("uploader", e.str("uploader") ?: e.str("channel") ?: ""))
        }
        return out
    }

    // ───────── التنزيل ─────────
    private val optionRe = Regex("^(a:m4a|a:mp3:(128|192|320)|v:(\\d{3,4}|best))$")
    fun validOption(o: String) = optionRe.matches(o)

    private val speedRe = Regex("""at\s+([\d.]+)\s*([KMG]?)i?B/s""")
    private fun parseSpeed(line: String): Long {
        val m = speedRe.find(line) ?: return 0L
        val v = m.groupValues[1].toDoubleOrNull() ?: return 0L
        val mul = when (m.groupValues[2]) { "K" -> 1024.0; "M" -> 1048576.0; "G" -> 1073741824.0; else -> 1.0 }
        return (v * mul).toLong()
    }

    private val totalRe = Regex("""of\s+~?\s*([\d.]+)\s*([KMG]?)i?B""")
    /** حجم الملف الحالي كما يطبعه yt-dlp («of 55.60MiB» أو «of ~55.6MiB»)؛ null إن لم يظهر. */
    private fun parseTotal(line: String): Long? {
        val m = totalRe.find(line) ?: return null
        val v = m.groupValues[1].toDoubleOrNull() ?: return null
        val mul = when (m.groupValues[2]) { "K" -> 1024.0; "M" -> 1048576.0; "G" -> 1073741824.0; else -> 1.0 }
        return (v * mul).toLong().takeIf { it > 0 }
    }

    private val streamFileRe = Regex("""\.f\d+\.[A-Za-z0-9]+$""")

    /** يُنزّل إلى مجلد مؤقت ويُرجع الملف الناتج. لا يمسح المجلد: yt-dlp يستأنف الملفات الجزئية. */
    fun download(job: Job, tmp: File): File {
        val operation = readLockOrThrow()
        try {
            await()
            tmp.mkdirs()
            val expected = if (job.option.startsWith("v:") && job.merge) 2 else 1
            // ملفات الدفق المكتملة سابقًا (بلا .part) لا يعيد yt-dlp تنزيلها: نبدأ العدّ من بعدها
            val doneStreams = (tmp.listFiles() ?: emptyArray()).count { it.isFile && streamFileRe.containsMatchIn(it.name) }
            val ck = Cookies.prepare(job.url)
            job.cookieLabel = ck.label.ifEmpty { null }; job.cookieState = ck.state
            var last: Throwable? = null
            try {
                for ((attempt, strategy) in attemptsFor(job.url).withIndex()) {
                    if (job.stop) throw CancelledException()
                    if (attempt > 0) { job.progress = 0.0; job.downloaded = 0; job.note = "محاولة استخراج بديلة ($attempt)…" }
                    val req = buildRequest(job, tmp)
                    ck.file?.let { req.addOption("--cookies", it.absolutePath) }
                    applyAttempt(req, strategy)
                    var stream = if (attempt == 0) minOf(doneStreams, expected - 1) else 0
                    var lastPct = 0f
                    var firstCb = true
                    try {
                        YoutubeDL.getInstance().execute(req, job.id) { progress, eta, line ->
                            if (job.stop) return@execute
                            // الشريط يعود إلى الصفر عند بدء الملف الصوتي (الدفق الثاني)
                            if (progress + 30f < lastPct && stream + 1 < expected) stream++
                            lastPct = progress
                            val overall = (stream + progress / 100f) / expected
                            val pct = (minOf(0.99f, overall) * 100).toDouble().let { Math.round(it * 10) / 10.0 }
                            job.speed = parseSpeed(line)
                            parseTotal(line)?.let { t -> if (expected == 1) { job.total = t; job.totalExact = true } }
                            // استئناف حقيقي: إن بدأ yt-dlp بنسبة أقل بكثير مما كان محفوظًا فقد أعاد التنزيل من الصفر
                            if (firstCb) {
                                firstCb = false
                                if (job.resumeBytes > 0 && job.total > 0 && pct / 100.0 * job.total < job.resumeBytes * 0.8) {
                                    job.restarts++
                                    job.restartReason = "لم يقبل الخادم الاستئناف من نفس البايت فبدأ التنزيل من جديد"
                                    job.note = job.restartReason
                                }
                            }
                            job.progress = pct
                            if (job.total > 0) job.downloaded = (job.total * job.progress / 100.0).toLong()
                            job.eta = if (eta >= 0) eta else null
                            if (job.note != job.restartReason) job.note = null
                            Jobs.onProgress()
                        }
                        if (job.stop) throw CancelledException()
                        return findOutput(tmp)
                    } catch (e: CancelledException) {
                        throw e
                    } catch (e: Exception) {
                        if (job.stop) throw CancelledException()
                        last = e
                        val kind = Failure.classify(rawError(e), ck.file != null)
                        // أعطال الشبكة/الخادم/التخزين: لا نبدّل العميل ولا نمسح الجزئي؛ سياسة إعادة المحاولة في Jobs
                        if (kind in setOf(Fail.NETWORK, Fail.TIMEOUT, Fail.SERVER, Fail.RATE_LIMIT, Fail.STORAGE, Fail.NO_RESUME, Fail.CORRUPT, Fail.DRM)) break
                        if (!shouldTryNext(job.url, e, attempt)) break
                        tmp.listFiles()?.forEach { it.deleteRecursively() }   // رابط/عميل مختلف = لا نُكمل فوق جزئي قد لا يطابقه
                        job.restarts++; job.restartReason = "تغيّر مصدر الملف فبدأ التنزيل من جديد بأمان"
                        job.resumeBytes = 0
                    }
                }
            } finally {
                Cookies.cleanup(ck)
            }
            throw userError(last ?: RuntimeException("unknown"), ck.file != null)
        } finally {
            operation.unlock()
        }
    }

    private fun buildRequest(job: Job, tmp: File): YoutubeDLRequest {
        val req = YoutubeDLRequest(job.url)
        req.addOption("--no-playlist")
        req.addOption("--no-warnings")
        req.addOption("--newline")
        req.addOption("--no-mtime")
        req.addOption("--embed-metadata")
        req.addOption("--concurrent-fragments", "4")
        req.addOption("--socket-timeout", "20")
        // استئناف وإعادة محاولة داخل العملية (المحاولات الأطول وبتأخير تصاعدي تتولاها Jobs)
        req.addOption("--continue")
        req.addOption("--no-overwrites")
        req.addOption("--retries", "6")
        req.addOption("--extractor-retries", "3")
        req.addOption("--retry-sleep", "extractor:exp=1:5")
        req.addOption("--fragment-retries", "6")
        req.addOption("--file-access-retries", "3")
        req.addOption("--retry-sleep", "http:exp=1:20")
        req.addOption("--retry-sleep", "fragment:exp=1:20")
        req.addOption("--abort-on-unavailable-fragments")   // لا ملف ناقص بصمت: يفشل ثم يُستأنف
        if (Prefs.limitKbps > 0) req.addOption("--limit-rate", "${Prefs.limitKbps}K")
        req.addOption("-o", File(tmp, "%(title).100B [%(id).20B].%(ext)s").absolutePath)
        val p = job.option.split(":")
        if (p[0] == "a") {
            req.addOption("-f", if (p[1] == "m4a") "bestaudio[ext=m4a]/bestaudio/best" else "bestaudio/best")
            req.addOption("-x")
            req.addOption("--audio-format", p[1])
            if (p[1] == "mp3") req.addOption("--audio-quality", "${p[2]}K")
        } else {
            val h = p[1]
            req.addOption("-f", if (h == "best") "bv*+ba/b" else "bv*[height<=$h][ext=mp4]+ba[ext=m4a]/bv*[height<=$h]+ba/b[height<=$h]/b")
            req.addOption("--merge-output-format", "mp4")
        }
        return req
    }

    private fun findOutput(tmp: File): File {
        val ok = setOf("mp4", "mkv", "webm", "mov", "m4v", "mp3", "m4a", "aac", "opus", "ogg", "wav", "flac", "weba")
        return tmp.listFiles()
            ?.filter { it.isFile && it.extension.lowercase() in ok && !Regex("""\.f\d+\.""").containsMatchIn(it.name) }
            ?.maxByOrNull { it.length() }
            ?: throw UserError("لم يُعثر على الملف الناتج")
    }

    /** قراءة الإصدار؛ لا ننتظر إذا كان تحديث المحرك جارياً. */
    private fun versionUnlocked(): String {
        versionCache?.let { return it }
        if (!isReady) return ""
        return try {
            val req = YoutubeDLRequest(emptyList<String>())
            req.addOption("--version")
            YoutubeDL.getInstance().execute(req).out.trim().lineSequence().lastOrNull().orEmpty().also { versionCache = it }
        } catch (_: Exception) { "" }
    }

    fun version(): String {
        val lock = operationLock.readLock()
        if (!lock.tryLock()) return versionCache.orEmpty()
        return try { versionUnlocked() } finally { lock.unlock() }
    }

    /** التحديث يدوي فقط، ولا يبدأ إذا كان تحليل رابط أو تنزيل يستخدم المحرك. */
    @Synchronized
    fun update(): String {
        await()
        val operation = operationLock.writeLock()
        if (!operation.tryLock())
            throw UserError("لا يمكن تحديث المحرك أثناء تحليل رابط أو تنفيذ تنزيل. أوقف العمليات الجارية ثم أعد المحاولة.", 409)

        updating = true
        try {
            val before = versionUnlocked()
            try {
                YoutubeDL.getInstance().updateYoutubeDL(App.instance)
            } catch (e: Exception) {
                throw UserError("تعذّر التحديث: " + friendlyError(e), 422, rawError(e))
            }
            versionCache = null
            val after = versionUnlocked()
            Prefs.lastEngineUpdate = System.currentTimeMillis()
            return if (after.isNotEmpty() && after != before) "تم التحديث إلى $after" else "المحرك محدّث بالفعل ($after)"
        } finally {
            updating = false
            versionCache = null
            operation.unlock()
        }
    }

    fun cancel(jobId: String) {
        try { YoutubeDL.getInstance().destroyProcessById(jobId) } catch (_: Exception) {}
    }
}

class CancelledException : Exception("canceled")
