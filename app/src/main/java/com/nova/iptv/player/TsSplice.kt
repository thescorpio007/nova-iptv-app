package com.nova.iptv.player

import java.io.ByteArrayOutputStream

/**
 * 🔗 Joins a RECONNECTED live stream to what is already stored, with no repeated second.
 *
 * When the provider cuts the line (every minute or so on some restreams) and Nova reconnects, the new connection often
 * starts a little BEFORE where the old one ended, so the same video would be stored (and played) twice. The repeated
 * part is byte for byte the same video, so: the last packets of the old connection are remembered (as short
 * fingerprints), the first packets of the new connection are compared with them, and everything up to the exact
 * packet where the old connection ended is left out. The stored video then continues as if nothing happened.
 *
 * When the new connection is not the same bytes (or does not overlap) nothing is left out: [Out.joined] says so
 * (seamless = false) and the new data is stored as before.
 *
 * Only whole 188-byte packets are passed on, so what is stored is always aligned.
 */
class TsSplice(private val out: Out) {
    interface Out {
        /** Whole MPEG-TS packets, in order, to store: [len] is a multiple of 188. */
        fun packets(b: ByteArray, from: Int, len: Int)

        /** Once per connection, before its first packets: [seamless] = the join is exact (nothing to repair at the join). */
        fun joined(seamless: Boolean, droppedBytes: Long, note: String)
    }

    private val ring = LongArray(RING)
    private var seq = 0L // packets passed on so far (ring index = seq % RING)

    private val carry = ByteArray(188)
    private var carryLen = 0

    private enum class State { LIVE, SEARCH, SKIP }
    private var state = State.LIVE

    // SEARCH: packets of the new connection waiting for a match
    private val pend = ByteArrayOutputStream()
    private var pendHashes = LongArray(MAX_SEARCH + 16)
    private var pendCount = 0
    private var map: HashMap<Long, Long>? = null

    // SKIP: the new packets still to leave out, and the old-tail packet each one must equal
    private var skipLeft = 0L
    private var skipTail = 0L
    private var skippedPackets = 0L

    var joins = 0
        private set
    var seamlessJoins = 0
        private set
    var droppedTotalBytes = 0L
        private set

    /** A new connection starts (its first byte is a packet start). */
    fun begin() {
        carryLen = 0
        pend.reset(); pendCount = 0; map = null; skipLeft = 0; skippedPackets = 0
        if (seq < 16) { // nothing stored yet: nothing to join
            state = State.LIVE
            out.joined(false, 0, "first connection")
            return
        }
        // Fingerprints of the stored tail, to find the packet the new data starts at. Equal packets (stuffing,
        // repeated tables) are ambiguous and never used as the match point.
        val m = HashMap<Long, Long>(RING * 2)
        val first = maxOf(0L, seq - RING)
        var s = first
        while (s < seq) {
            val h = ring[(s % RING).toInt()]
            m[h] = if (m.containsKey(h)) -1L else s
            s++
        }
        map = m
        state = State.SEARCH
    }

    fun feed(b: ByteArray, from: Int, len: Int) {
        var i = from
        val end = from + len
        if (carryLen > 0) {
            val take = minOf(188 - carryLen, end - i)
            System.arraycopy(b, i, carry, carryLen, take)
            carryLen += take; i += take
            if (carryLen < 188) return
            carryLen = 0
            one(carry, 0)
        }
        // Whole packets: straight from the buffer once the join is settled, one by one while it is not.
        while (end - i >= 188) {
            if (state == State.LIVE) {
                val whole = (end - i) / 188 * 188
                var p = i
                while (p < i + whole) { ring[(seq % RING).toInt()] = hash(b, p); seq++; p += 188 }
                out.packets(b, i, whole)
                i += whole
                break
            }
            one(b, i); i += 188
        }
        if (i < end) { System.arraycopy(b, i, carry, 0, end - i); carryLen = end - i }
    }

    /** The connection ended: packets still waiting for a match are stored as they are. */
    fun end() {
        carryLen = 0
        if (state == State.SEARCH) giveUp("connection ended while looking for the overlap")
    }

