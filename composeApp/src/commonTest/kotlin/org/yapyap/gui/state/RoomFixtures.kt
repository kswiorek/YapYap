package org.yapyap.gui.state

import org.yapyap.orchestrator.runtime.identity.AccountAvailability
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.identity.AvailabilityLabel
import org.yapyap.orchestrator.runtime.identity.DeviceView
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.message.RoomPreview
import org.yapyap.orchestrator.runtime.room.RoomDetails
import org.yapyap.orchestrator.runtime.room.RoomMemberView
import org.yapyap.orchestrator.runtime.space.SpaceDetails
import org.yapyap.orchestrator.runtime.space.SpaceMemberView
import org.yapyap.orchestrator.runtime.space.SpaceRoleView
import org.yapyap.orchestrator.runtime.space.SpaceRoomView
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.JoinPolicy
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.envelopes.MessageAttachment
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** Rooms, room rows, messages, spaces and accounts for the GUI tests: each builder names only what a test cares about. */
object RoomFixtures {
    val me = AccountId("me")

    fun member(account: AccountId, status: RoomMemberStatus = RoomMemberStatus.ACTIVE) =
        RoomMemberView(account, RoomMemberRole.MEMBER, status)

    /** A room nobody wrote in, without members: a standalone text channel unless said otherwise. */
    fun room(
        name: String = "General",
        type: RoomType = RoomType.TEXT_CHANNEL,
        spaceId: SpaceId? = null,
        archived: Boolean = false,
        accessBits: Set<AccessBit> = setOf(AccessBit.READ, AccessBit.WRITE),
        members: List<RoomMemberView> = emptyList(),
        directAccount: AccountId? = null,
        ownContent: Boolean = false,
        othersContent: Boolean = false,
        ownStart: Boolean = false,
        id: RoomId = RoomId(Uuid.random()),
    ) = RoomDetails(
        id, name, type, spaceId, archived, members, accessBits, hasNewerContent = false, directAccount = directAccount,
        ownContent = ownContent, othersContent = othersContent, ownStart = ownStart,
    )

    /** A DM of [me] with [other]. */
    fun dm(other: AccountId, own: Boolean = false, others: Boolean = false) = room(
        name = "", type = RoomType.DIRECT, members = listOf(member(me), member(other)), directAccount = other,
        ownContent = own, othersContent = others,
    )

    /** A group room of [me] and [others]. */
    fun group(
        vararg others: AccountId,
        name: String = "",
        own: Boolean = false,
        start: Boolean = false,
        type: RoomType = RoomType.TEXT_CHANNEL,
        spaceId: SpaceId? = null,
        removed: Set<AccountId> = emptySet(),
    ) = room(
        name = name, type = type, spaceId = spaceId, ownContent = own, ownStart = start,
        members = listOf(member(me)) +
            others.map { member(it, if (it in removed) RoomMemberStatus.REMOVED else RoomMemberStatus.ACTIVE) },
    )

    /** A row of the room list. */
    fun item(
        details: RoomDetails = room(),
        placement: RoomPlacement = RoomPlacement.MAIN,
        preview: RoomPreview? = null,
        title: String = details.name,
        muted: Boolean = false,
        hidden: Boolean = false,
        unread: Boolean = false,
        mentions: Int = 0,
    ) = RoomListItem(
        details = details,
        preview = preview,
        pinned = false,
        muted = muted,
        hidden = hidden,
        unread = unread,
        mentions = mentions,
        title = title,
        placement = placement,
    )

    /** A text message. */
    fun text(
        text: String = "hi",
        from: AccountId = AccountId("alice"),
        id: MessageId = MessageId(Uuid.random()),
        at: Instant = Instant.fromEpochMilliseconds(0),
        attachments: List<MessageAttachment> = emptyList(),
        threadRoot: MessageId? = null,
        threadName: String? = null,
    ) = MessageDisplayItem.Text(id, from, at, text, attachments, threadRoot = threadRoot, threadName = threadName)

    fun preview(item: MessageDisplayItem.Text = text()) =
        RoomPreview(item.messageId, item.accountId, item.timestamp, item)

    /** A space the local account administers, without roles, members or rooms. */
    fun space(
        rooms: List<SpaceRoomView> = emptyList(),
        name: String = "Club",
        archived: Boolean = false,
        joinPolicy: JoinPolicy = JoinPolicy.OPEN,
        localRole: RoomMemberRole = RoomMemberRole.ADMIN,
        members: List<SpaceMemberView> = emptyList(),
        roles: List<SpaceRoleView> = emptyList(),
        defaultRoleId: RoleId = RoleId(Uuid.random()),
        spaceId: SpaceId = SpaceId(RoomId(Uuid.random())),
    ) = SpaceDetails(
        spaceId = spaceId,
        name = name,
        archived = archived,
        joinPolicy = joinPolicy,
        localRole = localRole,
        defaultRoleId = defaultRoleId,
        roles = roles,
        metadata = emptyMap(),
        media = emptyMap(),
        members = members,
        rooms = rooms,
    )

    fun account(
        id: AccountId,
        name: String = id.id,
        online: Boolean = false,
        status: IdentityStatus = IdentityStatus.ACTIVE,
        local: Boolean = false,
        devices: List<DeviceView> = emptyList(),
    ) = AccountView(
        accountId = id,
        displayName = name,
        role = AccountRole.MEMBER,
        status = status,
        isLocal = local,
        availability = AccountAvailability(if (online) AvailabilityLabel.ONLINE else AvailabilityLabel.OFFLINE, null),
        devices = devices,
    )

    /** The device the tests run on. */
    val localDevice = DeviceView(
        deviceId = PeerId("mine"),
        torEndpoint = null,
        deviceType = DeviceType.entries.first(),
        status = IdentityStatus.ACTIVE,
        isLocal = true,
        provisional = false,
        offeredIceServerUrls = emptyList(),
    )
}
