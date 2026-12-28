package org.yapyap.routing.call

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.CallFlags
import org.yapyap.protocol.envelopes.CallPresenceState
import org.yapyap.protocol.envelopes.CallVideoLimit
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.routing.call.port.CallPresenceSnapshotProvider
import org.yapyap.routing.presence.PeerPacketHarness
import org.yapyap.routing.presence.PeerPacketHarness.Companion.LOCAL_ACCOUNT
import org.yapyap.routing.presence.PeerPacketHarness.Companion.LOCAL_DEVICE
import org.yapyap.routing.router.CallInbound
import org.yapyap.testfixtures.TestStores
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

class CallPresenceServiceTest {

    private val ownOtherDevice = PeerId("callpresenceownotherdevice")
    private val peerDevice = PeerId("callpresencepeerdevice")
    private val silentDevice = PeerId("callpresencesilentdevice")
    private val peerAccount = AccountId("callpresence-peer-account")
    private val roomId = RoomId(Uuid.parse("6f1c2a3e-0000-4000-8000-000000000001"))
    private val stores = TestStores()

    @AfterTest
    fun close() = stores.close()

    private class RecordingSnapshots(
        private val presence: List<SystemPayload.CallPresence>,
    ) : CallPresenceSnapshotProvider {
        val requestedAccounts = mutableListOf<AccountId>()

        override suspend fun callPresenceFor(account: AccountId): List<SystemPayload.CallPresence> {
            requestedAccounts += account
            return presence
        }
    }

    private inner class Setup(scope: TestScope, val snapshots: RecordingSnapshots) {
        val h = PeerPacketHarness(
            scope,
            stores,
            devices = mapOf(
                LOCAL_ACCOUNT to listOf(LOCAL_DEVICE, ownOtherDevice),
                peerAccount to listOf(peerDevice, silentDevice),
            ),
        )
        val service = h.callPresence(snapshots)
        val sends get() = h.webRtc.sendEnvelopeCalls

        /** Everything the service passed up so far. */
        val inbound = mutableListOf<CallInbound>()

        init {
            scope.backgroundScope.launch(UnconfinedTestDispatcher(scope.testScheduler)) {
                service.inbound.collect { inbound += it }
            }
        }

        fun openLink(peer: PeerId) = h.openLink(peer)
    }

    private fun TestScope.setup(snapshot: List<SystemPayload.CallPresence> = emptyList()) =
        Setup(this, RecordingSnapshots(snapshot))

    private fun presence(joinedAgoMillis: Long = 0): SystemPayload.CallPresence = SystemPayload.CallPresence(
        roomId = roomId,
        state = CallPresenceState.JOINED,
        joinedAgoMillis = joinedAgoMillis,
        flags = CallFlags(),
        watching = emptyList(),
        receiving = CallVideoLimit(),
        intervalMillis = 15_000,
        sentAt = Instant.fromEpochMilliseconds(1_000L),
    )

    private fun decodedPresence(envelope: BinaryEnvelope): SystemPayload.CallPresence =
        SystemPayload.decode(envelope.routingHeader) as SystemPayload.CallPresence

    @Test
    fun sendPresence_targetsIncludeOwnAccount_sendsToOtherOwnDevicesAndPeers_neverToSelf() = runTest {
        val s = setup()
        listOf(LOCAL_DEVICE, ownOtherDevice, peerDevice).forEach(s::openLink)

        s.service.sendPresence(listOf(LOCAL_ACCOUNT, peerAccount), presence())

        assertEquals(setOf(ownOtherDevice, peerDevice), s.sends.map { it.first }.toSet())
        assertEquals(2, s.sends.size)
        s.sends.forEach { (_, envelope) -> assertEquals(presence().copy(receiving = null), decodedPresence(envelope)) }
    }

    @Test
    fun sendPresence_videoLimits_goOnlyToDevicesThatSaidTheyReadThem() = runTest {
        val s = setup()
        listOf(peerDevice, silentDevice, ownOtherDevice).forEach(s::openLink)
        s.service.onCallPresence(peerDevice, presence())
        s.service.onCallPresence(silentDevice, presence().copy(receiving = null, readsLimits = false))

        s.service.sendPresence(listOf(LOCAL_ACCOUNT, peerAccount), presence())

        val sent = s.sends.associate { (device, envelope) -> device to decodedPresence(envelope).receiving }
        assertEquals(mapOf(peerDevice to CallVideoLimit(), silentDevice to null, ownOtherDevice to null), sent)
    }

