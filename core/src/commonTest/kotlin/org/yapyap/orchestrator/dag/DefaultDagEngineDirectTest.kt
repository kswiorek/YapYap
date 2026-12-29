package org.yapyap.orchestrator.dag

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.RelationValue
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.protocol.envelopes.SettingEntry
import org.yapyap.protocol.envelopes.SettingKeys
import org.yapyap.testfixtures.FakeLocalConfirmation
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/** The engine's `DIRECT` rules (docs/modules/friends/friends.md §3.3, §3.5): the genesis shape, outsiders, the mint. */
class DefaultDagEngineDirectTest {
    private val local = AccountId("local")
    private val peer = AccountId("peer")
    private val outsider = AccountId("outsider")
    private val localDevice = PeerId("local-device")
    private val peerDevice = PeerId("peer-device")
    private val outsiderDevice = PeerId("outsider-device")

    private var provisional = false
    private val reader: IdentityReader = object : IdentityReader by FakeLocalConfirmation() {
        override suspend fun getAllAccountIds(): Set<AccountId> = setOf(local, peer, outsider)
        override suspend fun isDeviceProvisional(deviceId: PeerId): Boolean = provisional
    }
    private val dag = DagHarness(local, localDevice, identityReader = reader, derivedRooms = true)
    private val engine = dag.engine
    private val clock = dag.clock
    private val crypto = dag.crypto

    @AfterTest
    fun closeDb() = dag.close()

    private suspend fun room() = DerivedRoom.Direct.of(crypto, DirectPair(local, peer))

    private suspend fun dmId(): RoomId = RoomIds.directRoomId(crypto, local, peer)

    private fun directGenesis(
        roomId: RoomId,
        author: AccountId = peer,
        device: PeerId = peerDevice,
        event: RoomEventPayload.RoomCreated = RoomEventPayload.RoomCreated(
            listOf(local, peer),
            "",
            RoomType.DIRECT,
            null
        ),
        prevIds: List<MessageId> = emptyList(),
    ) = dag.roomEvent(roomId, prevIds, event.encode(), author, device)

    @Test
    fun ingest_validDirectGenesisByEitherSide_isVerified() = runTest {
        assertEquals(VerificationState.VERIFIED, dag.stateOf(directGenesis(dmId())))
        assertEquals(VerificationState.VERIFIED, dag.stateOf(directGenesis(dmId(), author = local, device = localDevice)))
    }

    @Test
    fun ingest_malformedDirectGenesis_isRejected() = runTest {
        val room = dmId()
        val malformed = listOf(
            RoomEventPayload.RoomCreated(listOf(local, peer, outsider), "", RoomType.DIRECT, null),
            RoomEventPayload.RoomCreated(listOf(peer), "", RoomType.DIRECT, null),
            RoomEventPayload.RoomCreated(listOf(peer, peer), "", RoomType.DIRECT, null),
            RoomEventPayload.RoomCreated(listOf(local, peer), "", RoomType.DIRECT, SpaceId(RoomId(Uuid.random()))),
            RoomEventPayload.RoomCreated(listOf(local, peer), "", RoomType.DIRECT, null, owner = local),
            RoomEventPayload.RoomCreated(
                listOf(local, peer), "", RoomType.DIRECT, null,
                settings = listOf(SettingEntry(SettingKeys.ARCHIVED, SettingKeys.ARCHIVED_TRUE)),
            ),
            RoomEventPayload.RoomCreated(listOf(local, peer), "", RoomType.DIRECT, null, bans = listOf(outsider)),
        )
        malformed.forEachIndexed { index, event ->
            assertEquals(VerificationState.REJECTED, dag.stateOf(directGenesis(room, event = event)), "case $index")
        }
    }

    @Test
    fun ingest_directGenesisUnderAnotherPairsId_isRejected() = runTest {
        val otherPair = RoomIds.directRoomId(crypto, peer, outsider)

        assertEquals(VerificationState.REJECTED, dag.stateOf(directGenesis(otherPair)))
    }

    @Test
    fun ingest_directGenesisUnderRandomId_isRejected() = runTest {
        assertEquals(VerificationState.REJECTED, dag.stateOf(directGenesis(RoomId(Uuid.random()))))
    }

    @Test
    fun ingest_directRoomCreatedWithParents_isRejected() = runTest {
        val room = dmId()
        val genesis = directGenesis(room)
        engine.ingest(genesis)

        assertEquals(VerificationState.REJECTED, dag.stateOf(directGenesis(room, prevIds = listOf(genesis.messageId))))
    }

    @Test
    fun ingest_outsiderNodesBeforeAnyGenesis_areRejected() = runTest {
        val room = dmId()
        val nodes = listOf(
            dag.text(room, author = outsider, device = outsiderDevice, prevIds = listOf(MessageId(Uuid.random()))),
            directGenesis(room, author = outsider, device = outsiderDevice),
            DagPayload.RoomEvent(
                messageId = MessageId(Uuid.random()),
                roomId = room,
                senderAccountId = outsider,
                authorDeviceId = outsiderDevice,
                prevIds = listOf(MessageId(Uuid.random())),
                createdAt = clock.now(),
                eventBytes = RoomEventPayload.MemberAdd(outsider).encode(),
                authorSignature = byteArrayOf(0x01, 0x02, 0x03),
            ),
        )
        nodes.forEach { assertEquals(VerificationState.REJECTED, dag.stateOf(it), it::class.simpleName) }
    }

