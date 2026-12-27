@file:OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)

package org.yapyap.routing.router

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.internal.SynchronizedObject
import kotlinx.coroutines.internal.synchronized
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.yapyap.crypto.CryptoException
import org.yapyap.crypto.e2ee.CryptoPeerLocks
import org.yapyap.crypto.e2ee.CryptoSessionConfig
import org.yapyap.crypto.e2ee.MapBackedCryptoSessionStore
import org.yapyap.crypto.e2ee.TestPeerIdentity
import org.yapyap.crypto.e2ee.manager.DefaultCryptoSessionManager
import org.yapyap.crypto.e2ee.session.X3dhHandshake
import org.yapyap.crypto.e2ee.testCryptoLimits
import org.yapyap.crypto.e2ee.testTransportLimits
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.crypto.identity.LocalKeys
import org.yapyap.crypto.identity.LocalSignedPreKey
import org.yapyap.crypto.identity.PeerKeys
import org.yapyap.crypto.identity.PeerPreKeyBundle
import org.yapyap.crypto.keys.EncryptionPrivateKey
import org.yapyap.crypto.keys.SigningPrivateKey
import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.crypto.signature.DefaultSignatureProvider
import org.yapyap.crypto.store.BootstrapKeySource
import org.yapyap.protection.envelope.BootstrapProtection
import org.yapyap.protection.envelope.FileProtection
import org.yapyap.protection.envelope.HopProtection
import org.yapyap.protection.envelope.MessageProtection
import org.yapyap.protection.envelope.RatchetFileProtection
import org.yapyap.protection.envelope.RatchetMessageProtection
import org.yapyap.protection.envelope.RatchetSealer
import org.yapyap.protection.envelope.RatchetWebRtcSignalProtection
import org.yapyap.protection.envelope.SignedHopProtection
import org.yapyap.protection.envelope.WebRtcSignalProtection
import org.yapyap.protection.service.EnvelopeProtections
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.ContentId
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.FileId
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.SealKey
import org.yapyap.protocol.SyncId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.TransferId
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.FileManifest
import org.yapyap.protocol.envelopes.FileRequest
import org.yapyap.protocol.envelopes.FileSeal
import org.yapyap.protocol.envelopes.MessagePayload
import org.yapyap.protocol.envelopes.PacketNackReason
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.protocol.envelopes.SignalHeader
import org.yapyap.protocol.envelopes.SyncPayload
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.protocol.envelopes.UnsignedEnvelope
import org.yapyap.protocol.envelopes.WebRtcSignal
import org.yapyap.protocol.identity.AccountIdentity
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.SignedPreKeyId
import org.yapyap.routing.call.port.CallPresenceSnapshotProvider
import org.yapyap.routing.candidate.CandidateEntry
import org.yapyap.routing.candidate.CandidateLedger
import org.yapyap.routing.file.port.FileAppendResult
import org.yapyap.routing.file.port.FileCoverage
import org.yapyap.routing.file.port.FileIngestPort
import org.yapyap.routing.file.port.FileIngestResult
import org.yapyap.routing.file.port.FileOfferVerdict
import org.yapyap.routing.file.port.FilePlaintextSource
import org.yapyap.routing.file.port.FileRefusalReason
import org.yapyap.routing.file.port.FileRequestSource
import org.yapyap.routing.file.port.PlaintextStream
import org.yapyap.routing.link.LinkKeeper
import org.yapyap.routing.link.StaleLookups
import org.yapyap.routing.link.TorPeerSessions
import org.yapyap.routing.message.port.FrontierSnapshotProvider
import org.yapyap.routing.message.port.SyncPayloadProvider
import org.yapyap.routing.outbound.EnvelopeDispatcher
import org.yapyap.routing.outbound.OutboxProcessor
import org.yapyap.routing.policy.LinkPreferencePolicy
import org.yapyap.routing.policy.NoRelaySelection
import org.yapyap.routing.policy.RelaySelectionPolicy
import org.yapyap.routing.presence.FakePeerAvailabilityStore
import org.yapyap.routing.presence.PeerAvailabilityRegistry
import org.yapyap.routing.store.AdmitResult
import org.yapyap.routing.store.DueOutboxRow
import org.yapyap.routing.store.FileIncomingStore
import org.yapyap.routing.store.FilePullAttempt
import org.yapyap.routing.store.FilePullAttemptStore
import org.yapyap.routing.store.FilePullClass
import org.yapyap.routing.store.FileSealStatus
import org.yapyap.routing.store.FileSealStore
import org.yapyap.routing.store.FileTransferStatus
import org.yapyap.routing.store.FileTransferStore
import org.yapyap.routing.store.IncomingSeal
import org.yapyap.routing.store.IncomingTransfer
import org.yapyap.routing.store.OutboxEntry
import org.yapyap.routing.store.OutboxTag
import org.yapyap.routing.store.OutgoingSeal
import org.yapyap.routing.store.OutgoingTransfer
import org.yapyap.routing.store.PacketDeduplicator
import org.yapyap.routing.store.PacketOutbox
import org.yapyap.routing.store.PushWakeMark
import org.yapyap.routing.store.RelayBackup
import org.yapyap.routing.store.RelayCoverage
import org.yapyap.routing.store.RelayHop
import org.yapyap.routing.store.RetryClass
import org.yapyap.routing.store.SyncAttempt
import org.yapyap.routing.store.SyncAttemptStore
import org.yapyap.routing.store.relayReservedBytes
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakePushGatewayCredentials
import org.yapyap.testfixtures.InMemoryOneTimePreKeyStore
import org.yapyap.testfixtures.InMemoryPeerOneTimePreKeyStore
import org.yapyap.testfixtures.RecordingFcmClient
import org.yapyap.testfixtures.RecordingWebPushClient
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.tor.RecordingTorTransport
import org.yapyap.transport.tor.transport.TorTransport
import org.yapyap.transport.webrtc.RecordingWebRtcTransport
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** Hop layer that signs with a zeroed signature and verifies everything. */
internal class FakeHopProtection(
    private val crypto: CryptoProvider = DefaultCryptoProvider(),
) : HopProtection {
    override suspend fun sign(envelope: UnsignedEnvelope): BinaryEnvelope =
        envelope.signed(ByteArray(BinaryEnvelope.SIGNATURE_BYTES))

    override suspend fun verify(envelope: BinaryEnvelope): Boolean = true

    override suspend fun contentId(content: ByteArray): ContentId = ContentId(crypto.sha256(content))
}

/** Plaintext message content: encode/decode with the real codec, no crypto. */
internal class FakeMessageProtection : MessageProtection {
    override val sessionRestarts = MutableSharedFlow<PeerId>(extraBufferCapacity = 8)

    override suspend fun seal(payload: MessagePayload, finalTarget: PeerId): ByteArray = payload.encode()

    override suspend fun open(content: ByteArray, origin: PeerId): MessagePayload = MessagePayload.decode(content)
}

/** Plaintext signal content: the payload rides in the clear. */
internal class FakeWebRtcSignalProtection : WebRtcSignalProtection {
    override suspend fun seal(signal: WebRtcSignal): ByteArray = signal.payload

    override suspend fun open(
        content: ByteArray,
        header: SignalHeader,
        source: PeerId,
        target: PeerId,
    ): WebRtcSignal = header.signal(source, target, payload = content)
}

/**
 * No real crypto — seals/REQUESTs ride as their encodings, chunk "ciphertext" is the
 * plaintext plus [FileProtection.CHUNK_OVERHEAD_BYTES] of padding so every size a relay
 * or receiver checks matches the real protection's.
 */
internal class FakeFileProtection : FileProtection {
    override suspend fun seal(seal: FileSeal, target: PeerId): ByteArray = seal.encode()

    override suspend fun openSeal(content: ByteArray, origin: PeerId): FileSeal = FileSeal.decode(content)

    override suspend fun encryptChunk(
        sealId: ContentId,
        key: SealKey,
        offset: Long,
        plaintext: ByteArray,
    ): ByteArray = plaintext + ByteArray(FileProtection.CHUNK_OVERHEAD_BYTES)

    override suspend fun decryptChunk(
        sealId: ContentId,
        key: SealKey,
        offset: Long,
        ciphertext: ByteArray,
    ): ByteArray =
        ciphertext.copyOfRange(0, ciphertext.size - FileProtection.CHUNK_OVERHEAD_BYTES)

    override suspend fun sealRequest(request: FileRequest, target: PeerId): ByteArray = request.encode()

    override suspend fun openRequest(content: ByteArray, source: PeerId): FileRequest =
        FileRequest.decode(content)

    override fun generateSealKey(): SealKey = SealKey(ByteArray(32))
}

internal fun passthroughProtections(
    crypto: CryptoProvider = DefaultCryptoProvider(),
    file: FileProtection = FakeFileProtection(),
    keySource: BootstrapKeySource = BootstrapKeySource { null },
): EnvelopeProtections = EnvelopeProtections(
    hop = FakeHopProtection(crypto),
    signal = FakeWebRtcSignalProtection(),
    message = FakeMessageProtection(),
    bootstrap = BootstrapProtection(crypto, keySource),
    file = file,
)

