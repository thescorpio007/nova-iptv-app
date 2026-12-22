package com.nova.iptv.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.nova.iptv.NovaApp
import com.nova.iptv.data.DownloadItem
import com.nova.iptv.data.DownloadStatus
import com.nova.iptv.player.PlayItem
import com.nova.iptv.player.TsSplice
import okhttp3.Call
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.FileWriter
import java.io.IOException
import java.util.UUID

/**
 * 📼 Live engine: the channel you watch is saved behind the scenes in 30-minute files and played from there, in the
 * normal live player. A slow or broken line never reaches the picture; you can pause or rewind up to "Keep the
 * last" (30 min – 4 h). Older parts are deleted as it goes; everything is deleted when you change channel or leave
 * the player with Back, and at Nova's start (after a power cut). Never shown as a recording, never listed in
 * Downloads. A plain (MPEG-TS) channel is cut into parts at key pictures ([LiveBufferService.save]); an HLS
 * (.m3u8) channel is saved segment by segment, following its own live playlist ([LiveBufferService.saveHls]) —
 * either way the same indexed part files, so one running buffer per channel is all either the local player or a
 * cast to another TV ever needs: a cast never opens its own separate connection to the provider.
 */
object LiveBuffer {
    data class Buf(val id: String, val url: String, val title: String, val path: String)

    @Volatile var current: Buf? = null
        private set
    /** The buffer Nova's own player is watching now (an external-player feed of the same buffer must not delete it). */
    @Volatile var playerHolds: String? = null
    /** The buffer being cast to another TV right now (set by CastRelay) — closing the player on THIS phone,
     * live or paused, must never delete a buffer still being fed to a TV elsewhere. */
    @Volatile var castHolds: String? = null
    /** Seconds of the oldest parts already deleted (the player's window starts after them). */
    @Volatile var droppedSec = 0.0
    @Volatile var savedSec = 0.0
    /** Download speed now and what the channel needs (bytes per second), for the green line. */
    @Volatile var arrivalBps = 0.0
    @Volatile var mediaBps = 0.0
    /** 🚫 The provider answered HTTP 403 (refused): account, when, and in a row. Cleared when data flows again. */
    @Volatile var refusedAccount: String? = null
    @Volatile var refusedAt = 0L
    @Volatile var refusedInRow = 0
    @Volatile var refusedRetryAt = 0L
    /** This account's server refused us in the last [withinMs] (and has not delivered since). */
    fun refusedNow(accountId: String, withinMs: Long = 3 * 60_000L): Boolean =
        refusedInRow > 0 && refusedAccount == accountId && accountId.isNotBlank() &&
            android.os.SystemClock.elapsedRealtime() - refusedAt < withinMs
    /** Where you were (seconds since the channel's buffer started), kept while Nova is in the background. */
    private var resumeAbs = -1.0
    private var resumeUrl: String? = null

    // ---------------------------------------------------------------- settings
    private fun prefs(c: Context) = c.getSharedPreferences("livebuffer", Context.MODE_PRIVATE)
    fun on(c: Context): Boolean = prefs(c).getBoolean("on", true)
    fun setOn(c: Context, v: Boolean) = prefs(c).edit().putBoolean("on", v).apply()
    fun keepMin(c: Context): Int = prefs(c).getInt("keep_min", 240)
    fun setKeepMin(c: Context, v: Int) = prefs(c).edit().putInt("keep_min", v).apply()
    /** "internal" (default) or "rec" (same place as recordings). */
    fun place(c: Context): String = prefs(c).getString("place", "internal") ?: "internal"
    fun setPlace(c: Context, v: String) = prefs(c).edit().putString("place", v).apply()
    /** "fast" (4 s behind live) or "steady" (15 s). */
    fun startMode(c: Context): String = prefs(c).getString("start", "fast") ?: "fast"
    fun setStartMode(c: Context, v: String) = prefs(c).edit().putString("start", v).apply()
    /**
     * How far behind the newest saved part playback starts. Parts are only listed once complete (about 4 s each), so
     * the player must stay about 3 parts behind, or it reaches the end and waits for every new part (stalls).
     */
    fun startOffsetMs(c: Context): Long = if (startMode(c) == "steady") 15_000L else 4_000L
    /** Seconds per file (30 min; the emulator test uses 1 min to cross many file joins). */
    fun fileSec(c: Context): Int = prefs(c).getInt("file_sec", 1800)
    fun setFileSec(c: Context, v: Int) = prefs(c).edit().putInt("file_sec", v.coerceIn(60, 1800)).apply()

    // 🎬 New engine › films & series save-ahead (section 6).
    /** MB saved ahead while a film plays: 500, 1000, 2000, or -1 = the whole film (default) (as far as free space allows). */
    fun filmMb(c: Context): Int = prefs(c).getInt("film_mb", -1)
    fun setFilmMb(c: Context, v: Int) = prefs(c).edit().putInt("film_mb", v).apply()
    /** When you close the film: "delete" (default) the saved copy, or "keep" it (Nova finishes it in Downloads). */
    fun filmKeep(c: Context): String = prefs(c).getString("film_keep", "delete") ?: "delete"
    fun setFilmKeep(c: Context, v: String) = prefs(c).edit().putString("film_keep", v).apply()
    /** The film save-ahead size in MB for the engine that is ON (New: section 6; Classic: section 10, 0 = off). */
    fun filmAheadMb(c: Context, classicMb: Int): Int =
        if (!on(c)) classicMb else filmMb(c).let { if (it < 0) 50_000 else it }

