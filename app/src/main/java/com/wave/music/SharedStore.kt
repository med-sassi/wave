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
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.content.Intent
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

    class Entry(val name: String, val size: Long, val modified: Long, val uri: Uri?, val file: File?, val doc: Boolean = false)

    private fun rel(sub: String) = Environment.DIRECTORY_DOWNLOADS + "/" + ROOT + "/" + sub + "/"
    private fun dirFor(sub: String) = File(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), ROOT), sub)
    private fun granted(ctx: Context, p: String) = ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    /** Can Wave create files in Downloads/Wave right now? */
    fun canWrite(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 29) true else granted(ctx, Manifest.permission.WRITE_EXTERNAL_STORAGE)

    // ---- Android 11+: the person picks the Wave folder once in Android's own folder screen (Storage Access Framework) ----
    private const val AUTH = "com.android.externalstorage.documents"
    const val TREE_DOC = "primary:Download/Wave"
    private const val PREF = "wave_native"
    private const val KEY_TREE = "tree_uri"

    fun pickerStart(): Uri = DocumentsContract.buildDocumentUri(AUTH, TREE_DOC)

    fun treeUri(ctx: Context): Uri? {
        if (Build.VERSION.SDK_INT < 30) return null
        return try {
            val str = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_TREE, null) ?: return null
            val u = Uri.parse(str)
            if (ctx.contentResolver.persistedUriPermissions.any { it.uri == u && it.isReadPermission && it.isWritePermission }) u else null
        } catch (e: Exception) { null }
    }

    /** Remembers the chosen folder. Only Downloads/Wave is accepted. */
    fun saveTree(ctx: Context, uri: Uri): Boolean = try {
        if (DocumentsContract.getTreeDocumentId(uri) != TREE_DOC) false
        else {
            ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(KEY_TREE, uri.toString()).apply()
            true
        }
    } catch (e: Exception) { lastError = "folder not accepted: " + (e.message ?: ""); false }

    /** Makes sure Downloads/Wave exists so Android's folder screen can open straight on it. */
    fun ensureFolder(ctx: Context) {
        if (Build.VERSION.SDK_INT < 29) return
        try {
            val r = ctx.contentResolver
            val v = ContentValues()
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, "Wave_folder_info.txt")
            v.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + ROOT + "/")
            val exists = r.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.MediaColumns._ID),
                MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ? AND " + MediaStore.MediaColumns.DISPLAY_NAME + " = ?",
                arrayOf(Environment.DIRECTORY_DOWNLOADS + "/" + ROOT + "%", "Wave_folder_info.txt"), null)?.use { it.count > 0 } ?: false
            if (exists) return
            val u = r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: return
            r.openOutputStream(u, "w")?.use { it.write("This folder holds Wave's saved data and backups. Please do not delete it.\n".toByteArray()) }
        } catch (e: Exception) { }
    }

    private class Child(val docId: String, val name: String, val mime: String, val size: Long, val mod: Long)

    private fun children(ctx: Context, tree: Uri, parent: String): List<Child> {
        val out = ArrayList<Child>()
        try {
            val u = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
            val cols = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            ctx.contentResolver.query(u, cols, null, null, null)?.use { c ->
                while (c.moveToNext()) out.add(Child(c.getString(0), c.getString(1) ?: "", c.getString(2) ?: "", c.getLong(3), c.getLong(4)))
            }
        } catch (e: Exception) { }
        return out
    }

    private fun subDirId(ctx: Context, tree: Uri, sub: String, create: Boolean): String? {
        val root = DocumentsContract.getTreeDocumentId(tree)
        children(ctx, tree, root).firstOrNull { it.name == sub && it.mime == DocumentsContract.Document.MIME_TYPE_DIR }?.let { return it.docId }
        if (!create) return null
        return try {
            val parent = DocumentsContract.buildDocumentUriUsingTree(tree, root)
            val u = DocumentsContract.createDocument(ctx.contentResolver, parent, DocumentsContract.Document.MIME_TYPE_DIR, sub) ?: return null
            DocumentsContract.getDocumentId(u)
        } catch (e: Exception) { null }
    }

    private fun writeTree(ctx: Context, tree: Uri, sub: String, name: String, bytes: ByteArray): String {
        val r = ctx.contentResolver
        var tmp: Uri? = null
        return try {
            val dirId = subDirId(ctx, tree, sub, true) ?: run { lastError = "cannot open folder " + sub; return "error" }
            val parent = DocumentsContract.buildDocumentUriUsingTree(tree, dirId)
            tmp = DocumentsContract.createDocument(r, parent, "application/octet-stream", "$name.tmp") ?: run { lastError = "cannot create file"; return "error" }
            r.openOutputStream(tmp, "w")?.use { s -> s.write(bytes); s.flush(); (s as? FileOutputStream)?.fd?.sync() } ?: throw IOException("no stream")
            val done = DocumentsContract.renameDocument(r, tmp, name)
            if (done == null) { DocumentsContract.deleteDocument(r, tmp); lastError = "cannot finish file"; return "error" }
            "ok"
        } catch (e: Exception) {
            try { if (tmp != null) DocumentsContract.deleteDocument(r, tmp) } catch (e2: Exception) { }
            val m = (e.message ?: "").lowercase()
            lastError = e.message ?: "folder write error"
            if (m.contains("enospc") || m.contains("no space")) "nospace" else "error"
        }
    }

    /** Can Wave look at the files of a previous installation? */
    fun canSeeAll(ctx: Context): Boolean = when {
        Build.VERSION.SDK_INT >= 30 -> treeUri(ctx) != null
        Build.VERSION.SDK_INT == 29 -> granted(ctx, Manifest.permission.READ_EXTERNAL_STORAGE)
        else -> granted(ctx, Manifest.permission.WRITE_EXTERNAL_STORAGE)
    }

    /** Plain files in Downloads/Wave are used whenever Android allows it (they can always be found again after a reinstall). */
    private fun usesFileIo(ctx: Context) = Build.VERSION.SDK_INT < 29

    @Volatile var lastError: String = ""
    fun folder(): String = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), ROOT).path

    fun status(ctx: Context, withCounts: Boolean = true): String {
        val o = JSONObject()
        o.put("sdk", Build.VERSION.SDK_INT)
        o.put("canWrite", canWrite(ctx))
        o.put("canSeeAll", canSeeAll(ctx))
        // what the user can still do to let Wave find an older package
        o.put("needs", when {
            !canWrite(ctx) -> "permission"
            canSeeAll(ctx) -> "none"
            Build.VERSION.SDK_INT >= 30 -> "folder"
            Build.VERSION.SDK_INT == 29 -> "permission"
            else -> "none"
        })
        o.put("mode", if (usesFileIo(ctx)) "files" else if (treeUri(ctx) != null) "folder" else "mediastore")
        o.put("folder", folder())
        o.put("folderExists", try { File(folder()).exists() } catch (e: Exception) { true })
        o.put("release", Build.VERSION.RELEASE ?: "")
        if (withCounts) {                       // counting means listing the folders again; the index call already has the lists
            o.put("auto", try { list(ctx, AUTO).size } catch (e: Exception) { -1 })
            o.put("backups", try { list(ctx, BACKUPS).size } catch (e: Exception) { -1 })
        }
        o.put("audioRead", canReadAudio(ctx))
        val ac = audioEntries(ctx, AUTO).size
        o.put("audioCopies", ac)
        o.put("reinstallSafe", ac > 0 || treeUri(ctx) != null)
        o.put("error", lastError)
        return o.toString()
    }

    // ---- picker-free tier: Music/Wave/Data/<sub>/ in the MediaStore AUDIO collection ----
    // Wave already holds the music permission (READ_MEDIA_AUDIO / READ_EXTERNAL_STORAGE). With it Android lets an app read EVERY audio
    // entry, including the ones a previous installation of Wave created, so these copies can be found again after a reinstall without
    // any folder screen. The entries are marked "not music" and Wave's own library scan ignores them.
    private const val AUDIO_SUFFIX = ".mp3"
    private fun audioRel(sub: String) = Environment.DIRECTORY_MUSIC + "/" + ROOT + "/Data/" + sub + "/"

    fun canReadAudio(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 33) granted(ctx, Manifest.permission.READ_MEDIA_AUDIO) else granted(ctx, Manifest.permission.READ_EXTERNAL_STORAGE)

    private fun audioEntries(ctx: Context, sub: String): List<Entry> {
        val out = ArrayList<Entry>()
        if (Build.VERSION.SDK_INT < 29) return out
        try {
            val cols = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED)
            ctx.contentResolver.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cols,
                MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?", arrayOf(audioRel(sub).trimEnd('/') + "%"), null)?.use { c ->
                while (c.moveToNext()) {
                    val disp = c.getString(1) ?: continue
                    if (!disp.endsWith(AUDIO_SUFFIX)) continue
                    val name = disp.removeSuffix(AUDIO_SUFFIX)
                    if (!NAME_OK.matches(name)) continue
                    out.add(Entry(name, c.getLong(2), c.getLong(3) * 1000L, ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, c.getLong(0)), null))
                }
            }
        } catch (e: Exception) { }
        return out
    }

    private fun writeAudio(ctx: Context, sub: String, name: String, bytes: ByteArray): String {
        if (Build.VERSION.SDK_INT < 29) return "skip"
        val r = ctx.contentResolver
        var uri: Uri? = null
        return try {
            val v = ContentValues()
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name + AUDIO_SUFFIX)
            v.put(MediaStore.MediaColumns.MIME_TYPE, "audio/mpeg")
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, audioRel(sub))
            v.put(MediaStore.Audio.Media.IS_MUSIC, 0)
            v.put(MediaStore.MediaColumns.IS_PENDING, 1)
            uri = r.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, v) ?: return "error"
            val os = r.openOutputStream(uri, "w") ?: throw IOException("no stream")
            os.use { s -> s.write(bytes); s.flush(); (s as? FileOutputStream)?.fd?.sync() }
            val size = r.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
            if (size != bytes.size.toLong()) { r.delete(uri, null, null); return "error" }
            val done = ContentValues(); done.put(MediaStore.MediaColumns.IS_PENDING, 0)
            if (r.update(uri, done, null, null) < 1) { r.delete(uri, null, null); return "error" }
            "ok"
        } catch (e: Exception) {
            try { if (uri != null) r.delete(uri, null, null) } catch (e2: Exception) { }
            audioError = e.message ?: "audio store error"
            val m = (e.message ?: "").lowercase()
            if (m.contains("enospc") || m.contains("no space")) "nospace" else "error"
        }
    }
    @Volatile var audioError: String = ""

    /** Every copy of every file (the same name can exist in several places). Best place first. */
    private fun listAll(ctx: Context, sub: String): List<Entry> {
        val all = ArrayList<Entry>()
        val tree = treeUri(ctx)
        if (tree != null) {
            try {
                val dir = subDirId(ctx, tree, sub, false)
                if (dir != null) children(ctx, tree, dir).forEach { c ->
                    if (c.mime != DocumentsContract.Document.MIME_TYPE_DIR && NAME_OK.matches(c.name))
                        all.add(Entry(c.name, c.size, c.mod, DocumentsContract.buildDocumentUriUsingTree(tree, c.docId), null, true))
                }
            } catch (e: Exception) { }
        }
        all.addAll(audioEntries(ctx, sub))
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                val cols = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED)
                ctx.contentResolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cols,
                    MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?", arrayOf(rel(sub).trimEnd('/') + "%"), null)?.use { c ->
                    while (c.moveToNext()) {
                        val name = c.getString(1) ?: continue
                        if (!NAME_OK.matches(name)) continue
                        all.add(Entry(name, c.getLong(2), c.getLong(3) * 1000L, ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0)), null))
                    }
                }
            } catch (e: Exception) { }
        }
        if (usesFileIo(ctx)) {
            try {
                dirFor(sub).listFiles { f -> f.isFile && NAME_OK.matches(f.name) }?.forEach { f -> all.add(Entry(f.name, f.length(), f.lastModified(), null, f)) }
            } catch (e: Exception) { }
        }
        return all
    }

    fun list(ctx: Context, sub: String): List<Entry> {
        val out = LinkedHashMap<String, Entry>()
        for (e in listAll(ctx, sub)) if (!out.containsKey(e.name)) out[e.name] = e
        return out.values.toList()
    }

    private fun freeBytes(): Long = try { StatFs(Environment.getExternalStorageDirectory().path).availableBytes } catch (e: Exception) { Long.MAX_VALUE }

    /** "ok", "exists", "badname", "denied", "nospace" or "error". "ok" only after a copy was read back completely. */
    fun write(ctx: Context, sub: String, name: String, bytes: ByteArray): String {
        if (!NAME_OK.matches(name)) return "badname"
        if (!canWrite(ctx)) { lastError = "no write access"; return "denied" }
        if (list(ctx, sub).any { it.name == name }) return "exists"
        if (freeBytes() < bytes.size * 2L + 2_000_000L) { lastError = "not enough space"; return "nospace" }
        var r = "error"
        val tree = treeUri(ctx)
        if (tree != null) {
            r = writeTree(ctx, tree, sub, name, bytes)
            if (r == "error" && Build.VERSION.SDK_INT >= 29) r = writeMediaStore(ctx, sub, name, bytes)
        } else if (usesFileIo(ctx)) {
            r = writeFile(ctx, sub, name, bytes)
        } else if (Build.VERSION.SDK_INT >= 29) r = writeMediaStore(ctx, sub, name, bytes)
        val a = writeAudio(ctx, sub, name, bytes)           // second copy that survives a reinstall without any folder screen
        if (r != "ok" && a != "ok") { if (r == "nospace" || a == "nospace") return "nospace"; return r }
        // verify: at least one stored copy must read back with exactly the bytes that were written
        var verified = false
        for (e in listAll(ctx, sub).filter { it.name == name }) {
            val back = try { readEntry(ctx, e) } catch (ex: Exception) { null }
            if (back != null && back.contentEquals(bytes)) { verified = true; break }
        }
        if (!verified) {
            lastError = "saved file could not be read back"
            delete(ctx, sub, name)
            return "error"
        }
        lastError = if (r != "ok") "Downloads copy failed" else if (a != "ok" && Build.VERSION.SDK_INT >= 29) "reinstall copy failed: " + audioError else ""
        return "ok"
    }

    private fun readEntry(ctx: Context, e: Entry): ByteArray? =
        if (e.uri != null) ctx.contentResolver.openInputStream(e.uri)?.use { it.readBytes() } else e.file?.readBytes()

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

    fun read(ctx: Context, sub: String, name: String): String? {
        for (e in listAll(ctx, sub).filter { it.name == name }) {
            try { val b = readEntry(ctx, e); if (b != null) return String(b, Charsets.UTF_8) } catch (ex: Exception) { }
        }
        return null
    }

    /** Removes every copy Wave is allowed to remove. False when Android refuses all of them (files made by an older installation). */
    fun delete(ctx: Context, sub: String, name: String): Boolean = deleteEntries(ctx, listAll(ctx, sub).filter { it.name == name })

    private fun deleteEntries(ctx: Context, entries: List<Entry>): Boolean {
        var any = false
        for (e in entries) {
            try {
                if (e.doc && e.uri != null) { DocumentsContract.deleteDocument(ctx.contentResolver, e.uri); any = true }
                else if (e.uri != null) { if (ctx.contentResolver.delete(e.uri, null, null) > 0) any = true }
                else if (e.file != null && e.file.delete()) any = true
            } catch (ex: Exception) { }
        }
        return any
    }

    /** Deletes several files with one listing of the folder. Returns the names that could not be removed. */
    fun deleteMany(ctx: Context, sub: String, names: Set<String>): Set<String> {
        val byName = listAll(ctx, sub).filter { it.name in names }.groupBy { it.name }
        return names.filter { n -> !deleteEntries(ctx, byName[n] ?: emptyList()) }.toSet()
    }

    // ---- header cache: a backup file is opened once for the list, then only again if its name, size or date changes ----
    private const val INDEX_FILE = "bk_index.json"
    private val indexLock = Any()
    private var index: JSONObject? = null
    private var indexChanged = false

    private fun loadIndex(ctx: Context): JSONObject = index ?: run {
        val o = try { JSONObject(File(ctx.filesDir, INDEX_FILE).readText()) } catch (e: Exception) { JSONObject() }   // missing or damaged: rebuilt
        index = o; o
    }

    /** Writes the cache only if something new was read. Entries of files that are gone are dropped when it grows large. */
    fun saveIndex(ctx: Context) {
        synchronized(indexLock) {
            if (!indexChanged) return
            try {
                var o = loadIndex(ctx)
                if (o.length() > 600) { o = JSONObject(); index = o }
                val tmp = File(ctx.filesDir, "$INDEX_FILE.tmp")
                tmp.writeText(o.toString()); tmp.renameTo(File(ctx.filesDir, INDEX_FILE))
                indexChanged = false
            } catch (e: Exception) { }
        }
    }

    /** Header fields read from the start of a file (formatVersion, appVersion, created, sig) and whether the file looks complete. */
    fun head(ctx: Context, sub: String, e: Entry): JSONObject {
        val key = sub + "|" + e.name + "|" + e.size + "|" + e.modified
        synchronized(indexLock) { loadIndex(ctx).optJSONObject(key)?.let { return JSONObject(it.toString()) } }
        val o = JSONObject()
        try {
            val s = (if (e.uri != null) ctx.contentResolver.openInputStream(e.uri) else e.file?.inputStream()) ?: return o
            s.use { input ->
                val buf = ByteArray(700)
                var n = 0
                while (n < buf.size) { val r = input.read(buf, n, buf.size - n); if (r < 0) break; n += r }
                val text = String(buf, 0, n, Charsets.UTF_8)
                Regex("\"formatVersion\"\\s*:\\s*(\\d+)").find(text)?.let { o.put("fv", it.groupValues[1].toInt()) }
                Regex("\"appVersion\"\\s*:\\s*\"([^\"]*)\"").find(text)?.let { o.put("av", it.groupValues[1]) }
                Regex("\"created\"\\s*:\\s*\"([^\"]*)\"").find(text)?.let { o.put("created", it.groupValues[1]) }
                Regex("\"sig\"\\s*:\\s*\"([0-9a-f.]+)\"").find(text)?.let { o.put("sg", it.groupValues[1]) }
                // a complete backup ends with "}": look at the last bytes without reading the middle
                var last = if (n > 0) String(buf, maxOf(0, n - 16), minOf(16, n), Charsets.UTF_8) else ""
                if (e.size > n) {
                    var left = e.size - n - 16
                    while (left > 0) { val k = input.skip(left); if (k <= 0) break; left -= k }
                    last = String(input.readBytes(), Charsets.UTF_8)
                }
                o.put("ok", last.trimEnd().endsWith("}"))
            }
            synchronized(indexLock) { loadIndex(ctx).put(key, JSONObject(o.toString())); indexChanged = true }
        } catch (ex: Exception) { }
        return o
    }

    fun listJson(ctx: Context, sub: String, newest: (Entry) -> Long): JSONArray {
        val out = JSONArray()
        for (e in list(ctx, sub).sortedWith(compareByDescending<Entry> { newest(it) }.thenByDescending { it.name })) {
            val o = head(ctx, sub, e)
            o.put("name", e.name); o.put("size", e.size); o.put("modified", e.modified)
            out.put(o)
        }
        saveIndex(ctx)
        return out
    }

    /** Recovery package: name carries the time it was written, so the newest is always known. */
    private val AUTO_TS = Regex("^WaveData_(\\d+)\\.json$")
    fun autoStamp(e: Entry): Long = AUTO_TS.find(e.name)?.groupValues?.get(1)?.toLongOrNull() ?: e.modified

    /**
     * Retention applies to copies written from this version on: the three newest are kept. Older copies that were already on
     * the phone are never removed here; the person can clean those up from the Backup page, with a preview.
     */
    private const val KEY_RETAIN = "retain_from"
    private const val KEY_UNDELETABLE = "undeletable_auto"

    fun autoWrite(ctx: Context, json: String): String {
        val prefs = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        var since = prefs.getLong(KEY_RETAIN, 0L)
        if (since == 0L) { since = System.currentTimeMillis(); prefs.edit().putLong(KEY_RETAIN, since).apply() }
        val bytes = json.toByteArray(Charsets.UTF_8)
        val r = write(ctx, AUTO, "WaveData_" + System.currentTimeMillis() + ".json", bytes)
        if (r != "ok") return r
        // the new package is complete: only now may old generations go
        try {
            val refused = prefs.getStringSet(KEY_UNDELETABLE, emptySet())?.toHashSet() ?: hashSetOf()
            val byName = listAll(ctx, AUTO).filter { AUTO_TS.matches(it.name) && autoStamp(it) >= since }.groupBy { it.name }
            byName.keys.sortedByDescending { n -> autoStamp(byName.getValue(n).first()) }.drop(3).filter { it !in refused }.forEach {
                if (!deleteEntries(ctx, byName.getValue(it))) refused.add(it)      // Android said no: do not ask again on every save
            }
            prefs.edit().putStringSet(KEY_UNDELETABLE, refused).apply()
        } catch (e: Exception) { }
        return "ok"
    }
}
