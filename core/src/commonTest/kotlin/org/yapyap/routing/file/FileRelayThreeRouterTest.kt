package org.yapyap.routing.file

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.runtime.file.FileState
import org.yapyap.protocol.MIN_FILE_CHUNK_SIZE_BYTES
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.TransferId
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.FileHeader
import org.yapyap.routing.file.port.FileReceiveEnd
import org.yapyap.routing.router.RouterConfig
import org.yapyap.routing.store.FileSealStatus
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/**
 * R3.3 relay path end to end (design §19 small-file rows): sender, two relays and a target over recording transports.
 *
 * Target offline: the sender deposits its remainder at both relays (gone-only stall signal), each relay becomes WHOLE.
 * Target online: both relays forward, the target reaches READY once from the mixed streams, and both relay copies are
 * gone (forget after delivery).
 */
class FileRelayThreeRouterTest {

    @Test
    fun offlineTarget_thenAwayMidForward_relaysFinishTheFile_readyOnceAndRelaysDrained() = fileMeshTest(
        FileNodeSpec(
            "alice",
            routerConfig = RouterConfig(
                chunkAckTimeout = 500.milliseconds,
                fileChunkRetryDelay = 200.milliseconds,
                relayBackupAfter = 200.milliseconds,
                fileSweepInterval = 600.milliseconds,
            ),
            // Both relays qualify (0.7 each reaches the 0.9 target together), so one deposit round covers both.
            reliability = mapOf("relay1" to 0.7, "relay2" to 0.7),
        ),
        relay("relay1"),
        relay("relay2"),
        FileNodeSpec("bob"),
        chunkSize = MIN_FILE_CHUNK_SIZE_BYTES,
    ) { mesh ->
        val (alice, relay1, relay2, bob) = mesh.nodes
        // Chunks reaching Bob, per transfer: they show both relays served bytes, not only that their rows were dropped.
        val chunksToBob = MutableStateFlow(emptyMap<TransferId, Int>())
        // The COMPLETE packets that reached the origin; a slow machine sends one again before its ACK is in.
        val completes = MutableStateFlow(emptySet<Uuid>())
        // Mid-forward, after this many chunks, Bob goes away.
        val bobLeft = CompletableDeferred<Unit>()
        mesh.onDelivered = { to, envelope ->
            val header = fileHeader(envelope)
            if (to === bob && header is FileHeader.Chunk) {
                chunksToBob.update { it + (header.transferId to (it[header.transferId] ?: 0) + 1) }
                if (chunksToBob.value.values.sum() >= CHUNKS_BEFORE_BOB_LEAVES && bobLeft.complete(Unit)) mesh.cut(bob)
            }
            if (to === alice && header is FileHeader.Complete) completes.update { it + envelope.packetId }
        }
        // Bob starts offline: its envelopes are held until it comes online after the deposit.
        mesh.hold(bob)

        val original = meshBytes(FILE_BYTES)
        val descriptor = alice.files.import(original, "big.bin")
        val fileId = descriptor.manifest.fileId
        // The harness runs no orchestrator: Bob's ingest creates the pull row admission asks for.
        bob.stores.pendingFilePulls.upsertPending(fileId, mesh.clock.now())
        alice.router.files.pushFile(fileId, bob.account)

        // Target offline: the sender deposits, both relays take the full suffix.
        val expectedChunks = ((descriptor.manifest.totalBytes - 1) / MIN_FILE_CHUNK_SIZE_BYTES + 1).toInt()
        val relays = listOf(relay1, relay2)
        for (relay in relays) {
            awaitThat { relay.stores.fileIncoming.relayHops().any { it.isWhole && it.storedChunks >= expectedChunks } }
        }
        val forwards = relays.map { relay ->
            val hop = relay.stores.fileIncoming.relayHops().single().transfer.transferId
            // The forward starts just after the hop's last chunk is stored.
            awaitThat { relay.stores.fileTransfers.bySourceTransfer(hop).isNotEmpty() }
            relay.stores.fileTransfers.bySourceTransfer(hop).single().transferId
        }

        // Target online: both relays forward; the target reaches READY once.
        mesh.release(bob)

        // Bob goes away mid-forward for longer than the stall timeout: his receive stalls (the call the pull
        // coordinator's gap check makes), and the relays' forwards stay as they are.
        bobLeft.await()
        mesh.clock.advanceBy(OrchestratorConfig().fileStallTimeout + 1.seconds)
        assertTrue(bob.files.engine.markStalled(fileId, mesh.clock.now()), "the file is part-way")
        val chunksBeforeReturn = chunksToBob.value
        // Long enough for the relays to check their forwards a few times (every 100 ms).
        delay(500.milliseconds)
        relays.zip(forwards).forEach { (relay, forward) ->
            assertEquals(true, relay.stores.fileTransfers.find(forward)?.status?.isLive)
        }
        mesh.restore(bob)

        bob.files.awaitReady(fileId)
        val received = assertNotNull(bob.stores.fileReceives.find(fileId), "receive must reach READY")
        assertEquals(fileId, received.manifest.fileId)
        assertEquals(descriptor.manifest.totalBytes, received.manifest.totalBytes)
        assertEquals(descriptor.manifest.totalBytes, received.contiguousBytes)
        assertIs<FileState.Available>(bob.files.transfers().fileState(fileId))
        assertContentEquals(original, bob.files.stored(fileId))

        // No coordinator here: answering the authors by hand sends COMPLETE to the direct author and both forwards.
        bob.router.files.endIncoming(fileId, FileReceiveEnd.Ready)

        // Forget after delivery: both relay copies are gone.
        for (relay in relays) awaitThat { relay.stores.fileIncoming.relayHops().isEmpty() }
        assertTrue(
            forwards.any { (chunksToBob.value[it] ?: 0) > (chunksBeforeReturn[it] ?: 0) },
            "the same forwards go on after Bob is back",
        )
        // The seal-level COMPLETE reaches the origin once: with none left in Bob's outbox, no other can come. An ACK of
        // the direct transfer lost while he was away may be there still, for its retry a minute later.
        completes.first { it.isNotEmpty() }
        awaitThat {
            bob.stores.outbox.listAllForTarget(alice.deviceId)
                .none { fileHeader(it.envelope) is FileHeader.Complete }
        }
        assertEquals(1, completes.value.size, "exactly one COMPLETE for the seal")
        // The sender's seal resolved DELIVERED on the target's confirmation.
        awaitThat { alice.stores.fileSeals.byFile(fileId).any { it.status == FileSealStatus.DELIVERED } }
    }

    private fun fileHeader(envelope: BinaryEnvelope): FileHeader? =
        envelope.takeIf { it.packetType == PacketType.FILE }?.let { FileHeader.decode(it.routingHeader) }

    private fun relay(name: String) = FileNodeSpec(
        name,
        account = "relay",
        // Transfers check themselves at a third of the sweep interval.
        routerConfig = RouterConfig(fileChunkRetryDelay = 200.milliseconds, fileSweepInterval = 300.milliseconds),
    )

    private companion object {
        const val CHUNKS_BEFORE_BOB_LEAVES = 10
        const val FILE_BYTES = 48 * MIN_FILE_CHUNK_SIZE_BYTES
    }
}
