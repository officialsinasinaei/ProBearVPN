package com.qorvhex.qobearvpn.data

import com.qorvhex.qobearvpn.platform.PlatformContext

interface VaultStorage {
    fun exists(name: String): Boolean
    fun read(name: String): String?
    fun write(name: String, plaintext: String)
    fun remove(name: String)
    fun removeMatchingPrefix(prefix: String)
}

expect fun createVaultStorage(context: PlatformContext): VaultStorage