internal fun PassthroughFakeEnvelopeProtectionService(
    crypto: CryptoProvider = DefaultCryptoProvider(),
    fileProtection: FileProtection = FakeFileProtection(),
): EnvelopeProtections = passthroughProtections(crypto, fileProtection)

/**
 * Wraps [delegate]'s message protection and tracks how many [MessageProtection.seal] calls
 * overlap in time. Used to verify multi-peer fan-out runs concurrently rather than sequentially.
 */
internal class ConcurrencyTrackingEnvelopeProtectionService(
    delegate: EnvelopeProtections,
    private val protectDelayMillis: Long = 200,
) {
    private val protectStatsMutex = Mutex()
    private var activeProtects = 0
    var maxConcurrentProtects = 0
        private set

    private inner class TrackingMessageProtection(
        private val inner: MessageProtection,
    ) : MessageProtection {
        override val sessionRestarts: Flow<PeerId> = inner.sessionRestarts

        override suspend fun seal(payload: MessagePayload, finalTarget: PeerId): ByteArray {
            protectStatsMutex.withLock {
                activeProtects++
                if (activeProtects > maxConcurrentProtects) {
                    maxConcurrentProtects = activeProtects
                }
            }
            try {
                delay(protectDelayMillis.milliseconds)
                return inner.seal(payload, finalTarget)
            } finally {
                protectStatsMutex.withLock {
                    activeProtects--
                }
            }
        }

        override suspend fun open(content: ByteArray, origin: PeerId): MessagePayload = inner.open(content, origin)
    }

    val protections: EnvelopeProtections = EnvelopeProtections(
        hop = delegate.hop,
        signal = delegate.signal,
        message = TrackingMessageProtection(delegate.message),
        bootstrap = delegate.bootstrap,
        file = delegate.file,
    )
}

/** Router transport tests have no pending syncs: nothing to ask for, nothing served. */
internal class FakeSyncPayloadProvider : SyncPayloadProvider {
    override suspend fun syncRequest(syncId: SyncId): SyncPayload.Request? = null

    override suspend fun syncCandidates(syncId: SyncId): List<AccountId> = emptyList()

    override suspend fun syncsWithCandidate(account: AccountId): List<SyncId> = emptyList()

    override suspend fun serveSync(request: SyncPayload.Request, requester: AccountId, requesterRole: DeviceRole): List<DagPayload> =
        emptyList()
}

/** In-memory [SyncAttemptStore], mirroring the SQL semantics. */
internal class InMemorySyncAttemptStore : SyncAttemptStore {
    private data class Row(
        var attempts: Int = 0,
        var nextAttemptAt: Instant = Instant.DISTANT_PAST,
        val declined: MutableSet<PeerId> = mutableSetOf()
    )

    private val rows = linkedMapOf<SyncId, Row>()
    private val mutex = Mutex()

    override suspend fun start(syncId: SyncId, firstAttemptAt: Instant) = mutex.withLock {
        if (syncId in rows) return@withLock false
        rows[syncId] = Row(0, firstAttemptAt)
        true
    }

    override suspend fun drop(syncId: SyncId) {
        mutex.withLock { rows.remove(syncId) }
    }

    override suspend fun earliestDueAt(): Instant? = mutex.withLock { rows.values.minOfOrNull { it.nextAttemptAt } }

    override suspend fun findDue(now: Instant, limit: Int): List<SyncAttempt> = mutex.withLock {
        rows.filterValues { it.nextAttemptAt <= now }.entries.take(limit)
            .map { (id, row) -> SyncAttempt(id, row.attempts, row.declined.toSet()) }
    }

    override suspend fun recordAttempt(syncId: SyncId, nextAttemptAt: Instant) = mutex.withLock {
        rows[syncId]?.let { it.attempts += 1; it.nextAttemptAt = nextAttemptAt }
        Unit
    }

    override suspend fun postpone(syncId: SyncId, nextAttemptAt: Instant) = mutex.withLock {
        rows[syncId]?.nextAttemptAt = nextAttemptAt
    }

    override suspend fun advanceToNow(syncIds: Collection<SyncId>, now: Instant) = mutex.withLock {
        syncIds.forEach { id -> rows[id]?.let { if (it.nextAttemptAt > now) it.nextAttemptAt = now } }
    }

    override suspend fun declinedDevices(syncId: SyncId): Set<PeerId> =
        mutex.withLock { rows[syncId]?.declined?.toSet().orEmpty() }

    override suspend fun addDeclined(syncId: SyncId, deviceId: PeerId) = mutex.withLock {
        rows[syncId]?.declined?.add(deviceId)
        Unit
    }

    override suspend fun removeDeclined(syncId: SyncId, deviceIds: Collection<PeerId>) = mutex.withLock {
        rows[syncId]?.declined?.removeAll(deviceIds.toSet())
        Unit
    }

    override fun candidateLedger(): CandidateLedger<SyncId> = object : CandidateLedger<SyncId> {
        override suspend fun start(id: SyncId, firstAttemptAt: Instant): Boolean =
            this@InMemorySyncAttemptStore.start(id, firstAttemptAt)

        override suspend fun drop(id: SyncId) = this@InMemorySyncAttemptStore.drop(id)

        override suspend fun earliestDueAt(): Instant? = this@InMemorySyncAttemptStore.earliestDueAt()

        override suspend fun findDue(now: Instant, limit: Int): List<CandidateEntry<SyncId>> =
            this@InMemorySyncAttemptStore.findDue(now, limit)
                .map { CandidateEntry(it.syncId, it.attempts, it.declinedDevices) }

        override suspend fun recordAttempt(id: SyncId, nextAttemptAt: Instant) =
            this@InMemorySyncAttemptStore.recordAttempt(id, nextAttemptAt)

        override suspend fun postpone(id: SyncId, nextAttemptAt: Instant) =
            this@InMemorySyncAttemptStore.postpone(id, nextAttemptAt)

        override suspend fun advanceToNow(ids: Collection<SyncId>, now: Instant) =
            this@InMemorySyncAttemptStore.advanceToNow(ids, now)

        override suspend fun declinedDevices(id: SyncId): Set<PeerId> =
            this@InMemorySyncAttemptStore.declinedDevices(id)

        override suspend fun addDeclined(id: SyncId, device: PeerId) =
            this@InMemorySyncAttemptStore.addDeclined(id, device)

        override suspend fun removeDeclined(id: SyncId, devices: Collection<PeerId>) =
            this@InMemorySyncAttemptStore.removeDeclined(id, devices)

        override suspend fun setWaiting(id: SyncId, device: PeerId, until: Instant) = Unit

        override suspend fun clearWaiting(id: SyncId) = Unit
    }

    fun contains(syncId: SyncId): Boolean = rows.containsKey(syncId)
    fun attemptsOf(syncId: SyncId): Int? = rows[syncId]?.attempts
    fun nextAttemptAt(syncId: SyncId): Instant? = rows[syncId]?.nextAttemptAt
}

/** In-memory [FileSealStore], mirroring the SQL semantics. */
internal class InMemoryFileSealStore : FileSealStore {
    private val rows = linkedMapOf<ContentId, OutgoingSeal>()
    private val claimed = mutableSetOf<ContentId>()
    private val mutex = Mutex()

    override suspend fun insert(seal: OutgoingSeal) = mutex.withLock {
        rows[seal.sealId] = seal
    }

    override suspend fun find(sealId: ContentId): OutgoingSeal? = mutex.withLock { rows[sealId] }

    override suspend fun byFile(fileId: FileId): List<OutgoingSeal> = mutex.withLock {
        rows.values.filter { it.fileId == fileId }
    }

    override suspend fun byFileAndTarget(fileId: FileId, target: PeerId): List<OutgoingSeal> = mutex.withLock {
        rows.values.filter { it.fileId == fileId && it.targetDevice == target }
    }

    override suspend fun live(): List<OutgoingSeal> = mutex.withLock {
        rows.values.filter { it.status.isLive }
    }

    override suspend fun expiredAt(now: Instant): List<OutgoingSeal> = mutex.withLock {
        rows.values.filter { it.expiresAt <= now }
    }

    override suspend fun setStatus(sealId: ContentId, status: FileSealStatus) = mutex.withLock {
        rows[sealId]?.let {
            rows[sealId] = OutgoingSeal(
                sealId = it.sealId,
                fileId = it.fileId,
                targetDevice = it.targetDevice,
                kind = it.kind,
                sealBytes = it.sealBytes,
                key = it.key,
                totalBytes = it.totalBytes,
                status = status,
                createdAt = it.createdAt,
                expiresAt = it.expiresAt,
            )
        }
        Unit
    }

    override suspend fun claimDeposit(sealId: ContentId, now: Instant): Boolean = mutex.withLock {
        if (sealId in claimed) false else {
            claimed += sealId
            true
        }
    }

    override suspend fun delete(sealId: ContentId) {
        mutex.withLock {
            rows.remove(sealId)
            claimed.remove(sealId)
        }
    }

    fun all(): List<OutgoingSeal> = rows.values.toList()
}

