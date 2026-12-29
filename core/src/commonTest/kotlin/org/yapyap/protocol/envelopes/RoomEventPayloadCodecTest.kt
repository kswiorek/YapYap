package org.yapyap.protocol.envelopes

import org.yapyap.orchestrator.dag.RoomCreatedDraft
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccessBits
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.ByteReader
import org.yapyap.protocol.ByteWriter
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MAX_WIRE_ID_LIST
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.ShownStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.SpaceRailEntry
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Instant
import kotlin.uuid.Uuid

class RoomEventPayloadCodecTest {
    private val extensionBlock = byteArrayOf(0, 1, 0x40, 0x00, 0, 2, 7, 9)
    private val unknownTags = listOf(WireExtension(0x4000, byteArrayOf(7, 9)))

    private val cause = MessageId(Uuid.random())
    private val roomId = RoomId(Uuid.random())
    private val mediaRef = MediaRef(FileId("ab".repeat(32)), "image/png", 10, null)
    private val entries = listOf(MetadataEntry("name", "n"), MetadataEntry("topic", null))
    private val media = listOf(MediaEntry("avatar", mediaRef), MediaEntry("bg", null))
    private val bits = AccessBits.of(setOf(AccessBit.READ, AccessBit.PIN))

    private val accountSettings = RoomFlag.entries.flatMap { flag ->
        listOf(true, false).map { AccountSetting.RoomFlagSet(flag, roomId, it) }
    } + listOf(
        AccountSetting.SpaceRail(emptyList()),
        AccountSetting.SpaceRail(
            listOf(
                SpaceRailEntry.Space(SpaceId(roomId)),
                SpaceRailEntry.Folder("f", listOf(SpaceId(RoomId(Uuid.random())), SpaceId(roomId)), "Work", "#102030"),
                SpaceRailEntry.Folder("g", emptyList(), name = null, colour = null),
            ),
        ),
        AccountSetting.FriendRequestCooldown(30),
        AccountSetting.FriendRequestSeen(AccountId("ab".repeat(32)), Instant.fromEpochMilliseconds(1_700_000_000_123)),
        AccountSetting.ChosenStatus(ShownStatus.ONLINE),
        AccountSetting.ChosenStatus(ShownStatus.AWAY),
        AccountSetting.ChosenStatus(ShownStatus.OFFLINE),
        AccountSetting.Unknown(0x55, byteArrayOf(1, 2, 3)),
    )

    private val withoutCause: List<RoomEventPayload> = listOf(
        RoomEventPayload.RoomCreated(listOf(AccountId("a")), "room", RoomType.TEXT_CHANNEL, null),
        RoomEventPayload.RoomCreated(
            initialMemberIds = listOf(AccountId("a"), AccountId("b")),
            roomName = "control",
            roomType = RoomType.SPACE_CONTROL,
            spaceId = SpaceId(roomId),
            owner = AccountId("b"),
            settings = listOf(SettingEntry(SettingKeys.JOIN_POLICY, SettingKeys.JOIN_POLICY_OPEN)),
            bans = listOf(AccountId("x")),
        ),
        RoomEventPayload.MemberAdd(AccountId("a")),
        RoomEventPayload.MemberRemove(AccountId("a"), AccountId("b")),
        RoomEventPayload.AddAdmin(AccountId("a")),
        RoomEventPayload.RemoveAdmin(AccountId("a")),
        RoomEventPayload.MemberInvite(AccountId("a")),
        RoomEventPayload.MemberJoin(),
        RoomEventPayload.MemberBan(AccountId("a")),
        RoomEventPayload.MemberUnban(AccountId("a")),
        RoomEventPayload.SetAccess(AccountId("a"), bits),
        RoomEventPayload.SettingSet("archived", "true"),
        RoomEventPayload.SettingSet("archived", null),
        RoomEventPayload.SpaceMetadataSet(entries, media),
        RoomEventPayload.SpaceRoomLink(roomId, RoomType.VOICE_CHANNEL),
        RoomEventPayload.SpaceRoomAccessSet(roomId, RoleId(Uuid.random()), bits),
        RoomEventPayload.SpaceRoomSettingSet(roomId, "defaultBits", "03"),
        RoomEventPayload.SpaceRoomMetadataSet(roomId, entries, media),
        RoomEventPayload.RoleCreated(RoleId(Uuid.random()), entries),
        RoomEventPayload.RoleMetadataSet(RoleId(Uuid.random()), entries),
        RoomEventPayload.RoleAssign(AccountId("a"), RoleId(Uuid.random())),
        RoomEventPayload.RoleUnassign(AccountId("a"), RoleId(Uuid.random())),
        RoomEventPayload.RoleDeleted(RoleId(Uuid.random())),
        RoomEventPayload.RoomCreated(listOf(AccountId("a"), AccountId("b")), "", RoomType.DIRECT, null),
        RoomEventPayload.SelfRoomCreated(),
        RoomEventPayload.AccountSettingsSet(accountSettings),
        RoomEventPayload.AccountSettingsSet(accountSettings, initial = true),
    ) + RelationValue.entries.filter { it != RelationValue.UNSUPPORTED }.map { RoomEventPayload.RelationSet(it) }

