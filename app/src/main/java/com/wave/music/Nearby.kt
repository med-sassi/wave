package com.wave.music

import android.Manifest
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.Settings
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionsClient
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.Executors

/**
 * Wave Nearby: sends songs to another phone running Wave, with no internet.
 *
 * Google's Nearby Connections does discovery (Bluetooth) and the link (Wi-Fi). On top of it:
 *   sender  --connection request-->  receiver shows name + code, taps Connect
 *   sender  --offer (list, sizes, checksums)-->  receiver reviews, accepts or rejects
 *   for each song: "file" message + stream  -->  receiver checks size, checksum and type, saves, answers "ack"
 *
 * Everything here runs on the main thread except reading, hashing and saving (worker).
 * The screen is drawn by the web page from the snapshots sent through [emit].
 */
object Nearby {
    private const val SERVICE_ID = "com.wave.music.NEARBY"
    private const val JSON_FRAME: Byte = 0
    private const val OFFER_FRAME: Byte = 1
    private const val CHUNK = 24 * 1024
    private const val MAX_PARTS = 200
    private const val STALL_MS = 40_000L

    /** Receives one JSON snapshot for the screen. */
    var emit: (String) -> Unit = {}
    /** Told when the screen should stay on. */
    var keepAwake: (Boolean) -> Unit = {}

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    private var app: Context? = null
    private var client: ConnectionsClient? = null

    // ---- the current session. [session] changes on every start/stop, so late callbacks are ignored. ----
    @Volatile private var session = 0
    @Volatile private var aborted = false     // the transfer ended; a file still being read must not be saved
    private var role = ""                 // "send" or "receive"
    private var phase = "idle"
    private var error = ""
    private val devices = LinkedHashMap<String, String>()
    private var peer: String? = null
    private var peerName = ""
    private var code = ""
    private var connected = false

    private var wanted = LongArray(0)     // sender: song ids
    private var groups = JSONArray()      // playlists / albums: {type, name, items:[index]}
    private var songs: List<NearbySong> = emptyList()
    private var index = -1
    private var doneBytes = 0L
    private var currentBytes = 0L
    private var totalBytes = 0L
    private var startedAt = 0L
    private var lastProgress = 0L
    private var lastEmit = 0L
    private var okCount = 0
    private var skipCount = 0
    private val failed = ArrayList<String>()
    private val libraryIds = HashMap<Int, Long>()      // receiver: offer index -> library id
    private val duplicates = HashMap<Int, Long>()

    private var offerParts = arrayOfNulls<ByteArray>(0)
    private val waitingStreams = HashMap<Long, Payload>()
    private val waitingMeta = HashMap<Long, Int>()
    private val attempted = HashSet<Int>()            // receiver: each file may be sent once
    private var reading = false                       // receiver: one file at a time
    private var activePayload = 0L
    private var activeInput: InputStream? = null
    private var result: JSONObject? = null

    // ---------- what the phone needs ----------

    fun available(ctx: Context): Boolean = try {
        GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(ctx) == ConnectionResult.SUCCESS
    } catch (e: Exception) { false }

