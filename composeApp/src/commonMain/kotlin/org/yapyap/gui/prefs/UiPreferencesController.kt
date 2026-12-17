package org.yapyap.gui.prefs

import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.yapyap.gui.session.runGuarded
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Owns [UiPreferences]: reads once at startup (before first frame), exposes a
 * hot StateFlow, writes debounced on change. Persistence is a plain
 * file (`dataDirectory/ui-prefs.json`) — GUI-owned, never the encrypted vault DB.
 * A failed write is reported through [onWriteError] once, until a write succeeds again.
 */
class UiPreferencesController(
    private val scope: CoroutineScope,
    readFile: () -> String?,
    private val writeFile: (String) -> Unit,
    private val onWriteError: () -> Unit,
    private val debounce: Duration = 250.milliseconds,
) {
    private val _prefs = MutableStateFlow(
        readFile()?.let { UiPreferences.decode(it) } ?: UiPreferences.DEFAULT,
    )
    val prefs: StateFlow<UiPreferences> = _prefs.asStateFlow()

    private var pendingWrite: Job? = null
    private val writeFailing = MutableStateFlow(false)

    fun update(transform: (UiPreferences) -> UiPreferences) {
        _prefs.update(transform)
        pendingWrite?.cancel()
        pendingWrite = scope.launch {
            delay(debounce)
            write()
        }
    }

    /** Flush synchronously (app shutdown). */
    fun flush() {
        pendingWrite?.cancel()
        write()
    }

    private fun write() {
        if (runGuarded { writeFile(_prefs.value.encode()) }.isSuccess) {
            writeFailing.value = false
        } else if (!writeFailing.getAndUpdate { true }) {
            onWriteError()
        }
    }
}

val LocalUiPreferences = staticCompositionLocalOf<UiPreferencesController> { error("No preferences provided") }
