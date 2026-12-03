package com.nn7.grabit

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * قاعدة بيانات SQLite لحالة التنزيلات (تبقى بعد إغلاق التطبيق وإعادة تشغيل الهاتف).
 * لا تُخزَّن هنا قيم Cookies أبدًا: فقط اسم الملف المستخدم وحالته.
 */
class Db(ctx: Context) : SQLiteOpenHelper(ctx, "sss_downloads.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE jobs(
              id TEXT PRIMARY KEY, url TEXT NOT NULL, option TEXT NOT NULL, label TEXT, kind TEXT,
              title TEXT, thumbnail TEXT, status TEXT, progress REAL, filename TEXT, size INTEGER,
              total INTEGER, total_exact INTEGER, downloaded INTEGER, duration REAL,
              error TEXT, detail TEXT, created REAL, updated INTEGER,
              attempt INTEGER, fail_kind TEXT, next_retry INTEGER, site TEXT,
              cookie_label TEXT, cookie_state TEXT, src_id TEXT, src_duration REAL,
              restarts INTEGER, restart_reason TEXT, merge INTEGER
            )"""
        )
        db.execSQL("CREATE INDEX jobs_status ON jobs(status)")
    }

    override fun onUpgrade(db: SQLiteDatabase, o: Int, n: Int) {}

    fun upsert(j: Job) {
        val v = ContentValues()
        v.put("id", j.id); v.put("url", j.url); v.put("option", j.option); v.put("label", j.label); v.put("kind", j.kind)
        v.put("title", j.title); v.put("thumbnail", j.thumbnail); v.put("status", j.status); v.put("progress", j.progress)
        v.put("filename", j.filename); v.put("size", j.size); v.put("total", j.total); v.put("total_exact", if (j.totalExact) 1 else 0)
        v.put("downloaded", j.downloaded); v.put("duration", j.duration); v.put("error", j.error); v.put("detail", j.detail)
        v.put("created", j.created); v.put("updated", System.currentTimeMillis())
        v.put("attempt", j.attempt); v.put("fail_kind", j.failKind); v.put("next_retry", j.nextRetry); v.put("site", j.site)
        v.put("cookie_label", j.cookieLabel); v.put("cookie_state", j.cookieState); v.put("src_id", j.srcId)
        v.put("src_duration", j.srcDuration); v.put("restarts", j.restarts); v.put("restart_reason", j.restartReason)
        v.put("merge", if (j.merge) 1 else 0)
        try { writableDatabase.insertWithOnConflict("jobs", null, v, SQLiteDatabase.CONFLICT_REPLACE) } catch (_: Exception) {}
    }

    fun delete(id: String) {
        try { writableDatabase.delete("jobs", "id=?", arrayOf(id)) } catch (_: Exception) {}
    }

    /** يُبقي آخر n مهمة منتهية فقط (المهام غير المنتهية لا تُحذف أبدًا). */
    fun prune(n: Int) {
        try {
            writableDatabase.execSQL(
                "DELETE FROM jobs WHERE status IN ('done','error','canceled') AND id NOT IN " +
                    "(SELECT id FROM jobs WHERE status IN ('done','error','canceled') ORDER BY created DESC LIMIT $n)"
            )
        } catch (_: Exception) {}
    }

    fun count(): Int = try {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM jobs", null).use { if (it.moveToFirst()) it.getInt(0) else 0 }
    } catch (_: Exception) { 0 }

    fun all(): List<Job> {
        val out = ArrayList<Job>()
        try {
            readableDatabase.rawQuery("SELECT * FROM jobs ORDER BY created ASC", null).use { c ->
                fun s(n: String): String? = c.getColumnIndex(n).let { if (it < 0 || c.isNull(it)) null else c.getString(it) }
                fun l(n: String): Long = c.getColumnIndex(n).let { if (it < 0 || c.isNull(it)) 0L else c.getLong(it) }
                fun d(n: String): Double = c.getColumnIndex(n).let { if (it < 0 || c.isNull(it)) 0.0 else c.getDouble(it) }
                while (c.moveToNext()) {
                    val j = Job(s("id")!!, s("url")!!, s("option")!!, s("label") ?: "", s("kind") ?: "")
                    j.title = s("title") ?: j.url; j.thumbnail = s("thumbnail") ?: ""; j.status = s("status") ?: "error"
                    j.progress = d("progress"); j.filename = s("filename"); j.size = l("size"); j.total = l("total")
                    j.totalExact = l("total_exact") == 1L; j.downloaded = l("downloaded"); j.duration = d("duration")
                    j.error = s("error"); j.detail = s("detail"); j.created = d("created")
                    j.attempt = l("attempt").toInt(); j.failKind = s("fail_kind"); j.nextRetry = l("next_retry")
                    j.site = s("site") ?: ""; j.cookieLabel = s("cookie_label"); j.cookieState = s("cookie_state")
                    j.srcId = s("src_id"); j.srcDuration = d("src_duration"); j.restarts = l("restarts").toInt()
                    j.restartReason = s("restart_reason"); j.merge = l("merge") != 0L
                    j.started = true
                    out.add(j)
                }
            }
        } catch (_: Exception) {}
        return out
    }
}
