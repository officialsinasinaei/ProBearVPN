package com.qorvhex.qobearvpn.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.qorvhex.qobearvpn.core.ConfigArchiveExtractor
import com.qorvhex.qobearvpn.core.OpenVpnLatency
import com.qorvhex.qobearvpn.core.ProfileRuntime
import com.qorvhex.qobearvpn.core.TunnelEngine
import com.qorvhex.qobearvpn.core.createDefaultTunnelEngine
import com.qorvhex.qobearvpn.data.AppSettings
import com.qorvhex.qobearvpn.data.ConnectionLogStore
import com.qorvhex.qobearvpn.data.LogEntry
import com.qorvhex.qobearvpn.data.QobearCatalog
import com.qorvhex.qobearvpn.data.QobearRepository
import com.qorvhex.qobearvpn.data.SettingsStore
import com.qorvhex.qobearvpn.data.SplitTunnelConfig
import com.qorvhex.qobearvpn.data.SplitTunnelStore
import com.qorvhex.qobearvpn.data.VaultStorage
import com.qorvhex.qobearvpn.model.AppLanguage
import com.qorvhex.qobearvpn.model.AppThemeMode
import com.qorvhex.qobearvpn.model.BypassRegion
import com.qorvhex.qobearvpn.model.ConnectionPhase
import com.qorvhex.qobearvpn.model.CountryGeoMapper
import com.qorvhex.qobearvpn.model.DnsPreset
import com.qorvhex.qobearvpn.model.OpenVpnConnection
import com.qorvhex.qobearvpn.model.Profile
import com.qorvhex.qobearvpn.model.ProfileProvider
import com.qorvhex.qobearvpn.model.ServerPolicy
import com.qorvhex.qobearvpn.model.SplitTunnelMode
import com.qorvhex.qobearvpn.platform.AppSplitTunnelProvider
import com.qorvhex.qobearvpn.platform.InstalledAppItem
import com.qorvhex.qobearvpn.platform.PlatformContext
import com.qorvhex.qobearvpn.platform.createAppSplitTunnelProvider
import com.qorvhex.qobearvpn.platform.currentTimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