    @Test
    fun sendPresence_deviceBackOnAnOlderVersion_getsNoLimitsAnyMore() = runTest {
        val s = setup()
        s.openLink(peerDevice)
        s.service.onCallPresence(peerDevice, presence())
        s.service.onCallPresence(peerDevice, presence().copy(receiving = null, readsLimits = false))

        s.service.sendPresence(listOf(peerAccount), presence())

        assertEquals(null, decodedPresence(s.sends.single().second).receiving)
    }

    @Test
    fun sendPresence_deviceWithoutOpenLink_isSkipped() = runTest {
        val s = setup()
        s.openLink(peerDevice)

        s.service.sendPresence(listOf(peerAccount), presence())

        assertEquals(listOf(peerDevice), s.sends.map { it.first })
    }

    @Test
    fun sendPresence_ringing_asksToWakeEveryDeviceOfTheTargets() = runTest {
        val s = setup()
        s.openLink(peerDevice)

        s.service.sendPresence(listOf(peerAccount), presence(), ringingFor = 45.seconds)

        // A link that looks open may be dead, so its device is asked about too.
        assertEquals(listOf("ringing ${peerDevice.id}, ${silentDevice.id}"), s.h.pushWakes.calls)
        assertEquals(listOf(peerDevice), s.sends.map { it.first })
    }

    @Test
    fun sendPresence_left_stopsWakingForTheCall() = runTest {
        val s = setup()

        s.service.sendPresence(listOf(peerAccount), presence().copy(state = CallPresenceState.LEFT))

        assertEquals(listOf("ended ${peerDevice.id}, ${silentDevice.id}"), s.h.pushWakes.calls)
    }

    @Test
    fun sendPresence_withoutWake_wakesNobody() = runTest {
        val s = setup()

        s.service.sendPresence(listOf(LOCAL_ACCOUNT, peerAccount), presence())

        assertTrue(s.h.pushWakes.calls.isEmpty())
    }

    @Test
    fun onCallPresence_sameDeviceTwice_keepsOneHandle_andDifferentDevicesGetDifferentHandles() = runTest {
        val s = setup()

        s.service.onCallPresence(peerDevice, presence(joinedAgoMillis = 1))
        s.service.onCallPresence(peerDevice, presence(joinedAgoMillis = 2))
        s.service.onCallPresence(ownOtherDevice, presence(joinedAgoMillis = 3))

        val received = s.inbound.map { assertIs<CallInbound.Presence>(it) }
        assertEquals(3, received.size)
        assertEquals(received[0].handle, received[1].handle)
        assertNotEquals(received[0].handle, received[2].handle)
        assertEquals(peerAccount, received[0].account)
        assertEquals(LOCAL_ACCOUNT, received[2].account)
    }

    @Test
    fun onCallPresence_unknownDevice_emitsNothing() = runTest {
        val s = setup()

        s.service.onCallPresence(PeerId("callpresenceunknowndevice"), presence())

        assertTrue(s.inbound.isEmpty())
    }

    @Test
    fun onLogOff_deviceThatSentPresence_emitsLoggedOffWithItsHandle() = runTest {
        val s = setup()

        s.service.onCallPresence(peerDevice, presence())
        s.service.onLogOff(peerDevice)

        assertEquals(2, s.inbound.size)
        val presenceEvent = assertIs<CallInbound.Presence>(s.inbound[0])
        val loggedOff = assertIs<CallInbound.LoggedOff>(s.inbound[1])
        assertEquals(presenceEvent.handle, loggedOff.handle)
        assertEquals(peerAccount, loggedOff.account)
    }

    @Test
    fun onLogOff_deviceThatNeverSentPresence_emitsNothing() = runTest {
        val s = setup()

        s.service.onLogOff(peerDevice)

        assertTrue(s.inbound.isEmpty())
    }

