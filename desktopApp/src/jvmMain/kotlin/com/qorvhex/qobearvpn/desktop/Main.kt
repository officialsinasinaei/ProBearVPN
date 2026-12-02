package com.qorvhex.qobearvpn.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.isTraySupported
import androidx.compose.ui.window.rememberWindowState
import com.qorvhex.qobearvpn.desktop.ipc.DaemonIpcTunnelEngine
import com.qorvhex.qobearvpn.desktop.storage.DesktopVaultStorage
import com.qorvhex.qobearvpn.model.ConnectionPhase
import com.qorvhex.qobearvpn.platform.PlatformContext
import com.qorvhex.qobearvpn.ui.QobearAppContent
import com.qorvhex.qobearvpn.ui.QobearViewModel
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.ptr.IntByReference
import kotlinx.coroutines.runBlocking
import java.awt.Dimension
import java.awt.FileDialog
import java.awt.Frame
import java.awt.Window
import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.StandardOpenOption
import javax.imageio.ImageIO

private class SingleInstanceGuard(dataDir: File) {
    private val channel: FileChannel?
    private val lock: FileLock?

    init {
        val lockFile = File(dataDir, ".app.lock")
        val ch = runCatching {
            FileChannel.open(
                lockFile.toPath(),
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
            )
        }.getOrNull()
        val acquired = runCatching { ch?.tryLock() }.getOrNull()
        if (acquired == null) {
            runCatching { ch?.close() }
            channel = null
            lock = null
        } else {
            channel = ch
            lock = acquired
        }
    }

    val isAcquired: Boolean get() = lock != null

    fun release() {
        runCatching { lock?.release() }
        runCatching { channel?.close() }
    }
}

private interface DwmApi : Library {
    fun DwmSetWindowAttribute(
        hwnd: WinDef.HWND,
        dwAttribute: Int,
        pvAttribute: Pointer,
        cbAttribute: Int,
    ): Int

    companion object {
        const val DWMWA_USE_IMMERSIVE_DARK_MODE = 20
        val INSTANCE: DwmApi? by lazy {
            runCatching { Native.load("dwmapi", DwmApi::class.java) }.getOrNull()
        }
    }
}

private fun applyWindowsDarkTitleBar(awtWindow: Window, dark: Boolean) {
    if (!System.getProperty("os.name").orEmpty().lowercase().contains("win")) return
    runCatching {
        val ptr = Native.getWindowPointer(awtWindow) ?: return
        val hwnd = WinDef.HWND(ptr)
        val value = IntByReference(if (dark) 1 else 0)
        DwmApi.INSTANCE?.DwmSetWindowAttribute(
            hwnd,
            DwmApi.DWMWA_USE_IMMERSIVE_DARK_MODE,
            value.pointer,
            4,
        )
    }
}

