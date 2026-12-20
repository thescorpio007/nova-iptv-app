package com.nova.iptv.data

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 🔁 A small live reverse-proxy, used when casting to a TV that isn't Nova (DLNA/UPnP, Chromecast): wraps the
 * real link behind a plain local address so a generic TV — which has no way to send a Referer/User-Agent of
 * its own — still gets a stream the provider accepts, and the provider link (with the account's own password
 * in it) is never handed to another device on the Wi-Fi. Also rewrites an HLS (.m3u8) playlist so every
 * segment and key keeps going through here too (otherwise only the very first request would carry the
 * headers, and the TV would fetch the rest straight from the provider and likely be refused).
 */
object CastRelay {
    private class Target(val url: String, val headers: Map<String, String>)
    private val targets = ConcurrentHashMap<String, Target>()
    private var http: OkHttpClient = OkHttpClient()

    fun init(client: OkHttpClient) { http = client.newBuilder().build() }

    /** Wraps [url] behind "http://<addr>:<port>/relay/<token>/<name>" — what a generic TV is given instead of the real link. */
    fun wrap(url: String, headers: Map<String, String>): String? {
        val addr = LocalShare.localAddress() ?: return null
        val token = UUID.randomUUID().toString().replace("-", "")
        targets[token] = Target(url, headers)
        val isM3u8 = url.substringBefore('?').endsWith(".m3u8", true)
        val ext = url.substringBefore('?').substringAfterLast('.', "").takeIf { it.length in 2..4 } ?: "mp4"
        return "http://$addr:${LocalShare.port()}/relay/$token/video." + (if (isM3u8) "m3u8" else ext)
    }

    /** GET / HEAD /relay/<token>/<name>: fetches the real link (with its headers) and streams the answer back. True = answered. */
    fun serve(method: String, path: String, headers: Map<String, String>, out: OutputStream): Boolean {
        if (!path.startsWith("/relay/")) return false
        val token = path.removePrefix("/relay/").substringBefore('/')
        val t = targets[token]
        if (t == null) { fail(out, 404); return true }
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
                        "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray())
                    if (method != "HEAD") out.write(bytes)
                    out.flush()
                    return true
                }
                val status = if (r.code == 206) "206 Partial Content" else "200 OK"
                val head = StringBuilder("HTTP/1.1 $status\r\nContent-Type: $ctype\r\nAccept-Ranges: bytes\r\n")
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
        }
        return true
    }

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
