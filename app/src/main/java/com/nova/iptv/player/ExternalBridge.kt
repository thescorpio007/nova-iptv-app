package com.nova.iptv.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.nova.iptv.NovaApp
import com.nova.iptv.data.Folders
import com.nova.iptv.download.LiveBuffer
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID

/**
 * ↗ External players read from NOVA, not from the provider: Nova downloads (one connection, its own buffer
 * settings) and serves the video on a local address (127.0.0.1) that only this box can reach.
 *  - films / series: Nova's read-ahead buffer, with "play from here" (HTTP Range) so seeking works;
 *  - Live TV (.ts): Nova's live relay, a continuous stream.
 * Anything else (HLS lists, local files) keeps the direct address.
 */
object ExternalBridge {
    private class Session(
        val token: String, val title: String, val live: Boolean, val ext: String,
        val film: ReadAheadBuffer?, val relay: LiveRelay?, val total: Long,
    )

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var server: ServerSocket? = null
    @Volatile private var session: Session? = null
    @Volatile private var activeSock: Socket? = null
    @Volatile private var active = 0
    @Volatile private var lastActivity = 0L
    @Volatile private var requests = 0

    fun enabled(c: Context) = (c.applicationContext as NovaApp).storage.extBridge

    fun eligible(c: Context, item: PlayItem): Boolean =
        enabled(c) && item.url.startsWith("http", true) && !item.isHls && !item.isLocal &&
            !item.url.startsWith("http://127.0.0.1") && !item.catchupNeedsDirect()

    private fun PlayItem.catchupNeedsDirect() = false

    /** Starts feeding [item]; [done] runs on the main thread with the local address, or null (use the direct link). */
    fun prepare(c: Context, item: PlayItem, done: (Uri?, String) -> Unit) {
        val app = c.applicationContext as NovaApp
        Thread({
            var result: Uri? = null
            var mime = "video/*"
            try {
                stop(app)
                val st = app.storage
                val live = item.isLive
                val ext = if (live) "ts" else (item.downloadExt ?: item.url.substringBefore('?').substringAfterLast('.', "mp4"))
                    .lowercase().takeIf { it.length in 2..4 && it.all { ch -> ch.isLetterOrDigit() } } ?: "mp4"
                var film: ReadAheadBuffer? = null
                var relay: LiveRelay? = null
                var total = 0L
                if (live) {
                    // One connection: Nova's own live buffer for this channel gives way to the one that feeds the player.
                    runCatching { LiveBuffer.stop(app) }
                    val dir = File(app.cacheDir, "extbridge-live")
                    relay = LiveRelay(item.url, app.http, st.userAgent, dir, 300L shl 20).also {
                        it.maxSeconds = 600; it.balanced = false; it.catOn = CatWatch.on(app)
                    }
                    mime = "video/mp2t"
                } else {
                    val base = Folders.bufferDir(app, Folders.BUFFER_MOVIES, st.usePublicFolder)
                    val dir = File(base, "extbridge-" + Integer.toHexString(item.url.hashCode()))
                    dir.deleteRecursively(); dir.mkdirs()
                    val wanted = maxOf(LiveBuffer.filmAheadMb(app, st.readAheadMb), 256) * 1024L * 1024L
                    val free = runCatching { android.os.StatFs(dir.absolutePath).availableBytes }.getOrDefault(wanted * 2)
                    val usable = minOf(wanted, free - 200L * 1024 * 1024).coerceAtLeast(64L * 1024 * 1024)
                    film = ReadAheadBuffer(item.url, app.http, st.userAgent, dir, usable).also { it.start() }
                    total = film.awaitLength(25_000)
                    if (total <= 0) { film.close(); throw IOException("size unknown") }
                    mime = when (ext) { "mkv" -> "video/x-matroska"; "mp4", "m4v" -> "video/mp4"; "avi" -> "video/x-msvideo"; "ts" -> "video/mp2t"; else -> "video/*" }
                }
                val s = Session(UUID.randomUUID().toString().take(10), item.title, live, ext, film, relay, total)
                session = s
                lastActivity = System.currentTimeMillis()
                requests = 0
                val srv = server ?: ServerSocket(0, 8, InetAddress.getLoopbackAddress()).also { server = it; startAccept(it, app) }
                result = Uri.parse("http://127.0.0.1:${srv.localPort}/${s.token}/video.${s.ext}")
                BridgeService.start(app, item.title)
            } catch (t: Throwable) {
                android.util.Log.w("NovaBridge", "direct link used: ${t.message}")
                stop(app)
            }
            main.post { done(result, mime) }
        }, "nova-bridge-prepare").start()
    }

    fun stop(c: Context) {
        val s = session
        session = null
        runCatching { activeSock?.close() }
        activeSock = null
        runCatching { s?.film?.close() }
        runCatching { s?.relay?.close() }
        if (s != null) runCatching { BridgeService.stop(c) }
    }

    private fun startAccept(srv: ServerSocket, c: Context) {
        Thread({
            while (!srv.isClosed) {
                val sock = try { srv.accept() } catch (e: IOException) { break }
                Thread({ handle(sock) }, "nova-bridge-conn").apply { isDaemon = true }.start()
            }
        }, "nova-bridge-accept").apply { isDaemon = true }.start()
        // Nobody connected / the player has gone for 2 minutes: free the buffer and the connection.
        Thread({
            while (!srv.isClosed) {
                try { Thread.sleep(10_000) } catch (e: InterruptedException) { break }
                if (session != null && active == 0 && System.currentTimeMillis() - lastActivity > 120_000) stop(c)
            }
        }, "nova-bridge-idle").apply { isDaemon = true }.start()
    }

