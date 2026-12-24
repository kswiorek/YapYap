package org.yapyap.orchestrator.dag

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.primitives.DefaultCryptoProvider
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
import org.yapyap.testfixtures.FakeCausalHoldRepository
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeIdentityResolver
import org.yapyap.testfixtures.FakeMessageRepository
import org.yapyap.testfixtures.FakeRoomRepository
import org.yapyap.testfixtures.FakeSignatureProvider
import org.yapyap.testfixtures.InMemoryIdentityStore
import org.yapyap.testfixtures.epochSeconds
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
    private val crypto = DefaultCryptoProvider()
    private val local = AccountId("local")
    private val peer = AccountId("peer")
    private val outsider = AccountId("outsider")
    private val localDevice = PeerId("local-device")
    private val peerDevice = PeerId("peer-device")
    private val outsiderDevice = PeerId("outsider-device")

    private val messageRepo = FakeMessageRepository()
    private val clock = FakeClock(epochSeconds(1_000_000L))
    private var provisional = false
    private val reader = object : IdentityReader by InMemoryIdentityStore() {
        override suspend fun getAllAccountIds(): Set<AccountId> = setOf(local, peer, outsider)
        override suspend fun isDeviceProvisional(deviceId: PeerId): Boolean = provisional
    }
    private val engine = DefaultDagEngine(
        messageRepository = messageRepo,
        causalHoldRepository = FakeCausalHoldRepository(messageRepo),
        roomRepository = FakeRoomRepository(),
        directRooms = DefaultDirectRooms(reader, FakeIdentityResolver(local, localDevice), crypto),
        identityReader = reader,
        localIdentity = FakeIdentityResolver(local, localDevice),
        signatureProvider = FakeSignatureProvider(),
        cryptoProvider = crypto,
        clock = clock,
    )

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
    ) = DagPayload.RoomEvent(
        messageId = MessageId(Uuid.random()),
        roomId = roomId,
        senderAccountId = author,
        authorDeviceId = device,
        prevIds = prevIds,
        createdAt = clock.now(),
        eventBytes = event.encode(),
        authorSignature = byteArrayOf(0x01, 0x02, 0x03),
    )

    private fun text(roomId: RoomId, author: AccountId, device: PeerId, prevIds: List<MessageId>) = DagPayload.Text(
        messageId = MessageId(Uuid.random()),
        roomId = roomId,
        senderAccountId = author,
        authorDeviceId = device,
        authorSignature = byteArrayOf(0x01, 0x02, 0x03),
        prevIds = prevIds,
        createdAt = clock.now(),
        text = "hi",
    )

    private suspend fun stateOf(payload: DagPayload): VerificationState? =
        engine.ingest(payload)?.verificationState ?: messageRepo.findById(payload.messageId)?.verificationState

    @Test
    fun ingest_validDirectGenesisByEitherSide_isVerified() = runTest {
        assertEquals(VerificationState.VERIFIED, stateOf(directGenesis(dmId())))
        assertEquals(VerificationState.VERIFIED, stateOf(directGenesis(dmId(), author = local, device = localDevice)))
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
            assertEquals(VerificationState.REJECTED, stateOf(directGenesis(room, event = event)), "case $index")
        }
    }

    @Test
    fun ingest_directGenesisUnderAnotherPairsId_isRejected() = runTest {
        val otherPair = RoomIds.directRoomId(crypto, peer, outsider)

        assertEquals(VerificationState.REJECTED, stateOf(directGenesis(otherPair)))
    }

    @Test
    fun ingest_directGenesisUnderRandomId_isRejected() = runTest {
        assertEquals(VerificationState.REJECTED, stateOf(directGenesis(RoomId(Uuid.random()))))
    }

    @Test
    fun ingest_directRoomCreatedWithParents_isRejected() = runTest {
        val room = dmId()
        val genesis = directGenesis(room)
        engine.ingest(genesis)

        assertEquals(VerificationState.REJECTED, stateOf(directGenesis(room, prevIds = listOf(genesis.messageId))))
    }

    @Test
    fun ingest_outsiderNodesBeforeAnyGenesis_areRejected() = runTest {
        val room = dmId()
        val nodes = listOf(
            text(room, outsider, outsiderDevice, listOf(MessageId(Uuid.random()))),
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
        nodes.forEach { assertEquals(VerificationState.REJECTED, stateOf(it), it::class.simpleName) }
    }

    @Test
    fun ingest_outsiderTextAfterTheGenesis_isRejected() = runTest {
        val room = dmId()
        val genesis = directGenesis(room)
        engine.ingest(genesis)

        assertEquals(
            VerificationState.REJECTED,
            stateOf(text(room, outsider, outsiderDevice, listOf(genesis.messageId))),
        )
    }

    @Test
    fun ingest_twoGenesesThenAMergingNode_allVerifiedAndComplete() = runTest {
        val room = dmId()
        val first = directGenesis(room)
        val second = directGenesis(room, author = local, device = localDevice)
        engine.ingest(first)
        engine.ingest(second)
        val onFirst = text(room, peer, peerDevice, listOf(first.messageId))
        val onSecond = text(room, local, localDevice, listOf(second.messageId))
        engine.ingest(onFirst)
        engine.ingest(onSecond)

        clock.advanceBy(1L.seconds)
        val merge = engine.append(room, MessageDraft.Text("merge"))

        assertEquals(setOf(onFirst.messageId, onSecond.messageId), merge.prevIds.toSet())
        listOf(first, second, onFirst, onSecond, merge).forEach {
            val row = assertNotNull(messageRepo.findById(it.messageId))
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

        assertEquals(VerificationState.UNSUPPORTED, stateOf(relation))
    }

    @Test
    fun ensureDirectGenesis_noGenesis_mintsTheDirectGenesisOfThePair() = runTest {
        val minted = assertNotNull(engine.ensureDirectGenesis(peer))

        assertEquals(dmId(), minted.roomId)
        assertEquals(emptyList(), minted.prevIds)
        val event = assertIs<RoomEventPayload.RoomCreated>(minted.decodeEvent())
        assertEquals(RoomType.DIRECT, event.roomType)
        assertEquals(setOf(local, peer), event.initialMemberIds.toSet())
        assertEquals(VerificationState.VERIFIED, messageRepo.findById(minted.messageId)?.verificationState)
    }

    @Test
    fun ensureDirectGenesis_mintedGenesis_passesTheIngestCheck() = runTest {
        val minted = assertNotNull(engine.ensureDirectGenesis(peer))
        val other = DefaultDagEngine(
            messageRepository = FakeMessageRepository(),
            causalHoldRepository = FakeCausalHoldRepository(FakeMessageRepository()),
            roomRepository = FakeRoomRepository(),
            directRooms = DefaultDirectRooms(reader, FakeIdentityResolver(peer, peerDevice), crypto),
            identityReader = reader,
            localIdentity = FakeIdentityResolver(peer, peerDevice),
            signatureProvider = FakeSignatureProvider(),
            cryptoProvider = crypto,
            clock = clock,
        )

        assertEquals(VerificationState.VERIFIED, other.ingest(minted)?.verificationState)
    }

    @Test
    fun ensureDirectGenesis_calledTwice_mintsOnce() = runTest {
        assertNotNull(engine.ensureDirectGenesis(peer))

        assertNull(engine.ensureDirectGenesis(peer))
    }

    @Test
    fun ensureDirectGenesis_peerGenesisStored_mintsNothing() = runTest {
        engine.ingest(directGenesis(dmId()))

        assertNull(engine.ensureDirectGenesis(peer))
    }

    @Test
    fun ensureDirectGenesis_onlyOrphansStored_mintsAndAppendChainsOnIt() = runTest {
        val room = dmId()
        engine.ingest(text(room, peer, peerDevice, listOf(MessageId(Uuid.random()))))

        val minted = assertNotNull(engine.ensureDirectGenesis(peer))
        val reply = engine.append(room, MessageDraft.Text("reply"))

        assertEquals(listOf(minted.messageId), reply.prevIds)
    }

    @Test
    fun ensureDirectGenesis_whileProvisional_isRefused() = runTest {
        provisional = true

        assertFailsWith<DagException.LocalDeviceUnconfirmed> { engine.ensureDirectGenesis(peer) }
    }

    @Test
    fun ensureDirectGenesis_localAccount_fails() = runTest {
        assertFailsWith<IllegalArgumentException> { engine.ensureDirectGenesis(local) }
    }

    @Test
    fun createRoom_directType_fails() = runTest {
        assertFailsWith<IllegalArgumentException> {
            engine.createRoom(RoomCreatedDraft(setOf(local, peer), "", RoomType.DIRECT))
        }
    }
}