/** In-memory [FileTransferStore], mirroring the SQL semantics. */
internal class InMemoryFileTransferStore : FileTransferStore {
    private val rows = linkedMapOf<TransferId, OutgoingTransfer>()
    private val chunks = linkedMapOf<Pair<TransferId, Int>, Uuid>()
    private val mutex = Mutex()

    override suspend fun insert(transfer: OutgoingTransfer) = mutex.withLock {
        rows[transfer.transferId] = transfer
    }

    override suspend fun find(transferId: TransferId): OutgoingTransfer? = mutex.withLock { rows[transferId] }

    override suspend fun live(): List<OutgoingTransfer> = mutex.withLock {
        rows.values.filter { it.status.isLive }
    }

    override suspend fun bySeal(sealId: ContentId): List<OutgoingTransfer> = mutex.withLock {
        rows.values.filter { it.sealId == sealId }
    }

    override suspend fun bySourceTransfer(sourceTransferId: TransferId): List<OutgoingTransfer> = mutex.withLock {
        rows.values.filter { it.sourceTransferId == sourceTransferId }
    }

    override suspend fun setStatus(transferId: TransferId, status: FileTransferStatus) = mutex.withLock {
        rows[transferId]?.let { rows[transferId] = it.copy(status = status) }
        Unit
    }

    override suspend fun setOffer(transferId: TransferId, packetId: Uuid) = mutex.withLock {
        rows[transferId]?.let { rows[transferId] = it.copy(offerPacketId = packetId) }
        Unit
    }

    override suspend fun setProgress(transferId: TransferId, nextChunkIndex: Int, contiguousAcked: Int) =
        mutex.withLock {
            rows[transferId]?.let { rows[transferId] = it.copy(nextChunkIndex = nextChunkIndex, contiguousAcked = contiguousAcked) }
            Unit
        }

    override suspend fun recordChunk(transferId: TransferId, index: Int, packetId: Uuid) = mutex.withLock {
        chunks[transferId to index] = packetId
        Unit
    }

    override suspend fun chunks(transferId: TransferId): Map<Int, Uuid> = mutex.withLock {
        chunks.entries.filter { it.key.first == transferId }.associate { it.key.second to it.value }
    }

    override suspend fun chunkByPacket(packetId: Uuid): Pair<TransferId, Int>? = mutex.withLock {
        chunks.entries.firstOrNull { it.value == packetId }?.let { it.key.first to it.key.second }
    }

    override suspend fun deleteChunk(packetId: Uuid) = mutex.withLock {
        chunks.entries.firstOrNull { it.value == packetId }?.let { chunks.remove(it.key) }
        Unit
    }

    override suspend fun deleteChunks(transferId: TransferId) = mutex.withLock {
        chunks.keys.removeAll { it.first == transferId }
        Unit
    }

    override suspend fun delete(transferId: TransferId) = mutex.withLock {
        rows.remove(transferId)
        chunks.keys.removeAll { it.first == transferId }
        Unit
    }

    fun all(): List<OutgoingTransfer> = rows.values.toList()
}

/** Scriptable [FilePlaintextSource] for pusher tests. */
internal class FakeFilePlaintextSource(
    var describeImpl: (FileId) -> FileManifest? = { null },
    var openImpl: (FileId, Long) -> PlaintextStream? = { _, _ -> null },
) : FilePlaintextSource {
    override suspend fun describe(fileId: FileId): FileManifest? = describeImpl(fileId)

    override suspend fun open(fileId: FileId, fromOffset: Long): PlaintextStream? =
        openImpl(fileId, fromOffset)
}

/** In-memory [FilePullAttemptStore], mirroring the SQL semantics. */
internal class InMemoryFilePullAttemptStore : FilePullAttemptStore {
    private data class Row(
        var attempts: Int = 0,
        var nextAttemptAt: Instant = Instant.DISTANT_PAST,
        var waitingDevice: PeerId? = null,
        var waitingUntil: Instant? = null,
        var requestPacketId: Uuid? = null,
        var pullClass: FilePullClass = FilePullClass.SMALL,
        val declined: MutableSet<PeerId> = mutableSetOf(),
    )

    private val rows = linkedMapOf<FileId, Row>()
    private val mutex = Mutex()

    override suspend fun start(fileId: FileId, pullClass: FilePullClass, firstAttemptAt: Instant): Boolean =
        mutex.withLock {
            if (fileId in rows) return@withLock false
            rows[fileId] = Row(nextAttemptAt = firstAttemptAt, pullClass = pullClass)
            true
        }

    override suspend fun drop(fileId: FileId) {
        mutex.withLock { rows.remove(fileId) }
    }

    override suspend fun earliestDueAt(pullClass: FilePullClass): Instant? = mutex.withLock {
        rows.values.filter { it.pullClass == pullClass }.minOfOrNull { it.nextAttemptAt }
    }

    override suspend fun findDue(
        now: Instant,
        limit: Int,
        pullClass: FilePullClass,
    ): List<FilePullAttempt> = mutex.withLock {
        rows.filterValues { it.nextAttemptAt <= now && it.pullClass == pullClass }
            .entries.sortedBy { it.value.nextAttemptAt }.take(limit).map { (id, row) -> row.toAttempt(id) }
    }

    override suspend fun findById(fileId: FileId): FilePullAttempt? = mutex.withLock {
        rows[fileId]?.toAttempt(fileId)
    }

    override suspend fun findByRequestPacketId(packetId: Uuid): FilePullAttempt? = mutex.withLock {
        rows.entries.firstOrNull { it.value.requestPacketId == packetId }?.let { (id, row) -> row.toAttempt(id) }
    }

    override suspend fun recordAttempt(fileId: FileId, nextAttemptAt: Instant) = mutex.withLock {
        rows[fileId]?.let { it.attempts += 1; it.nextAttemptAt = nextAttemptAt }
        Unit
    }

    override suspend fun postpone(fileId: FileId, nextAttemptAt: Instant) = mutex.withLock {
        rows[fileId]?.nextAttemptAt = nextAttemptAt
    }

    override suspend fun advanceToNow(fileIds: Collection<FileId>, now: Instant) = mutex.withLock {
        fileIds.forEach { id -> rows[id]?.let { if (it.nextAttemptAt > now) it.nextAttemptAt = now } }
    }

    override suspend fun setWaiting(fileId: FileId, device: PeerId, until: Instant, requestPacketId: Uuid) =
        mutex.withLock {
            rows[fileId]?.let {
                it.waitingDevice = device
                it.waitingUntil = until
                it.requestPacketId = requestPacketId
            }
            Unit
        }

    override suspend fun clearWaiting(fileId: FileId) = mutex.withLock {
        rows[fileId]?.let {
            it.waitingDevice = null
            it.waitingUntil = null
            it.requestPacketId = null
        }
        Unit
    }

    override suspend fun setRequestPacket(fileId: FileId, packetId: Uuid) = mutex.withLock {
        rows[fileId]?.requestPacketId = packetId
        Unit
    }

    override suspend fun declinedDevices(fileId: FileId): Set<PeerId> =
        mutex.withLock { rows[fileId]?.declined?.toSet().orEmpty() }

    override suspend fun addDeclined(fileId: FileId, device: PeerId) = mutex.withLock {
        rows[fileId]?.declined?.add(device)
        Unit
    }

    override suspend fun removeDeclined(fileId: FileId, devices: Collection<PeerId>) = mutex.withLock {
        rows[fileId]?.declined?.removeAll(devices.toSet())
        Unit
    }

    override suspend fun idsOf(pullClass: FilePullClass): List<FileId> = mutex.withLock {
        rows.filterValues { it.pullClass == pullClass }.keys.toList()
    }

    fun nextAttemptAt(fileId: FileId): Instant? = rows[fileId]?.nextAttemptAt

    override fun candidateLedger(pullClass: FilePullClass): CandidateLedger<FileId> =
        object : CandidateLedger<FileId> {
            override suspend fun start(id: FileId, firstAttemptAt: Instant): Boolean =
                this@InMemoryFilePullAttemptStore.start(id, pullClass, firstAttemptAt)

            override suspend fun drop(id: FileId) = this@InMemoryFilePullAttemptStore.drop(id)

            override suspend fun earliestDueAt(): Instant? =
                this@InMemoryFilePullAttemptStore.earliestDueAt(pullClass)

            override suspend fun findDue(now: Instant, limit: Int): List<CandidateEntry<FileId>> =
                this@InMemoryFilePullAttemptStore.findDue(now, limit, pullClass).map { row ->
                    val waiting = if (pullClass == FilePullClass.SMALL) row.waiting else null
                    CandidateEntry(row.fileId, row.attempts, row.declinedDevices, waiting)
                }

            override suspend fun recordAttempt(id: FileId, nextAttemptAt: Instant) =
                this@InMemoryFilePullAttemptStore.recordAttempt(id, nextAttemptAt)

            override suspend fun postpone(id: FileId, nextAttemptAt: Instant) =
                this@InMemoryFilePullAttemptStore.postpone(id, nextAttemptAt)

            override suspend fun advanceToNow(ids: Collection<FileId>, now: Instant) =
                this@InMemoryFilePullAttemptStore.advanceToNow(ids, now)

