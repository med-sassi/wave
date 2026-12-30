package com.wave.music

import org.json.JSONObject
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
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
import android.provider.MediaStore
import android.provider.Settings
import android.view.ViewGroup
import android.view.WindowManager
import org.json.JSONArray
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
import androidx.core.app.NotificationManagerCompat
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

    // ---- recovery: storage permission (Android 8-10) and "choose the file yourself" ----
    private var pickedRecovery: String? = null
    private val storagePermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { js("window.__waveStorageChanged && window.__waveStorageChanged()") }
    private val treeLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val res = if (uri == null) "cancel" else if (SharedStore.saveTree(this, uri)) "ok" else "wrong"
        js("window.__waveFolderResult && window.__waveFolderResult('$res')")
    }
    private val recoveryPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        var ok = false
        if (uri != null) {
            try {
                contentResolver.openInputStream(uri)?.use { s ->
                    val b = s.readBytes()
                    if (b.size in 1..64_000_000) { pickedRecovery = String(b, Charsets.UTF_8); ok = true }
                }
            } catch (e: Exception) { }
        }
        js("window.__waveRecoveryPicked && window.__waveRecoveryPicked($ok)")
    }

    private lateinit var web: WebView
    private lateinit var loader: WebViewAssetLoader
    private val prefs by lazy { getSharedPreferences("wave", MODE_PRIVATE) }

    // Music access and notifications are asked for separately: refusing notifications never affects the library or playback.
    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { syncLibrary(); askNotificationPermission() }
    // Wave Nearby: Bluetooth / Wi-Fi permissions are asked only when the person opens Send or Receive.
    private var nearbyAfterPermission: (() -> Unit)? = null
    private val nearbyPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            val next = nearbyAfterPermission
            nearbyAfterPermission = null
            if (nearbyPermitted()) next?.invoke() else nearbyMessage("permission")
        }

    private fun nearbyPermitted(): Boolean =
        Nearby.permissions().all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }

    private fun nearbyMessage(problem: String) = js("window.__waveNearby && window.__waveNearby({phase:'blocked',problem:'$problem'})")

    private fun withNearby(action: () -> Unit) {
        if (!Nearby.available(this)) { nearbyMessage("services"); return }
        if (!hasAudioPermission()) { nearbyMessage("music"); return }
        if (nearbyPermitted()) { action(); return }
        nearbyAfterPermission = action
        nearbyPermissionLauncher.launch(Nearby.permissions())
    }

    private fun attachNearby() {
        Nearby.emit = { json -> js("window.__waveNearby && window.__waveNearby($json)") }
        Nearby.keepAwake = { on ->
            if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    /** What the page may ask of Wave Nearby. Song ids are MediaStore ids, so only songs in the library can be sent. */
    class NearbyBridge {
        private fun onUi(block: MainActivity.() -> Unit) { current?.let { a -> a.runOnUiThread { a.block() } } }

        @JavascriptInterface
        fun send(idsJson: String, groupsJson: String) = onUi {
            val a = try { JSONArray(idsJson) } catch (e: Exception) { JSONArray() }
            val ids = LongArray(a.length()) { a.optLong(it) }
            val groups = try { JSONArray(groupsJson) } catch (e: Exception) { JSONArray() }
            if (ids.isNotEmpty()) withNearby { Nearby.startSending(this, ids, groups) }
        }

        @JavascriptInterface
        fun receive() = onUi { withNearby { Nearby.startReceiving(this) } }

        @JavascriptInterface
        fun connect(id: String) = onUi { Nearby.connect(id) }

        @JavascriptInterface
        fun answer(yes: Boolean) = onUi { Nearby.answerOffer(yes) }

        @JavascriptInterface
        fun cancel() = onUi { Nearby.cancel() }

        @JavascriptInterface
        fun close() = onUi { Nearby.stop() }

        @JavascriptInterface
        fun settings() = onUi {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
    }

    private val notificationLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* denied is fine: music still plays */ }

    // ---- delete songs ----
    private fun js(code: String) { if (::web.isInitialized) web.evaluateJavascript(code, null) }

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
        attachNearby()
        setContentView(web)
        web.setBackgroundColor(if (reuse) 0xFF0C0C0E.toInt() else 0)   // until the page is up, the logo behind shows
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
            web.addJavascriptInterface(NearbyBridge(), "WaveNearby")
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
                    path.startsWith("/art/") -> serveArt(path.removePrefix("/art/").toLongOrNull(), uri.getQueryParameter("hd") == "1")
                    path == "/proxy" -> serveProxy(uri.getQueryParameter("u"), request.requestHeaders)
                    else -> loader.shouldInterceptRequest(uri)
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true

            override fun onPageFinished(view: WebView, url: String) { view.setBackgroundColor(0xFF0C0C0E.toInt()) }
        }
        if (!reuse) web.loadUrl("https://$HOST/assets/index.html")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("window.__waveBack ? window.__waveBack() : false") { result ->
                    if (result != "true") moveTaskToBack(true)
                }
            }
        })

        // First launch after install: let the intro finish before the system permission box covers it.
        if (prefs.getBoolean("asked", false)) askPermission()
        else web.postDelayed({ if (!isFinishing && !isDestroyed) askPermission() }, 3600)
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

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) Nearby.onBackground()
    }

    override fun onDestroy() {
        if (current === this) {
            Nearby.stop()
            Nearby.emit = {}
            Nearby.keepAwake = {}
            current = null
        }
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

    /**
     * Asks for access to music. [fromUser] is true only when the person tapped "Allow access" in the app:
     * then, if Android will not show the dialog any more, we open the app settings page.
     * On a normal launch we never jump to the settings page by ourselves.
     */
    private fun askPermission(fromUser: Boolean = false) {
        if (hasAudioPermission()) { syncLibrary(); askNotificationPermission(); return }
        val askedBefore = prefs.getBoolean("asked", false)
        if (askedBefore && !ActivityCompat.shouldShowRequestPermissionRationale(this, audioPermission())) {
            if (fromUser) startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            return
        }
        prefs.edit().putBoolean("asked", true).apply()
        permissionLauncher.launch(audioPermission())
    }

    /** Android 13+: notifications are a separate permission. Asked once; a refusal is respected and playback still works. */
    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        if (prefs.getBoolean("notif_asked", false)) return
        prefs.edit().putBoolean("notif_asked", true).apply()
        try { notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) } catch (e: Exception) { }
    }

    private fun syncLibrary() {
        if (::web.isInitialized) web.evaluateJavascript("window.__waveSync && window.__waveSync()", null)
    }

    // ---------- bridge used by the interface ----------

    class Bridge {
        @JavascriptInterface
        fun hasPermission(): Boolean = current?.hasAudioPermission() ?: false

        @JavascriptInterface
        fun requestPermission() { current?.let { a -> a.runOnUiThread { a.askPermission(true) } } }

        @JavascriptInterface
        fun getAudioList(): String {
            val ctx = appContext ?: current?.applicationContext ?: return "[]"
            return MusicLibrary.listJson(ctx)
        }

        /** Songs shorter than this many seconds are left out of the library (Settings > Library). */
        @JavascriptInterface
        fun getMinSongSeconds(): Double {
            val ctx = appContext ?: current?.applicationContext ?: return MusicLibrary.DEFAULT_MIN_SEC.toDouble()
            return MusicLibrary.minSeconds(ctx).toDouble()
        }

        @JavascriptInterface
        fun setMinSongSeconds(seconds: Double) {
            val ctx = appContext ?: return
            MusicLibrary.setMinSeconds(ctx, seconds.toInt())
        }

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

        // ---- backups (private storage inside Wave) ----
        private fun bctx(): Context? = appContext ?: current?.applicationContext

        /** One background thread for all backup file work (shared by every screen instance, so two operations never overlap). */
        private companion object { val io: ExecutorService = Executors.newSingleThreadExecutor() }

        /** op: index | read | write | autoWrite | delete | deleteMany. The answer arrives as window.__waveAsync(id, text or null). */
        @JavascriptInterface
        fun bkAsync(op: String, a: String, b: String, id: String) {
            io.execute {
                val res: String? = try {
                    when (op) {
                        "index" -> bctx()?.let { BackupStore.index(it) }
                        "read" -> if (a == "auto") autoRead(b) else backupRead(b)
                        "write" -> backupWrite(a, b)
                        "autoWrite" -> autoWrite(b)
                        "delete" -> if (a == "auto") bctx()?.let { SharedStore.delete(it, SharedStore.AUTO, b).toString() } else backupDelete(b).toString()
                        "deleteMany" -> bctx()?.let { BackupStore.deleteMany(it, a) }
                        else -> null
                    }
                } catch (e: Throwable) { null }          // includes running out of memory on a huge file: the page is told it failed
                val act = current ?: return@execute
                act.runOnUiThread { act.js("window.__waveAsync && window.__waveAsync(" + JSONObject.quote(id) + "," + (if (res == null) "null" else JSONObject.quote(res)) + ")") }
            }
        }

        @JavascriptInterface
        fun backupList(): String { val c = bctx() ?: return "[]"; return BackupStore.list(c) }

        @JavascriptInterface
        fun backupWrite(name: String, json: String): String { val c = bctx() ?: return "error"; return BackupStore.write(c, name, json) }

        @JavascriptInterface
        fun backupRead(name: String): String { val c = bctx() ?: return ""; return BackupStore.read(c, name) }

        @JavascriptInterface
        fun backupDelete(name: String): Boolean { val c = bctx() ?: return false; return BackupStore.delete(c, name) }

        // ---- automatic data preservation (Downloads/Wave/Auto) ----
        /** "ok", "denied", "nospace" or "error". The old package is kept until the new one is complete. */
        @JavascriptInterface
        fun autoWrite(json: String): String { val c = bctx() ?: return "error"; return try { SharedStore.autoWrite(c, json) } catch (e: Exception) { "error" } }

        /** Recovery packages Wave can see, newest first: [{name,size,modified,fv,av,created}] */
        @JavascriptInterface
        fun autoList(): String {
            val c = bctx() ?: return "[]"
            return try { SharedStore.listJson(c, SharedStore.AUTO) { SharedStore.autoStamp(it) }.toString() } catch (e: Exception) { "[]" }
        }

        @JavascriptInterface
        fun autoRead(name: String): String { val c = bctx() ?: return ""; return try { SharedStore.read(c, SharedStore.AUTO, name) ?: "" } catch (e: Exception) { "" } }

        /** {sdk, canWrite, canSeeAll, needs: none | permission | allfiles} */
        @JavascriptInterface
        fun storageStatus(): String { val c = bctx() ?: return "{}"; return try { SharedStore.status(c) } catch (e: Exception) { "{}" } }

        /** Asks for the permission this Android version needs; the answer comes back as window.__waveStorageChanged(). */
        @JavascriptInterface
        fun requestStorageAccess() {
            val a = current ?: return
            a.runOnUiThread {
                try {
                    if (Build.VERSION.SDK_INT >= 30) {
                        // Android 11+ has no runtime dialog for a shared folder: its own folder screen opens on Downloads/Wave
                        SharedStore.ensureFolder(a)
                        a.treeLauncher.launch(SharedStore.pickerStart())
                    } else {
                        a.storagePermLauncher.launch(if (Build.VERSION.SDK_INT >= 29) Manifest.permission.READ_EXTERNAL_STORAGE else Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    }
                } catch (e: Exception) { a.js("window.__waveStorageChanged && window.__waveStorageChanged()") }
            }
        }

        /** Lets the user choose a Wave data file themselves (only used when nothing could be found automatically). */
        @JavascriptInterface
        fun pickRecoveryFile() {
            val a = current ?: return
            a.runOnUiThread {
                try { a.recoveryPicker.launch(arrayOf("application/json", "text/plain", "application/octet-stream", "*/*")) }
                catch (e: Exception) { a.js("window.__waveRecoveryPicked && window.__waveRecoveryPicked(false)") }
            }
        }

        @JavascriptInterface
        fun pickedText(): String { val a = current ?: return ""; val t = a.pickedRecovery ?: ""; a.pickedRecovery = null; return t }

        /** Reloads the interface so restored data is read fresh. */
        @JavascriptInterface
        fun reloadApp() { current?.let { a -> a.runOnUiThread { a.web.reload() } } }

        // ---- storage and notifications pages ----
        @JavascriptInterface
        fun cacheSize(): Double { val c = bctx() ?: return 0.0; return BackupStore.cacheBytes(c).toDouble() }

        @JavascriptInterface
        fun clearCache(): Boolean { val c = bctx() ?: return false; return BackupStore.clearCache(c) }

        @JavascriptInterface
        fun notificationsAllowed(): Boolean {
            val c = bctx() ?: return false
            return try { NotificationManagerCompat.from(c).areNotificationsEnabled() } catch (e: Exception) { false }
        }

        @JavascriptInterface
        fun openNotificationSettings() {
            val a = current ?: return
            a.runOnUiThread {
                try {
                    a.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, a.packageName))
                } catch (e: Exception) { }
            }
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

        /** Share several song files at once with another app. */
        @JavascriptInterface
        fun shareSongs(idsJson: String) {
            val a = current ?: return
            a.runOnUiThread {
                try {
                    val ids = JSONArray(idsJson)
                    val uris = ArrayList<Uri>()
                    for (i in 0 until minOf(ids.length(), 100)) {
                        uris.add(ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, ids.getLong(i)))
                    }
                    if (uris.isEmpty()) return@runOnUiThread
                    val send = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                        type = "audio/*"
                        putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                        clipData = ClipData.newRawUri("Songs", uris[0]).also { clip ->
                            uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
                        }
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    a.startActivity(Intent.createChooser(send, "Share songs"))
                } catch (e: Exception) { }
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

    private fun serveArt(id: Long?, hd: Boolean = false): WebResourceResponse {
        if (id == null || !hasAudioPermission()) return status(404, "Not Found")
        val bytes = (if (hd) ArtCache.getHd(this, id) else ArtCache.get(this, id)) ?: return status(404, "Not Found")
        return WebResourceResponse(
            if (hd) ArtCache.mime(bytes) else "image/jpeg", null, 200, "OK",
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
