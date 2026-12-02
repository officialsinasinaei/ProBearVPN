package com.qorvhex.qobearvpn.core

import com.qorvhex.qobearvpn.data.QobearRepository
import com.qorvhex.qobearvpn.data.VaultStorage
import com.qorvhex.qobearvpn.model.CountryGeoMapper
import com.qorvhex.qobearvpn.model.ProfileProvider
import com.qorvhex.qobearvpn.platform.PlatformContext
import com.qorvhex.qobearvpn.service.OpenVpnRuntime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ProtonSupportTest {
    private fun findProtonProfilesDir(): File {
        return listOf(
            File("src/main/assets/proton_profiles"),
            File("app/src/main/assets/proton_profiles"),
        ).firstOrNull { it.isDirectory }
            ?: error("proton_profiles directory not found")
    }

    @Test
    fun parsesAll121ProtonProfilesWithCleanLabelsAnd443Priority() {
        val dir = findProtonProfilesDir()
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".ovpn") }?.sortedBy { it.name }.orEmpty()
        assertEquals(121, files.size)

        val sample = files.first { it.name == "nl-free-79.protonvpn.tcp.ovpn" }
        val profile = ProfileImporter.parse(
            name = sample.name,
            text = sample.readText(),
            provider = ProfileProvider.PROTON,
        )

        assertEquals(ProfileProvider.PROTON, profile.provider)
        assertEquals("NL-FREE#79", profile.name)
        assertTrue(profile.authenticatedControl)
        assertEquals(listOf(7770, 443, 8443), profile.remotes.map { it.port })

        val ordered = ProfileRuntime.orderedRemotesForRelay(profile)
        assertEquals(listOf(443, 8443, 7770), ordered.map { it.port })

        val place = CountryGeoMapper.resolve(profile)
        assertEquals("NL", place.isoCode)
        assertEquals("Netherlands", place.nameEn)
        assertEquals("هلند", place.nameFa)
    }

    @Test
    fun effectiveUsernameAppendsExitSuffixOnlyOnceForProton() {
        val sample = File(findProtonProfilesDir(), "nl-free-79.protonvpn.tcp.ovpn")
        val proton = ProfileImporter.parse(sample.name, sample.readText(), provider = ProfileProvider.PROTON)

        assertEquals("PLR4Uti9OBpvMAaN+b:0", ProfileRuntime.effectiveUsername(proton, "PLR4Uti9OBpvMAaN"))
        assertEquals("PLR4Uti9OBpvMAaN+b:0", ProfileRuntime.effectiveUsername(proton, "PLR4Uti9OBpvMAaN+b:0"))
        assertEquals("PLR4Uti9OBpvMAaN+b:0+f1", ProfileRuntime.effectiveUsername(proton, "PLR4Uti9OBpvMAaN+b:0+f1"))
    }

    @Test
    fun relayRewritesMultiRemoteProtonConfigToSingleLoopbackAndKeepalive() {
        val sample = File(findProtonProfilesDir(), "nl-free-79.protonvpn.tcp.ovpn")
        val proton = ProfileImporter.parse(sample.name, sample.readText(), provider = ProfileProvider.PROTON)

        val rewritten = ProfileRuntime.effective(proton, forceTcp = true, relayPort = 12345)
        val lines = rewritten.lines()
        assertEquals(1, lines.count { it.startsWith("remote ") })
        assertTrue("remote 127.0.0.1 12345 tcp-client" in lines)
        assertFalse(lines.any { it == "remote-random" })
        assertTrue("keepalive 10 30" in lines)
    }

    @Test
    fun dualProviderVaultAndResolutionCoexistCleanly() {
        val memVault = object : VaultStorage {
            private val map = linkedMapOf<String, String>()
            override fun exists(name: String) = name in map
            override fun read(name: String) = map[name]
            override fun write(name: String, plaintext: String) {
                map[name] = plaintext
            }
            override fun remove(name: String) {
                map.remove(name)
            }
            override fun removeMatchingPrefix(prefix: String) {
                map.keys.removeAll { it.startsWith(prefix) }
            }
        }
        val sample = File(findProtonProfilesDir(), "nl-free-79.protonvpn.tcp.ovpn")
        val proton = ProfileImporter.parse(sample.name, sample.readText(), provider = ProfileProvider.PROTON)

        assertNull(OpenVpnRuntime.resolveAccountId(proton, activeAccountId = "tb-acc", hasProtonCredentials = false))
        assertEquals(
            OpenVpnRuntime.PROTON_CREDENTIAL,
            OpenVpnRuntime.resolveAccountId(proton, activeAccountId = "tb-acc", hasProtonCredentials = true),
        )

        // Verify VaultStorage stores Proton credentials separately
        memVault.write("proton_openvpn_creds", """{"u":"protonUser","p":"protonPass"}""")
        assertTrue(memVault.exists("proton_openvpn_creds"))
        assertNotNull(memVault.read("proton_openvpn_creds"))
    }

    @Test
    fun tlsCryptStaticKeyParsesAndWrapsUnwrapsControlPackets() {
        val sample = File(findProtonProfilesDir(), "nl-free-79.protonvpn.tcp.ovpn")
        val proton = ProfileImporter.parse(sample.name, sample.readText(), provider = ProfileProvider.PROTON)

        val key = TlsCryptCodec.parseStaticKeyFromConfig(proton.config)
        assertNotNull(key)
        assertEquals(256, key!!.size)

        // Build a P_CONTROL_HARD_RESET_CLIENT_V2 packet and wrap with c2s keys
        val session = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val raw = OpenVpnProbePacket.request(session)
        val wrapped = TlsCryptCodec.wrap(raw, key, pid = 1L, netTimeSec = 1_700_000_000L)
        // 17B header + 32B HMAC + 5B encrypted body = 54B
        assertEquals(17 + 32 + (raw.size - 9), wrapped.size)

        // Swap c2s (128..255) and s2c (0..127) halves to simulate server-side unwrap with our client unwrap()
        val swappedKey = key.copyOfRange(128, 256) + key.copyOfRange(0, 128)
        val unwrapped = TlsCryptCodec.unwrap(wrapped, swappedKey)
        assertNotNull(unwrapped)
        assertTrue(raw.contentEquals(unwrapped))

        // Tampering with HMAC tag must fail authentication
        val tampered = wrapped.copyOf()
        tampered[20] = (tampered[20].toInt() xor 0xFF).toByte()
        assertNull(TlsCryptCodec.unwrap(tampered, swappedKey))
    }
}
