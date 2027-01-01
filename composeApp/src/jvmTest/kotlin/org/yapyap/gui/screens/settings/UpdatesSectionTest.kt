package org.yapyap.gui.screens.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import org.yapyap.config.AvailableUpdate
import org.yapyap.config.ConfigValue
import org.yapyap.config.NetworkPolicyStatus
import org.yapyap.config.ReleaseAsset
import org.yapyap.config.Setting
import org.yapyap.config.SettingGroups
import org.yapyap.config.ToggleSetting
import org.yapyap.config.UpdateCheck
import org.yapyap.config.UpdateResult
import org.yapyap.gui.TestScene
import org.yapyap.gui.session.AppUpdater
import org.yapyap.gui.session.PackageUpdates
import org.yapyap.gui.session.UpdateMethod
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.state.FakeOrchestratorRuntime
import org.yapyap.gui.state.UpdateController
import org.yapyap.gui.state.awaitSignal
import org.yapyap.orchestrator.NodeMode
import org.yapyap.orchestrator.runtime.config.ConfigService
import org.yapyap.wiring.OrchestratorFactory
import kotlin.test.Test
import kotlin.test.assertEquals

private const val WIDTH = 600
private val CHECK = Offset(540f, 117f)
private val SWITCH = Offset(564f, 178f)
private val SET_UP = Offset(552f, 247f)

/** The check for updates, beta versions and the system's updates, in a scene as wide as [WIDTH]. */
class UpdatesSectionTest {
    /** What happened, in order: a look at whether the system updates the app, what it was asked, and what the setting became. */
    private val happened = Channel<String>(Channel.UNLIMITED)

    private val config = object : ConfigService {
        override val settings = MutableStateFlow<List<Setting>>(listOf(beta(false)))
        override val networkPolicy = MutableStateFlow(NetworkPolicyStatus(null, null, null))
        override suspend fun update(id: String, value: ConfigValue?): UpdateResult {
            val on = (value as ConfigValue.Toggle).value
            settings.value = listOf(beta(on))
            happened.send("setting $on")
            return UpdateResult.Success
        }
    }

    private fun beta(on: Boolean) =
        ToggleSetting("beta", "Get beta versions", "What it does", SettingGroups.UPDATES, editable = true, setByNetwork = false, on)

    /** [password] is whether the user gives it. */
    private inner class FakePackages(var isThere: Boolean, val password: Boolean) : PackageUpdates {
        override suspend fun isSetUp(): Boolean {
            happened.send("looked")
            return isThere
        }

        override suspend fun update(beta: Boolean): Boolean = error("not asked for here")
        override suspend fun setUp(beta: Boolean): Boolean {
            if (password) isThere = true
            happened.send("system $beta")
            return password
        }
    }

    private suspend fun TestScope.clicking(at: Offset, packages: PackageUpdates?, check: suspend () -> Unit) {
        val updater = object : AppUpdater {
            override val method = if (packages != null) UpdateMethod.PACKAGE_MANAGER_PROMPT else UpdateMethod.INSTALLER
            override val packages = packages
            override suspend fun installedOverRunning(): String? = null
            override fun restart() = Unit
            override suspend fun install(asset: ReleaseAsset, onProgress: (Int) -> Unit) = true
        }
        val directory = Path("unused-updates-section-test")
        val session = YapSession(
            OrchestratorFactory(directory, NodeMode.FULL_CLIENT), directory, updater = updater, readPrefs = { null }, writePrefs = {},
        )
        val runtime = FakeOrchestratorRuntime(config = config)
        val updates = UpdateController(
            backgroundScope, released, updater, MutableStateFlow(false), betaVersions = { false },
            checkForUpdates = {
                happened.send("checked")
                released.value = AvailableUpdate("9.9.9", "https://example.org", ReleaseAsset("https://example.org/a", "ab"))
                UpdateCheck.NEWER_RELEASE
            },
        ) {}
        TestScene(this, WIDTH, 320) {
            val settings by config.settings.collectAsState()
            Column(Modifier.padding(16.dp)) { UpdatesSection(session, runtime, settings, updates) }
        }.use { scene ->
            scene.settle(10)
            for (type in listOf(PointerEventType.Move, PointerEventType.Press, PointerEventType.Release)) {
                scene.scene.sendPointerEvent(type, at)
                scene.settle()
            }
            check()
        }
        session.scope.cancel()
    }

    /** The release that a check finds. */
    private val released = MutableStateFlow<AvailableUpdate?>(null)

    private suspend fun next(): String = awaitSignal { happened.receive() }

    @Test
    fun checkNow_looksForAVersion_andTellsOfIt() = runTest {
        clicking(CHECK, packages = null) { assertEquals("checked", next()) }
    }

    @Test
    fun switch_withoutTheSystem_changesTheSettingOnly() = runTest {
        clicking(SWITCH, packages = null) { assertEquals("setting true", next()) }
    }

    @Test
    fun switch_whereTheSystemUpdates_changesItsRepositoryFirst() = runTest {
        clicking(SWITCH, FakePackages(isThere = true, password = true)) {
            assertEquals(listOf("looked", "system true", "setting true", "looked"), List(4) { next() })
        }
    }

    @Test
    fun switch_withoutThePassword_changesNothing() = runTest {
        clicking(SWITCH, FakePackages(isThere = true, password = false)) {
            assertEquals(listOf("looked", "system true", "looked"), List(3) { next() })
        }
    }

    @Test
    fun setUp_keepsTheChannel() = runTest {
        clicking(SET_UP, FakePackages(isThere = false, password = true)) {
            assertEquals(listOf("looked", "system false", "looked"), List(3) { next() })
        }
        assertEquals(listOf<Setting>(beta(false)), config.settings.value)
    }
}
