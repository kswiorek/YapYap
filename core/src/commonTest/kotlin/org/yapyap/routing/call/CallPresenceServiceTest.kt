package org.yapyap.routing.call

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.yapyap.crypto.e2ee.testTransportLimits
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.CallFlags
import org.yapyap.protocol.envelopes.CallPresenceState
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.EncryptionPublicKey
import org.yapyap.protocol.identity.SigningPublicKey
import org.yapyap.routing.call.port.CallPresenceSnapshotProvider
import org.yapyap.routing.link.LinkKeeper
import org.yapyap.routing.outbound.EnvelopeDispatcher
import org.yapyap.routing.outbound.SystemSender
import org.yapyap.routing.policy.LinkPreferencePolicy
import org.yapyap.routing.router.CallInbound
import org.yapyap.routing.router.FakeIdentityResolverForRouter
import org.yapyap.routing.router.FileLimits
import org.yapyap.routing.router.InMemoryPacketDeduplicator
import org.yapyap.routing.router.PassthroughFakeEnvelopeProtectionService
import org.yapyap.routing.router.RouterConfig
import org.yapyap.routing.router.RouterLifecycle
import org.yapyap.routing.router.RoutingContext
import org.yapyap.routing.router.UserTraffic
import org.yapyap.routing.router.testTorPeers
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.RecordingPushWakes
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.tor.RecordingTorTransport
import org.yapyap.transport.webrtc.RecordingWebRtcTransport
import org.yapyap.transport.webrtc.types.WebRtcSessionPhase
import org.yapyap.transport.webrtc.types.WebRtcSessionState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

class CallPresenceServiceTest {

    private val localDevice = PeerId("callpresencelocaldevice")
    private val ownOtherDevice = PeerId("callpresenceownotherdevice")
    private val peerDevice = PeerId("callpresencepeerdevice")
    private val silentDevice = PeerId("callpresencesilentdevice")
    private val localAccount = AccountId("callpresence-local-account")
    private val peerAccount = AccountId("callpresence-peer-account")
    private val roomId = RoomId(Uuid.parse("6f1c2a3e-0000-4000-8000-000000000001"))

    private class RecordingSnapshots(
        private val presence: List<SystemPayload.CallPresence> = emptyList(),
    ) : CallPresenceSnapshotProvider {
        val requestedAccounts = mutableListOf<AccountId>()

        override suspend fun callPresenceFor(account: AccountId): List<SystemPayload.CallPresence> {
            requestedAccounts += account
            return presence
        }
    }

    private class Setup(
        val webRtc: RecordingWebRtcTransport,
        val service: CallPresenceService,
        val snapshots: RecordingSnapshots,
        val pushWakes: RecordingPushWakes,
        val userTraffic: UserTraffic,
        val clock: FakeClock,
    )

    private fun setup(
        peersByAccount: Map<AccountId, List<PeerId>> = mapOf(
            localAccount to listOf(localDevice, ownOtherDevice),
            peerAccount to listOf(peerDevice, silentDevice),
        ),
        snapshots: RecordingSnapshots = RecordingSnapshots(),
    ): Setup {
        val tor = RecordingTorTransport()
        val webRtc = RecordingWebRtcTransport()
        val identity = FakeIdentityResolverForRouter(
            localDevice = DeviceIdentity(
                deviceId = localDevice,
                signingKey = SigningPublicKey(byteArrayOf(1)),
                encryptionKey = EncryptionPublicKey(byteArrayOf(2)),
            ),
            peersByAccount = peersByAccount,
        )
        val routerConfig = RouterConfig()
        val clock = FakeClock(epochSeconds(10_000L))
        val ctx = RoutingContext(
            localIdentity = identity,
            localDeviceId = localDevice,
            devices = identity,
            torTransport = tor,
            webRtcTransport = webRtc,
            torPeers = testTorPeers(identity, tor),
            transportLimits = testTransportLimits(),
            fileLimits = FileLimits(220 * 1024, 220 * 1024, maxSealBytes = 64 * 1024),
            envelopeProtections = PassthroughFakeEnvelopeProtectionService(),
            clock = clock,
            routerConfig = MutableStateFlow(routerConfig),
        )
        val sender = SystemSender(
            ctx,
            LinkPreferencePolicy(ctx.routerConfig),
            EnvelopeDispatcher(ctx),
            InMemoryPacketDeduplicator(),
        )
        val lifecycle = RouterLifecycle().apply { markStarted() }
        val handles = CallHandles()
        val linkKeeper = LinkKeeper(
            name = "test-webrtc",
            sessions = webRtc,
            targets = { emptyList() },
            ready = MutableStateFlow(true),
            config = MutableStateFlow(routerConfig.webrtcLinkKeeperConfig),
            clock = ctx.clock,
        )
        val media = CallMediaRouter(ctx, handles, linkKeeper)
        val pushWakes = RecordingPushWakes()
        val service = CallPresenceService(ctx, lifecycle, sender, snapshots, handles, media, pushWakes)
        return Setup(webRtc, service, snapshots, pushWakes, ctx.userTraffic, clock)
    }

