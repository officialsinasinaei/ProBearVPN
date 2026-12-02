package com.qorvhex.qobearvpn.core

import java.net.Inet4Address
import java.net.InetAddress

fun CidrPrefix.toInetAddress(): InetAddress {
    val bytes = byteArrayOf(
        ((networkLong ushr 24) and 0xFF).toByte(),
        ((networkLong ushr 16) and 0xFF).toByte(),
        ((networkLong ushr 8) and 0xFF).toByte(),
        (networkLong and 0xFF).toByte(),
    )
    return InetAddress.getByAddress(bytes)
}

fun CidrPrefix.Companion.ipv4ToLong(ip: Inet4Address): Long {
    val b = ip.address
    return ((b[0].toLong() and 0xFF) shl 24) or
        ((b[1].toLong() and 0xFF) shl 16) or
        ((b[2].toLong() and 0xFF) shl 8) or
        (b[3].toLong() and 0xFF)
}
