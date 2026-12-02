package com.nn7.grabit

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent

/** إشعارات التقدّم (الدائم) والاكتمال. */
object Notifier {
    const val CH_PROGRESS = "downloads"
    const val CH_DONE = "done"
    const val ID_PROGRESS = 1

    private fun nm(ctx: Context) = ctx.getSystemService(NotificationManager::class.java)

    fun ensureChannels(ctx: Context) {
        val m = nm(ctx)
        m.createNotificationChannel(NotificationChannel(CH_PROGRESS, "التنزيلات الجارية", NotificationManager.IMPORTANCE_LOW))
        m.createNotificationChannel(NotificationChannel(CH_DONE, "اكتمال التنزيل", NotificationManager.IMPORTANCE_DEFAULT))
    }

    private fun openApp(ctx: Context, library: Boolean): PendingIntent {
        val i = Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (library) i.putExtra("open_library", true)
        return PendingIntent.getActivity(ctx, if (library) 1 else 0, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    fun progressNotification(ctx: Context, count: Int, pct: Int): Notification {
        ensureChannels(ctx)
        val b = Notification.Builder(ctx, CH_PROGRESS)
            .setContentTitle("Grabit — جارٍ التنزيل")
            .setContentText(if (count > 1) "$count ملفات • $pct%" else "$pct%")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp(ctx, true))
        b.setProgress(100, pct, pct <= 0)
        return b.build()
    }

    /** يحدّث الإشعار الدائم لخدمة المقدّمة (نفس المعرّف). */
    fun progress(ctx: Context, count: Int, pct: Int) {
        try { nm(ctx).notify(ID_PROGRESS, progressNotification(ctx, count, pct)) } catch (_: Exception) {}
    }

    fun finished(ctx: Context, title: String, ok: Boolean) {
        try {
            if (!nm(ctx).areNotificationsEnabled()) return
            ensureChannels(ctx)
            val n = Notification.Builder(ctx, CH_DONE)
                .setContentTitle(if (ok) "اكتمل التنزيل" else "فشل التنزيل")
                .setContentText(title)
                .setSmallIcon(if (ok) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error)
                .setAutoCancel(true)
                .setContentIntent(openApp(ctx, true))
                .build()
            nm(ctx).notify((System.nanoTime() % 1_000_000_000L).toInt() + 100, n)
        } catch (_: Exception) {}
    }
}
