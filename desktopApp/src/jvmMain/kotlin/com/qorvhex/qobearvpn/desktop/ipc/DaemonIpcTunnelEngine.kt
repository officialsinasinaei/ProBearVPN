package com.qorvhex.qobearvpn.desktop.ipc

import com.qorvhex.qobearvpn.core.OpenVpnExitProbe
import com.qorvhex.qobearvpn.core.ProfileRuntime
import com.qorvhex.qobearvpn.core.TunnelEngine
import com.qorvhex.qobearvpn.data.ConnectionLogStore
import com.qorvhex.qobearvpn.data.QobearRepository
import com.qorvhex.qobearvpn.data.SettingsStore
import com.qorvhex.qobearvpn.data.VaultStorage
import com.qorvhex.qobearvpn.model.AuthState
import com.qorvhex.qobearvpn.model.BypassRegion
import com.qorvhex.qobearvpn.model.ConnectionPhase
import com.qorvhex.qobearvpn.model.OpenVpnConnection
import com.qorvhex.qobearvpn.model.Profile
import com.qorvhex.qobearvpn.model.ProfileProvider
import com.qorvhex.qobearvpn.model.ServerPolicy
import com.qorvhex.qobearvpn.model.TrafficSample
import com.qorvhex.qobearvpn.platform.PlatformContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

