package com.nova.iptv.download

import android.content.Context
import com.nova.iptv.data.DownloadItem
import com.nova.iptv.data.DownloadStatus
import com.nova.iptv.data.Folders
import com.nova.iptv.data.ItemType
import com.nova.iptv.data.Storage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.util.UUID

/** The list of downloads and recordings, shared by the screens, the player and the download service. */
object DownloadCenter {

    private lateinit var storage: Storage
    private val lock = Any()
    private val _items = MutableStateFlow<List<DownloadItem>>(emptyList())
    val items: StateFlow<List<DownloadItem>> = _items
    private var lastSave = 0L

    fun init(storage: Storage) {
        this.storage = storage
        // After a restart nothing is running any more.
        _items.value = storage.downloads.map {
            when (it.status) {
                DownloadStatus.DOWNLOADING, DownloadStatus.QUEUED -> it.copy(status = DownloadStatus.PAUSED, note = "⏸ Interrupted — resumes by itself")
                DownloadStatus.RECORDING -> it.copy(status = DownloadStatus.DONE, doneBytes = File(it.path).length())
                else -> it
            }
        }
        storage.downloads = _items.value
    }

    fun get(id: String): DownloadItem? = _items.value.firstOrNull { it.id == id }

    fun accountsList(): List<com.nova.iptv.data.Account> = runCatching { storage.accounts }.getOrDefault(emptyList())

    /** Several items at once (found by the folder scan). */
    fun addAll(list: List<DownloadItem>) {
        if (list.isEmpty()) return
        synchronized(lock) {
            _items.value = list + _items.value
            storage.downloads = _items.value
        }
    }

    /** Entries whose file is gone ("File missing") are removed from the list. */
    fun removeMissing(): Int {
        val gone = _items.value.filter { it.status == DownloadStatus.FAILED && it.error?.startsWith("File missing") == true }
        gone.forEach { remove(it.id, deleteFile = false) }
        return gone.size
    }

    fun add(item: DownloadItem) {
        synchronized(lock) {
            _items.value = listOf(item) + _items.value
            storage.downloads = _items.value
        }
    }

    fun update(id: String, persist: Boolean = true, change: (DownloadItem) -> DownloadItem) {
        var finished = false
        var changedTo: String? = null
        synchronized(lock) {
            val before = _items.value.firstOrNull { it.id == id }?.status
            _items.value = _items.value.map { if (it.id == id) change(it) else it }
            val now = System.currentTimeMillis()
            if (persist || now - lastSave > 5000) {
                storage.downloads = _items.value
                lastSave = now
            }
            val after = _items.value.firstOrNull { it.id == id }
            if (after != null && before != after.status) changedTo = after.status
            finished = before != DownloadStatus.DONE && after != null && after.status == DownloadStatus.DONE &&
                after.parts == 0 && (after.kind == ItemType.MOVIE || after.kind == ItemType.EPISODE)
        }
        // ✔ A film that just finished is checked (and corrected) in the background.
        if (finished) DownloadVerify.schedule(id)
        // The folder's own record follows the download (started, paused, done) so a drive carries its knowledge along.
        if (changedTo == DownloadStatus.DONE || changedTo == DownloadStatus.PAUSED || changedTo == DownloadStatus.DOWNLOADING) FolderScan.writeManifest(id)
    }

    fun remove(id: String, deleteFile: Boolean) {
        val item = get(id) ?: return
        synchronized(lock) {
            _items.value = _items.value.filterNot { it.id == id }
            storage.downloads = _items.value
        }
        if (deleteFile) runCatching { File(item.path).delete() }
        if (deleteFile) runCatching { FolderScan.forget(item.path) }
        // The progress records go with the film (otherwise a new download of it would believe pieces are saved that are not).
        if (deleteFile) runCatching { Sidecar.clear(item.path); com.nova.iptv.download.PieceMap.forget(id) }
        if (deleteFile && item.kind == "recording") runCatching {
            HlsDownload.indexFile(item.path).delete()
            var n = 2
            while (File(LiveRec.partPath(item.path, n)).delete()) n++
        }
    }

    /** A download being watched while it downloads: it goes first. */
    @Volatile private var priorityId: String? = null

    /** Links (not your IPTV servers) downloading at the same time. */
    const val LINK_SLOTS = 4

    /** The IPTV account a download comes from, or null for other links. */
    fun accountOf(url: String): com.nova.iptv.data.Account? {
        val host = runCatching { java.net.URI(url).host }.getOrNull() ?: return null
        return runCatching { storage.accounts }.getOrDefault(emptyList()).firstOrNull { a ->
            runCatching { java.net.URI(com.nova.iptv.data.XtreamApi.normalizeServer(a.server)).host }.getOrNull() == host
        }
    }

