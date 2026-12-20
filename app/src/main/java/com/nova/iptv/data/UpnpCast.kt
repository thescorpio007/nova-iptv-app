package com.nova.iptv.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit

/**
 * 📡 Cast to ANY TV — a DLNA/UPnP "control point": finds every media renderer on the Wi-Fi (Samsung, LG, Sony
 * smart TVs, AirReceiver, BubbleUPnP, most set-top boxes…), not just other Nova devices, and tells it to play
 * a link. This speaks the same standard Nova already answers on the TV side (see [Dlna]), just the other way
 * around — no pairing needed, because any DLNA renderer already accepts a plain "play this" command from
 * anyone on the same Wi-Fi (that's the standard; there's no Nova running there to ask first).
 */
object UpnpCast {
    private const val GROUP = "239.255.255.250"
    private const val SSDP_PORT = 1900
    private const val ST = "urn:schemas-upnp-org:device:MediaRenderer:1"

    data class Renderer(val name: String, val location: String, val controlUrl: String)

    private val http: OkHttpClient by lazy { OkHttpClient.Builder().connectTimeout(3, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).build() }

    /** Searches the Wi-Fi for ~[millis] ms. Excludes Nova's own renderers (already listed as Nova devices). */
    suspend fun discover(context: Context, millis: Long = 2500): List<Renderer> = withContext(Dispatchers.IO) {
        @Suppress("DEPRECATION")
        val lock = (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager)
            ?.createMulticastLock("nova:upnp-search")?.apply { setReferenceCounted(false); runCatching { acquire() } }
        val locations = linkedSetOf<String>()
        try {
            runCatching {
                DatagramSocket(null).use { s ->
                    s.reuseAddress = true
                    s.bind(InetSocketAddress(0))
                    s.soTimeout = 400
                    val msg = ("M-SEARCH * HTTP/1.1\r\nHOST: $GROUP:$SSDP_PORT\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: $ST\r\n\r\n").toByteArray()
                    val dest = InetSocketAddress(InetAddress.getByName(GROUP), SSDP_PORT)
                    repeat(2) { runCatching { s.send(DatagramPacket(msg, msg.size, dest)) } }
                    val until = System.currentTimeMillis() + millis
                    val buf = ByteArray(4096)
                    while (System.currentTimeMillis() < until) {
                        val p = DatagramPacket(buf, buf.size)
                        val text = try {
                            s.receive(p)
                            String(p.data, 0, p.length, Charsets.UTF_8)
                        } catch (e: Exception) { continue }
                        if (!text.startsWith("HTTP/1.1 200", true)) continue
                        Regex("""(?im)^LOCATION:\s*(.+?)\s*$""").find(text)?.groupValues?.get(1)?.let { locations += it }
                    }
                }
            }
        } finally {
            runCatching { if (lock?.isHeld == true) lock.release() }
        }
        // Resolve each description.xml in parallel; skip Nova's own renderers and anything with no AVTransport.
        locations.map { loc -> async { describe(loc) } }.awaitAll().filterNotNull()
    }

    private fun describe(location: String): Renderer? {
        val xml = runCatching {
            http.newCall(Request.Builder().url(location).build()).execute().use { r -> if (!r.isSuccessful) "" else r.body?.string().orEmpty() }
        }.getOrDefault("")
        if (xml.isBlank() || xml.contains("Nova IPTV", true)) return null // blank, or our own TV renderer (already listed as a Nova device)
        val name = Regex("<friendlyName>(.*?)</friendlyName>", RegexOption.DOT_MATCHES_ALL).find(xml)?.groupValues?.get(1)?.let { unescape(it) }?.trim()
            ?.takeIf { it.isNotBlank() } ?: return null
        val block = Regex("""<service>(?:(?!</service>).)*?AVTransport:1(?:(?!</service>).)*?</service>""", RegexOption.DOT_MATCHES_ALL)
            .find(xml)?.value ?: return null
        val ctrl = Regex("<controlURL>(.*?)</controlURL>").find(block)?.groupValues?.get(1)?.let { unescape(it) } ?: return null
        val abs = runCatching { if (ctrl.startsWith("http", true)) ctrl else java.net.URI(location).resolve(ctrl).toString() }.getOrNull() ?: return null
        return Renderer(name, location, abs)
    }

    private fun unescape(s: String) = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")
    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    /** Calls an AVTransport action; the response body (even empty) on success, null on failure. */
    private fun soapCall(controlUrl: String, action: String, args: String): String? = runCatching {
        val body = "<?xml version=\"1.0\" encoding=\"utf-8\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>" +
            "<u:$action xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\"><InstanceID>0</InstanceID>$args</u:$action>" +
            "</s:Body></s:Envelope>"
        val req = Request.Builder().url(controlUrl)
            .addHeader("SOAPACTION", "\"urn:schemas-upnp-org:service:AVTransport:1#$action\"")
            .addHeader("Content-Type", "text/xml; charset=\"utf-8\"")
            .post(body.toRequestBody("text/xml; charset=\"utf-8\"".toMediaType()))
            .build()
        http.newCall(req).execute().use { r -> if (r.isSuccessful) r.body?.string().orEmpty() else null }
    }.getOrNull()

