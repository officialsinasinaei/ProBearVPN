package com.qorvhex.qobearvpn.data

import com.qorvhex.qobearvpn.core.ProfileImporter
import com.qorvhex.qobearvpn.core.ProfileRuntime
import com.qorvhex.qobearvpn.core.TunnelEngine
import com.qorvhex.qobearvpn.model.Account
import com.qorvhex.qobearvpn.model.AuthState
import com.qorvhex.qobearvpn.model.CountryGeoMapper
import com.qorvhex.qobearvpn.model.ProbeResult
import com.qorvhex.qobearvpn.model.Profile
import com.qorvhex.qobearvpn.model.ProfileImportException
import com.qorvhex.qobearvpn.model.ProfileProvider
import com.qorvhex.qobearvpn.platform.PlatformContext
import com.qorvhex.qobearvpn.platform.PlatformLock
import com.qorvhex.qobearvpn.platform.randomUuid
import com.qorvhex.qobearvpn.platform.sha256Hex
import com.qorvhex.qobearvpn.platform.withPlatformLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlin.concurrent.Volatile

data class QobearCatalog(
    val accounts: List<Account> = emptyList(),
    val profiles: List<Profile> = emptyList(),
    val activeAccountId: String? = null,
    val selectedProfileId: String? = null,
    val protonUsername: String? = null,
    val storageError: Boolean = false,
) {
    val hasProtonCredentials: Boolean get() = !protonUsername.isNullOrBlank()
}

