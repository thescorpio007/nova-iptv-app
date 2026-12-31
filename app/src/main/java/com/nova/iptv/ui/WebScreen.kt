package com.nova.iptv.ui

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nova.iptv.NovaApp
import com.nova.iptv.data.AdBlock
import com.nova.iptv.data.DnsFilter
import com.nova.iptv.data.WebStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.ByteArrayInputStream

/**
 * A video found on the page. [height] = 1080, 720… (0 = not known). Played with the page's details (Referer, cookies…).
 */
data class FoundVideo(
    val url: String, val kind: String, val page: String,
    val height: Int = 0, val info: String = "", val protectedDrm: Boolean = false,
    /** The page's title and when the video was grabbed. */
    val title: String = "", val at: Long = 0L,
) {
    val quality: String get() = when { protectedDrm -> "🔒"; height > 0 -> "${height}p"; else -> "?" }
    val key: String get() = url.substringBefore('?')
}

/** 🎬 Grabbed videos: kept (on the device) until you remove them or press Clear. */
private object Grabbed {
    val list = kotlinx.coroutines.flow.MutableStateFlow<List<FoundVideo>>(emptyList())
    private var file: java.io.File? = null
    private val io = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)

    fun init(context: android.content.Context) {
        if (file != null) return
        val f = java.io.File(context.filesDir, "web-grabbed.json")
        file = f
        list.value = runCatching {
            val a = org.json.JSONArray(f.readText())
            (0 until a.length()).map { i ->
                a.getJSONObject(i).let { o ->
                    FoundVideo(o.getString("u"), o.optString("k"), o.optString("p"), o.optInt("h"), o.optString("i"),
                        o.optBoolean("d"), o.optString("t"), o.optLong("a"))
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun save() {
        val f = file ?: return
        val snap = list.value
        io.launch {
            runCatching {
                val a = org.json.JSONArray()
                snap.forEach { v ->
                    a.put(org.json.JSONObject().put("u", v.url).put("k", v.kind).put("p", v.page).put("h", v.height).put("i", v.info)
                        .put("d", v.protectedDrm).put("t", v.title).put("a", v.at))
                }
                val tmp = java.io.File(f.parentFile, f.name + ".tmp"); tmp.writeText(a.toString()); tmp.renameTo(f)
            }
        }
    }

    /** The videos found on [page] during this visit replace that visit's entries (newest first; same address kept once). */
    fun merge(page: String, visitStart: Long, current: List<FoundVideo>, pageTitle: String) {
        val now = current.map { c -> c.copy(title = c.title.ifBlank { pageTitle }, at = if (c.at > 0) c.at else System.currentTimeMillis()) }
        val keys = now.map { it.key }.toSet()
        val rest = list.value.filterNot { (it.page == page && it.at >= visitStart) || it.key in keys }
        val merged = (now + rest).sortedByDescending { it.at }
        if (merged != list.value) { list.value = merged; save() }
    }
    fun remove(v: FoundVideo) { list.value = list.value.filterNot { it.key == v.key }; save() }
    fun clear(olderThanToday: Boolean) {
        val day = java.util.Calendar.getInstance().apply {
            set(java.util.Calendar.HOUR_OF_DAY, 0); set(java.util.Calendar.MINUTE, 0); set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
        }.timeInMillis
        list.value = if (olderThanToday) list.value.filter { it.at >= day } else emptyList()
        save()
    }
}

/** A page you actually played, in order (newest first). */
data class PlayedPage(val url: String, val title: String, val page: String, val at: Long)

/** 📜 History: the last 30 addresses you genuinely played from the Web tab (never an ad popup, never a plain download) — kept in Nova's own file. */
private object WebHistory {
    val list = kotlinx.coroutines.flow.MutableStateFlow<List<PlayedPage>>(emptyList())
    private var file: java.io.File? = null
    private val io = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    private const val MAX = 30

    fun init(context: android.content.Context) {
        if (file != null) return
        val f = java.io.File(context.filesDir, "web-history.json")
        file = f
        list.value = runCatching {
            val a = org.json.JSONArray(f.readText())
            (0 until a.length()).map { i -> a.getJSONObject(i).let { o -> PlayedPage(o.getString("u"), o.optString("t"), o.optString("p"), o.optLong("a")) } }
        }.getOrDefault(emptyList())
    }

    private fun save() {
        val f = file ?: return
        val snap = list.value
        io.launch {
            runCatching {
                val a = org.json.JSONArray()
                snap.forEach { p -> a.put(org.json.JSONObject().put("u", p.url).put("t", p.title).put("p", p.page).put("a", p.at)) }
                val tmp = java.io.File(f.parentFile, f.name + ".tmp"); tmp.writeText(a.toString()); tmp.renameTo(f)
            }
        }
    }

    fun add(url: String, title: String, page: String) {
        val entry = PlayedPage(url, title, page, System.currentTimeMillis())
        list.value = (listOf(entry) + list.value.filterNot { it.url == url }).take(MAX)
        save()
    }

    fun clear() { list.value = emptyList(); save() }
}

/** The web page being shown (kept while you move to other tabs). */
private object WebState {
    @Volatile var pageUrl: String = ""
    @Volatile var pageSite: String = ""
    @Volatile var onMedia: ((String, String) -> Unit)? = null
    var webView: WebView? = null
    /** The "hide this box" script is added at the start of every frame (newer web engines). */
    @Volatile var frameScript = false
    /** Ad boxes removed on the page (counted with the blocked addresses in 🛡). */
    val removed = kotlinx.coroutines.flow.MutableStateFlow(0)
    /** Open tabs (the first one is the original page), the tab each was opened from, titles and addresses. */
    val tabs = mutableListOf<WebView>()
    val opener = HashMap<WebView, WebView>()
    val titles = HashMap<WebView, String>()
    val urls = HashMap<WebView, String>()
    val lastUsed = HashMap<WebView, Long>()
    val tabsVersion = kotlinx.coroutines.flow.MutableStateFlow(0)
    /** A button on the page that did not react (its name), reported by [RETRY_JS]. */
    val noReaction = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    /** The last button tapped in a group of buttons (e.g. a film page's servers): its name, the others, the time. */
    @Volatile var tapName: String = ""
    @Volatile var tapGroup: List<String> = emptyList()
    @Volatile var tapAt: Long = 0L
    /** When you last opened an address yourself (Go, bookmark, Open with): its redirects are allowed for 15 s. */
    @Volatile var userNavAt: Long = 0L
    /** The site you asked for (bookmark, Go…): it may load even if a filter list names it. */
    @Volatile var userNavSite: String = ""
    /** "Open anyway" once for this site after a refusal. */
    @Volatile var allowOnce: String = ""
    /** Per tab: the pages you actually saw (redirect hops and blocked ad pages are never kept), and where you are. */
    class Hist { val list = mutableListOf<String>(); var idx = -1; @Volatile var going: String? = null }
    val hist = HashMap<WebView, Hist>()
    fun histOf(v: WebView): Hist = hist.getOrPut(v) { Hist() }
    /** When the page being shown was opened (its videos of this visit are "This page"). */
    @Volatile var visitStart: Long = 0L
    /** Tabs opened by ▶ Smart play (a clean video player), and the ones whose video was already offered. */
    val playerTabs = HashSet<WebView>()
    val offered = HashSet<WebView>()
}

/** ▶ Smart play: a player address caught after a tap ([blocked] = refused by the internet line). */
private data class SmartCatch(val url: String, val host: String, val name: String, val page: String, val others: List<String>, val blocked: Boolean = false)

/**
 * Main page only: when you tap one of a group of short buttons (e.g. a film page's servers) and the page's player box
 * does not change within 3 s, Nova is told (it then reloads the page and taps the same button again).
 */
private const val RETRY_JS = "(function(){try{if(window.top!==window||window.__novaRetry)return;window.__novaRetry=1;var N=window.NovaFilters;if(!N)return;" +
    // The scrolling panel / list you touched last (the scroll bar ▲ ▼ moves that one).
    "function lastBox(ev){var x=ev.target;for(;x&&x!==document.body&&x.nodeType==1;x=x.parentElement){var s=getComputedStyle(x);" +
    "if((s.overflowY=='auto'||s.overflowY=='scroll')&&x.scrollHeight>x.clientHeight+8){window.__novaLastScroll=x;return;}}window.__novaLastScroll=null;}" +
    "document.addEventListener('touchstart',lastBox,true);document.addEventListener('focusin',lastBox,true);" +
    "function txt(e){return (e.innerText||e.textContent||'').trim();}" +
    "function srcs(){return [].map.call(document.querySelectorAll('iframe'),function(f){return f.src}).join('|');}" +
    "function big(){return [].some.call(document.querySelectorAll('iframe'),function(f){var r=f.getBoundingClientRect();return r.width>200&&r.height>100;});}" +
    "document.addEventListener('click',function(ev){try{var e=ev.target,t='';for(var i=0;i<4&&e&&e!==document.body;i++){t=txt(e);if(t.length>=2&&t.length<=25&&t.indexOf('\\n')<0)break;e=e.parentElement;}" +
    "if(!e||e===document.body||t.length<2||t.length>25)return;var g=e.parentElement&&e.parentElement.parentElement?e.parentElement.parentElement:e.parentElement;if(!g)return;" +
    "var grp=[].filter.call(g.querySelectorAll(e.tagName),function(x){var s=txt(x);return s.length>=2&&s.length<=25&&s.indexOf('\\n')<0;});" +
    "if(grp.length<3)return;try{N.tap(t,grp.slice(0,15).map(function(x){return txt(x)}).join('|'));}catch(y){}" +
    "if(!N.retryOn()||!big())return;var before=srcs(),loc=location.href;" +
    "setTimeout(function(){if(location.href==loc&&srcs()==before)N.noReaction(t);},3000);}catch(x){}},true);}catch(e){}})();"

/** Taps the element whose text is exactly [text] (the smallest one), after a reload. */
private fun clickJs(text: String): String =
    "(function(t){var best=null;document.querySelectorAll('a,button,li,span,div').forEach(function(e){var s=(e.innerText||'').trim();" +
        "if(s===t&&(!best||best.contains(e)))best=e;});if(best){best.scrollIntoView({block:'center'});best.click();}})(" + org.json.JSONObject.quote(text) + ")"

/** Finds the page's biggest cluster of short, similarly-placed clickable elements (a "pick a server" row/column/grid),
 *  remembers up to 10 of them on window, and returns their labels — [scanServers] then clicks through them one at a time. */
private const val SCAN_FIND_JS = "(function(){function t(e){return (e.innerText||e.textContent||'').trim();}" +
    "var cands=document.querySelectorAll('a,button,li,span,div');var m=new Map();" +
    "for(var i=0;i<cands.length;i++){var e=cands[i],s=t(e);if(s.length<2||s.length>25||s.indexOf('\\n')>=0)continue;" +
    "var p=e.parentElement;if(!p)continue;if(!m.has(p))m.set(p,[]);m.get(p).push(e);}" +
    "var best=null,n=0;m.forEach(function(list){if(list.length>=3&&list.length>n){best=list;n=list.length;}});" +
    "if(!best){window.__novaScanEls=[];return JSON.stringify([]);}var els=best.slice(0,10);window.__novaScanEls=els;" +
    "return JSON.stringify(els.map(t));})()"

private const val MAX_TABS = 10
private val SAFE_HOST = Regex("[^A-Za-z0-9.-]")
private val SAFE_HOST_PORT = Regex("[^A-Za-z0-9.:-]")

/** The page's own name: its main heading, its share title and its window title (cleaned in [pageNameOf]). */
private const val NAME_JS = "(function(){function t(s){return (s||'').replace(/\\s+/g,' ').trim();}var h=document.querySelector('h1');" +
    "var o=document.querySelector('meta[property=\"og:title\"]');return JSON.stringify([t(h&&h.innerText),t(o&&o.content),t(document.title)]);})()"
private val NAME_SPLIT = Regex("\\s+[|–—]\\s+|\\s+-\\s+")
private val NAME_JUNK = Regex("(?i)\\b(en streaming|streaming|regarder|voir|film complet|gratuit|vostfr|vf|french|full hd|hd|1080p|720p|4k|online|watch|free)\\b")
private val NAME_EDGES = Regex("^[\\s:|,.\\-–—]+|[\\s:|,.\\-–—]+$")
private val SLUG_START = Regex("^\\d+[-_]")
private val MULTI_SPACE = Regex("\\s{2,}")
private val SLUG_EXT = Regex("\\.(html?|php|aspx?)$", RegexOption.IGNORE_CASE)

/** Cleans a page name: the part that isn't the site's name, without "streaming / VF / HD…" words. */
private fun cleanName(raw: String, host: String): String {
    if (raw.isBlank() || raw.length > 160) return ""
    val site = host.removePrefix("www.").substringBefore('.').lowercase()
    val parts = raw.split(NAME_SPLIT).map { it.trim() }.filter { it.isNotBlank() && !it.lowercase().contains(site) }
    val pick = (parts.firstOrNull() ?: raw).replace(NAME_JUNK, " ").replace(MULTI_SPACE, " ").replace(NAME_EDGES, "")
    return if (pick.length >= 2 && !pick.equals(site, true)) pick else ""
}

/** The film name from the address: ".../11896-creed-lheritage-de-rocky-balboa.html" → "Creed lheritage de rocky balboa". */
private fun slugName(url: String): String {
    val seg = Uri.parse(url).lastPathSegment.orEmpty().replace(SLUG_EXT, "").replace(SLUG_START, "").replace('-', ' ').replace('_', ' ').trim()
    return if (seg.length >= 3 && seg.any { it.isLetter() }) seg.replaceFirstChar { it.uppercase() } else ""
}

/** Picks the best name among [h1, share title, window title]. */
private fun pageNameOf(parts: List<String>, host: String): String {
    val c = parts.map { cleanName(it, host) }
    val h1 = c.getOrElse(0) { "" }; val og = c.getOrElse(1) { "" }; val doc = c.getOrElse(2) { "" }
    // The heading is the film's name when the other titles agree on its first word (otherwise it may be the site's logo).
    val first = h1.lowercase().substringBefore(' ')
    return when {
        h1.isNotBlank() && first.length >= 2 && (og.lowercase().contains(first) || doc.lowercase().contains(first)) -> h1
        og.isNotBlank() -> og
        doc.isNotBlank() -> doc
        else -> h1
    }
}
/** Network errors that mean "your internet line refused this address". */
private val LINE_ERRORS = setOf(
    WebViewClient.ERROR_CONNECT, WebViewClient.ERROR_TIMEOUT, WebViewClient.ERROR_HOST_LOOKUP, WebViewClient.ERROR_UNKNOWN,
    WebViewClient.ERROR_IO, WebViewClient.ERROR_FAILED_SSL_HANDSHAKE,
)

/** The page put in a video player box when its host is refused by the internet line. */
private fun blockedHostPage(host: String): WebResourceResponse {
    val h = host.replace(SAFE_HOST_PORT, "")
    val html = "<html><head><meta name='viewport' content='width=device-width'></head><body style='margin:0;background:#15191f;color:#eee;" +
        "font-family:sans-serif;display:flex;align-items:center;justify-content:center;height:100vh;text-align:center'><div style='padding:16px'>" +
        "<div style='font-size:34px'>⚠</div><div style='font-size:17px;font-weight:bold;margin:6px 0'>$h is blocked by your internet connection</div>" +
        "<div style='font-size:14px;color:#aaa'>Choose another server on the page.</div>" +
        "<button style='margin-top:14px;background:#2ee66b;color:#00210b;border:0;border-radius:14px;padding:9px 16px;font-weight:bold;font-size:14px' " +
        "onclick=\"try{NovaFilters.retry('$h')}catch(e){}location.reload()\">⟳ Try again</button></div></body></html>"
    return WebResourceResponse("text/html", "utf-8", ByteArrayInputStream(html.toByteArray()))
}

/** Unwraps a Compose/view Context down to the hosting Activity (needed to reach its real window). */
private tailrec fun android.content.Context.findActivity(): android.app.Activity? = when (this) {
    is android.app.Activity -> this
    is android.content.ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** A new browser page (each tab has its own). */
private fun newWebView(context: android.content.Context): WebView = WebView(context).apply {
    settings.domStorageEnabled = true
    settings.mediaPlaybackRequiresUserGesture = false
    settings.setSupportMultipleWindows(true)
    settings.javaScriptCanOpenWindowsAutomatically = false
    settings.builtInZoomControls = true
    settings.displayZoomControls = false
    settings.loadWithOverviewMode = true
    settings.useWideViewPort = true
    setBackgroundColor(android.graphics.Color.WHITE)
    addJavascriptInterface(FilterBridge, "NovaFilters")
    addJavascriptInterface(CopyBridge(context), "NovaCopy")
    runCatching {
        if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
            androidx.webkit.WebViewCompat.addDocumentStartJavaScript(this, AdBlock.FRAME_JS, setOf("*"))
            androidx.webkit.WebViewCompat.addDocumentStartJavaScript(this, RETRY_JS, setOf("*"))
            androidx.webkit.WebViewCompat.addDocumentStartJavaScript(this, MEDIA_JS, setOf("*"))
            androidx.webkit.WebViewCompat.addDocumentStartJavaScript(this, COPY_LONGPRESS_JS, setOf("*"))
            WebState.frameScript = true
        }
    }
}

/** Long-press on plain page text copies the word (or current selection) straight to the clipboard —
 *  skipped on links, since those open as a new background tab instead (see the WebView's long-click
 *  listener in attach()). */
private const val COPY_LONGPRESS_JS = "(function(){var sx=0,sy=0,timer=null;" +
    "function cancel(){if(timer){clearTimeout(timer);timer=null;}}" +
    "document.addEventListener('touchstart',function(e){var t=e.touches[0];if(!t)return;sx=t.clientX;sy=t.clientY;" +
    "cancel();timer=setTimeout(function(){timer=null;" +
    "var el=document.elementFromPoint(sx,sy);if(!el||el.closest('a'))return;" +
    "var sel=window.getSelection();var text='';" +
    "if(sel&&sel.toString().trim())text=sel.toString();" +
    "else{try{var r=document.caretRangeFromPoint(sx,sy);if(r){var node=r.startContainer,off=r.startOffset;" +
    "if(node.nodeType===3){var s=node.textContent||'';var a=off,b=off;" +
    "while(a>0&&!/\\s/.test(s[a-1]))a--;while(b<s.length&&!/\\s/.test(s[b]))b++;text=s.slice(a,b).trim();}}}catch(err){}}" +
    "if(text)try{NovaCopy.copy(text);}catch(err){}" +
    "},500);},{passive:true,capture:true});" +
    "['touchmove','touchend','touchcancel'].forEach(function(ev){document.addEventListener(ev,cancel,{passive:true,capture:true});});" +
    "})()"

/** Puts text on the clipboard for the long-press-to-copy script above. */
private class CopyBridge(private val context: android.content.Context) {
    private val main = Handler(Looper.getMainLooper())
    @android.webkit.JavascriptInterface
    fun copy(text: String?) {
        val t = text?.trim().orEmpty()
        if (t.isEmpty()) return
        main.post {
            val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("Nova", t))
            Toast.makeText(context, "📋 Copied: " + (if (t.length > 40) t.take(40) + "…" else t), Toast.LENGTH_SHORT).show()
        }
    }
}

/** Blocking level for the page being shown ("off" on the sites where blocking is turned off). */
private fun pageLevel(): String = if (AdBlock.siteOf(WebState.pageSite) in WebStore.allowSites.value) "off" else WebStore.adLevel.value

/** Called by the page script in every frame (the web engine's own thread). */
private object FilterBridge {
    @android.webkit.JavascriptInterface fun level(): String = pageLevel()
    @android.webkit.JavascriptInterface fun css(host: String?): String =
        if (!hideOn()) "" else runCatching { com.nova.iptv.data.FilterLists.cssFor(host) }.getOrDefault("")
    @android.webkit.JavascriptInterface fun base(): String = if (pageLevel() == "normal" || !hideOn()) "" else AdBlock.HIDE_CSS
    /** Hiding page parts (hide rules + clean-up) is on for this site. */
    @android.webkit.JavascriptInterface fun hideOn(): Boolean = AdBlock.siteOf(WebState.pageSite) !in WebStore.hideOffSites.value
    @android.webkit.JavascriptInterface fun removed(n: Int) { WebState.removed.value += n }
    @android.webkit.JavascriptInterface fun retry(host: String?) { host?.let { WebStore.clearBad(it) } }
    @android.webkit.JavascriptInterface fun retryOn(): Boolean = WebStore.flag("retryButtons")
    @android.webkit.JavascriptInterface fun tap(name: String?, group: String?) {
        WebState.tapName = name.orEmpty(); WebState.tapGroup = group.orEmpty().split('|').filter { it.isNotBlank() }; WebState.tapAt = System.currentTimeMillis()
    }
    @android.webkit.JavascriptInterface fun noReaction(text: String?) { if (!text.isNullOrBlank()) WebState.noReaction.value = text }
    /** A frame's player (inside any iframe) reported a media address: <video> source, or a fetch / XHR that looks like video. */
    @android.webkit.JavascriptInterface fun media(u: String?, frame: String?) { if (!u.isNullOrBlank()) WebState.onMedia?.invoke(u, frame.orEmpty()) }
}

/**
 * Runs in every frame: reports what the page's players really load, whatever the address looks like
 * (a <video> / <source> address, a fetch / XHR to a video list or file). Nova then checks the answer itself.
 */
private const val MEDIA_JS = "(function(){try{if(window.__novaMedia)return;window.__novaMedia=1;var N=window.NovaFilters;if(!N||!N.media)return;var sent={};" +
    "function rep(u){try{if(!u||u.indexOf('data:')==0)return;if(u.indexOf('blob:')==0){if(sent.__blob)return;sent.__blob=1;N.media('blob:detected',location.href);return;}" +
    "u=new URL(u,location.href).href;if(sent[u]||sent.__n>60)return;sent[u]=1;sent.__n=(sent.__n||0)+1;N.media(u,location.href);}catch(e){}}" +
    "function scan(){try{document.querySelectorAll('video,audio,video source').forEach(function(v){rep(v.currentSrc||v.src);});}catch(e){}}setInterval(scan,600);" +
    // Fires the moment a player picks its source, instead of waiting for the next poll.
    "document.addEventListener('loadedmetadata',function(ev){try{var v=ev.target;rep(v.currentSrc||v.src);}catch(e){}},true);" +
    "document.addEventListener('playing',function(ev){try{var v=ev.target;rep(v.currentSrc||v.src);}catch(e){}},true);" +
    "var of=window.fetch;if(of)window.fetch=function(){try{var a=arguments[0];var u=typeof a==='string'?a:(a&&a.url);if(u&&/\\.(m3u8|mp4|mpd|webm|mkv)(\\?|\\/|,|$)/i.test(u))rep(u);}catch(e){}return of.apply(this,arguments);};" +
    "var ox=XMLHttpRequest.prototype.open;XMLHttpRequest.prototype.open=function(m,u){try{if(u&&/\\.(m3u8|mp4|mpd|webm|mkv)(\\?|\\/|,|$)/i.test(String(u)))rep(String(u));}catch(e){}return ox.apply(this,arguments);};" +
    "}catch(e){}})();"

private val VIDEO_EXT = Regex("""\.(m3u8|mp4|mpd|webm|mkv|m4v|mov)$""", RegexOption.IGNORE_CASE)
private val NOT_VIDEO_EXT = Regex("""\.(js|css|png|jpe?g|gif|webp|svg|ico|woff2?|ttf|json|html?|map|ts|m4s|aac|mp3|vtt|srt)$""", RegexOption.IGNORE_CASE)
private val DRM_HINT = Regex("""widevine|playready|fairplay|/license""", RegexOption.IGNORE_CASE)
private val RESOLUTION = Regex("""RESOLUTION=\d+x(\d+)""")
private val QUALITY_IN_URL = Regex("""(?<!\d)(2160|1440|1080|720|576|480|360|240)p?(?!\d)""")
private val EXTINF = Regex("""#EXTINF:([\d.]+)""")
private val DASH_HEIGHT = Regex("""height="(\d+)"""")
private val DASH_DURATION = Regex("""mediaPresentationDuration="([^"]+)"""")
private val DASH_PT = Regex("""PT(?:(\d+)H)?(?:(\d+)M)?(?:([\d.]+)S)?""")

/** "PT1H32M5S" → 5525.0 (an ISO-8601 duration, as DASH manifests write it). */
private fun dashDurationSeconds(iso: String): Double {
    val m = DASH_PT.find(iso) ?: return 0.0
    val h = m.groupValues[1].toDoubleOrNull() ?: 0.0
    val mi = m.groupValues[2].toDoubleOrNull() ?: 0.0
    val s = m.groupValues[3].toDoubleOrNull() ?: 0.0
    return h * 3600 + mi * 60 + s
}
private const val SEARCH = "https://duckduckgo.com/?q="
private const val NOVA_FOLDER = "content://com.android.externalstorage.documents/document/primary%3ADownload%2FNovaIPTV"
private const val DESKTOP_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/129.0.0.0 Safari/537.36"

private fun durationText(sec: Double): String {
    val m = (sec / 60).toInt()
    return if (m >= 60) "${m / 60} h ${"%02d".format(m % 60)}" else "$m min"
}

private fun sizeText(b: Long): String = if (b >= 1L shl 30) "%.1f GB".format(b / 1073741824.0) else "${b / 1048576} MB"

/** 🌐 Web: a small browser with strong ad blocking, kids protection, and Nova's player for the page's videos. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun WebScreen(vm: MainViewModel, onLeave: () -> Unit = { vm.setTab(Tab.LIVE) }) {
    val context = LocalContext.current
    val app = context.applicationContext as NovaApp
    val main = remember { Handler(Looper.getMainLooper()) }
    val bookmarks by WebStore.bookmarks.collectAsStateWithLifecycle()
    val adLevel by WebStore.adLevel.collectAsStateWithLifecycle()
    val kids by WebStore.kidsMode.collectAsStateWithLifecycle()
    val flags by WebStore.flags.collectAsStateWithLifecycle()
    val allow by WebStore.allowSites.collectAsStateWithLifecycle()
    val myBlocked by AdBlock.mine.collectAsStateWithLifecycle()
    var confirmBlock by remember { mutableStateOf<String?>(null) }
    val offer by WebStore.restoreOffer.collectAsStateWithLifecycle()
    remember { WebHistory.init(context); true }
    val playHistory by WebHistory.list.collectAsStateWithLifecycle()
    var historyOpen by remember { mutableStateOf(false) }
    val hasPin = vm.appStorage.hasPin

    var address by remember { mutableStateOf(WebState.pageUrl) }
    var title by remember { mutableStateOf("") }
    var showPage by remember { mutableStateOf(WebState.pageUrl.isNotBlank()) }
    var canBack by remember { mutableStateOf(false) }
    var blocked by remember { mutableIntStateOf(0) }
    /** A page you opened (bookmark, Go, History) while it loads: covers the old page; a problem shows here with ⟳ Retry. */
    var navCover by remember { mutableStateOf<String?>(null) }
    var navProblem by remember { mutableStateOf<String?>(null) }
    val removedBoxes by WebState.removed.collectAsStateWithLifecycle()
    var note by remember { mutableStateOf<String?>(null) }
    val found = remember { mutableStateListOf<FoundVideo>() }
    remember { Grabbed.init(context); true }
    val grabbed by Grabbed.list.collectAsStateWithLifecycle()
    var clearAsk by remember { mutableStateOf(false) }
    /** Video addresses already seen on this page (read from the web engine's own threads). */
    val seen = remember { java.util.concurrent.ConcurrentHashMap.newKeySet<String>() }
    // 🧪 Test all: null = not tested, true = plays, false = refused — key is FoundVideo.key.
    val testResults = remember { androidx.compose.runtime.mutableStateMapOf<String, Boolean?>() }
    var testing by remember { mutableStateOf(false) }
    var listOpen by remember { mutableStateOf(false) }
    var choose by remember { mutableStateOf<FoundVideo?>(null) }
    var settingsOpen by remember { mutableStateOf(false) }
    var fullView by remember { mutableStateOf<View?>(null) }
    var fullCallback by remember { mutableStateOf<WebChromeClient.CustomViewCallback?>(null) }
    // 🔒 PIN to open the Web tab.
    var unlocked by remember { mutableStateOf(!(hasPin && WebStore.flag("pinOpen"))) }
    LaunchedEffect(Unit) { if (!unlocked) PinGate.require(true) { unlocked = true } }
    LaunchedEffect(adLevel, kids) { AdBlock.ensure(adLevel, kids) }

    var restoreListOpen by remember { mutableStateOf(false) }
    val pickTree = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        // The folder is only remembered; its copies then appear in the list to choose from.
        if (uri != null) { WebStore.setTreeOnly(uri); restoreListOpen = true }
    }

    if (restoreListOpen) RestoreBookmarksDialog(onOtherFolder = { pickTree.launch(Uri.parse(NOVA_FOLDER)) }) { restoreListOpen = false }

    fun site(): String = AdBlock.siteOf(WebState.pageSite)
    fun level(): String = pageLevel()
    fun showNote(t: String) {
        if (!WebStore.flag("blockMsg")) return
        main.post { note = t; main.postDelayed({ if (note == t) note = null }, 4000) }
    }
    fun bookmarkSites() = WebStore.bookmarks.value.map { AdBlock.siteOf(Uri.parse(it.url).host) }.toSet()
    /** Kids protection: may this address be opened? (null = yes, otherwise why not). */
    fun kidsRefuse(url: Uri): String? = when (WebStore.kidsMode.value) {
        "bookmarks" -> if (AdBlock.siteOf(url.host) in bookmarkSites()) null else "only your bookmarked sites can be opened"
        "adult" -> if (AdBlock.isAdult(url.host, url.toString())) "adult or gambling site" else null
        else -> null
    }

    /** Adds a video once (pieces of the same file share an address without the "?…" part). */
    fun addFound(v: FoundVideo) = main.post {
        val key = v.url.substringBefore('?')
        val i = found.indexOfFirst { it.url.substringBefore('?') == key }
        if (i >= 0) {
            val old = found[i]
            if ((v.height > 0 && old.height == 0) || (v.info.isNotBlank() && old.info.isBlank()) || v.protectedDrm != old.protectedDrm) {
                found[i] = old.copy(
                    height = if (v.height > 0) v.height else old.height,
                    info = v.info.ifBlank { old.info }, protectedDrm = old.protectedDrm || v.protectedDrm,
                )
            }
        } else if (found.size < 30) found += v.copy(at = if (v.at > 0) v.at else System.currentTimeMillis())
    }

    /** Asks the website about a found video: qualities of an HLS list, length, size of a file. */
    fun inspect(url: String, kind: String, page: String, headers: Map<String, String>) {
        CoroutineScope(Dispatchers.IO).launch {
            fun get(u: String, head: Boolean = false): okhttp3.Response = app.http.newCall(
                okhttp3.Request.Builder().url(u).apply { headers.forEach { (k, v) -> header(k, v) }; if (head) head() }.build(),
            ).execute()
            runCatching {
                if (kind == "HLS") {
                    val text = get(url).use { it.body?.string().orEmpty() }
                    val drm = text.contains("SAMPLE-AES") || text.contains("KEYFORMAT=", ignoreCase = true)
                    if (text.contains("#EXT-X-STREAM-INF")) {
                        val lines = text.lines()
                        var firstVariant: String? = null
                        lines.forEachIndexed { i, l ->
                            if (!l.startsWith("#EXT-X-STREAM-INF")) return@forEachIndexed
                            val next = lines.drop(i + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") } ?: return@forEachIndexed
                            val h = RESOLUTION.find(l)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                            val v = java.net.URI(url).resolve(next.trim()).toString()
                            if (firstVariant == null) firstVariant = v
                            addFound(FoundVideo(v, "HLS", page, h, protectedDrm = drm))
                        }
                        // The master list itself: shown only when it brought no qualities.
                        main.post { if (found.any { it.page == page && it.url != url && it.kind == "HLS" }) found.removeAll { it.url == url } }
                        // Length (same for every quality): from one quality list.
                        firstVariant?.let { fv ->
                            val list = get(fv).use { it.body?.string().orEmpty() }
                            val sec = EXTINF.findAll(list).sumOf { it.groupValues[1].toDoubleOrNull() ?: 0.0 }
                            if (sec > 30 && list.contains("#EXT-X-ENDLIST")) {
                                val info = "HLS · " + durationText(sec)
                                main.post { found.replaceAll { if (it.page == page && it.kind == "HLS") it.copy(info = info) else it } }
                            }
                        }
                    } else {
                        val sec = EXTINF.findAll(text).sumOf { it.groupValues[1].toDoubleOrNull() ?: 0.0 }
                        val info = if (text.contains("#EXT-X-ENDLIST") && sec > 30) "HLS · " + durationText(sec) else "HLS · live"
                        main.post { found.replaceAll { if (it.url == url) it.copy(info = info, protectedDrm = it.protectedDrm || drm) else it } }
                    }
                } else if (kind == "DASH") {
                    val text = get(url).use { it.body?.string().orEmpty() }
                    val drm = text.contains("ContentProtection", ignoreCase = true)
                    val best = DASH_HEIGHT.findAll(text).mapNotNull { it.groupValues[1].toIntOrNull() }.maxOrNull() ?: 0
                    val secs = DASH_DURATION.find(text)?.let { dashDurationSeconds(it.groupValues[1]) }
                    val info = "DASH" + (secs?.takeIf { it > 0 }?.let { " · " + durationText(it) } ?: "")
                    main.post { found.replaceAll { if (it.url == url) it.copy(info = info, height = if (best > 0) best else it.height, protectedDrm = drm) else it } }
                } else {
                    val size = get(url, head = true).use { it.header("Content-Length")?.toLongOrNull() ?: 0L }
                    if (size > 0) main.post { found.replaceAll { if (it.url == url) it.copy(info = "$kind · " + sizeText(size)) else it } }
                }
            }
        }
    }

    fun go(raw: String) {
        val t = raw.trim()
        if (t.isEmpty()) return
        val url = when {
            t.startsWith("http://", true) || t.startsWith("https://", true) -> t
            !t.contains(' ') && t.contains('.') -> "https://$t"
            else -> SEARCH + Uri.encode(t)
        }
        kidsRefuse(Uri.parse(url))?.let { why ->
            Toast.makeText(context, "👶 Blocked for children: $why", Toast.LENGTH_LONG).show()
            return
        }
        if (AdBlock.isMine(Uri.parse(url).host)) {
            Toast.makeText(context, "🚫 This address is blocked — Web ⚙ › My blocked addresses to restore it", Toast.LENGTH_LONG).show()
            return
        }
        showPage = true
        address = url
        WebState.userNavAt = System.currentTimeMillis()
        WebState.userNavSite = AdBlock.siteOf(Uri.parse(url).host)
        // A clean start: the old page stops and is covered until the new one shows (never a stale page under a new address).
        navCover = url; navProblem = null
        blocked = 0; WebState.removed.value = 0; found.clear(); seen.clear(); testResults.clear()
        WebState.webView?.stopLoading()
        WebState.webView?.loadUrl(url)
    }

    var webView by remember {
        mutableStateOf(WebState.webView ?: newWebView(context).also { WebState.webView = it; WebState.tabs += it })
    }
    if (webView !in WebState.tabs) WebState.tabs.add(0, webView)
    val tabsVersion by WebState.tabsVersion.collectAsStateWithLifecycle()
    var tabsOpen by remember { mutableStateOf(false) }
    var askTab by remember { mutableStateOf<String?>(null) }
    /** Just blocked with ⛔: a short bar with Undo. */
    var undoBlock by remember { mutableStateOf<String?>(null) }
    var shieldOpen by remember { mutableStateOf(false) }
    var moreOpen by remember { mutableStateOf(false) }
    // Phone turned sideways: one thin row instead of Nova's three rows; it slides away while scrolling down.
    val conf = androidx.compose.ui.platform.LocalConfiguration.current
    val compact = conf.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE && conf.screenHeightDp < 520
    var barsHidden by remember { mutableStateOf(false) }
    LaunchedEffect(compact) { vm.webCompact.value = compact; if (!compact) barsHidden = false }
    LaunchedEffect(barsHidden) { vm.webBarsHidden.value = barsHidden }
    DisposableEffect(Unit) { onDispose { vm.webCompact.value = false; vm.webBarsHidden.value = false } }
    val compactNow by androidx.compose.runtime.rememberUpdatedState(compact)
    val hideOff by WebStore.hideOffSites.collectAsStateWithLifecycle()
    /** "Retry buttons that don't react": the button to tap again after the reload. */
    var pendingClick by remember { mutableStateOf<String?>(null) }
    var lastRetry by remember { mutableStateOf("" to 0L) }
    var smart by remember { mutableStateOf<SmartCatch?>(null) }
    /** The page's real name (read from the page itself when its videos are found). */
    var pageName by remember { mutableStateOf("") }
    var smartReady by remember { mutableStateOf(false) }
    val defaultUa = remember { WebSettings.getDefaultUserAgent(context) }

    // Settings that change how pages are loaded.
    fun applySettings(webView: WebView) {
        val s = webView.settings
        s.javaScriptEnabled = WebStore.flag("javascript")
        s.blockNetworkImage = WebStore.flag("blockImages")
        if (Build.VERSION.SDK_INT >= 26) s.safeBrowsingEnabled = WebStore.flag("safeBrowsing")
        CookieManager.getInstance().setAcceptCookie(WebStore.flag("cookies"))
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, WebStore.flag("cookies") && !WebStore.flag("privateMode"))
        // "Look like a normal browser": no "wv" (app browser) mark, and no X-Requested-With header with the app's name.
        s.userAgentString = when {
            WebStore.flag("desktop") -> DESKTOP_UA
            WebStore.flag("normalBrowser") -> defaultUa.replace("; wv", "").replace(" Version/4.0", "")
            else -> defaultUa
        }
        runCatching {
            if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
                androidx.webkit.WebSettingsCompat.setRequestedWithHeaderOriginAllowList(s, if (WebStore.flag("normalBrowser")) emptySet() else setOf("*"))
            }
        }
        runCatching {
            if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.ALGORITHMIC_DARKENING)) {
                androidx.webkit.WebSettingsCompat.setAlgorithmicDarkeningAllowed(s, WebStore.flag("dark"))
            }
        }
        s.cacheMode = if (WebStore.flag("privateMode")) WebSettings.LOAD_NO_CACHE else WebSettings.LOAD_DEFAULT
        s.textZoom = WebStore.textZoom
    }
    LaunchedEffect(flags) { WebState.tabs.toList().forEach { applySettings(it) } }

    // Tabs: switch, open, close (declared before the page events that use them).
    lateinit var attachRef: (WebView) -> Unit
    fun switchTo(wv: WebView) {
        webView = wv
        WebState.webView = wv
        WebState.lastUsed[wv] = System.currentTimeMillis()
        val u = WebState.urls[wv].orEmpty()
        WebState.pageUrl = u
        WebState.pageSite = Uri.parse(u).host.orEmpty()
        address = u
        title = WebState.titles[wv].orEmpty(); pageName = ""
        found.clear(); seen.clear(); testResults.clear(); blocked = 0; WebState.removed.value = 0
        WebState.visitStart = System.currentTimeMillis()
        canBack = wv.canGoBack()
        showPage = u.isNotBlank()
        listOpen = false; tabsOpen = false
        WebState.tabsVersion.value++
    }
    fun closeTab(wv: WebView) {
        val back = WebState.opener[wv]?.takeIf { it in WebState.tabs && it !== wv }
        WebState.tabs.remove(wv)
        WebState.opener.entries.filter { it.value === wv }.forEach { e -> back?.let { WebState.opener[e.key] = it } ?: WebState.opener.remove(e.key) }
        WebState.opener.remove(wv); WebState.titles.remove(wv); WebState.urls.remove(wv); WebState.lastUsed.remove(wv)
        WebState.playerTabs.remove(wv); WebState.offered.remove(wv)
        if (wv === webView) {
            val next = back ?: WebState.tabs.lastOrNull() ?: newWebView(context).also { applySettings(it); attachRef(it); WebState.tabs += it }
            switchTo(next)
        }
        (wv.parent as? ViewGroup)?.removeView(wv)
        runCatching { wv.stopLoading(); wv.destroy() }
        WebState.tabsVersion.value++
    }
    fun openTab(url: String?, referer: String? = null, player: Boolean = false) {
        while (WebState.tabs.size >= MAX_TABS) {
            val oldest = WebState.tabs.filter { it !== webView }.minByOrNull { WebState.lastUsed[it] ?: 0L } ?: break
            closeTab(oldest)
        }
        val from = webView
        val wv = newWebView(context)
        applySettings(wv); attachRef(wv)
        WebState.tabs += wv
        if (url != null) WebState.opener[wv] = from
        switchTo(wv)
        if (player) WebState.playerTabs += wv
        if (url != null && referer != null) {
            showPage = true; address = url
            wv.loadUrl(url, mapOf("Referer" to referer))
        } else if (url != null) go(url)
    }
    /** A long-press on a link opens it as a new tab without leaving the page you're on. */
    fun openTabBackground(url: String, referer: String?) {
        while (WebState.tabs.size >= MAX_TABS) {
            val oldest = WebState.tabs.filter { it !== webView }.minByOrNull { WebState.lastUsed[it] ?: 0L } ?: break
            closeTab(oldest)
        }
        val wv = newWebView(context)
        applySettings(wv); attachRef(wv)
        WebState.tabs += wv
        WebState.opener[wv] = webView
        WebState.lastUsed[wv] = System.currentTimeMillis()
        WebState.tabsVersion.value++
        if (referer != null) wv.loadUrl(url, mapOf("Referer" to referer)) else wv.loadUrl(url)
        Toast.makeText(context, "🔗 Opened in a new background tab", Toast.LENGTH_SHORT).show()
    }

    // ---- 🔎 Scan: tries the page's own "server"/source buttons one by one, in a hidden copy of the page that
    // never appears on screen, to see which ones actually produce a playable stream. Best-effort: there is no
    // universal way to spot "a server button" on every site, so this clicks the biggest cluster of short,
    // similar-looking buttons it can find (the same kind of pattern the "no reaction" retry feature looks for).
    var scanning by remember { mutableStateOf(false) }
    var scanStatus by remember { mutableStateOf("") }
    var scanResults by remember { mutableStateOf<List<FoundVideo>>(emptyList()) }
    var scanResultsOpen by remember { mutableStateOf(false) }
    fun scanServers() {
        if (scanning) return
        val pageUrl = WebState.pageUrl
        if (!showPage || pageUrl.isBlank()) { Toast.makeText(context, "Open a page first", Toast.LENGTH_SHORT).show(); return }
        scanning = true; scanStatus = "Opening a hidden copy of the page…"
        val hits = java.util.concurrent.CopyOnWriteArrayList<FoundVideo>()
        val seenScan = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val scanWv = WebView(context)
        scanWv.settings.javaScriptEnabled = true
        scanWv.settings.domStorageEnabled = true
        scanWv.settings.userAgentString = webView.settings.userAgentString
        fun finish() {
            if (!scanning) return
            scanning = false
            scanResults = hits.toList()
            scanResultsOpen = scanResults.isNotEmpty()
            if (scanResults.isEmpty()) Toast.makeText(context, "🔎 Scan found no playable stream on this page", Toast.LENGTH_LONG).show()
            runCatching { scanWv.stopLoading(); scanWv.destroy() }
        }
        scanWv.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val m = VIDEO_EXT.find(request.url.path.orEmpty())
                if (m != null) {
                    val s = request.url.toString()
                    val key = s.substringBefore('?')
                    if (seenScan.add(key)) {
                        val kind = when (m.groupValues[1].lowercase()) { "m3u8" -> "HLS"; "mpd" -> "DASH"; else -> m.groupValues[1].uppercase() }
                        hits += FoundVideo(s, kind, pageUrl, info = "$kind · found by Scan")
                    }
                }
                return null
            }
        }
        scanWv.loadUrl(pageUrl, webView.url?.let { mapOf("Referer" to it) } ?: emptyMap())
        main.postDelayed({
            if (!scanning) return@postDelayed
            scanStatus = "Looking for server buttons…"
            scanWv.evaluateJavascript(SCAN_FIND_JS) { raw ->
                if (!scanning) return@evaluateJavascript
                val unwrapped = runCatching { org.json.JSONTokener(raw).nextValue() as? String }.getOrNull() ?: raw
                val total = runCatching { org.json.JSONArray(unwrapped).length() }.getOrDefault(0)
                if (total == 0) { finish(); return@evaluateJavascript }
                var i = 0
                fun step() {
                    if (!scanning) return
                    if (i >= total) { finish(); return }
                    scanStatus = "Scanning ${i + 1}/$total…"
                    val n = i
                    scanWv.evaluateJavascript("(function(i){var e=(window.__novaScanEls||[])[i];if(e){e.scrollIntoView({block:'center'});e.click();}})($n)", null)
                    i++
                    main.postDelayed({ step() }, 2200)
                }
                step()
            }
        }, 2500)
        // A safety cap: this never runs longer than 40 s, however the page behaves.
        main.postDelayed({ finish() }, 40_000)
    }

    // ---- clean history (← / →): only pages that stayed on screen are kept.
    var histVersion by remember { mutableIntStateOf(0) }
    fun record(view: WebView, url: String) {
        if (!url.startsWith("http")) return
        val h = WebState.histOf(view)
        val going = h.going
        if (going != null) {
            h.going = null
            val i = h.list.indexOf(going)
            if (i >= 0) { h.idx = i; if (url != going && h.list.getOrNull(i) != url) h.list[i] = url; histVersion++; return }
        }
        if (h.list.getOrNull(h.idx) == url) return
        while (h.list.size > h.idx + 1) h.list.removeAt(h.list.size - 1)
        h.list += url; h.idx = h.list.size - 1
        while (h.list.size > 100) { h.list.removeAt(0); h.idx-- }
        histVersion++
    }
    /** A page is kept once it stays on screen 1.5 s (a redirect hop moves on before that). */
    fun recordSoon(view: WebView, url: String) {
        main.postDelayed({ if (view.url == url || WebState.urls[view] == url) record(view, url) }, 1500)
    }
    fun histCanBack(): Boolean { val h = WebState.histOf(webView); return h.idx > 0 }
    fun histCanFwd(): Boolean { val h = WebState.histOf(webView); return h.idx >= 0 && h.idx < h.list.size - 1 }
    fun histGo(delta: Int) {
        val h = WebState.histOf(webView)
        val j = h.idx + delta
        val target = h.list.getOrNull(j) ?: return
        h.idx = j; h.going = target; histVersion++
        showPage = true; address = target
        WebState.userNavAt = System.currentTimeMillis()
        WebState.userNavSite = AdBlock.siteOf(Uri.parse(target).host)
        navCover = target; navProblem = null
        webView.stopLoading()
        webView.loadUrl(target)
    }
    /** The previous page you saw; at a tab's first page: back to the tab it came from, or "No earlier page". */
    fun goBackNow() {
        when {
            !showPage && WebState.pageUrl.isNotBlank() -> showPage = true
            histCanBack() -> histGo(-1)
            WebState.opener[webView]?.let { it in WebState.tabs } == true -> closeTab(webView)
            else -> Toast.makeText(context, "No earlier page in this tab", Toast.LENGTH_SHORT).show()
        }
    }
    var lastBackAt by remember { mutableStateOf(0L) }
    /** ← / Back: with "Press Back twice" on, the first press only asks, the second (within 2 s) goes to the previous page. */
    fun goBackClean() {
        val toPrevious = (!showPage && WebState.pageUrl.isNotBlank()) || histCanBack()
        if (toPrevious && WebStore.flag("backTwice")) {
            val now = System.currentTimeMillis()
            if (now - lastBackAt < 2000) { lastBackAt = 0L; goBackNow() }
            else { lastBackAt = now; Toast.makeText(context, "Press Back again to go to the previous page", Toast.LENGTH_SHORT).show() }
        } else goBackNow()
    }
    fun reloadClean() {
        val cur = WebState.histOf(webView).let { it.list.getOrNull(it.idx) }
        if (!showPage) { go(address); return }
        if (cur != null && webView.url != cur) { WebState.userNavAt = System.currentTimeMillis(); webView.loadUrl(cur) } else webView.reload()
    }
    var histOpen by remember { mutableStateOf(false) }
    fun fetchName(view: WebView) {
        val forUrl = WebState.urls[view].orEmpty()
        view.evaluateJavascript(NAME_JS) { r ->
            if (view !== WebState.webView || WebState.urls[view].orEmpty() != forUrl) return@evaluateJavascript
            val parts = runCatching {
                val a = org.json.JSONArray(org.json.JSONTokener(r).nextValue() as String)
                (0 until a.length()).map { a.optString(it) }
            }.getOrDefault(emptyList())
            val n = pageNameOf(parts, Uri.parse(forUrl).host.orEmpty())
            if (n.isNotBlank()) pageName = n
        }
    }
    /** Name for videos of this page: the page's own name, else its title, else the name in its address. */
    fun bestName(): String = pageName.ifBlank { cleanName(title, WebState.pageSite) }.ifBlank { slugName(WebState.pageUrl) }.ifBlank { title }

    /** The clean player refused to work on its own: back to the film page and its own player. */
    fun playerFailed(wv: WebView) {
        if (wv !in WebState.tabs) return
        val msg = "▶ This player only works inside its page — back to the page's player"
        note = msg; main.postDelayed({ if (note == msg) note = null }, 6000)
        closeTab(wv)
    }

    /**
     * A request that is probably a video although its address does not say so (a player asks for a file in pieces: "Range"),
     * or an address a frame's player reported: Nova asks the server for the first 2 KB and recognises the file itself.
     */
    fun probeMedia(s: String, hdr0: Map<String, String>, how: String) {
        val key = s.substringBefore('?')
        if (!seen.add("m|$key")) return
        val page = WebState.pageUrl
        val hdr = HashMap(hdr0)
        CookieManager.getInstance().getCookie(s)?.let { hdr["Cookie"] = it }
        CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                val req = okhttp3.Request.Builder().url(s).apply {
                    hdr.forEach { (k, v) -> if (!k.equals("Range", true) && !k.equals("Accept-Encoding", true)) header(k, v) }
                    header("Range", "bytes=0-2047")
                }.build()
                app.http.newCall(req).execute().use { r ->
                    val ct = r.header("Content-Type").orEmpty().lowercase()
                    val buf = ByteArray(2048)
                    val n = r.body?.byteStream()?.use { it.read(buf) } ?: -1
                    val head = if (n > 0) String(buf, 0, minOf(n, 64), Charsets.ISO_8859_1) else ""
                    val total = r.header("Content-Range")?.substringAfter('/')?.toLongOrNull()
                        ?: if (r.code == 200) r.header("Content-Length")?.toLongOrNull() else null
                    val kind = when {
                        head.startsWith("#EXTM3U") || ct.contains("mpegurl") -> "HLS"
                        head.length >= 8 && head.substring(4, 8) == "ftyp" -> "MP4"
                        n >= 4 && buf[0] == 0x1A.toByte() && buf[1] == 0x45.toByte() && buf[2] == 0xDF.toByte() && buf[3] == 0xA3.toByte() -> "WEBM"
                        ct.startsWith("video/mp4") -> "MP4"
                        ct.startsWith("video/webm") -> "WEBM"
                        ct.startsWith("video/") && !ct.contains("mp2t") -> "MP4"
                        else -> null
                    }
                    android.util.Log.i("NovaTest", "GRAB media check ($how) ${Uri.parse(s).host}: HTTP ${r.code} · ${ct.substringBefore(';').ifBlank { "no type" }} → ${kind ?: "not a video"}" +
                        (total?.let { " · ${it / 1048576} MB" } ?: ""))
                    if (kind == null) return@use
                    if (kind == "HLS") {
                        val h = QUALITY_IN_URL.find(s)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                        addFound(FoundVideo(s, "HLS", page, h, info = "HLS"))
                        inspect(s, "HLS", page, hdr)
                    } else {
                        val h = QUALITY_IN_URL.find(s)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                        addFound(FoundVideo(s, kind, page, h, info = kind + (total?.takeIf { it > 0 }?.let { " · " + sizeText(it) } ?: "")))
                    }
                }
            }
        }
    }

    fun attach(webView: WebView) {
        fun current() = webView === WebState.webView
        val ua0 = runCatching { webView.settings.userAgentString }.getOrNull().orEmpty()
        if (current()) WebState.onMedia = { u, frame ->
            if (current() && WebStore.findVideos.value) {
                if (u == "blob:detected") {
                    if (seen.add("blob|${WebState.pageUrl}")) addFound(
                        FoundVideo("blob:" + WebState.pageUrl, "BLOB", WebState.pageUrl,
                            info = "Playing in the page itself (blob) — Nova can't grab a direct link to this one"),
                    )
                } else {
                    val h = HashMap<String, String>()
                    if (ua0.isNotBlank()) h["User-Agent"] = ua0
                    if (frame.isNotBlank()) { h["Referer"] = frame; runCatching { Uri.parse(frame).let { h["Origin"] = "${it.scheme}://${it.authority}" } } }
                    probeMedia(u, h, "player")
                }
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val u = request.url
                val host = u.host
                val empty = { WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0))) }
                val cur = current()
                if (!request.isForMainFrame) {
                    if (WebStore.kidsMode.value != "off" && AdBlock.isAdult(host, u.toString())) { if (cur) main.post { blocked++ }; return empty() }
                    if (AdBlock.siteOf(host) != site() && (DnsFilter.isBlocked(host) || AdBlock.isAd(host, level()) || (level() != "off" && com.nova.iptv.data.FilterLists.blocks(host)))) { if (cur) main.post { blocked++ }; return empty() }
                    val isDoc = request.requestHeaders?.get("Accept")?.contains("text/html") == true
                    // ▶ Smart play: a player from another site loaded just after you tapped one of the page's buttons.
                    val tapped = cur && isDoc && WebStore.smartPlay.value != "off" && view !in WebState.playerTabs &&
                        System.currentTimeMillis() - WebState.tapAt < 5000 && WebState.tapName.isNotBlank() &&
                        AdBlock.siteOf(host) != site() && kidsRefuse(u) == null
                    if (tapped) {
                        val c = SmartCatch(u.toString(), host.orEmpty(), WebState.tapName, WebState.pageUrl,
                            WebState.tapGroup.filter { it != WebState.tapName }, blocked = WebStore.isBad(u.authority))
                        WebState.tapAt = 0L
                        main.post { smartReady = false; smart = c }
                    }
                    // A video host the internet line refused: a Nova message instead of a page that never loads.
                    if (WebStore.isBad(u.authority) && isDoc) return blockedHostPage(u.authority.orEmpty())
                }
                if (cur && WebStore.findVideos.value) {
                    val s = u.toString()
                    if (DRM_HINT.containsMatchIn(s) && request.method == "POST") {
                        main.post { found.replaceAll { if (it.page == WebState.pageUrl) it.copy(protectedDrm = true) else it } }
                    }
                    val m = VIDEO_EXT.find(u.path.orEmpty())
                    // A file the page's player reads in pieces ("Range") whose address has no video ending (a token, "/stream/…", "/get_video").
                    if (m == null && !request.isForMainFrame && request.method == "GET" && request.requestHeaders?.get("Range") != null &&
                        !NOT_VIDEO_EXT.containsMatchIn(u.path.orEmpty()) && u.scheme?.startsWith("http") == true
                    ) probeMedia(s, request.requestHeaders.orEmpty(), "range")
                    if (m != null) {
                        val ext = m.groupValues[1].lowercase()
                        val page = WebState.pageUrl
                        val h = QUALITY_IN_URL.find(s)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                        val kind = when (ext) { "m3u8" -> "HLS"; "mpd" -> "DASH"; else -> ext.uppercase() }
                        val key = s.substringBefore('?')
                        val isNew = seen.add(key)
                        addFound(FoundVideo(s, kind, page, h, info = kind))
                        if (isNew) {
                            val hdr = HashMap<String, String>()
                            request.requestHeaders?.forEach { (k, v) -> if (!k.equals("Range", true)) hdr[k] = v }
                            CookieManager.getInstance().getCookie(s)?.let { hdr["Cookie"] = it }
                            inspect(s, kind, page, hdr)
                        }
                    }
                }
                return null
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                val scheme = u.scheme.orEmpty().lowercase()
                if (scheme != "http" && scheme != "https") {
                    // intent://, market://, tg:// … : "open another app" jumps.
                    if (WebStore.flag("appJumps") || WebStore.kidsMode.value != "off") { main.post { blocked++ }; showNote("🚫 Blocked: the page tried to open another app ($scheme)"); return true }
                    return false
                }
                if (request.isForMainFrame) kidsRefuse(u)?.let { why ->
                    main.post { blocked++ }
                    main.post { Toast.makeText(context, "👶 Blocked for children: $why", Toast.LENGTH_LONG).show() }
                    return true
                }
                if (request.isForMainFrame && AdBlock.isMine(u.host)) {
                    main.post { blocked++ }
                    showNote("🚫 ${u.host} is blocked — Web ⚙ › My blocked addresses to restore it")
                    return true
                }
                // The whole page sent to an ad address (click-under tricks): refused even after a click.
                val asked = AdBlock.siteOf(u.host).let { it == WebState.userNavSite || it == WebState.allowOnce } &&
                    System.currentTimeMillis() - WebState.userNavAt < 15_000
                if (request.isForMainFrame && !asked && level() != "off" && AdBlock.siteOf(u.host) != site() &&
                    (DnsFilter.isBlocked(u.host) || AdBlock.isAd(u.host, level()) || com.nova.iptv.data.FilterLists.blocks(u.host))
                ) {
                    main.post { blocked++ }
                    showNote("🚫 Ad page blocked: ${u.host}")
                    if (current() && navCover != null) main.post { navProblem = "This site sent you to ${u.host}, which is on the ad / scam lists — it was not opened."; navCover = u.toString() }
                    return true
                }
                // An address you opened yourself may move to its new home (e.g. a site's own new address):
                // allowed for 15 s, but ONLY if it stays on the SAME site. A different site arriving inside
                // that window is almost always a delayed ad redirect riding on your recent tap (fired a few
                // seconds late on purpose, to look like part of your own navigation) — it must never be
                // allowed to silently replace the page you're on. So any off-site navigation here — whether
                // inside that window or the older no-gesture redirect check below — opens as a new
                // background tab instead; the page you're looking at never changes on its own.
                val withinGrace = System.currentTimeMillis() - WebState.userNavAt < 15_000
                val sameSite = site().isEmpty() || AdBlock.siteOf(u.host) == site()
                if (request.isForMainFrame && withinGrace && sameSite) {
                    WebState.userNavAt = System.currentTimeMillis()
                    return false
                }
                if (request.isForMainFrame && site().isNotEmpty() && !sameSite &&
                    (withinGrace || (!request.hasGesture() && WebStore.flag("redirects") && level() != "off"))
                ) {
                    main.post { blocked++ }
                    main.post { openTabBackground(u.toString(), WebState.pageUrl) }
                    showNote("↗ ${u.host} tried to take over this page — opened in a background tab instead")
                    return true
                }
                return false
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                if (request.isForMainFrame && view in WebState.playerTabs && response.statusCode >= 400) main.post { playerFailed(view) }
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
                if (request.isForMainFrame && view in WebState.playerTabs) { main.post { playerFailed(view) }; return }
                if (Build.VERSION.SDK_INT < 23 || request.isForMainFrame) return
                if (request.requestHeaders?.get("Accept")?.contains("text/html") != true) return
                if (error.errorCode !in LINE_ERRORS) return
                val host = request.url.host?.lowercase() ?: return
                val key = request.url.authority?.lowercase() ?: return
                // Never the page's own address (only the video hosts it embeds).
                if (key == Uri.parse(WebState.urls[view].orEmpty()).authority?.lowercase()) return
                if (WebStore.isBad(key)) return
                WebStore.markBad(key)
                main.post { smart?.let { if (it.host == host) smart = it.copy(blocked = true) } }
                android.util.Log.i("NovaTest", "WEB host refused by the line: $host (${error.errorCode})")
                // Load that player box again: it now gets Nova's message and counts as loaded, so the page accepts the next server.
                val h = key.replace(SAFE_HOST_PORT, "")
                main.post {
                    view.evaluateJavascript(
                        "(function(){document.querySelectorAll('iframe').forEach(function(f){try{if(f.src&&new URL(f.src).host=='$h'){f.src=f.src;}}catch(e){}});})()", null,
                    )
                }
            }

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                WebState.urls[view] = url
                WebState.tabsVersion.value++
                if (!current()) return
                val newSite = AdBlock.siteOf(Uri.parse(url).host)
                if (newSite != AdBlock.siteOf(WebState.pageSite)) { blocked = 0; WebState.removed.value = 0 }
                WebState.pageUrl = url
                WebState.pageSite = Uri.parse(url).host.orEmpty()
                WebState.visitStart = System.currentTimeMillis()
                // A new page: the old page's name is never carried over.
                title = ""; pageName = ""
                address = url
                found.clear(); testResults.clear()
                seen.clear()
                listOpen = false
                canBack = view.canGoBack()
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                // Pages changed by the site's own scripts (no real reload) are noticed too.
                val changed = WebState.urls[view] != url
                WebState.urls[view] = url
                if (current() && !isReload) {
                    address = url; WebState.pageUrl = url
                    // A site that changes page with its own scripts: its name follows the new address.
                    if (changed) { pageName = ""; main.postDelayed({ if (WebState.urls[view] == url) fetchName(view) }, 1500) }
                }
                recordSoon(view, url)
            }

            override fun onPageCommitVisible(view: WebView, url: String) {
                if (current() && navProblem == null) navCover = null
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (current() && navProblem == null && url.startsWith("http")) navCover = null
                if (current()) canBack = view.canGoBack()
                recordSoon(view, url)
                if (current()) fetchName(view)
                if (!WebState.frameScript) view.evaluateJavascript(RETRY_JS, null)
                if (current()) pendingClick?.let { t ->
                    pendingClick = null
                    main.postDelayed({ view.evaluateJavascript(clickJs(t), null) }, 1500)
                }
                if (!WebStore.flag("privateMode")) WebStore.lastUrl = url
                val lv = level()
                // Older web engines (no start-of-frame script): the same script, on the main page only.
                if (lv != "off" && !WebState.frameScript) view.evaluateJavascript(AdBlock.FRAME_JS, null)
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onReceivedTitle(view: WebView, t: String?) {
                WebState.titles[view] = t.orEmpty(); WebState.tabsVersion.value++
                if (current()) title = t.orEmpty()
                // Every page opened as a tab (not just ones genuinely played/cast/downloaded) goes into
                // 📜 History by default now; add()/dedupe by url keeps this to one entry per page.
                val u = view.url
                if (view in WebState.tabs && u != null && u.startsWith("http")) WebHistory.add(u, t.orEmpty(), u)
            }

            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message): Boolean {
                val blockPopups = WebStore.flag("popups") && level() != "off"
                if (blockPopups && !isUserGesture) {
                    blocked++
                    showNote("🚫 Pop-up / new tab blocked")
                    return false
                }
                // A link that opens a "new tab" (target=_blank): same site → opened in this page; another site → pop-up (blocked).
                val temp = WebView(view.context)
                var handled = false
                fun take(u: Uri) {
                    if (handled) return
                    handled = true
                    main.post { runCatching { temp.stopLoading(); temp.destroy() } }
                    val same = AdBlock.siteOf(u.host) == site()
                    // Every link is filtered first: ad / malicious / adult / gambling addresses never open, in any mode.
                    val refused = kidsRefuse(u) != null || AdBlock.isMine(u.host) ||
                        (level() != "off" && (AdBlock.isAd(u.host, level()) || com.nova.iptv.data.FilterLists.blocks(u.host)))
                    // 🧠 The same ad back under a new random name.
                    val learned = !refused && !same && AdBlock.learn == "on" && AdBlock.looksLikeBlocked(site(), u)
                    when {
                        refused -> { main.post { blocked++ }; showNote("🚫 Blocked: ${u.host}") }
                        learned -> {
                            AdBlock.block(u.host, site(), auto = true)
                            main.post { blocked++ }
                            showNote("🧠 Blocked like before: ${u.host}")
                        }
                        WebStore.newTab.value == "tab" -> main.post { openTab(u.toString()) }
                        WebStore.newTab.value == "ask" -> main.post { askTab = u.toString() }
                        !blockPopups || same -> main.post { go(u.toString()) }
                        else -> { main.post { blocked++ }; showNote("🚫 Pop-up to ${u.host} blocked") }
                    }
                }
                temp.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean { take(r.url); return true }
                    override fun onPageStarted(v: WebView, url: String, favicon: Bitmap?) { if (url.startsWith("http")) take(Uri.parse(url)) }
                }
                main.postDelayed({ if (!handled) { handled = true; runCatching { temp.destroy() } } }, 5000)
                (resultMsg.obj as WebView.WebViewTransport).webView = temp
                resultMsg.sendToTarget()
                return true
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                if (WebStore.flag("denyPerms") || WebStore.kidsMode.value != "off") { request.deny(); showNote("🚫 Camera / microphone refused") }
                else request.deny() // Nova never gives the camera or microphone to websites
            }

            override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
                callback.invoke(origin, false, false)
                showNote("🚫 Location refused")
            }

            override fun onShowCustomView(v: View, callback: CustomViewCallback) { fullView = v; fullCallback = callback }
            override fun onHideCustomView() { fullView = null; fullCallback = null }
        }
        // Long-press on a link opens it as a new tab in the background — the page you're on doesn't move.
        // Long-press on plain text falls through (returns false) to COPY_LONGPRESS_JS above.
        webView.setOnLongClickListener {
            val r = webView.hitTestResult
            val linkUrl = when (r.type) {
                WebView.HitTestResult.SRC_ANCHOR_TYPE, WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE -> r.extra
                else -> null
            }
            if (linkUrl != null && linkUrl.startsWith("http")) { openTabBackground(linkUrl, webView.url); true } else false
        }
        webView.setDownloadListener { url, _, _, mime, _ ->
            if (!current()) return@setDownloadListener
            if (WebStore.flag("siteDownloads") || WebStore.kidsMode.value != "off" || url.endsWith(".apk", true) || mime == "application/vnd.android.package-archive") {
                blocked++
                showNote("🚫 Download started by the site blocked")
            } else {
                choose = FoundVideo(url, mime.substringAfter('/').uppercase().take(5), WebState.pageUrl, info = "file")
            }
        }
    }
    attachRef = { attach(it) }
    LaunchedEffect(webView) {
        webView.setOnScrollChangeListener { _, _, y, _, oldY ->
            if (!compactNow) return@setOnScrollChangeListener
            if (y - oldY > 12 && y > 60) barsHidden = true else if (oldY - y > 12) barsHidden = false
        }
        // Remote: ▲ at the top of the page brings the bars back.
        webView.setOnKeyListener { v, code, e ->
            if (e.action == android.view.KeyEvent.ACTION_DOWN && code == android.view.KeyEvent.KEYCODE_DPAD_UP && v.scrollY == 0 && barsHidden) barsHidden = false
            false
        }
    }
    DisposableEffect(Unit) {
        WebState.tabs.toList().forEach { attach(it) }
        onDispose {
            if (WebStore.flag("privateMode")) { CookieManager.getInstance().removeAllCookies(null); WebState.tabs.forEach { it.clearHistory() } }
        }
    }

    // Exiting full screen now needs two Back presses (like leaving the Web tab below), so a single stray
    // Back can't drop you out of a video you meant to keep watching.
    var lastFullBack by remember { mutableStateOf(0L) }
    BackHandler(enabled = fullView != null) {
        val now = System.currentTimeMillis()
        if (now - lastFullBack < 2000) { fullCallback?.onCustomViewHidden(); fullView = null }
        else { lastFullBack = now; Toast.makeText(context, "Press Back again to exit full screen", Toast.LENGTH_SHORT).show() }
    }
    BackHandler(enabled = fullView == null && (listOpen || settingsOpen)) { listOpen = false; settingsOpen = false }
    // The Grabbed-videos panel now gets its own non-overlapping slice of the screen (a side column in landscape,
    // a bottom section in portrait) instead of floating on top of the page, so there is no shared region left for
    // a click to land on both at once — just hand it the focus first, for a quick start navigating its list.
    androidx.compose.runtime.LaunchedEffect(listOpen) { if (listOpen) webView.clearFocus() }
    // A tap/click on any panel or popup above the page must never also reach the page underneath. The
    // Compose-side blockTaps() above only consumes the event inside Compose's own system; it can't stop
    // the WebView — a separate embedded Android view — from independently receiving the very same touch
    // or mouse click. So the WebView gets a real touch guard too, swallowing every touch while anything
    // is open over it (covers touch, mouse and remote alike, not just D-pad focus like the block above).
    // listOpen is deliberately left out here — the Grabbed panel has its own non-overlapping slice of the
    // screen now (see above), so there's nothing underneath it for this blocker to defend any more.
    val overlayOpenRaw = settingsOpen || tabsOpen || fullView != null || historyOpen || clearAsk ||
        choose != null || confirmBlock != null || askTab != null || scanResultsOpen
    // overlayOpen itself goes true the instant anything opens, but — whatever closes it — it stays true
    // for two more seconds after everything above goes false. A trailing/ghost click right as a panel or
    // popup closes still lands on the blocker, never on the page, no matter which action closed it.
    var overlayOpen by remember { mutableStateOf(overlayOpenRaw) }
    androidx.compose.runtime.LaunchedEffect(overlayOpenRaw) {
        if (overlayOpenRaw) {
            overlayOpen = true
        } else {
            kotlinx.coroutines.delay(2000)
            overlayOpen = false
        }
    }
    androidx.compose.runtime.SideEffect { webView.setOnTouchListener { _, _ -> overlayOpen } }
    val canBackClean = remember(histVersion, webView, showPage) { histCanBack() || (!showPage && WebState.pageUrl.isNotBlank()) }
    BackHandler(enabled = fullView == null && !listOpen && !settingsOpen && canBackClean) { goBackClean() }
    // A tab opened from another one: Back at its first page closes it and returns to the tab it came from.
    BackHandler(enabled = fullView == null && !listOpen && !settingsOpen && !canBackClean && WebState.opener[webView]?.let { it in WebState.tabs } == true) {
        closeTab(webView)
    }
    // At the first page / the bookmarks: Back twice (within 2 s) leaves the Web tab.
    var lastBack by remember { mutableStateOf(0L) }
    BackHandler(enabled = fullView == null && !listOpen && !settingsOpen && !canBackClean && WebState.opener[webView]?.let { it in WebState.tabs } != true) {
        val now = System.currentTimeMillis()
        if (now - lastBack < 2000) onLeave()
        else { lastBack = now; Toast.makeText(context, "Press Back again to leave Web", Toast.LENGTH_SHORT).show() }
    }
    // A button that did not react: reload the page and tap it again (once per button within 20 s).
    val noReact by WebState.noReaction.collectAsStateWithLifecycle()
    LaunchedEffect(noReact) {
        val t = noReact ?: return@LaunchedEffect
        WebState.noReaction.value = null
        val now = System.currentTimeMillis()
        if (lastRetry.first == t && now - lastRetry.second < 20_000) return@LaunchedEffect
        lastRetry = t to now
        pendingClick = t
        val msg = "⟳ The page didn't react — reloading and selecting $t…"
        note = msg; main.postDelayed({ if (note == msg) note = null }, 5000)
        webView.reload()
    }
    // Every video found is also kept in 🎬 Grabbed (with the page's title and the time).
    LaunchedEffect(Unit) {
        androidx.compose.runtime.snapshotFlow { Triple(found.toList(), title, pageName) }.collect { (l, _, _) ->
            if (l.isNotEmpty()) {
                if (pageName.isBlank()) WebState.webView?.let { fetchName(it) }
                Grabbed.merge(WebState.pageUrl, WebState.visitStart, l, bestName())
            }
        }
    }
    // ▶ Smart play: 2–3 s check, then ask (10 s → open the clean player) or open at once.
    LaunchedEffect(smart) {
        val c = smart ?: return@LaunchedEffect
        kotlinx.coroutines.delay(2500)
        if (smart !== c) return@LaunchedEffect
        if (c.blocked) { kotlinx.coroutines.delay(6000); if (smart === c) smart = null; return@LaunchedEffect }
        if (WebStore.smartPlay.value == "auto") { smart = null; openTab(c.url, referer = c.page, player = true) }
        else smartReady = true
    }
    // In a clean player tab: when the video is found, offer the 3 choices once (best quality first).
    LaunchedEffect(found.size, webView) {
        val wv = webView
        if (wv !in WebState.playerTabs || wv in WebState.offered || found.none { !it.protectedDrm }) return@LaunchedEffect
        kotlinx.coroutines.delay(1500)
        if (webView !== wv || wv in WebState.offered) return@LaunchedEffect
        WebState.offered += wv
        choose = found.filter { !it.protectedDrm }.maxByOrNull { it.height }
    }
    // An address sent to the Web tab (Open with, Share, welcome screen).
    val pending by WebStore.pendingUrl.collectAsStateWithLifecycle()
    LaunchedEffect(pending) { pending?.let { WebStore.pendingUrl.value = null; go(it) } }

    // First visit: start page.
    remember {
        if (WebState.pageUrl.isBlank()) when (WebStore.startPage.value) {
            "last" -> WebStore.lastUrl.takeIf { it.isNotBlank() }?.let { main.post { go(it) } }
            "search" -> main.post { go("https://duckduckgo.com/") }
        }
        true
    }

    fun act(v: FoundVideo, what: Int) {
        if (v.kind == "BLOB") {
            Toast.makeText(context, "🎞 This video plays only inside the page (blob) — Nova can't grab a direct link to it.", Toast.LENGTH_LONG).show()
            return
        }
        if (v.protectedDrm) {
            Toast.makeText(context, "🔒 This video is protected (DRM): it can only play on the website.", Toast.LENGTH_LONG).show()
            return
        }
        val host = Uri.parse(v.url).host ?: return
        val pageUri = Uri.parse(v.page)
        val headers = linkedMapOf(
            "User-Agent" to (webView.settings.userAgentString ?: ""),
            "Referer" to v.page,
            "Origin" to "${pageUri.scheme}://${pageUri.host}",
        )
        CookieManager.getInstance().getCookie(v.url)?.let { headers["Cookie"] = it }
        app.storage.setLinkHeaders(host, app.storage.linkHeaders(host) + headers.filterValues { it.isNotBlank() })
        com.nova.iptv.data.LinkGrab.set(headers)
        val name = v.title.ifBlank { bestName() }.ifBlank { pageUri.host ?: "Video" }.let { if (v.height > 0) "$it (${v.height}p)" else it }
        if (what in setOf(0, 1, 3, 4)) WebHistory.add(v.url, name, v.page) // every genuine play/cast/download&watch — not a plain ⬇ Download
        when (what) {
            3 -> com.nova.iptv.data.Cast.open(
                context,
                com.nova.iptv.player.PlayItem(
                    com.nova.iptv.data.SavedItem(com.nova.iptv.data.ItemType.MOVIE, v.url, name, accountId = "link"),
                    v.url, isLive = false, temporary = true,
                ),
                0,
            )
            4 -> LinkActions.downloadAndStream(context, v.url, name)
            0 -> LinkActions.play(context, v.url, name)
            1 -> LinkActions.downloadAndWatch(context, v.url, name)
            else -> {
                LinkActions.download(context, v.url, name)
                Toast.makeText(context, "⬇ Download started: $name — see it in ⬇ Downloads", Toast.LENGTH_LONG).show()
            }
        }
    }

    // ---- 🎬 grabbed videos: this page first, then earlier pages (kept until you clear them). Given its own
    // non-overlapping slice of the screen by the caller (a side column in landscape, a bottom section in
    // portrait) — it just fills whatever [modifier] it's handed, same list either way.
    @Composable
    fun GrabbedPanel(modifier: Modifier) {
        val cur = found.sortedWith(
            compareBy<FoundVideo> { it.protectedDrm }
                .thenBy { testResults[it.key] == false } // failed tests sink to the bottom
                .thenByDescending { it.height }
                .thenBy { it.kind != "HLS" },
        )
        fun testAll() {
            val targets = cur.filter { it.kind != "BLOB" && !it.protectedDrm }
            if (targets.isEmpty()) return
            testing = true
            CoroutineScope(Dispatchers.IO).launch {
                targets.forEach { v ->
                    val ok = runCatching {
                        app.http.newCall(okhttp3.Request.Builder().url(v.url).header("Range", "bytes=0-1023").build())
                            .execute().use { it.isSuccessful || it.code == 206 }
                    }.getOrDefault(false)
                    main.post { testResults[v.key] = ok }
                }
                main.post { testing = false }
            }
        }
        val curKeys = cur.map { it.key }.toSet()
        // Grouped by page, but the group itself is placed by its newest video — so whichever page you
        // visited most recently always sits closest to the top, never buried under an older one.
        val earlier = grabbed.filter { it.key !in curKeys }.groupBy { it.page }
            .toList().sortedByDescending { (_, vids) -> vids.maxOf { it.at } }
        val df = remember { java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.getDefault()) }
        @Composable
        fun row(v: FoundVideo) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                FocusBox(onClick = { if (v.protectedDrm) act(v, 0) else choose = v }, modifier = Modifier.weight(1f)) {
                    Row(Modifier.padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            v.quality, fontWeight = FontWeight.Bold, fontSize = 12.sp,
                            color = if (v.height >= 1080) Color(0xFF00210B) else Color.White,
                            modifier = Modifier.background(
                                when { v.height >= 1080 -> Color(0xFF2EE66B); v.height >= 720 -> Color(0xFF3D6FB8); else -> Color(0xFF555555) },
                                RoundedCornerShape(5.dp),
                            ).padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                        Column(Modifier.weight(1f).padding(start = 8.dp)) {
                            Text(v.title.ifBlank { bestName() }.ifBlank { "Video" }, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                "🕒 " + (if (v.at > 0) df.format(java.util.Date(v.at)) else "now") + " · " +
                                    (if (v.protectedDrm) "only on the website" else v.info.ifBlank { v.kind }) +
                                    (when (testResults[v.key]) { true -> " · ✓ tested"; false -> " · ✗ did not respond"; null -> "" }),
                                fontSize = 11.sp,
                                color = if (testResults[v.key] == false) Color(0xFFFF8A80) else Color(0xFFAAAAAA), maxLines = 1,
                            )
                        }
                    }
                }
                SmallButton("✕", { Grabbed.remove(v); found.removeAll { it.key == v.key } })
            }
        }
        Column(
            modifier.blockTaps()
                .background(Color(0xCC15191F))
                .border(1.dp, Color(0xFF2EE66B))
                .padding(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("🎬 Grabbed videos (${cur.size + earlier.sumOf { it.second.size }})", fontWeight = FontWeight.Bold, fontSize = 15.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                // Icon-only here (no text): this panel can be a narrow ~30%-width side column in landscape, and
                // text labels on these two buttons were squeezing the title (and even the ✕ below) off entirely.
                if (cur.size > 1) SmallButton(if (testing) "🧪…" else "🧪", { if (!testing) testAll() })
                if (grabbed.isNotEmpty() || cur.isNotEmpty()) SmallButton("🗑", { clearAsk = true })
                SmallButton("✕", { listOpen = false })
            }
            val listState = androidx.compose.foundation.lazy.rememberLazyListState()
            LazyColumn(
                Modifier.fillMaxWidth().weight(1f).scrollBar(listState).scrollBarLeft(listState).padding(horizontal = 12.dp),
                state = listState,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                item {
                    Text("THIS PAGE" + (if (title.isNotBlank()) " · " + title.substringBefore(" » ") else ""), fontSize = 11.sp, color = Color(0xFF2EE66B),
                        fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
                    if (cur.isEmpty()) Text("No video found yet on this page — start the video, then look again.", fontSize = 12.sp, color = Color(0xFFAAAAAA))
                }
                itemsIndexed(cur) { _, v -> row(v) }
                earlier.forEach { (page, vids) ->
                    item {
                        FocusBox(onClick = { listOpen = false; go(page) }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
                            Text("EARLIER · " + vids.first().title.ifBlank { "Video" } + " · " + (Uri.parse(page).host ?: "") + "  ›",
                                fontSize = 11.sp, color = Color(0xFF2EE66B), fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp))
                        }
                    }
                    itemsIndexed(vids) { _, v -> row(v) }
                }
            }
        }
    }

    if (!unlocked) {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("🔒 The Web tab is locked with the PIN", fontSize = 16.sp)
                SmallButton("Enter the PIN", { PinGate.require(true) { unlocked = true } })
            }
        }
        return
    }

    val hideAddress = WebStore.flag("hideAddress") && kids != "off" && !PinGate.unlocked(hasPin)
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Column(Modifier.fillMaxSize()) {
            if (compact) {
                // Phone sideways: ONE thin row (zone icons · address · ⟳ ← → 🎬 🛡 · ⋯), hidden while scrolling down.
                if (!barsHidden) Row(
                    Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(horizontal = 6.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text("Nova", color = Color(0xFF2EE66B), fontWeight = FontWeight.Bold, fontSize = 13.sp, modifier = Modifier.padding(end = 2.dp))
                    listOf(Tab.LIVE to "📺", Tab.FILMS to "🎬", Tab.SERIES to "🎞").forEach { (t, icon) ->
                        FocusBox(onClick = { if (vm.accounts.value.isEmpty()) onLeave() else vm.setTab(t) }, shape = RoundedCornerShape(10.dp)) {
                            Text(icon, fontSize = 15.sp, modifier = Modifier.padding(horizontal = 5.dp, vertical = 3.dp))
                        }
                    }
                    Text("🌐", fontSize = 14.sp, modifier = Modifier.background(Color(0xFF2EE66B), RoundedCornerShape(10.dp)).padding(horizontal = 7.dp, vertical = 2.dp))
                    if (!hideAddress) Box(Modifier.weight(1f)) {
                        TvTextField(
                            value = address, onValueChange = { address = it }, singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = { Text("Web address", maxLines = 1) },
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                            onSubmit = { go(address) },
                        )
                    } else Spacer(Modifier.weight(1f))
                    // The address box above keeps its own fixed space; everything after it (⟳ ← → 🎬 🛡 ⋯) now
                    // slides sideways on its own when there isn't room for all of it, instead of the extra
                    // buttons being silently cut off at the screen edge with no way to reach them.
                    Row(
                        Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FocusBox(
                            onClick = { reloadClean() },
                            modifier = Modifier.background(Color(0x212EE66B), RoundedCornerShape(12.dp)).border(1.dp, Color(0x8C2EE66B), RoundedCornerShape(12.dp)),
                            shape = RoundedCornerShape(12.dp),
                        ) { Text("⟳", fontSize = 15.sp, color = Color(0xFF2EE66B), maxLines = 1, softWrap = false, modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)) }
                        FocusBox(onClick = { goBackClean() }, onLongClick = { histOpen = true }, shape = RoundedCornerShape(12.dp)) {
                            Text("←", fontSize = 14.sp, modifier = Modifier.background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(12.dp)).padding(horizontal = 8.dp, vertical = 3.dp))
                        }
                        FocusBox(onClick = { if (histCanFwd()) histGo(1) else Toast.makeText(context, "No next page", Toast.LENGTH_SHORT).show() }, shape = RoundedCornerShape(12.dp)) {
                            Text("→", fontSize = 14.sp, modifier = Modifier.background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(12.dp)).padding(horizontal = 8.dp, vertical = 3.dp))
                        }
                        FocusBox(onClick = { listOpen = !listOpen }, shape = RoundedCornerShape(12.dp)) {
                            Text("🎬 ${found.size}", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = if (found.isNotEmpty()) Color(0xFF00210B) else Color.White, maxLines = 1,
                                modifier = Modifier.background(if (found.isNotEmpty()) Color(0xFF2EE66B) else MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(12.dp))
                                    .padding(horizontal = 7.dp, vertical = 3.dp))
                        }
                        FocusBox(onClick = { shieldOpen = true }, shape = RoundedCornerShape(12.dp)) {
                            Text(if (adLevel == "off" || site() in allow) "🛡 off" else "🛡 ${blocked + removedBoxes}", fontSize = 12.sp, color = Color(0xFFBFF5D3), maxLines = 1,
                                modifier = Modifier.background(Color(0xFF0F2A1C), RoundedCornerShape(12.dp)).padding(horizontal = 7.dp, vertical = 3.dp))
                        }
                        Box {
                            FocusBox(onClick = { moreOpen = true }, shape = RoundedCornerShape(12.dp)) {
                                Text("⋯", fontSize = 15.sp, modifier = Modifier.background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(12.dp)).padding(horizontal = 9.dp, vertical = 2.dp))
                            }
                            val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
                            androidx.compose.material3.DropdownMenu(expanded = moreOpen, onDismissRequest = { moreOpen = false }) {
                                val marked = bookmarks.any { it.url == WebState.pageUrl }
                                androidx.compose.material3.DropdownMenuItem(text = { Text(if (marked) "★ Bookmarked" else "☆ Bookmark this page") }, onClick = {
                                    moreOpen = false
                                    if (showPage && WebState.pageUrl.isNotBlank()) {
                                        if (WebStore.flag("pinSettings")) PinGate.require(hasPin) { WebStore.toggleBookmark(title, WebState.pageUrl) }
                                        else WebStore.toggleBookmark(title, WebState.pageUrl)
                                    }
                                })
                                androidx.compose.material3.DropdownMenuItem(text = { Text("★ Bookmarks list") }, onClick = { moreOpen = false; showPage = false; listOpen = false })
                                androidx.compose.material3.DropdownMenuItem(text = { Text("▢ Tabs (${WebState.tabs.size})") }, onClick = { moreOpen = false; tabsOpen = true })
                                androidx.compose.material3.DropdownMenuItem(text = { Text("📋 Paste & go") }, onClick = {
                                    moreOpen = false
                                    clipboard.getText()?.text?.trim()?.takeIf { it.isNotEmpty() }?.let { go(it) }
                                        ?: Toast.makeText(context, "Nothing copied yet", Toast.LENGTH_SHORT).show()
                                })
                                androidx.compose.material3.DropdownMenuItem(text = { Text("Go › (open the address)") }, onClick = { moreOpen = false; go(address) })
                                androidx.compose.material3.DropdownMenuItem(text = { Text(if (scanning) "🔎 Scanning…" else "🔎 Scan servers") }, onClick = { moreOpen = false; scanServers() })
                                androidx.compose.material3.DropdownMenuItem(text = { Text("⚙ Browser settings") }, onClick = {
                                    moreOpen = false
                                    if (WebStore.flag("pinSettings")) PinGate.require(hasPin) { settingsOpen = true } else settingsOpen = true
                                })
                            }
                        }
                    }
                }
            } else {
            // ---- row 2: the web address
                if (!hideAddress) {
                    // The address box, then ⟳ · Paste · Go as their own buttons (one press → on the remote reaches them).
                    // The buttons get their room first (never wrapped); the address box takes what is left.
                    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)) {
                        val narrow = maxWidth < 600.dp
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            // TvTextField puts its modifier on the inner field: the weight goes on this box instead.
                            Box(Modifier.weight(1f)) {
                                TvTextField(
                                    value = address, onValueChange = { address = it }, singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                    placeholder = { Text("Search or type a web address", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                                    onSubmit = { go(address) },
                                )
                            }
                            FocusBox(
                                onClick = { reloadClean() },
                                modifier = Modifier.background(Color(0x212EE66B), RoundedCornerShape(14.dp)).border(1.dp, Color(0x8C2EE66B), RoundedCornerShape(14.dp)),
                                shape = RoundedCornerShape(14.dp),
                            ) {
                                Text("⟳", fontSize = 18.sp, color = Color(0xFF2EE66B), maxLines = 1, softWrap = false,
                                    modifier = Modifier.padding(horizontal = if (narrow) 10.dp else 12.dp, vertical = 6.dp))
                            }
                            PasteButton(iconOnly = narrow) { go(it) }
                            FocusBox(onClick = { go(address) }, modifier = Modifier.background(Color(0xFF2EE66B), RoundedCornerShape(14.dp)), shape = RoundedCornerShape(14.dp)) {
                                Text("Go ›", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Color(0xFF00210B), maxLines = 1, softWrap = false,
                                    modifier = Modifier.padding(horizontal = if (narrow) 10.dp else 14.dp, vertical = 7.dp))
                            }
                        }
                    }
                }
                // ---- row 3: the buttons
                Row(
                    Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).horizontalScroll(rememberScrollState())
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    FocusBox(onClick = { goBackClean() }, onLongClick = { histOpen = true }, shape = RoundedCornerShape(16.dp), modifier = Modifier.padding(horizontal = 2.dp)) {
                        // Same grey button as →, ☆, ★ List (long press = this tab's history).
                        Text("←", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(16.dp)).padding(horizontal = 12.dp, vertical = 6.dp))
                    }
                    SmallButton("→", { if (histCanFwd()) histGo(1) else Toast.makeText(context, "No next page", Toast.LENGTH_SHORT).show() })
                    val marked = bookmarks.any { it.url == WebState.pageUrl }
                    SmallButton(if (marked) "★" else "☆", {
                        if (showPage && WebState.pageUrl.isNotBlank()) {
                            if (WebStore.flag("pinSettings")) PinGate.require(hasPin) { WebStore.toggleBookmark(title, WebState.pageUrl) }
                            else WebStore.toggleBookmark(title, WebState.pageUrl)
                        }
                    })
                    SmallButton("★ List", { showPage = false; listOpen = false })
                    key(tabsVersion) { SmallButton("▢ ${WebState.tabs.size}", { tabsOpen = true }) }
                    Chip("🎬 ${found.size}" + if (grabbed.size > found.size) " · ${grabbed.size}" else "", found.isNotEmpty(), { listOpen = !listOpen })
                    FocusBox(onClick = { shieldOpen = true }, modifier = Modifier.background(Color(0xFF0F2A1C), RoundedCornerShape(14.dp)), shape = RoundedCornerShape(14.dp)) {
                        Text(
                            if (adLevel == "off" || site() in allow) "🛡 off" else "🛡 ${blocked + removedBoxes}" + if (site() in hideOff) " ◐" else "",
                            fontSize = 13.sp, color = Color(0xFFBFF5D3), modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }
                    if (kids != "off") Text("👶", fontSize = 15.sp)
                    if (showPage && WebState.pageUrl.isNotBlank()) SmallButton(if (myBlocked.any { it.host == site() }) "✅ Unblock" else "🚫 Block", {
                        if (myBlocked.any { it.host == site() }) { AdBlock.restore(site()); Toast.makeText(context, "✅ ${site()} unblocked", Toast.LENGTH_SHORT).show() }
                        else confirmBlock = site()
                    })
                    SmallButton("📜 History", { historyOpen = true })
                    // Page zoom — scales the page's text size; remembered across all pages until changed again.
                    var zoomTick by remember { mutableIntStateOf(0) }
                    fun setZoom(v: Int) {
                        WebStore.textZoom = v
                        WebState.tabs.forEach { it.settings.textZoom = WebStore.textZoom }
                        zoomTick++
                    }
                    key(zoomTick) {
                        SmallButton("－", { setZoom(WebStore.textZoom - 10) })
                        Text("${WebStore.textZoom}%", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        SmallButton("＋", { setZoom(WebStore.textZoom + 10) })
                    }
                    SmallButton(if (scanning) "🔎 $scanStatus" else "🔎 Scan", { scanServers() })
                    SmallButton("⚙", {
                        if (WebStore.flag("pinSettings")) PinGate.require(hasPin) { settingsOpen = true } else settingsOpen = true
                    })
                }
            }
            note?.let {
                Text(it, fontSize = 12.sp, color = Color(0xFFFFD08A),
                    modifier = Modifier.fillMaxWidth().background(Color(0xFF2A2112)).padding(horizontal = 12.dp, vertical = 4.dp))
            }
            // The Grabbed-videos panel used to float on top of the page (builds 111-116 kept hardening that
            // overlay against stray clicks leaking through to the page beneath). Now, while it's open, it gets
            // its own non-overlapping slice of the screen instead — a column on the right in landscape, a
            // section at the bottom in portrait — so there is no shared pixel left for a click to pass through.
            val pageContent: @Composable () -> Unit = {
                // The web page only takes its own space (it is not shown at all on the bookmarks page).
                if (showPage) Row(Modifier.fillMaxSize()) {
                    key(webView) {
                        // A real, opaque-to-input Android View sits directly on top of the WebView — in the
                        // SAME view hierarchy, not just Compose — and is shown exactly while any panel/popup
                        // above the page is open. Being a genuine sibling View placed after the WebView, it is
                        // hit-tested and gets both touch AND focus/D-pad clicks first, so NOTHING from a tap on
                        // a panel/popup (touch, mouse, or a remote's click-by-cursor) can ever reach the page
                        // underneath, regardless of timing — stronger than the touch-listener-only approach.
                        val blockerHolder = remember { arrayOfNulls<View>(1) }
                        AndroidView(
                            factory = { ctx ->
                                FrameLayout(ctx).apply {
                                    addView(
                                        webView.also { (it.parent as? ViewGroup)?.removeView(it) },
                                        FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
                                    )
                                    val blocker = View(ctx).apply {
                                        isClickable = true
                                        isFocusable = true
                                        isFocusableInTouchMode = true
                                        visibility = View.GONE
                                        setOnTouchListener { _, _ -> true }
                                    }
                                    addView(blocker, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                                    blockerHolder[0] = blocker
                                }
                            },
                            update = {
                                val blocker = blockerHolder[0] ?: return@AndroidView
                                if (overlayOpen) {
                                    blocker.visibility = View.VISIBLE
                                    blocker.requestFocus()
                                } else {
                                    blocker.visibility = View.GONE
                                }
                            },
                            modifier = Modifier.weight(1f).fillMaxSize().clipToBounds(),
                        )
                    }
                    WebScrollBar(webView)
                }
                // Opening a page: the old one is covered (never shown under the new address); a problem says why, with ⟳ Retry.
                navCover?.let { target ->
                    if (showPage) {
                        LaunchedEffect(target, navProblem) {
                            if (navProblem == null) { kotlinx.coroutines.delay(20_000); if (navCover == target && navProblem == null) navProblem = "The page didn't answer in 20 s." }
                        }
                        Column(
                            Modifier.fillMaxSize().blockTaps().background(MaterialTheme.colorScheme.background).padding(24.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            val problem = navProblem
                            Text(if (problem == null) "Opening ${Uri.parse(target).host ?: target}…" else "⚠ Couldn't open the page", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                            Text(target, fontSize = 11.sp, color = Color(0xFF999999), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (problem == null) androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth(0.5f))
                            else {
                                Text(problem, fontSize = 13.sp, color = Color(0xFFFFB74D))
                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    SmallButton("⟳ Retry", { go(target) })
                                    SmallButton("Open anyway", { WebState.allowOnce = AdBlock.siteOf(Uri.parse(target).host); go(target) })
                                    SmallButton("✕ Close", { navCover = null; navProblem = null; address = webView.url.orEmpty() })
                                }
                            }
                        }
                    }
                }
                if (!showPage) StartPage(bookmarks, offer, onOpen = { go(it) }, onRestore = { restoreListOpen = true },
                    canEdit = { f -> if (WebStore.flag("pinSettings")) PinGate.require(hasPin, f) else f() })
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
                if (listOpen) {
                    if (maxWidth > maxHeight) {
                        Row(Modifier.fillMaxSize()) {
                            Box(Modifier.weight(0.7f).fillMaxHeight()) { pageContent() }
                            GrabbedPanel(Modifier.weight(0.3f).fillMaxHeight())
                        }
                    } else {
                        Column(Modifier.fillMaxSize()) {
                            Box(Modifier.weight(0.55f).fillMaxWidth()) { pageContent() }
                            GrabbedPanel(Modifier.weight(0.45f).fillMaxWidth())
                        }
                    }
                } else {
                    Box(Modifier.fillMaxSize()) { pageContent() }
                }
            }
        }

        // ---- "⌄ bars": brings the hidden bars back
        if (compact && barsHidden) {
            FocusBox(
                onClick = { barsHidden = false },
                modifier = Modifier.align(Alignment.TopCenter).background(Color(0xE62B2F36), RoundedCornerShape(bottomStart = 10.dp, bottomEnd = 10.dp)),
                shape = RoundedCornerShape(bottomStart = 10.dp, bottomEnd = 10.dp),
            ) { Text("⌄ bars", fontSize = 12.sp, color = Color(0xFFCCCCCC), modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp)) }
        }

        // ---- 🔎 scan progress: a small status pill while it runs in its hidden tab — the page itself stays usable.
        if (scanning) {
            Text(
                "🔎 $scanStatus", fontSize = 12.sp, color = Color.White,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 8.dp)
                    .background(Color(0xDD173A2A), RoundedCornerShape(10.dp))
                    .border(1.dp, Color(0xFF2EE66B), RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }
        // ---- 🔎 scan results: just what this scan found, separate from the full Grabbed-videos list.
        if (scanResultsOpen) {
            androidx.compose.ui.window.Dialog(onDismissRequest = { scanResultsOpen = false }) {
                Column(
                    Modifier.background(MaterialTheme.colorScheme.surface, RoundedCornerShape(14.dp))
                        .border(2.dp, Color(0xFF2EE66B), RoundedCornerShape(14.dp)).padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("🔎 Scan found ${scanResults.size} stream" + if (scanResults.size == 1) "" else "s", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    Text("Tap one to play / download it.", fontSize = 12.sp, color = Color(0xFFAAAAAA))
                    scanResults.forEach { v ->
                        FocusBox(onClick = { scanResultsOpen = false; choose = v }, modifier = Modifier.fillMaxWidth()) {
                            Text("[${v.kind}] " + v.info, fontSize = 14.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp))
                        }
                    }
                    FocusBox(onClick = { scanResultsOpen = false }, modifier = Modifier.fillMaxWidth()) {
                        Text("✕  Close", fontSize = 14.sp, color = Color(0xFFAAAAAA), modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
                    }
                }
            }
        }

        if (clearAsk) {
            androidx.compose.ui.window.Dialog(onDismissRequest = { clearAsk = false }) {
                Column(
                    Modifier.background(MaterialTheme.colorScheme.surface, RoundedCornerShape(14.dp))
                        .border(2.dp, Color(0xFFFF8A80), RoundedCornerShape(14.dp)).padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("🗑 Clear all grabbed videos?", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    Text("${grabbed.size} videos from ${grabbed.map { it.page }.distinct().size} pages. Downloaded files are not touched.",
                        fontSize = 12.sp, color = Color(0xFFAAAAAA))
                    FocusBox(onClick = { clearAsk = false; Grabbed.clear(false); found.clear() }, modifier = Modifier.fillMaxWidth().background(Color(0xFF3A1A1A), RoundedCornerShape(10.dp))) {
                        Text("🗑  Clear all", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Color(0xFFFF8A80), modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp))
                    }
                    FocusBox(onClick = { clearAsk = false; Grabbed.clear(true) }, modifier = Modifier.fillMaxWidth()) {
                        Text("Clear only older than today", fontSize = 14.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp))
                    }
                    FocusBox(onClick = { clearAsk = false }, modifier = Modifier.fillMaxWidth()) {
                        Text("✕  Cancel", fontSize = 14.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp))
                    }
                }
            }
        }

        // ---- the 3 choices
        choose?.let { v ->
            androidx.compose.ui.window.Dialog(onDismissRequest = { choose = null }) {
                Column(
                    Modifier.background(MaterialTheme.colorScheme.surface, RoundedCornerShape(14.dp))
                        .border(2.dp, Color(0xFF2EE66B), RoundedCornerShape(14.dp)).padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("[${v.quality}] " + v.title.ifBlank { bestName() }.ifBlank { "Video" }, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    Text((v.info.ifBlank { v.kind }) + " · from " + (Uri.parse(v.page).host ?: ""), fontSize = 11.sp, color = Color(0xFFAAAAAA))
                    listOf("▶  Play now", "⬇▶  Download & watch", "⬇  Download only", "📤  Send to a device…", "⬇📺  Download here & stream to TV").forEachIndexed { i, label ->
                        // Closes at once; the shared blocker (above) keeps swallowing clicks for 1 s after
                        // ANY close, so a straggling touch/click from this same tap still can't reach the page.
                        FocusBox(onClick = { choose = null; listOpen = false; act(v, i) }, modifier = Modifier.fillMaxWidth()) {
                            Text(label, fontSize = 14.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp))
                        }
                    }
                    FocusBox(onClick = { choose = null }, modifier = Modifier.fillMaxWidth()) {
                        Text(if (webView in WebState.playerTabs) "Keep the site's player" else "Cancel", fontSize = 14.sp, color = Color(0xFFAAAAAA),
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
                    }
                }
            }
        }

        // ---- 🛡 this site: page hiding / all blocking on or off
        if (shieldOpen) {
            val st = site()
            androidx.compose.ui.window.Dialog(onDismissRequest = { shieldOpen = false }) {
                Column(
                    Modifier.background(MaterialTheme.colorScheme.surface, RoundedCornerShape(14.dp))
                        .border(2.dp, Color(0xFF2EE66B), RoundedCornerShape(14.dp)).padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("🛡 $st", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    Text("${blocked} addresses blocked · ${removedBoxes} boxes removed on this page", fontSize = 12.sp, color = Color(0xFFAAAAAA))
                    Text("A menu or part of the page missing? Turn page hiding off for this site — ad addresses stay blocked.",
                        fontSize = 12.sp, color = Color(0xFFAAAAAA))
                    fun pin(f: () -> Unit) = if (WebStore.flag("pinSettings")) PinGate.require(hasPin, f) else f()
                    FocusBox(onClick = { shieldOpen = false; pin { WebStore.toggleHideOff(st); webView.reload() } }, modifier = Modifier.fillMaxWidth()) {
                        Text(if (st in hideOff) "◐  Turn page hiding back ON for $st" else "◐  Turn page hiding OFF for $st (keep blocking ads)",
                            fontSize = 14.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp))
                    }
                    FocusBox(onClick = { shieldOpen = false; pin { WebStore.toggleAllowSite(st); webView.reload() } }, modifier = Modifier.fillMaxWidth()) {
                        Text(if (st in allow) "🛡  Turn all blocking back ON for $st" else "🛡  Turn ALL blocking off for $st",
                            fontSize = 14.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp))
                    }
                    FocusBox(onClick = { shieldOpen = false }, modifier = Modifier.fillMaxWidth()) {
                        Text("✕  Close", fontSize = 14.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp))
                    }
                }
            }
        }

        // ---- ▶ Smart play panel (checking / blocked) and question (10 s → open the clean player)
        smart?.let { c ->
            if (!smartReady) Column(
                Modifier.align(Alignment.BottomCenter).blockTaps().padding(12.dp).fillMaxWidth().widthIn(max = 560.dp)
                    .background(Color(0xF21D2229), RoundedCornerShape(14.dp))
                    .border(1.dp, if (c.blocked) Color(0x99FF8A80) else Color(0x662EE66B), RoundedCornerShape(14.dp)).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                if (c.blocked) {
                    Text("⚠ ${c.name} is blocked by your connection", fontWeight = FontWeight.Bold, fontSize = 14.sp, color = Color.White)
                    Text("${c.host} can't be reached on this line — pick another server.", fontSize = 12.sp, color = Color(0xFFBBBBBB))
                    if (c.others.isNotEmpty()) Text("Other servers on this page: " + c.others.take(8).joinToString(" · "), fontSize = 12.sp, color = Color(0xFF2EE66B))
                } else {
                    Text("🔎 Preparing ${c.name}…  ${c.host}", fontWeight = FontWeight.Bold, fontSize = 14.sp, color = Color.White)
                    Text("✅ Not an ad / malicious / adult address", fontSize = 12.sp, color = Color(0xFFBBBBBB))
                    Text("✅ Not blocked by your connection", fontSize = 12.sp, color = Color(0xFFBBBBBB))
                    Text("⏳ Getting the player ready…", fontSize = 12.sp, color = Color(0xFFBBBBBB))
                }
                Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) { SmallButton("✕", { smart = null }) }
            } else {
                var left by remember(c) { mutableIntStateOf(10) }
                LaunchedEffect(c) {
                    while (left > 0) { kotlinx.coroutines.delay(1000); left-- }
                    if (smart === c) { smart = null; smartReady = false; openTab(c.url, referer = c.page, player = true) }
                }
                androidx.compose.ui.window.Dialog(onDismissRequest = { smart = null; smartReady = false }) {
                    Column(
                        Modifier.background(MaterialTheme.colorScheme.surface, RoundedCornerShape(14.dp))
                            .border(2.dp, Color(0xFF2EE66B), RoundedCornerShape(14.dp)).padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("▶ ${c.name} is ready", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                        Text("${c.host} · checked & filtered", fontSize = 12.sp, color = Color(0xFFAAAAAA))
                        Box(Modifier.fillMaxWidth().background(Color(0xFF262B33), RoundedCornerShape(3.dp))) {
                            Box(Modifier.fillMaxWidth(left / 10f).heightIn(min = 5.dp).background(Color(0xFF2EE66B), RoundedCornerShape(3.dp)))
                        }
                        Text("Opening the clean player in $left s", fontSize = 11.sp, color = Color(0xFF999999))
                        FocusBox(onClick = { smart = null; smartReady = false; openTab(c.url, referer = c.page, player = true) },
                            modifier = Modifier.fillMaxWidth().background(Color(0xFF2EE66B), RoundedCornerShape(10.dp))) {
                            Text("▶  Open clean player", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Color(0xFF00210B),
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp))
                        }
                        FocusBox(onClick = { smart = null; smartReady = false }, modifier = Modifier.fillMaxWidth()) {
                            Text("↳  Stay in the page", fontSize = 14.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp))
                        }
                    }
                }
            }
        }

        // ---- "Open this link in a new tab?" (10 s, then Cancel)
        askTab?.let { link ->
            var left by remember(link) { mutableIntStateOf(10) }
            LaunchedEffect(link) {
                while (left > 0) { kotlinx.coroutines.delay(1000); left-- }
                if (askTab == link) askTab = null
            }
            val lu = Uri.parse(link)
            val same = AdBlock.siteOf(lu.host) == site()
            androidx.compose.ui.window.Dialog(onDismissRequest = { askTab = null }) {
                Column(
                    Modifier.background(MaterialTheme.colorScheme.surface, RoundedCornerShape(14.dp))
                        .border(2.dp, Color(0xFF2EE66B), RoundedCornerShape(14.dp)).padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Open this link in a new tab?", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    Text((lu.host ?: "") + " — " + if (same) "same site" else "other site", fontSize = 13.sp,
                        color = if (same) Color(0xFF2EE66B) else Color(0xFFFFB74D))
                    Text(link, fontSize = 11.sp, color = Color(0xFF999999), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Box(Modifier.fillMaxWidth().background(Color(0xFF262B33), RoundedCornerShape(3.dp))) {
                        Box(Modifier.fillMaxWidth(left / 10f).heightIn(min = 5.dp).background(Color(0xFF2EE66B), RoundedCornerShape(3.dp)))
                    }
                    Text("Cancel in $left s", fontSize = 11.sp, color = Color(0xFF999999))
                    FocusBox(onClick = { askTab = null; openTab(link) }, modifier = Modifier.fillMaxWidth().background(Color(0xFF2EE66B), RoundedCornerShape(10.dp))) {
                        Text("▢  Open in new tab", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Color(0xFF00210B), modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp))
                    }
                    FocusBox(onClick = { askTab = null; go(link) }, modifier = Modifier.fillMaxWidth()) {
                        Text("↳  Open here", fontSize = 14.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp))
                    }
                    if (!same) FocusBox(onClick = {
                        askTab = null
                        AdBlock.block(lu.host, site())?.let { undoBlock = it }
                        blocked++
                    }, modifier = Modifier.fillMaxWidth().background(Color(0xFF5A2230), RoundedCornerShape(10.dp)).border(1.dp, Color(0xFFFF8A80), RoundedCornerShape(10.dp))) {
                        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                            Text("⛔  Block this address (ad / scam)", fontSize = 14.sp, fontWeight = FontWeight.Bold)
                            Text("${AdBlock.siteOf(lu.host)} and its sub-addresses never open again (Web ⚙ › My blocked addresses to restore)",
                                fontSize = 11.sp, color = Color(0xFFFFC9C2))
                        }
                    }
                    FocusBox(onClick = { askTab = null }, modifier = Modifier.fillMaxWidth()) {
                        Text("✕  Cancel", fontSize = 14.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp))
                    }
                }
            }
        }

        // ---- ⛔ just blocked: note with Undo (6 s)
        undoBlock?.let { h ->
            LaunchedEffect(h) { kotlinx.coroutines.delay(6000); if (undoBlock == h) undoBlock = null }
            androidx.compose.ui.window.Popup(alignment = Alignment.BottomCenter, offset = androidx.compose.ui.unit.IntOffset(0, -60)) {
                Row(
                    Modifier.background(Color(0xEE222222), RoundedCornerShape(20.dp)).padding(start = 16.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("⛔ $h blocked — it won't open again", fontSize = 13.sp, color = Color.White)
                    FocusBox(onClick = { AdBlock.restore(h); undoBlock = null }) {
                        Text("Undo", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color(0xFF5FF2D6), modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp))
                    }
                }
            }
        }

        // ---- 🚫 Block this address? — Accept / Refuse, default Refuse after 10 s
        confirmBlock?.let { h ->
            var left by remember(h) { mutableIntStateOf(10) }
            LaunchedEffect(h) {
                while (left > 0) { kotlinx.coroutines.delay(1000); left-- }
                if (confirmBlock == h) confirmBlock = null
            }
            androidx.compose.ui.window.Dialog(onDismissRequest = { confirmBlock = null }) {
                Column(
                    Modifier.background(MaterialTheme.colorScheme.surface, RoundedCornerShape(14.dp))
                        .border(2.dp, Color(0xFFFF8A80), RoundedCornerShape(14.dp)).padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Block this address?", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    Text(h, fontSize = 13.sp, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, color = Color(0xFFFFB74D))
                    Text("Every page on $h will be blocked everywhere (Web ⚙ › My blocked addresses to restore it later).",
                        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Box(Modifier.fillMaxWidth().background(Color(0xFF262B33), RoundedCornerShape(3.dp))) {
                        Box(Modifier.fillMaxWidth(left / 10f).heightIn(min = 5.dp).background(Color(0xFFFF8A80), RoundedCornerShape(3.dp)))
                    }
                    Text("Refuses itself in $left s if you don't answer", fontSize = 11.sp, color = Color(0xFF999999))
                    FocusBox(onClick = {
                        AdBlock.block(h, site())
                        Toast.makeText(context, "🚫 $h blocked", Toast.LENGTH_SHORT).show()
                        confirmBlock = null; showPage = false; listOpen = false
                    }, modifier = Modifier.fillMaxWidth().background(Color(0xFF5A2230), RoundedCornerShape(10.dp)).border(1.dp, Color(0xFFFF8A80), RoundedCornerShape(10.dp))) {
                        Text("🚫  Accept — block it", fontSize = 14.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp))
                    }
                    FocusBox(onClick = { confirmBlock = null }, modifier = Modifier.fillMaxWidth().background(Color(0xFF2EE66B), RoundedCornerShape(10.dp))) {
                        Text("✕  Refuse — don't block", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Color(0xFF00210B), modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp))
                    }
                }
            }
        }

        // ---- long-press ←: this tab's history
        if (histOpen) {
            val h = WebState.histOf(webView)
            androidx.compose.ui.window.Dialog(onDismissRequest = { histOpen = false }) {
                Column(
                    Modifier.background(MaterialTheme.colorScheme.surface, RoundedCornerShape(14.dp)).padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text("History of this tab", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    Text("Redirect pages and blocked ad pages are not kept.", fontSize = 11.sp, color = Color(0xFF999999))
                    if (h.list.isEmpty()) Text("Nothing yet.", fontSize = 13.sp)
                    LazyColumn(Modifier.heightIn(max = 380.dp)) {
                        itemsIndexed(h.list.toList()) { i, u ->
                            FocusBox(onClick = { histOpen = false; histGo(i - h.idx) }, modifier = Modifier.fillMaxWidth()) {
                                Text("${i + 1} · " + (Uri.parse(u).host ?: "") + (Uri.parse(u).path?.takeIf { it.length > 1 }?.let { " " + it.take(60) } ?: "") +
                                    if (i == h.idx) "   ◀ you are here" else "",
                                    fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    color = if (i == h.idx) Color(0xFF2EE66B) else Color.Unspecified,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 7.dp))
                            }
                        }
                    }
                    SmallButton("✕ Close", { histOpen = false })
                }
            }
        }

        // ---- ▢ open tabs
        if (tabsOpen) {
            androidx.compose.ui.window.Dialog(onDismissRequest = { tabsOpen = false }) {
                key(tabsVersion) {
                    Column(
                        Modifier.background(MaterialTheme.colorScheme.surface, RoundedCornerShape(14.dp)).padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("▢ Open tabs (${WebState.tabs.size} of $MAX_TABS)", fontWeight = FontWeight.Bold, fontSize = 16.sp, modifier = Modifier.weight(1f))
                            SmallButton("✕", { tabsOpen = false })
                        }
                        WebState.tabs.toList().forEach { t ->
                            val u = WebState.urls[t].orEmpty()
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                FocusBox(
                                    onClick = { switchTo(t) },
                                    modifier = Modifier.weight(1f).let { if (t === webView) it.border(2.dp, Color(0xFF2EE66B), RoundedCornerShape(10.dp)) else it },
                                ) {
                                    Column(Modifier.padding(horizontal = 10.dp, vertical = 7.dp)) {
                                        Text((if (t in WebState.playerTabs) "▶ Player · " else "") + WebState.titles[t].orEmpty().ifBlank { if (u.isBlank()) "New tab" else Uri.parse(u).host ?: u },
                                            fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        if (u.isNotBlank()) Text(Uri.parse(u).host ?: "", fontSize = 11.sp, color = Color(0xFF999999), maxLines = 1)
                                    }
                                }
                                SmallButton("✕", { closeTab(t) }, warn = true)
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            SmallButton("＋ New tab", { openTab(null) })
                            if (WebState.tabs.size > 1) SmallButton("Close all others", { WebState.tabs.filter { it !== webView }.forEach { closeTab(it) } })
                        }
                    }
                }
            }
        }

        // ---- ⚙ browser settings
        if (settingsOpen) {
            androidx.compose.ui.window.Dialog(
                onDismissRequest = { settingsOpen = false },
                properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
            ) {
                Box(
                    Modifier.fillMaxWidth(0.94f).widthIn(max = 760.dp).heightIn(max = 900.dp)
                        .background(MaterialTheme.colorScheme.background, RoundedCornerShape(14.dp)).padding(6.dp),
                ) {
                    LazyColumn(Modifier.fillMaxWidth()) {
                        item {
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(8.dp)) {
                                Text("⚙ Browser settings", fontWeight = FontWeight.Bold, fontSize = 18.sp, modifier = Modifier.weight(1f))
                                SmallButton("✕", { settingsOpen = false })
                            }
                        }
                        item { WebSettingsContent(page = WebState.pageUrl.takeIf { showPage }, onPick = { settingsOpen = false; restoreListOpen = true }) }
                    }
                }
            }
        }

        // ---- 📜 played history
        if (historyOpen) {
            androidx.compose.ui.window.Dialog(onDismissRequest = { historyOpen = false }) {
                Box(
                    Modifier.fillMaxWidth(0.94f).widthIn(max = 700.dp).heightIn(max = 760.dp)
                        .background(MaterialTheme.colorScheme.background, RoundedCornerShape(14.dp)).padding(6.dp),
                ) {
                    LazyColumn(Modifier.fillMaxWidth()) {
                        item {
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(8.dp)) {
                                Text("📜 History (last ${playHistory.size})", fontWeight = FontWeight.Bold, fontSize = 18.sp, modifier = Modifier.weight(1f))
                                if (playHistory.isNotEmpty()) SmallButton("🧹 Clear", { WebHistory.clear() })
                                SmallButton("✕", { historyOpen = false })
                            }
                            Text(
                                "Only what you actually played, cast or saved — never an ad popup.",
                                color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 8.dp),
                            )
                        }
                        if (playHistory.isEmpty()) item {
                            Text("Nothing played yet.", color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(16.dp))
                        }
                        items(playHistory) { p ->
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(p.title.ifBlank { p.url }, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(Uri.parse(p.page.ifBlank { p.url }).host.orEmpty(), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp)
                                }
                                SmallButton("▶", { historyOpen = false; LinkActions.play(context, p.url, p.title) })
                            }
                        }
                    }
                }
            }
        }

        // ---- a video shown full screen by the page itself: placed directly on the Activity's own window
        // (not inside Nova's own Compose layout, which is padded below the top bar and inside the safe-
        // drawing area) so it truly covers the whole physical screen, with the system bars hidden too.
        DisposableEffect(fullView) {
            val v = fullView
            val activity = context.findActivity()
            val decor = activity?.window?.decorView as? ViewGroup
            if (v != null && activity != null && decor != null) {
                // The remote's OK press used to land on whatever the page's own fullscreen video controls
                // had focused (often an exit/collapse icon) and silently drop out of full screen. OK is
                // swallowed here instead — Back (handled separately, above) is the only way out now.
                val wrapper = object : FrameLayout(context) {
                    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
                        val code = event.keyCode
                        if (code == android.view.KeyEvent.KEYCODE_DPAD_CENTER ||
                            code == android.view.KeyEvent.KEYCODE_ENTER ||
                            code == android.view.KeyEvent.KEYCODE_BUTTON_A
                        ) return true
                        return super.dispatchKeyEvent(event)
                    }
                }.apply {
                    setBackgroundColor(android.graphics.Color.BLACK)
                    (v.parent as? ViewGroup)?.removeView(v)
                    addView(v, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                }
                decor.addView(wrapper, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                val win = activity.window
                androidx.core.view.WindowCompat.setDecorFitsSystemWindows(win, false)
                androidx.core.view.WindowInsetsControllerCompat(win, win.decorView).apply {
                    hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                    systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
                onDispose {
                    decor.removeView(wrapper)
                    androidx.core.view.WindowCompat.setDecorFitsSystemWindows(win, true)
                    androidx.core.view.WindowInsetsControllerCompat(win, win.decorView).show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                }
            } else {
                onDispose { }
            }
        }
    }
}

