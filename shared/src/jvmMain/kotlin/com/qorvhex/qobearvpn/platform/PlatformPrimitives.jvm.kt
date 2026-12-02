package com.qorvhex.qobearvpn.platform

import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipInputStream
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

actual class PlatformLock

actual inline fun <T> withPlatformLock(lock: PlatformLock, block: () -> T): T =
    synchronized(lock, block)

actual fun currentTimeMillis(): Long = System.currentTimeMillis()

actual fun currentTimeFormatted(): String =
    SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())

actual fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(Locale.ROOT, it) }

actual fun validateX509Certificate(pem: String) {
    val certs = CertificateFactory.getInstance("X.509")
        .generateCertificates(pem.trim().byteInputStream())
    require(certs.isNotEmpty())
}

actual fun extractZipEntries(
    bytes: ByteArray,
    maxEntries: Int,
    maxEntryBytes: Int,
): List<Pair<String, ByteArray>> {
    val out = mutableListOf<Pair<String, ByteArray>>()
    var archiveEntriesSeen = 0
    ZipInputStream(bytes.inputStream()).use { zis ->
        while (true) {
            val entry = zis.nextEntry ?: break
            archiveEntriesSeen++
            require(archiveEntriesSeen <= maxEntries) { "Archive contains too many entries" }
            try {
                if (entry.isDirectory) continue
                val bufOut = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (true) {
                    val n = zis.read(buf)
                    if (n < 0) break
                    require(bufOut.size() + n <= maxEntryBytes) { "Archive entry exceeds maximum profile size" }
                    bufOut.write(buf, 0, n)
                }
                out += entry.name to bufOut.toByteArray()
            } finally {
                zis.closeEntry()
            }
        }
    }
    return out
}

actual fun randomUuid(): String = UUID.randomUUID().toString()

actual fun formatHms(hours: Long, minutes: Long, seconds: Long): String =
    String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)

actual fun isValidIpv4Address(ip: String): Boolean =
    runCatching { InetAddress.getByName(ip) is Inet4Address }.getOrDefault(false)

actual fun displayCountryName(isoCode: String, fa: Boolean): String? {
    val targetLocale = if (fa) Locale.forLanguageTag("fa") else Locale.ENGLISH
    return Locale.Builder().setRegion(isoCode).build()
        .getDisplayCountry(targetLocale)
        .takeIf { it.isNotBlank() }
}

actual fun hmacSha256(key: ByteArray, vararg parts: ByteArray): ByteArray {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(key, "HmacSHA256"))
    for (p in parts) {
        if (p.isNotEmpty()) mac.update(p)
    }
    return mac.doFinal()
}

actual fun aes256Ctr(key: ByteArray, iv: ByteArray, input: ByteArray): ByteArray {
    if (input.isEmpty()) return ByteArray(0)
    val cipher = Cipher.getInstance("AES/CTR/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
    return cipher.doFinal(input)
}
