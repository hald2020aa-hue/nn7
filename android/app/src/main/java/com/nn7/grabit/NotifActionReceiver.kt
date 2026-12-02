package com.nn7.grabit

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** أزرار الإشعار: إلغاء / إيقاف مؤقت / استئناف تنزيل بعينه. */
class NotifActionReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        val id = i.getStringExtra(EXTRA_JOB) ?: return
        when (i.action) {
            ACTION_CANCEL -> Jobs.cancel(id)
            ACTION_PAUSE -> Jobs.pause(id)
            ACTION_RESUME -> Jobs.resume(id)
        }
    }

    companion object {
        const val ACTION_CANCEL = "com.nn7.grabit.NOTIF_CANCEL"
        const val ACTION_PAUSE = "com.nn7.grabit.NOTIF_PAUSE"
        const val ACTION_RESUME = "com.nn7.grabit.NOTIF_RESUME"
        const val EXTRA_JOB = "job"
    }
}
