package com.nova.iptv.ui

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nova.iptv.data.Cast
import com.nova.iptv.data.CastRelay
import com.nova.iptv.data.GoogleCast
import com.nova.iptv.data.SavedItem
import com.nova.iptv.data.UpnpCast
import com.nova.iptv.player.PlayItem
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private fun clock(ms: Long): String {
    val t = (ms / 1000).coerceAtLeast(0)
    return if (t >= 3600) "%d:%02d:%02d".format(t / 3600, t % 3600 / 60, t % 60) else "%d:%02d".format(t / 60, t % 60)
}

/**
 * Phone: 📺 Play on TV. Finds the Nova TVs on the Wi-Fi, pairs the first time (code shown on the TV),
 * sends the video, then works as a small remote (⏸ / ±30 s / ■ Stop).
 * Opened with "pick" = true: first choose a video stored on the phone.
 */
class CastSendActivity : ComponentActivity() {
    private var picked by mutableStateOf<PlayItem?>(null)

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) { finish(); return@registerForActivityResult }
        runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        val name = runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull() ?: "Video"
        picked = PlayItem(SavedItem("file", uri.toString(), name.substringBeforeLast('.').ifBlank { name }), uri.toString(), isLive = false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pick = intent?.getBooleanExtra(EXTRA_PICK, false) == true
        if (pick && savedInstanceState == null) picker.launch(arrayOf("video/*"))
        else picked = Cast.pending
        setContent {
            NovaTheme {
                Box(Modifier.fillMaxSize().background(Color(0xCC000000)), contentAlignment = Alignment.Center) {
                    val item = picked
                    if (item == null) {
                        if (!pick) LaunchedEffect(Unit) { finish() }
                    } else {
                        CastPanel(item, if (pick) 0 else Cast.pendingPos, if (pick) null else Cast.onSent) { finish() }
                    }
                }
            }
        }
    }

    companion object {
        const val EXTRA_PICK = "pick"
        fun pickVideo(context: Context) = context.startActivity(Intent(context, CastSendActivity::class.java).putExtra(EXTRA_PICK, true))
    }
}