    private fun presence(joinedAgoMillis: Long = 0): SystemPayload.CallPresence = SystemPayload.CallPresence(
        roomId = roomId,
        state = CallPresenceState.JOINED,
        joinedAgoMillis = joinedAgoMillis,
        flags = CallFlags(),
        watching = emptyList(),
        intervalMillis = 15_000,
        sentAt = Instant.fromEpochMilliseconds(1_000L),
    )

    private fun decodedPresence(envelope: BinaryEnvelope): SystemPayload.CallPresence =
        SystemPayload.decode(envelope.routingHeader) as SystemPayload.CallPresence

    /** Brings the WebRTC link to [peer] up the way the real transport does: channel open, then CONNECTED. */
    private fun openWebRtcLink(webRtc: RecordingWebRtcTransport, peer: PeerId) {
        webRtc.simulateEnvelopeChannelOpen(peer)
        webRtc.setSessionState(WebRtcSessionState(peer, WebRtcSessionPhase.CONNECTED))
    }

    private suspend fun awaitUntil(condition: () -> Boolean) {
        withTimeout(5.seconds) {
            while (!condition()) yield()
        }
    }

    @Test
    fun sendPresence_targetsIncludeOwnAccount_sendsToOtherOwnDevicesAndPeers_neverToSelf() = runBlocking {
        val s = setup()
        listOf(localDevice, ownOtherDevice, peerDevice).forEach { openWebRtcLink(s.webRtc, it) }

        s.service.sendPresence(listOf(localAccount, peerAccount), presence())

        assertEquals(setOf(ownOtherDevice, peerDevice), s.webRtc.sendEnvelopeCalls.map { it.first }.toSet())
        assertEquals(2, s.webRtc.sendEnvelopeCalls.size)
        s.webRtc.sendEnvelopeCalls.forEach { (_, envelope) -> assertEquals(presence(), decodedPresence(envelope)) }
    }

    @Test
    fun sendPresence_deviceWithoutOpenLink_isSkipped() = runBlocking {
        val s = setup()
        openWebRtcLink(s.webRtc, peerDevice)

        s.service.sendPresence(listOf(peerAccount), presence())

        assertEquals(listOf(peerDevice), s.webRtc.sendEnvelopeCalls.map { it.first })
    }

    @Test
    fun sendPresence_ringing_asksToWakeEveryDeviceOfTheTargets() = runBlocking {
        val s = setup()
        openWebRtcLink(s.webRtc, peerDevice)

        s.service.sendPresence(listOf(peerAccount), presence(), ringingFor = 45.seconds)

        // A link that looks open may be dead, so its device is asked about too.
        assertEquals(listOf("ringing ${peerDevice.id}, ${silentDevice.id}"), s.pushWakes.calls)
        assertEquals(listOf(peerDevice), s.webRtc.sendEnvelopeCalls.map { it.first })
    }

    @Test
    fun sendPresence_left_stopsWakingForTheCall() = runBlocking {
        val s = setup()

        s.service.sendPresence(listOf(peerAccount), presence().copy(state = CallPresenceState.LEFT))

        assertEquals(listOf("ended ${peerDevice.id}, ${silentDevice.id}"), s.pushWakes.calls)
    }

    @Test
    fun sendPresence_withoutWake_wakesNobody() = runBlocking {
        val s = setup()

        s.service.sendPresence(listOf(localAccount, peerAccount), presence())

        assertTrue(s.pushWakes.calls.isEmpty())
    }