@Composable
private fun StartPage(
    bookmarks: List<WebStore.Bookmark>, offer: Boolean, onOpen: (String) -> Unit, onRestore: () -> Unit, canEdit: (() -> Unit) -> Unit,
) {
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (offer) {
            Column(
                Modifier.fillMaxWidth().background(Color(0xFF1C2633), RoundedCornerShape(10.dp)).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("Restore your bookmarks and browser settings from an earlier installation?", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                Text("Choose the Download/NovaIPTV folder once — Nova keeps the permission and restores automatically from then on.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SmallButton("📂 Choose folder", onRestore)
                    SmallButton("No thanks", { WebStore.dismissOffer() })
                }
            }
        }
        Text("★ Bookmarks", fontWeight = FontWeight.Bold, fontSize = 18.sp)
        if (bookmarks.isNotEmpty()) Text("Newest first · ✕ removes one", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (bookmarks.isEmpty()) {
            Text("No bookmarks yet. Open a page and press ☆ to keep it here. Type a web address or words to search at the top.",
                fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            itemsIndexed(bookmarks) { _, b ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FocusBox(onClick = { onOpen(b.url) }, modifier = Modifier.weight(1f)) {
                        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                            Text(b.title, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Row {
                                Text((Uri.parse(b.url).host ?: b.url) + "  ·  ", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                                if (b.at > 0) Text("🕒 Added " + BM_DATE.format(java.util.Date(b.at)), fontSize = 11.sp, color = Color(0xFF7FE8B0), maxLines = 1)
                                else Text("🕒 Added before dates were kept", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontStyle = androidx.compose.ui.text.font.FontStyle.Italic, maxLines = 1)
                            }
                        }
                    }
                    SmallButton("✕", { canEdit { WebStore.removeBookmark(b) } }, warn = true)
                }
            }
        }
    }
}

private val BM_DATE = java.text.SimpleDateFormat("d MMM yyyy · HH:mm:ss", java.util.Locale.ENGLISH)

/**
 * Web ⚙ › 2. DNS filter: an extra, always-current ad/tracker check run first, before Nova's own bundled
 * filter lists — a free public DNS service's own list, picked from 12 known ones, with a small ✎ to tweak it.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun DnsFilterContent() {
    val on by DnsFilter.enabled.collectAsStateWithLifecycle()
    val providerId by DnsFilter.providerId.collectAsStateWithLifecycle()
    val customHost by DnsFilter.customHost.collectAsStateWithLifecycle()
    val customPath by DnsFilter.customPath.collectAsStateWithLifecycle()
    FocusBox(onClick = { DnsFilter.setEnabled(!on) }, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("DNS filter — checked first, before the ad & pop-up lists below", fontSize = 13.sp, modifier = Modifier.weight(1f))
            Text(if (on) "● On" else "○ Off", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = if (on) Color(0xFF2EE66B) else Color(0xFF999999))
        }
    }
    Text(
        "Asks a chosen free DNS service that blocks ads / trackers about each new address, before Nova's own filter lists run below. " +
            "That service updates its own list continuously, so this can catch a brand-new ad domain before Nova's bundled lists do. Limited to the Web feature.",
        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (!on) return
    var open by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var editHost by remember { mutableStateOf("") }
    var editPath by remember { mutableStateOf("") }
    FocusBox(onClick = { open = !open }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Provider: ${DnsFilter.currentProvider().name}" + if (customHost != null) " (edited)" else "", fontSize = 13.sp, modifier = Modifier.weight(1f))
            Text(if (open) "▲" else "▼", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (!open) return
    Column(Modifier.fillMaxWidth().background(Color(0x14FFFFFF), RoundedCornerShape(12.dp)).padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        DnsFilter.BUILT_IN_PROVIDERS.forEach { p ->
            val selected = providerId == p.id
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                FocusBox(onClick = { DnsFilter.setProvider(p.id); editing = false }, modifier = Modifier.weight(1f)) {
                    Text((if (selected) "● " else "○ ") + p.name, fontSize = 13.sp, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp))
                }
                if (selected) SmallButton("✎", { editing = !editing; editHost = customHost ?: p.host; editPath = customPath ?: p.path })
            }
        }
        if (editing) {
            Text("Tweak the selected provider's address a little (leave as shown to keep Nova's own default).",
                fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TvTextField(editHost, { editHost = it.trim() }, singleLine = true, label = { Text("address") }, modifier = Modifier.weight(1f))
                TvTextField(editPath, { editPath = it.trim() }, singleLine = true, label = { Text("path") }, modifier = Modifier.weight(1f))
            }
            androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SmallButton("✓ Save", { DnsFilter.setCustomAddress(editHost, editPath); editing = false })
                SmallButton("↺ Use Nova's default", { DnsFilter.setCustomAddress(null, null); editing = false })
            }
        }
        Text("Using: ${DnsFilter.currentHost()}/${DnsFilter.currentPath()}", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("Nova checks its bundled provider addresses are the current ones each time it starts, so an app update always has the right address for each.",
            fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Web ⚙ › 🛡 My blocked addresses: what I blocked with ⛔ (or Nova learned) — restore one or all, add one, 🧠 learning. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun MyBlockedContent() {
    val mine by AdBlock.mine.collectAsStateWithLifecycle()
    var open by remember { mutableStateOf(false) }
    var learn by remember { mutableStateOf(AdBlock.learn) }
    var adding by remember { mutableStateOf(false) }
    var newHost by remember { mutableStateOf("") }
    val df = remember { java.text.SimpleDateFormat("d MMM · HH:mm", java.util.Locale.ENGLISH) }
    FocusBox(onClick = { open = !open }, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("3.2 ⛔ My blocked addresses", fontSize = 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            Text("${mine.size} · ${mine.sumOf { it.count }} stopped  " + if (open) "▲" else "▼", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (!open) return
    Column(Modifier.fillMaxWidth().background(Color(0x14FFFFFF), RoundedCornerShape(12.dp)).padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Addresses you blocked with ⛔ in the “Open this link?” popup. They are blocked everywhere, with Nova's lists. Restore one if a site you need stops working.",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (mine.isEmpty()) Text("None yet.", fontSize = 13.sp)
        // A fixed-height, genuinely scrollable box for the list itself (was an unbounded Column before, relying
        // on the whole Web ⚙ settings page scrolling past everything else) — same draggable bar + ▲/▼ jump
        // arrows already used for the Grabbed-videos list and the sign-in/welcome screens (Scrollbars.kt).
        if (mine.isNotEmpty()) {
            val blockedScroll = rememberScrollState()
            Column(
                Modifier.fillMaxWidth().heightIn(max = 280.dp).verticalScroll(blockedScroll).scrollBar(blockedScroll).padding(end = 14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                mine.forEach { m ->
                    Row(Modifier.fillMaxWidth().background(Color(0x22FFFFFF), RoundedCornerShape(10.dp)).padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text((if (m.auto) "🧠 " else "⛔ ") + m.host, fontSize = 13.sp, fontWeight = FontWeight.Bold, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
                            Text("blocked " + df.format(java.util.Date(m.at)) + (if (m.from.isNotBlank()) " · from ${m.from}" else "") + " · stopped ${m.count}×" + (if (m.auto) " · learned" else ""),
                                fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        SmallButton("↺ Restore", { AdBlock.restore(m.host) })
                    }
                }
            }
        }
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (mine.isNotEmpty()) SmallButton("↺ Restore all", { AdBlock.restoreAll() })
            SmallButton("＋ Add an address…", { adding = !adding })
        }
        if (adding) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TvTextField(newHost, { newHost = it.trim() }, singleLine = true, label = { Text("example.com") }, modifier = Modifier.weight(1f))
            SmallButton("⛔ Block", {
                val h = newHost.removePrefix("https://").removePrefix("http://").substringBefore('/').trim()
                if (h.contains('.')) { AdBlock.block(h, ""); newHost = ""; adding = false }
            })
        }
        Text("🧠 Learn from what I block", fontSize = 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 6.dp))
        Text("When the same ad comes back with a new random address (opened by the same site, same ending like .cfd), block it by itself and add it here. “Ask me” shows the popup with ⛔ instead.",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("on" to "On", "ask" to "Ask me", "off" to "Off").forEach { (k, l) -> Chip(l, learn == k, { learn = k; AdBlock.learn = k }) }
        }
    }
}

/** Web ⚙ › Ads › 🛡 Filter lists: lists on / off, own lists and rules, automatic update. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun FilterListsContent() {
    val FL = com.nova.iptv.data.FilterLists
    val enabled by FL.enabled.collectAsStateWithLifecycle()
    val custom by FL.custom.collectAsStateWithLifecycle()
    val info by FL.info.collectAsStateWithLifecycle()
    val update by FL.update.collectAsStateWithLifecycle()
    val updating by FL.updating.collectAsStateWithLifecycle()
    val last by FL.lastUpdate.collectAsStateWithLifecycle()
    val blockN by FL.blockCount.collectAsStateWithLifecycle()
    val hideN by FL.hideCount.collectAsStateWithLifecycle()
    val mine by FL.myRules.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val nf = remember { java.text.NumberFormat.getIntegerInstance() }
    val df = remember { java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT) }
    var addOpen by remember { mutableStateOf(false) }
    var newUrl by remember { mutableStateOf("") }
    var rulesOpen by remember { mutableStateOf(false) }
    var rulesText by remember(mine) { mutableStateOf(mine) }
    Column(Modifier.fillMaxWidth().background(Color(0x14FFFFFF), RoundedCornerShape(12.dp)).padding(8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text("Active rules: ${nf.format(blockN + hideN)} · block ${nf.format(blockN)} · hide ${nf.format(hideN)}", fontSize = 13.sp, fontWeight = FontWeight.Bold)
        Text(
            (if (updating) "Updating now…" else if (last > 0) "Updated " + df.format(java.util.Date(last)) else "Not downloaded yet") +
                " · \"hide\" rules also work inside the video players on the page. uBlock's special script rules are skipped.",
            fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text("Automatic update", fontWeight = FontWeight.Medium, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("start" to "At every start", "daily" to "Daily", "weekly" to "Weekly", "manual" to "Manual").forEach { (k, l) -> Chip(l, update == k, { FL.setUpdate(k) }) }
        }
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SmallButton(if (updating) "⟳ Updating…" else "⟳ Update now", { FL.updateNow(); Toast.makeText(context, "Updating the filter lists…", Toast.LENGTH_SHORT).show() })
            SmallButton("＋ Add list by link", { addOpen = !addOpen })
            SmallButton("✎ My rules" + (info["mine"]?.rules?.takeIf { it > 0 }?.let { " ($it)" } ?: ""), { rulesOpen = !rulesOpen })
        }
        if (addOpen) {
            TvTextField(
                value = newUrl, onValueChange = { newUrl = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("https://… filter list (EasyList / AdGuard / hosts)") },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                trailingIcon = { PasteButton { newUrl = it } },
                onSubmit = { if (FL.addList(newUrl)) { newUrl = ""; addOpen = false } else Toast.makeText(context, "Paste a link starting with https://", Toast.LENGTH_SHORT).show() },
            )
            SmallButton("Add", { if (FL.addList(newUrl)) { newUrl = ""; addOpen = false } else Toast.makeText(context, "Paste a link starting with https://", Toast.LENGTH_SHORT).show() })
        }
        if (rulesOpen) {
            Text("One rule per line, e.g.  ads.example.com   ·   ||tracker.net^   ·   vidara.to##.ad-box   ·   ##.popup-banner",
                fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            TvTextField(value = rulesText, onValueChange = { rulesText = it }, modifier = Modifier.fillMaxWidth().heightIn(min = 90.dp), maxLines = 8)
            SmallButton("Save my rules", { FL.setMyRules(rulesText); Toast.makeText(context, "Saved", Toast.LENGTH_SHORT).show() })
        }
        @Composable
        fun row(id: String, name: String, onRemove: (() -> Unit)? = null) {
            val on = enabled[id] ?: (FL.CATALOGUE.firstOrNull { it.id == id }?.defaultOn ?: true)
            val i = info[id]
            Row(verticalAlignment = Alignment.CenterVertically) {
                FocusBox(onClick = { FL.setOn(id, !on) }, modifier = Modifier.weight(1f)) {
                    Row(Modifier.padding(horizontal = 10.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(name, fontSize = 13.sp)
                            val sub = when {
                                i == null || (i.bytes == 0L && i.error.isBlank()) -> if (on) "will download at the next update" else "off"
                                i.error.isNotBlank() && i.bytes == 0L -> "⚠ could not download (${i.error})"
                                else -> "${nf.format(i.rules)} rules · ${if (i.bytes >= 1048576) "%.1f MB".format(i.bytes / 1048576.0) else "${i.bytes / 1024} KB"}" +
                                    (if (i.updated > 0) " · " + df.format(java.util.Date(i.updated)) else "") + (if (i.error.isNotBlank()) " · ⚠ last update failed" else "")
                            }
                            Text(sub, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(if (on) "● On" else "○ Off", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = if (on) Color(0xFF2EE66B) else Color(0xFF999999))
                    }
                }
                if (onRemove != null) SmallButton("✕", onRemove, warn = true)
            }
        }
        FL.CATALOGUE.groupBy { it.group }.forEach { (g, lists) ->
            Text(g, fontSize = 11.sp, color = Color(0xFF2EE66B), fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 6.dp))
            lists.forEach { row(it.id, it.name) }
        }
        if (custom.isNotEmpty()) {
            Text("MY LISTS", fontSize = 11.sp, color = Color(0xFF2EE66B), fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 6.dp))
            custom.forEach { u -> row("u:$u", Uri.parse(u).host ?: u) { FL.removeList(u) } }
        }
    }
}

/** A panel over the page: a tap on it never reaches the page behind. */
private fun Modifier.blockTaps(): Modifier = this.pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Main).changes.forEach { it.consume() }
    }
}

