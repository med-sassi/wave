package com.wave.music

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.MutableContextWrapper
import android.content.Intent
import android.app.DownloadManager
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.media.MediaScannerConnection
import android.provider.Settings
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewAssetLoader
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.io.File
import java.util.concurrent.Executors
import org.json.JSONObject
import dev.ffmpegkit_maintained.ytdlp.YtDlp
import dev.ffmpegkit_maintained.ytdlp.YtDlpRequest
import dev.ffmpegkit_maintained.ytdlp.YtDlpException
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode

/**
 * Hosts the Wave interface (assets/index.html) in a WebView and gives it:
 *  - the list of songs on the phone  (WaveNative.getAudioList)
 *  - the songs themselves            (https://appassets.androidplatform.net/media/<id>)
 *  - album artwork                   (https://appassets.androidplatform.net/art/<id>)
 */
class MainActivity : AppCompatActivity() {

    companion object {
        const val HOST = "appassets.androidplatform.net"
        @Volatile private var webRef: WeakReference<WebView>? = null

        // ---- "Keep playing when closed" ----
        /** Setting from the app: keep the music going after the app is swiped away from recent apps. */
        @Volatile var keepBg = false
        /** The live WebView, kept alive after its Activity is gone (only while music is playing). */
        private var keptWeb: WebView? = null
        private var webCtx: MutableContextWrapper? = null
        private var bridge: Bridge? = null
        @Volatile private var current: MainActivity? = null
        @Volatile private var ytDlpReady = false
        @Volatile private var appContext: Context? = null

        fun saveKeep(ctx: Context, on: Boolean) {
            keepBg = on
            ctx.getSharedPreferences("wave_native", Context.MODE_PRIVATE).edit().putBoolean("keep_bg", on).apply()
        }

        /** Called when the playback service stops: free the WebView that was kept alive. */
        fun releaseKept() {
            keptWeb?.destroy()
            keptWeb = null; webCtx = null; bridge = null
        }

        /** Sends play / pause / toggle / next / prev from the notification or lock screen to the player. */
        fun control(cmd: String) {
            val w = webRef?.get() ?: return
            w.post { w.evaluateJavascript("window.__waveCtl && window.__waveCtl('$cmd')", null) }
        }

        fun seek(seconds: Double) {
            val w = webRef?.get() ?: return
            w.post { w.evaluateJavascript("window.__waveSeek && window.__waveSeek($seconds)", null) }
        }
    }

    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private val imagePicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        fileCallback?.onReceiveValue(if (uri != null) arrayOf(uri) else null)
        fileCallback = null
    }

    private lateinit var web: WebView
    private lateinit var loader: WebViewAssetLoader
    private val prefs by lazy { getSharedPreferences("wave", MODE_PRIVATE) }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { syncLibrary() }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        appContext = applicationContext
        keepBg = getSharedPreferences("wave_native", MODE_PRIVATE).getBoolean("keep_bg", false)
        current = this
        try {
            if (!ytDlpReady) {
                YtDlp.init(applicationContext)
                ytDlpReady = true
            }
        } catch (e: YtDlpException) {
            android.util.Log.e("Wave", "yt-dlp initialization failed", e)
        }

        loader = WebViewAssetLoader.Builder()
            .setDomain(HOST)
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        // Reuse the WebView that kept playing after the app was closed (if any), otherwise make a new one.
        val kept = keptWeb
        val reuse = kept != null && webCtx != null
        if (reuse) {
            keptWeb = null
            webCtx!!.setBaseContext(this)
            web = kept!!
        } else {
            val ctx = MutableContextWrapper(this)
            webCtx = ctx
            web = WebView(ctx)
        }
        webRef = WeakReference(web)
        setContentView(web)
        web.setBackgroundColor(0xFF0C0C0E.toInt())
        web.isVerticalScrollBarEnabled = false
        web.isHorizontalScrollBarEnabled = false
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        requestHighRefreshRate()                               // 90 / 120 Hz phones scroll at full speed
        web.settings.apply {
            setSupportZoom(false)
            builtInZoomControls = false
            textZoom = 100
            cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(false)
            allowFileAccess = false
            allowContentAccess = false
        }
        if (!reuse) bridge = Bridge()
        web.addJavascriptInterface(bridge!!, "WaveNative")
        // The Discover downloader now uses the native yt-dlp engine, not WebView downloads.
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView,
                filePathCallback: ValueCallback<Array<Uri>>,
                fileChooserParams: FileChooserParams
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = filePathCallback
                imagePicker.launch("image/*")
                return true
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val uri = request.url
                if (uri.host != HOST) {
                    return if (uri.scheme == "data" || uri.scheme == "blob") null else status(403, "Forbidden")
                }
                val path = uri.path ?: ""
                return when {
                    path.startsWith("/media/") -> serveMedia(path.removePrefix("/media/").toLongOrNull(), request.requestHeaders)
                    path.startsWith("/art/") -> serveArt(path.removePrefix("/art/").toLongOrNull())
                    path == "/proxy" -> serveProxy(uri.getQueryParameter("u"), request.requestHeaders)
                    else -> loader.shouldInterceptRequest(uri)
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                return true
            }
        }
        if (!reuse) web.loadUrl("https://$HOST/assets/index.html")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("window.__waveBack ? window.__waveBack() : false") { result ->
                    if (result != "true") moveTaskToBack(true)
                }
            }
        })

        if (!hasAudioPermission()) askPermission()
    }

    /** Asks Android for the highest refresh rate the screen supports (same resolution). */
    private fun requestHighRefreshRate() {
        try {
            @Suppress("DEPRECATION")
            val d = if (Build.VERSION.SDK_INT >= 30) display else windowManager.defaultDisplay
            if (d == null) return
            val cur = d.mode
            val best = d.supportedModes
                .filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }
                .maxByOrNull { it.refreshRate } ?: return
            val lp = window.attributes
            lp.preferredDisplayModeId = best.modeId
            window.attributes = lp
        } catch (e: Exception) { }
    }

    override fun onResume() {
        super.onResume()
        syncLibrary() // pick up songs added while the app was in the background
    }

    override fun onDestroy() {
        if (current === this) current = null
        if (keepBg && PlaybackService.isPlaying()) {
            // keep the page (and the music) running; it is re-attached when the app is opened again
            (web.parent as? ViewGroup)?.removeView(web)
            webCtx?.setBaseContext(applicationContext)
            keptWeb = web
        } else {
            web.destroy()
            keptWeb = null; webCtx = null; bridge = null
        }
        super.onDestroy()
    }

    // ---------- permissions ----------

    private fun audioPermission(): String =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
        else Manifest.permission.READ_EXTERNAL_STORAGE

    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, audioPermission()) == PackageManager.PERMISSION_GRANTED

    private fun askPermission() {
        val hasLegacyWrite = Build.VERSION.SDK_INT > 28 ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        if (hasAudioPermission() && hasLegacyWrite) { syncLibrary(); return }
        if (hasAudioPermission() && !hasLegacyWrite && Build.VERSION.SDK_INT <= 28) {
            permissionLauncher.launch(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE))
            return
        }
        val askedBefore = prefs.getBoolean("asked", false)
        if (askedBefore && !ActivityCompat.shouldShowRequestPermissionRationale(this, audioPermission())) {
            // the system won't show the dialog again: send the user to the app settings
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            return
        }
        prefs.edit().putBoolean("asked", true).apply()
        val wanted = mutableListOf(audioPermission())
        if (Build.VERSION.SDK_INT >= 33) wanted.add(Manifest.permission.POST_NOTIFICATIONS)
        if (Build.VERSION.SDK_INT <= 28) wanted.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        permissionLauncher.launch(wanted.toTypedArray())
    }

    private fun syncLibrary() {
        if (::web.isInitialized) web.evaluateJavascript("window.__waveSync && window.__waveSync()", null)
    }

    // ---------- bridge used by the interface ----------

    class Bridge {
        @JavascriptInterface
        fun hasPermission(): Boolean = current?.hasAudioPermission() ?: false

        @JavascriptInterface
        fun requestPermission() { current?.let { a -> a.runOnUiThread { a.askPermission() } } }

        @JavascriptInterface
        fun getAudioList(): String = MusicLibrary.listJson(appContext ?: current!!.applicationContext)

        @JavascriptInterface
        fun setNowPlaying(playing: Boolean, title: String, artist: String, mediaId: Double, positionMs: Double, durationMs: Double, coverUrl: String) {
            val ctx = appContext ?: return
            PlaybackService.update(ctx, playing, title, artist, mediaId.toLong(), positionMs.toLong(), durationMs.toLong(), coverUrl)
        }

        /** Starts a local yt-dlp audio-only download for a URL the user is authorized to save. */
        @JavascriptInterface
        fun downloadYoutubeMp3(url: String) {
            val a = current ?: return
            a.runOnUiThread { a.downloadYoutubeMp3(url) }
        }

        @JavascriptInterface
        fun openExternal(url: String) {
            if (!url.startsWith("https://")) return
            val a = current ?: return
            a.runOnUiThread {
                try { a.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: Exception) { }
            }
        }

        /** Settings switch "Keep playing when closed". */
        @JavascriptInterface
        fun setKeepBackground(on: Boolean) {
            val ctx = appContext ?: return
            saveKeep(ctx, on)
        }
    }

    // ---------- serving songs and artwork to the WebView ----------

    private fun status(code: Int, text: String) =
        WebResourceResponse("text/plain", "utf-8", code, text, emptyMap(), ByteArrayInputStream(ByteArray(0)))

    private fun serveArt(id: Long?): WebResourceResponse {
        if (id == null || !hasAudioPermission()) return status(404, "Not Found")
        val bytes = ArtCache.get(this, id) ?: return status(404, "Not Found")
        return WebResourceResponse(
            "image/jpeg", null, 200, "OK",
            mapOf("Cache-Control" to "max-age=86400"),
            ByteArrayInputStream(bytes)
        )
    }

    private fun sendYtStatus(function: String, vararg args: String) {
        if (!::web.isInitialized) return
        val jsArgs = args.joinToString(",") { JSONObject.quote(it) }
        web.post { web.evaluateJavascript("window.$function && window.$function($jsArgs)", null) }
    }

    private fun downloadYoutubeMp3(rawUrl: String) {
        val uri = try { Uri.parse(rawUrl.trim()) } catch (_: Exception) { null }
        val host = uri?.host?.lowercase().orEmpty()
        val isYoutube = host == "youtu.be" || host == "youtube.com" || host.endsWith(".youtube.com")
        if (uri == null || uri.scheme != "https" || !isYoutube) {
            sendYtStatus("__waveYtDone", "false", "Paste a valid YouTube link.")
            return
        }
        if (!ytDlpReady) {
            sendYtStatus("__waveYtDone", "false", "yt-dlp could not initialize. Reopen Wave and try again.")
            return
        }
        val base = getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: filesDir
        val jobDir = File(base, "yt-dlp-${System.currentTimeMillis()}")
        if (!jobDir.mkdirs() && !jobDir.isDirectory) {
            sendYtStatus("__waveYtDone", "false", "Could not create a download folder.")
            return
        }
        sendYtStatus("__waveYtProgress", "0", "Preparing download…")
        Thread {
            try {
                val request = YtDlpRequest(rawUrl.trim())
                    .setOutputTemplate(File(jobDir, "%(title)s.%(ext)s").absolutePath)
                    .addOption("--no-playlist")
                    // Prefer YouTube's Android player endpoint; this can avoid some 403/SABR cases.
                    // Availability varies by video and YouTube may still reject the request.
                    .addOption("--extractor-args", "youtube:player_client=android")
                    .addOption("-f", "bestaudio/best")
                val future = YtDlp.executeAsync(request) { progress, eta, line ->
                    val pct = (progress * 0.85f).toInt().coerceIn(0, 85).toString()
                    val detail = if (eta > 0) "Downloading · ${eta}s left" else line.take(100)
                    sendYtStatus("__waveYtProgress", pct, detail)
                }
                val response = future.get()
                if (!response.isSuccess()) {
                    val rawDetail = response.getErrorOutput().takeLast(500).ifBlank { "yt-dlp could not download this link." }
                    val detail = if (rawDetail.contains("HTTP Error 403", ignoreCase = true)) {
                        "YouTube refused this request (403). This free Android yt-dlp build does not include browser TLS fingerprint support; some YouTube videos may remain unavailable. Try again later or use an authorized source file."
                    } else rawDetail.take(350)
                    runOnUiThread { sendYtStatus("__waveYtDone", "false", detail) }
                    return@Thread
                }
                val sourceAudio = jobDir.listFiles()?.filter { it.isFile && !it.name.endsWith(".part", true) && !it.extension.equals("mp3", true) }?.maxByOrNull { it.lastModified() }
                    ?: jobDir.listFiles()?.filter { it.isFile && it.extension.equals("mp3", true) }?.maxByOrNull { it.lastModified() }
                if (sourceAudio == null) {
                    runOnUiThread { sendYtStatus("__waveYtDone", "false", "yt-dlp finished but no audio file was found.") }
                    return@Thread
                }
                val mp3 = if (sourceAudio.extension.equals("mp3", true)) sourceAudio
                    else File(jobDir, sourceAudio.nameWithoutExtension + ".mp3")
                if (mp3 != sourceAudio) {
                    val quote = { value: String -> "'" + value.replace("'", "'\\''") + "'" }
                    val command = "-y -i ${quote(sourceAudio.absolutePath)} -vn -codec:a libmp3lame -q:a 0 ${quote(mp3.absolutePath)}"
                    runOnUiThread { sendYtStatus("__waveYtProgress", "88", "Converting to MP3…") }
                    val latch = java.util.concurrent.CountDownLatch(1)
                    var conversionOk = false
                    var conversionError = "MP3 conversion failed."
                    FFmpegKit.executeAsync(command) { session ->
                        conversionOk = ReturnCode.isSuccess(session.returnCode)
                        if (!conversionOk) conversionError = session.failStackTrace ?: "MP3 conversion failed."
                        latch.countDown()
                    }
                    latch.await()
                    if (!conversionOk || !mp3.exists() || mp3.length() == 0L) {
                        runOnUiThread { sendYtStatus("__waveYtDone", "false", conversionError.take(300)) }
                        return@Thread
                    }
                }
                sendYtStatus("__waveYtProgress", "96", "Saving to Music/Wave…")
                saveMp3ToMusic(mp3)
                runOnUiThread {
                    syncLibrary()
                    sendYtStatus("__waveYtDone", "true", "Saved to Music/Wave")
                }
                jobDir.deleteRecursively()
            } catch (e: Exception) {
                val message = (e.cause?.message ?: e.message ?: "Download failed").take(300)
                runOnUiThread { sendYtStatus("__waveYtDone", "false", message) }
            }
        }.start()
    }

    private fun saveMp3ToMusic(source: File): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, source.name)
            put(MediaStore.Audio.Media.MIME_TYPE, "audio/mpeg")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.Audio.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MUSIC}/Wave")
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            } else {
                val folder = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "Wave")
                if (!folder.exists()) folder.mkdirs()
                put(MediaStore.Audio.Media.DATA, File(folder, source.name).absolutePath)
            }
        }
        val uri = contentResolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Android could not create the MP3 file")
        try {
            contentResolver.openOutputStream(uri, "w")?.use { out -> source.inputStream().use { it.copyTo(out) } }
                ?: throw IllegalStateException("Could not write the MP3 file")
            if (Build.VERSION.SDK_INT >= 29) {
                val ready = ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }
                contentResolver.update(uri, ready, null, null)
            } else {
                MediaScannerConnection.scanFile(this, arrayOf(uri.path ?: ""), arrayOf("audio/mpeg"), null)
            }
            return uri
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            throw e
        }
    }

    /**
     * Lets the page reach the internet (music catalogues, previews, cover pictures)
     * through the app, so the web page needs no special browser permissions.
     */
    private fun serveProxy(target: String?, headers: Map<String, String>): WebResourceResponse {
        if (target == null || !target.startsWith("https://")) return status(400, "Bad Request")
        try {
            val conn = URL(target).openConnection() as HttpURLConnection
            conn.connectTimeout = 15000
            conn.readTimeout = 30000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "Wave/1.0 (Android)")
            conn.setRequestProperty("Accept-Encoding", "identity")
            (headers["Range"] ?: headers["range"])?.let { conn.setRequestProperty("Range", it) }
            val code = conn.responseCode
            if (code in 300..399 || code < 200) return status(502, "Bad Gateway")
            val stream = (if (code >= 400) conn.errorStream else conn.inputStream) ?: ByteArrayInputStream(ByteArray(0))
            val out = mutableMapOf<String, String>()
            for (k in listOf("Content-Length", "Content-Range", "Accept-Ranges")) {
                conn.getHeaderField(k)?.let { out[k] = it }
            }
            val type = conn.contentType?.substringBefore(';')?.trim() ?: "application/octet-stream"
            out["Cache-Control"] = if (type.startsWith("image/")) "max-age=86400" else "no-store"
            val reason = conn.responseMessage?.takeIf { it.isNotBlank() } ?: "OK"
            return WebResourceResponse(type, null, code, reason, out, stream)
        } catch (e: Exception) {
            return status(502, "Bad Gateway")
        }
    }

    /** Streams a song, with HTTP Range support so seeking works. */
    private fun serveMedia(id: Long?, headers: Map<String, String>): WebResourceResponse {
        if (id == null || !hasAudioPermission()) return status(404, "Not Found")
        val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
        try {
            val afd = contentResolver.openAssetFileDescriptor(uri, "r") ?: return status(404, "Not Found")
            var total = afd.length
            if (total <= 0) total = try { afd.parcelFileDescriptor.statSize } catch (e: Exception) { -1L }
            if (total <= 0) {
                // last resort: ask the media database for the file size
                try {
                    contentResolver.query(uri, arrayOf(MediaStore.Audio.Media.SIZE), null, null, null)?.use { c ->
                        if (c.moveToFirst()) total = c.getLong(0)
                    }
                } catch (e: Exception) { }
            }
            val mime = contentResolver.getType(uri) ?: "audio/mpeg"
            var start = 0L
            var end = total - 1
            var partial = false

            val range = headers["Range"] ?: headers["range"]
            if (total > 0 && range != null && range.startsWith("bytes=")) {
                val parts = range.removePrefix("bytes=").split("-")
                val s = parts.getOrNull(0)?.trim()?.toLongOrNull()
                val e = parts.getOrNull(1)?.trim()?.toLongOrNull()
                if (s == null && e != null) {
                    start = maxOf(0L, total - e)
                } else if (s != null) {
                    start = s
                    if (e != null) end = minOf(e, total - 1)
                }
                if (start >= total) {
                    afd.close()
                    return WebResourceResponse(
                        mime, null, 416, "Range Not Satisfiable",
                        mapOf("Content-Range" to "bytes */$total"), ByteArrayInputStream(ByteArray(0))
                    )
                }
                partial = true
            }

            val input = BufferedInputStream(afd.createInputStream(), 128 * 1024)
            skipFully(input, start)
            val h = mutableMapOf("Accept-Ranges" to "bytes", "Cache-Control" to "no-store")
            val stream: InputStream
            if (total > 0) {
                val length = end - start + 1
                h["Content-Length"] = length.toString()
                if (partial) h["Content-Range"] = "bytes $start-$end/$total"
                stream = LimitedStream(input, length)
            } else {
                stream = input
            }
            return WebResourceResponse(
                mime, null,
                if (partial) 206 else 200,
                if (partial) "Partial Content" else "OK",
                h, stream
            )
        } catch (e: Exception) {
            return status(404, "Not Found")
        }
    }

    private fun skipFully(input: InputStream, count: Long) {
        var left = count
        while (left > 0) {
            val skipped = input.skip(left)
            if (skipped <= 0) break
            left -= skipped
        }
    }

    private class LimitedStream(input: InputStream, private var left: Long) : FilterInputStream(input) {
        override fun read(): Int {
            if (left <= 0) return -1
            val r = super.read()
            if (r >= 0) left--
            return r
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            val r = super.read(b, off, minOf(len.toLong(), left).toInt())
            if (r > 0) left -= r
            return r
        }
    }
}