    @Test
    fun ingest_outsiderTextAfterTheGenesis_isRejected() = runTest {
        val room = dmId()
        val genesis = directGenesis(room)
        engine.ingest(genesis)

        assertEquals(
            VerificationState.REJECTED,
            dag.stateOf(dag.text(room, author = outsider, device = outsiderDevice, prevIds = listOf(genesis.messageId))),
        )
    }

    @Test
    fun ingest_twoGenesesThenAMergingNode_allVerifiedAndComplete() = runTest {
        val room = dmId()
        val first = directGenesis(room)
        val second = directGenesis(room, author = local, device = localDevice)
        engine.ingest(first)
        engine.ingest(second)
        val onFirst = dag.text(room, author = peer, device = peerDevice, prevIds = listOf(first.messageId))
        val onSecond = dag.text(room, author = local, device = localDevice, prevIds = listOf(second.messageId))
        engine.ingest(onFirst)
        engine.ingest(onSecond)

        clock.advanceBy(1L.seconds)
        val merge = engine.append(room, MessageDraft.Text("merge"))

        assertEquals(setOf(onFirst.messageId, onSecond.messageId), merge.prevIds.toSet())
        listOf(first, second, onFirst, onSecond, merge).forEach {
            val row = assertNotNull(dag.stored(it.messageId))
            assertEquals(VerificationState.VERIFIED, row.verificationState)
            assertEquals(true, row.ancestryComplete)
        }
    }

    @Test
    fun ingest_relationSetWithUnknownValue_isUnsupported() = runTest {
        val room = dmId()
        val genesis = directGenesis(room)
        engine.ingest(genesis)
        // kind byte, a value byte this version does not know, then the empty extension block
        val bytes = RoomEventPayload.RelationSet(RelationValue.NONE).encode().also { it[1] = 0x7F }
        val relation = DagPayload.RoomEvent(
            messageId = MessageId(Uuid.random()),
            roomId = room,
            senderAccountId = peer,
            authorDeviceId = peerDevice,
            prevIds = listOf(genesis.messageId),
            createdAt = clock.now(),
            eventBytes = bytes,
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
        )

        assertEquals(VerificationState.UNSUPPORTED, dag.stateOf(relation))
    }

    @Test
    fun ensureDerivedGenesis_noGenesis_mintsTheDirectGenesisOfThePair() = runTest {
        val minted = assertNotNull(engine.ensureDerivedGenesis(room()))

        assertEquals(dmId(), minted.roomId)
        assertEquals(emptyList(), minted.prevIds)
        val event = assertIs<RoomEventPayload.RoomCreated>(minted.decodeEvent())
        assertEquals(RoomType.DIRECT, event.roomType)
        assertEquals(setOf(local, peer), event.initialMemberIds.toSet())
        assertEquals(VerificationState.VERIFIED, dag.stored(minted.messageId)?.verificationState)
    }

    @Test
    fun ensureDerivedGenesis_mintedGenesis_passesTheIngestCheck() = runTest {
        val minted = assertNotNull(engine.ensureDerivedGenesis(room()))
        val other = DagHarness(peer, peerDevice, identityReader = reader, derivedRooms = true)

        other.use { assertEquals(VerificationState.VERIFIED, it.stateOf(minted)) }
    }

    @Test
    fun ensureDerivedGenesis_calledTwice_mintsOnce() = runTest {
        assertNotNull(engine.ensureDerivedGenesis(room()))

        assertNull(engine.ensureDerivedGenesis(room()))
    }

    @Test
    fun ensureDerivedGenesis_peerGenesisStored_mintsNothing() = runTest {
        engine.ingest(directGenesis(dmId()))

        assertNull(engine.ensureDerivedGenesis(room()))
    }

    @Test
    fun ensureDerivedGenesis_onlyOrphansStored_mintsAndAppendChainsOnIt() = runTest {
        val room = dmId()
        engine.ingest(dag.text(room, author = peer, device = peerDevice, prevIds = listOf(MessageId(Uuid.random()))))

        val minted = assertNotNull(engine.ensureDerivedGenesis(room()))
        val reply = engine.append(room, MessageDraft.Text("reply"))

        assertEquals(listOf(minted.messageId), reply.prevIds)
    }

    @Test
    fun ensureDerivedGenesis_whileProvisional_isRefused() = runTest {
        provisional = true

        assertFailsWith<DagException.LocalDeviceUnconfirmed> { engine.ensureDerivedGenesis(room()) }
    }

    @Test
    fun ensureDerivedGenesis_roomOfOthers_fails() = runTest {
        val others = DerivedRoom.Direct.of(crypto, DirectPair(peer, outsider))

        assertFailsWith<IllegalArgumentException> { engine.ensureDerivedGenesis(others) }
    }

    @Test
    fun createRoom_directType_fails() = runTest {
        assertFailsWith<IllegalArgumentException> {
            engine.createRoom(RoomCreatedDraft(setOf(local, peer), "", RoomType.DIRECT))
        }
    }
}