    private fun dirs(c: Context): List<File> {
        val internal = File(c.getExternalFilesDir(null) ?: c.filesDir, "livebuffer")
        val rec = runCatching { File(com.nova.iptv.data.Locations.dirFor(com.nova.iptv.data.Locations.Kind.RECORDINGS, ""), ".livebuffer") }.getOrNull()
        return listOfNotNull(internal, rec)
    }

    private fun dirFor(c: Context): File {
        val d = dirs(c)
        return (if (place(c) == "rec" && d.size > 1) d[1] else d[0]).apply { mkdirs() }
    }

    // ---------------------------------------------------------------- control

    /** The hidden buffer item for this channel address, when the engine plays it. */
    fun activeFor(url: String?): String? = current?.takeIf { it.url == url }?.id

    fun playUrl(id: String) = "nova-dl://$id/video.m3u8"

    /** Starts saving [item] (or keeps the running buffer of the same channel). Another channel's buffer is deleted. */
    fun start(c: Context, item: PlayItem): String? {
        current?.let { if (it.url == item.url) return it.id }
        stop(c)
        return runCatching {
            val dir = File(dirFor(c), UUID.randomUUID().toString().take(8)).apply { mkdirs() }
            val id = "livebuf-" + UUID.randomUUID().toString()
            val f = File(dir, "live.ts")
            val d = DownloadItem(id = id, title = item.title, kind = "livebuffer", url = item.url, path = f.absolutePath,
                status = DownloadStatus.RECORDING, createdAt = System.currentTimeMillis(), accountId = item.saved.accountId)
            DownloadCenter.add(d)
            current = Buf(id, item.url, item.title, f.absolutePath)
            droppedSec = 0.0; savedSec = 0.0; arrivalBps = 0.0; mediaBps = 0.0
            Log.i("NovaTest", "LIVEBUF start ${item.title}")
            ContextCompat.startForegroundService(c, Intent(c, LiveBufferService::class.java).setAction(LiveBufferService.ACTION_START).putExtra("id", id))
            id
        }.getOrNull()
    }

    /** Stops saving and deletes the channel's hidden files (channel change, Back). */
    fun stop(c: Context) {
        val b = current ?: return
        current = null
        resumeAbs = -1.0; resumeUrl = null
        Log.i("NovaTest", "LIVEBUF stop ${b.title}")
        runCatching { c.startService(Intent(c, LiveBufferService::class.java).setAction(LiveBufferService.ACTION_STOP)) }
        // The service also deletes; this covers a service that already ended.
        Thread {
            Thread.sleep(1500)
            runCatching { File(b.path).parentFile?.deleteRecursively() }
            DownloadCenter.remove(b.id, deleteFile = false)
        }.start()
    }

    /** A buffer whose files are kept a moment longer (● Rec copies from them). */
    @Volatile var keepId: String? = null

    /** Seconds of the oldest saved video left out of the last hand-over (not enough free space for it). */
    @Volatile var seedSkippedSec: Double = 0.0

