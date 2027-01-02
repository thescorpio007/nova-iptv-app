package com.nova.iptv.player

import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Live AI subtitles — cloud engine (step 1; a fully on-device engine is a planned separate phase).
 *
 * Taps the decoded PCM audio of whatever is currently playing (live TV, films or series — same tap
 * point for all of them, via a Media3 TeeAudioProcessor chained alongside [GainProcessor] in
 * PlayerFactory), buffers a few seconds at a time, and sends each chunk to Groq's Whisper API
 * (`/audio/translations`), which transcribes AND translates to English in a single call — no
 * separate translation step needed. Unlike the smart-TV web app, there is no CORS restriction here:
 * this is a native HTTP call (OkHttp), not a browser fetch.
 *
 * A singleton (like [GainProcessor]'s companion object): only one stream plays at a time, and its
 * [enabled]/[apiKey] flags are toggled from Settings / the player's subtitle button.
 */
@OptIn(UnstableApi::class)
object LiveSubtitles {
    @Volatile var enabled = false
    @Volatile var apiKey: String = ""

    private val _subtitleText = MutableStateFlow("")
    /** Latest translated line, for the player screen to observe and show as an overlay. */
    val subtitleText: StateFlow<String> = _subtitleText

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = OkHttpClient()
    private val sending = AtomicBoolean(false)

    // ~6 seconds of audio per chunk: short enough to feel reasonably live, long enough for Whisper
    // to have real context to transcribe well. Not configurable yet — a tuning knob for later.
    private const val CHUNK_SECONDS = 6

    fun reset() {
        _subtitleText.value = ""
    }

    /** Wired into PlayerFactory's audioProcessors array; passes audio through completely unchanged —
     * a tee only observes a copy, it never alters what's actually played. */
    fun newTeeProcessor(): TeeAudioProcessor = TeeAudioProcessor(Sink())

    private class Sink : TeeAudioProcessor.AudioBufferSink {
        private var sampleRate = 0
        private var channelCount = 0
        private var isFloat = false
        private var buffer = ByteArrayOutputStream()
        private var bytesPerChunk = 0

        override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {
            sampleRate = sampleRateHz
            this.channelCount = channelCount
            // Some devices run the audio sink in float-output mode (C.ENCODING_PCM_FLOAT, 4 bytes/sample)
            // instead of 16-bit PCM; either way we buffer and ship 16-bit PCM, converting float here so
            // the WAV we send to Groq is always valid regardless of the device's output encoding.
            isFloat = encoding == androidx.media3.common.C.ENCODING_PCM_FLOAT
            bytesPerChunk = sampleRateHz * channelCount * 2 * CHUNK_SECONDS
            buffer = ByteArrayOutputStream()
        }

        override fun handleBuffer(buffer: ByteBuffer) {
            if (!enabled || apiKey.isBlank()) return
            val bb = buffer.order(java.nio.ByteOrder.nativeOrder())
            if (isFloat) {
                while (bb.remaining() >= 4) {
                    val v = (bb.float * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                    this.buffer.write(v.toInt() and 0xFF)
                    this.buffer.write((v.toInt() shr 8) and 0xFF)
                }
            } else {
                val bytes = ByteArray(bb.remaining())
                bb.get(bytes)
                this.buffer.write(bytes)
            }
            if (bytesPerChunk > 0 && this.buffer.size() >= bytesPerChunk) {
                val chunk = this.buffer.toByteArray()
                this.buffer = ByteArrayOutputStream()
                val sr = sampleRate
                val ch = channelCount
                // If a previous chunk is still in flight, this one is dropped rather than queued —
                // subtitles should stay close to live, not fall further and further behind.
                if (sending.compareAndSet(false, true)) {
                    scope.launch {
                        try { sendChunk(chunk, sr, ch) } finally { sending.set(false) }
                    }
                }
            }
        }
    }

    private fun wavBytes(pcm: ByteArray, sampleRate: Int, channels: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val byteRate = sampleRate * channels * 2
        fun writeLE(v: Int, n: Int) { for (i in 0 until n) out.write((v shr (8 * i)) and 0xFF) }
        out.write("RIFF".toByteArray()); writeLE(36 + pcm.size, 4); out.write("WAVE".toByteArray())
        out.write("fmt ".toByteArray()); writeLE(16, 4); writeLE(1, 2); writeLE(channels, 2)
        writeLE(sampleRate, 4); writeLE(byteRate, 4); writeLE(channels * 2, 2); writeLE(16, 2)
        out.write("data".toByteArray()); writeLE(pcm.size, 4); out.write(pcm)
        return out.toByteArray()
    }

    private fun sendChunk(pcm: ByteArray, sampleRate: Int, channels: Int) {
        if (sampleRate <= 0 || channels <= 0) return
        try {
            val wav = wavBytes(pcm, sampleRate, channels)
            val body = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("model", "whisper-large-v3-turbo")
                .addFormDataPart("file", "chunk.wav", wav.toRequestBody("audio/wav".toMediaTypeOrNull()))
                .build()
            val req = Request.Builder()
                .url("https://api.groq.com/openai/v1/audio/translations")
                .addHeader("Authorization", "Bearer $apiKey")
                .post(body)
                .build()
            http.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    val parsed = JSONObject(text).optString("text", "").trim()
                    if (parsed.isNotEmpty()) _subtitleText.value = parsed
                } else {
                    Log.w("LiveSubtitles", "Groq error ${resp.code}: $text")
                    _subtitleText.value = "[subtitle error: HTTP ${resp.code}]"
                }
            }
        } catch (e: Exception) {
            Log.w("LiveSubtitles", "Groq request failed", e)
            _subtitleText.value = "[subtitle error: ${e.message}]"
        }
    }
}
