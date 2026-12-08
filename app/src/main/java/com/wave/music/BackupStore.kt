package com.wave.music

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

/**
 * Backups live in Wave's private storage (files/backups). No file picker, no external storage permission.
 * A backup is written to a temporary file first and renamed only when it is complete, so a failed write
 * can never damage an existing backup. They are removed if Wave is uninstalled or its data is cleared.
 */
object BackupStore {
    private const val DIR = "backups"
    private val NAME_OK = Regex("^[A-Za-z0-9_.\\-]{1,100}\\.json$")

    private fun dir(ctx: Context): File = File(ctx.filesDir, DIR).apply { mkdirs() }

    private fun fileFor(ctx: Context, name: String): File? =
        if (NAME_OK.matches(name) && !name.contains("..")) File(dir(ctx), name) else null

    /** Newest first. Each entry: name, size, modified and (read from the start of the file) fv, av, created. */
    fun list(ctx: Context): String {
        val d = dir(ctx)
        val now = System.currentTimeMillis()
        d.listFiles { f -> f.isFile && f.name.endsWith(".tmp") && now - f.lastModified() > 60_000 }?.forEach { it.delete() }
        val files = d.listFiles { f -> f.isFile && f.name.endsWith(".json") }
            ?.sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
            ?: emptyList()
        val out = JSONArray()
        for (f in files) {
            val o = JSONObject()
            o.put("name", f.name)
            o.put("size", f.length())
            o.put("modified", f.lastModified())
            try {
                val head = f.bufferedReader(Charsets.UTF_8).use { r ->
                    val buf = CharArray(700)
                    val n = r.read(buf)
                    if (n > 0) String(buf, 0, n) else ""
                }
                Regex("\"formatVersion\"\\s*:\\s*(\\d+)").find(head)?.let { o.put("fv", it.groupValues[1].toInt()) }
                Regex("\"appVersion\"\\s*:\\s*\"([^\"]*)\"").find(head)?.let { o.put("av", it.groupValues[1]) }
                Regex("\"created\"\\s*:\\s*\"([^\"]*)\"").find(head)?.let { o.put("created", it.groupValues[1]) }
            } catch (e: Exception) { }
            out.put(o)
        }
        return out.toString()
    }

    /** "ok", "exists", "badname", "nospace" or "error". Never touches other backups. */
    fun write(ctx: Context, name: String, json: String): String {
        val f = fileFor(ctx, name) ?: return "badname"
        if (f.exists()) return "exists"
        val bytes = json.toByteArray(Charsets.UTF_8)
        val d = dir(ctx)
        if (d.usableSpace < bytes.size * 2L + 2_000_000L) return "nospace"
        val tmp = File(d, "$name.tmp")
        return try {
            FileOutputStream(tmp).use { it.write(bytes); it.fd.sync() }
            if (tmp.length() != bytes.size.toLong() || !tmp.renameTo(f)) { tmp.delete(); "error" } else "ok"
        } catch (e: IOException) {
            tmp.delete()
            val m = (e.message ?: "").lowercase()
            if (m.contains("enospc") || m.contains("no space")) "nospace" else "error"
        } catch (e: Exception) {
            tmp.delete(); "error"
        }
    }

    fun read(ctx: Context, name: String): String = try {
        fileFor(ctx, name)?.takeIf { it.isFile }?.readText(Charsets.UTF_8) ?: ""
    } catch (e: Exception) { "" }

    fun delete(ctx: Context, name: String): Boolean = try {
        fileFor(ctx, name)?.takeIf { it.isFile }?.delete() ?: false
    } catch (e: Exception) { false }

    fun cacheBytes(ctx: Context): Long {
        val d = File(ctx.cacheDir, "art2")
        return d.listFiles()?.sumOf { it.length() } ?: 0L
    }

    fun clearCache(ctx: Context): Boolean = try {
        File(ctx.cacheDir, "art2").listFiles()?.forEach { it.delete() }
        true
    } catch (e: Exception) { false }
}
