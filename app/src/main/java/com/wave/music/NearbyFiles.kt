package com.wave.music

import java.io.ByteArrayOutputStream
import android.util.Base64
import android.media.MediaMetadataRetriever
import android.graphics.BitmapFactory
import android.graphics.Bitmap
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** One song offered or received through Wave Nearby. */
data class NearbySong(
    val name: String,      // file name, already made safe
    val size: Long,
    val sha: String,       // SHA-256 of the whole file
    val title: String,
    val artist: String,
    val mediaId: Long,     // sender: the song to read. Receiver: not used.
    val art: String = ""   // small cover as base64 JPEG, for the approval screen only
)

/** File work for Wave Nearby: reading the sender's songs, checking and saving received ones. Call off the main thread. */
object NearbyFiles {
    const val FOLDER = "Wave Nearby"
    const val MAX_FILES = 1000
    const val MAX_ART = 60                    // covers sent along with a song list
    private const val MAX_ART_CHARS = 24_000
    const val MAX_FILE_BYTES = 1024L * 1024L * 1024L
    private const val SPARE_BYTES = 100L * 1024L * 1024L

    private val MIME = mapOf(
        "mp3" to "audio/mpeg", "m4a" to "audio/mp4", "aac" to "audio/aac", "flac" to "audio/flac",
        "ogg" to "audio/ogg", "opus" to "audio/ogg", "wav" to "audio/x-wav"
    )

    fun extension(name: String): String = name.substringAfterLast('.', "").lowercase()

    fun supported(name: String): Boolean = MIME.containsKey(extension(name))