    /** One packet. */
    private fun one(b: ByteArray, at: Int) {
        when (state) {
            State.LIVE -> {
                ring[(seq % RING).toInt()] = hash(b, at); seq++
                out.packets(b, at, 188)
            }
            State.SEARCH -> {
                val h = hash(b, at)
                pend.write(b, at, 188)
                pendHashes[pendCount++] = h
                if (pendCount >= 8 && tryMatch()) return
                if (pendCount >= MAX_SEARCH) giveUp("no identical overlap found (${pendCount * 188 / 1024} KB checked)")
            }
            State.SKIP -> {
                val h = hash(b, at)
                if (h != ring[(skipTail % RING).toInt()]) {
                    // The new data stops being the same as the old tail: continue from here as it is.
                    finishJoin(false, "overlap ended early after ${skippedPackets * 188 / 1024} KB")
                    ring[(seq % RING).toInt()] = h; seq++
                    out.packets(b, at, 188)
                    return
                }
                skipTail++; skippedPackets++; skipLeft--
                if (skipLeft <= 0L) finishJoin(true, "identical overlap of ${skippedPackets * 188 / 1024} KB left out")
            }
        }
    }

    /** Looks for the last 8 pending packets inside the stored tail: unique first packet, 8 equal packets in a row. */
    private fun tryMatch(): Boolean {
        val m = map ?: return false
        val j = pendCount - 8
        val s = m[pendHashes[j]] ?: return false
        if (s < 0) return false
        val avail = seq - s // stored packets from s to the end
        val need = minOf(8L, avail)
        if (need < 4) return false
        for (k in 0 until need.toInt()) {
            if (ring[((s + k) % RING).toInt()] != pendHashes[j + k]) return false
        }
        // New packet j equals stored packet s: the old data ended after (seq - 1), i.e. new packet j + (seq - s) - 1.
        val total = j.toLong() + avail // new packets to leave out (indexes 0 until total)
        map = null
        val have = pendCount.toLong()
        if (have >= total) {
            // Already past the old end inside the pending packets: leave out the first [total], store the rest.
            skippedPackets = total
            val raw = pend.toByteArray()
            pend.reset()
            finishJoin(true, "identical overlap of ${total * 188 / 1024} KB left out")
            val rest = (have - total).toInt()
            if (rest > 0) pass(raw, (total * 188).toInt(), rest * 188)
        } else {
            // Still inside the repeated part: leave out the pending packets, and the rest as they arrive.
            skippedPackets = have
            skipLeft = total - have
            skipTail = s + (have - j)
            pend.reset()
            state = State.SKIP
        }
        return true
    }

    /** Stores [len] bytes of whole packets as they are (live state, ring updated). */
    private fun pass(raw: ByteArray, from: Int, len: Int) {
        var p = from
        while (p < from + len) { ring[(seq % RING).toInt()] = hash(raw, p); seq++; p += 188 }
        out.packets(raw, from, len)
    }

    private fun giveUp(why: String) {
        val raw = pend.toByteArray()
        pend.reset(); pendCount = 0; map = null
        state = State.LIVE
        joins++
        out.joined(false, 0, why)
        pass(raw, 0, raw.size)
    }

    private fun finishJoin(seamless: Boolean, note: String) {
        state = State.LIVE
        map = null
        joins++
        if (seamless) seamlessJoins++
        droppedTotalBytes += skippedPackets * 188
        out.joined(seamless, skippedPackets * 188, note)
    }

    private fun hash(b: ByteArray, at: Int): Long {
        var h = -0x340d631b7bdddcdbL // FNV-1a 64
        for (k in at until at + 188) {
            h = (h xor (b[k].toLong() and 0xFF)) * 0x100000001b3L
        }
        return h
    }

    companion object {
        /** Packets remembered from the end of the old connection (about 6 MB). */
        private const val RING = 32768
        /** Give up looking after this many new packets (about 75 KB): the new data does not repeat the old. */
        private const val MAX_SEARCH = 400
    }
}
