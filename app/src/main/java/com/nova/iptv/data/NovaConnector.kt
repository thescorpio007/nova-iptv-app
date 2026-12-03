package com.nova.iptv.data

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Base64
import com.nova.iptv.NovaApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * 🔌 Nova connector: links this Nova to a private GitHub relay (the same one Nova Enhance uses) so Claude can read Nova's
 * records and run a few fixed tests. Off until switched on.
 *
 * Relay layout (everything of Nova IPTV lives under iptv/, Nova Enhance's own folders are never touched):
 *   iptv/<device>/status.md, report.txt, record.log   — uploaded by this app (links, passwords and account names removed)
 *   iptv/requests/<id>.json                           — written by Claude: {"cmd":"report|play|devices","channel","seconds","device"} or {"tool":"play","args":{"channel","seconds"}}
 *   iptv/responses/<id>.md                            — written by this app after the test (the request file is then deleted, like Nova Glucose)
 *
 * Safety: only the three commands above exist. Each request is shown to the user first (Accept / Decline, no answer = decline).
 * Requests are read only while Nova is open on screen. The key is stored on this device only.
 */
object NovaConnector {
    const val REPO_DEFAULT = "thescorpio007/nova-test-relay"
    private const val TAG = "NovaTest"
    private const val ASK_SECONDS = 60

    class Status(
        val light: String,        // "off" | "green" | "yellow" | "red"
        val line: String,
        val waiting: String?,     // a request waiting for the user's answer
    )
    val status = MutableStateFlow(Status("off", "Off", null))

    class Ask(val id: String, val title: String, val detail: String) {
        val answer = CompletableFuture<Boolean>()
    }
    val asking = MutableStateFlow<Ask?>(null)

    private lateinit var app: Application
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http by lazy { OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build() }
    private val prefs get() = app.getSharedPreferences("connector", Context.MODE_PRIVATE)
    @Volatile private var started = 0
    @Volatile private var lastProblemUpload = 0L
    @Volatile private var busy = false
    private val clock = SimpleDateFormat("dd/MM HH:mm", Locale.US)

    // ------------------------------------------------------------------ settings
    var enabled: Boolean get() = prefs.getBoolean("on", false); set(v) { prefs.edit().putBoolean("on", v).apply(); refresh() }
    var autoUpload: Boolean get() = prefs.getBoolean("auto", true); set(v) = prefs.edit().putBoolean("auto", v).apply()
    var allowTests: Boolean get() = prefs.getBoolean("tests", true); set(v) { prefs.edit().putBoolean("tests", v).apply(); refresh() }
    var sendRecord: Boolean get() = prefs.getBoolean("s_record", true); set(v) = prefs.edit().putBoolean("s_record", v).apply()
    var sendReport: Boolean get() = prefs.getBoolean("s_report", true); set(v) = prefs.edit().putBoolean("s_report", v).apply()
    var sendHealth: Boolean get() = prefs.getBoolean("s_health", true); set(v) = prefs.edit().putBoolean("s_health", v).apply()
    var key: String get() = prefs.getString("key", "").orEmpty(); set(v) { prefs.edit().putString("key", v.trim()).apply(); refresh() }
    var repo: String get() = prefs.getString("repo", REPO_DEFAULT).orEmpty().ifBlank { REPO_DEFAULT }; set(v) = prefs.edit().putString("repo", v.trim()).apply()
    /** 🔓 Claude access: while it is on (24 h, then it switches itself off) requests are read quickly. Off = every request is ignored. */
    private var accessUntil: Long get() = prefs.getLong("access_until", 0); set(v) { prefs.edit().putLong("access_until", v).apply(); refresh() }
    fun accessLeftMs(): Long = if (!enabled) 0 else (accessUntil - System.currentTimeMillis()).coerceAtLeast(0)
    fun accessOn(): Boolean = accessLeftMs() > 0
    fun setAccess(on: Boolean) { accessUntil = if (on) System.currentTimeMillis() + 24 * 3_600_000L else 0L }
    private var lastUpload: Long get() = prefs.getLong("last_up", 0); set(v) = prefs.edit().putLong("last_up", v).apply()
    private var lastPoll: Long get() = prefs.getLong("last_poll", 0); set(v) = prefs.edit().putLong("last_poll", v).apply()
    private var lastError: String get() = prefs.getString("err", "").orEmpty(); set(v) = prefs.edit().putString("err", v).apply()
    private var lastRequest: String get() = prefs.getString("last_req", "").orEmpty(); set(v) = prefs.edit().putString("last_req", v).apply()
    private fun handled(): MutableSet<String> = prefs.getStringSet("handled", emptySet())!!.toMutableSet()
    private fun markHandled(id: String) { prefs.edit().putStringSet("handled", (handled() + id).toList().takeLast(200).toSet()).apply() }

    fun device(): String = LocalShare.deviceName(app).lowercase(Locale.US).replace(Regex("[^a-z0-9]+"), "-").trim('-').ifBlank { "device" }

    // ------------------------------------------------------------------ start
    fun init(a: Application) {
        if (::app.isInitialized) return
        app = a
        a.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) { started++ }
            override fun onActivityStopped(activity: Activity) { started = (started - 1).coerceAtLeast(0) }
            override fun onActivityCreated(activity: Activity, s: Bundle?) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
        refresh()
        // Hourly upload (while Nova runs) and a request check every minute while Nova is on screen.
        scope.launch {
            var tick = 0
            while (true) {
                delay(15_000)
                tick++
                runCatching {
                    if (enabled && key.isNotBlank()) {
                        // Access on: look for requests every 15 s while Nova is on screen. Off: nothing is read.
                        if (allowTests && accessOn() && started > 0) poll()
                        if (accessUntil > 0 && !accessOn()) { accessUntil = 0 }  // 24 h over: switch off
                        if (tick % 4 == 0 && autoUpload && (System.currentTimeMillis() - lastUpload > 3_600_000L)) upload("hourly")
                    }
                }
            }
        }
    }

    /** Called when the record gets a problem line: uploads (at most once every 10 minutes). */
    fun problem() {
        if (!::app.isInitialized || !enabled || !autoUpload || key.isBlank()) return
        val now = System.currentTimeMillis()
        if (now - lastProblemUpload < 600_000L) return
        lastProblemUpload = now
        scope.launch { delay(15_000); runCatching { upload("problem") } }
    }

    fun refresh(extraLine: String? = null) {
        val t = System.currentTimeMillis()
        status.value = when {
            !enabled -> Status("off", "Off — nothing is sent", null)
            key.isBlank() -> Status("yellow", "On — paste the relay key to connect", null)
            lastError.isNotBlank() -> Status("red", "Problem: $lastError", null)
            else -> Status(
                "green",
                (extraLine ?: ("Connected · last upload " + (if (lastUpload > 0) clock.format(Date(lastUpload)) else "none yet") +
                    (if (lastRequest.isNotBlank()) " · last request $lastRequest" else "") +
                    (if (accessOn()) " · 🔓 access on" else " · 🔒 access off"))),
                null,
            )
        }
        if (t < 0) return
    }

    // ------------------------------------------------------------------ GitHub
    private fun api(path: String) = "https://api.github.com/repos/${repo}/contents/$path"
    private fun req(url: String) = Request.Builder().url(url)
        .header("Authorization", "Bearer $key").header("Accept", "application/vnd.github+json")
        .header("X-GitHub-Api-Version", "2022-11-28").header("User-Agent", "NovaIPTV-connector")

    private fun getJson(path: String): Pair<Int, String> = http.newCall(req(api(path)).build()).execute().use { it.code to it.body?.string().orEmpty() }

    private fun put(path: String, text: String, message: String) {
        val (code, body) = getJson(path)
        val sha = if (code == 200) runCatching { JSONObject(body).optString("sha") }.getOrNull().orEmpty() else ""
        val o = JSONObject().put("message", message).put("content", Base64.encodeToString(text.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
        if (sha.isNotBlank()) o.put("sha", sha)
        http.newCall(req(api(path)).put(o.toString().toRequestBody("application/json".toMediaType())).build()).execute().use { r ->
            if (r.code !in 200..201) throw RuntimeException("GitHub answered ${r.code}" + if (r.code == 401 || r.code == 403 || r.code == 404) " — check the key and its access to the relay" else "")
        }
    }

    // ------------------------------------------------------------------ cleaning
    /** Removes everything private: web addresses, passwords, account user names and account names. */
    fun clean(text: String): String {
        var t = text
        runCatching {
            val accs = (app as NovaApp).storage.accounts
            accs.forEachIndexed { i, a ->
                for ((v, label) in listOf(a.password to "<password>", a.username to "<user>", a.name to "<account ${i + 1}>")) {
                    if (v.length >= 3) t = t.replace(v, label, ignoreCase = false)
                }
                runCatching { android.net.Uri.parse(a.server).host }.getOrNull()?.takeIf { it.length >= 4 }?.let { h -> t = t.replace(h, "<server ${i + 1}>") }
            }
        }
        t = t.replace(Regex("https?://[^\\s\"'<>)]+", RegexOption.IGNORE_CASE), "<link>")
        t = t.replace(Regex("nova-dl://\\S+"), "<link>")
        t = t.replace(Regex("(?i)(password|passwd|pwd|pass|username|user|token|key)=[^&\\s]+"), "$1=<hidden>")
        t = t.replace(Regex("\\b(?:\\d{1,3}\\.){3}\\d{1,3}\\b"), "<ip>")
        return t
    }

    // ------------------------------------------------------------------ upload
    private fun tail(f: File, max: Int): String = runCatching {
        RandomAccessFile(f, "r").use { r ->
            val n = r.length()
            val from = (n - max).coerceAtLeast(0)
            r.seek(from)
            val b = ByteArray((n - from).toInt()); r.readFully(b)
            var s = String(b, Charsets.UTF_8)
            if (from > 0) s = s.substringAfter('\n', s)
            s
        }
    }.getOrDefault("")

    private fun recordFiles(): List<File> {
        val dir = NovaRecord.folderOrNull() ?: return emptyList()
        return dir.listFiles { f -> f.name.startsWith("nova-") && f.name.endsWith(".log") }?.sortedBy { it.name }.orEmpty()
    }

    /** Sends the cleaned records now. Returns "" when done, else what went wrong. */
    suspend fun upload(why: String): String = withContext(Dispatchers.IO) {
        if (!enabled || key.isBlank()) return@withContext "The connector is off or has no key."
        if (busy) return@withContext "Already sending."
        busy = true
        try {
            val d = device()
            val st = (app as NovaApp).storage
            val version = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull()
            val head = "# Nova IPTV · $d\n\n- sent: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())} (device time) · reason: $why\n" +
                "- Nova $version · ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}\n- accounts: ${st.accounts.size}\n"
            put("iptv/$d/status.md", clean(head), "Nova IPTV $d status ($why)")
            if (sendRecord) {
                val files = recordFiles().takeLast(2)
                val text = files.joinToString("\n") { f -> "=== ${f.name} ===\n" + tail(f, if (f == files.last()) 400_000 else 150_000) }
                if (text.isNotBlank()) put("iptv/$d/record.log", clean(text), "Nova IPTV $d record ($why)")
            }
            if (sendReport) {
                // The last "problem" files (crash / not-responding traces) so the cause of a freeze can be read.
                val probs = runCatching {
                    File(Folders.keepDir(app, "Logs").path).listFiles { f -> f.name.startsWith("problem-") && f.name.endsWith(".txt") }
                        ?.sortedByDescending { it.name }?.take(3).orEmpty()
                }.getOrDefault(emptyList())
                if (probs.isNotEmpty()) put("iptv/$d/problems.txt", clean(probs.joinToString("\n\n") { "=== ${it.name} ===\n" + it.readText().take(8000) }), "Nova IPTV $d problems ($why)")
                val settings = "accounts ${st.accounts.size} · watchdog ${if (st.watchdog) st.watchdogMode else "off"} · live format ${st.liveFormat}"
                val rep = PlaybackLog.report(app, 3, settings, if (sendHealth) st.healthLog else emptyList())
                put("iptv/$d/report.txt", clean(rep), "Nova IPTV $d playback report ($why)")
            } else if (sendHealth) {
                put("iptv/$d/health.txt", clean(st.healthLog.joinToString("\n")), "Nova IPTV $d health log ($why)")
            }
            lastUpload = System.currentTimeMillis(); lastError = ""
            refresh()
            ""
        } catch (e: Exception) {
            lastError = e.message ?: "upload failed"; refresh()
            lastError
        } finally { busy = false }
    }

    // ------------------------------------------------------------------ requests from Claude
    class Request1(val id: String, val cmd: String, val channel: String, val seconds: Int, val account: Int = 0)

    private suspend fun poll() = withContext(Dispatchers.IO) {
        try {
            val (c, body) = getJson("iptv/requests")
            lastPoll = System.currentTimeMillis()
            if (c == 404) { lastError = ""; refresh(); return@withContext }
            if (c != 200) { lastError = "GitHub answered $c — check the key"; refresh(); return@withContext }
            lastError = ""
            val arr = JSONArray(body)
            val done = handled()
            val d = device()
            for (i in 0 until arr.length()) {
                val f = arr.getJSONObject(i)
                val name = f.optString("name")
                if (!name.endsWith(".json")) continue
                val id = name.removeSuffix(".json")
                if (id in done) continue
                val (fc, fb) = getJson("iptv/requests/$name")
                if (fc != 200) continue
                val o = runCatching {
                    val raw = Base64.decode(JSONObject(fb).optString("content").replace("\n", ""), Base64.DEFAULT)
                    JSONObject(String(raw, Charsets.UTF_8))
                }.getOrNull()
                if (o == null) { markHandled(id); continue }
                val target = o.optString("device").lowercase(Locale.US)
                if (target.isNotBlank() && target != d) continue
                val args = o.optJSONObject("args") ?: JSONObject()
                val cmd = o.optString("cmd").ifBlank { o.optString("tool") }
                if (cmd !in setOf("report", "play", "devices")) { markHandled(id); writeResult(id, "❌ Not allowed: “${cmd.take(30)}”. Only report, play and devices exist."); finish(name, f.optString("sha")); continue }
                markHandled(id)
                val ch = o.optString("channel").ifBlank { args.optString("channel") }.take(60)
                val secs = if (o.has("seconds")) o.optInt("seconds", 60) else args.optInt("seconds", 60)
                val acc = if (o.has("account")) o.optInt("account", 0) else args.optInt("account", 0)
                handle(Request1(id, cmd, ch, secs.coerceIn(15, 300), acc.coerceIn(0, 20)))
                finish(name, f.optString("sha"))
            }
            refresh()
        } catch (e: Exception) {
            lastError = e.message ?: "no connection"; refresh()
        }
    }

    /** Like Nova Glucose: once answered, the request file is deleted from the relay. */
    private fun finish(name: String, sha: String) {
        if (sha.isBlank()) return
        runCatching {
            val o = JSONObject().put("message", "done ${name.removeSuffix(".json")}").put("sha", sha)
            http.newCall(req(api("iptv/requests/$name")).method("DELETE", o.toString().toRequestBody("application/json".toMediaType())).build()).execute().close()
        }
    }

    private fun writeResult(id: String, text: String) {
        runCatching { put("iptv/responses/$id.md", clean("# Result · $id · ${device()}\n\n$text\n"), "Nova IPTV result $id") }
    }

    private suspend fun handle(r: Request1) {
        val what = when (r.cmd) {
            "report" -> "Send the records to Claude now"
            "play" -> "Play “${r.channel}”" + (if (r.account > 0) " on account ${r.account}" else "") + " for ${r.seconds} s and report how it went"
            else -> "Check which paired Nova devices answer on this network"
        }
        if (r.cmd == "report" && accessOn()) {
            // Access is on: reading the records needs no box — only a notice on the screen.
            lastRequest = clock.format(Date()) + " (report)"
            runCatching { android.os.Handler(android.os.Looper.getMainLooper()).post { android.widget.Toast.makeText(app, "🔌 Claude is reading the records (access on)", android.widget.Toast.LENGTH_LONG).show() } }
            val res = upload("asked by Claude (access on)")
            writeResult(r.id, if (res.isEmpty()) "✔ Records uploaded to iptv/${device()}/ (access was on, so no box was shown; a notice was)." else "⚠ $res")
            refresh()
            return
        }
        val ask = Ask(r.id, "Claude asks for a test", what)
        asking.value = ask
        status.value = Status("yellow", "Waiting for your answer: $what", what)
        runCatching {
            app.startActivity(Intent(app, com.nova.iptv.ui.ConnectorAskActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        val yes = withTimeoutOrNull(ASK_SECONDS * 1000L) { withContext(Dispatchers.IO) { ask.answer.get() } } ?: false
        asking.value = null
        lastRequest = clock.format(Date()) + " (" + r.cmd + ")"
        if (!yes) { writeResult(r.id, "✖ The user declined (or did not answer within $ASK_SECONDS s). Nothing was run."); refresh(); return }
        val text = when (r.cmd) {
            "report" -> upload("asked by Claude").let { if (it.isEmpty()) "✔ Records uploaded to iptv/${device()}/." else "⚠ $it" }
            "play" -> playTest(r)
            else -> devicesTest()
        }
        writeResult(r.id, text)
        refresh()
    }

    private suspend fun devicesTest(): String {
        val tvs = runCatching { Cast.findTvs(app) }.getOrDefault(emptyList())
        val paired = Cast.pairedDevices()
        val sb = StringBuilder("Nova devices seen on this network: ${tvs.size}\n\n")
        tvs.forEach { tv ->
            val ok = runCatching { Cast.status(tv) != null }.getOrDefault(false)
            sb.appendLine("- ${tv.name} (${if (tv.isTv) "TV box" else "phone/tablet"}) · ${if (tv.paired) "paired" else "not paired"} · ${if (ok) "answers ✔" else "does not answer ✖"} · receiving ${if (tv.receiving) "on" else "off"}")
        }
        val seen = tvs.map { it.id }.toSet()
        paired.filter { it.first !in seen }.forEach { sb.appendLine("- ${it.second} · paired but NOT seen on this network") }
        if (paired.isEmpty()) sb.appendLine("No device is paired with this one.")
        return sb.toString()
    }

    private suspend fun playTest(r: Request1): String {
        val a = app as NovaApp
        if (r.channel.isBlank()) return "⚠ No channel name in the request."
        val item = withContext(Dispatchers.IO) { runCatching { com.nova.iptv.player.LiveCatalog.findByName(a, r.channel, r.account) }.getOrNull() }
            ?: return "⚠ No live channel matching “${r.channel}” was found: ${com.nova.iptv.player.LiveCatalog.findInfo}."
        val startedAt = System.currentTimeMillis()
        val o = JSONObject().put("url", item.url).put("title", item.title).put("live", true).put("id", item.saved.id).put("acc", item.saved.accountId)
        Cast.playHere(o, "Nova connector")
        val samples = StringBuilder()
        var waited = 0
        var gone = 0
        var closedAt = -1
        while (waited < r.seconds) {
            delay(5000); waited += 5
            val n = Cast.now
            if (n == null) { gone++; if (gone >= 2 && closedAt < 0) { closedAt = waited - 5; break } } else gone = 0
            if (waited % 15 == 0 || waited == 5) samples.appendLine("- ${waited} s: " + (if (n == null) "player not reporting" else "${if (n.playing) "playing" else "paused/loading"} · position ${n.pos / 1000} s"))
        }
        if (closedAt >= 0) samples.appendLine("⚠ The player closed after about $closedAt s, before the ${r.seconds} s ended (closed from the screen, or an error ended it).")
        Cast.commands.tryEmit("stop")
        delay(3000)
        val lines = NovaRecord.since(startedAt)
        return "▶ Played “${item.title}” (account ${a.storage.accounts.indexOfFirst { it.id == item.saved.accountId } + 1}) for ${if (closedAt >= 0) "$closedAt" else "${r.seconds}"} s (started by the connector; closed afterwards).\n\n" +
            "**Samples**\n$samples\n**Record during the test**\n```\n" + lines.take(120).joinToString("\n") + "\n```"
    }
}
