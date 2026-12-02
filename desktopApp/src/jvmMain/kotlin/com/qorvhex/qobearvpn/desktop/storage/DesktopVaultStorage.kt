package com.qorvhex.qobearvpn.desktop.storage

import com.qorvhex.qobearvpn.data.ConnectionLogStore
import com.qorvhex.qobearvpn.data.VaultStorage
import com.sun.jna.platform.win32.Crypt32Util
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

interface VaultCipher {
    fun encrypt(name: String, plaintext: ByteArray): ByteArray
    fun decrypt(name: String, ciphertext: ByteArray): ByteArray
}

/**
 * Desktop [VaultStorage] backed by OS-native secret protection:
 * - Windows: DPAPI (`CryptProtectData` / `CryptUnprotectData` via JNA)
 * - macOS: AES-256-GCM with master key stored in macOS Keychain (`security`)
 * - Linux: AES-256-GCM with master key stored in Secret Service (`secret-tool`) or 0600 keyfile fallback
 */
class DesktopVaultStorage(
    baseDir: File,
    private val cipher: VaultCipher = defaultVaultCipher(baseDir),
) : VaultStorage {
    private val directory = File(baseDir, "vault").apply { mkdirs() }
    private val lock = Any()

    private fun file(name: String): File {
        require(name.matches(Regex("[a-zA-Z0-9_-]{1,100}"))) { "Invalid vault entry name" }
        return File(directory, name)
    }

    override fun exists(name: String): Boolean = synchronized(lock) {
        file(name).isFile
    }

    override fun read(name: String): String? = synchronized(lock) {
        val target = file(name)
        if (!target.isFile) return null
        val raw = target.readBytes()
        require(raw.isNotEmpty()) { "Empty vault entry" }
        return cipher.decrypt(name, raw).toString(Charsets.UTF_8)
    }

    override fun write(name: String, plaintext: String): Unit = synchronized(lock) {
        val raw = plaintext.toByteArray(Charsets.UTF_8)
        require(raw.size <= 16_777_187) { "Encrypted vault size limit reached" }
        val encrypted = cipher.encrypt(name, raw)
        val target = file(name)
        val tmp = File(directory, "$name.tmp")
        tmp.writeBytes(encrypted)
        try {
            Files.move(
                tmp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        Unit
    }

    override fun remove(name: String): Unit = synchronized(lock) {
        file(name).delete()
    }

    override fun removeMatchingPrefix(prefix: String): Unit = synchronized(lock) {
        require(prefix.matches(Regex("[a-zA-Z0-9_-]{1,50}"))) { "Invalid vault prefix" }
        directory.listFiles()?.forEach { f ->
            if (f.name.startsWith(prefix)) {
                runCatching { f.delete() }
            }
        }
    }

    companion object {
        fun defaultVaultCipher(baseDir: File): VaultCipher {
            val os = System.getProperty("os.name").orEmpty().lowercase()
            return when {
                os.contains("win") -> WindowsDpapiCipher()
                os.contains("mac") -> AesGcmKeyringCipher(MacOsKeychainKeyProvider(baseDir))
                else -> AesGcmKeyringCipher(LinuxSecretServiceKeyProvider(baseDir))
            }
        }
    }
}

/**
 * Encrypts vault entries using Windows DPAPI bound to the current Windows user,
 * with a version byte (`0x02`) and entry-name binding to prevent file-swap tampering.
 */
class WindowsDpapiCipher : VaultCipher {
    override fun encrypt(name: String, plaintext: ByteArray): ByteArray {
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        val framed = ByteBuffer.allocate(4 + nameBytes.size + plaintext.size)
            .putInt(nameBytes.size)
            .put(nameBytes)
            .put(plaintext)
            .array()
        val protectedBytes = Crypt32Util.cryptProtectData(framed)
        return byteArrayOf(MAGIC_DPAPI) + protectedBytes
    }

    override fun decrypt(name: String, ciphertext: ByteArray): ByteArray {
        require(ciphertext.size > 1 && ciphertext[0] == MAGIC_DPAPI) { "Unsupported DPAPI vault format" }
        val framed = Crypt32Util.cryptUnprotectData(ciphertext.copyOfRange(1, ciphertext.size))
        require(framed.size >= 4) { "Corrupt DPAPI payload" }
        val buf = ByteBuffer.wrap(framed)
        val nameLen = buf.int
        require(nameLen in 1..100 && framed.size >= 4 + nameLen) { "Invalid DPAPI entry header" }
        val storedNameBytes = ByteArray(nameLen)
        buf.get(storedNameBytes)
        val storedName = storedNameBytes.toString(Charsets.UTF_8)
        require(storedName == name) { "Vault entry name mismatch" }
        val out = ByteArray(buf.remaining())
        buf.get(out)
        return out
    }

    companion object {
        private const val MAGIC_DPAPI: Byte = 2
    }
}

interface MasterKeyProvider {
    fun getOrCreateKey(): SecretKey
}

class AesGcmKeyringCipher(
    private val keyProvider: MasterKeyProvider,
) : VaultCipher {
    private val random = SecureRandom()

    override fun encrypt(name: String, plaintext: ByteArray): ByteArray {
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keyProvider.getOrCreateKey(), GCMParameterSpec(128, iv))
        cipher.updateAAD(name.toByteArray(Charsets.UTF_8))
        return byteArrayOf(MAGIC_AES_GCM) + iv + cipher.doFinal(plaintext)
    }

    override fun decrypt(name: String, ciphertext: ByteArray): ByteArray {
        require(ciphertext.size >= 29 && ciphertext[0] == MAGIC_AES_GCM) { "Unsupported AES vault format" }
        val iv = ciphertext.copyOfRange(1, 13)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, keyProvider.getOrCreateKey(), GCMParameterSpec(128, iv))
        cipher.updateAAD(name.toByteArray(Charsets.UTF_8))
        return cipher.doFinal(ciphertext, 13, ciphertext.size - 13)
    }

    companion object {
        private const val MAGIC_AES_GCM: Byte = 1
    }
}