    /**
     * ● Rec on the Live engine: the saved video from the second on screen ([windowPosMs]) — or from the oldest saved
     * moment — up to the newest is copied into a seed file the recording starts with. The hidden buffer then stops
     * (the recording takes over its connection) and its files are deleted. Blocking (run off the screen's thread).
     */
    fun handOver(c: Context, url: String, windowPosMs: Long, fromOldest: Boolean): File? {
        val b = current ?: return null
        if (b.url != url) return null
        keepId = b.id
        val target = droppedSec + windowPosMs / 1000.0
        current = null
        resumeAbs = -1.0; resumeUrl = null
        runCatching { c.startService(Intent(c, LiveBufferService::class.java).setAction(LiveBufferService.ACTION_STOP)) }
        Thread.sleep(1500) // the saver ends and closes its files
        val dir = File(b.path).parentFile ?: return null
        val seed = File(dir.parentFile, "seed-" + b.id.takeLast(8) + ".ts")
        return try {
            val lines = HlsDownload.indexFile(b.path).let { if (it.exists()) it.readLines() else emptyList() }
            val dropN = lines.lastOrNull { it.startsWith("drop ") }?.substringAfter(' ')?.trim()?.toIntOrNull() ?: 0
            class P(val off: Long, val len: Long, val sec: Double, val file: Int)
            val parts = lines.filterNot { it.startsWith("drop") || it.startsWith("init") }.mapNotNull { l ->
                val f = l.trim().split(' ')
                if (f.size < 3) null else P(f[0].toLongOrNull() ?: return@mapNotNull null, f[1].toLongOrNull() ?: return@mapNotNull null,
                    f[2].toDoubleOrNull() ?: 0.0, f.drop(3).firstOrNull { it.startsWith("p") }?.drop(1)?.toIntOrNull() ?: 1)
            }
            var k = dropN.coerceAtMost(parts.size)
            if (!fromOldest) {
                var cum = parts.take(k).sumOf { it.sec }
                while (k < parts.size && cum + parts[k].sec <= target) { cum += parts[k].sec; k++ }
            }
            // Free space: the copy is written twice for a moment (seed, then recording) — never go below the limit.
            val freeNow = runCatching { android.os.StatFs(dir.absolutePath).availableBytes }.getOrDefault(Long.MAX_VALUE)
            val allowance = (freeNow - LiveRec.minFreeGb(c) * 1073741824L - 1024L * 1024 * 1024) / 2
            var seedBytes = parts.drop(k).sumOf { it.len }
            val k0 = k
            while (k < parts.size && seedBytes > allowance) { seedBytes -= parts[k].len; k++ }
            seedSkippedSec = (k0 until k).sumOf { parts[it].sec }
            val buf = ByteArray(256 * 1024)
            var copied = 0L
            java.io.FileOutputStream(seed).use { o ->
                fun copy(file: Int, from: Long, len: Long) {
                    java.io.RandomAccessFile(File(LiveRec.partPath(b.path, file)), "r").use { r ->
                        r.seek(from)
                        var left = len
                        while (left > 0) {
                            val n = r.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                            if (n <= 0) break
                            o.write(buf, 0, n); left -= n; copied += n
                        }
                    }
                }
                for (i in k until parts.size) parts[i].let { copy(it.file, it.off, it.len) }
                // The newest bit, not yet a whole part.
                val last = parts.lastOrNull()
                val lf = last?.file ?: 1
                val tailFrom = if (last != null) last.off + last.len else 0L
                val lfFile = File(LiveRec.partPath(b.path, lf))
                if (lfFile.length() > tailFrom) copy(lf, tailFrom, lfFile.length() - tailFrom)
            }
            Log.i("NovaTest", "LIVEBUF ${b.title}: handed over to the recording from part $k (${copied / 1024} KB${if (fromOldest) ", from the oldest saved" else ""})")
            seed
        } catch (e: Exception) {
            Log.w("NovaTest", "LIVEBUF hand-over failed: ${e.message}")
            runCatching { seed.delete() }
            null
        } finally {
            keepId = null
            runCatching { dir.deleteRecursively() }
            DownloadCenter.remove(b.id, deleteFile = false)
        }
    }

    /** Nova goes to the background (Home, TV off): remember where you were; saving continues. */
    fun rememberPosition(url: String, windowPosMs: Long) {
        if (current?.url != url) return
        resumeUrl = url
        resumeAbs = droppedSec + windowPosMs / 1000.0
    }

    /** Where to continue on this channel (in the player's window), or -1 for "near live". */
    fun takeResume(url: String): Long {
        if (resumeUrl != url || resumeAbs < 0) return -1L
        val ms = ((resumeAbs - droppedSec) * 1000).toLong()
        resumeAbs = -1.0; resumeUrl = null
        return ms.coerceAtLeast(0L)
    }

    /** At Nova's start: leftover hidden buffers (power cut, restart, crash) are deleted, in the background. */
    fun cleanAtStart(c: Context) {
        val app = c.applicationContext
        DownloadCenter.items.value.filter { it.kind == "livebuffer" }.forEach { DownloadCenter.remove(it.id, deleteFile = false) }
        Thread({
            var bytes = 0L
            dirs(app).forEach { d -> if (d.exists()) { bytes += d.walkTopDown().filter { it.isFile }.sumOf { it.length() }; d.deleteRecursively() } }
            if (bytes > 0) {
                val txt = "🧹 cleared %.1f GB of old live buffer after a restart".format(bytes / 1073741824.0)
                Log.i("NovaTest", "LIVEBUF $txt")
                app.getSharedPreferences("livebuffer", Context.MODE_PRIVATE).edit().putString("cleaned", txt).apply()
            }
        }, "nova-livebuf-clean").apply { isDaemon = true }.start()
    }

    /** For the report: the last start-up cleanup. */
    fun cleanedText(c: Context): String? = prefs(c).getString("cleaned", null)
}

/** Saves the channel in the background (its own connection) so it keeps going during a pause, Home or TV off. */
class LiveBufferService : Service() {
    companion object {
        const val ACTION_START = "com.nova.iptv.LIVEBUF_START"
        const val ACTION_STOP = "com.nova.iptv.LIVEBUF_STOP"
        private const val CHANNEL = "livebuffer"
        private const val NOTIFICATION_ID = 79
    }

