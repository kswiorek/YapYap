package org.yapyap.config

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/** Tells when a config file the user may edit is worth reading. */
internal interface ConfigFileWatcher {
    /**
     * Emits once when watching has begun, so that no edit made before it is missed, and then, debounced, whenever the
     * file changes. Never fails.
     */
    fun changes(): Flow<Unit>

    /** A platform with no editable config file, or a test: the file is as it was at the start. */
    object NoOp : ConfigFileWatcher {
        override fun changes(): Flow<Unit> = flowOf(Unit)
    }
}
