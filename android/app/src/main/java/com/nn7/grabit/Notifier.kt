package com.nn7.grabit

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.drawable.Icon
import android.util.LruCache
import android.widget.RemoteViews
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.concurrent.thread

/**
 * إشعارات «صاروخ SSS»: إشعار مستقل لكل تنزيل (صورة مصغّرة + تقدّم حقيقي + حجم + سرعة)،
 * وإشعار اكتمال/فشل لكل ملف. الإشعار الأمامي (id=1) ملخّص مجمَّع لخدمة المقدّمة فقط.
 * ملاحظة: أندرويد 12+ يرسم رأس الإشعار (اسم التطبيق والوقت) بنفسه؛ نملك فقط منطقة المحتوى.
 */
object Notifier {
    const val CH_PROGRESS = "sss_progress"
    const val CH_DONE = "sss_done"
    const val CH_FAILED = "sss_failed"
    const val ID_PROGRESS = 1
    private const val GROUP = "sss_downloads"
    private const val RED = 0xFFFF1744.toInt()

    private fun nm(ctx: Context) = ctx.getSystemService(NotificationManager::class.java)

    fun ensureChannels(ctx: Context) {
        val m = nm(ctx)
        // قنوات النسخة القديمة (Grabit) تُحذف حتى لا تبقى في إعدادات الإشعارات
        listOf("downloads", "done").forEach { try { m.deleteNotificationChannel(it) } catch (_: Exception) {} }
        m.createNotificationChannel(NotificationChannel(CH_PROGRESS, "التنزيلات الجارية", NotificationManager.IMPORTANCE_LOW).apply {
            description = "تقدّم كل تنزيل مع الحجم والسرعة وأزرار الإلغاء"
            setShowBadge(false)
        })
        m.createNotificationChannel(NotificationChannel(CH_DONE, "اكتمال التنزيل", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "إشعار عند اكتمال كل ملف"
        })
        m.createNotificationChannel(NotificationChannel(CH_FAILED, "فشل التنزيل", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "إشعار عند فشل تنزيل"
        })
    }

    /** يزيل إشعارات التقدّم العالقة من تشغيل سابق انتهت عمليته فجأة. */
    fun clearStale(ctx: Context) {
        try { nm(ctx).activeNotifications.filter { it.notification.channelId == CH_PROGRESS && it.id != ID_PROGRESS }.forEach { nm(ctx).cancel(it.id) } }
        catch (_: Exception) {}
    }

    fun notifId(j: Job) = 2000 + (j.id.hashCode() and 0x3FFFFFF)
    fun dismiss(ctx: Context, jobId: String) {
        try { nm(ctx).cancel(2000 + (jobId.hashCode() and 0x3FFFFFF)) } catch (_: Exception) {}
    }

    // ───────── تنسيق ─────────
    private fun ltr(s: String) = "⁦$s⁩"
    fun size(b: Long): String = ltr(when {
        b >= 1L shl 30 -> String.format(Locale.US, "%.2f GB", b / 1073741824.0)
        b >= 1L shl 20 -> String.format(Locale.US, "%.1f MB", b / 1048576.0)
        else -> String.format(Locale.US, "%d KB", maxOf(1L, b / 1024))
    })
    private fun speed(b: Long) = if (b <= 0) "" else ltr(size(b).replace("⁦", "").replace("⁩", "") + "/s")
    private fun eta(s: Long?) = when {
        s == null || s < 0 -> ""
        s >= 60 -> "باقي ${ltr("${(s + 59) / 60}")} د"
        else -> "باقي ${ltr("$s")} ث"
    }

    private fun kindName(j: Job) = if (j.kind == "audio") "موسيقى" else "فيديو"

    // ───────── الصور المصغّرة ─────────
    private val thumbs = object : LruCache<String, Bitmap>(24) {}
    private val pending = HashSet<String>()