@Composable
private fun SwitchRow(label: String, key: String, flags: Map<String, Boolean>) {
    val on = flags[key] ?: WebStore.FLAG_DEFAULTS[key] ?: false
    FocusBox(onClick = { WebStore.setFlag(key, !on) }, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(label, fontSize = 13.sp, modifier = Modifier.weight(1f))
            Text(if (on) "● On" else "○ Off", fontSize = 13.sp, fontWeight = FontWeight.Bold,
                color = if (on) Color(0xFF2EE66B) else Color(0xFF999999))
        }
    }
}

@Composable
private fun SectionTitleWeb(t: String) =
    Text(t, color = Color(0xFF8AB4F8), fontWeight = FontWeight.Bold, fontSize = 12.sp, modifier = Modifier.padding(top = 10.dp, start = 4.dp))

/** All browser settings (⚙ in the Web tab and Settings › Films & downloads › Web browser). */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun WebSettingsContent(page: String? = null, onPick: (() -> Unit)? = null) {
    val adLevel by WebStore.adLevel.collectAsStateWithLifecycle()
    val kids by WebStore.kidsMode.collectAsStateWithLifecycle()
    val flags by WebStore.flags.collectAsStateWithLifecycle()
    val findVideos by WebStore.findVideos.collectAsStateWithLifecycle()
    val start by WebStore.startPage.collectAsStateWithLifecycle()
    val allow by WebStore.allowSites.collectAsStateWithLifecycle()
    val last by WebStore.lastExport.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var resetOpen by remember { mutableStateOf(false) }
    if (resetOpen) ResetBrowserDialog { resetOpen = false }
    var sendOpen by remember { mutableStateOf(false) }
    var qrOpen by remember { mutableStateOf(false) }
    if (sendOpen) SendBookmarksDialog { sendOpen = false }
    if (qrOpen) ReceiveBookmarksQrDialog { qrOpen = false }
    val nf = remember { java.text.NumberFormat.getIntegerInstance() }
    Column(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        SectionTitleWeb("1. 📲 SHARE BOOKMARKS (HOME WI-FI)")
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SmallButton("📲 Send bookmarks to another Nova", { sendOpen = true })
            SmallButton("📷 Receive bookmarks (QR)", { qrOpen = true })
        }
        Text("Between your devices on the same Wi-Fi. The receiving device asks before adding; nothing is removed.",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

        SectionTitleWeb("2. 🌐 DNS FILTER")
        DnsFilterContent()

        SectionTitleWeb("3. ADS & POP-UPS")
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("off" to "Off", "normal" to "Normal", "strong" to "Strong", "maximum" to "Maximum").forEach { (k, l) ->
                Chip(l, adLevel == k, { WebStore.setAdLevel(k); AdBlock.ensure(k, kids) })
            }
        }
        Text(
            when (adLevel) {
                "maximum" -> "Maximum = ${nf.format(AdBlock.listSize + AdBlock.maxSize)} ad / tracker / pop-up sites + page-ad hiding + scripts that open windows or cover the page stopped."
                "strong" -> "Strong = ${nf.format(AdBlock.listSize)} ad & tracker sites + page-ad hiding."
                "normal" -> "Normal = ${nf.format(AdBlock.listSize)} ad & tracker sites."
                else -> "Off = no ad blocking (the switches below still apply)."
            } + " + Filter lists below. No browser can remove every ad: some sites serve ads from their own address.",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        var listsOpen by remember { mutableStateOf(false) }
        val flTotal by com.nova.iptv.data.FilterLists.blockCount.collectAsStateWithLifecycle()
        val flHide by com.nova.iptv.data.FilterLists.hideCount.collectAsStateWithLifecycle()
        FocusBox(onClick = { listsOpen = !listsOpen }, modifier = Modifier.fillMaxWidth()) {
            Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("3.1 🛡 Filter lists", fontSize = 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                Text("${nf.format(flTotal + flHide)} rules  " + if (listsOpen) "▲" else "▼", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (listsOpen) FilterListsContent()
        MyBlockedContent()
        SwitchRow("Block pop-ups, new tabs & overlays", "popups", flags)
        SwitchRow("Block redirects to other sites", "redirects", flags)
        SwitchRow("Block “open another app” (intent, Telegram, Play Store…)", "appJumps", flags)
        SwitchRow("Block downloads started by the site (files, APKs)", "siteDownloads", flags)
        SwitchRow("Show a short message when something is blocked", "blockMsg", flags)

        SectionTitleWeb("4. 👶 KIDS PROTECTION")
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("off" to "Off", "adult" to "Block adult & gambling sites", "bookmarks" to "Only my bookmarks").forEach { (k, l) ->
                Chip(l, kids == k, { WebStore.setKidsMode(k); AdBlock.ensure(adLevel, k) })
            }
        }
        Text(
            "Block adult & gambling = ${if (AdBlock.adultSize > 0) nf.format(AdBlock.adultSize) else "≈ 100 000"} adult / casino sites + adult words in addresses. " +
                "Only my bookmarks = children can open only the sites you saved. With kids protection on, pop-ups, other apps, site downloads, camera and location are always refused.",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SwitchRow("🔒 PIN to open the Web tab", "pinOpen", flags)
        SwitchRow("🔒 PIN to change these settings / bookmarks", "pinSettings", flags)
        SwitchRow("Hide the address bar for children (bookmarks only)", "hideAddress", flags)

        SectionTitleWeb("5. PRIVACY & SAFETY")
        SwitchRow("Safe browsing (warning on dangerous sites)", "safeBrowsing", flags)
        SwitchRow("Camera / microphone / location — always refuse", "denyPerms", flags)
        SwitchRow("Cookies", "cookies", flags)
        SwitchRow("Private mode (no history or cookies kept)", "privateMode", flags)
        SwitchRow("JavaScript (off = safest, many video players stop)", "javascript", flags)
        SwitchRow("Block images (faster)", "blockImages", flags)

        SectionTitleWeb("6. PAGE & TABS")
        val newTab by WebStore.newTab.collectAsStateWithLifecycle()
        Text("Links that open a new tab", fontWeight = FontWeight.Medium, fontSize = 13.sp)
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("same" to "Same page", "ask" to "Ask me each time", "tab" to "Always new tab").forEach { (k, l) -> Chip(l, newTab == k, { WebStore.setNewTab(k) }) }
        }
        Text("Only links you tap can open a tab (up to $MAX_TABS). Pop-ups opened by the page itself are always blocked. Every tab is filtered, " +
            "and ad, malicious, adult & gambling addresses are refused before any question. The question cancels itself after 10 s.",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        SwitchRow("Retry buttons that don't react (reload the page and tap again)", "retryButtons", flags)
        val smartPlay by WebStore.smartPlay.collectAsStateWithLifecycle()
        Text("▶ Smart play for player buttons", fontWeight = FontWeight.Medium, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("off" to "Off", "ask" to "Ask", "auto" to "Automatic").forEach { (k, l) -> Chip(l, smartPlay == k, { WebStore.setSmartPlay(k) }) }
        }
        Text("When you tap a page's server / player button, Nova checks the player's address (2–3 s) and opens it alone in a clean " +
            "player tab — no page scripts, no refresh needed — then offers ▶ Play in Nova / ⬇ Download. Back returns to the page.",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        SectionTitleWeb("7. PAGE & VIDEOS")
        SmallButton("🌐 Make Nova my default browser", {
            val opened = runCatching {
                if (Build.VERSION.SDK_INT >= 29) {
                    val rm = context.getSystemService(android.app.role.RoleManager::class.java)
                    if (rm != null && rm.isRoleAvailable(android.app.role.RoleManager.ROLE_BROWSER) && !rm.isRoleHeld(android.app.role.RoleManager.ROLE_BROWSER)) {
                        context.startActivity(rm.createRequestRoleIntent(android.app.role.RoleManager.ROLE_BROWSER).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)); true
                    } else if (rm != null && rm.isRoleHeld(android.app.role.RoleManager.ROLE_BROWSER)) {
                        Toast.makeText(context, "Nova is already your default browser", Toast.LENGTH_SHORT).show(); true
                    } else false
                } else false
            }.getOrDefault(false)
            if (!opened) runCatching {
                context.startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            }.onFailure { Toast.makeText(context, "Open Android Settings › Apps › Default apps › Browser and choose Nova", Toast.LENGTH_LONG).show() }
        })
        Text("Nova also appears in “Open with” and Share for every web link: pages open here, video links play in Nova.",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FocusBox(onClick = { WebStore.setFindVideos(!findVideos) }, modifier = Modifier.fillMaxWidth()) {
            Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                Text("Find videos on pages (🎬 list)", fontSize = 13.sp, modifier = Modifier.weight(1f))
                Text(if (findVideos) "● On" else "○ Off", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = if (findVideos) Color(0xFF2EE66B) else Color(0xFF999999))
            }
        }
        SwitchRow("Look like a normal browser (sites that refuse “app browsers”)", "normalBrowser", flags)
        SwitchRow("Desktop site", "desktop", flags)
        SwitchRow("Dark pages", "dark", flags)
        SwitchRow("Press Back (or ←) twice to go to the previous page — avoids accidents", "backTwice", flags)
        Text("Start page", fontWeight = FontWeight.Medium, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("bookmarks" to "Bookmarks", "last" to "Last page", "search" to "Search").forEach { (k, l) -> Chip(l, start == k, { WebStore.setStartPage(k) }) }
        }
        Text("Sites where blocking is off", fontWeight = FontWeight.Medium, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
        page?.let { p ->
            val s = AdBlock.siteOf(Uri.parse(p).host)
            if (s.isNotBlank()) SmallButton(if (s in allow) "🛡 Turn blocking ON for $s" else "🛡 Turn blocking OFF for $s", { WebStore.toggleAllowSite(s); WebState.webView?.reload() })
        }
        if (allow.isEmpty()) Text("none", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        allow.sorted().forEach { s ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(s, fontSize = 13.sp, modifier = Modifier.weight(1f))
                SmallButton("✕", { WebStore.toggleAllowSite(s) })
            }
        }
        Text(
            "Bookmarks and these settings are saved automatically in Download/NovaIPTV/Browser/browser-latest.novaweb" +
                (if (last > 0) " (last " + java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(last)) + ")" else "") +
                " — a new installation takes them back. History, cookies and passwords are never saved there.",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 6.dp),
        )
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SmallButton("⤓ Export now", {
                CoroutineScope(Dispatchers.IO).launch {
                    val w = runCatching { WebStore.export() }.getOrDefault("")
                    Handler(Looper.getMainLooper()).post { Toast.makeText(context, if (w.isNotEmpty()) "Saved: $w" else "Could not save — use Import once to choose the NovaIPTV folder", Toast.LENGTH_LONG).show() }
                }
            })
            if (onPick != null) SmallButton("⤒ Import (choose the NovaIPTV folder)", onPick)
            SmallButton("↺ Reset browser configuration", { resetOpen = true }, warn = true)
            SmallButton("🗑 History & cookies", {
                WebState.webView?.clearHistory(); CookieManager.getInstance().removeAllCookies(null); WebState.webView?.clearCache(true)
                Toast.makeText(context, "History and cookies cleared", Toast.LENGTH_SHORT).show()
            })
        }
    }
}

/** Settings › Films & downloads › Web browser. */
@Composable
fun WebSettings() {
    val adLevel by WebStore.adLevel.collectAsStateWithLifecycle()
    val kids by WebStore.kidsMode.collectAsStateWithLifecycle()
    val bookmarks by WebStore.bookmarks.collectAsStateWithLifecycle()
    SettingsCard("Web browser", summary = "ads: $adLevel · kids: $kids · ${bookmarks.size} bookmarks") {
        WebSettingsContent()
    }
}

/** ↺ Reset browser configuration: settings only (bookmarks kept) or everything. 10 s → Cancel; PIN when set. */
@Composable
private fun ResetBrowserDialog(onClose: () -> Unit) {
    val context = LocalContext.current
    var left by remember { mutableIntStateOf(10) }
    LaunchedEffect(Unit) { while (left > 0) { kotlinx.coroutines.delay(1000); left-- }; onClose() }
    val hasPin = (context.applicationContext as NovaApp).storage.hasPin
    fun doReset(all: Boolean) {
        onClose()
        PinGate.require(hasPin) {
            CoroutineScope(Dispatchers.IO).launch {
                runCatching { WebStore.export() } // a dated copy of the current file first
                WebStore.reset(all)
                Handler(Looper.getMainLooper()).post {
                    if (all) {
                        WebState.tabs.drop(1).forEach { t -> (t.parent as? ViewGroup)?.removeView(t); runCatching { t.destroy() } }
                        WebState.tabs.firstOrNull()?.let { WebState.tabs.retainAll(listOf(it)); it.clearHistory(); it.clearCache(true) }
                        WebState.opener.clear(); WebState.playerTabs.clear(); WebState.offered.clear()
                        CookieManager.getInstance().removeAllCookies(null)
                        WebState.tabsVersion.value++
                    }
                    Toast.makeText(context, if (all) "Web browser reset: everything" else "Web browser settings reset (bookmarks kept)", Toast.LENGTH_LONG).show()
                }
            }
        }
    }
    androidx.compose.ui.window.Dialog(onDismissRequest = onClose) {
        Column(
            Modifier.background(MaterialTheme.colorScheme.surface, RoundedCornerShape(14.dp))
                .border(2.dp, Color(0xFFFF8A80), RoundedCornerShape(14.dp)).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("↺ Reset the web browser?", fontWeight = FontWeight.Bold, fontSize = 16.sp)
            Text("Back to Nova's defaults: ads Maximum · kids protection on · balanced filter lists · new tabs: Ask me each time · Smart play: Ask.",
                fontSize = 12.sp, color = Color(0xFFAAAAAA))
            Box(Modifier.fillMaxWidth().background(Color(0xFF262B33), RoundedCornerShape(3.dp))) {
                Box(Modifier.fillMaxWidth(left / 10f).heightIn(min = 5.dp).background(Color(0xFF2EE66B), RoundedCornerShape(3.dp)))
            }
            Text("Cancel in $left s", fontSize = 11.sp, color = Color(0xFF999999))
            FocusBox(onClick = { doReset(false) }, modifier = Modifier.fillMaxWidth().background(Color(0xFF2EE66B), RoundedCornerShape(10.dp))) {
                Text("↺  Settings only (keep my bookmarks)", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Color(0xFF00210B),
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp))
            }
            FocusBox(onClick = { doReset(true) }, modifier = Modifier.fillMaxWidth()) {
                Text("↺  Everything (settings, bookmarks, tabs, history, cookies)", fontSize = 14.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp))
            }
            FocusBox(onClick = onClose, modifier = Modifier.fillMaxWidth()) {
                Text("✕  Cancel", fontSize = 14.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp))
            }
            Text("🔒 Asks for the PIN if one is set. A copy of the current browser file is kept in Download/NovaIPTV/Browser first.",
                fontSize = 11.sp, color = Color(0xFF888888))
        }
    }
}

