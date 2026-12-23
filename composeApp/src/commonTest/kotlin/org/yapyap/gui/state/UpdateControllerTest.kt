package org.yapyap.gui.state

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.config.AvailableUpdate
import org.yapyap.config.ReleaseAsset
import org.yapyap.gui.session.AppUpdater
import org.yapyap.gui.session.UpdateMethod
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.minutes

@OptIn(ExperimentalCoroutinesApi::class)
class UpdateControllerTest {
    private val update = AvailableUpdate("0.4.0", "https://example.org/v0.4.0", ReleaseAsset("https://example.org/a", "ab"))

    private class FakeUpdater(override val method: UpdateMethod) : AppUpdater {
        var onDisk: String? = null
        var failInstall = false
        override suspend fun installedOverRunning(): String? = onDisk
        override fun restart() = Unit
        override suspend fun install(asset: ReleaseAsset, onProgress: (Int) -> Unit) {
            onProgress(40)
            if (failInstall) error("HTTP 404")
        }
    }

    private class Harness(scope: TestScope, updater: AppUpdater) {
        val updates = MutableStateFlow<AvailableUpdate?>(null)
        val focused = MutableStateFlow(false)
        var failures = 0
        val controller = UpdateController(scope.backgroundScope, updates, updater, focused) { failures++ }.also { it.start() }
    }

    @Test
    fun release_isAnnouncedWithTheInstallsMethod_untilDismissed() = runTest {
        val harness = Harness(this, FakeUpdater(UpdateMethod.DOWNLOAD))
        harness.updates.value = update
        runCurrent()
        assertEquals(UpdateNotice.Available(update, UpdateMethod.DOWNLOAD), harness.controller.notice.value)

        harness.controller.dismiss()
        runCurrent()
        assertNull(harness.controller.notice.value)

        val next = update.copy(version = "0.5.0")
        harness.updates.value = next
        runCurrent()
        assertEquals(UpdateNotice.Available(next, UpdateMethod.DOWNLOAD), harness.controller.notice.value)
    }

    @Test
    fun release_onADevelopmentRun_isNotAnnounced() = runTest {
        val harness = Harness(this, AppUpdater.None)
        harness.updates.value = update
        runCurrent()
        assertNull(harness.controller.notice.value)
    }

    @Test
    fun replacedFiles_offerARestart_overTheReleaseNotice() = runTest {
        val updater = FakeUpdater(UpdateMethod.PACKAGE_MANAGER)
        val harness = Harness(this, updater)
        harness.updates.value = update
        runCurrent()
        updater.onDisk = "0.4.0"

        harness.focused.value = true
        runCurrent()
        assertEquals(UpdateNotice.RestartReady("0.4.0"), harness.controller.notice.value)
    }

    @Test
    fun replacedFiles_areNoticedWithoutFocusToo() = runTest {
        val updater = FakeUpdater(UpdateMethod.PACKAGE_MANAGER)
        val harness = Harness(this, updater)
        runCurrent()
        updater.onDisk = "0.4.0"
        advanceTimeBy(6.minutes)
        assertEquals(UpdateNotice.RestartReady("0.4.0"), harness.controller.notice.value)
    }

    @Test
    fun install_showsProgress() = runTest {
        val updater = FakeUpdater(UpdateMethod.INSTALLER)
        val harness = Harness(this, updater)
        harness.updates.value = update
        runCurrent()
        harness.controller.install(update)
        runCurrent()
        assertEquals(UpdateNotice.Downloading("0.4.0", 40), harness.controller.notice.value)
        assertEquals(0, harness.failures)
    }

    @Test
    fun failedInstall_bringsTheOfferBack() = runTest {
        val updater = FakeUpdater(UpdateMethod.INSTALLER).apply { failInstall = true }
        val harness = Harness(this, updater)
        harness.updates.value = update
        runCurrent()
        harness.controller.install(update)
        runCurrent()
        assertEquals(1, harness.failures)
        assertEquals(UpdateNotice.Available(update, UpdateMethod.INSTALLER), harness.controller.notice.value)
    }
}