    private fun rounded(src: Bitmap, w: Int, h: Int): Bitmap {
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        c.drawRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), 18f, 18f, p)
        p.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
        val scale = maxOf(w / src.width.toFloat(), h / src.height.toFloat())
        val sw = (src.width * scale).toInt(); val sh = (src.height * scale).toInt()
        c.drawBitmap(Bitmap.createScaledBitmap(src, sw, sh, true), (w - sw) / 2f, (h - sh) / 2f, p)
        return out
    }

    private fun download(url: String): Bitmap? = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 8000
        val bytes = c.inputStream.use { it.readBytes() }
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        val ss = maxOf(1, o.outWidth / 320)
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = ss })
            ?.let { rounded(it, 208, 136) }
    } catch (_: Exception) { null }

    /** من الذاكرة فقط؛ إن لم تكن موجودة يبدأ جلبها في الخلفية ليظهر التحديث التالي بها. */
    private fun thumbAsync(url: String): Bitmap? {
        if (url.isBlank()) return null
        thumbs.get(url)?.let { return it }
        synchronized(pending) { if (!pending.add(url)) return null }
        thread(isDaemon = true, name = "notif-thumb") {
            download(url)?.let { thumbs.put(url, it) }
            synchronized(pending) { pending.remove(url) }
        }
        return null
    }

    private fun thumbSync(url: String): Bitmap? {
        if (url.isBlank()) return null
        return thumbs.get(url) ?: download(url)?.also { thumbs.put(url, it) }
    }

    // ───────── الأوامر ─────────
    private fun openApp(ctx: Context, code: Int, file: String? = null): PendingIntent {
        val i = Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra("open_library", true)
        if (file != null) i.putExtra("play_file", file)
        return PendingIntent.getActivity(ctx, code, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun action(ctx: Context, j: Job, act: String, label: String): Notification.Action {
        val i = Intent(ctx, NotifActionReceiver::class.java).setAction(act).putExtra(NotifActionReceiver.EXTRA_JOB, j.id)
        val pi = PendingIntent.getBroadcast(ctx, notifId(j) * 4 + act.hashCode().and(3), i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Action.Builder(Icon.createWithResource(ctx, R.drawable.ic_stat_rocket), label, pi).build()
    }

    private fun openAction(ctx: Context, j: Job) = Notification.Action.Builder(
        Icon.createWithResource(ctx, R.drawable.ic_stat_rocket), ctx.getString(R.string.n_open), openApp(ctx, notifId(j))).build()

    // ───────── بناء الواجهة المخصّصة ─────────
    private fun bind(ctx: Context, big: Boolean, j: Job, state: String, thumb: Bitmap?): RemoteViews {
        val rv = RemoteViews(ctx.packageName, if (big) R.layout.notif_big else R.layout.notif_small)
        if (thumb != null) rv.setImageViewBitmap(R.id.n_thumb, thumb) else rv.setImageViewResource(R.id.n_thumb, R.drawable.ic_rocket_color)

        val pct = j.progress.toInt().coerceIn(0, 100)
        val head = when (state) {
            "run" -> if (j.status == "processing") "جارٍ المعالجة…" else "جارٍ تنزيل الملف…"
            "paused" -> "متوقف مؤقتًا"
            "queued" -> if (j.status == "waiting") "إعادة محاولة تلقائية…" else "في الانتظار…"
            "done" -> "اكتمل التنزيل ✓"
            else -> "فشل التنزيل"
        }
        val sub = "${kindName(j)} • ${j.label}"
        val sizeText = when {
            state == "done" -> size(j.size)
            j.total > 0 -> ltr((if (j.totalExact) "" else "≈ ") + size(j.downloaded) + " / " + size(j.total))
            else -> ""
        }
        val extra = when (state) {
            "run" -> listOf(speed(j.speed), eta(j.eta)).filter { it.isNotEmpty() }.joinToString(" • ")
            "fail" -> (j.error ?: "").take(90)
            "queued" -> (j.note ?: "").take(90)
            else -> ""
        }

        if (big) {
            rv.setTextViewText(R.id.n_head, head)
            rv.setTextViewText(R.id.n_title, j.title)
            rv.setTextViewText(R.id.n_sub, sub)
            rv.setTextViewText(R.id.n_speed, extra)
            rv.setViewVisibility(R.id.n_speed, if (extra.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE)
        } else {
            rv.setTextViewText(R.id.n_title, j.title)
        }

        val showBar = state == "run" || state == "paused" || state == "queued"
        rv.setViewVisibility(R.id.n_bar, if (showBar) android.view.View.VISIBLE else android.view.View.GONE)
        if (showBar) rv.setProgressBar(R.id.n_bar, 100, pct, state == "queued" || (state == "run" && j.status == "processing"))
        rv.setTextViewText(R.id.n_pct, when (state) {
            "run" -> if (j.status == "processing") "…" else "$pct%"
            "paused" -> "$pct% ⏸"
            "done" -> "✓"
            "fail" -> "✗"
            else -> ""
        })
        // في الإشعار المضغوط نجمع الحجم والسرعة في سطر واحد
        rv.setTextViewText(R.id.n_size, if (big) sizeText else listOf(sizeText, if (state == "run") speed(j.speed) else if (state == "fail") extra else "").filter { it.isNotEmpty() }.joinToString(" • "))
        return rv
    }

    private fun builder(ctx: Context, channel: String, j: Job, state: String, thumb: Bitmap?): Notification.Builder {
        val b = Notification.Builder(ctx, channel)
            .setSmallIcon(R.drawable.ic_stat_rocket)
            .setColor(RED)
            .setContentTitle(j.title)
            .setContentText(when (state) { "run" -> "${j.progress.toInt()}%"; "done" -> "اكتمل التنزيل"; "paused" -> "متوقف مؤقتًا"; "queued" -> "في الانتظار"; else -> "فشل التنزيل" })
            .setStyle(Notification.DecoratedCustomViewStyle())
            .setCustomContentView(bind(ctx, false, j, state, thumb))
            .setCustomBigContentView(bind(ctx, true, j, state, thumb))
            .setGroup(GROUP)
            .setShowWhen(true)
            .setWhen((j.created * 1000).toLong())
            .setOnlyAlertOnce(true)
        if (Jobs.activeCount() == 0 && state != "run") b.setGroup(null)
        return b
    }

    /** إشعار تقدّم مستقل لكل مهمة نشطة (يُستدعى بحد أقصى مرة في الثانية). */
    fun progress(ctx: Context, active: List<Job>, queued: Int) {
        try {
            val m = nm(ctx)
            ensureChannels(ctx)
            for (j in active) {
                val b = builder(ctx, CH_PROGRESS, j, "run", thumbAsync(j.thumbnail))
                    .setOngoing(true).setCategory(Notification.CATEGORY_PROGRESS)
                    .setContentIntent(openApp(ctx, notifId(j)))
                    .setActions(action(ctx, j, NotifActionReceiver.ACTION_PAUSE, ctx.getString(R.string.n_pause)),
                        action(ctx, j, NotifActionReceiver.ACTION_CANCEL, ctx.getString(R.string.n_cancel)), openAction(ctx, j))
                m.notify(notifId(j), b.build())
            }
            m.notify(ID_PROGRESS, summary(ctx, active, queued))
        } catch (_: Exception) {}
    }

    /** الإشعار الأمامي المجمَّع: يبقي الخدمة حيّة ويلخّص الجارية. */
    fun summary(ctx: Context, active: List<Job>, queued: Int): Notification {
        ensureChannels(ctx)
        val n = active.size + queued
        val pct = if (active.isEmpty()) 0 else active.map { it.progress }.average().toInt()
        return Notification.Builder(ctx, CH_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat_rocket)
            .setColor(RED)
            .setContentTitle("صاروخ SSS — جارٍ التنزيل")
            .setContentText(if (n > 1) "$n تنزيلات • $pct%" else "$pct%")
            .setGroup(GROUP).setGroupSummary(true)
            .setOngoing(true).setOnlyAlertOnce(true)
            .setProgress(100, pct, active.isEmpty())
            .setContentIntent(openApp(ctx, 0))
            .build()
    }

    fun summaryNow(ctx: Context): Notification = summary(ctx, Jobs.activeJobs(), Jobs.queuedCount())

    /** يُستدعى عند انتهاء مهمة (اكتمال/فشل/إلغاء/إيقاف). */
    fun jobEnded(ctx: Context, j: Job) {
        try {
            val m = nm(ctx)
            ensureChannels(ctx)
            when (j.status) {
                "done" -> {
                    val b = builder(ctx, CH_DONE, j, "done", thumbSync(j.thumbnail)).setAutoCancel(true)
                        .setCategory(Notification.CATEGORY_STATUS)
                        .setContentIntent(openApp(ctx, notifId(j), j.filename))
                        .setActions(Notification.Action.Builder(Icon.createWithResource(ctx, R.drawable.ic_stat_rocket),
                            ctx.getString(R.string.n_play), openApp(ctx, notifId(j) + 1, j.filename)).build(), openAction(ctx, j))
                    m.notify(notifId(j), b.build())
                }
                "error" -> {
                    val b = builder(ctx, CH_FAILED, j, "fail", thumbSync(j.thumbnail)).setAutoCancel(true)
                        .setCategory(Notification.CATEGORY_ERROR)
                        .setContentIntent(openApp(ctx, notifId(j)))
                        .setActions(openAction(ctx, j))
                    m.notify(notifId(j), b.build())
                }
                "waiting" -> {
                    val b = builder(ctx, CH_PROGRESS, j, "queued", thumbAsync(j.thumbnail))
                        .setContentIntent(openApp(ctx, notifId(j)))
                        .setActions(action(ctx, j, NotifActionReceiver.ACTION_RESUME, ctx.getString(R.string.n_resume)),
                            action(ctx, j, NotifActionReceiver.ACTION_CANCEL, ctx.getString(R.string.n_cancel)), openAction(ctx, j))
                    m.notify(notifId(j), b.build())
                }
                "paused" -> {
                    val b = builder(ctx, CH_PROGRESS, j, "paused", thumbAsync(j.thumbnail))
                        .setContentIntent(openApp(ctx, notifId(j)))
                        .setActions(action(ctx, j, NotifActionReceiver.ACTION_RESUME, ctx.getString(R.string.n_resume)),
                            action(ctx, j, NotifActionReceiver.ACTION_CANCEL, ctx.getString(R.string.n_cancel)), openAction(ctx, j))
                    m.notify(notifId(j), b.build())
                }
                else -> m.cancel(notifId(j))   // canceled
            }
        } catch (_: Exception) {}
    }
}
