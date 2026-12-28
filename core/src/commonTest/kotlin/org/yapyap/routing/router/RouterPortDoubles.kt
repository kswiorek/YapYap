@file:OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)

package org.yapyap.routing.router

import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.time.Instant
import kotlin.uuid.Uuid
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.SyncId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.FileManifest
import org.yapyap.protocol.envelopes.PacketNackReason
import org.yapyap.protocol.envelopes.SyncPayload
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.routing.call.port.CallPresenceSnapshotProvider
import org.yapyap.routing.file.port.FileAppendResult
import org.yapyap.routing.file.port.FileCoverage
import org.yapyap.routing.file.port.FileIngestPort
import org.yapyap.routing.file.port.FileIngestResult
import org.yapyap.routing.file.port.FileOfferVerdict
import org.yapyap.routing.file.port.FilePlaintextSource
import org.yapyap.routing.file.port.FileRefusalReason
import org.yapyap.routing.file.port.FileRequestSource
import org.yapyap.routing.file.port.PlaintextStream
import org.yapyap.routing.message.port.FrontierSnapshotProvider
import org.yapyap.routing.message.port.SyncPayloadProvider
import org.yapyap.routing.store.PacketDeduplicator

/** Router transport tests have no pending syncs: nothing to ask for, nothing served. */
internal class FakeSyncPayloadProvider : SyncPayloadProvider {
    override suspend fun syncRequest(syncId: SyncId): SyncPayload.Request? = null

    override suspend fun syncCandidates(syncId: SyncId): List<AccountId> = emptyList()

    override suspend fun syncsWithCandidate(account: AccountId): List<SyncId> = emptyList()

    override suspend fun serveSync(request: SyncPayload.Request, requester: AccountId, requesterRole: DeviceRole): List<DagPayload> =
        emptyList()
}

internal class FakeFrontierSnapshotProvider : FrontierSnapshotProvider {
    override suspend fun latestRoomFrontiers(account: AccountId, role: DeviceRole): List<Pair<RoomId, List<MessageId>>> = emptyList()
}

/** Call presence snapshot with no calls in progress, for router tests that never touch calls. */
internal class NoopCallPresence : CallPresenceSnapshotProvider {
    override suspend fun callPresenceFor(account: AccountId): List<SystemPayload.CallPresence> = emptyList()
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

/** Scriptable [FilePlaintextSource] for pusher tests. */
internal class FakeFilePlaintextSource(
    var describeImpl: (FileId) -> FileManifest? = { null },
    var openImpl: (FileId, Long) -> PlaintextStream? = { _, _ -> null },
) : FilePlaintextSource {
    override suspend fun describe(fileId: FileId): FileManifest? = describeImpl(fileId)

    override suspend fun open(fileId: FileId, fromOffset: Long): PlaintextStream? =
        openImpl(fileId, fromOffset)
}

internal class RecordingPacketDeduplicator(private val delegate: PacketDeduplicator) : PacketDeduplicator by delegate {
    private val seenLog = MutableStateFlow<List<Pair<Uuid, Boolean>>>(emptyList())
    private val nackLog = MutableStateFlow<List<Pair<Uuid, PacketNackReason>>>(emptyList())

    /** Each packet asked about, with whether it was new, in order. */
    val firstSeenCalls: List<Pair<Uuid, Boolean>> get() = seenLog.value
    val markNackedCalls: List<Pair<Uuid, PacketNackReason>> get() = nackLog.value

    suspend fun awaitFirstSeen(count: Int) {
        seenLog.first { it.size >= count }
    }

    override suspend fun firstSeen(packetId: Uuid, sourceDeviceId: PeerId, receivedAt: Instant): Boolean =
        delegate.firstSeen(packetId, sourceDeviceId, receivedAt).also { new -> seenLog.update { it + (packetId to new) } }

    override suspend fun markNacked(packetId: Uuid, sourceDeviceId: PeerId, nackReason: PacketNackReason) {
        nackLog.update { it + (packetId to nackReason) }
        delegate.markNacked(packetId, sourceDeviceId, nackReason)
    }
}
