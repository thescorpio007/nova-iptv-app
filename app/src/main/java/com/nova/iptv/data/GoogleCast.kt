package com.nova.iptv.data

import android.content.Context
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.SessionProvider
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * 📡 Cast to a Chromecast, or a TV with "Chromecast built-in" — Google's own Cast protocol, separate from the
 * DLNA/UPnP path in [UpnpCast] (some Chromecast-only devices don't speak DLNA at all). Uses Google's shared
 * "default media receiver" so no Nova-specific receiver app is needed — it can play, pause, seek and stop,
 * nothing fancier than that.
 */
object GoogleCast {
    data class Device(val id: String, val name: String, val route: MediaRouter.RouteInfo)

    private fun selector(): MediaRouteSelector = MediaRouteSelector.Builder()
        .addControlCategory(CastMediaControlIntent.categoryForCast(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID))
        .build()

    /** Searches for ~[millis] ms. Silently finds nothing if Google Play services isn't on this phone. */
    suspend fun discover(context: Context, millis: Long = 3000): List<Device> = suspendCancellableCoroutine { cont ->
        val router = runCatching { MediaRouter.getInstance(context) }.getOrNull()
        if (router == null) { cont.resume(emptyList()); return@suspendCancellableCoroutine }
        runCatching { CastContext.getSharedInstance(context) }
        val sel = selector()
        val found = linkedMapOf<String, Device>()
        fun note(route: MediaRouter.RouteInfo) { if (route.matchesSelector(sel) && !route.isDefault) found[route.id] = Device(route.id, route.name, route) }
        val callback = object : MediaRouter.Callback() {
            override fun onRouteAdded(r: MediaRouter, route: MediaRouter.RouteInfo) = note(route)
            override fun onRouteChanged(r: MediaRouter, route: MediaRouter.RouteInfo) = note(route)
        }
        runCatching { router.addCallback(sel, callback, MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY or MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN) }
        runCatching { router.routes.forEach { note(it) } }
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            runCatching { router.removeCallback(callback) }
            if (cont.isActive) cont.resume(found.values.toList())
        }, millis)
    }

    /** Connects to [device] and plays [url] (wrap it through [CastRelay] first if it needs headers). Null = ok, else what went wrong. */
    suspend fun cast(context: Context, device: Device, url: String, title: String, live: Boolean): String? = suspendCancellableCoroutine { cont ->
        val router = MediaRouter.getInstance(context)
        val manager = runCatching { CastContext.getSharedInstance(context).sessionManager }.getOrNull()
        if (manager == null) { cont.resume("Google Play services isn't available on this phone."); return@suspendCancellableCoroutine }
        var answered = false
        fun finish(err: String?) { if (!answered) { answered = true; if (cont.isActive) cont.resume(err) } }
        val listener = object : SessionManagerListener<CastSession> {
            override fun onSessionStarted(session: CastSession, s: String) = load(session, url, title, live) { finish(it) }
            override fun onSessionStartFailed(session: CastSession, e: Int) = finish("Couldn't connect to “${device.name}” (error $e).")
            override fun onSessionEnded(session: CastSession, e: Int) {}
            override fun onSessionResumed(session: CastSession, w: Boolean) = load(session, url, title, live) { finish(it) }
            override fun onSessionResumeFailed(session: CastSession, e: Int) {}
            override fun onSessionSuspended(session: CastSession, e: Int) {}
            override fun onSessionStarting(session: CastSession) {}
            override fun onSessionEnding(session: CastSession) {}
            override fun onSessionResuming(session: CastSession, s: String) {}
        }
        manager.addSessionManagerListener(listener, CastSession::class.java)
        cont.invokeOnCancellation { runCatching { manager.removeSessionManagerListener(listener, CastSession::class.java) } }
        runCatching { router.selectRoute(device.route) }
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ finish("Couldn't connect to “${device.name}”.") }, 15_000)
    }

    // ------------------------------------------------------------------ 📡 TV remote, from the notification

    data class Position(val posMs: Long, val durMs: Long, val playing: Boolean)

    private fun client(context: Context) =
        runCatching { CastContext.getSharedInstance(context).sessionManager.currentCastSession?.remoteMediaClient }.getOrNull()

    /** The Chromecast session's own position/duration/playing state right now, or null if nothing is connected. */
    fun position(context: Context): Position? {
        val c = client(context) ?: return null
        val playing = c.isPlaying || runCatching { c.playerState }.getOrNull() == com.google.android.gms.cast.MediaStatus.PLAYER_STATE_BUFFERING
        val dur = runCatching { c.streamDuration }.getOrDefault(-1L).coerceAtLeast(0L)
        return Position(c.approximateStreamPosition.coerceAtLeast(0L), dur, playing)
    }

    fun pause(context: Context) { runCatching { client(context)?.pause() } }
    fun resume(context: Context) { runCatching { client(context)?.play() } }
    fun stop(context: Context) { runCatching { client(context)?.stop() } }

    /** Seeks by [deltaMs] from wherever it is now. */
    fun seekBy(context: Context, deltaMs: Long) {
        val c = client(context) ?: return
        val target = (c.approximateStreamPosition + deltaMs).coerceAtLeast(0L)
        runCatching { c.seek(com.google.android.gms.cast.MediaSeekOptions.Builder().setPosition(target).build()) }
    }

    private fun load(session: CastSession, url: String, title: String, live: Boolean, done: (String?) -> Unit) {
        val mime = when (url.substringBefore('?').substringAfterLast('.', "").lowercase()) {
            "m3u8" -> "application/x-mpegurl"; "mkv" -> "video/x-matroska"; else -> "video/mp4"
        }
        val meta = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply { putString(MediaMetadata.KEY_TITLE, title) }
        val info = MediaInfo.Builder(url)
            .setStreamType(if (live) MediaInfo.STREAM_TYPE_LIVE else MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(mime).setMetadata(meta).build()
        val client = session.remoteMediaClient
        if (client == null) { done("“${session.castDevice?.friendlyName}” has no player."); return }
        runCatching {
            client.load(MediaLoadRequestData.Builder().setMediaInfo(info).setAutoplay(true).build())
                .setResultCallback { r -> done(if (r.status.isSuccess) null else "Couldn't start playback (${r.status.statusMessage ?: "unknown"}).") }
        }.onFailure { done("Couldn't start playback (${it.message ?: "unknown"}).") }
    }
}

/** Nova's own Cast options: Google's shared "default media receiver", nothing Nova-specific to register. */
class NovaCastOptionsProvider : OptionsProvider {
    override fun getCastOptions(context: Context): CastOptions =
        CastOptions.Builder().setReceiverApplicationId(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID).build()

    override fun getAdditionalSessionProviders(context: Context): List<SessionProvider>? = null
}
