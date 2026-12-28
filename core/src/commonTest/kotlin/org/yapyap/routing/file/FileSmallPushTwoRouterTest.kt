package org.yapyap.routing.file

import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.file.FileReceiveStatus
import org.yapyap.orchestrator.runtime.file.FileState
import org.yapyap.routing.file.port.FileReceiveEnd
import org.yapyap.routing.router.TEST_CHUNK_BYTES
import org.yapyap.routing.store.FileSealStatus
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * Fast path: two routers over recording transports move a small file end to end. Same wiring as
 * [FileSmallPushLiveIntegrationTest] (real protection, pusher, receive engine, GUI facade) but with pumped Tor sends,
 * so it runs in seconds in the normal suite.
 */
class FileSmallPushTwoRouterTest {

    @Test
    fun twoRouters_smallFilePush_reachesReadyWithIdenticalFileId() = push(
        originalBytes = 96 * 1024,
        fileConfig = OrchestratorConfig(fileCheckpointBytes = 16L * 1024, fileCheckpointInterval = 200.milliseconds),
        chunkSize = 64 * 1024,
    )

    /**
     * R3.1 realistic case: a 10 MB file (above the 16-chunk window) between two real routers with the default
     * [OrchestratorConfig] reaches READY — the case that deadlocked before the per-transfer actor engine.
     */
    @Test
    fun twoRouters_tenMegabytePush_reachesReadyWithDefaultConfig() = push(
        originalBytes = 10 * 1024 * 1024,
        fileConfig = OrchestratorConfig(),
        chunkSize = TEST_CHUNK_BYTES,
    )

    private fun push(originalBytes: Int, fileConfig: OrchestratorConfig, chunkSize: Int) = fileMeshTest(
        FileNodeSpec("alice", fileConfig = fileConfig),
        FileNodeSpec("bob", fileConfig = fileConfig),
        chunkSize = chunkSize,
    ) { mesh ->
        val (alice, bob) = mesh.nodes
        val original = meshBytes(originalBytes)
        val descriptor = alice.files.import(original, "small.bin")
        val fileId = descriptor.manifest.fileId
        // The harness runs no orchestrator: Bob's ingest decision (≤ autoDownloadMaxBytes) creates the pull row the
        // OFFER's admission asks for.
        bob.stores.pendingFilePulls.upsertPending(fileId, mesh.clock.now())

        alice.router.files.pushFile(fileId, bob.account)
        bob.files.awaitReady(fileId)

        val received = assertNotNull(bob.stores.fileReceives.find(fileId), "receive must reach READY")
        assertEquals(fileId, received.manifest.fileId)
        assertEquals(FileReceiveStatus.READY, received.status)
        assertEquals(descriptor.manifest.totalBytes, received.manifest.totalBytes)
        assertEquals(descriptor.manifest.totalBytes, received.contiguousBytes)
        assertIs<FileState.Available>(bob.files.transfers().fileState(fileId))
        assertContentEquals(original, bob.files.stored(fileId))
        // The router does not collect the engine's ends: the coordinator calls endIncoming on READY, and no
        // coordinator runs here.
        bob.router.files.endIncoming(fileId, FileReceiveEnd.Ready)

        // The sender's side resolves too: Bob's COMPLETE ends Alice's push.
        awaitThat { alice.stores.fileSeals.byFile(fileId).all { it.status == FileSealStatus.DELIVERED } }
        val seals = alice.stores.fileSeals.byFile(fileId)
        assertTrue(seals.isNotEmpty(), "alice pushed the file")
        // A direct push never deposits when the target stays online: only direct transfers.
        val transfers = seals.flatMap { alice.stores.fileTransfers.bySeal(it.sealId) }
        assertTrue(transfers.isNotEmpty())
        assertTrue(transfers.all { it.peer == bob.deviceId })
    }
}
