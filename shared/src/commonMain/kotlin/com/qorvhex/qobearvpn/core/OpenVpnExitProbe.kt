package com.qorvhex.qobearvpn.core

import com.qorvhex.qobearvpn.platform.PlatformContext

/**
 * Verifies real internet reachability through the active VPN network over HTTPS
 * across multiple resilient endpoints.
 */
expect object OpenVpnExitProbe {
    fun probe(context: PlatformContext, timeoutMs: Int): Pair<String, String?>?
}
