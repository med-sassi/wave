package com.wave.music

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/** Owns the download lifetime independently of MainActivity and its WebView. */
class DownloadForegroundService : Service() {
    companion object {
        const val ACTION_START = "com.wave.music.download.START"
        const val ACTION_PROGRESS = "com.wave.music.download.PROGRESS"
        const val EXTRA_URL = "url"
        const val EXTRA_PERCENT = "percent"
        const val EXTRA_DETAIL = "detail"
        const val EXTRA_TITLE = "title"
        const val EXTRA_ARTIST = "artist"
        const val EXTRA_THUMBNAIL = "thumbnail"
        const val EXTRA_OK = "ok"
        const val EXTRA_MESSAGE = "message"
        private const val PREFS = "wave_download_state"
        private const val LOCK_TAG = "Wave:AudioDownload"

        fun start(context: Context, url: String) {
            val intent = Intent(context, DownloadForegroundService::class.java)
                .setAction(ACTION_START).putExtra(EXTRA_URL, url)
            ContextCompat.startForegroundService(context, intent)
        }

        fun savedState(context: Context): JSONObject = JSONObject().apply {
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            put("active", p.getBoolean("active", false))
            put("percent", p.getInt("percent", 0))
            put("detail", p.getString("detail", "") ?: "")
            put("title", p.getString("title", "") ?: "")
            put("artist", p.getString("artist", "") ?: "")
            put("thumbnail", p.getString("thumbnail", "") ?: "")
            put("ok", p.getBoolean("ok", false))
            put("message", p.getString("message", "") ?: "")
        }
    }

    private val running = AtomicBoolean(false)
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        DownloadNotification.createChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_START) {
            if (!running.get()) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (running.get()) return START_NOT_STICKY
        val url = intent.getStringExtra(EXTRA_URL).orEmpty()
        if (!DownloadFeatureFlag.isEnabled(this)) {
            publish(false, 0, "Downloads are currently disabled.", null, "", "", null)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (!validYouTubeUrl(url)) {
            publish(false, 0, "Paste a valid YouTube link.", null, "", "", null)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (!running.compareAndSet(false, true)) return START_NOT_STICKY

        ServiceCompat.startForeground(
            this,
            DownloadNotification.NOTIFICATION_ID,
            DownloadNotification.build(this, "Wave download", "Preparing download…", 0),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        )
        acquireWakeLock()
        Thread({
            var title = "Wave download"
            var artist = ""
            var thumbnail: String? = null
            var completed = false
            try {
                val engine = YtDlpAudioDownloadService(applicationContext)
                val uri = engine.execute(url) { percent, detail, metadata ->
                    if (metadata != null) {
                        title = metadata.title
                        artist = metadata.artist
                        thumbnail = metadata.thumbnail
                    }
                    publish(true, percent, detail, metadata, title, artist, thumbnail)
                }
                publish(false, 100, "Saved to Music/Wave", DownloadMetadata(title, artist, thumbnail), title, artist, thumbnail, true, "MP3 saved")
                completed = true
                Log.i("WaveDownload", "MP3 saved: $uri")
            } catch (e: Exception) {
                val message = (e.cause?.message ?: e.message ?: "Download failed").take(500)
                publish(false, 0, message, null, title, artist, thumbnail, false, message)
                Log.e("WaveDownload", message, e)
            } finally {
                releaseWakeLock()
                running.set(false)
                stopForeground(if (completed) STOP_FOREGROUND_DETACH else STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }
        }, "WaveAudioDownload").start()
        return START_NOT_STICKY
    }

    private fun publish(
        active: Boolean,
        percent: Int,
        detail: String,
        metadata: DownloadMetadata?,
        title: String,
        artist: String,
        thumbnail: String?,
        ok: Boolean = false,
        message: String = detail
    ) {
        val p = getSharedPreferences("wave_download_state", MODE_PRIVATE)
        p.edit()
            .putBoolean("active", active)
            .putInt("percent", percent)
            .putString("detail", detail)
            .putString("title", metadata?.title ?: title)
            .putString("artist", metadata?.artist ?: artist)
            .putString("thumbnail", metadata?.thumbnail ?: thumbnail)
            .putBoolean("ok", ok)
            .putString("message", message)
            .apply()
        val intent = Intent(ACTION_PROGRESS).setPackage(packageName)
            .putExtra(EXTRA_PERCENT, percent)
            .putExtra(EXTRA_DETAIL, detail)
            .putExtra(EXTRA_TITLE, metadata?.title ?: title)
            .putExtra(EXTRA_ARTIST, metadata?.artist ?: artist)
            .putExtra(EXTRA_THUMBNAIL, metadata?.thumbnail ?: thumbnail)
            .putExtra(EXTRA_OK, ok)
            .putExtra(EXTRA_MESSAGE, message)
        sendBroadcast(intent)
        if (active || ok) {
            val n = DownloadNotification.build(this, metadata?.title ?: title, detail, percent, !active)
            val manager = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
            manager.notify(DownloadNotification.NOTIFICATION_ID, n)
        }
    }

    private fun acquireWakeLock() {
        try {
            val manager = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, LOCK_TAG).apply {
                setReferenceCounted(false)
                acquire(3 * 60 * 60 * 1000L)
            }
        } catch (e: Exception) { Log.w("WaveDownload", "Could not acquire download wake lock", e) }
    }

    private fun releaseWakeLock() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) { }
        wakeLock = null
    }

    private fun validYouTubeUrl(value: String): Boolean = runCatching {
        val uri = android.net.Uri.parse(value.trim())
        val host = uri.host?.lowercase().orEmpty()
        uri.scheme == "https" && (host == "youtu.be" || host == "youtube.com" || host.endsWith(".youtube.com"))
    }.getOrDefault(false)

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }
}
