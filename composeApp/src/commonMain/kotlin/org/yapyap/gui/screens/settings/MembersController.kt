package org.yapyap.gui.screens.settings

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.yapyap.gui.session.YapSession
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.toast_admin_granted
import yapyap.composeapp.generated.resources.toast_admin_revoked
import yapyap.composeapp.generated.resources.toast_banned
import yapyap.composeapp.generated.resources.toast_device_removed
import yapyap.composeapp.generated.resources.toast_stepped_down

/** The Members pane's admin actions and the state of its two confirmations and expanded row. */
class MembersController(
    private val scope: CoroutineScope,
    private val session: YapSession,
    private val runtime: OrchestratorRuntime,
) {
    private val _expanded = MutableStateFlow<AccountId?>(null)
    val expanded: StateFlow<AccountId?> = _expanded.asStateFlow()

    private val _banTarget = MutableStateFlow<AccountView?>(null)
    val banTarget: StateFlow<AccountView?> = _banTarget.asStateFlow()

    private val _confirmingStepDown = MutableStateFlow(false)
    val confirmingStepDown: StateFlow<Boolean> = _confirmingStepDown.asStateFlow()

    fun toggleExpanded(account: AccountId) {
        _expanded.value = if (_expanded.value == account) null else account
    }

    fun askBan(account: AccountView) {
        _banTarget.value = account
    }

    fun cancelBan() {
        _banTarget.value = null
    }

    fun confirmBan() {
        val target = _banTarget.value ?: return
        _banTarget.value = null
        scope.launchGlobalOp(session, Res.string.toast_banned) { runtime.admin.removeAccount(target.accountId) }
    }

    fun askStepDown() {
        _confirmingStepDown.value = true
    }

    fun cancelStepDown() {
        _confirmingStepDown.value = false
    }

    fun confirmStepDown(self: AccountId) {
        _confirmingStepDown.value = false
        scope.launchGlobalOp(session, Res.string.toast_stepped_down) { runtime.admin.revokeAdmin(self) }
    }

    fun grantAdmin(account: AccountId) {
        scope.launchGlobalOp(session, Res.string.toast_admin_granted) { runtime.admin.grantAdmin(account) }
    }

    fun revokeAdmin(account: AccountId) {
        scope.launchGlobalOp(session, Res.string.toast_admin_revoked) { runtime.admin.revokeAdmin(account) }
    }

    fun removeDevice(device: PeerId) {
        scope.launchGlobalOp(session, Res.string.toast_device_removed) { runtime.admin.removeDevice(device) }
    }
}
