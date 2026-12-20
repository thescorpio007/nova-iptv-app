package com.nova.iptv.data

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import com.nova.iptv.NovaApp
import com.nova.iptv.download.DownloadCenter
import com.nova.iptv.download.HlsDownload
import com.nova.iptv.download.LiveBuffer
import com.nova.iptv.download.LiveRec
import com.nova.iptv.player.CatWatch
import com.nova.iptv.player.GrowingFileDataSource
import com.nova.iptv.player.LiveRelay
import com.nova.iptv.player.PlayItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 🔁 A small live reverse-proxy, used when casting to a TV that isn't Nova (DLNA/UPnP, Chromecast). Two jobs:
 *  - A plain link ([wrap]): wraps the real link behind a local address so a generic TV — which has no way to
 *    send a Referer/User-Agent of its own — still gets a stream the provider accepts, and the provider link
 *    (with the account's own password in it) is never handed to another device on the Wi-Fi. Also rewrites an
 *    HLS (.m3u8) playlist so every segment and key keeps going through here too.
 *  - Resilient casting ([wrapForOtherTv]): a live channel is fed from Nova's own saved buffer (the same
 *    "📼 New engine" used for local playback) instead of proxied live from the provider — Samsung/LG/etc.'s
 *    built-in DLNA player can't open an HLS (.m3u8) playlist at all, only a plain continuous video, which this
 *    also fixes. A film/series not already on the phone is fed from Nova's own download (save-ahead) instead
 *    of a raw pass-through. Either way, a brief provider hiccup is absorbed by Nova's own buffer/download and
 *    never reaches the TV.
 */
@OptIn(UnstableApi::class)
object CastRelay {
    private sealed class Target
    private class Direct(val url: String, val headers: Map<String, String>) : Target()
    /** [bufId] = fed from the "New engine" disk buffer (up to its own "Keep the last" setting); [relay] = fed
     * from a plain live relay instead (the engine is off, or the channel is itself an HLS link) — either way a
     * continuous video/mp2t feed, never the raw .m3u8. */
    private class LiveFeed(val bufId: String?, val relay: LiveRelay?) : Target()
    private class VodFeed(val downloadId: String, val ext: String) : Target()

    private val targets = ConcurrentHashMap<String, Target>()
    private var http: OkHttpClient = OkHttpClient()
    private var appCtx: NovaApp? = null

    fun init(context: Context, client: OkHttpClient) {
        appCtx = context.applicationContext as? NovaApp
        http = client.newBuilder().build()
    }

    private fun newToken() = UUID.randomUUID().toString().replace("-", "")

    // 🔋 Casting to another TV means this phone's own small server has to keep answering requests for as long
    // as the TV is watching — if the screen locks or Nova goes to the background, Android's own battery/Doze
    // management can throttle that background network activity and quietly cut the TV's feed. A partial wake
    // lock, held for as long as at least one such connection is being served, keeps the CPU (not the screen)
    // awake through that. Reference-counted by hand since more than one "other TV" connection can overlap.
    @Volatile private var wakeLock: android.os.PowerManager.WakeLock? = null
    private var wakeCount = 0
    private val wakeGuard = Any()

    private fun wakeAcquire() {
        val app = appCtx ?: return
        if (!app.storage.castKeepAwake) return
        synchronized(wakeGuard) {
            val wl = wakeLock ?: (app.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
                .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "Nova:castOtherTv")
                .also { it.setReferenceCounted(false); wakeLock = it }
            wakeCount++
            runCatching { if (!wl.isHeld) wl.acquire(6L * 60 * 60 * 1000) } // 6 h safety cap per acquire; renewed below
        }
    }

    private fun wakeRelease() {
        synchronized(wakeGuard) {
            if (wakeCount > 0) wakeCount--
            if (wakeCount <= 0) { wakeCount = 0; runCatching { wakeLock?.takeIf { it.isHeld }?.release() } }
        }
    }

    /** Settings › (reused "New engine" section) switch for the two headers below; defaults on, safe either way. */
    private fun dlnaHeadersOn() = appCtx?.storage?.castDlnaHeaders ?: true