private class MacOsKeychainKeyProvider(
    private val fallbackDir: File,
) : MasterKeyProvider {
    private val service = "com.qorvhex.qobearvpn.vault"
    private val account = "master-aes-v1"

    @Synchronized
    override fun getOrCreateKey(): SecretKey {
        readFromKeychain()?.let { return it }
        val key = generateAes256Key()
        val encoded = Base64.getEncoder().encodeToString(key.encoded)
        val stored = runCatching {
            val proc = ProcessBuilder(
                "security", "add-generic-password",
                "-U", "-a", account, "-s", service, "-w", encoded,
            ).redirectErrorStream(true).start()
            proc.waitFor() == 0
        }.getOrDefault(false)
        if (!stored) {
            ConnectionLogStore.append("Vault", "macOS Keychain unavailable; using local keyfile fallback")
            return LocalKeyFileProvider(fallbackDir).getOrCreateKey()
        }
        return key
    }

    private fun readFromKeychain(): SecretKey? = runCatching {
        val proc = ProcessBuilder(
            "security", "find-generic-password",
            "-a", account, "-s", service, "-w",
        ).redirectErrorStream(false).start()
        val out = proc.inputStream.bufferedReader().readText().trim()
        if (proc.waitFor() == 0 && out.isNotEmpty()) {
            SecretKeySpec(Base64.getDecoder().decode(out), "AES")
        } else {
            null
        }
    }.getOrNull()
}

private class LinuxSecretServiceKeyProvider(
    private val fallbackDir: File,
) : MasterKeyProvider {
    @Synchronized
    override fun getOrCreateKey(): SecretKey {
        readFromSecretTool()?.let { return it }
        val key = generateAes256Key()
        val encoded = Base64.getEncoder().encodeToString(key.encoded)
        val stored = runCatching {
            val proc = ProcessBuilder(
                "secret-tool", "store",
                "--label=QobearVPN Vault Key",
                "application", "qobearvpn",
                "key", "master-aes-v1",
            ).redirectErrorStream(true).start()
            proc.outputStream.bufferedWriter().use { it.write(encoded) }
            proc.waitFor() == 0
        }.getOrDefault(false)
        if (!stored) {
            return LocalKeyFileProvider(fallbackDir).getOrCreateKey()
        }
        return key
    }

    private fun readFromSecretTool(): SecretKey? = runCatching {
        val proc = ProcessBuilder(
            "secret-tool", "lookup",
            "application", "qobearvpn",
            "key", "master-aes-v1",
        ).redirectErrorStream(false).start()
        val out = proc.inputStream.bufferedReader().readText().trim()
        if (proc.waitFor() == 0 && out.isNotEmpty()) {
            SecretKeySpec(Base64.getDecoder().decode(out), "AES")
        } else {
            null
        }
    }.getOrNull()
}

private class LocalKeyFileProvider(
    private val baseDir: File,
) : MasterKeyProvider {
    private val keyFile = File(baseDir, ".vault_key")

    @Synchronized
    override fun getOrCreateKey(): SecretKey {
        if (keyFile.isFile) {
            val bytes = Base64.getDecoder().decode(keyFile.readText(Charsets.UTF_8).trim())
            return SecretKeySpec(bytes, "AES")
        }
        baseDir.mkdirs()
        val key = generateAes256Key()
        keyFile.writeText(Base64.getEncoder().encodeToString(key.encoded), Charsets.UTF_8)
        runCatching {
            Files.setPosixFilePermissions(
                keyFile.toPath(),
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            )
        }
        return key
    }
}

private fun generateAes256Key(): SecretKey =
    KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
