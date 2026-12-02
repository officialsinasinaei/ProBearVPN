package com.qorvhex.qobearvpn.core

import com.qorvhex.qobearvpn.model.OpenVpnConnection
import com.qorvhex.qobearvpn.model.Profile
import com.qorvhex.qobearvpn.platform.PlatformContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.ConcurrentHashMap

class JvmStubTunnelEngine : TunnelEngine {
    private val mutable = MutableStateFlow(OpenVpnConnection())
    override val connection: StateFlow<OpenVpnConnection> = mutable.asStateFlow()

    private val transientCredentials = ConcurrentHashMap<String, Pair<String, String>>()

    override fun resolveAccountId(profile: Profile, activeAccountId: String?): String? {
        val isTb = ProfileRuntime.isTunnelBear(profile)
        return when {
            profile.selfContained && !isTb -> TunnelEngine.SELF_CREDENTIAL
            !isTb -> {
                if (profile.hasSavedCredentials || hasTransientProfileCredentials(profile.id)) {
                    TunnelEngine.CUSTOM_PROFILE_CREDENTIAL
                } else {
                    null
                }
            }
            else -> activeAccountId
        }
    }

    override fun setTransientProfileCredentials(profileId: String, username: String, password: String) {
        transientCredentials[profileId] = username to password
    }

    override fun transientProfileCredentials(profileId: String): Pair<String, String>? =
        transientCredentials[profileId]

    override fun hasTransientProfileCredentials(profileId: String): Boolean =
        transientCredentials.containsKey(profileId)

    override fun clearTransientProfileCredentials(profileId: String) {
        transientCredentials.remove(profileId)
    }

    override fun clearAllTransientProfileCredentials() {
        transientCredentials.clear()
    }

    override fun connect(profileId: String, accountId: String): Boolean = false

    override fun disconnect(): Boolean = true

    override fun switchToFastest(): Boolean = false

    override fun clearError() {
        mutable.update { current ->
            if (!current.active) OpenVpnConnection(bypassRegion = current.bypassRegion) else current
        }
    }
}

actual fun createDefaultTunnelEngine(context: PlatformContext): TunnelEngine =
    JvmStubTunnelEngine()