    /** The two headers some DLNA renderers (Samsung's included) expect on an audio/video response so they know
     * it's a real stream, not a plain download — [seekable] = false for a never-ending live feed (OP=00, no byte
     * seeking), true for a feed served over Range (OP=01). Harmless to a renderer or Chromecast that ignores them. */
    private fun dlnaHeaders(seekable: Boolean): String {
        if (!dlnaHeadersOn()) return ""
        val op = if (seekable) "01" else "00"
        return "transferMode.dlna.org: Streaming\r\n" +
            "contentFeatures.dlna.org: DLNA.ORG_OP=$op;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n"
    }

    /** Wraps [url] behind "http://<addr>:<port>/relay/<token>/<name>" — what a generic TV is given instead of the real link. */
    fun wrap(url: String, headers: Map<String, String>): String? {
        val addr = LocalShare.localAddress() ?: return null
        val token = newToken()
        targets[token] = Direct(url, headers)
        val isM3u8 = url.substringBefore('?').endsWith(".m3u8", true)
        val ext = url.substringBefore('?').substringAfterLast('.', "").takeIf { it.length in 2..4 } ?: "mp4"
        return "http://$addr:${LocalShare.port()}/relay/$token/video." + (if (isM3u8) "m3u8" else ext)
    }

    /**
     * 📼 The resilient path: a live channel is read from Nova's own saved buffer, a film/series not yet on the
     * phone starts Nova's own download and is read from the growing file — both the same mechanisms Nova
     * already uses for its own local playback. A phone-local file or an existing/finished download keeps using
     * the plain [wrap] above (already optimal: nothing to buffer against, since it's already on the phone).
     * [continuousLive] = true for a live channel means give a plain continuous video/mp2t feed instead of the
     * raw HLS playlist — most DLNA TVs (Samsung's own built-in player included) can't open an .m3u8 at all.
     * Chromecast's own receiver plays HLS natively and well, so its caller passes false to keep that path.
     * Null = couldn't start; the second value then says why.
     */
    suspend fun wrapForOtherTv(context: Context, item: PlayItem, continuousLive: Boolean = true): Pair<String?, String?> = withContext(Dispatchers.IO) {
        val app = context.applicationContext as NovaApp
        val st = app.storage
        if (item.isLocal || item.url.startsWith("nova-dl://")) {
            val (res, err) = Cast.resolveUrl(item)
            if (res == null) return@withContext null to err
            val (rawUrl, headers) = res
            return@withContext (wrap(rawUrl, headers) ?: rawUrl) to null
        }
        val addr = LocalShare.localAddress() ?: return@withContext null to "This phone has no Wi-Fi address — connect it to the same Wi-Fi as the TV."
        if (item.isLive && !continuousLive) {
            // Chromecast: its receiver already plays HLS natively and well — keep the plain relay of the real playlist.
            val (res, err) = Cast.resolveUrl(item)
            if (res == null) return@withContext null to err
            val (rawUrl, headers) = res
            return@withContext (wrap(rawUrl, headers) ?: rawUrl) to null
        }
        if (item.isLive) {
            if (!item.isHls && st.liveDiskBuffer && LiveBuffer.on(app)) {
                val id = LiveBuffer.start(app, item) ?: return@withContext null to "The live buffer did not start."
                val t0 = System.currentTimeMillis()
                while (true) {
                    if (LiveBuffer.current?.id != id) return@withContext null to "The live buffer was stopped."
                    val n = LiveBuffer.current?.let { readParts(it).first.size } ?: 0
                    if (n >= 2) break
                    if (System.currentTimeMillis() - t0 > 25_000) return@withContext null to "No video from the provider in 25 s."
                    delay(250)
                }
                val token = newToken()
                targets[token] = LiveFeed(id, null)
                return@withContext "http://$addr:${LocalShare.port()}/relay/$token/video.ts" to null
            }
            val host = runCatching { Uri.parse(item.url).host }.getOrNull()
            val headers = host?.let { st.linkHeaders(it) } ?: emptyMap()
            val dir = File(app.cacheDir, "cast-live")
            val relay = LiveRelay(item.url, app.http, st.userAgent, dir, 300L shl 20).also {
                it.maxSeconds = 600; it.balanced = false; it.catOn = CatWatch.on(app)
            }
            val token = newToken()
            targets[token] = LiveFeed(null, relay)
            return@withContext "http://$addr:${LocalShare.port()}/relay/$token/video.ts" to null
        }
        // A film/series not yet saved anywhere: Nova's own download (save-ahead), same as watching it locally.
        val ext = (item.downloadExt ?: item.url.substringBefore('?').substringAfterLast('.', "mp4"))
            .lowercase().takeIf { it.length in 2..4 && it.all { ch -> ch.isLetterOrDigit() } } ?: "mp4"
        val d = DownloadCenter.watchNow(app, item.title, item.url, ext, item.saved.type, item.saved.icon)
        val end = System.currentTimeMillis() + 30_000
        while (true) {
            val cur = DownloadCenter.get(d.id) ?: return@withContext null to "The download was removed."
            if (cur.totalBytes > 0 || cur.status == DownloadStatus.DONE) break
            if (cur.status == DownloadStatus.FAILED) return@withContext null to "Download failed: ${cur.error}"
            if (System.currentTimeMillis() > end) return@withContext null to "No answer from the provider in 30 s."
            delay(250)
        }
        val token = newToken()
        targets[token] = VodFeed(d.id, ext)
        "http://$addr:${LocalShare.port()}/relay/$token/video.$ext" to null
    }

