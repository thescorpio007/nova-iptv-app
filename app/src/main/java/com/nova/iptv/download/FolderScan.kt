package com.nova.iptv.download

import android.net.Uri
import android.util.Base64
import android.util.Log
import com.nova.iptv.NovaApp
import com.nova.iptv.data.DownloadItem
import com.nova.iptv.data.DownloadStatus
import com.nova.iptv.data.ItemType
import com.nova.iptv.data.Locations
import com.nova.iptv.data.XtreamApi
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Folders and the Downloads list stay in line:
 *  - every download writes a small record (".nova-index.json") into its own folder: title, type, where it comes from
 *    (no password) and, while partial, which pieces are saved. A drive moved to another device or a reinstall keep the knowledge;
 *  - a while after Nova starts, a quiet scan walks the Films / Series / Recordings folders and reflects what it finds
 *    (finished, partial, new) and what is gone (file missing / drive not connected). It remembers what it saw
 *    (name, size, date), so only new or changed files are looked at next time.
 */
object FolderScan {
    private const val TAG = "NovaTest"
    private const val MANIFEST = ".nova-index.json"
    private val VIDEO = setOf("mp4", "mkv", "ts", "avi", "mov", "m4v", "webm", "mpg", "mpeg", "wmv", "flv", "3gp", "m2ts")
    private val lastWrite = ConcurrentHashMap<String, Long>()
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "nova-manifest").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }

    // ------------------------------------------------------------------ the record in each folder

    /** Writes this download's record (throttled to one every 60 s unless [force]). */
    fun writeManifest(id: String, force: Boolean = true) {
        val now = System.currentTimeMillis()
        if (!force && now - (lastWrite[id] ?: 0L) < 60_000) return
        lastWrite[id] = now
        io.execute { runCatching { writeNow(id) } }
    }

    private fun srcOf(url: String): JSONObject? {
        val acc = DownloadCenter.accountOf(url)
        val last = runCatching { Uri.parse(url).path?.substringAfterLast('/') }.getOrNull().orEmpty()
        if (acc != null && last.contains('.') && ("/movie/" in url || "/series/" in url)) {
            return JSONObject().put("t", "x").put("host", hostOf(acc.server)).put("user", acc.username)
                .put("media", if ("/series/" in url) "series" else "movie")
                .put("id", last.substringBeforeLast('.')).put("ext", last.substringAfterLast('.'))
        }
        return if (url.startsWith("http", ignoreCase = true)) JSONObject().put("t", "l").put("url", url) else null
    }

    private fun hostOf(server: String): String = runCatching { java.net.URI(XtreamApi.normalizeServer(server)).host }.getOrNull().orEmpty()

    private fun urlOf(src: JSONObject?): String? {
        src ?: return null
        if (src.optString("t") == "l") return src.optString("url").takeIf { it.isNotBlank() }
        val acc = DownloadCenter.accountsList()
            .firstOrNull { hostOf(it.server) == src.optString("host") && it.username == src.optString("user") } ?: return null
        val media = if (src.optString("media") == "series") "series" else "movie"
        return "${XtreamApi.normalizeServer(acc.server)}/$media/${Uri.encode(acc.username)}/${Uri.encode(acc.password)}/${src.optString("id")}.${src.optString("ext")}"
    }

    @Synchronized private fun writeNow(id: String) {
        val d = DownloadCenter.get(id) ?: return
        if (d.kind != ItemType.MOVIE && d.kind != ItemType.EPISODE) return
        if (d.parts > 0 && d.status != DownloadStatus.DONE) return // a streaming (HLS) download that is not finished can't be taken along
        if (d.status == DownloadStatus.FAILED) return
        val f = File(d.path)
        val dir = f.parentFile ?: return
        if (!dir.exists()) return
        val entry = JSONObject().put("title", d.title).put("kind", d.kind)
            .put("status", if (d.status == DownloadStatus.DONE) "DONE" else "PARTIAL")
            .put("total", if (d.totalBytes > 0) d.totalBytes else f.length())
        srcOf(d.url)?.let { entry.put("src", it) }
        if (d.status != DownloadStatus.DONE) {
            val side = Sidecar.file(d.path, "pieces")
            if (side.exists()) entry.put("pieces", Base64.encodeToString(side.readBytes(), Base64.NO_WRAP)) else return
        }
        val root = readManifest(dir) ?: JSONObject()
        val files = root.optJSONObject("files") ?: JSONObject().also { root.put("files", it) }
        files.put(f.name, entry)
        root.put("v", 1)
        File(dir, MANIFEST).writeText(root.toString())
    }

    /** The file was deleted from Downloads: its record goes too. */
    fun forget(path: String) {
        io.execute {
            runCatching {
                val f = File(path)
                val dir = f.parentFile ?: return@runCatching
                val root = readManifest(dir) ?: return@runCatching
                val files = root.optJSONObject("files") ?: return@runCatching
                if (files.has(f.name)) {
                    files.remove(f.name)
                    if (files.length() == 0) File(dir, MANIFEST).delete() else File(dir, MANIFEST).writeText(root.toString())
                }
            }
        }
    }

    private fun readManifest(dir: File): JSONObject? = runCatching {
        val m = File(dir, MANIFEST)
        if (m.exists()) JSONObject(m.readText()) else null
    }.getOrNull()

    // ------------------------------------------------------------------ the scan after start

    /** A minute after start (and after a film stops playing) the folders are looked at once, quietly. */
    fun start(app: NovaApp) {
        Thread({
            try {
                Thread.sleep(60_000)
                var waits = 0
                while (com.nova.iptv.data.MemLog.what.isNotBlank() && waits++ < 20) Thread.sleep(30_000)
                run(app)
            } catch (_: InterruptedException) {
            } catch (e: Exception) {
                Log.w(TAG, "FOLDERSCAN failed: ${e.message}")
            }
        }, "nova-folderscan").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
    }

    private fun loadCache(f: File): MutableMap<String, String> {
        val m = HashMap<String, String>()
        runCatching {
            val o = JSONObject(f.readText())
            o.keys().forEach { k -> m[k] = o.optString(k) }
        }
        return m
    }

    @Synchronized fun run(app: NovaApp) {
        val t0 = System.currentTimeMillis()
        val cacheFile = File(app.filesDir, "folder-scan.json")
        val cache = loadCache(cacheFile)
        val items = DownloadCenter.items.value
        val known = HashSet<String>().also { s -> items.forEach { s += it.path } }
        val dirs = LinkedHashMap<String, String>()
        for ((k, kind) in listOf(Locations.Kind.MOVIES to ItemType.MOVIE, Locations.Kind.SERIES to ItemType.EPISODE, Locations.Kind.RECORDINGS to "recording")) {
            val d = runCatching { Locations.dir(k) }.getOrNull() ?: continue
            if (d.exists() && d.isDirectory) dirs.putIfAbsent(d.absolutePath, kind)
        }
        val fresh = ArrayList<DownloadItem>()
        var unchanged = 0
        var fromRecord = 0
        val seenNow = HashMap<String, String>()
        for ((root, kind) in dirs) {
            walk(File(root), 0) { f ->
                val p = f.absolutePath
                val sig = "${f.length()}:${f.lastModified()}"
                seenNow[p] = sig
                if (p in known || cache[p] == sig) { unchanged++; return@walk }
                adopt(f, kind)?.let { fresh += it; if (it.note?.contains("partial") == true) fromRecord++ }
            }
        }
        DownloadCenter.addAll(fresh)
        var missing = 0
        var absent = 0
        var back = 0
        for (it in items) {
            if (it.kind == "livebuffer") continue
            if (it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.QUEUED || it.status == DownloadStatus.RECORDING) continue
            val f = File(it.path)
            if (f.exists()) {
                if (it.error?.startsWith("File missing") == true) {
                    back++
                    val whole = it.totalBytes <= 0 || f.length() >= it.totalBytes
                    DownloadCenter.update(it.id) { d -> d.copy(status = if (whole) DownloadStatus.DONE else DownloadStatus.PAUSED, error = null, note = null) }
                } else if (it.note?.startsWith("💾") == true) {
                    DownloadCenter.update(it.id) { d -> d.copy(note = null) }
                }
                continue
            }
            // A download that never started has no file yet: not "missing".
            if (it.status != DownloadStatus.DONE && it.doneBytes <= 0) continue
            val parent = f.parentFile
            if (parent != null && parent.exists()) {
                if (it.error?.startsWith("File missing") != true) {
                    missing++
                    DownloadCenter.update(it.id) { d -> d.copy(status = DownloadStatus.FAILED, error = "File missing — deleted or moved", speed = 0, note = null) }
                }
            } else {
                absent++
                if (it.note?.startsWith("💾") != true) DownloadCenter.update(it.id) { d -> d.copy(note = "💾 Drive not connected") }
            }
        }
        runCatching {
            val o = JSONObject()
            seenNow.forEach { (k, v) -> o.put(k, v) }
            cacheFile.writeText(o.toString())
        }
        Log.i(TAG, "FOLDERSCAN ${seenNow.size} files: +${fresh.size} new (${fromRecord} partial from records), $unchanged unchanged, " +
            "$missing missing, $absent on a drive that is not connected, $back back · ${System.currentTimeMillis() - t0} ms")
    }

    private fun walk(dir: File, depth: Int, visit: (File) -> Unit) {
        val list = dir.listFiles() ?: return
        for (f in list) {
            val n = f.name
            if (f.isDirectory) {
                if (depth < 4 && !n.startsWith(".") && !n.contains("buffer", true) && !n.contains("readahead", true) && !n.contains("livebuf", true)) walk(f, depth + 1, visit)
            } else if (!n.startsWith(".") && n.substringAfterLast('.', "").lowercase() in VIDEO && f.length() >= 256 * 1024) {
                visit(f)
            }
        }
    }

    /** A file in the folders that the list does not know: finished, partial (from its record) or just "found". */
    private fun adopt(f: File, kind: String): DownloadItem? {
        val entry = readManifest(f.parentFile ?: return null)?.optJSONObject("files")?.optJSONObject(f.name)
        val name = f.nameWithoutExtension
        if (entry == null) {
            return DownloadItem(
                id = UUID.randomUUID().toString(), title = name, kind = kind, url = Uri.fromFile(f).toString(), path = f.absolutePath,
                totalBytes = f.length(), doneBytes = f.length(), status = DownloadStatus.DONE, createdAt = f.lastModified(),
                note = "📂 Found on drive",
            )
        }
        val title = entry.optString("title").ifBlank { name }
        val k = entry.optString("kind").ifBlank { kind }
        val total = entry.optLong("total", f.length())
        val url = urlOf(entry.optJSONObject("src")) ?: Uri.fromFile(f).toString()
        if (entry.optString("status") == "DONE") {
            return DownloadItem(
                id = UUID.randomUUID().toString(), title = title, kind = k, url = url, path = f.absolutePath,
                totalBytes = total, doneBytes = f.length(), status = DownloadStatus.DONE, createdAt = f.lastModified(),
                note = "📂 Found on drive" + if (total > 0 && f.length() != total) " · size differs from its record" else "",
            )
        }
        // Partial: the piece map from the record lets it continue where it stopped.
        val bytes = runCatching { Base64.decode(entry.optString("pieces"), Base64.NO_WRAP) }.getOrNull()
        val canResume = bytes != null && bytes.size >= 8 && url.startsWith("http", ignoreCase = true)
        val item = DownloadItem(
            id = UUID.randomUUID().toString(), title = title, kind = k, url = url, path = f.absolutePath,
            totalBytes = total, doneBytes = 0, createdAt = f.lastModified(),
            status = if (canResume) DownloadStatus.PAUSED else DownloadStatus.FAILED,
            error = if (canResume) null else "Partial film — its source is not on this device",
            note = if (canResume) "📂 Found on drive — partial, press ▶ to continue" else null,
        )
        if (!canResume) return item
        runCatching { Sidecar.file(f.absolutePath, "pieces").writeBytes(bytes!!) }
        val done = runCatching { PieceMap.of(item)?.doneBytes() }.getOrNull() ?: 0L
        return item.copy(doneBytes = done)
    }
}
