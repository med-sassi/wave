package com.wave.music

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ContentUris
import android.content.Context
import android.content.MutableContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.app.backup.BackupManager
import java.io.File
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.Settings
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.IntentSenderRequest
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

    // ---- backup file, restore file, delete songs ----
    private var pendingBackup: String? = null
    private var restoreText: String? = null

    private fun js(code: String) { if (::web.isInitialized) web.evaluateJavascript(code, null) }

    /** "Save a backup": the user picks where the file goes, then we write it. */
    private val backupSaver = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val text = pendingBackup
        pendingBackup = null
        if (uri != null) {
            var ok = false
            if (text != null) {
                try {
                    contentResolver.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray(Charsets.UTF_8)); ok = true }
                } catch (e: Exception) { }
            }
            js("window.__waveBackupDone && window.__waveBackupDone($ok)")
        }
    }

    /** "Restore a backup": the user picks the file, the page then asks for its text. */
    private val backupPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                if (bytes != null && bytes.size < 60_000_000) {
                    restoreText = String(bytes, Charsets.UTF_8)
                    js("window.__waveRestoreReady && window.__waveRestoreReady(true)")
                } else js("window.__waveRestoreReady && window.__waveRestoreReady(false)")
            } catch (e: Exception) { js("window.__waveRestoreReady && window.__waveRestoreReady(false)") }
        }
    }

    // ---- the backup lives in the "Wave" folder of the phone: it stays there when the app is uninstalled ----
    private fun hasAllFiles(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    private fun backupDir(): File = File(Environment.getExternalStorageDirectory(), "Wave")
    private fun backupFile(): File = File(backupDir(), "wave-backup.json")
    private val allFilesLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        js("window.__waveStorage && window.__waveStorage(${hasAllFiles()})")
    }
    private val writePermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        js("window.__waveStorage && window.__waveStorage($ok)")
    }
    private fun askAllFiles() {
        if (Build.VERSION.SDK_INT >= 30) {
            try { allFilesLauncher.launch(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))) }
            catch (e: Exception) {
                try { allFilesLauncher.launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
                catch (e2: Exception) { js("window.__waveStorage && window.__waveStorage(false)") }
            }
        } else writePermLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
    }

    /** Android shows its own "Delete this song?" box; we only hear whether it was confirmed. */
    private val deleteLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        js("window.__waveDeleted && window.__waveDeleted(${r.resultCode == RESULT_OK})")
    }

    private fun deleteMedia(id: Long) {
        try {
            val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
            if (Build.VERSION.SDK_INT >= 30) {
                val pi = MediaStore.createDeleteRequest(contentResolver, listOf(uri))
                deleteLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build())
            } else {
                val n = contentResolver.delete(uri, null, null)
                js("window.__waveDeleted && window.__waveDeleted(${n > 0})")
            }
        } catch (e: Exception) {
            js("window.__waveDeleted && window.__waveDeleted(false)")
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        appContext = applicationContext
        keepBg = getSharedPreferences("wave_native", MODE_PRIVATE).getBoolean("keep_bg", false)
        current = this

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
        requestHighRefreshRate()                               // 90 / 120 Hz phones scroll at full speed
        web.settings.apply {
            setSupportZoom(false)
            builtInZoomControls = false
            textZoom = 100
            cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
        }
        if (!reuse) {
            bridge = Bridge()
            web.addJavascriptInterface(bridge!!, "WaveNative")
        }
        // lets the page open the picture chooser (playlist pictures)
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

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true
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
        if (hasAudioPermission()) { syncLibrary(); return }
        val askedBefore = prefs.getBoolean("asked", false)
        if (askedBefore && !ActivityCompat.shouldShowRequestPermissionRationale(this, audioPermission())) {
            // the system won't show the dialog again: send the user to the app settings
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            return
        }
        prefs.edit().putBoolean("asked", true).apply()
        val wanted = mutableListOf(audioPermission())
        if (Build.VERSION.SDK_INT >= 33) wanted.add(Manifest.permission.POST_NOTIFICATIONS)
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

        /** The mini player was swiped away: remove the notification and stop the service. */
        @JavascriptInterface
        fun clearNowPlaying() {
            val ctx = appContext ?: return
            PlaybackService.clear(ctx)
        }

        /** Opens a web page (for example a YouTube search) in the phone's browser or app. */
        @JavascriptInterface
        fun openExternal(url: String) {
            if (!url.startsWith("https://")) return
            val a = current ?: return
            a.runOnUiThread {
                try { a.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: Exception) { }
            }
        }

        /** Is the Wave backup folder usable, is there a backup, and when was it made. */
        @JavascriptInterface
        fun backupInfo(): String {
            val a = current ?: return "{}"
            val ok = a.hasAllFiles()
            val f = a.backupFile()
            val has = ok && f.exists()
            return "{\"perm\":$ok,\"exists\":$has,\"at\":${if (has) f.lastModified() else 0},\"size\":${if (has) f.length() else 0}}"
        }

        /** Writes the backup into /Wave/wave-backup.json. The old one is kept as wave-backup-previous.json. */
        @JavascriptInterface
        fun backupWrite(json: String): Boolean {
            val a = current ?: return false
            if (!a.hasAllFiles()) return false
            return try {
                val dir = a.backupDir(); dir.mkdirs()
                val main = a.backupFile(); val tmp = File(dir, "wave-backup.tmp")
                tmp.writeText(json, Charsets.UTF_8)
                if (main.exists()) { main.copyTo(File(dir, "wave-backup-previous.json"), true); main.delete() }
                if (!tmp.renameTo(main)) { tmp.copyTo(main, true); tmp.delete() }
                try { BackupManager(a.applicationContext).dataChanged() } catch (e: Exception) { }   // also ask Google's backup to run soon
                true
            } catch (e: Exception) { false }
        }

        /** The text of the backup in the Wave folder ("" when there is none). */
        @JavascriptInterface
        fun backupRead(): String {
            val a = current ?: return ""
            if (!a.hasAllFiles()) return ""
            return try { val f = a.backupFile(); if (f.exists() && f.length() < 60_000_000) f.readText(Charsets.UTF_8) else "" } catch (e: Exception) { "" }
        }

        /** Opens Android's "All files access" screen for Wave (once); the page is told the answer. */
        @JavascriptInterface
        fun backupAskPermission() {
            val a = current ?: return
            a.runOnUiThread { a.askAllFiles() }
        }

        /** Save a backup file (the phone shows its own "save as" screen). */
        @JavascriptInterface
        fun saveBackup(json: String, fileName: String) {
            val a = current ?: return
            a.runOnUiThread { a.pendingBackup = json; a.backupSaver.launch(fileName) }
        }

        /** Let the user pick a backup file; the page is told when it has been read. */
        @JavascriptInterface
        fun pickBackup() {
            val a = current ?: return
            a.runOnUiThread { a.backupPicker.launch(arrayOf("*/*")) }
        }

        /** The text of the backup file that was just picked (given out once). */
        @JavascriptInterface
        fun takeRestoreText(): String {
            val a = current ?: return ""
            val t = a.restoreText ?: ""
            a.restoreText = null
            return t
        }

        /** Share the song file with another app (WhatsApp, Bluetooth, ...). */
        @JavascriptInterface
        fun shareSong(mediaId: Double, title: String) {
            val a = current ?: return
            a.runOnUiThread {
                try {
                    val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, mediaId.toLong())
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "audio/*"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra(Intent.EXTRA_SUBJECT, title)
                        clipData = ClipData.newRawUri(title, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    a.startActivity(Intent.createChooser(send, "Share song"))
                } catch (e: Exception) { }
            }
        }

        /** True when Android is NOT limiting Wave's battery use in the background. */
        @JavascriptInterface
        fun batteryUnrestricted(): Boolean {
            val ctx = appContext ?: return true
            return try {
                (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(ctx.packageName)
            } catch (e: Exception) { true }
        }

        /** Asks Android to let Wave keep playing with the screen off. */
        @JavascriptInterface
        fun openBatterySettings() {
            val a = current ?: return
            a.runOnUiThread {
                try {
                    a.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + a.packageName)))
                } catch (e: Exception) {
                    try { a.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (e2: Exception) { }
                }
            }
        }

        /** Delete the song file from the phone (Android asks the user to confirm). */
        @JavascriptInterface
        fun deleteSong(mediaId: Double) {
            val a = current ?: return
            a.runOnUiThread { a.deleteMedia(mediaId.toLong()) }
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
