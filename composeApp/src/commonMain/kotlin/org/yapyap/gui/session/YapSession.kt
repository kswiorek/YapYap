package org.yapyap.gui.session

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.files.Path
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.platform.saveFileCopy
import org.yapyap.gui.prefs.UiPreferencesController
import org.yapyap.gui.state.CallNotifier
import org.yapyap.gui.state.FriendRequestNotifier
import org.yapyap.gui.state.MessageNotifier
import org.yapyap.gui.state.MissingMessagesNotifier
import org.yapyap.gui.state.RoomsController
import org.yapyap.gui.state.callsRingHere
import org.yapyap.orchestrator.DeviceUse
import org.yapyap.orchestrator.Orchestrator
import org.yapyap.orchestrator.OrchestratorState
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.protocol.RoomId
import org.yapyap.wiring.OrchestratorFactory
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.log_save_failed
import yapyap.composeapp.generated.resources.log_saved
import yapyap.composeapp.generated.resources.prefs_write_failed
import yapyap.composeapp.generated.resources.session_nothing_to_reset
import yapyap.composeapp.generated.resources.session_reset_failed
import yapyap.composeapp.generated.resources.session_restart_failed
import yapyap.composeapp.generated.resources.session_startup_failed
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay

/**
 * Process-level session: owns the [Orchestrator], the app [CoroutineScope], the
 * [UiPreferencesController], the [MessageNotifier] and the [CallNotifier], which run while the node
 * does, with or without a window. One per process — created in main()/Application/MainViewController, never in
 * composition. The entry point builds [orchestratorFactory] (each platform's takes its own inputs)
 * on the same [dataDirectory], and passes an [InputMonitor] on a desktop only.
 */
