package com.nova.iptv.player

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout

/** 🎞 Second video engine (VLC / libVLC, © VideoLAN, LGPL 2.1). Plain full-screen player: OK = pause, ◀ ▶ = ±10 s, MENU = audio / subtitles. */
class VlcPlayerActivity : Activity() {
    private var lib: LibVLC? = null
    private var mp: MediaPlayer? = null
    private var hw = true
    private var triedSoft = false
    private lateinit var info: TextView
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private var url = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        url = intent.getStringExtra("url").orEmpty()
        val title = intent.getStringExtra("title").orEmpty()
        hw = intent.getBooleanExtra("hw", true)
        val startMs = intent.getLongExtra("start", 0L)
        val layout = VLCVideoLayout(this)
        info = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt()); textSize = 15f; setPadding(30, 20, 30, 20)
            setBackgroundColor(0x99000000.toInt()); gravity = Gravity.CENTER
            text = "🎞 VLC engine · $title"
        }
        val root = FrameLayout(this).apply {
            setBackgroundColor(0xFF000000.toInt())
            addView(layout, FrameLayout.LayoutParams(-1, -1))
            addView(info, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        }
        setContentView(root)
        handler.postDelayed({ info.visibility = View.GONE }, 4000)
        try {
            val l = LibVLC(this, arrayListOf("--network-caching=3000", "--no-drop-late-frames", "--no-skip-frames"))
            lib = l
            val m = MediaPlayer(l)
            mp = m
            m.attachViews(layout, null, false, false)
            m.setEventListener { e ->
                if (e.type == MediaPlayer.Event.EncounteredError) handler.post { onError() }
            }
            play(startMs)
        } catch (t: Throwable) {
            Toast.makeText(this, "VLC engine is not available on this device", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private fun play(startMs: Long) {
        val m = mp ?: return
        val l = lib ?: return
        val media = Media(l, Uri.parse(url))
        media.setHWDecoderEnabled(hw, false)
        intent.getStringExtra("ua")?.takeIf { it.isNotBlank() }?.let { media.addOption(":http-user-agent=$it") }
        if (startMs > 0) media.addOption(":start-time=${startMs / 1000}")
        m.media = media
        media.release()
        m.play()
    }

    private fun onError() {
        if (hw && !triedSoft) {
            triedSoft = true; hw = false
            say("Hardware decoding failed — trying software…")
            mp?.stop(); play(0)
        } else say("This stream cannot be played by the VLC engine either.")
    }

    private fun say(t: String) {
        info.text = t; info.visibility = View.VISIBLE
        handler.removeCallbacksAndMessages(null)
        handler.postDelayed({ info.visibility = View.GONE }, 4000)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val m = mp ?: return super.onKeyDown(keyCode, event)
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                if (m.isPlaying) { m.pause(); say("❚❚ Paused") } else { m.play(); say("▶ Playing") }
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> { if (m.isSeekable) { m.time = (m.time - 10_000).coerceAtLeast(0); say("◀ 10 s") }; return true }
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { if (m.isSeekable) { m.time = m.time + 10_000; say("10 s ▶") }; return true }
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_UP -> { tracks(); return true }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun tracks() {
        val m = mp ?: return
        val audio = m.audioTracks?.toList().orEmpty()
        val subs = m.spuTracks?.toList().orEmpty()
        val names = ArrayList<String>(); val acts = ArrayList<() -> Unit>()
        audio.forEach { t -> names += "🔊 ${t.name}"; acts += { m.audioTrack = t.id } }
        subs.forEach { t -> names += "💬 ${t.name}"; acts += { m.spuTrack = t.id } }
        if (names.isEmpty()) { say("No other audio or subtitle tracks"); return }
        AlertDialog.Builder(this).setTitle("Audio & subtitles")
            .setItems(names.toTypedArray()) { _, i -> acts[i]() }.show()
    }

    override fun onStop() { super.onStop(); mp?.pause() }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        runCatching { mp?.stop(); mp?.detachViews(); mp?.release(); lib?.release() }
    }

    companion object {
        fun open(c: Context, item: PlayItem, hw: Boolean, startMs: Long): Boolean = try {
            c.startActivity(Intent(c, VlcPlayerActivity::class.java)
                .putExtra("url", item.url).putExtra("title", item.title).putExtra("hw", hw).putExtra("start", startMs))
            true
        } catch (t: Throwable) { false }
    }
}
