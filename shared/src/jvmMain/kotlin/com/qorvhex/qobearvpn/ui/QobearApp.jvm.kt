package com.qorvhex.qobearvpn.ui

import androidx.compose.runtime.Composable
import androidx.lifecycle.viewmodel.compose.viewModel
import com.qorvhex.qobearvpn.platform.PlatformContext
import java.awt.FileDialog
import java.awt.Frame

@Composable
actual fun PlatformBackHandler(enabled: Boolean, onBack: () -> Unit) {
    // No hardware back button on desktop
}

@Composable
actual fun QobearApp() {
    val vm: QobearViewModel = viewModel {
        QobearViewModel(PlatformContext())
    }
    QobearAppContent(
        vm = vm,
        onRequestConnect = { profile, _ -> vm.connectProfile(profile) },
        onImportOvpnClick = {
            val dialog = FileDialog(null as Frame?, "Import OpenVPN Profile", FileDialog.LOAD).apply {
                isMultipleMode = true
                setFilenameFilter { _, name ->
                    val lower = name.lowercase()
                    lower.endsWith(".ovpn") || lower.endsWith(".ovpn.txt") ||
                        lower.endsWith(".conf") || lower.endsWith(".zip") ||
                        lower.endsWith(".crt") || lower.endsWith(".key") || lower.endsWith(".pem")
                }
                isVisible = true
            }
            val selected = dialog.files.orEmpty()
            if (selected.isNotEmpty()) {
                val inputs = runCatching {
                    selected.map { f -> f.name to f.readBytes() }
                }.getOrElse { e ->
                    vm.showBanner("IMPORT_ERROR:${e.message ?: "Invalid file"}")
                    return@QobearAppContent
                }
                vm.importOvpnInputs(inputs)
            }
        },
    )
}
