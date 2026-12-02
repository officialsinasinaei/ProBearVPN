package com.qorvhex.qobearvpn.core

import com.qorvhex.qobearvpn.platform.aes256Ctr
import com.qorvhex.qobearvpn.platform.currentTimeMillis
import com.qorvhex.qobearvpn.platform.hmacSha256

/** OpenVPN v2 control-channel packet framing for TLS handshake latency probes. */
object OpenVpnProbePacket {
    fun request(session: ByteArray): ByteArray {
        require(session.size == 8)
        return byteArrayOf(0x38) + session + byteArrayOf(0, 0, 0, 0, 0)
    }

    fun serverSession(reply: ByteArray): ByteArray = reply.copyOfRange(1, 9)

    fun packetId(reply: ByteArray): Long {
        val count = reply[9].toInt() and 0xFF
        val at = 10 + count * 4 + 8
        return (0 until 4).fold(0L) { acc, i -> (acc shl 8) or (reply[at + i].toLong() and 0xFF) }
    }

    fun control(
        session: ByteArray,
        ackId: Long,
        remoteSession: ByteArray,
        packetId: Long,
        payload: ByteArray,
    ): ByteArray {
        fun u32(v: Long) = byteArrayOf(
            (v ushr 24).toByte(),
            (v ushr 16).toByte(),
            (v ushr 8).toByte(),
            v.toByte(),
        )
        return byteArrayOf(0x20) + session + byteArrayOf(1) + u32(ackId) + remoteSession + u32(packetId) + payload
    }

    fun opcode(packet: ByteArray): Int = if (packet.isEmpty()) -1 else (packet[0].toInt() and 0xFF) ushr 3

    fun controlPayload(packet: ByteArray): ByteArray? {
        if (opcode(packet) != 4 || packet.size < 14) return null
        val count = packet[9].toInt() and 0xFF
        val at = 10 + count * 4 + (if (count > 0) 8 else 0) + 4
        return if (at <= packet.size) packet.copyOfRange(at, packet.size) else null
    }

    fun accepts(packet: ByteArray, session: ByteArray): Boolean {
        if (session.size != 8 || packet.size < 26 || (packet[0].toInt() and 0xFF) != 0x40) return false
        val count = packet[9].toInt() and 0xFF
        if (count !in 1..32 || packet.size < 10 + count * 4 + 12) return false
        val offset = 10 + count * 4
        return packet.copyOfRange(offset, offset + 8).contentEquals(session) &&
            (0 until count).any { i -> (10 + i * 4 until 14 + i * 4).all { packet[it] == 0.toByte() } }
    }
}

/**
 * OpenVPN `tls-crypt` v1 static-key parser and control-channel packet codec.
 *
 * Wire format: `[1B opcode|key_id] [8B session_id] [8B packet_id] [32B HMAC-SHA256] [AES-256-CTR(body)]`
 */
object TlsCryptCodec {
    private const val STATIC_KEY_BYTES = 256
    private const val HEADER_BYTES = 17
    private const val TAG_BYTES = 32

    fun parseStaticKeyFromConfig(config: String): ByteArray? {
        val lines = config.lineSequence().map { it.trim() }.toList()
        val start = lines.indexOf("<tls-crypt>")
        if (start < 0) return null
        val end = lines.indexOf("</tls-crypt>")
        if (end <= start) return null

        val hex = StringBuilder(STATIC_KEY_BYTES * 2)
        for (i in (start + 1) until end) {
            val line = lines[i]
            if (line.isEmpty() || line.startsWith('#') || line.startsWith("-----")) continue
            for (ch in line) {
                if (ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F') {
                    hex.append(ch)
                }
            }
        }
        if (hex.length != STATIC_KEY_BYTES * 2) return null
        return ByteArray(STATIC_KEY_BYTES) { idx ->
            val hi = hex[idx * 2].digitToInt(16)
            val lo = hex[idx * 2 + 1].digitToInt(16)
            ((hi shl 4) or lo).toByte()
        }
    }

    fun wrap(
        unwrappedPacket: ByteArray,
        staticKey: ByteArray,
        pid: Long,
        netTimeSec: Long = currentTimeMillis() / 1000L,
    ): ByteArray {
        require(unwrappedPacket.size >= 9) { "Unwrapped OpenVPN control packet too short" }
        require(staticKey.size == STATIC_KEY_BYTES) { "Invalid tls-crypt static key size" }

        // OpenVPN tls-crypt client uses INVERSE key direction: send = slots 2 & 3 (128..159 cipher, 192..223 HMAC)
        val cipherKeyC2S = staticKey.copyOfRange(128, 160)
        val hmacKeyC2S = staticKey.copyOfRange(192, 224)

        val prefix = unwrappedPacket.copyOfRange(0, 9)
        val pidBytes = u32(pid) + u32(netTimeSec)
        val header = prefix + pidBytes
        val body = unwrappedPacket.copyOfRange(9, unwrappedPacket.size)

        val tag = hmacSha256(hmacKeyC2S, header, body)
        val iv = tag.copyOfRange(0, 16)
        val encrypted = aes256Ctr(cipherKeyC2S, iv, body)
        return header + tag + encrypted
    }

    fun unwrap(wrappedPacket: ByteArray, staticKey: ByteArray): ByteArray? {
        if (wrappedPacket.size < HEADER_BYTES + TAG_BYTES || staticKey.size != STATIC_KEY_BYTES) {
            return null
        }
        // OpenVPN tls-crypt client uses INVERSE key direction: recv = slots 0 & 1 (0..31 cipher, 64..95 HMAC)
        val cipherKeyS2C = staticKey.copyOfRange(0, 32)
        val hmacKeyS2C = staticKey.copyOfRange(64, 96)

        val header = wrappedPacket.copyOfRange(0, HEADER_BYTES)
        val tag = wrappedPacket.copyOfRange(HEADER_BYTES, HEADER_BYTES + TAG_BYTES)
        val ciphertext = wrappedPacket.copyOfRange(HEADER_BYTES + TAG_BYTES, wrappedPacket.size)

        val iv = tag.copyOfRange(0, 16)
        val body = aes256Ctr(cipherKeyS2C, iv, ciphertext)
        val expectedTag = hmacSha256(hmacKeyS2C, header, body)
        if (!constantTimeEquals(tag, expectedTag)) return null

        return wrappedPacket.copyOfRange(0, 9) + body
    }

    private fun u32(v: Long): ByteArray = byteArrayOf(
        (v ushr 24).toByte(),
        (v ushr 16).toByte(),
        (v ushr 8).toByte(),
        v.toByte(),
    )

    private fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) {
            diff = diff or ((a[i].toInt() and 0xFF) xor (b[i].toInt() and 0xFF))
        }
        return diff == 0
    }
}
