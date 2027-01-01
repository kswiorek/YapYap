package org.yapyap.testfixtures

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import org.yapyap.orchestrator.file.DefaultFileDescriptorStore
import org.yapyap.orchestrator.file.DefaultFileReceiveStore
import org.yapyap.orchestrator.file.DefaultPendingFilePullStore
import org.yapyap.orchestrator.identity.DefaultIdentityStore
import org.yapyap.orchestrator.read.DefaultReadTipStore
import org.yapyap.orchestrator.store.DefaultAccountSettingsStore
import org.yapyap.orchestrator.store.DefaultCausalHoldRepository
import org.yapyap.orchestrator.store.DefaultMessageDeliveryRepository
import org.yapyap.orchestrator.store.DefaultMessageRepository
import org.yapyap.orchestrator.store.DefaultMetadataRepository
import org.yapyap.orchestrator.store.DefaultNetworkGenesisStore
import org.yapyap.orchestrator.store.DefaultPendingSyncRepository
import org.yapyap.orchestrator.store.DefaultRoomFoldStore
import org.yapyap.orchestrator.store.DefaultRoomRepository
import org.yapyap.orchestrator.store.DefaultSpaceRepository
import org.yapyap.persistence.openMemoryDatabase
import org.yapyap.protocol.DeviceType
import org.yapyap.routing.store.DefaultFileIncomingStore
import org.yapyap.routing.store.DefaultFilePullAttemptStore
import org.yapyap.routing.store.DefaultFileSealStore
import org.yapyap.routing.store.DefaultFileTransferStore
import org.yapyap.routing.store.DefaultPacketDeduplicator
import org.yapyap.routing.store.DefaultPacketOutbox
import org.yapyap.routing.store.DefaultSyncAttemptStore
import kotlin.time.Clock

/**
 * The app's real stores over one fresh in-memory database: the rules that live in SQL (visibility, ordering, uniqueness,
 * foreign keys) are the app's own. Stores run on the caller's thread, so `runTest` keeps its virtual time; code under test
 * that works on several threads passes [dispatcher] a dispatcher of one thread. Close it from an `@AfterTest`.
 */
internal class TestStores(
    clock: Clock = FakeClock(),
    dispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
    deviceType: DeviceType = DeviceType.DESKTOP,
) : AutoCloseable {
    val connection = openMemoryDatabase()
    val database get() = connection.database

    val identity = DefaultIdentityStore(database, deviceType, clock = clock, dbDispatcher = dispatcher)
    val messages = DefaultMessageRepository(database, dispatcher)
    val rooms = DefaultRoomRepository(database, dispatcher)
    val spaces = DefaultSpaceRepository(database, dispatcher)
    val metadata = DefaultMetadataRepository(database, dispatcher)
    val accountSettings = DefaultAccountSettingsStore(database, dispatcher)
    val roomFold = DefaultRoomFoldStore(database, rooms, spaces, metadata, messages, accountSettings, dispatcher)
    val networkGenesis = DefaultNetworkGenesisStore(database, dispatcher)
    val causalHolds = DefaultCausalHoldRepository(database, dispatcher)
    val pendingSyncs = DefaultPendingSyncRepository(database, dispatcher)
    val deliveries = DefaultMessageDeliveryRepository(database, dispatcher)
    val readTips = DefaultReadTipStore(database, dispatcher)
    val fileDescriptors = DefaultFileDescriptorStore(database, dispatcher)
    val fileReceives = DefaultFileReceiveStore(database, dispatcher)
    val pendingFilePulls = DefaultPendingFilePullStore(database, dispatcher)

    val outbox = DefaultPacketOutbox(database, dispatcher)
    val deduplicator = DefaultPacketDeduplicator(database, dispatcher)
    val syncAttempts = DefaultSyncAttemptStore(database, dispatcher)
    val filePullAttempts = DefaultFilePullAttemptStore(database, dispatcher)
    val fileSeals = DefaultFileSealStore(database, dispatcher)
    val fileTransfers = DefaultFileTransferStore(database, dispatcher)
    val fileIncoming = DefaultFileIncomingStore(database, dispatcher)

    override fun close() = connection.driver.close()
}
