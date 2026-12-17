package org.yapyap.gui.screens.shell

import androidx.compose.runtime.compositionLocalOf
import org.yapyap.orchestrator.runtime.identity.AccountView

/**
 * True while the global chain has not confirmed this device: it has not synced what its sponsor knew, and the core
 * refuses every write. The shell provides it; every write action reads it and is not offered.
 */
val LocalReadOnly = compositionLocalOf { false }

/** Read-only until this device's row is committed by the global fold (no local account or device yet counts too). */
fun isReadOnly(local: AccountView?): Boolean = local?.devices?.firstOrNull { it.isLocal }?.provisional ?: true