    @Test
    fun onCallPresence_sameDeviceTwice_keepsOneHandle_andDifferentDevicesGetDifferentHandles() = runBlocking {
        val s = setup()
        val events = async(start = CoroutineStart.UNDISPATCHED) { s.service.inbound.take(3).toList() }

        s.service.onCallPresence(peerDevice, presence(joinedAgoMillis = 1))
        s.service.onCallPresence(peerDevice, presence(joinedAgoMillis = 2))
        s.service.onCallPresence(ownOtherDevice, presence(joinedAgoMillis = 3))

        val received = events.await().map { it as CallInbound.Presence }
        assertEquals(received[0].handle, received[1].handle)
        assertNotEquals(received[0].handle, received[2].handle)
        assertEquals(peerAccount, received[0].account)
        assertEquals(localAccount, received[2].account)
    }

    @Test
    fun onCallPresence_unknownDevice_emitsNothing() = runBlocking {
        val s = setup()
        val first = async(start = CoroutineStart.UNDISPATCHED) { s.service.inbound.first() }

        s.service.onCallPresence(PeerId("callpresenceunknowndevice"), presence())
        s.service.onCallPresence(peerDevice, presence())

        // The unknown device was dropped, so the first thing emitted is the known device.
        assertEquals(peerDevice, (first.await() as CallInbound.Presence).device)
    }

    @Test
    fun onLogOff_deviceThatSentPresence_emitsLoggedOffWithItsHandle() = runBlocking {
        val s = setup()
        val events = async(start = CoroutineStart.UNDISPATCHED) { s.service.inbound.take(2).toList() }

        s.service.onCallPresence(peerDevice, presence())
        s.service.onLogOff(peerDevice)

        val (presenceEvent, loggedOff) = events.await()
        presenceEvent as CallInbound.Presence
        loggedOff as CallInbound.LoggedOff
        assertEquals(presenceEvent.handle, loggedOff.handle)
        assertEquals(peerAccount, loggedOff.account)
    }

    @Test
    fun onLogOff_deviceThatNeverSentPresence_emitsNothing() = runBlocking {
        val s = setup()
        val first = async(start = CoroutineStart.UNDISPATCHED) { s.service.inbound.first() }

        s.service.onLogOff(peerDevice)
        s.service.onCallPresence(ownOtherDevice, presence())

        // Nothing was emitted for the log-off, so the first event is the presence.
        assertTrue(first.await() is CallInbound.Presence)
    }

    @Test
    fun linkUp_sendsTheSnapshotForThePeersAccount() = runBlocking {
        val snapshot = presence(joinedAgoMillis = 5)
        val s = setup(snapshots = RecordingSnapshots(listOf(snapshot)))
        val jobs: List<Job> = s.service.runIn(this)
        try {
            openWebRtcLink(s.webRtc, peerDevice)

            awaitUntil { s.webRtc.sendEnvelopeCalls.isNotEmpty() }

            assertEquals(listOf(peerAccount), s.snapshots.requestedAccounts)
            assertEquals(listOf(peerDevice), s.webRtc.sendEnvelopeCalls.map { it.first })
            assertEquals(snapshot, decodedPresence(s.webRtc.sendEnvelopeCalls.single().second))
        } finally {
            jobs.forEach { it.cancelAndJoin() }
        }
    }

    @Test
    fun linkUp_emptySnapshot_sendsNothing() = runBlocking {
        val s = setup(snapshots = RecordingSnapshots(emptyList()))
        val jobs: List<Job> = s.service.runIn(this)
        try {
            openWebRtcLink(s.webRtc, peerDevice)

            awaitUntil { s.snapshots.requestedAccounts.isNotEmpty() }
            repeat(5) { yield() }

            assertTrue(s.webRtc.sendEnvelopeCalls.isEmpty())
        } finally {
            jobs.forEach { it.cancelAndJoin() }
        }
    }

