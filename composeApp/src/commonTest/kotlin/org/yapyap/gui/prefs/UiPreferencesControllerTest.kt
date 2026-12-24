package org.yapyap.gui.prefs

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.milliseconds

@OptIn(ExperimentalCoroutinesApi::class)
class UiPreferencesControllerTest {
    private val writes = mutableListOf<String>()
    private var writeFailure: Exception? = null
    private var errorReports = 0

    private fun TestScope.controller(stored: String? = null) = UiPreferencesController(
        scope = backgroundScope,
        readFile = { stored },
        writeFile = { text -> writeFailure?.let { throw it }; writes += text },
        onWriteError = { errorReports++ },
        debounce = 250.milliseconds,
    )

    private fun UiPreferencesController.setZoom(zoom: Int) =
        update { it.copy(appearance = it.appearance.copy(uiZoom = zoom)) }

    @Test
    fun update_burst_writesOnceAfterDebounce() = runTest {
        val controller = controller()
        controller.setZoom(110)
        advanceTimeBy(200.milliseconds)
        controller.setZoom(120)
        advanceTimeBy(249.milliseconds)
        assertEquals(0, writes.size)
        advanceTimeBy(2.milliseconds)
        assertEquals(1, writes.size)
        assertEquals(120, UiPreferences.decode(writes.single()).appearance.uiZoom)
    }

    @Test
    fun flush_writesImmediatelyAndCancelsPendingWrite() = runTest {
        val controller = controller()
        controller.setZoom(130)
        controller.flush()
        advanceTimeBy(1000.milliseconds)
        assertEquals(1, writes.size)
    }

    @Test
    fun update_publishesNewStateBeforeTheWrite() = runTest {
        val controller = controller()
        controller.setZoom(140)
        assertEquals(140, controller.prefs.value.appearance.uiZoom)
    }

    @Test
    fun init_oldFileWithStringThemeAndRemovedFields_decodes() = runTest {
        val controller = controller("""{"appearance":{"theme":"light","messageDisplay":"compact","saturation":90}}""")
        assertEquals(ThemeMode.LIGHT, controller.prefs.value.appearance.theme)
        assertEquals(MessageDisplay.COMPACT, controller.prefs.value.appearance.messageDisplay)
    }

    @Test
    fun init_noFile_takesThePushBackgroundMode() = runTest {
        assertEquals(BackgroundMode.PUSH, controller().prefs.value.notifications.background)
    }

    @Test
    fun init_fileSavedBeforePush_keepsItsBackgroundMode() = runTest {
        // Every file written since the background mode came holds it, the default included.
        val controller = controller("""{"notifications":{"sound":true,"background":"always_on"}}""")
        assertEquals(BackgroundMode.ALWAYS_ON, controller.prefs.value.notifications.background)
    }

    @Test
    fun write_failingRepeatedly_reportsOnce() = runTest {
        writeFailure = IllegalStateException("disk full")
        val controller = controller()
        controller.setZoom(110)
        advanceTimeBy(300.milliseconds)
        controller.setZoom(120)
        advanceTimeBy(300.milliseconds)
        controller.flush()
        assertEquals(1, errorReports)
    }

    @Test
    fun write_failingAgainAfterSuccess_reportsAgain() = runTest {
        val controller = controller()
        writeFailure = IllegalStateException("disk full")
        controller.flush()
        writeFailure = null
        controller.flush()
        writeFailure = IllegalStateException("disk full")
        controller.flush()
        assertEquals(2, errorReports)
        assertFalse(writes.isEmpty())
    }
}