    private fun soap(controlUrl: String, action: String, args: String): Boolean = soapCall(controlUrl, action, args) != null

    /** "H:MM:SS(.mmm)" (UPnP's own time format) → milliseconds. */
    private fun parseTime(s: String): Long {
        val main = s.substringBefore('.')
        val parts = main.split(':').map { it.toLongOrNull() ?: 0L }
        return when (parts.size) {
            3 -> (parts[0] * 3600 + parts[1] * 60 + parts[2]) * 1000
            2 -> (parts[0] * 60 + parts[1]) * 1000
            else -> 0L
        }
    }

    private fun fmtTime(ms: Long): String {
        val t = (ms / 1000).coerceAtLeast(0)
        return "%d:%02d:%02d".format(t / 3600, t % 3600 / 60, t % 60)
    }

    /** What the renderer reports right now: position, duration, playing — null if it won't answer. */
    data class Position(val posMs: Long, val durMs: Long, val playing: Boolean)

    /** 📡 TV remote, from the notification: pause / resume / stop / seek ±, and the TV's own position — the
     * same standard AVTransport actions as [cast]'s Play/SetAVTransportURI, the other half of the same call. */
    suspend fun position(renderer: Renderer): Position? = withContext(Dispatchers.IO) {
        val posXml = soapCall(renderer.controlUrl, "GetPositionInfo", "") ?: return@withContext null
        val transXml = soapCall(renderer.controlUrl, "GetTransportInfo", "")
        val pos = Regex("<RelTime>(.*?)</RelTime>").find(posXml)?.groupValues?.get(1)?.let { parseTime(it) } ?: 0L
        val dur = Regex("<TrackDuration>(.*?)</TrackDuration>").find(posXml)?.groupValues?.get(1)?.let { parseTime(it) } ?: 0L
        val state = transXml?.let { Regex("<CurrentTransportState>(.*?)</CurrentTransportState>").find(it)?.groupValues?.get(1) }
        Position(pos, dur, state != "PAUSED_PLAYBACK")
    }

    suspend fun pause(renderer: Renderer): Boolean = withContext(Dispatchers.IO) { soap(renderer.controlUrl, "Pause", "") }
    suspend fun resume(renderer: Renderer): Boolean = withContext(Dispatchers.IO) { soap(renderer.controlUrl, "Play", "<Speed>1</Speed>") }
    suspend fun stop(renderer: Renderer): Boolean = withContext(Dispatchers.IO) { soap(renderer.controlUrl, "Stop", "") }

    /** Seeks by [deltaMs] from wherever it is now (reads the position first — AVTransport's own Seek takes an
     * absolute track position, not an offset, despite its REL_TIME unit name). */
    suspend fun seekBy(renderer: Renderer, deltaMs: Long): Boolean = withContext(Dispatchers.IO) {
        val p = position(renderer) ?: return@withContext false
        val target = (p.posMs + deltaMs).coerceIn(0, if (p.durMs > 0) p.durMs else Long.MAX_VALUE / 2)
        soap(renderer.controlUrl, "Seek", "<Unit>REL_TIME</Unit><Target>${fmtTime(target)}</Target>")
    }

    /** Sends [url] (already a plain address — wrap it through [CastRelay] first if it needs headers) and starts play. Null = ok, else what went wrong. */
    suspend fun cast(renderer: Renderer, url: String, title: String, live: Boolean): String? = withContext(Dispatchers.IO) {
        val mime = when (url.substringBefore('?').substringAfterLast('.', "").lowercase()) {
            "m3u8" -> "application/vnd.apple.mpegurl"; "mkv" -> "video/x-matroska"; "ts" -> "video/mp2t"; else -> "video/mp4"
        }
        val didlPlain = "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
            "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\"><item id=\"0\" parentID=\"0\" restricted=\"1\">" +
            "<dc:title>${esc(title)}</dc:title><upnp:class>object.item.videoItem</upnp:class>" +
            "<res protocolInfo=\"http-get:*:$mime:*\">${esc(url)}</res></item></DIDL-Lite>"
        val ok1 = soap(renderer.controlUrl, "SetAVTransportURI", "<CurrentURI>${esc(url)}</CurrentURI><CurrentURIMetaData>${esc(didlPlain)}</CurrentURIMetaData>")
        if (!ok1) return@withContext "“${renderer.name}” refused the link."
        val ok2 = soap(renderer.controlUrl, "Play", "<Speed>1</Speed>")
        if (!ok2) return@withContext "“${renderer.name}” accepted the link but wouldn't start playing."
        null
    }
}
