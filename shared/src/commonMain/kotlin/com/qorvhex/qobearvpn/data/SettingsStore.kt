package com.qorvhex.qobearvpn.data

import com.qorvhex.qobearvpn.model.AppLanguage
import com.qorvhex.qobearvpn.model.AppThemeMode
import com.qorvhex.qobearvpn.model.BypassRegion
import com.qorvhex.qobearvpn.model.DnsPreset
import com.qorvhex.qobearvpn.platform.PlatformContext
import com.qorvhex.qobearvpn.platform.PlatformLock
import com.qorvhex.qobearvpn.platform.isValidIpv4Address
import com.qorvhex.qobearvpn.platform.withPlatformLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.concurrent.Volatile

data class AppSettings(
    val onboardingCompleted: Boolean = false,
    val bypassRegion: BypassRegion = BypassRegion.IRAN,
    val language: AppLanguage = AppLanguage.FA,
    val themeMode: AppThemeMode = AppThemeMode.DARK,
    val dnsPreset: DnsPreset = DnsPreset.CLOUDFLARE,
    val customDns: String = "",
    val lanBypass: Boolean = true,
    val autoReconnect: Boolean = true,
    val dpiBypassEnabled: Boolean = false,
    val autoConnectBestServer: Boolean = true,
) {
    fun effectiveDnsServers(): List<String> = when (dnsPreset) {
        DnsPreset.TUNNELBEAR -> emptyList()
        DnsPreset.CUSTOM -> parseValidIpv4List(customDns).orEmpty().ifEmpty { DnsPreset.CLOUDFLARE.servers }
        else -> dnsPreset.servers
    }

    companion object {
        private val STRICT_IPV4_REGEX = Regex(
            "^((25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)$"
        )

        /**
         * Returns null if any non-empty token is invalid (so callers can surface exact validation errors),
         * or a validated list of 1..2 non-loopback/non-unspecified IPv4 resolvers.
         */
        fun parseValidIpv4List(input: String): List<String>? {
            val tokens = input.split(',', ' ', '\n').map { it.trim() }.filter { it.isNotEmpty() }
            if (tokens.isEmpty() || tokens.size > 2) return null
            val out = mutableListOf<String>()
            for (token in tokens) {
                if (!STRICT_IPV4_REGEX.matches(token)) return null
                val firstOctet = token.substringBefore('.').toIntOrNull() ?: return null
                if (firstOctet == 0 || firstOctet == 127 || firstOctet >= 224) return null
                if (!isValidIpv4Address(token)) return null
                if (token !in out) out += token
            }
            return out
        }
    }
}

class SettingsStore private constructor(context: PlatformContext) {
    private val prefs = context.preferences("qobear_settings")
    private val lock = PlatformLock()

    private val _settings = MutableStateFlow(read())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private fun read(): AppSettings = AppSettings(
        onboardingCompleted = prefs.getBoolean(KEY_ONBOARDED, false),
        bypassRegion = BypassRegion.fromId(prefs.getString(KEY_BYPASS_REGION, BypassRegion.IRAN.id)),
        language = AppLanguage.fromId(prefs.getString(KEY_LANGUAGE, AppLanguage.FA.id)),
        themeMode = AppThemeMode.fromId(prefs.getString(KEY_THEME, AppThemeMode.DARK.id)),
        dnsPreset = DnsPreset.fromId(prefs.getString(KEY_DNS_PRESET, DnsPreset.CLOUDFLARE.id)),
        customDns = prefs.getString(KEY_CUSTOM_DNS, ""),
        lanBypass = prefs.getBoolean(KEY_LAN_BYPASS, true),
        autoReconnect = prefs.getBoolean(KEY_AUTO_RECONNECT, true),
        dpiBypassEnabled = prefs.getBoolean(KEY_DPI_BYPASS, false),
        autoConnectBestServer = prefs.getBoolean(KEY_AUTO_SERVER, true),
    )

    fun update(transform: (AppSettings) -> AppSettings) = withPlatformLock(lock) {
        val next = transform(_settings.value)
        prefs.putBoolean(KEY_ONBOARDED, next.onboardingCompleted)
        prefs.putString(KEY_BYPASS_REGION, next.bypassRegion.id)
        prefs.putString(KEY_LANGUAGE, next.language.id)
        prefs.putString(KEY_THEME, next.themeMode.id)
        prefs.putString(KEY_DNS_PRESET, next.dnsPreset.id)
        prefs.putString(KEY_CUSTOM_DNS, next.customDns)
        prefs.putBoolean(KEY_LAN_BYPASS, next.lanBypass)
        prefs.putBoolean(KEY_AUTO_RECONNECT, next.autoReconnect)
        prefs.putBoolean(KEY_DPI_BYPASS, next.dpiBypassEnabled)
        prefs.putBoolean(KEY_AUTO_SERVER, next.autoConnectBestServer)
        _settings.value = next
    }

    companion object {
        private const val KEY_ONBOARDED = "onboarded"
        private const val KEY_BYPASS_REGION = "bypass_region"
        private const val KEY_LANGUAGE = "language"
        private const val KEY_THEME = "theme"
        private const val KEY_DNS_PRESET = "dns_preset"
        private const val KEY_CUSTOM_DNS = "custom_dns"
        private const val KEY_LAN_BYPASS = "lan_bypass"
        private const val KEY_AUTO_RECONNECT = "auto_reconnect"
        private const val KEY_DPI_BYPASS = "dpi_bypass_enabled"
        private const val KEY_AUTO_SERVER = "auto_server"

        private val instanceLock = PlatformLock()

        @Volatile
        private var instance: SettingsStore? = null

        fun get(context: PlatformContext): SettingsStore =
            instance ?: withPlatformLock(instanceLock) {
                instance ?: SettingsStore(context).also { instance = it }
            }
    }
}