    private fun handle(sock: Socket) {
        val s = session
        var counted = false
        try {
            sock.tcpNoDelay = true
            val input = sock.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            val first = input.readLine() ?: return
            val parts = first.split(' ')
            if (parts.size < 2) return
            var range: String? = null
            while (true) {
                val l = input.readLine() ?: break
                if (l.isEmpty()) break
                if (l.startsWith("range:", true)) range = l.substringAfter(':').trim()
            }
            val out = sock.getOutputStream()
            if (s == null || !parts[1].startsWith("/${s.token}/")) { respond(out, 404, "Not Found"); return }
            val head = parts[0].equals("HEAD", true)
            if (!head) {
                // One reader at a time: the player's newest request replaces the older one.
                runCatching { activeSock?.close() }
                activeSock = sock
            }
            active++; counted = true; requests++
            lastActivity = System.currentTimeMillis()
            if (s.live) serveLive(s, out, head) else serveFilm(s, out, range, head)
        } catch (_: IOException) {
        } catch (t: Throwable) {
            android.util.Log.w("NovaBridge", "request ended: $t")
        } finally {
            if (counted) { active--; lastActivity = System.currentTimeMillis() }
            if (activeSock === sock) activeSock = null
            runCatching { sock.close() }
        }
    }

    private fun respond(out: java.io.OutputStream, code: Int, text: String, extra: String = "") {
        out.write("HTTP/1.1 $code $text\r\n${extra}Content-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
        out.flush()
    }

    private fun mimeOf(ext: String) = when (ext) { "mkv" -> "video/x-matroska"; "mp4", "m4v" -> "video/mp4"; "avi" -> "video/x-msvideo"; "ts" -> "video/mp2t"; else -> "video/*" }

    private fun serveFilm(s: Session, out: java.io.OutputStream, range: String?, head: Boolean) {
        val buf = s.film ?: return
        val total = s.total
        var start = 0L
        var end = total - 1
        var partial = false
        if (range != null && range.startsWith("bytes=")) {
            val r = range.removePrefix("bytes=").substringBefore(',')
            val a = r.substringBefore('-').trim(); val b = r.substringAfter('-', "").trim()
            if (a.isEmpty()) { start = (total - (b.toLongOrNull() ?: 0L)).coerceAtLeast(0) }
            else { start = a.toLongOrNull() ?: 0L; if (b.isNotEmpty()) end = minOf(end, b.toLongOrNull() ?: end) }
            partial = true
        }
        if (start >= total || start > end) { respond(out, 416, "Range Not Satisfiable", "Content-Range: bytes */$total\r\n"); return }
        val h = StringBuilder()
        h.append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
        h.append("Content-Type: ${mimeOf(s.ext)}\r\nAccept-Ranges: bytes\r\nContent-Length: ${end - start + 1}\r\n")
        if (partial) h.append("Content-Range: bytes $start-$end/$total\r\n")
        h.append("Connection: close\r\n\r\n")
        out.write(h.toString().toByteArray()); out.flush()
        if (head) return
        buf.setReadPosition(start)
        val handles = ReadAheadBuffer.HandleCache()
        try {
            val tmp = ByteArray(64 * 1024)
            var pos = start
            while (pos <= end) {
                val want = minOf(tmp.size.toLong(), end - pos + 1).toInt()
                val n = buf.read(pos, tmp, 0, want, handles)
                if (n < 0) break
                if (n == 0) { Thread.sleep(20); continue }
                out.write(tmp, 0, n)
                pos += n
                lastActivity = System.currentTimeMillis()
            }
            out.flush()
        } finally {
            handles.close()
        }
    }

    private fun serveLive(s: Session, out: java.io.OutputStream, head: Boolean) {
        val relay = s.relay ?: return
        out.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n".toByteArray())
        out.flush()
        if (head) return
        // A player that reconnects continues at the live edge, not where it was cut.
        if (requests > 1) runCatching { relay.jumpToLive(3) }
        val tmp = ByteArray(64 * 1024)
        while (true) {
            val n = relay.read(tmp, 0, tmp.size)
            if (n < 0) break
            if (n == 0) continue
            out.write(tmp, 0, n)
            lastActivity = System.currentTimeMillis()
        }
    }
}

/** Keeps Nova alive while an external player reads from it (a small silent notification). */
class BridgeService : Service() {
    companion object {
        private const val CHANNEL = "bridge"
        fun start(c: Context, title: String) {
            runCatching { androidx.core.content.ContextCompat.startForegroundService(c, Intent(c, BridgeService::class.java).putExtra("title", title)) }
        }
        fun stop(c: Context) { runCatching { c.stopService(Intent(c, BridgeService::class.java)) } }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(NotificationChannel(CHANNEL, "External player feed", NotificationManager.IMPORTANCE_MIN))
        }
        val n: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Nova · ${intent?.getStringExtra("title").orEmpty()}")
            .setContentText("Feeding the external player (one connection)")
            .setOngoing(true).setSilent(true).setPriority(NotificationCompat.PRIORITY_MIN).build()
        ServiceCompat.startForeground(this, 81, n,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)
        return START_NOT_STICKY
    }
}
