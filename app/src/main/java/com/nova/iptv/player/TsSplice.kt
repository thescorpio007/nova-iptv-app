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

        /** After a join that is not exact: the start was moved to the next key picture ([found]) — [droppedBytes] left out. */
        fun aligned(droppedBytes: Long, found: Boolean) {}
    }

    private val ring = LongArray(RING)
    private var seq = 0L // packets passed on so far (ring index = seq % RING)

    private val carry = ByteArray(188)
    private var carryLen = 0

    private enum class State { LIVE, SEARCH, SKIP, ALIGN }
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

    // 🎯 ALIGN: after a join that is not exact, picture and sound would start at different moments. Everything is left
    // out until the next key picture of the video (sound and picture then start together); table packets pass.
    private var pmtPid = -1
    private var videoPid = -1
    private var videoType = 0
    private var alignDropped = 0L

    var alignments = 0
        private set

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
                while (p < i + whole) { ring[(seq % RING).toInt()] = hash(b, p); seq++; watch(b, p); p += 188 }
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
                watch(b, at)
                out.packets(b, at, 188)
            }
            State.ALIGN -> alignOne(b, at)
            State.SEARCH -> {
                val h = hash(b, at)
                pend.write(b, at, 188)
                pendHashes[pendCount++] = h
                if (pendCount >= 8 && tryMatch()) return
                if (pendCount >= MAX_SEARCH) giveUp("no identical overlap found (${pendCount * 188 / 1024} KB checked)", align = true)
            }
            State.SKIP -> {
                val h = hash(b, at)
                if (h != ring[(skipTail % RING).toInt()]) {
                    // The new data stops being the same as the old tail: continue from here as it is.
                    finishJoin(false, "overlap ended early after ${skippedPackets * 188 / 1024} KB")
                    if (videoPid >= 0) { state = State.ALIGN; alignDropped = 0; alignOne(b, at); return }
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

    private fun giveUp(why: String, align: Boolean = false) {
        val raw = pend.toByteArray()
        pend.reset(); pendCount = 0; map = null
        state = State.LIVE
        joins++
        out.joined(false, 0, why)
        if (align && videoPid >= 0) {
            state = State.ALIGN; alignDropped = 0
            var p = 0
            while (p + 188 <= raw.size) { if (state == State.ALIGN) alignOne(raw, p) else pass(raw, p, 188); p += 188 }
        } else pass(raw, 0, raw.size)
    }

    /** One packet while waiting for the next key picture: table packets pass, the rest is left out until the video restarts. */
    private fun alignOne(b: ByteArray, at: Int) {
        val pid = pidOf(b, at)
        if (pid == 0 || (pmtPid >= 0 && pid == pmtPid)) { pass(b, at, 188); watch(b, at); return }
        if (isKeyStart(b, at, pid)) {
            state = State.LIVE; alignments++
            out.aligned(alignDropped, true)
            pass(b, at, 188)
            return
        }
        alignDropped += 188
        if (alignDropped >= ALIGN_MAX) {
            // No key picture found in time (or none marked): carry on as it comes.
            state = State.LIVE
            out.aligned(alignDropped, false)
            pass(b, at, 188)
        }
    }

    private fun pidOf(b: ByteArray, at: Int) = ((b[at + 1].toInt() and 0x1F) shl 8) or (b[at + 2].toInt() and 0xFF)

    /** Start of a video picture that can be decoded on its own (marked random access, or an IDR / start-of-GOP NAL inside). */
    private fun isKeyStart(b: ByteArray, at: Int, pid: Int): Boolean {
        if (pid != videoPid || (b[at + 1].toInt() and 0x40) == 0) return false
        val afc = (b[at + 3].toInt() shr 4) and 3
        var payload = at + 4
        if (afc and 2 != 0) {
            val al = b[at + 4].toInt() and 0xFF
            if (al > 0 && (b[at + 5].toInt() and 0x40) != 0) return true
            payload += 1 + al
        }
        if (afc and 1 == 0) return false
        // Look for 00 00 01 <nal> in the first bytes of the picture.
        val end = at + 188 - 4
        var k = payload
        while (k < end) {
            if (b[k].toInt() == 0 && b[k + 1].toInt() == 0 && b[k + 2].toInt() == 1) {
                val nal = b[k + 3].toInt() and 0xFF
                if (videoType == 0x24) { val t = (nal shr 1) and 0x3F; if (t in 16..21 || t == 32) return true }
                else if (videoType == 0x1B) { val t = nal and 0x1F; if (t == 5 || t == 7) return true }
                k += 3
            } else k++
        }
        return false
    }

    /** Learns the video PID from the stream's own tables (PAT → PMT). */
    private fun watch(b: ByteArray, at: Int) {
        val pid = pidOf(b, at)
        if (pid != 0 && (pmtPid < 0 || pid != pmtPid)) return
        if ((b[at + 1].toInt() and 0x40) == 0) return
        val afc = (b[at + 3].toInt() shr 4) and 3
        if (afc and 1 == 0) return
        var q = at + 4
        if (afc and 2 != 0) q += 1 + (b[at + 4].toInt() and 0xFF)
        if (q >= at + 188) return
        q += 1 + (b[q].toInt() and 0xFF) // pointer field
        if (q + 12 >= at + 188) return
        val table = b[q].toInt() and 0xFF
        val secLen = ((b[q + 1].toInt() and 0x0F) shl 8) or (b[q + 2].toInt() and 0xFF)
        val sectionEnd = minOf(q + 3 + secLen - 4, at + 188)
        if (pid == 0 && table == 0x00) {
            var e = q + 8
            while (e + 4 <= sectionEnd) {
                val prog = ((b[e].toInt() and 0xFF) shl 8) or (b[e + 1].toInt() and 0xFF)
                val pp = ((b[e + 2].toInt() and 0x1F) shl 8) or (b[e + 3].toInt() and 0xFF)
                if (prog != 0) { pmtPid = pp; return }
                e += 4
            }
        } else if (pid == pmtPid && table == 0x02) {
            val infoLen = ((b[q + 10].toInt() and 0x0F) shl 8) or (b[q + 11].toInt() and 0xFF)
            var e = q + 12 + infoLen
            while (e + 5 <= sectionEnd) {
                val type = b[e].toInt() and 0xFF
                val ep = ((b[e + 1].toInt() and 0x1F) shl 8) or (b[e + 2].toInt() and 0xFF)
                val esLen = ((b[e + 3].toInt() and 0x0F) shl 8) or (b[e + 4].toInt() and 0xFF)
                if (type == 0x1B || type == 0x24) { videoPid = ep; videoType = type; return }
                if (type == 0x02 && videoPid < 0) { videoPid = ep; videoType = type }
                e += 5 + esLen
            }
        }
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
        /** Longest wait for the next key picture (about 1.5 MB, a few seconds of video). */
        private const val ALIGN_MAX = 1_500_000L
    }
}
