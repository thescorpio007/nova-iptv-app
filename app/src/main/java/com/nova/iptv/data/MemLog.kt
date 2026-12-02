package com.nova.iptv.data

import android.content.Context
import android.os.Debug
import android.os.Handler
import android.os.Looper
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Memory log: once a minute Nova writes how much memory it uses and what was playing, so a "not enough memory" kill
 * can be explained from the report. Kept in a small file (last 400 lines, survives a kill).
 */
object MemLog {
    @Volatile var what: String = ""
    private var started = false
    private var file: File? = null

    fun start(c: Context) {
        if (started) return
        started = true
        file = File(c.applicationContext.filesDir, "memlog.txt")
        val h = Handler(Looper.getMainLooper())
        val r = object : Runnable {
            override fun run() {
                Thread({ sample() }, "nova-memlog").apply { isDaemon = true }.start()
                h.postDelayed(this, 60_000)
            }
        }
        h.postDelayed(r, 5_000)
    }

    private fun rssMb(): Long = runCatching {
        File("/proc/self/status").readLines().firstOrNull { it.startsWith("VmRSS:") }?.filter { it.isDigit() }?.toLong()?.div(1024) ?: 0L
    }.getOrDefault(0L)

    private fun sample() {
        val f = file ?: return
        val rt = Runtime.getRuntime()
        val line = SimpleDateFormat("dd/MM HH:mm", Locale.US).format(Date()) +
            " | total ${rssMb()} MB | java ${(rt.totalMemory() - rt.freeMemory()) shr 20} MB | native ${Debug.getNativeHeapAllocatedSize() shr 20} MB | $what"
        NovaRecord.event("MEMORY", line)
        runCatching {
            val old = if (f.exists()) f.readLines().takeLast(399) else emptyList()
            f.writeText((old + line).joinToString("\n") + "\n")
        }
    }

    /** For the report: the highest memory seen, and the last samples (the last one before a kill shows what was running). */
    fun report(c: Context): List<String> {
        val lines = runCatching { File(c.filesDir, "memlog.txt").readLines() }.getOrDefault(emptyList())
        if (lines.isEmpty()) return listOf("no samples yet")
        val peak = lines.maxByOrNull { Regex("total (\\d+) MB").find(it)?.groupValues?.get(1)?.toLongOrNull() ?: 0L }
        return listOf("highest: $peak", "last samples:") + lines.takeLast(12).map { "  $it" }
    }
}
