package org.yapyap.orchestrator.push

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.DeviceUse
import org.yapyap.orchestrator.NotifyMyPhone
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.IngestResult
import org.yapyap.persistence.ChatWorld
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.routing.message.FakeInboundMessagePipeline
import org.yapyap.testfixtures.FakeDagEngine
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.FakeOwnDevices
import org.yapyap.testfixtures.FakePush
import org.yapyap.testfixtures.NoopGlobalEventProjector
import org.yapyap.testfixtures.RecordingReadStateCarrier
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.testfixtures.readTracker

/** When a desktop gets the user's phones woken (docs/modules/mobile/push-notifications.md §5.3, walkthroughs 3–5 and 9). */
class PhoneHandoverTest {
    private val world = ChatWorld()
    private val room = world.room
    private val alice = AccountId("alice")
    private val pipeline = FakeInboundMessagePipeline()
    private val carrier = RecordingReadStateCarrier()
    private val ownDevices = FakeOwnDevices()
    private val push = FakePush()
    private val config = MutableStateFlow(OrchestratorConfig(unreadRecountDelay = Duration.ZERO))
    private val tracker = readTracker(
        world.messages, world.rooms, FakeIdentities(PeerId("my-desktop"), world.me),
        pipeline = pipeline,
        dagEngine = FakeDagEngine(),
        globalEvents = object : NoopGlobalEventProjector() {
            override suspend fun deviceAddedAt(deviceId: PeerId): Instant = epochSeconds(0)
        },
        messageCarrier = carrier,
        config = config.value,
    )
    private val use = MutableStateFlow<DeviceUse?>(null)
    private var handover = handoverOn(DeviceType.DESKTOP)

    private fun handoverOn(device: DeviceType) = PhoneHandover(ownDevices, push, tracker, config, use, device)

    @AfterTest
    fun closeDb() = world.close()

    /** Starts the device, whose user is [active]. */
    private suspend fun TestScope.start(active: Boolean = true) {
        world.join()
        world.join(alice)
        tracker.start(backgroundScope)
        handover.start(backgroundScope)
        use.value = useOf(active)
        runCurrent()
    }

    /** A message arrives and the notifier finds it worth an alert. */
    private suspend fun TestScope.arrive(): MessageId {
        val payload = world.store(world.text(alice))
        pipeline.emit(IngestResult.Inserted(payload))
        runCurrent()
        handover.onAlertable(room, listOf(payload.messageId))
        runCurrent()
        return payload.messageId
    }

    private fun TestScope.active(active: Boolean) {
        use.value = useOf(active)
        runCurrent()
    }

    private fun useOf(active: Boolean) = if (active) DeviceUse.IN_USE else DeviceUse.IDLE

    private fun setting(setting: NotifyMyPhone, onQuit: Boolean = false) {
        config.value = config.value.copy(notifyMyPhone = setting, handOverOnQuit = onQuit)
    }

    @Test
    fun message_userActive_wakesNoPhone_andSaysTheUserIsHere() = runTest {
        start()
        arrive()
        assertTrue(push.woken.isEmpty())
        assertEquals(listOf(true), ownDevices.activity)
    }

    @Test
    fun message_userAway_wakesThePhones() = runTest {
        start(active = false)
        val message = arrive()
        assertEquals(listOf(setOf(message)), push.woken)
        assertEquals(listOf(false), ownDevices.activity)
    }

    @Test
    fun goingAway_unreadMessages_areHandedOverOnce() = runTest {
        start()
        val first = arrive()
        val second = arrive()

        active(false)
        assertEquals(listOf(setOf(first, second)), push.woken)
        active(true)
        active(false)
        assertEquals(1, push.woken.size)

        val third = arrive()
        assertEquals(listOf(setOf(first, second), setOf(third)), push.woken)
    }

    @Test
    fun goingAway_messagesReadHere_areNotHandedOver_andTheReadStateIsSent() = runTest {
        start()
        arrive()
        tracker.markRead(room)
        runCurrent()

        active(false)

        assertTrue(push.woken.isEmpty())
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

        assertEquals(listOf(setOf(later)), push.woken)
    }

    @Test
    fun message_awayButActiveOnAnotherDesktop_waitsUntilThatOneIsLeftToo() = runTest {
        ownDevices.activeElsewhere.value = true
        start(active = false)
        val message = arrive()
        assertTrue(push.woken.isEmpty())

        ownDevices.activeElsewhere.value = false
        runCurrent()

        assertEquals(listOf(setOf(message)), push.woken)
    }

    @Test
    fun always_userActive_wakesThePhonesAtOnce_andKeepsNobodyQuiet() = runTest {
        setting(NotifyMyPhone.ALWAYS)
        ownDevices.activeElsewhere.value = true
        start()
        val message = arrive()
        assertEquals(listOf(setOf(message)), push.woken)
        assertEquals(listOf(false), ownDevices.activity)
    }

    @Test
    fun whenOff_userAway_wakesNoPhone() = runTest {
        setting(NotifyMyPhone.WHEN_OFF)
        start()
        arrive()
        active(false)
        arrive()
        assertTrue(push.woken.isEmpty())
        assertEquals(listOf(true, false), ownDevices.activity)
    }

    @Test
    fun stop_handOverOnQuit_wakesThePhonesForWhatIsUnread() = runTest {
        setting(NotifyMyPhone.WHEN_AWAY, onQuit = true)
        start()
        val message = arrive()
        handover.stop()
        assertEquals(listOf(setOf(message)), push.woken)
    }

    @Test
    fun stop_handOverOnQuitWhileActiveOnAnotherDesktop_wakesNoPhone() = runTest {
        setting(NotifyMyPhone.WHEN_AWAY, onQuit = true)
        ownDevices.activeElsewhere.value = true
        start()
        arrive()
        handover.stop()
        assertTrue(push.woken.isEmpty())
    }

    @Test
    fun stop_settingOff_wakesNoPhone() = runTest {
        start()
        arrive()
        handover.stop()
        assertTrue(push.woken.isEmpty())
    }

    @Test
    fun phone_saysAndHandsOverNothing() = runTest {
        setting(NotifyMyPhone.ALWAYS, onQuit = true)
        handover = handoverOn(DeviceType.ANDROID)
        start(active = false)
        arrive()
        active(true)
        handover.stop()
        assertTrue(push.woken.isEmpty())
        assertTrue(ownDevices.activity.isEmpty())
    }
}