    fun isServer(url: String): Boolean = accountOf(url) != null

    /**
     * Lanes: each IPTV server downloads one film at a time ("srv:<account>", so watching is never blocked);
     * other links share the "link" lane, up to [LINK_SLOTS] at once.
     */
    fun laneOf(url: String): String = accountOf(url)?.let { "srv:" + it.id } ?: "link"

    /** Takes the next waiting download of this lane and marks it running (so two workers never take the same). */
    fun claimNext(lane: String): DownloadItem? = synchronized(lock) {
        val list = _items.value
        // 📼 A film the player is saving with its own connection is never taken (no second connection).
        val pick = priorityId?.let { id -> list.firstOrNull { it.id == id && it.status == DownloadStatus.QUEUED && laneOf(it.url) == lane && !FilmKeep.attached(it.id) } }
            ?: list.lastOrNull { it.status == DownloadStatus.QUEUED && laneOf(it.url) == lane && !FilmKeep.attached(it.id) }
            ?: return@synchronized null
        val running = pick.copy(status = DownloadStatus.DOWNLOADING, error = null)
        _items.value = list.map { if (it.id == pick.id) running else it }
        storage.downloads = _items.value
        running
    }

    fun nextQueued(): DownloadItem? = _items.value.lastOrNull { it.status == DownloadStatus.QUEUED }

    /** For a waiting download: what it waits for ("Subtv is busy with “Pirates…” (18 min left)"). */
    fun waitingNote(d: DownloadItem): String {
        val lane = laneOf(d.url)
        val running = _items.value.filter { it.id != d.id && it.status == DownloadStatus.DOWNLOADING && laneOf(it.url) == lane }
        if (running.isEmpty()) return "waiting for its turn"
        fun left(r: DownloadItem) = if (r.speed > 0 && r.totalBytes > r.doneBytes) {
            val sec = (r.totalBytes - r.doneBytes) / r.speed
            " (" + (if (sec >= 3600) "${sec / 3600} h ${sec % 3600 / 60} min" else if (sec >= 60) "${sec / 60} min" else "$sec s") + " left)"
        } else ""
        if (lane == "link") return if (running.size >= LINK_SLOTS) "waiting — $LINK_SLOTS links already downloading" else "waiting for its turn"
        val acc = accountOf(d.url)?.name ?: "This server"
        return "waiting — $acc is busy with “${running.first().title}”" + left(running.first())
    }

    /**
     * "Download & watch": starts (or resumes) this download right away. Another download that is running
     * waits in the queue meanwhile (it continues later from where it stopped).
     */
    fun watchNow(context: Context, title: String, url: String, ext: String, kind: String, icon: String?, subFolder: String = "", autoNumber: Boolean = false): DownloadItem {
        val item = _items.value.firstOrNull { it.url == url && it.status != DownloadStatus.FAILED }
            ?: run {
                val dir = com.nova.iptv.data.Locations.dirFor(
                    if (kind == ItemType.MOVIE) com.nova.iptv.data.Locations.Kind.MOVIES else com.nova.iptv.data.Locations.Kind.SERIES, subFolder,
                )
                val name = if (autoNumber) uniqueTitle(dir, title) else title
                val file = Folders.uniqueFile(dir, name, ext.ifBlank { "mp4" })
                if (!file.exists()) runCatching { Sidecar.clear(file.absolutePath) } // a new file starts with clean progress records
                DownloadItem(
                    id = UUID.randomUUID().toString(), title = name, kind = kind, url = url,
                    path = file.absolutePath, icon = icon, createdAt = System.currentTimeMillis(),
                    status = DownloadStatus.PAUSED,
                ).also { add(it) }
            }
        if (item.status == DownloadStatus.DONE) return item
        priorityId = item.id
        // Others that are downloading step back into the queue (they keep what they already have).
        // Others of the same lane step back into the queue (they keep what they already have):
        // the same server always; for links only when all slots are taken.
        val lane = laneOf(item.url)
        val sameLane = _items.value.filter { it.id != item.id && it.status == DownloadStatus.DOWNLOADING && laneOf(it.url) == lane }
        val stepBack = if (lane == "link") sameLane.drop(LINK_SLOTS - 1) else sameLane
        stepBack.forEach { other -> update(other.id) { o -> o.copy(status = DownloadStatus.QUEUED) } }
        if (get(item.id)?.status != DownloadStatus.DOWNLOADING) {
            update(item.id) { it.copy(status = DownloadStatus.QUEUED, error = null) }
        }
        DownloadService.start(context)
        return get(item.id) ?: item
    }

