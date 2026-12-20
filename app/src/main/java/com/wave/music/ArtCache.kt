package com.wave.music

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Size
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Finds album artwork for a song and keeps a JPEG copy in the app cache.
 * The list copy is sharp: it comes from the picture embedded in the song (the best local source), is never enlarged
 * beyond its real size, and is only ever reduced in steps with filtering. The system thumbnail (often tiny) is
 * used only when a song has no embedded picture, and then it is requested large.
 */
object ArtCache {
    private const val SIZE = 720

    fun get(ctx: Context, id: Long): ByteArray? {
        val dir = File(ctx.cacheDir, "art3")             // new folder: covers cached by older versions at 480 px are not reused
        dir.mkdirs()
        val hit = File(dir, "$id.jpg")
        val miss = File(dir, "$id.none")
        if (hit.exists()) return hit.readBytes()
        if (miss.exists()) {
            // "no artwork" is remembered for a day only, so a song whose cover was not ready yet gets another chance
            if (System.currentTimeMillis() - miss.lastModified() < 24L * 3600 * 1000) return null
            miss.delete()
        }

        val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
        var bmp: Bitmap? = fromTags(ctx, uri)
        if (bmp == null && Build.VERSION.SDK_INT >= 29) {
            try { bmp = ctx.contentResolver.loadThumbnail(uri, Size(1024, 1024), null) } catch (e: Exception) { /* no thumbnail */ }
        }
        if (bmp == null) {
            try { miss.createNewFile() } catch (e: Exception) { }
            return null
        }
        val out = ByteArrayOutputStream()
        square(bmp).compress(Bitmap.CompressFormat.JPEG, 93, out)
        val bytes = out.toByteArray()
        try { hit.writeBytes(bytes) } catch (e: Exception) { }
        return bytes
    }

    private const val HD = 1600

    /** Content type of the bytes returned by [getHd] (the original embedded picture may be a PNG or WebP). */
    fun mime(b: ByteArray): String = when {
        b.size > 3 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() -> "image/png"
        b.size > 12 && b[0] == 'R'.code.toByte() && b[8] == 'W'.code.toByte() -> "image/webp"
        else -> "image/jpeg"
    }

    /**
     * The large version used for the artist header. The embedded picture is served exactly as it is stored in the
     * song (not cropped, not re-compressed) unless it is huge, in which case it is only scaled down to at most
     * [HD] pixels. When a song has no embedded picture the system thumbnail is requested at 1024 px.
     */
    fun getHd(ctx: Context, id: Long): ByteArray? {
        val dir = File(ctx.cacheDir, "art_hd")
        dir.mkdirs()
        val hit = File(dir, "$id.img")
        val miss = File(dir, "$id.none")
        if (hit.exists()) return hit.readBytes()
        if (miss.exists()) {
            if (System.currentTimeMillis() - miss.lastModified() < 24L * 3600 * 1000) return null
            miss.delete()
        }
        val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
        var bytes: ByteArray? = null
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(ctx, uri)
            val pic = r.embeddedPicture
            if (pic != null) {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(pic, 0, pic.size, bounds)
                val big = maxOf(bounds.outWidth, bounds.outHeight)
                if (big in 1..HD && pic.size <= 3_000_000) bytes = pic
                else if (big > HD) {
                    var sample = 1
                    while (big / sample > HD) sample *= 2
                    val bmp = BitmapFactory.decodeByteArray(pic, 0, pic.size, BitmapFactory.Options().apply { inSampleSize = sample })
                    if (bmp != null) { val o = ByteArrayOutputStream(); bmp.compress(Bitmap.CompressFormat.JPEG, 92, o); bytes = o.toByteArray() }
                }
            }
        } catch (e: Exception) { /* fall through */ } finally { try { r.release() } catch (e: Exception) { } }
        if (bytes == null && Build.VERSION.SDK_INT >= 29) {
            try {
                val bmp = ctx.contentResolver.loadThumbnail(uri, Size(1024, 1024), null)
                val o = ByteArrayOutputStream(); bmp.compress(Bitmap.CompressFormat.JPEG, 92, o); bytes = o.toByteArray()
            } catch (e: Exception) { }
        }
        if (bytes == null) { try { miss.createNewFile() } catch (e: Exception) { }; return null }
        try { hit.writeBytes(bytes) } catch (e: Exception) { }
        return bytes
    }

    /** Centre-crops to a square (keeping the aspect ratio). Never enlarges; reduces in halving steps, which keeps detail. */
    private fun square(src: Bitmap): Bitmap {
        val side = minOf(src.width, src.height)
        if (side <= 0) return src
        var cur = Bitmap.createBitmap(src, (src.width - side) / 2, (src.height - side) / 2, side, side)
        while (cur.width > SIZE) {
            val next = maxOf(SIZE, cur.width / 2)
            cur = Bitmap.createScaledBitmap(cur, next, next, true)
        }
        return cur
    }

    private fun fromTags(ctx: Context, uri: Uri): Bitmap? {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(ctx, uri)
            val pic = r.embeddedPicture ?: return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(pic, 0, pic.size, bounds)
            var sample = 1
            while (minOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= SIZE) sample *= 2    // keep at least SIZE pixels
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeByteArray(pic, 0, pic.size, opts)
        } catch (e: Exception) {
            null
        } finally {
            try { r.release() } catch (e: Exception) { }
        }
    }
}
