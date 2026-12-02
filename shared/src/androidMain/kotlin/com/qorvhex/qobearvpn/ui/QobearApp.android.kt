package com.qorvhex.qobearvpn.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import com.qorvhex.qobearvpn.core.ConfigArchiveExtractor
import com.qorvhex.qobearvpn.model.Profile
import com.qorvhex.qobearvpn.platform.PlatformContext
import java.io.ByteArrayOutputStream

@Composable
actual fun PlatformBackHandler(enabled: Boolean, onBack: () -> Unit) {
    BackHandler(enabled = enabled, onBack = onBack)
}

@Composable
actual fun QobearApp() {
    val context = LocalContext.current
    val vm: QobearViewModel = viewModel {
        QobearViewModel(PlatformContext(context.applicationContext))
    }
    val catalog by vm.catalog.collectAsState()

    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val pendingId = vm.pendingConnectProfileId
        vm.pendingConnectProfileId = null
        vm.pendingConnectAccountId = null
        val pendingProfile = pendingId?.let { id -> catalog.profiles.firstOrNull { it.id == id } }
        when {
            result.resultCode == Activity.RESULT_OK && pendingProfile != null -> vm.connectProfile(pendingProfile)
            result.resultCode != Activity.RESULT_OK && pendingId != null -> {
                vm.tunnelEngine.clearTransientProfileCredentials(pendingId)
                vm.showBanner("VPN_DENIED")
            }
            pendingId != null -> vm.tunnelEngine.clearTransientProfileCredentials(pendingId)
        }
    }

    val notificationPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        val pendingId = vm.pendingConnectProfileId
        val pendingProfile = pendingId?.let { id -> catalog.profiles.firstOrNull { it.id == id } }
        if (pendingProfile != null) {
            val vpnIntent = VpnService.prepare(context)
            if (vpnIntent != null) {
                vpnPermissionLauncher.launch(vpnIntent)
            } else {
                vm.pendingConnectProfileId = null
                vm.pendingConnectAccountId = null
                vm.connectProfile(pendingProfile)
            }
        } else {
            vm.pendingConnectProfileId = null
            vm.pendingConnectAccountId = null
        }
    }

    val importOvpnLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            val rawInputs = runCatching { readUrisToBytes(context, uris) }.getOrElse { e ->
                vm.showBanner("IMPORT_ERROR:${e.message ?: "Invalid file"}")
                return@rememberLauncherForActivityResult
            }
            vm.importOvpnInputs(rawInputs)
        }
    }

    fun requestConnect(profile: Profile, accountId: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                vm.pendingConnectProfileId = profile.id
                vm.pendingConnectAccountId = accountId
                notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        val vpnIntent = VpnService.prepare(context)
        if (vpnIntent != null) {
            vm.pendingConnectProfileId = profile.id
            vm.pendingConnectAccountId = accountId
            vpnPermissionLauncher.launch(vpnIntent)
        } else {
            vm.connectProfile(profile)
        }
    }

    QobearAppContent(
        vm = vm,
        onRequestConnect = ::requestConnect,
        onImportOvpnClick = { importOvpnLauncher.launch(arrayOf("*/*")) },
        onThemeDarkChanged = { isDark ->
            val activity = context as? ComponentActivity
            activity?.enableEdgeToEdge(
                statusBarStyle = if (isDark) {
                    SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                } else {
                    SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
                },
                navigationBarStyle = if (isDark) {
                    SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                } else {
                    SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
                },
            )
        },
    )
}

private fun readUrisToBytes(context: Context, uris: List<Uri>): List<Pair<String, ByteArray>> {
    require(uris.size <= ConfigArchiveExtractor.MAX_SELECTED_ITEMS)
    val resolver = context.contentResolver
    val rawInputs = ArrayList<Pair<String, ByteArray>>(uris.size)
    var totalRawBytes = 0
    for ((idx, uri) in uris.withIndex()) {
        val rawName = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/') ?: "profile_${idx + 1}.ovpn"

        val bytes = resolver.openInputStream(uri)?.use { stream ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                totalRawBytes += n
                require(totalRawBytes <= ConfigArchiveExtractor.MAX_TOTAL_BYTES) { "Import size limit exceeded" }
                out.write(buf, 0, n)
            }
            out.toByteArray()
        } ?: error("Unreadable file")

        rawInputs += rawName to bytes
    }
    return rawInputs
}