    private val withCause: List<RoomEventPayload> = listOf(
        RoomEventPayload.MemberAdd(AccountId("a"), cause),
        RoomEventPayload.MemberRemove(AccountId("a"), AccountId("b"), cause),
        RoomEventPayload.AddAdmin(AccountId("a"), cause),
        RoomEventPayload.RemoveAdmin(AccountId("a"), cause),
        RoomEventPayload.MemberInvite(AccountId("a"), cause),
        RoomEventPayload.MemberBan(AccountId("a"), cause),
        RoomEventPayload.MemberUnban(AccountId("a"), cause),
        RoomEventPayload.SetAccess(AccountId("a"), bits, cause),
        RoomEventPayload.SettingSet("joinPolicy", "closed", cause),
    )

    private val everyKind: List<RoomEventPayload> = withoutCause + withCause

    /** Kinds whose encoding carries no extension block, so a block can be appended. */
    private val plainKinds: List<RoomEventPayload> =
        withoutCause.filterNot { it is RoomEventPayload.RoomCreated && it.spaceId != null }

    private fun RoomEventPayload.unknownExtensions(): List<WireExtension> = when (this) {
        is RoomEventPayload.RoomCreated -> unknownExtensions
        is RoomEventPayload.MemberAdd -> unknownExtensions
        is RoomEventPayload.MemberRemove -> unknownExtensions
        is RoomEventPayload.AddAdmin -> unknownExtensions
        is RoomEventPayload.RemoveAdmin -> unknownExtensions
        is RoomEventPayload.MemberInvite -> unknownExtensions
        is RoomEventPayload.MemberJoin -> unknownExtensions
        is RoomEventPayload.MemberBan -> unknownExtensions
        is RoomEventPayload.MemberUnban -> unknownExtensions
        is RoomEventPayload.SetAccess -> unknownExtensions
        is RoomEventPayload.SettingSet -> unknownExtensions
        is RoomEventPayload.SpaceMetadataSet -> unknownExtensions
        is RoomEventPayload.SpaceRoomLink -> unknownExtensions
        is RoomEventPayload.SpaceRoomAccessSet -> unknownExtensions
        is RoomEventPayload.SpaceRoomSettingSet -> unknownExtensions
        is RoomEventPayload.SpaceRoomMetadataSet -> unknownExtensions
        is RoomEventPayload.RoleCreated -> unknownExtensions
        is RoomEventPayload.RoleMetadataSet -> unknownExtensions
        is RoomEventPayload.RoleAssign -> unknownExtensions
        is RoomEventPayload.RoleUnassign -> unknownExtensions
        is RoomEventPayload.RoleDeleted -> unknownExtensions
        is RoomEventPayload.RelationSet -> unknownExtensions
        is RoomEventPayload.SelfRoomCreated -> unknownExtensions
        is RoomEventPayload.AccountSettingsSet -> unknownExtensions
        is RoomEventPayload.Unknown -> error("not a known kind")
    }

