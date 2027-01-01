@file:OptIn(InternalComposeUiApi::class)

package org.yapyap.gui.screens.settings

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.PlatformContext
import io.ktor.client.engine.mock.MockEngine
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import org.jetbrains.skia.Bitmap
import org.yapyap.config.ConfigValue
import org.yapyap.config.NetworkPolicyStatus
import org.yapyap.config.Setting
import org.yapyap.config.ToggleSetting
import org.yapyap.config.UpdateResult
import org.yapyap.gui.TestScene
import org.yapyap.gui.capabilities.Capabilities
import org.yapyap.gui.capabilities.LocalCapabilities
import org.yapyap.gui.components.LocalWidthClass
import org.yapyap.gui.components.WidthClass
import org.yapyap.gui.embeds.EmbedPreviews
import org.yapyap.gui.embeds.LocalEmbedPreviews
import org.yapyap.gui.embeds.embedHttpClient
import org.yapyap.gui.media.LocalYapImageLoader
import org.yapyap.gui.prefs.VoiceDetection
import org.yapyap.gui.session.AppUpdater
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.state.AccountSettingsController
import org.yapyap.gui.state.UpdateController
import org.yapyap.gui.state.FakeAccountSettingsService
import org.yapyap.gui.state.FakeAdminService
import org.yapyap.gui.state.FakeIdentityService
import org.yapyap.gui.state.FakeOrchestratorRuntime
import org.yapyap.gui.state.RecordingMedia
import org.yapyap.orchestrator.NodeMode
import org.yapyap.orchestrator.runtime.config.ConfigService
import org.yapyap.wiring.OrchestratorFactory
import java.awt.Canvas
import java.awt.event.KeyEvent as AwtKeyEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The settings window with a search typed into it. The Voice section asks for the microphone as soon as it shows. */
class SettingsSearchTest {
    private val media = RecordingMedia()

    /** Backend settings enough to make the Advanced section scroll. */
    private val config = object : ConfigService {
        override val settings = MutableStateFlow<List<Setting>>(
            (1..30).map {
                ToggleSetting("s$it", "Backend option $it", "What it does", "Tuning", editable = true, setByNetwork = false, it % 2 == 0)
            },
        )
        override val networkPolicy = MutableStateFlow(NetworkPolicyStatus(null, null, null))
        override suspend fun update(id: String, value: ConfigValue?): UpdateResult = error("not changed here")
    }

    private inner class Settings(test: TestScope, width: Int) : AutoCloseable {
        private val directory = Path("unused-settings-search-test")
        private val session = YapSession(
            OrchestratorFactory(directory, NodeMode.FULL_CLIENT), directory, readPrefs = { null }, writePrefs = {},
        ).also { session ->
            session.prefsController.update { it.copy(voice = it.voice.copy(voiceDetection = VoiceDetection.LOUDNESS)) }
        }
        private val previews = EmbedPreviews(embedHttpClient(MockEngine { error("no link is shown") }), directory)
        private val runtime = FakeOrchestratorRuntime(
            identity = FakeIdentityService(), config = config, admin = FakeAdminService(), media = media,
        )
        private val accountSettings = AccountSettingsController(test.backgroundScope, FakeAccountSettingsService()) { _, _ -> }
        private val updates = UpdateController(
            test.backgroundScope, MutableStateFlow(null), AppUpdater.None, MutableStateFlow(false),
            betaVersions = { false }, checkForUpdates = { error("not asked for here") },
        ) {}
        val scene = TestScene(test, width, HEIGHT) {
            CompositionLocalProvider(
                LocalWidthClass provides WidthClass.of(width.dp),
                LocalCapabilities provides Capabilities(hostsServices = false),
                LocalYapImageLoader provides ImageLoader(PlatformContext.INSTANCE),
                LocalEmbedPreviews provides previews,
            ) {
                SettingsModal(session, runtime, accountSettings, updates, onClose = {}, onOpenMessage = { _, _ -> })
            }
        }

        fun click(at: Offset) {
            for (type in listOf(PointerEventType.Move, PointerEventType.Press, PointerEventType.Release)) {
                scene.scene.sendPointerEvent(type, at)
                scene.settle()
            }
        }

        fun type(text: String) = text.forEach { char ->
            val typed = AwtKeyEvent(Canvas(), AwtKeyEvent.KEY_TYPED, 0, 0, AwtKeyEvent.VK_UNDEFINED, char)
            scene.scene.sendKeyEvent(KeyEvent(Key.Unknown, KeyEventType.Unknown, char.code, nativeEvent = typed))
            scene.settle(2)
        }

        /** The colours down the window at [x], one for each row of pixels. */
        fun column(x: Int): List<Int> {
            scene.settle(10)
            val picture = Bitmap.makeFromImage(scene.render())
            return (0 until HEIGHT).map { y -> picture.getColor(x, y) }
        }

        override fun close() {
            scene.close()
            session.scope.cancel()
        }
    }