@Composable
private fun CastPanel(item: PlayItem, positionMs: Long, onSent: ((Boolean) -> Unit)?, onClose: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var tvs by remember { mutableStateOf<List<Cast.Tv>?>(null) }
    var upnpTvs by remember { mutableStateOf<List<UpnpCast.Renderer>?>(null) }
    var castTvs by remember { mutableStateOf<List<GoogleCast.Device>?>(null) }
    var otherBusy by remember { mutableStateOf<String?>(null) }
    // 📶 The name last cast to (DLNA/Chromecast), kept after it starts so the speed line below can keep showing
    // it — the cast itself keeps running in the background regardless of this popup or this phone's own player.
    var otherActive by remember { mutableStateOf<String?>(null) }
    var otherUpSpeed by remember { mutableStateOf(-1L) }
    var round by remember { mutableIntStateOf(0) }
    var pairing by remember { mutableStateOf<Cast.Tv?>(null) }
    var code by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var playingOn by remember { mutableStateOf<Cast.Tv?>(null) }
    var hiddenNote by remember { mutableStateOf(false) }
    var continueAt by remember { mutableStateOf(true) }
    var stopPhone by remember { mutableStateOf(true) }
    // 🛡 Nothing ever starts on a single tap: tapping any device row (Nova or Other TV) only asks to confirm first.
    var confirmLabel by remember { mutableStateOf<String?>(null) }
    var confirmAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    // What the other device should do (the sender decides; the receiver only accepts): play / play_dl / download.
    var action by remember { mutableStateOf("play") }
    var waitingFor by remember { mutableStateOf<String?>(null) }
    val canChoose = !item.isLive && !item.isLocal
    // A film downloading (or downloaded) on this device: it can be streamed from here, or only its link is sent.
    val dl = remember(item) {
        item.downloadId?.takeIf { item.url.startsWith("nova-dl://") }
            ?.let { com.nova.iptv.download.DownloadCenter.get(it) }?.takeIf { it.kind != "livebuffer" }
    }
    val canStream = dl != null
    var source by remember { mutableStateOf(if (dl != null) "stream" else "link") }
    fun effAction() = if (!canChoose) "play" else if (canStream && source == "stream") "play" else action

    fun send(tv: Cast.Tv) {
        if (busy) return
        busy = true; message = null; waitingFor = tv.name
        scope.launch {
            val (payload, problem) = Cast.payload(item, if (continueAt) positionMs else 0, effAction(), source)
            if (payload == null) { busy = false; waitingFor = null; message = problem; return@launch }
            val r = Cast.play(tv, payload)
            waitingFor = null
            when (r) {
                "ok", "ok-hidden" -> {
                    if (payload.optBoolean("stream")) CastService.start(context, CastService.Active.Nova(tv), item.title, item.isLive)
                    hiddenNote = r == "ok-hidden"
                    playingOn = tv
                    if (effAction() != "download") onSent?.invoke(stopPhone)
                }
                "pair" -> {
                    val err = Cast.askPair(tv)
                    if (err == null) { pairing = tv; code = "" } else message = err
                }
                else -> message = r
            }
            busy = false
        }
    }

    // 📺 Any TV on the Wi-Fi, not only other Nova devices: DLNA/UPnP renderers and Chromecast devices, searched
    // alongside the Nova search so the whole list is ready at about the same time. A live channel is fed from
    // Nova's own saved buffer and a film/series not yet on the phone from Nova's own download — see
    // CastRelay.wrapForOtherTv — so a brief provider hiccup never reaches the TV directly. CastService (below)
    // is started alongside it: the same foreground-service + Wi-Fi lock + wake lock already used for Nova-to-Nova
    // streaming, so the phone's own small server answering the TV isn't frozen or throttled once the screen
    // locks or Nova goes to the background — it self-stops after the TV stops reading for 20 minutes.
    fun castToOther(label: String, continuousLive: Boolean, active: CastService.Active, perform: suspend (String) -> String?) {
        if (otherBusy != null) return
        otherBusy = label; message = null
        if ((context.applicationContext as com.nova.iptv.NovaApp).storage.castKeepAwake) CastService.start(context, active, item.title, item.isLive)
        scope.launch {
            val (url, err) = CastRelay.wrapForOtherTv(context, item, continuousLive)
            if (url == null) { otherBusy = null; message = err; return@launch }
            val r = perform(url)
            otherBusy = null
            if (r == null) otherActive = label
            message = r ?: "▶ Sent to $label."
        }
    }
    // 📶 This phone's upload speed while something is actively being cast to an Other TV (same reading used for
    // the Nova-to-Nova speed line below) — keeps updating even after this popup would otherwise sit idle.
    LaunchedEffect(otherActive) {
        if (otherActive == null) { otherUpSpeed = -1L; return@LaunchedEffect }
        while (otherActive != null) {
            com.nova.iptv.data.NetMeter.speeds()?.let { (_, up) -> otherUpSpeed = up }
            delay(2000)
        }
    }
    LaunchedEffect(round) {
        tvs = null; upnpTvs = null; castTvs = null
        coroutineScope {
            launch { tvs = Cast.findTvs(context) }
            launch { upnpTvs = runCatching { UpnpCast.discover(context) }.getOrDefault(emptyList()) }
            launch { castTvs = runCatching { GoogleCast.discover(context) }.getOrDefault(emptyList()) }
        }
    }

    Panel {
        val on = playingOn
        when {
            on != null -> RemotePanel(item, on, hiddenNote, effAction(), onClose,
                canRetryStream = canStream && source == "link",
                onRetryStream = { source = "stream"; action = "play"; playingOn = null; send(on) })
            pairing != null -> {
                val tv = pairing!!
                Text("🔐 Pair with ${tv.name}", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = GREEN)
                Text("The other device now shows a 4-digit code. Type it here. You only do this once; after it each device can send to the other (links are sent encrypted, and every item still asks first on the receiving device).", fontSize = 13.sp, color = Color(0xFF9FB3E0))
                TvTextField(
                    code, { v -> code = v.filter { it.isDigit() }.take(4) },
                    label = { Text("Code shown on the TV") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                message?.let { Text(it, color = Color(0xFFFFB4A8), fontSize = 13.sp) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f)) {
                        WideButton("Pair & send", primary = true) {
                            if (code.length != 4 || busy) return@WideButton
                            busy = true; message = null
                            scope.launch {
                                val err = Cast.confirmPair(tv, code)
                                busy = false
                                if (err != null) message = err
                                else { pairing = null; send(tv.copy()) }
                            }
                        }
                    }
                    Column(Modifier.weight(1f)) { WideButton("Cancel") { pairing = null } }
                }
            }
            confirmLabel != null -> {
                // 🛡 One tap on a row never starts anything by itself: this is the one extra step before it does.
                Text("📤 Cast to $confirmLabel?", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = GREEN)
                Text(item.title, fontSize = 14.sp, maxLines = 1)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f)) {
                        WideButton("Yes", primary = true) {
                            val a = confirmAction; confirmLabel = null; confirmAction = null; a?.invoke()
                        }
                    }
                    Column(Modifier.weight(1f)) { WideButton("No") { confirmLabel = null; confirmAction = null } }
                }
            }
            else -> {
                Text("📤 Send to a device", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = GREEN)
                Text(item.title, fontSize = 14.sp, maxLines = 1)
                Text("Only the link is sent — the video itself stays where it is.", fontSize = 12.sp, color = Color(0xFF9FB3E0))
                if (canStream && dl != null) {
                    Text(
                        if (dl.status == com.nova.iptv.data.DownloadStatus.DONE) "✔ Downloaded on this device"
                        else "⬇ Still downloading on this device" + (if (dl.totalBytes > 0) " · ${(dl.doneBytes * 100 / dl.totalBytes).coerceIn(0, 100)} %" else ""),
                        fontSize = 12.sp, color = Color(0xFF9FB3E0),
                    )
                    Text("How should it get there?", fontSize = 13.sp, color = Color(0xFF9FB3E0))
                    ChoiceLine("📡  Stream from this device", source == "stream") { source = "stream"; action = "play" }
                    Text("What is already downloaded plays there and keeps growing — works even when the link does not. This device must stay on, on the same Wi-Fi.", fontSize = 11.sp, color = Color(0xFF9FB3E0))
                    ChoiceLine("🔗  Send the link", source == "link") { source = "link" }
                    Text("Only the link is sent; the other device loads it itself (some links work only here).", fontSize = 11.sp, color = Color(0xFF9FB3E0))
                }
                Text("Nova devices on this Wi-Fi (found automatically):", fontSize = 13.sp, color = Color(0xFF9FB3E0))
                val list = tvs
                when {
                    list == null -> { LinearProgressIndicator(Modifier.fillMaxWidth()); Text("Looking…", fontSize = 13.sp) }
                    list.isEmpty() -> Text("No Nova found. Open Nova on the other device (same Wi-Fi), then search again.", fontSize = 14.sp)
                    else -> LazyColumn(Modifier.heightIn(max = 240.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(list, key = { it.id }) { tv ->
                            FocusBox(
                                onClick = { if (tv.receiving) { confirmLabel = tv.name; confirmAction = { send(tv) } } },
                                modifier = Modifier.fillMaxWidth(),
                            ) { f ->
                                Row(
                                    Modifier.fillMaxWidth()
                                        .background(if (f) Color.White else Color(0xFF1F3159), RoundedCornerShape(10.dp))
                                        .padding(horizontal = 14.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text((if (tv.isTv) "📺  " else "📱  ") + tv.name, color = if (f) Color(0xFF0D2236) else Color.White, fontWeight = FontWeight.Bold)
                                        Text(
                                            when { !tv.receiving -> "Receiving is off on it"; tv.paired -> "Paired ✓"; else -> "Not paired yet — a code will show on it" },
                                            fontSize = 12.sp, color = if (f) Color(0xFF33445A) else Color(0xFF9FB3E0),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                // 📺 Other TVs on this Wi-Fi: not Nova — DLNA/UPnP renderers, Chromecast devices, and a fallback
                // to Android's own screen-mirroring picker. These always just play (no pairing, no Accept box —
                // there's no Nova running on them to ask first), and there's no remote-control panel afterward.
                Text("📺 Other TVs on this Wi-Fi:", fontSize = 13.sp, color = Color(0xFF9FB3E0))
                val upnpList = upnpTvs
                val castList = castTvs
                if (upnpList == null || castList == null) {
                    Text("Looking…", fontSize = 13.sp, color = Color(0xFF9FB3E0))
                } else if (upnpList.isEmpty() && castList.isEmpty()) {
                    Text("None found yet.", fontSize = 13.sp, color = Color(0xFF9FB3E0))
                } else {
                    LazyColumn(Modifier.heightIn(max = 180.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(upnpList, key = { "u:" + it.controlUrl }) { r ->
                            OtherTvRow("📡  " + r.name, "DLNA", otherBusy == r.name) {
                                confirmLabel = r.name
                                confirmAction = { castToOther(r.name, continuousLive = true, CastService.Active.Dlna(r)) { url -> UpnpCast.cast(r, url, item.title, item.isLive) } }
                            }
                        }
                        items(castList, key = { "c:" + it.id }) { d ->
                            OtherTvRow("📡  " + d.name, "Chromecast", otherBusy == d.name) {
                                confirmLabel = d.name
                                confirmAction = { castToOther(d.name, continuousLive = false, CastService.Active.Chromecast) { url -> GoogleCast.cast(context, d, url, item.title, item.isLive) } }
                            }
                        }
                    }
                }
                FocusBox(onClick = { runCatching { context.startActivity(Intent(Settings.ACTION_CAST_SETTINGS)) } }, modifier = Modifier.fillMaxWidth()) { f ->
                    Text(
                        "🖥  Mirror my screen instead (Android's own Cast picker)",
                        modifier = Modifier.fillMaxWidth().background(if (f) Color.White else Color(0xFF1F3159), RoundedCornerShape(10.dp)).padding(horizontal = 14.dp, vertical = 10.dp),
                        color = if (f) Color(0xFF0D2236) else Color.White, fontSize = 13.sp,
                    )
                }
                Text("Whichever TV it is, it has no Nova of its own: it just plays, there's no \"Accept\" question and no remote-control panel afterward.", fontSize = 11.sp, color = Color(0xFF9FB3E0))
                if (canChoose) {
                    Text("What should it do there? (you decide)", fontSize = 13.sp, color = Color(0xFF9FB3E0))
                    ChoiceLine("▶  Play now", effAction() == "play") { action = "play" }
                    val linkOnly = canStream && source == "stream"
                    ChoiceLine("⬇▶  Download & play" + (if (linkOnly) " — needs “Send the link”" else ""), action == "play_dl" && !linkOnly, enabled = !linkOnly) { action = "play_dl" }
                    ChoiceLine("⬇  Download only" + (if (linkOnly) " — needs “Send the link”" else ""), action == "download" && !linkOnly, enabled = !linkOnly) { action = "download" }
                }
                if (!item.isLive && positionMs > 10_000 && (!canChoose || action != "download")) {
                    CheckLine("Continue at ${clock(positionMs)} there", continueAt) { continueAt = it }
                }
                if (onSent != null && (!canChoose || action != "download")) CheckLine("Stop playing on this device", stopPhone) { stopPhone = it }
                if (item.isLocal) Text("This video is on the phone: the phone streams it to the TV (keep it on this Wi-Fi).", fontSize = 12.sp, color = Color(0xFF9FB3E0))
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                waitingFor?.let { Text("Waiting for $it to accept… (about 5 s)", fontSize = 13.sp, color = Color(0xFFFFD27A)) }
                message?.let { Text(it, color = Color(0xFFFFB4A8), fontSize = 13.sp) }
                // 📶 Live while an Other-TV cast is running — same reading the paired-device screen shows, so it
                // keeps updating here too for as long as this phone is actually sending something to a TV.
                if (otherActive != null && otherUpSpeed >= 0) {
                    val slow = com.nova.iptv.data.NetMeter.LOW
                    val low = otherUpSpeed < slow
                    Text(
                        "⬆ This phone → $otherActive: ${com.nova.iptv.data.NetMeter.mb(otherUpSpeed)}" + (if (low) " — slow, the picture may stop" else ""),
                        fontSize = 13.sp, color = if (low) Color(0xFFFFB86B) else Color(0xFF9FB3E0),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f)) {
                        WideButton("⟳ Search again") { round++ }
                    }
                    // "Done" never stops a cast already sent — it only closes this screen; the TV keeps playing
                    // from Nova's own buffer/download in the background regardless of what happens on this phone.
                    Column(Modifier.weight(1f)) { WideButton("Done") { onClose() } }
                    Column(Modifier.weight(1f)) { WideButton("Cancel") { onClose() } }
                }
            }
        }
    }
}

@Composable
private fun OtherTvRow(name: String, kind: String, busy: Boolean, onClick: () -> Unit) {
    FocusBox(onClick = { if (!busy) onClick() }, modifier = Modifier.fillMaxWidth()) { f ->
        Row(
            Modifier.fillMaxWidth().background(if (f) Color.White else Color(0xFF1F3159), RoundedCornerShape(10.dp))
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(name, color = if (f) Color(0xFF0D2236) else Color.White, fontWeight = FontWeight.Bold, maxLines = 1)
                Text(if (busy) "Sending…" else kind, fontSize = 12.sp, color = if (f) Color(0xFF33445A) else Color(0xFF9FB3E0))
            }
            if (busy) LinearProgressIndicator(Modifier.weight(0.4f))
        }
    }
}

@Composable
private fun ChoiceLine(label: String, selected: Boolean, enabled: Boolean = true, onPick: () -> Unit) {
    FocusBox(onClick = { if (enabled) onPick() }, modifier = Modifier.fillMaxWidth()) { f ->
        Text(
            (if (selected) "◉  " else "○  ") + label,
            modifier = Modifier.fillMaxWidth().background(if (f) Color(0x33FFFFFF) else Color.Transparent, RoundedCornerShape(8.dp)).padding(6.dp),
            fontSize = 15.sp, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            color = if (!enabled) Color(0xFF6D7BA3) else if (selected) GREEN else Color.White,
        )
    }
}

@Composable
private fun CheckLine(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    FocusBox(onClick = { onChange(!checked) }, modifier = Modifier.fillMaxWidth()) { f ->
        Text(
            (if (checked) "☑  " else "☐  ") + label,
            modifier = Modifier.fillMaxWidth().background(if (f) Color(0x33FFFFFF) else Color.Transparent, RoundedCornerShape(8.dp)).padding(6.dp),
            fontSize = 14.sp,
        )
    }
}

/** The phone as a remote while the TV plays: position, ⏸, −30 s, +30 s, ■ Stop. */
@Composable
private fun RemotePanel(
    item: PlayItem, tv: Cast.Tv, hiddenNote: Boolean, action: String, onClose: () -> Unit,
    canRetryStream: Boolean = false, onRetryStream: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    var pos by remember { mutableStateOf(0L) }
    var dur by remember { mutableStateOf(0L) }
    var playing by remember { mutableStateOf(true) }
    var ended by remember { mutableStateOf(false) }
    var dl by remember { mutableStateOf(-1) }
    var failed by remember { mutableStateOf<String?>(null) }
    // Speeds in bytes/s (-1 = unknown): this phone down / up, and what the TV receives.
    var phoneDown by remember { mutableStateOf(-1L) }
    var phoneUp by remember { mutableStateOf(-1L) }
    var tvRx by remember { mutableStateOf(-1L) }
    val downloadOnly = action == "download"
    val streaming by Cast.streaming.collectAsStateWithLifecycle()
    LaunchedEffect(tv.id) {
        var idle = 0
        while (true) {
            val s = Cast.status(tv)
            if (s != null && s.has("dl")) dl = s.optInt("dl", -1)
            com.nova.iptv.data.NetMeter.speeds()?.let { (dn, upv) -> phoneDown = dn; phoneUp = upv }
            tvRx = if (s != null && s.has("rx")) s.optLong("rx", -1L) else -1L
            failed = if (s != null && s.has("error")) s.optString("error").ifBlank { "could not open it" } else null
            if (s != null && !s.optBoolean("idle")) {
                idle = 0
                pos = s.optLong("pos"); dur = s.optLong("dur"); playing = s.optBoolean("playing", true)
            } else if (s != null && !downloadOnly && ++idle >= 3) ended = true
            delay(2000)
        }
    }
    fun cmd(c: String) { scope.launch { Cast.control(tv, c) } }
    Text(if (downloadOnly) "✔ ${tv.name} accepted — downloading" else "📡 Playing on ${tv.name}", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = GREEN)
    Text(item.title, fontSize = 14.sp, maxLines = 2)
    if (hiddenNote) Text("Nova couldn't come to the front on the TV: open Nova there (or allow it “Display over other apps” in the TV's settings).", fontSize = 12.sp, color = Color(0xFFFFD27A))
    // A plain web link the TV could not open: download it here and stream it to the TV while it downloads (once, by itself).
    val plainLink = !item.isLive && !item.isLocal && item.url.startsWith("http", true) && !downloadOnly
    var autoFallback by remember(tv.id) { mutableStateOf(false) }
    LaunchedEffect(failed) {
        if (failed != null && plainLink && !autoFallback) {
            autoFallback = true
            android.widget.Toast.makeText(context, "The TV could not open the link — downloading here and streaming it instead", android.widget.Toast.LENGTH_LONG).show()
            com.nova.iptv.ui.LinkActions.downloadAndStream(context, item.url, item.title)
            onClose()
        }
    }
    failed?.let { err ->
        Text("⚠ It did not play on ${tv.name}: $err", fontSize = 13.sp, color = Color(0xFFFFB4A8))
        if (canRetryStream) {
            Text("The link may only work on this device. Try again, streamed from this device?", fontSize = 12.sp, color = Color(0xFF9FB3E0))
            WideButton("📡 Stream from this device", primary = true, onClick = onRetryStream)
        }
    }
    if (ended && failed == null) Text("${tv.name} has stopped playing it.", fontSize = 13.sp, color = Color(0xFF9FB3E0))
    if (dl >= 0) {
        LinearProgressIndicator(progress = { dl / 100f }, modifier = Modifier.fillMaxWidth())
        Text("⬇ Downloading on ${tv.name}: $dl %", fontSize = 13.sp, color = Color(0xFF9FB3E0))
    }
    if (!item.isLive && dur > 0 && !downloadOnly) {
        LinearProgressIndicator(progress = { (pos.toFloat() / dur).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
        Text("${clock(pos)} / ${clock(dur)}", fontSize = 13.sp, color = Color(0xFF9FB3E0))
    }
    // 📶 Speeds, refreshed every 2 s: what this phone sends to the TV, what it downloads, what the TV receives.
    val slow = com.nova.iptv.data.NetMeter.LOW
    val orange = Color(0xFFFFB86B)
    val blue = Color(0xFF9FB3E0)
    if (streaming && phoneUp >= 0) {
        val low = playing && !downloadOnly && phoneUp < slow
        Text("⬆ This phone → ${tv.name}: ${com.nova.iptv.data.NetMeter.mb(phoneUp)}" + (if (low) " — slow, the picture may stop" else ""), fontSize = 13.sp, color = if (low) orange else blue)
    }
    if (phoneDown >= 50 * 1024) Text("⬇ This phone is downloading: ${com.nova.iptv.data.NetMeter.mb(phoneDown)}", fontSize = 13.sp, color = blue)
    if (tvRx >= 0 && !ended) {
        val low = playing && !downloadOnly && !streaming && tvRx < slow && !item.isLocal
        Text("⬇ ${tv.name} is receiving: ${com.nova.iptv.data.NetMeter.mb(tvRx)}" + (if (low) " — slow, the picture may stop" else ""), fontSize = 13.sp, color = if (low) orange else blue)
    }
    if (streaming) Text("This phone is streaming the video: keep it on this Wi-Fi. The screen can turn off; the notification keeps it running.", fontSize = 12.sp, color = Color(0xFF9FB3E0))
    if (!downloadOnly) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Column(Modifier.weight(1f)) { WideButton(if (playing) "⏸" else "▶") { playing = !playing; cmd("toggle") } }
        if (!item.isLive) {
            Column(Modifier.weight(1f)) { WideButton("−30 s") { cmd("seek:-30000") } }
            Column(Modifier.weight(1f)) { WideButton("+30 s") { cmd("seek:30000") } }
        }
        Column(Modifier.weight(1f)) {
            WideButton("■ Stop") { cmd("stop"); CastService.stop(context); onClose() }
        }
    }
    WideButton(if (downloadOnly) "Close (the download continues there)" else "Close (keeps playing there)", onClick = onClose)
}

/** TV: a phone asks to pair — shows the 4-digit code until it is typed (or 2 minutes). */
class CastPairActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            NovaTheme {
                val req by Cast.pairing.collectAsStateWithLifecycle()
                LaunchedEffect(req) { if (req == null) finish() }
                LaunchedEffect(Unit) { delay(120_000); Cast.pairing.value = null }
                Box(Modifier.fillMaxSize().background(Color(0xAA000000)), contentAlignment = Alignment.Center) {
                    val r = req ?: return@Box
                    Panel {
                        Text("📲 “${r.from}” wants to pair with this device", fontSize = 20.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                        Text(r.code.toCharArray().joinToString(" "), fontSize = 56.sp, fontWeight = FontWeight.ExtraBold, color = GREEN,
                            textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp))
                        Text("Type this code on the other device. After that each can send to the other — and every item still asks you first.", fontSize = 14.sp, color = Color(0xFF9FB3E0), textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                        WideButton("Refuse") { Cast.pairing.value = null }
                    }
                }
            }
        }
    }
}

/** 📩 A paired device wants to send something: Accept (default) / Cancel here — what to do was chosen by the sender. */
class CastAcceptActivity : ComponentActivity() {
    private var answered = false
    private fun answer(yes: Boolean) {
        answered = true
        Cast.asking.value?.answer?.complete(yes)
        finish()
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            NovaTheme {
                val ask by Cast.asking.collectAsStateWithLifecycle()
                var left by remember { mutableIntStateOf(5) }
                LaunchedEffect(ask) { if (ask == null) finish() }
                LaunchedEffect(Unit) {
                    // No answer = it starts by itself after 5 s (Cancel is the only way to stop it).
                    while (left > 0) { delay(1000); left-- }
                    answer(true)
                }
                Box(Modifier.fillMaxSize().background(Color(0xAA000000)), contentAlignment = Alignment.Center) {
                    val a = ask ?: return@Box
                    Panel {
                        Text("📩 “${a.from}” wants to send you…", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = GREEN, modifier = Modifier.fillMaxWidth())
                        Text(a.title, fontSize = 18.sp, maxLines = 2)
                        Text("from ${a.host}", fontSize = 13.sp, color = Color(0xFF9FB3E0))
                        Text(
                            when (a.action) { "download" -> "⬇  It will be downloaded to this device"; "play_dl" -> "⬇▶  It will be downloaded and played"; else -> "▶  It will be played now" },
                            fontWeight = FontWeight.Bold, modifier = Modifier.padding(vertical = 6.dp),
                        )
                        Text("Only the link was sent. It starts by itself when the time runs out — Cancel stops it.", fontSize = 12.sp, color = Color(0xFF9FB3E0))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 6.dp)) {
                            Column(Modifier.weight(1f)) { WideButton("✔ Accept", primary = true) { answer(true) } }
                            Column(Modifier.weight(1f)) { WideButton("✖ Cancel") { answer(false) } }
                        }
                        Text("Starts by itself in $left s", fontSize = 12.sp, color = Color(0xFF9FB3E0))
                    }
                }
            }
        }
    }
    override fun onDestroy() {
        // Closed without an answer (Back, or the system): that is a "no".
        if (!answered && isFinishing) Cast.asking.value?.answer?.complete(false)
        super.onDestroy()
    }
}

