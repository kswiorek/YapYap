package org.yapyap.gui.state

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.config.AvailableUpdate
import org.yapyap.config.ReleaseAsset
import org.yapyap.config.UpdateCheck
import org.yapyap.gui.session.AppUpdater
import org.yapyap.gui.session.PackageUpdates
import org.yapyap.gui.session.UpdateMethod
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.minutes

class UpdateControllerTest {
    private val update = AvailableUpdate("0.4.0", "https://example.org/v0.4.0", ReleaseAsset("https://example.org/a", "ab"))

    private class FakeUpdater(override val method: UpdateMethod, override val packages: PackageUpdates? = null) : AppUpdater {
        var onDisk: String? = null
        var failInstall = false
        var refuseInstall = false
        override suspend fun installedOverRunning(): String? = onDisk
        override fun restart() = Unit
        override suspend fun install(asset: ReleaseAsset, onProgress: (Int) -> Unit): Boolean {
            onProgress(40)
            if (failInstall) error("HTTP 404")
            return !refuseInstall
        }
    }

    /** A package manager whose password dialog waits for [answer]. */
    private class FakePackages : PackageUpdates {
        val answer = CompletableDeferred<Boolean>()
        var askedForBeta: Boolean? = null
        override suspend fun isSetUp(): Boolean = true
        override suspend fun setUp(beta: Boolean): Boolean = error("not asked for")
        override suspend fun update(beta: Boolean): Boolean {
            askedForBeta = beta
            return answer.await()
        }
    }

    private class Harness(scope: TestScope, updater: AppUpdater) {
        val updates = MutableStateFlow<AvailableUpdate?>(null)
        val focused = MutableStateFlow(false)
        var failures = 0
        var checkResult = CompletableDeferred<UpdateCheck>()
        val controller = UpdateController(
            scope.backgroundScope, updates, updater, focused, betaVersions = { true }, checkForUpdates = { checkResult.await() },
        ) { failures++ }.also { it.start() }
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
    fun check_findsADismissedVersionAgain() = runTest {
        val harness = Harness(this, FakeUpdater(UpdateMethod.DOWNLOAD))
        harness.updates.value = update
        runCurrent()
        harness.controller.dismiss()
        harness.controller.check()
        runCurrent()
        assertEquals(CheckProgress.CHECKING, harness.controller.checking.value)
        assertNull(harness.controller.notice.value)

        harness.checkResult.complete(UpdateCheck.NEWER_RELEASE)
        runCurrent()
        assertEquals(CheckProgress.NEWER_RELEASE, harness.controller.checking.value)
        assertEquals(UpdateNotice.Available(update, UpdateMethod.DOWNLOAD), harness.controller.notice.value)
    }

    @Test
    fun check_saysWhenItIsTheNewest_orFailed_andCanBeAskedAgain() = runTest {
        val harness = Harness(this, FakeUpdater(UpdateMethod.DOWNLOAD))
        harness.controller.check()
        harness.checkResult.completeExceptionally(IllegalStateException("no answer"))
        runCurrent()
        assertEquals(CheckProgress.FAILED, harness.controller.checking.value)

        harness.checkResult = CompletableDeferred(UpdateCheck.UP_TO_DATE)
        harness.controller.check()
        runCurrent()
        assertEquals(CheckProgress.UP_TO_DATE, harness.controller.checking.value)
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
    fun packageManager_installsTheChannelsVersion_andOffersTheRestart() = runTest {
        val packages = FakePackages()
        val updater = FakeUpdater(UpdateMethod.PACKAGE_MANAGER_PROMPT, packages)
        val harness = Harness(this, updater)
        harness.updates.value = update
        runCurrent()
        harness.controller.install(update)
        runCurrent()
        assertEquals(UpdateNotice.Installing("0.4.0"), harness.controller.notice.value)
        assertEquals(true, packages.askedForBeta)

        updater.onDisk = "0.4.0"
        packages.answer.complete(true)
        runCurrent()
        assertEquals(UpdateNotice.RestartReady("0.4.0"), harness.controller.notice.value)
        assertEquals(0, harness.failures)
    }

    @Test
    fun packageManager_withoutThePassword_bringsTheOfferBackSilently() = runTest {
        val packages = FakePackages()
        val harness = Harness(this, FakeUpdater(UpdateMethod.PACKAGE_MANAGER_PROMPT, packages))
        harness.updates.value = update
        runCurrent()
        harness.controller.install(update)
        packages.answer.complete(false)
        runCurrent()
        assertEquals(UpdateNotice.Available(update, UpdateMethod.PACKAGE_MANAGER_PROMPT), harness.controller.notice.value)
        assertEquals(0, harness.failures)
    }

    @Test
    fun packageManager_thatInstalledNothing_isAFailure() = runTest {
        val packages = FakePackages().apply { answer.complete(true) }
        val harness = Harness(this, FakeUpdater(UpdateMethod.PACKAGE_MANAGER_PROMPT, packages))
        harness.updates.value = update
        runCurrent()
        harness.controller.install(update)
        runCurrent()
        assertEquals(1, harness.failures)
        assertEquals(UpdateNotice.Available(update, UpdateMethod.PACKAGE_MANAGER_PROMPT), harness.controller.notice.value)
    }

    @Test
    fun refusedInstall_bringsTheOfferBackSilently() = runTest {
        val harness = Harness(this, FakeUpdater(UpdateMethod.INSTALLER).apply { refuseInstall = true })
        harness.updates.value = update
        runCurrent()
        harness.controller.install(update)
        runCurrent()
        assertEquals(0, harness.failures)
        assertEquals(UpdateNotice.Available(update, UpdateMethod.INSTALLER), harness.controller.notice.value)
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
