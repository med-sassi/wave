package com.wave.music

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

/**
 * Manual backups go to Downloads/Wave/Backups through SharedStore (they survive uninstalling Wave). Backups made by Wave 3.13 in private storage (files/backups) are still listed.
 * A backup is written to a temporary file first and renamed only when it is complete, so a failed write
 * can never damage an existing backup. They are removed if Wave is uninstalled or its data is cleared.
 */
object BackupStore {
    private const val DIR = "backups"
    private val NAME_OK = Regex("^[A-Za-z0-9_.\\-]{1,100}\\.json$")

    private fun dir(ctx: Context): File = File(ctx.filesDir, DIR).apply { mkdirs() }

    private fun fileFor(ctx: Context, name: String): File? =
        if (NAME_OK.matches(name) && !name.contains("..")) File(dir(ctx), name) else null

    /** Manual backups: Downloads/Wave/Backups (survives uninstalling). Older 3.13 backups in private storage are still listed. */
    fun list(ctx: Context): String {
        val shared = SharedStore.listJson(ctx, SharedStore.BACKUPS) { it.modified }
        val names = HashSet<String>()
        val all = ArrayList<JSONObject>()
        for (i in 0 until shared.length()) { val o = shared.getJSONObject(i); o.put("where", "shared"); names.add(o.getString("name")); all.add(o) }
        val priv = JSONArray(listPrivate(ctx))
        for (i in 0 until priv.length()) { val o = priv.getJSONObject(i); if (names.add(o.getString("name"))) { o.put("where", "private"); all.add(o) } }
        all.sortWith(compareByDescending<JSONObject> { it.optLong("modified") }.thenByDescending { it.optString("name") })
        val out = JSONArray(); all.forEach { out.put(it) }
        return out.toString()
    }

    /** Everything the Backup page needs from one pass over the folders. No file is read in full. */
    fun index(ctx: Context): String {
        val o = JSONObject()
        o.put("backups", JSONArray(list(ctx)))
        o.put("auto", SharedStore.listJson(ctx, SharedStore.AUTO) { SharedStore.autoStamp(it) })
        o.put("status", JSONObject(SharedStore.status(ctx, false)))
        return o.toString()
    }

    private fun listPrivate(ctx: Context): String {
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
                Regex("\"sig\"\\s*:\\s*\"([0-9a-f.]+)\"").find(head)?.let { o.put("sg", it.groupValues[1]) }
            } catch (e: Exception) { }
            out.put(o)
        }
        return out.toString()
    }

    /** "ok", "exists", "badname", "nospace" or "error". Never touches other backups. */
    fun write(ctx: Context, name: String, json: String): String {
        if (!NAME_OK.matches(name) || name.contains("..")) return "badname"
        val r = SharedStore.write(ctx, SharedStore.BACKUPS, name, json.toByteArray(Charsets.UTF_8))
        if (r == "ok" || r == "exists" || r == "nospace") return r
        // shared storage not available (for example the storage permission was refused): keep it private rather than lose it
        return writePrivate(ctx, name, json)
    }

    private fun writePrivate(ctx: Context, name: String, json: String): String {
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

    fun read(ctx: Context, name: String): String {
        val s = SharedStore.read(ctx, SharedStore.BACKUPS, name)
        if (s != null) return s
        return try { fileFor(ctx, name)?.takeIf { it.isFile }?.readText(Charsets.UTF_8) ?: "" } catch (e: Exception) { "" }
    }

    fun delete(ctx: Context, name: String): Boolean {
        if (SharedStore.delete(ctx, SharedStore.BACKUPS, name)) return true
        return try { fileFor(ctx, name)?.takeIf { it.isFile }?.delete() ?: false } catch (e: Exception) { false }
    }

    /** request: [{"src":"manual"|"auto","name":…}] → {"removed":[…],"failed":[…]} */
    fun deleteMany(ctx: Context, request: String): String {
        val a = JSONArray(request)
        val auto = HashSet<String>(); val manual = HashSet<String>()
        for (i in 0 until a.length()) { val o = a.getJSONObject(i); (if (o.optString("src") == "auto") auto else manual).add(o.getString("name")) }
        val failed = HashSet<String>()
        if (auto.isNotEmpty()) failed.addAll(SharedStore.deleteMany(ctx, SharedStore.AUTO, auto))
        if (manual.isNotEmpty()) SharedStore.deleteMany(ctx, SharedStore.BACKUPS, manual).forEach { n ->
            val f = fileFor(ctx, n)
            if (f == null || !f.isFile || !f.delete()) failed.add(n)
        }
        val removed = JSONArray(); val kept = JSONArray()
        (auto + manual).forEach { if (it in failed) kept.put(it) else removed.put(it) }
        return JSONObject().put("removed", removed).put("failed", kept).toString()
    }

    fun cacheBytes(ctx: Context): Long {
        val d = File(ctx.cacheDir, "art2")
        return d.listFiles()?.sumOf { it.length() } ?: 0L
    }

    fun clearCache(ctx: Context): Boolean = try {
        File(ctx.cacheDir, "art2").listFiles()?.forEach { it.delete() }
        true
    } catch (e: Exception) { false }
}
