package com.nn7.grabit

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.InputStream

/** حفظ الملفات في «التنزيلات/Grabit» عبر MediaStore (لا يحتاج أذونات تخزين على Android 10+). */
object Media {
    private val VIDEO = setOf("mp4", "mkv", "webm", "mov", "m4v", "avi", "flv", "3gp")
    private val AUDIO = setOf("mp3", "m4a", "aac", "opus", "ogg", "wav", "flac", "weba")
    private val COLLECTION: Uri get() = MediaStore.Downloads.EXTERNAL_CONTENT_URI
    private const val REL = "Download/Grabit"

    fun kindOf(name: String): String? = when (name.substringAfterLast('.', "").lowercase()) {
        in VIDEO -> "video"
        in AUDIO -> "audio"
        else -> null
    }

    fun mimeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "mp4", "m4v" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "aac" -> "audio/aac"
        "opus", "ogg" -> "audio/ogg"
        "wav" -> "audio/wav"
        "flac" -> "audio/flac"
        else -> "application/octet-stream"
    }

    /** ينسخ الملف إلى التنزيلات ويُرجع الاسم النهائي (قد يضيف MediaStore رقمًا عند التكرار). */
    fun export(ctx: Context, src: File): String {
        val cr = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, src.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeOf(src.name))
            put(MediaStore.MediaColumns.RELATIVE_PATH, REL)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = cr.insert(COLLECTION, values) ?: throw UserError("تعذّر إنشاء الملف في مجلد التنزيلات", 500)
        try {
            cr.openOutputStream(uri)!!.use { out -> src.inputStream().use { it.copyTo(out, 1 shl 16) } }
            cr.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            cr.delete(uri, null, null)
            throw UserError("تعذّر حفظ الملف: ${e.message}", 500)
        }
        cr.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) return it.getString(0)
        }
        return src.name
    }

    class Item(val id: Long, val name: String, val size: Long, val mtime: Long) {
        val uri: Uri get() = ContentUris.withAppendedId(COLLECTION, id)
    }

    private fun query(ctx: Context, extraSel: String? = null, extraArg: String? = null): List<Item> {
        val sel = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?" + (extraSel?.let { " AND $it" } ?: "")
        val args = listOfNotNull("$REL%", extraArg).toTypedArray()
        val out = ArrayList<Item>()
        ctx.contentResolver.query(
            COLLECTION,
            arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED),
            sel, args, "${MediaStore.MediaColumns.DATE_MODIFIED} DESC",
        )?.use { c ->
            while (c.moveToNext()) out.add(Item(c.getLong(0), c.getString(1), c.getLong(2), c.getLong(3)))
        }
        return out
    }

    fun list(ctx: Context): JSONArray {
        val titles = HashMap<String, Pair<String, String>>()
        val a = Jobs.list()
        for (i in 0 until a.length()) {
            val j = a.getJSONObject(i)
            if (!j.isNull("filename")) titles[j.getString("filename")] = j.getString("title") to j.getString("thumbnail")
        }
        val out = JSONArray()
        for (it in query(ctx)) {
            val k = kindOf(it.name) ?: continue
            val m = titles[it.name]
            out.put(JSONObject().put("name", it.name).put("title", m?.first ?: it.name.substringBeforeLast('.'))
                .put("thumbnail", m?.second ?: "").put("kind", k).put("size", it.size).put("mtime", it.mtime))
        }
        return out
    }

    fun find(ctx: Context, name: String): Item? =
        query(ctx, "${MediaStore.MediaColumns.DISPLAY_NAME} = ?", name).firstOrNull()

    fun delete(ctx: Context, name: String): Boolean {
        val item = find(ctx, name) ?: return false
        return ctx.contentResolver.delete(item.uri, null, null) > 0
    }

    /** يفتح الملف من بايت معيّن؛ يُغلق الواصف عند إغلاق المجرى. */
    fun open(ctx: Context, item: Item, from: Long): InputStream {
        val pfd: ParcelFileDescriptor = ctx.contentResolver.openFileDescriptor(item.uri, "r") ?: throw UserError("تعذّر فتح الملف", 500)
        val fis = FileInputStream(pfd.fileDescriptor)
        if (from > 0) fis.channel.position(from)
        return object : InputStream() {
            override fun read() = fis.read()
            override fun read(b: ByteArray, off: Int, len: Int) = fis.read(b, off, len)
            override fun available() = fis.available()
            override fun close() { try { fis.close() } finally { pfd.close() } }
        }
    }
}
