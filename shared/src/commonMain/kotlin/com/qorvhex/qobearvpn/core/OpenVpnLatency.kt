package com.qorvhex.qobearvpn.core

import com.qorvhex.qobearvpn.model.BypassRegion
import com.qorvhex.qobearvpn.model.ProbeResult
import com.qorvhex.qobearvpn.model.Profile
import com.qorvhex.qobearvpn.platform.PlatformContext

expect object OpenVpnLatency {
    suspend fun measure(
        context: PlatformContext,
        profile: Profile,
        bypassRegion: BypassRegion,
        dpiBypass: Boolean = false,
    ): ProbeResult
}
