@file:OptIn(ExperimentalNativeApi::class)

package org.yapyap.logging

import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.setUnhandledExceptionHook
import kotlin.native.terminateWithUnhandledException

private var installed = false

/** Kotlin's exceptions only: a crash in Swift or in a library never reaches this. */
internal actual fun logUncaughtExceptions() {
    if (installed) return
    installed = true
    setUnhandledExceptionHook { error ->
        logUncaught(error, where = "app")
        // With a hook set, the app goes on unless the hook ends it.
        terminateWithUnhandledException(error)
    }
}
