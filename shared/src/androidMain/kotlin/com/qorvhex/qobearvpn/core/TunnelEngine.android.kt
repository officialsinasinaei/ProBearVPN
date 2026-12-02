package com.qorvhex.qobearvpn.core

import android.content.Context
import com.qorvhex.qobearvpn.platform.PlatformContext
import java.net.DatagramSocket
import java.net.Socket

object AndroidTunnelBridge {
    @Volatile
    var engineFactory: ((Context) -> TunnelEngine)? = null

    @Volatile
    var socketProtector: ((Socket) -> Boolean)? = null

    @Volatile
    var datagramProtector: ((DatagramSocket) -> Boolean)? = null

    fun protect(socket: Socket): Boolean = socketProtector?.invoke(socket) ?: true

    fun protect(socket: DatagramSocket): Boolean = datagramProtector?.invoke(socket) ?: true
}

actual fun createDefaultTunnelEngine(context: PlatformContext): TunnelEngine {
    if (AndroidTunnelBridge.engineFactory == null) {
        runCatching { Class.forName("com.qorvhex.qobearvpn.service.OpenVpnRuntime") }
    }
    val factory = AndroidTunnelBridge.engineFactory
        ?: error("AndroidTunnelBridge.engineFactory not registered")
    return factory(context.androidContext)
}
