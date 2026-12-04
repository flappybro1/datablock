package com.appblocker

/**
 * Builds an immediate "go away" reply for a packet that a blocked app tried to send,
 * so the app fails fast (as if offline) instead of hanging until a timeout.
 *
 *  - TCP  -> TCP RST (connection refused)
 *  - UDP  -> ICMP / ICMPv6 port unreachable (DNS lookups fail instantly)
 *  - other -> silently dropped
 */
object PacketRejector {
    private const val TCP = 6
    private const val UDP = 17
    private const val ICMPV6 = 58

    fun reject(p: ByteArray, len: Int): ByteArray? {
        if (len < 20) return null
        return when ((p[0].toInt() shr 4) and 0xF) {
            4 -> rejectV4(p, len)
            6 -> rejectV6(p, len)
            else -> null
        }
    }

    // ---------------------------------------------------------------- IPv4

    private fun rejectV4(p: ByteArray, len: Int): ByteArray? {
        val ihl = (p[0].toInt() and 0xF) * 4
        val total = minOf(u16(p, 2), len)
        if (ihl < 20 || total < ihl + 8) return null
        // Ignore fragments other than the first one.
        if ((u16(p, 6) and 0x1FFF) != 0) return null
        return when (p[9].toInt() and 0xFF) {
            TCP -> {
                val tcp = tcpRst(p, ihl, total - ihl) ?: return null
                val out = ByteArray(20 + tcp.size)
                ipv4Header(out, 20 + tcp.size, TCP, src = p, srcOff = 16, dstOff = 12)
                System.arraycopy(tcp, 0, out, 20, tcp.size)
                putU16(out, 20 + 16, checksum(pseudoV4(out, tcp.size, TCP), out, 20, tcp.size))
                out
            }
            UDP -> {
                // ICMP Destination Unreachable / Port Unreachable, quoting header + 8 bytes.
                val quote = minOf(total, ihl + 8)
                val icmpLen = 8 + quote
                val out = ByteArray(20 + icmpLen)
                ipv4Header(out, out.size, 1, src = p, srcOff = 16, dstOff = 12)
                out[20] = 3; out[21] = 3
                System.arraycopy(p, 0, out, 28, quote)
                putU16(out, 22, checksum(0, out, 20, icmpLen))
                out
            }
            else -> null
        }
    }

    private fun ipv4Header(out: ByteArray, total: Int, proto: Int, src: ByteArray, srcOff: Int, dstOff: Int) {
        out[0] = 0x45
        putU16(out, 2, total)
        out[8] = 64 // TTL
        out[9] = proto.toByte()
        System.arraycopy(src, srcOff, out, 12, 4) // reply comes FROM the original destination
        System.arraycopy(src, dstOff, out, 16, 4) // ...and goes TO the original sender
        putU16(out, 10, checksum(0, out, 0, 20))
    }

    private fun pseudoV4(out: ByteArray, l4len: Int, proto: Int): Long {
        var s = 0L
        for (i in 12 until 20 step 2) s += u16(out, i)
        return s + proto + l4len
    }

    // ---------------------------------------------------------------- IPv6

    private fun rejectV6(p: ByteArray, len: Int): ByteArray? {
        if (len < 48) return null
        val total = minOf(40 + u16(p, 4), len)
        return when (p[6].toInt() and 0xFF) { // extension headers are just dropped
            TCP -> {
                val tcp = tcpRst(p, 40, total - 40) ?: return null
                val out = ipv6Packet(p, TCP, tcp)
                putU16(out, 40 + 16, checksum(pseudoV6(out, tcp.size, TCP), out, 40, tcp.size))
                out
            }
            UDP -> {
                val quote = minOf(total, 1280 - 48)
                val icmp = ByteArray(8 + quote)
                icmp[0] = 1; icmp[1] = 4 // Destination Unreachable / Port Unreachable
                System.arraycopy(p, 0, icmp, 8, quote)
                val out = ipv6Packet(p, ICMPV6, icmp)
                putU16(out, 42, checksum(pseudoV6(out, icmp.size, ICMPV6), out, 40, icmp.size))
                out
            }
            else -> null
        }
    }

    private fun ipv6Packet(orig: ByteArray, next: Int, payload: ByteArray): ByteArray {
        val out = ByteArray(40 + payload.size)
        out[0] = 0x60
        putU16(out, 4, payload.size)
        out[6] = next.toByte()
        out[7] = 64 // hop limit
        System.arraycopy(orig, 24, out, 8, 16) // src = original dst
        System.arraycopy(orig, 8, out, 24, 16) // dst = original src
        System.arraycopy(payload, 0, out, 40, payload.size)
        return out
    }

    private fun pseudoV6(out: ByteArray, l4len: Int, next: Int): Long {
        var s = 0L
        for (i in 8 until 40 step 2) s += u16(out, i)
        return s + (l4len.toLong() shr 16) + (l4len and 0xFFFF) + next
    }

    // ---------------------------------------------------------------- TCP

    /** Returns a 20-byte TCP RST segment (checksum left at 0) answering the segment at [off]. */
    private fun tcpRst(p: ByteArray, off: Int, segLen: Int): ByteArray? {
        if (segLen < 20) return null
        val flags = p[off + 13].toInt() and 0xFF
        if (flags and 0x04 != 0) return null // never answer a RST
        val dataOff = ((p[off + 12].toInt() shr 4) and 0xF) * 4
        val payload = maxOf(0, segLen - dataOff)
        val seq = u32(p, off + 4)
        val ack = u32(p, off + 8)

        val r = ByteArray(20)
        System.arraycopy(p, off + 2, r, 0, 2) // src port = original dst port
        System.arraycopy(p, off, r, 2, 2)     // dst port = original src port
        r[12] = 0x50
        if (flags and 0x10 != 0) {             // original had ACK: RST with seq = their ack
            putU32(r, 4, ack)
            r[13] = 0x04
        } else {                               // otherwise RST+ACK acknowledging what they sent
            var consumed = payload.toLong()
            if (flags and 0x02 != 0) consumed++ // SYN
            if (flags and 0x01 != 0) consumed++ // FIN
            putU32(r, 8, (seq + consumed) and 0xFFFFFFFFL)
            r[13] = 0x14
        }
        return r
    }

    // ---------------------------------------------------------------- helpers

    private fun checksum(initial: Long, b: ByteArray, off: Int, len: Int): Int {
        var sum = initial
        var i = off
        val end = off + len
        while (i + 1 < end) { sum += u16(b, i); i += 2 }
        if (i < end) sum += (b[i].toInt() and 0xFF) shl 8
        while (sum shr 16 != 0L) sum = (sum and 0xFFFF) + (sum shr 16)
        return (sum.inv() and 0xFFFF).toInt()
    }

    private fun u16(b: ByteArray, i: Int) = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
    private fun u32(b: ByteArray, i: Int) = (u16(b, i).toLong() shl 16) or u16(b, i + 2).toLong()
    private fun putU16(b: ByteArray, i: Int, v: Int) { b[i] = (v shr 8).toByte(); b[i + 1] = v.toByte() }
    private fun putU32(b: ByteArray, i: Int, v: Long) { putU16(b, i, (v shr 16).toInt()); putU16(b, i + 2, v.toInt()) }
}