/** 🔌 Claude asks for one fixed test through the Nova connector: nothing runs unless Accept is tapped (no answer = no). */
class ConnectorAskActivity : ComponentActivity() {
    private var answered = false
    private fun answer(yes: Boolean) {
        answered = true
        com.nova.iptv.data.NovaConnector.asking.value?.answer?.complete(yes)
        finish()
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            NovaTheme {
                val ask by com.nova.iptv.data.NovaConnector.asking.collectAsStateWithLifecycle()
                var left by remember { mutableIntStateOf(60) }
                LaunchedEffect(ask) { if (ask == null) finish() }
                LaunchedEffect(Unit) { while (left > 0) { delay(1000); left-- }; answer(false) }
                Box(Modifier.fillMaxSize().background(Color(0xAA000000)), contentAlignment = Alignment.Center) {
                    val a = ask ?: return@Box
                    Panel {
                        Text("🔌 ${a.title}", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = GREEN, modifier = Modifier.fillMaxWidth())
                        Text(a.detail, fontSize = 18.sp, maxLines = 3, modifier = Modifier.padding(vertical = 6.dp))
                        Text("Only this fixed test runs. Nothing else on this device is read or changed. No answer = No.", fontSize = 12.sp, color = Color(0xFF9FB3E0))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 6.dp)) {
                            Column(Modifier.weight(1f)) { WideButton("✖ No (default)", primary = true) { answer(false) } }
                            Column(Modifier.weight(1f)) { WideButton("✔ Accept") { answer(true) } }
                        }
                        Text("Answers No by itself in $left s", fontSize = 12.sp, color = Color(0xFF9FB3E0))
                    }
                }
            }
        }
    }
    override fun onDestroy() {
        if (!answered && isFinishing) com.nova.iptv.data.NovaConnector.asking.value?.answer?.complete(false)
        super.onDestroy()
    }
}