/**
 * A vertical scroll bar beside the page, easy with a normal remote: ⤒ top · ▲ page up (hold = keeps going) ·
 * the position · ▼ page down · ⤓ bottom. On a touch screen the position bar can also be dragged.
 */
@Composable
private fun WebScrollBar(web: WebView) {
    var progress by remember { mutableStateOf(0f) }
    var scrollable by remember { mutableStateOf(true) }
    LaunchedEffect(web) {
        while (true) {
            @Suppress("DEPRECATION")
            val range = web.contentHeight * web.scale - web.height
            scrollable = range > 8
            progress = if (range > 0) (web.scrollY / range).coerceIn(0f, 1f) else 0f
            kotlinx.coroutines.delay(300)
        }
    }
    fun by(fraction: Float) {
        // The panel / list you touched last, or one in front of the page (a menu), else the page itself.
        web.evaluateJavascript("(function(){var d=innerHeight*$fraction;" +
            "function sc(x){var s=getComputedStyle(x);return (s.overflowY=='auto'||s.overflowY=='scroll')&&x.scrollHeight>x.clientHeight+8;}" +
            "function inFront(x){for(;x&&x!==document.body;x=x.parentElement){var p=getComputedStyle(x).position;if(p=='fixed'||p=='sticky')return true;}return false;}" +
            "var t=window.__novaLastScroll;if(!(t&&t.isConnected&&sc(t))){t=null;" +
            "var c=[].slice.call(document.querySelectorAll('body *')).filter(function(x){if(!sc(x))return false;var r=x.getBoundingClientRect();" +
            "return r.width>100&&r.height>60&&r.bottom>0&&r.top<innerHeight;});" +
            "c.sort(function(a,b){function w(x){var r=x.getBoundingClientRect();return (inFront(x)?1e8:0)+r.width*r.height;}return w(b)-w(a);});" +
            "var e=document.scrollingElement||document.documentElement;var pageScrolls=e.scrollHeight>innerHeight+8;" +
            "if(c[0]&&(inFront(c[0])||!pageScrolls))t=c[0];}" +
            "if(t)t.scrollBy(0,d);else window.scrollBy(0,d);})()", null)
    }
    fun to(p: Float) {
        web.evaluateJavascript("(function(){var e=document.scrollingElement||document.documentElement;window.scrollTo(0,(e.scrollHeight-innerHeight)*$p);})()", null)
    }
    if (!scrollable) return
    Column(
        Modifier.fillMaxHeight().widthIn(min = 46.dp).background(MaterialTheme.colorScheme.surface).padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        SmallButton("⤒", { to(0f) })
        RepeatButton("▲") { by(-0.85f) }
        BoxWithConstraints(Modifier.weight(1f).width(14.dp)) {
            val thumb = 44.dp
            val trackH = maxHeight
            // Too short for a position bar (e.g. phone turned sideways): only the buttons are shown.
            if (maxHeight >= thumb + 16.dp) Box(
                Modifier.fillMaxSize().background(Color(0xFF262B33), RoundedCornerShape(7.dp))
                    .pointerInput(Unit) {
                        detectVerticalDragGestures { change, _ -> to((change.position.y / size.height).coerceIn(0f, 1f)) }
                    },
            ) {
                Box(
                    Modifier.padding(top = ((trackH - thumb) * progress).coerceAtLeast(0.dp)).width(14.dp).height(thumb)
                        .background(Color(0xFF2EE66B), RoundedCornerShape(7.dp)),
                )
            }
        }
        RepeatButton("▼") { by(0.85f) }
        SmallButton("⤓", { to(1f) })
    }
}
