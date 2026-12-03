package com.nn7.grabit

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * مدير ملفات تعريف الارتباط (Cookies).
 *  - الفهرس (index.json) فيه بيانات وصفية فقط: لا قيم Cookies إطلاقًا.
 *  - محتوى كل ملف مشفّر AES-256-GCM بمفتاح داخل Android Keystore (لا يخرج من الجهاز).
 *  - كل ملف مقيّد بموقع واحد (النطاق الأساسي)؛ لا يُمرَّر أي ملف إلا لنفس موقعه.
 *  - عند التنزيل يُكتب ملف مؤقت بصيغة Netscape في cacheDir ويُحذف فور انتهاء العملية.
 *  - لا تسجيل (Log) لأي قيمة، ولا مشاركة تلقائية.
 */
object Cookies {
    private const val ALIAS = "sss_cookies_v1"
    private const val MAX_ENTRIES = 40
    private val lock = Any()
    private lateinit var dir: File
    private lateinit var tmpDir: File

    class Entry(
        val id: String, var label: String, val site: String, var enabled: Boolean,
        val created: Long, var updated: Long, val source: String, val isPrivate: Boolean,
    )

    class Use(val id: String, val label: String, val file: File?, val state: String)

    fun init(ctx: Context) {
        dir = File(ctx.filesDir, "cookies").also { it.mkdirs() }
        tmpDir = File(ctx.cacheDir, "ck").also { it.mkdirs() }
        tmpDir.listFiles()?.forEach { it.delete() }      // بقايا عملية قُتلت قبل حذف ملفها المؤقت
    }