    private fun roomCreatedWithTypeByte(type: Byte): ByteArray {
        val bytes = RoomEventPayload.RoomCreated(emptyList(), "room", RoomType.TEXT_CHANNEL, null).encode()
        // the room type is followed only by the absent-spaceId flag
        return bytes.copyOf().also { it[it.size - 2] = type }
    }

    @Test
    fun decode_relationSetWithUnknownValue_readsAsUnsupported() {
        val bytes = byteArrayOf(22, 0x7F)

        val decoded = RoomEventPayload.decode(bytes)

        assertEquals(RoomEventPayload.RelationSet(RelationValue.UNSUPPORTED), decoded)
    }

    @Test
    fun decode_relationSetWithNegativeValueByte_readsAsUnsupported() {
        val decoded = RoomEventPayload.decode(byteArrayOf(22, -1))

        assertEquals(RoomEventPayload.RelationSet(RelationValue.UNSUPPORTED), decoded)
    }

    @Test
    fun encode_selfRoomKinds_useWireValues23And24() {
        assertEquals(23, RoomEventPayload.SelfRoomCreated().encode()[0])
        assertEquals(24, RoomEventPayload.AccountSettingsSet(accountSettings).encode()[0])
    }

    @Test
    fun roomCreated_selfType_fails() {
        assertFailsWith<IllegalArgumentException> {
            RoomEventPayload.RoomCreated(listOf(AccountId("a")), "", RoomType.SELF, null)
        }
    }

    @Test
    fun roomCreatedDecode_selfTypeByte_isNoSelfRoom() {
        val decoded = RoomEventPayload.RoomCreated.decode(roomCreatedWithTypeByte(RoomType.SELF.wireValue))

        assertEquals(RoomType.UNSUPPORTED, decoded.roomType)
    }

    @Test
    fun accountSettingDecode_statusOfALaterVersion_isUnknown() {
        val setting = byteArrayOf(7, 0, 1, 99)
        assertEquals(AccountSetting.Unknown(7, byteArrayOf(99)), AccountSetting.read(ByteReader(setting)))
    }

    @Test
    fun accountSettingDecode_valueWithTrailingBytes_fails() {
        val setting = ByteWriter(8).also {
            it.writeByte(5)
            it.writeShort(3)
            it.writeBytes(byteArrayOf(0, 30, 1))
        }.toByteArray()

        assertFailsWith<IllegalArgumentException> { AccountSetting.read(ByteReader(setting)) }
    }

    @Test
    fun accountSettingsSet_countOutOfBounds_fails() {
        val setting = AccountSetting.FriendRequestCooldown(1)
        val limit = RoomEventPayload.AccountSettingsSet.MAX_SETTINGS

        assertFailsWith<IllegalArgumentException> { RoomEventPayload.AccountSettingsSet(emptyList()) }
        assertFailsWith<IllegalArgumentException> { RoomEventPayload.AccountSettingsSet(List(limit + 1) { setting }) }
        val counted = byteArrayOf(24, 0) + ByteWriter(4).also { it.writeInt(limit + 1) }.toByteArray() +
                ByteArray(5 * (limit + 1))
        assertFailsWith<IllegalArgumentException> { RoomEventPayload.decode(counted) }
    }

    @Test
    fun spaceRail_largestAllowed_roundTrips() {
        val text = "x".repeat(AccountSetting.MAX_FOLDER_TEXT_BYTES)
        val spaces = List(AccountSetting.MAX_RAIL_SPACES) { SpaceId(RoomId(Uuid.random())) }
        val folders = spaces.chunked(AccountSetting.MAX_RAIL_SPACES / AccountSetting.MAX_RAIL_FOLDERS)
            .map { SpaceRailEntry.Folder(text, it, text, text) }
        val event = RoomEventPayload.AccountSettingsSet(listOf(AccountSetting.SpaceRail(folders)))

        assertEquals(event, RoomEventPayload.decode(event.encode()))
    }

    @Test
    fun encode_relationSetUnsupported_throws() {
        assertFailsWith<IllegalArgumentException> { RoomEventPayload.RelationSet(RelationValue.UNSUPPORTED).encode() }
    }