    @Test
    fun onAck_ofARingingCall_reportsTheAccountOnce() = runBlocking {
        val s = setup()
        openWebRtcLink(s.webRtc, peerDevice)
        val events = async(start = CoroutineStart.UNDISPATCHED) { s.service.inbound.take(2).toList() }

        s.service.sendPresence(listOf(peerAccount), presence(), ringingFor = 45.seconds)
        val sent = s.webRtc.sendEnvelopeCalls.single().second
        assertTrue(sent.dispositionRequested)
        s.service.onAck(peerDevice, sent.packetId)
        s.service.onAck(peerDevice, sent.packetId)
        s.service.onCallPresence(peerDevice, presence())

        val received = events.await()
        assertEquals(peerAccount to roomId, (received[0] as CallInbound.RingReceived).let { it.account to it.roomId })
        assertTrue(received[1] is CallInbound.Presence)
    }

    @Test
    fun onAck_fromAnotherDeviceOrForAnotherPacket_reportsNothing() = runBlocking {
        val s = setup()
        openWebRtcLink(s.webRtc, peerDevice)
        val first = async(start = CoroutineStart.UNDISPATCHED) { s.service.inbound.first() }

        s.service.sendPresence(listOf(peerAccount), presence(), ringingFor = 45.seconds)
        s.service.onAck(silentDevice, s.webRtc.sendEnvelopeCalls.single().second.packetId)
        s.service.onAck(peerDevice, Uuid.random())
        s.service.onCallPresence(peerDevice, presence())

        assertTrue(first.await() is CallInbound.Presence)
    }

    @Test
    fun sendPresence_repeatedWhileRinging_asksUntilTheDeviceConfirmedOrTheRingingEnds() = runBlocking {
        val s = setup()
        openWebRtcLink(s.webRtc, peerDevice)
        suspend fun asks(): Boolean {
            s.service.sendPresence(listOf(peerAccount), presence())
            return s.webRtc.sendEnvelopeCalls.last().second.dispositionRequested
        }
        assertFalse(asks(), "nothing rings yet")

        s.service.sendPresence(listOf(peerAccount), presence(), ringingFor = 45.seconds)
        assertTrue(asks(), "not confirmed yet")
        s.service.onAck(peerDevice, s.webRtc.sendEnvelopeCalls.last().second.packetId)
        assertFalse(asks(), "confirmed")

        s.service.sendPresence(listOf(peerAccount), presence(), ringingFor = 45.seconds)
        assertTrue(asks(), "the next call asks again")
        s.clock.advanceBy(45.seconds)
        assertFalse(asks(), "the ringing is over")
    }

    @Test
    fun linkUp_whileRinging_asksTheWokenDeviceToConfirm() = runBlocking {
        val s = setup(snapshots = RecordingSnapshots(listOf(presence())))
        s.service.sendPresence(listOf(peerAccount), presence(), ringingFor = 45.seconds)
        val jobs: List<Job> = s.service.runIn(this)
        try {
            openWebRtcLink(s.webRtc, peerDevice)
            awaitUntil { s.webRtc.sendEnvelopeCalls.isNotEmpty() }

            assertTrue(s.webRtc.sendEnvelopeCalls.single().second.dispositionRequested)
        } finally {
            jobs.forEach { it.cancelAndJoin() }
        }
    }

    @Test
    fun onCallPresence_onlyAChangedStateCountsAsTraffic() = runBlocking {
        val s = setup()
        s.service.onCallPresence(peerDevice, presence())
        val joinedAt = s.clock.now()
        assertEquals(joinedAt, s.userTraffic.lastAt.value)

        s.clock.advanceBy(15.seconds)
        s.service.onCallPresence(peerDevice, presence(joinedAgoMillis = 15_000))
        assertEquals(joinedAt, s.userTraffic.lastAt.value, "the same presence again")

        s.service.onCallPresence(peerDevice, presence().copy(state = CallPresenceState.LEFT))
        assertEquals(s.clock.now(), s.userTraffic.lastAt.value)
    }

    @Test
    fun onCallPresence_joinedAgainAfterALogOff_countsAsTraffic() = runBlocking {
        val s = setup()
        s.service.onCallPresence(peerDevice, presence())
        s.service.onLogOff(peerDevice)

        s.clock.advanceBy(15.seconds)
        s.service.onCallPresence(peerDevice, presence())

        assertEquals(s.clock.now(), s.userTraffic.lastAt.value)
    }
}
