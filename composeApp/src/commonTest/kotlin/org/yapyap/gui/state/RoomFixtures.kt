package org.yapyap.gui.state

import org.yapyap.orchestrator.runtime.identity.AccountAvailability
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.identity.AvailabilityLabel
import org.yapyap.orchestrator.runtime.message.RoomPreview
import org.yapyap.orchestrator.runtime.room.RoomDetails
import org.yapyap.orchestrator.runtime.room.RoomMemberView
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import kotlin.uuid.Uuid

/** Rooms, members and accounts for the placement, picker and friends tests. */
object RoomFixtures {
    val me = AccountId("me")

    fun member(account: AccountId, status: RoomMemberStatus = RoomMemberStatus.ACTIVE) =
        RoomMemberView(account, RoomMemberRole.MEMBER, status)

    /** A DM of [me] with [other]. */
    fun dm(other: AccountId, own: Boolean = false, others: Boolean = false) = RoomDetails(
        RoomId(Uuid.random()), "", RoomType.DIRECT, null, false,
        listOf(member(me), member(other)), setOf(AccessBit.READ, AccessBit.WRITE), false,
        directAccount = other, ownContent = own, othersContent = others, ownStart = false,
    )

    /** A standalone group room of [me] and [others]. */
    fun group(
        vararg others: AccountId,
        name: String = "",
        own: Boolean = false,
        start: Boolean = false,
        type: RoomType = RoomType.TEXT_CHANNEL,
        spaceId: SpaceId? = null,
        removed: Set<AccountId> = emptySet(),
    ) = RoomDetails(
        RoomId(Uuid.random()), name, type, spaceId, false,
        listOf(member(me)) + others.map { member(it, if (it in removed) RoomMemberStatus.REMOVED else RoomMemberStatus.ACTIVE) },
        setOf(AccessBit.READ, AccessBit.WRITE), false,
        directAccount = null, ownContent = own, othersContent = false, ownStart = start,
    )

    fun account(
        id: AccountId,
        name: String,
        online: Boolean = false,
        status: IdentityStatus = IdentityStatus.ACTIVE,
        local: Boolean = false,
    ) = AccountView(
        accountId = id,
        displayName = name,
        role = AccountRole.MEMBER,
        status = status,
        isLocal = local,
        availability = AccountAvailability(if (online) AvailabilityLabel.ONLINE else AvailabilityLabel.OFFLINE, null),
        devices = emptyList(),
    )

    fun item(details: RoomDetails, placement: RoomPlacement = RoomPlacement.MAIN, preview: RoomPreview? = null) =
        RoomListItem(
            details = details,
            preview = preview,
            pinned = false,
            muted = false,
            hidden = false,
            unread = false,
            mentionDot = false,
            title = details.name,
            placement = placement,
        )
}
