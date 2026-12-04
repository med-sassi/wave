package com.wave.music

/** Boundary between the Discover UI and the replaceable audio-download implementation. */
interface AudioDownloadService {
    fun start(url: String)
}
