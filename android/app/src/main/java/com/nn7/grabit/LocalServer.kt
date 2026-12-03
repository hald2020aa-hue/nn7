package com.nn7.grabit

import android.content.Context
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.net.ServerSocket
import java.net.URLDecoder
import java.security.SecureRandom

/**
 * خادم HTTP محلي (127.0.0.1) يطابق مسارات server.py، فتعمل واجهة الويب نفسها داخل WebView.
 * رمز عشوائي لكل تشغيل يمنع التطبيقات الأخرى على الهاتف من استعمال الخادم.
 */
class LocalServer(private val ctx: Context, port: Int, val token: String) : NanoHTTPD("127.0.0.1", port) {

    private fun st(code: Int, desc: String) = object : Response.IStatus {
        override fun getRequestStatus() = code
        override fun getDescription() = "$code $desc"
    }

    private fun json(o: Any, status: Response.IStatus = Response.Status.OK): Response =
        newFixedLengthResponse(status, "application/json; charset=utf-8", o.toString())

    private fun err(msg: String, code: Int = 400, detail: String? = null): Response =
        json(JSONObject().put("error", msg).apply { if (detail != null) put("detail", detail) }, when (code) {
        400 -> Response.Status.BAD_REQUEST
        401 -> Response.Status.UNAUTHORIZED
        404 -> Response.Status.NOT_FOUND
        500 -> Response.Status.INTERNAL_ERROR
        else -> st(code, "Error")
    })

    private fun cookieToken(session: IHTTPSession): String? =
        session.headers["cookie"]?.split(";")?.map { it.trim() }?.firstOrNull { it.startsWith("grabit_token=") }?.substringAfter("=")

    private fun cleanUrl(raw: String?): String {
        val u = (raw ?: "").trim()
        if (!Regex("^https?://[^\\s/]+.*", RegexOption.IGNORE_CASE).matches(u)) throw UserError("الرابط غير صالح (يجب أن يبدأ بـ http أو https)", 400)
        return u
    }

    private fun mimeOfAsset(n: String) = when (n.substringAfterLast('.', "").lowercase()) {
        "html" -> "text/html; charset=utf-8"
        "js" -> "application/javascript; charset=utf-8"
        "css" -> "text/css; charset=utf-8"
        "png" -> "image/png"
        "svg" -> "image/svg+xml"
        "webmanifest" -> "application/manifest+json"
        else -> "application/octet-stream"
    }

    /** نحقن الثيم المحفوظ في <html> لتفادي وميض ثيم خاطئ قبل تحميل JavaScript. */
    private fun indexPage(): Response {
        val html = ctx.assets.open("index.html").bufferedReader().use { it.readText() }
        val themed = Regex("data-theme=\"[a-z]+\"").replaceFirst(html, "data-theme=\"${Prefs.theme}\"")
        val r = newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", themed)
        r.addHeader("Cache-Control", "no-store")
        return r
    }

