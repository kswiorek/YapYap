package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.BootstrapEndpoint
import org.yapyap.orchestrator.SetupIntent
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.setup_check_device
import yapyap.composeapp.generated.resources.setup_failed
import yapyap.composeapp.generated.resources.setup_not_started

sealed interface SetupUiState {
    data object Idle : SetupUiState
    data object Working : SetupUiState
    data class Error(val message: String) : SetupUiState
}

class SetupController(
    private val scope: CoroutineScope,
    private val session: YapSession,
) {
    private val _state = MutableStateFlow<SetupUiState>(SetupUiState.Idle)
    val state: StateFlow<SetupUiState> = _state.asStateFlow()

    fun genesis(accountName: String) = runIntent(SetupIntent.Genesis(accountName))

    fun newAccount(accountName: String) = runIntent(SetupIntent.NewAccountFirstDevice(accountName))

    fun addDevice() = runIntent(SetupIntent.AddDeviceToExistingAccount)

    fun recover(recoveryKey: String, deviceId: String, onion: String, port: Int) {
        val peer = runGuarded { PeerId(deviceId.trim()) }.getOrNull()
        val endpoint = runGuarded { TorEndpoint(onion.trim(), port) }.getOrNull()
        if (peer == null || endpoint == null) {
            fail(Res.string.setup_check_device)
            return
        }
        runIntent(
            SetupIntent.ImportAccountRecoveryKey(
                recoveryKey.trim(),
                BootstrapEndpoint(peer, endpoint),
            ),
        )
    }

    private fun runIntent(intent: SetupIntent) {
        val orch = session.orchestrator
        if (orch == null) {
            fail(Res.string.setup_not_started)
            return
        }
        _state.value = SetupUiState.Working
        // Process lifetime, not screen lifetime: setup flips orchestrator state,
        // which navigates away from this screen — a composition scope would cancel
        // init mid-flight and strand the app on "Starting…".
        scope.launch {
            val result = runGuarded { orch.completeSetup(intent) }.getOrElse {
                _state.value = SetupUiState.Error(getString(Res.string.setup_failed))
                return@launch
            }
            _state.value = SetupUiState.Idle
            // The orchestrator is already Running here, so SetupScreen is gone:
            // park the outputs in the session for the App-root overlays.
            session.stageSetupResult(result.recoveryKey, result.inviteBytes)
        }
    }

    private fun fail(message: StringResource) {
        scope.launch { _state.value = SetupUiState.Error(getString(message)) }
    }
}