    @Volatile private var running = false
    /** The channel being saved now; an older worker still finishing sees it isn't its turn any more. */
    @Volatile private var activeId: String? = null
    @Volatile private var gen = 0
    @Volatile private var call: Call? = null
    private var worker: Thread? = null
    private var wifi: android.net.wifi.WifiManager.WifiLock? = null
    private var title = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(NotificationChannel(CHANNEL, "Live TV", NotificationManager.IMPORTANCE_MIN))
        }
    }

    private fun notification(): Notification = NotificationCompat.Builder(this, CHANNEL)
        .setSmallIcon(android.R.drawable.ic_media_play)
        .setContentTitle("Nova · $title")
        .setContentText("Live TV kept ready (pause / rewind)")
        .setOngoing(true).setOnlyAlertOnce(true).setSilent(true)
        .setPriority(NotificationCompat.PRIORITY_MIN)
        .build()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            LiveBufferService.ACTION_START -> {
                val d = intent.getStringExtra("id")?.let { DownloadCenter.get(it) }
                title = d?.title ?: ""
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(),
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)
                if (d != null) begin(d) else stopSelfResult(startId)
            }
            else -> end(startId)
        }
        return START_NOT_STICKY
    }

    private fun begin(d: DownloadItem) {
        // One channel at a time: a running one ends first (its files are deleted by LiveBuffer.stop).
        if (running) { activeId = null; runCatching { call?.cancel() } }
        gen++
        running = true
        activeId = d.id
        runCatching { wifi?.release() }
        runCatching {
            @Suppress("DEPRECATION")
            wifi = (applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager)
                .createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "Nova:livebuffer").apply { setReferenceCounted(false); acquire() }
        }
        val hls = HlsDownload.isHls(d.url)
        worker = Thread({ if (hls) saveHls(d) else save(d) }, "LiveBuffer").apply { isDaemon = true; start() }
    }

    /**
     * Stops the saver — but never while a new channel's start is already on its way: [stopSelfResult] with this stop's
     * [startId] only stops the service when no newer start was asked for. (A plain stopSelf() in that gap made Android
     * close Nova: "startForegroundService() did not then call startForeground()", seen when zapping quickly / Back + new channel.)
     */
    private fun end(startId: Int) {
        running = false
        activeId = null
        runCatching { call?.cancel() }
        val w = worker
        val g = gen
        Thread {
            runCatching { w?.join(5000) }
            // A new channel started meanwhile: keep the service.
            if (gen != g || running) return@Thread
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (gen != g || running) return@post
                if (stopSelfResult(startId)) {
                    runCatching { wifi?.release() }
                    Log.i("NovaTest", "LIVEBUF service stopped")
                } else Log.i("NovaTest", "LIVEBUF service kept: a new channel is starting")
            }
        }.start()
    }

    override fun onDestroy() {
        running = false
        runCatching { call?.cancel() }
        runCatching { wifi?.release() }
        super.onDestroy()
    }

    private class DiskError(msg: String) : Exception(msg)

    private fun save(d: DownloadItem) {
        fun alive() = running && activeId == d.id
        val app = applicationContext as NovaApp
        val file = File(d.path)
        file.parentFile?.mkdirs()
        val index = HlsDownload.indexFile(d.path)
        runCatching { index.delete() }
        val seg = Segmenter(index)
        seg.onOverlap = { keys, sec ->
            val txt = "picture times: $keys repeated key picture(s) (up to %.1f s back) left out".format(sec)
            Log.i("NovaTest", "LIVEBUF ${d.title}: $txt")
            runCatching { app.storage.addReconnect(d.title, "live engine · $txt") }
        }
        seg.splitSec = LiveBuffer.fileSec(this).toDouble()
        // Every part written: kept in order (file, seconds, new timeline) for deleting the oldest.
        class Part(val file: Int, val sec: Double, val disc: Boolean)
        val parts = ArrayDeque<Part>()
        var dropped = 0
        var droppedDisc = 0
        var deletedFiles = 0 // files 1..deletedFiles are deleted
        val keepSec = LiveBuffer.keepMin(this) * 60.0
        val minFree = LiveRec.minFreeGb(this) * 1073741824L
        var lastSpace = 0L
        seg.onPart = { n, sec, disc -> parts.addLast(Part(n, sec, disc)) }

        fun trim() {
            var kept = parts.sumOf { it.sec }
            var drop = 0
            var lowSpace = false
            val now = SystemClock.elapsedRealtime()
            if (now - lastSpace > 30_000) {
                lastSpace = now
                val free = runCatching { android.os.StatFs(file.parentFile!!.absolutePath).availableBytes }.getOrDefault(-1L)
                lowSpace = free in 0 until minFree
            }
            // Older than "Keep the last" (never the newest file being written).
            while (parts.size > 1 && kept - parts.first().sec >= keepSec && parts.first().file < seg.fileNo) {
                val p = parts.removeFirst(); kept -= p.sec; drop++
                dropped++; if (p.disc) droppedDisc++
                LiveBuffer.droppedSec += p.sec
            }
            // Low free space: the oldest whole file goes early.
            if (lowSpace && parts.isNotEmpty() && parts.first().file < seg.fileNo) {
                val f0 = parts.first().file
                while (parts.isNotEmpty() && parts.first().file == f0) {
                    val p = parts.removeFirst(); drop++; dropped++; if (p.disc) droppedDisc++; LiveBuffer.droppedSec += p.sec
                }
                Log.i("NovaTest", "LIVEBUF ${d.title}: low free space → oldest file deleted early")
            }
            if (drop > 0) {
                FileWriter(index, true).use { it.write("drop $dropped\n") }
                // Files whose parts are all gone are deleted (the player no longer lists them).
                val firstFile = parts.firstOrNull()?.file ?: seg.fileNo
                while (deletedFiles + 1 < firstFile) {
                    deletedFiles++
                    runCatching { File(LiveRec.partPath(d.path, deletedFiles)).delete() }
                    Log.i("NovaTest", "LIVEBUF ${d.title}: file $deletedFiles deleted (older than ${LiveBuffer.keepMin(this)} min)")
                }
            }
        }

        var written = 0L
        var failures = 0
        var lastDataAt = 0L
        var connections = 0
        val buf = ByteArray(64 * 1024)
        var out = FileOutputStream(file, true)
        var loggedParts = 0
        var speedAt = SystemClock.elapsedRealtime()
        var speedBytes = 0L
        fun nextFile(at: Long) {
            val n = seg.fileNo + 1
            out.close()
            out = FileOutputStream(File(LiveRec.partPath(d.path, n)), true)
            seg.startFile(at, n)
            Log.i("NovaTest", "LIVEBUF ${d.title}: file $n")
        }
        fun store(b: ByteArray, from: Int, n: Int) {
            seg.scan(b, from, n, written)
            try {
                val sw = seg.switchCandidate()
                if (sw in written..(written + n)) {
                    val k = (sw - written).toInt()
                    if (k > 0) out.write(b, from, k)
                    seg.flush()
                    nextFile(sw)
                    if (n - k > 0) out.write(b, from + k, n - k)
                } else out.write(b, from, n)
                seg.flush()
            } catch (e: IOException) {
                throw DiskError(e.message ?: "can't write")
            }
            written += n
            lastDataAt = SystemClock.elapsedRealtime()
            LiveBuffer.savedSec = seg.totalSec
            val tNow = SystemClock.elapsedRealtime()
            if (tNow - speedAt >= 2000) {
                val bps = (written - speedBytes) * 1000.0 / (tNow - speedAt)
                LiveBuffer.arrivalBps = if (LiveBuffer.arrivalBps == 0.0) bps else LiveBuffer.arrivalBps * 0.6 + bps * 0.4
                if (seg.totalSec > 5) LiveBuffer.mediaBps = written / seg.totalSec
                speedAt = tNow; speedBytes = written
            }
            trim()
            if (seg.count != loggedParts && (seg.count == 1 || seg.count % 10 == 0)) {
                loggedParts = seg.count
                Log.i("NovaTest", "LIVEBUF parts ${d.title}: ${seg.count} (${seg.totalSec.toLong()} s, file ${seg.fileNo}, ${seg.skips} damaged left out)")
            }
        }
        // 🔗 Reconnect (the provider cut the line): the repeated part of the new connection is left out.
        var lastConnSec = 0L
        val splice = TsSplice(object : TsSplice.Out {
            override fun packets(b: ByteArray, from: Int, len: Int) = store(b, from, len)

            override fun joined(seamless: Boolean, droppedBytes: Long, note: String) {
                if (!seamless) seg.newConnection()
                if (note == "first connection") return
                val gap = if (lastDataAt > 0) (SystemClock.elapsedRealtime() - lastDataAt) / 1000 else 0L
                val bps = LiveBuffer.mediaBps
                val rep = if (droppedBytes > 0) "%d KB%s repeated video left out".format(droppedBytes / 1024, if (bps > 0) " (≈ %.1f s)".format(droppedBytes / bps) else "") else "nothing repeated"
                val txt = "previous connection lasted $lastConnSec s · gap $gap s · " + (if (seamless) "✔ joined exactly: $rep" else "joined as it came: $note")
                Log.i("NovaTest", "LIVEBUF reconnect ${d.title}: $txt")
                runCatching { app.storage.addReconnect(d.title, "live engine · $txt") }
            }

            override fun aligned(droppedBytes: Long, found: Boolean) {
                val bps = LiveBuffer.mediaBps
                val sec = if (bps > 0) " (≈ %.1f s)".format(droppedBytes / bps) else ""
                val txt = if (found) "🎯 picture and sound restarted together at the next key picture: ${droppedBytes / 1024} KB$sec left out"
                          else "no key picture found within ${droppedBytes / 1024} KB — carried on as it came"
                Log.i("NovaTest", "LIVEBUF align ${d.title}: $txt")
                runCatching { app.storage.addReconnect(d.title, "live engine · $txt") }
            }
        })
        try {
            while (alive()) {
                try {
                    splice.end()
                    val c = app.http.newCall(Request.Builder().url(d.url).header("User-Agent", app.storage.userAgent).build())
                    call = c
                    c.execute().use { resp ->
                        if (resp.code == 403) {
                            LiveBuffer.refusedAccount = d.accountId
                            LiveBuffer.refusedAt = SystemClock.elapsedRealtime()
                            if (++LiveBuffer.refusedInRow == 1) runCatching {
                                app.storage.addHealthEvent("${java.text.SimpleDateFormat("dd/MM HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())}|${d.title}|provider refused the connection (HTTP 403)")
                            }
                        }
                        if (!resp.isSuccessful) throw IOException("Server returned HTTP ${resp.code}")
                        val input = (resp.body ?: throw IOException("Empty response")).byteStream()
                        val connAt = SystemClock.elapsedRealtime()
                        val start = java.io.ByteArrayOutputStream()
                        var aligned = false
                        var passThrough = false
                        var first = true
                        try {
                            while (alive()) {
                                val n = input.read(buf)
                                if (n < 0) break
                                if (n == 0) continue
                                if (first) {
                                    first = false
                                    connections++
                                    if (connections > 1 && lastDataAt > 0) Log.i("NovaTest", "LIVEBUF reconnected ${d.title}: gap ${(SystemClock.elapsedRealtime() - lastDataAt) / 1000} s")
                                    failures = 0
                                    if (LiveBuffer.refusedInRow > 0) {
                                        LiveBuffer.refusedInRow = 0
                                        runCatching { app.storage.addHealthEvent("${java.text.SimpleDateFormat("dd/MM HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())}|${d.title}|provider accepted the connection again") }
                                    }
                                }
                                if (!aligned) {
                                    start.write(buf, 0, n)
                                    val bytes = start.toByteArray()
                                    val at = tsSync(bytes)
                                    if (at < 0 && bytes.size < 1024 * 1024) continue
                                    aligned = true
                                    val from = if (at < 0) 0 else at
                                    if (at < 0) {
                                        // not MPEG-TS at all: stored as it comes
                                        passThrough = true
                                        seg.newConnection()
                                        if (bytes.size - from > 0) store(bytes, from, bytes.size - from)
                                    } else {
                                        splice.begin()
                                        if (bytes.size - from > 0) splice.feed(bytes, from, bytes.size - from)
                                    }
                                    continue
                                }
                                if (passThrough) store(buf, 0, n) else splice.feed(buf, 0, n)
                            }
                        } finally {
                            lastConnSec = (SystemClock.elapsedRealtime() - connAt) / 1000
                        }
                    }
                } catch (e: Exception) {
                    if (e is DiskError) throw e
                    if (!alive()) break
                    Log.i("NovaTest", "LIVEBUF connection ${d.title}: ${e.message}")
                }
                if (!alive()) break
                failures++
                val waitMs = minOf(500L * failures, 4000L) // unchanged: the same quick retry as before
                try { Thread.sleep(waitMs) } catch (e: InterruptedException) { break }
            }
        } catch (e: Exception) {
            Log.w("NovaTest", "LIVEBUF failed ${d.title}: ${e.message}")
        } finally {
            runCatching { seg.finish(written) }
            runCatching { out.close() }
            Log.i("NovaTest", "LIVEBUF ended ${d.title}: ${seg.count} parts, ${seg.totalSec.toLong()} s, $dropped deleted, ${seg.fileNo} files, ${seg.skips} damaged left out")
            // Ended by a channel change or Back (not by a pause): the hidden files go.
            if (LiveBuffer.current?.id != d.id && LiveBuffer.keepId != d.id) {
                runCatching { file.parentFile?.deleteRecursively() }
                DownloadCenter.remove(d.id, deleteFile = false)
            }
        }
    }

    private fun tsSync(b: ByteArray): Int {
        val last = b.size - 2 * 188 - 1
        for (i in 0..last) if (b[i] == 0x47.toByte() && b[i + 188] == 0x47.toByte() && b[i + 376] == 0x47.toByte()) return i
        return -1
    }

    /**
     * 📼 Live engine for an HLS (.m3u8) channel: instead of saving a raw continuous MPEG-TS line (which [save]
     * needs), this follows the live playlist itself — fetching only the segments not already saved, in order,
     * one at a time (one connection to the provider, same as any single HLS player would use) — and writes them
     * to the same indexed part files [save] writes, in the exact same format ("<offset> <len> <seconds>", plus
     * " d" at a playlist discontinuity and " pN" once past file 1), so everything downstream — the player's own
     * growing playlist ([com.nova.iptv.player.GrowingHlsList]), [com.nova.iptv.data.CastRelay]'s cast feed, file
     * rotation / trimming to "Keep the last", and the pause/rewind window — treats this exactly like the
     * MPEG-TS engine's buffer, with no changes needed on either side.
     *
     * This is what makes a single HLS channel shareable: before this, watching it locally (ExoPlayer's own HLS
     * client, reading the raw provider playlist directly) and casting it to another TV ([CastRelay]'s own,
     * separate HLS fetch) were two unrelated connections to the same provider at once — which a single-connection
     * account refuses or throttles. Now there is exactly one HLS client per channel, this one, and both the local
     * player and a TV cast read from what it saved.
     */
    private fun saveHls(d: DownloadItem) {
        fun alive() = running && activeId == d.id
        val app = applicationContext as NovaApp
        val file = File(d.path)
        file.parentFile?.mkdirs()
        val index = HlsDownload.indexFile(d.path)
        runCatching { index.delete() }
        val keepSec = LiveBuffer.keepMin(this) * 60.0
        val minFree = LiveRec.minFreeGb(this) * 1073741824L
        val fileSec = LiveBuffer.fileSec(this).toDouble()
        var lastSpace = 0L

        class Part(val file: Int, val sec: Double)
        val parts = ArrayDeque<Part>()
        var dropped = 0
        var deletedFiles = 0
        var fileNo = 1
        var written = 0L
        var fileSecSoFar = 0.0
        var out = FileOutputStream(file, true)

        fun nextFile() {
            fileNo++
            out.close()
            out = FileOutputStream(File(LiveRec.partPath(d.path, fileNo)), true)
            written = 0L
            fileSecSoFar = 0.0
            Log.i("NovaTest", "LIVEBUF-HLS ${d.title}: file $fileNo")
        }

        fun trim() {
            var kept = parts.sumOf { it.sec }
            var drop = 0
            var lowSpace = false
            val now = SystemClock.elapsedRealtime()
            if (now - lastSpace > 30_000) {
                lastSpace = now
                val free = runCatching { android.os.StatFs(file.parentFile!!.absolutePath).availableBytes }.getOrDefault(-1L)
                lowSpace = free in 0 until minFree
            }
            while (parts.size > 1 && kept - parts.first().sec >= keepSec && parts.first().file < fileNo) {
                val p = parts.removeFirst(); kept -= p.sec; drop++
                dropped++; LiveBuffer.droppedSec += p.sec
            }
            if (lowSpace && parts.isNotEmpty() && parts.first().file < fileNo) {
                val f0 = parts.first().file
                while (parts.isNotEmpty() && parts.first().file == f0) { val p = parts.removeFirst(); drop++; dropped++; LiveBuffer.droppedSec += p.sec }
                Log.i("NovaTest", "LIVEBUF-HLS ${d.title}: low free space → oldest file deleted early")
            }
            if (drop > 0) {
                FileWriter(index, true).use { it.write("drop $dropped\n") }
                val firstFile = parts.firstOrNull()?.file ?: fileNo
                while (deletedFiles + 1 < firstFile) {
                    deletedFiles++
                    runCatching { File(LiveRec.partPath(d.path, deletedFiles)).delete() }
                    Log.i("NovaTest", "LIVEBUF-HLS ${d.title}: file $deletedFiles deleted (older than ${LiveBuffer.keepMin(this)} min)")
                }
            }
        }

        // ---------------------------------------------------------------- the playlist itself
        class Key(val uri: String?, val iv: ByteArray?)
        class SegRef(val url: String, val key: Key?, val sequence: Long, val seconds: Double, val disc: Boolean)
        val keyBytes = HashMap<String, ByteArray>()
        val attrRe = Regex("""([A-Z0-9-]+)=("[^"]*"|[^,]*)""")
        fun attrs(line: String) = attrRe.findAll(line.substringAfter(':')).associate { it.groupValues[1] to it.groupValues[2].trim('"') }
        fun resolve(base: String, ref: String) = if (ref.contains("://")) ref else runCatching { java.net.URI(base).resolve(ref).toString() }.getOrDefault(ref)
        fun fetch(url: String): ByteArray {
            val req = Request.Builder().url(url).header("User-Agent", app.storage.userAgent).build()
            app.http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) throw IOException("Server returned HTTP ${r.code}")
                return r.body?.bytes() ?: throw IOException("Empty response")
            }
        }
        fun decrypt(bytes: ByteArray, seg: SegRef): ByteArray {
            val k = seg.key ?: return bytes
            val kb = keyBytes.getOrPut(k.uri ?: "") { fetch(k.uri ?: throw IOException("Missing key")) }
            val iv = k.iv ?: ByteArray(16).also { b -> var s = seg.sequence; for (i in 15 downTo 8) { b[i] = (s and 0xff).toByte(); s = s shr 8 } }
            val c = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
            c.init(javax.crypto.Cipher.DECRYPT_MODE, javax.crypto.spec.SecretKeySpec(kb, "AES"), javax.crypto.spec.IvParameterSpec(iv))
            return c.doFinal(bytes)
        }

        // A master list (several qualities) resolves once, to the best one — same choice HlsDownload makes.
        var mediaUrl = d.url
        try {
            val text = String(fetch(mediaUrl))
            if (text.contains("#EXT-X-STREAM-INF")) {
                val lines = text.lines().map { it.trim() }
                var best: String? = null
                var bestBw = -1L
                lines.forEachIndexed { i, l ->
                    if (l.startsWith("#EXT-X-STREAM-INF")) {
                        val bw = attrs(l)["BANDWIDTH"]?.toLongOrNull() ?: 0
                        val next = lines.drop(i + 1).firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                        if (next != null && bw > bestBw) { bestBw = bw; best = next }
                    }
                }
                best?.let { mediaUrl = resolve(mediaUrl, it) }
            }
        } catch (e: Exception) {
            Log.w("NovaTest", "LIVEBUF-HLS ${d.title}: couldn't read the list yet (${e.message}), trying as the media list")
        }

        var lastSeq = -1L
        var initWritten = false
        var failures = 0
        var speedAt = SystemClock.elapsedRealtime()
        var speedBytes = 0L
        var totalBytes = 0L
        try {
            while (alive()) {
                try {
                    val text = String(fetch(mediaUrl))
                    var seq = 0L
                    var key: Key? = null
                    var initUrl: String? = null
                    var discPending = false
                    var secs = 0.0
                    val found = ArrayList<SegRef>()
                    text.lines().map { it.trim() }.forEach { l ->
                        when {
                            l.startsWith("#EXT-X-MEDIA-SEQUENCE") -> seq = l.substringAfter(':').trim().toLongOrNull() ?: 0
                            l.startsWith("#EXT-X-KEY") -> {
                                val a = attrs(l)
                                val method = a["METHOD"] ?: "NONE"
                                key = if (method == "NONE" || method.isEmpty()) null else Key(
                                    a["URI"]?.let { resolve(mediaUrl, it) },
                                    a["IV"]?.removePrefix("0x")?.removePrefix("0X")
                                        ?.let { hex -> hex.padStart(32, '0').chunked(2).map { h -> h.toInt(16).toByte() }.toByteArray() })
                            }
                            l.startsWith("#EXT-X-MAP") -> if (!initWritten) initUrl = attrs(l)["URI"]?.let { resolve(mediaUrl, it) }
                            l.startsWith("#EXT-X-DISCONTINUITY") -> discPending = true
                            l.startsWith("#EXTINF") -> secs = l.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                            l.isNotEmpty() && !l.startsWith("#") -> {
                                found += SegRef(resolve(mediaUrl, l), key, seq, secs, discPending)
                                seq++; secs = 0.0; discPending = false
                            }
                        }
                    }
                    val newOnes = found.filter { it.sequence > lastSeq }.sortedBy { it.sequence }
                    if (initUrl != null && !initWritten && alive()) {
                        val bytes = fetch(initUrl)
                        out.write(bytes); out.flush()
                        FileWriter(index, true).use { it.write("init ${bytes.size}\n") }
                        written += bytes.size
                    }
                    initWritten = true
                    for (s in newOnes) {
                        if (!alive()) break
                        val bytes = decrypt(fetch(s.url), s)
                        if (fileSecSoFar >= fileSec) nextFile()
                        out.write(bytes); out.flush()
                        val tag = (if (s.disc && parts.isNotEmpty()) " d" else "") + (if (fileNo > 1) " p$fileNo" else "")
                        FileWriter(index, true).use { it.write("$written ${bytes.size} ${"%.3f".format(s.seconds.coerceAtLeast(0.1))}$tag\n") }
                        written += bytes.size
                        totalBytes += bytes.size
                        fileSecSoFar += s.seconds
                        parts.addLast(Part(fileNo, s.seconds))
                        lastSeq = s.sequence
                        failures = 0
                        LiveBuffer.savedSec = parts.sumOf { it.sec } + LiveBuffer.droppedSec
                        val tNow = SystemClock.elapsedRealtime()
                        speedBytes += bytes.size
                        if (tNow - speedAt >= 2000) {
                            val bps = speedBytes * 1000.0 / (tNow - speedAt)
                            LiveBuffer.arrivalBps = if (LiveBuffer.arrivalBps == 0.0) bps else LiveBuffer.arrivalBps * 0.6 + bps * 0.4
                            if (LiveBuffer.savedSec > 5) LiveBuffer.mediaBps = totalBytes / LiveBuffer.savedSec
                            speedAt = tNow; speedBytes = 0
                        }
                        trim()
                    }
                    // Poll again roughly a segment's length from now (so this isn't hammering the provider).
                    val wait = (newOnes.lastOrNull()?.seconds?.takeIf { it > 0 } ?: 4.0)
                    Thread.sleep((wait * 1000).toLong().coerceIn(1000L, 8000L))
                } catch (e: Exception) {
                    if (!alive()) break
                    failures++
                    Log.i("NovaTest", "LIVEBUF-HLS ${d.title}: ${e.message}")
                    Thread.sleep(minOf(1000L * failures, 8000L))
                }
            }
        } catch (e: Exception) {
            Log.w("NovaTest", "LIVEBUF-HLS failed ${d.title}: ${e.message}")
        } finally {
            runCatching { out.close() }
            Log.i("NovaTest", "LIVEBUF-HLS ended ${d.title}: ${parts.size} parts kept, $dropped dropped, $fileNo files")
            if (LiveBuffer.current?.id != d.id && LiveBuffer.keepId != d.id) {
                runCatching { file.parentFile?.deleteRecursively() }
                DownloadCenter.remove(d.id, deleteFile = false)
            }
        }
    }
}
