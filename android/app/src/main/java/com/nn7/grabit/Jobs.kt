package com.nn7.grabit

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread
import kotlin.math.abs

class Job(val id: String, val url: String, val option: String, @Volatile var label: String, val kind: String) {
    @Volatile var title: String = url
    @Volatile var thumbnail: String = ""
    // queued | downloading | processing | waiting (إعادة محاولة مجدولة) | paused | done | error | canceled
    @Volatile var status: String = "queued"
    @Volatile var progress: Double = 0.0
    @Volatile var speed: Long = 0
    @Volatile var eta: Long? = null
    @Volatile var filename: String? = null
    @Volatile var size: Long = 0
    @Volatile var error: String? = null
    @Volatile var created: Double = System.currentTimeMillis() / 1000.0
    @Volatile var cancel = false
    @Volatile var pause = false             // إيقاف مؤقت: نقتل العملية ونُبقي الملفات الجزئية
    @Volatile var started = false
    @Volatile var total: Long = 0           // الحجم الكلي (حقيقي إن أخبرنا yt-dlp به، وإلا تقديري)
    @Volatile var totalExact = false
    @Volatile var downloaded: Long = 0
    @Volatile var duration: Double = 0.0
    val stop: Boolean get() = cancel || pause
    @Volatile var merge = true
    @Volatile var note: String? = null     // مثل «بانتظار Wi-Fi»
    @Volatile var detail: String? = null   // النص الخام للخطأ

    // ── الاستئناف وإعادة المحاولة ──
    @Volatile var attempt = 0               // محاولات فاشلة متتالية دون تقدّم يُذكر
    @Volatile var failKind: String? = null  // اسم Fail
    @Volatile var nextRetry = 0L            // موعد إعادة المحاولة (ms)، 0 = عند عودة الاتصال
    @Volatile var site = ""
    @Volatile var cookieLabel: String? = null
    @Volatile var cookieState: String? = null
    @Volatile var srcId: String? = null     // هوية الملف الأصلي للتحقق قبل الاستئناف
    @Volatile var srcDuration = 0.0
    @Volatile var restarts = 0
    @Volatile var restartReason: String? = null
    @Volatile var resumeBytes = 0L          // بايتات موجودة فعلًا على القرص عند بدء المحاولة
    @Volatile var verify = false            // تحقق من هوية الملف قبل الاستئناف
    @Volatile var token = 0L

    fun toJson(partial: Long = 0L): JSONObject {
        val fk = failKind?.let { k -> Fail.values().firstOrNull { it.name == k } }
        return JSONObject()
            .put("id", id).put("url", url).put("option", option).put("label", label).put("kind", kind)
            .put("title", title).put("thumbnail", thumbnail).put("status", status).put("progress", progress)
            .put("speed", speed).put("eta", eta ?: JSONObject.NULL).put("filename", filename ?: JSONObject.NULL)
            .put("size", size).put("error", error ?: JSONObject.NULL).put("created", created)
            .put("note", note ?: JSONObject.NULL).put("detail", detail ?: JSONObject.NULL)
            .put("total", total).put("total_exact", totalExact).put("downloaded", downloaded).put("duration", duration)
            .put("attempt", attempt).put("max_retries", Prefs.maxRetries).put("next_retry", nextRetry)
            .put("fail_kind", failKind ?: JSONObject.NULL).put("fail_hint", fk?.advice ?: JSONObject.NULL)
            .put("site", site).put("cookie_label", cookieLabel ?: JSONObject.NULL).put("cookie_state", cookieState ?: JSONObject.NULL)
            .put("restarts", restarts).put("restart_reason", restartReason ?: JSONObject.NULL)
            .put("partial", partial).put("resumable", partial > 0 && status != "done" && status != "canceled")
    }
}

object Jobs {
    private val jobs = ConcurrentHashMap<String, Job>()
    private val lock = Any()
    private lateinit var db: Db
    private val main = Handler(Looper.getMainLooper())
    private var lastActive = -1
    private val live = setOf("queued", "downloading", "processing", "waiting", "paused")

    // ───────── التحميل والاستعادة ─────────
    fun load(ctx: Context) {
        db = Db(ctx)
        Cookies.init(ctx)
        migrateJson(ctx)
        for (j in db.all()) {
            // استعادة بعد إغلاق التطبيق/قتل النظام/إعادة التشغيل: نُعيد جدولة ما كان قيد العمل ليكمل من الملف الجزئي
            if (j.status in setOf("queued", "downloading", "processing", "waiting")) {
                if (Prefs.autoResume) {
                    j.status = "queued"; j.started = false; j.verify = true; j.speed = 0
                    j.note = "استُؤنف بعد إعادة تشغيل التطبيق"
                    j.downloaded = partialBytes(j.id)
                } else {
                    j.status = "paused"; j.note = "أُغلق التطبيق قبل الاكتمال — اضغط استئناف"
                }
            }
            jobs[j.id] = j
        }
        db.prune(200)
    }