            override suspend fun declinedDevices(id: FileId): Set<PeerId> =
                this@InMemoryFilePullAttemptStore.declinedDevices(id)

            override suspend fun addDeclined(id: FileId, device: PeerId) =
                this@InMemoryFilePullAttemptStore.addDeclined(id, device)

            override suspend fun removeDeclined(id: FileId, devices: Collection<PeerId>) =
                this@InMemoryFilePullAttemptStore.removeDeclined(id, devices)

            override suspend fun setWaiting(id: FileId, device: PeerId, until: Instant) {
                if (pullClass != FilePullClass.SMALL) return
                val requestPacketId = this@InMemoryFilePullAttemptStore.findById(id)?.requestPacketId ?: return
                this@InMemoryFilePullAttemptStore.setWaiting(id, device, until, requestPacketId)
            }

            override suspend fun clearWaiting(id: FileId) {
                if (pullClass == FilePullClass.SMALL) this@InMemoryFilePullAttemptStore.clearWaiting(id)
            }
        }

    private fun Row.toAttempt(id: FileId) = FilePullAttempt(
        fileId = id,
        attempts = attempts,
        declinedDevices = declined.toSet(),
        waitingDevice = waitingDevice,
        waitingUntil = waitingUntil,
        requestPacketId = requestPacketId,
        pullClass = pullClass,
    )
}

/** All three file ports in one test double, so a fake can be passed for each. */
internal interface FakeFilePorts : FileIngestPort, FileRequestSource

/** File ports for tests without a receive engine: declines everything cleanly. */
internal class RefusingFilePorts : FakeFilePorts {
    override suspend fun checkOffer(offer: FileManifest): FileOfferVerdict =
        FileOfferVerdict.Refuse(FileRefusalReason.NO_SPACE)

    override suspend fun ingest(
        fileId: FileId,
        byteOffset: Long,
        plaintext: ByteArray,
    ): FileIngestResult =
        FileIngestResult.Refused

    override suspend fun append(fileId: FileId, offset: Long, bytes: ByteArray): FileAppendResult =
        FileAppendResult.NoSpace

    override suspend fun heldCoverage(fileId: FileId): FileCoverage? = null
    override suspend fun requestCandidates(fileId: FileId): List<AccountId> = emptyList()
    override suspend fun canServe(fileId: FileId, requester: AccountId): Boolean = false
    override suspend fun requestTotalBytes(fileId: FileId): Long? = null
}

/** In-memory [FileIncomingStore], mirroring the SQL semantics. */
internal class InMemoryFileIncomingStore : FileIncomingStore {
    private val seals = linkedMapOf<ContentId, IncomingSeal>()
    private val transfers = linkedMapOf<TransferId, IncomingTransfer>()
    private val relaySeals = linkedMapOf<TransferId, Pair<ByteArray, Instant>>()
    private val relayChunks = linkedMapOf<Pair<TransferId, Int>, Pair<ByteArray, Instant>>()
    private val mutex = Mutex()

    override suspend fun insertSeal(seal: IncomingSeal) = mutex.withLock {
        seals[seal.sealId] = seal
    }

    override suspend fun findSeal(sealId: ContentId): IncomingSeal? = mutex.withLock { seals[sealId] }

    override suspend fun sealsByFile(fileId: FileId): List<IncomingSeal> = mutex.withLock {
        seals.values.filter { it.seal.manifest.fileId == fileId }
    }

    override suspend fun insertTransfer(transfer: IncomingTransfer): Boolean = mutex.withLock {
        if (transfer.transferId in transfers) false else {
            transfers[transfer.transferId] = transfer
            true
        }
    }

    override suspend fun findTransfer(transferId: TransferId): IncomingTransfer? = mutex.withLock {
        transfers[transferId]
    }

    override suspend fun transfersByFile(fileId: FileId): List<IncomingTransfer> = mutex.withLock {
        val sealIds = seals.values.filter { it.seal.manifest.fileId == fileId }.map { it.sealId }.toSet()
        transfers.values.filter { it.sealId in sealIds }
    }

    override suspend fun deleteTransfer(transferId: TransferId) = mutex.withLock {
        removeTransfer(transferId)
    }

    override suspend fun pruneExpired(now: Instant) = mutex.withLock {
        transfers.entries.removeAll { it.value.expiresAt <= now && it.key !in relaySeals }
        seals.entries.removeAll { it.value.expiresAt <= now }
        Unit
    }

    override suspend fun admitRelay(
        transfer: IncomingTransfer,
        sealBytes: ByteArray,
        budget: Long,
        now: Instant,
    ): AdmitResult = mutex.withLock {
        val needed = relayReservedBytes(transfer.shape, sealBytes.size)
        val hops = relayHopsLocked()
        var used = hops.sumOf { it.reservedBytes }
        val victims = mutableListOf<TransferId>()
        for (hop in hops) {
            if (used + needed <= budget) break
            victims += hop.transfer.transferId
            used -= hop.reservedBytes
        }
        if (used + needed > budget) return@withLock AdmitResult(false, emptyList())
        victims.forEach { removeTransfer(it) }
        if (transfer.transferId !in transfers) {
            transfers[transfer.transferId] = transfer
            relaySeals[transfer.transferId] = sealBytes to now
        }
        AdmitResult(true, victims)
    }

    override suspend fun relayHops(): List<RelayHop> = mutex.withLock { relayHopsLocked() }

    override suspend fun relayHop(transferId: TransferId): RelayHop? = mutex.withLock { relayHopLocked(transferId) }

    override suspend fun relaySealBytes(transferId: TransferId): ByteArray? = mutex.withLock {
        relaySeals[transferId]?.first
    }

    override suspend fun storeRelayChunk(
        transferId: TransferId,
        index: Int,
        ciphertext: ByteArray,
        now: Instant,
    ): RelayCoverage? = mutex.withLock {
        val hop = relayHopLocked(transferId) ?: return@withLock null
        relayChunks.getOrPut(transferId to index) { ciphertext to now }
        val stored = relayChunks.keys.filter { it.first == transferId }.map { it.second }.sorted()
        val contiguous = stored.withIndex().takeWhile { (position, index) -> index == position }.count()
        RelayCoverage(contiguous - 1, stored.size >= hop.transfer.shape.chunkCount)
    }

    override suspend fun relayChunk(transferId: TransferId, index: Int): ByteArray? = mutex.withLock {
        relayChunks[transferId to index]?.first
    }

    private fun relayHopsLocked(): List<RelayHop> =
        relaySeals.keys.mapNotNull { relayHopLocked(it) }
            .sortedWith(compareBy({ it.lastStoredAt }, { it.transfer.transferId.value }))

    private fun relayHopLocked(transferId: TransferId): RelayHop? {
        val transfer = transfers[transferId] ?: return null
        val (sealBytes, sealStoredAt) = relaySeals[transferId] ?: return null
        val chunks = relayChunks.filterKeys { it.first == transferId }.values
        return RelayHop(
            transfer = transfer,
            sealSize = sealBytes.size,
            storedChunks = chunks.size,
            lastStoredAt = chunks.maxOfOrNull { it.second } ?: sealStoredAt,
        )
    }

    /** The hop and, like the SQL cascade, whatever a relay holds of it. */
    private fun removeTransfer(transferId: TransferId) {
        transfers.remove(transferId)
        relaySeals.remove(transferId)
        relayChunks.keys.removeAll { it.first == transferId }
    }
}


internal class InMemoryPacketDeduplicator : PacketDeduplicator {
    private val seen = mutableSetOf<Pair<PeerId, Uuid>>()
    private val nackReasons = mutableMapOf<Pair<PeerId, Uuid>, PacketNackReason>()
    private val opened = mutableMapOf<Pair<PeerId, Uuid>, ContentId>()

    override suspend fun firstSeen(packetId: Uuid, sourceDeviceId: PeerId, receivedAt: Instant): Boolean {
        val key = sourceDeviceId to packetId
        return seen.add(key)
    }

    override suspend fun clearPacket(
        packetId: Uuid,
        sourceDeviceId: PeerId
    ) {
        seen.remove(sourceDeviceId to packetId)
        opened.remove(sourceDeviceId to packetId)
    }

    override suspend fun markNacked(packetId: Uuid, sourceDeviceId: PeerId, nackReason: PacketNackReason) {
        nackReasons[sourceDeviceId to packetId] = nackReason
    }

    override suspend fun getNackReason(packetId: Uuid, sourceDeviceId: PeerId): PacketNackReason? =
        nackReasons[sourceDeviceId to packetId]

    override suspend fun markOpened(packetId: Uuid, sourceDeviceId: PeerId, contentId: ContentId) {
        opened[sourceDeviceId to packetId] = contentId
    }

    override suspend fun wasOpened(contentId: ContentId): Boolean = contentId in opened.values

    override suspend fun prune(receivedBefore: Instant) {
        // No-op for router contract tests
    }
}

internal class RecordingPacketDeduplicator(private val delegate: PacketDeduplicator) : PacketDeduplicator {
    private val lock = SynchronizedObject()
    val firstSeenCalls = mutableListOf<Triple<Uuid, PeerId, Instant>>()
    val firstSeenResults = mutableListOf<Boolean>()
    val markNackedCalls = mutableListOf<Triple<Uuid, PeerId, PacketNackReason>>()

