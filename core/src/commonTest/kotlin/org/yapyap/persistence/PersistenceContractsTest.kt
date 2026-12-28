package org.yapyap.persistence


import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.identity.DefaultIdentityProvisioning
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.ContentId
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SyncId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.MessageHeader
import org.yapyap.protocol.envelopes.PacketNackReason
import org.yapyap.protocol.identity.AccountIdentity
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.EncryptionPublicKey
import org.yapyap.protocol.identity.SigningPublicKey
import org.yapyap.routing.router.Audience
import org.yapyap.routing.router.RouterConfig
import org.yapyap.routing.store.DefaultDeviceRouteStore
import org.yapyap.routing.store.OutboxTag
import org.yapyap.routing.store.RelayBackup
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.InMemoryKeyStore
import org.yapyap.testfixtures.TestIdentityStack
import org.yapyap.testfixtures.TestStores
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class PersistenceContractsTest {

    private val stores = TestStores()
    private val db get() = stores.database
    private val driver get() = stores.connection.driver
    private val outbox = stores.outbox
    private val dedup = stores.deduplicator
    private val rooms = stores.rooms
    private val identity = stores.identity

    @AfterTest
    fun closeDb() = stores.close()

    private suspend fun seedDevice() = seedLocalAccountAndDevice(db, FixtureAccountId, FixtureDevicePeerId)

    private fun envelope(
        packetId: Uuid = Uuid.random(),
        now: Long,
        expiresAt: Long = now + 3_600,
        payload: ByteArray = byteArrayOf(0x01, 0x02, 0x03),
    ) = BinaryEnvelope(
        packetId = packetId,
        packetType = PacketType.MESSAGE,
        dispositionRequested = true,
        createdAt = epochSeconds(now),
        expiresAt = epochSeconds(expiresAt),
        source = FixtureDevicePeerId,
        target = FixtureDevicePeerId,
        routingHeader = MessageHeader(origin = FixtureDevicePeerId, finalTarget = FixtureDevicePeerId).encode(),
        content = payload,
        signature = ByteArray(BinaryEnvelope.SIGNATURE_BYTES),
    )

    private suspend fun due(at: Long) = outbox.listDueIds(epochSeconds(at), nonFileLimit = 100, fileLimit = 100)

    private suspend fun queued() = outbox.listAllForTarget(FixtureDevicePeerId)

    @Test
    fun databaseFactory_createConnection_initializesSchema_andForeignKeysEnabled() {
        val v = readPragmaUserVersion(driver)
        assertTrue(v > 0L, "expected PRAGMA user_version after schema create, got $v")
        assertTrue(readPragmaForeignKeys(driver), "foreign_keys should be ON")
    }

    @Test
    fun roomRepository_ensureRoomExists_seedsGlobalRoom_idempotently() = runTest {
        rooms.ensureRoomExists(RoomId.GLOBAL, RoomType.GLOBAL_CONTROL, "global")
        assertEquals(emptyList<AccountId>(), rooms.membersOfRoom(RoomId.GLOBAL))

        // ...and a later idempotent seed must NOT wipe membership.
        seedDevice()
        rooms.upsertMember(RoomId.GLOBAL, FixtureAccountId, RoomMemberRole.MEMBER)
        rooms.ensureRoomExists(RoomId.GLOBAL, RoomType.GLOBAL_CONTROL, "global")
        assertEquals(listOf(FixtureAccountId), rooms.membersOfRoom(RoomId.GLOBAL))
    }

    @Test
    fun roomRepository_addMember_insertsMembership_idempotently() = runTest {
        seedDevice()
        rooms.ensureRoomExists(RoomId.GLOBAL, RoomType.GLOBAL_CONTROL, "global")

        rooms.upsertMember(RoomId.GLOBAL, FixtureAccountId, RoomMemberRole.MEMBER)
        assertEquals(listOf(FixtureAccountId), rooms.membersOfRoom(RoomId.GLOBAL))

        // Re-adding the same account is idempotent (INSERT OR REPLACE on the composite PK) — no duplicate rows.
        rooms.upsertMember(RoomId.GLOBAL, FixtureAccountId, RoomMemberRole.MEMBER)
        assertEquals(listOf(FixtureAccountId), rooms.membersOfRoom(RoomId.GLOBAL))
    }

    @Test
    fun roomRepository_removeMember_retainsRow_butCutsSyncAccess() = runTest {
        seedDevice()
        rooms.ensureRoomExists(RoomId.GLOBAL, RoomType.GLOBAL_CONTROL, "global")

        rooms.upsertMember(RoomId.GLOBAL, FixtureAccountId, RoomMemberRole.MEMBER)
        assertEquals(listOf(RoomId.GLOBAL), rooms.roomsOfPeer(FixtureDevicePeerId))

        rooms.removeMember(RoomId.GLOBAL, FixtureAccountId)
        assertEquals(emptyList<RoomId>(), rooms.roomsOfPeer(FixtureDevicePeerId))
        // Access cut: the access read is ACTIVE-only (docs/modules/room events.md §5).
        assertEquals(emptyList<AccountId>(), rooms.membersOfRoom(RoomId.GLOBAL))
        // Row retained (removal-boundary source) with its REMOVED status.
        val statuses = rooms.memberStatusesOfRoom(RoomId.GLOBAL)
        assertEquals(1, statuses.size)
        assertEquals(FixtureAccountId, statuses[0].accountId)
        assertEquals(RoomMemberRole.MEMBER, statuses[0].role)
        assertEquals(RoomMemberStatus.REMOVED, statuses[0].status)
    }

    @Test
    fun packetDeduplicator_firstSeen_thenDuplicate_thenPruneRestoresFirstSeen() = runTest {
        seedDevice()

        val packetId = Uuid.random()
        val source = FixtureDevicePeerId

        assertTrue(dedup.firstSeen(packetId, source, receivedAt = epochSeconds(10L)))
        assertTrue(!dedup.firstSeen(packetId, source, receivedAt = epochSeconds(11L)))

        dedup.prune(receivedBefore = epochSeconds(15L))
        assertTrue(dedup.firstSeen(packetId, source, receivedAt = epochSeconds(20L)))
    }

    @Test
    fun packetDeduplicator_markNacked_thenGetNackReason_roundTrip() = runTest {
        seedDevice()

        val packetId = Uuid.random()
        val source = FixtureDevicePeerId

        assertTrue(dedup.firstSeen(packetId, source, receivedAt = epochSeconds(10L)))
        assertEquals(null, dedup.getNackReason(packetId, source))

        dedup.markNacked(packetId, source, PacketNackReason.DECODE_FAILED)
        assertEquals(PacketNackReason.DECODE_FAILED, dedup.getNackReason(packetId, source))
        assertTrue(!dedup.firstSeen(packetId, source, receivedAt = epochSeconds(11L)))
    }

    @Test
    fun packetDeduplicator_markOpened_knowsTheContentUntilItsPacketGoes() = runTest {
        val packetId = Uuid.random()
        val source = FixtureDevicePeerId
        val content = ContentId(ByteArray(32) { 1 })
        assertTrue(dedup.firstSeen(packetId, source, receivedAt = epochSeconds(10L)))
        assertTrue(!dedup.wasOpened(content))

        dedup.markOpened(packetId, source, content)

        assertTrue(dedup.wasOpened(ContentId(ByteArray(32) { 1 })))
        assertTrue(!dedup.wasOpened(ContentId(ByteArray(32) { 2 })))
        dedup.prune(receivedBefore = epochSeconds(15L))
        assertTrue(!dedup.wasOpened(content))
    }

    @Test
    fun identityPublicKeyRepository_insertLocal_then_get_resolve_tor_and_peers() = runTest {
        val accountId = AccountId("identity-account-1")
        val deviceA = PeerId("repodeviceaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
        val deviceB = PeerId("repodevicebbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")

        val accountRecord = AccountIdentity(
            accountId = accountId,
            displayName = "Repo Account",
            signingKey = SigningPublicKey(byteArrayOf(0x11)),
        )
        identity.insertLocalAccount(identity = accountRecord)

        val devA = DeviceIdentity(
            deviceId = deviceA,
            signingKey = SigningPublicKey(byteArrayOf(0x21)),
            encryptionKey = EncryptionPublicKey(byteArrayOf(0x31)),
        )
        identity.insertLocalDevice(accountId = accountId, identity = devA)

        assertEquals(accountRecord.accountId.id, identity.getAccountIdentity(accountId)!!.accountId.id)
        assertEquals(deviceA.id, identity.getDeviceIdentity(deviceA)!!.deviceId.id)

        assertEquals(SigningPublicKey(byteArrayOf(0x21)), identity.getDeviceIdentity(deviceA)!!.signingKey)
        assertEquals(EncryptionPublicKey(byteArrayOf(0x31)), identity.getDeviceIdentity(deviceA)!!.encryptionKey)

        // The router's observed endpoint overrides the declared one.
        val routes = DefaultDeviceRouteStore(db, identity, MutableStateFlow(RouterConfig()))
        val torBefore = requireNotNull(routes.resolveTorEndpointForDevice(deviceA))
        assertTrue(torBefore.onionAddress.endsWith(".onion"))

        routes.upsertPeerTorEndpoint(deviceA, FixtureTorEndpoint)
        assertEquals(torBefore, identity.getDeclaredTorEndpoint(deviceA))
        val torAfter = requireNotNull(routes.resolveTorEndpointForDevice(deviceA))
        assertEquals(FixtureTorEndpoint.onionAddress, torAfter.onionAddress)
        assertEquals(FixtureTorEndpoint.port, torAfter.port)

        val devB = DeviceIdentity(
            deviceId = deviceB,
            signingKey = SigningPublicKey(byteArrayOf(0x41)),
            encryptionKey = EncryptionPublicKey(byteArrayOf(0x51)),
        )
        identity.insertPeerDevice(
            accountId = accountId,
            deviceType = DeviceType.DESKTOP,
            identity = devB,
            torEndpoint = TorEndpoint(onionAddress = "peerb.onion", port = 80),
        )

        val peers = identity.getAllPeerDevicesForAccount(accountId, Audience.EVERYONE).toSet()
        assertEquals(setOf(deviceA, deviceB), peers)
    }

    @Test
    fun identityPublicKeyRepository_insertPeerAccount_and_lookup() = runTest {
        val accountId = AccountId("peer-acc-99")
        val record = AccountIdentity(
            accountId = accountId,
            displayName = "Peer Account",
            signingKey = SigningPublicKey(byteArrayOf(0x55)),
        )
        identity.insertPeerAccount(
            identity = record,
            role = AccountRole.ADMIN,
            status = IdentityStatus.ACTIVE,
            displayName = "Peer Account",
        )

        val loaded = identity.getAccountIdentity(accountId)
        assertEquals(accountId.id, loaded!!.accountId.id)
        assertEquals(SigningPublicKey(byteArrayOf(0x55)), loaded.signingKey)
    }

    @Test
    fun identityPublicKeyRepository_getDevicePublicKey_roundTripsKeys() = runTest {
        val store = InMemoryKeyStore()
        val crypto = DefaultCryptoProvider()
        val clock = FakeClock(epochSeconds(0L))
        val resolver = TestIdentityStack(crypto, identity, store)
        val provisioning = DefaultIdentityProvisioning(crypto, identity, store, resolver, resolver, clock)

        provisioning.createNewAccountIdentity(displayName = "KeySig User")
        val device = provisioning.createNewDeviceIdentity()

        val loaded = identity.getDeviceIdentity(device.deviceId)
        assertNotNull(loaded)
        assertEquals(device.signingKey, loaded.signingKey)
        assertEquals(device.encryptionKey, loaded.encryptionKey)

        val resolved = resolver.resolvePeerIdentity(device.deviceId)
        assertNotNull(resolved)
        assertEquals(device.deviceId, resolved.deviceId)
    }

    @Test
    fun identityPublicKeyRepository_signedPreKey_roundTripsViaTable() = runTest {
        val store = InMemoryKeyStore()
        val crypto = DefaultCryptoProvider()
        val clock = FakeClock(epochSeconds(0L))
        val resolver = TestIdentityStack(crypto, identity, store)
        val provisioning = DefaultIdentityProvisioning(crypto, identity, store, resolver, resolver, clock)

        provisioning.createNewAccountIdentity(displayName = "SPK User")
        val device = provisioning.createNewDeviceIdentity()
        val spkId = device.signedPreKey!!.id

        val stored = identity.getSignedPreKey(spkId)!!
        assertNotNull(stored)
        assertEquals(device.deviceId, stored.deviceId)
        assertEquals(device.signedPreKey.publicKey, stored.publicKey)

        val active = identity.getActiveSignedPreKeyForDevice(device.deviceId)
        assertNotNull(active)
        assertEquals(spkId, active.id)

        val localSpk = assertNotNull(resolver.findLocalSignedPreKey(spkId))
        assertEquals(spkId, localSpk.id)
        assertEquals(device.signedPreKey.publicKey, localSpk.publicKey)
    }

    @Test
    fun packetOutbox_listDue_dropsCorruptRow_andKeepsValidRows() = runTest {
        seedDevice()

        val validPacketId = Uuid.random()
        val corruptPacketId = Uuid.random()
        val now = 1_000L

        outbox.enqueue(
            envelope = envelope(validPacketId, now = now),
            nextRetryAt = epochSeconds(now),
        )
        outbox.enqueue(
            envelope = envelope(corruptPacketId, now = now),
            nextRetryAt = epochSeconds(now),
        )

        driver.execute(
            null, "UPDATE outbox SET envelope_blob = x'00' WHERE packet_id = '${corruptPacketId.toHexString()}'", 0,
        )

        // The due pass carries no blobs, so both rows are listed; the corrupt row is
        // dropped when its envelope is loaded at claim time.
        val due = due(now)
        assertEquals(2, due.size)
        assertNotNull(outbox.getByPacketId(validPacketId))
        assertNull(outbox.getByPacketId(corruptPacketId), "corrupt row dropped at claim")
        assertEquals(1, queued().size)
    }

    @Test
    fun packetOutbox_enqueue_listDue_markDelivered_roundTrip() = runTest {
        seedDevice()

        val packetId = Uuid.random()
        val now = 1_000L

        outbox.enqueue(
            envelope = envelope(packetId, now = now),
            nextRetryAt = epochSeconds(now + 100),
        )
        assertTrue(due(now).isEmpty())
        assertEquals(epochSeconds(now + 100), outbox.earliestPendingRetryAt())

        val due = due(now + 100)
        assertEquals(1, due.size)
        assertEquals(packetId, due.single().packetId)

        assertEquals(packetId, outbox.remove(packetId)?.packetId)
        assertNull(outbox.remove(packetId), "a removed row is reported once")
        assertTrue(due(now + 100).isEmpty())
        assertNull(outbox.earliestPendingRetryAt())
    }

    @Test
    fun packetOutbox_tag_roundTripsThroughEveryExit() = runTest {
        seedDevice()

        val now = 3_000L
        val acked = Uuid.random()
        val expiring = Uuid.random()
        val ackedTag = OutboxTag.Message(MessageId(Uuid.random()))
        val expiringTag = OutboxTag.Sync(SyncId(Uuid.random()))
        outbox.enqueue(
            envelope = envelope(acked, now = now),
            nextRetryAt = epochSeconds(now),
            tag = ackedTag,
        )
        outbox.enqueue(
            envelope = envelope(expiring, now = now, expiresAt = now + 10),
            nextRetryAt = epochSeconds(now),
            tag = expiringTag,
        )

        assertTrue(outbox.hasTagged(ackedTag))
        assertEquals(ackedTag, due(now).single { it.packetId == acked }.tag)
        assertEquals(ackedTag, outbox.remove(acked)?.tag)
        assertFalse(outbox.hasTagged(ackedTag))

        assertEquals(listOf(expiringTag), outbox.pruneExpired(epochSeconds(now + 10)).map { it.tag })
        assertFalse(outbox.hasTagged(expiringTag))
    }

    @Test
    fun packetOutbox_recordAttempt_reschedulesRow() = runTest {
        seedDevice()

        val packetId = Uuid.random()
        val now = 2_000L

        outbox.enqueue(
            envelope = envelope(packetId, now = now),
            nextRetryAt = epochSeconds(now),
        )
        outbox.recordAttempt(packetId, nextRetryAt = epochSeconds(now + 60), at = epochSeconds(now))

        assertTrue(due(now).isEmpty())
        assertEquals(epochSeconds(now + 60), outbox.earliestPendingRetryAt())
        assertEquals(1L, due(now + 60).single().attempts)
    }

    @Test
    fun packetOutbox_pruneExpired_removesExpiredRowsOnly() = runTest {
        seedDevice()

        val now = 3_000L
        val expiredId = Uuid.random()
        val validId = Uuid.random()

        outbox.enqueue(
            envelope = envelope(
                packetId = expiredId,
                now = now - 200,
                expiresAt = now - 1,
            ),
            nextRetryAt = epochSeconds(now),
        )
        outbox.enqueue(
            envelope = envelope(
                packetId = validId,
                now = now,
                expiresAt = now + 100,
            ),
            nextRetryAt = epochSeconds(now),
        )

        assertEquals(1, outbox.pruneExpired(epochSeconds(now)).size)
        assertEquals(validId, due(now).single().packetId)
    }

    @Test
    fun packetOutbox_setDueForTarget_acceleratesOnlyFutureRetries() = runTest {
        seedDevice()

        val now = 4_000L
        val dueId = Uuid.random()
        val futureId = Uuid.random()

        outbox.enqueue(
            envelope = envelope(dueId, now = now),
            nextRetryAt = epochSeconds(now),
        )
        outbox.enqueue(
            envelope = envelope(futureId, now = now),
            nextRetryAt = epochSeconds(now + 120),
        )

        outbox.setDueForTarget(FixtureDevicePeerId, epochSeconds(now))

        val due = due(now).map { it.packetId }.toSet()
        assertEquals(setOf(dueId, futureId), due)
    }

    @Test
    fun packetOutbox_listPendingRelayBackups_leavesOutClaimedAndNotOwed() = runTest {
        seedDevice()

        val owed = Uuid.random()
        val claimed = Uuid.random()
        val at = epochSeconds(5_000L)
        for ((id, backup) in listOf(
            owed to RelayBackup.PENDING,
            claimed to RelayBackup.PENDING,
            Uuid.random() to RelayBackup.NONE,
        )) {
            outbox.enqueue(envelope(id, now = 5_000L), at, relayBackup = backup)
        }
        assertTrue(outbox.claimRelayBackup(claimed))

        assertEquals(listOf(owed), outbox.listPendingRelayBackups().map { it.packetId })
    }

    @Test
    fun packetOutbox_earliestPendingRetryAt_returnsMinimum() = runTest {
        seedDevice()

        val now = 5_000L

        outbox.enqueue(
            envelope = envelope(now = now),
            nextRetryAt = epochSeconds(now + 200),
        )
        outbox.enqueue(
            envelope = envelope(now = now),
            nextRetryAt = epochSeconds(now + 100),
        )

        assertEquals(epochSeconds(now + 100), outbox.earliestPendingRetryAt())
    }

    @Test
    fun packetOutbox_relayCacheBytes_countsRelayOnly() = runTest {
        seedDevice()

        val now = 6_000L
        val relayPayload = ByteArray(400) { 0x01 }
        val localPayload = ByteArray(800) { 0x02 }

        outbox.enqueueRelayCopy(
            envelope = envelope(
                packetId = Uuid.random(),
                now = now,
                payload = relayPayload,
            ),
            nextRetryAt = epochSeconds(now + 60),
            budgetBytes = Long.MAX_VALUE,
        )
        outbox.enqueue(
            envelope = envelope(
                packetId = Uuid.random(),
                now = now,
                payload = localPayload,
            ),
            nextRetryAt = epochSeconds(now + 60),
        )

        val relayEnvelopeSize = envelope(
            packetId = Uuid.random(),
            now = now,
            payload = relayPayload,
        ).encode().size.toLong()

        assertEquals(relayEnvelopeSize, outbox.relayCacheBytes())
        assertEquals(1, outbox.relayCopyCount())
        assertEquals(1, queued().count { it.isRelayCopy })
    }

    @Test
    fun packetOutbox_pruneRelayOverCapacity_evictsRelayRowsAndKeepsLocalRows() = runTest {
        seedDevice()

        val now = 7_000L
        val relayPayload = ByteArray(500) { 0x01 }
        val localPayload = ByteArray(500) { 0x02 }

        val relaySoon = Uuid.random()
        val relayLater = Uuid.random()
        val localId = Uuid.random()

        outbox.enqueueRelayCopy(
            envelope = envelope(
                packetId = relaySoon,
                now = now,
                expiresAt = now + 100,
                payload = relayPayload,
            ),
            nextRetryAt = epochSeconds(now + 60),
            budgetBytes = Long.MAX_VALUE,
        )
        outbox.enqueueRelayCopy(
            envelope = envelope(
                packetId = relayLater,
                now = now,
                expiresAt = now + 200,
                payload = relayPayload,
            ),
            nextRetryAt = epochSeconds(now + 60),
            budgetBytes = Long.MAX_VALUE,
        )
        outbox.enqueue(
            envelope = envelope(
                packetId = localId,
                now = now,
                payload = localPayload,
            ),
            nextRetryAt = epochSeconds(now + 60),
        )

        val relayBlobSize = envelope(
            packetId = relaySoon,
            now = now,
            expiresAt = now + 100,
            payload = relayPayload,
        ).encode().size.toLong()

        val evicted = outbox.pruneRelayOverCapacity(relayBlobSize - 1)
        assertTrue(evicted >= 1)
        assertTrue(outbox.relayCacheBytes() <= relayBlobSize)
        assertEquals(1, queued().size)
        assertEquals(localId, queued().single().packetId)
    }

    @Test
    fun packetOutbox_enqueueRelayCopy_overBudget_evictsSoonestExpiringRelayRowsOnly() = runTest {
        seedDevice()

        val now = 8_000L
        val payload = ByteArray(500) { 0x01 }
        fun relayed(id: Uuid, expiresAt: Long) = envelope(id, now = now, expiresAt = expiresAt, payload = payload)
        val size = relayed(Uuid.random(), now + 100).encode().size.toLong()
        val budget = 2 * size

        val soonest = Uuid.random()
        val later = Uuid.random()
        val newest = Uuid.random()
        val own = Uuid.random()
        outbox.enqueue(relayed(own, now + 50), nextRetryAt = epochSeconds(now + 60))
        assertTrue(outbox.enqueueRelayCopy(relayed(soonest, now + 100), epochSeconds(now + 60), budget))
        assertTrue(outbox.enqueueRelayCopy(relayed(later, now + 300), epochSeconds(now + 60), budget))
        assertTrue(outbox.enqueueRelayCopy(relayed(newest, now + 200), epochSeconds(now + 60), budget))

        val queued = queued().map { it.packetId }.toSet()
        assertEquals(setOf(own, later, newest), queued)
        assertEquals(budget, outbox.relayCacheBytes())
    }

    @Test
    fun packetOutbox_enqueueRelayCopy_largerThanBudget_declinedAndNothingEvicted() = runTest {
        seedDevice()

        val now = 9_000L
        val small = envelope(Uuid.random(), now = now, payload = ByteArray(100))
        val large = envelope(Uuid.random(), now = now, payload = ByteArray(2_000))
        val budget = small.encode().size.toLong() + 500

        assertTrue(outbox.enqueueRelayCopy(small, epochSeconds(now + 60), budget))
        assertFalse(outbox.enqueueRelayCopy(large, epochSeconds(now + 60), budget))

        assertEquals(listOf(small.packetId), queued().map { it.packetId })
    }
}
