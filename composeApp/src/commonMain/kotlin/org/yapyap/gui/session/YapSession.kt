package org.yapyap.gui.session

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.files.Path
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.prefs.UiPreferencesController
import org.yapyap.gui.state.MessageNotifier
import org.yapyap.orchestrator.Orchestrator
import org.yapyap.orchestrator.OrchestratorState
import org.yapyap.protocol.RoomId
import org.yapyap.wiring.OrchestratorFactory
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.prefs_write_failed
import yapyap.composeapp.generated.resources.session_nothing_to_reset
import yapyap.composeapp.generated.resources.session_reset_failed
import yapyap.composeapp.generated.resources.session_restart_failed
import yapyap.composeapp.generated.resources.session_startup_failed
import kotlin.time.Clock

/**
 * Process-level session: owns the [Orchestrator], the app [CoroutineScope], the
 * [UiPreferencesController] and the [MessageNotifier], which runs while the node does, with or
 * without a window. One per process — created in main()/Application/MainViewController, never in
 * composition. The entry point builds [orchestratorFactory] (each platform's takes its own inputs)
 * on the same [dataDirectory].
 */
class YapSession(
    private val orchestratorFactory: OrchestratorFactory,
    val dataDirectory: Path,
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

    /**
     * Held across each boot, stop and reset, so they run one at a time: a stop asked for while the
     * node is still starting waits for the boot instead of finding nothing to stop.
     */
    private val lifecycle = Mutex()

    private val _windowFocused = MutableStateFlow(true)

    /**
     * Whether the app window has focus (on Android: whether the activity is resumed); message
     * notifications are suppressed while it does.
     */
    val windowFocused: StateFlow<Boolean> = _windowFocused.asStateFlow()

    fun setWindowFocused(focused: Boolean) {
        _windowFocused.value = focused
    }

    private val _roomToOpen = MutableStateFlow<RoomId?>(null)

    /** A room the shell should open, asked from outside it (a tapped notification); the shell clears it. */
    val roomToOpen: StateFlow<RoomId?> = _roomToOpen.asStateFlow()

    fun openRoom(roomId: RoomId) {
        _roomToOpen.value = roomId
    }

    fun roomOpened() {
        _roomToOpen.value = null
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
            lifecycle.withLock {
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
    }

    /**
     * Creates the orchestrator on the first call and boots it. Later calls re-run `start()` on the
     * same instance: resetApp() and [stopNode] land in Stopped, and core start() is idempotent (it
     * reopens vault.db and re-diagnoses). Call it from the main thread, so that callers racing to
     * create the orchestrator (Android's activity, node service and sync worker) create one.
     */
    fun start() {
        val orch = orchestrator
            ?: orchestratorFactory.create()
                .also {
                    _orchestratorFlow.value = it
                    notifyWhileRunning(it)
                }
        scope.launch {
            lifecycle.withLock {
                if (runGuarded { orch.start() }.isFailure) {
                    showToast(getString(Res.string.session_startup_failed), ToastKind.Error)
                }
            }
        }
    }

    /**
     * Stops the node and keeps the session, so that [start] boots it again (Android's periodic
     * background mode). A boot in progress finishes first.
     */
    suspend fun stopNode() {
        lifecycle.withLock { runGuarded { orchestrator?.stop() } }
    }

    /** One [MessageNotifier] per running node: a restart builds a new runtime, and leaving Running cancels it. */
    private fun notifyWhileRunning(orch: Orchestrator) {
        scope.launch {
            orch.state.collectLatest { state ->
                if (state != OrchestratorState.Running) return@collectLatest
                val runtime = runGuarded { orch.runtime() }.getOrNull() ?: return@collectLatest
                coroutineScope { MessageNotifier(this, runtime, this@YapSession).start() }
            }
        }
    }

    fun stop() {
        scope.launch {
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
        runGuarded { orchestrator?.stop() }
        runGuarded { prefsController.flush() }
        scope.cancel()
    }
}

enum class ToastKind { Info, Success, Error }

data class ToastMessage(val text: String, val kind: ToastKind, val atMillis: Long)