    override suspend fun firstSeen(packetId: Uuid, sourceDeviceId: PeerId, receivedAt: Instant): Boolean {
        synchronized(lock) { firstSeenCalls.add(Triple(packetId, sourceDeviceId, receivedAt)) }
        val result = delegate.firstSeen(packetId, sourceDeviceId, receivedAt)
        synchronized(lock) { firstSeenResults.add(result) }
        return result
    }

    override suspend fun clearPacket(
        packetId: Uuid,
        sourceDeviceId: PeerId
    ) {
        delegate.clearPacket(
            packetId = packetId,
            sourceDeviceId = sourceDeviceId,
        )
    }

    override suspend fun markNacked(packetId: Uuid, sourceDeviceId: PeerId, nackReason: PacketNackReason) {
        synchronized(lock) { markNackedCalls.add(Triple(packetId, sourceDeviceId, nackReason)) }
        delegate.markNacked(packetId, sourceDeviceId, nackReason)
    }

    override suspend fun getNackReason(packetId: Uuid, sourceDeviceId: PeerId): PacketNackReason? =
        delegate.getNackReason(packetId, sourceDeviceId)

    override suspend fun markOpened(packetId: Uuid, sourceDeviceId: PeerId, contentId: ContentId) =
        delegate.markOpened(packetId, sourceDeviceId, contentId)

    override suspend fun wasOpened(contentId: ContentId): Boolean = delegate.wasOpened(contentId)

    override suspend fun prune(receivedBefore: Instant) {
        delegate.prune(receivedBefore)
    }
}

internal class FakeIdentityResolverForRouter(
    private val localDevice: DeviceIdentity,
    private val peersByAccount: Map<AccountId, List<PeerId>> = emptyMap(),
    private val torByPeer: MutableMap<PeerId, TorEndpoint> = mutableMapOf(),
    val torUpdates: MutableList<Pair<PeerId, TorEndpoint>> = mutableListOf(),
    val accountStatuses: MutableMap<AccountId, IdentityStatus> = mutableMapOf(),
    private val deviceStatuses: Map<PeerId, IdentityStatus> = emptyMap(),
    private val localAccount: AccountId = AccountId("local-account"),
    private val relayDevices: Set<PeerId> = emptySet(),
    /** Each device's committed push target; a test may change it, as a new `SetPushTarget` would. */
    val pushTargets: MutableMap<PeerId, PushTarget> = mutableMapOf(),
    /** Each device's type; one not listed has none. */
    val deviceTypes: MutableMap<PeerId, DeviceType> = mutableMapOf(),
    /** The devices that offer each Firebase project. */
    val fcmProviders: MutableMap<String, List<PeerId>> = mutableMapOf(),
) : LocalIdentity, LocalKeys, PeerKeys, DeviceDirectory, DeviceRouteStore {
    private val lock = SynchronizedObject()

    val localDeviceId: PeerId get() = localDevice.deviceId

    /** Every peer endpoint this directory knows right now. */
    val knownTorEndpoints: Map<PeerId, TorEndpoint> get() = synchronized(lock) { torByPeer.toMap() }

    override suspend fun getLocalDeviceIdentity(): DeviceIdentity = localDevice

    override suspend fun getLocalAccountIdentity(): AccountIdentity =
        error("FakeIdentityResolverForRouter: account record not stubbed")

    override suspend fun getDeviceStatus(deviceId: PeerId): IdentityStatus? =
        deviceStatuses[deviceId] ?: if (isKnownDevice(deviceId)) IdentityStatus.ACTIVE else null

    private fun isKnownDevice(deviceId: PeerId): Boolean =
        deviceId == localDevice.deviceId || peersByAccount.values.any { deviceId in it }

    override suspend fun getAccountStatus(accountId: AccountId): IdentityStatus? =
        accountStatuses[accountId]

    suspend fun isLocalAccountAdmin(): Boolean =
        error("FakeIdentityResolverForRouter: admin flag not stubbed")

    suspend fun isLocalAccountOwner(): Boolean =
        error("FakeIdentityResolverForRouter: owner flag not stubbed")

    override suspend fun localDeviceSigningKey(): SigningPrivateKey =
        error("FakeIdentityResolverForRouter: private key not stubbed")

    override suspend fun localDeviceEncryptionKey(): EncryptionPrivateKey =
        error("FakeIdentityResolverForRouter: private key not stubbed")

    override suspend fun localAccountSigningKey(): SigningPrivateKey =
        error("FakeIdentityResolverForRouter: private key not stubbed")

    override suspend fun getLocalDeviceId(): PeerId = error("not used")
    override suspend fun getLocalAccountId(): AccountId = localAccount

    override suspend fun resolvePeerIdentity(deviceId: PeerId): DeviceIdentity =
        throw CryptoException.MissingDeviceRecord(deviceId.id)

    override suspend fun resolveTorEndpointForDevice(deviceId: PeerId): TorEndpoint? =
        synchronized(lock) { torByPeer[deviceId] }

    override suspend fun getAllPeerDevicesForAccount(accountId: AccountId, audience: Audience): List<PeerId> =
        peersByAccount[accountId].orEmpty().filter { audience == Audience.EVERYONE || it !in relayDevices }

    suspend fun getAllPeers(): List<PeerId> = peersByAccount.values.flatten().distinct()

    override suspend fun getDeviceRole(deviceId: PeerId): DeviceRole =
        if (deviceId in relayDevices) DeviceRole.RELAY else DeviceRole.USER

    override suspend fun getAccountIdForDevice(deviceId: PeerId): AccountId? =
        peersByAccount.entries.firstOrNull { deviceId in it.value }?.key

    override suspend fun upsertPeerTorEndpoint(deviceId: PeerId, torEndpoint: TorEndpoint) {
        synchronized(lock) {
            torUpdates.add(deviceId to torEndpoint)
            torByPeer[deviceId] = torEndpoint
        }
    }

    override suspend fun resolvePeerPreKeyBundle(deviceId: PeerId): PeerPreKeyBundle =
        error("not used in test")

    override suspend fun currentSignedPreKeyId(deviceId: PeerId): SignedPreKeyId? =
        error("not used")

    override suspend fun findLocalSignedPreKey(id: SignedPreKeyId): LocalSignedPreKey? = error("FakeIdentityResolverForRouter: signed prekey not stubbed")

    override suspend fun getAllActiveDeviceIds(audience: Audience): List<PeerId> =
        getAllPeers().filter {
            (audience == Audience.EVERYONE || it !in relayDevices) && getDeviceStatus(it) != IdentityStatus.BANNED
        }

    override suspend fun getAllPeerDevicesForAccounts(accountIds: Collection<AccountId>, audience: Audience): List<PeerId> =
        accountIds.flatMap { getAllPeerDevicesForAccount(it, audience) }

    override suspend fun getDeclaredTorEndpoint(deviceId: PeerId): TorEndpoint? = resolveTorEndpointForDevice(deviceId)
    override suspend fun getPushTarget(deviceId: PeerId): PushTarget? = synchronized(lock) { pushTargets[deviceId] }
    override suspend fun getDeviceType(deviceId: PeerId): DeviceType? = synchronized(lock) { deviceTypes[deviceId] }

    override suspend fun getPushProviders(target: PushTarget): List<PeerId> = synchronized(lock) {
        when (target) {
            is PushTarget.Fcm -> fcmProviders[target.projectId].orEmpty()
            is PushTarget.UnifiedPush, is PushTarget.Alert ->
                deviceTypes.filterValues { it == DeviceType.DESKTOP || it == DeviceType.HEADLESS }.keys.toList()

            is PushTarget.Unknown -> emptyList()
        }
    }
}

@OptIn(InternalCoroutinesApi::class)
internal class TrackingPacketOutbox : PacketOutbox {
    private data class StoredEntry(
        val envelope: BinaryEnvelope,
        var nextRetryAt: Instant,
        var attempts: Long,
        val relayMessage: Boolean,
        val expiresAt: Instant,
        val blobSize: Long,
        val targetEndpoint: TorEndpoint? = null,
        var relayBackup: RelayBackup = RelayBackup.NONE,
        var pushWake: PushWakeMark = PushWakeMark.NONE,
        val tag: OutboxTag? = null,
        val retryClass: RetryClass = RetryClass.STANDARD,
    )

    private val entries = linkedMapOf<Uuid, StoredEntry>()
    private val lock = SynchronizedObject()
    val enqueued = mutableListOf<BinaryEnvelope>()

    /** Every tag ever enqueued, kept after the row leaves (delivered, removed, expired). */
    val enqueuedTags = mutableListOf<OutboxTag>()
    val removeCalls = mutableListOf<Uuid>()
    val recordAttemptCalls = mutableListOf<Triple<Uuid, Instant, Instant>>()
    val setDueForTargetCalls = mutableListOf<Pair<PeerId, Instant>>()
    override suspend fun enqueue(
        envelope: BinaryEnvelope,
        nextRetryAt: Instant,
        targetEndpoint: TorEndpoint?,
        relayBackup: RelayBackup,
        pushWake: PushWakeMark,
        tag: OutboxTag?,
        retryClass: RetryClass,
    ) = store(envelope, nextRetryAt, false, targetEndpoint, relayBackup, pushWake, tag, retryClass)

