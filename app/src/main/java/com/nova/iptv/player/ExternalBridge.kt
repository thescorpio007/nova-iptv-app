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
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import com.nova.iptv.data.DownloadStatus
import com.nova.iptv.download.DownloadCenter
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
@OptIn(UnstableApi::class)
object ExternalBridge {
    private class Session(
        val token: String, val title: String, val live: Boolean, val ext: String,
        val downloadId: String?, val relay: LiveRelay?,
    )

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var server: ServerSocket? = null
    @Volatile private var session: Session? = null
    @Volatile private var activeSock: Socket? = null
    @Volatile private var active = 0
    @Volatile private var lastActivity = 0L
    @Volatile private var requests = 0
    @Volatile private var appCtx: Context? = null

    fun enabled(c: Context) = (c.applicationContext as NovaApp).storage.extBridge

    fun eligible(c: Context, item: PlayItem): Boolean =
        enabled(c) && item.url.startsWith("http", true) && !item.isHls && !item.isLocal &&
            !item.url.startsWith("http://127.0.0.1") && item.downloadId == null && !item.catchupNeedsDirect()

    private fun PlayItem.catchupNeedsDirect() = false

    /** Starts feeding [item]; [done] runs on the main thread with the local address, or null (use the direct link). */
    fun prepare(c: Context, item: PlayItem, done: (Uri?, String) -> Unit) {
        val app = c.applicationContext as NovaApp
        appCtx = app
        Thread({
            var result: Uri? = null
            var mime = "video/*"
            try {
                stop(app)
                val st = app.storage
                val live = item.isLive
                val ext = if (live) "ts" else (item.downloadExt ?: item.url.substringBefore('?').substringAfterLast('.', "mp4"))
                    .lowercase().takeIf { it.length in 2..4 && it.all { ch -> ch.isLetterOrDigit() } } ?: "mp4"
                var dlId: String? = null
                var relay: LiveRelay? = null
                if (live) {
                    // One connection: Nova's own live buffer for this channel gives way to the one that feeds the player.
                    runCatching { LiveBuffer.stop(app) }
                    val dir = File(app.cacheDir, "extbridge-live")
                    relay = LiveRelay(item.url, app.http, st.userAgent, dir, 300L shl 20).also {
                        it.maxSeconds = 600; it.balanced = false; it.catOn = CatWatch.on(app)
                    }
                    mime = "video/mp2t"
                    log(app, item.title, "external player", "Live: Nova's live buffer feeds the player")
                } else {
                    // Nova's own film buffer closes first (one connection), then the film becomes a visible download.
                    try { Thread.sleep(1500) } catch (_: InterruptedException) {}
                    val d = DownloadCenter.watchNow(app, item.title, item.url, ext, item.saved.type, item.saved.icon)
                    dlId = d.id
                    if (d.status == DownloadStatus.DONE) {
                        val r = com.nova.iptv.download.DownloadVerify.verify(d.id)
                        log(app, item.title, "external player", "saved copy checked: ${r.note}")
                    }
                    log(app, item.title, "external player", "download started (${d.status}), waiting for the size")
                    val end = System.currentTimeMillis() + 30_000
                    while (true) {
                        val cur = DownloadCenter.get(d.id) ?: throw IOException("the download was removed")
                        if (cur.totalBytes > 0 || cur.status == DownloadStatus.DONE) break
                        if (cur.status == DownloadStatus.FAILED) throw IOException("download failed: ${cur.error}")
                        if (System.currentTimeMillis() > end) throw IOException("no answer from the provider in 30 s (${cur.status}, ${cur.note.orEmpty()})")
                        Thread.sleep(250)
                    }
                    mime = mimeOf(ext)
                }
                val s = Session(UUID.randomUUID().toString().take(10), item.title, live, ext, dlId, relay)
                session = s
                lastActivity = System.currentTimeMillis()
                requests = 0
                val srv = server ?: ServerSocket(0, 8, InetAddress.getLoopbackAddress()).also { server = it; startAccept(it, app) }
                result = Uri.parse("http://127.0.0.1:${srv.localPort}/${s.token}/video.${s.ext}")
                BridgeService.start(app, item.title)
                log(app, item.title, "external player", "ready on 127.0.0.1:${srv.localPort}")
            } catch (t: Throwable) {
                android.util.Log.w("NovaBridge", "direct link used: ${t.message}")
                log(app, item.title, "external player", "direct link used: ${t.message}")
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
        appCtx?.let { log(it, s?.title ?: "", "external player connected", "from ${sock.inetAddress?.hostAddress}") }
        var counted = false
        try {
            sock.tcpNoDelay = true
            val input = sock.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            val first = input.readLine() ?: run { appCtx?.let { log(it, s?.title ?: "", "external player", "closed the connection without a request") }; return }
            val parts = first.split(' ')
            if (parts.size < 2) return
            var range: String? = null
            while (true) {
                val l = input.readLine() ?: break
                if (l.isEmpty()) break
                if (l.startsWith("range:", true)) range = l.substringAfter(':').trim()
            }
            val out = sock.getOutputStream()
            if (s == null || !parts[1].startsWith("/${s.token}/")) {
                appCtx?.let { log(it, s?.title ?: "", "external player", "asked for ${parts[1].take(40)}: not found (session ${if (s == null) "closed" else "other"})") }
                respond(out, 404, "Not Found"); return
            }
            val head = parts[0].equals("HEAD", true)
            if (!head) {
                // One reader at a time: the player's newest request replaces the older one.
                runCatching { activeSock?.close() }
                activeSock = sock
            }
            active++; counted = true; requests++
            appCtx?.let { log(it, s.title, "external player asked", "${parts[0]} ${range ?: "whole"}") }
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

    private fun log(c: Context, title: String, problem: String, action: String) {
        val time = java.text.SimpleDateFormat("dd/MM HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
        android.util.Log.i("NovaBridge", "$title: $problem -> $action")
        runCatching { (c.applicationContext as NovaApp).storage.addHealthEvent("$time|$title|$problem|$action") }
    }

    private fun serveFilm(s: Session, out: java.io.OutputStream, range: String?, head: Boolean) {
        val app = appCtx ?: return
        val id = s.downloadId ?: return
        val d = DownloadCenter.get(id) ?: throw IOException("the download was removed")
        val total = if (d.totalBytes > 0) d.totalBytes else java.io.File(d.path).length()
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
        // The same reader as "Download & watch": waits for parts not saved yet, fetches the index at the end on the side.
        val na = app.applicationContext as NovaApp
        val src = GrowingFileDataSource(id, na, na.http, na.storage.userAgent)
        var sent = 0L
        try {
            src.open(DataSpec.Builder().setUri(Uri.parse("http://127.0.0.1/video.${s.ext}")).setPosition(start).setLength(end - start + 1).build())
            val tmp = ByteArray(64 * 1024)
            while (sent <= end - start) {
                val n = src.read(tmp, 0, tmp.size)
                if (n < 0) break
                if (n == 0) continue
                out.write(tmp, 0, n)
                sent += n
                lastActivity = System.currentTimeMillis()
            }
            out.flush()
        } catch (e: IOException) {
            if (sent < end - start + 1 && e !is java.net.SocketException) log(app, s.title, "external player read stopped", "at ${start + sent} (${e.message})")
            throw e
        } finally {
            runCatching { src.close() }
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
