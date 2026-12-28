package org.yapyap.routing.file

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.yapyap.crypto.e2ee.buildTestPeerIdentity
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.logging.AppLog
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.file.DefaultFilePullCoordinator
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.LargeFileFrame
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MessageAttachment
import org.yapyap.routing.router.RouterConfig
import org.yapyap.routing.router.RouterEnvironment
import org.yapyap.routing.router.RouterHarness
import org.yapyap.routing.router.TEST_CHUNK_BYTES
import org.yapyap.routing.router.ratchetProtections
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.PrintingAppLogger
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.session.SessionPhase
import org.yapyap.transport.tor.RecordingTorTransport
import org.yapyap.transport.tor.TorIncomingEnvelope
import org.yapyap.transport.webrtc.RecordingWebRtcTransport
import org.yapyap.transport.webrtc.types.FileChannelId
import org.yapyap.transport.webrtc.types.WebRtcFileChannelEvent
import org.yapyap.transport.webrtc.types.WebRtcFileFrame
import org.yapyap.transport.webrtc.types.WebRtcSessionState
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** One device of a [FileMesh]. */
internal class FileNodeSpec(
    val name: String,
    val account: String = name,
    val routerConfig: RouterConfig = RouterConfig(),
    val fileConfig: OrchestratorConfig = OrchestratorConfig(),
    /** Runs the pull coordinator, which asks for the files of the messages that arrive. */
    val coordinated: Boolean = false,
    /** A WebRTC session this device asks for comes up. */
    val opensSessions: Boolean = false,
    /** How reliable this device has found others to be, by their names, before its router starts. */
    val reliability: Map<String, Double> = emptyMap(),
)

internal class FileNode(
    val member: FileMember,
    val files: FileDevice,
    val harness: RouterHarness,
) {
    val account: AccountId get() = member.account
    val deviceId: PeerId get() = member.peer.device.deviceId
    val world get() = files.world
    val stores get() = files.world.stores
    val router get() = harness.router
    val tor: RecordingTorTransport get() = harness.tor
    val webRtc: RecordingWebRtcTransport get() = harness.webRtc
    val coordinator: DefaultFilePullCoordinator by lazy {
        world.pullCoordinator(files.engine, fileCarrier = router.files, timeSource = TimeSource.Monotonic)
    }
}

/**
 * Whole routers with their files, on real threads: pumps carry each one's Tor sends to the envelope's target and its
 * file frames and channel closes to the channel's peer. All share one clock, which follows real time.
 */
