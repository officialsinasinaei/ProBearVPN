package com.qorvhex.qobearvpn.platform

expect class PlatformLock()

expect inline fun <T> withPlatformLock(lock: PlatformLock, block: () -> T): T

expect fun currentTimeMillis(): Long

expect fun currentTimeFormatted(): String

expect fun sha256Hex(bytes: ByteArray): String

expect fun validateX509Certificate(pem: String)

expect fun extractZipEntries(
    bytes: ByteArray,
    maxEntries: Int,
    maxEntryBytes: Int,
): List<Pair<String, ByteArray>>

expect fun randomUuid(): String

expect fun formatHms(hours: Long, minutes: Long, seconds: Long): String

expect fun isValidIpv4Address(ip: String): Boolean

expect fun displayCountryName(isoCode: String, fa: Boolean): String?

expect fun hmacSha256(key: ByteArray, vararg parts: ByteArray): ByteArray

expect fun aes256Ctr(key: ByteArray, iv: ByteArray, input: ByteArray): ByteArray
