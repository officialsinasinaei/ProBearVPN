package com.qorvhex.qobearvpn.data

import com.qorvhex.qobearvpn.platform.PlatformContext
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class JvmFileVaultStorage(baseDir: File) : VaultStorage {
    private val directory = File(baseDir, "vault").apply { mkdirs() }

    private fun file(name: String): File {
        require(name.matches(Regex("[a-zA-Z0-9_-]{1,100}")))
        return File(directory, name)
    }

    override fun exists(name: String): Boolean = file(name).isFile

    override fun read(name: String): String? {
        val target = file(name)
        if (!target.isFile) return null
        return target.readText(Charsets.UTF_8)
    }

    override fun write(name: String, plaintext: String) {
        val target = file(name)
        val tmp = File(directory, "$name.tmp")
        tmp.writeText(plaintext, Charsets.UTF_8)
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    override fun remove(name: String) {
        file(name).delete()
    }

    override fun removeMatchingPrefix(prefix: String) {
        require(prefix.matches(Regex("[a-zA-Z0-9_-]{1,50}")))
        directory.listFiles()?.forEach { f ->
            if (f.name.startsWith(prefix)) {
                runCatching { f.delete() }
            }
        }
    }
}

actual fun createVaultStorage(context: PlatformContext): VaultStorage =
    JvmFileVaultStorage(context.dataDir)
