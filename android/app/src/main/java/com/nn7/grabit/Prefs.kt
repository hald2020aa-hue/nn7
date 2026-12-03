package com.nn7.grabit

import android.content.Context
import org.json.JSONObject

/** نفس مفاتيح إعدادات الخادم في Python حتى تعمل الواجهة دون تعديل. */
object Prefs {
    private val sp by lazy { App.instance.getSharedPreferences("grabit", Context.MODE_PRIVATE) }
    const val DIR = "Download/Grabit"

    var defaultKind: String
        get() = sp.getString("default_kind", "video")!!
        set(v) = sp.edit().putString("default_kind", v).apply()
    var videoHeight: Int
        get() = sp.getInt("video_height", 720)
        set(v) = sp.edit().putInt("video_height", v).apply()
    var audioFormat: String
        get() = sp.getString("audio_format", "mp3:192")!!
        set(v) = sp.edit().putString("audio_format", v).apply()
    var maxParallel: Int
        get() = sp.getInt("max_parallel", 2)
        set(v) = sp.edit().putInt("max_parallel", v).apply()

    var theme: String
        get() = sp.getString("theme", "neon")!!
        set(v) = sp.edit().putString("theme", v).apply()
    var wifiOnly: Boolean
        get() = sp.getBoolean("wifi_only", false)
        set(v) = sp.edit().putBoolean("wifi_only", v).apply()
    var limitKbps: Int
        get() = sp.getInt("limit_kbps", 0)
        set(v) = sp.edit().putInt("limit_kbps", v).apply()
    var cookiesEnabled: Boolean
        get() = sp.getBoolean("cookies_enabled", true)
        set(v) = sp.edit().putBoolean("cookies_enabled", v).apply()
    /** sheet = نافذة الخيارات، quick = تنزيل سريع بالإعدادات الافتراضية */
    var shareMode: String
        get() = sp.getString("share_mode", "sheet")!!
        set(v) = sp.edit().putString("share_mode", v).apply()
    var maxRetries: Int
        get() = sp.getInt("max_retries", 5)
        set(v) = sp.edit().putInt("max_retries", v).apply()
    var autoResume: Boolean
        get() = sp.getBoolean("auto_resume", true)
        set(v) = sp.edit().putBoolean("auto_resume", v).apply()
    var lastEngineUpdate: Long
        get() = sp.getLong("last_engine_update", 0L)
        set(v) = sp.edit().putLong("last_engine_update", v).apply()

    fun toJson(): JSONObject = JSONObject().put("download_dir", DIR).put("default_kind", defaultKind)
        .put("video_height", videoHeight).put("audio_format", audioFormat).put("max_parallel", maxParallel)
        .put("theme", theme).put("wifi_only", wifiOnly).put("limit_kbps", limitKbps)
        .put("cookies_enabled", cookiesEnabled).put("share_mode", shareMode).put("max_retries", maxRetries).put("auto_resume", autoResume)

    fun update(b: JSONObject) {
        if (b.optString("default_kind") in setOf("video", "audio")) defaultKind = b.getString("default_kind")
        val h = b.optInt("video_height", -1)
        if (h in 144..4320) videoHeight = h
        if (b.optString("audio_format") in setOf("m4a", "mp3:128", "mp3:192", "mp3:320")) audioFormat = b.getString("audio_format")
        val p = b.optInt("max_parallel", -1)
        if (p in 1..5) maxParallel = p
        if (b.optString("theme") in setOf("neon", "amoled", "classic")) theme = b.getString("theme")
        if (b.has("wifi_only")) wifiOnly = b.optBoolean("wifi_only")
        val l = b.optInt("limit_kbps", -1)
        if (l in 0..100000) limitKbps = l
        if (b.has("cookies_enabled")) cookiesEnabled = b.optBoolean("cookies_enabled")
        if (b.optString("share_mode") in setOf("sheet", "quick")) shareMode = b.getString("share_mode")
        val r = b.optInt("max_retries", -1)
        if (r in 0..20) maxRetries = r
        if (b.has("auto_resume")) autoResume = b.optBoolean("auto_resume")
    }
}
