package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.runtime.CreateResult
import org.yapyap.orchestrator.runtime.Outcome

/** Runs at most one action at a time on [scope], holding [busy] true while it runs. */
internal class BusyGuard(
    private val scope: CoroutineScope,
    private val busy: MutableStateFlow<Boolean>,
    private val onBusyChanged: (Boolean) -> Unit = {},
) {
    fun run(block: suspend () -> Unit) {
        if (!busy.compareAndSet(expect = false, update = true)) return
        onBusyChanged(true)
        scope.launch {
            try {
                block()
            } finally {
                busy.value = false
                onBusyChanged(false)
            }
        }
    }
}

/** The GUI's one infrastructure-failure text: the exception's message, else the operation's fixed fallback. */
internal suspend fun failureMessage(error: Throwable, fallback: StringResource): String =
    error.message?.takeIf { it.isNotBlank() } ?: getString(fallback)

/**
 * Runs [call] guarded, maps a refusal through [onRefused] and a failure through [onFailure], and returns whether
 * it published; [onPublished] runs once it did.
 */
internal suspend fun <R> outcomeAction(
    call: suspend () -> Outcome<R>,
    onFailure: suspend (Throwable) -> Unit,
    onRefused: suspend (R) -> Unit,
    onPublished: suspend () -> Unit = {},
): Boolean {
    val outcome = runGuarded { call() }.getOrElse {
        onFailure(it)
        return false
    }
    return when (outcome) {
        Outcome.Published -> {
            onPublished()
            true
        }

        is Outcome.Refused -> {
            onRefused(outcome.reason)
            false
        }
    }
}

/** Runs a create call guarded, maps a refusal through [onRefused] and a failure through [onFailure], returning the new value. */
internal suspend fun <T, R> createAction(
    call: suspend () -> CreateResult<T, R>,
    onFailure: suspend (Throwable) -> Unit,
    onRefused: suspend (R) -> Unit,
): T? {
    val result = runGuarded { call() }.getOrElse {
        onFailure(it)
        return null
    }
    return when (result) {
        is CreateResult.Created -> result.value

        is CreateResult.Refused -> {
            onRefused(result.reason)
            null
        }
    }
}

/** Null when [call] published; otherwise the user-facing reason it did not. */
internal suspend fun <R> outcomeProblem(
    call: suspend () -> Outcome<R>,
    failureText: suspend (Throwable) -> String,
    refusalText: suspend (R) -> String,
): String? = when (val outcome = runGuarded { call() }.getOrElse { return failureText(it) }) {
    Outcome.Published -> null
    is Outcome.Refused -> refusalText(outcome.reason)
}
