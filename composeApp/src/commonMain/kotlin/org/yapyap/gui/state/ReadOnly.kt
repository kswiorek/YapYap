package org.yapyap.gui.state

import org.yapyap.orchestrator.runtime.identity.AccountView

/** Read-only until this device's row is committed by the global fold (no local account or device yet counts too). */
fun isReadOnly(local: AccountView?): Boolean = local?.devices?.firstOrNull { it.isLocal }?.provisional ?: true
