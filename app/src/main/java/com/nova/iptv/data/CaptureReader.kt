package com.nova.iptv.data

/**
 * Reads the plain-HTTP requests out of a Wireshark/tcpdump capture (.pcapng), without any external library or a
 * Wireshark install — just enough of the pcapng/Ethernet/IPv4/TCP framing to pull out "GET …"/"POST …" requests.
 * HTTPS traffic is invisible to this (as it is to Wireshark without the session's TLS keys): only the destination
 * host/port survives for those, not the path or any credential. The result is handed to AccountFinder.find(), which
 * already knows how to rebuild an absolute URL from a request line + its Host: header.
 */
object CaptureReader {
    /** True when the bytes start like a .pcapng capture (the block-type magic reads the same regardless of endianness). */
    fun looksLikePcapng(bytes: ByteArray): Boolean =
        bytes.size >= 4 && bytes[0] == 0x0A.toByte() && bytes[1] == 0x0D.toByte() &&
            bytes[2] == 0x0D.toByte() && bytes[3] == 0x0A.toByte()

    private fun u32le(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)

    private fun u16be(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)

    /** Walks every Enhanced Packet Block and returns the HTTP request lines + headers it finds, one request per paragraph. */
    fun httpText(data: ByteArray): String {
        val out = StringBuilder()
        var pos = 0
        val n = data.size
        var found = 0
        while (pos + 8 <= n && found < 400) {
            val blockType = u32le(data, pos)
            val blockLen = u32le(data, pos + 4)
            if (blockLen < 12 || blockLen.toLong() > (n - pos).toLong()) break
            if (blockType == 6) { // Enhanced Packet Block
                val bodyStart = pos + 8
                if (bodyStart + 20 <= n) {
                    val capLen = u32le(data, bodyStart + 12)
                    val pktStart = bodyStart + 20
                    if (capLen in 1..65535 && pktStart + capLen <= n) {
                        if (extractHttp(data, pktStart, capLen, out)) found++
                    }
                }
            }
            pos += blockLen
        }
        return out.toString()
    }

    private fun extractHttp(data: ByteArray, start: Int, len: Int, out: StringBuilder): Boolean {
        try {
            if (len < 34) return false
            val end = start + len
            var ethType = u16be(data, start + 12)
            var base = start + 14
            if (ethType == 0x8100) { // 802.1Q VLAN tag
                ethType = u16be(data, start + 16)
                base += 4
            }
            if (ethType != 0x0800 || base + 20 > end) return false // only plain IPv4
            val ipHeaderLen = (data[base].toInt() and 0x0F) * 4
            val proto = data[base + 9].toInt() and 0xFF
            if (proto != 6) return false // only TCP
            val tcpOff = base + ipHeaderLen
            if (tcpOff + 20 > end) return false
            val dataOffset = ((data[tcpOff + 12].toInt() and 0xFF) shr 4) * 4
            val payloadStart = tcpOff + dataOffset
            if (payloadStart + 4 > end) return false
            val head = String(data, payloadStart, 4, Charsets.US_ASCII)
            if (head != "GET " && head != "POST") return false
            val block = String(data, payloadStart, end - payloadStart, Charsets.ISO_8859_1)
            out.append(block.substringBefore("\r\n\r\n")).append("\n\n")
            return true
        } catch (e: Exception) {
            return false
        }
    }
}