class QobearRepository private constructor(
    private val context: PlatformContext,
    private val vault: VaultStorage,
    private val tunnelEngine: TunnelEngine?,
) {
    private val lock = PlatformLock()
    private val mutable = MutableStateFlow(QobearCatalog())
    val data: StateFlow<QobearCatalog> = mutable.asStateFlow()

    init {
        loadCatalog()
    }

    private fun loadCatalog() = withPlatformLock(lock) {
        try {
            val bundled = loadBundledProfiles()
            val protonUser = readProtonCredentialsInternal()?.first
            val storedRaw = vault.read(VAULT_CATALOG)
            if (storedRaw != null) {
                val decoded = decode(Json.parseToJsonElement(storedRaw).jsonObject)
                val existingById = decoded.profiles.associateBy { it.id }
                val merged = bundled.map { b ->
                    existingById[b.id]?.let { old ->
                        b.copy(favorite = old.favorite, probe = old.probe)
                    } ?: b
                } + decoded.profiles.filter { it.isCustom }.map { custom ->
                    custom.copy(hasSavedCredentials = vault.exists(profileCredentialVaultKey(custom.id)))
                }
                val next = decoded.copy(
                    profiles = merged,
                    selectedProfileId = decoded.selectedProfileId?.takeIf { id -> merged.any { it.id == id } }
                        ?: merged.firstOrNull()?.id,
                    protonUsername = protonUser,
                    storageError = false,
                )
                mutable.value = next
            } else {
                val initial = QobearCatalog(
                    profiles = bundled,
                    selectedProfileId = bundled.firstOrNull()?.id,
                    protonUsername = protonUser,
                )
                save(initial)
            }
        } catch (e: Exception) {
            ConnectionLogStore.append("Vault", "Encrypted catalog load failed: ${e.message}", isError = true)
            mutable.value = QobearCatalog(storageError = true)
        }
    }

    fun resetCorruptStorage() = withPlatformLock(lock) {
        runCatching { vault.remove(VAULT_CATALOG) }.onFailure {
            ConnectionLogStore.append("Vault", "Failed clearing catalog during reset: ${it.message}", isError = true)
        }
        runCatching { vault.remove(VAULT_COMPANIONS) }.onFailure {
            ConnectionLogStore.append("Vault", "Failed clearing companions during reset: ${it.message}", isError = true)
        }
        runCatching { vault.removeMatchingPrefix(PROFILE_CRED_PREFIX) }.onFailure {
            ConnectionLogStore.append("Vault", "Failed clearing profile creds during reset: ${it.message}", isError = true)
        }
        runCatching { vault.removeMatchingPrefix("cred_") }.onFailure {
            ConnectionLogStore.append("Vault", "Failed clearing account creds during reset: ${it.message}", isError = true)
        }
        runCatching { vault.remove(VAULT_PROTON_CREDS) }.onFailure {
            ConnectionLogStore.append("Vault", "Failed clearing Proton creds during reset: ${it.message}", isError = true)
        }
        tunnelEngine?.clearAllTransientProfileCredentials()
        val bundled = loadBundledProfiles()
        val initial = QobearCatalog(
            profiles = bundled,
            selectedProfileId = bundled.firstOrNull()?.id,
            storageError = false,
        )
        vault.write(VAULT_CATALOG, encode(initial).toString())
        mutable.value = initial
    }

    private fun loadBundledProfiles(): List<Profile> {
        val tbNames = context.listAssetFiles("profiles")
            .filter { it.endsWith(".ovpn", ignoreCase = true) }
            .sorted()
        val tbProfiles = tbNames.mapNotNull { fileName ->
            runCatching {
                val text = context.readAssetText("profiles/$fileName") ?: error("Missing asset $fileName")
                ProfileImporter.parse(fileName, text, isCustom = false, provider = ProfileProvider.TUNNELBEAR)
            }.onFailure { err ->
                ConnectionLogStore.append("Profiles", "Failed loading bundled $fileName: ${err.message}", isError = true)
            }.getOrNull()
        }
        val protonNames = context.listAssetFiles("proton_profiles")
            .filter { it.endsWith(".ovpn", ignoreCase = true) }
            .sorted()
        val protonProfiles = protonNames.mapNotNull { fileName ->
            runCatching {
                val text = context.readAssetText("proton_profiles/$fileName") ?: error("Missing asset $fileName")
                ProfileImporter.parse(fileName, text, isCustom = false, provider = ProfileProvider.PROTON)
            }.onFailure { err ->
                ConnectionLogStore.append("Profiles", "Failed loading Proton $fileName: ${err.message}", isError = true)
            }.getOrNull()
        }
        return (tbProfiles + protonProfiles).filter {
            CountryGeoMapper.resolve(it).isoCode !in EXCLUDED_COUNTRY_ISOS
        }
    }

    private fun save(next: QobearCatalog) = withPlatformLock(lock) {
        check(!mutable.value.storageError) { "Encrypted storage unavailable" }
        vault.write(VAULT_CATALOG, encode(next).toString())
        mutable.value = next
    }

    fun saveAccount(id: String?, username: String, password: String): Account = withPlatformLock(lock) {
        check(!mutable.value.storageError)
        val trimmedUser = username.trim()
        require(trimmedUser.isNotBlank() && trimmedUser.length <= 320)
        require(password.isNotEmpty() && password.length <= 4096)
        require('\u0000' !in trimmedUser && '\n' !in trimmedUser && '\r' !in trimmedUser)
        require('\u0000' !in password)

        val existing = id?.let { targetId -> mutable.value.accounts.firstOrNull { it.id == targetId } }
        val accountId = existing?.id ?: randomUuid()
        val credentialRef = randomUuid()
        vault.write("cred_$credentialRef", password)

        val account = Account(
            id = accountId,
            username = trimmedUser,
            auth = AuthState.UNKNOWN,
            lastConnected = existing?.lastConnected,
            lastError = null,
            credentialRef = credentialRef,
        )
        try {
            val updatedAccounts = mutable.value.accounts.filterNot { it.id == accountId } + account
            save(
                mutable.value.copy(
                    accounts = updatedAccounts,
                    activeAccountId = mutable.value.activeAccountId ?: accountId,
                )
            )
        } catch (e: Exception) {
            runCatching { vault.remove("cred_$credentialRef") }
            throw e
        }
        existing?.let { runCatching { vault.remove("cred_${it.credentialRef}") } }
        account
    }

    fun selectAccount(id: String) = withPlatformLock(lock) {
        require(mutable.value.accounts.any { it.id == id })
        save(mutable.value.copy(activeAccountId = id))
    }

    fun removeAccount(id: String) = withPlatformLock(lock) {
        val target = mutable.value.accounts.firstOrNull { it.id == id } ?: return@withPlatformLock
        val remaining = mutable.value.accounts.filterNot { it.id == id }
        val nextActive = if (mutable.value.activeAccountId == id) remaining.firstOrNull()?.id else mutable.value.activeAccountId
        save(mutable.value.copy(accounts = remaining, activeAccountId = nextActive))
        runCatching { vault.remove("cred_${target.credentialRef}") }
    }

    fun updateAccount(id: String, transform: (Account) -> Account) = withPlatformLock(lock) {
        save(mutable.value.copy(accounts = mutable.value.accounts.map { if (it.id == id) transform(it) else it }))
    }

    fun password(accountId: String): String = withPlatformLock(lock) {
        val account = mutable.value.accounts.firstOrNull { it.id == accountId } ?: error("Account unavailable")
        vault.read("cred_${account.credentialRef}") ?: error("Credential unavailable")
    }

    fun selectProfile(id: String) = withPlatformLock(lock) {
        require(mutable.value.profiles.any { it.id == id })
        save(mutable.value.copy(selectedProfileId = id))
    }

    fun updateProfile(id: String, transform: (Profile) -> Profile) = withPlatformLock(lock) {
        save(mutable.value.copy(profiles = mutable.value.profiles.map { if (it.id == id) transform(it) else it }))
    }

    fun updateProfileProbeInMemory(id: String, probe: ProbeResult) = withPlatformLock(lock) {
        if (mutable.value.storageError) return@withPlatformLock
        mutable.value = mutable.value.copy(
            profiles = mutable.value.profiles.map { if (it.id == id) it.copy(probe = probe) else it }
        )
    }

    fun persistCatalog() = withPlatformLock(lock) {
        if (mutable.value.storageError) return@withPlatformLock
        save(mutable.value)
    }

    fun saveProfileCredentials(profileId: String, username: String, password: String) = withPlatformLock(lock) {
        check(!mutable.value.storageError)
        val target = mutable.value.profiles.firstOrNull { it.id == profileId }
        require(target != null && !ProfileRuntime.isTunnelBear(target))
        val trimmedUser = username.trim()
        require(trimmedUser.isNotBlank() && trimmedUser.length <= 320)
        require(password.isNotEmpty() && password.length <= 4096)
        require('\u0000' !in trimmedUser && '\n' !in trimmedUser && '\r' !in trimmedUser)
        require('\u0000' !in password)

        val key = profileCredentialVaultKey(profileId)
        val payload = buildJsonObject {
            put("u", trimmedUser)
            put("p", password)
        }.toString()
        vault.write(key, payload)
        try {
            save(
                mutable.value.copy(
                    profiles = mutable.value.profiles.map {
                        if (it.id == profileId) it.copy(hasSavedCredentials = true) else it
                    }
                )
            )
            tunnelEngine?.clearTransientProfileCredentials(profileId)
        } catch (e: Exception) {
            runCatching { vault.remove(key) }
            throw e
        }
    }

    fun profileCredentials(profileId: String): Pair<String, String>? = withPlatformLock(lock) {
        if (mutable.value.storageError) return@withPlatformLock null
        val key = profileCredentialVaultKey(profileId)
        val raw = try {
            vault.read(key)
        } catch (e: Exception) {
            ConnectionLogStore.append("Vault", "Corrupt saved profile credentials cleared: ${e.message}", isError = true)
            runCatching { vault.remove(key) }
            clearProfileHasSavedFlag(profileId)
            return@withPlatformLock null
        } ?: return@withPlatformLock null

        val json = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()
        val user = json?.stringOrNull("u")?.trim().orEmpty()
        val pass = json?.stringOrNull("p").orEmpty()
        val valid = user.isNotBlank() &&
            user.length <= 320 &&
            '\u0000' !in user && '\n' !in user && '\r' !in user &&
            pass.isNotEmpty() &&
            pass.length <= 4096 &&
            '\u0000' !in pass
        if (!valid) {
            runCatching { vault.remove(key) }
            clearProfileHasSavedFlag(profileId)
            return@withPlatformLock null
        }
        user to pass
    }

    fun clearProfileCredentials(profileId: String) = withPlatformLock(lock) {
        runCatching { vault.remove(profileCredentialVaultKey(profileId)) }.onFailure {
            ConnectionLogStore.append("Vault", "Failed deleting saved profile credentials: ${it.message}", isError = true)
        }
        clearProfileHasSavedFlag(profileId)
    }

    fun saveProtonCredentials(username: String, password: String) = withPlatformLock(lock) {
        check(!mutable.value.storageError)
        val trimmedUser = username.trim()
        require(trimmedUser.isNotBlank() && trimmedUser.length <= 320)
        require(password.isNotEmpty() && password.length <= 4096)
        require('\u0000' !in trimmedUser && '\n' !in trimmedUser && '\r' !in trimmedUser)
        require('\u0000' !in password)

        val payload = buildJsonObject {
            put("u", trimmedUser)
            put("p", password)
        }.toString()
        vault.write(VAULT_PROTON_CREDS, payload)
        mutable.value = mutable.value.copy(protonUsername = trimmedUser)
    }

    fun protonCredentials(): Pair<String, String>? = withPlatformLock(lock) {
        if (mutable.value.storageError) return@withPlatformLock null
        readProtonCredentialsInternal()
    }

    fun clearProtonCredentials() = withPlatformLock(lock) {
        runCatching { vault.remove(VAULT_PROTON_CREDS) }.onFailure {
            ConnectionLogStore.append("Vault", "Failed deleting Proton credentials: ${it.message}", isError = true)
        }
        if (!mutable.value.storageError) {
            mutable.value = mutable.value.copy(protonUsername = null)
        }
    }

    private fun readProtonCredentialsInternal(): Pair<String, String>? {
        val raw = try {
            vault.read(VAULT_PROTON_CREDS)
        } catch (e: Exception) {
            ConnectionLogStore.append("Vault", "Corrupt Proton credentials cleared: ${e.message}", isError = true)
            runCatching { vault.remove(VAULT_PROTON_CREDS) }
            return null
        } ?: return null

        val json = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()
        val user = json?.stringOrNull("u")?.trim().orEmpty()
        val pass = json?.stringOrNull("p").orEmpty()
        val valid = user.isNotBlank() &&
            user.length <= 320 &&
            '\u0000' !in user && '\n' !in user && '\r' !in user &&
            pass.isNotEmpty() &&
            pass.length <= 4096 &&
            '\u0000' !in pass
        if (!valid) {
            runCatching { vault.remove(VAULT_PROTON_CREDS) }
            return null
        }
        return user to pass
    }

    private fun clearProfileHasSavedFlag(profileId: String) {
        if (mutable.value.storageError) return
        if (mutable.value.profiles.any { it.id == profileId && it.hasSavedCredentials }) {
            runCatching {
                save(
                    mutable.value.copy(
                        profiles = mutable.value.profiles.map {
                            if (it.id == profileId) it.copy(hasSavedCredentials = false) else it
                        }
                    )
                )
            }.onFailure {
                ConnectionLogStore.append("Vault", "Failed updating hasSavedCredentials flag: ${it.message}", isError = true)
            }
        }
    }

    fun removeCustomProfile(id: String) = withPlatformLock(lock) {
        val target = mutable.value.profiles.firstOrNull { it.id == id && it.isCustom } ?: return@withPlatformLock
        val remaining = mutable.value.profiles.filterNot { it.id == target.id }
        val nextSelected = if (mutable.value.selectedProfileId == id) remaining.firstOrNull()?.id else mutable.value.selectedProfileId
        save(mutable.value.copy(profiles = remaining, selectedProfileId = nextSelected))
        runCatching { vault.remove(profileCredentialVaultKey(id)) }.onFailure {
            ConnectionLogStore.append("Vault", "Failed removing custom profile creds: ${it.message}", isError = true)
        }
        if (remaining.none { it.isCustom }) {
            runCatching { vault.remove(VAULT_COMPANIONS) }.onFailure {
                ConnectionLogStore.append("Vault", "Failed removing companions vault: ${it.message}", isError = true)
            }
        }
    }

    private fun profileCredentialVaultKey(profileId: String): String {
        val digest = sha256Hex(profileId.encodeToByteArray())
        return "$PROFILE_CRED_PREFIX${digest.take(32)}"
    }

    fun importFiles(files: Map<String, String>): ImportSummary = withPlatformLock(lock) {
        // Keep companions scoped strictly to this import batch plus any referenced inline assets are already embedded into Profile.config.
        val companions = files.filterKeys { !it.endsWith(".ovpn", true) && !it.endsWith(".ovpn.txt", true) }
        var imported = 0
        var duplicates = 0
        val errors = mutableListOf<String>()
        val profiles = mutable.value.profiles.toMutableList()

        files.filterKeys { it.endsWith(".ovpn", true) || it.endsWith(".ovpn.txt", true) }
            .forEach { (name, content) ->
                try {
                    val p = ProfileImporter.parse(name, content, companions, isCustom = true)
                    if (profiles.any { it.id == p.id }) {
                        duplicates++
                    } else {
                        profiles += p
                        imported++
                    }
                } catch (e: ProfileImportException) {
                    errors += "$name: ${e.message}"
                }
            }

        if (imported > 0) {
            save(
                mutable.value.copy(
                    profiles = profiles,
                    selectedProfileId = mutable.value.selectedProfileId ?: profiles.firstOrNull()?.id,
                )
            )
        }
        ImportSummary(imported = imported, duplicates = duplicates, errors = errors)
    }

    data class ImportSummary(val imported: Int, val duplicates: Int, val errors: List<String>)

    private fun encode(c: QobearCatalog): JsonObject = buildJsonObject {
        put("version", 1)
        put("activeAccount", c.activeAccountId)
        put("selectedProfile", c.selectedProfileId)
        put("accounts", buildJsonArray {
            c.accounts.forEach { a ->
                add(buildJsonObject {
                    put("id", a.id)
                    put("username", a.username)
                    put("auth", a.auth.name)
                    put("credentialRef", a.credentialRef)
                    put("lastConnected", a.lastConnected)
                    put("lastError", a.lastError)
                })
            }
        })
        put("profiles", buildJsonArray {
            c.profiles.forEach { p ->
                add(buildJsonObject {
                    put("name", p.name)
                    put("config", p.config)
                    put("favorite", p.favorite)
                    put("isCustom", p.isCustom)
                    put("provider", p.provider.name)
                    p.probe?.let { pr ->
                        put("probe", buildJsonObject {
                            put("ms", pr.millis)
                            put("checked", pr.checkedAt)
                            put("method", pr.method)
                            put("error", pr.error)
                            put("healthy", buildJsonArray {
                                pr.healthy.forEach { add(JsonPrimitive(it)) }
                            })
                        })
                    }
                })
            }
        })
    }

    private fun decode(j: JsonObject): QobearCatalog {
        require(j["version"]?.jsonPrimitive?.intOrNull == 1)
        val accounts = j["accounts"]?.jsonArray.orEmpty().map { el ->
            val a = el.jsonObject
            val id = a.getValue("id").jsonPrimitive.content
            Account(
                id = id,
                username = a.getValue("username").jsonPrimitive.content,
                auth = runCatching { AuthState.valueOf(a.getValue("auth").jsonPrimitive.content) }
                    .getOrDefault(AuthState.UNKNOWN),
                lastConnected = a.longOrNull("lastConnected"),
                lastError = a.stringOrNull("lastError"),
                credentialRef = a.stringOrNull("credentialRef") ?: id,
            )
        }
        val profiles = j["profiles"]?.jsonArray.orEmpty().mapNotNull { el ->
            runCatching {
                val p = el.jsonObject
                val isCustom = p["isCustom"]?.jsonPrimitive?.booleanOrNull ?: false
                val provider = p.stringOrNull("provider")?.let {
                    runCatching { ProfileProvider.valueOf(it) }.getOrNull()
                } ?: if (isCustom) ProfileProvider.CUSTOM else ProfileProvider.TUNNELBEAR
                val parsed = ProfileImporter.parse(
                    name = p.getValue("name").jsonPrimitive.content,
                    text = p.getValue("config").jsonPrimitive.content,
                    isCustom = isCustom,
                    provider = provider,
                )
                val probeObj = p["probe"]?.let { if (it is JsonNull) null else it.jsonObject }
                val probe = probeObj?.let { pr ->
                    val ips = (pr["healthy"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
                    ProbeResult(
                        millis = pr.longOrNull("ms"),
                        checkedAt = pr.getValue("checked").jsonPrimitive.longOrNull ?: error("Missing checked"),
                        method = pr.getValue("method").jsonPrimitive.content,
                        error = pr.stringOrNull("error"),
                        healthy = ips,
                    )
                }
                parsed.copy(
                    favorite = p["favorite"]?.jsonPrimitive?.booleanOrNull ?: false,
                    probe = probe,
                )
            }.onFailure { err ->
                ConnectionLogStore.append("Profiles", "Skipped stored profile: ${err.message}", isError = true)
            }.getOrNull()
        }
        return QobearCatalog(
            accounts = accounts,
            profiles = profiles,
            activeAccountId = j.stringOrNull("activeAccount"),
            selectedProfileId = j.stringOrNull("selectedProfile"),
        )
    }

    private fun JsonObject.stringOrNull(key: String): String? {
        val el = this[key] ?: return null
        if (el is JsonNull) return null
        return el.jsonPrimitive.contentOrNull
    }

    private fun JsonObject.longOrNull(key: String): Long? {
        val el = this[key] ?: return null
        if (el is JsonNull) return null
        return el.jsonPrimitive.longOrNull
    }

    companion object {
        private const val VAULT_CATALOG = "catalog"
        private const val VAULT_COMPANIONS = "companions"
        private const val VAULT_PROTON_CREDS = "proton_openvpn_creds"
        private const val PROFILE_CRED_PREFIX = "pcred_"
        private val EXCLUDED_COUNTRY_ISOS = setOf("SG", "MX", "JP")

        private val instanceLock = PlatformLock()

        @Volatile
        private var instance: QobearRepository? = null

        fun get(
            context: PlatformContext,
            vaultStorage: VaultStorage? = null,
            tunnelEngine: TunnelEngine? = null,
        ): QobearRepository =
            instance ?: withPlatformLock(instanceLock) {
                instance ?: QobearRepository(
                    context = context,
                    vault = vaultStorage ?: createVaultStorage(context),
                    tunnelEngine = tunnelEngine,
                ).also { instance = it }
            }
    }
}