    @Test
    fun decode_unknownKindByte_yieldsUnknownThatEncodesBack() {
        val bytes = byteArrayOf(0x55, 1, 2, 3)

        val decoded = RoomEventPayload.decode(bytes)

        assertIs<RoomEventPayload.Unknown>(decoded)
        assertEquals(0x55.toByte(), decoded.kindWire)
        assertContentEquals(bytes, decoded.encode())
        assertEquals(RoomEventPayload.Unknown(0x55, bytes), decoded)
    }

    @Test
    fun decode_bodyWithUnknownExtensions_roundTripsByteForByte() {
        plainKinds.forEach { event ->
            val bytes = event.encode() + extensionBlock

            val decoded = RoomEventPayload.decode(bytes)

            assertContentEquals(bytes, decoded.encode(), event::class.simpleName)
            assertEquals(unknownTags, decoded.unknownExtensions(), event::class.simpleName)
        }
    }

    @Test
    fun decode_bodyWithoutExtensionBlock_hasNoUnknownExtensions() {
        everyKind.forEach { event ->
            val decoded = RoomEventPayload.decode(event.encode())

            assertEquals(emptyList(), decoded.unknownExtensions(), event::class.simpleName)
            assertContentEquals(event.encode(), decoded.encode(), event::class.simpleName)
        }
    }

    @Test
    fun encode_roleKinds_useWireValues17To21() {
        val roleId = RoleId(Uuid.random())
        val kinds = listOf(
            RoomEventPayload.RoleCreated(roleId, entries),
            RoomEventPayload.RoleMetadataSet(roleId, entries),
            RoomEventPayload.RoleAssign(AccountId("a"), roleId),
            RoomEventPayload.RoleUnassign(AccountId("a"), roleId),
            RoomEventPayload.RoleDeleted(roleId),
        ).map { it.encode()[0] }

        assertEquals(listOf<Byte>(17, 18, 19, 20, 21), kinds)
    }

    @Test
    fun decode_explicitEmptyExtensionBlock_fails() {
        everyKind.forEach { event ->
            assertFailsWith<IllegalArgumentException>(event::class.simpleName) {
                RoomEventPayload.decode(event.encode() + byteArrayOf(0, 0))
            }
        }
    }

    @Test
    fun roomCreatedDecode_unknownRoomTypeByte_yieldsUnsupported() {
        listOf<Byte>(0x40, 5).forEach { type ->
            val decoded = RoomEventPayload.RoomCreated.decode(roomCreatedWithTypeByte(type))

            assertEquals(RoomType.UNSUPPORTED, decoded.roomType, "type $type")
        }
    }

    @Test
    fun roomCreatedEncode_unsupportedRoomType_fails() {
        val event = RoomEventPayload.RoomCreated(emptyList(), "room", RoomType.UNSUPPORTED, null)

        assertFailsWith<IllegalArgumentException> { event.encode() }
    }

    @Test
    fun roomCreatedDraft_unsupportedRoomType_fails() {
        assertFailsWith<IllegalArgumentException> {
            RoomCreatedDraft(emptySet(), "room", RoomType.UNSUPPORTED)
        }
    }

    @Test
    fun decode_everyKind_roundTripsEqualAndCanonical() {
        everyKind.forEach { event ->
            val decoded = RoomEventPayload.decode(event.encode())

            assertEquals(event, decoded, event::class.simpleName)
            assertContentEquals(event.encode(), decoded.encode(), event::class.simpleName)
        }
    }

    @Test
    fun decode_causeWithUnknownExtensions_keepsBoth() {
        val event = RoomEventPayload.MemberBan(AccountId("a"), cause, unknownTags)

        val decoded = RoomEventPayload.decode(event.encode())

        assertEquals(event, decoded)
        assertContentEquals(event.encode(), decoded.encode())
    }

    @Test
    fun decode_wrongSizedCause_fails() {
        val bytes = RoomEventPayload.MemberAdd(AccountId("a")).encode() + byteArrayOf(0, 1, 0, 1, 0, 3, 1, 2, 3)

        assertFailsWith<IllegalArgumentException> { RoomEventPayload.decode(bytes) }
    }