    // ───────── التشفير ─────────
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build()
        )
        return g.generateKey()
    }

    private fun encrypt(plain: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        return c.iv + c.doFinal(plain)
    }

    private fun decrypt(blob: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, blob.copyOfRange(0, 12)))
        return c.doFinal(blob, 12, blob.size - 12)
    }

    private fun write(f: File, data: ByteArray) {
        val t = File(f.parentFile, f.name + ".new")
        t.writeBytes(data)
        if (!t.renameTo(f)) { f.delete(); t.renameTo(f) }
    }

    // ───────── الفهرس ─────────
    private fun entries(): MutableList<Entry> {
        val out = ArrayList<Entry>()
        try {
            val a = JSONArray(File(dir, "index.json").readText())
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                out.add(Entry(o.getString("id"), o.optString("label"), o.getString("site"), o.optBoolean("enabled", true),
                    o.optLong("created"), o.optLong("updated"), o.optString("source"), o.optBoolean("private")))
            }
        } catch (_: Exception) {}
        return out
    }

    private fun saveIndex(l: List<Entry>) {
        val a = JSONArray()
        for (e in l) a.put(JSONObject().put("id", e.id).put("label", e.label).put("site", e.site).put("enabled", e.enabled)
            .put("created", e.created).put("updated", e.updated).put("source", e.source).put("private", e.isPrivate))
        write(File(dir, "index.json"), a.toString().toByteArray())
    }

    private fun load(id: String): List<Ck> {
        if (!id.matches(Regex("[0-9a-f]{12}"))) return emptyList()
        val f = File(dir, "$id.enc")
        if (!f.exists()) return emptyList()
        return try { CookieFile.parse(String(decrypt(f.readBytes()), Charsets.UTF_8)).cookies } catch (_: Exception) { emptyList() }
    }

    private fun now() = System.currentTimeMillis() / 1000

    private fun toJson(e: Entry, cookies: List<Ck>, detail: Boolean): JSONObject {
        val st = CookieFile.stats(cookies, now())
        val state = when {
            cookies.isEmpty() -> "unreadable"
            st.expired == st.total -> "expired"
            st.expired > 0 -> "partial"
            else -> "valid"
        }
        val o = JSONObject().put("id", e.id).put("label", e.label).put("site", e.site).put("enabled", e.enabled)
            .put("created", e.created).put("updated", e.updated).put("source", e.source).put("private", e.isPrivate)
            .put("count", st.total).put("expired", st.expired).put("next_expiry", st.nextExpiry).put("state", state)
            .put("domains", JSONArray(st.domains))
        if (detail) {
            o.put("names", JSONArray(cookies.map { it.name }.distinct().sorted().take(60)))   // أسماء فقط، بلا قيم
            o.put("secure", cookies.count { it.secure }).put("http_only", cookies.count { it.httpOnly })
            o.put("session", cookies.count { it.expires == 0L })
        }
        return o
    }

    // ───────── الواجهة العامة ─────────
    fun enabled(): Boolean = Prefs.cookiesEnabled

    fun list(): JSONArray = synchronized(lock) {
        val a = JSONArray()
        for (e in entries().sortedWith(compareBy({ it.site }, { -it.updated }))) a.put(toJson(e, load(e.id), false))
        a
    }

    fun get(id: String): JSONObject = synchronized(lock) {
        val e = entries().firstOrNull { it.id == id } ?: throw UserError("ملف Cookies غير موجود", 404)
        toJson(e, load(id), true)
    }

    private fun addEntries(cookies: List<Ck>, source: String, label: String?, priv: Boolean): JSONObject {
        val bySite = cookies.groupBy { CookieFile.canonical(it.domain) }
        val l = entries()
        if (l.size + bySite.size > MAX_ENTRIES) throw UserError("وصلت للحد الأقصى ($MAX_ENTRIES ملفًا). احذف ملفات قديمة أولًا", 400)
        val added = JSONArray()
        for ((site, list) in bySite) {
            val id = UUID.randomUUID().toString().replace("-", "").take(12)
            write(File(dir, "$id.enc"), encrypt(CookieFile.serialize(list).toByteArray(Charsets.UTF_8)))
            // حساب واحد مفعّل لكل موقع: الجديد يُفعَّل وتُعطَّل بقية ملفات الموقع نفسه
            l.filter { it.site == site }.forEach { it.enabled = false }
            val lb = (label?.trim()?.takeIf { it.isNotEmpty() } ?: site).take(60)
            l.add(Entry(id, lb, site, true, now(), now(), source, priv))
            added.put(id)
        }
        saveIndex(l)
        return JSONObject().put("added", added).put("sites", JSONArray(bySite.keys.toList()))
    }

    private fun checkParsed(p: CkParse, ctx: String): List<Ck> {
        if (p.tooBig) throw UserError("الملف كبير جدًا أو يحتوي عددًا غير معقول من الـCookies", 400)
        if (p.cookies.isEmpty()) throw UserError(
            if (p.skipped == 0) "$ctx فارغ: لا توجد Cookies" else "$ctx غير صالح: لا يوجد سطر بصيغة Netscape صحيحة (السطر ${p.firstBadLine})", 400)
        return p.cookies
    }

    /** استيراد نص بصيغة Netscape (ملف أو حافظة). يُقسَّم تلقائيًا إلى ملف لكل موقع. */
    fun importText(text: String, source: String, label: String?, priv: Boolean = false): JSONObject = synchronized(lock) {
        if (text.isBlank()) throw UserError("الملف فارغ", 400)
        val p = CookieFile.parse(text)
        val cookies = checkParsed(p, "الملف")
        val r = addEntries(cookies, source, label, priv)
        r.put("skipped", p.skipped).put("count", cookies.size)
        r.put("expired", cookies.count { it.expired(now()) })
        r
    }

    /** إدخال يدوي: عنوان الموقع + (نص Netscape أو ترويسة Cookie: a=1; b=2). */
    fun importManual(url: String, data: String, label: String?, source: String = "manual", priv: Boolean = false): JSONObject = synchronized(lock) {
        if (data.isBlank()) throw UserError("أدخل بيانات الـCookies", 400)
        if (data.contains('\t') && data.lines().any { it.split('\t').size >= 7 }) return importText(data, source, label, priv)
        val u = Share.extractUrls(listOf(url)).firstOrNull() ?: Share.extractUrls(listOf("https://$url")).firstOrNull()
            ?: throw UserError("عنوان الموقع غير صالح", 400)
        val host = Share.host(u) ?: throw UserError("عنوان الموقع غير صالح", 400)
        val p = CookieFile.fromHeader(host, data, 0L)
        val cookies = checkParsed(p, "المُدخَل")
        val r = addEntries(cookies, source, label, priv)
        r.put("skipped", p.skipped).put("count", cookies.size).put("expired", 0)
        r
    }

    /** استبدال محتوى ملف موجود (نفس الموقع فقط). */
    fun replace(id: String, text: String): JSONObject = synchronized(lock) {
        val l = entries()
        val e = l.firstOrNull { it.id == id } ?: throw UserError("ملف Cookies غير موجود", 404)
        if (text.isBlank()) throw UserError("الملف فارغ", 400)
        val p = CookieFile.parse(text)
        val cookies = checkParsed(p, "الملف")
        val mine = cookies.filter { CookieFile.canonical(it.domain) == e.site }
        if (mine.isEmpty()) throw UserError("الملف لا يخص موقع ${e.site}. لن يُستخدم ملف موقع لموقع آخر", 400)
        write(File(dir, "$id.enc"), encrypt(CookieFile.serialize(mine).toByteArray(Charsets.UTF_8)))
        e.updated = now()
        saveIndex(l)
        toJson(e, mine, false).put("skipped", p.skipped + (cookies.size - mine.size))
    }

    fun setEnabled(id: String, on: Boolean) = synchronized(lock) {
        val l = entries()
        val e = l.firstOrNull { it.id == id } ?: throw UserError("ملف Cookies غير موجود", 404)
        if (on) l.filter { it.site == e.site && it.id != id }.forEach { it.enabled = false }   // حساب واحد فعّال لكل موقع
        e.enabled = on
        saveIndex(l)
    }

    fun setAllEnabled(on: Boolean) = synchronized(lock) {
        val l = entries()
        if (on) {
            val seen = HashSet<String>()
            for (e in l.sortedByDescending { it.updated }) e.enabled = seen.add(e.site)
        } else l.forEach { it.enabled = false }
        saveIndex(l)
    }

    fun rename(id: String, label: String) = synchronized(lock) {
        val l = entries()
        val e = l.firstOrNull { it.id == id } ?: throw UserError("ملف Cookies غير موجود", 404)
        if (label.isBlank()) throw UserError("الاسم فارغ", 400)
        e.label = label.trim().take(60)
        saveIndex(l)
    }

    fun delete(ids: List<String>) = synchronized(lock) {
        val l = entries()
        for (id in ids) {
            if (!id.matches(Regex("[0-9a-f]{12}"))) continue
            File(dir, "$id.enc").delete()
            l.removeAll { it.id == id }
        }
        saveIndex(l)
    }

    fun deleteAll() = synchronized(lock) {
        entries().forEach { File(dir, "${it.id}.enc").delete() }
        saveIndex(emptyList())
    }

    /** تصدير صريح بطلب المستخدم فقط. */
    fun export(ids: List<String>): String = synchronized(lock) {
        val l = entries()
        val all = ArrayList<Ck>()
        for (id in ids) { if (l.any { it.id == id }) all.addAll(load(id)) }
        if (all.isEmpty()) throw UserError("لا توجد Cookies لتصديرها", 400)
        CookieFile.serialize(all)
    }

    fun allIds(): List<String> = synchronized(lock) { entries().map { it.id } }

    // ───────── الربط مع yt-dlp ─────────
    /**
     * يحدّد ملف Cookies المناسب لرابط ما. الحالات (state):
     *  off      الميزة معطّلة عامًا      none     لا ملف لهذا الموقع      disabled  الملف موجود لكنه معطّل
     *  expired  كل الـCookies منتهية      used     سيُمرَّر ملف مؤقت للمحرك
     * لا يُرجع أبدًا ملف موقع آخر.
     */
    fun prepare(url: String, write: Boolean = true): Use = synchronized(lock) {
        val host = Share.host(url) ?: return Use("", "", null, "none")
        if (!Prefs.cookiesEnabled) return Use("", "", null, "off")
        val site = CookieFile.canonical(host)
        val mine = entries().filter { it.site == site }
        if (mine.isEmpty()) return Use("", "", null, "none")
        val e = mine.firstOrNull { it.enabled } ?: return Use("", mine.first().label, null, "disabled")
        val live = load(e.id).filter { !it.expired(now()) }
        if (live.isEmpty()) return Use(e.id, e.label, null, "expired")
        if (!write) return Use(e.id, e.label, null, "used")
        val f = File(tmpDir, UUID.randomUUID().toString().replace("-", "") + ".txt")
        f.writeText(CookieFile.serialize(live))
        return Use(e.id, e.label, f, "used")
    }

    /** وصف حالة موقع للواجهة (بلا قيم). */
    fun statusFor(url: String): JSONObject {
        val u = try { prepare(url, write = false) } catch (_: Exception) { Use("", "", null, "none") }
        return JSONObject().put("state", u.state).put("label", u.label).put("id", u.id)
    }

    fun cleanup(u: Use?) { try { u?.file?.delete() } catch (_: Exception) {} }
}
