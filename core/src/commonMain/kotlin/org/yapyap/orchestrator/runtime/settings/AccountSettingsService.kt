package org.yapyap.orchestrator.runtime.settings

import kotlinx.coroutines.flow.StateFlow
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.ShownStatus
import org.yapyap.protocol.SpaceRailEntry
import kotlin.time.Instant

/**
 * The local account's private settings (docs/modules/self-room.md §3): kept in its self room, so every device of the
 * account has the same ones and nobody else sees them. The core stores and syncs them; what they mean is the GUI's,
 * but for the chosen status, which each device says to others with or without a window.
 *
 * Every write is kept in the room for good, so only what changes rarely belongs here. A write of what is already set
 * sends nothing and counts as published. [settings] has a write by the time it returns.
 */
public interface AccountSettingsService {
    /** The settings as this device holds them; null until they are read at start. */
    public val settings: StateFlow<AccountSettings?>

    /** Keeps [roomId] out of the lists, or brings it back. */
    public suspend fun setRoomHidden(roomId: RoomId, hidden: Boolean): Outcome<AccountSettingsRefusal>
    public suspend fun setRoomMuted(roomId: RoomId, muted: Boolean): Outcome<AccountSettingsRefusal>
    public suspend fun setRoomPinned(roomId: RoomId, pinned: Boolean): Outcome<AccountSettingsRefusal>

    /** Replaces the order of the spaces with [entries]. */
    public suspend fun setSpaceRail(entries: List<SpaceRailEntry>): Outcome<AccountSettingsRefusal>
    public suspend fun setFriendRequestCooldown(days: Int): Outcome<AccountSettingsRefusal>

    /** Notes that the user has seen the friend requests of [requests], by account with the time each was sent. */
    public suspend fun markFriendRequestsSeen(requests: Map<AccountId, Instant>): Outcome<AccountSettingsRefusal>

    /**
     * Shows the user to others as [status] from all the account's devices, until they choose another. ONLINE leaves it to
     * how each device is used. It changes no alert, and hides nothing: a device of others can still tell it is linked.
     */
    public suspend fun setChosenStatus(status: ShownStatus): Outcome<AccountSettingsRefusal>

    /**
     * Takes over the [old] settings this device kept on its own (docs/modules/self-room.md §3.1): each counts only if no
     * device of the account ever set it, so doing it twice, or weeks after the other devices, changes nothing more.
     */
    public suspend fun takeOver(old: AccountSettings): Outcome<AccountSettingsRefusal>
}
