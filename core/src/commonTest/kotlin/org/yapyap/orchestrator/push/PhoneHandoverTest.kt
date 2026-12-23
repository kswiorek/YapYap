package org.yapyap.orchestrator.push

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.NotifyMyPhone
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.IngestResult
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.routing.message.FakeInboundMessagePipeline
import org.yapyap.testfixtures.FakeDagEngine
import org.yapyap.testfixtures.FakeIdentityResolver
import org.yapyap.testfixtures.FakeMessageRepository
import org.yapyap.testfixtures.FakeOwnDevices
import org.yapyap.testfixtures.FakeRoomRepository
import org.yapyap.testfixtures.NoopGlobalEventProjector
import org.yapyap.testfixtures.RecordingReadStateCarrier
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.testfixtures.readTracker
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** When a desktop gets the user's phones woken (docs/mobile/push-notifications.md §5.3, walkthroughs 3–5 and 9). */
@OptIn(ExperimentalCoroutinesApi::class)
class PhoneHandoverTest {
    private val me = AccountId("me")
    private val alice = AccountId("alice")
    private val room = RoomId(Uuid.random())
    private val rooms = FakeRoomRepository(mapOf(room to listOf(me, alice)))
    private val messages = FakeMessageRepository().also { it.roomRepository = rooms }
    private val pipeline = FakeInboundMessagePipeline()
    private val carrier = RecordingReadStateCarrier()
    private val ownDevices = FakeOwnDevices()
    private val config = MutableStateFlow(OrchestratorConfig(unreadRecountDelay = Duration.ZERO))
    private val tracker = readTracker(
        messages, rooms, FakeIdentityResolver(me, PeerId("my-desktop")),
        pipeline = pipeline,
        dagEngine = FakeDagEngine(),
        globalEvents = object : NoopGlobalEventProjector() {
            override suspend fun deviceAddedAt(deviceId: PeerId): Instant? = epochSeconds(0)
        },
        messageCarrier = carrier,
        config = config.value,
    )
    private val handover = PhoneHandover(ownDevices, tracker, config)
    private var lastSecond = 100L

    /** A desktop whose user is [active]; null says nothing, as on a phone. */
    private fun TestScope.start(active: Boolean? = true) {
        tracker.start(backgroundScope)
        handover.start(backgroundScope)
        active?.let(handover::setActive)
        runCurrent()
    }

    /** A message arrives and the notifier finds it worth an alert. */
    private suspend fun TestScope.arrive(): MessageId {
        val payload = DagPayload.Text(
            messageId = MessageId(Uuid.random()),
            roomId = room,
            senderAccountId = alice,
            prevIds = emptyList(),
            createdAt = epochSeconds(lastSecond++),
            text = "hello",
            threadRoot = null,
            authorDeviceId = PeerId("author"),
            authorSignature = byteArrayOf(1),
        )
        messages.insert(payload, isOrphaned = false, ancestryComplete = true, VerificationState.VERIFIED)
        pipeline.emit(IngestResult.Inserted(payload))
        runCurrent()
        handover.onAlertable(room, listOf(payload.messageId))
        runCurrent()
        return payload.messageId
    }

    private fun TestScope.active(active: Boolean) {
        handover.setActive(active)
        runCurrent()
    }

    private fun setting(setting: NotifyMyPhone, onQuit: Boolean = false) {
        config.value = config.value.copy(notifyMyPhone = setting, handOverOnQuit = onQuit)
    }

    @Test
    fun message_userActive_wakesNoPhone_andSaysTheUserIsHere() = runTest {
        start()
        arrive()
        assertTrue(ownDevices.woken.isEmpty())
        assertEquals(listOf(true), ownDevices.activity)
    }

    @Test
    fun message_userAway_wakesThePhones() = runTest {
        start(active = false)
        val message = arrive()
        assertEquals(listOf(setOf(message)), ownDevices.woken)
        assertEquals(listOf(false), ownDevices.activity)
    }

    @Test
    fun goingAway_unreadMessages_areHandedOverOnce() = runTest {
        start()
        val first = arrive()
        val second = arrive()

        active(false)
        assertEquals(listOf(setOf(first, second)), ownDevices.woken)
        active(true)
        active(false)
        assertEquals(1, ownDevices.woken.size)

        val third = arrive()
        assertEquals(listOf(setOf(first, second), setOf(third)), ownDevices.woken)
    }

    @Test
    fun goingAway_messagesReadHere_areNotHandedOver_andTheReadStateIsSent() = runTest {
        start()
        arrive()
        tracker.markRead(room)
        runCurrent()

        active(false)

        assertTrue(ownDevices.woken.isEmpty())
        assertTrue(carrier.sent.any { !it.linkedOnly }, "the devices without a link are told too")
    }

    @Test
    fun goingAway_someMessagesReadHere_onlyTheOthersAreHandedOver() = runTest {
        start()
        arrive()
        tracker.markRead(room)
        runCurrent()
        val later = arrive()

        active(false)

        assertEquals(listOf(setOf(later)), ownDevices.woken)
    }

    @Test
    fun message_awayButActiveOnAnotherDesktop_waitsUntilThatOneIsLeftToo() = runTest {
        ownDevices.activeElsewhere.value = true
        start(active = false)
        val message = arrive()
        assertTrue(ownDevices.woken.isEmpty())

        ownDevices.activeElsewhere.value = false
        runCurrent()

        assertEquals(listOf(setOf(message)), ownDevices.woken)
    }

    @Test
    fun always_userActive_wakesThePhonesAtOnce_andKeepsNobodyQuiet() = runTest {
        setting(NotifyMyPhone.ALWAYS)
        ownDevices.activeElsewhere.value = true
        start()
        val message = arrive()
        assertEquals(listOf(setOf(message)), ownDevices.woken)
        assertEquals(listOf(false), ownDevices.activity)
    }

    @Test
    fun whenOff_userAway_wakesNoPhone() = runTest {
        setting(NotifyMyPhone.WHEN_OFF)
        start()
        arrive()
        active(false)
        arrive()
        assertTrue(ownDevices.woken.isEmpty())
        assertEquals(listOf(true, false), ownDevices.activity)
    }

    @Test
    fun stop_handOverOnQuit_wakesThePhonesForWhatIsUnread() = runTest {
        setting(NotifyMyPhone.WHEN_AWAY, onQuit = true)
        start()
        val message = arrive()
        handover.stop()
        assertEquals(listOf(setOf(message)), ownDevices.woken)
    }

    @Test
    fun stop_handOverOnQuitWhileActiveOnAnotherDesktop_wakesNoPhone() = runTest {
        setting(NotifyMyPhone.WHEN_AWAY, onQuit = true)
        ownDevices.activeElsewhere.value = true
        start()
        arrive()
        handover.stop()
        assertTrue(ownDevices.woken.isEmpty())
    }

    @Test
    fun stop_settingOff_wakesNoPhone() = runTest {
        start()
        arrive()
        handover.stop()
        assertTrue(ownDevices.woken.isEmpty())
    }

    @Test
    fun phone_whoseUserIsNeverReported_saysAndHandsOverNothing() = runTest {
        setting(NotifyMyPhone.ALWAYS, onQuit = true)
        start(active = null)
        arrive()
        handover.stop()
        assertTrue(ownDevices.woken.isEmpty())
        assertTrue(ownDevices.activity.isEmpty())
    }
}
