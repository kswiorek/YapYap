package org.yapyap.gui.state

import kotlin.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.settings.AccountSettings
import org.yapyap.orchestrator.runtime.settings.AccountSettingsRefusal
import org.yapyap.orchestrator.runtime.settings.AccountSettingsService
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.ShownStatus
import org.yapyap.protocol.SpaceRailEntry

/** Holds the settings in memory, null until read; every write lands at once unless [refusal] is set. */
class FakeAccountSettingsService(initial: AccountSettings? = AccountSettings()) : AccountSettingsService {
    override val settings = MutableStateFlow(initial)
    var refusal: AccountSettingsRefusal? = null

    /** What was given to [takeOver], refused or not. */
    val takenOver = mutableListOf<AccountSettings>()
    val now: AccountSettings get() = settings.value ?: AccountSettings()

    fun change(transform: (AccountSettings) -> AccountSettings) = settings.update { transform(it ?: AccountSettings()) }

    private fun write(transform: (AccountSettings) -> AccountSettings): Outcome<AccountSettingsRefusal> {
        refusal?.let { return Outcome.Refused(it) }
        change(transform)
        return Outcome.Published
    }

    private fun Set<RoomId>.with(roomId: RoomId, on: Boolean) = if (on) this + roomId else this - roomId

    override suspend fun setRoomHidden(roomId: RoomId, hidden: Boolean) =
        write { it.copy(hiddenRooms = it.hiddenRooms.with(roomId, hidden)) }

    override suspend fun setRoomMuted(roomId: RoomId, muted: Boolean) =
        write { it.copy(mutedRooms = it.mutedRooms.with(roomId, muted)) }

    override suspend fun setRoomPinned(roomId: RoomId, pinned: Boolean) =
        write { it.copy(pinnedRooms = it.pinnedRooms.with(roomId, pinned)) }

    override suspend fun setSpaceRail(entries: List<SpaceRailEntry>) = write { it.copy(spaceRail = entries) }

    override suspend fun setFriendRequestCooldown(days: Int) = write { it.copy(friendRequestCooldownDays = days) }

    override suspend fun markFriendRequestsSeen(requests: Map<AccountId, Instant>) =
        write { it.copy(seenFriendRequests = it.seenFriendRequests + requests) }

    override suspend fun setChosenStatus(status: ShownStatus) = write { it.copy(chosenStatus = status) }

    override suspend fun takeOver(old: AccountSettings): Outcome<AccountSettingsRefusal> {
        takenOver += old
        return write { old }
    }
}
