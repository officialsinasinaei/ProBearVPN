package com.qorvhex.qobearvpn.platform

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.ImageBitmap

val LocalPlatformContext = staticCompositionLocalOf<PlatformContext> {
    error("LocalPlatformContext not provided")
}

interface PlatformPreferences {
    fun getBoolean(key: String, default: Boolean): Boolean
    fun putBoolean(key: String, value: Boolean)
    fun getString(key: String, default: String): String
    fun putString(key: String, value: String)
    fun getStringSet(key: String): Set<String>
    fun putStringSet(key: String, value: Set<String>)
}

expect class PlatformContext {
    val isAndroid: Boolean
    fun listAssetFiles(directory: String): List<String>
    fun readAssetText(path: String): String?
    fun preferences(name: String): PlatformPreferences
    fun openExternalUrl(url: String): Boolean
}

data class InstalledAppItem(
    val label: String,
    val packageName: String,
    val isSystem: Boolean,
    val iconBitmap: ImageBitmap? = null,
)

interface AppSplitTunnelProvider {
    val isSupported: Boolean
    suspend fun loadInstalledApps(selectedPackages: Set<String>): List<InstalledAppItem>
}

expect fun createAppSplitTunnelProvider(context: PlatformContext): AppSplitTunnelProvider
