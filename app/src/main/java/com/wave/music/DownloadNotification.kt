package com.wave.music

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat

internal object DownloadNotification {
    const val CHANNEL_ID = "wave_audio_downloads"
    const val NOTIFICATION_ID = 42

    fun createChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Audio downloads", NotificationManager.IMPORTANCE_LOW)
                    .apply { description = "Progress for audio downloads started in Wave" }
            )
        }
    }

    fun build(context: Context, title: String, detail: String, percent: Int, finished: Boolean = false): Notification {
        val openApp = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title.ifBlank { "Wave audio download" })
            .setContentText(detail)
            .setStyle(NotificationCompat.BigTextStyle().bigText(detail))
            .setContentIntent(openApp)
            .setOnlyAlertOnce(true)
            .setOngoing(!finished)
            .setAutoCancel(finished)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
        if (!finished) builder.setProgress(100, percent.coerceIn(0, 100), percent <= 0)
        else builder.setProgress(0, 0, false)
        return builder.build()
    }
}