    private fun asset(name: String): Response {
        if (name.contains("..") || name.startsWith("/")) return err("غير موجود", 404)
        return try {
            val r = newChunkedResponse(Response.Status.OK, mimeOfAsset(name), ctx.assets.open(name))
            r.addHeader("Cache-Control", "no-cache")
            r
        } catch (_: Exception) { err("غير موجود", 404) }
    }

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri
        val params = session.parameters
        var setCookie = false
        try {
            if (params["token"]?.firstOrNull() == token) setCookie = true
            else if ((uri.startsWith("/api/") || uri.startsWith("/files/")) && cookieToken(session) != token) return err("غير مصرّح", 401)

            val resp = route(session, uri)
            if (setCookie) resp.addHeader("Set-Cookie", "grabit_token=$token; Path=/; HttpOnly; SameSite=Lax")
            resp.addHeader("X-Content-Type-Options", "nosniff")
            return resp
        } catch (e: UserError) {
            return err(e.message ?: "خطأ", e.code, e.detail)
        } catch (e: Exception) {
            return err(Engine.friendlyError(e), 500, Engine.rawError(e))
        }
    }

    private fun body(session: IHTTPSession): JSONObject {
        val m = HashMap<String, String>()
        session.parseBody(m)
        return try { JSONObject(m["postData"] ?: "{}") } catch (_: Exception) { JSONObject() }
    }

    private fun route(session: IHTTPSession, uri: String): Response {
        val get = session.method == Method.GET
        val post = session.method == Method.POST
        val del = session.method == Method.DELETE
        val q = session.parameters

        // ── الواجهة ──
        if (get && uri == "/") return indexPage()
        if (get && uri.startsWith("/static/")) return asset(uri.removePrefix("/static/"))
        if (get && uri == "/sw.js") return asset("sw.js")
        if (get && uri == "/manifest.webmanifest") return asset("manifest.webmanifest")

        // ── الحالة ──
        if (get && uri == "/api/status") return json(JSONObject()
            .put("engine", if (Engine.isReady) Engine.version().ifEmpty { "yt-dlp" } else JSONObject.NULL)
            .put("engine_state", if (Engine.isReady) "ready" else Engine.error ?: "starting")
            .put("ffmpeg", Engine.isReady).put("download_dir", Prefs.DIR).put("native", true)
            .put("app", "SSS ROCKET").put("version", BuildConfig.VERSION_NAME).put("build", BuildConfig.GIT_SHA))

        // ── معلومات وبحث ──
        if (get && uri == "/api/info") {
            val u = cleanUrl(q["url"]?.firstOrNull())
            // نسخة من الكاش + حالة Cookies لهذا الموقع (بلا قيم) + اسم الموقع
            val o = JSONObject(Engine.info(u).toString())
            o.put("cookies", Cookies.statusFor(u)).put("site_name", Share.siteName(u))
            return json(o)
        }
        if (get && uri == "/api/search") {
            val text = q["q"]?.firstOrNull()?.trim().orEmpty()
            if (text.isEmpty()) return err("طلب بحث غير صالح")
            return json(JSONObject().put("results", Engine.search(text, q["source"]?.firstOrNull() ?: "youtube")))
        }

        // ── التنزيل والمهام ──
        if (post && uri == "/api/download") {
            val b = body(session)
            val url = cleanUrl(b.optString("url"))
            val option = b.optString("option")
            if (!Engine.validOption(option)) return err("خيار تنزيل غير صالح")
            val dup = Jobs.findActive(url, option)
            if (dup != null) return json(JSONObject().put("id", dup.id).put("duplicate", true))
            return json(JSONObject().put("id", Jobs.add(url, option).id).put("duplicate", false), Response.Status.CREATED)
        }
        if (post && uri == "/api/jobs/resume-all") return json(JSONObject().put("count", Jobs.resumeAll()))
        if (post && uri == "/api/links") {
            // يستخرج الروابط الصالحة من نص مشاركة (مع إزالة التكرار) ويُرجع اسم الموقع لكل رابط
            val b = body(session)
            val urls = Share.extractUrls(listOf(b.optString("text"), b.optString("subject")))
            val a = JSONArray()
            for (u in urls) a.put(JSONObject().put("url", u).put("site", Share.siteName(u)))
            return json(JSONObject().put("links", a))
        }
        if (get && uri == "/api/jobs") return json(JSONObject().put("jobs", Jobs.list()))
        Regex("^/api/jobs/([0-9a-f]+)(/cancel|/retry|/pause|/resume)?$").find(uri)?.let { m ->
            val id = m.groupValues[1]
            if (Jobs.get(id) == null) return err("غير موجود", 404)
            when {
                post && m.groupValues[2] == "/cancel" -> { Jobs.cancel(id); return json(JSONObject().put("ok", true)) }
                post && m.groupValues[2] == "/pause" ->
                    return if (Jobs.pause(id)) json(JSONObject().put("ok", true)) else err("لا يمكن إيقاف هذه المهمة مؤقتًا")
                post && m.groupValues[2] == "/resume" ->
                    return if (Jobs.resume(id)) json(JSONObject().put("ok", true)) else err("لا يمكن استئناف هذه المهمة")
                post && m.groupValues[2] == "/retry" ->
                    return if (Jobs.retry(id)) json(JSONObject().put("ok", true)) else err("لا يمكن إعادة هذه المهمة")
                del && m.groupValues[2].isEmpty() ->
                    return if (Jobs.remove(id)) json(JSONObject().put("ok", true)) else err("أوقف التنزيل أولًا")
            }
        }

        // ── Cookies ──
        if (get && uri == "/api/cookies") return json(JSONObject().put("enabled", Prefs.cookiesEnabled).put("items", Cookies.list()))
        if (get && uri == "/api/cookies/status") return json(Cookies.statusFor(cleanUrl(q["url"]?.firstOrNull())))
        if (post && uri == "/api/cookies") {
            val b = body(session)
            val r = if (b.optString("mode") == "manual")
                Cookies.importManual(b.optString("url"), b.optString("text"), b.optString("label").ifEmpty { null }, "manual", b.optBoolean("private"))
            else Cookies.importText(b.optString("text"), b.optString("source").ifEmpty { "file" }, b.optString("label").ifEmpty { null }, b.optBoolean("private"))
            return json(r, Response.Status.CREATED)
        }
        if (post && uri == "/api/cookies/enabled") { Prefs.cookiesEnabled = body(session).optBoolean("enabled", true); return json(JSONObject().put("enabled", Prefs.cookiesEnabled)) }
        if (post && uri == "/api/cookies/all-enabled") { Cookies.setAllEnabled(body(session).optBoolean("enabled", true)); return json(JSONObject().put("items", Cookies.list())) }
        if (post && uri == "/api/cookies/delete") {
            val ids = body(session).optJSONArray("ids")
            Cookies.delete((0 until (ids?.length() ?: 0)).map { ids!!.getString(it) })
            return json(JSONObject().put("ok", true))
        }
        if (del && uri == "/api/cookies") { Cookies.deleteAll(); return json(JSONObject().put("ok", true)) }
        if (post && uri == "/api/cookies/export") {
            val ids = body(session).optJSONArray("ids")
            val l = if (ids == null) Cookies.allIds() else (0 until ids.length()).map { ids.getString(it) }
            return json(JSONObject().put("text", Cookies.export(l)).put("filename", "sss-cookies.txt"))
        }
        Regex("^/api/cookies/([0-9a-f]{12})(/toggle|/replace|/rename)?$").find(uri)?.let { m ->
            val id = m.groupValues[1]
            when {
                get && m.groupValues[2].isEmpty() -> return json(Cookies.get(id))
                del && m.groupValues[2].isEmpty() -> { Cookies.delete(listOf(id)); return json(JSONObject().put("ok", true)) }
                post && m.groupValues[2] == "/toggle" -> { Cookies.setEnabled(id, body(session).optBoolean("enabled", true)); return json(Cookies.get(id)) }
                post && m.groupValues[2] == "/replace" -> return json(Cookies.replace(id, body(session).optString("text")))
                post && m.groupValues[2] == "/rename" -> { Cookies.rename(id, body(session).optString("label")); return json(Cookies.get(id)) }
            }
        }

        // ── الملفات ──
        if (get && uri == "/api/files") return json(JSONObject().put("files", Media.list(ctx)))
        if (get && uri.startsWith("/files/")) return serveFile(session, uri.removePrefix("/files/"))
        if (del && uri.startsWith("/api/files/")) {
            val name = uri.removePrefix("/api/files/")
            return if (Media.kindOf(name) != null && Media.delete(ctx, name)) json(JSONObject().put("ok", true)) else err("غير موجود", 404)
        }

        // ── الإعدادات والتحديث ──
        if (get && uri == "/api/settings") return json(Prefs.toJson())
        if (post && uri == "/api/settings") { Prefs.update(body(session)); Jobs.pump(); return json(Prefs.toJson()) }
        if (post && uri == "/api/update-engine") return json(JSONObject().put("message", Engine.update()))
        if (get && uri == "/api/app-update") return json(Updater.check())

        return err("غير موجود", 404)
    }

    private fun serveFile(session: IHTTPSession, rawName: String): Response {
        val name = URLDecoder.decode(rawName.replace("+", "%2B"), "UTF-8")
        if (name.contains('/') || Media.kindOf(name) == null) return err("غير موجود", 404)
        val item = Media.find(ctx, name) ?: return err("غير موجود", 404)
        val total = item.size
        val mime = Media.mimeOf(name)
        val range = session.headers["range"]
        val m = range?.let { Regex("bytes=(\\d*)-(\\d*)").matchEntire(it.trim()) }
        var resp: Response
        if (m != null && total > 0) {
            val a = m.groupValues[1].toLongOrNull()
            val b = m.groupValues[2].toLongOrNull()
            val start: Long
            val end: Long
            if (a == null) { start = maxOf(0L, total - (b ?: 0L)); end = total - 1 }   // bytes=-N
            else { start = a; end = minOf(b ?: (total - 1), total - 1) }
            if (start > end || start >= total) {
                val bad = newFixedLengthResponse(st(416, "Range Not Satisfiable"), mime, "")
                bad.addHeader("Content-Range", "bytes */$total")
                return bad
            }
            resp = newFixedLengthResponse(Response.Status.PARTIAL_CONTENT, mime, Media.open(ctx, item, start), end - start + 1)
            resp.addHeader("Content-Range", "bytes $start-$end/$total")
        } else {
            resp = newFixedLengthResponse(Response.Status.OK, mime, Media.open(ctx, item, 0), total)
        }
        resp.addHeader("Accept-Ranges", "bytes")
        if (session.parameters["dl"]?.firstOrNull() == "1")
            resp.addHeader("Content-Disposition", "attachment; filename*=UTF-8''" + java.net.URLEncoder.encode(name, "UTF-8").replace("+", "%20"))
        return resp
    }

    companion object {
        fun create(ctx: Context): LocalServer {
            // منفذ ثابت قدر الإمكان كي يبقى localStorage (اختياراتك الأخيرة) بين مرات التشغيل
            val port = try { ServerSocket(38417).use { it.localPort } } catch (_: Exception) { ServerSocket(0).use { it.localPort } }
            val bytes = ByteArray(18).also { SecureRandom().nextBytes(it) }
            val token = android.util.Base64.encodeToString(bytes, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING)
            return LocalServer(ctx, port, token)
        }
    }
}
