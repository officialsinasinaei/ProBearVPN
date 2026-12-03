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
import androidx.compose.runtime.withFrameNanos
import com.qorvhex.qobearvpn.desktop.ipc.DaemonIpcClient
import com.qorvhex.qobearvpn.desktop.ipc.DaemonIpcTunnelEngine
import com.qorvhex.qobearvpn.desktop.ipc.UnixDomainSocketTransport
import com.qorvhex.qobearvpn.desktop.ipc.WindowsNamedPipeTransport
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
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import javax.imageio.ImageIO
import kotlin.concurrent.thread
import kotlin.system.exitProcess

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

private fun isWindowsOs(): Boolean =
    System.getProperty("os.name").orEmpty().lowercase().contains("win")

private fun resolveSmokeDaemonBinary(): File? {
    val exeName = if (isWindowsOs()) "qobear-daemon.exe" else "qobear-daemon"
    val resourcesDir = System.getProperty("compose.application.resources.dir")?.let { File(it) }
    val appDir = runCatching {
        File(SingleInstanceGuard::class.java.protectionDomain.codeSource.location.toURI()).parentFile
    }.getOrNull()
    val candidates = listOfNotNull(
        resourcesDir?.let { File(it, exeName) },
        appDir?.let { File(it, exeName) },
        appDir?.parentFile?.let { File(it, exeName) },
        appDir?.parentFile?.let { File(it, "Resources/$exeName") },
        appDir?.parentFile?.let { File(it, "app/resources/$exeName") },
        File(System.getProperty("user.dir"), exeName),
        File(System.getProperty("user.dir"), "daemon/build/$exeName"),
        File(System.getProperty("user.dir"), "daemon/build/Release/$exeName"),
    )
    return candidates.firstOrNull { it.isFile }
}

private fun runDaemonSmokeAndIpcCheck(): Boolean {
    val daemonBin = resolveSmokeDaemonBinary()
    if (daemonBin == null) {
        System.err.println("SMOKE_TEST_FAIL: qobear-daemon binary not found")
        return false
    }
    val isWin = isWindowsOs()
    if (isWin) {
        val wintunDll = File(daemonBin.parentFile, "wintun.dll")
        if (!wintunDll.isFile) {
            System.err.println("SMOKE_TEST_FAIL: wintun.dll not found next to ${daemonBin.absolutePath}")
            return false
        }
    } else {
        if (!daemonBin.canExecute()) {
            daemonBin.setExecutable(true)
        }
        if (!daemonBin.canExecute()) {
            System.err.println("SMOKE_TEST_FAIL: qobear-daemon is not executable: ${daemonBin.absolutePath}")
            return false
        }
    }

    val smokeProc = ProcessBuilder(daemonBin.absolutePath, "--smoke-test")
        .redirectErrorStream(true)
        .start()
    val smokeOut = smokeProc.inputStream.bufferedReader().readText()
    val smokeRc = smokeProc.waitFor()
    if (smokeRc != 0 || !smokeOut.contains("\"status\":\"ok\"")) {
        System.err.println("SMOKE_TEST_FAIL: daemon --smoke-test failed (rc=$smokeRc): $smokeOut")
        return false
    }

    val pid = ProcessHandle.current().pid()
    val endpoint = if (isWin) "\\\\.\\pipe\\qobear-smoke-$pid" else "/tmp/qobear-smoke-$pid.sock"
    val ipcProc = ProcessBuilder(daemonBin.absolutePath, "--console", "--endpoint", endpoint)
        .redirectErrorStream(true)
        .start()
    try {
        val transport = if (isWin) WindowsNamedPipeTransport(endpoint) else UnixDomainSocketTransport(endpoint)
        val client = DaemonIpcClient(transport)
        var connected = false
        for (attempt in 1..20) {
            val ok = runCatching {
                client.status()
                true
            }.getOrDefault(false)
            if (ok) {
                connected = true
                break
            }
            Thread.sleep(100)
        }
        if (!connected) {
            System.err.println("SMOKE_TEST_FAIL: IPC round-trip failed on $endpoint")
            return false
        }
    } finally {
        ipcProc.destroyForcibly()
        runCatching { ipcProc.waitFor() }
        if (!isWin) {
            runCatching { File(endpoint).delete() }
        }
    }
    return true
}

fun main(args: Array<String>) {
    val isSmokeTest = args.contains("--smoke-test")
    val smokeDirArg = args.indexOf("--smoke-dir").let { idx ->
        if (idx >= 0 && idx + 1 < args.size) args[idx + 1] else null
    }

    var smokeTempDir: File? = null
    if (isSmokeTest) {
        thread(isDaemon = true, name = "smoke-watchdog") {
            Thread.sleep(45_000)
            System.err.println("SMOKE_TEST_FAIL: timeout after 45s")
            exitProcess(1)
        }
        smokeTempDir = if (smokeDirArg != null) {
            File(smokeDirArg).apply { mkdirs() }
        } else {
            Files.createTempDirectory("qobear-smoke-").toFile()
        }
        if (!runDaemonSmokeAndIpcCheck()) {
            smokeTempDir.deleteRecursively()
            exitProcess(1)
        }
    }

    val defaultDataDir = smokeTempDir ?: PlatformContext.defaultDataDir()
    val instanceGuard = SingleInstanceGuard(defaultDataDir)
    if (!instanceGuard.isAcquired) {
        if (isSmokeTest) {
            System.err.println("SMOKE_TEST_FAIL: could not acquire SingleInstanceGuard")
            smokeTempDir?.deleteRecursively()
            exitProcess(1)
        }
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

        if (isSmokeTest) {
            LaunchedEffect(Unit) {
                kotlinx.coroutines.withTimeoutOrNull(5_000) {
                    withFrameNanos { }
                    withFrameNanos { }
                }
                val excluded = setOf("SG", "MX", "JP")
                val hasExcluded = catalog.profiles.any { p ->
                    val prefix = p.id.substringBefore('-').uppercase()
                    prefix in excluded
                }
                if (catalog.profiles.isEmpty() || hasExcluded) {
                    System.err.println("SMOKE_TEST_FAIL: invalid profile catalog (count=${catalog.profiles.size}, hasExcluded=$hasExcluded)")
                    instanceGuard.release()
                    smokeTempDir?.deleteRecursively()
                    exitProcess(1)
                }
                tunnelEngine.close()
                instanceGuard.release()
                smokeTempDir?.deleteRecursively()
                println("SMOKE_TEST_PASS")
                exitApplication()
                exitProcess(0)
            }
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
                tooltip = "ProBearVPN — $statusLabel",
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
                        text = "Quit ProBearVPN",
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
            title = "ProBearVPN",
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