    override suspend fun enqueueRelayCopy(envelope: BinaryEnvelope, nextRetryAt: Instant, budgetBytes: Long): Boolean {
        val size = envelope.encode().size.toLong()
        if (size > budgetBytes) return false
        pruneRelayOverCapacity(budgetBytes - size)
        store(envelope, nextRetryAt, true, null, RelayBackup.NONE, PushWakeMark.NONE, null, RetryClass.STANDARD)
        return true
    }

    private fun store(
        envelope: BinaryEnvelope,
        nextRetryAt: Instant,
        relayMessage: Boolean,
        targetEndpoint: TorEndpoint?,
        relayBackup: RelayBackup,
        pushWake: PushWakeMark,
        tag: OutboxTag?,
        retryClass: RetryClass,
    ) {
        val blobSize = envelope.encode().size.toLong()
        synchronized(lock) {
            entries[envelope.packetId] = StoredEntry(
                envelope = envelope,
                nextRetryAt = nextRetryAt,
                attempts = 0,
                relayMessage = relayMessage,
                expiresAt = envelope.expiresAt,
                blobSize = blobSize,
                targetEndpoint = targetEndpoint,
                relayBackup = relayBackup,
                pushWake = pushWake,
                tag = tag,
                retryClass = retryClass,
            )
            if (tag != null) enqueuedTags.add(tag)
            enqueued.add(envelope)
        }
    }

    fun relayBackupOf(packetId: Uuid): RelayBackup? = synchronized(lock) { entries[packetId]?.relayBackup }

    override suspend fun claimRelayBackup(packetId: Uuid): Boolean = synchronized(lock) {
        val entry = entries[packetId] ?: return@synchronized false
        if (entry.relayBackup != RelayBackup.PENDING) return@synchronized false
        entry.relayBackup = RelayBackup.DEPOSITED
        true
    }

    fun pushWakeOf(packetId: Uuid): PushWakeMark? = synchronized(lock) { entries[packetId]?.pushWake }

    override suspend fun markWakeOwed(packetId: Uuid): Boolean = synchronized(lock) {
        val entry = entries[packetId] ?: return@synchronized false
        if (entry.pushWake != PushWakeMark.WANTED) return@synchronized false
        entry.pushWake = PushWakeMark.OWED
        true
    }

    override suspend fun clearWakes(tag: OutboxTag, targets: Collection<PeerId>) = synchronized(lock) {
        entries.values.filter { it.tag == tag && it.envelope.target in targets }
            .forEach { it.pushWake = PushWakeMark.NONE }
    }

    override suspend fun resetOwedWakes(target: PeerId) = synchronized(lock) {
        entries.values.filter { it.envelope.target == target && it.pushWake == PushWakeMark.OWED }
            .forEach { it.pushWake = PushWakeMark.WANTED }
    }

    override suspend fun clearOwedWakes(target: PeerId) = synchronized(lock) {
        entries.values.filter { it.envelope.target == target && it.pushWake == PushWakeMark.OWED }
            .forEach { it.pushWake = PushWakeMark.NONE }
    }

    override suspend fun hasOwedWake(target: PeerId, now: Instant): Boolean = synchronized(lock) {
        entries.values.any { it.envelope.target == target && it.pushWake == PushWakeMark.OWED && it.expiresAt > now }
    }

    override suspend fun targetsOwedWakes(): List<PeerId> = synchronized(lock) {
        entries.values.filter { it.pushWake == PushWakeMark.OWED }.map { it.envelope.target }.distinct()
    }

    override suspend fun listPendingRelayBackups(): List<OutboxEntry> = synchronized(lock) {
        entries.values.filter { it.relayBackup == RelayBackup.PENDING }.map { it.toOutboxEntry() }
    }

    override suspend fun remove(packetId: Uuid): OutboxEntry? = synchronized(lock) {
        removeCalls.add(packetId)
        entries.remove(packetId)?.toOutboxEntry()
    }

    override suspend fun hasTagged(tag: OutboxTag): Boolean =
        synchronized(lock) { entries.values.any { it.tag == tag } }

    override suspend fun isQueued(packetId: Uuid): Boolean = synchronized(lock) { packetId in entries }

    fun tagOf(packetId: Uuid): OutboxTag? = synchronized(lock) { entries[packetId]?.tag }

    override suspend fun setDueForTarget(target: PeerId, nextRetryAt: Instant) {
        synchronized(lock) {
            setDueForTargetCalls.add(target to nextRetryAt)
            for (entry in entries.values) {
                if (entry.envelope.target == target && entry.nextRetryAt > nextRetryAt) {
                    entry.nextRetryAt = nextRetryAt
                }
            }
        }
    }

    override suspend fun recordAttempt(packetId: Uuid, nextRetryAt: Instant, at: Instant) {
        synchronized(lock) {
            recordAttemptCalls.add(Triple(packetId, nextRetryAt, at))
            val entry = entries[packetId] ?: return
            entry.attempts += 1
            entry.nextRetryAt = nextRetryAt
        }
    }

    val deferRetryCalls = mutableListOf<Pair<Uuid, Instant>>()

    override suspend fun deferRetry(packetId: Uuid, nextRetryAt: Instant) {
        synchronized(lock) {
            deferRetryCalls.add(packetId to nextRetryAt)
            entries[packetId]?.nextRetryAt = nextRetryAt
        }
    }

    override suspend fun listAllForTarget(target: PeerId): List<OutboxEntry> =
        synchronized(lock) {
            entries.values
                .filter { it.envelope.target == target }
                .map { it.toOutboxEntry() }
        }

    override suspend fun listDueIds(
        now: Instant,
        nonFileLimit: Int,
        fileLimit: Int,
        excludeTargets: Collection<PeerId>,
    ): List<DueOutboxRow> =
        synchronized(lock) {
            val excluded = excludeTargets.map { it.id }.toSet()
            val due = entries.values.filter { it.nextRetryAt <= now && it.envelope.target.id !in excluded }
            val (file, nonFile) = due.partition { it.tag?.kind in OutboxTag.Kind.FILE_KINDS }
            (nonFile.take(nonFileLimit) + file.take(fileLimit)).map { stored ->
                DueOutboxRow(
                    packetId = stored.envelope.packetId,
                    target = stored.envelope.target,
                    attempts = stored.attempts,
                    tag = stored.tag,
                    retryClass = stored.retryClass,
                )
            }
        }

    val getByPacketIdCalls = mutableListOf<Uuid>()

    override suspend fun getByPacketId(packetId: Uuid): OutboxEntry? = synchronized(lock) {
        getByPacketIdCalls.add(packetId)
        entries[packetId]?.toOutboxEntry()
    }

    override suspend fun deleteByTag(tag: OutboxTag) {
        synchronized(lock) { entries.entries.removeAll { it.value.tag == tag } }
    }

    override suspend fun packetIdsByTag(tag: OutboxTag): List<Uuid> =
        synchronized(lock) { entries.values.filter { it.tag == tag }.map { it.envelope.packetId } }

    override suspend fun pruneExpired(now: Instant): List<OutboxEntry> =
        synchronized(lock) {
            val expired = entries.filterValues { it.expiresAt <= now }
            expired.keys.forEach { entries.remove(it) }
            expired.values.map { it.toOutboxEntry() }
        }

    override suspend fun earliestPendingRetryAt(): Instant? =
        synchronized(lock) { entries.values.map { it.nextRetryAt }.minOrNull() }

    override suspend fun earliestPendingRetryAfter(after: Instant): Instant? =
        synchronized(lock) { entries.values.map { it.nextRetryAt }.filter { it > after }.minOrNull() }

    override suspend fun relayCacheBytes(): Long =
        synchronized(lock) {
            entries.values.filter { it.relayMessage }.sumOf { it.blobSize }
        }

    override suspend fun relayCopyCount(): Long =
        synchronized(lock) { entries.values.count { it.relayMessage }.toLong() }

    override suspend fun pruneRelayOverCapacity(maxBytes: Long): Int {
        var evicted = 0
        while (relayCacheBytes() > maxBytes) {
            val victim = synchronized(lock) {
                entries.values
                    .filter { it.relayMessage }
                    .minWithOrNull(compareBy<StoredEntry> { it.expiresAt }.thenBy { it.envelope.packetId })
            } ?: break
            synchronized(lock) { entries.remove(victim.envelope.packetId) }
            evicted++
        }
        return evicted
    }

    fun contains(packetId: Uuid): Boolean = synchronized(lock) { entries.containsKey(packetId) }

    fun getNextRetryAt(packetId: Uuid): Instant? = synchronized(lock) { entries[packetId]?.nextRetryAt }

    fun getAttempts(packetId: Uuid): Long = synchronized(lock) { entries[packetId]?.attempts ?: 0L }