class YapSession(
    private val orchestratorFactory: OrchestratorFactory,
    val dataDirectory: Path,
    val notificationSink: NotificationSink = NotificationSink.NoOp,
    val callSink: CallSink = CallSink.NoOp,
    val callRinger: CallRinger = CallRinger.NoOp,
    val notificationSound: NotificationSound = NotificationSound.NoOp,
    val taskbarBadge: TaskbarBadge = TaskbarBadge.NoOp,
    val updater: AppUpdater = AppUpdater.None,
    inputMonitor: InputMonitor? = null,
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
     * Held across each boot, stop, reset and shutdown, so they run one at a time: a stop asked for
     * while the node is still starting waits for the boot instead of finding nothing to stop.
     */
    private val lifecycle = Mutex()

    private val _windowFocused = MutableStateFlow(true)
    private val wakeNews = WakeNews(_windowFocused)

    /**
     * Whether the app window has focus (on Android: whether the activity is resumed). Whether somebody is there to
     * look at it is [watched].
     */
    val windowFocused: StateFlow<Boolean> = _windowFocused.asStateFlow()

    fun setWindowFocused(focused: Boolean) {
        _windowFocused.value = focused
        if (focused) wakeNews.onSeen()
    }

    /** Whether this is a desktop, whose user can be away from it with the app open. */
    val onDesktop: Boolean = inputMonitor != null

    /** Whether the user is away from this desktop, by its input and lock; never on a phone. */
    private val userAway: StateFlow<Boolean> =
        inputMonitor?.let { monitor -> userAway(monitor, prefsController.prefs.map { it.away }) }
            ?.stateIn(scope, SharingStarted.Eagerly, false) ?: MutableStateFlow(false)

    /** Whether somebody looks at the app: its window has focus and the user is not away. Nothing notifies meanwhile. */
    val watched: StateFlow<Boolean> = combine(windowFocused, userAway) { focused, away -> focused && !away }
        .stateIn(scope, SharingStarted.Eagerly, windowFocused.value)

    /** Begins with how the device is used at that moment: a phone woken by a push must never report itself in use. */
    private val deviceUse: Flow<DeviceUse> = deviceUse(userAway.takeIf { onDesktop }, windowFocused)

    /** Whether a call rings on this device, by the "ring here" preference and where the user is active. */
    fun ringsHere(runtime: OrchestratorRuntime): Flow<Boolean> {
        return callsRingHere(
            prefsController.prefs.map { it.notifications.ringHere },
            deviceUse.map { it == DeviceUse.IN_USE },
            runtime.push.activeElsewhere,
        )
    }

    /** Whether a push woke this phone for the node's current run and the user hasn't opened the app since. */
    val wokenByPush: StateFlow<Boolean> get() = wakeNews.woken

    /** A push woke this phone, or with false what it was for is over. Ignored while the app is on screen. */
    fun setWokenByPush(woken: Boolean) {
        if (woken) wakeNews.onWake() else wakeNews.onSeen()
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

    private val _callToAnswer = MutableStateFlow<RoomId?>(null)

    /** A ringing call the user answered, here or in a call notification; the shell joins it, and it rings no more. */
    val callToAnswer: StateFlow<RoomId?> = _callToAnswer.asStateFlow()

    fun answerCall(roomId: RoomId) {
        _callToAnswer.value = roomId
    }

    fun callAnswered() {
        _callToAnswer.value = null
    }

    /** Stops [roomId] ringing on this device, asked from outside the shell (a call notification). */
    fun declineCall(roomId: RoomId) {
        val orch = orchestrator ?: return
        scope.launch { runGuarded { orch.runtime().calls.decline(roomId) } }
    }

    private val _incomingShare = MutableStateFlow<IncomingShare?>(null)

    /** Content shared from another app, until the shell has asked which room it goes to; a newer share replaces it. */
    val incomingShare: StateFlow<IncomingShare?> = _incomingShare.asStateFlow()

    fun share(content: IncomingShare) {
        _incomingShare.value = content
    }

    /** The waiting share, which no longer waits: the shell takes it into a room, or drops it when the user declines. */
    fun takeShare(): IncomingShare? = _incomingShare.getAndUpdate { null }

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

    private var savingLog: Job? = null

    /** Asks the user where to save this device's log and says how it went; a second call while one is asked is ignored. */
    fun saveLog() {
        if (savingLog?.isActive == true) return
        savingLog = scope.launch {
            val name = "yapyap-log-${Clock.System.now().toString().substringBefore('T')}.txt"
            runGuarded {
                checkNotNull(orchestrator) { "No node was started" }.exportLog { saveFileCopy(it, name, "text/plain") }
            }.fold(
                onSuccess = { saved -> if (saved) showToast(getString(Res.string.log_saved), ToastKind.Success) },
                onFailure = { showToast(getString(Res.string.log_save_failed), ToastKind.Error) },
            )
        }
    }

    /**
     * Creates the orchestrator on the first call and boots it. Later calls re-run `start()` on the
     * same instance: resetApp() and [stopNode] land in Stopped, and core start() is idempotent (it
     * reopens vault.db and re-diagnoses). Call it from the main thread, so that callers racing to
     * create the orchestrator (Android's activity, node service and sync worker) create one.
     * [wokenByPush] says that a push asked for this boot; the returned job is done once that is noted, which waits for a
     * boot or stop in progress.
     */
    fun start(wokenByPush: Boolean = false): Job {
        val orch = orchestrator
            ?: orchestratorFactory.create()
                .also {
                    _orchestratorFlow.value = it
                    notifyWhileRunning(it)
                }
        return boot(orch, wokenByPush, onlyIfStopped = false)
    }

    /**
     * Like [start], but an existing node boots only if it is Stopped (Android's periodic background
     * mode, after [stopNode]); one that is up, booting or waiting for the user is left as it is. The
     * state is read under the lifecycle lock, so a stop still running finishes first and its node
     * then boots again. Call it from the main thread, like [start].
     */
    fun startIfStopped(wokenByPush: Boolean = false): Job {
        val orch = orchestrator ?: return start(wokenByPush)
        return boot(orch, wokenByPush, onlyIfStopped = true)
    }

    private fun boot(orch: Orchestrator, wokenByPush: Boolean, onlyIfStopped: Boolean): Job {
        val noted = Job(scope.coroutineContext.job)
        scope.launch {
            lifecycle.withLock {
                // Under the lock, so that a stop still running has ended the run an earlier wake was for.
                wakeNews.onBoot(wokenByPush, orch.state.value)
                noted.complete()
                if (onlyIfStopped && orch.state.value != OrchestratorState.Stopped) return@withLock
                if (runGuarded { orch.start() }.isFailure) {
                    showToast(getString(Res.string.session_startup_failed), ToastKind.Error)
                }
            }
        }
        return noted
    }

    private val beforeStop = MutableStateFlow<List<suspend () -> Unit>>(emptyList())

    /** Runs [hook] first thing when the node stops (pending changes to publish); the result unregisters it. */
    fun onBeforeStop(hook: suspend () -> Unit): () -> Unit {
        beforeStop.update { it + hook }
        return { beforeStop.update { hooks -> hooks - hook } }
    }

    private suspend fun runBeforeStop() {
        beforeStop.value.forEach { hook -> runGuarded { hook() } }
    }

    /**
     * Stops the node and keeps the session, so that [startIfStopped] boots it again (Android's
     * periodic background mode). [stillWanted] is asked under the lifecycle lock, after any boot in
     * progress, so the stop is decided on what holds when it would run.
     */
    suspend fun stopNode(stillWanted: () -> Boolean) {
        lifecycle.withLock {
            if (stillWanted()) {
                runBeforeStop()
                runGuarded { orchestrator?.stop() }
                // The process may be frozen or killed once the node is down.
                runGuarded { prefsController.flush() }
            }
        }
    }

    /**
     * The notifiers, one of each per running node, and how this device is used, told to the core: a
     * restart builds a new runtime, and leaving Running cancels them.
     */
    private fun notifyWhileRunning(orch: Orchestrator) {
        scope.launch {
            orch.state.collectLatest { state ->
                if (state != OrchestratorState.Running) return@collectLatest
                val runtime = runGuarded { orch.runtime() }.getOrNull() ?: return@collectLatest
                coroutineScope {
                    // At once, so that the core takes what the notifier finds.
                    launch(start = CoroutineStart.UNDISPATCHED) { reportUse(deviceUse, runtime) }
                    // Before the notifiers, so that nothing alerts for a room muted in the old preferences.
                    val takeover = SettingsTakeover(runtime.accountSettings, prefsController)
                    if (!takeover.run()) launch { while (!takeover.run()) delay(TAKEOVER_RETRY) }
                    // The notifier's own room list: the shell's lives only while a window shows it.
                    val rooms = RoomsController(this, runtime).also { it.start() }
                    MessageNotifier(this, runtime, this@YapSession, rooms.items).start()
                    CallNotifier(this, runtime, this@YapSession, rooms.items).start()
                    FriendRequestNotifier(this, runtime, this@YapSession).start()
                    if (!onDesktop) {
                        val missing = MissingMessagesNotifier(
                            this, runtime.messaging, rooms.items, prefsController, watched, runtime.push.activeElsewhere,
                            wokenByPush, notificationSink,
                        )
                        missing.start()
                        val unregister = onBeforeStop(missing::atRunEnd)
                        coroutineContext.job.invokeOnCompletion { unregister() }
                    }
                }
            }
        }
    }

    /**
     * Teardown for process shutdown (the desktop's window close), awaited so the JVM does not die
     * mid-teardown and orphan the Tor daemon (its data-dir lock would break the *next* launch with
     * a dead control connection). The preferences are written first; the stop then waits for a boot
     * in progress, since a node still starting has nothing to stop yet. Callers cap it with a
     * timeout and exit regardless.
     */
    suspend fun awaitStop() {
        runBeforeStop()
        runGuarded { prefsController.flush() }
        lifecycle.withLock { runGuarded { orchestrator?.stop() } }
        // What changed while the node was stopping, such as how far notifications went.
        runGuarded { prefsController.flush() }
        scope.cancel()
    }
}

/** How often the old account settings are offered to a core that is not ready for them. */
private val TAKEOVER_RETRY = 30.seconds

enum class ToastKind { Info, Success, Error }

data class ToastMessage(val text: String, val kind: ToastKind, val atMillis: Long)
