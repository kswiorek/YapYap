package org.yapyap.wiring

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.Buffer
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import kotlinx.io.writeString
import net.peanuuutz.tomlkt.Toml
import net.peanuuutz.tomlkt.TomlTable
import net.peanuuutz.tomlkt.getLiteralOrNull
import net.peanuuutz.tomlkt.getTableOrNull
import org.yapyap.config.ConfigFileWatcher
import org.yapyap.config.ConfigValue
import org.yapyap.config.Setting
import org.yapyap.config.UpdateResult
import org.yapyap.crypto.e2ee.CryptoSessionConfig
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.runtime.config.UserSettings
import org.yapyap.routing.router.RouterConfig
import org.yapyap.transport.tor.backend.TorBackendConfig
import org.yapyap.transport.webrtc.backend.WebRtcBackendConfig

/**
 * Derives every layer's config from [defaults] (the device type's, `runtimeDefaultsFor`), the user's overrides in
 * [userSettingsFile] and the network's on top of them (the network wins on every field it sets, docs/updates.md §1.5).
 * [stateFile] caches the network's overrides, so a start begins with the last policy before any fetch.
 */
internal class ConfigStore(
    private val userSettingsFile: Path,
    private val stateFile: Path,
    private val defaults: RuntimeConfig,
) : UserSettings, NetworkPolicySink {
    private val _tor = MutableStateFlow(defaults.tor)
    val torConfig: StateFlow<TorBackendConfig> = _tor.asStateFlow()

    private val _webRtc = MutableStateFlow(defaults.webRtc)
    val webRtcConfig: StateFlow<WebRtcBackendConfig> = _webRtc.asStateFlow()

    private val _router = MutableStateFlow(defaults.router)
    val routerConfig: StateFlow<RouterConfig> = _router.asStateFlow()

    private val _crypto = MutableStateFlow(defaults.crypto)
    val cryptoConfig: StateFlow<CryptoSessionConfig> = _crypto.asStateFlow()

    private val _orchestrator = MutableStateFlow(defaults.orchestrator)
    val orchestratorConfig: StateFlow<OrchestratorConfig> = _orchestrator.asStateFlow()

    private val _networkPolicy = MutableStateFlow(defaults.networkPolicy)
    val networkPolicyConfig: StateFlow<NetworkPolicyConfig> = _networkPolicy.asStateFlow()

    /** The router's small-file boundary, which the orchestrator reads from here and never from [RouterConfig]. */
    private val _smallFileMaxBytes = MutableStateFlow(RuntimeConfig().router.smallFileMaxBytes)
    val smallFileMaxBytes: StateFlow<Long> = _smallFileMaxBytes.asStateFlow()

    private val _userOverrides = MutableStateFlow<Overrides>(emptyMap())
    private val _networkOverrides = MutableStateFlow<Overrides>(emptyMap())

    private val _overrides = MutableStateFlow<Overrides>(emptyMap())
    val overrides: StateFlow<Overrides> = _overrides.asStateFlow()

    private val _settings = MutableStateFlow(buildSettings(emptyMap(), emptySet(), defaults))
    override val settings: StateFlow<List<Setting>> = _settings.asStateFlow()

    private val _userSettingsRead = MutableStateFlow(true)

    /**
     * False from a start with a settings file that can't be read until it can be: the user's values are unknown then,
     * not absent, and the defaults stand in for them. Set after the values it speaks of.
     */
    val userSettingsRead: StateFlow<Boolean> = _userSettingsRead.asStateFlow()

    private val writeMutex = Mutex()

    init {
        // Absent or corrupt files count as empty.
        val userOverrides = readOverrides(userSettingsFile, USER_FILE_SOURCES) ?: emptyMap<String, ConfigValue>()
            .also { _userSettingsRead.value = !SystemFileSystem.exists(userSettingsFile) }
        val networkOverrides = readOverrides(stateFile, NETWORK_FILE_SOURCES) ?: emptyMap()
        _userOverrides.value = userOverrides
        _networkOverrides.value = networkOverrides
        rederiveAndCommit()
    }

    /**
     * Set (or clear, when [value] is null) the user's value of a [FieldSource.USER] setting. A user's value of a
     * [FieldSource.NETWORK] field comes only from an edit of `userSettings.toml` itself.
     */
    override suspend fun updateUser(id: String, value: ConfigValue?): UpdateResult = writeMutex.withLock {
        val field = FIELDS.firstOrNull { it.id == id }
            ?: return@withLock UpdateResult.Failure("Unknown setting: $id")
        if (!field.editable) return@withLock UpdateResult.Failure("Setting '$id' is not changed in the app")

        val next = if (value == null) _userOverrides.value - id else _userOverrides.value + (id to value)
        refusalOf(id, userOnly(_userOverrides.value), userOnly(next), networkBase())
            ?.let { return@withLock UpdateResult.Failure(it) }

        writeFile(userSettingsFile, tomlText(next, USER_FILE_SOURCES))
        _userOverrides.value = next
        rederiveAndCommit()
        _userSettingsRead.value = true
        UpdateResult.Success
    }

    /**
     * Makes [network] the network's values, as a whole or not at all: each must suit its field and the set must keep
     * [ConfigInvariants] on the defaults, or nothing changes and [PolicyApplication.Rejected] says why. Ids that are
     * not [FieldSource.NETWORK] fields are ignored. Never touches `userSettings.toml`.
     */
    override suspend fun applyNetwork(network: Overrides): PolicyApplication = writeMutex.withLock {
        val next = network.filterKeys { id -> FIELDS.any { it.id == id && it.source == FieldSource.NETWORK } }
        val rejected = deriveChecked(next, defaults).rejected
        if (rejected.isNotEmpty()) {
            return@withLock PolicyApplication.Rejected(rejected.map { (id, reason) -> "$id: $reason" })
        }
        if (next != _networkOverrides.value) {
            writeFile(stateFile, tomlText(next, NETWORK_FILE_SOURCES))
            _networkOverrides.value = next
            rederiveAndCommit()
        }
        PolicyApplication.Applied
    }

    /** Reloads user overrides whenever [watcher] reports an edit to `userSettings.toml`. */
    fun start(watcher: ConfigFileWatcher, scope: CoroutineScope) {
        scope.launch {
            watcher.changes().collect { onUserSettingsFileChanged() }
        }
    }

    suspend fun onUserSettingsFileChanged() = writeMutex.withLock {
        val next = readOverrides(userSettingsFile, USER_FILE_SOURCES) ?: return@withLock  // parse error → keep old
        // Equal: self-trigger or no-op save.
        if (next != _userOverrides.value) {
            _userOverrides.value = next
            rederiveAndCommit()
        }
        _userSettingsRead.value = true
    }

    /** The network's values on the defaults: what the user's values apply onto. */
    private fun networkBase(): RuntimeConfig = derive(_networkOverrides.value, defaults)

    /** The user's values the network does not override. */
    private fun userOnly(user: Overrides): Overrides = user.filterKeys { it !in _networkOverrides.value }

    private fun rederiveAndCommit() {
        val base = networkBase()
        val user = userOnly(_userOverrides.value)
        _overrides.value = _userOverrides.value + _networkOverrides.value
        _settings.value = buildSettings(user, _networkOverrides.value.keys, base)
        commit(derive(user, base))
    }

    private fun commit(effective: RuntimeConfig) {
        _tor.value = effective.tor
        _webRtc.value = effective.webRtc
        _crypto.value = effective.crypto
        _router.value = effective.router
        _orchestrator.value = effective.orchestrator
        _networkPolicy.value = effective.networkPolicy
        _smallFileMaxBytes.value = effective.router.smallFileMaxBytes
    }

    private fun readText(file: Path): String? {
        if (!SystemFileSystem.exists(file)) return null
        return try {
            val buffer = Buffer()
            SystemFileSystem.source(file).use { source ->
                while (source.readAtMostTo(buffer, Long.MAX_VALUE) != -1L) {
                    // read until exhausted
                }
            }
            buffer.readString()
        } catch (e: Exception) {
            logReadError(file, e)
            null
        }
    }

    private fun readOverrides(file: Path, sources: Set<FieldSource>): Overrides? =
        readText(file)?.let { text ->
            try {
                overridesFrom(Toml.parseToTomlTable(text), sources)
            } catch (e: Exception) {
                logReadError(file, e)
                null
            }
        }

    private fun logReadError(file: Path, e: Exception) {
        AppLog.error(
            component = LogComponent.CONFIG,
            event = LogEvent.CONFIG_READ_FAILED,
            message = "Failed to read config file:",
            throwable = e,
            fields = mapOf("file" to file),
        )
    }

    /** Replaces [file] whole: a power cut in the middle leaves the old file, not an empty one. */
    private fun writeFile(file: Path, text: String) {
        val temporary = Path("$file.tmp")
        val buffer = Buffer()
        buffer.writeString(text)
        SystemFileSystem.sink(temporary).use { sink ->
            sink.write(buffer, buffer.size)
            sink.flush()
        }
        SystemFileSystem.atomicMove(temporary, file)
    }

    companion object {
        /** The settings file holds the user's values: user fields, and network fields the user wrote into it. */
        val USER_FILE_SOURCES: Set<FieldSource> = setOf(FieldSource.USER, FieldSource.NETWORK)

        /** The network cache holds the network's values only. */
        val NETWORK_FILE_SOURCES: Set<FieldSource> = setOf(FieldSource.NETWORK)

        /** [overrides] of the fields from [sources] as grouped TOML text, one table per field group. */
        fun tomlText(overrides: Overrides, sources: Set<FieldSource> = USER_FILE_SOURCES): String {
            val grouped: Map<String, Map<String, Any>> = FIELDS
                .filter { it.source in sources }
                .groupBy { it.group }
                .mapValues { (_, fields) ->
                    fields.mapNotNull { f -> overrides[f.id]?.let { f.id to f.toToml(it) } }.toMap()
                }
            return Toml.encodeToString(TomlTable.serializer(), TomlTable(grouped))
        }

        /** The overrides of the fields from [sources] a parsed file holds; absent keys are left out. */
        fun overridesFrom(table: TomlTable, sources: Set<FieldSource> = USER_FILE_SOURCES): Overrides = buildMap {
            for (field in FIELDS.filter { it.source in sources }) {
                val literal = table.getTableOrNull(field.group)?.getLiteralOrNull(field.id) ?: continue
                put(field.id, field.fromToml(literal))
            }
        }
    }
}