/**
 * Phone: keeps the phone serving a video to the TV while its screen is off, with Pause / ⏮30s / 30s⏭ / ■ Stop
 * right in the notification — these reach the TV directly, the same as the in-app remote panel: Nova-to-Nova
 * over its own control channel ([Cast.control]), an Other TV over DLNA ([UpnpCast]) or Chromecast ([GoogleCast]).
 * The notification also shows this phone's current upload speed to the TV, refreshed every few seconds.
 */
class CastService : Service() {
    /** Which TV this notification's buttons act on, and how to reach it. */
    sealed class Active {
        data class Nova(val tv: Cast.Tv) : Active()
        data class Dlna(val renderer: UpnpCast.Renderer) : Active()
        object Chromecast : Active()
    }

    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null
    private var wake: android.os.PowerManager.WakeLock? = null
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val job = kotlinx.coroutines.SupervisorJob()
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO + job)
    @Volatile private var playing = true
    @Volatile private var lastPos: Long? = null
    @Volatile private var lastDur: Long? = null

    private val tick = object : Runnable {
        override fun run() {
            // Nothing read by the TV for 20 minutes: stop.
            if (System.currentTimeMillis() - Cast.lastServed > 20 * 60_000L) { stopSelf(); return }
            refresh()
            handler.postDelayed(this, 60_000)
        }
    }
    private val refreshNow = object : Runnable {
        override fun run() { refresh(); handler.postDelayed(this, 4000) }
    }

    private fun refresh() {
        val a = active ?: run { rebuildNotification(); return }
        scope.launch {
            val p = when (a) {
                is Active.Nova -> runCatching { Cast.status(a.tv) }.getOrNull()
                    ?.takeIf { !it.optBoolean("idle") }?.let { Triple(it.optLong("pos"), it.optLong("dur"), it.optBoolean("playing", true)) }
                is Active.Dlna -> runCatching { UpnpCast.position(a.renderer) }.getOrNull()?.let { Triple(it.posMs, it.durMs, it.playing) }
                Active.Chromecast -> runCatching { GoogleCast.position(this@CastService) }.getOrNull()?.let { Triple(it.posMs, it.durMs, it.playing) }
            }
            if (p != null) { playing = p.third; lastPos = p.first; lastDur = p.second }
            handler.post { rebuildNotification() }
        }
    }

    private fun pendingAction(code: String, id: Int): PendingIntent =
        PendingIntent.getService(this, id, Intent(this, CastService::class.java).setAction(code),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun rebuildNotification() {
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(NotificationChannel(CHANNEL, "Play on TV", NotificationManager.IMPORTANCE_LOW))
        }
        val up = com.nova.iptv.data.NetMeter.speeds()?.second ?: -1L
        val speedTxt = if (up >= 0) " · ⬆ ${com.nova.iptv.data.NetMeter.mb(up)}" else ""
        val dur = lastDur
        val posTxt = if (!isLive && dur != null && dur > 0) " · " + clock(lastPos ?: 0) + " / " + clock(dur) else ""
        val b = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(if (title.isNotBlank()) "📡 $title" else "📡 Streaming to the TV")
            .setContentText(("Keep the phone on this Wi-Fi" + posTxt + speedTxt))
            .setOngoing(true)
        if (active != null) {
            b.addAction(0, if (playing) "⏸ Pause" else "▶ Play", pendingAction(ACTION_TOGGLE, 2))
            if (!isLive) {
                b.addAction(0, "⏮ 30s", pendingAction(ACTION_BACK, 3))
                b.addAction(0, "30s ⏭", pendingAction(ACTION_FWD, 4))
            }
        }
        b.addAction(0, "■ Stop", pendingAction(ACTION_STOP, 1))
        ServiceCompat.startForeground(this, 77, b.build(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)
    }

    /** Sends one of "toggle" / "seek:±ms" / "stop" to whichever TV is active, however it needs to be reached. */
    private fun sendControl(cmd: String) {
        val a = active ?: return
        scope.launch {
            when (a) {
                is Active.Nova -> runCatching { Cast.control(a.tv, cmd) }
                is Active.Dlna -> when {
                    cmd == "stop" -> runCatching { UpnpCast.stop(a.renderer) }
                    cmd == "toggle" -> runCatching { if (playing) UpnpCast.pause(a.renderer) else UpnpCast.resume(a.renderer) }
                    cmd.startsWith("seek:") -> runCatching { UpnpCast.seekBy(a.renderer, cmd.removePrefix("seek:").toLong()) }
                }
                Active.Chromecast -> when {
                    cmd == "stop" -> GoogleCast.stop(this@CastService)
                    cmd == "toggle" -> if (playing) GoogleCast.pause(this@CastService) else GoogleCast.resume(this@CastService)
                    cmd.startsWith("seek:") -> GoogleCast.seekBy(this@CastService, cmd.removePrefix("seek:").toLong())
                }
            }
            handler.postDelayed({ refresh() }, 500)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { sendControl("stop"); stopSelf(); return START_NOT_STICKY }
            ACTION_TOGGLE -> { playing = !playing; sendControl("toggle") }
            ACTION_BACK -> sendControl("seek:-30000")
            ACTION_FWD -> sendControl("seek:30000")
            else -> {
                // A fresh start: [start] already set the companion's active/title/isLive just before this intent
                // was sent (Cast.Tv / UpnpCast.Renderer aren't worth making Parcelable just to ride the Intent).
                playing = true; lastPos = null; lastDur = null
            }
        }
        rebuildNotification()
        if (wifiLock == null) {
            @Suppress("DEPRECATION")
            wifiLock = (applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager)
                ?.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "nova:cast")?.apply { acquire() }
            wake = (getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager)
                ?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "nova:cast")?.apply { acquire(4 * 60 * 60_000L) }
        }
        Cast.streaming.value = true
        Cast.lastServed = System.currentTimeMillis()
        handler.removeCallbacks(tick); handler.removeCallbacks(refreshNow)
        handler.postDelayed(tick, 60_000)
        handler.postDelayed(refreshNow, 4000)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick); handler.removeCallbacks(refreshNow)
        job.cancel()
        runCatching { wifiLock?.release() }
        runCatching { if (wake?.isHeld == true) wake?.release() }
        Cast.streaming.value = false
        active = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "cast"
        private const val ACTION_STOP = "stop"
        private const val ACTION_TOGGLE = "toggle"
        private const val ACTION_BACK = "back"
        private const val ACTION_FWD = "fwd"
        // Held here rather than ridden on the Intent (Cast.Tv / UpnpCast.Renderer aren't Parcelable).
        @Volatile private var active: Active? = null
        @Volatile private var title: String = ""
        @Volatile private var isLive: Boolean = false

        fun start(context: Context, active: Active?, title: String, isLive: Boolean) {
            CastService.active = active
            CastService.title = title
            CastService.isLive = isLive
            runCatching { ContextCompat.startForegroundService(context, Intent(context, CastService::class.java)) }
        }
        fun stop(context: Context) = runCatching { context.stopService(Intent(context, CastService::class.java)) }
    }
}


