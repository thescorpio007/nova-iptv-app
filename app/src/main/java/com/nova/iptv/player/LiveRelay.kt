package com.nova.iptv.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Live TV disk buffer ("timeshift").
 *
 *   IPTV server ──► download thread ──► rolling files on disk ──► player
 *
 * A background thread keeps downloading the live MPEG-TS stream into numbered files
 * (seg_0.ts, seg_1.ts, …). The player reads from those files, so:
 *  - a short internet drop doesn't stop the picture: the player keeps reading what is on disk
 *    while the thread reconnects in the background;
 *  - pausing live TV works: the download continues while you are paused;
 *  - you can rewind within what is stored, and jump back to live.
 * Old files are deleted automatically once the buffer reaches its size limit.
 */
class LiveRelay(
    private val url: String,
    private val client: OkHttpClient,
    private val userAgent: String,
    private val dir: File,
    private val maxBytes: Long,
    private val tap: ((ByteArray, Int, Int) -> Unit)? = null,
) {
    private class Segment(val file: File, val start: Long) {
        @Volatile var length = 0L
        val end: Long get() = start + length
    }

    private val lock = Object()
    private val segments = ArrayDeque<Segment>()
    private var nextIndex = 0
    private var written = 0L
    private var readPos = 0L
    private var writer: FileOutputStream? = null
    private var reader: RandomAccessFile? = null
    private var readerSegment: Segment? = null

    @Volatile private var running = true
    @Volatile private var call: Call? = null
    @Volatile private var bytesPerSec = 0.0

    /** When the last bytes arrived from the provider (elapsedRealtime), 0 = never. */
    @Volatile var lastDataAt = 0L
        private set

    /** Bytes the player has read so far (to measure the channel's real bitrate). */
    @Volatile var bytesRead = 0L
        private set

    /** Download speed from the provider, bytes per second (0 = not known yet). */
    val downloadBytesPerSec: Double get() = bytesPerSec

    /** The channel's real bitrate (bytes per second), set by the player once known: for the time limits below. */
    @Volatile var mediaBytesPerSec = 0.0

    /** Keep at most this many seconds on disk (0 = only the size limit). */
    @Volatile var maxSeconds = 0

    /** Keep the play point in the middle: no more already-watched video than the cushion ahead. */
    @Volatile var balanced = false

    @Volatile var lastError: String? = null
        private set

    @Volatile var lastHttpCode: Int = 0
        private set

    /** Seconds the server failed in a row without sending anything (for "dead channel" detection). */
    @Volatile var consecutiveFailures = 0
        private set

    private val thread = Thread({ downloadLoop() }, "LiveRelay")

    /** 🐈 CATWATCH: finds damaged parts as video is stored; the player is handed the next good key picture instead. */
    val catWatch = CatWatch()
    @Volatile var catOn = true
    /** A damaged part was skipped while reading: (seconds of stream skipped). Called on the player's loading thread. */
    @Volatile var onCatSkip: ((Double) -> Unit)? = null

    /** 🔗 Told (once per reconnect) how the new connection was joined to what is stored: for the report. */
    @Volatile var onJoin: ((String) -> Unit)? = null
    @Volatile private var connStartedAt = 0L
    @Volatile private var lastConnSec = 0L

    /** 🔗 Reconnect: the repeated part of the new connection is left out, so nothing is played twice. */
    private val splice = TsSplice(object : TsSplice.Out {
        override fun packets(b: ByteArray, from: Int, len: Int) {
            append(b, len, from)
            tap?.invoke(b, from, len)
        }

        override fun joined(seamless: Boolean, droppedBytes: Long, note: String) {
            if (!seamless) catWatch.newConnection()
            if (note == "first connection") return
            val gap = if (lastDataAt > 0) (android.os.SystemClock.elapsedRealtime() - lastDataAt) / 1000 else 0L
            val bps = mediaBytesPerSec
            val rep = if (droppedBytes > 0) "%d KB%s repeated video left out".format(droppedBytes / 1024, if (bps > 0) " (≈ %.1f s)".format(droppedBytes / bps) else "") else "nothing repeated"
            onJoin?.invoke("previous connection lasted $lastConnSec s · gap $gap s · " + (if (seamless) "✔ joined exactly: $rep" else "joined as it came: $note"))
        }
    })

    init {
        dir.mkdirs()
        dir.listFiles()?.forEach { if (it.name.startsWith("seg_")) it.delete() }
        thread.isDaemon = true
        thread.start()
    }

    // ------------------------------------------------------------ download side

    private fun downloadLoop() {
        val buf = ByteArray(64 * 1024)
        while (running) {
            try {
                splice.end()
                val request = Request.Builder().url(url).header("User-Agent", userAgent).build()
                val c = client.newCall(request)
                call = c
                c.execute().use { resp ->
                    lastHttpCode = resp.code
                    if (!resp.isSuccessful) throw IOException("Server returned HTTP ${resp.code}")
                    val input = (resp.body ?: throw IOException("Empty response")).byteStream()
                    connStartedAt = android.os.SystemClock.elapsedRealtime()
                    var windowStart = System.nanoTime()
                    var windowBytes = 0L
                    // Some channels (M6, CANAL+…) start with bytes that aren't video (cut packet, a few junk bytes):
                    // the player then says "stream not recognised" and the connection was restarted again and again.
                    // Instead, keep only what starts at the first real MPEG-TS packet of each connection.
                    val start = java.io.ByteArrayOutputStream()
                    var aligned = false
                    var passThrough = false
                    try {
                        while (running) {
                            val n = input.read(buf)
                            if (n < 0) break
                            if (n == 0) continue
                            if (!aligned) {
                                start.write(buf, 0, n)
                                val bytes = start.toByteArray()
                                val at = tsSync(bytes)
                                if (at < 0 && bytes.size < START_SCAN_BYTES) continue
                                aligned = true
                                val from = if (at < 0) 0 else at // not MPEG-TS at all: pass everything on as it is
                                if (from > 0) {
                                    skippedStartBytes += from
                                    android.util.Log.i("NovaTest", "RELAY skipped $from bytes before the first video packet")
                                }
                                val len = bytes.size - from
                                if (at < 0) {
                                    passThrough = true
                                    catWatch.newConnection()
                                    if (len > 0) { append(bytes, len, from); tap?.invoke(bytes, from, len) }
                                } else {
                                    splice.begin()
                                    if (len > 0) splice.feed(bytes, from, len)
                                }
                                consecutiveFailures = 0
                                lastError = null
                                windowBytes += len
                                continue
                            }
                            if (passThrough) { append(buf, n); tap?.invoke(buf, 0, n) } else splice.feed(buf, 0, n)
                            consecutiveFailures = 0
                            lastError = null
                            windowBytes += n
                            val elapsed = System.nanoTime() - windowStart
                            if (elapsed > 3_000_000_000L) {
                                val rate = windowBytes * 1e9 / elapsed
                                bytesPerSec = if (bytesPerSec == 0.0) rate else bytesPerSec * 0.7 + rate * 0.3
                                windowStart = System.nanoTime()
                                windowBytes = 0
                            }
                        }
                    } finally {
                        if (connStartedAt > 0) lastConnSec = (android.os.SystemClock.elapsedRealtime() - connStartedAt) / 1000
                    }
                }
            } catch (e: Exception) {
                if (!running) break
                lastError = e.message ?: "Connection error"
            }
            if (!running) break
            consecutiveFailures++
            synchronized(lock) { lock.notifyAll() }
            try {
                Thread.sleep(minOf(500L * consecutiveFailures, 4000L))
            } catch (e: InterruptedException) {
                break
            }
        }
        synchronized(lock) {
            runCatching { writer?.close() }
            writer = null
            lock.notifyAll()
        }
    }

    /** First offset where 3 MPEG-TS packets (sync byte 0x47 every 188 bytes) follow each other; -1 if none yet. */
    private fun tsSync(b: ByteArray): Int {
        val last = b.size - 2 * 188 - 1
        for (i in 0..last) {
            if (b[i] == TS_SYNC && b[i + 188] == TS_SYNC && b[i + 376] == TS_SYNC) return i
        }
        return -1
    }

    /** Bytes thrown away at connection starts because they weren't video. */
    @Volatile var skippedStartBytes = 0L
        private set

    private fun append(b: ByteArray, n: Int, from: Int = 0) {
        synchronized(lock) {
            var seg = segments.lastOrNull()
            if (seg == null || seg.length >= SEGMENT_BYTES || writer == null) {
                runCatching { writer?.close() }
                seg = Segment(File(dir, "seg_${nextIndex++}.ts"), written)
                segments.addLast(seg)
                writer = FileOutputStream(seg.file)
            }
            if (catOn) runCatching { catWatch.scan(b, from, n, written) }
            writer?.write(b, from, n)
            seg.length += n
            written += n
            lastDataAt = android.os.SystemClock.elapsedRealtime()
            trimLocked()
            lock.notifyAll()
        }
    }

    /** Deletes the oldest files: over the size / time limit, or more already watched than the cushion ahead. */
    private fun trimLocked() {
        while (segments.size > 2) {
            val first = segments.first()
            val bps = mediaBytesPerSec
            val overSize = written - first.start > maxBytes
            val overTime = maxSeconds > 0 && bps > 0 && written - first.start > maxSeconds * bps
            // Without the oldest file, what you watched would still be at least as long as what is ahead of you.
            val overBalance = balanced && readPos - segments.elementAt(1).start >= written - readPos
            if (!overSize && !overTime && !overBalance) break
            segments.removeFirst()
            if (readerSegment === first) {
                runCatching { reader?.close() }
                reader = null
                readerSegment = null
            }
            first.file.delete()
            // If you were paused so long that this part is gone, continue from the oldest part kept.
            if (readPos < segments.first().start) readPos = segments.first().start
        }
    }

    // ------------------------------------------------------------ player side

    /** Blocks until data is available; throws if the server sent nothing for [STALL_TIMEOUT_MS]. */
    fun read(dst: ByteArray, off: Int, len: Int): Int {
        val deadline = System.currentTimeMillis() + STALL_TIMEOUT_MS
        while (true) {
            synchronized(lock) {
                if (!running) return C.RESULT_END_OF_INPUT
                val first = segments.firstOrNull()
                if (first != null && readPos < first.start) readPos = first.start
                var n = 0
                // 🐈 Inside a damaged part: continue at the next good key picture (only once it is stored).
                if (catOn) {
                    val to = catWatch.skipTarget(readPos)
                    if (to > readPos && to <= written) {
                        val skipped = to - readPos
                        readPos = to
                        val bps = mediaBytesPerSec
                        onCatSkip?.invoke(if (bps > 0) skipped / bps else 0.0)
                    }
                }
                // 🐈 The newest ~2.5 s (one picture group) is held back while CATWATCH can still find damage in it,
                // unless the provider has paused (then everything stored is handed over, no waiting).
                val hold = if (catOn && mediaBytesPerSec > 0 && android.os.SystemClock.elapsedRealtime() - lastDataAt < 3000)
                    (2.5 * mediaBytesPerSec).toLong() else 0L
                var readable = written - hold
                // 🐈 Reading has reached a damaged part that isn't closed yet: wait for its next good key picture.
                if (catOn) {
                    val pd = catWatch.pendingDamage()
                    if (pd in 0..readPos) readable = readPos
                }
                if (readPos < readable) {
                    val seg = segments.lastOrNull { it.start <= readPos }
                    val raf = if (seg != null) openReader(seg) else null
                    if (seg != null && raf != null) {
                        val inSeg = readPos - seg.start
                        var count = minOf(seg.length - inSeg, len.toLong(), readable - readPos).toInt()
                        // Stop just before a damaged part, so the next read can step over it.
                        if (catOn) {
                            val d = catWatch.nextDamageAfter(readPos)
                            if (d > readPos && d - readPos < count) count = (d - readPos).toInt()
                        }
                        if (count > 0) {
                            raf.seek(inSeg)
                            n = raf.read(dst, off, count)
                        }
                    }
                    if (n > 0) {
                        readPos += n
                        bytesRead += n
                        return n
                    }
                    lock.wait(50L) // file briefly unavailable; try again
                } else {
                    val wait = deadline - System.currentTimeMillis()
                    if (wait <= 0) {
                        throw IOException("No video from the server" + (lastError?.let { ": $it" } ?: ""))
                    }
                    lock.wait(minOf(wait, 500L))
                }
            }
        }
    }

    private fun openReader(seg: Segment): RandomAccessFile? {
        if (readerSegment === seg && reader != null) return reader
        runCatching { reader?.close() }
        reader = null
        readerSegment = null
        return try {
            RandomAccessFile(seg.file, "r").also {
                reader = it
                readerSegment = seg
            }
        } catch (e: IOException) {
            null
        }
    }

    /** Seconds of video stored ahead of what the player has read (approximate). */
    fun secondsAhead(): Int {
        val rate = bytesPerSec
        if (rate <= 0) return 0
        synchronized(lock) { return ((written - readPos) / rate).toInt() }
    }

    /** Seconds of video stored in total (how far back you can rewind). */
    fun secondsStored(): Int {
        val rate = bytesPerSec
        if (rate <= 0) return 0
        synchronized(lock) {
            val first = segments.firstOrNull()?.start ?: written
            return ((written - first) / rate).toInt()
        }
    }

    /** Bytes stored ahead of the player's read position / in total. */
    fun bytesAhead(): Long = synchronized(lock) { written - readPos }
    /** Everything received since the channel started (only grows). */
    fun bytesStoredTotal(): Long = synchronized(lock) { written }
    fun bytesStored(): Long = synchronized(lock) { written - (segments.firstOrNull()?.start ?: written) }

    /**
     * ● Rec: copies the stored video from the picture on screen ([memBytes] before the read position) — or from the
     * oldest stored byte — up to the newest, into [out], so the recording starts at the second you were watching.
     * Returns the bytes copied.
     */
    fun copyStored(memBytes: Long, fromOldest: Boolean, out: java.io.File): Long = synchronized(lock) {
        val first = segments.firstOrNull()?.start ?: return 0L
        var from = if (fromOldest) first else (readPos - memBytes.coerceAtLeast(0)).coerceAtLeast(first)
        from -= from % 188
        if (from < first) from = first
        val buf = ByteArray(256 * 1024)
        java.io.FileOutputStream(out).use { o ->
            for (seg in segments) {
                if (seg.end <= from) continue
                java.io.RandomAccessFile(seg.file, "r").use { r ->
                    var p = maxOf(from, seg.start)
                    r.seek(p - seg.start)
                    while (p < seg.end) {
                        val n = r.read(buf, 0, minOf(buf.size.toLong(), seg.end - p).toInt())
                        if (n <= 0) break
                        o.write(buf, 0, n)
                        p += n
                    }
                }
            }
        }
        written - from
    }

    /** Steps the read position back (to re-read what a restarted player had in memory). */
    fun moveBackBytes(bytes: Long) {
        synchronized(lock) {
            val first = segments.firstOrNull()?.start ?: 0L
            readPos = (readPos - bytes.coerceAtLeast(0)).coerceIn(first, written)
        }
    }

    /** Jumps to [bytesBack] before the newest video (measured with the channel's real bitrate). */
    fun jumpBackFromNewest(bytesBack: Long) {
        synchronized(lock) {
            val first = segments.firstOrNull()?.start ?: 0L
            readPos = (written - bytesBack.coerceAtLeast(0)).coerceIn(first, written)
        }
    }

    /** Renews only the connection to the provider: everything stored stays, the player keeps reading. */
    fun reconnect() {
        runCatching { call?.cancel() }
    }

    /**
     * 🐈 Puts the read position so that, after a restart that steps back [memBytes] (what the player had in memory),
     * playing continues at the first stored key picture at least [minAheadBytes] past the current picture.
     * Returns the bytes skipped, or -1 when there is no stored key picture to go to.
     */
    fun skipToKeyPicture(memBytes: Long, minAheadBytes: Long): Long {
        synchronized(lock) {
            val playAt = (readPos - memBytes.coerceAtLeast(0)).coerceAtLeast(segments.firstOrNull()?.start ?: 0L)
            val k = catWatch.nextKeyPictureAfter(playAt + minAheadBytes.coerceAtLeast(0))
            if (k <= playAt || k >= written) return -1L
            readPos = (k + memBytes.coerceAtLeast(0)).coerceAtMost(written)
            return k - playAt
        }
    }

    /** Moves the read position; the player must be restarted afterwards. */
    fun moveBy(seconds: Int) {
        val rate = bytesPerSec
        if (rate <= 0) return
        synchronized(lock) {
            val first = segments.firstOrNull()?.start ?: 0L
            readPos = (readPos + (seconds * rate).toLong()).coerceIn(first, written)
        }
    }

    /** Jumps to [cushionSeconds] behind the newest video; the player must be restarted afterwards. */
    fun jumpToLive(cushionSeconds: Int) {
        val rate = bytesPerSec
        synchronized(lock) {
            val first = segments.firstOrNull()?.start ?: 0L
            readPos = if (rate <= 0) written else (written - (cushionSeconds * rate).toLong()).coerceIn(first, written)
        }
    }

    fun close() {
        running = false
        runCatching { call?.cancel() }
        thread.interrupt()
        synchronized(lock) {
            runCatching { reader?.close() }
            reader = null
            readerSegment = null
            lock.notifyAll()
        }
        Thread {
            runCatching { thread.join(3000) }
            synchronized(lock) {
                runCatching { writer?.close() }
                writer = null
                segments.forEach { it.file.delete() }
                segments.clear()
            }
        }.start()
    }

    /** DataSource factory the player uses to read from this buffer. */
    @OptIn(UnstableApi::class)
    fun dataSourceFactory(): DataSource.Factory = DataSource.Factory { RelayDataSource(this) }

    companion object {
        private const val SEGMENT_BYTES = 4L * 1024 * 1024
        private const val STALL_TIMEOUT_MS = 25_000L
        private const val TS_SYNC: Byte = 0x47
        /** Look this far for the first video packet; beyond it the stream is passed on unchanged. */
        private const val START_SCAN_BYTES = 1024 * 1024
    }
}

@OptIn(UnstableApi::class)
private class RelayDataSource(private val relay: LiveRelay) : DataSource {
    private var uri: Uri? = null

    override fun addTransferListener(transferListener: TransferListener) = Unit

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        return C.LENGTH_UNSET.toLong()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        return relay.read(buffer, offset, length)
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
    }
}

/**
 * For live HLS: playlists (.m3u8) always come fresh from the server, while the video
 * segments go through the disk cache.
 */
@OptIn(UnstableApi::class)
class PlaylistBypassDataSource(
    private val direct: DataSource,
    private val cached: DataSource,
) : DataSource {
    private var active: DataSource? = null

    override fun addTransferListener(transferListener: TransferListener) {
        direct.addTransferListener(transferListener)
        cached.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val path = dataSpec.uri.path.orEmpty()
        val source = if (path.endsWith(".m3u8", true) || path.endsWith(".m3u", true)) direct else cached
        active = source
        return source.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        active?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT

    override fun getUri(): Uri? = active?.uri

    override fun getResponseHeaders(): Map<String, List<String>> = active?.responseHeaders ?: emptyMap()

    override fun close() {
        try {
            active?.close()
        } finally {
            active = null
        }
    }
}
