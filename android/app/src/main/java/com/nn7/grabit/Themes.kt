package com.nn7.grabit

import android.graphics.Color

/** ألوان الثيمات للأجزاء الأصلية (المتصفح وشريط الحالة)؛ تطابق متغيرات static/style.css. */
object Themes {
    class T(val bg: Int, val card: Int, val accent: Int, val ink: Int)

    fun get(name: String): T = when (name) {
        "amoled" -> T(Color.parseColor("#000000"), Color.parseColor("#141414"), Color.parseColor("#FFFFFF"), Color.parseColor("#000000"))
        "classic" -> T(Color.parseColor("#0E0E10"), Color.parseColor("#202025"), Color.parseColor("#F6B900"), Color.parseColor("#1A1400"))
        else -> T(Color.parseColor("#050507"), Color.parseColor("#14101C"), Color.parseColor("#FF1744"), Color.parseColor("#FFFFFF"))
    }
}
