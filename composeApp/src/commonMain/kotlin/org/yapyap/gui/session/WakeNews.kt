package org.yapyap.gui.session

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Whether a push woke this phone for the run its node is in or about to start. Whoever sent it found the user nowhere
 * else, so what the run finds is news, whatever would keep the phone quiet otherwise.
 */
internal class WakeNews {
    private val _woken = MutableStateFlow(false)
    val woken: StateFlow<Boolean> = _woken.asStateFlow()

    /** A push came. With the app [onScreen] the user sees what it was for. */
    fun onWake(onScreen: Boolean) {
        if (!onScreen) _woken.value = true
    }

    /** The user looks at the app, or the run the wake was for is over. */
    fun onSeen() {
        _woken.value = false
    }

    /**
     * The node is asked to boot, [forWake] or not. Unless it is [up], this begins a new run, which an earlier run's
     * wake says nothing about.
     */
    fun onBoot(forWake: Boolean, up: Boolean, onScreen: Boolean) {
        if (!up) onSeen()
        if (forWake) onWake(onScreen)
    }
}
