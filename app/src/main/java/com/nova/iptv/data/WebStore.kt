package com.nova.iptv.data

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Web tab: bookmarks and browser settings. Saved on the device and, after every change, exported to
 * Download/NovaIPTV/Browser/browser-latest.novaweb (+ the last 5 dated copies), so a new installation can take them back.
 * Never exported: history, cookies, passwords typed into websites.
 */
object WebStore {
    /** [at] = when it was added (ms); 0 = saved before dates were kept. */
    data class Bookmark(val title: String, val url: String, val at: Long = 0L)

    /** Newest first; bookmarks without a date stay at the bottom in their old order. */
    private fun sorted(l: List<Bookmark>) = l.sortedByDescending { it.at }
    private fun bmJson(b: Bookmark) = JSONObject().put("t", b.title).put("u", b.url).put("a", b.at)
    private fun bmOf(o: JSONObject) = Bookmark(o.optString("t"), o.optString("u"), o.optLong("a", 0L))

    const val FOLDER = "Browser"
    const val LATEST = "browser-latest.novaweb"
    private const val KEEP = 20

    private lateinit var app: Context
    private val prefs by lazy { app.getSharedPreferences("web", Context.MODE_PRIVATE) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var exportJob: Job? = null

    val bookmarks = MutableStateFlow<List<Bookmark>>(emptyList())
    /** "maximum", "strong", "normal" or "off". */
    val adLevel = MutableStateFlow("maximum")
    /** Kids protection: "off", "adult" (adult & gambling sites blocked) or "bookmarks" (only the saved sites). */
    val kidsMode = MutableStateFlow("adult")

    /** On / off switches (see [FLAG_DEFAULTS]). */
    val flags = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val FLAG_DEFAULTS = linkedMapOf(
        "popups" to true, "redirects" to true, "appJumps" to true, "siteDownloads" to true, "blockMsg" to true,
        "safeBrowsing" to true, "denyPerms" to true, "cookies" to true, "privateMode" to false, "javascript" to true,
        "blockImages" to false, "pinOpen" to false, "pinSettings" to true, "hideAddress" to false,
        "normalBrowser" to true, "desktop" to false, "dark" to false, "retryButtons" to true, "backTwice" to true,
    )
    fun flag(k: String): Boolean = flags.value[k] ?: FLAG_DEFAULTS[k] ?: false
    fun setFlag(k: String, v: Boolean) { flags.value = flags.value + (k to v); save() }
    fun setKidsMode(v: String) { kidsMode.value = v; save() }
    val findVideos = MutableStateFlow(true)
    /** "bookmarks", "last" or "search". */
    val startPage = MutableStateFlow("bookmarks")
    /** Sites where hiding page parts is off (ad addresses still blocked). */
    val hideOffSites = MutableStateFlow<Set<String>>(emptySet())
    fun toggleHideOff(site: String) {
        hideOffSites.value = if (site in hideOffSites.value) hideOffSites.value - site else hideOffSites.value + site
        save()
    }
    /** Sites where blocking is off ("example.com"). */
    val allowSites = MutableStateFlow<Set<String>>(emptySet())
    /** 🚫 Sites refused outright ("example.com") — you blocked them yourself; different from ad/filter-list blocking. */
    val blockedSites = MutableStateFlow<Set<String>>(emptySet())
    fun toggleBlockSite(site: String) {
        blockedSites.value = if (site in blockedSites.value) blockedSites.value - site else blockedSites.value + site
        save()
    }
    /** A browser file from an earlier installation could be restored (ask the person once). */
    val restoreOffer = MutableStateFlow(false)
    /** A web address to open in the Web tab (from "Open with", Share or the welcome screen). */
    val pendingUrl = MutableStateFlow<String?>(null)
    val lastExport = MutableStateFlow(0L)
    /** Links that open a new tab: "same" (this page), "ask" (question, 10 s → Cancel) or "tab" (always a new tab). */
    val newTab = MutableStateFlow("ask")
    fun setNewTab(v: String) { newTab.value = v; save() }
    /** ▶ Smart play for player buttons: "off", "ask" or "auto". */
    val smartPlay = MutableStateFlow("ask")
    fun setSmartPlay(v: String) { smartPlay.value = v; save() }

    /** ↺ Reset: Nova's defaults; [all] also clears bookmarks, own filter lists and own rules. */
    fun reset(all: Boolean) {
        adLevel.value = "maximum"; kidsMode.value = "adult"; flags.value = LinkedHashMap(FLAG_DEFAULTS)
        findVideos.value = true; startPage.value = "bookmarks"; allowSites.value = emptySet(); hideOffSites.value = emptySet(); blockedSites.value = emptySet()
        newTab.value = "ask"; smartPlay.value = "ask"; badHosts.clear()
        if (all) bookmarks.value = emptyList()
        runCatching { FilterLists.reset(all) }
        save()
    }

    /** Video hosts your internet line refuses (connection cut): shown as a Nova message for 6 h. */
    private val badHosts = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private const val BAD_MS = 6L * 3600_000
    fun markBad(host: String) { badHosts[host.lowercase()] = System.currentTimeMillis() }
    fun isBad(host: String?): Boolean {
        val t = badHosts[host.orEmpty().lowercase()] ?: return false
        if (System.currentTimeMillis() - t > BAD_MS) { badHosts.remove(host.orEmpty().lowercase()); return false }
        return true
    }
    fun clearBad(host: String) { badHosts.remove(host.lowercase()) }

    var lastUrl: String
        get() = prefs.getString("last_url", "") ?: ""
        set(v) = prefs.edit().putString("last_url", v).apply()

    val treeUri: Uri? get() = prefs.getString("tree", null)?.let { runCatching { Uri.parse(it) }.getOrNull() }

    fun init(context: Context) {
        app = context.applicationContext
        readPrefs()
        scope.launch {
            // A new installation (nothing saved yet): take the exported file back if it can be read.
            if (!prefs.getBoolean("has_data", false)) {
                val text = readExported()
                if (text != null) { runCatching { apply(text) }; Log.i("NovaTest", "WEB restored from $FOLDER/$LATEST") }
                else if (!prefs.getBoolean("offer_done", false)) restoreOffer.value = true
            }
        }
    }

    private fun readPrefs() {
        bookmarks.value = runCatching {
            val a = JSONArray(prefs.getString("bookmarks", "[]"))
            sorted((0 until a.length()).map { bmOf(a.getJSONObject(it)) })
        }.getOrDefault(emptyList())
        adLevel.value = prefs.getString("ad_level", "maximum") ?: "maximum"
        kidsMode.value = prefs.getString("kids_mode", "adult") ?: "adult"
        flags.value = FLAG_DEFAULTS.keys.associateWith { prefs.getBoolean("f_$it", FLAG_DEFAULTS[it]!!) }
        findVideos.value = prefs.getBoolean("find_videos", true)
        startPage.value = prefs.getString("start_page", "bookmarks") ?: "bookmarks"
        allowSites.value = prefs.getStringSet("allow_sites", emptySet())?.toSet() ?: emptySet()
        hideOffSites.value = prefs.getStringSet("hide_off_sites", emptySet())?.toSet() ?: emptySet()
        blockedSites.value = prefs.getStringSet("blocked_sites", emptySet())?.toSet() ?: emptySet()
        newTab.value = prefs.getString("new_tab", "ask") ?: "ask"
        smartPlay.value = prefs.getString("smart_play", "ask") ?: "ask"
    }

    private fun save() {
        prefs.edit()
            .putString("bookmarks", JSONArray(bookmarks.value.map { bmJson(it) }).toString())
            .putString("ad_level", adLevel.value)
            .putBoolean("find_videos", findVideos.value)
            .putString("start_page", startPage.value)
            .putStringSet("allow_sites", allowSites.value)
            .putStringSet("hide_off_sites", hideOffSites.value)
            .putStringSet("blocked_sites", blockedSites.value)
            .putString("kids_mode", kidsMode.value)
            .putString("new_tab", newTab.value)
            .putString("smart_play", smartPlay.value)
            .apply { flags.value.forEach { (k, v) -> putBoolean("f_$k", v) } }
            .putBoolean("has_data", true)
            .apply()
        exportSoon()
    }

    // ------------------------------------------------------------ changes

    fun isBookmarked(url: String) = bookmarks.value.any { it.url == url }
    fun toggleBookmark(title: String, url: String) {
        bookmarks.value = if (isBookmarked(url)) bookmarks.value.filterNot { it.url == url }
        else sorted(listOf(Bookmark(title.ifBlank { Uri.parse(url).host ?: url }, url, System.currentTimeMillis())) + bookmarks.value)
        save()
    }
    /** Bookmarks from another device: added to these (same address = skipped), dates kept, nothing removed. Returns how many were added. */
    fun mergeBookmarks(list: List<Bookmark>): Int {
        val have = bookmarks.value.map { it.url }.toHashSet()
        val now = System.currentTimeMillis()
        val add = list.filter { it.url.isNotBlank() && have.add(it.url) }.map { if (it.at > 0) it else it.copy(at = now) }
        if (add.isEmpty()) return 0
        bookmarks.value = sorted(add + bookmarks.value)
        save()
        return add.size
    }
    fun isNew(url: String) = bookmarks.value.none { it.url == url }
    fun removeBookmark(b: Bookmark) { bookmarks.value = bookmarks.value - b; save() }
    fun moveBookmark(b: Bookmark, delta: Int) {
        val l = bookmarks.value.toMutableList(); val i = l.indexOf(b); val j = i + delta
        if (i < 0 || j !in l.indices) return
        l.removeAt(i); l.add(j, b); bookmarks.value = l; save()
    }
    /** Something saved elsewhere (filter lists) changed: save the backup file again. */
    fun changed() { if (::app.isInitialized) exportSoon() }
    fun setAdLevel(v: String) { adLevel.value = v; save() }
    fun setFindVideos(v: Boolean) { findVideos.value = v; save() }
    fun setStartPage(v: String) { startPage.value = v; save() }
    fun toggleAllowSite(site: String) {
        allowSites.value = if (site in allowSites.value) allowSites.value - site else allowSites.value + site
        save()
    }

    // ------------------------------------------------------------ export / import

    fun toText(): String = JSONObject()
        .put("format", "NOVAWEB1")
        .put("exportedAt", System.currentTimeMillis())
        .put("bookmarks", JSONArray(bookmarks.value.map { bmJson(it) }))
        .put("adLevel", adLevel.value)
        .put("findVideos", findVideos.value)
        .put("startPage", startPage.value)
        .put("allowSites", JSONArray(allowSites.value.toList()))
        .put("hideOffSites", JSONArray(hideOffSites.value.toList()))
        .put("blockedSites", JSONArray(blockedSites.value.toList()))
        .put("kidsMode", kidsMode.value)
        .put("newTab", newTab.value)
        .put("smartPlay", smartPlay.value)
        .put("flags", JSONObject(flags.value as Map<*, *>))
        .put("filters", runCatching { FilterLists.toJson() }.getOrNull())
        .toString(2)

    /** Applies an exported file (replaces bookmarks and settings). */
    fun apply(text: String): Int {
        val o = JSONObject(text)
        require(o.optString("format").startsWith("NOVAWEB")) { "not a Nova browser file" }
        val a = o.optJSONArray("bookmarks") ?: JSONArray()
        bookmarks.value = sorted((0 until a.length()).map { bmOf(a.getJSONObject(it)) }.filter { it.url.isNotBlank() })
        adLevel.value = o.optString("adLevel", "maximum")
        kidsMode.value = o.optString("kidsMode", "adult")
        newTab.value = o.optString("newTab", "ask")
        smartPlay.value = o.optString("smartPlay", "ask")
        o.optJSONObject("flags")?.let { f -> flags.value = FLAG_DEFAULTS.keys.associateWith { f.optBoolean(it, FLAG_DEFAULTS[it]!!) } }
        findVideos.value = o.optBoolean("findVideos", true)
        startPage.value = o.optString("startPage", "bookmarks")
        val s = o.optJSONArray("allowSites") ?: JSONArray()
        allowSites.value = (0 until s.length()).map { s.getString(it) }.toSet()
        hideOffSites.value = o.optJSONArray("hideOffSites")?.let { h -> (0 until h.length()).map { h.getString(it) }.toSet() } ?: emptySet()
        blockedSites.value = o.optJSONArray("blockedSites")?.let { h -> (0 until h.length()).map { h.getString(it) }.toSet() } ?: emptySet()
        runCatching { FilterLists.fromJson(o.optJSONObject("filters")) }
        restoreOffer.value = false
        prefs.edit().putBoolean("offer_done", true).apply()
        save()
        return bookmarks.value.size
    }

    private fun folder(): File = Folders.keepDir(app, FOLDER).apply { mkdirs() }

    private fun exportSoon() {
        exportJob?.cancel()
        exportJob = scope.launch { delay(1500); runCatching { export() } }
    }

    /** Writes browser-latest.novaweb and a dated copy (the 5 newest are kept). */
    fun export(): String {
        val text = toText()
        var where = ""
        val dir = runCatching { folder() }.getOrNull()
        if (dir != null) {
            runCatching {
                val tmp = File(dir, "$LATEST.tmp")
                tmp.writeText(text)
                if (!tmp.renameTo(File(dir, LATEST))) { File(dir, LATEST).writeText(text); tmp.delete() }
                where = "Download/NovaIPTV/$FOLDER/$LATEST"
            }
            runCatching {
                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                val dated = dir.listFiles { f -> f.name.startsWith("browser-2") && f.name.endsWith(".novaweb") }?.sortedByDescending { it.name }.orEmpty()
                val count = bookmarks.value.size
                val prevCount = dated.firstOrNull()?.let { countIn(it.readText()) } ?: -1
                // The list just became empty: keep the last copy with bookmarks aside ("before emptying"), never pruned.
                if (count == 0 && prevCount > 0) runCatching { dated.first().copyTo(File(dir, "browser-kept-$stamp-before-emptying.novaweb"), overwrite = true) }
                // No new dated copy for "still empty".
                if (!(count == 0 && prevCount == 0)) File(dir, "browser-$stamp.novaweb").writeText(text)
                // Keep 20: empty copies go first, then the oldest ones.
                val all = dir.listFiles { f -> f.name.startsWith("browser-2") && f.name.endsWith(".novaweb") }?.sortedByDescending { it.name }.orEmpty()
                val extra = all.size - KEEP
                if (extra > 0) {
                    val order = all.reversed().sortedBy { if (countIn(runCatching { it.readText() }.getOrDefault("")) == 0) 0 else 1 }
                    order.take(extra).forEach { it.delete() }
                }
            }
        }
        // A file left by an earlier installation can't be overwritten directly: write it through the chosen folder.
        if (where.isEmpty() || treeUri != null) runCatching { if (writeTree(text)) where = "Download/NovaIPTV/$FOLDER/$LATEST" }
        if (where.isNotEmpty()) lastExport.value = System.currentTimeMillis()
        return where
    }

    // ------------------------------------------------------------ restoring one chosen copy

    data class Copy(val name: String, val at: Long, val count: Int, val text: String)

    private fun countIn(text: String): Int = runCatching { JSONObject(text).optJSONArray("bookmarks")?.length() ?: 0 }.getOrDefault(0)

    private val NAME_TIME = Regex("""(\d{8})-(\d{6})""")

    private fun timeOf(name: String, fallback: Long): Long =
        NAME_TIME.find(name)?.let { m -> runCatching { SimpleDateFormat("yyyyMMddHHmmss", Locale.US).parse(m.groupValues[1] + m.groupValues[2])?.time }.getOrNull() }
            ?: fallback

    /** Every saved copy (this folder, and the folder chosen once with Android's picker), newest first. */
    fun copies(): List<Copy> {
        val out = LinkedHashMap<String, Copy>()
        runCatching {
            folder().listFiles { f -> f.name.endsWith(".novaweb") }?.forEach { f ->
                runCatching { f.readText() }.getOrNull()?.let { t ->
                    out[f.name] = Copy(f.name, if (f.name == LATEST) f.lastModified() else timeOf(f.name, f.lastModified()), countIn(t), t)
                }
            }
        }
        runCatching {
            val tree = treeUri ?: return@runCatching
            val dirId = browserDirId(tree, create = false) ?: return@runCatching
            children(tree, dirId).filter { !it.dir && it.name.endsWith(".novaweb") && it.name !in out.keys }.forEach { d ->
                val uri = DocumentsContract.buildDocumentUriUsingTree(tree, d.id)
                app.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }?.let { t ->
                    out[d.name] = Copy(d.name, timeOf(d.name, 0L), countIn(t), t)
                }
            }
        }
        return out.values.sortedByDescending { it.at }
    }