class DaemonIpcTunnelEngine(
    private val context: PlatformContext,
    private val vaultStorage: VaultStorage,
    private val ipc: DaemonIpcClient = DaemonIpcClient(),
) : TunnelEngine {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutable = MutableStateFlow(OpenVpnConnection())
    override val connection: StateFlow<OpenVpnConnection> = mutable.asStateFlow()

    private val transientCredentials = ConcurrentHashMap<String, Pair<String, String>>()

    private val sessionGeneration = AtomicLong(0L)

    @Volatile
    private var connectJob: Job? = null

    @Volatile
    private var pollJob: Job? = null

    @Volatile
    private var logSeq: Long = 0L

    @Volatile
    private var lastStatsBytesIn: Long = 0L

    @Volatile
    private var lastStatsBytesOut: Long = 0L

    @Volatile
    private var lastStatsTimestampMs: Long = 0L

    @Volatile
    private var exitProbeStartedForSession: Boolean = false

    init {
        // Sync initial daemon status and drain recent logs on startup
        scope.launch {
            runCatching { drainLogs() }
            runCatching {
                val st = ipc.status()
                val phase = mapDaemonState(st.state)
                if (phase.isActive) {
                    val region = BypassRegion.fromId(st.region)
                    mutable.value = OpenVpnConnection(
                        phase = phase,
                        profileId = st.profileId.ifBlank { null },
                        bypassRegion = region,
                        connectedAt = if (phase == ConnectionPhase.CONNECTED) System.currentTimeMillis() else null,
                        detail = st.serverIp.ifBlank { null },
                    )
                    startPolling(sessionGeneration.get())
                }
            }
        }
        // Periodically drain daemon logs even when disconnected
        scope.launch {
            while (isActive) {
                delay(3_000L)
                if (pollJob?.isActive != true) {
                    runCatching { drainLogs() }
                }
            }
        }
    }

    override fun setTransientProfileCredentials(profileId: String, username: String, password: String) {
        transientCredentials[profileId] = username to password
    }

    override fun transientProfileCredentials(profileId: String): Pair<String, String>? =
        transientCredentials[profileId]

    override fun hasTransientProfileCredentials(profileId: String): Boolean =
        transientCredentials.containsKey(profileId)

    override fun clearTransientProfileCredentials(profileId: String) {
        transientCredentials.remove(profileId)
    }

    override fun clearAllTransientProfileCredentials() {
        transientCredentials.clear()
    }

    override fun connect(profileId: String, accountId: String): Boolean {
        val repo = QobearRepository.get(context, vaultStorage, this)
        val catalog = repo.data.value
        val profile = catalog.profiles.firstOrNull { it.id == profileId } ?: run {
            mutable.value = OpenVpnConnection(phase = ConnectionPhase.ERROR, error = "PROFILE_NOT_FOUND")
            return false
        }

        val (username, password) = resolveCredentials(repo, profile, accountId) ?: run {
            mutable.value = OpenVpnConnection(
                phase = ConnectionPhase.ERROR,
                profileId = profileId,
                accountId = accountId,
                error = when {
                    profile.provider == ProfileProvider.PROTON -> "PROTON_ACCOUNT_REQUIRED"
                    ProfileRuntime.isTunnelBear(profile) -> "ACCOUNT_REQUIRED"
                    else -> "CUSTOM_AUTH_FAILED"
                },
            )
            return false
        }

        val settings = SettingsStore.get(context).settings.value
        val assetsDir = resolveAssetsDirPath()

        val gen = sessionGeneration.incrementAndGet()
        connectJob?.cancel()
        stopPolling()

        lastStatsBytesIn = 0L
        lastStatsBytesOut = 0L
        lastStatsTimestampMs = System.currentTimeMillis()
        exitProbeStartedForSession = false

        mutable.value = OpenVpnConnection(
            phase = ConnectionPhase.CONNECTING,
            profileId = profileId,
            accountId = accountId,
            bypassRegion = settings.bypassRegion,
        )

        connectJob = scope.launch {
            try {
                ensureDaemonReachable()
                val res = withTimeoutOrNull(5_000L) {
                    ipc.connect(
                        DaemonConnectRequest(
                            config = profile.config,
                            username = username,
                            password = password,
                            region = settings.bypassRegion.id,
                            dpiBypass = settings.dpiBypassEnabled,
                            lanBypass = settings.lanBypass,
                            ipv6Block = true,
                            dnsLeakProtection = true,
                            dns = settings.effectiveDnsServers(),
                            assetsDir = assetsDir,
                            profileId = profileId,
                            autoReconnect = settings.autoReconnect,
                        )
                    )
                }
                if (sessionGeneration.get() != gen) return@launch
                if (res == null) {
                    throw DaemonIpcException("DAEMON_TIMEOUT")
                }
                startPolling(gen)
            } catch (e: Exception) {
                if (sessionGeneration.get() != gen) return@launch
                val msg = e.message ?: "DAEMON_UNAVAILABLE"
                ConnectionLogStore.append("DaemonIPC", "Connect failed: $msg", isError = true)
                val mappedError = when {
                    msg.contains("DAEMON_BINARY_MISSING", true) -> "DAEMON_BINARY_MISSING"
                    msg.contains("DAEMON_TIMEOUT", true) || msg.contains("timed out", true) -> "DAEMON_TIMEOUT"
                    msg.contains("wintun", true) -> "WINTUN_UNAVAILABLE"
                    msg.contains("pipe", true) || msg.contains("socket", true) ||
                        msg.contains("reach", true) || msg.contains("DAEMON_UNAVAILABLE", true) -> "DAEMON_UNAVAILABLE"
                    else -> msg
                }
                mutable.update { current ->
                    current.copy(
                        phase = ConnectionPhase.ERROR,
                        error = mappedError,
                    )
                }
            }
        }
        return true
    }

    private suspend fun ensureDaemonReachable() {
        val quickPing = runCatching { withTimeoutOrNull(800L) { ipc.ping() } }.getOrNull()
        if (quickPing != null) return

        val isWindows = System.getProperty("os.name").orEmpty().contains("win", ignoreCase = true)
        if (!isWindows) return

        val exeFile = runCatching {
            ProcessHandle.current().info().command().orElse(null)?.let { File(it) }
        }.getOrNull()
        if (exeFile != null && exeFile.name.equals("ProBearVPN.exe", ignoreCase = true)) {
            val daemonExe = File(exeFile.parentFile, "qobear-daemon.exe")
            if (!daemonExe.isFile) {
                throw DaemonIpcException("DAEMON_BINARY_MISSING")
            }
        }

        runCatching {
            val proc = ProcessBuilder("sc.exe", "start", "QobearVpnDaemon")
                .redirectErrorStream(true)
                .start()
            if (!proc.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) {
                proc.destroyForcibly()
            }
        }

        repeat(10) {
            delay(250L)
            val ready = runCatching { withTimeoutOrNull(500L) { ipc.ping() } }.getOrNull()
            if (ready != null) return
        }
    }

    override fun disconnect(): Boolean {
        val gen = sessionGeneration.incrementAndGet()
        connectJob?.cancel()
        connectJob = null
        stopPolling()

        mutable.update { current ->
            if (current.active) current.copy(phase = ConnectionPhase.DISCONNECTING) else current
        }
        scope.launch {
            try {
                withTimeoutOrNull(2_500L) {
                    ipc.disconnect()
                }
                runCatching { drainLogs() }
            } catch (e: Exception) {
                ConnectionLogStore.append("DaemonIPC", "Disconnect failed: ${e.message}", isError = true)
            } finally {
                if (sessionGeneration.get() == gen) {
                    mutable.update { current ->
                        OpenVpnConnection(
                            phase = ConnectionPhase.DISCONNECTED,
                            bypassRegion = current.bypassRegion,
                        )
                    }
                }
            }
        }
        return true
    }

    override fun switchToFastest(): Boolean {
        val repo = QobearRepository.get(context, vaultStorage, this)
        val catalog = repo.data.value
        val best = ServerPolicy.fastest(catalog.profiles, System.currentTimeMillis(), allowStale = true)
            ?: catalog.profiles.firstOrNull()
            ?: return false
        val accountId = resolveAccountId(best, catalog.activeAccountId, catalog.hasProtonCredentials) ?: return false
        return connect(best.id, accountId)
    }

    override fun clearError() {
        mutable.update { current ->
            if (!current.active) OpenVpnConnection(bypassRegion = current.bypassRegion) else current
        }
    }

    suspend fun disconnectAndWait(timeoutMs: Long = 1_500L) {
        val gen = sessionGeneration.incrementAndGet()
        connectJob?.cancel()
        connectJob = null
        stopPolling()
        withTimeoutOrNull(timeoutMs) {
            runCatching { ipc.disconnect() }
        }
        if (sessionGeneration.get() == gen) {
            mutable.update { current ->
                OpenVpnConnection(
                    phase = ConnectionPhase.DISCONNECTED,
                    bypassRegion = current.bypassRegion,
                )
            }
        }
    }

    fun refreshLogs() {
        scope.launch {
            runCatching { drainLogs() }
        }
    }

    fun close() {
        stopPolling()
        scope.cancel()
    }

    private fun resolveCredentials(
        repo: QobearRepository,
        profile: Profile,
        accountId: String,
    ): Pair<String, String>? {
        return when (accountId) {
            TunnelEngine.SELF_CREDENTIAL -> profile.ownCredentials ?: ("" to "")
            TunnelEngine.PROTON_CREDENTIAL -> {
                val creds = transientProfileCredentials(TunnelEngine.PROTON_CREDENTIAL) ?: repo.protonCredentials()
                creds?.let { (u, p) -> ProfileRuntime.effectiveUsername(profile, u) to p }
            }
            TunnelEngine.CUSTOM_PROFILE_CREDENTIAL -> {
                transientProfileCredentials(profile.id) ?: repo.profileCredentials(profile.id)
            }
            else -> {
                val account = repo.data.value.accounts.firstOrNull { it.id == accountId } ?: return null
                val pass = runCatching { repo.password(accountId) }.getOrNull() ?: return null
                account.username to pass
            }
        }
    }

    private fun resolveAssetsDirPath(): String {
        context.assetsDir?.takeIf { it.isDirectory }?.let { return it.absolutePath }
        listOf(File("assets"), File("app/src/main/assets")).firstOrNull { it.isDirectory }?.let {
            return it.absolutePath
        }
        return ""
    }

    private fun startPolling(gen: Long) {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive && sessionGeneration.get() == gen) {
                try {
                    val st = withTimeout(3_000L) { ipc.status() }
                    if (sessionGeneration.get() != gen) break
                    val phase = mapDaemonState(st.state)
                    val stats = if (phase.isActive) runCatching { withTimeout(2_000L) { ipc.stats() } }.getOrNull() else null
                    drainLogs()
                    if (sessionGeneration.get() != gen) break

                    val now = System.currentTimeMillis()
                    val prev = mutable.value
                    var rxBps = 0L
                    var txBps = 0L
                    var history = prev.speedHistory

                    if (stats != null) {
                        val dtMs = (now - lastStatsTimestampMs).coerceAtLeast(1L)
                        if (lastStatsTimestampMs > 0L && stats.bytesIn >= lastStatsBytesIn && stats.bytesOut >= lastStatsBytesOut) {
                            rxBps = ((stats.bytesIn - lastStatsBytesIn) * 1000L) / dtMs
                            txBps = ((stats.bytesOut - lastStatsBytesOut) * 1000L) / dtMs
                            history = (prev.speedHistory + TrafficSample(rxBps, txBps)).takeLast(30)
                        }
                        lastStatsBytesIn = stats.bytesIn
                        lastStatsBytesOut = stats.bytesOut
                        lastStatsTimestampMs = now
                    }

                    val rawErrorText = st.error.takeIf { it.isNotBlank() }
                    val errorText = if (phase.isActive) null else rawErrorText
                    val detailText = listOfNotNull(
                        st.serverIp.takeIf { it.isNotBlank() },
                        st.tunIp.takeIf { it.isNotBlank() }?.let { "TUN $it" },
                        if (phase == ConnectionPhase.RECONNECTING) rawErrorText else null,
                    ).joinToString(" • ").ifBlank { null }

                    val connectedAt = when {
                        phase == ConnectionPhase.CONNECTED && prev.connectedAt != null -> prev.connectedAt
                        phase == ConnectionPhase.CONNECTED -> now
                        phase == ConnectionPhase.RECONNECTING -> prev.connectedAt
                        else -> null
                    }
                    if (phase == ConnectionPhase.RECONNECTING) {
                        exitProbeStartedForSession = false
                    }

                    mutable.update { current ->
                        current.copy(
                            phase = phase,
                            profileId = current.profileId ?: st.profileId.ifBlank { null },
                            bypassRegion = if (st.region.isNotBlank()) BypassRegion.fromId(st.region) else current.bypassRegion,
                            connectedAt = connectedAt,
                            received = stats?.bytesIn ?: current.received,
                            sent = stats?.bytesOut ?: current.sent,
                            rxSpeedBps = rxBps,
                            txSpeedBps = txBps,
                            speedHistory = history,
                            error = errorText,
                            detail = detailText,
                        )
                    }

                    if (phase == ConnectionPhase.CONNECTED && !exitProbeStartedForSession) {
                        exitProbeStartedForSession = true
                        onConnected(prev.accountId)
                    }

                    if (phase == ConnectionPhase.ERROR && errorText?.contains("AUTH", ignoreCase = true) == true) {
                        markAccountAuthFailed(prev.accountId, errorText)
                    }

                    if (!phase.isActive) {
                        break
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (sessionGeneration.get() != gen) break
                    ConnectionLogStore.append("DaemonIPC", "Poll error: ${e.message}", isError = true)
                    mutable.update { current ->
                        current.copy(phase = ConnectionPhase.ERROR, error = "DAEMON_UNAVAILABLE")
                    }
                    break
                }
                delay(750L)
            }
        }
    }

    private fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
    }

    private fun drainLogs() {
        runCatching {
            val res = ipc.logs(since = logSeq, limit = 100)
            for (entry in res.entries) {
                ConnectionLogStore.append(
                    tag = entry.tag.ifBlank { "Daemon" },
                    message = entry.msg,
                    isError = entry.level.equals("ERROR", ignoreCase = true),
                )
            }
            if (res.nextSeq > logSeq) {
                logSeq = res.nextSeq
            }
        }
    }

    private fun onConnected(accountId: String?) {
        val repo = QobearRepository.get(context, vaultStorage, this)
        if (!accountId.isNullOrBlank() &&
            accountId != TunnelEngine.SELF_CREDENTIAL &&
            accountId != TunnelEngine.CUSTOM_PROFILE_CREDENTIAL &&
            accountId != TunnelEngine.PROTON_CREDENTIAL
        ) {
            runCatching {
                repo.updateAccount(accountId) {
                    it.copy(auth = AuthState.ACCEPTED, lastConnected = System.currentTimeMillis(), lastError = null)
                }
            }
        }
        scope.launch {
            val backoffMs = longArrayOf(500L, 1_500L, 3_000L)
            for (waitMs in backoffMs) {
                delay(waitMs)
                if (mutable.value.phase != ConnectionPhase.CONNECTED) break
                val exit = runCatching { OpenVpnExitProbe.probe(context, timeoutMs = 6_000) }.getOrNull()
                if (exit != null) {
                    mutable.update { current ->
                        if (current.phase == ConnectionPhase.CONNECTED) {
                            current.copy(exitIp = exit.first, exitCountry = exit.second)
                        } else {
                            current
                        }
                    }
                    break
                }
            }
        }
    }

    private fun markAccountAuthFailed(accountId: String?, error: String) {
        if (accountId.isNullOrBlank() ||
            accountId == TunnelEngine.SELF_CREDENTIAL ||
            accountId == TunnelEngine.CUSTOM_PROFILE_CREDENTIAL ||
            accountId == TunnelEngine.PROTON_CREDENTIAL
        ) {
            return
        }
        val repo = QobearRepository.get(context, vaultStorage, this)
        runCatching {
            repo.updateAccount(accountId) { it.copy(auth = AuthState.FAILED, lastError = error) }
        }
    }

    companion object {
        fun mapDaemonState(state: String): ConnectionPhase = when (state.trim().uppercase()) {
            "CONNECTED" -> ConnectionPhase.CONNECTED
            "CONNECTING" -> ConnectionPhase.CONNECTING
            "RECONNECTING" -> ConnectionPhase.RECONNECTING
            "DISCONNECTING" -> ConnectionPhase.DISCONNECTING
            "ERROR" -> ConnectionPhase.ERROR
            else -> ConnectionPhase.DISCONNECTED
        }
    }
}
