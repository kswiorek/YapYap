package org.yapyap.orchestrator.runtime.room

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.ServiceWorld
import org.yapyap.orchestrator.dag.DefaultDagEngine
import org.yapyap.orchestrator.dag.DefaultDerivedRooms
import org.yapyap.orchestrator.file.MediaPush
import org.yapyap.orchestrator.fold.room.DefaultRoomEventProjector
import org.yapyap.orchestrator.runtime.settings.DefaultAccountSettingsService
import org.yapyap.orchestrator.space.SpaceViewReader
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeSignatureProvider
import org.yapyap.testfixtures.RecordingOutgoingAttachments
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest

/**
 * One device of an account over the real engine, projector and stores, with the services that write and show its direct
 * and self rooms. Close its [world] from an `@AfterTest`.
 */
internal class RoomDevice(name: String) {
    val world = ServiceWorld(localDevice = PeerId(name))
    private val stores = world.stores
    val derivedRooms = DefaultDerivedRooms(stores.identity, world.identities, world.crypto)
    val engine = DefaultDagEngine(
        messageRepository = stores.messages,
        causalHoldRepository = stores.causalHolds,
        roomRepository = stores.rooms,
        derivedRooms = derivedRooms,
        identityReader = stores.identity,
        localIdentity = world.identities,
        signatureProvider = FakeSignatureProvider(),
        cryptoProvider = world.crypto,
        clock = FakeClock(epochSeconds(1_000)),
    )
    val projector = DefaultRoomEventProjector(
        pipeline = world.pipeline,
        dagEngine = engine,
        globalEventProjector = world.globalEvents,
        messageRepository = stores.messages,
        roomRepository = stores.rooms,
        foldStore = stores.roomFold,
        identityReader = stores.identity,
        localIdentity = world.identities,
        cryptoProvider = world.crypto,
        messageCarrier = world.carrier,
        mediaPush = MediaPush(RecordingOutgoingAttachments(), stores.rooms, world.identities),
        config = MutableStateFlow(OrchestratorConfig()),
        derivedRooms = derivedRooms,
    )
    val settings = DefaultAccountSettingsService(stores.accountSettings, projector)
    val rooms = DefaultRoomService(
        projector, stores.rooms, stores.messages, world.pipeline, engine, stores.identity, world.identities,
        SpaceViewReader(stores.rooms, stores.spaces, world.crypto), stores.metadata, derivedRooms, world.globalEvents,
    )
    val sent: List<DagPayload> get() = world.carrier.sent.map { it.payload }

    suspend fun boot(scope: TestScope, provisional: Boolean = false) {
        world.local(provisional = provisional)
        projector.start(scope.backgroundScope)
        settings.start(scope.backgroundScope)
        rooms.start(scope.backgroundScope)
        scope.runCurrent()
    }

    /** Takes in what [other] sent, folded as at a start. */
    suspend fun receive(other: RoomDevice, scope: TestScope) {
        projector.stop()
        other.sent.forEach { engine.ingest(it) }
        projector.start(scope.backgroundScope)
        scope.runCurrent()
    }
}
