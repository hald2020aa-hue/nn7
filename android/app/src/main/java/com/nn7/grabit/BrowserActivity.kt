package com.nn7.grabit

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback

/**
 * المتصفح الداخلي: تتصفح أي موقع، وزر «تنزيل» العائم يُرسل رابط الصفحة الحالية
 * إلى الشاشة الرئيسية لاختيار الصيغة (yt-dlp يستخرج الوسائط من رابط الصفحة).
 */
class BrowserActivity : ComponentActivity() {
    private lateinit var web: WebView
    private lateinit var urlBox: EditText
    private lateinit var loadBar: ProgressBar
    private var cookieMode = false     // وضع «تسجيل الدخول وحفظ الجلسة»
    private var privateMode = false    // جلسة خاصة: تُمسح كوكيز هذا المتصفح قبل البدء وبعد الحفظ

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val th = Themes.get(Prefs.theme)
        cookieMode = intent.getBooleanExtra("cookie_login", false)
        privateMode = cookieMode && intent.getBooleanExtra("private", false)
        if (privateMode) CookieManager.getInstance().removeAllCookies(null)
        val bg = th.bg
        val accent = th.accent
        window.statusBarColor = bg; window.navigationBarColor = bg

        val close = TextView(this).apply {
            text = "✕"; textSize = 20f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            setPadding(dp(14), 0, dp(14), 0); setOnClickListener { finish() }
        }
        urlBox = EditText(this).apply {
            setSingleLine(); setTextColor(Color.WHITE); setHintTextColor(Color.GRAY); hint = "ابحث أو اكتب عنوان موقع"
            textDirection = View.TEXT_DIRECTION_LTR; textSize = 14f; imeOptions = EditorInfo.IME_ACTION_GO
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            background = GradientDrawable().apply { setColor(th.card); cornerRadius = dp(22).toFloat() }
            setPadding(dp(16), 0, dp(16), 0)
            setOnEditorActionListener { v, id, ev ->
                if (id == EditorInfo.IME_ACTION_GO || ev?.keyCode == KeyEvent.KEYCODE_ENTER) { go(v.text.toString()); true } else false
            }
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(10), dp(6))
            addView(close, LinearLayout.LayoutParams(-2, dp(44)))
            addView(urlBox, LinearLayout.LayoutParams(0, dp(44), 1f))
        }
        loadBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; visibility = View.GONE }
        web = WebView(this).apply {
            setBackgroundColor(bg)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = true
            settings.loadWithOverviewMode = true
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                    val s = r.url.scheme ?: return true
                    return s != "http" && s != "https"       // امنع intent:// وغيرها
                }
                override fun onPageStarted(v: WebView, url: String, f: android.graphics.Bitmap?) { urlBox.setText(url) }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(v: WebView, p: Int) {
                    loadBar.progress = p
                    loadBar.visibility = if (p in 1..99) View.VISIBLE else View.GONE
                }
            }
        }
        val fab = TextView(this).apply {
            text = if (cookieMode) "💾  حفظ الجلسة" else "⬇  تنزيل"; textSize = 16f; setTextColor(th.ink); typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER; setPadding(dp(22), dp(13), dp(22), dp(13)); elevation = dp(8).toFloat()
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(accent, if (Prefs.theme == "neon") Color.parseColor("#B026FF") else accent)).apply { cornerRadius = dp(30).toFloat() }
            setOnClickListener { if (cookieMode) saveSession() else sendBack() }
        }

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(bg)
            addView(bar); addView(loadBar, LinearLayout.LayoutParams(-1, dp(3))); addView(web, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        val root = FrameLayout(this).apply {
            addView(col, FrameLayout.LayoutParams(-1, -1))
            addView(fab, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply { setMargins(dp(18), 0, 0, dp(26)) })
        }
        setContentView(root)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (web.canGoBack()) web.goBack() else finish() }
        })
        go(intent.getStringExtra("url") ?: "https://www.google.com")
    }

    private fun go(input: String) {
        val t = input.trim()
        if (t.isEmpty()) return
        val u = when {
            Regex("^https?://", RegexOption.IGNORE_CASE).containsMatchIn(t) -> t
            t.contains('.') && !t.contains(' ') -> "https://$t"
            else -> "https://www.google.com/search?q=" + java.net.URLEncoder.encode(t, "UTF-8")
        }
        web.loadUrl(u)
        web.requestFocus()
    }

    /** يلتقط جلسة هذا المتصفح الداخلي فقط (لا يقرأ أي تطبيق آخر) ويحفظها مشفّرة لموقع الصفحة. */
    private fun saveSession() {
        val u = web.url
        val host = if (u != null && u.startsWith("http")) Share.host(u) else null
        if (u == null || host == null) { Toast.makeText(this, "افتح صفحة الموقع بعد تسجيل الدخول أولًا", Toast.LENGTH_SHORT).show(); return }
        val cm = CookieManager.getInstance()
        cm.flush()
        val parts = LinkedHashMap<String, String>()
        for (src in listOf(u, "https://" + CookieFile.siteKey(host) + "/", "https://www." + CookieFile.siteKey(host) + "/")) {
            cm.getCookie(src)?.split(';')?.forEach { kv ->
                val t = kv.trim(); val i = t.indexOf('=')
                if (i > 0) parts.putIfAbsent(t.substring(0, i), t)
            }
        }
        if (parts.isEmpty()) { Toast.makeText(this, "لا توجد جلسة لهذا الموقع. سجّل الدخول أولًا", Toast.LENGTH_LONG).show(); return }
        try {
            val r = Cookies.importManual("https://$host", parts.values.joinToString("; "), host, "webview", privateMode)
            if (privateMode) cm.removeAllCookies(null)
            Toast.makeText(this, "تم حفظ جلسة ${CookieFile.siteKey(host)} (${r.optInt("count")} cookie) مشفّرة", Toast.LENGTH_LONG).show()
            setResult(RESULT_OK, Intent().putExtra("cookies_saved", true))
            finish()
        } catch (e: UserError) {
            Toast.makeText(this, e.message ?: "تعذّر الحفظ", Toast.LENGTH_LONG).show()
        }
    }

    private fun sendBack() {
        val u = web.url
        if (u.isNullOrBlank() || !u.startsWith("http")) { Toast.makeText(this, "افتح صفحة الفيديو أولًا", Toast.LENGTH_SHORT).show(); return }
        setResult(RESULT_OK, Intent().putExtra("url", u))
        finish()
    }

    override fun onDestroy() {
        if (privateMode) CookieManager.getInstance().removeAllCookies(null)
        (web.parent as? android.view.ViewGroup)?.removeView(web)
        web.destroy()
        super.onDestroy()
    }
}
