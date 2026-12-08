package com.nova.iptv.data

/**
 * Nova's own network speed on this device (bytes per second, down and up), from the system's per-app counters.
 * Several callers may ask; the figure is refreshed at most every 1.5 s. Null until two samples exist or when the device has no counters.
 */
object NetMeter {
    private var lastRx = -1L
    private var lastTx = -1L
    private var lastAt = 0L
    private var down = 0L
    private var up = 0L
    private var ok = false

    @Synchronized fun speeds(): Pair<Long, Long>? {
        val now = android.os.SystemClock.elapsedRealtime()
        if (lastAt != 0L && now - lastAt < 1500) return if (ok) down to up else null
        val uid = android.os.Process.myUid()
        val rx = android.net.TrafficStats.getUidRxBytes(uid)
        val tx = android.net.TrafficStats.getUidTxBytes(uid)
        if (rx < 0 || tx < 0) { ok = false; lastAt = now; return null }
        if (lastAt != 0L && lastRx >= 0 && now > lastAt) {
            val sec = (now - lastAt) / 1000.0
            down = ((rx - lastRx) / sec).toLong().coerceAtLeast(0)
            up = ((tx - lastTx) / sec).toLong().coerceAtLeast(0)
            ok = true
        }
        lastRx = rx; lastTx = tx; lastAt = now
        return if (ok) down to up else null
    }

    fun mb(bytesPerSec: Long): String = "%.1f MB/s".format(bytesPerSec / 1048576.0)

    /** Below this a film (≈ 2.4 Mbit/s) starts to stall. */
    const val LOW = 300L * 1024
}
