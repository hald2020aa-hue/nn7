package com.nn7.grabit

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

class Job(val id: String, val url: String, val option: String, var label: String, val kind: String) {
    @Volatile var title: String = url
    @Volatile var thumbnail: String = ""
    @Volatile var status: String = "queued"   // queued | downloading | processing | done | error | canceled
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

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("url", url).put("option", option).put("label", label).put("kind", kind)
        .put("title", title).put("thumbnail", thumbnail).put("status", status).put("progress", progress)
        .put("speed", speed).put("eta", eta ?: JSONObject.NULL).put("filename", filename ?: JSONObject.NULL)
        .put("size", size).put("error", error ?: JSONObject.NULL).put("created", created)
        .put("note", note ?: JSONObject.NULL).put("detail", detail ?: JSONObject.NULL)
        .put("total", total).put("total_exact", totalExact).put("downloaded", downloaded).put("duration", duration)
}

object Jobs {
    private val jobs = ConcurrentHashMap<String, Job>()
    private val lock = Any()
    private lateinit var file: File
    private val main = Handler(Looper.getMainLooper())
    private var lastActive = -1

    fun load(ctx: Context) {
        file = File(ctx.filesDir, "jobs.json")
        try {
            val a = JSONArray(file.readText())
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                val j = Job(o.getString("id"), o.getString("url"), o.getString("option"), o.optString("label"), o.optString("kind"))
                j.title = o.optString("title", j.url)
                j.thumbnail = o.optString("thumbnail")
                j.status = o.optString("status")
                j.progress = o.optDouble("progress", 0.0)
                j.filename = if (o.isNull("filename")) null else o.optString("filename")
                j.size = o.optLong("size")
                j.error = if (o.isNull("error")) null else o.optString("error")
                j.detail = if (o.isNull("detail")) null else o.optString("detail")
                j.created = o.optDouble("created", 0.0)
                j.total = o.optLong("total"); j.totalExact = o.optBoolean("total_exact")
                j.downloaded = o.optLong("downloaded"); j.duration = o.optDouble("duration", 0.0)
                j.started = true
                if (j.status in setOf("queued", "downloading", "processing")) {
                    j.status = "error"; j.error = "أُغلق التطبيق قبل اكتمال التنزيل"
                }
                jobs[j.id] = j
            }
        } catch (_: Exception) {}
    }

    private fun save() {
        try {
            val sorted = jobs.values.sortedBy { it.created }.takeLast(200)
            file.writeText(JSONArray(sorted.map { it.toJson() }).toString())
        } catch (_: Exception) {}
    }

    fun activeJobs(): List<Job> = jobs.values.filter { it.status == "downloading" || it.status == "processing" }
    fun queuedCount(): Int = jobs.values.count { it.status == "queued" }
    fun activeCount(): Int = activeJobs().size + queuedCount()

    fun list(): JSONArray = JSONArray(jobs.values.sortedByDescending { it.created }.map { it.toJson() })
    fun get(id: String): Job? = jobs[id]

    fun add(url: String, option: String): Job {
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
        meta?.let { j.title = it.optString("title", url); j.thumbnail = it.optString("thumbnail"); j.duration = it.optDouble("duration", 0.0).let { d -> if (d.isNaN()) 0.0 else d } }
        jobs[j.id] = j
        pump()
        return j
    }

    fun cancel(id: String) {
        val j = jobs[id] ?: return
        when (j.status) {
            "queued", "paused" -> {
                j.status = "canceled"; j.started = true; j.pause = false; j.note = null
                File(App.instance.filesDir, "tmp/$id").deleteRecursively()
                save(); Notifier.dismiss(App.instance, id); notifyActive(); pump()
            }
            else -> { j.cancel = true; Engine.cancel(id) }
        }
    }

    /** إيقاف مؤقت: نُنهي عملية yt-dlp ونُبقي ملفات .part ليكمل منها «الاستئناف». */
    fun pause(id: String): Boolean {
        val j = jobs[id] ?: return false
        if (j.status == "queued") { j.status = "paused"; j.started = true; j.speed = 0; save(); notifyActive(); return true }
        if (j.status != "downloading") return false
        j.pause = true; Engine.cancel(id)
        return true
    }

    fun resume(id: String): Boolean {
        val j = jobs[id] ?: return false
        if (j.status != "paused") return false
        j.status = "queued"; j.pause = false; j.cancel = false; j.started = false; j.note = null
        j.created = System.currentTimeMillis() / 1000.0
        pump()
        return true
    }

    fun retry(id: String): Boolean {
        val j = jobs[id] ?: return false
        if (j.status != "error" && j.status != "canceled") return false
        j.status = "queued"; j.progress = 0.0; j.downloaded = 0; j.error = null; j.detail = null; j.note = null; j.cancel = false; j.pause = false; j.started = false
        j.created = System.currentTimeMillis() / 1000.0
        pump()
        return true
    }

    /** false = مهمة نشطة لا يمكن إزالتها. */
    fun remove(id: String): Boolean {
        val j = jobs[id] ?: return true
        if (j.status == "downloading" || j.status == "processing") return false
        jobs.remove(id); save()
        File(App.instance.filesDir, "tmp/$id").deleteRecursively()
        Notifier.dismiss(App.instance, id)
        return true
    }

    private fun networkAllowed(): Boolean {
        if (!Prefs.wifiOnly) return true
        return try {
            val cm = App.instance.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true
        } catch (_: Exception) { true }
    }

    fun pump() {
        synchronized(lock) {
            val running = jobs.values.count { it.status == "downloading" || it.status == "processing" }
            val waiting = jobs.values.filter { it.status == "queued" && !it.started }.sortedBy { it.created }
            val allowed = networkAllowed()
            waiting.forEach { it.note = if (allowed) null else "بانتظار شبكة Wi-Fi…" }
            if (!allowed && waiting.isNotEmpty()) main.postDelayed({ pump() }, 8000)   // أعد الفحص لاحقًا
            val next = if (allowed) waiting.take(maxOf(0, Prefs.maxParallel - running)) else emptyList()
            for (j in next) {
                j.started = true
                j.status = "downloading"
                thread(name = "job-${j.id}", isDaemon = true) { run(j) }
            }
        }
        notifyActive()
    }

    private fun run(j: Job) {
        val tmp = File(App.instance.filesDir, "tmp/${j.id}")
        try {
            if (j.title == j.url) {
                try { Engine.info(j.url).let { j.title = it.optString("title", j.url); j.thumbnail = it.optString("thumbnail") } } catch (_: Exception) {}
            }
            val out = Engine.download(j, tmp)
            j.status = "processing"; j.progress = 99.0; j.speed = 0; j.eta = null
            val saved = Media.export(App.instance, out)
            j.filename = saved
            j.size = out.length(); j.total = j.size; j.downloaded = j.size; j.totalExact = true
            j.progress = 100.0; j.status = "done"
        } catch (_: CancelledException) {
            if (j.pause && !j.cancel) { j.status = "paused"; j.error = null } else { j.status = "canceled"; j.error = null }
        } catch (e: UserError) {
            j.status = "error"; j.error = e.message; j.detail = e.detail
        } catch (e: Exception) {
            j.status = if (j.cancel) "canceled" else if (j.pause) "paused" else "error"
            j.error = if (j.stop) null else Engine.friendlyError(e)
            j.detail = if (j.stop) null else Engine.rawError(e)
        } finally {
            j.speed = 0; j.eta = null; j.note = null
            // عند الفشل نُبقي الملفات الجزئية ليستأنف yt-dlp منها عند «إعادة المحاولة»
            if (j.status == "done" || j.status == "canceled") tmp.deleteRecursively()
            save()
            Notifier.jobEnded(App.instance, j)
            pump()
        }
    }

    private var lastNotify = 0L

    /** يُحدّث إشعار التقدّم (بحد أقصى مرة في الثانية). */
    fun onProgress() {
        val now = System.currentTimeMillis()
        if (now - lastNotify < 1000) return
        lastNotify = now
        val active = jobs.values.filter { it.status == "downloading" || it.status == "processing" }
        if (active.isEmpty()) return
        Notifier.progress(App.instance, active, jobs.values.count { it.status == "queued" })
    }

    private fun notifyActive() {
        val n = jobs.values.count { it.status == "queued" || it.status == "downloading" || it.status == "processing" }
        if (n == lastActive) return
        lastActive = n
        main.post { KeepAliveService.update(App.instance, n) }
    }
}