    /** GET / HEAD /relay/<token>/<name>: answers from whichever kind of target this token is. True = answered. */
    fun serve(method: String, path: String, headers: Map<String, String>, out: OutputStream): Boolean {
        if (!path.startsWith("/relay/")) return false
        val token = path.removePrefix("/relay/").substringBefore('/')
        when (val t = targets[token]) {
            is Direct -> serveDirect(method, t, headers, out)
            is LiveFeed -> serveLiveFeed(method, t, out)
            is VodFeed -> serveVodFeed(method, t, headers, out)
            null -> fail(out, 404)
        }
        return true
    }

    private fun serveDirect(method: String, t: Direct, headers: Map<String, String>, out: OutputStream) {
        wakeAcquire()
        try {
            val b = Request.Builder().url(t.url)
            t.headers.forEach { (k, v) -> runCatching { b.header(k, v) } }
            headers["range"]?.let { b.header("Range", it) }
            http.newCall(b.build()).execute().use { r ->
                val body = r.body
                val ctype = body?.contentType()?.toString() ?: "application/octet-stream"
                val isM3u8 = t.url.substringBefore('?').endsWith(".m3u8", true) || ctype.contains("mpegurl", true)
                if (isM3u8) {
                    val text = body?.string().orEmpty()
                    val bytes = rewrite(text, t.url, t.headers).toByteArray(Charsets.UTF_8)
                    out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nCache-Control: no-cache\r\n" +
                        dlnaHeaders(seekable = false) +
                        "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray())
                    if (method != "HEAD") out.write(bytes)
                    out.flush()
                    return
                }
                val status = if (r.code == 206) "206 Partial Content" else "200 OK"
                val head = StringBuilder("HTTP/1.1 $status\r\nContent-Type: $ctype\r\nAccept-Ranges: bytes\r\n")
                head.append(dlnaHeaders(seekable = true))
                r.header("Content-Length")?.let { head.append("Content-Length: $it\r\n") }
                r.header("Content-Range")?.let { head.append("Content-Range: $it\r\n") }
                head.append("Connection: close\r\n\r\n")
                out.write(head.toString().toByteArray())
                if (method != "HEAD") body?.byteStream()?.use { ins ->
                    val buf = ByteArray(64 * 1024)
                    while (true) { val n = ins.read(buf); if (n < 0) break; out.write(buf, 0, n) }
                }
                out.flush()
            }
        } catch (e: Exception) {
            fail(out, 502)
        } finally {
            wakeRelease()
        }
    }

    private class PartRef(val file: Int, val off: Long, val len: Long, val sec: Double)

