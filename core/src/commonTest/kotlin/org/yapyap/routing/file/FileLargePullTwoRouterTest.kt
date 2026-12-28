package org.yapyap.routing.file

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.IngestResult
import org.yapyap.orchestrator.file.FileReceiveStatus
import org.yapyap.protocol.FileId
import org.yapyap.protocol.LargeFileFrame
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.blockSizeFor
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.routing.file.port.FileEvent
import org.yapyap.routing.router.RouterConfig
import org.yapyap.testfixtures.TestFiles
import org.yapyap.transport.session.SessionPhase

/**
 * End-to-end: two routers move a large file over WebRTC fetch channels, driven by the real receive engine, serve gate
 * and pull coordinator. The Tor mesh only carries signaling-sized traffic; no FILE packet and no FILE outbox row is
 * ever produced on either side.
 */
class FileLargePullTwoRouterTest {

    @Test
    fun autoDownload_endToEnd_largeFileReachesReady() = largeTest { mesh, alice, bob ->
        val bytes = meshBytes(FILE_BYTES)
        val fileId = receive(bob, mesh.publish(alice, bytes))

        bob.files.awaitReady(fileId)

        assertContentEquals(bytes, bob.files.stored(fileId))
        assertNothingLargeOverTor(mesh)
    }

    @Test
    fun aboveLimit_gatedUntilAccepted() = largeTest(autoDownloadMaxBytes = FILE_BYTES - 1L) { mesh, alice, bob ->
        val bytes = meshBytes(FILE_BYTES)
        val message = mesh.publish(alice, bytes)
        val fileId = receive(bob, message)
        // The coordinator takes messages one by one: once it has asked for a later one, it is done with the gated one.
        val barrier = receive(bob, mesh.publish(alice, meshBytes(1024, seed = 1), "small.bin"))
        awaitThat { bob.stores.pendingFilePulls.find(barrier) != null }

        // Gated: nothing is stored and no request or fetch starts before the click.
        assertNull(bob.stores.fileReceives.find(fileId), "above the limit nothing is stored")
        assertNull(bob.stores.pendingFilePulls.find(fileId))
        assertTrue(bob.webRtc.openSessionCalls.isEmpty())
        assertTrue(mesh.frames.isEmpty())
        // Download re-opens the pull and the fetch completes end to end.
        bob.files.transfers(bob.coordinator).downloadFile(fileId)

        bob.files.awaitReady(fileId)
        assertContentEquals(bytes, bob.files.stored(fileId))
        awaitThat { bob.stores.pendingFilePulls.find(fileId) == null }
    }

    @Test
    fun sessionDrop_midFile_resumesFromCheckpoint() = largeTest { mesh, alice, bob ->
        val bytes = meshBytes(FILE_BYTES)
        // Only the first frames of the first channel arrive; the rest are lost with the channel.
        var firstChannel: String? = null
        var delivered = 0
        mesh.passes = { _, channel, frame ->
            if (frame !is LargeFileFrame.Data) {
                true
            } else {
                if (firstChannel == null) firstChannel = channel.label
                channel.label != firstChannel || delivered++ < 4
            }
        }
        val fileId = receive(bob, mesh.publish(alice, bytes))
        awaitThat { (bob.stores.fileReceives.find(fileId)?.contiguousBytes ?: 0L) >= 2 * FRAME_BYTES }

        bob.webRtc.closeFileChannel(bob.webRtc.openedChannels.single())

        bob.files.awaitReady(fileId)
        assertTrue(mesh.pullOffsets.size >= 2, "a fresh fetch after the drop, got ${mesh.pullOffsets}")
        assertTrue(mesh.pullOffsets[1] > 0, "resume starts at P, got ${mesh.pullOffsets}")
        assertContentEquals(bytes, bob.files.stored(fileId))
    }

    @Test
    fun allHoldersOffline_pendingThenFetchedWhenOnline() = largeTest { mesh, alice, bob ->
        val bytes = meshBytes(FILE_BYTES)
        bob.tor.unlinkedEndpoints.add(alice.tor.advertisedEndpoint)
        val fileId = receive(bob, mesh.publish(alice, bytes))
        // The loop looked for someone to ask and found nobody.
        awaitThat { (bob.stores.filePullAttempts.findById(fileId)?.attempts ?: 0) > 0 }

        assertNotNull(bob.stores.pendingFilePulls.find(fileId))
        assertTrue(bob.webRtc.openSessionCalls.isEmpty(), "unreachable candidate is not asked")
        assertTrue(mesh.frames.isEmpty())
        // The holder comes online: the pending request fires and completes.
        bob.tor.unlinkedEndpoints.remove(alice.tor.advertisedEndpoint)
        bob.tor.setSessionState(alice.tor.advertisedEndpoint, SessionPhase.CONNECTED)

        bob.files.awaitReady(fileId)
        assertContentEquals(bytes, bob.files.stored(fileId))
    }