    private fun StoredEntry.toOutboxEntry(): OutboxEntry =
        OutboxEntry(
            packetId = envelope.packetId,
            envelope = envelope,
            nextRetryAt = nextRetryAt,
            attempts = attempts,
            targetEndpoint = targetEndpoint,
            tag = tag,
            retryClass = retryClass,
            relayBackup = relayBackup,
            pushWake = pushWake,
            isRelayCopy = relayMessage,
        )
}

internal class E2eeIdentityResolverForRouter(
    private val local: TestPeerIdentity,
    private val peers: Map<PeerId, TestPeerIdentity>,
    private val peersByAccount: Map<AccountId, List<PeerId>> = emptyMap(),
    private val torByPeer: MutableMap<PeerId, TorEndpoint> = mutableMapOf(),
    val torUpdates: MutableList<Pair<PeerId, TorEndpoint>> = mutableListOf(),
    private val crypto: CryptoProvider = DefaultCryptoProvider(),
    private val accountStatuses: Map<AccountId, IdentityStatus> = emptyMap(),
    private val deviceStatuses: Map<PeerId, IdentityStatus> = emptyMap(),
    private val localAccount: AccountId = AccountId("local-account"),
    /** Each device's committed push target; a test may change it, as a new `SetPushTarget` would. */
    val pushTargets: MutableMap<PeerId, PushTarget> = mutableMapOf(),
) : LocalIdentity, LocalKeys, PeerKeys, DeviceDirectory, DeviceRouteStore {
    private val lock = SynchronizedObject()
    /** Every peer endpoint this directory knows right now. */
    val knownTorEndpoints: Map<PeerId, TorEndpoint> get() = synchronized(lock) { torByPeer.toMap() }


    val localDeviceId: PeerId get() = local.device.deviceId

    override suspend fun getLocalDeviceIdentity(): DeviceIdentity = local.device

    override suspend fun getLocalAccountIdentity(): AccountIdentity =
        error("E2eeIdentityResolverForRouter: account record not stubbed")

    override suspend fun getDeviceStatus(deviceId: PeerId): IdentityStatus? =
        deviceStatuses[deviceId]
            ?: if (deviceId == local.device.deviceId || deviceId in peers) IdentityStatus.ACTIVE else null

    override suspend fun getAccountStatus(accountId: AccountId): IdentityStatus? =
        accountStatuses[accountId]

    suspend fun isLocalAccountAdmin(): Boolean =
        error("E2eeIdentityResolverForRouter: admin flag not stubbed")

    suspend fun isLocalAccountOwner(): Boolean =
        error("E2eeIdentityResolverForRouter: owner flag not stubbed")

    override suspend fun localDeviceSigningKey(): SigningPrivateKey = local.signingPrivateKey

    override suspend fun localDeviceEncryptionKey(): EncryptionPrivateKey = local.encryptionPrivateKey

    override suspend fun localAccountSigningKey(): SigningPrivateKey =
        error("E2eeIdentityResolverForRouter: account private key not stubbed")

    override suspend fun getLocalDeviceId(): PeerId = local.device.deviceId
    override suspend fun getLocalAccountId(): AccountId = localAccount

    override suspend fun resolvePeerIdentity(deviceId: PeerId): DeviceIdentity =
        peers[deviceId]?.device ?: throw CryptoException.MissingDeviceRecord(deviceId.id)

    override suspend fun resolveTorEndpointForDevice(deviceId: PeerId): TorEndpoint? =
        synchronized(lock) { torByPeer[deviceId] }

    override suspend fun getAllPeerDevicesForAccount(accountId: AccountId, audience: Audience): List<PeerId> =
        peersByAccount[accountId].orEmpty()

    suspend fun getAllPeers(): List<PeerId> = peers.keys.toList()

    override suspend fun getDeviceRole(deviceId: PeerId): DeviceRole = DeviceRole.USER

    override suspend fun getAccountIdForDevice(deviceId: PeerId): AccountId? =
        peersByAccount.entries.firstOrNull { deviceId in it.value }?.key

    override suspend fun upsertPeerTorEndpoint(deviceId: PeerId, torEndpoint: TorEndpoint) {
        synchronized(lock) {
            torUpdates.add(deviceId to torEndpoint)
            torByPeer[deviceId] = torEndpoint
        }
    }

    override suspend fun resolvePeerPreKeyBundle(
        deviceId: PeerId): PeerPreKeyBundle {
        val device = resolvePeerIdentity(deviceId)
        val signedPreKey = device.signedPreKey
            ?: error("Missing signed prekey on roster for deviceId=$deviceId")
        require(crypto.verifyDetached(device.signingKey, signedPreKey.publicKey.bytes, signedPreKey.signature)) {
            "failed to verify signed prekey signature"
        }
        return PeerPreKeyBundle(identityKey = device.encryptionKey, signedPreKey = signedPreKey)
    }

    override suspend fun currentSignedPreKeyId(deviceId: PeerId): SignedPreKeyId? =
        resolvePeerIdentity(deviceId).signedPreKey?.id

    override suspend fun findLocalSignedPreKey(id: SignedPreKeyId): LocalSignedPreKey? =
        local.signedPreKey.takeIf { it.id == id }

    override suspend fun getAllActiveDeviceIds(audience: Audience): List<PeerId> =
        getAllPeers().filter { getDeviceStatus(it) != IdentityStatus.BANNED }

    override suspend fun getAllPeerDevicesForAccounts(accountIds: Collection<AccountId>, audience: Audience): List<PeerId> =
        accountIds.flatMap { getAllPeerDevicesForAccount(it, audience) }

    override suspend fun getDeclaredTorEndpoint(deviceId: PeerId): TorEndpoint? = resolveTorEndpointForDevice(deviceId)
    override suspend fun getPushTarget(deviceId: PeerId): PushTarget? = synchronized(lock) { pushTargets[deviceId] }
    override suspend fun getDeviceType(deviceId: PeerId): DeviceType? = null
    override suspend fun getPushProviders(target: PushTarget): List<PeerId> = emptyList()
}

internal data class E2eeRouterTestStack(
    val peer: TestPeerIdentity,
    val identity: E2eeIdentityResolverForRouter,
    val protection: EnvelopeProtections,
)

internal fun buildE2eeRouterStack(
    local: TestPeerIdentity,
    remote: TestPeerIdentity,
    peersByAccount: Map<AccountId, List<PeerId>>,
    torByPeer: MutableMap<PeerId, TorEndpoint>,
    clock: Clock = FakeClock(epochSeconds(10_000L)),
    crypto: CryptoProvider = DefaultCryptoProvider(),
    bootstrapKeySource: BootstrapKeySource = BootstrapKeySource { null },
): E2eeRouterTestStack {
    val identity = E2eeIdentityResolverForRouter(
        local = local,
        peers = mapOf(remote.device.deviceId to remote),
        peersByAccount = peersByAccount,
        torByPeer = torByPeer,
        crypto = crypto,
    )
    val oneTimePreKeys = InMemoryOneTimePreKeyStore(crypto)
    val sessionManager = DefaultCryptoSessionManager(
        crypto = crypto,
        x3dh = X3dhHandshake(crypto),
        sessionStore = MapBackedCryptoSessionStore(oneTimePreKeys),
        localIdentity = identity,
        localKeys = identity,
        peerKeys = identity,
        oneTimePreKeys = oneTimePreKeys,
        peerOneTimePreKeys = InMemoryPeerOneTimePreKeyStore(),
        clock = clock,
        cryptoLimits = testCryptoLimits(),
        sessionConfig = MutableStateFlow(
            CryptoSessionConfig()
        ),
        peerLocks = CryptoPeerLocks(),
    )
    val signatureProvider = DefaultSignatureProvider(identity, identity, crypto)
    val ratchet = RatchetSealer(sessionManager)
    val protection = EnvelopeProtections(
        hop = SignedHopProtection(signatureProvider, crypto),
        signal = RatchetWebRtcSignalProtection(ratchet),
        message = RatchetMessageProtection(ratchet),
        bootstrap = BootstrapProtection(crypto, bootstrapKeySource),
        file = RatchetFileProtection(ratchet, crypto),
    )
    return E2eeRouterTestStack(
        peer = local,
        identity = identity,
        protection = protection,
    )
}

internal class FakeFrontierSnapshotProvider : FrontierSnapshotProvider {
    override suspend fun latestRoomFrontiers(account: AccountId, role: DeviceRole): List<Pair<RoomId, List<MessageId>>> = emptyList()
}

/** Call presence snapshot with no calls in progress, for router tests that never touch calls. */
internal class NoopCallPresence : CallPresenceSnapshotProvider {
    override suspend fun callPresenceFor(account: AccountId): List<SystemPayload.CallPresence> = emptyList()
}

internal fun testRoutingContext(
    identity: FakeIdentityResolverForRouter,
    tor: TorTransport,
    webRtc: RecordingWebRtcTransport,
    clock: Clock,
    routerConfig: RouterConfig,
    protections: EnvelopeProtections,
    fileChunkSize: Int = 220 * 1024,
): RoutingContext {
    val torPeers = testTorPeers(identity, tor)
    return RoutingContext(
        localIdentity = identity,
        localDeviceId = identity.localDeviceId,
        devices = identity,
        torTransport = tor,
        webRtcTransport = webRtc,
        torPeers = torPeers,
        transportLimits = testTransportLimits(),
        fileLimits = FileLimits(
            chunkSizeBytes = fileChunkSize,
            largeFileFrameBytes = fileChunkSize,
            maxSealBytes = 64 * 1024
        ),
        envelopeProtections = protections,
        clock = clock,
        routerConfig = MutableStateFlow(routerConfig),
    )
}

