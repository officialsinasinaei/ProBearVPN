package com.qorvhex.qobearvpn.desktop.storage

import com.qorvhex.qobearvpn.core.ProfileRuntime
import com.qorvhex.qobearvpn.data.QobearRepository
import com.qorvhex.qobearvpn.model.ProfileProvider
import com.qorvhex.qobearvpn.platform.PlatformContext
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CatalogMigrationTest {
    private lateinit var tempDir: File

    @BeforeTest
    fun setup() {
        tempDir = Files.createTempDirectory("qobear-migration-test").toFile()
    }

    @AfterTest
    fun teardown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun `purges legacy proton creds and migrates legacy PROTON catalog entries without storageError`() {
        val assetsDir = File(tempDir, "assets")
        val profilesDir = File(assetsDir, "profiles").apply { mkdirs() }
        val sampleOvpn = """
            client
            dev tun
            proto tcp-client
            remote de.lazerpenguin.com 7011 tcp-client
            <ca>
            -----BEGIN CERTIFICATE-----
            MIICPTCCAcOgAwIBAgIQfs/kxYEHK0ojKgXA1FrgFjAKBggqhkjOPQQDAjBgMQsw
            CQYDVQQGEwJDQTEUMBIGA1UECgwLTWNBZmVlLCBMTEMxDDAKBgNVBAsMA1ZQTjEt
            MCsGA1UEAwwkTWNBZmVlIE9wZW5WUE4gQ2VydGlmaWNhdGUgQXV0aG9yaXR5MB4X
            DTI0MDgwNjIwMzM0N1oXDTM0MDgwNjIxMzI0N1owYDELMAkGA1UEBhMCQ0ExFDAS
            BgNVBAoMC01jQWZlZSwgTExDMQwwCgYDVQQLDANWUE4xLTArBgNVBAMMJE1jQWZl
            ZSBPcGVuVlBOIENlcnRpZmljYXRlIEF1dGhvcml0eTB2MBAGByqGSM49AgEGBSuB
            BAAiA2IABNJps+fTiqQfpGzgpq9yAPM0rLzVZ1qscVxqag3ESsclEp/uk+HCAwK1
            EiLER8xXXweW9jVcYEHLuUkmBL+0FjocD5lI6zbrwaY8gWOz8vAP0fjolhXQgHfH
            TqrYC9unIqNCMEAwDwYDVR0TAQH/BAUwAwEB/zAdBgNVHQ4EFgQUwa+4wbD5vocC
            xKeVNouzvsSPLekwDgYDVR0PAQH/BAQDAgGGMAoGCCqGSM49BAMCA2gAMGUCMGIM
            dRbutNNzP8GIyGHKtPd+7CSOlpqeBOUBsGLkj4F1y7/yqv7hIchtTIZQymmthAIx
            APY7ZiCKYW7L0mLVgowDRSY95Qxrs9NjsyQxlqRdMKcQfrojIH8Dh931M5Sj7EqR
            eg==
            -----END CERTIFICATE-----
            </ca>
        """.trimIndent()
        File(profilesDir, "TunnelBear-Germany-TCP-connect-fix.ovpn").writeText(sampleOvpn)

        val customOvpn = sampleOvpn.replace("de.lazerpenguin.com 7011", "vpn.example.com 443")

        val vault = DesktopVaultStorage(tempDir)
        vault.write("proton_openvpn_creds", """{"u":"legacy_user","p":"legacy_pass"}""")
        vault.write(
            "catalog",
            """
            {
              "version": 1,
              "activeAccount": null,
              "selectedProfile": "deleted-proton-profile-id",
              "accounts": [],
              "profiles": [
                {
                  "name": "nl-free-79.protonvpn.tcp",
                  "config": ${kotlinx.serialization.json.JsonPrimitive(customOvpn)},
                  "favorite": false,
                  "isCustom": false,
                  "provider": "PROTON"
                },
                {
                  "name": "my-custom-profile",
                  "config": ${kotlinx.serialization.json.JsonPrimitive(customOvpn)},
                  "favorite": true,
                  "isCustom": true,
                  "provider": "PROTON"
                }
              ]
            }
            """.trimIndent(),
        )

        val repo = QobearRepository.createIsolated(
            context = PlatformContext(dataDir = tempDir, assetsDir = assetsDir),
            vaultStorage = vault,
        )

        val catalog = repo.data.value
        assertFalse(catalog.storageError)
        assertFalse(vault.exists("proton_openvpn_creds"))
        assertEquals(listOf(ProfileProvider.TUNNELBEAR, ProfileProvider.CUSTOM), ProfileProvider.entries)

        // Bundled TunnelBear + migrated custom profile; non-custom legacy PROTON entry is dropped
        assertEquals(2, catalog.profiles.size)
        val migratedCustom = catalog.profiles.firstOrNull { it.isCustom }
        assertNotNull(migratedCustom)
        assertEquals(ProfileProvider.CUSTOM, migratedCustom.provider)
        assertTrue(migratedCustom.favorite)

        // selectedProfileId falls back cleanly instead of staying on deleted Proton ID
        assertEquals(catalog.profiles.first().id, catalog.selectedProfileId)

        // effectiveUsername no longer appends +b:0
        assertEquals("plain_user", ProfileRuntime.effectiveUsername(migratedCustom, "plain_user"))
    }
}
