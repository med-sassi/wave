package com.wave.music

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

/**
 * Files that must survive uninstalling Wave live in the public Downloads folder:
 *   Download/Wave/Auto/     the automatic recovery package (a few generations)
 *   Download/Wave/Backups/  manually created backups
 *
 * Android 10+ : files are created through MediaStore.Downloads (no permission needed to WRITE). They stay on the
 *               phone when Wave is uninstalled. After a reinstall Wave can only SEE them if Android lets it
 *               (MediaStore ownership) or if the user allows "all files access" once (Android 11+), or READ
 *               access (Android 10). That is checked at run time; nothing here assumes it.
 * Android 8-9 : plain files in Downloads/Wave, needs the normal storage permission.
 * Every file is written as a pending item / temporary file first and published only when complete.
 */
object SharedStore {
    const val AUTO = "Auto"
    const val BACKUPS = "Backups"
    private const val ROOT = "Wave"
    private val NAME_OK = Regex("^[A-Za-z0-9_.\\-]{1,100}\\.json$")

    class Entry(val name: String, val size: Long, val modified: Long, val uri: Uri?, val file: File?)

    private fun rel(sub: String) = Environment.DIRECTORY_DOWNLOADS + "/" + ROOT + "/" + sub + "/"
    private fun dirFor(sub: String) = File(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), ROOT), sub)
    private fun granted(ctx: Context, p: String) = ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    /** Can Wave create files in Downloads/Wave right now? */
    fun canWrite(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 29) true else granted(ctx, Manifest.permission.WRITE_EXTERNAL_STORAGE)

    /** Can Wave look at every file in Downloads/Wave, also the ones from a previous installation? */
    fun canSeeAll(ctx: Context): Boolean = when {
        Build.VERSION.SDK_INT >= 30 -> try { Environment.isExternalStorageManager() } catch (e: Exception) { false }
        Build.VERSION.SDK_INT == 29 -> granted(ctx, Manifest.permission.READ_EXTERNAL_STORAGE)
        else -> granted(ctx, Manifest.permission.WRITE_EXTERNAL_STORAGE)
    }

    /** Plain files in Downloads/Wave are used whenever Android allows it (they can always be found again after a reinstall). */
    private fun usesFileIo(ctx: Context) = Build.VERSION.SDK_INT < 29 || (Build.VERSION.SDK_INT >= 30 && canSeeAll(ctx))

    @Volatile var lastError: String = ""
    fun folder(): String = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), ROOT).path

    fun status(ctx: Context): String {
        val o = JSONObject()
        o.put("sdk", Build.VERSION.SDK_INT)
        o.put("canWrite", canWrite(ctx))
        o.put("canSeeAll", canSeeAll(ctx))
        // what the user can still do to let Wave find an older package
        o.put("needs", when {
            !canWrite(ctx) -> "permission"
            canSeeAll(ctx) -> "none"
            Build.VERSION.SDK_INT >= 30 -> "allfiles"
            Build.VERSION.SDK_INT == 29 -> "permission"
            else -> "none"
        })
        o.put("mode", if (usesFileIo(ctx)) "files" else "mediastore")
        o.put("folder", folder())
        o.put("release", Build.VERSION.RELEASE ?: "")
        o.put("auto", try { list(ctx, AUTO).size } catch (e: Exception) { -1 })
        o.put("backups", try { list(ctx, BACKUPS).size } catch (e: Exception) { -1 })
        o.put("error", lastError)
        return o.toString()
    }

    fun list(ctx: Context, sub: String): List<Entry> {
        val out = LinkedHashMap<String, Entry>()
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                val cols = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED)
                ctx.contentResolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cols,
                    MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?", arrayOf(rel(sub).trimEnd('/') + "%"), null)?.use { c ->
                    while (c.moveToNext()) {
                        val name = c.getString(1) ?: continue
                        if (!NAME_OK.matches(name)) continue
                        out[name] = Entry(name, c.getLong(2), c.getLong(3) * 1000L, ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0)), null)
                    }
                }
            } catch (e: Exception) { }
        }
        if (usesFileIo(ctx)) {
            try {
                dirFor(sub).listFiles { f -> f.isFile && NAME_OK.matches(f.name) }?.forEach { f ->
                    if (!out.containsKey(f.name)) out[f.name] = Entry(f.name, f.length(), f.lastModified(), null, f)
                }
            } catch (e: Exception) { }
        }
        return out.values.toList()
    }

    private fun freeBytes(): Long = try { StatFs(Environment.getExternalStorageDirectory().path).availableBytes } catch (e: Exception) { Long.MAX_VALUE }

    /** "ok", "exists", "badname", "denied", "nospace" or "error". "ok" only after the file was read back completely. */
    fun write(ctx: Context, sub: String, name: String, bytes: ByteArray): String {
        if (!NAME_OK.matches(name)) return "badname"
        if (!canWrite(ctx)) { lastError = "no write access"; return "denied" }
        if (list(ctx, sub).any { it.name == name }) return "exists"
        if (freeBytes() < bytes.size * 2L + 2_000_000L) { lastError = "not enough space"; return "nospace" }
        var r = "error"
        if (usesFileIo(ctx)) {
            r = writeFile(ctx, sub, name, bytes)
            if (r == "error" && Build.VERSION.SDK_INT >= 29) r = writeMediaStore(ctx, sub, name, bytes)
        } else if (Build.VERSION.SDK_INT >= 29) r = writeMediaStore(ctx, sub, name, bytes)
        if (r != "ok") return r
        // verify: the file must be listed and read back with exactly the bytes that were written
        val back = try { readBytes(ctx, sub, name) } catch (e: Exception) { null }
        if (back == null || !back.contentEquals(bytes)) {
            lastError = "saved file could not be read back"
            delete(ctx, sub, name)
            return "error"
        }
        lastError = ""
        return "ok"
    }

    private fun writeMediaStore(ctx: Context, sub: String, name: String, bytes: ByteArray): String {
        val r = ctx.contentResolver
        var uri: Uri? = null
        return try {
            val v = ContentValues()
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            v.put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, rel(sub))
            v.put(MediaStore.MediaColumns.IS_PENDING, 1)
            uri = r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: return "error"
            val os = r.openOutputStream(uri, "w") ?: throw IOException("no stream")
            os.use { s -> s.write(bytes); s.flush(); (s as? FileOutputStream)?.fd?.sync() }
            // only now is the file made visible; check that all of it arrived
            val size = r.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
            if (size != bytes.size.toLong()) { r.delete(uri, null, null); lastError = "MediaStore file incomplete"; return "error" }
            val done = ContentValues(); done.put(MediaStore.MediaColumns.IS_PENDING, 0)
            if (r.update(uri, done, null, null) < 1) { r.delete(uri, null, null); return "error" }
            "ok"
        } catch (e: Exception) {
            try { if (uri != null) r.delete(uri, null, null) } catch (e2: Exception) { }
            val m = (e.message ?: "").lowercase()
            lastError = e.message ?: "MediaStore error"
            if (m.contains("enospc") || m.contains("no space")) "nospace" else "error"
        }
    }

    private fun writeFile(ctx: Context, sub: String, name: String, bytes: ByteArray): String {
        val d = dirFor(sub)
        return try {
            if (!d.exists() && !d.mkdirs() && !d.exists()) { lastError = "cannot create " + d.path; return "error" }
            val tmp = File(d, "$name.tmp")
            FileOutputStream(tmp).use { it.write(bytes); it.fd.sync() }
            val f = File(d, name)
            if (tmp.length() != bytes.size.toLong() || !tmp.renameTo(f)) { tmp.delete(); lastError = "file write incomplete"; "error" }
            else { try { MediaScannerConnection.scanFile(ctx, arrayOf(f.path), null, null) } catch (e: Exception) { }; "ok" }
        } catch (e: IOException) {
            val m = (e.message ?: "").lowercase()
            lastError = e.message ?: "io error"
            if (m.contains("enospc") || m.contains("no space")) "nospace" else "error"
        } catch (e: Exception) { lastError = e.message ?: "error"; "error" }
    }

    private fun readBytes(ctx: Context, sub: String, name: String): ByteArray? {
        val e = list(ctx, sub).firstOrNull { it.name == name } ?: return null
        return if (e.uri != null) ctx.contentResolver.openInputStream(e.uri)?.use { it.readBytes() } else e.file?.readBytes()
    }

    fun read(ctx: Context, sub: String, name: String): String? {
        val e = list(ctx, sub).firstOrNull { it.name == name } ?: return null
        return try {
            if (e.uri != null) ctx.contentResolver.openInputStream(e.uri)?.use { String(it.readBytes(), Charsets.UTF_8) }
            else e.file?.readText(Charsets.UTF_8)
        } catch (e2: Exception) { null }
    }

    /** False when Android does not allow Wave to delete this file (for example one left by an older installation). */
    fun delete(ctx: Context, sub: String, name: String): Boolean {
        val e = list(ctx, sub).firstOrNull { it.name == name } ?: return false
        return try {
            if (e.uri != null) ctx.contentResolver.delete(e.uri, null, null) > 0 else (e.file?.delete() ?: false)
        } catch (ex: Exception) { false }
    }

    /** Header fields read from the start of a file: formatVersion, appVersion, created. */
    fun head(ctx: Context, e: Entry): JSONObject {
        val o = JSONObject()
        try {
            val s = (if (e.uri != null) ctx.contentResolver.openInputStream(e.uri) else e.file?.inputStream()) ?: return o
            val text = s.bufferedReader(Charsets.UTF_8).use { r -> val b = CharArray(700); val n = r.read(b); if (n > 0) String(b, 0, n) else "" }
            Regex("\"formatVersion\"\\s*:\\s*(\\d+)").find(text)?.let { o.put("fv", it.groupValues[1].toInt()) }
            Regex("\"appVersion\"\\s*:\\s*\"([^\"]*)\"").find(text)?.let { o.put("av", it.groupValues[1]) }
            Regex("\"created\"\\s*:\\s*\"([^\"]*)\"").find(text)?.let { o.put("created", it.groupValues[1]) }
        } catch (ex: Exception) { }
        return o
    }

    fun listJson(ctx: Context, sub: String, newest: (Entry) -> Long): JSONArray {
        val out = JSONArray()
        for (e in list(ctx, sub).sortedWith(compareByDescending<Entry> { newest(it) }.thenByDescending { it.name })) {
            val o = head(ctx, e)
            o.put("name", e.name); o.put("size", e.size); o.put("modified", e.modified)
            out.put(o)
        }
        return out
    }

    /** Recovery package: name carries the time it was written, so the newest is always known. */
    private val AUTO_TS = Regex("^WaveData_(\\d+)\\.json$")
    fun autoStamp(e: Entry): Long = AUTO_TS.find(e.name)?.groupValues?.get(1)?.toLongOrNull() ?: e.modified

    fun autoWrite(ctx: Context, json: String): String {
        val bytes = json.toByteArray(Charsets.UTF_8)
        val r = write(ctx, AUTO, "WaveData_" + System.currentTimeMillis() + ".json", bytes)
        if (r != "ok") return r
        // the new package is complete: only now may old generations go (keep the 3 newest)
        try {
            list(ctx, AUTO).filter { AUTO_TS.matches(it.name) }.sortedByDescending { autoStamp(it) }.drop(3).forEach { delete(ctx, AUTO, it.name) }
        } catch (e: Exception) { }
        return "ok"
    }
}