    @Test
    fun constructor_unknownExtensionUsingTheCauseTag_fails() {
        assertFailsWith<IllegalArgumentException> {
            RoomEventPayload.MemberAdd(AccountId("a"), null, listOf(WireExtension(1, byteArrayOf(1))))
        }
    }

    @Test
    fun decode_storedShapeOfChangedKinds_decodesWithDefaults() {
        val target = ByteWriter(16).also { it.writeString("a") }.toByteArray()
        val noSuccessor = ByteWriter(16).also { it.writeString("a"); it.writeNullableString(null) }.toByteArray()

        assertEquals(RoomEventPayload.MemberAdd(AccountId("a")), RoomEventPayload.decode(byteArrayOf(2) + target))
        assertEquals(
            RoomEventPayload.MemberRemove(AccountId("a"), null),
            RoomEventPayload.decode(byteArrayOf(3) + noSuccessor),
        )
        assertEquals(RoomEventPayload.AddAdmin(AccountId("a")), RoomEventPayload.decode(byteArrayOf(4) + target))
        assertEquals(RoomEventPayload.RemoveAdmin(AccountId("a")), RoomEventPayload.decode(byteArrayOf(5) + target))
    }

    @Test
    fun decode_storedShapeOfRoomCreated_decodesWithDefaults() {
        val writer = ByteWriter(32)
        writer.writeByte(1)
        writer.writeInt(1)
        writer.writeString("a")
        writer.writeString("room")
        writer.writeByte(RoomType.TEXT_CHANNEL.wireValue)
        writer.writeNullableUuid(null)

        val decoded = RoomEventPayload.decode(writer.toByteArray())

        assertIs<RoomEventPayload.RoomCreated>(decoded)
        assertEquals(null, decoded.owner)
        assertEquals(emptyList(), decoded.settings)
        assertEquals(emptyList(), decoded.bans)
        assertEquals(null, decoded.spaceId)
    }

    @Test
    fun roomCreated_moreBansThanTheWireBound_fails() {
        assertFailsWith<IllegalArgumentException> {
            RoomEventPayload.RoomCreated(
                listOf(AccountId("a")), "r", RoomType.TEXT_CHANNEL, null,
                bans = List(MAX_WIRE_ID_LIST + 1) { AccountId("b$it") },
            )
        }
    }

    @Test
    fun roomCreated_unknownExtensionUsingAKnownTag_fails() {
        assertFailsWith<IllegalArgumentException> {
            RoomEventPayload.RoomCreated(
                emptyList(), "r", RoomType.TEXT_CHANNEL, null,
                unknownExtensions = listOf(WireExtension(RoomEventPayload.RoomCreated.TAG_BANS, byteArrayOf())),
            )
        }
    }

    @Test
    fun spaceRoomLinkDecode_unknownRoomType_yieldsUnsupported() {
        val bytes = RoomEventPayload.SpaceRoomLink(roomId, RoomType.TEXT_CHANNEL).encode()
        bytes[bytes.size - 1] = 0x40

        val decoded = RoomEventPayload.decode(bytes)

        assertEquals(RoomType.UNSUPPORTED, (decoded as RoomEventPayload.SpaceRoomLink).roomType)
    }

    @Test
    fun spaceRoomLinkEncode_unsupportedRoomType_fails() {
        assertFailsWith<IllegalArgumentException> {
            RoomEventPayload.SpaceRoomLink(roomId, RoomType.UNSUPPORTED).encode()
        }
    }

    @Test
    fun setAccessDecode_unknownBitsAndLongPadding_keepsBitsAndEquality() {
        val bytes = RoomEventPayload.SetAccess(AccountId("a"), bits).encode()

        val padded = ByteWriter(32).also {
            it.writeByte(10)
            it.writeString("a")
            it.writeByte(3)
            it.writeBytes(byteArrayOf(0b1001, 0, 0))
        }.toByteArray()

        assertEquals(RoomEventPayload.decode(bytes), RoomEventPayload.decode(padded))
        assertContentEquals(bytes, RoomEventPayload.decode(padded).encode())
    }
}
