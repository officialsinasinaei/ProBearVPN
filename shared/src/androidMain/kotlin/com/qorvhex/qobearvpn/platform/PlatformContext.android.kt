package com.qorvhex.qobearvpn.platform

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import com.qorvhex.qobearvpn.data.ConnectionLogStore

actual class PlatformContext(context: Context) {
    actual val isAndroid: Boolean = true
    val androidContext: Context = context.applicationContext

    actual fun listAssetFiles(directory: String): List<String> =
        runCatching { androidContext.assets.list(directory).orEmpty().toList() }.getOrDefault(emptyList())

    actual fun readAssetText(path: String): String? =
        runCatching {
            androidContext.assets.open(path).bufferedReader().use { it.readText() }
        }.getOrNull()

    actual fun preferences(name: String): PlatformPreferences =
        AndroidPlatformPreferences(androidContext.getSharedPreferences(name, Context.MODE_PRIVATE))

    actual fun openExternalUrl(url: String): Boolean =
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            androidContext.startActivity(intent)
            true
        }.getOrDefault(false)
}

private class AndroidPlatformPreferences(
    private val prefs: SharedPreferences,
) : PlatformPreferences {
    override fun getBoolean(key: String, default: Boolean): Boolean = prefs.getBoolean(key, default)
    override fun putBoolean(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }

    override fun getString(key: String, default: String): String = prefs.getString(key, default).orEmpty().ifEmpty { default }
    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    override fun getStringSet(key: String): Set<String> = prefs.getStringSet(key, emptySet()).orEmpty().toSet()
    override fun putStringSet(key: String, value: Set<String>) {
        prefs.edit().putStringSet(key, value.toSet()).apply()
    }
}

private class AndroidSplitTunnelProvider(
    private val context: Context,
) : AppSplitTunnelProvider {
    override val isSupported: Boolean = true

    override suspend fun loadInstalledApps(selectedPackages: Set<String>): List<InstalledAppItem> {
        val pm = context.packageManager
        val pkgs = runCatching { pm.getInstalledPackages(PackageManager.GET_PERMISSIONS) }
            .onFailure { ConnectionLogStore.append("Apps", "Package query failed: ${it.message}", isError = true) }
            .getOrDefault(emptyList())

        val initial = pkgs.filter { pkg ->
            pkg.packageName != context.packageName &&
                (pkg.requestedPermissions?.contains(Manifest.permission.INTERNET) == true ||
                    pkg.packageName in selectedPackages)
        }.map { pkg ->
            val ai = pkg.applicationInfo
            val isSys = ((ai?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                pm.getLaunchIntentForPackage(pkg.packageName) == null
            val label = ai?.let { info -> runCatching { pm.getApplicationLabel(info).toString() }.getOrNull() }
                ?: pkg.packageName
            InstalledAppItem(
                label = label,
                packageName = pkg.packageName,
                isSystem = isSys,
                iconBitmap = null,
            )
        }.sortedWith(compareBy<InstalledAppItem> { it.isSystem }.thenBy { it.label.lowercase() })

        val px = (36 * context.resources.displayMetrics.density).toInt().coerceAtLeast(48)
        return initial.map { item ->
            val bmp = runCatching { pm.getApplicationIcon(item.packageName).toBitmap(px, px).asImageBitmap() }.getOrNull()
            item.copy(iconBitmap = bmp)
        }
    }
}

actual fun createAppSplitTunnelProvider(context: PlatformContext): AppSplitTunnelProvider =
    AndroidSplitTunnelProvider(context.androidContext)
