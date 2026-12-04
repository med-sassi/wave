package com.wave.music

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import dev.ffmpegkit_maintained.ytdlp.YtDlp
import dev.ffmpegkit_maintained.ytdlp.YtDlpException
import dev.ffmpegkit_maintained.ytdlp.YtDlpRequest
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch

/** Initializes the bundled yt-dlp runtime once per app process. */
internal object YtDlpRuntime {
    @Volatile private var initialized = false
    @Synchronized fun initialize(context: Context) {
        if (initialized) return
        YtDlp.init(context.applicationContext)
        initialized = true
    }
}

/** On-device yt-dlp + FFmpeg implementation, invoked only by DownloadForegroundService. */
internal class YtDlpAudioDownloadService(private val context: Context) : AudioDownloadService {
    override fun start(url: String) {
        DownloadForegroundService.start(context, url)
    }

    fun execute(url: String, onProgress: (Int, String, DownloadMetadata?) -> Unit): Uri {
        YtDlpRuntime.initialize(context.applicationContext)
        ensureFeatureEnabled()
        val root = context.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: context.filesDir
        val workDir = File(root, "wave-download-${System.currentTimeMillis()}")
        check(workDir.mkdirs() || workDir.isDirectory) { "Could not create a temporary download folder." }

        try {
            val template = File(workDir, "%(title).160B.%(ext)s").absolutePath
            val request = YtDlpRequest(url)
                .setOutputTemplate(template)
                .addOption("--no-playlist")
                .addOption("--write-info-json")
                .addOption("-f", "bestaudio/best")
            val future = YtDlp.executeAsync(request) { progress, eta, line ->
                val pct = (progress * 82f).toInt().coerceIn(0, 82)
                val detail = if (eta > 0) "Downloading · ${eta}s left" else line.take(120)
                onProgress(pct, detail, null)
            }
            val response = future.get()
            ensureFeatureEnabled()
            if (!response.isSuccess()) {
                val error = response.getErrorOutput().takeLast(700)
                    .ifBlank { "yt-dlp could not download this link." }
                if (error.contains("HTTP Error 403", ignoreCase = true)) {
                    throw IllegalStateException(
                        "YouTube returned HTTP 403 (Forbidden). This video could not be fetched by the current yt-dlp build. Update yt-dlp or try again later."
                    )
                }
                throw IllegalStateException(error)
            }

            val infoFile = workDir.listFiles()?.firstOrNull { it.isFile && it.name.endsWith(".info.json") }
            val info = infoFile?.let { runCatching { JSONObject(it.readText()) }.getOrNull() }
            val title = info?.optString("title")?.takeIf { it.isNotBlank() }
                ?: workDir.listFiles()?.firstOrNull { it.isFile && !it.name.endsWith(".info.json") }?.nameWithoutExtension
                ?: "Wave download"
            val artist = info?.optString("artist")?.takeIf { it.isNotBlank() }
                ?: info?.optString("uploader")?.takeIf { it.isNotBlank() }
                ?: info?.optString("channel")?.takeIf { it.isNotBlank() }
                ?: "Unknown artist"
            val thumbnail = info?.optString("thumbnail")?.takeIf { it.startsWith("https://") }
            val metadata = DownloadMetadata(title, artist, thumbnail)
            onProgress(84, "Preparing MP3 · $title", metadata)

            val source = workDir.listFiles()?.filter {
                it.isFile && !it.name.endsWith(".part", true) && !it.name.endsWith(".info.json", true) && !it.extension.equals("mp3", true)
            }?.maxByOrNull { it.lastModified() }
                ?: workDir.listFiles()?.filter { it.isFile && it.extension.equals("mp3", true) }?.maxByOrNull { it.lastModified() }
                ?: throw IllegalStateException("yt-dlp finished but no audio file was found.")

            ensureFeatureEnabled()
            val output = File(workDir, "${safeFileName(title)}.mp3")
            if (source.extension.equals("mp3", true)) {
                source.copyTo(output, overwrite = true)
            } else {
                onProgress(87, "Converting to MP3…", metadata)
                val command = buildString {
                    append("-y -i ${shellQuote(source.absolutePath)} -vn -codec:a libmp3lame -q:a 0 ")
                    append("-metadata title=${shellQuote(title)} ")
                    append("-metadata artist=${shellQuote(artist)} ")
                    append(shellQuote(output.absolutePath))
                }
                val latch = CountDownLatch(1)
                var conversionOk = false
                var conversionError = "MP3 conversion failed."
                FFmpegKit.executeAsync(command) { session ->
                    conversionOk = ReturnCode.isSuccess(session.returnCode)
                    if (!conversionOk) conversionError = session.failStackTrace ?: conversionError
                    latch.countDown()
                }
                latch.await()
                check(conversionOk && output.exists() && output.length() > 0L) { conversionError.take(400) }
            }

            ensureFeatureEnabled()
            onProgress(96, "Saving to Music/Wave…", metadata)
            return saveToMediaStore(output, metadata)
        } finally {
            workDir.deleteRecursively()
        }
    }

    private fun saveToMediaStore(source: File, metadata: DownloadMetadata): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, source.name)
            put(MediaStore.Audio.Media.MIME_TYPE, "audio/mpeg")
            put(MediaStore.Audio.Media.TITLE, metadata.title)
            put(MediaStore.Audio.Media.ARTIST, metadata.artist)
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.Audio.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MUSIC}/Wave")
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            } else {
                val folder = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "Wave")
                if (!folder.exists()) folder.mkdirs()
                @Suppress("DEPRECATION")
                put(MediaStore.Audio.Media.DATA, File(folder, source.name).absolutePath)
            }
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Android could not create the MP3 file")
        try {
            resolver.openOutputStream(uri, "w")?.use { out -> source.inputStream().use { it.copyTo(out) } }
                ?: throw IllegalStateException("Could not write the MP3 file")
            if (Build.VERSION.SDK_INT >= 29) {
                resolver.update(uri, ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }, null, null)
            } else {
                MediaScannerConnection.scanFile(context, arrayOf(uri.path ?: ""), arrayOf("audio/mpeg"), null)
            }
            return uri
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    private fun ensureFeatureEnabled() {
        check(DownloadFeatureFlag.isEnabled(context)) { "YouTube downloads have been disabled." }
    }

    private fun safeFileName(value: String): String = value
        .replace(Regex("[\\\\/:*?\"<>|]"), "_")
        .trim().take(120).ifBlank { "Wave download" }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
