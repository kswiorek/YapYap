package org.yapyap.routing.file

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.LargeFileFrame
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.FileManifest
import org.yapyap.routing.file.port.FileAppendResult
import org.yapyap.routing.file.port.FileCoverage
import org.yapyap.routing.file.port.FileEvent
import org.yapyap.routing.file.port.FileIngestResult
import org.yapyap.routing.file.port.FileOfferVerdict
import org.yapyap.routing.file.port.FilePlaintextSource
import org.yapyap.routing.file.port.PlaintextRead
import org.yapyap.routing.file.port.PlaintextStream
import org.yapyap.routing.link.LinkKeeper
import org.yapyap.routing.link.LinkKeeperConfig
import org.yapyap.routing.router.FakeFilePorts
import org.yapyap.routing.router.RouterConfig
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.TestStores
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.session.SessionPhase
import org.yapyap.transport.session.SessionTransport
import org.yapyap.transport.webrtc.RecordingWebRtcTransport
import org.yapyap.transport.webrtc.types.FileChannelId
import org.yapyap.transport.webrtc.types.WebRtcFileChannelEvent
import org.yapyap.transport.webrtc.types.WebRtcFileFrame
import org.yapyap.transport.webrtc.types.WebRtcSessionState

/**
 * Large request path, routing side: the fetch strategy opens a WebRTC
 * session ([LinkKeeper.await]) and then runs a fetch. PULL_OK and
 * DECLINED are the attempt's outcomes with no WAITING state; unreachable
 * candidates stay PENDING; online-but-unconnectable reports "no direct
 * connection". Nothing large touches the outbox or Tor.
 */
class LargeFileStrategyTest {