    /** ترحيل مرة واحدة من jobs.json القديم إلى قاعدة البيانات. */
    private fun migrateJson(ctx: Context) {
        val f = File(ctx.filesDir, "jobs.json")
        if (!f.exists()) return
        try {
            if (db.count() == 0) {
                val a = JSONArray(f.readText())
                for (i in 0 until a.length()) {
                    val o = a.getJSONObject(i)
                    val j = Job(o.getString("id"), o.getString("url"), o.getString("option"), o.optString("label"), o.optString("kind"))
                    j.title = o.optString("title", j.url); j.thumbnail = o.optString("thumbnail"); j.status = o.optString("status")
                    j.progress = o.optDouble("progress", 0.0)
                    j.filename = if (o.isNull("filename")) null else o.optString("filename")
                    j.size = o.optLong("size"); j.created = o.optDouble("created", 0.0)
                    j.error = if (o.isNull("error")) null else o.optString("error")
                    j.detail = if (o.isNull("detail")) null else o.optString("detail")
                    j.total = o.optLong("total"); j.totalExact = o.optBoolean("total_exact")
                    j.downloaded = o.optLong("downloaded"); j.duration = o.optDouble("duration", 0.0)
                    db.upsert(j)
                }
            }
            f.renameTo(File(ctx.filesDir, "jobs.json.migrated"))
        } catch (_: Exception) {}
    }

    private fun save(j: Job) { db.upsert(j) }

    // ───────── الشبكة ─────────
    private fun cm() = App.instance.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    fun hasNetwork(): Boolean = try {
        val c = cm().getNetworkCapabilities(cm().activeNetwork)
        c != null && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    } catch (_: Exception) { true }

