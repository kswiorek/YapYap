package org.yapyap.wiring

import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory
import net.peanuuutz.tomlkt.Toml
import org.yapyap.config.ConfigValue
import org.yapyap.config.ToggleSetting
import org.yapyap.config.UpdateResult
import org.yapyap.logging.AppLog
import org.yapyap.logging.AppLogger
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.NoopAppLogger
import org.yapyap.orchestrator.push.PushGatewaySettings
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.envelopes.FcmClientConfig
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

class SettingsTest {

    private fun userNumberField(): NumberField =
        FIELDS.filterIsInstance<NumberField>().first { it.source == FieldSource.USER }

    private fun networkPeriodField(): PeriodField =
        FIELDS.filterIsInstance<PeriodField>().first { it.source == FieldSource.NETWORK }

    private fun defaultNumber(field: NumberField): Long =
        (field.read(RuntimeConfig()) as ConfigValue.Number).value

    @Test
    fun overrides_roundTripThroughGroupedToml() {
        val numberField = userNumberField()
        // The settings file also holds the user's values of network fields (docs/updates.md §1.5).
        val periodField = FIELDS.filterIsInstance<PeriodField>().first { it.source == FieldSource.NETWORK }
        val overrides: Overrides = mapOf(
            numberField.id to ConfigValue.Number(4096L),
            periodField.id to ConfigValue.Period(60.seconds),
        )
        val text = ConfigStore.tomlText(overrides)

        val tables = listOf(numberField.group, periodField.group)
        assertTrue(tables.all { "[$it]" in text }, "expected tables $tables, got:\n$text")
        assertTrue("[numbers]" !in text, "unexpected type-partition, got:\n$text")

        assertEquals(overrides, ConfigStore.overridesFrom(Toml.parseToTomlTable(text)))
    }

    @Test
    fun derive_appliesUserOverride() {
        val field = userNumberField()
        val newValue = defaultNumber(field) + 1
        val runtime = derive(mapOf(field.id to ConfigValue.Number(newValue)), RuntimeConfig())
        assertEquals(newValue, (field.read(runtime) as ConfigValue.Number).value)
    }

    @Test
    fun everyUserNumberSetting_roundTripsAndReachesTheConfig() {
        for (field in FIELDS.filterIsInstance<NumberField>().filter { it.source == FieldSource.USER }) {
            val newValue = defaultNumber(field) + 1
            val overrides: Overrides = mapOf(field.id to ConfigValue.Number(newValue))
            assertEquals(
                overrides,
                ConfigStore.overridesFrom(Toml.parseToTomlTable(ConfigStore.tomlText(overrides))),
                field.id
            )
            assertEquals(ConfigValue.Number(newValue), field.read(derive(overrides, RuntimeConfig())), field.id)
        }
    }

    @Test
    fun networkSmallFileLimit_reachesTheRouterConfig() {
        val field = FIELDS.filterIsInstance<NumberField>().single { it.id == "smallFileMaxBytes" }
        assertEquals(FieldSource.NETWORK, field.source, "the small/large boundary is a network value")
        assertEquals("Files", field.group)
        val newValue = 4L * 1024 * 1024
        val overrides: Overrides = mapOf(field.id to ConfigValue.Number(newValue))
        assertEquals(ConfigValue.Number(newValue), field.read(derive(overrides, RuntimeConfig())))
        assertEquals(newValue, derive(overrides, RuntimeConfig()).router.smallFileMaxBytes)
    }

    @Test
    fun write_rejectsInvalidValue() {
        val field = userNumberField()
        assertIs<WriteResult.Invalid>(field.write(RuntimeConfig(), ConfigValue.Period(1.seconds)))
    }

