package com.nova.iptv.data

import android.util.Log
import okhttp3.Interceptor
import okhttp3.Response

/**
 * Websites that only answer "their own player": the extra details they need (Referer = the website's
 * address, User-Agent = a browser's name) are remembered per site and added to every request to it.
 *  - typed in "Open link → Advanced", or passed along by the app that shared the link (MX Player / VLC style);
 *  - or found by Nova: when a site refuses (401 / 403), the request is retried once as a normal web browser,
 *    and if that works it is remembered for that site.
 * Your IPTV servers are never touched.
 */
/**
 * The details of the page whose video was just grabbed (website address, browser name), kept for 30 minutes in memory.
 * A video's playlist, parts and keys are often on other hosts that want the same page details: they get them too
 * (never the cookie, which belongs to one host only).
 */
object LinkGrab {
    class Grab(val ua: String, val referer: String, val origin: String)
    @Volatile private var grab: Grab? = null
    @Volatile private var at = 0L

    fun set(h: Map<String, String>) {
        val referer = h["Referer"].orEmpty()
        if (referer.isBlank()) return
        val origin = h["Origin"].orEmpty().ifBlank { runCatching { java.net.URI(referer).let { "${it.scheme}://${it.host}" } }.getOrDefault("") }
        grab = Grab(h["User-Agent"].orEmpty().ifBlank { LinkHeadersInterceptor.BROWSER_UA }, referer, origin)
        at = System.currentTimeMillis()
    }

    fun recent(): Grab? = grab?.takeIf { System.currentTimeMillis() - at < 30 * 60_000 }
}

class LinkHeadersInterceptor(private val storage: () -> Storage?) : Interceptor {
    companion object {
        const val BROWSER_UA = "Mozilla/5.0 (Linux; Android 14; Ugoos AM8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/129.0 Mobile Safari/537.36"
    }

    private var accountHosts: Set<String> = emptySet()
    private var hostsAt = 0L

    private fun isAccountHost(s: Storage, host: String): Boolean {
        val now = System.currentTimeMillis()
        if (now - hostsAt > 30_000) {
            accountHosts = s.accounts.mapNotNull { a -> runCatching { java.net.URI(XtreamApi.normalizeServer(a.server)).host }.getOrNull() }.toSet()
            hostsAt = now
        }
        return host in accountHosts
    }

    private val logged = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** One line per host and answer a minute (never the address or its secrets): which host refused, with which kind of details. */
    private fun logRefusal(host: String, path: String, code: Int, how: String, sent: okhttp3.Request) {
        if (code in 200..399) return
        val kind = when { path.endsWith(".m3u8") -> "playlist"; path.endsWith(".ts") || path.endsWith(".m4s") || path.endsWith(".mp4") -> "part"; path.endsWith(".key") -> "key"; else -> "file" }
        val k = "$host|$code|$how"
        val now = System.currentTimeMillis()
        if (now - (logged[k] ?: 0L) < 60_000) return
        logged[k] = now
        val names = listOf("User-Agent", "Referer", "Origin", "Cookie").filter { sent.header(it) != null }.joinToString("+")
        Log.i("NovaTest", "LINK refused: $host answered HTTP $code for a $kind · details sent: $how ($names)")
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val req = chain.request()
        val s = storage() ?: return chain.proceed(req)
        val host = req.url.host
        if (isAccountHost(s, host)) return chain.proceed(req)
        val saved = s.linkHeaders(host)
        val grab = LinkGrab.recent()
        val first = when {
            saved.isNotEmpty() -> req.newBuilder().apply { saved.forEach { (k, v) -> header(k, v) } }.build()
            // A host of the same video (parts, keys, other playlist): it gets the page's details too.
            grab != null -> req.newBuilder().header("User-Agent", grab.ua).header("Referer", grab.referer).apply { if (grab.origin.isNotBlank()) header("Origin", grab.origin) }.build()
            else -> req
        }
        val resp = chain.proceed(first)
        logRefusal(host, req.url.encodedPath, resp.code, if (saved.isNotEmpty()) "saved" else if (grab != null) "page" else "none", first)
        if (resp.code != 401 && resp.code != 403) return resp
        if (saved["User-Agent"] == BROWSER_UA && saved.containsKey("Referer")) return resp // already tried as a browser
        resp.close()
        val origin = "${req.url.scheme}://$host"
        val referer = saved["Referer"] ?: grab?.referer ?: "$origin/"
        val retry = first.newBuilder()
            .header("User-Agent", saved["User-Agent"] ?: BROWSER_UA)
            .header("Referer", referer)
            .header("Origin", runCatching { java.net.URI(referer).let { "${it.scheme}://${it.host}" } }.getOrDefault(origin))
            .header("Accept", "*/*")
            .build()
        val second = chain.proceed(retry)
        logRefusal(host, req.url.encodedPath, second.code, "retry as browser", retry)
        if (second.isSuccessful) {
            Log.i("NovaTest", "LINK headers: $host answers as a web browser (remembered)")
            s.setLinkHeaders(host, saved + ("User-Agent" to (saved["User-Agent"] ?: BROWSER_UA)) + ("Referer" to referer))
        }
        return second
    }
}