    private val localDevice = PeerId("large-loop-local-device-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
    private val holderDevice = PeerId("large-loop-holder-device-bbbbbbbbbbbbbbbbbbbbbbbbbbb")
    private val holderDevice2 = PeerId("large-loop-holder2-device-cccccccccccccccccccccccccccc")
    private val holderAccount = AccountId("large-loop-holder-account")
    private val fileId = FileId("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")
    private val now = epochSeconds(10_000L)

    private class BytePlaintext(val bytes: ByteArray) : FilePlaintextSource {
        fun info(name: String = "big.bin") = FileManifest(
            fileId = FileId("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"),
            totalBytes = bytes.size.toLong(),
            blockSize = 1024 * 1024,
            blockHashes = emptyList(),
            fileName = name,
            mimeType = "application/octet-stream",
        )

        override suspend fun describe(fileId: FileId): FileManifest = info()

        override suspend fun open(fileId: FileId, fromOffset: Long): PlaintextStream? {
            if (fromOffset > bytes.size) return null
            return object : PlaintextStream {
                var pos = fromOffset.toInt().coerceAtMost(bytes.size)
                override suspend fun read(maxBytes: Int): PlaintextRead {
                    if (pos >= bytes.size) return PlaintextRead.Eof
                    val end = minOf(bytes.size, pos + maxBytes)
                    val slice = bytes.copyOfRange(pos, end)
                    pos = end
                    return PlaintextRead.Bytes(slice)
                }

                override fun close() = Unit
            }
        }
    }

    private class CompletingSource(
        var coverage: FileCoverage? = FileCoverage(0L, emptyList()),
        var candidates: List<AccountId> = emptyList(),
        var serveAllowed: Boolean = true,
        var defaultTotalBytes: Long? = null,
        var totalBytesByFile: Map<FileId, Long?> = emptyMap(),
        var appendImpl: (suspend (offset: Long, bytes: ByteArray) -> FileAppendResult)? = null,
    ) : FakeFilePorts {
        var checkOffers = 0
        var ingestedBytes = 0L
        override suspend fun checkOffer(offer: FileManifest): FileOfferVerdict =
            FileOfferVerdict.Accept.also { checkOffers++ }

        override suspend fun ingest(
            fileId: FileId,
            byteOffset: Long,
            plaintext: ByteArray
        ): FileIngestResult {
            ingestedBytes += plaintext.size
            val total = totalBytesByFile[fileId] ?: defaultTotalBytes ?: (byteOffset + plaintext.size)
            return FileIngestResult.Staged(byteOffset + plaintext.size, total)
        }

        override suspend fun append(fileId: FileId, offset: Long, bytes: ByteArray): FileAppendResult {
            ingestedBytes += bytes.size
            appendImpl?.let { return it(offset, bytes) }
            val total = totalBytesByFile[fileId] ?: defaultTotalBytes ?: (offset + bytes.size)
            return if (offset + bytes.size >= total) FileAppendResult.Ready
            else FileAppendResult.Appended(offset + bytes.size)
        }

        override suspend fun heldCoverage(fileId: FileId): FileCoverage? = coverage
        override suspend fun requestCandidates(fileId: FileId): List<AccountId> = candidates
        override suspend fun canServe(fileId: FileId, requester: AccountId): Boolean = serveAllowed
        override suspend fun requestTotalBytes(fileId: FileId): Long? = totalBytesByFile[fileId] ?: defaultTotalBytes
    }

    private class Fixture(
        val parts: FileParts,
        val processor: FilePullProcessor,
        val requesterGate: CompletingSource,
        /** The holder each PULL went to, in order. */
        val pulls: List<PeerId>,
    ) {
        val attempts get() = parts.pullAttempts
        val events get() = parts.events
        val requesterWebRtc get() = parts.webRtc

        /** Every envelope the requester put on Tor during the test. */
        fun torSends(): List<BinaryEnvelope> = parts.outbox.enqueued
    }

    /** A requester pulling [fileId] from real holders, all parts running on the test's virtual time. */
    private suspend fun TestScope.fixture(
        holderDevices: List<PeerId> = listOf(holderDevice),
        holderCanServe: (PeerId) -> Boolean = { true },
        relayDevices: Set<PeerId> = emptySet(),
        simulateSession: Boolean = true,
    ): Fixture {
        val clock = FakeClock(now)
        val config = RouterConfig(
            smallFileMaxBytes = SMALL_MAX_BYTES,
            largeFileSessionOpenTimeout = 300.milliseconds,
            filePullAttemptTimeout = 2.seconds,
        )
        val requesterGate = CompletingSource(candidates = listOf(holderAccount), defaultTotalBytes = LARGE_TOTAL)
        val parts = FileParts(
            identity = partIdentities(localDevice, mapOf(holderAccount to holderDevices), relayDevices),
            clock = clock,
            stores = TestStores(clock),
            config = config,
            chunkSize = CHUNK_BYTES,
            ingest = requesterGate,
            requests = requesterGate,
        )
        val torLinkKeeper = idleKeeper("fetch-test-tor", parts.ctx.torPeers, config.torLinkKeeperConfig, clock)
        val webRtcLinkKeeper =
            idleKeeper("fetch-test-webrtc", parts.webRtc, config.webrtcLinkKeeperConfig, clock)
        val processor = parts.pullProcessor(
            maxIdlePoll = 50.milliseconds,
            linkKeeper = torLinkKeeper,
            webRtcLinks = webRtcLinkKeeper,
        )
        val data = ByteArray(LARGE_TOTAL.toInt()) { (it * 7).toByte() }
        val holderTransports = holderDevices.associateWith { RecordingWebRtcTransport() }
        val holders = holderDevices.map { device ->
            val holderGate = CompletingSource(serveAllowed = holderCanServe(device))
            FileParts(
                identity = partIdentities(device, mapOf(holderAccount to listOf(localDevice))),
                clock = clock,
                stores = parts.stores,
                config = config,
                chunkSize = CHUNK_BYTES,
                ingest = holderGate,
                requests = holderGate,
                fetchPlaintext = BytePlaintext(data),
                webRtc = holderTransports.getValue(device),
            )
        }
        // Session deadlines and retry backoffs read the clock: it follows the test's time.
        backgroundScope.launch {
            while (true) {
                delay(10.milliseconds)
                clock.advanceBy(10.milliseconds)
            }
        }
        parts.largeFiles.runIn(backgroundScope)
        holders.forEach { it.largeFiles.runIn(backgroundScope) }
        processor.runIn(backgroundScope)
        val pulls = mutableListOf<PeerId>()
        pumpFrames(parts.webRtc, holderTransports, pulls)
        if (simulateSession) openSessionsOnDemand(parts.webRtc)
        return Fixture(parts, processor, requesterGate, pulls)
    }

    private fun idleKeeper(
        name: String,
        sessions: SessionTransport<PeerId>,
        config: LinkKeeperConfig,
        clock: Clock,
    ) = LinkKeeper(
        name = name,
        sessions = sessions,
        targets = { emptyList() },
        ready = flowOf(false),
        config = MutableStateFlow(config),
        clock = clock,
    )

    /**
     * File frames and channel closes between requester and holder transports, routed by label. Channels are per side
     * (peer = remote): the other side sees the same label with peer = sender.
     */
    private fun TestScope.pumpFrames(
        requester: RecordingWebRtcTransport,
        holders: Map<PeerId, RecordingWebRtcTransport>,
        pulls: MutableList<PeerId>,
    ) {
        backgroundScope.launch {
            for ((channel, payload) in requester.sentFileFrames) {
                val holder = holders[channel.peer] ?: continue
                if (LargeFileFrame.decode(payload) is LargeFileFrame.Pull) pulls += channel.peer
                val frame = WebRtcFileFrame(FileChannelId(peer = localDevice, label = channel.label), payload)
                while (!holder.tryEmitFileFrame(frame)) delay(5.milliseconds)
            }
        }
        backgroundScope.launch {
            for (channel in requester.closedFileChannels) {
                holders[channel.peer]?.tryEmitFileChannelEvent(
                    WebRtcFileChannelEvent.Removed(FileChannelId(peer = localDevice, label = channel.label)),
                )
            }
        }
        for ((device, holder) in holders) {
            backgroundScope.launch {
                for ((channel, payload) in holder.sentFileFrames) {
                    val frame = WebRtcFileFrame(FileChannelId(peer = device, label = channel.label), payload)
                    while (!requester.tryEmitFileFrame(frame)) delay(5.milliseconds)
                }
            }
            backgroundScope.launch {
                for (channel in holder.closedFileChannels) {
                    requester.tryEmitFileChannelEvent(
                        WebRtcFileChannelEvent.Removed(FileChannelId(peer = device, label = channel.label)),
                    )
                }
            }
        }
    }

    /** Sessions open on demand: CONNECTED is reported as soon as the loop asks. */
    private fun TestScope.openSessionsOnDemand(requester: RecordingWebRtcTransport) {
        backgroundScope.launch {
            val opened = mutableSetOf<PeerId>()
            while (true) {
                delay(10.milliseconds)
                for (peer in requester.openSessionCalls.toList()) {
                    if (!opened.add(peer)) continue
                    // The channel first, as in the real backend: CONNECTED means it is open already.
                    requester.simulateEnvelopeChannelOpen(peer)
                    requester.setSessionState(WebRtcSessionState(peer, SessionPhase.CONNECTED))
                }
            }
        }
    }

    @Test
    fun satisfied_endToEnd_nothingLargeOverTor() = runTest {
        val f = fixture()
        f.processor.start(fileId, immediate = true)
        withTimeout(20.seconds) {
            while (f.attempts.findById(fileId) != null) delay(50.milliseconds)
        }
        assertNull(f.attempts.findById(fileId), "satisfied fetch drops the row")
        assertEquals(LARGE_TOTAL, f.requesterGate.ingestedBytes, "all bytes ingested")
        assertTrue(
            f.torSends().none { it.packetType == PacketType.FILE },
            "large bytes never cross Tor (fetch is WebRTC-only)",
        )
    }

    @Test
    fun declined_movesToNextCandidate() = runTest {
        val f = fixture(holderDevices = listOf(holderDevice, holderDevice2), holderCanServe = { it == holderDevice2 })
        f.processor.start(fileId, immediate = true)
        // The row, and its declined devices with it, goes once the second holder has served.
        withTimeout(20.seconds) {
            while (holderDevice !in f.attempts.declinedDevices(fileId)) delay(1.milliseconds)
        }
        assertEquals(listOf(holderDevice), f.pulls.take(1), "the first holder is asked first")
        withTimeout(20.seconds) {
            while (f.attempts.findById(fileId) != null) delay(50.milliseconds)
        }
        assertEquals(listOf(holderDevice, holderDevice2), f.pulls)
        assertNull(f.attempts.findById(fileId), "second candidate satisfies")
    }

    @Test
    fun relayAmongTheCandidateAccountsDevices_isNeverAsked() = runTest {
        val f = fixture(
            holderDevices = listOf(holderDevice, holderDevice2),
            holderCanServe = { it == holderDevice2 },
            relayDevices = setOf(holderDevice),
        )
        f.processor.start(fileId, immediate = true)
        withTimeout(20.seconds) {
            while (f.attempts.findById(fileId) != null) delay(50.milliseconds)
        }
        assertEquals(setOf(holderDevice2), f.requesterWebRtc.openSessionCalls.toSet())
    }

    @Test
    fun timeoutOnline_reportsNoDirectConnection_keepsPending() = runTest {
        val f = fixture(simulateSession = false)
        val seen = mutableListOf<FileEvent>()
        val collect = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { f.events.collect { seen += it } }
        f.processor.start(fileId, immediate = true)
        withTimeout(5.seconds) {
            while (seen.none { it is FileEvent.NoDirectConnection }) delay(50.milliseconds)
        }
        collect.cancel()
        assertNotNull(f.attempts.findById(fileId), "unreachable candidate is not a decline")
        assertTrue(f.attempts.declinedDevices(fileId).isEmpty(), "online-but-broken is never declined")
    }

    @Test
    fun allDeclined_reportsUnavailable() = runTest {
        val f = fixture(holderCanServe = { false })
        val seen = mutableListOf<FileEvent>()
        val collect = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { f.events.collect { seen += it } }
        f.processor.start(fileId, immediate = true)
        withTimeout(10.seconds) {
            // The strategy drops the row before emitting RequestUnavailable: wait for both
            // so cancelling the collector cannot race with delivery of the buffered event.
            while (f.attempts.findById(fileId) != null ||
                seen.none { it is FileEvent.RequestUnavailable && it.fileId == fileId }
            ) {
                delay(50.milliseconds)
            }
        }
        collect.cancel()
        assertNull(f.attempts.findById(fileId), "all candidates declined drops the row")
        assertTrue(seen.any { it is FileEvent.RequestUnavailable && it.fileId == fileId })
    }

    @Test
    fun smallRows_ignoredByLargeLoop() = runTest {
        val f = fixture()
        f.requesterGate.defaultTotalBytes = 1_000L
        f.processor.start(fileId, immediate = true)
        delay(500.milliseconds)
        // Core owns small files: a sealed REQUEST went through the outbox.
        assertTrue(f.requesterWebRtc.openSessionCalls.isEmpty(), "large path never opens sessions for small files")
    }

    @Test
    fun noSpace_dropsRowWithoutBlacklisting() = runTest {
        val f = fixture()
        f.requesterGate.appendImpl = { _, _ -> FileAppendResult.NoSpace }
        f.processor.start(fileId, immediate = true)
        withTimeout(20.seconds) {
            while (f.attempts.findById(fileId) != null) delay(50.milliseconds)
        }
        assertNull(f.attempts.findById(fileId), "NO_SPACE drops the row")
        assertTrue(
            f.attempts.declinedDevices(fileId).isEmpty(),
            "a local no-space refusal never counts against the holder"
        )
    }

    @Test
    fun mismatch_asksTheNextHolder_withoutDeclining() = runTest {
        val f = fixture(holderDevices = listOf(holderDevice, holderDevice2))
        var first = true
        f.requesterGate.appendImpl = { offset, bytes ->
            if (first) {
                first = false
                FileAppendResult.Mismatch(0)
            } else if (offset + bytes.size >= (f.requesterGate.defaultTotalBytes ?: 0L)) {
                FileAppendResult.Ready
            } else {
                FileAppendResult.Appended(offset + bytes.size)
            }
        }
        f.processor.start(fileId, immediate = true)
        withTimeout(60.seconds) {
            while (f.attempts.findById(fileId) != null) delay(50.milliseconds)
        }
        assertNull(f.attempts.findById(fileId), "mismatch eventually completes")
        assertEquals(listOf(holderDevice, holderDevice2), f.pulls, "the holder of the bad bytes goes behind the others")
        assertTrue(
            f.attempts.declinedDevices(fileId).isEmpty(),
            "a mismatch is never a decline"
        )
    }

    private companion object {
        const val CHUNK_BYTES = 32 * 1024

        /** The small path ends low here, so the fetch moves little. */
        const val SMALL_MAX_BYTES = 64L * 1024
        const val LARGE_TOTAL = 256L * 1024
    }
}