    @Test
    fun linkUp_sendsTheSnapshotForThePeersAccount() = runTest {
        val snapshot = presence(joinedAgoMillis = 5)
        val s = setup(listOf(snapshot))
        s.service.runIn(backgroundScope)

        s.openLink(peerDevice)
        runCurrent()

        assertEquals(listOf(peerAccount), s.snapshots.requestedAccounts)
        assertEquals(listOf(peerDevice), s.sends.map { it.first })
        assertEquals(snapshot.copy(receiving = null), decodedPresence(s.sends.single().second))
    }

    @Test
    fun linkUp_emptySnapshot_sendsNothing() = runTest {
        val s = setup()
        s.service.runIn(backgroundScope)

        s.openLink(peerDevice)
        runCurrent()

        assertEquals(listOf(peerAccount), s.snapshots.requestedAccounts)
        assertTrue(s.sends.isEmpty())
    }

    @Test
    fun onAck_ofARingingCall_reportsTheAccountOnce() = runTest {
        val s = setup()
        s.openLink(peerDevice)

        s.service.sendPresence(listOf(peerAccount), presence(), ringingFor = 45.seconds)
        val sent = s.sends.single().second
        assertTrue(sent.dispositionRequested)
        s.service.onAck(peerDevice, sent.packetId)
        s.service.onAck(peerDevice, sent.packetId)

        val ring = assertIs<CallInbound.RingReceived>(s.inbound.single())
        assertEquals(peerAccount to roomId, ring.account to ring.roomId)
    }

    @Test
    fun onAck_fromAnotherDeviceOrForAnotherPacket_reportsNothing() = runTest {
        val s = setup()
        s.openLink(peerDevice)

        s.service.sendPresence(listOf(peerAccount), presence(), ringingFor = 45.seconds)
        s.service.onAck(silentDevice, s.sends.single().second.packetId)
        s.service.onAck(peerDevice, Uuid.random())

        assertTrue(s.inbound.isEmpty())
    }

    @Test
    fun sendPresence_repeatedWhileRinging_asksUntilTheDeviceConfirmedOrTheRingingEnds() = runTest {
        val s = setup()
        s.openLink(peerDevice)
        suspend fun asks(): Boolean {
            s.service.sendPresence(listOf(peerAccount), presence())
            return s.sends.last().second.dispositionRequested
        }
        assertFalse(asks(), "nothing rings yet")

        s.service.sendPresence(listOf(peerAccount), presence(), ringingFor = 45.seconds)
        assertTrue(asks(), "not confirmed yet")
        s.service.onAck(peerDevice, s.sends.last().second.packetId)
        assertFalse(asks(), "confirmed")

        s.service.sendPresence(listOf(peerAccount), presence(), ringingFor = 45.seconds)
        assertTrue(asks(), "the next call asks again")
        advanceTimeBy(45.seconds)
        assertFalse(asks(), "the ringing is over")
    }

    @Test
    fun linkUp_whileRinging_asksTheWokenDeviceToConfirm() = runTest {
        val s = setup(listOf(presence()))
        s.service.sendPresence(listOf(peerAccount), presence(), ringingFor = 45.seconds)
        s.service.runIn(backgroundScope)

        s.openLink(peerDevice)
        runCurrent()

        assertTrue(s.sends.single().second.dispositionRequested)
    }

    @Test
    fun onCallPresence_onlyAChangedStateCountsAsTraffic() = runTest {
        val s = setup()
        s.service.onCallPresence(peerDevice, presence())
        val joinedAt = s.h.clock.now()
        assertEquals(joinedAt, s.h.ctx.userTraffic.lastAt.value)

        advanceTimeBy(15.seconds)
        s.service.onCallPresence(peerDevice, presence(joinedAgoMillis = 15_000))
        assertEquals(joinedAt, s.h.ctx.userTraffic.lastAt.value, "the same presence again")

        s.service.onCallPresence(peerDevice, presence().copy(state = CallPresenceState.LEFT))
        assertEquals(s.h.clock.now(), s.h.ctx.userTraffic.lastAt.value)
    }

    @Test
    fun onCallPresence_joinedAgainAfterALogOff_countsAsTraffic() = runTest {
        val s = setup()
        s.service.onCallPresence(peerDevice, presence())
        s.service.onLogOff(peerDevice)

        advanceTimeBy(15.seconds)
        s.service.onCallPresence(peerDevice, presence())

        assertEquals(s.h.clock.now(), s.h.ctx.userTraffic.lastAt.value)
    }
}
