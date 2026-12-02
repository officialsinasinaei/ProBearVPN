package com.qorvhex.qobearvpn.platform

import com.qorvhex.qobearvpn.data.ConnectionLogStore
import java.awt.Desktop
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.URI
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties

actual class PlatformContext(
    val dataDir: File = defaultDataDir(),
    val assetsDir: File? = null,
) {
    actual val isAndroid: Boolean = false
    init {
        dataDir.mkdirs()
    }

    actual fun listAssetFiles(directory: String): List<String> {
        val dir = resolveAssetDir(directory)
        if (dir != null && dir.isDirectory) {
            return dir.listFiles()
                ?.filter { it.isFile }
                ?.map { it.name }
                ?.sorted()
                .orEmpty()
        }
        return emptyList()
    }

    actual fun readAssetText(path: String): String? {
        val candidates = buildList {
            assetsDir?.let { add(File(it, path)) }
            add(File("assets", path))
            add(File("app/src/main/assets", path))
        }
        candidates.firstOrNull { it.isFile }?.let { file ->
            return runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
        }
        val stream = javaClass.classLoader?.getResourceAsStream("assets/$path")
            ?: javaClass.classLoader?.getResourceAsStream(path)
        return stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
    }

    actual fun preferences(name: String): PlatformPreferences =
        JvmPlatformPreferences(File(dataDir, "$name.properties"))

    actual fun openExternalUrl(url: String): Boolean =
        runCatching {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(URI(url))
                true
            } else {
                false
            }
        }.getOrDefault(false)

    private fun resolveAssetDir(directory: String): File? {
        val candidates = buildList {
            assetsDir?.let { add(File(it, directory)) }
            add(File("assets", directory))
            add(File("app/src/main/assets", directory))
        }
        return candidates.firstOrNull { it.isDirectory }
    }

    companion object {
        fun defaultDataDir(): File {
            val appData = System.getenv("APPDATA")
            val base = if (!appData.isNullOrBlank()) {
                File(appData, "QobearVPN")
            } else {
                File(System.getProperty("user.home"), ".qobearvpn")
            }
            return base.apply { mkdirs() }
        }
    }
}

private class JvmPlatformPreferences(
    private val file: File,
) : PlatformPreferences {
    private val lock = Any()
    private val props = Properties().apply {
        if (file.isFile) {
            runCatching { FileInputStream(file).use { load(it) } }
                .onFailure { ConnectionLogStore.append("Prefs", "Failed loading ${file.name}: ${it.message}", isError = true) }
        }
    }

    override fun getBoolean(key: String, default: Boolean): Boolean = synchronized(lock) {
        props.getProperty(key)?.toBooleanStrictOrNull() ?: default
    }

    override fun putBoolean(key: String, value: Boolean) = synchronized(lock) {
        props.setProperty(key, value.toString())
        persist()
    }

    override fun getString(key: String, default: String): String = synchronized(lock) {
        props.getProperty(key) ?: default
    }

    override fun putString(key: String, value: String) = synchronized(lock) {
        props.setProperty(key, value)
        persist()
    }

    override fun getStringSet(key: String): Set<String> = synchronized(lock) {
        val raw = props.getProperty(key).orEmpty()
        if (raw.isEmpty()) emptySet() else raw.split('\n').filter { it.isNotEmpty() }.toSet()
    }

    override fun putStringSet(key: String, value: Set<String>) = synchronized(lock) {
        props.setProperty(key, value.joinToString("\n"))
        persist()
    }

    private fun persist() {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            FileOutputStream(tmp).use { props.store(it, "QobearVPN") }
            try {
                Files.move(
                    tmp.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tmp.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        }.onFailure {
            ConnectionLogStore.append("Prefs", "Failed saving ${file.name}: ${it.message}", isError = true)
        }
    }
}

private object JvmSplitTunnelProvider : AppSplitTunnelProvider {
    override val isSupported: Boolean = false
    override suspend fun loadInstalledApps(selectedPackages: Set<String>): List<InstalledAppItem> = emptyList()
}

actual fun createAppSplitTunnelProvider(context: PlatformContext): AppSplitTunnelProvider =
    JvmSplitTunnelProvider
