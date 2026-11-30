package org.yapyap.gui.session

import kotlinx.coroutines.CancellationException

/**
 * The GUI's one catch shape: runs [block] and returns its failure as a value, but rethrows
 * cancellation so a cancelled scope never turns into a "failed" message or toast.
 */
inline fun <T> runGuarded(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }
