package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.yapyap.config.AvailableUpdate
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

    /** [version] is installed already; the running app is the old one until it restarts. */
    data class RestartReady(override val version: String) : UpdateNotice
}

/**
 * The new-version notice (docs/modules/updates.md §4): the release [updates] names, or a restart when the package manager has
 * installed one under the running app, which takes precedence. [dismiss] hides a version's notice until the next start.
 */
class UpdateController(
    private val scope: CoroutineScope,
    private val updates: StateFlow<AvailableUpdate?>,
    private val updater: AppUpdater,
    private val windowFocused: StateFlow<Boolean>,
    private val onInstallFailed: () -> Unit,
) {
    private val installed = MutableStateFlow<String?>(null)
    private val downloading = MutableStateFlow<UpdateNotice.Downloading?>(null)
    private val dismissed = MutableStateFlow<Set<UpdateNotice>>(emptySet())

    val notice: StateFlow<UpdateNotice?> = combine(updates, installed, downloading, dismissed) { update, onDisk, download, hidden ->
        val current = when {
            download != null -> download
            onDisk != null -> UpdateNotice.RestartReady(onDisk)
            update != null && updater.method != UpdateMethod.NONE -> UpdateNotice.Available(update, updater.method)
            else -> null
        }
        current?.takeIf { it !in hidden }
    }.stateIn(scope, SharingStarted.Eagerly, null)

    fun start() {
        if (updater.method != UpdateMethod.PACKAGE_MANAGER) return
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

    fun restart() = updater.restart()

    /** Downloads and runs [update]'s installer; on success the app exits, on failure the offer comes back. */
    fun install(update: AvailableUpdate) {
        if (downloading.value != null) return
        downloading.value = UpdateNotice.Downloading(update.version, 0)
        scope.launch {
            val result = runGuarded {
                updater.install(update.asset) { downloading.value = UpdateNotice.Downloading(update.version, it) }
            }
            if (result.isFailure) {
                downloading.value = null
                onInstallFailed()
            }
        }
    }
}