    @Test
    fun iceServerSettings_credentialTheWireWouldRefuse_isRefused() {
        val urls = FIELDS.first { it.id == "iceServerUrls" }
        val credential = FIELDS.first { it.id == "iceServerCredential" }
        val withServer = assertIs<WriteResult.Ok>(urls.write(RuntimeConfig(), ConfigValue.Text("turn:relay.example:3478"))).cfg

        assertIs<WriteResult.Invalid>(credential.write(withServer, ConfigValue.Text("x".repeat(300))))
        assertIs<WriteResult.Ok>(credential.write(withServer, ConfigValue.Text("secret")))
        assertIs<WriteResult.Invalid>(urls.write(RuntimeConfig(), ConfigValue.Text("http://relay.example")))
    }

    @Test
    fun pushGatewaySettings_ofAWrittenFile_makeTheGatewayOnceAllAreSet() {
        val key = """{"type": "service_account", "private_key": "-----BEGIN-----\\nabc\\n"}"""
        val file = """
            [PushGateway]
            fcmProjectId = "my-project"
            fcmApplicationId = "1:42:android:abc"
            fcmApiKey = "AIza-public"
            fcmSenderId = "42"
        """.trimIndent()

        val incomplete = derive(ConfigStore.overridesFrom(Toml.parseToTomlTable(file)), RuntimeConfig())
        assertEquals(PushGatewaySettings.Incomplete, incomplete.orchestrator.pushGateway)

        // A key file pasted as it is, between TOML's literal quotes.
        val whole = "$file\nfcmServiceAccount = \'\'\'\n$key\n\'\'\'"
        val complete = derive(ConfigStore.overridesFrom(Toml.parseToTomlTable(whole)), RuntimeConfig())
        assertEquals(
            PushGatewaySettings.Fcm(FcmClientConfig("my-project", "1:42:android:abc", "AIza-public", "42"), key),
            complete.orchestrator.pushGateway,
        )
        assertEquals(PushGatewaySettings.None, RuntimeConfig().orchestrator.pushGateway)
    }

    @Test
    fun derive_refusedSecret_isNotLogged() {
        val logged = mutableListOf<String>()
        AppLog.init(object : AppLogger by NoopAppLogger {
            override fun warn(component: LogComponent, event: LogEvent, message: String, fields: Map<String, Any?>) {
                logged += "$message $fields"
            }
        })
        try {
            val credential = "x".repeat(300)
            val overrides: Overrides = mapOf(
                "iceServerUrls" to ConfigValue.Text("turn:relay.example:3478"),
                "iceServerUsername" to ConfigValue.Text("user"),
                "iceServerCredential" to ConfigValue.Text(credential),
            )
            assertEquals("", derive(overrides, RuntimeConfig()).orchestrator.iceServerCredential)

            assertEquals(1, logged.size)
            assertFalse(credential in logged.single())
        } finally {
            AppLog.reset()
        }
    }

    @Test
    fun choiceSettings_everyOption_survivesTheFile_andNothingElseIsTaken() {
        val fields = FIELDS.filterIsInstance<ChoiceField>()
        assertTrue(fields.isNotEmpty())
        for (field in fields) {
            for (option in field.titles.keys) {
                val overrides: Overrides = mapOf(field.id to ConfigValue.Choice(option))
                assertEquals(overrides, ConfigStore.overridesFrom(Toml.parseToTomlTable(ConfigStore.tomlText(overrides))))
                assertEquals(ConfigValue.Choice(option), field.read(derive(overrides, RuntimeConfig())))
            }
            assertIs<WriteResult.Invalid>(field.write(RuntimeConfig(), ConfigValue.Choice("sometimes")))
        }
    }

    @Test
    fun wholeNumberSettings_refuseWhatTheirConfigCannotHold() {
        for (id in listOf("fastRetryBudget", "maxRelays")) {
            val field = FIELDS.first { it.id == id }
            assertIs<WriteResult.Invalid>(field.write(RuntimeConfig(), ConfigValue.Number(4_294_967_297)), id)
        }
    }

