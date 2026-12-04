package com.wave.music

import android.content.Context

/** Local emergency switch. Disable with setEnabled(context, false) without changing the UI. */
object DownloadFeatureFlag {
    private const val PREFS = "wave_download_feature"
    private const val KEY_ENABLED = "youtube_mp3_enabled"

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).apply()
    }
}
