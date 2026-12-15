package com.wave.music

import android.content.Context
import android.os.Build
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject

/**
 * Reads the songs the phone has indexed, keeping real music only:
 * voice messages, call/voice recordings, ringtones, alarms, notification
 * sounds, podcasts and audiobooks are left out.
 */
object MusicLibrary {

    const val DEFAULT_MIN_SEC = 40
    private const val PREFS = "wave_native"
    private const val KEY_MIN_SEC = "min_song_sec"

    /** Shortest song to show, in seconds. Chosen in Settings; 0 shows everything that is not a voice note or recording. */
    fun minSeconds(ctx: Context): Int =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_MIN_SEC, DEFAULT_MIN_SEC)

    fun setMinSeconds(ctx: Context, sec: Int) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY_MIN_SEC, sec.coerceIn(0, 600)).apply()
    }

    /** Some phones leave IS_MUSIC at 0 for real songs; a file this long that is not flagged as anything else is still kept. */
    private const val LONG_FILE_MS = 90_000L

    // Folder names that mean "not music". Phrases match inside the folder name, words must be a whole word of it,
    // so a music folder that merely contains letters like "alarm" in a longer word is no longer dropped by accident.
    private val BLOCKED_FOLDER_PHRASES = listOf(
        "whatsapp", "voice note", "voice message", "voice memo", "voicemail", "voice recorder",
        "sound recorder", "call record", "callrecord", "recorder"
    )
    private val BLOCKED_FOLDER_WORDS = setOf(
        "ringtone", "ringtones", "notification", "notifications", "alarm", "alarms", "audiobook", "audiobooks",
        "podcast", "podcasts", "recording", "recordings", "viber", "messenger", "snapchat"
    )
    private val BLOCKED_FOLDER_EXACT = setOf("voice", "voices", "call", "calls", "recordings")
    private val BLOCKED_NAME = Regex(
        "^(ptt|aud|vn|rec|record|recording|new recording|voice|voice memo|voice note|call|audio message)[-_ ]?\\(?\\d.*|.*-wa\\d+.*",
        RegexOption.IGNORE_CASE
    )
    private val BLOCKED_MIME = setOf("audio/amr", "audio/amr-wb", "audio/3gpp", "audio/3gpp2", "audio/x-amr")

    private fun flagOff(col: String) = "($col IS NULL OR $col = 0)"

    @Suppress("DEPRECATION")
    fun listJson(ctx: Context): String {
        val out = JSONArray()
        val m = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI

        val where = StringBuilder()
        val minMs = minSeconds(ctx) * 1000L
        where.append("(${MediaStore.Audio.Media.IS_MUSIC} != 0 OR ${MediaStore.Audio.Media.DURATION} >= $LONG_FILE_MS)")
        where.append(" AND ${flagOff(MediaStore.Audio.Media.IS_RINGTONE)}")
        where.append(" AND ${flagOff(MediaStore.Audio.Media.IS_NOTIFICATION)}")
        where.append(" AND ${flagOff(MediaStore.Audio.Media.IS_ALARM)}")
        where.append(" AND ${flagOff(MediaStore.Audio.Media.IS_PODCAST)}")
        where.append(" AND ${MediaStore.Audio.Media.DURATION} >= $minMs")
        if (Build.VERSION.SDK_INT >= 29) where.append(" AND ${flagOff(MediaStore.Audio.Media.IS_AUDIOBOOK)}")
        if (Build.VERSION.SDK_INT >= 31) where.append(" AND ${flagOff(MediaStore.Audio.Media.IS_RECORDING)}")

        val cols = arrayListOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.DATE_ADDED,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.DATA,
            MediaStore.Audio.Media.MIME_TYPE,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.YEAR,
            MediaStore.Audio.Media.ALBUM_ID,
            MediaStore.Audio.Media.TRACK
        )
        // the album artist tag is only exposed by the system from Android 11
        if (Build.VERSION.SDK_INT >= 30) cols.add(MediaStore.Audio.Media.ALBUM_ARTIST)
        val projection = cols.toTypedArray()
        try {
            ctx.contentResolver.query(
                m, projection, where.toString(), null,
                "${MediaStore.Audio.Media.TITLE} COLLATE NOCASE ASC"
            )?.use { c ->
                val iId = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val iTitle = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val iArtist = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val iAlbum = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
                val iDur = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val iAdded = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)
                val iName = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                val iPath = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DATA)
                val iMime = c.getColumnIndexOrThrow(MediaStore.Audio.Media.MIME_TYPE)
                val iSize = c.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
                val iYear = c.getColumnIndex(MediaStore.Audio.Media.YEAR)
                val iAlbumId = c.getColumnIndex(MediaStore.Audio.Media.ALBUM_ID)
                val iTrack = c.getColumnIndex(MediaStore.Audio.Media.TRACK)
                val iAlbumArtist = if (Build.VERSION.SDK_INT >= 30) c.getColumnIndex(MediaStore.Audio.Media.ALBUM_ARTIST) else -1
                val seenIds = HashSet<Long>()
                val seenPaths = HashSet<String>()
                while (c.moveToNext()) {
                    val id = c.getLong(iId)
                    if (!seenIds.add(id)) continue                       // the same entry twice
                    val path = c.getString(iPath)
                    if (!path.isNullOrBlank() && !seenPaths.add(path)) continue   // the same file listed twice
                    val fileName = clean(c.getString(iName))
                    if (isNotMusic(path, fileName, c.getString(iMime))) continue
                    var title = clean(c.getString(iTitle))
                    if (title.isBlank()) title = fileName.substringBeforeLast('.')
                    val o = JSONObject()
                    o.put("id", id)
                    o.put("title", title)
                    o.put("artist", clean(c.getString(iArtist)))
                    o.put("album", clean(c.getString(iAlbum)))
                    o.put("duration", c.getLong(iDur))
                    o.put("added", c.getLong(iAdded))
                    o.put("size", c.getLong(iSize))
                    o.put("year", if (iYear >= 0) c.getInt(iYear) else 0)
                    o.put("albumId", if (iAlbumId >= 0) c.getLong(iAlbumId) else 0L)
                    o.put("track", if (iTrack >= 0) c.getInt(iTrack) else 0)
                    o.put("albumArtist", if (iAlbumArtist >= 0) clean(c.getString(iAlbumArtist)) else "")
                    o.put("file", fileName)
                    o.put("path", path ?: "")
                    out.put(o)
                }
            }
        } catch (e: Exception) {
            // permission missing or storage unavailable: return what we have
        }
        return out.toString()
    }

    /** Extra safety net for voice notes and recordings that phones flag as "music". */
    private fun isNotMusic(path: String?, fileName: String, mime: String?): Boolean {
        if (mime != null && mime.lowercase() in BLOCKED_MIME) return true
        if (fileName.startsWith("WaveData_") || fileName.startsWith("Wave_Backup") || fileName.contains(".json")) return true   // Wave's own recovery copies
        if (path != null && path.replace('\\', '/').contains("/Wave/Data/")) return true
        if (BLOCKED_NAME.matches(fileName.substringBeforeLast('.').trim())) return true
        if (path != null) {
            val folders = path.lowercase().split('/').dropLast(1)
            for (f in folders) {
                if (f in BLOCKED_FOLDER_EXACT) return true
                if (BLOCKED_FOLDER_PHRASES.any { f.contains(it) }) return true
                if (f.split(Regex("[^a-z0-9]+")).any { it in BLOCKED_FOLDER_WORDS }) return true
            }
        }
        return false
    }

    private fun clean(s: String?): String = if (s == null || s == "<unknown>") "" else s
}