    /** The parts the live engine has saved so far (from its own list) and how many of the oldest are already deleted. */
    private fun readParts(b: LiveBuffer.Buf): Pair<List<PartRef>, Int> {
        val f = HlsDownload.indexFile(b.path)
        if (!f.exists()) return emptyList<PartRef>() to 0
        val lines = runCatching { f.readLines() }.getOrDefault(emptyList())
        var drop = 0
        val parts = ArrayList<PartRef>(lines.size)
        for (l in lines) {
            if (l.startsWith("drop ")) { drop = l.substringAfter(' ').trim().toIntOrNull() ?: drop; continue }
            if (l.startsWith("init")) continue
            val f2 = l.trim().split(' ')
            if (f2.size < 3) continue
            val off = f2[0].toLongOrNull() ?: continue
            val len = f2[1].toLongOrNull() ?: continue
            val file = f2.drop(3).firstOrNull { it.startsWith("p") }?.drop(1)?.toIntOrNull() ?: 1
            parts += PartRef(file, off, len, f2[2].toDoubleOrNull() ?: 0.0)
        }
        return parts to drop.coerceAtMost(parts.size)
    }

    /** Live, fed from Nova's own saved buffer or its plain relay — either way a continuous video/mp2t feed,
     * starting about 4 s behind the newest saved video so a DLNA TV's own small read-ahead never outruns it. */
    private fun serveLiveFeed(method: String, t: LiveFeed, out: OutputStream) {
        val headers = ("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nCache-Control: no-cache\r\n" +
            dlnaHeaders(seekable = false) + "Connection: close\r\n\r\n").toByteArray()
        if (method == "HEAD") { runCatching { out.write(headers); out.flush() }; return }
        wakeAcquire()
        try {
            if (t.relay != null) { serveLiveRelay(t.relay, headers, out); return }
            val id = t.bufId ?: return
            serveLiveBuffer(id, headers, out)
        } finally {
            wakeRelease()
        }
    }

    private fun serveLiveBuffer(id: String, headers: ByteArray, out: OutputStream) {
        var next = -1
        var sent = 0L
        val t0 = System.currentTimeMillis()
        var lastNewAt = t0
        var headersSent = false
        val tmp = ByteArray(64 * 1024)
        try {
            while (true) {
                val b = LiveBuffer.current
                if (b == null || b.id != id) break
                val (parts, drop) = readParts(b)
                if (next < 0) {
                    if (parts.size <= drop) {
                        if (System.currentTimeMillis() - t0 > 20_000) break
                        Thread.sleep(200); continue
                    }
                    var k = parts.size
                    var sec = 0.0
                    while (k > drop && sec < 4.0) { k--; sec += parts[k].sec }
                    next = k
                }
                if (!headersSent) { out.write(headers); out.flush(); headersSent = true }
                if (next < drop) next = drop
                if (next < parts.size) {
                    while (next < parts.size) {
                        val p = parts[next]
                        try {
                            java.io.RandomAccessFile(File(LiveRec.partPath(b.path, p.file)), "r").use { r ->
                                r.seek(p.off)
                                var left = p.len
                                while (left > 0) {
                                    val n = r.read(tmp, 0, minOf(tmp.size.toLong(), left).toInt())
                                    if (n <= 0) break
                                    out.write(tmp, 0, n)
                                    left -= n; sent += n
                                }
                            }
                        } catch (e: java.io.FileNotFoundException) {
                            next = readParts(b).second.coerceAtLeast(next + 1)
                            continue
                        }
                        next++
                        lastNewAt = System.currentTimeMillis()
                    }
                    out.flush()
                } else {
                    if (System.currentTimeMillis() - lastNewAt > 60_000) break
                    Thread.sleep(250)
                }
            }
        } catch (_: java.io.IOException) {
        } finally {
            val app = appCtxOrNull()
            if (app != null && LiveBuffer.current?.id == id && LiveBuffer.playerHolds != id) runCatching { LiveBuffer.stop(app) }
        }
    }