fun main() {
    val defaultDataDir = PlatformContext.defaultDataDir()
    val instanceGuard = SingleInstanceGuard(defaultDataDir)
    if (!instanceGuard.isAcquired) {
        return
    }

    application {
        val platformContext = remember {
            PlatformContext(dataDir = defaultDataDir, assetsDir = resolveAssetsDir())
        }
        val vaultStorage = remember {
            DesktopVaultStorage(platformContext.dataDir)
        }
        val tunnelEngine = remember {
            DaemonIpcTunnelEngine(platformContext, vaultStorage)
        }
        val vm = remember {
            QobearViewModel(
                platformContext = platformContext,
                tunnelEngine = tunnelEngine,
                vaultStorage = vaultStorage,
            )
        }

        val appIcon = loadAppIconPainter()
        val catalog by vm.catalog.collectAsState()
        val connection by vm.connection.collectAsState()
        var isWindowVisible by remember { mutableStateOf(true) }
        var isThemeDark by remember { mutableStateOf(true) }
        val traySupported = isTraySupported

        fun quitApp() {
            if (connection.active) {
                runBlocking { tunnelEngine.disconnectAndWait(1_500L) }
            }
            tunnelEngine.close()
            instanceGuard.release()
            exitApplication()
        }

        val statusLabel = when (connection.phase) {
            ConnectionPhase.CONNECTED -> {
                val profileName = catalog.profiles.firstOrNull { it.id == connection.profileId }?.name
                if (profileName != null) "Connected ($profileName)" else "Connected"
            }
            ConnectionPhase.CONNECTING -> "Connecting…"
            ConnectionPhase.RECONNECTING -> "Reconnecting…"
            ConnectionPhase.DISCONNECTING -> "Disconnecting…"
            ConnectionPhase.ERROR -> "Error: ${connection.error ?: "Failed"}"
            ConnectionPhase.DISCONNECTED -> "Disconnected"
        }

        if (traySupported && appIcon != null) {
            Tray(
                icon = appIcon,
                tooltip = "QobearVPN — $statusLabel",
                onAction = { isWindowVisible = true },
                menu = {
                    Item(
                        text = "Status: $statusLabel",
                        enabled = false,
                        onClick = {},
                    )
                    Separator()
                    Item(
                        text = if (connection.active) "Disconnect" else "Connect",
                        onClick = {
                            if (connection.active) {
                                vm.tunnelEngine.disconnect()
                            } else {
                                val selected = catalog.profiles.firstOrNull { it.id == catalog.selectedProfileId }
                                    ?: catalog.profiles.firstOrNull()
                                val accountId = selected?.let {
                                    vm.tunnelEngine.resolveAccountId(it, catalog.activeAccountId, catalog.hasProtonCredentials)
                                }
                                if (selected != null && accountId != null) {
                                    vm.connectProfile(selected)
                                } else {
                                    isWindowVisible = true
                                }
                            }
                        },
                    )
                    Item(
                        text = if (isWindowVisible) "Hide Window" else "Show Window",
                        onClick = { isWindowVisible = !isWindowVisible },
                    )
                    Separator()
                    Item(
                        text = "Quit QobearVPN",
                        onClick = { quitApp() },
                    )
                },
            )
        }

        Window(
            onCloseRequest = {
                if (traySupported) {
                    isWindowVisible = false
                } else {
                    quitApp()
                }
            },
            visible = isWindowVisible,
            title = "QobearVPN",
            icon = appIcon,
            state = rememberWindowState(width = 430.dp, height = 840.dp),
        ) {
            LaunchedEffect(window) {
                window.minimumSize = Dimension(400, 720)
                applyWindowsDarkTitleBar(window, isThemeDark)
            }
            LaunchedEffect(isThemeDark) {
                applyWindowsDarkTitleBar(window, isThemeDark)
            }

            QobearAppContent(
                vm = vm,
                onRequestConnect = { profile, _ -> vm.connectProfile(profile) },
                onImportOvpnClick = { importOvpnDialog(vm) },
                onThemeDarkChanged = { dark -> isThemeDark = dark },
            )
        }
    }
}

private fun importOvpnDialog(vm: QobearViewModel) {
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
            return
        }
        vm.importOvpnInputs(inputs)
    }
}

@Composable
private fun loadAppIconPainter(): BitmapPainter? = remember {
    runCatching {
        val stream = object {}.javaClass.getResourceAsStream("/qobear-icon.png") ?: return@runCatching null
        stream.use { ImageIO.read(it)?.toComposeImageBitmap()?.let(::BitmapPainter) }
    }.getOrNull()
}

private fun resolveAssetsDir(): File? {
    val exeDir = runCatching {
        ProcessHandle.current().info().command().orElse(null)?.let { File(it).parentFile }
    }.getOrNull()

    val candidates = buildList {
        System.getProperty("qobear.assets.dir")?.let { add(File(it)) }
        System.getProperty("compose.application.resources.dir")?.let { add(File(it, "assets")) }
        exeDir?.let {
            add(File(it, "assets"))
            add(File(it, "app/assets"))
        }
        add(File("assets"))
        add(File("app/src/main/assets"))
    }
    return candidates.firstOrNull { it.isDirectory && File(it, "profiles").isDirectory }
}