class QobearViewModel(
    val platformContext: PlatformContext,
    val tunnelEngine: TunnelEngine = createDefaultTunnelEngine(platformContext),
    vaultStorage: VaultStorage? = null,
    private val splitTunnelProvider: AppSplitTunnelProvider = createAppSplitTunnelProvider(platformContext),
) : ViewModel() {
    private val repo = QobearRepository.get(platformContext, vaultStorage, tunnelEngine)
    private val settingsStore = SettingsStore.get(platformContext)
    private val splitStore = SplitTunnelStore.get(platformContext)

    val catalog: StateFlow<QobearCatalog> = repo.data
    val settings: StateFlow<AppSettings> = settingsStore.settings
    val splitConfig: StateFlow<SplitTunnelConfig> = splitStore.config
    val connection: StateFlow<OpenVpnConnection> = tunnelEngine.connection
    val logs: StateFlow<List<LogEntry>> = ConnectionLogStore.logs

    private val _probingIds = MutableStateFlow<Set<String>>(emptySet())
    val probingIds: StateFlow<Set<String>> = _probingIds.asStateFlow()

    private val _probeTotal = MutableStateFlow(0)
    val probeTotal: StateFlow<Int> = _probeTotal.asStateFlow()

    private val _bannerMessage = MutableStateFlow<String?>(null)
    val bannerMessage: StateFlow<String?> = _bannerMessage.asStateFlow()

    private val _installedApps = MutableStateFlow<List<InstalledAppItem>>(emptyList())
    val installedApps: StateFlow<List<InstalledAppItem>> = _installedApps.asStateFlow()

    private val _appsLoading = MutableStateFlow(false)
    val appsLoading: StateFlow<Boolean> = _appsLoading.asStateFlow()

    val supportsAppSplitTunnel: Boolean get() = splitTunnelProvider.isSupported

    // Survives Activity recreation during VPN/Notification system permission dialogs
    var pendingConnectProfileId: String? = null
    var pendingConnectAccountId: String? = null

    private var batchProbeJob: Job? = null
    private var autoPickJob: Job? = null

    fun clearBanner() {
        _bannerMessage.value = null
    }

    fun showBanner(msg: String) {
        _bannerMessage.value = msg
    }

    fun resetStorage() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                repo.resetCorruptStorage()
                _bannerMessage.value = null
            } catch (e: Exception) {
                ConnectionLogStore.append("Vault", "Reset failed: ${e.message}", isError = true)
                _bannerMessage.value = "SAVE_FAILED"
            }
        }
    }

    fun completeOnboarding(
        username: String,
        password: String,
        region: BypassRegion,
        dpiBypassEnabled: Boolean,
        language: AppLanguage,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                if (username.isNotBlank() && password.isNotEmpty()) {
                    repo.saveAccount(null, username, password)
                }
                settingsStore.update {
                    it.copy(
                        onboardingCompleted = true,
                        bypassRegion = region,
                        dpiBypassEnabled = dpiBypassEnabled,
                        language = language,
                    )
                }
            } catch (e: Exception) {
                ConnectionLogStore.append("Onboarding", "Save failed: ${e.message}", isError = true)
                _bannerMessage.value = "SAVE_FAILED"
            }
        }
    }

    fun saveProtonCredentials(
        username: String,
        password: String,
        onSaved: () -> Unit = {},
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val saved = try {
                repo.saveProtonCredentials(username, password)
                val err = tunnelEngine.connection.value.error
                if (err == "PROTON_AUTH_FAILED" || err == "PROTON_ACCOUNT_REQUIRED") {
                    tunnelEngine.clearError()
                }
                true
            } catch (e: Exception) {
                ConnectionLogStore.append("Vault", "Save Proton creds failed: ${e.message}", isError = true)
                _bannerMessage.value = "SAVE_FAILED"
                false
            }
            if (saved) {
                withContext(Dispatchers.Main) {
                    onSaved()
                }
            }
        }
    }

    fun removeProtonCredentials() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val conn = tunnelEngine.connection.value
                if (conn.active && conn.accountId == TunnelEngine.PROTON_CREDENTIAL) {
                    tunnelEngine.disconnect()
                } else if (!conn.active && conn.accountId == TunnelEngine.PROTON_CREDENTIAL && conn.error != null) {
                    tunnelEngine.clearError()
                }
                tunnelEngine.clearTransientProfileCredentials(TunnelEngine.PROTON_CREDENTIAL)
                repo.clearProtonCredentials()
            } catch (e: Exception) {
                ConnectionLogStore.append("Vault", "Remove Proton creds failed: ${e.message}", isError = true)
                _bannerMessage.value = "SAVE_FAILED"
            }
        }
    }

    fun saveAccount(id: String?, username: String, password: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val acc = repo.saveAccount(id, username, password)
                repo.selectAccount(acc.id)
                val err = tunnelEngine.connection.value.error
                if (err == "AUTH_FAILED" || err == "ACCOUNT_REQUIRED") {
                    tunnelEngine.clearError()
                }
            } catch (e: Exception) {
                ConnectionLogStore.append("Account", "Save failed: ${e.message}", isError = true)
                _bannerMessage.value = "SAVE_FAILED"
            }
        }
    }

    fun selectAccount(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                repo.selectAccount(id)
            } catch (e: Exception) {
                ConnectionLogStore.append("Account", "Select failed: ${e.message}", isError = true)
                _bannerMessage.value = "SAVE_FAILED"
            }
        }
    }

    fun removeAccount(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val conn = tunnelEngine.connection.value
                if (conn.active && conn.accountId == id) {
                    tunnelEngine.disconnect()
                } else if (!conn.active && conn.accountId == id && conn.error != null) {
                    tunnelEngine.clearError()
                }
                repo.removeAccount(id)
            } catch (e: Exception) {
                ConnectionLogStore.append("Account", "Remove failed: ${e.message}", isError = true)
                _bannerMessage.value = "SAVE_FAILED"
            }
        }
    }

    fun setBypassRegion(region: BypassRegion) {
        settingsStore.update { it.copy(bypassRegion = region) }
    }

    fun setLanguage(language: AppLanguage) {
        settingsStore.update { it.copy(language = language) }
    }

    fun setThemeMode(mode: AppThemeMode) {
        settingsStore.update { it.copy(themeMode = mode) }
    }

    fun setDns(preset: DnsPreset, customDns: String = settings.value.customDns) {
        settingsStore.update { it.copy(dnsPreset = preset, customDns = customDns) }
    }

    fun setLanBypass(enabled: Boolean) {
        settingsStore.update { it.copy(lanBypass = enabled) }
    }

    fun setAutoReconnect(enabled: Boolean) {
        settingsStore.update { it.copy(autoReconnect = enabled) }
    }

    fun setDpiBypassEnabled(enabled: Boolean) {
        settingsStore.update { it.copy(dpiBypassEnabled = enabled) }
    }

    fun selectProfile(profileId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                repo.selectProfile(profileId)
            } catch (e: Exception) {
                ConnectionLogStore.append("Profiles", "Select failed: ${e.message}", isError = true)
                _bannerMessage.value = "SAVE_FAILED"
            }
        }
    }

    fun toggleFavorite(profileId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                repo.updateProfile(profileId) { it.copy(favorite = !it.favorite) }
            } catch (e: Exception) {
                _bannerMessage.value = "SAVE_FAILED"
            }
        }
    }

    fun removeCustomProfile(profileId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val conn = tunnelEngine.connection.value
                if (conn.active && conn.profileId == profileId) {
                    tunnelEngine.disconnect()
                } else if (!conn.active && conn.profileId == profileId && conn.error != null) {
                    tunnelEngine.clearError()
                }
                tunnelEngine.clearTransientProfileCredentials(profileId)
                repo.removeCustomProfile(profileId)
            } catch (e: Exception) {
                ConnectionLogStore.append("Profiles", "Remove custom profile failed: ${e.message}", isError = true)
                _bannerMessage.value = "SAVE_FAILED"
            }
        }
    }

    fun saveCustomProfileCredentials(
        profileId: String,
        username: String,
        password: String,
        onSaved: () -> Unit,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val saved = try {
                repo.saveProfileCredentials(profileId, username, password)
                true
            } catch (e: Exception) {
                ConnectionLogStore.append("Vault", "Save custom creds failed: ${e.message}", isError = true)
                _bannerMessage.value = "SAVE_FAILED"
                false
            }
            if (saved) {
                withContext(Dispatchers.Main) {
                    onSaved()
                }
            }
        }
    }

    fun hasCredentialsFor(profile: Profile): Boolean =
        tunnelEngine.resolveAccountId(
            profile = profile,
            activeAccountId = catalog.value.activeAccountId,
            hasProtonCredentials = catalog.value.hasProtonCredentials,
        ) != null

    fun pingSingle(profile: Profile, onNeedAuth: ((Profile) -> Unit)? = null) {
        if (!hasCredentialsFor(profile)) {
            _bannerMessage.value = when (profile.provider) {
                ProfileProvider.TUNNELBEAR -> "ACCOUNT_REQUIRED"
                ProfileProvider.PROTON -> "PROTON_ACCOUNT_REQUIRED"
                ProfileProvider.CUSTOM -> "CUSTOM_AUTH_FAILED"
            }
            onNeedAuth?.invoke(profile)
            return
        }
        if (profile.id in _probingIds.value) return
        val currentSettings = settings.value
        val region = currentSettings.bypassRegion
        val dpi = currentSettings.dpiBypassEnabled
        _probingIds.update { it + profile.id }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val res = OpenVpnLatency.measure(platformContext, profile, region, dpi)
                runCatching { repo.updateProfile(profile.id) { it.copy(probe = res) } }
            } finally {
                _probingIds.update { it - profile.id }
            }
        }
    }

    fun pingAll(targetIds: Set<String>? = null, onNeedAuth: ((Profile) -> Unit)? = null) {
        if (batchProbeJob?.isActive == true || autoPickJob?.isActive == true) {
            cancelProbes()
            return
        }
        val allProfiles = catalog.value.profiles
        if (allProfiles.isEmpty()) return
        val scoped = if (targetIds != null) {
            allProfiles.filter { it.id in targetIds }
        } else {
            allProfiles
        }
        if (scoped.isEmpty()) return
        val profiles = scoped.filter { hasCredentialsFor(it) }
        if (profiles.isEmpty()) {
            val firstUnauth = scoped.first()
            _bannerMessage.value = when (firstUnauth.provider) {
                ProfileProvider.TUNNELBEAR -> "ACCOUNT_REQUIRED"
                ProfileProvider.PROTON -> "PROTON_ACCOUNT_REQUIRED"
                ProfileProvider.CUSTOM -> "CUSTOM_AUTH_FAILED"
            }
            onNeedAuth?.invoke(firstUnauth)
            return
        }
        val currentSettings = settings.value
        val region = currentSettings.bypassRegion
        val dpi = currentSettings.dpiBypassEnabled
        val ownIds = profiles.map { it.id }.toSet()
        _probingIds.value = ownIds
        _probeTotal.value = profiles.size

        batchProbeJob = viewModelScope.launch {
            val semaphore = Semaphore(5)
            try {
                coroutineScope {
                    profiles.map { profile ->
                        launch(Dispatchers.IO) {
                            semaphore.withPermit {
                                val res = OpenVpnLatency.measure(platformContext, profile, region, dpi)
                                repo.updateProfileProbeInMemory(profile.id, res)
                                _probingIds.update { it - profile.id }
                            }
                        }
                    }.joinAll()
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                _bannerMessage.value = e.message ?: "PROBE_FAILED"
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { repo.persistCatalog() }.onFailure {
                        ConnectionLogStore.append("Probe", "Failed saving batch probes: ${it.message}", isError = true)
                    }
                }
                _probingIds.update { it - ownIds }
                if (_probingIds.value.isEmpty()) _probeTotal.value = 0
            }
        }
    }

    fun cancelProbes() {
        batchProbeJob?.cancel()
        autoPickJob?.cancel()
        _probingIds.value = emptySet()
        _probeTotal.value = 0
    }

    fun connectProfile(profile: Profile) {
        cancelProbes()
        val data = catalog.value
        val liveProfile = data.profiles.firstOrNull { it.id == profile.id } ?: profile
        val accountId = tunnelEngine.resolveAccountId(liveProfile, data.activeAccountId, data.hasProtonCredentials) ?: run {
            _bannerMessage.value = when (liveProfile.provider) {
                ProfileProvider.TUNNELBEAR -> "ACCOUNT_REQUIRED"
                ProfileProvider.PROTON -> "PROTON_ACCOUNT_REQUIRED"
                ProfileProvider.CUSTOM -> "CUSTOM_AUTH_FAILED"
            }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { repo.selectProfile(liveProfile.id) }.onFailure {
                ConnectionLogStore.append("Profiles", "Select before connect failed: ${it.message}", isError = true)
            }
        }
        if (!tunnelEngine.connect(liveProfile.id, accountId)) {
            tunnelEngine.clearTransientProfileCredentials(liveProfile.id)
            _bannerMessage.value = "CONNECTION_FAILED"
        }
    }

    fun connectAutoBest(
        onNeedVpnPermission: (Profile, String) -> Unit,
        onNeedCustomAuth: (Profile) -> Unit = {},
        onNeedTunnelBearAccount: () -> Unit = {},
        onNeedProtonAuth: (Profile) -> Unit = {},
    ) {
        if (autoPickJob?.isActive == true) {
            cancelProbes()
            return
        }
        val data = catalog.value
        val candidatePool = data.profiles.filter { p ->
            when (p.provider) {
                ProfileProvider.TUNNELBEAR -> data.activeAccountId != null
                ProfileProvider.PROTON -> data.hasProtonCredentials || tunnelEngine.hasTransientProfileCredentials(TunnelEngine.PROTON_CREDENTIAL)
                ProfileProvider.CUSTOM -> true
            }
        }
        if (candidatePool.isEmpty()) {
            val firstProton = data.profiles.firstOrNull { it.provider == ProfileProvider.PROTON }
            if (firstProton != null) {
                _bannerMessage.value = "PROTON_ACCOUNT_REQUIRED"
                onNeedProtonAuth(firstProton)
            } else {
                _bannerMessage.value = if (data.profiles.isEmpty()) "NO_PROFILES" else "ACCOUNT_REQUIRED"
                if (data.profiles.isNotEmpty()) onNeedTunnelBearAccount()
            }
            return
        }
        val now = currentTimeMillis()
        val freshBest = ServerPolicy.fastest(candidatePool, now, allowStale = false)
        if (freshBest != null) {
            dispatchResolvedProfile(
                freshBest,
                data.activeAccountId,
                data.hasProtonCredentials,
                onNeedVpnPermission,
                onNeedCustomAuth,
                onNeedTunnelBearAccount,
                onNeedProtonAuth,
            )
            return
        }

        batchProbeJob?.cancel()
        val priorityCandidates = sampleAutoBestCandidates(candidatePool, limit = 24)
        val currentSettings = settings.value
        val region = currentSettings.bypassRegion
        val dpi = currentSettings.dpiBypassEnabled
        val ownIds = priorityCandidates.map { it.id }.toSet()
        _probingIds.value = ownIds
        _probeTotal.value = priorityCandidates.size

        autoPickJob = viewModelScope.launch {
            val semaphore = Semaphore(5)
            try {
                coroutineScope {
                    priorityCandidates.map { profile ->
                        launch(Dispatchers.IO) {
                            semaphore.withPermit {
                                val res = OpenVpnLatency.measure(platformContext, profile, region, dpi)
                                repo.updateProfileProbeInMemory(profile.id, res)
                                _probingIds.update { it - profile.id }
                            }
                        }
                    }.joinAll()
                }
                val liveProfiles = catalog.value.profiles
                val probePool = liveProfiles.filter { p ->
                    when (p.provider) {
                        ProfileProvider.TUNNELBEAR -> catalog.value.activeAccountId != null
                        ProfileProvider.PROTON -> catalog.value.hasProtonCredentials || tunnelEngine.hasTransientProfileCredentials(TunnelEngine.PROTON_CREDENTIAL)
                        ProfileProvider.CUSTOM -> true
                    }
                }
                val chosen = ServerPolicy.fastest(probePool, currentTimeMillis(), allowStale = true)
                    ?: probePool.firstOrNull { it.id == data.selectedProfileId && it.probe?.error == "CONTROL_AUTH" }
                    ?: probePool.firstOrNull { it.favorite && it.probe?.error == "CONTROL_AUTH" }
                    ?: probePool.firstOrNull { it.probe?.error == "CONTROL_AUTH" }
                if (chosen != null) {
                    dispatchResolvedProfile(
                        chosen,
                        catalog.value.activeAccountId,
                        catalog.value.hasProtonCredentials,
                        onNeedVpnPermission,
                        onNeedCustomAuth,
                        onNeedTunnelBearAccount,
                        onNeedProtonAuth,
                    )
                } else {
                    _bannerMessage.value = "AUTO_PROBE_FAILED"
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                _bannerMessage.value = e.message ?: "AUTO_PROBE_FAILED"
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { repo.persistCatalog() }.onFailure {
                        ConnectionLogStore.append("Probe", "Failed saving auto-pick probes: ${it.message}", isError = true)
                    }
                }
                _probingIds.update { it - ownIds }
                if (_probingIds.value.isEmpty()) _probeTotal.value = 0
            }
        }
    }

    private fun sampleAutoBestCandidates(pool: List<Profile>, limit: Int): List<Profile> {
        val out = LinkedHashMap<String, Profile>(limit)
        pool.filter { it.favorite }.forEach { if (out.size < limit) out[it.id] = it }

        // Round-robin across (provider, country) buckets so Proton/TunnelBear/Custom and all countries get sampled
        val buckets = pool.groupBy { p ->
            val iso = CountryGeoMapper.resolve(p).isoCode ?: p.name
            p.provider to iso
        }.values.map { it.iterator() }

        var progressed = true
        while (out.size < limit && progressed) {
            progressed = false
            for (iter in buckets) {
                if (out.size >= limit) break
                if (iter.hasNext()) {
                    val p = iter.next()
                    out[p.id] = p
                    progressed = true
                }
            }
        }
        return out.values.toList()
    }

    private fun dispatchResolvedProfile(
        profile: Profile,
        activeAccountId: String?,
        hasProtonCredentials: Boolean,
        onNeedVpnPermission: (Profile, String) -> Unit,
        onNeedCustomAuth: (Profile) -> Unit,
        onNeedTunnelBearAccount: () -> Unit,
        onNeedProtonAuth: (Profile) -> Unit,
    ) {
        selectProfile(profile.id)
        val resolvedAccount = tunnelEngine.resolveAccountId(profile, activeAccountId, hasProtonCredentials)
        when {
            resolvedAccount != null -> onNeedVpnPermission(profile, resolvedAccount)
            profile.provider == ProfileProvider.PROTON -> onNeedProtonAuth(profile)
            profile.provider == ProfileProvider.CUSTOM -> onNeedCustomAuth(profile)
            else -> {
                _bannerMessage.value = "ACCOUNT_REQUIRED"
                onNeedTunnelBearAccount()
            }
        }
    }

    fun importOvpnInputs(rawInputs: List<Pair<String, ByteArray>>) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                require(rawInputs.size <= ConfigArchiveExtractor.MAX_SELECTED_ITEMS)
                val files = ConfigArchiveExtractor.collectFromInputs(rawInputs)
                val summary = repo.importFiles(files)
                _bannerMessage.value = when {
                    summary.errors.isNotEmpty() -> "IMPORT_ERROR:${summary.errors.first()}"
                    summary.imported > 0 -> "IMPORTED:${summary.imported}"
                    summary.duplicates > 0 -> "IMPORT_DUPLICATE:${summary.duplicates}"
                    else -> "IMPORT_ERROR:No valid .ovpn profile found"
                }
            } catch (e: Exception) {
                _bannerMessage.value = "IMPORT_ERROR:${e.message ?: "Invalid file"}"
            }
        }
    }

    fun applySplitTunnelConfig(mode: SplitTunnelMode, packages: Set<String>) {
        splitStore.save(mode, packages)
        val conn = connection.value
        val activeProfile = conn.profileId
        val activeAccount = conn.accountId
        if (conn.active && activeProfile != null && activeAccount != null) {
            // Directly issuing connect replaces the active session cleanly without wiping unsaved transient creds.
            val started = tunnelEngine.connect(activeProfile, activeAccount)
            _bannerMessage.value = if (started) "SPLIT_SAVED_RECONNECTED" else "SAVE_FAILED"
        } else {
            _bannerMessage.value = "SPLIT_SAVED"
        }
    }

    fun loadInstalledAppsIfNeeded() {
        if (!splitTunnelProvider.isSupported || _installedApps.value.isNotEmpty() || _appsLoading.value) return
        viewModelScope.launch(Dispatchers.IO) {
            _appsLoading.value = true
            try {
                _installedApps.value = splitTunnelProvider.loadInstalledApps(splitStore.config.value.packages)
            } finally {
                _appsLoading.value = false
            }
        }
    }
}
