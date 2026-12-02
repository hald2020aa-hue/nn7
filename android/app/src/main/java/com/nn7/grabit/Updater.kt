package com.nn7.grabit

import android.os.Build
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** يفحص إن كان في GitHub Releases إصدار أحدث من التطبيق المثبَّت (بمقارنة رقم الإيداع). */
object Updater {
    private const val API = "https://api.github.com/repos/hald2020aa-hue/nn7/releases/tags/nightly"
    private var cache: Pair<Long, JSONObject>? = null

    fun check(): JSONObject {
        cache?.let { if (System.currentTimeMillis() - it.first < 3600_000) return it.second }
        val out = JSONObject().put("available", false).put("current", BuildConfig.GIT_SHA)
        try {
            val c = URL(API).openConnection() as HttpURLConnection
            c.connectTimeout = 8000; c.readTimeout = 8000
            c.setRequestProperty("Accept", "application/vnd.github+json")
            if (c.responseCode == 200) {
                val rel = JSONObject(c.inputStream.bufferedReader().readText())
                val sha = Regex("sha:([0-9a-f]{7,40})").find(rel.optString("body"))?.groupValues?.get(1)?.take(7)
                if (sha != null && BuildConfig.GIT_SHA != "dev" && sha != BuildConfig.GIT_SHA) {
                    val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
                    val assets = rel.optJSONArray("assets")
                    var apk = ""
                    if (assets != null) for (i in 0 until assets.length()) {
                        val a = assets.getJSONObject(i)
                        if (a.optString("name").contains(abi)) apk = a.optString("browser_download_url")
                    }
                    out.put("available", true).put("latest", sha).put("url", rel.optString("html_url")).put("apk", apk)
                }
            }
            c.disconnect()
        } catch (_: Exception) { /* بلا إنترنت أو حد الطلبات: نتجاهل */ }
        cache = System.currentTimeMillis() to out
        return out
    }
}
