package com.nova.iptv

import android.app.Application
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import com.nova.iptv.data.Folders
import com.nova.iptv.data.Storage
import com.nova.iptv.data.XtreamApi
import com.nova.iptv.download.DownloadCenter
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

@OptIn(UnstableApi::class)
class NovaApp : Application() {

    lateinit var storage: Storage
        private set

    val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .followSslRedirects(true)
            .addInterceptor(com.nova.iptv.data.LinkHeadersInterceptor { if (::storage.isInitialized) storage else null })
            .let { com.nova.iptv.data.LegacyTls.apply(this, it) }
            .build()
    }

    val api: XtreamApi by lazy { XtreamApi(http) { storage.userAgent } }

    private val databaseProvider by lazy { StandaloneDatabaseProvider(this) }

    /** Folder actually used by the movie cache (shown in Settings). */
    var vodCacheFolder: File? = null
        private set

    /** Folder actually used by the HLS live segment cache. */
    var liveHlsCacheFolder: File? = null
        private set

    /**
     * Rolling disk cache for movies and episodes. When it is full, the least recently
     * used pieces are deleted automatically. Only one may exist per folder, so the folder
     * choice takes effect after the app restarts.
     */
    val vodCache: SimpleCache by lazy {
        openCache(Folders.BUFFER_MOVIES, storage.vodCacheMb.toLong()) { vodCacheFolder = it }
    }

    /** HLS films: pieces read ahead (Buffer/readahead-hls). Nova keeps it to the read-ahead size and empties it per film. */
    val vodHlsCache: SimpleCache by lazy {
        openCache("Buffer/readahead-hls", 4096L) { }
    }

    /** Rolling disk cache for live HLS (.m3u8) segments, used when the live disk buffer is on. */
    val liveHlsCache: SimpleCache by lazy {
        openCache(Folders.BUFFER_LIVE_HLS, storage.liveDiskMb.toLong()) { liveHlsCacheFolder = it }
    }

    private fun openCache(sub: String, sizeMb: Long, used: (File) -> Unit): SimpleCache {
        val evictor = { LeastRecentlyUsedCacheEvictor(sizeMb * 1024L * 1024L) }
        val preferred = Folders.bufferDir(this, sub, storage.usePublicFolder)
        return try {
            SimpleCache(preferred, evictor(), databaseProvider).also { used(preferred) }
        } catch (e: Exception) {
            val fallback = File(cacheDir, sub).apply { mkdirs() }
            SimpleCache(fallback, evictor(), databaseProvider).also { used(fallback) }
        }
    }

    override fun onCreate() {
        super.onCreate()
        com.nova.iptv.download.Sidecar.dir = java.io.File(filesDir, "dl-progress")
        storage = Storage(this)
        com.nova.iptv.data.MemLog.start(this)
        Folders.customRoot = storage.storageRoot
        com.nova.iptv.data.Locations.init(this, storage)
        // 🗒 The 7-day record (a text file a day, updated every second), after the folders are known.
        com.nova.iptv.data.NovaRecord.init(this)
        com.nova.iptv.data.NovaConnector.init(this)
        runCatching { com.nova.iptv.player.CatWatch.migrateDefaultOff(this) }
        com.nova.iptv.data.NovaRecord.event("START", "Nova " + runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() + " started")
        DownloadCenter.init(storage)
        runCatching { DownloadCenter.resumeAutoPaused(this) } // stepped aside for a stream when Nova was closed: continue
        com.nova.iptv.download.FolderScan.start(this) // a minute after start: the folders and the Downloads list are put in line, quietly
        com.nova.iptv.download.DownloadVerify.init(this)
        // 📼 Leftover hidden live buffers (power cut, restart, crash): deleted at once, in the background.
        runCatching { com.nova.iptv.download.LiveBuffer.cleanAtStart(this) }
        com.nova.iptv.data.CrashLog.install(this)
        com.nova.iptv.data.StreamCheck.init(this)
        com.nova.iptv.data.PlaybackLog.init(this)
        storage.migrateLinkConnections()
        com.nova.iptv.data.FilterLists.init(this, http)
        com.nova.iptv.data.WebStore.init(this)
        com.nova.iptv.data.AdBlock.init(this, http)
        com.nova.iptv.data.DnsFilter.init(this, http)
        // Bookmarks between Nova devices on the home Wi-Fi (Web ⚙ › Send / Receive bookmarks).
        runCatching { com.nova.iptv.data.LocalShare.start(this, http) }
        // New builds: checked every 6 hours, offered in a popup on whichever Nova screen is in front.
        runCatching { com.nova.iptv.Updater.watch(this) }
        com.nova.iptv.TopActivity.watch(this)
        // Downloads waiting for a USB drive start when it is plugged in.
        runCatching { com.nova.iptv.download.StorageRules.watchDrives(this) }
        // ⏰ Scheduled recordings: alarms set again (after an update or a restart).
        runCatching { com.nova.iptv.download.RecSchedule.rearm(this) }
    }
}
