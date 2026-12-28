package org.yapyap.gui.screens.shell

import androidx.compose.runtime.compositionLocalOf

/**
 * True while the global chain has not confirmed this device: it has not synced what its sponsor knew, and the core
 * refuses every write. The shell provides it; every write action reads it and is not offered.
 */
val LocalReadOnly = compositionLocalOf { false }
