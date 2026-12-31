package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.yapyap.config.AvailableUpdate
import org.yapyap.config.UpdateCheck
import org.yapyap.gui.session.AppUpdater
import org.yapyap.gui.session.UpdateMethod
import org.yapyap.gui.session.runGuarded
import kotlin.time.Duration.Companion.minutes

/** How often a running app looks whether its files were replaced, besides each time its window gets focus. */
private val INSTALLED_CHECK_INTERVAL = 5.minutes

/** What the shell says about a new version. */
sealed interface UpdateNotice {
    val version: String

    /** [version] is out and [method] says how this install gets it; never [UpdateMethod.NONE]. */
    data class Available(val update: AvailableUpdate, val method: UpdateMethod) : UpdateNotice {
        override val version: String get() = update.version
    }

    /** The installer is being downloaded. */
    data class Downloading(override val version: String, val percent: Int) : UpdateNotice

    /** The package manager installs it, or waits for the password. */
    data class Installing(override val version: String) : UpdateNotice

    /** [version] is installed already; the running app is the old one until it restarts. */
    data class RestartReady(override val version: String) : UpdateNotice
}

/** Where a check for updates that the user asked for stands; one that finds a version shows its [UpdateNotice]. */
enum class CheckProgress { NOT_ASKED, CHECKING, UP_TO_DATE, NEWER_RELEASE, FAILED }

/**
 * The new-version notice (docs/modules/updates.md §4): the release [updates] names, or a restart when the package manager has
 * installed one under the running app, which takes precedence. [dismiss] hides a version's notice until the next start,
 * or until [check] finds it again.
 */
class UpdateController(
    private val scope: CoroutineScope,
    private val updates: StateFlow<AvailableUpdate?>,
    private val updater: AppUpdater,
    private val windowFocused: StateFlow<Boolean>,
    private val betaVersions: () -> Boolean,
    private val checkForUpdates: suspend () -> UpdateCheck,
    private val onInstallFailed: () -> Unit,
) {
    private val installed = MutableStateFlow<String?>(null)
    /** The update that runs now: [UpdateNotice.Downloading] or [UpdateNotice.Installing]. */
    private val running = MutableStateFlow<UpdateNotice?>(null)
    private val dismissed = MutableStateFlow<Set<UpdateNotice>>(emptySet())

    private val _checking = MutableStateFlow(CheckProgress.NOT_ASKED)
    val checking: StateFlow<CheckProgress> = _checking.asStateFlow()

    val notice: StateFlow<UpdateNotice?> = combine(updates, installed, running, dismissed) { update, onDisk, now, hidden ->
        val current = when {
            now != null -> now
            onDisk != null -> UpdateNotice.RestartReady(onDisk)
            update != null && updater.method != UpdateMethod.NONE -> UpdateNotice.Available(update, updater.method)
            else -> null
        }
        current?.takeIf { it !in hidden }
    }.stateIn(scope, SharingStarted.Eagerly, null)

    fun start() {
        if (updater.method != UpdateMethod.PACKAGE_MANAGER && updater.method != UpdateMethod.PACKAGE_MANAGER_PROMPT) return
        scope.launch {
            windowFocused.collectLatest {
                while (true) {
                    runGuarded { updater.installedOverRunning() }.onSuccess { installed.value = it }
                    delay(INSTALLED_CHECK_INTERVAL)
                }
            }
        }
    }

    fun dismiss() {
        val shown = notice.value ?: return
        dismissed.value += shown
    }

    /** Looks for a new version now. */
    fun check() {
        if (_checking.value == CheckProgress.CHECKING) return
        _checking.value = CheckProgress.CHECKING
        scope.launch {
            _checking.value = when (runGuarded { checkForUpdates() }.getOrDefault(UpdateCheck.FAILED)) {
                UpdateCheck.NEWER_RELEASE -> {
                    dismissed.value = emptySet()
                    CheckProgress.NEWER_RELEASE
                }

                UpdateCheck.UP_TO_DATE -> CheckProgress.UP_TO_DATE
                UpdateCheck.FAILED -> CheckProgress.FAILED
            }
        }
    }

    fun restart() = updater.restart()

    /**
     * Installs [update]: with the package manager, after which a restart is offered, or by downloading and running its
     * installer, for which the app exits. The offer comes back on a failure and when the user refuses.
     */
    fun install(update: AvailableUpdate) {
        if (running.value != null) return
        val packages = updater.packages
        running.value = if (packages != null) UpdateNotice.Installing(update.version) else UpdateNotice.Downloading(update.version, 0)
        scope.launch {
            val result = runGuarded {
                if (packages == null) {
                    updater.install(update.asset) { running.value = UpdateNotice.Downloading(update.version, it) }
                } else {
                    if (packages.update(betaVersions())) {
                        installed.value = checkNotNull(updater.installedOverRunning()) { "nothing was installed" }
                    }
                    false
                }
            }
            val exiting = result.getOrDefault(false)
            if (!exiting) running.value = null
            if (result.isFailure) onInstallFailed()
        }
    }
}