    /**
     * A name that is not used yet: the title as it is, or "Title (2)", "Title (3)"… when a download of that name is in the list
     * (any state) or a file of that name is already in the folder (any extension, capitals ignored). The shown name and
     * the file on the box get the same number.
     */
    fun uniqueTitle(dir: java.io.File, title: String): String {
        val taken = HashSet<String>()
        _items.value.forEach {
            taken += Folders.safeFileName(it.title).lowercase()
            taken += java.io.File(it.path).nameWithoutExtension.lowercase()
        }
        dir.list()?.forEach { taken += it.substringBeforeLast('.').lowercase() }
        fun used(t: String) = Folders.safeFileName(t).lowercase() in taken
        if (!used(title)) return title
        var n = 2
        while (used("$title ($n)")) n++
        return "$title ($n)"
    }

    fun enqueue(context: Context, title: String, url: String, ext: String, kind: String, icon: String?, subFolder: String = "", autoNumber: Boolean = false, deferStart: Boolean = false): DownloadItem {
        val existing = _items.value.firstOrNull { it.url == url && it.status != DownloadStatus.FAILED }
        if (existing != null) {
            if (existing.status == DownloadStatus.PAUSED && !deferStart) resume(context, existing.id)
            return existing
        }
        val dir = com.nova.iptv.data.Locations.dirFor(
                    if (kind == ItemType.MOVIE) com.nova.iptv.data.Locations.Kind.MOVIES else com.nova.iptv.data.Locations.Kind.SERIES, subFolder,
                )
        val name = if (autoNumber) uniqueTitle(dir, title) else title
        val file = Folders.uniqueFile(dir, name, ext.ifBlank { "mp4" })
        if (!file.exists()) runCatching { Sidecar.clear(file.absolutePath) } // a new file starts with clean progress records
        val item = DownloadItem(
            id = UUID.randomUUID().toString(),
            title = name,
            kind = kind,
            url = url,
            path = file.absolutePath,
            icon = icon,
            createdAt = System.currentTimeMillis(),
            status = if (deferStart) DownloadStatus.PAUSED else DownloadStatus.QUEUED,
            note = if (deferStart) "Starts when you leave the player (your account allows 1 connection)" else null,
        )
        add(item)
        if (deferStart) { synchronized(deferred) { deferred.add(item.id) } } else DownloadService.start(context)
        return item
    }

    private val deferred = mutableSetOf<String>()

    private val retries = java.util.concurrent.ConcurrentHashMap<String, Int>()
    fun nextRetry(id: String): Int = retries.merge(id, 1) { x, y -> x + y } ?: 1
    fun resetRetries(id: String) { if (retries.isNotEmpty()) retries.remove(id) }

    /** Note on a download that stepped aside because you opened a stream on its server (1-connection account). */
    const val AUTO_NOTE = "⏸ Paused while you watch — resumes by itself"

    /**
     * You opened a stream (film, episode, channel, link) on this server and the account allows only one connection:
     * its running download steps aside. Not for downloads the player itself feeds from.
     */
    fun pauseForWatching(context: Context, url: String) {
        val acc = accountOf(url) ?: return
        val allowed = storage.maxConnections(acc.id).takeIf { it > 0 } ?: 1
        if (allowed >= 2) return
        _items.value.filter {
            (it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.QUEUED) &&
                accountOf(it.url)?.id == acc.id && !FilmKeep.attached(it.id)
        }.forEach { d -> update(d.id) { it.copy(status = DownloadStatus.PAUSED, speed = 0, note = AUTO_NOTE) } }
    }

    /** The player closed: downloads that stepped aside continue in the background until they are complete. */
    fun resumeAutoPaused(context: Context) {
        _items.value.filter { it.status == DownloadStatus.PAUSED && it.note?.startsWith("⏸") == true }
            .forEach { d -> update(d.id) { it.copy(status = DownloadStatus.QUEUED, error = null, note = null) } }
        if (_items.value.any { it.status == DownloadStatus.QUEUED }) DownloadService.start(context)
    }

    /** Downloads that waited for the player (accounts with 1 connection) start now. */
    fun startDeferred(context: Context) {
        val ids = synchronized(deferred) { deferred.toList().also { deferred.clear() } }
        ids.forEach { id -> if (get(id)?.status == DownloadStatus.PAUSED) resume(context, id) }
    }

    fun pause(id: String) = update(id) {
        if (it.status == DownloadStatus.QUEUED || it.status == DownloadStatus.DOWNLOADING) {
            it.copy(status = DownloadStatus.PAUSED, speed = 0)
        } else {
            it
        }
    }

    fun resume(context: Context, id: String) {
        update(id) { it.copy(status = DownloadStatus.QUEUED, error = null) }
        DownloadService.start(context)
    }

    fun isDownloaded(url: String): Boolean =
        _items.value.any { it.url == url && it.status == DownloadStatus.DONE && File(it.path).exists() }
}