/** TV: a DLNA app wants to play something ("Ask me first"): plays after 10 s unless refused. */
class DlnaAskActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            NovaTheme {
                val ask by com.nova.iptv.data.Dlna.asking.collectAsStateWithLifecycle()
                var left by remember { mutableIntStateOf(5) }
                LaunchedEffect(ask) { if (ask == null) finish() else left = 5 }
                LaunchedEffect(ask, left) {
                    val a = ask ?: return@LaunchedEffect
                    if (left > 0) { delay(1000); left-- } else com.nova.iptv.data.Dlna.accept(a)
                }
                Box(Modifier.fillMaxSize().background(Color(0xAA000000)), contentAlignment = Alignment.Center) {
                    val a = ask ?: return@Box
                    Panel {
                        Text("📡 ${a.from} wants to play on this TV", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = GREEN)
                        Text(a.title, fontSize = 16.sp, maxLines = 2)
                        Text("From ${a.host} · after you accept, this app plays directly for 3 hours.", fontSize = 13.sp, color = Color(0xFF9FB3E0))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Column(Modifier.weight(1f)) { WideButton("▶ Play ($left s)", primary = true) { com.nova.iptv.data.Dlna.accept(a) } }
                            Column(Modifier.weight(1f)) { WideButton("Refuse") { com.nova.iptv.data.Dlna.refuse() } }
                        }
                    }
                }
            }
        }
    }
}