    private fun networkAllowed(): Boolean {
        if (!Prefs.wifiOnly) return true
        return try {
            cm().getNetworkCapabilities(cm().activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true
        } catch (_: Exception) { true }
    }

    /** مراقبة الشبكة: عند عودة الاتصال (أو التبديل بين Wi-Fi والبيانات) تُستأنف المهام المنتظرة فورًا. */
    fun start(ctx: Context) {
        try {
            cm().registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { main.postDelayed({ networkBack() }, 1500) }
                override fun onCapabilitiesChanged(network: Network, c: NetworkCapabilities) {
                    if (c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) main.postDelayed({ networkBack() }, 1500)
                }
            })
        } catch (_: Exception) {}
        pump()
    }

    fun networkBack() {
        if (!hasNetwork()) return
        var any = false
        for (j in jobs.values) if (j.status == "waiting" && (j.nextRetry == 0L || j.nextRetry - System.currentTimeMillis() > 15_000)) { wake(j); any = true }
        if (any || jobs.values.any { it.status == "queued" && !it.started }) pump()
    }

    // ───────── الاستعلام ─────────
    fun activeJobs(): List<Job> = jobs.values.filter { it.status == "downloading" || it.status == "processing" }
    fun queuedCount(): Int = jobs.values.count { it.status == "queued" || it.status == "waiting" }
    fun activeCount(): Int = activeJobs().size + queuedCount()

    private fun tmpDir(id: String) = File(App.instance.filesDir, "tmp/$id")

    fun partialBytes(id: String): Long =
        (tmpDir(id).listFiles() ?: emptyArray()).filter { it.isFile }.sumOf { it.length() }

    fun list(): JSONArray = JSONArray(jobs.values.sortedByDescending { it.created }.map {
        it.toJson(if (it.status == "done" || it.status == "canceled") 0L else partialBytes(it.id))
    })
    fun get(id: String): Job? = jobs[id]

    private fun key(url: String) = Share.dedupeKey(url.trim())

    /** مهمة غير منتهية لنفس الرابط والخيار: لا نُنشئ نسخة ثانية. */
    fun findActive(url: String, option: String): Job? =
        jobs.values.firstOrNull { it.option == option && key(it.url) == key(url) && it.status in live }

    fun add(url: String, option: String): Job {
        findActive(url, option)?.let { return it }
        val meta = Engine.cachedInfo(url)
        var label = option
        var merge = true
        var estimate = 0L
        meta?.optJSONArray("options")?.let { a ->
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                if (o.getString("id") == option) {
                    label = o.getString("label"); merge = o.optBoolean("merge", true); estimate = o.optLong("size")
                }
            }
        }
        val j = Job(UUID.randomUUID().toString().replace("-", "").take(12), url, option, label, if (option.startsWith("a:")) "audio" else "video")
        j.merge = merge
        j.total = estimate
        j.site = Share.siteName(url)
        meta?.let {
            j.title = it.optString("title", url); j.thumbnail = it.optString("thumbnail")
            j.duration = it.optDouble("duration", 0.0).let { d -> if (d.isNaN()) 0.0 else d }
            j.srcId = it.optString("id").ifEmpty { null }; j.srcDuration = j.duration
        }
        jobs[j.id] = j
        save(j)
        pump()
        return j
    }

    // ───────── أوامر المستخدم ─────────
    fun cancel(id: String) {
        val j = jobs[id] ?: return
        when (j.status) {
            "queued", "paused", "waiting" -> {
                j.token++
                j.status = "canceled"; j.started = true; j.pause = false; j.note = null; j.nextRetry = 0
                tmpDir(id).deleteRecursively()
                save(j); Notifier.dismiss(App.instance, id); notifyActive(); pump()
            }
            else -> { j.cancel = true; Engine.cancel(id) }
        }
    }

    /** إيقاف مؤقت: نُنهي عملية yt-dlp ونُبقي ملفات .part ليكمل منها «الاستئناف». */
    fun pause(id: String): Boolean {
        val j = jobs[id] ?: return false
        if (j.status == "queued" || j.status == "waiting") {
            j.token++
            j.status = "paused"; j.started = true; j.speed = 0; j.note = null; j.nextRetry = 0
            save(j); Notifier.jobEnded(App.instance, j); notifyActive(); return true
        }
        if (j.status != "downloading") return false
        j.pause = true; Engine.cancel(id)
        return true
    }

    /** استئناف يدوي (من مؤقت) أو «أعد المحاولة الآن» (من انتظار). */
    fun resume(id: String): Boolean {
        val j = jobs[id] ?: return false
        if (j.status == "waiting") { wake(j); pump(); return true }
        if (j.status != "paused") return false
        j.status = "queued"; j.pause = false; j.cancel = false; j.started = false; j.note = null; j.attempt = 0
        j.created = System.currentTimeMillis() / 1000.0
        save(j)
        pump()
        return true
    }

    fun retry(id: String): Boolean {
        val j = jobs[id] ?: return false
        if (j.status != "error" && j.status != "canceled") return false
        // الجزئي يبقى (ما لم يكن سبب الفشل يستلزم البدء من جديد: يُمسح ساعتها عند التصنيف)
        j.status = "queued"; j.error = null; j.detail = null; j.note = null; j.cancel = false; j.pause = false
        j.started = false; j.attempt = 0; j.verify = true
        j.downloaded = partialBytes(id)
        j.created = System.currentTimeMillis() / 1000.0
        save(j)
        pump()
        return true
    }

    /** استئناف كل المتوقفة/الفاشلة القابلة للاستئناف دفعة واحدة. */
    fun resumeAll(): Int {
        var n = 0
        for (j in jobs.values.toList()) {
            if (j.status == "paused" && resume(j.id)) n++
            else if (j.status == "error" && retry(j.id)) n++
        }
        return n
    }

    /** false = مهمة نشطة لا يمكن إزالتها. */
    fun remove(id: String): Boolean {
        val j = jobs[id] ?: return true
        if (j.status == "downloading" || j.status == "processing") return false
        j.token++
        jobs.remove(id); db.delete(id)
        tmpDir(id).deleteRecursively()
        Notifier.dismiss(App.instance, id)
        notifyActive()
        return true
    }

    // ───────── الجدولة ─────────
    fun pump() {
        synchronized(lock) {
            val running = jobs.values.count { it.status == "downloading" || it.status == "processing" }
            val waiting = jobs.values.filter { it.status == "queued" && !it.started }.sortedBy { it.created }
            val wifi = networkAllowed()
            val net = hasNetwork()
            val allowed = wifi && net
            for (w in waiting) {
                if (!allowed) w.note = if (!net) "بانتظار عودة الاتصال بالإنترنت…" else "بانتظار شبكة Wi-Fi…"
                else if (w.note?.startsWith("بانتظار") == true) w.note = null
            }
            if (!allowed && waiting.isNotEmpty()) main.postDelayed({ pump() }, 8000)   // أعد الفحص لاحقًا
            val next = if (allowed) waiting.take(maxOf(0, Prefs.maxParallel - running)) else emptyList()
            for (j in next) {
                j.started = true
                j.status = "downloading"
                j.cancel = false
                thread(name = "job-${j.id}", isDaemon = true) { run(j) }
            }
        }
        notifyActive()
    }

    private fun wake(j: Job) {
        if (j.status != "waiting") return
        j.token++
        j.status = "queued"; j.started = false; j.nextRetry = 0; j.note = null
        save(j)
    }

    private fun schedule(j: Job, kind: Fail) {
        val tok = ++j.token
        j.status = "waiting"; j.started = true
        if (!hasNetwork()) {
            j.nextRetry = 0
            j.note = "بانتظار عودة الاتصال بالإنترنت — سيُستأنف تلقائيًا"
            return
        }
        val d = Failure.delaySec(j.attempt, kind)
        j.nextRetry = System.currentTimeMillis() + d * 1000L
        j.note = "إعادة المحاولة بعد ${d}ث (${j.attempt}/${Prefs.maxRetries}) — ${kind.ar}"
        main.postDelayed({
            if (j.status == "waiting" && j.token == tok) { wake(j); pump() }
        }, d * 1000L)
    }

    // ───────── التنفيذ ─────────
    private fun mb(b: Long) = "${b / 1_000_000} MB"

    private fun checkStorage(j: Job, have: Long) {
        val free = try { StatFs(App.instance.filesDir.absolutePath).availableBytes } catch (_: Exception) { return }
        // مساحة للملف المؤقت ثم لنسخه إلى «التنزيلات»
        val need = if (j.total > 0) maxOf(0L, j.total - have) * 22 / 10 + 20_000_000L else 100_000_000L
        if (free < need) throw UserError("لا توجد مساحة كافية: المتاح ${mb(free)} والمطلوب ≈ ${mb(need)}", 507, "no space left on device")
    }

    private fun wipe(j: Job, tmp: File, reason: String) {
        tmp.deleteRecursively()
        j.restarts++; j.restartReason = reason
        j.downloaded = 0; j.progress = 0.0; j.resumeBytes = 0
    }

    /** قبل الاستئناف بعد انتهاء رابط/جلسة: نُعيد تحليل الرابط الأصلي ونتأكد أنه الملف نفسه. */
    private fun verifyIdentity(j: Job, tmp: File) {
        val fresh = Engine.info(j.url, fresh = true)
        if (j.title == j.url) j.title = fresh.optString("title", j.url)
        if (j.thumbnail.isEmpty()) j.thumbnail = fresh.optString("thumbnail")
        val id = fresh.optString("id").ifEmpty { null }
        val dur = fresh.optDouble("duration", 0.0).let { if (it.isNaN()) 0.0 else it }
        val changed = (j.srcId != null && id != null && id != j.srcId) ||
            (j.srcDuration > 0 && dur > 0 && abs(dur - j.srcDuration) > 2.0)
        if (changed) wipe(j, tmp, "تغيّر الملف الأصلي (المعرّف أو المدة) فلم يُلحَق بالجزء القديم وبدأ من جديد")
        if (j.srcId == null) j.srcId = id
        if (j.srcDuration == 0.0) j.srcDuration = dur
    }

    /** يجلب العنوان والصورة في الخلفية؛ لا نؤخر بدء تنزيل الملف بانتظار بيانات العرض. */
    private fun enrichMetadataAsync(j: Job) {
        thread(name = "meta-${j.id}", isDaemon = true) {
            try {
                val info = Engine.info(j.url)
                synchronized(lock) {
                    if (jobs[j.id] !== j || j.status == "canceled") return@thread
                    if (j.title == j.url) j.title = info.optString("title", j.url)
                    if (j.thumbnail.isEmpty()) j.thumbnail = info.optString("thumbnail")
                    if (j.duration <= 0.0) j.duration = info.optDouble("duration", 0.0).let { if (it.isNaN()) 0.0 else it }
                    val options = info.optJSONArray("options")
                    if (options != null) for (i in 0 until options.length()) {
                        val option = options.optJSONObject(i) ?: continue
                        if (option.optString("id") == j.option) {
                            j.label = option.optString("label", j.label)
                            break
                        }
                    }
                    save(j)
                }
                onProgress()
            } catch (_: Exception) {
                // بيانات العرض اختيارية؛ فشلها لا يوقف التنزيل.
            }
        }
    }

    private fun run(j: Job) {
        val tmp = tmpDir(j.id)
        try {
            j.site = Share.siteName(j.url)
            j.error = null; j.detail = null
            val have = partialBytes(j.id)
            j.resumeBytes = have
            j.downloaded = have
            // نسبة حقيقية من البايتات الموجودة على القرص، لا النسبة القديمة
            j.progress = if (have > 0 && j.total > 0) minOf(99.0, have * 100.0 / j.total) else 0.0
            if (have > 0) j.note = "استئناف من ${mb(have)} المحفوظة"
            checkStorage(j, have)
            val mustVerify = have > 0 && (j.verify || j.failKind in setOf(
                Fail.LINK_EXPIRED.name, Fail.FORBIDDEN.name, Fail.COOKIES.name, Fail.NO_RESUME.name, Fail.CORRUPT.name
            ))
            if (j.title == j.url && !mustVerify) enrichMetadataAsync(j)
            if (mustVerify) verifyIdentity(j, tmp)
            j.verify = false
            save(j)
            val out = Engine.download(j, tmp)
            j.status = "processing"; j.progress = 99.0; j.speed = 0; j.eta = null
            val saved = Media.export(App.instance, out)
            j.filename = saved
            j.size = out.length(); j.total = j.size; j.downloaded = j.size; j.totalExact = true
            j.progress = 100.0; j.status = "done"; j.failKind = null; j.attempt = 0; j.nextRetry = 0
        } catch (_: CancelledException) {
            if (j.pause && !j.cancel) { j.status = "paused"; j.error = null } else { j.status = "canceled"; j.error = null }
        } catch (e: UserError) {
            failed(j, tmp, e.detail ?: e.message ?: "", e.message)
        } catch (e: Exception) {
            if (j.stop) j.status = if (j.cancel) "canceled" else "paused"
            else failed(j, tmp, Engine.rawError(e), null)
        } finally {
            j.speed = 0; j.eta = null
            if (j.status == "done" || j.status == "canceled") j.note = null
            // عند الفشل نُبقي الملفات الجزئية ليستأنف yt-dlp منها عند إعادة المحاولة
            if (j.status == "done" || j.status == "canceled") tmp.deleteRecursively()
            save(j)
            Notifier.jobEnded(App.instance, j)
            pump()
        }
    }

    /** يصنّف الفشل ثم يقرّر: إعادة تلقائية بتأخير تصاعدي، أو بدء نظيف، أو خطأ نهائي مع السبب. */
    private fun failed(j: Job, tmp: File, raw: String, userMsg: String?) {
        val kind = Failure.classify(raw, j.cookieState == "used")
        j.failKind = kind.name
        j.detail = raw.take(1500)
        val gained = partialBytes(j.id) - j.resumeBytes
        if (gained > 262_144) j.attempt = 0            // تقدّم فعلي: لا تُحسب المحاولات السابقة

        if (kind.restartClean && j.restarts < 3) {
            wipe(j, tmp, "${kind.ar} — بدأ التنزيل من جديد بأمان")
            j.attempt++
            if (j.attempt <= maxOf(Prefs.maxRetries, 1)) { schedule(j, Fail.LINK_EXPIRED); return }
        }
        if (Prefs.autoResume && kind.transient) {
            // الانقطاع بلا شبكة لا يستهلك المحاولات: ننتظر عودة الاتصال
            val offline = (kind == Fail.NETWORK || kind == Fail.TIMEOUT) && !hasNetwork()
            if (offline) { schedule(j, kind); return }
            if (Failure.shouldRetry(kind, j.attempt + 1, Prefs.maxRetries)) { j.attempt++; schedule(j, kind); return }
        }
        j.status = "error"
        j.error = if (kind == Fail.OTHER) (userMsg ?: kind.ar) else "${kind.ar}. ${kind.advice}"
        j.note = null
        if (j.attempt > 0 && kind.transient) j.error = "${j.error} (بعد ${j.attempt} محاولات)"
    }

    private var lastNotify = 0L
    private var lastPersist = 0L

    /** يُحدّث إشعار التقدّم (بحد أقصى مرة في الثانية) ويحفظ التقدّم في القاعدة كل بضع ثوانٍ. */
    fun onProgress() {
        val now = System.currentTimeMillis()
        if (now - lastNotify < 1000) return
        lastNotify = now
        val active = jobs.values.filter { it.status == "downloading" || it.status == "processing" }
        if (active.isEmpty()) return
        if (now - lastPersist > 4000) { lastPersist = now; active.forEach { save(it) } }
        Notifier.progress(App.instance, active, queuedCount())
    }

    private fun notifyActive() {
        val n = jobs.values.count { it.status == "queued" || it.status == "downloading" || it.status == "processing" || it.status == "waiting" }
        if (n == lastActive) return
        lastActive = n
        main.post { KeepAliveService.update(App.instance, n) }
    }
}
