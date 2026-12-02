package com.nova.iptv.download

import com.nova.iptv.NovaApp
import com.nova.iptv.data.DownloadStatus
import com.nova.iptv.data.ItemType
import okhttp3.Request
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap

/**
 * ✔ A finished film / episode is checked and, if needed, corrected — one connection, only what is wrong:
 *  1. size = what the provider announced (shorter: the download continues; longer: downloaded again);
 *  2. the first bytes are a real start of the file (MP4 / MKV / TS / AVI);
 *  3. holes: any 4 MB block that is empty (zeros) where it should hold video;
 *  4. spot checks: small samples (start, end, and every ~128 MB) compared with the provider.
 * Each bad 4 MB block is fetched again and put back in place. Beyond repair → the film is downloaded again.
 */
object DownloadVerify {
    private const val BLOCK = 4L * 1024 * 1024
    private lateinit var app: NovaApp
    private val running = ConcurrentHashMap.newKeySet<String>()

    data class Result(val checked: Boolean, val bad: Int, val fixed: Int, val redownload: Boolean, val note: String)

    fun init(a: NovaApp) { app = a }

    fun schedule(id: String) {
        Thread({ runCatching { verify(id) } }, "nova-verify").apply { isDaemon = true }.start()
    }

    private fun log(title: String, action: String) {
        val time = java.text.SimpleDateFormat("dd/MM HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
        android.util.Log.i("NovaVerify", "$title: $action")
        runCatching { app.storage.addHealthEvent("$time|$title|saved file check|$action") }
    }

    private fun headOk(ext: String, h: ByteArray, n: Int): Boolean = when (ext.lowercase()) {
        "mp4", "m4v", "mov", "3gp" -> n >= 12 && String(h, 4, 4, Charsets.ISO_8859_1) in setOf("ftyp", "moov", "mdat", "free", "skip", "wide", "pnot", "styp", "sidx")
        "mkv", "webm" -> n >= 4 && h[0] == 0x1A.toByte() && h[1] == 0x45.toByte() && h[2] == 0xDF.toByte() && h[3] == 0xA3.toByte()
        "ts", "m2ts" -> n >= 1 && h[0] == 0x47.toByte()
        "avi" -> n >= 4 && String(h, 0, 4, Charsets.ISO_8859_1) == "RIFF"
        else -> true
    }

    private fun hex(h: ByteArray, n: Int) = h.take(minOf(n, 16)).joinToString(" ") { "%02X".format(it) }

    private fun range(url: String, from: Long, len: Long): ByteArray? = runCatching {
        val rq = Request.Builder().url(url).header("User-Agent", app.storage.userAgent)
            .header("Range", "bytes=$from-${from + len - 1}").build()
        app.http.newCall(rq).execute().use { r ->
            if (r.code != 206) null else r.body?.bytes()
        }
    }.getOrNull()

    /** Checks (and corrects) the finished download [id]. Blocking: call it from a background thread. */
    fun verify(id: String): Result {
        val skip = Result(false, 0, 0, false, "not checked")
        val d = DownloadCenter.get(id) ?: return skip
        if (d.status != DownloadStatus.DONE || d.parts != 0 || (d.kind != ItemType.MOVIE && d.kind != ItemType.EPISODE)) return skip
        if (!running.add(id)) return skip
        try {
            val file = File(d.path)
            if (!file.exists()) return skip
            val len = file.length()
            val ext = file.extension
            val expected = d.totalBytes
            // 1. size
            if (expected > 0 && len < expected) {
                log(d.title, "file is shorter ($len of $expected): the download continues")
                DownloadCenter.update(id) { it.copy(status = DownloadStatus.QUEUED, doneBytes = len, note = "🛠 file was incomplete: continuing") }
                DownloadService.start(app)
                return Result(true, 0, 0, true, "incomplete")
            }
            if (expected > 0 && len > expected) return redo(id, d.title, "file is longer than announced ($len / $expected)")
            val total = len
            if (total <= 0) return redo(id, d.title, "file is empty")
            val bad = sortedSetOf<Long>()
            RandomAccessFile(file, "r").use { f ->
                // 2. start of the file
                val h = ByteArray(32)
                f.seek(0)
                val n = f.read(h)
                val headBad = !headOk(ext, h, n)
                if (headBad) { bad += 0L; log(d.title, "start of the file is not valid (first bytes ${hex(h, n)})") }
                // 3. holes: three small probes per 4 MB block, all zero = empty block
                val blocks = ((total + BLOCK - 1) / BLOCK)
                val probe = ByteArray(4096)
                fun zero(pos: Long): Boolean {
                    f.seek(pos)
                    val r = f.read(probe)
                    if (r <= 0) return false
                    for (i in 0 until r) if (probe[i].toInt() != 0) return false
                    return true
                }
                for (b in 0 until blocks) {
                    val s = b * BLOCK
                    val e = minOf(total, s + BLOCK)
                    if (e - s < 16384) continue
                    if (zero(s + 1024) && zero(s + (e - s) / 2) && zero(e - 8192)) bad += b
                }
            }
            // 4. spot checks against the provider
            val offsets = ArrayList<Long>()
            offsets += 0L
            offsets += maxOf(0L, total - 65536)
            var seed = id.hashCode().toLong()
            var p = 64L * 1024 * 1024
            while (p < total - 65536 && offsets.size < 26) {
                seed = seed * 6364136223846793005L + 1442695040888963407L
                offsets += p + ((seed ushr 33) % (64L * 1024 * 1024)).coerceAtMost(total - p - 65536).coerceAtLeast(0)
                p += 128L * 1024 * 1024
            }
            var samples = 0
            var mismatch = 0
            var noRange = false
            RandomAccessFile(file, "r").use { f ->
                for (off in offsets) {
                    val want = minOf(65536L, total - off).toInt()
                    if (want <= 0) continue
                    val remote = range(d.url, off, want.toLong())
                    if (remote == null) { noRange = true; break }
                    if (remote.size < want) continue
                    val mine = ByteArray(want)
                    f.seek(off); f.readFully(mine)
                    samples++
                    if (!mine.contentEquals(remote.copyOf(want))) { mismatch++; bad += off / BLOCK }
                }
            }
            // Everything differs: the provider does not give the same bytes twice → leave the file alone.
            if (samples >= 3 && mismatch == samples && bad.size >= samples) {
                log(d.title, "all spot checks differ: the provider's bytes change between requests, file left as it is")
                DownloadCenter.update(id) { it.copy(note = "ℹ could not be compared with the provider") }
                return Result(true, 0, 0, false, "not comparable")
            }
            if (bad.isEmpty()) {
                log(d.title, "✓ checked: size, start, holes and $samples spot checks are fine" + if (noRange) " (provider cannot do spot checks)" else "")
                DownloadCenter.update(id) { it.copy(note = "✓ checked") }
                return Result(true, 0, 0, false, "ok")
            }
            if (noRange || bad.size > 200) return redo(id, d.title, "${bad.size} bad blocks and no way to repair them")
            // Repair: each bad 4 MB block is fetched again and put back in place.
            var fixed = 0
            RandomAccessFile(file, "rw").use { f ->
                for (b in bad) {
                    val s = b * BLOCK
                    val want = minOf(BLOCK, total - s)
                    val data = range(d.url, s, want)
                    if (data == null || data.size < want) continue
                    f.seek(s); f.write(data, 0, want.toInt()); fixed++
                }
                val h = ByteArray(32); f.seek(0); val n = f.read(h)
                if (!headOk(ext, h, n)) return redo(id, d.title, "start of the file still not valid after repair (${hex(h, n)})")
            }
            log(d.title, "🛠 ${bad.size} bad block(s) found, $fixed repaired")
            DownloadCenter.update(id) { it.copy(note = "🛠 repaired $fixed block(s)") }
            return Result(true, bad.size, fixed, false, "repaired")
        } finally {
            running.remove(id)
        }
    }

    private fun redo(id: String, title: String, why: String): Result {
        log(title, "damaged beyond repair ($why): downloading it again")
        val d = DownloadCenter.get(id)
        if (d != null) runCatching {
            File(d.path).delete()
            Sidecar.file(d.path, "pieces").delete()
        }
        DownloadCenter.update(id) { it.copy(status = DownloadStatus.QUEUED, doneBytes = 0, totalBytes = -1, note = "🛠 saved copy was damaged: downloading again") }
        DownloadService.start(app)
        return Result(true, 0, 0, true, why)
    }
}