internal fun testRoutingContext(
    identity: E2eeIdentityResolverForRouter,
    tor: TorTransport,
    webRtc: RecordingWebRtcTransport,
    clock: Clock,
    routerConfig: RouterConfig,
    protections: EnvelopeProtections,
    fileChunkSize: Int = 220 * 1024,
): RoutingContext {
    val torPeers = testTorPeers(identity, tor)
    return RoutingContext(
        localIdentity = identity,
        localDeviceId = identity.localDeviceId,
        devices = identity,
        torTransport = tor,
        webRtcTransport = webRtc,
        torPeers = torPeers,
        transportLimits = testTransportLimits(),
        fileLimits = FileLimits(
            chunkSizeBytes = fileChunkSize,
            largeFileFrameBytes = fileChunkSize,
            maxSealBytes = 64 * 1024
        ),
        envelopeProtections = protections,
        clock = clock,
        routerConfig = MutableStateFlow(routerConfig),
    )
}

internal fun e2eeRouterUnderTest(
    stack: E2eeRouterTestStack,
    tor: RecordingTorTransport,
    webRtc: RecordingWebRtcTransport = RecordingWebRtcTransport(),
    dedup: PacketDeduplicator = InMemoryPacketDeduplicator(),
    outbox: PacketOutbox = TrackingPacketOutbox(),
    clock: Clock = FakeClock(epochSeconds(10_000L)),
    routerConfig: RouterConfig = RouterConfig(),
    syncPayloadProvider: SyncPayloadProvider = FakeSyncPayloadProvider(),
    filePorts: FakeFilePorts = RefusingFilePorts(),
    fileSealStore: FileSealStore = InMemoryFileSealStore(),
    fileTransferStore: FileTransferStore = InMemoryFileTransferStore(),
    fileIncomingStore: FileIncomingStore = InMemoryFileIncomingStore(),
    fileRequestAttemptStore: FilePullAttemptStore = InMemoryFilePullAttemptStore(),
    plaintextSource: FilePlaintextSource = FakeFilePlaintextSource(),
    fileChunkSize: kotlinx.coroutines.flow.StateFlow<Int> = kotlinx.coroutines.flow.MutableStateFlow(220 * 1024),
): DefaultRouter {
    val ctx = testRoutingContext(
        identity = stack.identity,
        tor = tor,
        webRtc = webRtc,
        clock = clock,
        routerConfig = routerConfig,
        protections = stack.protection,
        fileChunkSize = fileChunkSize.value,
    )
    return DefaultRouter(
        ctx = ctx,
        routes = stack.identity,
        packetDeduplicator = dedup,
        packetOutbox = outbox,
        peerAvailabilityStore = FakePeerAvailabilityStore(),
        syncAttemptStore = InMemorySyncAttemptStore(),
        syncPayloadProvider = syncPayloadProvider,
        frontierSnapshotProvider = FakeFrontierSnapshotProvider(),
        spaceOffers = null,
        readStates = null,
        callPresenceSnapshotProvider = NoopCallPresence(),
        fileIngest = filePorts,
        fileRequests = filePorts,
        filePlaintext = plaintextSource,
        fileSealStore = fileSealStore,
        fileTransferStore = fileTransferStore,
        fileIncomingStore = fileIncomingStore,
        filePullAttemptStore = fileRequestAttemptStore,
        fcm = RecordingFcmClient(),
        webPush = RecordingWebPushClient(),
        pushGatewayCredentials = FakePushGatewayCredentials(),
    )
}

internal fun outboxProcessorUnderTest(
    tor: TorTransport = RecordingTorTransport(),
    webRtc: RecordingWebRtcTransport = RecordingWebRtcTransport(),
    identity: FakeIdentityResolverForRouter,
    outbox: PacketOutbox = TrackingPacketOutbox(),
    clock: Clock = FakeClock(epochSeconds(10_000L)),
    routerConfig: RouterConfig = RouterConfig(),
    relaySelection: RelaySelectionPolicy = NoRelaySelection,
): OutboxProcessor {
    val ctx = testRoutingContext(
        identity = identity,
        tor = tor,
        webRtc = webRtc,
        clock = clock,
        routerConfig = routerConfig,
        protections = passthroughProtections(),
        fileChunkSize = 220 * 1024,
    )
    val peerAvailabilityRegistry = PeerAvailabilityRegistry(
        clock = clock,
        routerConfig = MutableStateFlow(routerConfig),
        store = FakePeerAvailabilityStore(),
    )
    val linkKeeper = LinkKeeper(
        name = "Tor-test",
        sessions = ctx.torPeers,
        targets = { emptyList() },
        ready = kotlinx.coroutines.flow.flowOf(false),
        config = MutableStateFlow(routerConfig.torLinkKeeperConfig),
        clock = clock,
    )
    return OutboxProcessor(
        ctx = ctx,
        dispatcher = EnvelopeDispatcher(ctx),
        transportPolicy = LinkPreferencePolicy(MutableStateFlow(routerConfig)),
        packetOutbox = outbox,
        maxIdlePoll = MutableStateFlow(routerConfig.retryLoopMaxIdlePoll),
        peerAvailabilityRegistry = peerAvailabilityRegistry,
        linkKeeper = linkKeeper,
        staleLookups = StaleLookups(ctx, peerAvailabilityRegistry),
        relaySelection = relaySelection,
    )
}

internal fun defaultRouterUnderTest(
    tor: TorTransport = RecordingTorTransport(),
    webRtc: RecordingWebRtcTransport = RecordingWebRtcTransport(),
    identity: FakeIdentityResolverForRouter,
    dedup: PacketDeduplicator = InMemoryPacketDeduplicator(),
    outbox: PacketOutbox = TrackingPacketOutbox(),
    clock: Clock = FakeClock(epochSeconds(10_000L)),
    routerConfig: RouterConfig = RouterConfig(),
    envelopeProtections: EnvelopeProtections = passthroughProtections(),
    syncPayloadProvider: SyncPayloadProvider = FakeSyncPayloadProvider(),
    filePorts: FakeFilePorts = RefusingFilePorts(),
    fileSealStore: FileSealStore = InMemoryFileSealStore(),
    fileTransferStore: FileTransferStore = InMemoryFileTransferStore(),
    fileIncomingStore: FileIncomingStore = InMemoryFileIncomingStore(),
    fileRequestAttemptStore: FilePullAttemptStore = InMemoryFilePullAttemptStore(),
    plaintextSource: FilePlaintextSource = FakeFilePlaintextSource(),
    fileChunkSize: kotlinx.coroutines.flow.StateFlow<Int> = kotlinx.coroutines.flow.MutableStateFlow(220 * 1024),
): DefaultRouter {
    val ctx = testRoutingContext(
        identity = identity,
        tor = tor,
        webRtc = webRtc,
        clock = clock,
        routerConfig = routerConfig,
        protections = envelopeProtections,
        fileChunkSize = fileChunkSize.value,
    )
    return DefaultRouter(
        ctx = ctx,
        routes = identity,
        packetDeduplicator = dedup,
        packetOutbox = outbox,
        peerAvailabilityStore = FakePeerAvailabilityStore(),
        syncAttemptStore = InMemorySyncAttemptStore(),
        syncPayloadProvider = syncPayloadProvider,
        frontierSnapshotProvider = FakeFrontierSnapshotProvider(),
        spaceOffers = null,
        readStates = null,
        callPresenceSnapshotProvider = NoopCallPresence(),
        fileIngest = filePorts,
        fileRequests = filePorts,
        filePlaintext = plaintextSource,
        fileSealStore = fileSealStore,
        fileTransferStore = fileTransferStore,
        fileIncomingStore = fileIncomingStore,
        filePullAttemptStore = fileRequestAttemptStore,
        fcm = RecordingFcmClient(),
        webPush = RecordingWebPushClient(),
        pushGatewayCredentials = FakePushGatewayCredentials(),
    )
}

/**
 * [TorPeerSessions] over [tor] with every endpoint [identity] knows already bound, as the link
 * keeper's dials would bind them: the recording transports report a session to any endpoint
 * without a dial, so nothing else would bind it.
 */
internal fun testTorPeers(identity: FakeIdentityResolverForRouter, tor: TorTransport): TorPeerSessions =
    TorPeerSessions(identity, tor).apply {
        identity.knownTorEndpoints.forEach { (peer, endpoint) ->
            bind(
                peer,
                endpoint
            )
        }
    }

internal fun testTorPeers(identity: E2eeIdentityResolverForRouter, tor: TorTransport): TorPeerSessions =
    TorPeerSessions(identity, tor).apply {
        identity.knownTorEndpoints.forEach { (peer, endpoint) ->
            bind(
                peer,
                endpoint
            )
        }
    }
