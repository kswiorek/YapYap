package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.copy.RefusalText
import org.yapyap.gui.session.ToastKind
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.settings.AccountSettings
import org.yapyap.orchestrator.runtime.settings.AccountSettingsRefusal
import org.yapyap.orchestrator.runtime.settings.AccountSettingsService
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.ShownStatus
import org.yapyap.protocol.SpaceRailEntry
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.account_settings_failed

/**
 * What the user changes of the account's own settings, on all its devices (docs/modules/self-room.md). One write at a
 * time, in the order asked for; one that is refused or fails ends in a toast through [notify].
 */
class AccountSettingsController(
    private val scope: CoroutineScope,
    private val service: AccountSettingsService,
    private val notify: (String, ToastKind) -> Unit,
) {
    val settings: StateFlow<AccountSettings?> get() = service.settings

    private val writes = Mutex()

    /** Archives a standalone room, or hides a room of a space; false brings it back. */
    fun setHidden(roomId: RoomId, hidden: Boolean) = write { service.setRoomHidden(roomId, hidden) }

    fun setMuted(roomId: RoomId, muted: Boolean) = write { service.setRoomMuted(roomId, muted) }

    fun setPinned(roomId: RoomId, pinned: Boolean) = write { service.setRoomPinned(roomId, pinned) }

    fun setFriendRequestCooldown(days: Int) = write { service.setFriendRequestCooldown(days) }

    /** Shows the user to others as [status] until they choose another; online leaves it to how their devices are used. */
    fun setChosenStatus(status: ShownStatus) = write { service.setChosenStatus(status) }

    /** Replaces the order of the spaces by what [change] makes of the one held once the writes before are through. */
    fun updateSpaceRail(change: (List<SpaceRailEntry>) -> List<SpaceRailEntry>) = write {
        service.settings.value?.let { service.setSpaceRail(change(it.spaceRail)) }
            ?: Outcome.Refused(AccountSettingsRefusal.NOT_READY)
    }

    private fun write(call: suspend () -> Outcome<AccountSettingsRefusal>) {
        scope.launch {
            writes.withLock {
                outcomeAction(
                    call = call,
                    onFailure = { notify(getString(Res.string.account_settings_failed), ToastKind.Error) },
                    onRefused = { notify(RefusalText.accountSettings(it), ToastKind.Error) },
                )
            }
        }
    }
}
