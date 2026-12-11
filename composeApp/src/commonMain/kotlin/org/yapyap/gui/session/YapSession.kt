package org.yapyap.gui.session

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.io.files.Path
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.prefs.UiPreferencesController
import org.yapyap.orchestrator.NodeMode
import org.yapyap.orchestrator.Orchestrator
import org.yapyap.wiring.LoopbackTransport
import org.yapyap.wiring.OrchestratorFactory
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.prefs_write_failed
import yapyap.composeapp.generated.resources.session_nothing_to_reset
import yapyap.composeapp.generated.resources.session_reset_failed
import yapyap.composeapp.generated.resources.session_restart_failed
import yapyap.composeapp.generated.resources.session_startup_failed
import kotlin.time.Clock

/**
 * Process-level session: owns the [Orchestrator], the app [CoroutineScope], and
 * the [UiPreferencesController]. One per process — created in main()/Application/
 * MainViewController, never in composition.
 */
class YapSession(
    val dataDirectory: Path,
    val loopback: LoopbackTransport = LoopbackTransport.NONE,
    val keyringNamespace: String? = null,
    val notificationSink: NotificationSink = NotificationSink.NoOp,
    val notificationSound: NotificationSound = NotificationSound.NoOp,
    val taskbarBadge: TaskbarBadge = TaskbarBadge.NoOp,
    readPrefs: () -> String?,
    writePrefs: (String) -> Unit,
) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val prefsController = UiPreferencesController(
        scope,
        readPrefs,
        writePrefs,
        onWriteError = { scope.launch { showToast(getString(Res.string.prefs_write_failed), ToastKind.Error) } },
    )

    private val _orchestratorFlow = MutableStateFlow<Orchestrator?>(null)

    /** The orchestrator once [start] has created it; collect it to react to its creation. */
    val orchestratorFlow: StateFlow<Orchestrator?> = _orchestratorFlow.asStateFlow()

    val orchestrator: Orchestrator? get() = _orchestratorFlow.value

    private val _windowFocused = MutableStateFlow(true)

    /** Whether the app window has focus; message notifications are suppressed while it does. */
    val windowFocused: StateFlow<Boolean> = _windowFocused.asStateFlow()

    fun setWindowFocused(focused: Boolean) {
        _windowFocused.value = focused
    }

    private val _toast = MutableStateFlow<ToastMessage?>(null)
    val toast: StateFlow<ToastMessage?> = _toast.asStateFlow()

    // Setup outputs that must survive navigation: completeSetup() flips the orchestrator to
    // Running before returning, so SetupScreen is already gone when the result arrives.
    private val _pendingRecoveryKey = MutableStateFlow<String?>(null)
    val pendingRecoveryKey: StateFlow<String?> = _pendingRecoveryKey.asStateFlow()

    private val _pendingInviteBytes = MutableStateFlow<ByteArray?>(null)
    val pendingInviteBytes: StateFlow<ByteArray?> = _pendingInviteBytes.asStateFlow()

    fun acknowledgeRecoveryKey() {
        _pendingRecoveryKey.value = null
    }

    fun clearPendingInvite() {
        _pendingInviteBytes.value = null
    }

    /** Parks setup outputs for the App-root overlays (see _pendingRecoveryKey). */
    fun stageSetupResult(recoveryKey: String?, inviteBytes: ByteArray?) {
        if (recoveryKey != null) _pendingRecoveryKey.value = recoveryKey
        if (inviteBytes != null) _pendingInviteBytes.value = inviteBytes
    }

    fun showToast(text: String, kind: ToastKind = ToastKind.Info) {
        _toast.value = ToastMessage(text, kind, Clock.System.now().toEpochMilliseconds())
    }

    fun clearToast() {
        _toast.value = null
    }

    /**
     * Full wipe + reboot: stops first (core resetApp() refuses
     * Running/Starting), wipes to Stopped, then boots back into
     * SetupRequired. Failures surface as toasts — never silent.
     */
    fun resetAndReboot() {
        scope.launch {
            val orch = orchestrator
            if (orch == null) {
                showToast(getString(Res.string.session_nothing_to_reset), ToastKind.Error)
                return@launch
            }
            // A failed stop is not fatal: resetApp() refuses a running core and reports that itself.
            runGuarded { orch.stop() }
            if (runGuarded { orch.resetApp() }.isFailure) {
                showToast(getString(Res.string.session_reset_failed), ToastKind.Error)
                return@launch
            }
            if (runGuarded { orch.start() }.isFailure) {
                showToast(getString(Res.string.session_restart_failed), ToastKind.Error)
            }
        }
    }

    /**
     * Creates the orchestrator on the first call and boots it. Later calls re-run `start()` on the
     * same instance: resetApp() lands in Stopped, and core start() is idempotent (it reopens
     * vault.db and re-diagnoses into SetupRequired).
     */
    fun start() {
        val orch = orchestrator
            ?: OrchestratorFactory(dataDirectory, NodeMode.FULL_CLIENT, loopback, keyringNamespace).create()
                .also { _orchestratorFlow.value = it }
        scope.launch {
            if (runGuarded { orch.start() }.isFailure) {
                showToast(getString(Res.string.session_startup_failed), ToastKind.Error)
            }
        }
    }

    private val beforeStop = MutableStateFlow<List<suspend () -> Unit>>(emptyList())

    /** Runs [hook] first thing when the session stops (pending changes to publish); the result unregisters it. */
    fun onBeforeStop(hook: suspend () -> Unit): () -> Unit {
        beforeStop.update { it + hook }
        return { beforeStop.update { hooks -> hooks - hook } }
    }

    private suspend fun runBeforeStop() {
        beforeStop.value.forEach { hook -> runGuarded { hook() } }
    }

    fun stop() {
        scope.launch {
            runBeforeStop()
            runGuarded { orchestrator?.stop() }
            prefsController.flush()
        }.invokeOnCompletion { scope.cancel() }
    }

    /**
     * Inline teardown for process shutdown (window close): same work as [stop]
     * but awaited, so the JVM must not die mid-teardown and orphan the Tor
     * daemon (its data-dir lock would break the *next* launch with a dead
     * control connection). Callers cap it with a timeout and exit regardless.
     */
    suspend fun awaitStop() {
        runBeforeStop()
        runGuarded { orchestrator?.stop() }
        runGuarded { prefsController.flush() }
        scope.cancel()
    }
}

enum class ToastKind { Info, Success, Error }

data class ToastMessage(val text: String, val kind: ToastKind, val atMillis: Long)
