package com.qorvhex.qobearvpn.data

import com.qorvhex.qobearvpn.model.SplitTunnelMode
import com.qorvhex.qobearvpn.platform.PlatformContext
import com.qorvhex.qobearvpn.platform.PlatformLock
import com.qorvhex.qobearvpn.platform.withPlatformLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.concurrent.Volatile

data class SplitTunnelConfig(
    val mode: SplitTunnelMode = SplitTunnelMode.ALL,
    val packages: Set<String> = emptySet(),
)

class SplitTunnelStore private constructor(context: PlatformContext) {
    private val prefs = context.preferences("qobear_split_tunnel")
    private val lock = PlatformLock()

    private val _config = MutableStateFlow(read())
    val config: StateFlow<SplitTunnelConfig> = _config.asStateFlow()

    private fun read(): SplitTunnelConfig = SplitTunnelConfig(
        mode = SplitTunnelMode.fromId(prefs.getString(KEY_MODE, SplitTunnelMode.ALL.id)),
        packages = prefs.getStringSet(KEY_PACKAGES),
    )

    fun save(mode: SplitTunnelMode, packages: Set<String>) = withPlatformLock(lock) {
        val clean = packages.toSet()
        prefs.putString(KEY_MODE, mode.id)
        prefs.putStringSet(KEY_PACKAGES, clean)
        _config.value = SplitTunnelConfig(mode, clean)
    }

    fun togglePackage(pkg: String) = withPlatformLock(lock) {
        val current = _config.value
        val next = if (pkg in current.packages) current.packages - pkg else current.packages + pkg
        save(current.mode, next)
    }

    fun setMode(mode: SplitTunnelMode) = withPlatformLock(lock) {
        save(mode, _config.value.packages)
    }

    fun addPackages(pkgs: Collection<String>) = withPlatformLock(lock) {
        val current = _config.value
        val nextMode = if (current.mode == SplitTunnelMode.ALL) SplitTunnelMode.EXCLUDE else current.mode
        save(nextMode, current.packages + pkgs)
    }

    companion object {
        private const val KEY_MODE = "mode"
        private const val KEY_PACKAGES = "packages"

        /** Common domestic Iranian packages for one-tap split-tunnel bypass convenience. */
        val IRAN_BANKING_PREFIXES = listOf(
            "ir.melli.", "com.bmi.", "ir.sep.", "com.tosan.", "ir.tejarat.", "com.fcp.",
            "ir.snapp.", "cab.snapp.", "ir.tapsi.", "com.digikala.", "ir.divar.",
            "ir.shaparak.", "com.sibche.", "ir.cafebazaar.", "com.aparat.", "ir.blubank.",
            "com.pmb.", "ir.bankmellat.", "ir.pasargad.", "ir.saman.", "ir.resalat.",
            "ir.ayandeh.", "ir.irancell.", "ir.mci.", "ir.rightel.", "ir.post."
        )

        private val instanceLock = PlatformLock()

        @Volatile
        private var instance: SplitTunnelStore? = null

        fun get(context: PlatformContext): SplitTunnelStore =
            instance ?: withPlatformLock(instanceLock) {
                instance ?: SplitTunnelStore(context).also { instance = it }
            }
    }
}
