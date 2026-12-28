package org.yapyap.routing.router

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.yapyap.protection.service.EnvelopeProtections
import org.yapyap.routing.call.port.CallPresenceSnapshotProvider
import org.yapyap.routing.file.port.FileIngestPort
import org.yapyap.routing.file.port.FilePlaintextSource
import org.yapyap.routing.file.port.FileRequestSource
import org.yapyap.routing.message.port.SyncPayloadProvider
import org.yapyap.routing.presence.FakePeerAvailabilityStore
import org.yapyap.routing.store.FileIncomingStore
import org.yapyap.routing.store.FilePullAttemptStore
import org.yapyap.routing.store.FileSealStore
import org.yapyap.routing.store.FileTransferStore
import org.yapyap.routing.store.PacketDeduplicator
import org.yapyap.routing.store.PacketOutbox
import org.yapyap.routing.store.PeerAvailabilityStore
import org.yapyap.routing.store.SyncAttemptStore
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.FakePushGatewayCredentials
import org.yapyap.testfixtures.RecordingFcmClient
import org.yapyap.testfixtures.RecordingWebPushClient
import org.yapyap.testfixtures.TestStores
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.tor.RecordingTorTransport
import org.yapyap.transport.webrtc.RecordingWebRtcTransport
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

/**
 * A whole [DefaultRouter] over recording transports and the real stores. The router works on real threads, so pass
 * [stores] built with a dispatcher of one thread ([routerStores]) and wait for signals, not for time.
 */
internal class RouterHarness(
    val identity: FakeIdentities,
    stores: TestStores,
    val tor: RecordingTorTransport = RecordingTorTransport(),
    val webRtc: RecordingWebRtcTransport = RecordingWebRtcTransport(),
    val clock: Clock = FakeClock(epochSeconds(10_000)),
    config: RouterConfig = RouterConfig(),
    protections: EnvelopeProtections = passthroughProtections(),
    syncPayloads: SyncPayloadProvider = FakeSyncPayloadProvider(),
    files: FakeFilePorts = RefusingFilePorts(),
    plaintext: FilePlaintextSource = FakeFilePlaintextSource(),
    fileChunkSize: Int = TEST_CHUNK_BYTES,
    devices: DeviceDirectory = identity,
) {
    val outbox = RecordingPacketOutbox(stores.outbox)
    val dedup = RecordingPacketDeduplicator(stores.deduplicator)
    val availability = FakePeerAvailabilityStore()
    val router = assembleRouter(
        ctx = testRoutingContext(identity, tor, webRtc, clock, config, protections, fileChunkSize, devices),
        routes = identity,
        dedup = dedup,
        outbox = outbox,
        availability = availability,
        syncAttempts = stores.syncAttempts,
        syncPayloads = syncPayloads,
        files = files,
        requests = files,
        plaintext = plaintext,
        seals = stores.fileSeals,
        transfers = stores.fileTransfers,
        incoming = stores.fileIncoming,
        pullAttempts = stores.filePullAttempts,
    )

    /** Runs [block] with the router started, and stops it whatever happens. */
    suspend fun <T> running(block: suspend () -> T): T {
        router.start()
        try {
            return block()
        } finally {
            router.stop()
        }
    }
}

/** A test of whole routers: they work on real threads, so every wait is for a signal, all under one generous limit. */
internal fun routerTest(block: suspend CoroutineScope.(TestStores) -> Unit) {
    runBlocking {
        routerStores().use { stores -> withTimeout(30.seconds) { block(stores) } }
    }
}

/** The one place a test's [DefaultRouter] is put together. */
internal fun assembleRouter(
    ctx: RoutingContext,
    routes: DeviceRouteStore,
    dedup: PacketDeduplicator,
    outbox: PacketOutbox,
    availability: PeerAvailabilityStore,
    syncAttempts: SyncAttemptStore,
    syncPayloads: SyncPayloadProvider,
    files: FileIngestPort,
    requests: FileRequestSource,
    plaintext: FilePlaintextSource,
    seals: FileSealStore,
    transfers: FileTransferStore,
    incoming: FileIncomingStore,
    pullAttempts: FilePullAttemptStore,
    callPresence: CallPresenceSnapshotProvider = NoopCallPresence(),
): DefaultRouter = DefaultRouter(
    ctx = ctx,
    routes = routes,
    packetDeduplicator = dedup,
    packetOutbox = outbox,
    peerAvailabilityStore = availability,
    syncAttemptStore = syncAttempts,
    syncPayloadProvider = syncPayloads,
    frontierSnapshotProvider = FakeFrontierSnapshotProvider(),
    spaceOffers = null,
    readStates = null,
    callPresenceSnapshotProvider = callPresence,
    fileIngest = files,
    fileRequests = requests,
    filePlaintext = plaintext,
    fileSealStore = seals,
    fileTransferStore = transfers,
    fileIncomingStore = incoming,
    filePullAttemptStore = pullAttempts,
    fcm = RecordingFcmClient(),
    webPush = RecordingWebPushClient(),
    pushGatewayCredentials = FakePushGatewayCredentials(),
)