    /** Opens the 25th backend setting by a click on [text], the stem of its first letter, and checks that it stays there. */
    private fun TestScope.openFarRow(width: Int, field: Offset, text: Offset) = Settings(this, width).use { settings ->
        /** Where the letter is, down the window, and the colour behind it. */
        fun letter(): Pair<List<Int>, Int> {
            val around = text.y.toInt() - 12..text.y.toInt() + 12
            val stem = settings.column(text.x.toInt())
            val behind = settings.column(text.x.toInt() - 2)
            return around.filter { stem[it] != behind[it] } to behind[text.y.toInt()]
        }
        settings.click(field)
        settings.type("option 25")
        val (found, background) = letter()
        assertTrue(found.isNotEmpty(), "no row is there to click")

        settings.click(text)

        val (opened, highlight) = letter()
        assertEquals(found, opened)
        assertNotEquals(background, highlight, "the row is not highlighted")
    }

    @Test
    fun click_rowFarDownItsSection_opensItAtTheSameHeight() = runTest {
        openFarRow(WIDE, WIDE_FIELD, Offset(318f, 186f))
    }

    @Test
    fun click_onAPhone_opensItAtTheSameHeight() = runTest {
        openFarRow(PHONE, PHONE_FIELD, Offset(25f, 219f))
    }

    @Test
    fun back_onAPhone_showsTheSearchAgain() = runTest {
        Settings(this, PHONE).use { settings ->
            settings.click(PHONE_FIELD)
            settings.type("option 25")
            settings.click(Offset(25f, 219f))
            val opened = settings.column(40)
            settings.click(Offset(28f, 33f))
            val back = settings.column(40)
            assertNotEquals(opened, back)
            settings.click(Offset(25f, 219f))
            assertEquals(opened, settings.column(40), "the search was not there to click again")
        }
    }

    @Test
    fun search_microphoneRows_openItOnlyOnTheirPage() = runTest {
        Settings(this, WIDE).use { settings ->
            settings.click(WIDE_FIELD)
            settings.type("mic test")
            assertEquals(0, media.micTests)
            settings.click(Offset(330f, 186f))
            assertEquals(1, media.micTests)
        }
    }

    @Test
    fun search_nothingFound_leavesNoPartOfASection() = runTest {
        Settings(this, WIDE).use { settings ->
            settings.click(WIDE_FIELD)
            settings.type("qqq")
            for (x in listOf(320, 400, 1120)) {
                assertEquals(1, settings.column(x).subList(160, 740).distinct().size, "something is drawn at $x")
            }
        }
    }

    @Test
    fun search_version_findsItWhereAStoreUpdatesTheApp() = runTest {
        Settings(this, WIDE).use { settings ->
            settings.click(WIDE_FIELD)
            settings.type("version")
            assertNotEquals(1, settings.column(320).subList(160, 740).distinct().size, "nothing was found")
        }
    }

    private companion object {
        const val WIDE = 1200
        const val PHONE = 400
        const val HEIGHT = 800
        val WIDE_FIELD = Offset(160f, 135f)
        val PHONE_FIELD = Offset(160f, 100f)
    }
}