    @Test
    fun holderOnline_noSession_reportsNoDirectConnection() =
        largeTest(sessionOpenTimeout = 200.milliseconds, opensSessions = false) { mesh, alice, bob ->
            val reported = CompletableDeferred<Unit>()
            val collect = launch(start = CoroutineStart.UNDISPATCHED) {
                bob.router.files.fileEvents.first { it is FileEvent.NoDirectConnection }
                reported.complete(Unit)
            }
            val fileId = receive(bob, mesh.publish(alice, meshBytes(FILE_BYTES)))

            reported.await()
            collect.join()

            // Online-but-unconnectable is never a decline and never falls back to Tor.
            assertNotNull(bob.stores.pendingFilePulls.find(fileId), "request stays pending")
            assertTrue(bob.webRtc.openSessionCalls.isNotEmpty(), "sessions were attempted")
            assertTrue(mesh.frames.isEmpty(), "no fetch without a session")
            assertNothingLargeOverTor(mesh)
        }

    /**
     * Default checkpoint (8 MiB) and window (32 MiB): bounded memory with production cadence. Frames stay small so the
     * 64 MB transfer stays fast.
     */
    @Test
    fun largeFetch_64MB_defaultCheckpointAndWindow() = largeTest(fileConfig = OrchestratorConfig()) { mesh, alice, bob ->
        val bytes = meshBytes(64 * 1024 * 1024)
        val fileId = receive(bob, mesh.publish(alice, bytes))

        bob.files.awaitReady(fileId)

        assertContentEquals(bytes, bob.files.stored(fileId))
        assertNothingLargeOverTor(mesh)
    }

    @Test
    fun mismatchAtSource_abortsAndRetries() = largeTest { mesh, alice, bob ->
        val message = mesh.publish(alice, meshBytes(FILE_BYTES))
        val fileId = message.attachments.single().fileId
        // Corrupt the holder's stored copy in its second block: every serve ABORTs there. The holder's two-pass check
        // catches it before any bad byte goes out, so the receiver never records a mismatch.
        val corruptAt = blockSizeFor(FILE_BYTES.toLong()) + 10
        TestFiles.overwrite(
            alice.files.storePath(fileId),
            corruptAt.toLong(),
            alice.files.stored(fileId)[corruptAt] + 1,
        )
        receive(bob, message)

        // The same holder is asked again, from the checkpointed prefix, and ABORTs again.
        awaitThat { mesh.pullOffsets.size >= 2 }

        assertTrue(mesh.frames.any { (from, frame) -> from === alice && frame is LargeFileFrame.Abort }, "holder ABORTs")
        assertNotEquals(FileReceiveStatus.READY, bob.stores.fileReceives.find(fileId)?.status)
        assertEquals(0, bob.stores.fileReceives.find(fileId)?.hashMismatches, "no bad byte went out")
    }

    @Test
    fun twoConcurrentFetches_fromOnePeer() = largeTest { mesh, alice, bob ->
        // Two files from the same holder: both stream at once on their own channels.
        val bytesA = meshBytes(FILE_BYTES)
        val bytesB = meshBytes(FILE_BYTES, seed = 1)
        val messageA = mesh.publish(alice, bytesA)
        val messageB = mesh.publish(alice, bytesB, "b.bin")

        val fileA = receive(bob, messageA)
        val fileB = receive(bob, messageB)

        bob.files.awaitReady(fileA)
        bob.files.awaitReady(fileB)
        assertContentEquals(bytesA, bob.files.stored(fileA))
        assertContentEquals(bytesB, bob.files.stored(fileB))
    }

    /** [node]'s coordinator hears of [message], as from the pipeline; returns the file it carries. */
    private fun receive(node: FileNode, message: DagPayload.Text): FileId {
        node.world.pipeline.emit(IngestResult.Inserted(message))
        return message.attachments.single().fileId
    }

    private fun assertNothingLargeOverTor(mesh: FileMesh) {
        for (node in mesh.nodes) {
            assertTrue(node.tor.sendsExcludingHeartbeat().none { it.second.packetType == PacketType.FILE })
            assertTrue(node.harness.outbox.enqueued.none { it.packetType == PacketType.FILE }, "no FILE outbox rows")
        }
    }

    private fun largeTest(
        autoDownloadMaxBytes: Long = 250L * 1024 * 1024,
        sessionOpenTimeout: Duration = 5.seconds,
        opensSessions: Boolean = true,
        fileConfig: OrchestratorConfig = OrchestratorConfig(
            fileCheckpointBytes = 16L * 1024,
            fileCheckpointInterval = 200.milliseconds,
        ),
        block: suspend CoroutineScope.(FileMesh, alice: FileNode, bob: FileNode) -> Unit,
    ) {
        val routerConfig = RouterConfig(
            // Small files end here, so a few MiB take the large path.
            smallFileMaxBytes = 256L * 1024,
            largeFileSessionOpenTimeout = sessionOpenTimeout,
            retryLoopMaxIdlePoll = 100.milliseconds,
            candidateRetryDelay = 300.milliseconds,
            candidateMaxRetryDelay = 300.milliseconds,
        )
        fileMeshTest(
            FileNodeSpec("alice", routerConfig = routerConfig, fileConfig = fileConfig),
            FileNodeSpec(
                "bob",
                routerConfig = routerConfig,
                fileConfig = fileConfig.copy(autoDownloadMaxBytes = autoDownloadMaxBytes),
                coordinated = true,
                opensSessions = opensSessions,
            ),
            chunkSize = FRAME_BYTES,
        ) { mesh ->
            mesh.shareRoom()
            val (alice, bob) = mesh.nodes
            block(mesh, alice, bob)
        }
    }

    private companion object {
        const val FRAME_BYTES = 32 * 1024

        /** Three blocks of the block-hash rule. */
        const val FILE_BYTES = 3 * 1024 * 1024
    }
}