    fun permissions(): Array<String> {
        val p = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            p.add(Manifest.permission.BLUETOOTH_ADVERTISE)
            p.add(Manifest.permission.BLUETOOTH_CONNECT)
            p.add(Manifest.permission.BLUETOOTH_SCAN)
        }
        if (Build.VERSION.SDK_INT >= 33) p.add(Manifest.permission.NEARBY_WIFI_DEVICES)
        if (Build.VERSION.SDK_INT <= 32) p.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT in 29..32) p.add(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT <= 28) p.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        return p.toTypedArray()
    }

    private fun deviceName(ctx: Context): String {
        val set = try { Settings.Global.getString(ctx.contentResolver, "device_name") } catch (e: Exception) { null }
        return (set?.takeIf { it.isNotBlank() } ?: Build.MODEL ?: "Android phone").take(40)
    }

    // ---------- starting and stopping ----------

    private fun begin(ctx: Context, newRole: String) {
        shutdown()
        app = ctx.applicationContext
        client = com.google.android.gms.nearby.Nearby.getConnectionsClient(ctx.applicationContext)
        role = newRole
        aborted = false
        error = ""
        result = null
        devices.clear(); failed.clear(); libraryIds.clear(); duplicates.clear()
        songs = emptyList(); groups = JSONArray(); index = -1
        doneBytes = 0; currentBytes = 0; totalBytes = 0; startedAt = 0; okCount = 0; skipCount = 0
        tempDir().deleteRecursively()
        keepAwake(true)
    }

    /** Ends radios and connection. Does not forget what is shown on screen. */
    private fun shutdown() {
        session++
        try {
            client?.stopDiscovery()
            client?.stopAdvertising()
            client?.stopAllEndpoints()
        } catch (e: Exception) { }
        try { activeInput?.close() } catch (e: Exception) { }
        activeInput = null
        waitingStreams.clear(); waitingMeta.clear()
        attempted.clear(); reading = false
        offerParts = arrayOfNulls(0)
        peer = null; peerName = ""; code = ""; connected = false
        main.removeCallbacks(watchdog)
        keepAwake(false)
    }

    /** The person closed the screen (or Wave is going away). */
    fun stop() {
        if (phase == "transfer") { cancel(); return }
        // after "done" the link closes by itself, so that the last message still reaches the other phone
        if (phase != "idle" && phase != "done") shutdown()
        phase = "idle"; role = ""; result = null
        push(true)
    }

    /** Wave went to the background: do not stay discoverable unless something is already being transferred. */
    fun onBackground() {
        if (phase == "searching" || phase == "waiting") stop()
    }

    fun startSending(ctx: Context, ids: LongArray, collections: JSONArray) {
        begin(ctx, "send")
        wanted = ids.take(NearbyFiles.MAX_FILES).toLongArray()
        groups = collections
        phase = "searching"
        push(true)
        val s = session
        val options = DiscoveryOptions.Builder().setStrategy(Strategy.P2P_POINT_TO_POINT).build()
        client!!.startDiscovery(SERVICE_ID, discovery, options)
            .addOnFailureListener { if (s == session) fail(radioMessage(it)) }
    }

    fun startReceiving(ctx: Context) {
        begin(ctx, "receive")
        phase = "waiting"
        push(true)
        val s = session
        val options = AdvertisingOptions.Builder().setStrategy(Strategy.P2P_POINT_TO_POINT).build()
        client!!.startAdvertising(deviceName(ctx), SERVICE_ID, lifecycle(), options)
            .addOnFailureListener { if (s == session) fail(radioMessage(it)) }
    }

    private fun radioMessage(e: Exception): String =
        "Nearby could not start. Turn on Bluetooth and Wi-Fi (on older Android also Location) and try again. (${e.message ?: "unknown error"})"

    /** Sender: the person picked a device. */
    fun connect(id: String) {
        val ctx = app ?: return
        if (role != "send" || phase != "searching" || !devices.containsKey(id)) return
        phase = "connecting"; peer = id; peerName = devices[id] ?: ""
        push(true)
        client?.stopDiscovery()
        val s = session
        client?.requestConnection(deviceName(ctx), id, lifecycle())
            ?.addOnFailureListener { if (s == session) fail("Could not reach that phone. Keep both phones close and try again.") }
    }

    private fun restartReceiving() {
        val ctx = app ?: return
        startReceiving(ctx)
    }

    /** Receiver: accept or reject the list of songs. */
    fun answerOffer(yes: Boolean) {
        if (role != "receive" || phase != "review") return
        if (!yes) {
            send(JSONObject().put("t", "answer").put("ok", false).put("reason", "The other phone declined."))
            finish("cancelled", "You declined. Nothing was received.", 500)
            return
        }
        val need = NearbyFiles.bytesNeeded(songs.filterIndexed { i, _ -> i !in duplicates })
        if (duplicates.size < songs.size && NearbyFiles.freeBytes() < need) {
            send(JSONObject().put("t", "answer").put("ok", false).put("reason", "The other phone does not have enough storage."))
            finish("failed", "Not enough free storage for these songs.", 500)
            return
        }
        phase = "transfer"; startedAt = System.currentTimeMillis()
        totalBytes = songs.filterIndexed { i, _ -> i !in duplicates }.sumOf { it.size }
        for ((i, id) in duplicates) libraryIds[i] = id
        skipCount = duplicates.size
        watch()
        push(true)
        send(JSONObject().put("t", "answer").put("ok", true).put("skip", JSONArray(duplicates.keys.toList())))
    }

    fun cancel() {
        if (phase == "idle" || phase == "done") { stop(); return }
        // "declined": the receiver said no before any file moved, so the sender can be told exactly that
        if (connected) send(JSONObject().put("t", "cancel").put("declined", role == "receive" && phase != "transfer"))
        if (activePayload != 0L) client?.cancelPayload(activePayload)
        finish("cancelled", "Transfer cancelled.", 500)
    }

    // ---------- connection ----------

    private val discovery = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(id: String, info: DiscoveredEndpointInfo) {
            if (role != "send" || info.serviceId != SERVICE_ID) return
            devices[id] = info.endpointName.take(40)
            push(true)
        }

        override fun onEndpointLost(id: String) {
            if (devices.remove(id) != null) push(true)
        }
    }

    private fun lifecycle(): ConnectionLifecycleCallback {
        val s = session
        return object : ConnectionLifecycleCallback() {
            override fun onConnectionInitiated(id: String, info: ConnectionInfo) {
                if (s != session) return
                if (role == "receive") {
                    if (phase != "waiting") { client?.rejectConnection(id); return }
                    peer = id; peerName = info.endpointName.take(40); code = info.authenticationDigits
                    // Only the link is opened here, so that the song list can arrive. No file is accepted
                    // until the person taps Accept on that list (see payloads and answerOffer).
                    phase = "connecting"
                    push(true)
                    client?.acceptConnection(id, payloads(s))
                } else {
                    if (id != peer || phase != "connecting") { client?.rejectConnection(id); return }
                    code = info.authenticationDigits        // the sender already chose this phone
                    push(true)
                    client?.acceptConnection(id, payloads(s))
                }
            }

            override fun onConnectionResult(id: String, resolution: ConnectionResolution) {
                if (s != session || id != peer) return
                if (phase != "connecting") {   // cancelled meanwhile
                    if (resolution.status.isSuccess) client?.stopAllEndpoints()
                    return
                }
                if (!resolution.status.isSuccess) {
                    if (role == "receive") restartReceiving() else fail("The other phone declined or is no longer available.")
                    return
                }
                connected = true
                client?.stopAdvertising()
                if (role == "send") prepare() else { phase = "connected"; push(true) }
            }

            override fun onDisconnected(id: String) {
                if (s != session || id != peer) return
                connected = false
                when (phase) {
                    "done", "idle" -> { }
                    else -> fail("The connection to the other phone was lost.")
                }
            }
        }
    }

    // ---------- sender ----------

    /** Reads and checksums the chosen songs, then sends the offer. */
    private fun prepare() {
        val ctx = app ?: return
        val s = session
        phase = "preparing"; index = 0
        push(true)
        val ids = wanted
        worker.execute {
            val list = ArrayList<NearbySong>()
            val position = HashMap<Long, Int>()
            for ((n, id) in ids.withIndex()) {
                if (s != session) return@execute
                NearbyFiles.describe(ctx, id, list.size < NearbyFiles.MAX_ART)?.let { position[id] = list.size; list.add(it) }
                main.post { if (s == session) { index = n + 1; push(false) } }
            }
            main.post {
                if (s != session || phase != "preparing") return@post
                if (list.isEmpty()) { send(JSONObject().put("t", "cancel")); fail("None of the chosen songs can be read or sent."); return@post }
                songs = list
                totalBytes = list.sumOf { it.size }
                sendOffer(list, remapGroups(position))
                phase = "offered"
                push(true)
            }
        }
    }

    /** Groups arrive with song ids; the offer refers to positions in the file list. */
    private fun remapGroups(position: HashMap<Long, Int>): JSONArray {
        val out = JSONArray()
        for (g in 0 until groups.length()) {
            val o = groups.optJSONObject(g) ?: continue
            val items = JSONArray()
            val a = o.optJSONArray("ids") ?: continue
            for (k in 0 until a.length()) position[a.optLong(k, -1)]?.let { items.put(it) }
            if (items.length() > 0) out.put(JSONObject().put("type", o.optString("type")).put("name", o.optString("name").take(120)).put("items", items))
        }
        return out
    }

    private fun sendOffer(list: List<NearbySong>, g: JSONArray) {
        val files = JSONArray()
        for (f in list) files.put(JSONObject().put("name", f.name).put("size", f.size).put("sha", f.sha).put("title", f.title).put("artist", f.artist).put("art", f.art))
        val bytes = JSONObject().put("files", files).put("groups", g).toString().toByteArray(Charsets.UTF_8)
        val parts = (bytes.size + CHUNK - 1) / CHUNK
        val id = peer ?: return
        for (p in 0 until parts) {
            val out = ByteArrayOutputStream()
            out.write(OFFER_FRAME.toInt()); out.write(p); out.write(parts)
            out.write(bytes, p * CHUNK, minOf(CHUNK, bytes.size - p * CHUNK))
            client?.sendPayload(id, Payload.fromBytes(out.toByteArray()))
        }
    }

    private fun sendNext(skip: Set<Int>) {
        val ctx = app ?: return
        val id = peer ?: return
        do { index++ } while (index < songs.size && index in skip)
        currentBytes = 0
        if (index >= songs.size) {
            send(JSONObject().put("t", "done"))
            return
        }
        val song = songs[index]
        push(true)
        try {
            val fd: ParcelFileDescriptor = ctx.contentResolver.openFileDescriptor(NearbyFiles.songUri(song.mediaId), "r")
                ?: throw IllegalStateException("cannot open")
            val payload = Payload.fromStream(fd)
            activePayload = payload.id
            send(JSONObject().put("t", "file").put("i", index).put("pid", payload.id.toString()))
            client?.sendPayload(id, payload)
        } catch (e: Exception) {
            send(JSONObject().put("t", "cancel"))
            fail("\"${song.name}\" could not be read. It may have been moved or deleted.")
        }
    }

    private var skipSet: Set<Int> = emptySet()

    // ---------- messages ----------

    private fun send(o: JSONObject) {
        val id = peer ?: return
        val body = o.toString().toByteArray(Charsets.UTF_8)
        val frame = ByteArray(body.size + 1)
        frame[0] = JSON_FRAME
        body.copyInto(frame, 1)
        try { client?.sendPayload(id, Payload.fromBytes(frame)) } catch (e: Exception) { }
    }

    private fun payloads(s: Int) = object : PayloadCallback() {
        override fun onPayloadReceived(id: String, payload: Payload) {
            if (s != session || id != peer) return
            try {
                if (payload.type == Payload.Type.BYTES) onFrame(payload.asBytes() ?: return)
                else if (payload.type == Payload.Type.STREAM && role == "receive" && phase == "transfer") {
                    if (reading || waitingStreams.isNotEmpty()) { client?.cancelPayload(payload.id); fail("The other phone sent an unexpected file."); return }
                    waitingStreams[payload.id] = payload
                    startReading(payload.id)
                } else client?.cancelPayload(payload.id)      // nothing else is ever expected
            } catch (e: Exception) {
                fail("The other phone sent something Wave could not understand.")
            }
        }

        override fun onPayloadTransferUpdate(id: String, update: PayloadTransferUpdate) {
            if (s != session || id != peer || update.payloadId != activePayload || phase != "transfer") return
            lastProgress = System.currentTimeMillis()
            if (role == "send") {
                currentBytes = minOf(update.bytesTransferred, songs.getOrNull(index)?.size ?: 0L)
                push(false)
            }
            if (update.status == PayloadTransferUpdate.Status.FAILURE) fail("The transfer was interrupted.")
        }
    }

    private fun onFrame(frame: ByteArray) {
        if (frame.isEmpty()) return
        lastProgress = System.currentTimeMillis()
        if (frame[0] == OFFER_FRAME) {
            if (role != "receive" || phase != "connected" || frame.size < 3) return
            val part = frame[1].toInt() and 0xFF
            val parts = frame[2].toInt() and 0xFF
            if (parts < 1 || parts > MAX_PARTS || part >= parts) { fail("The list of songs was not valid."); return }
            if (offerParts.size != parts) offerParts = arrayOfNulls(parts)
            offerParts[part] = frame.copyOfRange(3, frame.size)
            if (offerParts.all { it != null }) {
                val all = ByteArrayOutputStream()
                offerParts.forEach { all.write(it!!) }
                offerParts = arrayOfNulls(0)
                review(String(all.toByteArray(), Charsets.UTF_8))
            }
            return
        }
        val m = JSONObject(String(frame, 1, frame.size - 1, Charsets.UTF_8))
        when (m.optString("t")) {
            "cancel" -> finish("cancelled", if (m.optBoolean("declined")) "The other phone declined." else "The other phone cancelled the transfer.", 0)
            "answer" -> if (role == "send" && phase == "offered") {
                if (!m.optBoolean("ok")) { finish("cancelled", m.optString("reason", "The other phone declined.").take(200), 300); return }
                val a = m.optJSONArray("skip") ?: JSONArray()
                skipSet = (0 until a.length()).map { a.optInt(it, -1) }.filter { it in songs.indices }.toSet()
                skipCount = skipSet.size
                totalBytes = songs.filterIndexed { i, _ -> i !in skipSet }.sumOf { it.size }
                phase = "transfer"; startedAt = System.currentTimeMillis(); index = -1
                watch()
                sendNext(skipSet)
            }
            "ack" -> if (role == "send" && phase == "transfer" && m.optInt("i", -1) == index) {
                val song = songs.getOrNull(index) ?: return
                if (m.optBoolean("ok")) okCount++ else failed.add("${song.name}\n${m.optString("why").take(200)}")
                doneBytes += song.size
                sendNext(skipSet)
            }
            "file" -> if (role == "receive" && phase == "transfer") {
                val i = m.optInt("i", -1)
                val pid = m.optString("pid").toLongOrNull() ?: return
                if (i !in songs.indices || i in duplicates || reading || waitingMeta.isNotEmpty() || !attempted.add(i)) { fail("The other phone sent an unexpected file."); return }
                waitingMeta[pid] = i
                startReading(pid)
            }
            "done" -> if (role == "receive" && phase == "transfer") {
                send(JSONObject().put("t", "bye"))
                finish(if (failed.isEmpty() && okCount + skipCount == songs.size) "completed" else "failed", "", 1500)
            }
            "bye" -> if (role == "send" && phase == "transfer") {
                finish(if (failed.isEmpty() && okCount + skipCount == songs.size) "completed" else "failed", "", 0)
            }
        }
    }

    // ---------- receiver ----------

    /** Validates the offer, looks for songs already on this phone, then asks the person. */
    private fun review(text: String) {
        val ctx = app ?: return
        val s = session
        val list = ArrayList<NearbySong>()
        val g: JSONArray
        try {
            val o = JSONObject(text)
            val files = o.getJSONArray("files")
            require(files.length() in 1..NearbyFiles.MAX_FILES)
            val sha = Regex("^[0-9a-f]{64}$")
            for (i in 0 until files.length()) {
                val f = files.getJSONObject(i)
                val name = NearbyFiles.safeName(f.getString("name"))
                val size = f.getLong("size")
                require(NearbyFiles.supported(name) && size > 0 && size <= NearbyFiles.MAX_FILE_BYTES && sha.matches(f.getString("sha")))
                list.add(NearbySong(name, size, f.getString("sha"), f.optString("title").take(200), f.optString("artist").take(200), 0,
                    if (i < NearbyFiles.MAX_ART) NearbyFiles.cleanArt(f.optString("art")) else ""))
            }
            g = o.optJSONArray("groups") ?: JSONArray()
            require(g.length() <= 50)
        } catch (e: Exception) {
            send(JSONObject().put("t", "answer").put("ok", false).put("reason", "The other phone could not accept that list."))
            finish("failed", "The list of songs was not valid. Nothing was received.", 500)
            return
        }
        songs = list; groups = g
        totalBytes = list.sumOf { it.size }
        phase = "checking"
        push(true)
        worker.execute {
            val same = HashMap<Int, Long>()
            for ((i, song) in list.withIndex()) {
                if (s != session) return@execute
                NearbyFiles.findIdentical(ctx, song)?.let { same[i] = it }
            }
            main.post {
                if (s != session || phase != "checking") return@post
                duplicates.clear(); duplicates.putAll(same)
                phase = "review"
                push(true)
            }
        }
    }

    private fun tempDir() = File(app!!.cacheDir, "nearby")

    /** Starts once both the "file" message and its stream have arrived (they can come in either order). */
    private fun startReading(pid: Long) {
        val payload = waitingStreams[pid] ?: return
        val i = waitingMeta[pid] ?: return
        waitingStreams.remove(pid); waitingMeta.remove(pid)
        val ctx = app ?: return
        val input = payload.asStream()?.asInputStream() ?: run { fail("The file could not be received."); return }
        val song = songs[i]
        val s = session
        reading = true
        activePayload = pid; activeInput = input; index = i; currentBytes = 0
        push(true)
        // Its own thread: the pipe must be drained even while the worker is busy.
        Thread {
            var temp: File? = null
            var problem = ""
            var read = 0L
            var id = -1L
            try {
                val dir = tempDir().apply { mkdirs() }
                val file = File.createTempFile("incoming-", ".part", dir).also { temp = it }
                val md = MessageDigest.getInstance("SHA-256")
                val buf = ByteArray(64 * 1024)
                file.outputStream().use { out ->
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (s != session || aborted) throw IllegalStateException("stopped")
                        read += n
                        if (read > song.size) throw IllegalStateException("larger than announced")
                        md.update(buf, 0, n)
                        out.write(buf, 0, n)
                        val got = read
                        lastProgress = System.currentTimeMillis()
                        main.post { if (s == session && index == i) { currentBytes = got; push(false) } }
                    }
                }
                if (read != song.size) problem = "incomplete ($read of ${song.size} bytes arrived)"
                else if (NearbyFiles.hex(md.digest()) != song.sha) problem = "damaged on the way"
                else if (!NearbyFiles.looksLikeAudio(file)) problem = "Wave did not recognise it as audio"
                else if (s == session && !aborted) {
                    main.post { stillSaving(s, i, 0) }
                    id = NearbyFiles.publish(ctx, file, song.name)
                }
            } catch (e: Exception) {
                problem = if (NearbyFiles.freeBytes() < song.size) "no free storage" else "could not be saved: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                try { input.close() } catch (e: Exception) { }
                temp?.delete()
            }
            main.post {
                if (s != session || phase != "transfer") {
                    // the transfer ended while this file was being saved: it is not part of the result, so take it back
                    if (id >= 0) worker.execute { NearbyFiles.remove(ctx, id) }
                    return@post
                }
                activeInput = null; reading = false
                if (problem.isEmpty()) { okCount++; if (id >= 0) libraryIds[i] = id }
                else failed.add("${song.name}\n${problem.take(200)}")      // name, then why
                doneBytes += song.size; currentBytes = 0
                lastProgress = System.currentTimeMillis()
                push(true)
                send(JSONObject().put("t", "ack").put("i", i).put("ok", problem.isEmpty()).put("why", problem.take(200)))
            }
        }.start()
    }

    /** Saving a large file can take a while: tell both watchdogs that nothing is stuck (for at most 10 minutes). */
    private fun stillSaving(s: Int, i: Int, beats: Int) {
        if (s != session || phase != "transfer" || !reading || index != i || beats > 60) return
        lastProgress = System.currentTimeMillis()
        send(JSONObject().put("t", "saving"))
        main.postDelayed({ stillSaving(s, i, beats + 1) }, 10_000)
    }

    // ---------- endings ----------

    private val watchdog = object : Runnable {
        override fun run() {
            if (phase != "transfer") return
            if (System.currentTimeMillis() - lastProgress > STALL_MS) fail("The transfer stopped responding.")
            else main.postDelayed(this, 5000)
        }
    }

    private fun watch() {
        lastProgress = System.currentTimeMillis()
        main.removeCallbacks(watchdog)
        main.postDelayed(watchdog, 5000)
    }

    private fun fail(message: String) = finish("failed", message, 300)

    /** Records the outcome. The link is closed after [delay] ms so a last message can leave. */
    private fun finish(status: String, message: String, delay: Long) {
        if (phase == "done" || phase == "idle") return
        aborted = true
        val received = JSONArray()
        val made = JSONArray()
        if (role == "receive") {
            libraryIds.values.forEach { received.put(it) }
            // playlists are only rebuilt from songs that are really here
            for (g in 0 until groups.length()) {
                val o = groups.optJSONObject(g) ?: continue
                val items = o.optJSONArray("items") ?: continue
                val ids = JSONArray()
                for (k in 0 until items.length()) libraryIds[items.optInt(k, -1)]?.let { ids.put(it) }
                if (ids.length() > 0) made.put(JSONObject().put("type", o.optString("type")).put("name", o.optString("name").take(120)).put("ids", ids))
            }
        }
        val names = JSONArray()
        songs.take(30).forEach { names.put(it.title.ifBlank { it.name }) }
        result = JSONObject()
            .put("key", "$session-${System.currentTimeMillis()}")
            .put("status", status).put("message", message).put("role", role).put("peer", peerName)
            .put("total", if (songs.isEmpty()) wanted.size else songs.size)
            .put("ok", okCount).put("skipped", skipCount).put("bytes", doneBytes)
            .put("failed", JSONArray(failed.take(20))).put("names", names)
            .put("ids", received).put("groups", made)
        error = message
        phase = "done"
        main.removeCallbacks(watchdog)
        try { client?.stopDiscovery(); client?.stopAdvertising() } catch (e: Exception) { }
        val s = session
        main.postDelayed({
            if (s == session) {
                try { client?.stopAllEndpoints() } catch (e: Exception) { }
                connected = false
                try { activeInput?.close() } catch (e: Exception) { }
                keepAwake(false)
            }
        }, delay)
        push(true)
    }

    // ---------- the screen ----------

    fun refresh() = push(true)

    private fun push(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastEmit < 250) return
        lastEmit = now
        val o = JSONObject().put("phase", phase).put("role", role).put("peer", peerName).put("code", code)
            .put("total", if (songs.isEmpty()) wanted.size else songs.size).put("totalBytes", totalBytes)
        if (error.isNotEmpty()) o.put("error", error)
        app?.let { o.put("me", deviceName(it)) }
        when (phase) {
            "searching" -> o.put("devices", JSONArray(devices.map { JSONObject().put("id", it.key).put("name", it.value) }))
            "preparing" -> o.put("index", index)
            "review" -> {
                o.put("files", JSONArray(songs.mapIndexed { i, f ->
                    JSONObject().put("name", f.name).put("size", f.size).put("title", f.title).put("artist", f.artist).put("have", i in duplicates).put("art", f.art)
                }))
                o.put("groups", JSONArray((0 until groups.length()).mapNotNull { k ->
                    groups.optJSONObject(k)?.let { JSONObject().put("type", it.optString("type")).put("name", it.optString("name").take(120)).put("count", it.optJSONArray("items")?.length() ?: 0) }
                }))
                o.put("need", NearbyFiles.bytesNeeded(songs.filterIndexed { i, _ -> i !in duplicates })).put("free", NearbyFiles.freeBytes())
            }
            "transfer" -> {
                val moved = doneBytes + currentBytes
                val secs = (now - startedAt) / 1000.0
                o.put("done", okCount + failed.size + skipCount).put("moved", moved)
                    .put("current", songs.getOrNull(index)?.name ?: "")
                    .put("speed", if (secs > 0.5) (moved / secs).toLong() else 0L)
            }
            "done" -> o.put("result", result)
        }
        emit(o.toString())
    }
}