internal class FileMesh private constructor(
    val clock: FakeClock,
    val nodes: List<FileNode>,
) {
    private val byDevice = nodes.associateBy { it.deviceId }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Tor envelopes are carried, and [onDelivered] runs, on this one thread. */
    private val torPump = Dispatchers.Default.limitedParallelism(1)
    private val held = mutableMapOf<FileNode, MutableList<Pair<FileNode, BinaryEnvelope>>>()
    private val cutOff = MutableStateFlow(emptySet<FileNode>())

    /** Runs after each Tor envelope reached its target. */
    var onDelivered: (to: FileNode, envelope: BinaryEnvelope) -> Unit = { _, _ -> }

    /** Whether a file frame gets through. */
    var passes: (from: FileNode, channel: FileChannelId, frame: LargeFileFrame) -> Boolean = { _, _, _ -> true }

    private val frameLog = MutableStateFlow(emptyList<Pair<FileNode, LargeFileFrame>>())

    /** Every file frame sent, with its sender. */
    val frames: List<Pair<FileNode, LargeFileFrame>> get() = frameLog.value

    /** The offsets asked for by every PULL, in order. */
    val pullOffsets: List<Long> get() = frames.mapNotNull { (it.second as? LargeFileFrame.Pull)?.fromOffset }

    /** Envelopes for [node] wait until [release]. */
    suspend fun hold(node: FileNode) = withContext(torPump) { held.getOrPut(node) { mutableListOf() }; Unit }

    suspend fun release(node: FileNode) = withContext(torPump) {
        held.remove(node).orEmpty().forEach { (from, envelope) -> deliver(from, node, envelope) }
    }

    /** From now on nothing reaches or leaves [node]. */
    fun cut(node: FileNode) = cutOff.update { it + node }

    fun restore(node: FileNode) = cutOff.update { it - node }

    /** One room on every node, with the accounts of all of them as members. */
    suspend fun shareRoom() {
        val room = nodes.first().world.chat.room
        for (node in nodes) {
            if (node !== nodes.first()) node.world.chat.addRoom(id = room)
            for (account in nodes.map { it.account }.distinct()) node.world.chat.join(account, room)
        }
    }

    /** Imports [bytes] on [from] and puts a message carrying them into every node's [shareRoom] room. */
    suspend fun publish(from: FileNode, bytes: ByteArray, fileName: String = "big.bin"): DagPayload.Text {
        val manifest = from.files.import(bytes, fileName).manifest
        val chat = from.world.chat
        val message = chat.text(
            sender = from.account,
            attachments = listOf(MessageAttachment(manifest.fileId, fileName, manifest.mimeType, manifest.totalBytes)),
        )
        for (node in nodes) node.world.chat.store(message)
        return message
    }

    private suspend fun start(specs: List<FileNodeSpec>) {
        for (node in nodes) node.router.start()
        for ((node, spec) in nodes.zip(specs)) {
            if (spec.coordinated) node.coordinator.start(scope)
            scope.launch(torPump) { carryTor(node) }
            scope.launch { carryFrames(node) }
            // Closes have their own path, as in the real backend, and may overtake frames sent before them.
            scope.launch { carryCloses(node) }
            if (spec.opensSessions) scope.launch { openSessions(node) }
        }
        scope.launch {
            while (true) {
                delay(TICK)
                clock.advanceBy(TICK)
            }
        }
    }

    private suspend fun carryTor(from: FileNode) {
        var carried = 0
        while (true) {
            val sends = from.tor.awaitSends(carried + 1)
            while (carried < sends.size) {
                val envelope = sends[carried++].second
                val to = byDevice[envelope.target] ?: continue
                if (from in cutOff.value || to in cutOff.value) continue
                held[to]?.add(from to envelope) ?: deliver(from, to, envelope)
            }
        }
    }

    private suspend fun deliver(from: FileNode, to: FileNode, envelope: BinaryEnvelope) {
        while (!to.tor.tryEmitIncoming(TorIncomingEnvelope(from.tor.advertisedEndpoint, envelope))) delay(TICK)
        onDelivered(to, envelope)
    }

    private suspend fun carryFrames(from: FileNode) {
        for ((channel, payload) in from.webRtc.sentFileFrames) {
            val frame = LargeFileFrame.decode(payload)
            frameLog.update { it + (from to frame) }
            if (!passes(from, channel, frame)) continue
            val to = byDevice.getValue(channel.peer)
            val incoming = WebRtcFileFrame(FileChannelId(from.deviceId, channel.label), payload)
            while (!to.webRtc.tryEmitFileFrame(incoming)) delay(2.milliseconds)
        }
    }

    private suspend fun carryCloses(from: FileNode) {
        for (channel in from.webRtc.closedFileChannels) {
            byDevice.getValue(channel.peer).webRtc.tryEmitFileChannelEvent(
                WebRtcFileChannelEvent.Removed(FileChannelId(from.deviceId, channel.label)),
            )
        }
    }

    private suspend fun openSessions(node: FileNode) {
        val opened = mutableSetOf<PeerId>()
        while (true) {
            delay(TICK)
            for (peer in node.webRtc.openSessionCalls.toList()) {
                if (!opened.add(peer)) continue
                // The channel first, as in the real backend: CONNECTED means it is open already.
                node.webRtc.simulateEnvelopeChannelOpen(peer)
                node.webRtc.setSessionState(WebRtcSessionState(peer, SessionPhase.CONNECTED))
            }
        }
    }

    private suspend fun close() {
        scope.coroutineContext[Job]?.cancelAndJoin()
        for (node in nodes) node.router.stop()
        for (node in nodes) node.files.close()
    }

    companion object {
        private val TICK = 10.milliseconds

        suspend fun run(specs: List<FileNodeSpec>, chunkSize: Int, block: suspend CoroutineScope.(FileMesh) -> Unit) {
            val crypto = DefaultCryptoProvider()
            val clock = FakeClock(epochSeconds(10_000L))
            val members = specs.map {
                FileMember(
                    AccountId("${it.account}-account"),
                    buildTestPeerIdentity(crypto, "file-mesh-${it.name}"),
                    TorEndpoint("${it.name}.onion", 80),
                )
            }
            val nodes = specs.zip(members).map { (spec, member) ->
                val files = FileDevice.start(member.account, clock)
                files.world.config.value = spec.fileConfig
                val identity = fileIdentities(member, members - member, crypto)
                val harness = RouterHarness(
                    identity = identity,
                    env = RouterEnvironment(files.world.stores, clock, Dispatchers.Default),
                    tor = RecordingTorTransport(checkNotNull(member.endpoint)),
                    config = spec.routerConfig,
                    protections = ratchetProtections(identity, clock, crypto),
                    files = files.ports,
                    plaintext = files.world.plaintext,
                    fileChunkSize = chunkSize,
                )
                for ((name, score) in spec.reliability) {
                    val other = members[specs.indexOfFirst { it.name == name }]
                    harness.availability.reliability[other.peer.device.deviceId] = score
                }
                FileNode(member, files, harness)
            }
            val mesh = FileMesh(clock, nodes)
            try {
                mesh.start(specs)
                coroutineScope { block(mesh) }
            } finally {
                mesh.close()
            }
        }
    }
}

/** A test of a [FileMesh] of [specs]: every wait is for a signal or a store, all under one generous limit. */
internal fun fileMeshTest(
    vararg specs: FileNodeSpec,
    chunkSize: Int = TEST_CHUNK_BYTES,
    block: suspend CoroutineScope.(FileMesh) -> Unit,
) {
    AppLog.init(PrintingAppLogger())
    try {
        runBlocking { withTimeout(120.seconds) { FileMesh.run(specs.toList(), chunkSize, block) } }
    } finally {
        AppLog.reset()
    }
}

/** Waits for a state no flow reports, such as a store's row. */
internal suspend fun awaitThat(condition: suspend () -> Boolean) {
    while (!condition()) delay(10.milliseconds)
}

/** [size] bytes that differ by [seed]. */
internal fun meshBytes(size: Int, seed: Int = 0): ByteArray = ByteArray(size) { (it * 7 + seed).toByte() }
