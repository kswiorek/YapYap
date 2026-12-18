package org.yapyap.config

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

internal interface ConfigFileWatcher {
    /** Emits a debounced notification whenever the watched config file changes. */
    fun changes(): Flow<Unit>

    /** A platform with no editable config file, or a test. */
    object NoOp : ConfigFileWatcher {
        override fun changes(): Flow<Unit> = emptyFlow()
    }
}