    @Test
    fun configStore_persistsAndReloadsOverrides() = runBlocking {
        val dir = Path(SystemTemporaryDirectory, "yapyap-config-${Uuid.random()}")
        SystemFileSystem.createDirectories(dir)
        try {
            val store = ConfigStore(Path(dir, "userSettings.toml"), Path(dir, "state.toml"), RuntimeConfig())

            val userField = userNumberField()
            val networkField = networkPeriodField()

            assertEquals(UpdateResult.Success, store.updateUser(userField.id, ConfigValue.Number(4096L)))
            assertEquals(ConfigValue.Number(4096L), store.overrides.value[userField.id])

            store.applyNetwork(mapOf(networkField.id to ConfigValue.Period(999.seconds)))
            assertEquals(ConfigValue.Period(999.seconds), store.overrides.value[networkField.id])

            // Reject invalid (type mismatch) + non-editable updates.
            assertTrue(store.updateUser(userField.id, ConfigValue.Period(1.seconds)) is UpdateResult.Failure)
            assertTrue(store.updateUser(networkField.id, ConfigValue.Number(1L)) is UpdateResult.Failure)

            // A fresh store reloads the same effective overrides from the files.
            val reloaded = ConfigStore(Path(dir, "userSettings.toml"), Path(dir, "state.toml"), RuntimeConfig())
            assertEquals(ConfigValue.Number(4096L), reloaded.overrides.value[userField.id])
            assertEquals(ConfigValue.Period(999.seconds), reloaded.overrides.value[networkField.id])
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun configStore_unreadableFileAtStart_saysSoUntilItIsMended() = runBlocking {
        val dir = Path(SystemTemporaryDirectory, "yapyap-config-${Uuid.random()}")
        SystemFileSystem.createDirectories(dir)
        try {
            val file = Path(dir, "userSettings.toml")
            assertTrue(ConfigStore(file, Path(dir, "state.toml"), RuntimeConfig()).userSettingsRead.value)

            File(file.toString()).writeText("[PushGateway\nfcmProjectId = \"p\"")
            val store = ConfigStore(file, Path(dir, "state.toml"), RuntimeConfig())
            assertFalse(store.userSettingsRead.value)

            File(file.toString()).writeText("")
            store.onUserSettingsFileChanged()
            assertTrue(store.userSettingsRead.value)
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun relayForOthers_offOnPhones_onElsewhere() {
        for (type in DeviceType.entries) {
            val phone = type == DeviceType.ANDROID || type == DeviceType.APPLE
            assertEquals(!phone, runtimeDefaultsFor(type).router.relayForOthers, type.name)
        }
    }

    @Test
    fun configStore_onAPhone_relayingIsOffUntilTheUserTurnsItOn() = runBlocking {
        val dir = Path(SystemTemporaryDirectory, "yapyap-config-${Uuid.random()}")
        SystemFileSystem.createDirectories(dir)
        try {
            val phoneDefaults = runtimeDefaultsFor(DeviceType.ANDROID)
            val store = ConfigStore(Path(dir, "userSettings.toml"), Path(dir, "state.toml"), phoneDefaults)
            assertFalse(store.routerConfig.value.relayForOthers)
            val shown = store.settings.value.single { it.id == "relayForOthers" }
            assertEquals(false, (shown as ToggleSetting).value, "the setting shows the phone's default")

            assertEquals(UpdateResult.Success, store.updateUser("relayForOthers", ConfigValue.Toggle(true)))
            assertTrue(store.routerConfig.value.relayForOthers)

            val reloaded = ConfigStore(Path(dir, "userSettings.toml"), Path(dir, "state.toml"), phoneDefaults)
            assertTrue(reloaded.routerConfig.value.relayForOthers, "the choice survives a restart")
        } finally {
            deleteRecursively(dir)
        }
    }

    private fun deleteRecursively(path: Path) {
        if (SystemFileSystem.metadataOrNull(path)?.isDirectory == true) {
            SystemFileSystem.list(path).forEach { deleteRecursively(it) }
        }
        SystemFileSystem.delete(path, mustExist = false)
    }
}