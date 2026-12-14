package com.nova.iptv.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * 🔎 Find my account: reads any pasted text (a link, a capture from Wireshark / PCAPdroid, a shared message), pulls out every
 * address and works out which Xtream accounts they contain: server + username + password. Nova then tests each one.
 *
 * Forms understood: host:port/user/pass/id · /live|movie|series|timeshift/user/pass/id.ext · get.php?username=&password= ·
 * player_api.php?username=&password= · and, last of all, "the account number is also the password" for servers seen without credentials.
 */
object AccountFinder {
    data class Candidate(val server: String, val user: String, val pass: String, val sample: String, val rank: Int)

    data class Result(val ok: Boolean, val text: String)

    private val urlRx = Regex("""https?://[^\s"'<>\\|]+""", RegexOption.IGNORE_CASE)
    private val numberRx = Regex("""(?<![\d.])\d{10,24}(?![\d.])""")
    private val keywords = setOf("live", "movie", "movies", "series", "timeshift", "streaming", "play", "hls", "vod", "radio")
    private const val MAX_TESTS = 8
    private val reqLineRx = Regex("""(?:GET|POST)\s+(\S+)\s+HTTP""", RegexOption.IGNORE_CASE)
    private val hostLineRx = Regex("""Host:\s*([^\s\r\n]+)""", RegexOption.IGNORE_CASE)

    private fun origin(u: okhttp3.HttpUrl): String {
        val port = if (u.port == 80 && u.scheme == "http" || u.port == 443 && u.scheme == "https") "" else ":${u.port}"
        return "${u.scheme}://${u.host}$port"
    }

    fun urls(text: String): List<String> =
        urlRx.findAll(text).map { it.value.trimEnd('.', ',', ';', ')', ']') }.distinct().toList()

    /** A pasted packet dump ("GET /path HTTP/1.1" + "Host: server") has no absolute URL; this rebuilds one per request so urls() can find it. */
    private fun withAbsoluteUrls(text: String): String {
        if (!text.contains("Host:", true)) return text
        val sb = StringBuilder(text)
        for (block in text.split(Regex("""(?=(?:GET|POST)\s+\S)"""))) {
            val path = reqLineRx.find(block)?.groupValues?.get(1) ?: continue
            if (path.startsWith("http", true)) continue
            val host = hostLineRx.find(block)?.groupValues?.get(1) ?: continue
            sb.append("\nhttp://").append(host).append(path)
        }
        return sb.toString()
    }

    /** Candidates in the order worth testing (clean stream addresses first, guesses last). */
    fun find(rawText: String): List<Candidate> {
        val text = withAbsoluteUrls(rawText)
        val found = LinkedHashMap<String, Candidate>()
        val bare = LinkedHashSet<String>()
        for (raw in urls(text)) {
            val url = raw.toHttpUrlOrNullCompat() ?: continue
            val o = origin(url)
            val qu = url.queryParameter("username")
            val qp = url.queryParameter("password")
            if (!qu.isNullOrBlank() && !qp.isNullOrBlank()) {
                found.putIfAbsent("$o|$qu|$qp", Candidate(o, qu, qp, raw, 0)); continue
            }
            var seg = url.pathSegments.filter { it.isNotEmpty() }
            if (seg.isNotEmpty() && seg[0].lowercase() in keywords) seg = seg.drop(1)
            val tokenised = url.queryParameter("token") != null || url.queryParameter("t") != null
            if (seg.size >= 3 && seg[0].length >= 3 && seg[1].length >= 3 && !seg[0].contains('.') ) {
                found.putIfAbsent("$o|${seg[0]}|${seg[1]}", Candidate(o, seg[0], seg[1], raw, if (tokenised) 2 else 1))
            } else bare += o
        }
        // The account number also used as password (only for servers seen without credentials).
        val credServers = found.values.map { it.server }.toSet()
        val numbers = numberRx.findAll(text).map { it.value }.distinct().take(3).toList()
        for (o in bare) if (o !in credServers) for (n in numbers)
            found.putIfAbsent("$o|$n|$n", Candidate(o, n, n, "$n as its own password on $o", 3))
        return found.values.sortedBy { it.rank }.take(MAX_TESTS)
    }

    private fun String.toHttpUrlOrNullCompat() = this.toHttpUrlOrNull()

    private fun account(c: Candidate) = Account(
        id = UUID.randomUUID().toString(),
        name = XtreamApi.normalizeServer(c.server).substringAfter("://").substringBefore('/').substringBefore(':'),
        server = XtreamApi.normalizeServer(c.server), username = c.user, password = c.pass,
    )

    /** Asks the server: ✓ Active (expiry, connections) or ✗ the reason. */
    suspend fun test(api: XtreamApi, c: Candidate): Result = withContext(Dispatchers.IO) {
        try {
            val i = api.authenticate(account(c))
            val exp = i.expDate?.let { SimpleDateFormat("MMM d yyyy", Locale.ENGLISH).format(Date(it * 1000)) } ?: "no expiry"
            val ok = i.status.equals("Active", true)
            Result(ok, (if (ok) "✓ Active" else "✗ ${i.status}") + " · expires $exp · connections ${i.activeConnections}/${i.maxConnections}")
        } catch (e: Exception) {
            Result(false, "✗ " + (e.message ?: "refused"))
        }
    }

    /** Saves a tested account (used by the share screen, which has no view-model). */
    fun save(app: com.nova.iptv.NovaApp, c: Candidate) {
        val acc = account(c)
        val st = app.storage
        val old = st.accounts.firstOrNull { it.server == acc.server && it.username == acc.username }
        val keep = old?.copy(password = acc.password) ?: acc
        st.accounts = st.accounts.filterNot { it.id == keep.id } + keep
    }
}
