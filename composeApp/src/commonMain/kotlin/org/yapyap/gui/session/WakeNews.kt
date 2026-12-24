package org.yapyap.gui.session

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.yapyap.orchestrator.OrchestratorState

/**
 * Whether a push woke this phone for the run its node is in or about to start. Whoever sent it found the user nowhere
 * else, so what the run finds is news, whatever would keep the phone quiet otherwise. While the app is [onScreen] the
 * user sees what a push was for, so none counts.
 */
internal class WakeNews(private val onScreen: StateFlow<Boolean>) {
    private val _woken = MutableStateFlow(false)
    val woken: StateFlow<Boolean> = _woken.asStateFlow()

    fun onWake() {
        _woken.value = true
        // Looked at after it is set: an app that comes on screen meanwhile is seen here, or takes it back in onSeen.
        if (onScreen.value) _woken.value = false
    }

    /** The app came on screen, or the run the wake was for is over. */
    fun onSeen() {
        _woken.value = false
    }

    /**
     * The node, in [state], is asked to boot, [forWake] or not. Unless it is up, this begins a new run, which an earlier
     * run's wake says nothing about.
     */
    fun onBoot(forWake: Boolean, state: OrchestratorState) {
        if (state == OrchestratorState.Created || state == OrchestratorState.Stopped) onSeen()
        if (forWake) onWake()
    }
}