    fun bookmarksIn(text: String): List<Bookmark> = runCatching {
        val a = JSONObject(text).optJSONArray("bookmarks") ?: JSONArray()
        (0 until a.length()).map { bmOf(a.getJSONObject(it)) }.filter { it.url.isNotBlank() }
    }.getOrDefault(emptyList())

    /**
     * Puts back a chosen copy. [replace] = the list becomes exactly that copy, else its missing bookmarks are added.
     * [settingsToo] = also the browser settings, filter lists and rules of that copy. Returns the number of bookmarks now.
     */
    fun restoreCopy(text: String, replace: Boolean, settingsToo: Boolean): Int {
        val mine = bookmarks.value
        if (settingsToo) {
            apply(text)
            if (!replace) mergeBookmarks(mine)
        } else if (replace) {
            bookmarks.value = sorted(bookmarksIn(text))
            save()
        } else {
            mergeBookmarks(bookmarksIn(text))
        }
        return bookmarks.value.size
    }

    /** Only remembers the folder chosen with Android's picker (its copies then appear in the list). */
    fun setTreeOnly(uri: Uri) {
        runCatching {
            app.contentResolver.takePersistableUriPermission(
                uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
        prefs.edit().putString("tree", uri.toString()).putBoolean("offer_done", true).apply()
        restoreOffer.value = false
    }

    /** The exported file, read directly or through the folder chosen once with Android's folder picker. */
    private fun readExported(): String? {
        runCatching { File(folder(), LATEST).takeIf { it.canRead() }?.readText() }.getOrNull()?.let { return it }
        return runCatching { readTree() }.getOrNull()
    }

    // ------------------------------------------------------------ the folder chosen once (kept permission)

    fun setTree(uri: Uri): Int? {
        runCatching {
            app.contentResolver.takePersistableUriPermission(
                uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
        prefs.edit().putString("tree", uri.toString()).putBoolean("offer_done", true).apply()
        restoreOffer.value = false
        val text = runCatching { readTree() }.getOrNull() ?: return null
        return runCatching { apply(text) }.getOrNull()
    }

    fun dismissOffer() {
        restoreOffer.value = false
        prefs.edit().putBoolean("offer_done", true).apply()
    }

    private data class Doc(val id: String, val name: String, val dir: Boolean)

    private fun children(tree: Uri, docId: String): List<Doc> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
        val out = ArrayList<Doc>()
        app.contentResolver.query(
            uri, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE),
            null, null, null,
        )?.use { c -> while (c.moveToNext()) out += Doc(c.getString(0), c.getString(1) ?: "", c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) }
        return out
    }

    /** The "Browser" folder: the chosen folder itself, or its "Browser" sub-folder (created when [create]). */
    private fun browserDirId(tree: Uri, create: Boolean): String? {
        val root = DocumentsContract.getTreeDocumentId(tree)
        val rootName = root.substringAfterLast('/').substringAfterLast(':')
        if (rootName.equals(FOLDER, ignoreCase = true)) return root
        children(tree, root).firstOrNull { it.dir && it.name.equals(FOLDER, ignoreCase = true) }?.let { return it.id }
        if (!create) return null
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, root)
        return DocumentsContract.createDocument(app.contentResolver, parent, DocumentsContract.Document.MIME_TYPE_DIR, FOLDER)
            ?.let { DocumentsContract.getDocumentId(it) }
    }

    private fun readTree(): String? {
        val tree = treeUri ?: return null
        val dirId = browserDirId(tree, create = false) ?: return null
        val doc = children(tree, dirId).filter { !it.dir && it.name.endsWith(".novaweb") }
            .sortedWith(compareByDescending<Doc> { it.name == LATEST }.thenByDescending { it.name })
            .firstOrNull() ?: return null
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, doc.id)
        return app.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
    }

    private fun writeTree(text: String): Boolean {
        val tree = treeUri ?: return false
        val dirId = browserDirId(tree, create = true) ?: return false
        val existing = children(tree, dirId).firstOrNull { it.name == LATEST }
        val uri = existing?.let { DocumentsContract.buildDocumentUriUsingTree(tree, it.id) }
            ?: DocumentsContract.createDocument(
                app.contentResolver, DocumentsContract.buildDocumentUriUsingTree(tree, dirId), "application/octet-stream", LATEST,
            ) ?: return false
        app.contentResolver.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray()) } ?: return false
        return true
    }
}
