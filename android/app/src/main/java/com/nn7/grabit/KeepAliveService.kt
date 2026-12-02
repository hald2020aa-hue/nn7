package com.nn7.grabit

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder

/** خدمة أمامية تُبقي التنزيلات شغّالة عند خروج المستخدم من التطبيق. */
class KeepAliveService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(Notifier.ID_PROGRESS, Notifier.progressNotification(this, 1, 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        return START_NOT_STICKY
    }

    companion object {
        fun update(ctx: Context, active: Int) {
            val i = Intent(ctx, KeepAliveService::class.java)
            try {
                if (active > 0) ctx.startForegroundService(i) else ctx.stopService(i)
            } catch (_: Exception) { /* التطبيق في الخلفية ولا يُسمح ببدء خدمة أمامية */ }
        }
    }
}
