package com.wave.music

/** Metadata extracted from yt-dlp's info JSON for display and MP3 tagging. */
data class DownloadMetadata(
    val title: String,
    val artist: String,
    val thumbnail: String?
)