    private fun serveLiveRelay(relay: LiveRelay, headers: ByteArray, out: OutputStream) {
        try {
            out.write(headers); out.flush()
            val tmp = ByteArray(64 * 1024)
            while (true) {
                val n = relay.read(tmp, 0, tmp.size)
                if (n < 0) break
                if (n == 0) continue
                out.write(tmp, 0, n)
            }
        } catch (_: java.io.IOException) {
        } finally {
            runCatching { relay.close() }
        }
    }

    private fun serveVodFeed(method: String, t: VodFeed, headers: Map<String, String>, out: OutputStream) {
        val app = appCtxOrNull() ?: return
        val d = DownloadCenter.get(t.downloadId) ?: run { fail(out, 404); return }
        val total = if (d.totalBytes > 0) d.totalBytes else File(d.path).length()
        var start = 0L
        var end = total - 1
        var partial = false
        val range = headers["range"]
        if (range != null && range.startsWith("bytes=")) {
            val r = range.removePrefix("bytes=").substringBefore(',')
            val a = r.substringBefore('-').trim(); val b = r.substringAfter('-', "").trim()
            if (a.isEmpty()) { start = (total - (b.toLongOrNull() ?: 0L)).coerceAtLeast(0) }
            else { start = a.toLongOrNull() ?: 0L; if (b.isNotEmpty()) end = minOf(end, b.toLongOrNull() ?: end) }
            partial = true
        }
        if (total <= 0 || start >= total || start > end) { fail(out, 404); return }
        val h = StringBuilder()
        h.append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
        h.append("Content-Type: ${mimeOf(t.ext)}\r\nAccept-Ranges: bytes\r\nContent-Length: ${end - start + 1}\r\n")
        h.append(dlnaHeaders(seekable = true))
        if (partial) h.append("Content-Range: bytes $start-$end/$total\r\n")
        h.append("Connection: close\r\n\r\n")
        out.write(h.toString().toByteArray()); out.flush()
        if (method == "HEAD") return
        wakeAcquire()
        val src = GrowingFileDataSource(t.downloadId, app, app.http, app.storage.userAgent)
        var sent = 0L
        try {
            src.open(DataSpec.Builder().setUri(Uri.parse("http://127.0.0.1/video.${t.ext}")).setPosition(start).setLength(end - start + 1).build())
            val tmp = ByteArray(64 * 1024)
            while (sent <= end - start) {
                val n = src.read(tmp, 0, tmp.size)
                if (n < 0) break
                if (n == 0) continue
                out.write(tmp, 0, n)
                sent += n
            }
            out.flush()
        } catch (_: java.io.IOException) {
        } finally {
            wakeRelease()
            runCatching { src.close() }
        }
    }

    private fun mimeOf(ext: String) = when (ext) {
        "mkv" -> "video/x-matroska"; "mp4", "m4v" -> "video/mp4"; "avi" -> "video/x-msvideo"; "ts" -> "video/mp2t"; else -> "video/*"
    }

    private fun appCtxOrNull(): NovaApp? = appCtx

    private fun fail(out: OutputStream, code: Int) {
        runCatching { out.write("HTTP/1.1 $code \r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); out.flush() }
    }

    private fun resolve(base: String, rel: String): String =
        if (rel.startsWith("http", true)) rel else runCatching { java.net.URI(base).resolve(rel).toString() }.getOrDefault(rel)

    /** Rewrites every segment / key URI in an HLS playlist to a new proxied token, so the whole playback keeps the same headers. */
    private fun rewrite(text: String, baseUrl: String, headers: Map<String, String>): String =
        text.lines().joinToString("\n") { line ->
            val t = line.trim()
            when {
                t.startsWith("#EXT-X-KEY") || t.startsWith("#EXT-X-MAP") -> Regex("URI=\"([^\"]+)\"").replace(line) { m ->
                    "URI=\"" + (wrap(resolve(baseUrl, m.groupValues[1]), headers) ?: m.groupValues[1]) + "\""
                }
                t.isNotEmpty() && !t.startsWith("#") -> wrap(resolve(baseUrl, t), headers) ?: line
                else -> line
            }
        }
}
