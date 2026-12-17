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
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import net.peanuuutz.tomlkt.Toml
import net.peanuuutz.tomlkt.TomlTable
import net.peanuuutz.tomlkt.getLiteralOrNull
import net.peanuuutz.tomlkt.getTableOrNull
import org.yapyap.config.ConfigFileWatcher
import org.yapyap.config.ConfigValue
import org.yapyap.config.Setting
import org.yapyap.config.UpdateResult
import org.yapyap.crypto.e2ee.CryptoSessionConfig
import org.yapyap.crypto.e2ee.session.CryptoLimits
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.runtime.config.UserSettings
import org.yapyap.routing.router.FileLimits
import org.yapyap.routing.router.RouterConfig
import org.yapyap.routing.router.TransportLimits
import org.yapyap.transport.tor.backend.TorBackendConfig
import org.yapyap.transport.webrtc.backend.WebRtcBackendConfig

/**
 * Derives every layer's config from [defaults] (the device type's, `runtimeDefaultsFor`) and the overrides in
 * [userSettingsFile] and the network's, and persists the effective result in [stateFile].
 */
internal class ConfigStore(
    private val userSettingsFile: Path,
    private val stateFile: Path,
    private val defaults: RuntimeConfig,
) : UserSettings {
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

    private val _maxTextMessageBytes = MutableStateFlow(MessageLimits.from(defaults).maxTextMessageBytes)
    val maxTextMessageBytes: StateFlow<Int> = _maxTextMessageBytes.asStateFlow()

    private val _maxMessageContentBytes = MutableStateFlow(MessageLimits.from(defaults).maxContentBytes)
    val maxMessageContentBytes: StateFlow<Int> = _maxMessageContentBytes.asStateFlow()

    private val _cryptoLimits = MutableStateFlow(MessageLimits.from(defaults).crypto)
    val cryptoLimits: StateFlow<CryptoLimits> = _cryptoLimits.asStateFlow()

    private val _transportLimits = MutableStateFlow(MessageLimits.from(defaults).transport)
    val transportLimits: StateFlow<TransportLimits> = _transportLimits.asStateFlow()

    /** The router's file-transfer sizes, chained from [transportLimits] (guide §2, size limits). */
    private val _fileLimits = MutableStateFlow(fileLimitsFor(_transportLimits.value))
    val fileLimits: StateFlow<FileLimits> = _fileLimits.asStateFlow()

    /** The router's small-file boundary, which the orchestrator reads from here and never from [RouterConfig]. */
    private val _smallFileMaxBytes = MutableStateFlow(RuntimeConfig().router.smallFileMaxBytes)
    val smallFileMaxBytes: StateFlow<Long> = _smallFileMaxBytes.asStateFlow()

    private val _userOverrides = MutableStateFlow<Overrides>(emptyMap())
    private val _networkOverrides = MutableStateFlow<Overrides>(emptyMap())

    private val _overrides = MutableStateFlow<Overrides>(emptyMap())
    val overrides: StateFlow<Overrides> = _overrides.asStateFlow()

    private val _settings = MutableStateFlow(buildSettings(emptyMap(), defaults))
    override val settings: StateFlow<List<Setting>> = _settings.asStateFlow()

    private val writeMutex = Mutex()
    private val toml = Toml { ignoreUnknownKeys = true }

    init {
        // 1. user overrides (absent/corrupt → empty)
        val userOverrides = readUserOverrides(userSettingsFile) ?: emptyMap()

        // 2. last effective config + network cache from state.toml
        val stateRuntime = readAndParse<RuntimeConfig>(stateFile)
        val networkOverrides = stateRuntime?.let { projectNetwork(it) } ?: emptyMap()

        // 3. derive effective
        val effective = derive(userOverrides + networkOverrides, defaults)

        // 4. refresh state.toml on boot (it's the persisted truth)
        writeFile(stateFile, toml.encodeToString(effective))

        _userOverrides.value = userOverrides
        _networkOverrides.value = networkOverrides
        commit(effective)
    }

    /**
     * Set (or clear, when [value] is null) a single user setting.
     * Returns null on success, otherwise an error message describing why it was rejected.
     */
    override suspend fun updateUser(id: String, value: ConfigValue?): UpdateResult = writeMutex.withLock {
        val field = FIELDS.firstOrNull { it.id == id }
            ?: return@withLock UpdateResult.Failure("Unknown setting: $id")
        if (field.source != FieldSource.USER)
            return@withLock UpdateResult.Failure("Setting '$id' is not user-editable")

        val next = if (value == null) _userOverrides.value - id else _userOverrides.value + (id to value)
        refusalOf(id, _userOverrides.value + _networkOverrides.value, next + _networkOverrides.value, defaults)
            ?.let { return@withLock UpdateResult.Failure(it) }

        writeFile(userSettingsFile, tomlText(next))
        _userOverrides.value = next
        rederiveAndCommit()
        UpdateResult.Success
    }

    suspend fun applyNetwork(network: Overrides) = writeMutex.withLock {
        _networkOverrides.value = network.filterKeys { id ->
            FIELDS.any { it.id == id && it.source == FieldSource.NETWORK }
        }
        rederiveAndCommit()                                  // does NOT touch userSettings.toml
    }

    /** Reloads user overrides whenever [watcher] reports an edit to `userSettings.toml`. */
    fun start(watcher: ConfigFileWatcher, scope: CoroutineScope) {
        scope.launch {
            watcher.changes().collect { onUserSettingsFileChanged() }
        }
    }

    suspend fun onUserSettingsFileChanged() = writeMutex.withLock {
        val next = readUserOverrides(userSettingsFile) ?: return@withLock  // parse error → keep old
        if (next == _userOverrides.value) return@withLock                                          // self-trigger or no-op save
        _userOverrides.value = next
        rederiveAndCommit()
    }

    private fun rederiveAndCommit() {
        val effective = derive(_userOverrides.value + _networkOverrides.value, defaults)
        writeFile(stateFile, toml.encodeToString(effective))
        commit(effective)
    }

    private fun commit(effective: RuntimeConfig) {
        _overrides.value = _userOverrides.value + _networkOverrides.value
        _settings.value = buildSettings(_overrides.value, defaults)
        _tor.value = effective.tor
        _webRtc.value = effective.webRtc
        _crypto.value = effective.crypto
        _router.value = effective.router
        _orchestrator.value = effective.orchestrator
        val limits = MessageLimits.from(effective)
        _maxTextMessageBytes.value = limits.maxTextMessageBytes
        _maxMessageContentBytes.value = limits.maxContentBytes
        _cryptoLimits.value = limits.crypto
        _transportLimits.value = limits.transport
        _fileLimits.value = fileLimitsFor(limits.transport)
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

    private inline fun <reified T> readAndParse(file: Path): T? =
        readText(file)?.let { text ->
            try {
                toml.decodeFromString<T>(text)
            } catch (e: Exception) {
                logReadError(file, e)
                null
            }
        }

    private fun readUserOverrides(file: Path): Overrides? =
        readText(file)?.let { text ->
            try {
                overridesFrom(Toml.parseToTomlTable(text))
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

    private fun writeFile(file: Path, text: String) {
        val buffer = Buffer()
        buffer.writeString(text)
        SystemFileSystem.sink(file).use { sink ->
            sink.write(buffer, buffer.size)
            sink.flush()
        }
    }

    companion object {
        /** The user overrides as the grouped TOML text of the settings file, one table per field group. */
        fun tomlText(overrides: Overrides): String {
            val grouped: Map<String, Map<String, Any>> = FIELDS
                .filter { it.source == FieldSource.USER }
                .groupBy { it.group }
                .mapValues { (_, fields) ->
                    fields.mapNotNull { f -> overrides[f.id]?.let { f.id to f.toToml(it) } }.toMap()
                }
            return Toml.encodeToString(TomlTable.serializer(), TomlTable(grouped))
        }

        /** The user overrides a parsed settings file holds; absent keys are left out. */
        fun overridesFrom(table: TomlTable): Overrides = buildMap {
            for (field in FIELDS.filter { it.source == FieldSource.USER }) {
                val literal = table.getTableOrNull(field.group)?.getLiteralOrNull(field.id) ?: continue
                put(field.id, field.fromToml(literal))
            }
        }
    }
}
