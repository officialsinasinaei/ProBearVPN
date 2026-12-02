package com.qorvhex.qobearvpn.desktop.storage

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopVaultStorageTest {
    private lateinit var tempDir: File

    @BeforeTest
    fun setup() {
        tempDir = Files.createTempDirectory("qobear-vault-test").toFile()
    }

    @AfterTest
    fun teardown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun `write read remove and prefix cleanup work with native cipher`() {
        val vault = DesktopVaultStorage(tempDir)
        assertFalse(vault.exists("catalog"))
        assertNull(vault.read("catalog"))

        vault.write("catalog", """{"version":1,"test":"سلام"}""")
        assertTrue(vault.exists("catalog"))
        assertEquals("""{"version":1,"test":"سلام"}""", vault.read("catalog"))

        vault.write("cred_1", "secret-1")
        vault.write("cred_2", "secret-2")
        vault.remove("cred_1")
        assertFalse(vault.exists("cred_1"))
        assertTrue(vault.exists("cred_2"))

        vault.removeMatchingPrefix("cred_")
        assertFalse(vault.exists("cred_2"))
        assertTrue(vault.exists("catalog"))
    }

    @Test
    fun `rejects invalid entry names`() {
        val vault = DesktopVaultStorage(tempDir)
        assertFailsWith<IllegalArgumentException> {
            vault.write("../escape", "bad")
        }
        assertFailsWith<IllegalArgumentException> {
            vault.read("bad/name")
        }
    }

    @Test
    fun `rejects swapped vault file due to entry name binding`() {
        val vault = DesktopVaultStorage(tempDir)
        vault.write("entry_a", "sensitive-payload")

        val vaultDir = File(tempDir, "vault")
        val fileA = File(vaultDir, "entry_a")
        val fileB = File(vaultDir, "entry_b")
        fileA.copyTo(fileB, overwrite = true)

        assertFailsWith<IllegalArgumentException> {
            vault.read("entry_b")
        }
    }
}
