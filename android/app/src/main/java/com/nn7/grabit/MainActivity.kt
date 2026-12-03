package com.nn7.grabit

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import org.json.JSONObject

/** يعرض واجهة الويب (من assets عبر الخادم المحلي) ويجسر بينها وبين ميزات أندرويد. */
class MainActivity : ComponentActivity() {
    private lateinit var web: WebView
    private var pageReady = false
    private var pendingUrl: String? = null
    private var pendingLibrary = false
    private var pendingPlay: String? = null

    private val browser = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        r.data?.getStringExtra("url")?.let { openInUi(it) }
        if (r.data?.getBooleanExtra("cookies_saved", false) == true && pageReady)
            web.evaluateJavascript("window.grabitCookiesChanged && window.grabitCookiesChanged()", null)
    }
    // اختيار ملف من الجهاز لـ <input type=file> (استيراد ملف Cookies)
    private var fileCb: android.webkit.ValueCallback<Array<android.net.Uri>>? = null
    private val picker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val uris = if (r.resultCode == RESULT_OK) android.webkit.WebChromeClient.FileChooserParams.parseResult(r.resultCode, r.data) else null
        fileCb?.onReceiveValue(uris); fileCb = null
    }
    private val notifPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (!ok && userAsked) { userAsked = false; openNotifSettings() }
        if (pageReady) web.evaluateJavascript("window.grabitNotifChanged && window.grabitNotifChanged()", null)
    }
    private var userAsked = false

    private fun notifEnabled() = getSystemService(android.app.NotificationManager::class.java).areNotificationsEnabled()
    private fun openNotifSettings() {
        try {
            startActivity(Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName))
        } catch (_: Exception) {}
    }

    /** الدوال المعروضة للواجهة. تُحمَّل فقط صفحاتنا المحلية داخل هذا الـ WebView. */
    inner class Bridge {
        @JavascriptInterface fun openBrowser(url: String) { runOnUiThread { launchBrowser(url) } }
        @JavascriptInterface fun setBars(color: String) {
            runOnUiThread {
                try {
                    val c = Color.parseColor(color)
                    window.statusBarColor = c; window.navigationBarColor = c; web.setBackgroundColor(c)
                } catch (_: Exception) {}
            }
        }
        @JavascriptInterface fun toast(msg: String) {
            runOnUiThread { android.widget.Toast.makeText(applicationContext, msg, android.widget.Toast.LENGTH_SHORT).show() }
        }
        @JavascriptInterface fun finish() {}
        @JavascriptInterface fun openExternal(url: String) {
            runOnUiThread { try { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))) } catch (_: Exception) {} }
        }
        @JavascriptInterface fun notifEnabled(): Boolean = this@MainActivity.notifEnabled()
        @JavascriptInterface fun requestNotifications() {
            runOnUiThread {
                if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    userAsked = true; notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else openNotifSettings()
            }
        }
        /** فتح المتصفح الداخلي لتسجيل الدخول ثم حفظ جلسته (priv = جلسة خاصة منفصلة). */
        @JavascriptInterface fun cookieLogin(url: String, priv: Boolean) {
            runOnUiThread {
                browser.launch(Intent(this@MainActivity, BrowserActivity::class.java)
                    .putExtra("url", url).putExtra("cookie_login", true).putExtra("private", priv))
            }
        }
        /** حفظ نص (تصدير Cookies بطلب المستخدم) في التنزيلات/Grabit. */
        @JavascriptInterface fun saveText(name: String, text: String): Boolean = try {
            val cr = contentResolver
            val v = android.content.ContentValues().apply {
                put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80))
                put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, Prefs.DIR)
            }
            val uri = cr.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)!!
            cr.openOutputStream(uri)!!.use { it.write(text.toByteArray()) }
            true
        } catch (_: Exception) { false }
        @JavascriptInterface fun openFile(name: String) { runOnUiThread { fileIntent(name, false) } }
        @JavascriptInterface fun shareFile(name: String) { runOnUiThread { fileIntent(name, true) } }
        @JavascriptInterface fun copy(text: String) {
            runOnUiThread {
                (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(android.content.ClipData.newPlainText("SSS ROCKET", text))
            }
        }
        @JavascriptInterface fun clipboard(): String = try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString() ?: ""
        } catch (_: Exception) { "" }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val th = Themes.get(Prefs.theme)
        window.statusBarColor = th.bg; window.navigationBarColor = th.bg
        web = WebView(this).apply {
            setBackgroundColor(th.bg)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            addJavascriptInterface(Bridge(), "GrabitNative")
            webChromeClient = object : android.webkit.WebChromeClient() {
                override fun onShowFileChooser(v: WebView, cb: android.webkit.ValueCallback<Array<android.net.Uri>>, p: android.webkit.WebChromeClient.FileChooserParams): Boolean {
                    fileCb?.onReceiveValue(null)
                    fileCb = cb
                    return try {
                        picker.launch(p.createIntent()); true
                    } catch (_: Exception) { fileCb = null; false }
                }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                    if (r.url.host == "127.0.0.1") return false
                    if (r.url.scheme == "http" || r.url.scheme == "https") launchBrowser(r.url.toString())
                    return true
                }
                override fun onPageFinished(v: WebView, url: String) {
                    pageReady = true
                    pendingUrl?.let { pendingUrl = null; openInUi(it) }
                    pendingPlay?.let { f -> pendingPlay = null; web.evaluateJavascript("window.grabitPlay && window.grabitPlay(${JSONObject.quote(f)})", null) }
                    if (pendingLibrary) { pendingLibrary = false; web.evaluateJavascript("window.grabitShow && window.grabitShow('library')", null) }
                }
            }
        }
        setContentView(web)

        val s = App.instance.server
        web.loadUrl("http://127.0.0.1:${s.listeningPort}/?token=${s.token}")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("window.grabitBack && window.grabitBack()") { res ->
                    if (res != "true") { isEnabled = false; onBackPressedDispatcher.onBackPressed() }
                }
            }
        })

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)

        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(i: Intent?) {
        if (i?.getBooleanExtra("open_library", false) == true) {
            i.removeExtra("open_library")
            if (pageReady) web.evaluateJavascript("window.grabitShow && window.grabitShow('library')", null)
            else pendingLibrary = true
            return
        }
        i?.getStringExtra("play_file")?.let { f ->
            i.removeExtra("play_file")
            val js = "window.grabitPlay && window.grabitPlay(${JSONObject.quote(f)})"
            if (pageReady) web.evaluateJavascript(js, null) else pendingPlay = f
            return
        }
        if (i == null || (i.action != Intent.ACTION_SEND && i.action != Intent.ACTION_SEND_MULTIPLE)) return
        val texts = ArrayList<CharSequence?>()
        try { texts.add(i.getCharSequenceExtra(Intent.EXTRA_TEXT)) } catch (_: Exception) {}
        try { i.getCharSequenceArrayListExtra(Intent.EXTRA_TEXT)?.let { texts.addAll(it) } } catch (_: Exception) {}
        try { texts.add(i.getCharSequenceExtra(Intent.EXTRA_SUBJECT)) } catch (_: Exception) {}
        i.clipData?.let { cd -> for (k in 0 until cd.itemCount) texts.add(cd.getItemAt(k).text) }
        val urls = Share.extractUrls(texts)
        if (urls.isNotEmpty()) openInUi(urls[0])
    }

    /** يفتح الملف المنزَّل في تطبيق آخر أو يشاركه (يُعطى إذن قراءة مؤقتًا عبر MediaStore). */
    private fun fileIntent(name: String, share: Boolean) {
        val item = Media.find(this, name) ?: return android.widget.Toast.makeText(this, "الملف غير موجود", android.widget.Toast.LENGTH_SHORT).show()
        val mime = Media.mimeOf(name)
        try {
            val i = if (share) Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, item.uri)
            else Intent(Intent.ACTION_VIEW).setDataAndType(item.uri, mime)
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(if (share) Intent.createChooser(i, null) else i)
        } catch (_: Exception) {
            android.widget.Toast.makeText(this, "لا يوجد تطبيق لفتح هذا الملف", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    private fun launchBrowser(url: String) = browser.launch(Intent(this, BrowserActivity::class.java).putExtra("url", url))

    /** يفتح نافذة اختيار الصيغة في الواجهة لهذا الرابط. */
    private fun openInUi(url: String) {
        if (!pageReady) { pendingUrl = url; return }
        web.evaluateJavascript("window.grabitOpen(${JSONObject.quote(url)})", null)
    }

    override fun onDestroy() {
        (web.parent as? android.view.ViewGroup)?.removeView(web)
        web.destroy()
        super.onDestroy()
    }
}
