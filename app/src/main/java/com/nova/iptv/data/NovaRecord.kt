package com.nova.iptv.data

import android.content.Context
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue

/**
 * 🗒 The 7-day record: everything Nova does and every problem it meets, written to a plain text file as it happens
 * (flushed every second), one file per day, in Download/NovaIPTV/Logs/Live:
 *
 *     nova-2026-12-02.log
 *
 * It can be copied over the network at any moment (file manager, SMB / FTP app on the box). Files older than 7 days are
 * deleted. Lines: "16:54:33.120 PLAYED …", "HEALTH", "RECONNECT", "PROBLEM", "MEMORY", and "LOG …" (Nova's own detailed
 * lines, capped per day so the record never fills the disk).
 */
object NovaRecord {
    private const val KEEP_DAYS = 7
    private const val EVENT_CAP = 40L shl 20 // bytes a day for events
    private const val LOG_CAP = 40L shl 20   // bytes a day for the detailed lines

    private class Line(val detailed: Boolean, val text: String)

    private val queue = LinkedBlockingQueue<Line>(20_000)
    @Volatile private var started = false
    @Volatile private var folder: File? = null
    @Volatile private var lastError: String? = null
    private val time = ThreadLocal.withInitial { SimpleDateFormat("HH:mm:ss.SSS", Locale.US) }
    private val dayName = ThreadLocal.withInitial { SimpleDateFormat("yyyy-MM-dd", Locale.US) }

    fun init(context: Context) {
        if (started) return
        started = true
        val app = context.applicationContext
        Thread({ writeLoop(app) }, "nova-record").apply { isDaemon = true; start() }
        Thread({ logcatLoop() }, "nova-record-log").apply { isDaemon = true; start() }
    }

    /** One line in the record: [kind] is a short capital word (PLAYED, HEALTH, PROBLEM…). */
    fun event(kind: String, text: String) {
        if (!started) return
        val line = time.get()!!.format(Date()) + " " + kind + " " + text.replace('\r', ' ').replace('\n', ' ')
        queue.offer(Line(false, line))
        if (kind == "PROBLEM") NovaConnector.problem()
    }

    fun folderOrNull(): File? = folder

    /** The record lines written today at or after [ms] (for a test's report). */
    fun since(ms: Long): List<String> {
        val dir = folder ?: return emptyList()
        val from = time.get()!!.format(Date(ms))
        val f = File(dir, "nova-" + dayName.get()!!.format(Date(ms)) + ".log")
        if (!f.exists()) return emptyList()
        return runCatching { f.readLines().filter { it.length > 12 && it[2] == ':' && it.substring(0, 12) >= from } }.getOrDefault(emptyList())
    }

    /** For the report: where the record is, or why it can't be written. */
    fun where(): String {
        val f = folder
        return if (f != null) "${f.path} · 7 days, one file a day, updated every second" else "not written" + (lastError?.let { " ($it)" } ?: "")
    }

    // ------------------------------------------------------------------ writer

    private fun pickFolder(app: Context): File? {
        val candidates = listOfNotNull(
            runCatching { File(Folders.keepDir(app, "Logs"), "Live") }.getOrNull(),
            runCatching { File(app.getExternalFilesDir(null) ?: app.filesDir, "Logs/Live") }.getOrNull(),
        )
        for (d in candidates) {
            try {
                d.mkdirs()
                val t = File(d, ".write-test")
                t.writeText("ok"); t.delete()
                return d
            } catch (e: Exception) {
                lastError = e.message ?: "can't write"
            }
        }
        return null
    }

    private fun writeLoop(app: Context) {
        var writer: BufferedWriter? = null
        var openDay = ""
        var size = 0L
        var logSize = 0L
        var lastClean = 0L
        var lastFlush = 0L
        val batch = ArrayList<Line>()
        while (true) {
            try {
                val first = queue.poll(1000, java.util.concurrent.TimeUnit.MILLISECONDS)
                if (first != null) { batch.add(first); queue.drainTo(batch, 5000) }
                if (folder == null) folder = pickFolder(app)
                val dir = folder
                if (dir != null && batch.isNotEmpty()) {
                    val day = dayName.get()!!.format(Date())
                    if (day != openDay || writer == null) {
                        runCatching { writer?.close() }
                        val f = File(dir, "nova-$day.log")
                        size = f.length(); logSize = 0L
                        writer = BufferedWriter(FileWriter(f, true), 64 * 1024)
                        openDay = day
                        if (size == 0L) writer!!.write("Nova IPTV record · $day · times are this device's time\n")
                    }
                    val w = writer!!
                    for (l in batch) {
                        if (l.detailed) { if (logSize > LOG_CAP) continue } else if (size - logSize > EVENT_CAP) continue
                        val s = l.text + "\n"
                        w.write(s)
                        size += s.length
                        if (l.detailed) logSize += s.length
                    }
                    batch.clear()
                }
                // Every second the lines are handed to the file system, so a copy made at any time is current.
                val now = System.currentTimeMillis()
                if (writer != null && now - lastFlush >= 900) { writer!!.flush(); lastFlush = now }
                if (now - lastClean > 600_000) { lastClean = now; dir?.let { clean(it) } }
            } catch (e: Exception) {
                // Drive unplugged / folder gone: pick the folder again next time.
                lastError = e.message
                runCatching { writer?.close() }
                writer = null; openDay = ""; folder = null; batch.clear()
                try { Thread.sleep(2000) } catch (_: InterruptedException) { return }
            }
        }
    }

    /** Deletes the day files older than 7 days. */
    private fun clean(dir: File) {
        val limit = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -(KEEP_DAYS - 1)) }
        val oldest = dayName.get()!!.format(limit.time)
        dir.listFiles { f -> f.name.startsWith("nova-") && f.name.endsWith(".log") }?.forEach { f ->
            val d = f.name.removePrefix("nova-").removeSuffix(".log")
            if (d < oldest) runCatching { f.delete() }
        }
    }

    // ------------------------------------------------------------------ Nova's own detailed lines

    private fun logcatLoop() {
        while (true) {
            var p: Process? = null
            try {
                p = ProcessBuilder("logcat", "-v", "time", "-T", "1", "NovaTest:I", "NovaBridge:I", "AndroidRuntime:E", "*:S")
                    .redirectErrorStream(true).start()
                p.inputStream.bufferedReader().useLines { lines ->
                    for (l in lines) if (l.isNotBlank() && !l.startsWith("---")) queue.offer(Line(true, "LOG $l"))
                }
            } catch (_: Exception) {
            } finally {
                runCatching { p?.destroy() }
            }
            try { Thread.sleep(5000) } catch (_: InterruptedException) { return }
        }
    }
}
