package com.qorvhex.qobearvpn.core

import com.qorvhex.qobearvpn.model.OpenVpnConnection
import com.qorvhex.qobearvpn.model.Profile
import com.qorvhex.qobearvpn.platform.PlatformContext
import kotlinx.coroutines.flow.StateFlow

interface TunnelEngine {
    val connection: StateFlow<OpenVpnConnection>

    fun resolveAccountId(
        profile: Profile,
        activeAccountId: String?,
    ): String? {
        val isTb = ProfileRuntime.isTunnelBear(profile)
        return when {
            profile.selfContained && !isTb -> SELF_CREDENTIAL
            !isTb -> {
                if (profile.hasSavedCredentials || hasTransientProfileCredentials(profile.id)) {
                    CUSTOM_PROFILE_CREDENTIAL
                } else {
                    null
                }
            }
            else -> activeAccountId
        }
    }
    fun setTransientProfileCredentials(profileId: String, username: String, password: String)
    fun transientProfileCredentials(profileId: String): Pair<String, String>?
    fun hasTransientProfileCredentials(profileId: String): Boolean
    fun clearTransientProfileCredentials(profileId: String)
    fun clearAllTransientProfileCredentials()

    fun connect(profileId: String, accountId: String): Boolean
    fun disconnect(): Boolean
    fun switchToFastest(): Boolean
    fun clearError()

    companion object {
        const val SELF_CREDENTIAL = "@profile"
        const val CUSTOM_PROFILE_CREDENTIAL = "@custom"
    }
}

expect fun createDefaultTunnelEngine(context: PlatformContext): TunnelEngine
