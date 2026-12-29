package org.yapyap.orchestrator.runtime.settings

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.ShownStatus
import org.yapyap.protocol.SpaceRailEntry
import kotlin.time.Instant

/** The local account's private settings, the same on all its devices. */
public data class AccountSettings(
    /** Rooms kept out of the lists. Not `RoomDetails.archived`, which is a room's being read-only for everyone. */
    val hiddenRooms: Set<RoomId> = emptySet(),
    val mutedRooms: Set<RoomId> = emptySet(),
    val pinnedRooms: Set<RoomId> = emptySet(),
    /** The user's order of their spaces; it may name spaces the account is no longer in, and lack new ones. */
    val spaceRail: List<SpaceRailEntry> = emptyList(),
    /** Days a further friend request of an account whose request was declined is held back; null while never set. */
    val friendRequestCooldownDays: Int? = null,
    /** When the newest friend request the user has seen of an account was sent. */
    val seenFriendRequests: Map<AccountId, Instant> = emptyMap(),
    /** What the user chose to be shown to others as; [ShownStatus.ONLINE] unless they did, which follows how the devices are used. */
    val chosenStatus: ShownStatus = ShownStatus.ONLINE,
)

public enum class AccountSettingsRefusal {
    /** This device is not confirmed by the global chain yet, or still syncing the self room. */
    NOT_READY,
}