    /** A name from another phone is never trusted: no folders, no control characters, bounded length. */
    fun safeName(raw: String): String {
        val last = raw.replace('\\', '/').substringAfterLast('/')
        val clean = last.map { if (it.code < 32 || it.code == 127 || "\\/:*?\"<>|".indexOf(it) >= 0) '_' else it }
            .joinToString("").trim().trimStart('.')
        val ext = extension(clean)
        var stem = if (ext.isEmpty()) clean else clean.dropLast(ext.length + 1)
        // Android limits a file name to 255 bytes; Arabic and other scripts use several bytes per letter.
        while (stem.toByteArray(Charsets.UTF_8).size > 180) stem = stem.dropLast(1)
        if (stem.isNotEmpty() && Character.isHighSurrogate(stem.last())) stem = stem.dropLast(1)
        if (stem.isBlank()) stem = "song"
        return if (ext.isEmpty()) stem else "$stem.$ext"
    }

    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    fun sha256(input: InputStream): Pair<String, Long> {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
            total += n
        }
        return Pair(hex(md.digest()), total)
    }

    fun songUri(mediaId: Long): Uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, mediaId)

    /** Reads name, tags and checksum of one of this phone's songs. Null if it cannot be read or is not a supported format. */
    fun describe(ctx: Context, mediaId: Long, withArt: Boolean = false): NearbySong? = try {
        var name = ""
        var title = ""
        var artist = ""
        ctx.contentResolver.query(
            songUri(mediaId),
            arrayOf(MediaStore.Audio.Media.DISPLAY_NAME, MediaStore.Audio.Media.TITLE, MediaStore.Audio.Media.ARTIST),
            null, null, null
        )?.use { c ->
            if (c.moveToFirst()) {
                name = c.getString(0) ?: ""
                title = c.getString(1) ?: ""
                artist = c.getString(2)?.takeIf { it != "<unknown>" } ?: ""
            }
        }
        val safe = safeName(name)
        if (name.isEmpty() || !supported(safe)) null else {
            ctx.contentResolver.openInputStream(songUri(mediaId))?.use { s ->
                val (sha, size) = sha256(s)
                if (size <= 0 || size > MAX_FILE_BYTES) null
                else NearbySong(safe, size, sha, title.take(200), artist.take(200), mediaId,
                    if (withArt) thumbnail(ctx, mediaId) else "")
            }
        }
    } catch (e: Exception) { null }

    /** The song's embedded cover, shrunk to 96 px. Empty if it has none. */
    private fun thumbnail(ctx: Context, mediaId: Long): String {
        val reader = MediaMetadataRetriever()
        return try {
            reader.setDataSource(ctx, songUri(mediaId))
            val raw = reader.embeddedPicture
            if (raw == null) "" else {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 96) sample *= 2
                val picture = BitmapFactory.decodeByteArray(raw, 0, raw.size, BitmapFactory.Options().apply { inSampleSize = sample })
                if (picture == null) "" else {
                    val out = ByteArrayOutputStream()
                    Bitmap.createScaledBitmap(picture, 96, 96, true).compress(Bitmap.CompressFormat.JPEG, 70, out)
                    cleanArt(Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP))
                }
            }
        } catch (e: Throwable) {          // a broken or huge picture must not stop the transfer
            ""
        } finally {
            try { reader.release() } catch (e: Exception) { }
        }
    }

    /** Only a short, well formed base64 JPEG is ever shown. */
    fun cleanArt(art: String): String =
        if (art.length <= MAX_ART_CHARS && art.startsWith("/9j/") && art.all { it.isLetterOrDigit() || it == '+' || it == '/' || it == '=' }) art else ""

    /** The id of a song already on this phone with exactly the same contents, or null. */
    fun findIdentical(ctx: Context, song: NearbySong): Long? {
        try {
            val ids = ArrayList<Long>()
            ctx.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.Audio.Media._ID),
                "${MediaStore.Audio.Media.SIZE} = ?", arrayOf(song.size.toString()), null
            )?.use { c -> while (c.moveToNext() && ids.size < 8) ids.add(c.getLong(0)) }
            for (id in ids) {
                val same = try {
                    ctx.contentResolver.openInputStream(songUri(id))?.use { sha256(it).first == song.sha } ?: false
                } catch (e: Exception) { false }
                if (same) return id
            }
        } catch (e: Exception) { }
        return null
    }

    fun freeBytes(): Long = try {
        StatFs(Environment.getExternalStorageDirectory().path).availableBytes
    } catch (e: Exception) { 0L }

    /** Each file exists twice for a moment (checked copy, then library copy), so the largest one is counted twice. */
    fun bytesNeeded(songs: List<NearbySong>): Long =
        songs.sumOf { it.size } + (songs.maxOfOrNull { it.size } ?: 0L) + SPARE_BYTES

    /**
     * Is this really an audio file? The checksum already proves it is the sender's file, byte for byte, so this only
     * has to keep out things that are not audio. The file name is not trusted to say which kind it is: downloaded
     * songs are often, say, M4A files named ".mp3", and many MP3 files start with blank bytes.
     */
    fun looksLikeAudio(file: File): Boolean = hasAudioHeader(file) || hasAudioTrack(file)

    fun hasAudioHeader(file: File): Boolean = file.inputStream().use { input ->
        val h = ByteArray(4096)
        var n = 0
        while (n < h.size) {
            val r = input.read(h, n, h.size - n)
            if (r < 0) break
            n += r
        }
        var start = 0
        while (start < n && h[start] == 0.toByte()) start++          // padding before the first MP3 frame
        fun at(off: Int, s: String) = off + s.length <= n && s.indices.all { h[off + it] == s[it].code.toByte() }
        fun frame(off: Int) = off + 1 < n && h[off] == 0xFF.toByte() && (h[off + 1].toInt() and 0xE0) == 0xE0
        at(start, "ID3") || frame(start) || at(4, "ftyp") || at(0, "fLaC") || at(0, "OggS") ||
            (at(0, "RIFF") && at(8, "WAVE")) || at(0, "ADIF")
    }

    /** For anything with an unusual start: ask Android whether it can find sound in it. */
    private fun hasAudioTrack(file: File): Boolean {
        val reader = MediaMetadataRetriever()
        return try {
            reader.setDataSource(file.absolutePath)
            reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes" &&
                reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) != "yes"
        } catch (e: Throwable) {
            false
        } finally {
            try { reader.release() } catch (e: Exception) { }
        }
    }

    private fun numbered(name: String, n: Int): String {
        if (n <= 1) return name
        val ext = extension(name)
        return "${name.dropLast(ext.length + 1)} ($n).$ext"
    }

    /**
     * Copies an already verified file into Music/Wave Nearby and returns its library id.
     * Existing files are never overwritten. A half-written copy is removed.
     */
    fun publish(ctx: Context, temp: File, name: String): Long =
        if (Build.VERSION.SDK_INT >= 29) publishScoped(ctx, temp, name) else publishLegacy(ctx, temp, name)

    /** Takes back a file Wave itself has just saved. */
    fun remove(ctx: Context, id: Long) {
        try {
            ctx.contentResolver.delete(ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id), null, null)
        } catch (e: Exception) { }
    }

    private fun publishScoped(ctx: Context, temp: File, name: String): Long {
        val dir = "${Environment.DIRECTORY_MUSIC}/$FOLDER/"
        val taken = HashSet<String>()
        ctx.contentResolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.Audio.Media.DISPLAY_NAME),
            "${MediaStore.MediaColumns.RELATIVE_PATH} = ?", arrayOf(dir), null
        )?.use { c -> while (c.moveToNext()) taken.add((c.getString(0) ?: "").lowercase()) }
        var n = 1
        while (numbered(name, n).lowercase() in taken) n++
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, numbered(name, n))
            put(MediaStore.MediaColumns.MIME_TYPE, MIME[extension(name)])
            put(MediaStore.MediaColumns.RELATIVE_PATH, dir)
            put(MediaStore.MediaColumns.IS_PENDING, 1)     // invisible to every app until complete
        }
        val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = ctx.contentResolver.insert(collection, values) ?: throw IllegalStateException("Android refused to create the file")
        try {
            (ctx.contentResolver.openOutputStream(uri) ?: throw IllegalStateException("The file could not be opened"))
                .use { out -> temp.inputStream().use { it.copyTo(out) } }
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            ctx.contentResolver.update(uri, done, null, null)
        } catch (e: Exception) {
            ctx.contentResolver.delete(uri, null, null)
            throw e
        }
        return ContentUris.parseId(uri)
    }

    @Suppress("DEPRECATION")
    private fun publishLegacy(ctx: Context, temp: File, name: String): Long {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), FOLDER)
        if (!dir.isDirectory && !dir.mkdirs()) throw IllegalStateException("The music folder could not be created")
        var n = 1
        while (File(dir, numbered(name, n)).exists()) n++
        val target = File(dir, numbered(name, n))
        val part = File(dir, target.name + ".part")
        try {
            temp.copyTo(part, overwrite = true)
            if (!part.renameTo(target)) throw IllegalStateException("The file could not be saved")
        } finally {
            part.delete()
        }
        val latch = CountDownLatch(1)
        var id = -1L
        MediaScannerConnection.scanFile(ctx, arrayOf(target.absolutePath), arrayOf(MIME[extension(name)])) { _, uri ->
            if (uri != null) id = try { ContentUris.parseId(uri) } catch (e: Exception) { -1L }
            latch.countDown()
        }
        latch.await(20, TimeUnit.SECONDS)
        return id
    }
}
